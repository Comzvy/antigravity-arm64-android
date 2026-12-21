<div align="center">
  <img src="docs/assets/logo.png" alt="Antigravity for Android" width="56" />
  <h1>Antigravity for Android</h1>
  <p>Native ARM64 Android port of Antigravity — runs Linux AArch64 <code>language_server</code> directly on Bionic with no PRoot, chroot, or root.</p>
  <p>
    <a href="https://github.com/Comzvy/antigravity-arm64-android/releases/latest"><img src="https://img.shields.io/github/v/release/Comzvy/antigravity-arm64-android?style=flat-square&color=38bdf8" alt="Latest Release" /></a>
    <a href="https://github.com/Comzvy/antigravity-arm64-android/actions/workflows/build-and-release.yml"><img src="https://img.shields.io/github/actions/workflow/status/Comzvy/antigravity-arm64-android/build-and-release.yml?branch=main&style=flat-square&label=CI" alt="CI Build" /></a>
    <img src="https://img.shields.io/badge/Android%207.0%2B-ARM64%20(v8.0--A%2B)-3DDC84?style=flat-square" alt="Android 7.0+ ARM64 v8.0-A+" />
    <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache--2.0-F59E0B?style=flat-square" alt="Apache-2.0 License" /></a>
  </p>
  <p><strong><a href="#download--install">Download</a></strong> · <a href="#quick-start">Quick Start</a> · <a href="#architecture">Architecture</a> · <a href="#build-from-source">Build</a> · <a href=".github/SECURITY.md">Security</a> · <a href="RELEASE_NOTES.md">Release Notes</a></p>
</div>

> [!IMPORTANT]
> **Development Has Moved to [Paragrav](https://github.com/Comzvy/Paragrav)**
>
> Further updates, automated upstream syncs, and new releases for **Antigravity for Android** (`antigravity-arm64-android`) have been **stopped**.
> All future development continues at **[https://github.com/Comzvy/Paragrav](https://github.com/Comzvy/Paragrav)**.
>
> Existing releases and source code remain available here for reference.

<a id="download"></a><a id="requirements"></a>
## Download & Install

**[Download Latest APK (`antigravity-vX.Y.Z-arm64.apk`)](https://github.com/Comzvy/antigravity-arm64-android/releases/latest)** (`com.agy`, port `45157`, `SHA256SUMS.txt` included).  
**Requirements:** Android 7.0+ (ARM64 / ARMv8.0-A+) · ~142 MB APK · All Files Access *(Microphone, Camera & [Shizuku](https://shizuku.rikka.app/) optional)*.

> [!IMPORTANT]
> **Upgrading from `<= v2.38.2`?** Official `v2.38.3+` APKs use a dedicated RSA-4096 signing key. Run `agy-upgrade backup`, uninstall the old app, clean-install directly to **`v2.38.4+`**, then run `agy-upgrade restore`. Releases `v2.38.3+` upgrade in place.

<details><summary>Verify APK checksum, SLSA provenance &amp; signing certificate</summary>

```bash
sha256sum -c SHA256SUMS.txt
gh attestation verify antigravity-vX.Y.Z-arm64.apk --repo Comzvy/antigravity-arm64-android
apksigner verify --verbose --print-certs antigravity-vX.Y.Z-arm64.apk
```

Signer: `CN=Antigravity Android Release, O=Comzvy, C=ID` · RSA-4096 SHA-256: `BF:13:2F:22:4D:F8:4F:3A:F6:DA:BB:CA:E5:FF:A8:73:0E:AC:FE:55:37:95:4F:41:F6:FC:A1:41:13:7E:A0:04` — see [`.github/SECURITY.md`](.github/SECURITY.md#apk-signing--provenance-v2383).

</details>

<details><summary>Preview Screenshot (Dark Theme)</summary>
<p align="center"><img alt="Antigravity for Android workbench interface" src="docs/assets/hero_dark.png" width="600" /></p>
</details>

## Highlights

- **No-Account BYOK, Local HF GGUF, Hybrid Orchestrator & Desktop Proxy:** Boots straight into local Gateway mode (10 provider types, hold-and-drag priority failover), runs offline ARM64 Hugging Face GGUF models on-device via managed `$PREFIX/bin/llama-server` (**Local HF** tab), pairs **Google Account ⇄ Custom API Key** as Planner & Executor on any plan, bridges Android BYOK keys directly to Remote Desktop (1-tap Loopback or Direct LAN/Tailscale), and exports encrypted `agy-byok-bundle-v1` profiles for the zero-dependency **Desktop Companion BYOK Proxy** ([`tools/desktop-byok-proxy/`](tools/desktop-byok-proxy/README.md)).
- **Multi-Account Google OAuth:** Non-destructive `0600` vault with Weekly & 5-Hour quota bars and instant switching without restarting the core server.
- **Native Bionic Linux, Mobile Terminal & `pkg`:** Official ARM64 `language_server` via bundled glibc + ARMv8.0-A emulation (`liblse_compat.so`) alongside a Termux-compatible Bionic Bash PTY shell, mobile terminal toolbar/touch scroll, native in-place selection & ActionMode Copy/Paste, `termux-clipboard`, and `pkg` manager.
- **Remote Desktop, 16-Language i18n, Agent Alerts, Media Zoom & Voice Mode:** Dual-WebView **Android ⇄ Desktop** switcher via QR/link with OAuth auto-refresh, all 16 bundled `chrome.i18n` localization catalogs, desktop-style native Android agent notifications (tap to open the conversation), pinch/wheel zoom & pan for images and Mermaid diagrams, on-device/cloud dictation + Android TTS, and portrait Desktop Mode.
- **Event-Driven Rust Tools, Catalogue & Shizuku:** Zero-dependency Rust binaries (event-driven `agy-daemon` with `0` idle wakeups, `agy-notify`, `agy-fix-paths`, `agy-upgrade`), 4-tab Catalogue (18 non-Marketplace plugins, 48 skills, 29 MCP servers with auto-categories & live sync), and optional Shizuku `uid=2000` shell (`rish`).
- **Offline-First Loopback Security & Battery Tuning:** Strict `127.0.0.1` services, `0600` gateway token & SSRF-guarded loopback DNS proxy, env-only CSRF, lease-based WakeLock + adaptive `GOMEMLIMIT` + versioned local asset serving, RSA-4096 v2/v3 signing, and GitHub SLSA attestations.

<a id="usage-guide"></a>
## Quick Start

1. **Install & grant permissions:** Install the APK and enable **All Files Access** for `/storage/emulated/0` projects (Microphone/Camera optional for Voice/Remote QR).
2. **Choose BYOK or Google login:** Tap **Without Account** to add a key in **Settings ➔ Account ➔ AI Models & API Keys**, or sign in with Google for Google/Hybrid models.
3. **Bootstrap CLI tools:** Open the built-in terminal and install core packages:
   ```bash
   pkg update && pkg install git python nodejs bash
   agy-fix-paths   # rewrite hardcoded shebangs after global pip/npm installs
   ```

> [!TIP]
> **Shared storage (`noexec`):** Run scripts in `/storage/emulated/0` via `bash script.sh` or `python script.py` (never `./script.sh`); see [`docs/usage.md`](docs/usage.md#2-terminal-pkg--shared-storage-noexec) for `GIT_CONFIG_NOSYSTEM=1` git setup.

<details><summary>Full Usage Guide — Multi-Account, Remote Desktop, <code>agy-daemon</code>, Catalogue, Shizuku &amp; Troubleshooting</summary>

See [**`docs/usage.md`**](docs/usage.md) for [BYOK Failover & Hybrid Orchestrator](docs/usage.md#3-configuring-byok-keys-failover--hybrid-orchestrator), [Multi-Account OAuth](docs/usage.md#4-managing-multiple-google-accounts), [Remote Desktop](docs/usage.md#5-pairing-remote-desktop), [Skills, Plugins & MCP Catalogue](docs/usage.md#6-installing-skills-plugins--mcp-servers), [`agy-daemon` / `agy-notify` / `agy-upgrade`](docs/usage.md#7-background-tasks-agy-daemon-notifications-agy-notify--backups-agy-upgrade), [Voice & Shizuku (`rish`)](docs/usage.md#8-voice-mode-mobile-controls--optional-shizuku), and [Troubleshooting](docs/usage.md#troubleshooting--upgrades).

</details>

<a id="how-it-works"></a>
## Architecture

Antigravity for Android pairs a native Android Java/JNI host with isolated loopback **glibc** (`language_server` on `127.0.0.1:45157`) and **Bionic** `$PREFIX` userlands, coordinated via the System/AI Gateway (`45160`) and Remote Relay (`45162`).

<details><summary>System Diagram, Internals &amp; Module Documentation</summary>

```mermaid
flowchart LR
  UI["Android Host (WebViewHost, AndroidBridge, SidecarAuthProxy)"]
  CORE["Core (127.0.0.1:45157) — Patched language_server + glibc + liblse_compat.so"]
  GW["Gateway (127.0.0.1:45160) — SystemGateway, LoopbackHttpProxy, BYOK/Hybrid"]
  REM["Remote Relay (127.0.0.1:45162) — Dual-WebView + $rpc Cloud Relay"]
  BIONIC["Bionic $PREFIX — PTY Bash, pkg, Rust tools, optional rish"]
  UI <-->|"HTTPS / WS + Bridge"| CORE
  UI <-->|"HTTP / SSE"| GW
  CORE <-->|"/cloudcode/*"| GW
  CORE -->|"PTY"| BIONIC
  UI <-->|"Switcher"| REM
```

See [**`docs/architecture.md`**](docs/architecture.md) for local ports, Feature Mechanisms 1–7, ELF patches, and project structure, or module docs: [`app/README.md`](app/README.md) · [`web/README.md`](web/README.md) · [`modules/patches/README.md`](modules/patches/README.md) · [`env/README.md`](env/README.md) · [`rust/README.md`](rust/README.md) · [`.github/SECURITY.md`](.github/SECURITY.md) · [`docs/README.md`](docs/README.md).

</details>

## Build from Source

Requires Java 17, Python 3.11+, Rust (`aarch64-linux-android`), Android NDK `r26d`, and Android SDK build tools — see [`.github/workflows/build-and-release.yml`](.github/workflows/build-and-release.yml) and [`.github/CONTRIBUTING.md`](.github/CONTRIBUTING.md).

```bash
bash build.sh                              # Production APK -> dist/antigravity.apk (com.agy, port 45157)
bash build.sh --dev                        # Dev APK -> dist/antigravity-dev.apk (com.agy.dev, port 45158)
bash test_all_modules.sh                   # Full modular & live core test suite
cargo test --manifest-path rust/Cargo.toml # Rust unit tests
```

<a id="license-and-notices"></a>
## License & Notices

- **Port code ([`LICENSE`](LICENSE)):** Original Android host, build/patch scripts, Rust tools, and docs are licensed under **Apache-2.0**.
- **Upstream & third-party ([`NOTICE`](NOTICE) · [`LICENSES/`](LICENSES/)):** Google's `language_server` binary and upstream workbench web assets are **proprietary to Google LLC** (not Apache-2.0); bundled OSS (`glibc`, `libgcc_s`, Termux bootstrap, Shizuku, Mozilla CA roots, PrismJS, PDF.js, Shiki, Tailwind CSS) is attributed in [`NOTICE`](NOTICE) and [`LICENSES/`](LICENSES/).
- **Disclaimer:** Independent, unofficial community port — not affiliated with or endorsed by Google LLC or any AI provider; users must comply with each provider's Terms of Service.

<p align="center"><sub>Maintained by <a href="https://github.com/Comzvy">Comzvy</a> · <a href="LICENSE">Apache-2.0</a> · <a href="NOTICE">NOTICE</a> · <a href=".github/CODE_OF_CONDUCT.md">Code of Conduct</a></sub></p>
