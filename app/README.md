# Antigravity Android Host (`app/`)

Native Android host shell (`com.agy`, `minSdk 24`, `targetSdk 28`, ARM64) for running Antigravity **v2.41.1** on device without PRoot or root access.

## Loopback Services

| Service | Loopback Address (Release / Dev) | Package |
| :--- | :--- | :--- |
| Local Core (`language_server`) | `127.0.0.1:45157` / `45158` | `com.agy.core`, `com.agy.ui.webview` |
| System & AI Gateway | `127.0.0.1:45160` / `45161` *(fallback `45166`/`45168`)* | `com.agy.gateway` |
| Remote Desktop Relay | `127.0.0.1:45162` | `com.agy.remote` |
| Agent Browser CDP | `127.0.0.1:45170` / `45171` *(ext. default `9222`)* | `com.agy.browser` |

## Core & Runtime

### `com.agy.core`
**Classes:** `CoreServerService`, `CoreLauncher`, `CoreEnvironment`, `CoreProcessSupervisor`, `CoreReadyProbe`, `OpenUrlWatcher`, `ForegroundNotification`, `AgentNotificationManager`, `WakeLockHolder`, `BatteryOptimization`

- Foreground service lifecycle (`ACTION_STOP_APP`), monochrome status bar VectorDrawable icon (`ic_stat_antigravity`, auto-tinted black/white by SystemUI) posted on `core_status_channel` (`IMPORTANCE_DEFAULT` with sound/vibration muted so Android does not hide it as a silent notification, migrating off legacy `core_channel`), orphan cleanup, certificate-pinned readiness probing, and OAuth URL interception.
- `AgentNotificationManager`: desktop-style native Android agent notifications (`Antigravity` / `Agent finished: <conversation>` or `Agent finished`, plus action-required alerts) on dedicated channels `agent_alerts_channel` (`IMPORTANCE_HIGH`, audible/vibrate/badge) and `agent_alerts_silent_channel` (`IMPORTANCE_DEFAULT`, muted), `Notification.BigTextStyle`, deterministic per-conversation FNV-1a IDs (`300000..399999`, tag namespace `agy_agent:<tag>`) so multiple conversations stack cleanly, API 33+ `POST_NOTIFICATIONS` / `areNotificationsEnabled()` guards, strict input sanitization, and `FLAG_IMMUTABLE` `PendingIntent` routing into `MainActivity` (`onCreate`/`onNewIntent`) to navigate directly to the finished `cascadeId`.
- Adaptive lease-based `WakeLockHolder` (`acquireLease`/`pulseLease`/`releaseLease` with bounded kernel + timer safety timeouts): holds `PARTIAL_WAKE_LOCK` + `WIFI_MODE_FULL_HIGH_PERF` only during active startup, foreground, AI/proxy/tunnel streaming, Voice Mode, Remote Desktop, or bounded daemon tasks, releasing immediately when idle in background.
- Deadlock-safe `/dev/null`-redirected/drained `agy-daemon` start/stop with upgrade restart.
- Launches glibc `libloader.so` + `liblse_compat.so` with `CoreEnvironment` child env (`HTTP_PROXY`/`http_proxy`, `HTTPS_PROXY`/`https_proxy` -> `127.0.0.1:<gwPort>`, `NO_PROXY`/`no_proxy` -> `127.0.0.1,localhost,::1`) and RAM-adaptive `GOMEMLIMIT` (`768MiB` <=4 GiB, `1024MiB` <=6 GiB, `1536MiB` <=8 GiB, `2048MiB` >8 GiB, via `ActivityManager.getMemoryInfo` + `/proc/meminfo` fallback, respecting explicit overrides).

### `com.agy.runtime`
**Classes:** `RuntimeManager`, `CoreInstaller`, `OverlaySync`, `EnvInstallScheduler`, `ShellBridgeInstaller`, `NetworkConfigWriter`, `ManifestVerifier`

- Atomic runtime staging (`.runtime-stage-*`) & O(1) rename eviction (`.runtime-old-*`) with deferred stale cleanup and rollback on swap failure (Issue #3), plus fail-closed SHA-256 verification of all runtime assets including `liblanguage_server.so`.
- `OverlaySync` atomic temp + `chmod 0755` + `rename(2)` refresh of `$PREFIX/bin/agy-{daemon,fix-paths,notify,upgrade}` and APK-managed overlay files on in-place APK upgrade (avoiding `ETXTBSY` on running executables while staying a fast no-op on warm boots).
- `ANTIGRAVITY_SERVER_CSRF_TOKEN` env delivery (keeping the CSRF token out of `/proc/<pid>/cmdline`, read and immediately unset by `language_server`) and conditional `--cloud_code_endpoint` omission in Google-only mode (gated by `AiModelManager.shouldUseLocalCloudCodeProxy` so Go `language_server` uses native HTTP/2 directly).
- `runtime/bin/agy-core` (`0755` glibc wrapper), atomic `runtime/agy-ex` symlink for `os.executable()`/`plugin-cli`, and bionic `$PREFIX/bin` shell bridges (`BRIDGE_FORMAT=5`) with `isProtectedRuntimeBinary()` guards preserving `ANTIGRAVITY_PLUGIN_SHIM_DIR` and `ANTIGRAVITY_APP_DATA_DIR/bin` ahead of `$PREFIX/bin:/system/bin` in `PATH`.

### `com.agy.install`
**Classes:** `EnvInstaller`, `BootstrapExtractor`, `OverlayCopier`, `PkgInstaller`, `SeedPackageInstaller`, `TermuxPrefixRewriter`, `TermuxShebangRewriter`, `TermuxSymlinkFixer`

- First-run extraction and prefix relocation for the Bionic `$PREFIX` userland.

## AI, Gateway & Remote

### `com.agy.ai`
**Classes:** `AiModelManager`, `AiProfileStore`, `AiProfileHealth`, `CloudCodeHybridProxy`, `GeminiWireTranslator`, `local.HuggingFaceCatalog`, `local.LocalModelStore`, `local.LocalLlmManager`

- Local Hugging Face GGUF runtime (`com.agy.ai.local.*` + `CloudCodeHybridProxy.setLocalModelLoader` with `ensureLoaded`/`beginRequest`/`endRequest` idle-unload guards wired in `CoreServerService.onCreate()` and `stopServer()` in `cleanupCoreResources()`): curated 7-repo ARM64 GGUF catalog + live HF Hub search/quant inspection, strict HTTPS HF/CDN manual redirect allowlist (cross-host `Authorization` stripping), atomic `0600` config with `hfToken` redaction (`hasHfToken`, no raw token in logs/errors), resumable `.part` downloads (`Range` + GGUF magic check), out-of-process `$PREFIX/bin/llama-server` supervisor (non-blocking `startServerAsync` + sync `startServer`, explicit `openssl`/`libcurl`/`curl`/`libc++`/`llama-cpp` + optional `vulkan-loader-android`/`ocl-icd` runtime install, post-install `llama-server --version` dynamic linkage probe, offset-scoped `CANNOT LINK EXECUTABLE` diagnostics & one-shot automatic `pkg` runtime self-heal, `-np 1`, `--jinja --cache-reuse 256`, GPU→CPU fallback, `/health`+bounded `/props` probing, 30s idle auto-unload), auto-syncing profile `local-huggingface` (`managedLocalLlm`/`compactLocalPrompt`/`maxLocalTools` preserved across `AiProfileStore.normalizeProfileJson`) with real `maxTokens` (catalog `maxTokens` floored to `131072` when `compactLocalPrompt` is active to prevent `language_server` `maxMessageTokens=0`), text-only `supportsImages`/`supportedMimeTypes` + `stripUnsupportedMediaForTextOnlyModel`, `Local` badge, FIFO parallel tool-call ID matching, strict `JSONTokener` malformed tool-arg skipping, `toolConfig`/`responseSchema` forwarding, `sanitizeOpenAiMessages`, and budget-aware `compactOpenAiRequestForLocal`.

- Multi-profile on-device `SharedPreferences` BYOK vault (`agy_ai_models_prefs`), persisted profile health (`profile_health_v1`) with strict exhaustion/auth-error exclusion & reset-time parsing, and Pure BYOK core environment injection (`AGY_LLM_GATEWAY_URL`/`WIRE_PROTOCOL`/`API_KEY` plus `AGY_LLM_GATEWAY_HEADERS` carrying the per-boot `X-Agy-Gateway-Token` read fresh from `logs/gateway.token` so `language_server` model discovery and inference authenticate against the local gateway without weakening its fail-closed `401` gate).
- Local model discovery & routing parity across OpenAI and native GenAI gateway modes: `/v1/models` and `/v1beta/models` advertise the synthetic Hybrid Orchestrator when a usable profile exists, multi-profile `specId::rawId` IDs in multi mode, and setup/orchestrator handling is shared by `proxyChatCompletions`, `proxyNativeGenAi`, and `proxyNativeAnthropicMessages` (including GenAI `specId::rawId` path parsing/rewriting that preserves `:generateContent`/`:streamGenerateContent` actions).
- Stable slot mapping (`byok_slot_map_v1`, `1500..1649`) + synthetic Orchestrator `1650` (`gemini-pro-orchestrator-hybrid`) injected whenever the native Google Orchestrator is missing, disabled, or quota-exhausted (`quotaInfo.remainingFraction <= 0` with a future `resetTime`), with automatic Google/BYOK fallback routing (exhausted native Orchestrator routes synthetic Hybrid to BYOK) for plans without a usable native Orchestrator (plus `normalizeByokModelKey` `.../agy-byok::` prefix stripping and active-BYOK/400 fallback guard so `gemini-pro-orchestrator-hybrid` never leaks upstream); BYOK-only Hybrid Orchestrator advertisement gated by `shouldAdvertiseByokOrchestrator(byokEnabled, usableProfileCount)`; priority-ordered automatic failover with cooldown & sticky promotion.
- Direct Google HTTP/2 bypass gated by `shouldUseLocalCloudCodeProxy(hybridMode, byokEnabled, usableProfiles, hasSwitchedAccountOverride)` with zero-restart `SetCloudCodeURL` switching (`resolveRuntimeCloudCodeUrl`, pinning `res/raw/agy_core_cert` X.509/SHA-256 with default strict SAN verification) into `CloudCodeHybridProxy` (`/cloudcode/*`) only when BYOK coexistence or seamless Google account override is active; `CloudCodeHybridProxy.handle(..., strictOAuthPassthrough)` also supports Remote Desktop LAN bridging while strictly preserving Desktop's `Authorization: Bearer` header, `cloudaicompanionProject`, and leaving Android's `ACCOUNT_CACHE` untouched.
- Streaming & transport resilience: separate streaming (`300s`) / inference (`300s`) / metadata (`60s`) timeouts; `KeepAliveSSLSocketFactory` delegating kernel `TCP_KEEPIDLE=30s` / `TCP_KEEPINTVL=10s` / `TCP_KEEPCNT=3` / `TCP_USER_TIMEOUT=60s` tuning to `com.agy.net.TcpKeepAlive`; RFC 9112 chunked SSE framing across Pure and Hybrid BYOK streams (`0\r\n\r\n` emitted strictly on clean EOF); BYOK `StreamMetrics` abort logging; `CommitTrackingOutputStream` (preventing post-header 502 injection and post-header failover); single pre-header retry on transient socket resets (`openWithPreHeaderRetry`); and `ClientDisconnectWatcher` to abort upstream calls on cancel.
- Wire translation: Gemini ↔ OpenAI/Anthropic `/v1/messages` (`functionResponse` arriving on a `model` turn is emitted as `role:"tool"` right after the assistant `tool_calls`), with approximate fallback `usageMetadata` synthesis when OpenAI/Anthropic upstreams omit token usage.

#### Published Token Limits (BYOK)

- Published/stored `maxOutputTokens` is hard-capped at `32768` (`AiModelManager.capPublishedMaxOutputTokens`, never above the paired `maxTokens`, `16384` fallback when unset): `language_server` requires `maxOutputTokens <= 40000`, because `MaxTokenLimit = contextWindow - 40000` must fit under `contextWindow - maxOutputTokens`.
- Catalog entries published by `CloudCodeHybridProxy.buildCatalogModelEntry` (and the desktop/remote `byok-proxy.mjs` mirrors) use `apiProvider: "API_PROVIDER_GOOGLE_EVERGREEN"` with `modelProvider: "MODEL_PROVIDER_GOOGLE"`: `liblanguage_server.so` `utils.GetCheckpointConfig` clamps `API_PROVIDER_GOOGLE_VERTEX`/`API_PROVIDER_GOOGLE_GEMINI`/`API_PROVIDER_ANTHROPIC_VERTEX` models to `256000` tokens, while `EVERGREEN` falls through to `GetDefaultCheckpointConfigForModel` (`maxTokens - min(maxOutputTokens, 40000)`) and still preserves Gemini target semantics in `IsGeminiTarget`/`resolveAPIProvider`. A manually configured `1000000` context therefore becomes effective `960000`.
- Model catalog discovery (`AiModelManager.parseOpenAiOrAnthropicModelArray`) reads `context_window` / `contextWindow` / `max_context_window` (plus legacy `context_length`, `max_context_length`, `max_input_tokens`, `maxTokens`) from `/v1/models` responses so gateways advertising a large window (e.g. OpenGateway `context_window: 1000000`) publish the real context window (effective `960000 = 1000000 - 40000`) instead of falling back to `128000`. Loopback live-server context (`liveServerCtx`, `n_ctx`, `meta.n_ctx_train`) still takes precedence.
- Per-model `maxTokens` can also be overridden manually in the AI Models modal (`Edit Profile` tab → `Max ctx` input per model, validated positive integer, persisted via `Android.saveAiConfig`).
- Applied on all four publish paths: catalog builder (`CloudCodeHybridProxy.buildCatalogModelEntry` + the synthetic Hybrid Orchestrator entry), Gemini `/v1beta/models` discovery into the stored profile, the `~/.antigravity/settings.json` / gateway `/v1/models` list (`appendProfileModels` / `buildGatewayModelEntry`), and `/v1beta/models` served by `SystemGatewayServer` (`buildLocalGenAiModelsListJson`).
- Request-time `max_tokens` selection (`clampLocalMaxTokens`, `convertOpenAiToAnthropicRequest`) is intentionally uncapped here; it only reads the capped values above.

### `com.agy.gateway`
**Classes:** `SystemGatewayServer`, `LoopbackHttpProxy`, `GatewayDispatcher`, `handlers/*`

- Loopback HTTP gateway (`127.0.0.1:45160`, fallback `45166`/`45168`/ephemeral avoiding `RemoteRelayServer`'s `45162`/`45164`) with bounded synchronous bind, scaling-first bounded worker pool (`4..32` workers, `64`-slot queue) paired with a dedicated bounded `CONNECT` tunnel pump pool (`AgyGatewayTunnelPump`, preventing thread-pool starvation across persistent HTTP/2 tunnels), single 8 KiB `BufferedInputStream` per client socket across headers/body/`CONNECT` tunneling, and atomic `logs/gateway.token`/`logs/gateway.port` publish before core launch.
- Per-boot `0600` 256-bit hex `logs/gateway.token` authentication (`X-Agy-Gateway-Token`, `Authorization: Bearer`, or `x-goog-api-key`, constant-time, fail-closed `401` on `/gateway*`, `/v1*`, `/v1beta*`, `/models*`, `/chat/completions*`, and `/messages*`), universal non-empty browser `Origin` rejection (`403`), and overflow-safe chunked request body decoding.
- `LoopbackHttpProxy`: `CONNECT` tunnel (with `TcpKeepAlive` `30s/10s/3` + `60s` `TCP_USER_TIMEOUT` on upstream sockets for end-to-end Go HTTP/2 CGNAT resilience) & plain `http://` forward proxy via Android native DNS with `400` validation, interleaved dual-stack IPv6/IPv4 fallback in `connectUpstream`, and `403` loopback/private/link-local/RFC1918/ULA SSRF + DNS-rebinding protection enforced on every resolved address.
- Handlers & AI routes: `notify`, `open_url`, `open_agent_browser`, `browser_status`, `wakelock`, `clipboard`, `system_info`, `vibrate`, `toast`, `exec` (including `rish`), plus `/v1/chat/completions`, `/v1/messages`, and `/v1beta/...` with bounded chunked request body support.

### `com.agy.remote`
**Classes:** `RemoteDesktopManager`, `RemoteAuthClient`, `RemoteRelayClient`, `RemoteRelayServer`, `RelayWebSocket`, `RelayCodec`, `RemoteWorkspaceBridge`, `RemoteSessionHost`, `RemoteByokCoordinator`, `RemoteByokLanServer`

- Native in-app Dual-WebView Remote Desktop workspace (`127.0.0.1:45162`), multiplexed RFC 6455 loopback WebSocket, per-Desktop storage isolation, and scoped `AgyRemoteBridge` (including token-gated `getRemoteByokState`, `saveRemoteByokPrefs`, `enableRemoteByokAsync`, and `disableRemoteByokAsync` with redacted state/URL callbacks).
- Boot-authenticated index HTML (`/?boot=<bootToken>` exchanging into an `HttpOnly; SameSite=Strict` `agy_remote_session` cookie; unauthenticated `GET /` returns `403` without leaking `relayToken` or `remoteBridgeToken`), strict loopback `Host` validation, and same-origin `Origin` checks on `/_agy_relay/ws`.
- Seamless Remote Desktop Android BYOK (`RemoteByokCoordinator` + `RemoteByokLanServer` + bundled `assets/remote/byok-proxy.mjs`):
  - **Mode A (`loopback`, 5G / any network):** pushes self-contained zero-dependency Node.js (`>= 18`) `byok-proxy.mjs` (`127.0.0.1:45169`, `mtimeMs`/`ctimeMs` live-reload on `config.json`, `SIGHUP`-safe, `/health` `{ok,modelCount,configHash}`) + `0600`/`icacls` `config.json` over live Remote Control (`GetStandaloneDir`, `WriteFile`, temporary `CreateTerminal`/`SendTerminalInput`/`StreamTerminalOutput`/`CloseTerminal`) and switches Desktop at runtime via `SetCloudCodeURL`.
  - **Mode B (`lan`, zero Desktop files):** starts an isolated ephemeral `0.0.0.0:0` `RemoteByokLanServer` gated by a per-session 64-hex constant-time (`MessageDigest.isEqual`) path token (`/cloudcode/<token>/...`), rejecting browser `Origin`/`Sec-Fetch-Site` (`403`) and CORS-safelisted mutating content-types (`415`), prioritizing Tailscale/CGNAT (`100.64.0.0/10`) and Wi-Fi/Hotspot RFC1918 while excluding cellular interfaces, and delegating to `CloudCodeHybridProxy` with `strictOAuthPassthrough = true`.
  - **Lifecycle & reset safety:** always resets Desktop `SetCloudCodeURL` back to `https://daily-cloudcode-pa.googleapis.com` (never `""`) on disable, disconnect, target switch, or `destroy()` with a bounded 3s daemon reset thread, detects Google Boq Relay rejection (`boqBlocked`), and supports opt-in `autoSync` persisted in `SharedPreferences("agy_remote_desktop")`.
- Live OAuth token resolution via local core `GetHubOAuthAccessToken` + `OAuthTokenStore` fallback; `$rpc` Cloud Relay client (`ListInstances`, `ProxyCommand`, `StreamProxyCommand`) with 300s streaming read timeout + `KeepAliveSSLSocketFactory` (`TcpKeepAlive`), committed-response retry guard preventing duplicate headers/chunks on mid-stream errors, 401/404 host fallback, and pre-flight offline checks.

### `com.agy.oauth`
**Classes:** `OAuthManager`, `CustomTabLauncher`, `OAuthTokenStore`, `AuthUrlMatcher`, `GoogleAccountPool`, `GoogleAccountManager`

- External Chrome Custom Tabs OAuth flow (`prompt=select_account` when adding accounts) and `0600` multi-account OAuth vault (`agy-google-accounts.json`) with manual account switching; `OAuthTokenStore` & `GoogleAccountManager` support the v2.40.0+ unified token path (`jetski-standalone-oauth-token-unified`) with fallback to legacy `jetski-standalone-oauth-token`, require and atomically maintain the empty `jetski-standalone-oauth-token-unified-session` companion flag for unified tokens (which `slottedTokenStorage.active()` checks before loading), clear all variants on account add/BYOK/remove, and resume the saved active/previous Google account directly when switching back from local BYOK mode without prompting for a fresh login.

## UI, WebView & Bridges

### `com.agy.ui`
**Classes:** `MainActivity`, `LauncherDarkActivity`, `LauncherLightActivity`, `SplashController`, `AppLifecycle`, `BackNavigator`, `FileDownloader`

- Native zero-WebView splash choreography (`SplashController` + `NativeSplashDotsView` + native themed retry/log-export views with full `destroy()` cleanup), adaptive `FLAG_KEEP_SCREEN_ON` (only during active foreground Voice Mode, never unconditionally while idle), idle background WebView timer suspension (`WebViewLifecycle.suspendIdle` / `shouldPauseTimers`), and smart hardware-back handling (`__agHandleAndroidBack`).
- SAF/DownloadManager/blob downloads with Android 11+ All Files Access checks (`Environment.isExternalStorageManager()`), synchronized FIFO pending-task queue, guaranteed `HttpURLConnection.disconnect()` cleanup, and non-auto-opening policy for downloaded `.apk`/`.apks`/`.xapk` / `application/vnd.android.package-archive` files (saved & notified without auto-firing package installer).

### `com.agy.ui.webview`
**Classes:** `WebViewHost`, `AgyWebView`, `TerminalActionMode`, `WebViewCompatCheck`, `WebViewFactory`, `AgyWebViewClient`, `AgyWebChromeClient`, `SidecarAuthProxy`, `LocalAssetServer`, `AppHtmlInjector`, `AppLoader`, `WebSettingsFactory`, `PopupWindowHandler`

- Loopback origin loading (`https://127.0.0.1:<port>/?wsTransport=3`), local asset serving from `files/web/` via `shouldInterceptRequest` with deterministic `?v=<versionCode>-<hash>` URL versioning (`AppHtmlInjector` + `LocalAssetServer`) emitting `Cache-Control: public, max-age=31536000, immutable`, `ETag`, and loopback-scoped `Access-Control-Allow-Origin` (`https://127.0.0.1:<port>`) headers on versioned static `.js`/`.css`/font/image assets (note: Android WebView `shouldInterceptRequest` responses bypass Chromium's `net::HttpCache`/V8 disk bytecode cache) while keeping HTML and unversioned/dynamic paths strictly `no-cache, no-store`, CSP & runtime config injection (passing `__AG_NATIVE_BRIDGE_TOKEN__` to `openDirectoryPicker`), Desktop Mode switching, and permission/file chooser delegation.
- `AgyWebView` + `TerminalActionMode`: wraps `startActionMode` (preserving `ActionMode.Callback2.onGetContentRect`) ONLY while `AndroidBridge.isTerminalContextActive()` is `true` so long-pressing terminal output exposes a native localized `Paste` button (`android.R.string.paste`) immediately after `Copy` without triggering Android 12+ clipboard-read toasts (`hasPrimaryClip` + `getPrimaryClipDescription` metadata check only) and with zero impact on Conversation's native ActionMode.
- `SidecarAuthProxy`: token/cookie/SSE authentication, 300s streaming read timeout for SSE streams (5s connect timeout), 16 MiB cap on buffered responses returning clean HTTP `502`, plus same-origin `/__ag_sidecar_swipe.js` HTML injection so cross-origin Swarm/sidecar iframes support swipe-right-to-close.
- `WebViewCompatCheck`: non-blocking API 26+ startup WebView provider check (`REQUIRED_WEBVIEW_MAJOR = 119`) logging detected Chromium version and warning once via toast when below the floor.
- Hardened `PopupWindowHandler`: locked-down `WebSettings`, strict `http(s)`-only external handoff blocking `file://`/`javascript:`/`data:`/`content:`/`intent:`, fail-closed TLS, and `onCloseWindow` + 15s idle teardown.

### `com.agy.bridge`
**Classes:** `AndroidBridge`, `UiBridge`, `ThemeBridge`, `EngineBridge`, `EngineConfigJson`

- Token-gated (`MessageDigest.isEqual`) `@JavascriptInterface Android` requiring the native bridge token on all mutating UI and privileged calls (`openDirectoryPicker`, `setTheme`, `setThemeByUser`, `onVisualThemeChanged`, `setDesktopMode`, `performHapticFeedback`, `showToast`, `copyToClipboard`, `readClipboard`, `setTerminalContextActive`, `hasNotificationPermission`, `requestNotificationPermission`, `showAgentNotification`, `cancelAgentNotification`, `cancelAgentNotificationsForConversation`, `isAppInForeground`, `openLocalFile` with `AppFileProvider.isSensitivePath` filtering, Downloads, AI settings, Catalogue, Remote, and Voice APIs).
- Zero-arg read-only getters: `getTheme`, `getSystemTheme`, `isDesktopMode`, `isVoiceRecognitionAvailable`.

### `com.agy.theme`
**Classes:** `ThemeManager`, `ThemeController`, `ThemePrefs`, `ThemeResolver`, `ActivityPainter`, `WebViewPainter`, `LauncherIconSwitcher`

- Synchronized Light/Dark/System palette updates across WebView, system bars (API 30+ `WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS`/`APPEARANCE_LIGHT_NAVIGATION_BARS` + API 24-29 `SYSTEM_UI_FLAG_LIGHT_*` polarity synced on startup, window focus, and runtime configuration changes), and launcher activity aliases.

## Browser, Plugins & Platform Support

### `com.agy.browser`
**Classes:** `AgentBrowserCdpRouter`, `CdpLoopbackProxyCore`, `CdpConfigSeeder`, `CdpWsInterceptor`, `CdpJsonUtil`, `AgentBrowserService`, `AgentBrowserTabManager`, `AgentBrowserCdpAdapter`, `AgentBrowserActivity`, `BrowserProcessInit`

- Isolated `:browser` Chromium WebView CDP server (`127.0.0.1:45170` release / `45171` dev) with optional external Chrome priority (`external_cdp_port`, default `9222`), `VirtualDisplay` + `Presentation` offscreen tabs, Target/Browser CDP WebSocket shims, and interactive `AgentBrowserActivity` viewer.
- Seeds `$XDG_CONFIG_HOME/cd4a/config.json` + `0600` `DevToolsActivePort` with a per-boot random secret WebSocket path (`/devtools/browser/<secret>`) so `chrome-devtools-mcp --autoConnect` connects securely while bypassing `detectBrowserPlatform()` on Android.
- Security controls: strict `Origin` rejection (`403`), loopback `Host` validation (`403`, blocking DNS rebinding), `0600` per-boot internal adapter token (`logs/agent_browser.state`), WebView file/content access disabled (`setAllowFileAccess(false)`, `setAllowContentAccess(false)`), and strict `http://`/`https://`/`about:blank` URL allowlist across `createTabSync`, `navigateActive`, `/json/new`, `Target.createTarget`, and `Page.navigate`.

### `com.agy.plugins`
**Classes:** `CatalogueManager`, `McpConfigManager`

- Pinned `rtk` (`v1.3.0`) ARM64 release download with fail-closed SHA-256 verification and HTTPS-only allowlisted GitHub download & redirect validation.
- Zip-bomb bounded extraction (`100 MiB` / `4096` entries, `PathSafety` + symlink rejection), symlink-safe recursive cleanup, pipe-deadlock-free `rtk init` draining, multiline YAML `SKILL.md` frontmatter + `plugin.json` tag/category parsing, and deterministic 15-category auto-detection (`detectCategory`) across installed plugins, skills, and MCP servers.
- `McpConfigManager`: thread-safe atomic `0600` management of `~/.gemini/config/mcp_config.json` (synchronous `kind: "mcp"` `install`/`toggle`/`uninstall` through `CatalogueManager.installAsync`, strict `id`/`command`/`args`/`serverUrl`/`headers` validation, secret redaction on `listInstalledJson` across env/headers/inline args/URIs/query params, and `__AGY_KEEP_EXISTING__` secret & unknown-field preservation on updates).

### `com.agy.nativebridge`
**Classes:** `AgyNative`

- JNI bridge to modular Rust `libagy_native.so` (`nativeSha256File`, `nativeKillOrphanCores`, `nativePrepareEnvTree`, `nativeSafeUrl`, `nativeRedactLine`, `nativeLogRedact`, `nativeNormalizeRemoteUrl`, `nativeExtractInstanceId`, and extensible `nativeDispatch`) with automatic Java fallbacks.

### `com.agy.voice` & `com.agy.shell`
- **`com.agy.voice`** (`VoiceBridge`): Streaming `SpeechRecognizer`, `RecognizerIntent` dialog fallback, and `TextToSpeech` playback with null-safe, idempotent `shutdown()` teardown (releasing `SpeechRecognizer` + `TextToSpeech` and pending callbacks on `MainActivity.onDestroy()`).
- **`com.agy.shell`** (`ShizukuBridge`, `RishLocator`): Availability probing for the bundled Shizuku `rish` binary (`uid=2000`).

### `com.agy.log`, `com.agy.net` & `com.agy.util`
**Classes:** `CrashRecorder`, `LogRingBuffer`, `LogRedactor`, `NetworkMonitor`, `DnsCollector`, `TcpKeepAlive`, `AppFileProvider`, `PathSafety`, `DocumentsContractHelper`

- Redacted diagnostics (`LogRedactor` Java fallback aligned with Rust `redact_log` for `-`/`_` prefixed headers/keys and Bearer tokens).
- Network/DNS monitoring (`DnsCollector` with `1.1.1.1`/`8.8.8.8`/`9.9.9.9`/`1.0.0.1` fallback) and pure-Java shared kernel TCP keepalive tuner (`TcpKeepAlive`, zero `android.*` compile-time imports).
- Canonical-path-guarded SAF/file providers with a sensitive internal path denylist blocking `shared_prefs/`, `.gemini/agy-google-accounts.json`, `jetski-standalone-oauth-token`, `jetski-standalone-oauth-token-unified`, `jetski-standalone-oauth-token-unified-session`, `.gemini/config/mcp_config.json`, `.gemini/config/local_llm_config.json`, `.gemini/antigravity-app`, `agy-backups/`, `.bash_history`, `logs/gateway.token`, `logs/agent_browser.state`, `logs/*.log`, and `DevToolsActivePort`.
