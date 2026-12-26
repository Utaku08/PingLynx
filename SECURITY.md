# Security Policy

## Local-First Privacy Guarantees

PingLynx is engineered as an **offline-first, privacy-preserving** Android diagnostic suite:

- **Zero tracking:** No ads, no analytics, no crash-reporting SDKs, no cloud backend, and zero Google Play Services (GMS).
- **Hardware-backed secrets:** SSH keys/credentials, Wi-Fi Password Vault entries, UniFi/SNMP secrets, and optional AI API keys are stored exclusively in **Android Keystore (`AES-256-GCM`)**. They are never serialized to `MapperSettings`, Android backups, logs, or exported reports.
- **Explicit SAF exports:** Reports and project archives are written only when initiated by the user through the Android Storage Access Framework (`DocumentFile`).
- **AI telemetry control:** PingLynx AI defaults to offline expert rules. When an external Ollama or BYOK endpoint is explicitly configured, telemetry anonymization (`NONE`, `MASK_MAC_AND_IP`, or `STRICT_CLOUD`) is enforced before transmission.
- **SSRF protection:** User-supplied URLs and targets in RDAP, uptime monitors, camera sweeps, and AI providers undergo scheme/address validation and redirect restrictions.
- **Hardened LAN File Transfer:** Binds strictly to the active Wi-Fi RFC1918 address (never `0.0.0.0`), requires a rotating 6-digit PIN with 5-attempt lockout, enforces canonical-path anti-traversal checks, and caps payload size.
- **Bounded parsing:** Imported `.esx` archives, JSON catalogues, binary tracks, and note images enforce strict entry-count, byte-size, and dimension limits. Untouched entries in imported `.esx` archives remain immutable.
- **No stealth background scanning:** Screen-off stealth scanning is disabled by default (`FeatureFlags.STEALTH_SCAN_ENABLED = false`).

## Supported Versions

| Version | Supported |
| :--- | :--- |
| `3.x` | Yes |
| `< 3.0` | No |

## Reporting a Vulnerability

If you discover a security vulnerability in PingLynx:

1. **Do not** open a public GitHub Issue for exploitable vulnerabilities.
2. Submit a private report using **GitHub Security Advisories** on the PingLynx repository.
3. Include a clear description, affected version, reproduction steps, and potential impact.
4. **Never attach** confidential `.esx` files, private BSSIDs, internal IP ranges, or real credentials.

### Response Targets
- **Acknowledgement:** within 72 hours
- **Initial triage:** within 7 days
- **Coordinated disclosure:** after a fix is verified and released
