#!/usr/bin/env bash
# Idempotent screenshot organizer for PingLynx Phase 14.
# Copies (never deletes) raw captures from screen/ into docs/screenshots/
# with clean kebab-case names, routes any square (1:1) logo to docs/assets/,
# optionally optimizes copied files, and verifies 100% target presence.
#
# Usage:
#   bash scripts/organize_screens.sh           # copy + optimize if tools exist + verify
#   bash scripts/organize_screens.sh --webp    # also generate .webp companions if cwebp exists

set -eu

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
SRC_DIR="$REPO_ROOT/screen"
OUT_DIR="$REPO_ROOT/docs/screenshots"
ASSETS_DIR="$REPO_ROOT/docs/assets"
GENERATE_WEBP=0

for arg in "$@"; do
  case "$arg" in
    --webp) GENERATE_WEBP=1 ;;
    -h|--help)
      echo "Usage: $0 [--webp]"
      exit 0
      ;;
    *)
      echo "ERROR: Unknown argument: $arg" >&2
      exit 1
      ;;
  esac
done

mkdir -p "$OUT_DIR" "$ASSETS_DIR"

if [ ! -d "$SRC_DIR" ]; then
  echo "ERROR: Source directory not found: $SRC_DIR" >&2
  exit 1
fi

EXPECTED_COUNT=0
COPIED_COUNT=0
MISSING_COUNT=0
LOGO_ROUTED=0

copy_screen() {
  src_name="$1"
  dst_name="$2"
  src_path="$SRC_DIR/$src_name"
  dst_path="$OUT_DIR/$dst_name"
  EXPECTED_COUNT=$((EXPECTED_COUNT + 1))

  if [ ! -f "$src_path" ]; then
    echo "MISSING: $src_path" >&2
    MISSING_COUNT=$((MISSING_COUNT + 1))
    return 0
  fi

  cp -f "$src_path" "$dst_path"
  COPIED_COUNT=$((COPIED_COUNT + 1))
  echo "COPY: screen/$src_name -> docs/screenshots/$dst_name"

  # Optimize ONLY copied targets (never touch originals in screen/).
  case "$dst_path" in
    *.jpg|*.jpeg)
      if command -v jpegoptim >/dev/null 2>&1; then
        jpegoptim --strip-all --max=90 --quiet "$dst_path" || true
      fi
      ;;
    *.png)
      if command -v optipng >/dev/null 2>&1; then
        optipng -o2 -quiet "$dst_path" || true
      fi
      ;;
  esac

  if [ "$GENERATE_WEBP" -eq 1 ] && command -v cwebp >/dev/null 2>&1; then
    webp_path="${dst_path%.*}.webp"
    cwebp -quiet -q 85 "$dst_path" -o "$webp_path" || true
  fi
}

is_mapped_screenshot() {
  case "$1" in
    3e40c376535663ec-32498561036_s_whatsapp_net-AC727379EE90D4F7F23DBCA5E09101AC.jpg|\
    3c788fa93223ecf0-32498561036_s_whatsapp_net-AC3C0917B8D387531C3FC440544D8E15.jpg|\
    6586ce459a0e4767-32498561036_s_whatsapp_net-AC53B66E7F3EB7784DBF2C8D4FCE291B.jpg|\
    d37463c126cc91c5-32498561036_s_whatsapp_net-AC6FCBCAE0D4BAFFF7F65E51DC7C8398.jpg|\
    ece68a2a8dffd925-32498561036_s_whatsapp_net-AC75451F0550D6EEE4ACBD885EA008AC.jpg|\
    c4da752445337ac1-32498561036_s_whatsapp_net-AC473D3B69D7B1C57F3F3243FF1EEE73.jpg|\
    871d508a6dd91304-32498561036_s_whatsapp_net-AC5803E12ECEA03C2BB7956BD49E54C0.jpg|\
    906c25795a2c3c44-32498561036_s_whatsapp_net-AC28E3D20964BF9A5632B08E73DBC8D7.jpg|\
    f342662c979da341-32498561036_s_whatsapp_net-ACDD22586C0AFE614017EE50313EE33D.jpg|\
    3e436ee0d9580f59-32498561036_s_whatsapp_net-AC5D8C6DBF058D2EFE08FD33A13BE0B9.jpg|\
    b88417b40febbd6b-32498561036_s_whatsapp_net-AC621C2B2A62A31345A8542FAE719FD8.jpg|\
    ba39296dc3dcc799-32498561036_s_whatsapp_net-ACCA3066083CF066FAEB4F02EBDF7DA9.jpg|\
    93f4440fce5f0dbc-32498561036_s_whatsapp_net-ACEA090035CD264A0FCF4EA40A11B7D8.jpg|\
    3085f562dedf5fe0-32498561036_s_whatsapp_net-AC4FEB501BBF97BA1E034620244B6D24.jpg|\
    48e460a993b7ca84-32498561036_s_whatsapp_net-AC20C6FCD0C84C4FB41C792F9D1817A5.jpg)
      return 0
      ;;
    *)
      return 1
      ;;
  esac
}

get_image_dims() {
  img_path="$1"
  if command -v identify >/dev/null 2>&1; then
    identify -format "%w %h" "$img_path" 2>/dev/null || true
    return 0
  fi
  if command -v python3 >/dev/null 2>&1; then
    python3 - "$img_path" <<'PY' 2>/dev/null || true
import sys
try:
    from PIL import Image
    with Image.open(sys.argv[1]) as im:
        print(im.width, im.height)
except Exception:
    pass
PY
    return 0
  fi
}

# --- Mapped Screenshots (15) ---
copy_screen "3e40c376535663ec-32498561036_s_whatsapp_net-AC727379EE90D4F7F23DBCA5E09101AC.jpg" "01-dashboard-statut.jpg"
copy_screen "3c788fa93223ecf0-32498561036_s_whatsapp_net-AC3C0917B8D387531C3FC440544D8E15.jpg" "02-smart-diagnose.jpg"
copy_screen "6586ce459a0e4767-32498561036_s_whatsapp_net-AC53B66E7F3EB7784DBF2C8D4FCE291B.jpg" "03-analyseur-rf-wifi.jpg"
copy_screen "d37463c126cc91c5-32498561036_s_whatsapp_net-AC6FCBCAE0D4BAFFF7F65E51DC7C8398.jpg" "04-decouverte-lan-hotes.jpg"
copy_screen "ece68a2a8dffd925-32498561036_s_whatsapp_net-AC75451F0550D6EEE4ACBD885EA008AC.jpg" "05-decouverte-lan-cidr.jpg"
copy_screen "c4da752445337ac1-32498561036_s_whatsapp_net-AC473D3B69D7B1C57F3F3243FF1EEE73.jpg" "06-topologie-reseau-2d-3d.jpg"
copy_screen "871d508a6dd91304-32498561036_s_whatsapp_net-AC5803E12ECEA03C2BB7956BD49E54C0.jpg" "07-network-guard.jpg"
copy_screen "906c25795a2c3c44-32498561036_s_whatsapp_net-AC28E3D20964BF9A5632B08E73DBC8D7.jpg" "08-mapper-heatmap-rf.jpg"
copy_screen "f342662c979da341-32498561036_s_whatsapp_net-ACDD22586C0AFE614017EE50313EE33D.jpg" "09-mapper-export-saf.jpg"
copy_screen "3e436ee0d9580f59-32498561036_s_whatsapp_net-AC5D8C6DBF058D2EFE08FD33A13BE0B9.jpg" "10-outils-decouvrir.jpg"
copy_screen "b88417b40febbd6b-32498561036_s_whatsapp_net-AC621C2B2A62A31345A8542FAE719FD8.jpg" "11-outils-decouvrir-filtre.jpg"
copy_screen "ba39296dc3dcc799-32498561036_s_whatsapp_net-ACCA3066083CF066FAEB4F02EBDF7DA9.jpg" "12-outils-diagnostiquer.jpg"
copy_screen "93f4440fce5f0dbc-32498561036_s_whatsapp_net-ACEA090035CD264A0FCF4EA40A11B7D8.jpg" "13-outils-gerer-sysadmin.jpg"
copy_screen "3085f562dedf5fe0-32498561036_s_whatsapp_net-AC4FEB501BBF97BA1E034620244B6D24.jpg" "14-outils-securite-coffre.jpg"
copy_screen "48e460a993b7ca84-32498561036_s_whatsapp_net-AC20C6FCD0C84C4FB41C792F9D1817A5.jpg" "15-parametres-exhaustifs.jpg"

# --- Auto-route any extra unmapped square (1:1) logo to docs/assets/ ---
for candidate in "$SRC_DIR"/*.png "$SRC_DIR"/*.jpg "$SRC_DIR"/*.jpeg "$SRC_DIR"/*.webp; do
  [ -f "$candidate" ] || continue
  base_name="$(basename "$candidate")"
  if is_mapped_screenshot "$base_name"; then
    continue
  fi
  dims="$(get_image_dims "$candidate")"
  if [ -n "$dims" ]; then
    set -- $dims
    w="${1:-0}"
    h="${2:-0}"
    if [ "$w" -ge 64 ] 2>/dev/null && [ "$w" -eq "$h" ] 2>/dev/null; then
      ext="${base_name##*.}"
      ext="$(printf '%s' "$ext" | tr '[:upper:]' '[:lower:]')"
      logo_dst="$ASSETS_DIR/pinglynx-logo.$ext"
      cp -f "$candidate" "$logo_dst"
      LOGO_ROUTED=$((LOGO_ROUTED + 1))
      echo "LOGO: screen/$base_name (${w}x${h}) -> docs/assets/pinglynx-logo.$ext"
      if [ "$ext" = "png" ] && command -v optipng >/dev/null 2>&1; then
        optipng -o2 -quiet "$logo_dst" || true
      fi
    fi
  fi
done

# --- Strict presence verification ---
VERIFIED=0
VERIFY_FAIL=0
for dst in \
  "01-dashboard-statut.jpg" \
  "02-smart-diagnose.jpg" \
  "03-analyseur-rf-wifi.jpg" \
  "04-decouverte-lan-hotes.jpg" \
  "05-decouverte-lan-cidr.jpg" \
  "06-topologie-reseau-2d-3d.jpg" \
  "07-network-guard.jpg" \
  "08-mapper-heatmap-rf.jpg" \
  "09-mapper-export-saf.jpg" \
  "10-outils-decouvrir.jpg" \
  "11-outils-decouvrir-filtre.jpg" \
  "12-outils-diagnostiquer.jpg" \
  "13-outils-gerer-sysadmin.jpg" \
  "14-outils-securite-coffre.jpg" \
  "15-parametres-exhaustifs.jpg"
do
  if [ -s "$OUT_DIR/$dst" ]; then
    VERIFIED=$((VERIFIED + 1))
  else
    echo "VERIFY FAILED: $OUT_DIR/$dst missing or empty" >&2
    VERIFY_FAIL=$((VERIFY_FAIL + 1))
  fi
done

echo "Summary: copied=$COPIED_COUNT/$EXPECTED_COUNT missing=$MISSING_COUNT logo_routed=$LOGO_ROUTED"
echo "Verified ${VERIFIED}/${EXPECTED_COUNT} screenshots in docs/screenshots/"

if [ "$MISSING_COUNT" -ne 0 ] || [ "$VERIFY_FAIL" -ne 0 ]; then
  exit 1
fi
