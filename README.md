<div align="center">
  <img src="docs/assets/logo.png" alt="Antigravity for Android" width="80" />
  <h1>Antigravity for Android</h1>
  <p>
    <strong>Native ARM64 Android port of Antigravity v2.38.4</strong><br />
    Runs the Linux AArch64 <code>language_server</code> (v2.38.0) directly on Android Bionic — no PRoot, chroot, or root required.
  </p>
  <p>
    <a href="https://github.com/Comzvy/antigravity-arm64-android/releases/latest"><img src="https://img.shields.io/github/v/release/Comzvy/antigravity-arm64-android?style=flat-square&color=38bdf8" alt="Latest Release" /></a>
    <a href="https://github.com/Comzvy/antigravity-arm64-android/actions/workflows/build-and-release.yml"><img src="https://img.shields.io/github/actions/workflow/status/Comzvy/antigravity-arm64-android/build-and-release.yml?branch=main&style=flat-square&label=CI" alt="CI Build" /></a>
    <img src="https://img.shields.io/badge/Android-7.0%2B%20(API%2024)-3DDC84?style=flat-square" alt="Android 7.0+ (API 24)" />
    <img src="https://img.shields.io/badge/Arch-ARM64%20(v8.0--A%2B)-6366F1?style=flat-square" alt="ARM64 v8.0-A+" />
    <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache--2.0-F59E0B?style=flat-square" alt="Apache-2.0 License" /></a>
  </p>
  <p>
    <strong><a href="#download">Download</a></strong>
    &nbsp;·&nbsp;
    <a href="#features">Features</a>
    &nbsp;·&nbsp;
    <a href="#how-it-works">How It Works</a>
    &nbsp;·&nbsp;
    <a href="#usage-guide">Usage Guide</a>
    &nbsp;·&nbsp;
    <a href="#build-from-source">Build</a>
    &nbsp;·&nbsp;
    <a href="RELEASE_NOTES.md">Release Notes</a>
    &nbsp;·&nbsp;
    <a href="SECURITY.md">Security</a>
    &nbsp;·&nbsp;
    <a href="#license-and-notices">License</a>
  </p>
</div>

<br />

<p align="center">
  <img alt="Antigravity for Android workbench interface" src="docs/assets/hero_dark.png" width="100%" />
</p>

> [!NOTE]
> **Latest Release:** The latest packaged APK on GitHub Releases is **v2.38.4** (App `v2.38.4` / `versionCode 42`, upstream `language_server` `v2.38.0`).

---

## Features

| Feature | Capabilities | Where to Find It | Status |
| :--- | :--- | :--- | :--- |
| **No Google Login Required (BYOK)** | Boots straight into local Gateway mode with a `byok-setup-required` placeholder; `Without Account` on the welcome screen, and 1-tap `Use BYOK Only` / `Sign in with Google` switching | **Settings ➔ Account ➔ AI Models & API Keys** | `v2.38.1` |
| **Native Antigravity Core** | Official Linux ARM64 `language_server` (v2.38.0) via bundled glibc loader, ARMv8.0-A emulation, Android 10 `pidfd_open` fix (#2), and atomic runtime swap (#3) | Starts automatically | `v2.38.2` |
| **Multi-Provider BYOK & Failover** | 10 provider types (Gemini, OpenRouter, OpenAI, Claude, Custom Anthropic, DeepSeek, Groq, xAI, Mistral, Custom/Local) with priority failover & cooldowns | **Settings ➔ Models & Usage** ➔ **AI Models & API Keys** | `v2.38.0` |
| **Hybrid Orchestrator** | Pair **Google Account ⇄ Custom API Key** as Planner & Executor across all account plans, including **BYOK-only** (no Google login) setups | **AI Models & API Keys ➔ Orchestrator** | `v2.38.1` |
| **Multi-Account Google OAuth** | Save multiple Google sign-ins in a `0600` vault, view Weekly & 5-Hour quotas, and switch accounts seamlessly without core restarts | **Settings ➔ Account ➔ Google Accounts** or **Saved Accounts** | `v2.38.1` |
| **Native Remote Desktop** | Dual-WebView **Android ⇄ Desktop** workspace switcher via QR scan or link with OAuth auto-refresh | **Settings ➔ Remote** / **Settings ➔ Application** | `v2.38.0` |
| **Bionic PTY Terminal & `pkg`** | Full `xterm-256color` Bash PTY shell with Termux-compatible `pkg` manager (`git`, `python`, `nodejs`) | Built-in terminal | `v2.38.0` |
| **Native Rust Tools, `OverlaySync` & Safe Upgrade** | Zero-dependency ARMv8.0-A tools (`agy-daemon`, `agy-notify`, `agy-fix-paths`, `agy-upgrade`, `libagy_native.so`), atomic binary refresh on APK upgrade, and live backup/restore | Terminal & background service | `v2.38.4` |
| **Hardened Security & SLSA Provenance** | Dedicated RSA-4096 v2/v3 signing, immutable releases + SLSA attestations, `0600` gateway token & SSRF guard, env-only CSRF, and token-gated bridges | Built-in & CI release | `v2.38.4` |
| **Skills & Plugins Catalogue** | One-tap install/uninstall for **10 plugins & 23 skills** (bi-directionally synced with **Installed**), plus Loopback DNS proxy & `agy-core`/`runtime/agy-ex` plugin CLI support | **Settings ➔ Skills & Plugins** or `/customizations` | `v2.38.1` |
| **Voice Mode** | On-device `SpeechRecognizer` or cloud Whisper/Gemini transcription + native Android TTS | Composer mic button | `v2.38.0` |
| **Mobile UX & Sidecar Auth** | Swipe-down sheets, portrait **Desktop Mode** full-screen & Settings drawer swipe, Swarm/sidecar swipe-to-close & cookie/token proxy, and large local APK/file opener (`> 20 MB`) | Workbench UI, **Appearance**, sidecar plugins | `v2.38.2` |
| **Shizuku Elevated Shell** | Optional `uid=2000` ADB shell (`rish`) for `pm`, `logcat`, `dumpsys`, and `Android/data` | Terminal: `rish -c "..."` | `v2.38.0` |

---

## Download

Get the signed production APK from [GitHub Releases](https://github.com/Comzvy/antigravity-arm64-android/releases/latest):

| Asset | Details |
| :--- | :--- |
| **`antigravity-vX.Y.Z-arm64.apk`** | Production release (~126.5 MB, package `com.agy`, port `45157`, Android 7.0+ ARM64) |
| **`SHA256SUMS.txt`** | SHA-256 checksum manifest for download verification |

Verify checksum integrity, SLSA provenance, and signing certificate before installing:

```bash
sha256sum -c SHA256SUMS.txt
gh attestation verify antigravity-vX.Y.Z-arm64.apk --repo Comzvy/antigravity-arm64-android
apksigner verify --verbose --print-certs antigravity-vX.Y.Z-arm64.apk
```

> [!IMPORTANT]
> **Production Signing Key (`v2.38.3+`):** Official release APKs are signed with the dedicated RSA-4096 production release keystore (`CN=Antigravity Android Release, O=Comzvy, C=ID`, certificate SHA-256 `BF:13:2F:22:4D:F8:4F:3A:F6:DA:BB:CA:E5:FF:A8:73:0E:AC:FE:55:37:95:4F:41:F6:FC:A1:41:13:7E:A0:04`) and include GitHub SLSA build provenance attestations. Verify with `apksigner verify --print-certs antigravity-vX.Y.Z-arm64.apk`.
>
> Upgrading from `v2.38.2` or earlier requires a **one-time clean install** (`agy-upgrade backup` -> uninstall old app -> install `v2.38.3` -> `agy-upgrade restore`). All `v2.38.3+` releases upgrade seamlessly in place while preserving your workspace, `$PREFIX` packages, and local settings.

### Requirements

| Requirement | Details |
| :--- | :--- |
| **OS** | Android 7.0+ (API 24) |
| **Architecture** | ARM64 (`aarch64` / ARMv8.0-A+, LSE/SIMD emulated via `liblse_compat.so`) |
| **Storage** | ~126.5 MB APK plus space for extracted Bionic `$PREFIX`, runtime binary, and installed packages |
| **Permissions** | **All Files Access** (recommended for `/storage/emulated/0` projects); **Microphone** (optional, Voice Mode); **Camera** (optional, Remote QR scan) |
| **Optional** | [Shizuku](https://shizuku.rikka.app/) for elevated ADB shell (`rish`) |

---

## How It Works

Antigravity for Android pairs a native Android Java/JNI host with two isolated loopback userlands—a **glibc** loader sandbox for the upstream Go `language_server` and an **Android Bionic** `$PREFIX` for terminal tools and Rust daemons—connected exclusively over `127.0.0.1`.

```mermaid
flowchart LR
  UI["Android Host\n(WebViewHost, AndroidBridge, SidecarAuthProxy)"]
  CORE["Core Server (127.0.0.1:45157)\n(Patched language_server + ld-linux + liblse_compat.so)"]
  GW["System & AI Gateway (127.0.0.1:45160)\n(SystemGatewayServer, LoopbackHttpProxy, CloudCodeHybridProxy, BYOK)"]
  REM["Remote Relay (127.0.0.1:45162)\n(RemoteRelayServer + $rpc Cloud Relay)"]
  BIONIC["Bionic $PREFIX\n(PTY Bash, pkg, Rust tools, optional rish)"]

  UI <-->|"HTTPS / WS (wsTransport=3) + JS Bridge"| CORE
  UI <-->|"HTTP / SSE + Local Auth"| GW
  CORE <-->|"/cloudcode/* Hybrid Proxy"| GW
  CORE -->|"PTY Shell & Commands"| BIONIC
  UI <-->|"Dual-WebView Switcher"| REM
```

### Local Ports & Storage Map

| Endpoint / Path | Owner | Purpose |
| :--- | :--- | :--- |
| `https://127.0.0.1:45157` (`45158` dev) | `language_server` | Main workbench origin & ConnectRPC/WebSocket core (`?wsTransport=3`) |
| `http://127.0.0.1:45160` (`45161` dev) | `SystemGatewayServer` | Device helpers, Loopback DNS HTTP/`CONNECT` proxy (`LoopbackHttpProxy`), OpenAI/Anthropic/GenAI translation, & `/cloudcode/*` hybrid proxy |
| `http://127.0.0.1:45162` | `RemoteRelayServer` | Multiplexed WebSocket bridge for the isolated Remote Desktop WebView |
| `<app-files>/usr` (`$PREFIX`) | `EnvInstaller` | Self-contained Bionic Linux userland (`bash`, `pkg`, Rust binaries) |
| `<app-files>/.gemini/` & `SharedPreferences` | `GoogleAccountManager`, `AiProfileStore` | On-device `0600` OAuth vault (`agy-google-accounts.json`) & BYOK vault (`agy_ai_models_prefs`) |
| `/storage/emulated/0/` | User workspace | Default project folder (shared storage mounted `noexec` by Android) |

### Feature Mechanisms

#### 1. Native Core, Dual Userland & ARMv8.0-A Emulation
- **Direct Bionic + glibc Execution (No PRoot, No Root):** The official Linux ARM64 `language_server` (`v2.38.0`, Go `go1.28-20261102-RC01`) runs directly via a bundled `ld-linux-aarch64.so.1` + glibc runtime in `modules/core/glibc/`, while interactive shells (`bash`, `git`, `python`, `nodejs`) link against Android Bionic in `$PREFIX`. Keeping `liblse_compat.so` scoped to the glibc preload prevents cross-libc conflicts.
- **ARMv8.0-A Instruction Emulation (`liblse_compat.so`):** Traps `SIGILL` for ARMv8.1+ `FEAT_LSE` atomics, `RDM`, `DotProd`, `LRCPC`, and `FCMA` instructions and emulates them in userspace so older ARMv8.0-A SoCs (e.g., Cortex-A53, Snapdragon 680/685) run without crashing.
- **ELF Binary Patches & SHA-256 Verification:** On build, `modules/patches/pipeline.py` runs 11 binary patch modules using Go `pclntab` + PIE `.text` CRT offset resolution (`resolve_text_start` via `pcHeader.textStart`/`.rela.dyn`) to adapt the binary for Android's seccomp filter (including Android 10 `pidfd_open` `SIGSYS` fallback `#2`), Bionic filesystem paths, in-process command execution, and plugin CLI proxy propagation. At install time, every runtime file is verified against `manifest.json` using streaming SHA-256 (`libagy_native.so`).
- **Foreground Lifecycle Persistence:** `CoreServerService` holds `PARTIAL_WAKE_LOCK` + `WIFI_MODE_FULL_LOW_LATENCY` so tasks continue when the screen turns off. A pinned ongoing notification provides a **Stop** button (`ACTION_STOP_APP`) that cleanly shuts down the core, HTTP gateway, wake locks, and `agy-daemon`.

<details>
<summary><strong>ELF Binary Patch Modules (<code>modules/patches/groups/</code>)</strong></summary>

| Group | Module | Mechanism |
| :--- | :--- | :--- |
| `gates/` | `cli_gate.py` | Bypasses CLI gate checks (`ldrb w1, [x0, #8]` ➔ `mov w1, #1`) |
| `gates/` | `enterprise_auth.py` | Forces `EnterpriseAuthValidator.Validate` gate bit |
| `syscalls/` | `faccessat.py` | Retargets `faccessat2` (`439`) ➔ `faccessat` (`48`) via Go `pclntab` + `resolve_text_start` to avoid Android seccomp traps |
| `syscalls/` | `fchmodat.py` | Retargets `fchmodat2` (`452`) ➔ `fchmodat` (`53`) via Go `pclntab` + `resolve_text_start` |
| `syscalls/` | `pidfd.py` | Replaces `BL` after `MOVZ X0, #434` in `internal/syscall/unix.PidFDOpen` with `MOVZ X2, #38` (`ENOSYS`) so `os.checkPidfd` cleanly falls back on Android 10 seccomp (#2) |
| `sigill/` | `sigill_handler.py` | Skips Go `rt_sigaction` for `SIGILL` (`4`) so `liblse_compat.so` keeps its emulator handler |
| `resolv/` | `resolv_redirect.py` | Rewrites `/etc/resolv.conf` to relative `etc//resolv.conf` in-place |
| `failfast/` | `crash_suppressor.py` | Skips ARMv8.1+ preinit CPU feature gate and rewrites preinit `ldaddal` inside `PT_LOAD` `PF_X` |
| `pty_shell/` | `pty_shell.py` | Rewrites `/bin/bash` ➔ `/bin///sh` for Android PTY shell fallback (`$SHELL` ➔ `$PREFIX/bin/bash` ➔ `/system/bin/sh`) |
| `pty_shell/` | `nosandbox.py` | Sets `exebox.newBox` `NoSandbox=true` and `isSandboxEnabled=false` so commands run without user namespaces |
| `pty_shell/` | `plugin_cli.py` | Rewrites `os.executable` `/proc/self/exe` ➔ `runtime/agy-ex` (14B) and patches `plugincli.ignoreCommandProxy` ➔ `RET` so plugin CLIs preserve loopback proxy env vars |

</details>

#### 2. Multi-Provider BYOK Gateway, Hybrid Coexistence & Hybrid Orchestrator
- **No Google Login Required (`v2.38.0` / `v2.38.1`):** With no Google OAuth token on disk, `language_server` still boots in local **Enterprise Gateway** mode (`AiModelManager.applyEnvironment` / `syncSettingsFileLocked`) and advertises a `byok-setup-required` placeholder model, so the app is reachable and usable before any Google sign-in. The welcome screen offers a single **Without Account** button, and the Google Accounts sheet offers **Use BYOK Only** to disconnect Google login (accounts stay in the vault); the AI Models sheet offers **Sign in with Google** to switch back to Google/Hybrid mode. Chat requests without a key return a setup hint pointing at **Settings ➔ Account ➔ AI Models & API Keys**.
- **10 Built-In Provider Types:** Supports **Gemini API**, **OpenRouter**, **OpenAI**, **Anthropic Claude**, **Custom Anthropic** (`/v1/messages` relays such as LiteLLM, Bedrock Gateway, Zhipu GLM, MiniMax), **DeepSeek**, **Groq Cloud**, **xAI (Grok)**, **Mistral / Codestral**, and **Custom / Local** (Ollama, vLLM, LiteLLM, Together, Fireworks, etc.).
- **Local Wire Translation (`GeminiWireTranslator`):** `SystemGatewayServer` (`127.0.0.1:45160`) exposes `/v1/chat/completions`, `/v1/messages`, and `/v1beta/...` and translates streaming SSE responses and tool calls between Gemini, OpenAI, and Anthropic wire protocols.
- **Multi-Profile Auto-Failover (`AiProfileStore`, `AiProfileHealth`):** Profiles are ordered by priority and tracked in `profile_health_v1`. On rate-limit, quota exhaustion, or auth errors, `AiModelManager` strictly excludes failing profiles using reset-time parsing and cooldowns, automatically failing over to the next healthy profile with sticky promotion.
- **Hybrid Coexistence & Effort Discovery (`v2.38.0`, `CloudCodeHybridProxy`):** Local `/cloudcode/*` proxy routing injects enabled BYOK models onto stable slots `1500..1649` (`byok_slot_map_v1`) alongside Google Account models—meaning both appear simultaneously in the Model Picker without restarting `language_server`—and synchronously discovers effort capabilities from `/models`.
- **Hybrid Orchestrator (`v2.38.0`, `agy_hybrid_orchestrator_v1`):** Exposes synthetic slot `1650` (`gemini-pro-orchestrator-hybrid`) and an **Orchestrator** ON/OFF toggle that unlocks **Google Account ⇄ Custom API Key** Planner/Executor pairing on any plan (including Starter/Pro plans without native Orchestrator), complete with a composer `Hybrid` pill and `< Orchestrator` role badges. In **No-Google-Login BYOK mode** the local gateway advertises the same synthetic orchestrator id (`shouldAdvertiseByokOrchestrator`) and routes it to the active profile's first enabled model, so the Orchestrator submenu and its `Hybrid <Planner> → <Executor>` rows stay usable without a Google account.

#### 3. Multi-Account Google OAuth & Live Quota
- **Non-Destructive Multi-Account Vault:** Signs in through Chrome Custom Tabs (`prompt=select_account`) via `antigravity://` deep links and stores tokens in `<filesDir>/.gemini/agy-google-accounts.json` with `0600` permissions (`GoogleAccountManager`, `GoogleAccountPool`).
- **Manual Seamless Switching:** Unlike destructive logout/login flows, switching accounts updates the active OAuth token and `cloudaicompanionProject` dynamically inside `CloudCodeHybridProxy`—taking effect immediately without restarting `language_server` or revoking refresh tokens.
- **Isolated Quota Tracking:** Displays per-model **Weekly** and **5-Hour** remaining quota windows inside the **Google Accounts** sheet.

#### 4. Native Remote Desktop Workspace
- **Dual-WebView Switcher:** `RemoteDesktopManager` and `RemoteSessionHost` maintain an isolated Desktop WebView alongside the local Android workspace, bridged over `127.0.0.1:45162` (`RemoteRelayServer`) using multiplexed RFC 6455 WebSockets (`MessagePortTransport`) and the `$rpc` cloud relay (`ListInstances`, `ProxyCommand`, `StreamProxyCommand`).
- **Auto-Refresh & Offline Recovery:** `RemoteAuthClient` resolves tokens via `GetHubOAuthAccessToken` (`X-Codeium-Hub-Auth-Secret`) + `OAuthTokenStore` refresh fallback so sessions survive restarts, and runs pre-flight reachability checks to show a recovery overlay when the host computer is offline.

#### 5. Bionic Terminal, `pkg`, Native Rust Tools & Optional Shizuku
- **Termux-Compatible Userland:** `$PREFIX` ships a full PTY `bash` shell (`xterm-256color`) and a pure Bash/AWK `pkg` package manager (`pkg update`, `pkg install`, `pkg search`, `pkg remove`, `pkg selftest`). `EnvInstaller` and `agy-fix-paths` rewrite hardcoded Termux prefixes, shebangs, and symlinks automatically.
- **Zero-Dependency Rust Runtime (`rust/`):** Five ARMv8.0-A (`-lse`) crates compiled directly against Bionic replace legacy Python/Bash scripts:

| Binary / Library | Purpose |
| :--- | :--- |
| `agy-daemon` | Background scheduler supporting `--delay`, `--interval`, `--cron`, `--watch-file`, `--battery-below`, `--github-pr`, and webhook triggers (< 3 MB RSS, 0% idle CPU) |
| `agy-notify` | Post, list, or cancel Android status-bar notifications from the terminal |
| `agy-fix-paths` | Single-pass recursive `$PREFIX` path & shebang rewriter |
| `agy-upgrade` | State backup/restore and in-place upgrade helper with tar path-traversal checks |
| `libagy_native.so` | JNI accelerator (`sha256`, `/proc` orphan core cleanup, env tree prep, log redaction, remote URL helpers, extensible `nativeDispatch`) with Java fallbacks |

- **Optional Shizuku (`rish`):** When [Shizuku](https://shizuku.rikka.app/) is active, `rish -c "<cmd>"` provides an elevated `uid=2000` ADB shell (`pm`, `am`, `logcat`, `dumpsys`, `/storage/emulated/0/Android/data`). `SystemGatewayServer` also exposes `notify`, `open_url`, `wakelock`, `clipboard`, `vibrate`, `toast`, `system_info`, and `exec` to the agent.

#### 6. Mobile Workbench, Sidecar & Loopback DNS Proxies, Catalogue & Voice
- **Mobile UI & Portrait Desktop Mode:** Custom modals use native Antigravity CSS tokens (`--primary`, `--card`, `--text-sm`, `--text-xs`). Sheets support swipe-down dismissal, 2-level grouped `< Model Name` pickers, and a responsive portrait **Desktop Mode** (`Settings ➔ Appearance`). Composer `+` menus coordinate focus with the soft keyboard (IME), and `openLocalFile` supports opening files and installing APKs `> 20 MB`.
- **Loopback CSP & `SidecarAuthProxy`:** Allows `http://localhost:*` and `http://127.0.0.1:*` iframes/connections in CSP. `SidecarAuthProxy` captures `?token=` and `Set-Cookie` per sidecar port and forwards them on subresources/SSE so local UI plugins (Swarm, Device Hub, Compose Preview) work without Chromium cross-site `SameSite=Strict` 401 drops.
- **Loopback DNS Proxy & Plugin CLI Support (`v2.38.1`):** `SystemGatewayServer` embeds pure-Java `LoopbackHttpProxy` (HTTP forward & `CONNECT` tunnel using Android native `InetAddress` DNS with `400` host/port validation and `403` self-loop protection), and `CoreEnvironment` exports `HTTP_PROXY`/`HTTPS_PROXY`/`NO_PROXY` (+ lowercase) so static Go plugin CLIs (e.g. `gdrive`) resolve external hosts cleanly. `CoreInstaller` creates `runtime/bin/agy-core` (`0755`) and the atomic `runtime/agy-ex` symlink paired with `plugin_cli.py`, while `ShellBridgeInstaller` (`BRIDGE_FORMAT=5`) keeps `$ANTIGRAVITY_PLUGIN_SHIM_DIR` and `$ANTIGRAVITY_APP_DATA_DIR/bin` ahead in `PATH`.
- **Skills & Plugins Catalogue (`CatalogueManager`):** Bundles **10 plugins** and **23 skills** with path-traversal-guarded extraction and automatic `rtk` ARM64 binary setup, bi-directionally synced with **Customizations ➔ Installed**.
- **Voice Mode:** Combines streaming Android `SpeechRecognizer` (or 16 kHz PCM WebAudio capture routed to Gemini Audio / Groq Whisper / OpenAI Whisper) with native Android `TextToSpeech`.

#### 7. Privacy, Loopback Isolation & Supply-Chain Security
- **Loopback-Only Binding & Gateway Auth:** Core (`45157`), Gateway (`45160`), and Remote Relay (`45162`) bind strictly to `127.0.0.1`. `/gateway*` requires a per-boot `0600` `logs/gateway.token` (`X-Agy-Gateway-Token`) and blocks cross-origin browser requests; `LoopbackHttpProxy` enforces SSRF checks across every resolved IP.
- **Token-Gated Bridge, Env CSRF & Redacted Logs:** `AndroidBridge` authenticates mutating calls using constant-time `MessageDigest.isEqual` checks, core CSRF tokens pass via `ANTIGRAVITY_SERVER_CSRF_TOKEN` (never exposed in `/proc/<pid>/cmdline`), and `LogRedactor` / `libagy_native.so` scrub secrets before writing diagnostic logs.
- **Local Credential Vaults & Release Provenance:** BYOK keys stay in Android `SharedPreferences` (`agy_ai_models_prefs`, never `localStorage`), Google OAuth tokens stay in `0600` private storage (`agy-google-accounts.json`), and official releases (`v2.38.3+`) are signed with the RSA-4096 production key and attested via GitHub SLSA provenance (`gh attestation verify`). See [`SECURITY.md`](SECURITY.md) for reporting vulnerabilities and full security controls.

---

## Usage Guide

### 1. Install & First Launch
1. Download `antigravity-vX.Y.Z-arm64.apk` and `SHA256SUMS.txt` from [GitHub Releases](https://github.com/Comzvy/antigravity-arm64-android/releases/latest) and verify with `sha256sum -c SHA256SUMS.txt`.
2. Install the APK (enable *Install unknown apps* if prompted). First launch extracts `$PREFIX` and verifies the core SHA-256 manifest.
3. Grant **All Files Access** so the agent and terminal can work in `/storage/emulated/0/` (grant **Microphone** for Voice Mode and **Camera** for Remote QR scanning if needed).
4. **No Google login required:** the core starts in local BYOK Gateway mode, so you can tap **Without Account** on the welcome screen and add a key in **Settings ➔ Account ➔ AI Models & API Keys**. Google sign-in is optional — only needed for Google-account models or **Hybrid** mode (**Use BYOK Only** and **Sign in with Google** switch between them at any time).


### 2. Terminal, `pkg` & Shared Storage (`noexec`)
Open the built-in terminal and bootstrap common CLI tools:

```bash
pkg update && pkg install git python nodejs bash
```

If you install global Node or Python packages, rewrite hardcoded shebangs once:

```bash
agy-fix-paths
```

> [!TIP]
> **Running scripts in `/storage/emulated/0/`:** Android mounts shared storage with `noexec`, so `./script.sh` fails with `Permission denied`. Always invoke scripts via their interpreter (`bash script.sh` or `python script.py`), and keep native compiled binaries inside `$PREFIX/bin` or `$HOME/`.
>
> For git repositories on shared storage, configure safe directory once:
> ```bash
> export GIT_CONFIG_NOSYSTEM=1
> git config --global --add safe.directory "$(pwd)"
> ```

### 3. Configuring BYOK Keys, Failover & Hybrid Orchestrator
1. Open **Settings ➔ Models & Usage** (or **Account**) ➔ **AI Models & API Keys**, or tap **Without Account** on the welcome screen (or **Use API Key** on inline sign-in prompts).
2. In **Edit Profile**, choose a provider preset (e.g., Gemini API, OpenRouter, Anthropic, Custom Anthropic, or Local Ollama), enter your API key/Base URL, and tap **Test Connection** to verify reachability and discover supported models.
3. In **Profiles**, enable multiple profiles and drag/order them by priority. When a profile hits quota limits or errors, Antigravity automatically fails over to the next healthy profile.
4. Open the **Orchestrator** tab to enable **Hybrid Orchestrator**, pick any combination of **Google Account** and **Custom API Key** models for **Planner** and **Executor**, and inspect the live `Hybrid` pill in the composer.

### 4. Managing Multiple Google Accounts
1. Open **Settings ➔ Account ➔ Google Accounts** (or tap **Saved Accounts** on the sign-in screen).
2. Tap **+ Add Account** to sign in with an additional Google account via Chrome Custom Tabs.
3. Inspect each account's isolated **Weekly** and **5-Hour** quota bars, and tap an account to switch immediately without restarting the core server.

### 5. Pairing Remote Desktop
1. Start Antigravity on your computer and open its Remote Control pairing QR code or link.
2. On Android, open **Settings ➔ Remote** (or **Settings ➔ Application ➔ Open Remote**).
3. Scan the QR code with your camera or paste the link, then use the **Android ⇄ Desktop** switcher to jump between local mobile projects and your desktop workspace.

### 6. Installing Skills & Plugins
1. Open **Settings ➔ Skills & Plugins** (or type `/customizations` in chat to browse Marketplace).
2. Install any of the **10 plugins** or **23 skills** with one tap.
3. Manage or uninstall extensions anytime from the **Installed** tab (bi-directionally synced).

### 7. Background Tasks (`agy-daemon`) & Notifications (`agy-notify`)
Schedule persistent jobs that run under the foreground service even when the screen is off:

```bash
# Check daemon status
agy-daemon status

# Schedule a recurring cron shell job
agy-daemon task add --name "Nightly Clean" --cron "0 3 * * *" --command "rm -rf ~/.gemini/tmp/*"

# Schedule a delayed AI prompt
agy-daemon task add --name "Review Code" --delay 30m --prompt "Check test results and summarize changes"

# Watch a file or monitor battery level
agy-daemon task add --name "Battery Alert" --battery-below 15 --command "agy-notify post -t 'Low Battery' -m 'Save your work'"

# List or inspect scheduled tasks, and manage notifications
agy-daemon task list
agy-notify cancel -t "Battery Alert"

# Back up / restore agent brain, skills, configs, and pkg manifests across clean installs
agy-upgrade backup                   # or: agy-upgrade backup --exclude-secrets
agy-upgrade restore
```

### 8. Voice Mode, Mobile Controls & Optional Shizuku
- **Voice Input & TTS:** Tap the microphone button in the composer to dictate via Android `SpeechRecognizer` or cloud transcription.
- **Touch & Layout Shortcuts:** Long-press any project folder to open **Project Settings**. Toggle **Desktop Mode** under **Settings ➔ Appearance**. Use swipe-down gestures or the Android hardware **Back** button to dismiss sheets cleanly.
- **Clean Shutdown:** Tap **Stop** on the persistent Android notification to stop the core server, gateway, wake locks, and `agy-daemon` cleanly.
- **Shizuku (`rish`):** Start the [Shizuku](https://shizuku.rikka.app/) app on your device, then run `rish -c "pm list packages -3"` or `rish -c "logcat -d -t 100"` from the built-in terminal.

<details>
<summary><strong>Troubleshooting & Upgrades</strong></summary>

- **Upgrading without losing data:** Releases `v2.38.3+` install directly over earlier `v2.38.3+` installs while preserving data. If upgrading from `<= v2.38.2` (legacy debug keystore), run `agy-upgrade backup`, uninstall the old app once, install `v2.38.3+`, and run `agy-upgrade restore`.
- **`Permission denied` running a script in `/storage/emulated/0/`:** Caused by Android's `noexec` mount flag on shared storage. Run `bash your_script.sh` or `python your_script.py` instead of `./your_script.sh`.
- **`rish: Server is not running`:** Open the Shizuku app and ensure its service is running and authorized for Antigravity (`com.agy`).
- **Remote Desktop shows offline recovery:** Verify the desktop Antigravity host is awake and connected to the internet, then tap retry on the recovery overlay.

</details>

---

## Build from Source

Requires Java 17, Python 3.11+, Rust (`aarch64-linux-android`), Android NDK `r26d`, and Android SDK build tools (`aapt`, `zipalign`, `apksigner`) — see [`.github/workflows/build-and-release.yml`](.github/workflows/build-and-release.yml) for the exact CI setup.

```bash
bash build.sh                              # Production APK -> dist/antigravity.apk (com.agy, port 45157)
                                           # CI names release assets antigravity-v<APP_VERSION_NAME>-arm64.apk
bash build.sh --dev                        # Dev APK -> dist/antigravity-dev.apk (com.agy.dev, port 45158)

bash test_all_modules.sh                   # Full modular & live core test suite
cargo test --manifest-path rust/Cargo.toml # Rust unit tests
```

---

## Project Structure

| Directory | Purpose | Module Docs |
| :--- | :--- | :--- |
| [`.github/`](.github/) | CI/CD workflow, Dependabot, issue & PR templates, and release-notes generator | [`release_notes.sh`](.github/scripts/release_notes.sh) · [`SECURITY.md`](SECURITY.md) · [`CONTRIBUTING.md`](CONTRIBUTING.md) |
| [`app/`](app/) | Android host — `WebViewHost`, `AndroidBridge`, `SidecarAuthProxy`, AI router, `CloudCodeHybridProxy`, `GoogleAccountManager`, Remote Desktop, `CatalogueManager`, foreground service | [`app/README.md`](app/README.md) |
| [`web/`](web/) | Workbench bundle, `patch_main.py`, and modular UI patches (`ai_models_menu`, `google_accounts`, `remote_desktop`, `catalogue`, `voice_input`, `web_optimizations`) | [`web/README.md`](web/README.md) |
| [`modules/`](modules/) | APK builder, core runtime packager, ELF binary patch pipeline, I/O & env tests, standalone runner | [`patches`](modules/patches/README.md) · [`core`](modules/core/README.md) · [`builder`](modules/builder/README.md) · [`env`](modules/env/README.md) · [`io`](modules/io/README.md) · [`runner`](modules/runner/README.md) |
| [`env/`](env/) | Bionic userspace bootstrap, `pkg` package manager, overlay scripts, and `liblse_compat.so` | [`env/README.md`](env/README.md) |
| [`rust/`](rust/) | Zero-dependency ARMv8.0-A Rust binaries (`agy-daemon`, `agy-notify`, `agy-fix-paths`, `agy-upgrade`) and `libagy_native.so` JNI | [`rust/README.md`](rust/README.md) |
| [`config/`](config/) | Single source of truth for versions (`app.env`) and bundled agent rules (`AGENTS.md`) | [`config/app.env`](config/app.env) |
| [`docs/`](docs/) | Logo, hero screenshots, and architecture specs | [`docs/assets/`](docs/assets/) · [`LICENSES/`](LICENSES/) |

---

## License and Notices

- **Repository Code ([`LICENSE`](LICENSE) / [`NOTICE`](NOTICE)):** Original source code, build scripts, ELF/web patchers, Rust runtime utilities, and documentation created in this repository (`app/`, `modules/`, `web/src/`, `web/patch_main.py`, `rust/`, `env/`, `config/`, `.github/`) are licensed under the **Apache License, Version 2.0**.
- **Upstream Antigravity Core & Web Assets (Not Apache-2.0):** The upstream Linux ARM64 `language_server` binary and Google's upstream web workbench assets (`web/main.js`, upstream workbench CSS, and notification audio) are **proprietary components provided by Google LLC** and are **not** licensed under Apache-2.0; they remain governed by Google's applicable Terms of Service and software terms.
- **Third-Party Open-Source Components Bundled in the Repository / at Runtime ([`LICENSES/`](LICENSES/) · [`NOTICE`](NOTICE)):**

| Component | Location / Version | License |
| :--- | :--- | :--- |
| **GNU C Library (`glibc`)** | `modules/core/glibc/` (`ld-linux-aarch64.so.1`, `libc.so.6`, etc.; GNU libc `2.44-0`, compiled with GCC `16.1.0`) | [**LGPL-2.1+**](LICENSES/LGPL-2.1-or-later.txt) (dynamically linked; written source offer in [`NOTICE`](NOTICE)) |
| **GCC Runtime (`libgcc_s.so.1`)** | `modules/core/glibc/libgcc_s.so.1` (GCC `14.2.1 20250228`) | [**GPL-3.0+**](LICENSES/GPL-3.0-or-later.txt) with [**GCC Exception 3.1**](LICENSES/GCC-exception-3.1.txt) |
| **Termux Bootstrap & `libtermux-exec.so`** | `termux/termux-packages` `bootstrap-aarch64.zip`, `env/packages/`, `env/overlay/lib/libtermux-exec.so` | Upstream open-source licenses (GPL-2.0/3.0, [**Apache-2.0**](LICENSE), [**MIT**](LICENSES/MIT.txt), BSD; `termux-exec` is Apache-2.0) |
| **Shizuku (`rish` / `rish_shizuku.dex`)** | RikkaApps/Shizuku (optional elevated shell integration) | [**Apache-2.0**](LICENSE) |
| **CA Root Certificates** | `modules/core/certs/ca-certificates.crt` (Mozilla NSS `certdata.txt`, 2026-08-13) | [**MPL-2.0**](LICENSES/MPL-2.0.txt) |
| **PrismJS** | `web/prism_bundle.js`, `web/prism/components/*`, Prism syntax palettes in `web/jetbox.css` | [**MIT**](LICENSES/MIT.txt) |
| **Mozilla PDF.js** | `web/workers/pdf.min.mjs`, `web/workers/pdf.worker.mjs` (`v5.3.93`) | [**Apache-2.0**](LICENSE) |
| **Shiki & Google Closure Library** | `web/workers/shiki_worker.js` | [**MIT**](LICENSES/MIT.txt) / [**Apache-2.0**](LICENSE) |
| **ReactTooltip** | `web/jetbox.css` | [**MIT**](LICENSES/MIT.txt) |
| **Tailwind CSS** | `web/compiled_tailwind.css` (`v4.2.2`) | [**MIT**](LICENSES/MIT.txt) |
| **Symbols Icon Theme** | `web/symbols-icons/*` (`symbol-icon-theme.json`, SVG icons) | [**MIT**](LICENSES/MIT.txt) |
| **Catalogue Skills & Plugins** | Installed on demand via **Skills & Plugins Catalogue** | Respective upstream repository licenses |

- **Disclaimer:** This is an independent, unofficial community port and is not affiliated with, endorsed by, or sponsored by Google LLC or any third-party AI provider. All trademarks belong to their respective owners. When using BYOK API keys or Google OAuth, you are responsible for complying with each provider's Terms of Service.

---

<p align="center">
  <sub>Maintained by <a href="https://github.com/Comzvy">Comzvy</a> · Port code licensed under <a href="LICENSE">Apache-2.0</a> · See <a href="NOTICE">NOTICE</a> for third-party attributions</sub>
</p>
