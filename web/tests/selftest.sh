#!/usr/bin/env bash
# Build web assets on a disposable copy and prove upstream main.js stays intact.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP_DIR="${TMPDIR:-${HOME:-.}/.tmp}"
mkdir -p "$TMP_DIR"
TMP="$(mktemp -d "$TMP_DIR/agy-web-test.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT
cp -a "$ROOT/web" "$TMP/web"
before="$(sha256sum "$TMP/web/main.js" | cut -d' ' -f1)"
bash "$TMP/web/build.sh"
after="$(sha256sum "$TMP/web/main.js" | cut -d' ' -f1)"
[ "$before" = "$after" ] || { echo "web/build.sh modified source main.js" >&2; exit 1; }
[ -s "$TMP/web/generated/main.js" ] || { echo "generated/main.js missing" >&2; exit 1; }
grep -Fq 'src="./generated/main.js"' "$TMP/web/index.html"

# Verify no double IIFE wrappers in generated bundles (excluding vendor main.js)
for f in "$TMP"/web/generated/boot/*.js "$TMP"/web/generated/patches/*.js; do
    [ -f "$f" ] || continue
    if awk '
        BEGIN { iife_opens = 0; in_block = 0 }
        {
            line = $0
            if (in_block) {
                if (line ~ /\*\//) { sub(/^.*\*\//, "", line); in_block = 0 }
                else next
            }
            if (line ~ /\/\*/) { sub(/\/\*.*$/, "", line); in_block = 1 }
            sub(/^[ \t]+/, "", line)
            if (line ~ /^\(function/) iife_opens++
        }
        END { if (iife_opens > 1) exit 0; exit 1 }
    ' "$f"; then
        echo "Double IIFE wrapper detected in $f" >&2
        exit 1
    fi
done

# Orchestrator rows must not read v.kind after v is reassigned to icon details (blank-screen crash).
if grep -Fq '_isP=_showHyb&&(v.kind===' "$TMP/web/generated/main.js"; then
    echo "Hybrid orchestrator row regressed: reads v.kind after v was reassigned" >&2
    exit 1
fi
grep -Fq '_isFam=v.kind===' "$TMP/web/generated/main.js" || {
    echo "Hybrid orchestrator row fix missing (_isFam snapshot not found)" >&2; exit 1; }
grep -Fq '_showB&&_bR.length>0' "$TMP/web/generated/main.js" || {
    echo "BYOK-only orchestrator rows gating missing (_showB not found)" >&2; exit 1; }

# Welcome screen must render a single "Without Account" button instead of legacy dual BYOK buttons.
grep -Fq 'Without Account' "$TMP/web/generated/patches/ai_models_menu.js" || {
    echo "Welcome screen 'Without Account' button missing in generated/patches/ai_models_menu.js" >&2; exit 1; }
if grep -Fq 'Use API Key (No Google Login)' "$TMP/web/generated/patches/ai_models_menu.js"; then
    echo "Legacy 'Use API Key (No Google Login)' button still present in generated/patches/ai_models_menu.js" >&2
    exit 1
fi
if grep -Fq 'Skip Login (BYOK Mode)' "$TMP/web/generated/patches/ai_models_menu.js"; then
    echo "Legacy 'Skip Login (BYOK Mode)' button still present in generated/patches/ai_models_menu.js" >&2
    exit 1
fi
if grep -Fq 'data-agy-ai-skip-btn' "$TMP/web/generated/patches/ai_models_menu.js"; then
    echo "Legacy data-agy-ai-skip-btn marker still present in generated/patches/ai_models_menu.js" >&2
    exit 1
fi
grep -Fq "'Use API Key'" "$TMP/web/generated/patches/ai_models_menu.js" || {
    echo "Inline 'Use API Key' button missing in generated/patches/ai_models_menu.js" >&2; exit 1; }

# BYOK security: window.__agAiModels must not expose getConfig/saveConfig, and secrets must never be persisted to localStorage.
if grep -Fq 'saveConfig:' "$TMP/web/generated/patches/ai_models_menu.js"; then
    echo "Security regression: saveConfig still exposed on window.__agAiModels" >&2
    exit 1
fi
if grep -Fq 'getConfig:' "$TMP/web/generated/patches/ai_models_menu.js"; then
    echo "Security regression: getConfig still exposed on window.__agAiModels" >&2
    exit 1
fi
if grep -Fq 'localStorage.setItem(STORAGE_KEY, jsonStr)' "$TMP/web/generated/patches/ai_models_menu.js"; then
    echo "Security regression: raw BYOK jsonStr persisted directly to localStorage" >&2
    exit 1
fi
if grep -Fq 'localStorage.setItem(STORAGE_KEY, JSON.stringify(merged))' "$TMP/web/generated/patches/ai_models_menu.js"; then
    echo "Security regression: raw merged BYOK config persisted to localStorage" >&2
    exit 1
fi

if command -v node >/dev/null 2>&1; then
    node - "$TMP/web/generated/patches/ai_models_menu.js" <<'EOF'
const fs = require('fs');
const vm = require('vm');
const assert = require('assert');
const code = fs.readFileSync(process.argv[2], 'utf8');

function createMockStorage(initial) {
  const store = new Map(Object.entries(initial || {}));
  return {
    getItem: (k) => (store.has(k) ? store.get(k) : null),
    setItem: (k, v) => { store.set(k, String(v)); },
    removeItem: (k) => { store.delete(k); },
    _raw: store,
  };
}

function runBundle({ android, initialStorage }) {
  const localStorage = createMockStorage(initialStorage);
  const windowObj = {
    __APP_CONFIG__: {},
    __AG_NATIVE_BRIDGE_TOKEN__: 'tok-test',
    Android: android,
    localStorage,
    addEventListener: () => {},
    removeEventListener: () => {},
  };
  const doc = {
    readyState: 'loading',
    body: null,
    head: null,
    addEventListener: () => {},
    querySelectorAll: () => [],
    querySelector: () => null,
    createElement: () => ({ style: {}, setAttribute: () => {}, appendChild: () => {}, addEventListener: () => {} }),
  };
  const ctx = {
    window: windowObj,
    document: doc,
    localStorage,
    console,
    setTimeout,
    clearTimeout,
    requestAnimationFrame: (fn) => fn(),
    MutationObserver: function () { this.observe = () => {}; this.disconnect = () => {}; },
  };
  vm.createContext(ctx);
  vm.runInContext(code, ctx);
  return { window: windowObj, localStorage };
}

const legacySecretPayload = JSON.stringify({
  enabled: true,
  activeProfileId: 'p1',
  profiles: [{
    id: 'p1',
    name: 'OpenAI #1',
    providerId: 'openai',
    apiKey: 'sk-live-secret-123456',
    baseUrl: 'https://api.openai.com/v1',
    wireProtocol: 'openai',
    customHeaders: { Authorization: 'Bearer super-secret-hdr', 'X-Org': 'org-secret' },
    enabled: true,
  }],
  providers: {
    openai: {
      apiKey: 'sk-live-secret-123456',
      customHeaders: { Authorization: 'Bearer super-secret-hdr' },
    },
  },
});

// 1. On Android native bridge: legacy plaintext localStorage is purged immediately,
//    window.__agAiModels exposes only UI open/close controls, and failover switch never writes secrets to localStorage.
{
  let bridgeGets = 0;
  const { window: win, localStorage } = runBundle({
    android: {
      getAiConfig: (tok) => {
        assert.strictEqual(tok, 'tok-test');
        bridgeGets++;
        return legacySecretPayload;
      },
      saveAiConfig: () => true,
      getAiProfileHealth: () => '{"ok":true,"profiles":{}}',
      resetAiProfileHealth: () => true,
    },
    initialStorage: { agy_ai_models_config_v1: legacySecretPayload },
  });

  assert.ok(win.__agAiModels && win.__agAiModels.__installed === true, '__agAiModels must be installed');
  assert.strictEqual(typeof win.__agAiModels.openModal, 'function');
  assert.strictEqual(typeof win.__agAiModels.closeModal, 'function');
  assert.strictEqual(win.__agAiModels.getConfig, undefined, 'getConfig must not be exposed on window.__agAiModels');
  assert.strictEqual(win.__agAiModels.saveConfig, undefined, 'saveConfig must not be exposed on window.__agAiModels');
  assert.strictEqual(win.__agAiModels.getHealth, undefined, 'getHealth must not be exposed on window.__agAiModels');
  assert.strictEqual(win.__agAiModels.resetHealth, undefined, 'resetHealth must not be exposed on window.__agAiModels');
  assert.strictEqual(Object.isFrozen(win.__agAiModels), true, '__agAiModels must be frozen');
  assert.strictEqual(localStorage.getItem('agy_ai_models_config_v1'), null, 'legacy plaintext localStorage must be purged on Android');

  // Profile switch callback must not repopulate localStorage with secrets.
  win.__onAgAiProfileSwitched({ toId: 'p2' });
  assert.strictEqual(localStorage.getItem('agy_ai_models_config_v1'), null, '__onAgAiProfileSwitched must not write secrets to localStorage on Android');
}

// 2. Without Android native bridge (standalone browser dev): legacy secrets in localStorage must be scrubbed immediately.
{
  const { window: win, localStorage } = runBundle({
    android: undefined,
    initialStorage: { agy_ai_models_config_v1: legacySecretPayload },
  });
  const after = localStorage.getItem('agy_ai_models_config_v1');
  assert.ok(after !== null, 'standalone dev fallback retains non-secret UI metadata');
  assert.ok(!after.includes('sk-live-secret-123456'), 'apiKey must be scrubbed from standalone localStorage');
  assert.ok(!after.includes('super-secret-hdr'), 'customHeaders must be scrubbed from standalone localStorage');
  const parsed = JSON.parse(after);
  assert.strictEqual(parsed.profiles[0].apiKey, '');
  assert.deepStrictEqual(parsed.profiles[0].customHeaders, {});
  assert.strictEqual(parsed.providers.openai.apiKey, '');
  assert.deepStrictEqual(parsed.providers.openai.customHeaders, {});

  win.__onAgAiProfileSwitched({ toId: 'p2' });
  const afterSwitch = localStorage.getItem('agy_ai_models_config_v1');
  assert.ok(!afterSwitch.includes('sk-live-secret-123456'), 'apiKey must stay absent after profile switch');
  assert.ok(!afterSwitch.includes('super-secret-hdr'), 'customHeaders must stay absent after profile switch');
}
EOF
fi

# Side Question "Insert into main conversation" must persist draft while occluded and close mobile/popover sheet.
grep -Fq '__agSideQuestionInsertPatch' "$TMP/web/generated/main.js" || {
    echo "Side Question insert patch missing (__agSideQuestionInsertPatch not found)" >&2; exit 1; }

if command -v node >/dev/null 2>&1; then
    node - "$TMP/web/generated/main.js" <<'EOF'
const fs = require('fs');
const vm = require('vm');
const assert = require('assert');
const code = fs.readFileSync(process.argv[2], 'utf8');
const start = code.indexOf('function Wid(){');
assert.ok(start !== -1, 'function Wid not found');
const end = code.indexOf('};function p3(', start);
assert.ok(end !== -1, 'end of function Wid not found');
const widSrc = code.slice(start, end + 1);

function runCase({ presentation, initialDraft, staleEditorNodes, media }) {
  const drafts = {};
  if (initialDraft) drafts['c1'] = initialDraft;
  let editorNodes = staleEditorNodes ? [...staleEditorNodes] : [];
  let closedScope = null;
  let maximized = presentation === 'maximized';
  const dispatched = [];

  const editor = {
    _rootElement: { contains: () => false },
    setEditorState(state) {
      editorNodes = [...state.root.children];
    },
    update(fn) {
      fn();
    },
    getEditorState() {
      return { toJSON: () => ({ root: { children: [...editorNodes] } }) };
    },
  };
  const inputRef = { current: { lexicalRef: { current: editor }, getMediaAttachments: () => media || [] } };
  const o3 = new Map([['c1', new Set([inputRef])]]);
  const panelScope = { kind: 'cascadeId', cascadeId: 'c1' };

  const ctx = {
    F: { useCallback: (fn) => fn },
    Zp: () => () => {},
    am: () => ({
      getState: () => ({ inputDrafts: { drafts } }),
      dispatch: (act) => {
        dispatched.push(act);
        if (act.type === 'setInputDraft') drafts[act.payload.scope] = act.payload.draft;
        if (act.type === 'setSidePanelMaximized') maximized = act.payload;
      },
    }),
    SZ: () => (ps) => { closedScope = ps; },
    SP: () => panelScope,
    KOc: () => presentation,
    o3,
    tw: (_ed, json) => json,
    Cw: () => ({ setDirection() {}, clear() { editorNodes = []; } }),
    H0a: (_ed, items) => { editorNodes.push(...items); },
    hB: (json) => json,
    jzd: (m) => [...m],
    b1a: (payload) => ({ type: 'setInputDraft', payload }),
    fu: (payload) => ({ type: 'setSidePanelMaximized', payload }),
    document: { activeElement: null },
  };
  vm.createContext(ctx);
  vm.runInContext(widSrc, ctx);
  const insert = ctx.Wid();
  const ok = insert('c1', [{ type: 'sideQuestionQuote', text: 'Answer' }]);
  assert.strictEqual(ok, true, `Wid() should return true for ${presentation}`);

  // Simulate kzd.onReveal() overwriting the Lexical editor from Redux inputDrafts when un-occluded.
  const isOccluded = presentation === 'stacked' || presentation === 'popover' || presentation === 'maximized';
  if (isOccluded) {
    const saved = drafts['c1'];
    editorNodes = saved ? [...saved.editorStateJson.root.children] : [];
  }
  return { editorNodes, drafts, closedScope, maximized, dispatched };
}

// 1. Mobile bottom sheet ("stacked"): persists inserted item across onReveal() and closes sheet.
const stacked = runCase({ presentation: 'stacked', initialDraft: undefined, staleEditorNodes: [] });
assert.strictEqual(stacked.editorNodes.length, 1, 'stacked: inserted quote must survive onReveal');
assert.strictEqual(stacked.editorNodes[0].text, 'Answer');
assert.deepStrictEqual(stacked.closedScope, { kind: 'cascadeId', cascadeId: 'c1' }, 'stacked: must close bottom sheet');

// 2. Narrow desktop popover ("popover"): appends to existing draft, survives onReveal(), and closes popover.
const popover = runCase({
  presentation: 'popover',
  initialDraft: { editorStateJson: { root: { children: [{ type: 'text', text: 'Existing' }] } }, media: ['img1'] },
  staleEditorNodes: [],
});
assert.strictEqual(popover.editorNodes.length, 2, 'popover: must preserve existing draft and append quote');
assert.strictEqual(popover.editorNodes[0].text, 'Existing');
assert.strictEqual(popover.editorNodes[1].text, 'Answer');
assert.deepStrictEqual(popover.drafts['c1'].media, ['img1'], 'popover: must preserve media attachments');
assert.deepStrictEqual(popover.closedScope, { kind: 'cascadeId', cascadeId: 'c1' }, 'popover: must close drawer');

// 3. Maximized aux pane ("maximized"): persists quote and unmaximizes instead of closing aux pane.
const max = runCase({ presentation: 'maximized', initialDraft: undefined, staleEditorNodes: [{ type: 'stale' }] });
assert.strictEqual(max.editorNodes.length, 1, 'maximized: must clear stale editor and persist quote');
assert.strictEqual(max.editorNodes[0].text, 'Answer');
assert.strictEqual(max.maximized, false, 'maximized: must unmaximize to docked view');
assert.strictEqual(max.closedScope, null, 'maximized: must not close aux pane');

// 4. Docked side-by-side ("docked"): inserts directly without closing or unmaximizing.
const docked = runCase({ presentation: 'docked', initialDraft: undefined, staleEditorNodes: [{ type: 'text', text: 'Keep' }] });
assert.strictEqual(docked.editorNodes.length, 2, 'docked: must append directly to live editor');
assert.strictEqual(docked.closedScope, null, 'docked: must keep aux pane open');
assert.strictEqual(docked.dispatched.length, 0, 'docked: must not dispatch occluded sync/close actions');
EOF
fi

# Desktop Mode interior-screen horizontal swipe for Left Sidebar & Right Side Panel (including popover mode & Swarm sidecar relay).
grep -Fq '__agDesktopSwipePatch' "$TMP/web/generated/main.js" || {
    echo "Desktop swipe patch missing (__agDesktopSwipePatch not found)" >&2; exit 1; }
grep -Fq 'ob=WZd({left:!y||E||(ca||jb&&ba)&&!k?void 0:{isOpen:k,setOpen:mb},right:!(y&&sa&&Kb)||U&&k?void 0:{isOpen:ba,setOpen:Ya}})' "$TMP/web/generated/main.js" || {
    echo "Desktop swipe c_d wiring missing (popover right swipe not enabled)" >&2; exit 1; }
grep -Fq '"__ag_sidecar_swipe"' "$TMP/web/generated/main.js" || {
    echo "Sidecar swipe message relay missing in WZd" >&2; exit 1; }
grep -Fq '"data-testid":"side-panel-popover-backdrop"' "$TMP/web/generated/main.js" || {
    echo "Side panel popover backdrop data-testid missing" >&2; exit 1; }

# Settings hamburger menu drawer horizontal swipe & Android Back backdrop hook.
grep -Fq '__agSettingsMenuSwipePatch' "$TMP/web/generated/main.js" || {
    echo "Settings menu swipe patch missing (__agSettingsMenuSwipePatch not found)" >&2; exit 1; }
grep -Fq '"data-testid":"settings-menu-backdrop"' "$TMP/web/generated/main.js" || {
    echo "Settings menu backdrop data-testid missing" >&2; exit 1; }
grep -Fq '"data-testid":"settings-menu-drawer"' "$TMP/web/generated/main.js" || {
    echo "Settings menu drawer data-testid missing" >&2; exit 1; }

if command -v node >/dev/null 2>&1; then
    node - "$TMP/web/generated/main.js" <<'EOF'
const fs = require('fs');
const vm = require('vm');
const assert = require('assert');
const code = fs.readFileSync(process.argv[2], 'utf8');
const start = code.indexOf('const UZd=1/3;function VZd(');
assert.ok(start !== -1, 'VZd/WZd start not found');
const end = code.indexOf('function XZd(', start);
assert.ok(end !== -1, 'WZd end not found');
const swipeSrc = code.slice(start, end);

class MockElement {
  constructor({ parent = null, style = {}, scrollWidth = 400, clientWidth = 400, scrollLeft = 0, closestMatches = false } = {}) {
    this.parentElement = parent;
    this._style = { touchAction: 'auto', overflowX: 'visible', direction: 'ltr', ...style };
    this.scrollWidth = scrollWidth;
    this.clientWidth = clientWidth;
    this.scrollLeft = scrollLeft;
    this._closestMatches = closestMatches;
  }
  closest() { return this._closestMatches ? this : null; }
  contains(node) {
    let cur = node;
    while (cur) {
      if (cur === this) return true;
      cur = cur.parentElement;
    }
    return false;
  }
  getBoundingClientRect() { return { left: 0, right: 400, width: 400, top: 0, height: 800 }; }
}

function runSwipe({ leftCfg, rightCfg, startX, moves, endX, targetOpts = {}, modalOpen = false }) {
  let now = 1000;
  const listeners = new Map();
  const win = {
    addEventListener(type, fn) { listeners.set(type, fn); },
    removeEventListener(type, fn) { if (listeners.get(type) === fn) listeners.delete(type); },
    getComputedStyle(el) { return el._style; },
  };
  const doc = {
    defaultView: win,
    querySelector: () => (modalOpen ? {} : null),
  };
  const container = new MockElement();
  container.ownerDocument = doc;
  const target = new MockElement({ parent: container, ...targetOpts });
  target.ownerDocument = doc;

  const ctx = {
    Element: MockElement,
    HTMLElement: MockElement,
    window: win,
    performance: { now: () => now },
    setTimeout: () => 1,
    clearTimeout: () => {},
    Pk: (v) => ({ current: v }),
    F: {
      useRef: (init) => ({ current: init }),
      useCallback: (fn) => fn,
      useEffect: () => {},
    },
  };
  vm.createContext(ctx);
  vm.runInContext(swipeSrc, ctx);

  const calls = [];
  const cfg = {
    left: leftCfg ? { isOpen: leftCfg.isOpen, setOpen: (v) => calls.push(['left', v]) } : undefined,
    right: rightCfg ? { isOpen: rightCfg.isOpen, setOpen: (v) => calls.push(['right', v]) } : undefined,
  };
  const onTouchStartCapture = ctx.WZd(cfg);
  assert.strictEqual(typeof onTouchStartCapture, 'function');

  const touch = (x, y) => ({ identifier: 1, target, clientX: x, clientY: y });
  onTouchStartCapture({ touches: [touch(startX, 300)], currentTarget: container, target });

  for (const [dx, dy, dt] of moves) {
    now += dt;
    const onMove = listeners.get('touchmove');
    if (onMove) {
      onMove({
        touches: [touch(startX + dx, 300 + dy)],
        cancelable: true,
        defaultPrevented: false,
        preventDefault() {},
      });
    }
  }
  now += 16;
  const onEnd = listeners.get('touchend');
  if (onEnd) {
    onEnd({
      touches: [],
      changedTouches: [touch(endX, 300)],
    });
  }
  return { calls, activeListeners: listeners.size };
}

// 1. Center swipe right opens left sidebar without needing edge start.
let res = runSwipe({
  leftCfg: { isOpen: false },
  rightCfg: { isOpen: false },
  startX: 200,
  moves: [[20, 4, 16], [55, 6, 16], [85, 8, 16]],
  endX: 285,
});
assert.deepStrictEqual(res.calls, [['left', true]], 'center swipe right must open left sidebar');
assert.strictEqual(res.activeListeners, 0, 'listeners must be cleaned up');

// 2. Center swipe left opens right side panel (including portrait popover mode).
res = runSwipe({
  leftCfg: { isOpen: false },
  rightCfg: { isOpen: false },
  startX: 200,
  moves: [[-20, 4, 16], [-55, 6, 16], [-85, 8, 16]],
  endX: 115,
});
assert.deepStrictEqual(res.calls, [['right', true]], 'center swipe left must open right side panel');

// 3. Left overlay open (right disabled by U&&k): swipe left from right side closes left sidebar.
res = runSwipe({
  leftCfg: { isOpen: true },
  rightCfg: null,
  startX: 300,
  moves: [[-25, 2, 16], [-75, 4, 16]],
  endX: 225,
});
assert.deepStrictEqual(res.calls, [['left', false]], 'swipe left anywhere must close open left sidebar');

// 4. Right popover open (left disabled by jb&&ba&&!k): swipe right from left/center closes right panel.
res = runSwipe({
  leftCfg: null,
  rightCfg: { isOpen: true },
  startX: 100,
  moves: [[25, 2, 16], [75, 4, 16]],
  endX: 175,
});
assert.deepStrictEqual(res.calls, [['right', false]], 'swipe right anywhere must close open right popover');

// 5. Outer 24px edges are ignored so Android system back gesture is never intercepted.
res = runSwipe({
  leftCfg: { isOpen: false },
  rightCfg: { isOpen: false },
  startX: 10,
  moves: [[25, 0, 16], [80, 0, 16]],
  endX: 90,
});
assert.deepStrictEqual(res.calls, [], 'left 24px edge must be ignored for system back');

res = runSwipe({
  leftCfg: { isOpen: false },
  rightCfg: { isOpen: false },
  startX: 390,
  moves: [[-25, 0, 16], [-80, 0, 16]],
  endX: 310,
});
assert.deepStrictEqual(res.calls, [], 'right 24px edge must be ignored for system back');

// 6. Vertical scrolling does not trigger sidebar swipe.
res = runSwipe({
  leftCfg: { isOpen: false },
  rightCfg: { isOpen: false },
  startX: 200,
  moves: [[15, 40, 16], [25, 90, 16]],
  endX: 225,
});
assert.deepStrictEqual(res.calls, [], 'vertical scroll must not trigger swipe');

// 7. Horizontally scrollable code block with room to scroll left blocks right-panel open,
//    while swiping right at scrollLeft=0 still opens left sidebar.
res = runSwipe({
  leftCfg: { isOpen: false },
  rightCfg: { isOpen: false },
  startX: 200,
  moves: [[-25, 0, 16], [-80, 0, 16]],
  endX: 120,
  targetOpts: { style: { overflowX: 'auto' }, scrollWidth: 800, clientWidth: 360, scrollLeft: 0 },
});
assert.deepStrictEqual(res.calls, [], 'scrollable ancestor with remaining right scroll must not trigger swipe left');

res = runSwipe({
  leftCfg: { isOpen: false },
  rightCfg: { isOpen: false },
  startX: 200,
  moves: [[25, 0, 16], [80, 0, 16]],
  endX: 280,
  targetOpts: { style: { overflowX: 'auto' }, scrollWidth: 800, clientWidth: 360, scrollLeft: 0 },
});
assert.deepStrictEqual(res.calls, [['left', true]], 'at scrollLeft=0, swipe right should open left sidebar');

// 8. Open modal/sheet blocks background swipe.
res = runSwipe({
  leftCfg: { isOpen: false },
  rightCfg: { isOpen: false },
  startX: 200,
  moves: [[25, 0, 16], [80, 0, 16]],
  endX: 280,
  modalOpen: true,
});
assert.deepStrictEqual(res.calls, [], 'open modal must block sidebar swipe');

// 9. Wide docked mode disambiguation: left docked open + right closed, swipe left on left half closes left,
//    swipe left on right half opens right.
res = runSwipe({
  leftCfg: { isOpen: true },
  rightCfg: { isOpen: false },
  startX: 120,
  moves: [[-25, 0, 16], [-80, 0, 16]],
  endX: 40,
});
assert.deepStrictEqual(res.calls, [['left', false]], 'docked left half swipe left closes left sidebar');

res = runSwipe({
  leftCfg: { isOpen: true },
  rightCfg: { isOpen: false },
  startX: 280,
  moves: [[-25, 0, 16], [-80, 0, 16]],
  endX: 200,
});
assert.deepStrictEqual(res.calls, [['right', true]], 'docked right half swipe left opens right side panel');

// 10. Sidecar iframe __ag_sidecar_swipe postMessage closes open right panel only from loopback origin.
{
  const winListeners = new Map();
  const win = {
    addEventListener(type, fn) { winListeners.set(type, fn); },
    removeEventListener(type, fn) { if (winListeners.get(type) === fn) winListeners.delete(type); },
  };
  const effectCleanups = [];
  const calls = [];
  const ctx = {
    Element: MockElement,
    HTMLElement: MockElement,
    window: win,
    performance: { now: () => 1000 },
    setTimeout: () => 1,
    clearTimeout: () => {},
    Pk: (v) => ({ current: v }),
    F: {
      useRef: (init) => ({ current: init }),
      useCallback: (fn) => fn,
      useEffect: (fn) => { const c = fn(); if (typeof c === 'function') effectCleanups.push(c); },
    },
  };
  vm.createContext(ctx);
  vm.runInContext(swipeSrc, ctx);
  ctx.WZd({ right: { isOpen: true, setOpen: (v) => calls.push(['right', v]) } });
  const onMsg = winListeners.get('message');
  assert.strictEqual(typeof onMsg, 'function', 'WZd must register window message listener');
  onMsg({ origin: 'https://evil.example', data: { type: '__ag_sidecar_swipe', direction: 'right' } });
  assert.deepStrictEqual(calls, [], 'non-loopback origin must be rejected');
  onMsg({ origin: 'http://localhost:33573', data: { type: '__ag_sidecar_swipe', direction: 'right' } });
  assert.deepStrictEqual(calls, [['right', false]], 'loopback sidecar swipe right must close right panel');
  effectCleanups.forEach((c) => c());
  assert.strictEqual(winListeners.size, 0, 'message listener must be cleaned up on unmount');
}

// 11. Settings hamburger menu drawer (Dtc) horizontal swipe open/close + edge guard.
{
  const dtcStart = code.indexOf('function Dtc(){');
  assert.ok(dtcStart !== -1, 'function Dtc not found');
  const dtcEnd = code.indexOf('};function Etc(', dtcStart);
  assert.ok(dtcEnd !== -1, 'end of function Dtc not found');
  const dtcSrc = code.slice(dtcStart, dtcEnd + 2);

  function runDtcSwipe({ initiallyOpen, startX, onMenuBtn = false, moves, endX }) {
    let now = 1000;
    const winListeners = new Map();
    const rootListeners = new Map();
    const win = {
      addEventListener(type, fn) { winListeners.set(type, fn); },
      removeEventListener(type, fn) { if (winListeners.get(type) === fn) winListeners.delete(type); },
      getComputedStyle(el) { return el._style; },
    };
    const doc = { defaultView: win, querySelector: () => null };
    const root = new MockElement();
    root.ownerDocument = doc;
    root.addEventListener = (type, fn) => rootListeners.set(type, fn);
    root.removeEventListener = (type, fn) => { if (rootListeners.get(type) === fn) rootListeners.delete(type); };
    const header = new MockElement({ parent: root });
    header.ownerDocument = doc;
    const target = new MockElement({ parent: root });
    target.ownerDocument = doc;
    target.closest = (sel) => (onMenuBtn && sel.includes('Open settings menu') ? target : null);

    let state = initiallyOpen ? '["General",null,null,null]' : null;
    const stateChanges = [];
    const refs = [];
    const effects = [];
    const ctx = {
      Element: MockElement,
      HTMLElement: MockElement,
      window: win,
      performance: { now: () => now },
      setTimeout: () => 1,
      clearTimeout: () => {},
      BF: 'BF', CF: 'CF', DF: 'DF', FF: 'FF',
      cm: (sel) => (sel === 'BF' ? 'General' : null),
      Hqc: () => ['Settings', 'General'],
      dA: () => null,
      Ctc: () => null,
      F: {
        Fragment: 'Fragment',
        createElement: (_tag, props) => {
          if (props && props.ref) props.ref.current = header;
          return null;
        },
        useState: () => [state, (v) => { state = v; stateChanges.push(v); }],
        useRef: (init) => { const r = { current: init }; refs.push(r); return r; },
        useEffect: (fn) => { effects.push(fn); },
      },
    };
    vm.createContext(ctx);
    vm.runInContext(dtcSrc, ctx);
    ctx.Dtc();
    const cleanups = effects.map((fn) => fn()).filter((c) => typeof c === 'function');
    const onStart = rootListeners.get('touchstart');
    assert.strictEqual(typeof onStart, 'function', 'Dtc must register touchstart on Settings root');

    const touch = (x, y) => ({ identifier: 1, target, clientX: x, clientY: y });
    onStart({ touches: [touch(startX, 200)], target });
    for (const [dx, dy, dt] of moves) {
      now += dt;
      const onMove = winListeners.get('touchmove');
      if (onMove) {
        onMove({
          touches: [touch(startX + dx, 200 + dy)],
          cancelable: true,
          defaultPrevented: false,
          preventDefault() {},
        });
      }
    }
    now += 16;
    const onEnd = winListeners.get('touchend');
    if (onEnd) onEnd({ touches: [], changedTouches: [touch(endX, 200)] });
    cleanups.forEach((c) => c());
    return { stateChanges, rootListeners: rootListeners.size, winListeners: winListeners.size };
  }

  let d = runDtcSwipe({
    initiallyOpen: false,
    startX: 18,
    onMenuBtn: true,
    moves: [[25, 0, 16], [80, 0, 16]],
    endX: 98,
  });
  assert.deepStrictEqual(d.stateChanges, ['["General",null,null,null]'], 'swipe right on hamburger button opens Settings drawer');

  d = runDtcSwipe({
    initiallyOpen: false,
    startX: 180,
    onMenuBtn: false,
    moves: [[25, 2, 16], [85, 4, 16]],
    endX: 265,
  });
  assert.deepStrictEqual(d.stateChanges, ['["General",null,null,null]'], 'interior swipe right opens Settings drawer');

  d = runDtcSwipe({
    initiallyOpen: true,
    startX: 220,
    onMenuBtn: false,
    moves: [[-25, 2, 16], [-85, 4, 16]],
    endX: 135,
  });
  assert.deepStrictEqual(d.stateChanges, [null], 'swipe left closes open Settings drawer');

  d = runDtcSwipe({
    initiallyOpen: false,
    startX: 12,
    onMenuBtn: false,
    moves: [[25, 0, 16], [80, 0, 16]],
    endX: 92,
  });
  assert.deepStrictEqual(d.stateChanges, [], 'outer 24px edge outside hamburger button must not intercept Android system back');
  assert.strictEqual(d.rootListeners, 0, 'Dtc root listener cleaned up');
  assert.strictEqual(d.winListeners, 0, 'Dtc window listeners cleaned up');
}
EOF
fi

# Onboarding terminal sandbox defaults must be disabled in generated/main.js.
if grep -Fq 'enableTerminalSandbox:!0' "$TMP/web/generated/main.js"; then
    echo "Onboarding patch regression: enableTerminalSandbox:!0 still present in generated/main.js" >&2
    exit 1
fi
if grep -Fq 'sandboxMode:!0' "$TMP/web/generated/main.js"; then
    echo "Onboarding patch regression: sandboxMode:!0 still present in generated/main.js" >&2
    exit 1
fi

# Python-vs-Node byte-for-byte SHA-256 parity and fail-closed verification (on disposable copies).
if command -v python3 >/dev/null 2>&1 && command -v node >/dev/null 2>&1; then
    cp -f "$TMP/web/main.js" "$TMP/parity_py.js"
    cp -f "$TMP/web/main.js" "$TMP/parity_js.js"
    PYTHONDONTWRITEBYTECODE=1 python3 -B "$TMP/web/patch_main.py" "$TMP/parity_py.js" >/dev/null
    node "$TMP/web/patch_main.js" "$TMP/parity_js.js" >/dev/null
    py_sha="$(sha256sum "$TMP/parity_py.js" | cut -d' ' -f1)"
    js_sha="$(sha256sum "$TMP/parity_js.js" | cut -d' ' -f1)"
    gen_sha="$(sha256sum "$TMP/web/generated/main.js" | cut -d' ' -f1)"
    if [ "$py_sha" != "$js_sha" ]; then
        echo "Python-vs-Node patch_main SHA-256 mismatch: py=$py_sha js=$js_sha" >&2
        exit 1
    fi
    if [ "$py_sha" != "$gen_sha" ]; then
        echo "generated/main.js SHA-256 mismatch: expected=$py_sha got=$gen_sha" >&2
        exit 1
    fi

    # Idempotency check for both patchers
    PYTHONDONTWRITEBYTECODE=1 python3 -B "$TMP/web/patch_main.py" "$TMP/parity_py.js" >/dev/null
    node "$TMP/web/patch_main.js" "$TMP/parity_js.js" >/dev/null
    [ "$(sha256sum "$TMP/parity_py.js" | cut -d' ' -f1)" = "$py_sha" ] || {
        echo "patch_main.py is not idempotent" >&2; exit 1; }
    [ "$(sha256sum "$TMP/parity_js.js" | cut -d' ' -f1)" = "$js_sha" ] || {
        echo "patch_main.js is not idempotent" >&2; exit 1; }

    # Fail-closed check: breaking any mandatory sub-patch must exit non-zero in BOTH patchers
    # and must not leave a half-patched file written to disk.
    PYTHONDONTWRITEBYTECODE=1 python3 -B - "$TMP/web/main.js" "$TMP" <<'EOF'
import os, sys
src_path, tmp_dir = sys.argv[1], sys.argv[2]
with open(src_path, "r", encoding="utf-8", newline="") as f:
    raw = f.read()

cases = [
    ("onboarding_sandbox", "enableTerminalSandbox:!0,cascadeAutoExecutionPolicy:", "enableTerminalSandbox:!0,brokenAutoExecPolicy:"),
    ("vpd_c1", "F.createElement(vpd,{fileContents:q,\ncustomNotFoundView:d,", "F.createElement(vpd,{fileContents:q_BROKEN,\ncustomNotFoundView:d,"),
    ("hybrid_locked", "function ZCd(a){var b=[];", "function ZCd_BROKEN(a){var b=[];"),
    ("portrait_aux", 'auxPaneComponent:{feature:{location:"sidebar",', 'auxPaneComponent_BROKEN:{feature:{location:"sidebar",'),
    ("appearance", '{label:"Theme"', '{label:"Theme_BROKEN"'),
]
for name, old, new in cases:
    assert old in raw, f"selftest setup failed: {old!r} not in main.js"
    mutated = raw.replace(old, new, 1)
    for ext in ("py", "js"):
        out = os.path.join(tmp_dir, f"fail_{name}_{ext}.js")
        with open(out, "w", encoding="utf-8", newline="") as wf:
            wf.write(mutated)
EOF

    for name in onboarding_sandbox vpd_c1 hybrid_locked portrait_aux appearance; do
        f_py="$TMP/fail_${name}_py.js"
        f_js="$TMP/fail_${name}_js.js"
        pre_py="$(sha256sum "$f_py" | cut -d' ' -f1)"
        pre_js="$(sha256sum "$f_js" | cut -d' ' -f1)"
        if PYTHONDONTWRITEBYTECODE=1 python3 -B "$TMP/web/patch_main.py" "$f_py" >/dev/null 2>&1; then
            echo "Fail-closed regression: patch_main.py exited 0 when '$name' was broken" >&2
            exit 1
        fi
        if node "$TMP/web/patch_main.js" "$f_js" >/dev/null 2>&1; then
            echo "Fail-closed regression: patch_main.js exited 0 when '$name' was broken" >&2
            exit 1
        fi
        [ "$(sha256sum "$f_py" | cut -d' ' -f1)" = "$pre_py" ] || {
            echo "Fail-closed regression: patch_main.py modified file on failure ($name)" >&2; exit 1; }
        [ "$(sha256sum "$f_js" | cut -d' ' -f1)" = "$pre_js" ] || {
            echo "Fail-closed regression: patch_main.js modified file on failure ($name)" >&2; exit 1; }
    done
fi

echo "web build selftest: OK"
