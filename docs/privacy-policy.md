# PingLynx Privacy Policy

**Effective / Revision date:** 26 December 2026

PingLynx is an open-source, **local-first** Android application for Wi-Fi, RF, cellular, BLE, and LAN diagnostics, maintained by **Utaku08** and the PingLynx contributors.

## 1. Local-First Processing
All core workflows—site surveys, RF/spectrum monitoring, IDW heatmaps, LAN discovery, topology mapping, privacy shield scans, and diagnostics—run entirely on your device.

PingLynx contains:
- **Zero** ads or in-app purchases
- **Zero** analytics or crash-reporting SDKs
- **Zero** Google Play Services (GMS) dependencies
- **Zero** developer-operated cloud backend

## 2. Data Stored on Your Device
Depending on the features you use, PingLynx stores locally in private app storage:
- Radio scan metadata (SSID, BSSID, RSSI, frequency, channel width, security capabilities, Information Elements)
- Optional cellular and BLE scan snapshots
- LAN discovery hosts, port scan results, and Network Guard history
- Floor plans, calibration scales, survey points, routes, notes, attached photos (WebP), and imported `.esx` archives
- Optional site uptime logs and automation logs

## 3. Secrets and Encryption
Credentials, SSH keys, Wi-Fi Password Vault entries, UniFi/SNMP secrets, and optional AI API keys are encrypted using **Android Keystore (`AES-256-GCM`)**. They are never stored in plain-text preferences, included in backups, written to logs, or exported in reports.

## 4. Permissions
- **Precise & approximate location:** Required by Android (API 30+) to access Wi-Fi scan results and nearby Bluetooth/cellular metadata.
- **Nearby Wi-Fi / Bluetooth / Camera / Notifications / Usage Stats (optional):** Requested only when using the corresponding feature (e.g., BLE tracker detection, CameraX VIO/photo pins/QR scan, Network Guard alerts, or Data Usage stats).

Permissions can be revoked at any time in Android Settings.

## 5. Optional Outbound Network Features
No data leaves your device unless you explicitly initiate a network tool or configure an external endpoint:
- Active network diagnostics (`ping`, `traceroute`, `DNS/RDAP`, `iperf3`, uptime monitors) contact only the target you specify.
- **PingLynx AI** defaults to **offline expert rules**. If you configure a local Ollama server or a BYOK cloud LLM endpoint, you control telemetry anonymization (`NONE`, `MASK_MAC_AND_IP`, or `STRICT_CLOUD`) before any prompt leaves the device.
- **LAN File Transfer** binds strictly to the active Wi-Fi RFC1918 IP and requires a rotating 6-digit PIN.

## 6. Exports and Data Deletion
Exports (`.esx`, HTML, PDF, JSON, Markdown, GeoJSON, ZIP) use the Android Storage Access Framework (SAF) and are written solely to the folder you select.
- Delete individual projects or logs inside the app.
- Clear app storage in Android Settings to permanently remove all local PingLynx data and Keystore references.
- Exported files outside app storage must be deleted using your file manager or storage provider.

## 7. Contact
For privacy questions or security reports, please use **GitHub Security Advisories** (for sensitive vulnerabilities) or **GitHub Issues** in the PingLynx repository. Do not post private BSSIDs, internal IP ranges, credentials, or confidential `.esx` files in public issues.
