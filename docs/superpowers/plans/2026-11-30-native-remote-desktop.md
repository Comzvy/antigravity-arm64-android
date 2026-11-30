# Native In-App Remote Desktop Workspace Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Run Desktop Antigravity sessions directly inside the Antigravity Android app (never via an external browser) with an isolated Dual-WebView Workspace Switcher (`Android` ⇄ `Desktop`), reusing Android's Google OAuth token via a local multiplexed RFC 6455 WebSocket relay server.

**Architecture:** The local Android WebView (`https://127.0.0.1:<corePort>`) remains untouched. A new local Java loopback server (`RemoteRelayServer`, `127.0.0.1:45162`) serves the bundled `assets/web/` UI with `isRemoteControl: true` and multiplexes all unary & streaming ConnectRPC calls over a single RFC 6455 WebSocket (`/_agy_relay/ws`) to Google's Cloud Code Relay API (`v1internal:listInstances`, `v1internal:proxyCommand`, `v1internal:streamProxyCommand`) using a fresh OAuth token from the local core (`GetHubOAuthAccessToken`). A second isolated WebView (`RemoteSessionHost`) wires `main.js`'s built-in `MessagePortTransport` (`c0d`/`K_d`) to that WebSocket and exposes only a token-gated `RemoteWorkspaceBridge` for instant `Android` ⇄ `Desktop` workspace switching.

**Tech Stack:** Java 8 (`-source 1.8 -target 1.8`, zero external Gradle deps, Android SDK `tools/android.jar`), Vanilla ES5/ES6 web patches (`web/src/patches/remote_desktop/`, `web/build.sh`, `node --check`), Bash APK builder (`build.sh`).

**Spec:** `docs/superpowers/specs/2026-11-30-native-remote-desktop-design.md`

## Global Constraints
- **Local only:** Do NOT run `git commit`, `git push`, or create any GitHub release.
- **Java 8 & Zero External Dependencies:** All Java code under `app/src/main/java/com/agy/remote/` must compile with `javac -source 1.8 -target 1.8 -cp tools/android.jar` using only standard Java/Android APIs.
- **Reserved Ports:** Never bind `45157`, `45158`, or `45160`; bind `RemoteRelayServer` to `127.0.0.1:45162` (fallback `45164`, then `0`).
- **Strict Security Isolation:** Never expose `AndroidBridge` (filesystem, Shizuku, exec, OAuth files) to the Remote Desktop WebView; gate both `RemoteWorkspaceBridge` and `/_agy_relay/ws` with per-session random tokens.
- **Pristine Upstream Bundle:** Never edit `web/main.js`; keep all web changes in `web/src/**` and rebuild via `bash web/build.sh`.
- **Documentation Sync:** Update `app/README.md` and `web/README.md` alongside code changes.

## Review Focus
1. **Multi-frame / large (>65KB) & fragmented WebSocket frames** in `RelayWebSocket`: `main.js` payloads (e.g. `ReadFile`, large trajectory states) exceed 65,535 bytes and use 64-bit extended payload length (`len == 127`) or multi-frame fragmentation; frames must round-trip without corruption or truncation.
2. **Stream cancellation & socket abrupt disconnect**: When a user switches conversations or disconnects Desktop mid-stream, `cancel` or WebSocket close must immediately disconnect the upstream `HttpURLConnection` without leaking threads.
3. **Upstream non-200 HTTP errors & ConnectRPC unary errors inside HTTP 200**: `ProxyCommandResponse` has no top-level status field; both non-200 Google API errors (`401`/`404`/`503`) and Connect error headers/payloads must map cleanly to `{ type: "error", status, errorText, canonicalCode }` so `main.js` `K_d` doesn't misparse them as success messages.
4. **Switching from Desktop A to Desktop B**: Must clear remote-origin WebStorage (`http://127.0.0.1:45162`) and cancel all Desktop A streams so no drafts/state leak from Desktop A into Desktop B, while never touching Android's `https://127.0.0.1:<corePort>` storage.
5. **Signed-out / BYOK-only Android state**: When `GetHubOAuthAccessToken` fails or returns empty token, `listInstances` and connection attempts must return a clean `AUTH_REQUIRED` error (never crash or loop) with a clear user-facing prompt to sign in with Google in Android first.

---

### Task 1: Pure-Java Protocol Primitives (`RelayCodec` & `RelayWebSocket`) + Unit Tests

**Files:**
- Create: `app/src/main/java/com/agy/remote/RelayCodec.java`
- Create: `app/src/main/java/com/agy/remote/RelayWebSocket.java`
- Create: `app/src/test/java/com/agy/remote/RemoteProtocolTest.java`

**Interfaces:**
- Produces:
  - `RelayCodec`:
    - `static String base64Encode(byte[] data)` / `static byte[] base64Decode(String b64)` (pure Java, works on API < 26 and host JVM tests)
    - `static int mapGoogleStatusToCanonical(String statusName, int httpStatus)`
    - `static int mapConnectCodeToCanonical(String connectCode)`
    - `static String extractUpstreamErrorStatus(Map<String, String> headers)`
    - `static void parseSseStream(InputStream in, ChunkHandler handler) throws IOException`
    - `static void parseJsonArrayStream(InputStream in, ChunkHandler handler) throws IOException`
    - `interface ChunkHandler { void onJsonObject(String json) throws IOException; }`
  - `RelayWebSocket`:
    - `static String computeAcceptKey(String secWebSocketKey)`
    - `static boolean performServerHandshake(InputStream in, OutputStream out, Map<String, String> reqHeaders) throws IOException`
    - `static Frame readFrame(InputStream in) throws IOException` (handles masked/unmasked, 7/16/64-bit lengths, fragmented continuation frames, PING/PONG/CLOSE)
    - `static void writeTextFrame(OutputStream out, String text) throws IOException`
    - `static void writePongFrame(OutputStream out, byte[] payload) throws IOException`
    - `static void writeCloseFrame(OutputStream out, int code, String reason) throws IOException`

- [ ] **Step 1: Write `RemoteProtocolTest.java`** covering Base64 roundtrip, RFC 6455 accept key vector (`dGhlIHNhbXBsZSBub25jZQ==` -> `s3pPLMBiTxaQ9kYGzzhZRbK+xOo=`), masked small/medium/large (>70KB) & fragmented WebSocket frames, SSE multi-line `data:` streaming, incremental JSON-array streaming with nested braces/strings/escaped quotes, and Google/Connect error code mapping.
- [ ] **Step 2: Run test compile to verify failure before implementation.**
- [ ] **Step 3: Implement `RelayCodec.java` and `RelayWebSocket.java`.**
- [ ] **Step 4: Compile and execute `RemoteProtocolTest` on host JVM; verify all assertions PASS.**

---

### Task 2: Local Auth & Cloud Relay Client (`RemoteAuthClient`, `RemoteRelayClient`, `RemoteDesktopManager`)

**Files:**
- Create: `app/src/main/java/com/agy/remote/RemoteAuthClient.java`
- Create: `app/src/main/java/com/agy/remote/RemoteRelayClient.java`
- Modify: `app/src/main/java/com/agy/remote/RemoteDesktopManager.java`

**Interfaces:**
- Consumes: `RelayCodec`, `RuntimeConfig.CORE_VERSION`, `EngineBridge` (core port & CSRF token)
- Produces:
  - `RemoteAuthClient(Supplier<Integer> corePortProvider, Supplier<String> csrfProvider)` (using Java 8 interface `CoreEndpointProvider`):
    - `String getAccessToken(boolean forceRefresh) throws AuthRequiredException, IOException`
    - `String getSelfInstanceId()` (queries local core `GetRemoteControlInfo`, cached best-effort)
    - `void invalidate()`
  - `RemoteRelayClient(RemoteAuthClient authClient)`:
    - `JSONObject listInstancesJson()` -> `{ ok, authRequired?, instances: [{ uuid, name, version, status, statusLastUpdatedAt, supportsChunking }], error? }`
    - `RelayUnaryResult proxyCommand(String targetUuid, String rpcPath, Map<String, String> headers, byte[] body)`
    - `void streamProxyCommand(String targetUuid, String rpcPath, Map<String, String> headers, byte[] body, StreamListener listener, CancelHandle cancelHandle)`
  - `RemoteDesktopManager`:
    - Add `saveOrTouchDesktop(Context ctx, String uuid, String name, String url)` and keep `getConfigJson`, `saveDesktopJson`, `deleteDesktop`, `extractInstanceId`, `normalizeRemoteUrl` backwards compatible; add `extractUuid(String raw)` supporting both bare UUIDs and `https://.../r/<uuid>` URLs.

- [ ] **Step 1: Implement `RemoteAuthClient.java`** calling `https://127.0.0.1:<corePort>/exa.language_server_pb.LanguageServerService/GetHubOAuthAccessToken` and `GetRemoteControlInfo` with `X-Codeium-Csrf-Token`, 60s expiry margin cache, and `AuthRequiredException` when signed out/BYOK.
- [ ] **Step 2: Implement `RemoteRelayClient.java`** targeting `https://daily-cloudcode-pa.googleapis.com` with automatic fallback to `https://cloudcode-pa.googleapis.com`, single 401 token refresh retry, self-instance filtering, SSE + JSON-array streaming with immediate `CancelHandle` disconnect, and full HTTP/Connect error mapping.
- [ ] **Step 3: Update `RemoteDesktopManager.java`** to support UUID-first saved Desktops (`uuid` + optional `url`, `name`, `lastConnectedAt`) while keeping compatibility with existing saved entries.
- [ ] **Step 4: Add unit tests to `RemoteProtocolTest.java` for `RemoteRelayClient` against an in-process mock HTTP loopback server** (covering `listInstances` self-filtering, `proxyCommand` success & error mapping, `streamProxyCommand` SSE + JSON-array + mid-stream cancellation, and `AUTH_REQUIRED` error). Run and verify PASS.

---

### Task 3: Embedded Loopback Relay Server (`RemoteRelayServer`) + Unit Tests

**Files:**
- Create: `app/src/main/java/com/agy/remote/RemoteRelayServer.java`

**Interfaces:**
- Consumes: `RelayWebSocket`, `RelayCodec`, `RemoteRelayClient`, `ThemeManager`, `MimeTypes`, `AssetReader`
- Produces:
  - `RemoteRelayServer(Context appContext, RemoteRelayClient relayClient)`:
    - `synchronized int start() throws IOException` (binds `127.0.0.1:45162`, fallback `45164`, then `0`)
    - `synchronized void stop()`
    - `int getPort()` / `String getOrigin()` / `String getRelayToken()`
    - `void setActiveTarget(String uuid, String name, String sessionId, String remoteBridgeToken, ThemeManager theme)`
    - `void cancelAllActiveStreams()`

- [ ] **Step 1: Implement `RemoteRelayServer.java`** serving:
  - `GET /` and `GET /index.html` with injected `window.__APP_CONFIG__` (`isRemoteControl: true`), `window.__AG_REMOTE_TARGET__` (`uuid`, `name`, `sessionId`, `wsUrl`), `window.__AG_REMOTE_BRIDGE_TOKEN__`, theme vars, and strict loopback CSP.
  - Static assets from `<filesDir>/web/` with canonical path-traversal guard (matching `LocalAssetServer`).
  - `GET /_agy_relay/ws?token=<relayToken>` upgrading to `RelayWebSocket`, dispatching concurrent `unary`, `stream`, and `cancel` messages on worker threads, synchronizing outbound WebSocket writes, and auto-cancelling all streams on close.
- [ ] **Step 2: Add WebSocket loopback integration test in `RemoteProtocolTest.java`** testing auth rejection (403 on bad token), valid upgrade, concurrent unary + streaming calls, and `cancel` aborting an active stream. Run and verify PASS.

---

### Task 4: Native Dual-WebView Host, Scoped Bridge & Activity Wiring

**Files:**
- Create: `app/src/main/java/com/agy/remote/RemoteWorkspaceBridge.java`
- Modify: `app/src/main/java/com/agy/remote/RemoteSessionHost.java`
- Modify: `app/src/main/java/com/agy/bridge/AndroidBridge.java`
- Modify: `app/src/main/java/com/agy/ui/MainActivity.java`

**Interfaces:**
- Consumes: `RemoteRelayServer`, `RemoteRelayClient`, `RemoteAuthClient`, `RemoteDesktopManager`, `ThemeManager`, `DesktopModePrefs`, `BackNavigator`, `OAuthManager`
- Produces:
  - `RemoteWorkspaceBridge` (`window.AgyRemoteBridge`, token-gated): `getWorkspaceState(token)`, `switchToLocal(token)`, `connectDesktop(token, uuid, name)`, `disconnectDesktop(token)`, `listRemoteDesktopInstances(token)`, `getRemoteConfig(token)`, `saveRemoteDesktop(token, json)`, `deleteRemoteDesktop(token, id)`
  - `AndroidBridge` additions: `getRemoteWorkspaceState(token)`, `listRemoteDesktopInstances(token)`, `switchToRemoteDesktop(token, uuid, name)`, `switchToLocalWorkspace(token)`, `disconnectRemoteDesktop(token)` (plus backwards-compatible `connectRemoteDesktop(token, urlOrUuid, name)`)
  - `RemoteSessionHost`: full-screen native WebView (zero browser toolbar!), instant `switchToLocal()` / `connectDesktop(uuid, name)` / `disconnectDesktop()`, per-Desktop WebStorage clearing on target UUID change, theme & Desktop Mode sync, memory trim cleanup, and state broadcast (`window.__onAgWorkspaceState && window.__onAgWorkspaceState(...)`) to both WebViews.

- [ ] **Step 1: Create `RemoteWorkspaceBridge.java`** (strictly scoped — zero local FS/Shizuku/exec methods).
- [ ] **Step 2: Rewrite `RemoteSessionHost.java`** as the full-screen Dual-WebView Native Remote Workspace host (removing browser toolbar and external browser loading completely, adding per-UUID WebStorage isolation, `BackNavigator` integration, `DesktopModePrefs` sync, and instant visibility toggling).
- [ ] **Step 3: Wire `RemoteAuthClient`, `RemoteRelayClient`, `RemoteRelayServer`, and `RemoteSessionHost` in `MainActivity.java` and `AndroidBridge.java`** (including `onTrimMemory`, `onResume`/`onPause`, `onBackPressed`, `setDesktopMode`, `refreshTheme`, `onDestroy`).
- [ ] **Step 4: Compile all Java sources via `01_gen_config.py` + `02_r_java.sh` + `03_compile_java.sh` and verify zero warnings/errors.**

---

### Task 5: Web `MessagePortTransport` Bridge, Workspace Switcher UI & Remote Guards

**Files:**
- Create: `web/src/patches/remote_desktop/transport.js`
- Create: `web/src/patches/remote_desktop/switcher.js`
- Modify: `web/src/patches/remote_desktop/config.js`
- Modify: `web/src/patches/remote_desktop/styles.js`
- Modify: `web/src/patches/remote_desktop/modal.js`
- Modify: `web/src/patches/remote_desktop/inject.js`
- Modify: `web/src/patches/remote_desktop/public-api.js`
- Modify: `web/src/core/fetch-rewrite.js`
- Modify: `web/src/patches/voice_input/config.js`
- Modify: `web/src/patches/voice_input/public-api.js`
- Modify: `web/src.manifest`

**Interfaces:**
- Consumes: `window.Android` (on Android workspace), `window.AgyRemoteBridge` (on Desktop workspace), `window.__APP_CONFIG__.isRemoteControl`, `window.__AG_REMOTE_TARGET__`
- Produces:
  - `transport.js`: hooks `window.addEventListener` before `main.js` loads, dispatches `INITIAL_CONFIG` with `MessageChannel.port2` when `c0d` subscribes, multiplexes `port1` `unary`/`stream`/`cancel` over `WebSocket(target.wsUrl)`.
  - `switcher.js`: renders native-themed `Android` ⇄ `Desktop (<name>)` segmented switcher pill inside both workspaces (sidebar top + compact floating/header pill when sidebar is closed on narrow viewports) and listens to `window.__onAgWorkspaceState`.
  - `modal.js`: upgraded Desktop Manager sheet with Online Desktops auto-discovery (`listRemoteDesktopInstances` + Refresh + Google sign-in hint if `AUTH_REQUIRED`), Saved Desktops, QR Scanner & URL Paste (connects natively in-app), and Disconnect action (removes browser fallback toggle).
  - `fetch-rewrite.js` & `voice_input`: guarded no-ops when `window.__APP_CONFIG__?.isRemoteControl === true`.

- [ ] **Step 1: Add `isRemoteControl` no-op guards in `web/src/core/fetch-rewrite.js` and `web/src/patches/voice_input/`.**
- [ ] **Step 2: Create `web/src/patches/remote_desktop/transport.js`** (MessagePort <-> multiplexed loopback WebSocket bridge).
- [ ] **Step 3: Update `config.js`, `styles.js`, `modal.js`, `inject.js`, `public-api.js`, create `switcher.js`, and register new fragments in `web/src.manifest`.**
- [ ] **Step 4: Run `bash web/build.sh` and `bash web/tests/selftest.sh` and verify all bundles pass `node --check` and `web/main.js` stays untouched.**

---

### Task 6: Documentation Sync, Full Verification & Local APK Build

**Files:**
- Modify: `app/README.md`
- Modify: `web/README.md`

- [ ] **Step 1: Update `app/README.md` and `web/README.md`** to document the new `com.agy.remote` classes (`RemoteAuthClient`, `RemoteRelayClient`, `RemoteRelayServer`, `RelayWebSocket`, `RelayCodec`, `RemoteWorkspaceBridge`, `RemoteSessionHost`) and `web/src/patches/remote_desktop/` (`transport.js`, `switcher.js`).
- [ ] **Step 2: Run all unit & module tests:**
  - `RemoteProtocolTest` (Java unit & WebSocket loopback tests)
  - `bash web/tests/selftest.sh`
  - `bash modules/builder/tests/run_all.sh`
- [ ] **Step 3: Build local APK (`bash build.sh`)** and verify `dist/antigravity.apk` is generated, aligned, and verified (`09_verify.sh`).
- [ ] **Step 4: Verify `git status` shows local-only changes (NO commits, NO push, NO GitHub release).**
