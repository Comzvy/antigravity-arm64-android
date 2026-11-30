# Native In-App Remote Desktop Workspace Design

**Date:** 2026-11-30  
**Status:** Ready for user approval (builder-checked)  
**Git Scope:** Local workspace only — do NOT commit, push, or publish a GitHub release yet.

---

## 1. Intent & Why

Currently, pairing with Desktop Antigravity in Settings ➔ Remote opens the external companion URL (`https://.../r/<instanceId>`) inside a browser-like overlay WebView (`RemoteSessionHost`) with a manual browser toolbar (`← Local | Remote · Desktop | ↻ | ↗`), or falls back to an external browser. Because Google blocks OAuth web login inside Android WebView (`disallowed_useragent`) and the companion site runs as a separate web page, the remote experience feels like an external browser rather than part of Antigravity.

The user wants Remote Desktop to run **directly inside the Antigravity Android app** (never via a browser) so that **Desktop projects and conversations** appear natively in the app and stay **strictly separated** from Android's local projects and conversations so they never mix.

---

## 2. Goals, Non-Goals, and Anti-Goals

### Goals
- Run Desktop Antigravity sessions natively inside the Android app using the app's own bundled Antigravity UI (`assets/web/index.html` + `generated/main.js`) — no external browser and no companion website login.
- Reuse the Android app's existing Google authentication via the local core's `GetHubOAuthAccessToken` RPC so no separate Google login is required.
- Automatically discover online Desktop Antigravity instances signed into the same Google account (`v1internal:listInstances`), while keeping QR code scanning and manual URL pasting (`https://.../r/<uuid>`) working natively in-app.
- Strictly separate **Android (Local)** and **Desktop (Remote)** projects, conversations, drafts, and UI state via an in-app **Workspace Switcher (`Android` ⇄ `Desktop`)** — and also prevent UI state from bleeding across different Desktop PCs.
- Instant switching between Android and an active Desktop session without losing scroll position, drafts, or active streams.
- Full Remote Control UI fidelity: conversations, projects, streaming responses, diffs, and artifact/image loading via `ReadFile` RPC (`isRemoteControl: true`).

### Non-Goals
- Combining Android and Desktop conversations inside a single unified sidebar list.
- WebRTC P2P mesh data-channel upgrade (`InitiateMeshSession` / ICE / DTLS) in v1 — HTTP/HTTPS cloud relay (`proxyCommand` + `streamProxyCommand`) works reliably across Wi-Fi and mobile networks without native WebRTC dependencies.
- Enabling core-side `enable-desktop-remote-control-federation` (verified in `liblanguage_server.so` to require an admin principal).
- Standalone Google OAuth for BYOK-only/signed-out users in v1 *(engineering call)*: Remote Control is a Google-account relay service, so signing into Google in Antigravity Android is a prerequisite (BYOK-only or signed-out users see a clear prompt to sign in with Google first).
- Voice dictation / Voice Mode inside the Desktop workspace in v1 *(engineering call)*: voice remains scoped to the Android local workspace; `voice_input.js` is guarded as a no-op when `isRemoteControl === true` so it never touches missing local bridges.
- Pushing commits or releasing builds to GitHub.

### Anti-Goals
- Never expose local `AndroidBridge` (filesystem, Shizuku, exec, OAuth files) to the Remote Desktop WebView.
- Never allow Android and Desktop (or Desktop A and Desktop B) `localStorage` or project/conversation lists to bleed into each other.
- Never open an external browser or render a browser-style address/toolbar for Remote Desktop sessions.
- Never modify upstream `web/main.js` directly (keep `web/main.js` pristine; only add modular scripts under `web/src/patches/` and `web/src/core/`).

---

## 3. Constraints

- **Android Sandbox & Zero External Dependencies:** Java code under `app/src/main/java/com/agy/remote/` must use standard Android/Java APIs (`ServerSocket`, `HttpsURLConnection`, `MessageDigest`, `org.json`, `android.util.Base64`) matching `SystemGatewayServer.java`, with zero new Gradle dependencies.
- **Network Security:** `app/src/main/res/xml/network_security_config.xml` already allows cleartext loopback on `127.0.0.1` and trusts `@raw/agy_core_cert` for loopback HTTPS calls to the local core.
- **Reserved Ports:** Never bind ports `45157`, `45158`, or `45160`. Bind `RemoteRelayServer` to a **stable non-reserved loopback port `45162`** (falling back to `45164`, then `0` if both are busy) so WebView origin storage doesn't leak orphaned directories across restarts.
- **No HTTP/1.1 6-Connection Starvation:** Because `main.js` holds 6+ simultaneous server-streaming RPCs open, all RPC traffic between the Desktop WebView and `RemoteRelayServer` MUST be multiplexed over a **single RFC 6455 loopback WebSocket** (`ws://127.0.0.1:<relayPort>/_agy_relay/ws`), never per-stream HTTP/1.1 `fetch()`.
- **Local Only:** Do not run `git commit`, `git push`, or create releases.
- **Documentation Sync:** Keep `app/README.md` and `web/README.md` updated with any new classes, bridges, or web modules.

---

## 4. Approaches Considered

| Approach | Summary | Trade-offs | Decision |
| :--- | :--- | :--- | :--- |
| **A. Dual-WebView Native Workspace + Local Multiplexed Relay Server** | Keep the Android WebView untouched on `https://127.0.0.1:<corePort>`. Run a second WebView on an isolated loopback origin `http://127.0.0.1:45162` loading the same bundled `assets/web/index.html` with `isRemoteControl: true`, wired via `main.js`'s built-in `MessagePortTransport` (`c0d`/`K_d`) over a single multiplexed loopback WebSocket (`RemoteRelayServer`) to Google's `listInstances` / `proxyCommand` / `streamProxyCommand`. Switch visibility instantaneously via an in-app `Android` ⇄ `Desktop` switcher. | **(+)** Instant 0ms switching, preserves both UI states, 100% origin & storage isolation, avoids HTTP/1.1 6-connection deadlock, uses official `MessagePortTransport` with zero fragile RPC patches to `main.js`. **(-)** Uses RAM of a second WebView while a Desktop session is active (freed on Disconnect). | **Chosen by user** |
| **B. Single-WebView Origin Reload Switch** | Same `RemoteRelayServer`, but reload the single main WebView between local core origin and remote relay origin on each switch. | **(+)** Lower peak RAM (~100–150 MB). **(-)** Full 2–4s SPA reload on every switch; loses open scroll/draft state. | Rejected |
| **C. Single Merged Sidebar (2 Sections)** | Show Android and Desktop projects together in one sidebar by patching `main.js` RPC routing per project/conversation ID. | **(+)** Both visible at once. **(-)** Deep fragile patches across minified `main.js` state stores; high regression risk on upgrades. | Rejected |

---

## 5. Architecture & Component Design

```
┌──────────────────────────────────────────────────────────────────────────┐
│                         Antigravity Android App                          │
│                                                                          │
│  ┌──────────────────────────────┐   ┌─────────────────────────────────┐  │
│  │  Android Workspace WebView   │   │  Desktop Workspace WebView      │  │
│  │  https://127.0.0.1:<core>    │   │  http://127.0.0.1:45162         │  │
│  │  (Local projects & chats)    │   │  (isRemoteControl = true)       │  │
│  │  [📱 Android] [🖥️ My-PC ●]  │◄─►│  [📱 Android] [🖥️ My-PC ●]     │  │
│  └──────────────┬───────────────┘   └───────────────┬─────────────────┘  │
│                 │                                   │ MessagePort ->     │
│                 │ ConnectRPC (local)                │ 1 multiplexed WS   │
│                 ▼                                   ▼                    │
│  ┌──────────────────────────────┐   ┌─────────────────────────────────┐  │
│  │  Local Core (language_server)│◄──┤  RemoteRelayServer (127.0.0.1)  │  │
│  │  • Local Android agents      │   │  • Serves bundled assets/web/   │  │
│  │  • GetHubOAuthAccessToken    │   │  • RFC 6455 WS mux (/_agy_relay │  │
│  │  • GetRemoteControlInfo      │   │    /ws?token=...)               │  │
│  └──────────────────────────────┘   │  • Unary -> /v1internal:proxy.. │  │
│                                     │  • Stream -> streamProxyCommand │  │
│                                     │  • List -> listInstances        │  │
│                                     └───────────────┬─────────────────┘  │
└─────────────────────────────────────────────────────┼────────────────────┘
                                                      │ HTTPS + OAuth Bearer
                                                      ▼
                                    Google Cloud Code Relay API
                                    (daily-cloudcode-pa / cloudcode-pa)
                                                      │
                                                      ▼
                                       Desktop Antigravity Instance
                                       (Remote Control enabled)
```

### 5.1 OAuth Token & Self-Instance Discovery (`com.agy.remote.RemoteAuthClient`)
- Fetches a fresh Google OAuth access token from the local core over loopback HTTPS:
  - `POST https://127.0.0.1:<corePort>/exa.language_server_pb.LanguageServerService/GetHubOAuthAccessToken`
  - Headers: `Content-Type: application/json`, `Connect-Protocol-Version: 1`, `X-Codeium-Csrf-Token: <csrfToken>`
  - Body: `{}`
  - Response: `{ "accessToken": "...", "expiry": "2026-..." }`
- Caches `(accessToken, expiryMillis)` in memory; refreshes when within 60 seconds of expiry or upon an upstream HTTP 401 response (single retry).
- If the local core has no Google OAuth token (user signed out or BYOK-only mode), returns a structured `AUTH_REQUIRED` error so the Desktop Manager sheet displays a clear prompt (`"Sign in with Google in Antigravity Android first to use Remote Desktop"`).
- Also queries `POST .../GetRemoteControlInfo` (`{}`) once per session (cached) to read this Android device's own `instanceId` (if enabled), filtering Android itself out of `listInstances`.
- Trusts the local core TLS certificate using Android's standard `HttpsURLConnection` (already backed by `@raw/agy_core_cert` in `network_security_config.xml`).

### 5.2 Cloud Relay Client (`com.agy.remote.RemoteRelayClient`)
- Upstream base URLs (ordered):
  1. `https://daily-cloudcode-pa.googleapis.com`
  2. `https://cloudcode-pa.googleapis.com` (fallback on 404/transport failure; remembers working host per session)
- Common upstream headers:
  - `Authorization: Bearer <accessToken>`
  - `Content-Type: application/json`
  - `User-Agent: antigravity/<CORE_VERSION>`
- **Instance Discovery (`listInstances`):**
  - `POST <base>/v1internal:listInstances`, body `{}`
  - Parses `instances[]`: `{ uuid, metadata: { name, version, supportsChunking, webrtcMeshReady }, status, statusLastUpdatedAt }`.
  - Excludes this Android device's own `instanceId`.
  - Maps status enum (`INSTANCE_STATUS_CONNECTED` → `online`, `INSTANCE_STATUS_IDLE` → `idle`, `INSTANCE_STATUS_DISCONNECTED` → `offline`).
- **Unary Proxy (`proxyCommand`):**
  - `POST <base>/v1internal:proxyCommand`
  - Request JSON:
    ```json
    {
      "targetInstanceUuid": "<uuid>",
      "rpcPath": "/exa.language_server_pb.LanguageServerService/<Method>",
      "payload": "<base64 of request body bytes>",
      "headers": {
        "content-type": "application/json",
        "x-is-streaming": "false"
      }
    }
    ```
  - Response JSON: `{ "payload": "<base64 of response body bytes>", "headers": { ... } }`.
  - **Error & Status Mapping (resolves `ProxyCommandResponse` status contract):**
    1. If outer HTTP status != 200, parses Google API error `{ error: { code, message, status } }`, maps status string (`NOT_FOUND`→5, `DEADLINE_EXCEEDED`→4, `PERMISSION_DENIED`→7, `UNAUTHENTICATED`→16, `UNIMPLEMENTED`→12, `UNAVAILABLE`→14, etc.) to `canonicalCode`, and returns an error result.
    2. If outer HTTP status == 200, inspects returned `headers` for any upstream status header (`x-http-status` / `x-proxy-status` / `status` / `:status`) != 200; if present, parses ConnectRPC JSON error `{ "code": "...", "message": "..." }` from decoded `payload` and returns an error result with mapped `canonicalCode`.
    3. Otherwise Base64-decodes `payload` and returns raw bytes + `headers` as a success result.
  - **Chunking contract:** `supportsChunking` / `requestChunkReassembler` live on the Desktop-to-Boq `webChannelHandlerV2` leg and are handled transparently by Google's Boq relay; `ReadFile` already performs offset-based pagination in `main.js`, so no client-side chunk reassembly is needed in `RemoteRelayClient`.
- **Streaming Proxy (`streamProxyCommand`):**
  - `POST <base>/v1internal:streamProxyCommand?alt=sse` (with automatic fallback to incremental JSON-array streaming if response `Content-Type` is not `text/event-stream`).
  - Request JSON: same `ProxyCommandRequest` shape, with `headers["content-type"] = "application/connect+proto"`, `headers["x-is-streaming"] = "true"`, and `payload` set to Base64 of the 5-byte Connect envelope + protobuf bytes provided by `main.js`.
  - Reads upstream incrementally:
    - SSE (`text/event-stream`): parses `data:` JSON objects (`ProxyCommandResponse`), Base64-decodes `payload`, and emits each chunk immediately.
    - JSON-array fallback: uses an incremental brace-depth JSON object extractor over the `InputStream` to emit each `{ ... }` `ProxyCommandResponse` chunk immediately.
  - Note: Streaming ConnectRPC errors arrive naturally inside Connect end-of-stream trailer frames (`flags === 2`) and are already handled by `main.js`'s `J_d` / `z_d`; outer non-200 HTTP errors or broken connections emit `{ kind: "error", ... }`.
  - Supports immediate cancellation (`HttpURLConnection.disconnect()` + stream close) when the client sends `cancel` or disconnects.

### 5.3 Embedded Loopback Relay Server (`com.agy.remote.RemoteRelayServer` + `RelayWebSocket`)
- Pure Java `ServerSocket` bound strictly to `127.0.0.1:45162` (fallback `45164`, then `0`), daemon worker thread pool, started lazily on first Desktop connection and stopped on `MainActivity.onDestroy()` / disconnect cleanup.
- Generates a per-process random 256-bit hex `relayToken` required on the WebSocket upgrade (`/_agy_relay/ws?token=<relayToken>`) and any API route; rejects missing/mismatched tokens with HTTP 403.
- **Routes:**
  - `GET /` and `GET /index.html`: reads `assets/web/index.html`, injects the Remote Desktop boot config (`window.__APP_CONFIG__` with `isRemoteControl: true`, `window.__AG_REMOTE_TARGET__ = { uuid, name, relayToken, sessionId, wsUrl }`, theme config, CSP allowing `connect-src 'self' ws://127.0.0.1:<relayPort> http://127.0.0.1:<relayPort> https:`) ahead of `<head>`.
  - `GET /<asset-path>`: serves static web assets from `<filesDir>/web/` with canonical-path traversal protection (matching `LocalAssetServer.java`).
  - `GET /_agy_relay/ws?token=<relayToken>` (HTTP Upgrade → RFC 6455 WebSocket):
    - Pure-Java RFC 6455 handshake (`SHA-1` + `Base64` `Sec-WebSocket-Accept`) and frame encoder/decoder (`TEXT`, `BINARY`, `PING`/`PONG`, `CLOSE`, fragmented frames, masked client frames).
    - **Single multiplexed connection** carrying ALL unary & streaming RPCs concurrently (completely eliminating Chromium's 6-connection HTTP/1.1 limit!):
      - **Client → Server (JSON text frame):**
        - `{ "type": "unary", "id": 1, "targetUuid": "...", "path": "/exa.../Method", "headers": {...}, "bodyB64": "..." }`
        - `{ "type": "stream", "id": 2, "targetUuid": "...", "path": "/exa.../Method", "headers": {...}, "bodyB64": "..." }`
        - `{ "type": "cancel", "id": 2 }` → immediately cancels the upstream `HttpURLConnection` for `id: 2` in `activeStreams` map.
      - **Server → Client (synchronized JSON text frame):**
        - `{ "type": "data", "id": 1, "chunkB64": "...", "headers": {...} }`
        - `{ "type": "done", "id": 2 }`
        - `{ "type": "error", "id": 1, "status": 503, "errorText": "...", "canonicalCode": 14 }`
    - Closing the WebSocket automatically cancels all in-flight streams for that connection.

### 5.4 Built-In `MessagePortTransport` Shim (`web/src/patches/remote_desktop/transport.js`)
- Loaded via `remote_desktop.js` (before `main.js` runs). Activates **only** when `window.__APP_CONFIG__?.isRemoteControl === true && window.__AG_REMOTE_TARGET__`.
- **Zero-race `INITIAL_CONFIG` handshake:**
  - Wraps `window.addEventListener` before `main.js` loads to detect the exact moment `main.js`'s `c0d` (`XChannelTransport`) registers its `"message"` listener, then posts `INITIAL_CONFIG` (`remoteControlVersion: "v2"`, `messagePortEnabled: true`, `binaryUnaryEnabled: false`, `voiceTransportEnabled: false`, `portSessionId`) with `channel.port2`.
  - Since the Remote WebView is a top-level document (`window === window.parent`), `c0d`'s `event.source === window.parent` check passes natively.
- **WebSocket Multiplexer Client:**
  - Opens a single `WebSocket(target.wsUrl)` to `ws://127.0.0.1:<relayPort>/_agy_relay/ws?token=...`, queueing early `port1` requests until `ws.readyState === OPEN` and auto-reconnecting cleanly on transient loopback drops.
  - Translates `port1` `unary` / `stream` / `cancel` messages to WebSocket frames (Base64-encoding/decoding `Uint8Array` payloads cleanly) and posts `{ sessionId, id, kind: "data" | "done" | "error", ... }` back to `port1`.
- **Guards in existing web modules:**
  - `web/src/core/fetch-rewrite.js`: no-op when `window.__APP_CONFIG__?.isRemoteControl === true` so no request is rewritten to Android's local core.
  - `web/src/patches/voice_input/*`: early-return no-op when `window.__APP_CONFIG__?.isRemoteControl === true` (v1 non-goal).

### 5.5 Dual-WebView Workspace Host (`com.agy.remote.RemoteSessionHost` & `RemoteWorkspaceBridge`)
- Replaces the old external-URL browser WebView (`topBar` with `← Local / ↻ / ↗` removed completely).
- Hosts a full-screen isolated `remoteWebView` inside `MainActivity`'s `rootLayout` (initially `View.GONE`), with:
  - Separate origin (`http://127.0.0.1:45162/`), strictly isolated from Android's `https://127.0.0.1:<corePort>/`.
  - **Per-Desktop storage isolation *(engineering call)*:** Persists UI state when reconnecting to the *same* Desktop UUID, and explicitly clears the remote origin's WebStorage (`WebStorage.getInstance().deleteOrigin(...)` + `localStorage.clear()` before reload) whenever switching to a *different* Desktop UUID (never touching Android's origin).
  - Scoped `RemoteWorkspaceBridge` JS interface exposed as `window.AgyRemoteBridge` (token-gated, exposing ONLY workspace switching, instance discovery, saved desktop config, theme sync, and remote manager state — NEVER local file/shell/Shizuku APIs).
  - `WebViewClient` locked strictly to `127.0.0.1:<relayPort>` (any external `https://` link clicked inside a Desktop chat opens via `OAuthManager.openInBrowser` without hijacking the workspace).
  - `WebChromeClient` wired to `MainActivity`'s file chooser & permission callbacks, and `DownloadListener` wired to `FileDownloader`.
  - Theme (`ThemeManager`) and Desktop Mode (`DesktopModePrefs`) synced in lockstep with the local Android WebView.
- **Switching semantics:**
  - `connectDesktop(uuid, name)`: starts `RemoteRelayServer` if needed; if already connected to the *same* `uuid`, simply shows `remoteWebView` and hides `webViewHost` (0ms instant switch). If connecting to a *new* `uuid`, clears the remote origin's WebStorage, cancels prior streams, loads `http://127.0.0.1:<relayPort>/?hostTheme=...&target=<uuid>`, shows `remoteWebView`, and broadcasts workspace state to both WebViews.
  - `switchToLocal()`: hides `remoteWebView` (keeping it alive & warm while connected) and shows `webViewHost` immediately; updates switcher state in both WebViews.
  - `disconnectDesktop()`: cancels active streams on `RemoteRelayServer`, destroys `remoteWebView` to free RAM, returns to `webViewHost`, and updates switcher state.
  - `MainActivity.onBackPressed()`: routes `BackNavigator` to whichever WebView is currently visible (Android or Desktop).

### 5.6 In-App Workspace Switcher & Desktop Manager UI (`web/src/patches/remote_desktop/*`)
- **Workspace Switcher Pill (injected cleanly into both Android and Desktop UIs):**
  - Rendered as a slim, native-themed segmented switcher pinned inside the sidebar top header (and visible as a compact pill when the sidebar is collapsed on mobile):
    - **`Android`** pill — switches immediately to the local Android workspace.
    - **`Desktop`** (or **`<Desktop Name>`** + colored status dot when connected) pill — if already connected, switches immediately to the Desktop workspace; if not connected, opens the Desktop Manager sheet.
    - Compact **`▾` / `+`** button next to the Desktop pill to open the Desktop Manager / Switcher sheet at any time (even while already on Desktop, to switch PCs or disconnect).
  - Active workspace is unmistakably highlighted so the user always knows whether they are viewing **Android** or **Desktop (`<name>`)**.
- **Desktop Manager Sheet (replaces old Settings ➔ Remote modal, still accessible via Settings ➔ Remote too):**
  - **Online Desktops (Auto-Detected):** Calls `listRemoteDesktopInstances` with a Refresh button; shows each discovered Desktop's name, online/idle status dot, version, and one-tap **Connect** (or **Active** / **Disconnect** if currently connected). If not signed into Google on Android, shows a clear `"Sign in with Google first"` hint.
  - **Saved / Paired Desktops:** Persisted in `RemoteDesktopManager` (`SharedPreferences`), supporting one-tap Connect, Rename, and Delete.
  - **Pair via QR / Link:** Keeps live camera QR scanner, QR image file picker, and manual URL paste (`https://.../r/<uuid>`), extracting `uuid` and connecting directly inside the app via the native relay (never opening a browser).
  - Removes the legacy `"Open remote desktop inside Antigravity app"` browser-fallback checkbox.

---

## 6. Decisions Made vs. Left to the Builder

### Decided Here
- **Architecture:** Pendekatan A (Dual-WebView Native Workspace + Local Multiplexed WebSocket Relay Server + `MessagePortTransport`).
- **Local Transport Multiplexing *(engineering call)*:** Single pure-Java RFC 6455 loopback WebSocket (`ws://127.0.0.1:45162/_agy_relay/ws`) to avoid Chromium's 6-connection HTTP/1.1 deadlock across simultaneous streams.
- **Per-Desktop Storage Isolation *(engineering call)*:** Stable port `45162` so same-Desktop UI prefs survive reconnects, with automatic remote-origin WebStorage clear when switching to a different Desktop UUID.
- **Auth Prerequisite *(engineering call)*:** Reuse Android's signed-in Google session via `GetHubOAuthAccessToken` (no standalone BYOK-only Remote OAuth in v1).
- **Voice Scope *(engineering call)*:** Voice input/Voice Mode stays scoped to Android local workspace in v1; `voice_input.js` is guarded when `isRemoteControl === true`.
- **Discovery & Pairing:** Both auto-discovery (`v1internal:listInstances`) AND QR/URL pairing (`https://.../r/<uuid>`).
- **Git Policy:** Keep all changes uncommitted locally; no push or GitHub release.

### Left to the Builder
- Exact CSS spacing, responsive breakpoints, and sidebar DOM anchor selectors for injecting the Workspace Switcher pill cleanly across mobile & desktop viewport modes.
- Exact retry/backoff intervals for transient HTTP/WebSocket errors and OAuth token refresh edge cases.
- Unit test harness structure (matching existing repo test scripts) and `web/tests/selftest.sh` additions.
- Exact error banner copy when a Desktop goes offline mid-session or when `listInstances` returns an empty list.

---

## 7. Risks & Verification Plan

| Risk | Mitigation |
| :--- | :--- |
| Upstream `streamProxyCommand` framing format differs slightly between SSE (`?alt=sse`) and raw JSON-array chunking | Support both SSE `data:` frame parsing and incremental JSON-array object parsing in `RemoteRelayClient`, plus log exact response `Content-Type` and status on any decode failure for quick diagnosis. |
| Upstream host uses `cloudcode-pa.googleapis.com` vs `daily-cloudcode-pa.googleapis.com` depending on account/tier | Probe `daily-cloudcode-pa.googleapis.com` first (matching Antigravity v2.36.0 core) and fall back to `cloudcode-pa.googleapis.com` on 404/transport failure. |
| `main.js` `c0d` listener timing race on `INITIAL_CONFIG` | Wrap `window.addEventListener` before `main.js` loads to detect the exact moment `c0d` registers its `"message"` listener, and only then post `INITIAL_CONFIG` with `channel.port2`. |
| WebView RAM pressure while Desktop session is open | Destroy `remoteWebView` completely on Disconnect and on `onTrimMemory` when hidden in background (transparently reconnecting on next tap). |

### Verification Plan (Local Only)
1. Run `bash web/build.sh` and `bash web/tests/selftest.sh` (verifies `web/main.js` stays unmodified and all generated patches pass `node --check`).
2. Run Java unit tests covering `RelayWebSocket` (RFC 6455 handshake + frame encode/decode), `RemoteRelayClient` (SSE + JSON-array chunk streaming, Base64 payload roundtrip, error/status mapping, self-instance filtering), `RemoteDesktopManager` (UUID extraction, config persistence), and `RemoteRelayServer` (token auth, WS multiplexing, stream cancellation, static asset path traversal guard).
3. Run `bash test_all_modules.sh` and build the local APK (`bash build.sh --fast` or full build) without committing or pushing to GitHub.
4. Smoke-test on the local environment to verify `GetHubOAuthAccessToken` + `listInstances` cleanly.
