# Contributing to PingLynx

Thank you for contributing to **PingLynx**!

## Engineering & Licensing Rules

- **FOSS-Clean Dependencies Only:** Runtime dependencies must be **MIT**, **Apache-2.0**, or **BSD**. Zero GPL/AGPL/LGPL code copying and zero Google Play Services (GMS). External integrations with GPL tools (such as PCAPdroid) must use explicit Android `Intent` / SAF bridges only.
- **Single-Activity 100% Compose M3:** Keep UI strictly in Jetpack Compose Material 3 (`PingLynxTheme`). Do not add legacy XML layouts, `AppCompatActivity` feature screens, or `Fragment`s.
- **File Size & Performance:** Target `<= 350` lines per file (hard cap `<= 500` lines). Zero MainThread disk, network, asset, or binder I/O. Avoid allocations inside RF/IDW/canvas hot loops.
- **Storage & Security:**
  - Use Android Storage Access Framework (`DocumentFile`) for user-visible exports.
  - Store secrets exclusively in Android Keystore (`AES-256-GCM`); never log or export them.
  - Keep SQLite migrations strictly additive (never destructive fallback).
  - Bind the local LAN HTTP transfer server strictly to the active Wi-Fi IP with PIN authentication and canonical-path checks.
- **Preserved Contracts:** Maintain `.esx` immutable `base.esx` overlay/export compatibility and `iperf3` native JNI (`libiperf3_exec.so`).

## Workflow

1. Branch from `main` (e.g. `feat/short-name`, `fix/short-name`).
2. Keep commits small, atomic, and formatted with Conventional Commits (`feat:`, `fix:`, `refactor:`, `test:`, `docs:`, `chore:`).
3. Never commit secrets, keystores (`*.jks`, `*.keystore`), `local.properties`, raw `screen/` captures, or confidential `.esx` fixtures.
4. Run the verification suite before opening a Pull Request:

```sh
./gradlew testDebugUnitTest
./gradlew lintDebug
./gradlew assembleDebug
```
