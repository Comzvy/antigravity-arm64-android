# Direct CloudCode Bypass & `LoopbackHttpProxy` Keepalive Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Bypass `CloudCodeHybridProxy` so Google-only sessions talk directly from Go `language_server` to Google over native HTTP/2 (`h2`) via `LoopbackHttpProxy`, while adding Linux kernel TCP keepalive tuning to `LoopbackHttpProxy` and preserving zero-restart dynamic switching to/from `CloudCodeHybridProxy` via `SetCloudCodeURL`.

**Architecture:** Extract a zero-`android.*`-import `com.agy.net.TcpKeepAlive` helper shared by `LoopbackHttpProxy.handleConnect` and `CloudCodeHybridProxy.KeepAliveSSLSocketFactory`. Gate `--cloud_code_endpoint` and `CLOUD_CODE_URL` at core boot behind `AiModelManager.shouldUseLocalCloudCodeProxy(...)`, and let `CloudCodeHybridProxy.invalidateCoreCaches` dynamically transition a running core between local `/cloudcode/s<epoch>` and direct `https://daily-cloudcode-pa.googleapis.com` via `SetCloudCodeURL` (with a `coreRoutedThroughProxy` guard preventing redundant pinning when already direct).

**Tech Stack:** Pure Java 8 (`javac -source 1.8 -target 1.8`, Android SDK API 24–34 `tools/android.jar`, D8 `tools/r8.jar`), zero external JAR dependencies, verified on both Android ART (`app_process64`) and OpenJDK 21 JVM.

**Spec:** [docs/superpowers/specs/2026-12-06-direct-cloudcode-bypass-design.md](file:///storage/emulated/0/Documents/Porting/antigravity-arm64-android/docs/superpowers/specs/2026-12-06-direct-cloudcode-bypass-design.md)

## Global Constraints

- Zero external Java/Rust dependencies (`javac -source 1.8 -target 1.8 -cp tools/android.jar`).
- `LoopbackHttpProxy.java` and `TcpKeepAlive.java` MUST contain zero `android.*` compile-time imports so `LoopbackHttpProxyTest` compiles and runs on plain JVM without `android.jar`.
- Kernel keepalive values pinned by spec: `TCP_KEEPIDLE=30` (`6:4`), `TCP_KEEPINTVL=10` (`6:5`), `TCP_KEEPCNT=3` (`6:6`), optional `TCP_USER_TIMEOUT=60000` (`6:18`).
- Android API 29+ uses `ParcelFileDescriptor.fromSocket(s)` in try-with-resources (closes dup FD safely); API 24–28 uses `getFileDescriptor$()` without closing; non-Android JVM falls back to `jdk.net.ExtendedSocketOptions`.
- Never send empty/schemeless URL to `SetCloudCodeURL`; direct return URL is `https://daily-cloudcode-pa.googleapis.com`.
- Keep `app/README.md` synchronized with new classes and routing behavior.

## Review Focus

1. **Null or unconnected `Socket` passed to `TcpKeepAlive.configure(Socket)`** — must never throw; sets `SO_KEEPALIVE=true` where possible and returns `false` cleanly if FD tuning is unavailable (pinned in Task 1).
2. **Pure-JVM compilation and execution of `LoopbackHttpProxy` + `TcpKeepAlive` with no `android.jar` on classpath** — must compile with bare `javac` and pass `LoopbackHttpProxyTest` on OpenJDK 21 without `NoClassDefFoundError` (pinned in Task 1).
3. **BYOK `enabled=true` with `0` usable profiles** — `shouldUseLocalCloudCodeProxy` must return `false` so Google-only users still get Direct HTTP/2 instead of unnecessary proxy routing (pinned in Task 2).
4. **Saving AI config while BYOK stays OFF on a core that booted Direct** — `resolveRuntimeCloudCodeUrl` must return `null` so `invalidateCoreCaches` skips `SetCloudCodeURL` and leaves native `UseAICodeMendel` routing unpinned (pinned in Task 3).
5. **Disabling BYOK while a seamless Google account-switch override is still active** — `shouldUseLocalCloudCodeProxy` must remain `true` so `invalidateCoreCaches` keeps routing through `CloudCodeHybridProxy` with the switched account's OAuth token until core restart (pinned in Task 2 & Task 3).

---

### Task 1: Shared Pure-Java `TcpKeepAlive` & `LoopbackHttpProxy` `CONNECT` Keepalive

**Files:**
- Create: `app/src/main/java/com/agy/net/TcpKeepAlive.java`
- Modify: `app/src/main/java/com/agy/gateway/LoopbackHttpProxy.java:100-120`
- Modify: `app/src/main/java/com/agy/ai/CloudCodeHybridProxy.java:68-86,349-500`
- Test: `app/src/test/java/com/agy/gateway/LoopbackHttpProxyTest.java`
- Test: `app/src/test/java/com/agy/ai/HybridProxyTest.java`

**Interfaces:**
- Consumes: standard `java.net.Socket`, reflection into `android.os.Build` / `android.os.ParcelFileDescriptor` / `android.system.Os` / `jdk.net.ExtendedSocketOptions`
- Produces:
  - `com.agy.net.TcpKeepAlive.TCP_KEEPIDLE_SEC` (`30`), `TCP_KEEPINTVL_SEC` (`10`), `TCP_KEEPCNT_PROBES` (`3`), `TCP_USER_TIMEOUT_MS` (`60_000`)
  - `com.agy.net.TcpKeepAlive.IntSockOptSetter` (`void set(int level, int option, int value) throws Exception`)
  - `public static boolean TcpKeepAlive.applyLinuxOptions(IntSockOptSetter setter)`
  - `public static boolean TcpKeepAlive.configure(Socket socket)`
  - `public static String TcpKeepAlive.configureWithMode(Socket socket)` (returns `"android-os"`, `"jdk-extended"`, or `"default-only"`, allowing `CloudCodeHybridProxy` to keep its one-time diagnostic log)
  - `LoopbackHttpProxy` preserves `static Socket lastConnectUpstreamForTest` or a package-private `configureTunnelSockets(Socket clientSocket, Socket upstream)` hook tested directly on real connected sockets.

- [ ] **Step 1: Write failing tests in `LoopbackHttpProxyTest.java`**

Add `testTcpKeepAliveAndConnectTunnelSocketTuning()` to `LoopbackHttpProxyTest.java` and call it from `main()`:
- Assert `TcpKeepAlive.configure(null)` returns `false` and `TcpKeepAlive.configure(new Socket())` (unconnected) does not throw.
- Assert `TcpKeepAlive.applyLinuxOptions(...)` emits `6:4=30`, `6:5=10`, `6:6=3`, `6:18=60000`, tolerates `ENOPROTOOPT` on option `18`, and returns `false` on option `4` failure.
- Open a real loopback `ServerSocket` + two connected `Socket` pairs (`clientSock` and `upstreamSock`), call `LoopbackHttpProxy.configureTunnelSockets(clientSock, upstreamSock)`:
  - Assert `clientSock.getKeepAlive() == true`, `clientSock.getTcpNoDelay() == true`, `clientSock.getSoTimeout() == 0`.
  - Assert `upstreamSock.getKeepAlive() == true`, `upstreamSock.getTcpNoDelay() == true`, `upstreamSock.getSoTimeout() == 0`.
  - Verify kernel `TCP_KEEPIDLE=30`, `TCP_KEEPINTVL=10`, `TCP_KEEPCNT=3` (plus `TCP_USER_TIMEOUT=60000` on Android API 29+ via `Os.getsockoptInt`, or `ExtendedSocketOptions` on JVM).
  - Write and read 1 byte across `upstreamSock` to confirm the socket remains open and usable after tuning.

- [ ] **Step 2: Run bare-JVM compile to verify RED**

Run:
```bash
OUT=/data/user/0/com.agy/files/.gemini/antigravity-app/brain/1bd35081-ee0b-4041-8524-67f373476185/scratch/t1_red
rm -rf "$OUT" && mkdir -p "$OUT"
javac -encoding UTF-8 -source 1.8 -target 1.8 -d "$OUT" \
  app/src/main/java/com/agy/gateway/LoopbackHttpProxy.java \
  app/src/test/java/com/agy/gateway/LoopbackHttpProxyTest.java
```
Expected: FAIL with cannot find symbol `TcpKeepAlive` and `configureTunnelSockets`.

- [ ] **Step 3: Implement `app/src/main/java/com/agy/net/TcpKeepAlive.java`**

Implement pure-Java `TcpKeepAlive` (ZERO `android.*` imports) with:
- Public constants matching the spec (`30`, `10`, `3`, `60_000`) and Linux ABI constants (`6`, `4`, `5`, `6`, `18`).
- `applyLinuxOptions(IntSockOptSetter setter)`: applies `4`, `5`, `6` (returns `false` on `Throwable`), then best-effort `18` (ignores `Throwable`), returns `true`.
- `configureWithMode(Socket s)`: returns `"default-only"` if `s == null`; calls `s.setKeepAlive(true)`; tries reflection-based Android API 29+ `ParcelFileDescriptor.fromSocket(s)` (closing the returned dup PFD in `finally`) + `Os.setsockoptInt`, API 24–28 `s.getClass().getMethod("getFileDescriptor$")` + `Os.setsockoptInt` (without closing), then `jdk.net.ExtendedSocketOptions`. Returns `"android-os"`, `"jdk-extended"`, or `"default-only"`.
- `configure(Socket s)`: returns `!"default-only".equals(configureWithMode(s))`.

- [ ] **Step 4: Wire `TcpKeepAlive` into `LoopbackHttpProxy.java` and `CloudCodeHybridProxy.java`**

- In `LoopbackHttpProxy.java`: extract `static void configureTunnelSockets(Socket clientSocket, Socket upstream)` calling `setSoTimeout(0)`, `setTcpNoDelay(true)`, `setKeepAlive(true)` on `clientSocket` and `setSoTimeout(0)`, `setTcpNoDelay(true)`, `TcpKeepAlive.configure(upstream)` on `upstream`; call it from `handleConnect(...)`.
- In `CloudCodeHybridProxy.java`: delegate `TCP_*` constants, `applyLinuxTcpKeepAliveOptions(...)`, and `KeepAliveSSLSocketFactory.configure(Socket)` to `TcpKeepAlive` (preserving existing package-private constants, `IntSockOptSetter`, and one-time log message; remove now-unused `Build`/`ParcelFileDescriptor`/`Os`/`FileDescriptor`/`Method` imports).

- [ ] **Step 5: Run bare-JVM AND Android ART (`app_process64`) tests to verify GREEN**

Run:
```bash
OUT=/data/user/0/com.agy/files/.gemini/antigravity-app/brain/1bd35081-ee0b-4041-8524-67f373476185/scratch/t1_green
rm -rf "$OUT" && mkdir -p "$OUT/pure" "$OUT/classes" "$OUT/dex"
# 1. Pure JVM compile & test WITHOUT android.jar (proves zero android.* imports!)
javac -encoding UTF-8 -source 1.8 -target 1.8 -d "$OUT/pure" \
  app/src/main/java/com/agy/net/TcpKeepAlive.java \
  app/src/main/java/com/agy/gateway/LoopbackHttpProxy.java \
  app/src/test/java/com/agy/gateway/LoopbackHttpProxyTest.java
java -cp "$OUT/pure" com.agy.gateway.LoopbackHttpProxyTest
# 2. Full app + test compile & Android ART execution
find app/src/main/java build/gen -name '*.java' > "$OUT/srcs.txt"
printf '%s\n' app/src/test/java/com/agy/ai/HybridProxyTest.java \
  app/src/test/java/com/agy/ai/AiFailoverTest.java \
  app/src/test/java/com/agy/gateway/LoopbackHttpProxyTest.java >> "$OUT/srcs.txt"
javac -encoding UTF-8 -source 1.8 -target 1.8 -cp tools/android.jar -d "$OUT/classes" @"$OUT/srcs.txt"
java -cp tools/r8.jar com.android.tools.r8.D8 --min-api 24 --lib tools/android.jar --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')
chmod 444 "$OUT/dex/classes.dex"
env -u LD_LIBRARY_PATH -u LD_PRELOAD CLASSPATH="$OUT/dex/classes.dex" /system/bin/app_process64 /system/bin com.agy.gateway.LoopbackHttpProxyTest
env -u LD_LIBRARY_PATH -u LD_PRELOAD CLASSPATH="$OUT/dex/classes.dex" /system/bin/app_process64 /system/bin com.agy.ai.HybridProxyTest
```
Expected: Both pure-JVM `LoopbackHttpProxyTest` and Android ART `LoopbackHttpProxyTest` + `HybridProxyTest` exit 0 with ALL assertions passing.

- [ ] **Step 6: Commit Task 1**

```bash
git add app/src/main/java/com/agy/net/TcpKeepAlive.java \
        app/src/main/java/com/agy/gateway/LoopbackHttpProxy.java \
        app/src/main/java/com/agy/ai/CloudCodeHybridProxy.java \
        app/src/test/java/com/agy/gateway/LoopbackHttpProxyTest.java
git commit -m "feat(net,gateway): extract pure-Java TcpKeepAlive and enable kernel keepalive on LoopbackHttpProxy CONNECT tunnels"
```

---

### Task 2: Boot-Time Direct-Bypass Gate (`AiModelManager` & `RuntimeManager`)

**Files:**
- Modify: `app/src/main/java/com/agy/ai/AiModelManager.java:490-590`
- Modify: `app/src/main/java/com/agy/runtime/RuntimeManager.java:148-163`
- Modify: `app/src/main/java/com/agy/ai/CloudCodeHybridProxy.java:95-126` (add `hasSwitchedAccountOverride()` and `setCoreRoutedThroughProxy(boolean)`)
- Test: `app/src/test/java/com/agy/ai/HybridProxyTest.java`

**Interfaces:**
- Consumes: `AiModelManager.isHybridModeActive(Context)`, `AiModelManager.getUsableProfilesForHybrid(Context)` / `filterUsableSpecs(...)`
- Produces:
  - `public static boolean AiModelManager.shouldUseLocalCloudCodeProxy(boolean hybridMode, boolean byokEnabled, int usableByokProfileCount, boolean hasSwitchedAccountOverride)`
  - `public static boolean AiModelManager.shouldUseLocalCloudCodeProxy(Context context, boolean hasSwitchedAccountOverride)`
  - `public static boolean CloudCodeHybridProxy.hasSwitchedAccountOverride()`
  - `public static void CloudCodeHybridProxy.setCoreRoutedThroughProxy(boolean routedThroughProxy)`
  - `public static boolean CloudCodeHybridProxy.isCoreRoutedThroughProxy()`

- [ ] **Step 1: Write failing tests in `HybridProxyTest.java`**

Add `testDirectCloudCodeBypassGate()` covering all 8 key combinations of `AiModelManager.shouldUseLocalCloudCodeProxy(hybridMode, byokEnabled, usableByokProfileCount, hasSwitchedAccountOverride)`:
- `(true, false, 0, false)` → `false` (Google-only direct HTTP/2)
- `(true, false, 2, false)` → `false` (BYOK disabled despite saved profiles → direct HTTP/2)
- `(true, true, 0, false)` → `false` (BYOK enabled with 0 usable profiles → direct HTTP/2; Review Focus #3)
- `(true, true, 1, false)` → `true` (Hybrid BYOK active → local proxy)
- `(true, false, 0, true)` → `true` (Seamless account switch override active → local proxy; Review Focus #5)
- `(true, true, 1, true)` → `true` (Hybrid BYOK + account switch → local proxy)
- `(false, false, 0, false)` → `false` (No-Login BYOK Gateway mode uses `AGY_LLM_GATEWAY_URL`)
- `(false, true, 2, true)` → `false` (Not in hybrid Google mode)

- [ ] **Step 2: Run compile to verify RED**

Compile `HybridProxyTest.java` against current sources; expected FAIL with cannot find symbol `shouldUseLocalCloudCodeProxy`.

- [ ] **Step 3: Implement boot-time gate in `CloudCodeHybridProxy.java`, `AiModelManager.java`, and `RuntimeManager.java`**

- `CloudCodeHybridProxy.java`:
  - Add `private static volatile boolean coreRoutedThroughProxy = false;`.
  - Update `clearSwitchedAccountOverride()` to also reset `coreRoutedThroughProxy = false;`.
  - Add `hasSwitchedAccountOverride()`, `setCoreRoutedThroughProxy(boolean)`, and `isCoreRoutedThroughProxy()`.
- `AiModelManager.java`:
  - Add `public static boolean shouldUseLocalCloudCodeProxy(boolean hybridMode, boolean byokEnabled, int usableByokProfileCount, boolean hasSwitchedAccountOverride)`.
  - Add `public static boolean shouldUseLocalCloudCodeProxy(Context context, boolean hasSwitchedAccountOverride)` checking `isHybridModeActive(app)`, `cfg.optBoolean("enabled", false)`, and `filterUsableSpecs(extractSpecs(cfg)).size()`.
  - In `applyEnvironment(Context, Map<String, String>)`: compute `boolean useProxy = shouldUseLocalCloudCodeProxy(appContext, CloudCodeHybridProxy.hasSwitchedAccountOverride())`, call `CloudCodeHybridProxy.setCoreRoutedThroughProxy(useProxy)`. When `useProxy` is `true`, set `env.put("CLOUD_CODE_URL", "http://127.0.0.1:" + gwPort + "/cloudcode")`; otherwise `env.remove("CLOUD_CODE_URL")`. Update the info log in `hybridMode` to clearly distinguish Direct Google HTTP/2 mode vs Hybrid CloudCode Proxy mode.
- `RuntimeManager.java`:
  - In `coreCommand()`: only append `--cloud_code_endpoint` and `"http://127.0.0.1:" + gwPort + "/cloudcode"` when `AiModelManager.shouldUseLocalCloudCodeProxy(appContext, CloudCodeHybridProxy.hasSwitchedAccountOverride())` is `true`.

- [ ] **Step 4: Run ART tests (`HybridProxyTest`, `AiFailoverTest`) to verify GREEN**

Compile, dex, and run on `app_process64`; expected exit 0 and all assertions passing.

- [ ] **Step 5: Commit Task 2**

```bash
git add app/src/main/java/com/agy/ai/AiModelManager.java \
        app/src/main/java/com/agy/ai/CloudCodeHybridProxy.java \
        app/src/main/java/com/agy/runtime/RuntimeManager.java \
        app/src/test/java/com/agy/ai/HybridProxyTest.java
git commit -m "feat(ai,runtime): bypass local CloudCode proxy in Google-only mode for native Go HTTP/2"
```

---

### Task 3: Dynamic Runtime Switching via `SetCloudCodeURL` + Docs Sync + Full Verification

**Files:**
- Modify: `app/src/main/java/com/agy/ai/CloudCodeHybridProxy.java:174-230`
- Modify: `app/src/test/java/com/agy/ai/HybridProxyTest.java`
- Modify: `app/README.md`

**Interfaces:**
- Consumes: `AiModelManager.shouldUseLocalCloudCodeProxy(Context, boolean)`, `CloudCodeHybridProxy.hasSwitchedAccountOverride()`, `CloudCodeHybridProxy.isCoreRoutedThroughProxy()`, `CloudCodeHybridProxy.setCoreRoutedThroughProxy(boolean)`
- Produces:
  - `static String CloudCodeHybridProxy.resolveRuntimeCloudCodeUrl(boolean wantProxy, boolean currentlyProxied, int gwPort, int nextEpoch)`

- [ ] **Step 1: Write failing tests in `HybridProxyTest.java`**

Add `testRuntimeCloudCodeUrlTransitions()` to `HybridProxyTest.java`:
- Direct → Direct `(wantProxy=false, currentlyProxied=false, 45160, 1)` → `null` (no-op; Review Focus #4)
- Direct → Proxy `(wantProxy=true, currentlyProxied=false, 45160, 1)` → `"http://127.0.0.1:45160/cloudcode/s1"`
- Proxy → Proxy `(wantProxy=true, currentlyProxied=true, 45160, 2)` → `"http://127.0.0.1:45160/cloudcode/s2"` (epoch advances for cache clear)
- Proxy → Direct `(wantProxy=false, currentlyProxied=true, 45160, 3)` → `"https://daily-cloudcode-pa.googleapis.com"` (valid scheme URL, never `""`)
- Assert `clearSwitchedAccountOverride()` clears both `hasSwitchedAccountOverride()` and `isCoreRoutedThroughProxy()`.

- [ ] **Step 2: Run compile to verify RED**

Compile `HybridProxyTest.java`; expected FAIL with cannot find symbol `resolveRuntimeCloudCodeUrl`.

- [ ] **Step 3: Implement `resolveRuntimeCloudCodeUrl` and update `invalidateCoreCaches(Context)` in `CloudCodeHybridProxy.java`**

- Add `static String resolveRuntimeCloudCodeUrl(boolean wantProxy, boolean currentlyProxied, int gwPort, int nextEpoch)` returning:
  - `"http://127.0.0.1:" + gwPort + "/cloudcode/s" + nextEpoch` when `wantProxy` is `true`
  - `CLOUDCODE_HOSTS[0]` (`"https://daily-cloudcode-pa.googleapis.com"`) when `!wantProxy && currentlyProxied`
  - `null` when `!wantProxy && !currentlyProxied`
- In `invalidateCoreCaches(Context)`:
  - Compute `boolean wantProxy = AiModelManager.shouldUseLocalCloudCodeProxy(app, hasSwitchedAccountOverride());`
  - If `!wantProxy && !coreRoutedThroughProxy`, log debug (`SetCloudCodeURL skipped (already in direct Google mode)`) and return `true`.
  - Compute `String cloudCodeUrl = resolveRuntimeCloudCodeUrl(wantProxy, coreRoutedThroughProxy, gwPort, wantProxy ? PROXY_EPOCH.incrementAndGet() : 0);`
  - Send `SetCloudCodeURL` POST with `cloudCodeUrl`; if HTTP `2xx`, update `coreRoutedThroughProxy = wantProxy` and return `true`.

- [ ] **Step 4: Sync `app/README.md`**

Update `com.agy.ai`, `com.agy.gateway`, `com.agy.runtime`, and `com.agy.net` rows in `app/README.md` to document:
- `TcpKeepAlive` shared pure-Java Linux kernel keepalive tuning (`30s/10s/3` + `60s` `TCP_USER_TIMEOUT`) used by both `LoopbackHttpProxy` `CONNECT` tunnels and `CloudCodeHybridProxy`.
- Direct CloudCode bypass in Google-only mode (`shouldUseLocalCloudCodeProxy`) with zero-restart `SetCloudCodeURL` transitions (`resolveRuntimeCloudCodeUrl`).

- [ ] **Step 5: Run full verification suite (pure-JVM, Android ART, and `test_all_modules.sh`)**

Run:
1. Pure-JVM compile & run of `TcpKeepAlive` + `LoopbackHttpProxy` + `LoopbackHttpProxyTest` (without `android.jar`).
2. Full Java compile (`javac -source 1.8 -target 1.8 -cp tools/android.jar`) + D8 + `app_process64` execution of `HybridProxyTest`, `AiFailoverTest`, and `LoopbackHttpProxyTest`.
3. `bash test_all_modules.sh` (all 6 modules + live E2E core test).

Expected: 0 failures across every test suite.

- [ ] **Step 6: Commit Task 3 (and spec/plan docs if requested)**

```bash
git add app/src/main/java/com/agy/ai/CloudCodeHybridProxy.java \
        app/src/test/java/com/agy/ai/HybridProxyTest.java \
        app/README.md
git commit -m "feat(ai): dynamically switch SetCloudCodeURL between direct Google HTTP/2 and local proxy"
```
