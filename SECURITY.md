# Security Policy

## Supported Versions

Security fixes are applied to the latest `v2.38.x` release line:

| Version | Supported |
| :--- | :--- |
| `v2.38.x` | Yes |
| `< v2.38.0` | No |

## Reporting a Vulnerability

Please **do not** open a public GitHub issue for security vulnerabilities.

Instead, report vulnerabilities privately through [GitHub Security Advisories](https://github.com/Comzvy/antigravity-arm64-android/security/advisories/new). Include:
- Affected component and app version (`config/app.env` / APK version)
- Reproduction steps or proof of concept
- Potential impact and any suggested mitigation

Reports are acknowledged as soon as possible, and validated issues are fixed prior to coordinated disclosure in release notes.

## Security Architecture Summary

- **Loopback-Only Services:** The local core (`127.0.0.1:45157` / `45158` dev), System & AI Gateway (`127.0.0.1:45160` / `45161` dev), and Remote Relay (`127.0.0.1:45162`) bind exclusively to `127.0.0.1`.
- **Authenticated Bridges & Isolation:** `AndroidBridge`, `SystemGatewayServer`, and `RemoteRelayServer` gate calls with per-session random tokens validated in constant time (`MessageDigest.isEqual`). The Remote Desktop WebView runs on an isolated origin with a strictly scoped bridge (`RemoteWorkspaceBridge`) and no access to local filesystem, shell, or Shizuku APIs.
- **Local Credential Storage & Log Redaction:** BYOK keys stay in private Android `SharedPreferences`, Google OAuth tokens stay in `0600` app-private storage, and diagnostic logs are scrubbed by `LogRedactor` / `libagy_native.so`.
- **Integrity & Extraction Guards:** Runtime assets are verified against streaming SHA-256 `manifest.json` digests at install time, and asset/tar/catalogue extractors enforce canonical path-traversal checks.
- **Certificate & Supply-Chain Controls:** CI and local test suites monitor the bundled loopback TLS certificate (`app/src/main/res/raw/agy_core_cert.pem`) for upcoming expiry, verify downloaded build dependencies against pinned checksums, and pin all GitHub Actions to 40-character commit SHAs.

## Out of Scope

- **Upstream Proprietary Components:** Vulnerabilities inside Google's upstream `language_server` binary or upstream workbench web bundle (`web/main.js`) should be reported directly to Google.
- **User-Authorized Shizuku (`rish`):** When the user explicitly starts and authorizes [Shizuku](https://shizuku.rikka.app/), `rish` intentionally provides `uid=2000` ADB shell access within the user's device boundary.
