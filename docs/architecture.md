# Architecture & Technical Internals

[README](../README.md) · [Usage Guide](usage.md) · [Docs Index](README.md) · [Security Policy](../.github/SECURITY.md)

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

## Local Ports & Storage Map

| Endpoint / Path | Owner | Purpose |
| :--- | :--- | :--- |
| `https://127.0.0.1:45157` (`45158` dev) | `language_server` | Main workbench origin & ConnectRPC/WebSocket core (`?wsTransport=3`) |
| `http://127.0.0.1:45160` (`45161` dev) | `SystemGatewayServer` | Device helpers, Loopback DNS HTTP/`CONNECT` proxy (`LoopbackHttpProxy`), OpenAI/Anthropic/GenAI translation, & `/cloudcode/*` hybrid proxy |
| `http://127.0.0.1:45162` | `RemoteRelayServer` | Multiplexed WebSocket bridge for the isolated Remote Desktop WebView |
| `<app-files>/usr` (`$PREFIX`) | `EnvInstaller` | Self-contained Bionic Linux userland (`bash`, `pkg`, Rust binaries) |
| `<app-files>/.gemini/` & `SharedPreferences` | `GoogleAccountManager`, `AiProfileStore` | On-device `0600` OAuth vault (`agy-google-accounts.json`) & BYOK vault (`agy_ai_models_prefs`) |
| `/storage/emulated/0/` | User workspace | Default project folder (shared storage mounted `noexec` by Android) |

## Feature Mechanisms

### 1. Native Core, Dual Userland & ARMv8.0-A Emulation

- **Direct Bionic + glibc Execution (No PRoot, No Root):** The official Linux ARM64 `language_server` (`v2.41.1`, Go `go1.28-20261207-RC00`) runs directly via a bundled `ld-linux-aarch64.so.1` + glibc runtime in [`modules/core/glibc/`](../modules/core/README.md) with RAM-adaptive `GOMEMLIMIT` (`768MiB`–`2048MiB`), while interactive shells (`bash`, `git`, `python`, `nodejs`) link against Android Bionic in `$PREFIX`. Keeping `liblse_compat.so` scoped to the glibc preload prevents cross-libc conflicts.
- **ARMv8.0-A Instruction Emulation (`liblse_compat.so`):** Traps `SIGILL` for ARMv8.1+ `FEAT_LSE` atomics, `RDM`, `DotProd`, `LRCPC`, and `FCMA` instructions and emulates them in userspace so older ARMv8.0-A SoCs (e.g., Cortex-A53, Snapdragon 680/685) run without crashing.
- **ELF Binary Patches & SHA-256 Verification:** On build, `modules/patches/pipeline.py` runs 11 binary patch modules (see [`modules/patches/README.md`](../modules/patches/README.md)) using Go `pclntab` + PIE `.text` CRT offset resolution (`resolve_text_start` via `pcHeader.textStart`/`.rela.dyn`) to adapt the binary for Android's seccomp filter (including Android 10 `pidfd_open` `SIGSYS` fallback `#2`), Bionic filesystem paths, in-process command execution, and plugin CLI proxy propagation. At install time, every runtime file is verified against `manifest.json` using streaming SHA-256 (`libagy_native.so`).
- **Lease-Based Lifecycle Persistence & Agent Notifications:** `CoreServerService` uses bounded lease-based `WakeLockHolder` (`acquireLease`/`pulseLease`/`releaseLease`) to hold `PARTIAL_WAKE_LOCK` + `WIFI_MODE_FULL_HIGH_PERF` only during active startup, foreground, AI/proxy/tunnel streaming, Voice Mode, Remote Desktop, or bounded daemon tasks, releasing immediately when idle in background. A monochrome ongoing notification (`ic_stat_antigravity` on muted `IMPORTANCE_DEFAULT` `core_status_channel`) provides a **Stop** button (`ACTION_STOP_APP`) that cleanly shuts down the core, HTTP gateway, wake locks, and `agy-daemon`, while `AgentNotificationManager` delivers desktop-style native Android agent finished/action-required alerts (`agent_alerts_channel` / `agent_alerts_silent_channel`, deterministic per-conversation FNV-1a IDs, tap-to-open `cascadeId`).

<details>
<summary><strong>ELF Binary Patch Modules (<code>modules/patches/groups/</code>)</strong></summary>

| Group | Module | Mechanism |
| :--- | :--- | :--- |
| `gates/` | `cli_gate.py` | Bypasses CLI gate checks (`ldrb w1, [x0, #8]` ➔ `mov w1, #1`) |
| `gates/` | `enterprise_auth.py` | Forces `PersonalAuthValidator.Validate` gate bit |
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

### 2. Multi-Provider BYOK Gateway, Hybrid Coexistence & Hybrid Orchestrator

- **No Google Login Required (`v2.38.0` / `v2.38.1`):** With no Google OAuth token on disk, `language_server` still boots in local **Enterprise Gateway** mode (`AiModelManager.applyEnvironment` / `syncSettingsFileLocked`) and advertises a `byok-setup-required` placeholder model, so the app is reachable and usable before any Google sign-in. The welcome screen offers a single **Without Account** button, and the Google Accounts sheet offers **Use BYOK Only** to disconnect Google login (accounts stay in the vault); the AI Models sheet offers **Sign in with Google** to switch back to Google/Hybrid mode. Chat requests without a key return a setup hint pointing at **Settings ➔ Account ➔ AI Models & API Keys**.
- **10 Built-In Provider Types:** Supports **Gemini API**, **OpenRouter**, **OpenAI**, **Anthropic Claude**, **Custom Anthropic** (`/v1/messages` relays such as LiteLLM, Bedrock Gateway, Zhipu GLM, MiniMax), **DeepSeek**, **Groq Cloud**, **xAI (Grok)**, **Mistral / Codestral**, and **Custom / Local** (Ollama, vLLM, LiteLLM, Together, Fireworks, etc.).
- **Local Wire Translation (`GeminiWireTranslator`):** `SystemGatewayServer` (`127.0.0.1:45160`) exposes `/v1/chat/completions`, `/v1/messages`, and `/v1beta/...` and translates streaming SSE responses and tool calls between Gemini, OpenAI, and Anthropic wire protocols.
- **Multi-Profile Auto-Failover (`AiProfileStore`, `AiProfileHealth`):** Profiles are ordered by priority and tracked in `profile_health_v1`. On rate-limit, quota exhaustion, or auth errors, `AiModelManager` strictly excludes failing profiles using reset-time parsing and cooldowns, automatically failing over to the next healthy profile with sticky promotion.
- **Hybrid Coexistence & Effort Discovery (`v2.38.0`, `CloudCodeHybridProxy`):** Local `/cloudcode/*` proxy routing injects enabled BYOK models onto stable slots `1500..1649` (`byok_slot_map_v1`) alongside Google Account models—meaning both appear simultaneously in the Model Picker without restarting `language_server`—and synchronously discovers effort capabilities from `/models`.
- **Hybrid Orchestrator (`v2.38.0`, `agy_hybrid_orchestrator_v1`):** Exposes synthetic slot `1650` (`gemini-pro-orchestrator-hybrid`) and an **Orchestrator** ON/OFF toggle that unlocks **Google Account ⇄ Custom API Key** Planner/Executor pairing on any plan (including Starter/Pro plans without native Orchestrator), complete with a composer `Hybrid` pill and `< Orchestrator` role badges. In **No-Google-Login BYOK mode** the local gateway advertises the same synthetic orchestrator id (`shouldAdvertiseByokOrchestrator`) and routes it to the active profile's first enabled model, so the Orchestrator submenu and its `Hybrid <Planner> → <Executor>` rows stay usable without a Google account.
- **On-Device Local Hugging Face GGUF Runtime (`v2.40.1+`, `com.agy.ai.local.*`):** Supervises `$PREFIX/bin/llama-server` (`127.0.0.1:45172`) with curated + live HF Hub GGUF search, resumable `.part` downloads with GGUF magic validation and redacted `0600` `hfToken` storage (`~/.gemini/config/local_llm_config.json`), `--version` linker self-healing, `CloudCodeHybridProxy` request guards, and idle auto-unload.
- **Cloud Remote Guard, Context Usage & Desktop Companion Proxy (`v2.39.0`):** Disables BYOK (`M1500..M1649`) and synthetic Hybrid Orchestrator rows on Cloud Remote (`remote-agent`) with a `Local / Desktop only` badge + auto-fallback while keeping Local and Paired Remote Desktop enabled; synthesizes fallback `usageMetadata` in `GeminiWireTranslator` for BYOK upstreams that omit token counts; and supports encrypted `agy-byok-bundle-v1` (`PBKDF2-SHA256` + `AES-256-GCM`) export/import for the zero-dependency Node.js Desktop Companion Hybrid BYOK Proxy ([`tools/desktop-byok-proxy/`](../tools/desktop-byok-proxy/README.md)).

### 3. Multi-Account Google OAuth & Live Quota

- **Non-Destructive Multi-Account Vault:** Signs in through Chrome Custom Tabs (`prompt=select_account`) via `antigravity://` deep links and stores tokens in `<filesDir>/.gemini/agy-google-accounts.json` with `0600` permissions (`GoogleAccountManager`, `GoogleAccountPool`). Entering local BYOK mode remembers the active account (`previousAccountId`), and switching back to Google via **Sign in with Google** resumes the saved active/previous account directly (writing the unified token plus the required empty `jetski-standalone-oauth-token-unified-session` companion flag) rather than forcing a fresh OAuth login.
- **Manual Seamless Switching:** Unlike destructive logout/login flows, switching accounts updates the active OAuth token and `cloudaicompanionProject` dynamically inside `CloudCodeHybridProxy`—taking effect immediately without restarting `language_server` or revoking refresh tokens.
- **Isolated Quota Tracking:** Displays per-model **Weekly** and **5-Hour** remaining quota windows inside the **Google Accounts** sheet.

### 4. Native Remote Desktop Workspace

- **Dual-WebView Switcher:** `RemoteDesktopManager` and `RemoteSessionHost` maintain an isolated Desktop WebView alongside the local Android workspace, bridged over `127.0.0.1:45162` (`RemoteRelayServer`) using multiplexed RFC 6455 WebSockets (`MessagePortTransport`) and the `$rpc` cloud relay (`ListInstances`, `ProxyCommand`, `StreamProxyCommand`).
- **Auto-Refresh & Offline Recovery:** `RemoteAuthClient` resolves tokens via `GetHubOAuthAccessToken` (`X-Codeium-Hub-Auth-Secret`) + `OAuthTokenStore` refresh fallback so sessions survive restarts, and runs pre-flight reachability checks to show a recovery overlay when the host computer is offline.
- **Zero-Setup Android BYOK Bridge (`v2.40.0`, `RemoteByokCoordinator`, `RemoteByokLanServer`):** Bridges Android BYOK profiles directly into a paired Remote Desktop session via two modes: **Mode A (`loopback`, any network/5G)** pushes bundled zero-dependency Node.js `assets/remote/byok-proxy.mjs` (`127.0.0.1:45169`, live-reloading `0600`/`icacls` `config.json`) over Remote Control and switches `SetCloudCodeURL` at runtime; **Mode B (`lan`, zero Desktop files)** starts an ephemeral `0.0.0.0:0` server gated by a per-session 64-hex constant-time path token (prioritizing Tailscale/CGNAT `100.64.0.0/10` and Wi-Fi/Hotspot RFC1918 while excluding cellular interfaces) backed by `CloudCodeHybridProxy` (`strictOAuthPassthrough = true`). Always resets Desktop `SetCloudCodeURL` back to `https://daily-cloudcode-pa.googleapis.com` on disable/disconnect/teardown.

### 5. Bionic Terminal, `pkg`, Native Rust Tools & Optional Shizuku

- **Termux-Compatible Userland:** `$PREFIX` ships a full PTY `bash` shell (`xterm-256color`) and a pure Bash/AWK `pkg` package manager (`pkg update`, `pkg install`, `pkg search`, `pkg remove`, `pkg selftest`). `EnvInstaller` and `agy-fix-paths` rewrite hardcoded Termux prefixes, shebangs, and symlinks automatically (see [`env/README.md`](../env/README.md)).
- **Zero-Dependency Rust Runtime ([`rust/`](../rust/README.md)):** Five ARMv8.0-A (`-lse`) crates compiled directly against Bionic replace legacy Python/Bash scripts:

| Binary / Library | Purpose |
| :--- | :--- |
| `agy-daemon` | Event-driven Linux `poll(2)` + `inotify` + `pipe2` self-pipe background scheduler supporting `--delay`, `--interval`, `--cron`, `--watch-file`, `--battery-below`, `--github-pr`, and webhook triggers (< 3 MB RSS, 0% idle CPU / 0 idle wakeups) |
| `agy-notify` | Post, list, or cancel Android status-bar notifications from the terminal |
| `agy-fix-paths` | Single-pass recursive `$PREFIX` path & shebang rewriter |
| `agy-upgrade` | State backup/restore and in-place upgrade helper with tar path-traversal checks |
| `libagy_native.so` | JNI accelerator (`sha256`, `/proc` orphan core cleanup, env tree prep, log redaction, remote URL helpers, extensible `nativeDispatch`) with Java fallbacks |

- **Optional Shizuku (`rish`):** When [Shizuku](https://shizuku.rikka.app/) is active, `rish -c "<cmd>"` provides an elevated `uid=2000` ADB shell (`pm`, `am`, `logcat`, `dumpsys`, `/storage/emulated/0/Android/data`). `SystemGatewayServer` also exposes `notify`, `open_url`, `wakelock`, `clipboard`, `vibrate`, `toast`, `system_info`, and `exec` to the agent.

### 6. Mobile Workbench, Sidecar & Loopback DNS Proxies, Catalogue & Voice

- **Mobile UI, Asset Versioning, Terminal & Media Zoom:** Custom modals use native Antigravity CSS tokens (`--primary`, `--card`, `--text-sm`, `--text-xs`), while `AppHtmlInjector` + `LocalAssetServer` append deterministic `?v=<versionCode>-<hash>` URL versioning with `Cache-Control: public, max-age=31536000, immutable`, `ETag`, and loopback-scoped CORS (`https://127.0.0.1:<port>`) headers on `shouldInterceptRequest` static assets (keeping HTML/unversioned paths `no-store`; note that intercepted `WebResourceResponse` streams bypass Chromium's `net::HttpCache`/V8 disk bytecode store), and `dom-scheduler.js` consolidates 5 patch `MutationObserver`s into one streaming-aware scheduler. Sheets support swipe-down dismissal, 2-level grouped `< Model Name` pickers (`touch_model_menu`), responsive portrait **Desktop Mode** (`Settings ➔ Appearance`), mobile terminal toolbar/touch scroll/native in-place selection with floating Copy/Paste pill, Android ActionMode Paste (`AgyWebView` + `TerminalActionMode`), and `termux-clipboard-{get,set}` (`terminal_mobile`), pinch/wheel zoom & pan + lightbox with long-press suppression for images and Mermaid diagrams (`media_zoom`), desktop-style native agent notifications (`agent_notifications`), Context & Quota indicator (`context_indicator`), composer `+` IME focus coordination, and `openLocalFile` for files/APKs `> 20 MB`.
- **Loopback CSP & `SidecarAuthProxy`:** Allows `http://localhost:*` and `http://127.0.0.1:*` iframes/connections in CSP. `SidecarAuthProxy` captures `?token=` and `Set-Cookie` per sidecar port and forwards them on subresources/SSE so local UI plugins (Swarm, Device Hub, Compose Preview) work without Chromium cross-site `SameSite=Strict` 401 drops.
- **Loopback DNS Proxy & Plugin CLI Support (`v2.38.1`):** `SystemGatewayServer` embeds pure-Java `LoopbackHttpProxy` (HTTP forward & `CONNECT` tunnel using Android native `InetAddress` DNS with `400` host/port validation and `403` self-loop protection), and `CoreEnvironment` exports `HTTP_PROXY`/`HTTPS_PROXY`/`NO_PROXY` (+ lowercase) so static Go plugin CLIs (e.g. `gdrive`) resolve external hosts cleanly. `CoreInstaller` creates `runtime/bin/agy-core` (`0755`) and the atomic `runtime/agy-ex` symlink paired with `plugin_cli.py`, while `ShellBridgeInstaller` (`BRIDGE_FORMAT=5`) keeps `$ANTIGRAVITY_PLUGIN_SHIM_DIR` and `$ANTIGRAVITY_APP_DATA_DIR/bin` ahead in `PATH`.
- **Skills, Plugins & MCP Catalogue (`CatalogueManager`, `McpConfigManager`):** 4-tab (`Installed`, `Plugins`, `Skills`, `MCP`) Catalogue bundling **18 non-Marketplace plugins**, **48 curated skills**, and **29 Android-ARM64-safe MCP servers** with 15-category automatic detection, path-traversal-guarded extraction, automatic `rtk` ARM64 binary setup, atomic `0600` secret-redacted `~/.gemini/config/mcp_config.json` management (`__AGY_KEEP_EXISTING__`), and bi-directional sync with **Customizations ➔ Installed** and live ConnectRPC MCP state.
- **Voice Mode:** Combines streaming Android `SpeechRecognizer` (or 16 kHz PCM WebAudio capture routed to Gemini Audio / Groq Whisper / OpenAI Whisper) with native Android `TextToSpeech`.

### 7. Privacy, Loopback Isolation & Supply-Chain Security

- **Loopback-Only Binding & Gateway Auth:** Core (`45157`), Gateway (`45160`), and Remote Relay (`45162`) bind strictly to `127.0.0.1`. All `/gateway*`, `/v1*`, `/v1beta*`, model-discovery (`/models*`), and inference (`/chat/completions*`, `/messages*`) routes require a per-boot `0600` `logs/gateway.token` (`X-Agy-Gateway-Token`, `Authorization: Bearer`, or `x-goog-api-key`) verified in constant time; Pure BYOK core launches receive the token via `AGY_LLM_GATEWAY_HEADERS` (read fresh from `logs/gateway.token`) so `language_server` discovery/inference can authenticate, and cross-origin browser requests are rejected (`403`); `LoopbackHttpProxy` enforces SSRF checks across every resolved IP.
- **Token-Gated Bridge, Env CSRF & Redacted Logs:** `AndroidBridge` authenticates mutating calls using constant-time `MessageDigest.isEqual` checks, core CSRF tokens pass via `ANTIGRAVITY_SERVER_CSRF_TOKEN` (never exposed in `/proc/<pid>/cmdline`), and `LogRedactor` / `libagy_native.so` scrub secrets before writing diagnostic logs.
- **Local Credential Vaults & Release Provenance:** BYOK keys stay in Android `SharedPreferences` (`agy_ai_models_prefs`, never `localStorage`), Google OAuth tokens stay in `0600` private storage (`agy-google-accounts.json`), and official releases (`v2.38.3+`) are signed with the RSA-4096 production key and attested via GitHub SLSA provenance (`gh attestation verify`). See [`.github/SECURITY.md`](../.github/SECURITY.md) for reporting vulnerabilities and full security controls.

## WebView Floor

The shipped web layer is built from the upstream `main.js` + `compiled_tailwind.css` bundle and is **not** transpiled or polyfilled (`minSdk 24`, but `minSdk` says nothing about the WebView revision, which updates independently through the Play Store). The bundle therefore hard-requires **Android System WebView / Chrome ≥ 119**:

| Feature | Count in shipped bundle | Minimum WebView |
| :--- | :--- | :--- |
| `Promise.withResolvers()` | 1 (`main.js`, hot RPC path) | **119** |
| `oklch()` colors | 121 (`compiled_tailwind.css`) | 111 |
| `@layer` rules | 9 (`compiled_tailwind.css`) | 99 |
| `:has()` selectors | 91 (`compiled_tailwind.css`, no `@supports` guard) | 105 |
| `@property` | 81 (`compiled_tailwind.css`) | 85 |
| `color-mix()` | 1143 (`compiled_tailwind.css`) | 111 |
| `Object.hasOwn()`, `.at()`, `replaceAll()`, `findLast()`, `AbortSignal.timeout()` | 143 (`main.js`) | 92–103 |

WebView 119 is the binding constraint: below it `PostMessageTransport.unary` throws `TypeError` on the first RPC. Below 99 every `@layer` block is dropped and the workbench renders unstyled; below 111 `oklch()`/nesting are lost. At startup on API 26+, `WebViewCompatCheck` (`com.agy.ui.webview.WebViewCompatCheck`, `REQUIRED_WEBVIEW_MAJOR = 119`) inspects `WebView.getCurrentWebViewPackage()`, logs the detected provider on every launch, and displays a non-blocking one-time warning toast if the engine is below 119; no ES2022/CSS polyfill shim is bundled, so users on older WebViews must update Android System WebView or Chrome from the Play Store.

## Project Structure

| Directory | Purpose | Module Docs |
| :--- | :--- | :--- |
| [`.github/`](../.github/) | CI/CD workflow, Dependabot, issue & PR templates, community docs, and release-notes generator | [`release_notes.sh`](../.github/scripts/release_notes.sh) · [`SECURITY.md`](../.github/SECURITY.md) · [`CONTRIBUTING.md`](../.github/CONTRIBUTING.md) · [`CODE_OF_CONDUCT.md`](../.github/CODE_OF_CONDUCT.md) |
| [`app/`](../app/) | Android host — `WebViewHost`, `AgyWebView`/`TerminalActionMode`, `AndroidBridge`, `SidecarAuthProxy`, AI router, `CloudCodeHybridProxy`, `GoogleAccountManager`, Remote Desktop & BYOK bridge, `CatalogueManager`/`McpConfigManager`, `AgentNotificationManager`, foreground service | [`app/README.md`](../app/README.md) |
| [`web/`](../web/) | Workbench bundle, `patch_main.py`, and modular UI patches (`ai_models_menu`, `google_accounts`, `remote_desktop`, `catalogue`, `agent_notifications`, `voice_input`, `terminal_mobile`, `touch_model_menu`, `media_zoom`, `context_indicator`, `plugin_layout`, `web_optimizations`) | [`web/README.md`](../web/README.md) |
| [`modules/`](../modules/) | APK builder, core runtime packager, ELF binary patch pipeline, I/O & env tests, standalone runner | [`patches`](../modules/patches/README.md) · [`core`](../modules/core/README.md) · [`builder`](../modules/builder/README.md) · [`env`](../modules/env/README.md) · [`io`](../modules/io/README.md) · [`runner`](../modules/runner/README.md) |
| [`env/`](../env/) | Bionic userspace bootstrap, `pkg` package manager, overlay scripts, and `liblse_compat.so` | [`env/README.md`](../env/README.md) |
| [`rust/`](../rust/) | Zero-dependency ARMv8.0-A Rust binaries (`agy-daemon`, `agy-notify`, `agy-fix-paths`, `agy-upgrade`) and `libagy_native.so` JNI | [`rust/README.md`](../rust/README.md) |
| [`tools/`](../tools/) | Zero-dependency Node.js Desktop Companion Hybrid BYOK Proxy (`desktop-byok-proxy/`) & local build helpers | [`desktop-byok-proxy/README.md`](../tools/desktop-byok-proxy/README.md) |
| [`config/`](../config/) | Single source of truth for versions (`app.env`) and bundled agent rules (`AGENTS.md`) | [`config/app.env`](../config/app.env) · [`config/AGENTS.md`](../config/AGENTS.md) |
| [`docs/`](README.md) | Usage & architecture guides, logo, and screenshots | [`docs/README.md`](README.md) · [`docs/assets/`](assets/) · [`LICENSES/`](../LICENSES/) |
