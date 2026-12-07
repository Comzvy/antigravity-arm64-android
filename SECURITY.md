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

## APK Signing & Provenance (`v2.38.3+`)

Official release APKs published via GitHub Actions are signed (APK Signature Scheme v2 + v3 only; v1 JAR signing disabled) using a dedicated RSA-4096 production release keystore stored exclusively in GitHub Actions Secrets (`tools/debug.keystore` is restricted to local development and automated tests only):

- **Signer DN:** `CN=Antigravity Android Release, O=Comzvy, C=ID`
- **Certificate SHA-256:** `BF:13:2F:22:4D:F8:4F:3A:F6:DA:BB:CA:E5:FF:A8:73:0E:AC:FE:55:37:95:4F:41:F6:FC:A1:41:13:7E:A0:04` (`bf132f224df84f3af6dabbcae5ffa8730eacfe5537954f41f6fca141137ea004`)
- **Verify Signature:** `apksigner verify --verbose --print-certs antigravity-vX.Y.Z-arm64.apk`
- **Verify SLSA Provenance:** `gh attestation verify antigravity-vX.Y.Z-arm64.apk --repo Comzvy/antigravity-arm64-android`

> **Bundled Core Loopback TLS Certificate (`agy_core_cert.pem`):** `app/src/main/res/raw/agy_core_cert.pem` (`notAfter: 2027-03-26`) is the public certificate matching the TLS certificate embedded inside Google's upstream `language_server` binary. No private key exists in this repository; it must be updated in sync when upstream Google rotates the certificate in a newer `language_server` release (monitored automatically by CI: warning at `<60` days, failure at `<30` days).

## Out of Scope

- **Upstream Proprietary Components:** Vulnerabilities inside Google's upstream `language_server` binary or upstream workbench web bundle (`web/main.js`) should be reported directly to Google.
- **User-Authorized Shizuku (`rish`):** When the user explicitly starts and authorizes [Shizuku](https://shizuku.rikka.app/), `rish` intentionally provides `uid=2000` ADB shell access within the user's device boundary.
