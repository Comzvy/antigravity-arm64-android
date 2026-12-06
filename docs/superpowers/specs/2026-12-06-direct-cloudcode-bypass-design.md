# Direct CloudCode Bypass (Google-Only HTTP/2) & `LoopbackHttpProxy` TCP Keepalive Design

**Date:** 2026-12-06  
**Status:** Ready for user approval  
**Scope:** Small architectural change (~5 Java files + unit tests + `app/README.md`, zero external dependencies)

---

## 1. Intent & Why

Currently, `com.agy` unconditionally routes all `language_server` LLM traffic through the local Java reverse proxy (`http://127.0.0.1:45160/cloudcode` → `CloudCodeHybridProxy.java` → Android `HttpsURLConnection`), even when the user is running a single Google account with BYOK disabled.

Live inspection on Pixel 8a (Android 17, API 37, carrier CGNAT) proved two root causes behind `com.agy`'s stalls compared to direct Go clients like `id.vern.antigravity`:
1. Android's framework `HttpsURLConnection` (`/apex/com.android.art/javalib/okhttp.jar` → `com.android.okhttp.HttpsHandler`) forces **`HTTP_1_1_ONLY`** with no HTTP/2 multiplexing or HTTP/2 `PING` frames, downgrading Google Cloud Code SSE streams from native Go HTTP/2 (`h2`) to HTTP/1.1.
2. `CoreEnvironment.java` exports `HTTPS_PROXY=http://127.0.0.1:45160` (`LoopbackHttpProxy.handleConnect`), whose raw TCP `CONNECT` tunnel sockets currently enable **zero TCP keepalive** (observed via `ss -tnpo` with 3 idle `:443` sockets lacking keepalive timers and 1 stalled `FIN-WAIT-1` socket).

By bypassing `CloudCodeHybridProxy` whenever Google-only mode does not need BYOK injection or seamless account-override headers—and adding kernel TCP keepalive tuning to `LoopbackHttpProxy`—`language_server` communicates with Google over **100% end-to-end native Go TLS + HTTP/2 (`h2`)** through Android's native DNS `CONNECT` tunnel, while dynamically re-engaging `CloudCodeHybridProxy` via `SetCloudCodeURL` without restarting if BYOK is enabled or an account is switched mid-session.

---

## 2. Goals, Non-Goals, and Anti-Goals

### Goals
- Boot `language_server` in **Direct Google HTTP/2 mode** (omitting `--cloud_code_endpoint` and `CLOUD_CODE_URL`) whenever Google OAuth is active, BYOK has no enabled usable profiles, and no seamless account-switch override is active.
- Preserve **zero-restart** dynamic switching into `CloudCodeHybridProxy` via `SetCloudCodeURL` when the user enables BYOK (`AndroidBridge.saveAiConfig`) or switches Google accounts (`GoogleAccountManager.switchToAccount`).
- Dynamically switch **back** to Direct Google HTTP/2 (`https://daily-cloudcode-pa.googleapis.com`) via `SetCloudCodeURL` when the user disables BYOK while no account-switch override is active, without restarting `language_server` (and without touching `SetCloudCodeURL` if `language_server` is already in unpinned direct mode).
- Apply Linux kernel TCP keepalive + user-timeout tuning (`SO_KEEPALIVE`, `TCP_KEEPIDLE=30s`, `TCP_KEEPINTVL=10s`, `TCP_KEEPCNT=3`, best-effort `TCP_USER_TIMEOUT=60s`) to every `LoopbackHttpProxy.handleConnect` upstream socket using a single shared pure-Java helper (`com.agy.net.TcpKeepAlive`).
- Keep zero external Java/Rust dependencies and preserve `LoopbackHttpProxy`'s zero-`android.*`-import contract for pure-JVM unit testing.

### Non-Goals
- Replacing `HttpsURLConnection` inside `CloudCodeHybridProxy` with OkHttp 4.x (deferred unless Hybrid BYOK / post-switch traffic still exhibits stalls in practice with the `ac8d9d8` 30s keepalive + 5m timeout fix).
- Changing No-Login BYOK Gateway mode (`!hybridMode`, routed via `AGY_LLM_GATEWAY_URL`).
- Removing `HTTPS_PROXY=http://127.0.0.1:<gwPort>` from `CoreEnvironment.java` (kept so `language_server` and static Go plugin CLIs like `gdrive` continue using Android's native `InetAddress.getByName` DNS across Wi-Fi/cellular switches).
- Modifying web UI (`web/`) or native ELF patches (`modules/patches/`).

### Anti-Goals
- Never break seamless Google account switching, Hybrid BYOK coexistence, Hybrid Orchestrator (`1650`), or No-Login BYOK mode.
- Never introduce `android.*` compile-time imports into `LoopbackHttpProxy.java` or `com.agy.net.TcpKeepAlive`.
- Never send `SetCloudCodeURL("")` (verified in `liblanguage_server.so` that empty/schemeless URLs fail with `missing scheme: use http:// or https://`).
- Never call `SetCloudCodeURL` unnecessarily when `language_server` is already running in unpinned native direct mode (preserves `UseAICodeMendel` / `aicode.googleapis.com` default routing).

---

## 3. Constraints

- **Zero External Dependencies:** `modules/builder/03_compile_java.sh` compiles with `javac -source 1.8 -target 1.8` against `tools/android.jar` only; no Gradle or third-party JARs.
- **Android API 24–37 Compatibility:** Kernel socket tuning must work safely on API 29+ (`ParcelFileDescriptor.fromSocket` returns a dup'd FD safe to close), API 24–28 (`getFileDescriptor$` without taking ownership), and non-Android JVMs (`jdk.net.ExtendedSocketOptions`).
- **Dual-Runtime Verification:** All affected unit tests (`HybridProxyTest`, `AiFailoverTest`, `LoopbackHttpProxyTest`) must compile and pass on both Android ART (`app_process64`) and OpenJDK JVM (`LoopbackHttpProxyTest` without `android.jar` runtime).
- **Documentation Sync:** Update `app/README.md` to document `com.agy.net.TcpKeepAlive`, dynamic direct-bypass routing, and `LoopbackHttpProxy` keepalive support.

---

## 4. Approaches Considered

| Approach | Summary | Trade-offs | Decision |
| :--- | :--- | :--- | :--- |
| **Opsi 1: Dynamic Direct-Bypass (Google-Only) + `LoopbackHttpProxy` Keepalive** | Omit `--cloud_code_endpoint` / `CLOUD_CODE_URL` when Google-only (BYOK off/empty, no account override) so Go speaks native HTTP/2 end-to-end through `LoopbackHttpProxy` `CONNECT`; dynamically route to `CloudCodeHybridProxy` via `SetCloudCodeURL` only when BYOK or account-switch needs it; share kernel TCP keepalive tuning across both `LoopbackHttpProxy` and `CloudCodeHybridProxy`. | **(+)** Zero new dependencies, small clean diff (~120 net LOC), matches `id.vern.antigravity` native Go HTTP/2 for daily single-account Google usage, also fixes un-kept-alive `HTTPS_PROXY` tunnels. **(-)** Active Hybrid BYOK / post-switch sessions still use `HttpsURLConnection` HTTP/1.1 (protected by `ac8d9d8` 30s keepalive + 5m timeout) until restart. | **Chosen by user** |
| **Opsi 2: Vendor OkHttp 4.x JARs into `CloudCodeHybridProxy`** | Bundle `okhttp`, `okio`, and `kotlin-stdlib` JARs into `tools/libs/` and CI, replacing `HttpsURLConnection` with OkHttp HTTP/2 + 20s `pingInterval`. | **(+)** Full HTTP/2 + `PING` even inside Hybrid BYOK and post-switch modes. **(-)** Breaks zero-dependency Java build, adds ~2–3 MB APK/DEX and CI JAR pinning complexity; still needs `LoopbackHttpProxy` keepalive separately. | Deferred |
| **Opsi 3 (Dropped): Rust HTTP/2 Reverse Proxy in `rust/`** | Add `tokio` + `hyper` + `rustls` to `rust/` workspace. | **(-)** `rust/` is 100% stdlib-only (`Cargo.lock` 366B); pulling 100+ async/TLS crates would bloat binary size and CI compile time disproportionately. | Rejected |

---

## 5. Component & Flow Design

```
Boot / Config Change
        │
        ▼
AiModelManager.shouldUseLocalCloudCodeProxy(hybridMode, byokEnabled, usableProfiles, hasAccountOverride)
        │
        ├── false (Google-only, BYOK off/empty, no account override)
        │     ├─ Boot: omit --cloud_code_endpoint & remove CLOUD_CODE_URL
        │     ├─ Runtime (was proxied): SetCloudCodeURL("https://daily-cloudcode-pa.googleapis.com")
        │     ├─ Runtime (already direct): no-op (keep native unpinned default + UseAICodeMendel)
        │     └─ Traffic: Go language_server ──(TLS + HTTP/2 end-to-end)──► LoopbackHttpProxy CONNECT
        │                                                                      (SO_KEEPALIVE + 30s/10s/3 + 60s userTimeout)
        │                                                                      ──► Google Cloud Code / AICode
        │
        └── true (Hybrid BYOK active OR seamless account switch override)
              ├─ Boot: --cloud_code_endpoint & CLOUD_CODE_URL = http://127.0.0.1:<gwPort>/cloudcode
              ├─ Runtime: SetCloudCodeURL("http://127.0.0.1:<gwPort>/cloudcode/s<epoch>")
              └─ Traffic: Go language_server ──► CloudCodeHybridProxy (30s/10s/3 keepalive + 5m timeout) ──► Google / BYOK
```

### 5.1 Shared Pure-Java Keepalive Helper (`app/src/main/java/com/agy/net/TcpKeepAlive.java`) *(engineering call)*
- Zero `android.*` compile-time imports so `LoopbackHttpProxy` remains pure-JVM testable.
- Houses the single source of truth for constants (`TCP_KEEPIDLE_SEC = 30`, `TCP_KEEPINTVL_SEC = 10`, `TCP_KEEPCNT_PROBES = 3`, `TCP_USER_TIMEOUT_MS = 60_000`) and Linux ABI option IDs (`IPPROTO_TCP = 6`, `TCP_KEEPIDLE = 4`, `TCP_KEEPINTVL = 5`, `TCP_KEEPCNT = 6`, `TCP_USER_TIMEOUT = 18`).
- Provides `configure(Socket s)` (calls `s.setKeepAlive(true)`, then reflection-based Android API 29+ `ParcelFileDescriptor.fromSocket` + `Os.setsockoptInt`, API 24–28 `getFileDescriptor$` + `Os.setsockoptInt`, or `jdk.net.ExtendedSocketOptions` fallback) and `applyLinuxOptions(IntSockOptSetter)` for deterministic unit testing.
- `CloudCodeHybridProxy.KeepAliveSSLSocketFactory` delegates to `TcpKeepAlive.configure(Socket)` (removing duplicated reflection/option code while preserving existing package-private test hooks).

### 5.2 `LoopbackHttpProxy.java` (`CONNECT` Tunnel Keepalive)
- In `LoopbackHttpProxy.handleConnect(...)`:
  - Call `TcpKeepAlive.configure(upstream)` right after `connectUpstream(...)` succeeds (before/alongside `setSoTimeout(0)` and `setTcpNoDelay(true)`).
  - Enable `clientSocket.setKeepAlive(true)` on the loopback peer socket as well.
- Plain `handleHttpForward(...)` remains short-lived with `HTTP_READ_TIMEOUT_MS = 30_000` (no change needed).

### 5.3 Boot-Time Direct-Bypass Gate (`AiModelManager.java` & `RuntimeManager.java`)
- Add pure testable gate in `AiModelManager`:
  ```java
  static boolean shouldUseLocalCloudCodeProxy(boolean hybridMode,
                                              boolean byokEnabled,
                                              int usableByokProfileCount,
                                              boolean hasSwitchedAccountOverride) {
      return hybridMode && ((byokEnabled && usableByokProfileCount > 0) || hasSwitchedAccountOverride);
  }
  ```
  Plus context helper `AiModelManager.shouldUseLocalCloudCodeProxy(Context context, boolean hasSwitchedAccountOverride)`.
- **`RuntimeManager.coreCommand()`**:
  - Check `AiModelManager.shouldUseLocalCloudCodeProxy(appContext, CloudCodeHybridProxy.hasSwitchedAccountOverride())`.
  - Add `--cloud_code_endpoint http://127.0.0.1:<gwPort>/cloudcode` **only** when `true`; omit both args when `false`.
- **`AiModelManager.applyEnvironment(Context, Map<String, String>)`**:
  - Compute `boolean useProxy = shouldUseLocalCloudCodeProxy(appContext, CloudCodeHybridProxy.hasSwitchedAccountOverride())`.
  - Call `CloudCodeHybridProxy.setCoreRoutedThroughProxy(useProxy)`.
  - If `useProxy`: `env.put("CLOUD_CODE_URL", "http://127.0.0.1:" + gwPort + "/cloudcode")`.
  - Else: `env.remove("CLOUD_CODE_URL")` (applies cleanly to both Direct Google-only mode and No-Login BYOK Gateway mode, which uses `AGY_LLM_GATEWAY_URL`).

### 5.4 Runtime Dynamic Switching (`CloudCodeHybridProxy.java`)
- Track `private static volatile boolean coreRoutedThroughProxy = false;` (reset on `clearSwitchedAccountOverride()` and updated by `applyEnvironment` / `invalidateCoreCaches`).
- Add `public static boolean hasSwitchedAccountOverride()` and pure helper:
  ```java
  static String resolveRuntimeCloudCodeUrl(boolean wantProxy,
                                           boolean currentlyProxied,
                                           int gwPort,
                                           int nextEpoch) {
      if (wantProxy) {
          return "http://127.0.0.1:" + gwPort + "/cloudcode/s" + nextEpoch;
      }
      return currentlyProxied ? CLOUDCODE_HOSTS[0] : null;
  }
  ```
- In `invalidateCoreCaches(Context)`:
  - Compute `wantProxy = AiModelManager.shouldUseLocalCloudCodeProxy(app, hasSwitchedAccountOverride())`.
  - Resolve target URL via `resolveRuntimeCloudCodeUrl(wantProxy, coreRoutedThroughProxy, gwPort, ...)`.
  - If `targetUrl == null`: log debug and return `true` without calling `SetCloudCodeURL` (core is already direct & unpinned).
  - Otherwise POST `SetCloudCodeURL` with `targetUrl`; on HTTP `2xx`, update `coreRoutedThroughProxy = wantProxy`.

### 5.5 Verification Plan
- **Unit Tests (ART `app_process64` + OpenJDK JVM):**
  - `HybridProxyTest`: test `shouldUseLocalCloudCodeProxy` (all 8 boolean combinations) and `resolveRuntimeCloudCodeUrl` (direct→direct no-op `null`, direct→proxy `/cloudcode/sN`, proxy→proxy `/cloudcode/s(N+1)`, proxy→direct `https://daily-cloudcode-pa.googleapis.com`), plus existing 113 assertions.
  - `LoopbackHttpProxyTest`: verify `CONNECT` upstream socket has `SO_KEEPALIVE` + `TCP_KEEPIDLE=30`/`TCP_KEEPINTVL=10`/`TCP_KEEPCNT=3` tuned (via `Os.getsockoptInt` on ART, `ExtendedSocketOptions` on JVM) and `LoopbackHttpProxy` still compiles & passes on pure JVM without `android.jar` runtime.
- **Live Device Check (post-build):**
  - Confirm `core.log` in Google-only mode no longer logs `Overriding CloudCodeServerURL via CLOUD_CODE_URL: "http://127.0.0.1:45160/..."`.
  - Confirm `ss -tnpo` shows `timer:(keepalive, <=30sec, 0)` on `LoopbackHttpProxy` upstream `:443` sockets.
  - Confirm enabling BYOK or switching Google account live in Settings still switches seamlessly via `SetCloudCodeURL` without restarting core.

---

## 6. Engineering Calls Made & Open Items

- **Engineering calls (confirm or override):**
  1. Extract shared zero-`android.*` `com.agy.net.TcpKeepAlive` helper so `LoopbackHttpProxy` and `CloudCodeHybridProxy` share one keepalive implementation without breaking pure-JVM tests.
  2. When transitioning from Proxy → Direct at runtime (BYOK toggled OFF with no account override), use `https://daily-cloudcode-pa.googleapis.com` for `SetCloudCodeURL` (since empty URL is rejected by `language_server`), while keeping boot-time Direct mode completely unpinned (`CLOUD_CODE_URL` omitted).
  3. Keep `HTTPS_PROXY` routed via `LoopbackHttpProxy` (now with kernel TCP keepalive) rather than adding Google hosts to `NO_PROXY`, preserving Android native DNS reliability on network handovers.
- **Left to the implementation plan (`writing-plans`):** exact line-by-line edits, test cases, and `app/README.md` sync.
