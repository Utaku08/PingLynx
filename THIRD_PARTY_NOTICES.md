# Third-Party Notices

PingLynx is licensed under the **MIT License** (see [`LICENSE`](LICENSE)).
All runtime dependencies use permissive **MIT**, **Apache-2.0**, or **BSD** licenses only.
This project contains **zero GPL/AGPL/LGPL** code and **zero Google Play Services (GMS)** dependencies.

Optional packet capture integration with PCAPdroid uses an explicit Android `Intent` and Storage Access Framework (`content://`) bridge only; no external GPL code is bundled or linked.

---

## Upstream MIT-Licensed Components

Portions of the retained `.esx` archive compatibility layer, Ethernet diagnostics, and Wi-Fi monitor derive from MIT-licensed upstream work:

```text
MIT License

Copyright (c) 2025 htechno

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

---

## Gradle & Runtime Dependencies

| Component | Artifact / Source | Version | License |
| :--- | :--- | :--- | :--- |
| Kotlin | `org.jetbrains.kotlin:*` | `2.2.10` | Apache-2.0 |
| AndroidX Core KTX | `androidx.core:core-ktx` | `1.17.0` | Apache-2.0 |
| AndroidX AppCompat | `androidx.appcompat:appcompat` | `1.6.1` | Apache-2.0 |
| AndroidX Activity / KTX / Compose | `androidx.activity:activity*` | `1.11.0` | Apache-2.0 |
| AndroidX ConstraintLayout | `androidx.constraintlayout:constraintlayout` | `2.1.4` | Apache-2.0 |
| AndroidX ExifInterface | `androidx.exifinterface:exifinterface` | `1.3.7` | Apache-2.0 |
| AndroidX Lifecycle (Runtime / ViewModel / Compose) | `androidx.lifecycle:lifecycle-*` | `2.9.4` | Apache-2.0 |
| AndroidX WorkManager | `androidx.work:work-runtime-ktx` | `2.10.0` | Apache-2.0 |
| AndroidX CameraX (Core / Camera2 / Lifecycle / View) | `androidx.camera:camera-*` | `1.4.2` | Apache-2.0 |
| Jetpack Compose BOM (UI, Foundation, Material3, Icons) | `androidx.compose:compose-bom` | `2025.05.00` | Apache-2.0 |
| Material Components for Android | `com.google.android.material:material` | `1.10.0` | Apache-2.0 |
| Coil | `io.coil-kt:coil` | `2.7.0` | Apache-2.0 |
| Gson | `com.google.code.gson:gson` | `2.13.2` | Apache-2.0 |
| PhotoView | `com.github.chrisbanes:PhotoView` | `2.3.0` | Apache-2.0 |
| NetMonster Core | `app.netmonster:core` | `1.3.0` | Apache-2.0 |
| JSch (mwiede fork) | `com.github.mwiede:jsch` | `0.2.25` | BSD-3-Clause |

---

## Bundled Native Binaries & Assets

| Asset | Source | License |
| :--- | :--- | :--- |
| `libiperf3_exec.so` | ESnet / Lawrence Berkeley National Laboratory `iperf3` | BSD-3-Clause |
| `app/src/main/assets/oui_compact.tsv` | Compact offline IEEE OUI (MA-L) vendor lookup table | MIT / public IEEE MA-L registry |

---

## Test-Only Dependencies

| Component | Artifact | Version | License |
| :--- | :--- | :--- | :--- |
| JUnit 4 | `junit:junit` | `4.13.2` | EPL-1.0 |
| AndroidX Test Ext JUnit | `androidx.test.ext:junit` | `1.3.0` | Apache-2.0 |
| Espresso Core | `androidx.test.espresso:espresso-core` | `3.7.0` | Apache-2.0 |
