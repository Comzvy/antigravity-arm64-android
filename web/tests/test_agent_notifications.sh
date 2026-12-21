#!/usr/bin/env bash
# Automated verification for desktop-style native Android agent notifications:
# - web/src/patches/agent_notifications/* bundle & web/index.html load order
# - web/patch_main.py surgical hooks (idempotency + fail-closed checks)
# - Notification polyfill, permission flow, foreground/background/different-conv
#   gating, tag/cascadeId routing, onclick navigation, cold-start click queue,
#   close()/clearNotifications(), and graceful degradation without window.Android.
set -euo pipefail

WEB_DIR="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
GEN_NOTIF="$WEB_DIR/generated/patches/agent_notifications.js"
GEN_MAIN="$WEB_DIR/generated/main.js"

# 1. Build web bundles + patched main.js only if missing or stale (skip when prebuilt by selftest.sh)
need_build=0
if [ ! -f "$GEN_NOTIF" ] || [ ! -f "$GEN_MAIN" ]; then
    need_build=1
else
    for srcf in "$WEB_DIR/src/patches/agent_notifications/"*.js "$WEB_DIR/src.manifest"; do
        if [ -f "$srcf" ] && [ "$srcf" -nt "$GEN_NOTIF" ]; then
            need_build=1
            break
        fi
    done
    if [ "$WEB_DIR/patch_main.py" -nt "$GEN_MAIN" ] || [ "$WEB_DIR/main.js" -nt "$GEN_MAIN" ]; then
        need_build=1
    fi
fi
if [ "$need_build" -eq 1 ]; then
    bash "$WEB_DIR/build.sh" >/dev/null
fi
[ -s "$GEN_NOTIF" ] || { echo "Missing generated bundle: $GEN_NOTIF" >&2; exit 1; }
[ -s "$GEN_MAIN" ] || { echo "Missing generated main.js: $GEN_MAIN" >&2; exit 1; }

# 2. Verify index.html loads agent_notifications.js BEFORE bridge.core.js and main.js
grep -Fq 'src="./generated/patches/agent_notifications.js"' "$WEB_DIR/index.html" || {
    echo "agent_notifications.js script tag missing in web/index.html" >&2; exit 1; }
notif_line="$(grep -n 'generated/patches/agent_notifications.js' "$WEB_DIR/index.html" | head -n1 | cut -d: -f1)"
bridge_line="$(grep -n 'generated/bridge.core.js' "$WEB_DIR/index.html" | head -n1 | cut -d: -f1)"
main_line="$(grep -n 'generated/main.js' "$WEB_DIR/index.html" | head -n1 | cut -d: -f1)"
[ "$notif_line" -lt "$bridge_line" ] && [ "$notif_line" -lt "$main_line" ] || {
    echo "agent_notifications.js must load before bridge.core.js and main.js in web/index.html" >&2; exit 1; }

# 3. Verify src.manifest declares all modular fragments
for frag in \
    "src/patches/agent_notifications/config.js" \
    "src/patches/agent_notifications/host_state.js" \
    "src/patches/agent_notifications/notification_polyfill.js" \
    "src/patches/agent_notifications/click_router.js" \
    "src/patches/agent_notifications/public-api.js"; do
    grep -Fq "$frag" "$WEB_DIR/src.manifest" || {
        echo "Missing $frag in web/src.manifest" >&2; exit 1; }
    [ -s "$WEB_DIR/$frag" ] || {
        echo "Missing source file: $WEB_DIR/$frag" >&2; exit 1; }
done

# 4. Verify patch_main.py idempotency + fail-closed behavior for all 6 notification hooks
TMP_BASE="${TMPDIR:-${HOME:-/tmp}/.tmp}"
mkdir -p "$TMP_BASE"
FAIL_TMP="$(mktemp -d "$TMP_BASE/agy-notif-test.XXXXXX")"
trap 'rm -rf "$FAIL_TMP"' EXIT

PYTHONDONTWRITEBYTECODE=1 python3 -B - "$WEB_DIR/main.js" "$WEB_DIR/patch_main.py" "$FAIL_TMP" <<'PYEOF'
import os, shutil, subprocess, sys

orig_main, patcher, tmpdir = sys.argv[1:4]
with open(orig_main, "r", encoding="utf-8") as f:
    src = f.read()

# Idempotency check
idem_copy = os.path.join(tmpdir, "idem.js")
shutil.copyfile(orig_main, idem_copy)
r1 = subprocess.run([sys.executable, "-B", patcher, idem_copy], capture_output=True, text=True)
assert r1.returncode == 0, f"First patch failed: {r1.stderr}"
with open(idem_copy, "r", encoding="utf-8") as f:
    after1 = f.read()
r2 = subprocess.run([sys.executable, "-B", patcher, idem_copy], capture_output=True, text=True)
assert r2.returncode == 0, f"Second (idempotent) patch failed: {r2.stderr}"
with open(idem_copy, "r", encoding="utf-8") as f:
    after2 = f.read()
assert after1 == after2, "patch_main.py is not idempotent"

# Verify all 6 notification hooks landed in patched output
for needle in [
    "__agAgentNotificationsPatch",
    "shouldAllowForegroundNotification",
    "tag:a.id,data:a.payload",
    "window.__agAgentNotifications?.clearForConversation?.(a)",
    "window.__agAgentNotifications?.isHostForeground?window.__agAgentNotifications.isHostForeground():",
    "window.__agAgentNotifications?.registerNavigator?.(o=>h5.navigate(o))",
    'notificationsSettings:{feature:!0,applyAll:[{runtimeGating:{customFlag:"enable-notifications-settings"},feature:!0}]}',
    'window.__agAgentNotifications?.hasNativeBridge?.()||Qj(Pj(),"enable-notifications-settings")',
]:
    assert needle in after1, f"Expected patched needle missing: {needle}"

# Fail-closed checks: skip mutation of pre-patched main.js when marker is already present
if "__agAgentNotificationsPatch" not in src:
    anchors = [
        ("uae_send", 'else if(typeof document==="undefined"||!document.hasFocus()){try{var g=new Notification(a.title,{body:a.body,silent:f,tag:a.id})}'),
        ("uae_clear", 'async clearNotifications(a){this.extensionApi?this.extensionApi.clearBrowserNotifications({cascadeId:a}).catch(b=>{console.error("[WebNotificationService] Failed to clear notifications:",b)}):this.isEmbedded?(a=RMe(new g9,(new qMe).setCascadeId(a)),i9(a)):this.tracker.clear(a)}'),
        ("dgb_inview", 'A.dispatch(ymb(Db=>Ca.notificationService.sendNotification(Db),ua.product.nameShort,ua.product.soundFiles,Db=>{Ca.notificationService.playSound?.(Db)},Db=>{var nc;if(nc=document.visibilityState===\n"visible"&&document.hasFocus()){'),
        ("router_nav", 'w6=p=new Gza({routeTree:Pue,history:q,InnerWrap:k,context:tue,basepath:p.basepath,parseSearch:Rue,stringifySearch:Sue})'),
        ("notif_settings", 'notificationsSettings:{feature:!1,applyAll:[{runtimeGating:{customFlag:"enable-notifications-settings"},feature:!0}]}'),
        ("eae_sound", 'function ENe(a){return Oj(Lj(),"enable-notifications-settings")&&(a?.getEnableSoundsForSpecialEvents()??!1)}'),
    ]
    for name, anchor in anchors:
        assert anchor in src, f"Anchor missing from raw main.js: {name}"
        broken = src.replace(anchor, "/*BROKEN_" + name + "*/", 1)
        fpath = os.path.join(tmpdir, f"broken_{name}.js")
        with open(fpath, "w", encoding="utf-8") as f:
            f.write(broken)
        res = subprocess.run([sys.executable, "-B", patcher, fpath], capture_output=True, text=True)
        assert res.returncode != 0, f"patch_main.py unexpectedly succeeded when {name} was broken"
        with open(fpath, "r", encoding="utf-8") as f:
            post = f.read()
        assert post == broken, f"patch_main.py modified file on failure ({name})"

print("patch_main.py agent_notifications checks: OK")
PYEOF

# 5. Node VM runtime behavioral tests
if ! command -v node >/dev/null 2>&1; then
    echo "node is required to run web/tests/test_agent_notifications.sh" >&2
    exit 1
fi

node --check "$GEN_NOTIF"
node - "$GEN_NOTIF" <<'EOF'
const assert = require('assert');
const fs = require('fs');
const vm = require('vm');

const bundleCode = fs.readFileSync(process.argv[2], 'utf8');

function createEnv({
  withAndroid = true,
  permissionGranted = true,
  requestLaunchesPrompt = true,
  appInForeground = true,
  docVisibility = 'visible',
  docHasFocus = true,
  pathname = '/',
  search = '',
  existingNotification = undefined,
} = {}) {
  const calls = {
    shown: [],
    cancelled: [],
    cancelledByConv: [],
    permissionChecks: 0,
    permissionRequests: 0,
    foregroundChecks: 0,
  };
  let permState = permissionGranted;
  let fgState = appInForeground;
  let visState = docVisibility;
  let focusState = docHasFocus;

  const winListeners = Object.create(null);
  const docListeners = Object.create(null);

  const doc = {
    get visibilityState() { return visState; },
    get hidden() { return visState === 'hidden'; },
    hasFocus() { return focusState; },
    addEventListener(type, fn) {
      (docListeners[type] ||= []).push(fn);
    },
    dispatch(type) {
      for (const fn of (docListeners[type] || [])) fn({ type });
    },
  };

  const android = withAndroid ? {
    hasNotificationPermission(token) {
      assert.strictEqual(token, 'tok-secret-123');
      calls.permissionChecks++;
      return permState;
    },
    requestNotificationPermission(token) {
      assert.strictEqual(token, 'tok-secret-123');
      calls.permissionRequests++;
      return requestLaunchesPrompt;
    },
    showAgentNotification(token, tag, title, body, silent, cascadeId) {
      assert.strictEqual(token, 'tok-secret-123');
      calls.shown.push({ tag, title, body, silent, cascadeId });
      return true;
    },
    cancelAgentNotification(token, tag) {
      assert.strictEqual(token, 'tok-secret-123');
      calls.cancelled.push(tag);
    },
    cancelAgentNotificationsForConversation(token, cascadeId) {
      assert.strictEqual(token, 'tok-secret-123');
      calls.cancelledByConv.push(cascadeId);
    },
    isAppInForeground(token) {
      assert.strictEqual(token, 'tok-secret-123');
      calls.foregroundChecks++;
      return fgState;
    },
  } : undefined;

  const win = {
    document: doc,
    location: { pathname, search },
    __AG_NATIVE_BRIDGE_TOKEN__: 'tok-secret-123',
    __AG_HOST_FOREGROUND__: appInForeground,
    Android: android,
    Notification: existingNotification,
    addEventListener(type, fn) {
      (winListeners[type] ||= []).push(fn);
    },
    dispatch(type) {
      for (const fn of (winListeners[type] || [])) fn({ type });
    },
    focusCalled: 0,
    focus() { this.focusCalled++; },
  };

  const timers = [];
  const ctx = {
    window: win,
    document: doc,
    URLSearchParams,
    Promise,
    Map,
    Set,
    console,
    setTimeout(fn, ms) {
      const id = timers.length + 1;
      timers.push({ id, fn, ms, cleared: false });
      return id;
    },
    clearTimeout(id) {
      const t = timers.find((x) => x.id === id);
      if (t) t.cleared = true;
    },
  };
  vm.createContext(ctx);
  vm.runInContext(bundleCode, ctx);

  return {
    win,
    doc,
    calls,
    timers,
    setPerm(v) { permState = v; },
    setFg(v) { fgState = v; },
    setVis(v) { visState = v; },
    setFocus(v) { focusState = v; },
    runNextTimers() {
      const batch = timers.splice(0, timers.length);
      for (const t of batch) {
        if (!t.cleared) t.fn();
      }
    },
    reRunBundle() {
      vm.runInContext(bundleCode, ctx);
    },
  };
}

async function main() {
  // 1. Graceful degradation without window.Android (Remote Desktop / desktop browser)
  {
    const NativeNotifStub = function NativeNotifStub() {};
    NativeNotifStub.permission = 'default';
    const env = createEnv({
      withAndroid: false,
      existingNotification: NativeNotifStub,
      docVisibility: 'visible',
      docHasFocus: true,
    });
    assert.strictEqual(env.win.__agAgentNotifications.__installed, true);
    assert.strictEqual(env.win.__agAgentNotifications.hasNativeBridge(), false);
    assert.strictEqual(env.win.__agAgentNotifications.shouldAllowForegroundNotification(), false);
    assert.strictEqual(env.win.Notification, NativeNotifStub, 'must not clobber native Notification when window.Android absent');
    assert.strictEqual(env.win.__agAgentNotifications.isHostForeground(), true);
    env.setFocus(false);
    assert.strictEqual(env.win.__agAgentNotifications.isHostForeground(), false, 'browser fallback must respect document.hasFocus()');
    assert.strictEqual(env.win.__agAgentNotifications.probe().polyfilled, false);
  }

  // 2. Native Android install, idempotency, and W3C Notification spec guards
  {
    const env = createEnv({ withAndroid: true, permissionGranted: true });
    assert.strictEqual(env.win.__agAgentNotifications.hasNativeBridge(), true);
    assert.strictEqual(env.win.__agAgentNotifications.shouldAllowForegroundNotification(), true);
    assert.strictEqual(typeof env.win.Notification, 'function');
    assert.strictEqual(env.win.Notification.permission, 'granted');
    assert.throws(
      () => env.win.Notification('Antigravity'),
      (err) => err && err.name === 'TypeError' && /new/.test(err.message),
      'calling Notification without new must throw TypeError'
    );

    // Idempotent re-execution must not replace or break Notification
    const firstCtor = env.win.Notification;
    env.reRunBundle();
    assert.strictEqual(env.win.Notification, firstCtor, 're-running bundle must be idempotent');
  }

  // 3. Permission flow (default -> requestPermission -> granted / denied + callback support)
  {
    const env = createEnv({ withAndroid: true, permissionGranted: false, requestLaunchesPrompt: true });
    assert.strictEqual(env.win.Notification.permission, 'default');

    let cbVal = null;
    const p1 = env.win.Notification.requestPermission((res) => { cbVal = res; });
    assert.strictEqual(env.calls.permissionRequests, 1);
    env.setPerm(true);
    env.win.__onAgNotificationPermissionResult(true);
    const res1 = await p1;
    assert.strictEqual(res1, 'granted');
    assert.strictEqual(cbVal, 'granted');
    assert.strictEqual(env.win.Notification.permission, 'granted');

    // Already granted -> resolves immediately without launching another prompt
    const res2 = await env.win.Notification.requestPermission();
    assert.strictEqual(res2, 'granted');
    assert.strictEqual(env.calls.permissionRequests, 1);

    // Denied flow (API < 33 or OS denied)
    const envDenied = createEnv({ withAndroid: true, permissionGranted: false, requestLaunchesPrompt: false });
    const resDenied = await envDenied.win.Notification.requestPermission();
    assert.strictEqual(resDenied, 'denied');
    assert.strictEqual(envDenied.win.Notification.permission, 'denied');
  }

  // 4. Desktop-style notification payloads (Agent finished: <name>, Agent finished, action required)
  {
    const env = createEnv({ withAndroid: true, permissionGranted: true });
    let showed = 0;
    const n1 = new env.win.Notification('Antigravity', {
      body: 'Agent finished: Blender MCP Server Installation',
      silent: false,
      tag: 'agent-finished-convA-14',
      data: { cascadeId: 'convA', type: 'request_action' },
    });
    n1.onshow = () => { showed++; };
    await Promise.resolve();
    assert.strictEqual(showed, 1, 'onshow must fire asynchronously when posted');
    assert.deepStrictEqual(env.calls.shown[0], {
      tag: 'agent-finished-convA-14',
      title: 'Antigravity',
      body: 'Agent finished: Blender MCP Server Installation',
      silent: false,
      cascadeId: 'convA',
    });

    // Fallback cascadeId extraction from agent-finished-<id>-<step> when data omitted
    const n2 = new env.win.Notification('Antigravity', {
      body: 'Agent finished',
      silent: true,
      tag: 'agent-finished-conv-uuid-2-9',
    });
    assert.deepStrictEqual(env.calls.shown[1], {
      tag: 'agent-finished-conv-uuid-2-9',
      title: 'Antigravity',
      body: 'Agent finished',
      silent: true,
      cascadeId: 'conv-uuid-2',
    });

    // Action-required notification
    const n3 = new env.win.Notification('Requesting your permission in Terminal:', {
      body: 'Command: npm test',
      silent: false,
      tag: '5convC',
      data: { cascadeId: 'convC', type: 'request_action' },
    });
    assert.deepStrictEqual(env.calls.shown[2], {
      tag: '5convC',
      title: 'Requesting your permission in Terminal:',
      body: 'Command: npm test',
      silent: false,
      cascadeId: 'convC',
    });
    assert.strictEqual(env.win.__agAgentNotifications.probe().activeCount, 3);
    assert.ok(n2 && n3);
  }

  // 5. Foreground vs background vs different-conversation decision matrix
  {
    const env = createEnv({
      withAndroid: true,
      appInForeground: true,
      docVisibility: 'visible',
      docHasFocus: true,
      pathname: '/c/convA',
    });

    // Helper mirroring patched Dgb isConversationInView + UAe sendNotification gate
    function wouldNotify(cascadeId, focusedId) {
      const inView = env.win.__agAgentNotifications.isHostForeground() && focusedId === cascadeId;
      if (inView) return false;
      const uaeAllows = !env.doc.hasFocus() || env.win.__agAgentNotifications.shouldAllowForegroundNotification();
      return uaeAllows;
    }

    // (a) Foreground, actively staring at convA -> SUPPRESSED
    assert.strictEqual(wouldNotify('convA', 'convA'), false, 'must suppress when actively viewing same conversation in foreground');

    // (b) Foreground, staring at convB while convA finishes -> FIRES
    assert.strictEqual(wouldNotify('convA', 'convB'), true, 'must notify when different conversation finishes while app is in foreground');

    // (c) Backgrounded/locked Android Activity while WebView falsely keeps document.hasFocus()=true -> FIRES
    env.setFg(false);
    env.win.__agAgentNotifications.setHostForeground(false);
    assert.strictEqual(env.doc.hasFocus(), true, 'simulates Android WebView falsely keeping document.hasFocus() true');
    assert.strictEqual(env.win.__agAgentNotifications.isHostForeground(), false, 'must trust native Activity foreground state');
    assert.strictEqual(wouldNotify('convA', 'convA'), true, 'must notify when app is backgrounded/locked even for previously viewed conversation');

    // (d) Returning to foreground on /c/convA auto-clears notifications for convA
    const nBg = new env.win.Notification('Antigravity', {
      body: 'Agent finished: Conv A',
      tag: 'agent-finished-convA-3',
      data: { cascadeId: 'convA' },
    });
    let closedOnResume = 0;
    nBg.addEventListener('close', () => { closedOnResume++; });
    env.setFg(true);
    env.win.__agAgentNotifications.setHostForeground(true);
    assert.strictEqual(closedOnResume, 1, 'returning to foreground on /c/convA must close convA notification');
    assert.ok(env.calls.cancelled.includes('agent-finished-convA-3'));
    assert.ok(env.calls.cancelledByConv.includes('convA'));
  }

  // 6. onclick navigation, SAe.track addEventListener('close'), clearForConversation, and cold-start queue
  {
    const env = createEnv({ withAndroid: true, permissionGranted: true });
    const navigated = [];

    const nA = new env.win.Notification('Antigravity', {
      body: 'Agent finished: Task A',
      tag: 'agent-finished-convA-1',
      data: { cascadeId: 'convA' },
    });
    const nB = new env.win.Notification('Antigravity', {
      body: 'Agent finished: Task B',
      tag: 'agent-finished-convB-1',
      data: { cascadeId: 'convB' },
    });

    let closePropCount = 0;
    let closeListenerCount = 0;
    const onCloseListener = () => {
      nA.removeEventListener('close', onCloseListener);
      closeListenerCount++;
    };
    nA.addEventListener('close', onCloseListener);
    nA.onclose = () => { closePropCount++; };
    nA.onclick = () => {
      env.win.focus();
      navigated.push('convA');
      nA.close();
    };

    // Tap notification A while live -> invokes onclick, navigates, cancels native alert, fires close listeners
    const ack = env.win.__onAgNotificationClick('agent-finished-convA-1', 'convA');
    assert.strictEqual(ack, true);
    assert.deepStrictEqual(navigated, ['convA']);
    assert.strictEqual(env.win.focusCalled, 1);
    assert.strictEqual(closePropCount, 1);
    assert.strictEqual(closeListenerCount, 1);
    assert.ok(env.calls.cancelled.includes('agent-finished-convA-1'));
    assert.strictEqual(env.win.__agAgentNotifications.probe().activeCount, 1, 'convB must remain active');

    // clearForConversation('convB') closes nB and calls native cancelAgentNotificationsForConversation
    let bClosed = 0;
    nB.addEventListener('close', () => { bClosed++; });
    env.win.__agAgentNotifications.clearForConversation('convB');
    assert.strictEqual(bClosed, 1);
    assert.ok(env.calls.cancelled.includes('agent-finished-convB-1'));
    assert.ok(env.calls.cancelledByConv.includes('convB'));
    assert.strictEqual(env.win.__agAgentNotifications.probe().activeCount, 0);

    // Cold-start / post-reload click before router navigator is registered -> queues and drains async
    const coldAck = env.win.__onAgNotificationClick('agent-finished-convCold-9', 'convCold');
    assert.strictEqual(coldAck, true);
    assert.strictEqual(env.win.__agAgentNotifications.probe().pendingClickCount, 1);

    const coldNavigated = [];
    env.win.__agAgentNotifications.registerNavigator((cid) => { coldNavigated.push(cid); });
    assert.deepStrictEqual(coldNavigated, [], 'registerNavigator must drain asynchronously, never synchronously inside React render');
    env.runNextTimers();
    assert.deepStrictEqual(coldNavigated, ['convCold']);
    assert.strictEqual(env.win.__agAgentNotifications.probe().pendingClickCount, 0);
    assert.ok(env.calls.cancelledByConv.includes('convCold'));

    // Warm post-reload click after navigator is registered -> navigates immediately
    env.win.__onAgNotificationClick('agent-finished-convWarm-2', 'convWarm');
    assert.deepStrictEqual(coldNavigated, ['convCold', 'convWarm']);
  }

  // Test 7 (L13): Failed post cleanup, bounded active cap (64), click fallback to _cascadeId, and concurrent requestPermission dedupe
  {
    const env = createEnv({ permissionGranted: false });

    // 7a. Failed showAgentNotification (returns false) must NOT leak into activeByTag/tagsByCascadeId
    const origShow = env.win.Android.showAgentNotification;
    env.win.Android.showAgentNotification = () => false;
    const failedNotif = new env.win.Notification('Antigravity', {
      body: 'Dropped alert',
      tag: 'agent-finished-convFail-1',
      data: { cascadeId: 'convFail' },
    });
    assert.strictEqual(env.win.__agAgentNotifications.probe().activeCount, 0,
      'Failed showAgentNotification must not leak activeByTag entries');
    let errFired = 0;
    failedNotif.onerror = () => { errFired++; };
    await Promise.resolve();
    assert.strictEqual(errFired, 1, 'Failed notification must still emit error event');
    env.win.Android.showAgentNotification = origShow;

    // 7b. Bounded cap of 64 active notifications
    for (let i = 0; i < 70; i++) {
      new env.win.Notification('Antigravity', {
        body: 'Msg ' + i,
        tag: 'cap-tag-' + i,
        data: { cascadeId: 'convCap-' + i },
      });
    }
    assert.strictEqual(env.win.__agAgentNotifications.probe().activeCount, 64,
      'activeByTag must enforce bounded cap of 64 entries');

    // 7c. click_router falls back to notif._cascadeId when native click passes empty cascadeId
    let clickedFallback = 0;
    const nFallback = new env.win.Notification('Antigravity', {
      body: 'Fallback conv clear',
      tag: 'opaque-tag-no-id',
      data: { cascadeId: 'convFromNotif' },
    });
    nFallback.onclick = () => { clickedFallback++; };
    env.win.__onAgNotificationClick('opaque-tag-no-id', '');
    assert.strictEqual(clickedFallback, 1);
    assert.ok(env.calls.cancelledByConv.includes('convFromNotif'),
      'click_router must fall back to notif._cascadeId when safeCascadeId is empty');

    // 7d. Concurrent requestPermission() calls join in-flight request without re-calling bridge or setting denied
    let reqCalls = 0;
    env.win.Android.requestNotificationPermission = () => {
      reqCalls++;
      return reqCalls === 1;
    };
    const p1 = env.win.Notification.requestPermission();
    const p2 = env.win.Notification.requestPermission();
    assert.strictEqual(reqCalls, 1, 'Concurrent requestPermission() must not re-invoke native bridge');
    env.win.__onAgNotificationPermissionResult(true);
    const [r1, r2] = await Promise.all([p1, p2]);
    assert.strictEqual(r1, 'granted');
    assert.strictEqual(r2, 'granted');
  }

  console.log('agent_notifications runtime tests: ALL OK');
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
EOF

echo "test_agent_notifications.sh: ALL CHECKS PASSED"
