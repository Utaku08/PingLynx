#!/usr/bin/env bash
# End-to-end automated publisher for PingLynx releases.
# Defensive POSIX-compatible script: DO NOT run blindly without reviewing flags.
#
# Usage:
#   bash scripts/publish_github.sh                    # fresh orphan history (default ON)
#   bash scripts/publish_github.sh --keep-history     # push current branch history
#   bash scripts/publish_github.sh --skip-build       # reuse existing release-artifacts/
#   bash scripts/publish_github.sh --dry-run          # run checks & build only, no push/release

set -eu

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
cd "$REPO_ROOT"

VERSION="3.0.0"
TAG="v${VERSION}"
REPO_SLUG="Utaku08/PingLynx"
REPO_DESC="Offline-first industrial Wi-Fi/RF/Cellular/BLE site-survey, diagnostic suite & sysadmin toolbox for Android 11+"
TOPICS="android kotlin jetpack-compose wifi-analyzer rf-heatmap network-scanner offline-first sysadmin"
ARTIFACT_DIR="$REPO_ROOT/release-artifacts"
APK_OUT="$ARTIFACT_DIR/PingLynx-${TAG}.apk"
SUMS_OUT="$ARTIFACT_DIR/SHA256SUMS.txt"

FRESH_HISTORY=1
SKIP_BUILD=0
DRY_RUN=0

for arg in "$@"; do
  case "$arg" in
    --fresh-history) FRESH_HISTORY=1 ;;
    --keep-history) FRESH_HISTORY=0 ;;
    --skip-build) SKIP_BUILD=1 ;;
    --dry-run) DRY_RUN=1 ;;
    -h|--help)
      echo "Usage: $0 [--fresh-history|--keep-history] [--skip-build] [--dry-run]"
      exit 0
      ;;
    *)
      echo "ERROR: Unknown option: $arg" >&2
      exit 1
      ;;
  esac
done

echo "=== 1. Screenshots organization & README image verification ==="
if [ ! -d "docs/screenshots" ] || [ ! -s "docs/screenshots/01-dashboard-statut.jpg" ] || [ ! -s "docs/screenshots/15-parametres-exhaustifs.jpg" ]; then
  if [ -f "scripts/organize_screens.sh" ]; then
    echo "Running scripts/organize_screens.sh..."
    bash "scripts/organize_screens.sh"
  else
    echo "ERROR: docs/screenshots/ incomplete and scripts/organize_screens.sh missing." >&2
    exit 1
  fi
fi

IMG_PATHS="$(grep -oE 'docs/(screenshots|assets)/[A-Za-z0-9._/-]+\.(png|jpg|jpeg|webp|svg)' README.md | sort -u || true)"
if [ -z "$IMG_PATHS" ]; then
  echo "ERROR: No docs/screenshots/ or docs/assets/ image references found in README.md." >&2
  exit 1
fi
IMG_FAIL=0
for img in $IMG_PATHS; do
  if [ ! -s "$REPO_ROOT/$img" ]; then
    echo "MISSING IMAGE referenced in README.md: $img" >&2
    IMG_FAIL=1
  fi
done
if [ "$IMG_FAIL" -ne 0 ]; then
  echo "ERROR: One or more README image assets are missing on disk." >&2
  exit 1
fi
echo "OK: All README image paths exist on disk."

echo "=== 2. Pre-publish security gate ==="
FORBIDDEN_TRACKED="$(git ls-files \
  'screen/*' \
  'keystore.properties' \
  '*.jks' \
  '*.keystore' \
  'local.properties' \
  '.agent/CYCLE.md' \
  '.agent/HANDOFF.md' \
  '.agent/screens_manifest.txt' 2>/dev/null || true)"
if [ -n "$FORBIDDEN_TRACKED" ]; then
  echo "SECURITY ABORT: Forbidden files are tracked by git:" >&2
  echo "$FORBIDDEN_TRACKED" >&2
  exit 1
fi

PERSONAL_LEAK="$(git grep -n '/home/minou' -- ':!scripts/publish_github.sh' ':!.agent/*' 2>/dev/null || true)"
if [ -n "$PERSONAL_LEAK" ]; then
  echo "SECURITY ABORT: Hardcoded personal path '/home/minou' found in tracked files:" >&2
  echo "$PERSONAL_LEAK" >&2
  exit 1
fi
echo "OK: Pre-publish security gate passed."

echo "=== 3. Build Release APK & checksums ==="
mkdir -p "$ARTIFACT_DIR"
if [ "$SKIP_BUILD" -eq 0 ]; then
  ./gradlew --no-daemon --console=plain testDebugUnitTest
  ./gradlew --no-daemon --console=plain lintDebug assembleRelease
  SRC_APK="$(find app/build/outputs/apk/release -maxdepth 1 -name '*.apk' ! -name '*-unsigned.apk' | sort | head -n 1 || true)"
  if [ -z "$SRC_APK" ] || [ ! -s "$SRC_APK" ]; then
    echo "ERROR: No signed release APK found under app/build/outputs/apk/release/ (refusing *-unsigned.apk)." >&2
    exit 1
  fi
  case "$SRC_APK" in
    *-unsigned.apk)
      echo "ERROR: Refusing unsigned APK: $SRC_APK" >&2
      exit 1
      ;;
  esac
  APKSIGNER="$(command -v apksigner || find "${ANDROID_HOME:-$HOME/Android/Sdk}/build-tools" -name apksigner 2>/dev/null | sort -V | tail -n 1 || true)"
  if [ -n "$APKSIGNER" ] && [ -x "$APKSIGNER" ]; then
    "$APKSIGNER" verify --verbose "$SRC_APK" >/dev/null || {
      echo "ERROR: APK signature verification failed for $SRC_APK" >&2
      exit 1
    }
    echo "OK: apksigner verified $SRC_APK"
  else
    echo "ERROR: apksigner not found; cannot verify release APK signature." >&2
    exit 1
  fi
  cp -f "$SRC_APK" "$APK_OUT"
  (cd "$ARTIFACT_DIR" && sha256sum "PingLynx-${TAG}.apk" > SHA256SUMS.txt)
  echo "OK: Staged $APK_OUT and $SUMS_OUT"
else
  if [ ! -s "$APK_OUT" ] || [ ! -s "$SUMS_OUT" ]; then
    echo "ERROR: --skip-build specified but $APK_OUT or $SUMS_OUT is missing." >&2
    exit 1
  fi
  echo "OK: Reusing existing artifacts in $ARTIFACT_DIR/"
fi

if [ "$DRY_RUN" -eq 1 ]; then
  echo "DRY-RUN complete. Skipping git history/push and GitHub Release."
  exit 0
fi

if ! command -v gh >/dev/null 2>&1; then
  echo "ERROR: GitHub CLI (gh) is required to create/publish the repository and release." >&2
  exit 1
fi

echo "=== 4. Repository creation & metadata ==="
if ! gh repo view "$REPO_SLUG" >/dev/null 2>&1; then
  gh repo create "$REPO_SLUG" --public --description "$REPO_DESC"
  for topic in $TOPICS; do
    gh repo edit "$REPO_SLUG" --add-topic "$topic"
  done
else
  echo "OK: Repository $REPO_SLUG already exists."
fi

REMOTE_URL="https://github.com/${REPO_SLUG}.git"
if git remote get-url origin >/dev/null 2>&1; then
  git remote set-url origin "$REMOTE_URL"
else
  git remote add origin "$REMOTE_URL"
fi

echo "=== 5. Commit & push (fresh_history=$FRESH_HISTORY) ==="
if [ "$FRESH_HISTORY" -eq 1 ]; then
  ORPHAN_BRANCH="release-clean-${TAG}"
  git checkout --orphan "$ORPHAN_BRANCH"
  git add -A
  # Re-verify nothing forbidden was staged
  STAGED_BAD="$(git diff --cached --name-only | grep -E '^(screen/|keystore\.properties$|local\.properties$|\.agent/(CYCLE|HANDOFF|screens_manifest))|\.(jks|keystore)$' || true)"
  if [ -n "$STAGED_BAD" ]; then
    echo "SECURITY ABORT: Forbidden files staged in orphan commit:" >&2
    echo "$STAGED_BAD" >&2
    exit 1
  fi
  git commit -m "feat: PingLynx ${TAG} initial public release"
  git branch -M "$ORPHAN_BRANCH" main
fi

git tag -fa "$TAG" -m "Release PingLynx ${TAG}"
git push -u origin main --force-with-lease
git push origin "$TAG" --force

echo "=== 6. Publish GitHub Release ==="
if [ -s "CHANGELOG.md" ]; then
  gh release create "$TAG" "$APK_OUT" "$SUMS_OUT" \
    --repo "$REPO_SLUG" \
    --title "PingLynx ${TAG}" \
    --notes-file "CHANGELOG.md"
else
  gh release create "$TAG" "$APK_OUT" "$SUMS_OUT" \
    --repo "$REPO_SLUG" \
    --title "PingLynx ${TAG}" \
    --generate-notes
fi

echo "DONE: Published https://github.com/${REPO_SLUG}/releases/tag/${TAG}"
