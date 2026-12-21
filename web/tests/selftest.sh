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
                end_idx = index(line, "*/")
                if (end_idx > 0) { line = substr(line, end_idx + 2); in_block = 0 }
                else next
            }
            while (1) {
                start_idx = index(line, "/*")
                if (start_idx == 0) break
                rest = substr(line, start_idx + 2)
                end_idx = index(rest, "*/")
                if (end_idx > 0) {
                    line = substr(line, 1, start_idx - 1) substr(rest, end_idx + 2)
                } else {
                    line = substr(line, 1, start_idx - 1)
                    in_block = 1
                    break
                }
            }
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
grep -Fq '_isFam=u.kind===' "$TMP/web/generated/main.js" || {
    echo "Hybrid orchestrator row fix missing (_isFam snapshot not found)" >&2; exit 1; }
grep -Fq '__agOverviewBrowserPatch' "$TMP/web/generated/main.js" || {
    echo "Overview Browser launcher patch missing (__agOverviewBrowserPatch not found)" >&2; exit 1; }
grep -Fq 'window.Android.openAgentBrowser(window.__AG_NATIVE_BRIDGE_TOKEN__||"")' "$TMP/web/generated/main.js" || {
    echo "Overview Browser launcher native bridge token call missing" >&2; exit 1; }
grep -Eq 't&&H\.createElement\((Obe|OZd),\{deferMenuFocus:!0\}\)' "$TMP/web/generated/main.js" || {
    echo "Model selector manual plan/quota refresh button (Obe/OZd) missing" >&2; exit 1; }
grep -Fq '`${g}-reveal`},d.label' "$TMP/web/generated/main.js" || {
    echo "Unpreviewable file view revealAction button missing" >&2; exit 1; }
[ -s "$TMP/web/i18n/en.json" ] || { echo "Missing web/i18n/en.json" >&2; exit 1; }
[ -s "$TMP/web/i18n/id.json" ] || { echo "Missing web/i18n/id.json" >&2; exit 1; }
grep -Fq '__agI18nCatalogPathPatch' "$TMP/web/generated/main.js" || {
    echo "i18n catalog path patch missing (__agI18nCatalogPathPatch not found)" >&2; exit 1; }
if command -v node >/dev/null 2>&1; then
    node - "$TMP/web/generated/main.js" <<'EOF'
const fs = require('fs');
const vm = require('vm');
const assert = require('assert');
const code = fs.readFileSync(process.argv[2], 'utf8');
const isV242I18n = code.includes('function r7e(a,b,c){');
const start = isV242I18n ? code.indexOf('function r7e(a,b,c){') : code.indexOf('function aRe(a,b,c){');
assert.ok(start !== -1, 'function r7e/aRe not found');
const end = isV242I18n ? code.indexOf('async function v7e(', start) : code.indexOf('async function bRe(', start);
assert.ok(end !== -1, 'end of function r7e/aRe not found');
const fnSrc = code.slice(start, end);
const ctx = {
  URL,
  encodeURIComponent,
  XQe: /^[A-Za-z0-9-]+$/,
  n7e: /^[A-Za-z0-9-]+$/,
  VQe: new Set(['https://www.gstatic.com']),
  l7e: new Set(['https://www.gstatic.com']),
  WQe: new Set(['', 'text/javascript']),
  m7e: new Set(['', 'text/javascript']),
  $Qe: './generated/main.js?v=abc123',
  q7e: './generated/main.js?v=abc123',
};
vm.createContext(ctx);
vm.runInContext(fnSrc, ctx);
const i18nFn = ctx.r7e || ctx.aRe;
assert.strictEqual(i18nFn('en', './generated/main.js?v=abc123', 'https://127.0.0.1:45157/'), '/i18n/en.json?v=abc123');
assert.strictEqual(i18nFn('id', './generated/main.js?v=abc123', 'https://127.0.0.1:45157/'), '/i18n/id.json?v=abc123');
assert.strictEqual(i18nFn('en', '/sub/generated/main.js?v=1', 'https://127.0.0.1:45157/sub/'), '/sub/i18n/en.json?v=1');
EOF
fi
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
const isV242 = code.includes('function $3d(){');
const start = isV242 ? code.indexOf('function $3d(){') : code.indexOf('function iFd(){');
assert.ok(start !== -1, 'function $3d/iFd not found');
const end = isV242 ? code.indexOf('};function a4d(', start) : code.indexOf('};function F3(', start);
assert.ok(end !== -1, 'end of function $3d/iFd not found');
const widSrc = code.slice(start, end + 1);

function runCase({ presentation, initialDraft, staleEditorNodes, media, withUpstreamGvd = false }) {
  const drafts = {};
  if (initialDraft) drafts['c1'] = initialDraft;
  let editorNodes = staleEditorNodes ? [...staleEditorNodes] : [];
  let closedScope = null;
  let maximized = presentation === 'maximized';
  let gvdCalls = 0;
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
  const E3 = new Map([['c1', new Set([inputRef])]]);
  const Red = new WeakMap();
  if (withUpstreamGvd) {
    Red.set(editor, (fn) => {
      gvdCalls++;
      const prev = drafts['c1'];
      editorNodes = prev ? [...prev.editorStateJson.root.children] : [];
      fn();
      drafts['c1'] = { editorStateJson: { root: { children: [...editorNodes] } }, media: prev?.media ?? [] };
    });
  }
  const panelScope = { kind: 'cascadeId', cascadeId: 'c1' };

  const ctx = {
    chrome: { i18n: { getMessage: (k) => k } },
    H: { useCallback: (fn) => fn },
    vo: () => () => {},
    Oo: () => () => {},
    tl: () => ({
      getState: () => ({ inputDrafts: { drafts } }),
      dispatch: (act) => {
        dispatched.push(act);
        if (act.type === 'setInputDraft') drafts[act.payload.scope] = act.payload.draft;
        if (act.type === 'setSidePanelMaximized') maximized = act.payload;
      },
    }),
    Dl: () => ({
      getState: () => ({ inputDrafts: { drafts } }),
      dispatch: (act) => {
        dispatched.push(act);
        if (act.type === 'setInputDraft') drafts[act.payload.scope] = act.payload.draft;
        if (act.type === 'setSidePanelMaximized') maximized = act.payload;
      },
    }),
    E_: () => (ps) => { closedScope = ps; },
    S2: () => (ps) => { closedScope = ps; },
    MO: () => panelScope,
    pQ: () => panelScope,
    B$c: () => presentation,
    xGd: () => presentation,
    E3,
    X3d: E3,
    gFd: () => editor,
    Y3d: () => editor,
    Red,
    GHd: Red,
    Sed: (ed, fn) => { const h = Red.get(ed); if (h) h(fn); else fn(); },
    HHd: (ed, fn) => { const h = Red.get(ed); if (h) h(fn); else fn(); },
    Jt: (_ed, json) => json,
    nu: (_ed, json) => json,
    oy: () => { editorNodes = []; },
    Yy: () => { editorNodes = []; },
    b7a: (_ed, items) => { editorNodes.push(...items); },
    L7a: (_ed, items) => { editorNodes.push(...items); },
    gy: (json) => json,
    Py: (json) => json,
    Ted: (m) => [...m],
    IHd: (m) => [...m],
    v7a: (payload) => ({ type: 'setInputDraft', payload }),
    i8a: (payload) => ({ type: 'setInputDraft', payload }),
    JKa: (payload) => ({ type: 'setSidePanelMaximized', payload }),
    dLa: (payload) => ({ type: 'setSidePanelMaximized', payload }),
    document: { activeElement: null },
  };
  vm.createContext(ctx);
  vm.runInContext(widSrc, ctx);
  const insert = isV242 ? ctx.$3d() : ctx.iFd();
  const ok = insert('c1', [{ type: 'sideQuestionQuote', text: 'Answer' }]);
  assert.strictEqual(ok, true, `iFd() should return true for ${presentation}`);

  // Simulate ivd.onReveal() overwriting the Lexical editor from Redux inputDrafts when un-occluded.
  const isOccluded = presentation === 'stacked' || presentation === 'popover' || presentation === 'maximized';
  if (isOccluded) {
    const saved = drafts['c1'];
    editorNodes = saved ? [...saved.editorStateJson.root.children] : [];
  }
  return { editorNodes, drafts, closedScope, maximized, dispatched, gvdCalls };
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

// 3b. Maximized aux pane with upstream v2.39 fvd/gvd registered: delegates to gvd and unmaximizes cleanly.
const maxGvd = runCase({ presentation: 'maximized', initialDraft: undefined, staleEditorNodes: [{ type: 'stale' }], withUpstreamGvd: true });
assert.strictEqual(maxGvd.gvdCalls, 1, 'maximized+fvd: must delegate to upstream gvd');
assert.strictEqual(maxGvd.editorNodes.length, 1, 'maximized+fvd: inserted quote must survive onReveal');
assert.strictEqual(maxGvd.maximized, false, 'maximized+fvd: must unmaximize to docked view');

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
grep -Eq '(Jb=RBe\(\{left:!y\|\|E\|\|\(ka\|\|Ja&&aa\)&&!k\?void 0:\{isOpen:k,setOpen:Pb\},right:!\(y&&ia&&Wa\)\|\|W&&k\?void 0:\{isOpen:aa,setOpen:Bb\}\}\)|uc=Wqe\(\{left:!y\|\|E\|\|\(ja\|\|Sa&&aa\)&&!k\?void 0:\{isOpen:k,setOpen:ic\},right:!\(y&&oa&&Va\)\|\|W&&k\?void 0:\{isOpen:aa,setOpen:Cc\}\}\))' "$TMP/web/generated/main.js" || {
    echo "Desktop swipe RBe/Wqe wiring missing (popover right swipe not enabled)" >&2; exit 1; }
grep -Fq '"__ag_sidecar_swipe"' "$TMP/web/generated/main.js" || {
    echo "Sidecar swipe message relay missing in Qce" >&2; exit 1; }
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
const isV242Swipe = code.includes('var PBe=1/3;function QBe(');
const start = isV242Swipe ? code.indexOf('var PBe=1/3;function QBe(') : code.indexOf('var Uqe=1/3;function Vqe(');
assert.ok(start !== -1, 'QBe/RBe or Vqe/Wqe start not found');
const end = isV242Swipe ? code.indexOf('function SBe(', start) : code.indexOf('function Xqe(', start);
assert.ok(end !== -1, 'RBe/Wqe end not found');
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
    sk: (v) => ({ current: v }),
    tk: (v) => ({ current: v }),
    H: {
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
  const onTouchStartCapture = (ctx.RBe || ctx.Wqe)(cfg);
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
    sk: (v) => ({ current: v }),
    tk: (v) => ({ current: v }),
    H: {
      useRef: (init) => ({ current: init }),
      useCallback: (fn) => fn,
      useEffect: (fn) => { const c = fn(); if (typeof c === 'function') effectCleanups.push(c); },
    },
  };
  vm.createContext(ctx);
  vm.runInContext(swipeSrc, ctx);
  (ctx.RBe || ctx.Wqe)({ right: { isOpen: true, setOpen: (v) => calls.push(['right', v]) } });
  const onMsg = winListeners.get('message');
  assert.strictEqual(typeof onMsg, 'function', 'Wqe must register window message listener');
  onMsg({ origin: 'https://evil.example', data: { type: '__ag_sidecar_swipe', direction: 'right' } });
  assert.deepStrictEqual(calls, [], 'non-loopback origin must be rejected');
  onMsg({ origin: 'http://localhost:33573', data: { type: '__ag_sidecar_swipe', direction: 'right' } });
  assert.deepStrictEqual(calls, [['right', false]], 'loopback sidecar swipe right must close right panel');
  effectCleanups.forEach((c) => c());
  assert.strictEqual(winListeners.size, 0, 'message listener must be cleaned up on unmount');
}

// 11. Settings hamburger menu drawer (PRc) horizontal swipe open/close + edge guard.
{
  const isV242Dtc = code.includes('function vBd(){');
  const dtcStart = isV242Dtc ? code.indexOf('function vBd(){') : code.indexOf('function PRc(){');
  assert.ok(dtcStart !== -1, 'function vBd/PRc not found');
  const dtcEnd = isV242Dtc ? code.indexOf('};function wBd(', dtcStart) : code.indexOf('};function QRc(', dtcStart);
  assert.ok(dtcEnd !== -1, 'end of function vBd/PRc not found');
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
    target.closest = (sel) => (onMenuBtn && (sel.includes('open-settings-menu-btn') || sel.includes('Open settings menu')) ? target : null);

    let state = initiallyOpen ? '["General",null,null,null]' : null;
    const stateChanges = [];
    const refs = [];
    const effects = [];
    const ctx = {
      Element: MockElement,
      HTMLElement: MockElement,
      window: win,
      chrome: { i18n: { getMessage: () => 'Open settings menu' } },
      performance: { now: () => now },
      setTimeout: () => 1,
      clearTimeout: () => {},
      kD: 'kD', lD: 'lD', mD: 'mD', oD: 'oD',
      XD: 'kD', YD: 'lD', ZD: 'mD', aE: 'oD',
      vl: (sel) => (sel === 'kD' ? 'General' : null),
      Fl: (sel) => (sel === 'kD' ? 'General' : null),
      sOc: () => ['Settings', 'General'],
      Ezd: () => ['Settings', 'General'],
      ax: () => null,
      Ix: () => null,
      ORc: () => null,
      uBd: () => null,
      H: {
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
    (ctx.vBd || ctx.PRc)();
    const cleanups = effects.map((fn) => fn()).filter((c) => typeof c === 'function');
    const onStart = rootListeners.get('touchstart');
    assert.strictEqual(typeof onStart, 'function', 'PRc must register touchstart on Settings root');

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
if grep -Fq 'enableTerminalSandbox:!0' "$TMP/web/generated/main.js" || grep -Fq 'ENABLE_TERMINAL_SANDBOX]:!0' "$TMP/web/generated/main.js"; then
    echo "Onboarding patch regression: terminal sandbox default still enabled in generated/main.js" >&2
    exit 1
fi
if grep -Fq 'sandboxMode:!0' "$TMP/web/generated/main.js"; then
    echo "Onboarding patch regression: sandboxMode:!0 still present in generated/main.js" >&2
    exit 1
fi

# Dead-code & dedup verification (#38-Web): unused assets and duplicate patch_main.js must be absent.
if [ -e "$TMP/web/google_signin.svg" ]; then
    echo "Dead asset regression: web/google_signin.svg still present" >&2
    exit 1
fi
if [ -e "$TMP/web/patch_main.js" ]; then
    echo "Duplicate patcher regression: web/patch_main.js still present" >&2
    exit 1
fi

# WebView index.html fallback CSP & valid favicon (#25, #37).
grep -Fq 'http-equiv="Content-Security-Policy"' "$TMP/web/index.html" || {
    echo "Fallback CSP meta tag missing in web/index.html" >&2; exit 1; }
grep -Fq "object-src 'none'; base-uri 'self'" "$TMP/web/index.html" || {
    echo "Fallback CSP missing object-src/base-uri directives in web/index.html" >&2; exit 1; }
if grep -Fq 'antigravity-icon.png' "$TMP/web/index.html"; then
    echo "Broken 404 favicon ./antigravity-icon.png still referenced in web/index.html" >&2
    exit 1
fi
grep -Fq 'rel="icon" type="image/svg+xml" href="data:image/svg+xml,' "$TMP/web/index.html" || {
    echo "Inline SVG data URI favicon missing in web/index.html" >&2; exit 1; }

# Bridge token gating (#32-Web) & remote transport static guards (#25).
grep -Fq "window.Android.setDesktopMode(window.__AG_NATIVE_BRIDGE_TOKEN__||'',v)" "$TMP/web/generated/main.js" || {
    echo "Bridge token regression: setDesktopMode in generated/main.js missing __AG_NATIVE_BRIDGE_TOKEN__" >&2; exit 1; }
if grep -Eq "postMessage\([^;]*['\"]\*['\"]" "$TMP/web/generated/patches/remote_desktop.js"; then
    echo "Security regression: wildcard postMessage('*') found in remote_desktop.js" >&2
    exit 1
fi

if command -v node >/dev/null 2>&1; then
    node - \
        "$TMP/web/generated/bridge.core.js" \
        "$TMP/web/generated/patches/remote_desktop.js" \
        "$TMP/web/generated/patches/catalogue.js" \
        "$TMP/web/generated/patches/theme_sync.js" \
        "$TMP/web/generated/patches/web_optimizations.js" <<'EOF'
const fs = require('fs');
const vm = require('vm');
const assert = require('assert');

const bridgeCoreCode = fs.readFileSync(process.argv[2], 'utf8');
const remoteDesktopCode = fs.readFileSync(process.argv[3], 'utf8');
const catalogueCode = fs.readFileSync(process.argv[4], 'utf8');
const themeSyncCode = fs.readFileSync(process.argv[5], 'utf8');
const webOptCode = fs.readFileSync(process.argv[6], 'utf8');

function runBridgeCore({ search = '', hash = '', pathname = '/', injectedEndpoints, injectedCsrf, fetchImpl }) {
  const cookies = [];
  const replacedUrls = [];
  const locationObj = {
    search,
    hash,
    pathname,
    origin: 'https://127.0.0.1:45157',
  };
  const historyObj = {
    state: null,
    replaceState(_st, _title, url) {
      replacedUrls.push(url);
      const parsed = new URL(url, 'https://127.0.0.1:45157');
      locationObj.pathname = parsed.pathname;
      locationObj.search = parsed.search;
      locationObj.hash = parsed.hash;
    },
  };
  const doc = {
    querySelector: () => null,
    get cookie() { return cookies.join('; '); },
    set cookie(v) { cookies.push(String(v)); },
  };
  const win = {
    location: locationObj,
    history: historyObj,
    document: doc,
    __APP_CONFIG__: {},
    __AG_ENDPOINTS__: injectedEndpoints,
    __AG_CSRF__: injectedCsrf,
    fetch: fetchImpl || (async () => ({ ok: true })),
    atob: (s) => Buffer.from(s, 'base64').toString('binary'),
  };
  const ctx = {
    window: win,
    document: doc,
    URL,
    URLSearchParams,
    Headers,
    console: { log: () => {}, warn: () => {}, error: () => {} },
    setTimeout,
    clearTimeout,
    Promise,
    Date,
  };
  vm.createContext(ctx);
  vm.runInContext(bridgeCoreCode, ctx);
  return { win, locationObj, cookies, replacedUrls };
}

(async () => {
  // 1. endpoints.js: reject ?port=80@evil.tld and non-loopback ?endpoints=
  {
    const { win } = runBridgeCore({
      search: '?port=80@evil.tld&endpoints=core=https://evil.com,core_http=http://127.0.0.1.evil.com,bad=javascript:alert(1)',
    });
    assert.strictEqual(win.__AG_ENDPOINTS__.enginePort, undefined, 'invalid port must be rejected');
    assert.strictEqual(win.__AG_ENDPOINTS__.core, undefined, 'non-loopback core endpoint must be rejected');
    assert.strictEqual(win.__AG_ENDPOINTS__.core_http, undefined, 'non-loopback core_http must be rejected');
    assert.strictEqual(win.__AG_ENDPOINTS__.bad, undefined, 'javascript: endpoint must be rejected');
    assert.strictEqual(win.__agBridgeCore.baseOrigin(), '', 'baseOrigin must remain empty when only invalid query params given');
  }

  // 2. endpoints.js: accept valid numeric port and loopback http/https endpoints (127.0.0.1, localhost, [::1])
  {
    const { win } = runBridgeCore({
      search: '?port=45158&endpoints=core=https://127.0.0.1:45157,local=http://localhost:8080,v6=https://[::1]:45159',
    });
    assert.strictEqual(win.__AG_ENDPOINTS__.enginePort, '45158');
    assert.strictEqual(win.__AG_ENDPOINTS__.core_http, 'http://127.0.0.1:45158');
    assert.strictEqual(win.__AG_ENDPOINTS__.core, 'https://127.0.0.1:45157');
    assert.strictEqual(win.__AG_ENDPOINTS__.local, 'http://localhost:8080');
    assert.strictEqual(win.__AG_ENDPOINTS__.v6, 'https://[::1]:45159');
    assert.strictEqual(win.__agBridgeCore.baseOrigin(), 'https://127.0.0.1:45157');
    assert.strictEqual(win.__agBridgeCore.setEndpoint('core', 'https://evil.com'), null, 'setEndpoint must reject non-loopback');
    assert.strictEqual(win.__agBridgeCore.setEndpoint('__proto__', 'https://127.0.0.1:45157'), null, 'setEndpoint must reject __proto__');
    assert.strictEqual(win.__agBridgeCore.setEndpoint('constructor', 'https://127.0.0.1:45157'), null, 'setEndpoint must reject constructor');
    assert.strictEqual(win.__agBridgeCore.setEndpoint('prototype', 'https://127.0.0.1:45157'), null, 'setEndpoint must reject prototype');
  }

  // 3. csrf.js: strip ?csrf_token= via history.replaceState and encodeURIComponent cookie values
  {
    const { win, locationObj, cookies, replacedUrls } = runBridgeCore({
      search: '?csrf_token=tok%3Bbad%3D1&port=45158',
      hash: '#chat',
    });
    assert.strictEqual(replacedUrls.length, 1, 'history.replaceState must be called to strip csrf_token');
    assert.ok(!locationObj.search.includes('csrf_token'), 'csrf_token must be stripped from location.search');
    assert.strictEqual(locationObj.search, '?port=45158', 'other query params must be preserved');
    assert.strictEqual(locationObj.hash, '#chat', 'URL hash must be preserved');
    assert.strictEqual(win.__APP_CONFIG__.csrfToken, 'tok;bad=1');
    assert.ok(cookies.some((c) => c.startsWith('csrfToken=tok%3Bbad%3D1;')), 'csrfToken cookie must be URI-encoded');
    assert.ok(cookies.some((c) => c.startsWith('csrf_token=tok%3Bbad%3D1;')), 'csrf_token cookie must be URI-encoded');
    assert.ok(cookies.every((c) => !c.includes('=tok;bad=1')), 'raw unencoded semicolon must never appear in cookie value');
  }

  // 4. fetch-rewrite.js: preserve Request AbortSignal, never retry aborts, scope retries to startup connection errors
  {
    let calls = [];
    const { win } = runBridgeCore({
      injectedEndpoints: { core: 'https://127.0.0.1:45157' },
      injectedCsrf: 'csrf-ok',
      fetchImpl: async (u, opts) => {
        calls.push({ u, opts });
        if (calls.length <= 2) {
          throw new TypeError('Failed to fetch');
        }
        return { ok: true, status: 200 };
      },
    });

    // 4a. Startup transient connection failure retries until core responds
    const reqController = new AbortController();
    const fakeReq = {
      url: 'file://exa.language_server_pb.languageserverservice/Boot',
      method: 'POST',
      headers: new Headers({ 'content-type': 'application/json' }),
      signal: reqController.signal,
      clone() { return { arrayBuffer: async () => new Uint8Array([1, 2]).buffer }; },
    };
    const bootResp = await win.fetch(fakeReq);
    assert.strictEqual(bootResp.ok, true);
    assert.strictEqual(calls.length, 3, 'startup transient errors should retry until core responds');
    assert.strictEqual(calls[0].opts.signal, reqController.signal, 'Request.signal must be preserved');

    // 4b. After core has responded once (normal operation), network errors must NOT retry 30x
    let normalCalls = 0;
    const { win: winNormal } = runBridgeCore({
      injectedEndpoints: { core: 'https://127.0.0.1:45157' },
      injectedCsrf: 'csrf-ok',
      fetchImpl: async () => {
        normalCalls++;
        if (normalCalls === 1) return { ok: true, status: 200 };
        throw new TypeError('Failed to fetch');
      },
    });
    await winNormal.fetch('file://exa.language_server_pb.languageserverservice/Init');
    await assert.rejects(
      () => winNormal.fetch('file://exa.language_server_pb.languageserverservice/Rpc'),
      /Failed to fetch/
    );
    assert.strictEqual(normalCalls, 2, 'normal operation failed RPC must not retry after core has already responded');

    // 4c. Aborted requests NEVER retry even during startup
    let abortCalls = 0;
    const { win: winAbort } = runBridgeCore({
      injectedEndpoints: { core: 'https://127.0.0.1:45157' },
      injectedCsrf: 'csrf-ok',
      fetchImpl: async (_u, opts) => {
        abortCalls++;
        const err = new Error('The operation was aborted');
        err.name = 'AbortError';
        if (opts && opts.signal && opts.signal.aborted) throw err;
        throw err;
      },
    });
    const abortedCtrl = new AbortController();
    abortedCtrl.abort();
    const abortedReq = {
      url: 'file://exa.language_server_pb.languageserverservice/CancelMe',
      method: 'POST',
      headers: new Headers(),
      signal: abortedCtrl.signal,
      clone() { return { arrayBuffer: async () => new ArrayBuffer(0) }; },
    };
    await assert.rejects(() => winAbort.fetch(abortedReq), (e) => e && e.name === 'AbortError');
    assert.strictEqual(abortCalls, 1, 'aborted Request must never retry');

    // 4d. Non-transient error during startup NEVER retries
    let nonTransientCalls = 0;
    const { win: winErr } = runBridgeCore({
      injectedEndpoints: { core: 'https://127.0.0.1:45157' },
      injectedCsrf: 'csrf-ok',
      fetchImpl: async () => {
        nonTransientCalls++;
        throw new Error('Malformed payload');
      },
    });
    await assert.rejects(
      () => winErr.fetch('file://exa.language_server_pb.languageserverservice/Bad'),
      /Malformed payload/
    );
    assert.strictEqual(nonTransientCalls, 1, 'non-transient error must not retry');
  }

  // 5. remote_desktop transport.js & parseRemoteQrPayload (#25, #37)
  {
    function runRemote({ wsUrl, origin = 'http://127.0.0.1:45162' }) {
      const openedSockets = [];
      const postedMessages = [];
      const listeners = [];
      function MockWebSocket(url) {
        this.url = url;
        this.readyState = 1;
        this.send = () => {};
        openedSockets.push(this);
      }
      MockWebSocket.OPEN = 1;
      MockWebSocket.CONNECTING = 0;
      const win = {
        __APP_CONFIG__: { isRemoteControl: true },
        __AG_REMOTE_TARGET__: { wsUrl, uuid: '12345678-abcd-ef01' },
        location: { origin },
        addEventListener: (t, fn) => { listeners.push({ t, fn }); },
        removeEventListener: () => {},
        postMessage: (msg, targetOrigin, transfer) => {
          postedMessages.push({ msg, targetOrigin, transfer });
        },
        MessageChannel: function () {
          this.port1 = {};
          this.port2 = { _port: 2 };
        },
        WebSocket: MockWebSocket,
      };
      const doc = {
        readyState: 'loading',
        documentElement: {},
        body: {},
        addEventListener: () => {},
        querySelector: () => null,
        querySelectorAll: () => [],
      };
      const ctx = {
        window: win,
        document: doc,
        MessageChannel: win.MessageChannel,
        WebSocket: MockWebSocket,
        MutationObserver: function () { this.observe = () => {}; this.disconnect = () => {}; },
        URL,
        Uint8Array,
        Promise,
        btoa: (s) => Buffer.from(s, 'binary').toString('base64'),
        atob: (s) => Buffer.from(s, 'base64').toString('binary'),
        setTimeout: () => 1,
        clearTimeout: () => {},
        console: { log: () => {}, warn: () => {}, error: () => {} },
      };
      vm.createContext(ctx);
      vm.runInContext(remoteDesktopCode, ctx);
      return { win, openedSockets, postedMessages };
    }

    // 5a. Reject non-loopback wsUrl
    const badWs = runRemote({ wsUrl: 'wss://evil.example/ws' });
    assert.strictEqual(badWs.openedSockets.length, 0, 'non-loopback wsUrl must not open WebSocket');
    assert.strictEqual(badWs.win.__AG_REMOTE_TRANSPORT_INSTALLED__, undefined);

    // 5b. Accept loopback wsUrl and postMessage with explicit origin (never '*')
    const goodWs = runRemote({ wsUrl: 'ws://127.0.0.1:45162/ws', origin: 'http://127.0.0.1:45162' });
    assert.strictEqual(goodWs.openedSockets.length, 1);
    assert.strictEqual(goodWs.openedSockets[0].url, 'ws://127.0.0.1:45162/ws');
    goodWs.win.addEventListener('message', function INITIAL_CONFIG_listener() {});
    await Promise.resolve();
    assert.strictEqual(goodWs.postedMessages.length, 1);
    assert.strictEqual(goodWs.postedMessages[0].targetOrigin, 'http://127.0.0.1:45162');

    // 5c. Opaque origin ('null') uses '/' fallback instead of '*' or 'null'
    const opaqueWs = runRemote({ wsUrl: 'wss://[::1]:45162/ws', origin: 'null' });
    assert.strictEqual(opaqueWs.openedSockets.length, 1);
    opaqueWs.win.addEventListener('message', function INITIAL_CONFIG_listener() {});
    await Promise.resolve();
    assert.strictEqual(opaqueWs.postedMessages.length, 1);
    assert.strictEqual(opaqueWs.postedMessages[0].targetOrigin, '/');

    // 5d. parseRemoteQrPayload validation
    const parseQr = goodWs.win.__agRemoteDesktop.parseQrPayload;
    assert.strictEqual(typeof parseQr, 'function');
    assert.strictEqual(parseQr('12345678-abcd-ef01').instanceId, '12345678-abcd-ef01');
    assert.strictEqual(parseQr('https://antigravity.google/remote/r/12345678-abcd-ef01').instanceId, '12345678-abcd-ef01');
    assert.strictEqual(
      parseQr('antigravity://?url=' + encodeURIComponent('https://antigravity.google/remote/r/12345678-abcd-ef01')).instanceId,
      '12345678-abcd-ef01'
    );
    assert.strictEqual(parseQr('http://antigravity.google/remote/r/12345678-abcd-ef01'), null, 'non-HTTPS QR URL must be rejected');
    assert.strictEqual(parseQr('javascript:alert(1)'), null, 'javascript: QR payload must be rejected');
    assert.strictEqual(parseQr('https://antigravity.google/remote/../r/12345678-abcd-ef01'), null, '.. traversal must be rejected');
    assert.strictEqual(parseQr('https://antigravity.google/r/..%2Fetc%2Fpasswd'), null, 'encoded .. traversal must be rejected');
    assert.strictEqual(parseQr('https://antigravity.google/r/12345678\r\nEvil:1'), null, 'control chars must be rejected');
    assert.strictEqual(parseQr('https://bad_host/r/12345678-abcd-ef01'), null, 'invalid host must be rejected');
    assert.strictEqual(parseQr('https://user:pass@antigravity.google/r/12345678-abcd-ef01'), null, 'embedded credentials must be rejected');
    assert.strictEqual(parseQr('antigravity://?url=http://evil.com/r/12345678-abcd-ef01'), null, 'unwrapped http URL must be rejected');
  }

  // 6. catalogue/modal.js URL validation (#37)
  {
    const win = {
      __APP_CONFIG__: {},
      __AG_NATIVE_BRIDGE_TOKEN__: 'tok-cat',
      addEventListener: () => {},
      removeEventListener: () => {},
    };
    const doc = {
      readyState: 'loading',
      addEventListener: () => {},
      querySelector: () => null,
      querySelectorAll: () => [],
    };
    const ctx = {
      window: win,
      document: doc,
      URL,
      setTimeout: () => 1,
      clearTimeout: () => {},
      MutationObserver: function () { this.observe = () => {}; this.disconnect = () => {}; },
      console: { log: () => {}, warn: () => {}, error: () => {} },
    };
    vm.createContext(ctx);
    vm.runInContext(catalogueCode, ctx);
    const validate = win.__agCatalogue.validateRepoUrl;
    assert.strictEqual(typeof validate, 'function');
    assert.strictEqual(validate('https://github.com/obra/superpowers.git', '').ok, true);
    assert.strictEqual(validate('https://github.com/pbakaus/impeccable.git', '.gemini/skills/impeccable').ok, true);
    assert.strictEqual(validate('https://github.com/owner/repo/archive/HEAD.zip', '').ok, true);
    assert.strictEqual(validate('http://github.com/obra/superpowers.git', '').ok, false, 'non-HTTPS must be rejected');
    assert.strictEqual(validate('file:///etc/passwd', '').ok, false, 'file:// must be rejected');
    assert.strictEqual(validate('javascript:alert(1)', '').ok, false, 'javascript: must be rejected');
    assert.strictEqual(validate('https://github.com/owner/../evil', '').ok, false, '.. traversal in URL must be rejected');
    assert.strictEqual(validate('https://github.com/owner/..', '').ok, false, '.. package name must be rejected');
    assert.strictEqual(validate('https://github.com/owner/repo', '../../etc/passwd').ok, false, '.. in subPath must be rejected');
    assert.strictEqual(validate('https://github.com/owner/repo\nfoo', '').ok, false, 'control chars must be rejected');
    assert.strictEqual(validate('https://127.0.0.1/repo.zip', '').ok, false, 'loopback IP host must be rejected');
    assert.strictEqual(validate('https://localhost/repo.zip', '').ok, false, 'localhost host must be rejected');
    assert.strictEqual(validate('https://user:pass@github.com/owner/repo', '').ok, false, 'credentials in URL must be rejected');
  }

  // 7. theme_sync/notify.js & web_optimizations/taps.js bridge token arguments (#32-Web)
  {
    const visualCalls = [];
    const setThemeCalls = [];
    function runThemeSync(androidObj, hostTheme) {
      const doc = {
        readyState: 'complete',
        documentElement: {
          classList: { contains: () => false, toggle: () => {} },
          style: {},
        },
        body: { classList: { contains: () => false } },
      };
      const win = {
        document: doc,
        __AG_NATIVE_BRIDGE_TOKEN__: 'tok-theme-123',
        __AG_HOST_THEME__: hostTheme,
        Android: androidObj,
        addEventListener: () => {},
      };
      const ctx = { window: win, document: doc, console: { log: () => {}, warn: () => {} } };
      vm.createContext(ctx);
      vm.runInContext(themeSyncCode, ctx);
    }
    runThemeSync({
      getTheme: () => 'dark',
      getSystemTheme: () => 'dark',
      onVisualThemeChanged: (tok, theme) => visualCalls.push([tok, theme]),
    }, 'dark');
    assert.deepStrictEqual(visualCalls, [['tok-theme-123', 'dark']], 'onVisualThemeChanged must pass bridge token first');

    runThemeSync({
      getTheme: () => 'light',
      getSystemTheme: () => 'light',
      setTheme: (tok, theme) => setThemeCalls.push([tok, theme]),
    }, 'light');
    assert.deepStrictEqual(setThemeCalls, [['tok-theme-123', 'light']], 'setTheme fallback must pass bridge token first');

    // web_optimizations/taps.js performHapticFeedback token check
    const hapticCalls = [];
    const docListeners = {};
    const doc = {
      head: { appendChild: () => {} },
      documentElement: { appendChild: () => {}, style: {}, setAttribute: () => {}, getAttribute: () => null },
      createElement: () => ({ setAttribute: () => {}, textContent: '' }),
      querySelector: () => null,
      addEventListener: (ev, fn) => { docListeners[ev] = fn; },
    };
    const win = {
      document: doc,
      __AG_NATIVE_BRIDGE_TOKEN__: 'tok-haptic-456',
      Android: {
        isDesktopMode: () => false,
        performHapticFeedback: (tok, type) => hapticCalls.push([tok, type]),
      },
      addEventListener: () => {},
    };
    const ctx = { window: win, document: doc, Date, console: { log: () => {}, warn: () => {} } };
    vm.createContext(ctx);
    vm.runInContext(webOptCode, ctx);
    assert.strictEqual(typeof docListeners.pointerdown, 'function');
    const fakeBtn = {
      disabled: false,
      getAttribute: () => null,
      closest: () => fakeBtn,
    };
    docListeners.pointerdown({ target: fakeBtn });
    assert.deepStrictEqual(hapticCalls, [['tok-haptic-456', 'tap']], 'performHapticFeedback must pass bridge token first');
  }
})().catch((err) => {
  console.error(err);
  process.exit(1);
});
EOF

    bash "$TMP/web/tests/test_plugin_layout.sh" "$TMP/web"
    bash "$TMP/web/tests/test_media_zoom.sh" "$TMP/web"
    bash "$TMP/web/tests/test_dom_observer_perf.sh" "$TMP/web"
    bash "$TMP/web/tests/test_touch_model_menu.sh" "$TMP/web"
    bash "$TMP/web/tests/test_terminal_mobile.sh" "$TMP/web"

    node - \
        "$TMP/web/generated/boot/theme-bootstrap.js" \
        "$TMP/web/generated/patches/ai_models_menu.js" \
        "$TMP/web/generated/patches/catalogue.js" \
        "$TMP/web/generated/patches/remote_desktop.js" \
        "$TMP/web/generated/patches/google_accounts.js" \
        "$TMP/web/generated/patches/theme_sync.js" \
        "$TMP/web/generated/patches/startup_ready.js" <<'EOF'
const fs = require('fs');
const vm = require('vm');
const assert = require('assert');

const themeBootCode = fs.readFileSync(process.argv[2], 'utf8');
const aiModelsCode = fs.readFileSync(process.argv[3], 'utf8');
const catalogueCode = fs.readFileSync(process.argv[4], 'utf8');
const remoteDesktopCode = fs.readFileSync(process.argv[5], 'utf8');
const googleAccountsCode = fs.readFileSync(process.argv[6], 'utf8');
const themeSyncCode = fs.readFileSync(process.argv[7], 'utf8');
const startupReadyCode = fs.readFileSync(process.argv[8], 'utf8');

function createFakeClock(startMs = 10000) {
  let now = startMs;
  let nextId = 1;
  const timers = new Map();
  class FakeDate extends Date {
    constructor(...args) {
      if (args.length === 0) super(now);
      else super(...args);
    }
    static now() { return now; }
  }
  function fakeSetTimeout(fn, delay) {
    const id = nextId++;
    timers.set(id, { id, fn, delay: Number(delay) || 0, due: now + (Number(delay) || 0) });
    return id;
  }
  function fakeClearTimeout(id) {
    timers.delete(id);
  }
  function advance(ms) {
    const target = now + ms;
    while (true) {
      let earliest = null;
      for (const t of timers.values()) {
        if (t.due <= target && (!earliest || t.due < earliest.due || (t.due === earliest.due && t.id < earliest.id))) {
          earliest = t;
        }
      }
      if (!earliest) break;
      timers.delete(earliest.id);
      now = earliest.due;
      earliest.fn();
    }
    now = target;
  }
  return {
    get now() { return now; },
    set now(v) { now = v; },
    timers,
    Date: FakeDate,
    setTimeout: fakeSetTimeout,
    clearTimeout: fakeClearTimeout,
    advance,
  };
}

// 8. theme-bootstrap.js: matchMedia('(prefers-color-scheme: light)') vs dark initial values & live switch events (#39)
{
  let sysTheme = 'light';
  let syncCalls = 0;
  const doc = {
    documentElement: {
      style: {},
      classList: { remove: () => {}, add: () => {} },
    },
  };
  const win = {
    Android: { getSystemTheme: () => sysTheme },
    location: { search: '' },
    __agThemeSync: { sync: () => { syncCalls++; } },
  };
  const ctx = { window: win, document: doc, URLSearchParams, console };
  vm.createContext(ctx);
  vm.runInContext(themeBootCode, ctx);

  const darkMql = win.matchMedia('(prefers-color-scheme: dark)');
  const lightMql = win.matchMedia('(prefers-color-scheme: light)');
  assert.strictEqual(darkMql.matches, false, 'initial dark matches must be false in light OS theme');
  assert.strictEqual(lightMql.matches, true, 'initial light matches must be true in light OS theme');

  const darkEvents = [];
  const lightEvents = [];
  const lightOnchange = [];
  const sharedEvents = [];
  const sharedCb = function (ev) { sharedEvents.push({ matches: ev.matches, media: ev.media, selfMedia: this.media }); };

  darkMql.addEventListener('change', (ev) => darkEvents.push(ev));
  lightMql.addEventListener('change', (ev) => lightEvents.push(ev));
  darkMql.addEventListener('change', sharedCb);
  lightMql.addEventListener('change', sharedCb);
  lightMql.onchange = (ev) => lightOnchange.push(ev);

  // Switch OS to dark
  sysTheme = 'dark';
  win.__agOnSystemThemeChanged();
  assert.strictEqual(darkMql.matches, true, 'dark MQL matches must update to true');
  assert.strictEqual(lightMql.matches, false, 'light MQL matches must update to false');
  assert.strictEqual(darkEvents.length, 1);
  assert.strictEqual(darkEvents[0].matches, true, 'dark change event must report matches=true');
  assert.strictEqual(darkEvents[0].media, '(prefers-color-scheme: dark)');
  assert.strictEqual(lightEvents.length, 1);
  assert.strictEqual(lightEvents[0].matches, false, 'light change event must report matches=false (not inverted dark)');
  assert.strictEqual(lightEvents[0].media, '(prefers-color-scheme: light)');
  assert.strictEqual(lightOnchange.length, 1);
  assert.strictEqual(lightOnchange[0].matches, false, 'light onchange must report matches=false');
  assert.strictEqual(sharedEvents.length, 2, 'same callback on dark & light MQL must fire for both');
  assert.strictEqual(sharedEvents[0].matches, true);
  assert.strictEqual(sharedEvents[1].matches, false);
  assert.strictEqual(syncCalls, 1);

  // Switch OS back to light
  sysTheme = 'light';
  win.__agOnSystemThemeChanged();
  assert.strictEqual(darkMql.matches, false);
  assert.strictEqual(lightMql.matches, true);
  assert.strictEqual(darkEvents.length, 2);
  assert.strictEqual(darkEvents[1].matches, false);
  assert.strictEqual(lightEvents.length, 2);
  assert.strictEqual(lightEvents[1].matches, true);
  assert.strictEqual(lightOnchange.length, 2);
  assert.strictEqual(lightOnchange[1].matches, true);

  // Removing sharedCb from darkMql must not detach it from lightMql
  darkMql.removeEventListener('change', sharedCb);
  sharedEvents.length = 0;
  sysTheme = 'dark';
  win.__agOnSystemThemeChanged();
  assert.strictEqual(sharedEvents.length, 1, 'only lightMql sharedCb should remain');
  assert.strictEqual(sharedEvents[0].media, '(prefers-color-scheme: light)');
  assert.strictEqual(sharedEvents[0].matches, false);
}

// 9. MutationObserver debouncing across DOM-injection patches & theme_sync/startup_ready (#39)
{
  function testInjectorDebounce(name, code, extraWin = {}) {
    const clock = createFakeClock();
    const observerCbs = [];
    let qsaCount = 0;
    const doc = {
      readyState: 'complete',
      body: { appendChild: () => {}, removeChild: () => {} },
      head: { appendChild: () => {} },
      documentElement: {},
      addEventListener: () => {},
      getElementById: () => null,
      querySelector: () => null,
      querySelectorAll: () => { qsaCount++; return []; },
      createElement: () => ({ style: {}, setAttribute: () => {}, appendChild: () => {}, addEventListener: () => {} }),
    };
    const win = {
      __APP_CONFIG__: {},
      __AG_NATIVE_BRIDGE_TOKEN__: 'tok-deb',
      document: doc,
      addEventListener: () => {},
      removeEventListener: () => {},
      localStorage: { getItem: () => null, setItem: () => {}, removeItem: () => {} },
      ...extraWin,
    };
    const ctx = {
      window: win,
      document: doc,
      localStorage: win.localStorage,
      URL,
      Date: clock.Date,
      setTimeout: clock.setTimeout,
      clearTimeout: clock.clearTimeout,
      requestAnimationFrame: () => { throw new Error(`${name} should debounce with timer instead of per-frame rAF`); },
      MutationObserver: function (cb) {
        observerCbs.push(cb);
        this.observe = () => {};
        this.disconnect = () => {};
      },
      console: { log: () => {}, warn: () => {}, error: () => {} },
    };
    vm.createContext(ctx);
    vm.runInContext(code, ctx);
    assert.strictEqual(observerCbs.length, 1, `${name}: expected 1 MutationObserver`);
    assert.ok(qsaCount > 0, `${name}: initial scan should run on boot`);

    // Measure 1 single debounced scan pass
    qsaCount = 0;
    observerCbs[0]([]);
    clock.advance(110);
    const singlePassCalls = qsaCount;
    assert.ok(singlePassCalls > 0, `${name}: single mutation should trigger 1 scan pass`);

    // Rapid synchronous burst (50 mutations) + staggered burst within debounce window
    qsaCount = 0;
    for (let i = 0; i < 50; i++) observerCbs[0]([]);
    clock.advance(40);
    observerCbs[0]([]);
    clock.advance(40);
    observerCbs[0]([]);
    assert.strictEqual(qsaCount, 0, `${name}: rapid burst must not scan before trailing debounce settles`);
    assert.strictEqual(clock.timers.size, 1, `${name}: rapid burst must coalesce into a single pending timer`);

    clock.advance(110);
    assert.strictEqual(qsaCount, singlePassCalls, `${name}: coalesced burst must trigger exactly 1 scan pass`);
  }

  testInjectorDebounce('ai_models_menu', aiModelsCode);
  testInjectorDebounce('catalogue', catalogueCode);
  testInjectorDebounce('remote_desktop', remoteDesktopCode);
  testInjectorDebounce('google_accounts', googleAccountsCode, {
    Android: { getGoogleAccounts: () => JSON.stringify({ ok: true, accounts: [] }) },
  });

  // theme_sync MutationObserver debounce
  {
    const clock = createFakeClock();
    const observerCbs = [];
    const visualCalls = [];
    let bodyTheme = 'theme-dark';
    const doc = {
      readyState: 'complete',
      documentElement: { classList: { contains: () => false, toggle: () => {} }, style: {} },
      body: { classList: { contains: (c) => c === bodyTheme } },
    };
    const win = {
      document: doc,
      __AG_NATIVE_BRIDGE_TOKEN__: 'tok-ts',
      __AG_HOST_THEME__: 'system',
      Android: {
        getSystemTheme: () => 'dark',
        onVisualThemeChanged: (tok, t) => visualCalls.push([tok, t]),
      },
      MutationObserver: function (cb) {
        observerCbs.push(cb);
        this.observe = () => {};
        this.disconnect = () => {};
      },
      addEventListener: () => {},
    };
    const ctx = {
      window: win,
      document: doc,
      MutationObserver: win.MutationObserver,
      setTimeout: clock.setTimeout,
      clearTimeout: clock.clearTimeout,
      console: { log: () => {}, warn: () => {} },
    };
    vm.createContext(ctx);
    vm.runInContext(themeSyncCode, ctx);
    assert.strictEqual(visualCalls.length, 1, 'theme_sync initial notify runs synchronously');
    bodyTheme = 'theme-light';
    for (let i = 0; i < 20; i++) observerCbs[0]([]);
    assert.strictEqual(visualCalls.length, 1, 'theme_sync observer burst must be debounced');
    clock.advance(90);
    assert.strictEqual(visualCalls.length, 2, 'theme_sync debounced burst triggers 1 notify');
    assert.deepStrictEqual(visualCalls[1], ['tok-ts', 'light']);
  }

  // startup_ready remains fast (1 rAF coalesce) and disconnects observer cleanly once rendered
  {
    let readyCount = 0;
    let disconnected = false;
    let hasContent = false;
    let rafQueue = [];
    const observerCbs = [];
    const rootEl = {
      get firstElementChild() { return hasContent ? {} : null; },
      querySelector: () => null,
    };
    const doc = {
      readyState: 'complete',
      getElementById: (id) => (id === 'root' ? rootEl : null),
      body: rootEl,
      documentElement: rootEl,
      addEventListener: () => {},
    };
    const win = {
      document: doc,
      __AG_NATIVE_BRIDGE_TOKEN__: 'tok-sr',
      Android: { onUiReady: (tok) => { assert.strictEqual(tok, 'tok-sr'); readyCount++; } },
      MutationObserver: function (cb) {
        observerCbs.push(cb);
        this.observe = () => {};
        this.disconnect = () => { disconnected = true; };
      },
      requestAnimationFrame: (fn) => { rafQueue.push(fn); return rafQueue.length; },
      setInterval: () => 1,
      clearInterval: () => {},
      setTimeout: () => 2,
      clearTimeout: () => {},
      addEventListener: () => {},
    };
    const ctx = { window: win, document: doc, console: { log: () => {}, warn: () => {}, error: () => {} } };
    vm.createContext(ctx);
    vm.runInContext(startupReadyCode, ctx);
    assert.strictEqual(observerCbs.length, 1);
    for (let i = 0; i < 15; i++) observerCbs[0]([]);
    assert.strictEqual(rafQueue.length, 1, 'startup_ready must coalesce rapid mutations to 1 rAF check');
    hasContent = true;
    rafQueue.shift()();
    assert.strictEqual(readyCount, 1, 'startup_ready signals onUiReady on first paint');
    assert.strictEqual(disconnected, true, 'startup_ready disconnects observer after signalling');
  }
}

// 10. google_accounts: JNI getGoogleAccounts() short-TTL caching & invalidation on mutations (#39)
{
  const clock = createFakeClock(20000);
  let bridgeGetCalls = 0;
  let activeEmail = 'alpha@example.com';
  let accountsList = [
    { id: 'acc-1', email: 'alpha@example.com', active: true, quotaModels: [] },
    { id: 'acc-2', email: 'beta@example.com', active: false, quotaModels: [] },
  ];
  const winListeners = {};
  const docListeners = {};
  const removedIds = [];
  const docElements = [];
  let customGetResponse = undefined;
  function makeMockEl(tag) {
    const el = {
      nodeType: 1,
      tagName: String(tag || 'div').toUpperCase(),
      id: '',
      className: '',
      style: {},
      children: [],
      listeners: {},
      parentNode: null,
      textContent: '',
      set innerHTML(_v) { this.children = []; },
      setAttribute(k, v) { this[k] = v; },
      getAttribute(k) { return this[k] || null; },
      appendChild(c) { c.parentNode = this; this.children.push(c); return c; },
      removeChild(c) {
        const i = this.children.indexOf(c);
        if (i !== -1) this.children.splice(i, 1);
        c.parentNode = null;
      },
      addEventListener(t, fn) { this.listeners[t] = fn; },
      querySelector(sel) {
        const cls = sel.startsWith('.') ? sel.slice(1) : null;
        for (const c of this.children) {
          if (cls && String(c.className || '').split(/\s+/).includes(cls)) return c;
          const nested = c.querySelector(sel);
          if (nested) return nested;
        }
        return null;
      },
    };
    docElements.push(el);
    return el;
  }
  const bodyEl = makeMockEl('body');
  const headEl = makeMockEl('head');
  const doc = {
    readyState: 'complete',
    body: bodyEl,
    head: headEl,
    visibilityState: 'visible',
    addEventListener: (t, fn) => {
      if (!docListeners[t]) docListeners[t] = [];
      docListeners[t].push(fn);
    },
    getElementById: (id) => docElements.find((e) => e.id === id && e.parentNode) || null,
    querySelector: () => null,
    querySelectorAll: () => [],
    createElement: makeMockEl,
  };
  const win = {
    __APP_CONFIG__: {},
    __AG_NATIVE_BRIDGE_TOKEN__: 'tok-ga',
    document: doc,
    Android: {
      getGoogleAccounts: (tok) => {
        assert.strictEqual(tok, 'tok-ga');
        bridgeGetCalls++;
        if (customGetResponse !== undefined) return customGetResponse;
        return JSON.stringify({
          ok: true,
          hasDiskToken: true,
          activeAccountId: accountsList.find((a) => a.active)?.id || '',
          pendingAddAccount: false,
          accounts: accountsList,
        });
      },
      removeGoogleAccount: (tok, id) => {
        assert.strictEqual(tok, 'tok-ga');
        removedIds.push(id);
        accountsList = accountsList.filter((a) => a.id !== id);
        return '{"ok":true}';
      },
      syncGoogleAccountQuotaDetails: () => '{"ok":true}',
    },
    addEventListener: (t, fn) => {
      if (!winListeners[t]) winListeners[t] = [];
      winListeners[t].push(fn);
    },
    removeEventListener: () => {},
  };
  const ctx = {
    window: win,
    document: doc,
    Date: clock.Date,
    setTimeout: clock.setTimeout,
    clearTimeout: clock.clearTimeout,
    setInterval: () => 1,
    MutationObserver: function () { this.observe = () => {}; this.disconnect = () => {}; },
    console: { log: () => {}, warn: () => {}, error: () => {} },
  };
  vm.createContext(ctx);
  vm.runInContext(googleAccountsCode, ctx);

  // Boot scan populates cache once AND boot installs visibilitychange & agy:host-resume listeners before onUserStatus
  assert.strictEqual(bridgeGetCalls, 1, 'boot scan must call getGoogleAccounts once');
  assert.ok((docListeners.visibilitychange || []).length >= 1, 'visibilitychange listener must be registered on boot before onUserStatus');
  assert.ok((winListeners['agy:host-resume'] || []).length >= 1, 'agy:host-resume listener must be registered on boot before onUserStatus');

  // Repeated streaming reads within 2.5s TTL must hit cache without calling JNI
  for (let i = 0; i < 10; i++) {
    const us = { email: 'stale@example.com' };
    win.__agGoogleAccounts.patchUserStatus(us);
    assert.strictEqual(us.email, activeEmail);
    clock.now += 150;
  }
  win.__agGoogleAccounts.refresh(false);
  assert.strictEqual(bridgeGetCalls, 1, 'reads within TTL must hit cache');

  // visibilitychange while hidden must NOT invalidate; visibilitychange when visible MUST invalidate on login screen
  doc.visibilityState = 'hidden';
  docListeners.visibilitychange.forEach((fn) => fn());
  win.__agGoogleAccounts.patchUserStatus({ email: 'stale@example.com' });
  assert.strictEqual(bridgeGetCalls, 1, 'visibilitychange(hidden) must keep cache warm');

  doc.visibilityState = 'visible';
  docListeners.visibilitychange.forEach((fn) => fn());
  win.__agGoogleAccounts.patchUserStatus({ email: 'stale@example.com' });
  assert.strictEqual(bridgeGetCalls, 2, 'visibilitychange(visible) must invalidate cache before onUserStatus');

  // agy:host-resume MUST invalidate cache on boot/login screen before onUserStatus
  winListeners['agy:host-resume'].forEach((fn) => fn());
  win.__agGoogleAccounts.patchUserStatus({ email: 'stale@example.com' });
  assert.strictEqual(bridgeGetCalls, 3, 'agy:host-resume must invalidate cache before onUserStatus');

  // Backward clock skew must bypass stale cache
  clock.now -= 5000;
  win.__agGoogleAccounts.patchUserStatus({ email: 'stale@example.com' });
  assert.strictEqual(bridgeGetCalls, 4, 'backward clock skew must refresh from JNI');

  // After TTL (>2500ms), cache expires and refreshes from JNI
  clock.now += 3000;
  activeEmail = 'beta@example.com';
  accountsList[0].active = false;
  accountsList[1].active = true;
  const us2 = { email: 'stale@example.com' };
  win.__agGoogleAccounts.patchUserStatus(us2);
  assert.strictEqual(bridgeGetCalls, 5, 'expired TTL must trigger fresh JNI call');
  assert.strictEqual(us2.email, 'beta@example.com');

  // Error response ({ok:false}) must NOT be cached
  customGetResponse = JSON.stringify({ ok: false, error: 'bridge busy', accounts: [] });
  win.__agGoogleAccounts.refresh();
  assert.strictEqual(bridgeGetCalls, 6, 'refresh() fetches error response');
  customGetResponse = undefined;
  win.__agGoogleAccounts.patchUserStatus({ email: 'stale@example.com' });
  assert.strictEqual(bridgeGetCalls, 7, 'ok:false response must not be cached');

  // Null/bad JSON during forceRefresh must clear previously cached valid state (no stale fallback)
  customGetResponse = null;
  win.__agGoogleAccounts.refresh();
  assert.strictEqual(bridgeGetCalls, 8, 'forceRefresh() calls JNI even when bridge returns null');
  customGetResponse = undefined;
  win.__agGoogleAccounts.patchUserStatus({ email: 'stale@example.com' });
  assert.strictEqual(bridgeGetCalls, 9, 'null response on forceRefresh must clear cache instead of retaining stale entry');

  // Explicit refresh() forces fresh JNI read even inside TTL
  win.__agGoogleAccounts.refresh();
  assert.strictEqual(bridgeGetCalls, 10, 'explicit refresh() must invalidate cache');

  // refreshAfterSwitch() invalidates cache immediately
  win.__agGoogleAccounts.refreshAfterSwitch('beta@example.com', 'Beta');
  assert.strictEqual(bridgeGetCalls, 11, 'refreshAfterSwitch() must invalidate cache');

  // refreshCatalog() invalidates cache so next read hits JNI
  win.__agGoogleAccounts.refreshCatalog();
  win.__agGoogleAccounts.patchUserStatus({ email: 'x@example.com' });
  assert.strictEqual(bridgeGetCalls, 12, 'refreshCatalog() must invalidate cache');

  // v2.39.0 cloudCodeService quota fetcher (setQuotaFetcher) takes boolean forceRefresh
  {
    const quotaFetchArgs = [];
    assert.strictEqual(typeof win.__agGoogleAccounts.setQuotaFetcher, 'function', 'setQuotaFetcher must be exposed');
    win.__agGoogleAccounts.setQuotaFetcher((force) => {
      quotaFetchArgs.push(force);
      return Promise.resolve({ response: { groups: [] } });
    });
    win.__agGoogleAccounts.refreshLiveQuota(true);
    assert.deepStrictEqual(quotaFetchArgs, [true], 'refreshLiveQuota(true) must pass boolean true to cloudCodeService quota fetcher');
  }

  // v2.39.0 setQuotaFetcher installs live quota listeners (visibilitychange, agy:host-resume, 60s interval)
  // and triggers initial refreshLiveQuota(false) even when onUserStatus / legacy agentService is never called
  {
    const qClock = createFakeClock(50000);
    const qDocListeners = {};
    const qWinListeners = {};
    const qIntervals = [];
    const qCalls = [];
    const qBody = makeMockEl('body');
    const qHead = makeMockEl('head');
    const qDoc = {
      readyState: 'complete',
      hidden: false,
      visibilityState: 'visible',
      body: qBody,
      head: qHead,
      addEventListener: (t, fn) => { (qDocListeners[t] = qDocListeners[t] || []).push(fn); },
      getElementById: () => null,
      querySelector: () => null,
      querySelectorAll: () => [],
      createElement: makeMockEl,
    };
    const qWin = {
      __APP_CONFIG__: {},
      __AG_NATIVE_BRIDGE_TOKEN__: 'tok-ga-q',
      document: qDoc,
      Android: {
        getGoogleAccounts: () => JSON.stringify({
          ok: true,
          hasDiskToken: true,
          activeAccountId: 'acc-1',
          accounts: [{ id: 'acc-1', email: 'alpha@example.com', active: true, quotaModels: [] }],
        }),
        syncGoogleAccountQuotaDetails: () => '{"ok":true}',
      },
      addEventListener: (t, fn) => { (qWinListeners[t] = qWinListeners[t] || []).push(fn); },
      removeEventListener: () => {},
    };
    const qCtx = {
      window: qWin,
      document: qDoc,
      Date: qClock.Date,
      setTimeout: qClock.setTimeout,
      clearTimeout: qClock.clearTimeout,
      setInterval: (fn, ms) => { qIntervals.push({ fn, ms }); return qIntervals.length; },
      MutationObserver: function () { this.observe = () => {}; this.disconnect = () => {}; },
      console: { log: () => {}, warn: () => {}, error: () => {} },
    };
    vm.createContext(qCtx);
    vm.runInContext(googleAccountsCode, qCtx);

    const visBefore = (qDocListeners.visibilitychange || []).length;
    const resumeBefore = (qWinListeners['agy:host-resume'] || []).length;
    assert.strictEqual(qIntervals.length, 0, '60s live quota interval must not exist before setQuotaFetcher');

    qWin.__agGoogleAccounts.setQuotaFetcher((force) => {
      qCalls.push(force);
      return Promise.resolve({ response: { groups: [] } });
    });

    assert.strictEqual(qIntervals.length, 1, 'setQuotaFetcher must install 60s live quota interval');
    assert.strictEqual(qIntervals[0].ms, 60000);
    assert.strictEqual((qDocListeners.visibilitychange || []).length, visBefore + 1,
      'setQuotaFetcher must install visibilitychange live quota listener');
    assert.strictEqual((qWinListeners['agy:host-resume'] || []).length, resumeBefore + 1,
      'setQuotaFetcher must install agy:host-resume live quota listener');

    // Initial tick triggers refreshLiveQuota(false) when latestQuotaBuckets.length === 0
    qClock.advance(5);
    assert.deepStrictEqual(qCalls, [false], 'setQuotaFetcher must trigger initial refreshLiveQuota(false) when buckets empty');

    // Wait for Promise microtask to settle liveQuotaInFlight, then verify visibilitychange, agy:host-resume, and 60s interval
    (async () => {
      await new Promise((r) => setImmediate(r));
      qClock.advance(12000);
      qDocListeners.visibilitychange[qDocListeners.visibilitychange.length - 1]();
      assert.strictEqual(qCalls.length, 2, 'visibilitychange(visible) live quota listener must refresh');

      await new Promise((r) => setImmediate(r));
      qClock.advance(12000);
      qWinListeners['agy:host-resume'][qWinListeners['agy:host-resume'].length - 1]();
      assert.strictEqual(qCalls.length, 3, 'agy:host-resume live quota listener must refresh');

      await new Promise((r) => setImmediate(r));
      qClock.advance(60000);
      qIntervals[0].fn();
      assert.strictEqual(qCalls.length, 4, '60s interval live quota listener must refresh');
    })().catch((err) => {
      console.error(err);
      process.exit(1);
    });
  }

  // Account mutation via UI (openModal -> Remove button) invalidates cache automatically
  win.__agGoogleAccounts.openModal();
  assert.strictEqual(bridgeGetCalls, 13, 'openModal() must fetch fresh accounts');
  function findButtonByText(node, txt) {
    if (!node) return null;
    if (node.tagName === 'BUTTON' && node.textContent === txt) return node;
    for (const c of (node.children || [])) {
      const found = findButtonByText(c, txt);
      if (found) return found;
    }
    return null;
  }
  const rmBtn = findButtonByText(bodyEl, 'Remove');
  assert.ok(rmBtn && typeof rmBtn.listeners.click === 'function', 'Remove button should exist in modal');
  rmBtn.listeners.click();
  assert.deepStrictEqual(removedIds, ['acc-1']);
  assert.strictEqual(bridgeGetCalls, 14, 'removeGoogleAccount mutation must invalidate cache and re-read JNI');

  // Cross-patch saveAiConfigToBridge (ai_models_menu.js) must invalidate google_accounts cache
  {
    const aiElements = [];
    function makeAiEl(tag) {
      const el = {
        tagName: String(tag || 'div').toUpperCase(),
        id: '',
        className: '',
        style: {},
        children: [],
        listeners: {},
        parentNode: null,
        textContent: '',
        value: '',
        checked: false,
        disabled: false,
        scrollTop: 0,
        set innerHTML(_v) { this.children = []; },
        setAttribute(k, v) { this[k] = v; },
        getAttribute(k) { return this[k] || null; },
        appendChild(c) { c.parentNode = this; this.children.push(c); return c; },
        removeChild(c) {
          const i = this.children.indexOf(c);
          if (i !== -1) this.children.splice(i, 1);
          c.parentNode = null;
        },
        addEventListener(t, fn) { this.listeners[t] = fn; },
        querySelector(sel) {
          const cls = sel.startsWith('.') ? sel.slice(1) : null;
          for (const c of this.children) {
            if (cls && String(c.className || '').split(/\s+/).includes(cls)) return c;
            const nested = c.querySelector(sel);
            if (nested) return nested;
          }
          return null;
        },
        querySelectorAll: () => [],
      };
      aiElements.push(el);
      return el;
    }
    const aiBody = makeAiEl('body');
    const aiHead = makeAiEl('head');
    const aiDoc = {
      readyState: 'loading',
      body: aiBody,
      head: aiHead,
      addEventListener: () => {},
      getElementById: (id) => aiElements.find((e) => e.id === id && e.parentNode) || null,
      querySelector: () => null,
      querySelectorAll: () => [],
      createElement: makeAiEl,
    };
    let saveAiCalls = 0;
    let lastSavedAiConfig = null;
    let gaInvalidateCalls = 0;
    const aiWin = {
      __APP_CONFIG__: {},
      __AG_NATIVE_BRIDGE_TOKEN__: 'tok-ai-save',
      __agGoogleAccounts: {
        invalidateCache: () => { gaInvalidateCalls++; },
        refreshCatalog: () => {},
      },
      document: aiDoc,
      location: { reload: () => {} },
      localStorage: { getItem: () => null, setItem: () => {}, removeItem: () => {} },
      Android: {
        getAiConfig: () => JSON.stringify({
          enabled: true,
          activeProfileId: 'p1',
          profiles: [{
            id: 'p1',
            name: 'OpenAI #1',
            providerId: 'openai',
            apiKey: 'sk-test-123456',
            baseUrl: 'https://api.openai.com/v1',
            wireProtocol: 'openai',
            enabled: true,
            models: [{
              modelId: 'gpt-4o',
              displayName: 'GPT-4o',
              supportsThinking: false,
              supportsImages: true,
              enabled: true,
              maxTokens: 128000,
              maxOutputTokens: 32768,
            }],
          }],
          providers: {},
        }),
        saveAiConfig: (tok, jsonStr) => {
          assert.strictEqual(tok, 'tok-ai-save');
          saveAiCalls++;
          if (typeof jsonStr === 'string') lastSavedAiConfig = JSON.parse(jsonStr);
          return true;
        },
        getAiProfileHealth: () => '{"ok":true,"profiles":{}}',
        isHybridAiMode: () => false,
        checkEngineReady: () => true,
      },
      addEventListener: () => {},
      removeEventListener: () => {},
    };
    const aiCtx = {
      window: aiWin,
      document: aiDoc,
      localStorage: aiWin.localStorage,
      Date: clock.Date,
      Promise,
      setTimeout: clock.setTimeout,
      clearTimeout: clock.clearTimeout,
      setInterval: () => 1,
      clearInterval: () => {},
      MutationObserver: function () { this.observe = () => {}; this.disconnect = () => {}; },
      console: { log: () => {}, warn: () => {}, error: () => {} },
    };
    vm.createContext(aiCtx);
    vm.runInContext(aiModelsCode, aiCtx);
    aiWin.__agAiModels.openModal();
    const saveBtn = findButtonByText(aiBody, 'Save & Apply');
    assert.ok(saveBtn && typeof saveBtn.listeners.click === 'function', 'Save & Apply button should exist in AI Models modal');
    saveBtn.listeners.click();
    assert.strictEqual(saveAiCalls, 1, 'clicking Save & Apply must call Android.saveAiConfig');
    assert.strictEqual(gaInvalidateCalls, 1, 'saveAiConfigToBridge must invalidate google_accounts cache');

    // Manual per-model Max ctx (maxTokens) input in Edit Profile tab
    function findByClass(node, cls) {
      if (!node) return null;
      if (String(node.className || '').split(/\s+/).includes(cls)) return node;
      for (const c of (node.children || [])) {
        const found = findByClass(c, cls);
        if (found) return found;
      }
      return null;
    }
    aiWin.__agAiModels.openModal(null, 'edit');
    const ctxInput = findByClass(aiBody, 'agy-ai-ctx-input');
    assert.ok(ctxInput, 'Edit Profile must render per-model Max ctx input');
    assert.strictEqual(ctxInput.value, '128000', 'Max ctx input prefilled with model maxTokens');
    const metaEl = findByClass(aiBody, 'agy-ai-model-meta');
    assert.ok(metaEl && metaEl.textContent.indexOf('128K ctx') !== -1, 'model meta shows initial context window');

    // Invalid inputs: mark invalid without mutating model, restore on blur
    ctxInput.value = 'abc';
    ctxInput.listeners.input({ target: ctxInput });
    assert.ok(String(ctxInput.className).split(/\s+/).includes('invalid'), 'non-numeric Max ctx input marked invalid');
    ctxInput.listeners.blur();
    assert.strictEqual(ctxInput.value, '128000', 'blur restores last valid maxTokens');
    assert.strictEqual(ctxInput.className, 'agy-ai-ctx-input', 'blur clears invalid state');
    for (const badVal of ['0', '-5', '12.5']) {
      ctxInput.value = badVal;
      ctxInput.listeners.input({ target: ctxInput });
      assert.ok(String(ctxInput.className).split(/\s+/).includes('invalid'), badVal + ' must be rejected as invalid maxTokens');
    }
    ctxInput.value = '128000';
    ctxInput.listeners.input({ target: ctxInput });
    assert.strictEqual(ctxInput.className, 'agy-ai-ctx-input', 'valid input clears invalid state');

    // Valid manual override updates live meta and persists via Save & Apply
    ctxInput.value = '1,000,000';
    ctxInput.listeners.input({ target: ctxInput });
    assert.strictEqual(ctxInput.className, 'agy-ai-ctx-input', 'comma-formatted positive integer accepted');
    assert.ok(metaEl.textContent.indexOf('1.0M ctx') !== -1, 'meta updates live to manual maxTokens');
    const editSaveBtn = findButtonByText(aiBody, 'Save & Apply');
    assert.ok(editSaveBtn && typeof editSaveBtn.listeners.click === 'function', 'Edit Profile should expose Save & Apply');
    editSaveBtn.listeners.click();
    assert.ok(lastSavedAiConfig, 'Save & Apply should pass JSON config as second bridge argument');
    assert.strictEqual(lastSavedAiConfig.profiles[0].models[0].maxTokens, 1000000,
      'manual Max ctx persists as numeric maxTokens in saveAiConfig payload');
    assert.strictEqual(lastSavedAiConfig.profiles[0].models[0].maxOutputTokens, 32768,
      'maxOutputTokens remains unchanged/capped at 32768');
  }
}

// 11. remote_desktop/transport.js: pendingQueue cap (256) & exponential reconnect backoff with jitter (#39)
{
  const clock = createFakeClock(50000);
  const sockets = [];
  const hostPosted = [];
  let hostPortRef = null;
  let throwOnConnect = false;

  function MockWS(url) {
    if (throwOnConnect) throw new Error('connect boom');
    this.url = url;
    this.readyState = 0; // CONNECTING
    this.sent = [];
    this.send = (data) => { this.sent.push(data); };
    sockets.push(this);
  }
  MockWS.CONNECTING = 0;
  MockWS.OPEN = 1;
  MockWS.CLOSED = 3;

  const win = {
    __APP_CONFIG__: { isRemoteControl: true },
    __AG_REMOTE_TARGET__: { wsUrl: 'ws://127.0.0.1:45162/ws', uuid: '12345678-abcd-ef01', sessionId: 'sess-1' },
    location: { origin: 'http://127.0.0.1:45162' },
    addEventListener: () => {},
    removeEventListener: () => {},
    postMessage: () => {},
    MessageChannel: function () {
      this.port1 = { postMessage: (msg) => hostPosted.push(msg) };
      this.port2 = {};
      hostPortRef = this.port1;
    },
    WebSocket: MockWS,
  };
  const doc = {
    readyState: 'loading',
    documentElement: {},
    body: {},
    addEventListener: () => {},
    querySelector: () => null,
    querySelectorAll: () => [],
  };
  const ctx = {
    window: win,
    document: doc,
    MessageChannel: win.MessageChannel,
    WebSocket: MockWS,
    MutationObserver: function () { this.observe = () => {}; this.disconnect = () => {}; },
    URL,
    Uint8Array,
    Promise,
    Date: clock.Date,
    Math,
    btoa: (s) => Buffer.from(s, 'binary').toString('base64'),
    atob: (s) => Buffer.from(s, 'base64').toString('binary'),
    setTimeout: clock.setTimeout,
    clearTimeout: clock.clearTimeout,
    console: { log: () => {}, warn: () => {}, error: () => {} },
  };
  vm.createContext(ctx);
  vm.runInContext(remoteDesktopCode, ctx);

  assert.strictEqual(sockets.length, 1);
  assert.strictEqual(typeof hostPortRef.onmessage, 'function');
  // Clear the 1500ms INITIAL_CONFIG fallback timer so clock.timers tracks only reconnect timers
  clock.timers.clear();

  // 11a. Queue 300 unary requests while CONNECTING -> cap at 256, oldest 44 errored with 503/14
  for (let id = 1; id <= 300; id++) {
    hostPortRef.onmessage({
      data: { sessionId: 'sess-1', id, kind: 'unary', path: '/rpc', body: new Uint8Array([1]) },
    });
  }
  assert.strictEqual(hostPosted.length, 44, 'overflow above 256 must drop oldest 44 with error callbacks');
  assert.strictEqual(hostPosted[0].id, 1);
  assert.strictEqual(hostPosted[0].kind, 'error');
  assert.strictEqual(hostPosted[0].status, 503);
  assert.strictEqual(hostPosted[0].canonicalCode, 14);
  assert.strictEqual(hostPosted[43].id, 44);

  // Opening socket flushes exactly the 256 retained requests (ids 45..300)
  sockets[0].readyState = MockWS.OPEN;
  sockets[0].onopen();
  assert.strictEqual(sockets[0].sent.length, 256, 'flush must send capped 256 requests');
  assert.strictEqual(JSON.parse(sockets[0].sent[0]).id, 45);
  assert.strictEqual(JSON.parse(sockets[0].sent[255]).id, 300);

  // 11b. Exponential reconnect backoff with jitter (1s -> 2s -> 4s -> 8s -> 16s -> capped 30s)
  const expectedRanges = [
    [800, 1200],
    [1600, 2400],
    [3200, 4800],
    [6400, 9600],
    [12800, 19200],
    [24000, 30000],
    [24000, 30000],
  ];
  for (let i = 0; i < expectedRanges.length; i++) {
    const curSock = sockets[sockets.length - 1];
    curSock.readyState = MockWS.CLOSED;
    curSock.onclose();
    assert.strictEqual(clock.timers.size, 1, `drop ${i}: exactly 1 reconnect timer must be pending`);
    const timer = Array.from(clock.timers.values())[0];
    const [lo, hi] = expectedRanges[i];
    assert.ok(timer.delay >= lo && timer.delay <= hi,
      `drop ${i}: expected backoff delay in [${lo}, ${hi}], got ${timer.delay}`);

    // Sending a request while reconnect timer is pending must NOT bypass backoff
    if (i === 1) {
      const sockCountBefore = sockets.length;
      hostPortRef.onmessage({
        data: { sessionId: 'sess-1', id: 999, kind: 'unary', path: '/rpc', body: new Uint8Array([2]) },
      });
      assert.strictEqual(sockets.length, sockCountBefore, 'sendOverWs must respect active reconnect backoff timer');
    }

    clock.advance(timer.delay + 1);
    assert.strictEqual(sockets.length, i + 2, `drop ${i}: reconnect timer should open next socket`);
  }

  // Successful onopen resets backoff back to base (~1s)
  const recovered = sockets[sockets.length - 1];
  recovered.readyState = MockWS.OPEN;
  recovered.onopen();
  recovered.readyState = MockWS.CLOSED;
  recovered.onclose();
  assert.strictEqual(clock.timers.size, 1);
  const resetTimer = Array.from(clock.timers.values())[0];
  assert.ok(resetTimer.delay >= 800 && resetTimer.delay <= 1200,
    `onopen must reset reconnect backoff to base [800, 1200], got ${resetTimer.delay}`);

  // Constructor throw also uses exponential backoff (next attempt is attempt 1 -> [1600, 2400])
  throwOnConnect = true;
  clock.advance(resetTimer.delay + 1);
  assert.strictEqual(clock.timers.size, 1);
  const throwTimer = Array.from(clock.timers.values())[0];
  assert.ok(throwTimer.delay >= 1600 && throwTimer.delay <= 2400,
    `WebSocket constructor throw must back off exponentially [1600, 2400], got ${throwTimer.delay}`);
}
EOF
fi

# Terminal mobile UX: resize collapse guard, extra-keys VT100 toolbar, touch scroll, Select & Copy, and clipboard bridge.
grep -Fq 'src="./generated/patches/terminal_mobile.js"' "$TMP/web/index.html" || {
    echo "terminal_mobile.js script tag missing in web/index.html" >&2; exit 1; }
grep -Fq '__agTerminalMobilePatch' "$TMP/web/generated/main.js" || {
    echo "Terminal mobile resize patch missing (__agTerminalMobilePatch)" >&2; exit 1; }
grep -Fq 'async resize(a,b){var c=e,d=e;try{if(!this.isDisposed&&a>=10&&b>=2&&' "$TMP/web/generated/main.js" || {
    echo "PTY resize degenerate-dimension guard missing in generated/main.js" >&2; exit 1; }

if command -v node >/dev/null 2>&1; then
    node - "$TMP/web/generated/main.js" "$TMP/web/generated/patches/terminal_mobile.js" "$TMP/web/generated/patches/web_optimizations.js" <<'EOF'
const fs = require('fs');
const vm = require('vm');
const assert = require('assert');

const mainCode = fs.readFileSync(process.argv[2], 'utf8');
const termBundleCode = fs.readFileSync(process.argv[3], 'utf8');

// 1. Verify patched DCc.useAutoResize refuses hidden / zero-width / cols<10 collapses and allows real visible resizes.
{
  const start = mainCode.indexOf('useAutoResize(a,b,c){');
  assert.ok(start !== -1, 'patched useAutoResize not found');
  const end = mainCode.indexOf(',async loadTerminal(){', start);
  assert.ok(end !== -1, 'end of useAutoResize not found');
  const methodSrc = '({' + mainCode.slice(start, end) + '})';

  let observerCb = null;
  let proposedDims = { cols: 2, rows: 35 };
  let rect = { width: 0, height: 600 };
  let compStyle = { display: 'block', visibility: 'visible' };
  const termResizes = [];
  const ptyResizes = [];
  const registered = [];

  const term = {
    cols: 45,
    rows: 34,
    _core: { _renderService: { clear: () => {} } },
    loadAddon(addon) { addon._terminal = this; },
    resize(cols, rows) { this.cols = cols; this.rows = rows; termResizes.push([cols, rows]); },
  };
  const containerEl = {
    isConnected: true,
    getBoundingClientRect: () => rect,
  };

  let cleanupFn = null;
  const ctx = {
    H: { useEffect: (fn) => { cleanupFn = fn(); } },
    aUc: function () { this.dispose = () => {}; },
    eFc: function () { this.dispose = () => {}; },
    $Tc: () => proposedDims,
    dFc: () => proposedDims,
    ResizeObserver: function (cb) {
      observerCb = cb;
      this.observe = () => {};
      this.disconnect = () => {};
    },
    window: {
      getComputedStyle: () => compStyle,
      __agTerminalMobile: {
        registerTerminal: (...args) => registered.push(args),
        unregisterTerminal: () => {},
      },
    },
    document: {},
    requestAnimationFrame: (fn) => { fn(); return 1; },
    cancelAnimationFrame: () => {},
  };
  vm.createContext(ctx);
  const obj = vm.runInContext(methodSrc, ctx);
  obj.useAutoResize(term, containerEl, (cols, rows) => ptyResizes.push([cols, rows]));
  assert.strictEqual(registered.length, 1, 'useAutoResize must register live terminal');

  // Case A: Collapsed side-panel-popover (width: 0 -> txc returns cols=2) MUST NOT resize xterm or PTY!
  observerCb([{ contentRect: rect }]);
  assert.strictEqual(termResizes.length, 0, 'width=0 collapse must not resize xterm to cols=2');
  assert.strictEqual(ptyResizes.length, 0, 'width=0 collapse must not send PTY resize cols=2');

  // Case B: Hidden visibility even with normal width MUST NOT resize!
  rect = { width: 360, height: 580 };
  compStyle = { display: 'block', visibility: 'hidden' };
  proposedDims = { cols: 45, rows: 34 };
  observerCb([{ contentRect: rect }]);
  assert.strictEqual(termResizes.length, 0, 'visibility=hidden must not resize xterm');
  assert.strictEqual(ptyResizes.length, 0, 'visibility=hidden must not send PTY resize');

  // Case C: Degenerate cols=2 with visible rect MUST NOT resize!
  compStyle = { display: 'block', visibility: 'visible' };
  proposedDims = { cols: 2, rows: 34 };
  observerCb([{ contentRect: rect }]);
  assert.strictEqual(termResizes.length, 0, 'cols<10 must not resize xterm');
  assert.strictEqual(ptyResizes.length, 0, 'cols<10 must not send PTY resize');

  // Case D: Real visible viewport MUST resize cleanly!
  proposedDims = { cols: 48, rows: 32 };
  observerCb([{ contentRect: rect }]);
  assert.deepStrictEqual(termResizes, [[48, 32]], 'visible container must resize xterm');
  assert.deepStrictEqual(ptyResizes, [[48, 32]], 'visible container must notify PTY resize');

  if (typeof cleanupFn === 'function') cleanupFn();
}

// 1b. Verify patched grb.prototype.resize ignores degenerate PTY dims (cols<10 / rows<2) and forwards valid dims.
{
  const rStart = mainCode.indexOf('async resize(a,b){var c=e,d=e;try{if(!this.isDisposed&&a>=10&&b>=2&&');
  assert.ok(rStart !== -1, 'patched grb.resize not found');
  const rEnd = mainCode.indexOf('dispose(){this.isDisposed||', rStart);
  assert.ok(rEnd !== -1, 'end of grb.resize not found');
  const resizeClassSrc = '(class {' + mainCode.slice(rStart, rEnd) + '})';

  const sent = [];
  const ctx = {
    e: (x) => x,
    Ch: { TERMINAL_RESIZE_FAILED: 'TERMINAL_RESIZE_FAILED' },
  };
  vm.createContext(ctx);
  const Cls = vm.runInContext(resizeClassSrc, ctx);
  const inst = new Cls();
  inst.isDisposed = false;
  inst.resizeInFlight = false;
  inst.terminalId = 'term-1';
  inst.ctx = {
    sendTerminalInput: async (req) => { sent.push(req); return {}; },
  };

  Promise.resolve()
    .then(() => inst.resize(2, 35))
    .then(() => inst.resize(45, 1))
    .then(() => {
      assert.strictEqual(sent.length, 0, 'grb.resize must drop cols<10 or rows<2');
      return inst.resize(45, 34);
    })
    .then(() => {
      assert.strictEqual(sent.length, 1, 'grb.resize must send valid 45x34 resize');
      assert.strictEqual(sent[0].action.value.cols, 45);
      assert.strictEqual(sent[0].action.value.rows, 34);
    })
    .catch((err) => {
      console.error(err);
      process.exit(1);
    });
}

// 2. Verify terminal_mobile.js bundle behaviour: VT100/DECCKM keys, sticky Ctrl (keydown + Android IME),
//    vertical touch scrolling (normal + alt-screen), buffer text extraction, quick chips, Select & Copy modal,
//    AndroidBridge clipboard, Back button dismiss, and desktop-mode non-intrusion.
{
  function makeMockEl(tag) {
    const listeners = new Map();
    const attrs = new Map();
    const classes = new Set();
    const el = {
      nodeType: 1,
      tagName: String(tag || 'div').toUpperCase(),
      style: {},
      children: [],
      parentNode: null,
      parentElement: null,
      isConnected: true,
      textContent: '',
      value: '',
      title: '',
      scrollTop: 0,
      scrollHeight: 200,
      classList: {
        add: (...cs) => cs.forEach((c) => classes.add(c)),
        remove: (...cs) => cs.forEach((c) => classes.delete(c)),
        contains: (c) => classes.has(c),
      },
      setAttribute: (k, v) => attrs.set(k, String(v)),
      getAttribute: (k) => (attrs.has(k) ? attrs.get(k) : null),
      appendChild(child) {
        child.parentNode = el;
        child.parentElement = el;
        el.children.push(child);
        return child;
      },
      removeChild(child) {
        const i = el.children.indexOf(child);
        if (i >= 0) el.children.splice(i, 1);
        child.parentNode = null;
        child.parentElement = null;
        return child;
      },
      remove() {
        if (el.parentNode) el.parentNode.removeChild(el);
      },
      contains(node) {
        if (node === el) return true;
        return el.children.some((c) => c === node || (c.contains && c.contains(node)));
      },
      closest(sel) {
        let cur = el;
        while (cur) {
          if (sel.includes('[data-testid="terminal-active"]') && cur.getAttribute('data-testid') === 'terminal-active') return cur;
          if (sel.includes('.agy-term-toolbar') && cur.classList.contains('agy-term-toolbar')) return cur;
          if (sel.includes('.agy-term-scroll-bottom-btn') && cur.classList.contains('agy-term-scroll-bottom-btn')) return cur;
          if (sel.includes('[data-agy-no-swipe-dismiss]') && cur.getAttribute('data-agy-no-swipe-dismiss') !== null) return cur;
          if (sel.includes('.agy-term-copy-pre') && cur.classList.contains('agy-term-copy-pre')) return cur;
          cur = cur.parentElement;
        }
        return null;
      },
      getBoundingClientRect: () => ({ width: 360, height: 580 }),
      addEventListener(type, fn) {
        if (!listeners.has(type)) listeners.set(type, []);
        listeners.get(type).push(fn);
      },
      removeEventListener(type, fn) {
        if (!listeners.has(type)) return;
        const arr = listeners.get(type);
        const idx = arr.indexOf(fn);
        if (idx >= 0) arr.splice(idx, 1);
      },
      dispatch(type, ev) {
        const arr = listeners.get(type) || [];
        for (const fn of [...arr]) fn(ev);
      },
      focus() { doc.activeElement = el; },
      select() {},
      querySelector(sel) {
        for (const c of el.children) {
          if (sel.startsWith('.') && c.classList.contains(sel.slice(1))) return c;
          if (sel.startsWith('[data-testid="') && c.getAttribute('data-testid') === sel.slice(14, -2)) return c;
          if (sel.startsWith('[data-term-key="') && c.getAttribute('data-term-key') === sel.slice(16, -2)) return c;
          const nested = c.querySelector(sel);
          if (nested) return nested;
        }
        return null;
      },
    };
    Object.defineProperty(el, 'className', {
      get: () => Array.from(classes).join(' '),
      set: (v) => { classes.clear(); String(v || '').split(/\s+/).filter(Boolean).forEach((c) => classes.add(c)); },
    });
    return el;
  }

  const copiedCalls = [];
  const toastCalls = [];
  let nativeClipboardValue = 'pasted-token-xyz';
  const androidMock = {
    copyToClipboard: (tok, txt) => {
      assert.strictEqual(tok, 'tok-term');
      copiedCalls.push(txt);
      return true;
    },
    readClipboard: (tok) => {
      assert.strictEqual(tok, 'tok-term');
      return nativeClipboardValue;
    },
    performHapticFeedback: () => {},
    showToast: (tok, msg) => {
      assert.strictEqual(tok, 'tok-term');
      toastCalls.push(msg);
    },
  };

  const docListeners = new Map();
  const body = makeMockEl('body');
  const head = makeMockEl('head');
  const doc = {
    readyState: 'complete',
    body,
    head,
    documentElement: makeMockEl('html'),
    activeElement: null,
    createElement: (tag) => makeMockEl(tag),
    getElementById: (id) => head.children.find((c) => c.id === id) || null,
    querySelector: (sel) => body.querySelector(sel),
    addEventListener(type, fn) {
      if (!docListeners.has(type)) docListeners.set(type, []);
      docListeners.get(type).push(fn);
    },
    dispatch(type, ev) {
      const arr = docListeners.get(type) || [];
      for (const fn of [...arr]) fn(ev);
    },
  };

  const storage = new Map();
  const win = {
    __AG_NATIVE_BRIDGE_TOKEN__: 'tok-term',
    Android: androidMock,
    innerWidth: 390,
    localStorage: {
      getItem: (k) => (storage.has(k) ? storage.get(k) : null),
      setItem: (k, v) => storage.set(k, String(v)),
    },
    getComputedStyle: () => ({ display: 'block', visibility: 'visible' }),
    addEventListener: () => {},
    removeEventListener: () => {},
  };

  const ctx = {
    window: win,
    document: doc,
    navigator: { maxTouchPoints: 5 },
    console,
    setTimeout,
    clearTimeout,
    setInterval,
    clearInterval,
    requestAnimationFrame: () => 0,
    cancelAnimationFrame: () => {},
  };
  vm.createContext(ctx);
  vm.runInContext(termBundleCode, ctx);

  const api = win.__agTerminalMobile;
  assert.ok(api && api.__installed === true, '__agTerminalMobile must be installed');
  assert.strictEqual(Object.isFrozen(api), true, '__agTerminalMobile must be frozen');

  // A. VT100 normal + DECCKM applicationCursorKeysMode + Ctrl arrows
  assert.strictEqual(api.getKeySequence('esc'), '\x1b');
  assert.strictEqual(api.getKeySequence('tab'), '\t');
  assert.strictEqual(api.getKeySequence('ctrl_c'), '\x03');
  assert.strictEqual(api.getKeySequence('up', { appCursorKeys: false }), '\x1b[A');
  assert.strictEqual(api.getKeySequence('down', { appCursorKeys: false }), '\x1b[B');
  assert.strictEqual(api.getKeySequence('right', { appCursorKeys: false }), '\x1b[C');
  assert.strictEqual(api.getKeySequence('left', { appCursorKeys: false }), '\x1b[D');
  assert.strictEqual(api.getKeySequence('up', { appCursorKeys: true }), '\x1bOA');
  assert.strictEqual(api.getKeySequence('down', { appCursorKeys: true }), '\x1bOB');
  assert.strictEqual(api.getKeySequence('right', { appCursorKeys: true }), '\x1bOC');
  assert.strictEqual(api.getKeySequence('left', { appCursorKeys: true }), '\x1bOD');
  assert.strictEqual(api.getKeySequence('left', { ctrlActive: true }), '\x1b[1;5D');
  assert.strictEqual(api.getKeySequence('pgup'), '\x1b[5~');
  assert.strictEqual(api.getKeySequence('pgdn'), '\x1b[6~');
  assert.strictEqual(api.mapCtrlChar('c'), '\x03');
  assert.strictEqual(api.mapCtrlChar('L'), '\x0c');
  assert.strictEqual(api.mapCtrlChar('['), '\x1b');

  // B. Register mock terminal & test toolbar, sticky Ctrl (keydown + Android IME), touch scroll, copy, paste, Back
  const hostEl = makeMockEl('div');
  hostEl.setAttribute('data-testid', 'terminal-active');
  const containerEl = makeMockEl('div');
  hostEl.appendChild(containerEl);
  body.appendChild(hostEl);

  const inputsSent = [];
  const pastedTexts = [];
  const scrollDeltas = [];
  const lines = [
    { isWrapped: false, translateToString: () => '! First copy your one-time code: 3E78-1CD1' },
    { isWrapped: false, translateToString: (trim) => (trim ? 'Press Enter to open https://github.com/login/' : 'Press Enter to open https://github.com/login/') },
    { isWrapped: true, translateToString: () => 'device in your browser...' },
    { isWrapped: false, translateToString: () => '   ' },
  ];
  const textarea = makeMockEl('textarea');
  const mockTerm = {
    rows: 24,
    cols: 45,
    textarea,
    modes: { applicationCursorKeysMode: false },
    _core: { _renderService: { dimensions: { css: { cell: { height: 20 } } } } },
    buffer: {
      active: {
        type: 'normal',
        baseY: 20,
        viewportY: 20,
        length: lines.length,
        getLine: (i) => lines[i],
      },
    },
    input: (seq) => inputsSent.push(seq),
    paste: (txt) => pastedTexts.push(txt),
    focus: () => textarea.focus(),
    hasSelection: () => false,
    getSelection: () => '',
    clearSelection: () => {},
    scrollLines: (n) => {
      scrollDeltas.push(n);
      mockTerm.buffer.active.viewportY = Math.max(0, Math.min(20, mockTerm.buffer.active.viewportY + n));
    },
    scrollToBottom: () => { mockTerm.buffer.active.viewportY = mockTerm.buffer.active.baseY; },
    onScroll: () => ({ dispose: () => {} }),
  };

  api.registerTerminal(mockTerm, containerEl, () => {}, () => {});
  // Regression check: FitAddon reads border-box width/height of containerEl, so .agy-term-viewport-wrap must keep padding: 0 and width: auto
  const injectedStyle = doc.getElementById('agy-terminal-mobile-styles');
  assert.ok(injectedStyle && typeof injectedStyle.textContent === 'string', 'terminal mobile styles must be injected');
  const vpWrapMatch = injectedStyle.textContent.match(/\.agy-term-viewport-wrap\s*\{([^}]*)\}/);
  assert.ok(vpWrapMatch, '.agy-term-viewport-wrap CSS rule must exist');
  assert.ok(/padding:\s*0\s*!important/.test(vpWrapMatch[1]), '.agy-term-viewport-wrap must keep padding: 0 !important for FitAddon sizing');
  assert.ok(/width:\s*auto\s*!important/.test(vpWrapMatch[1]), '.agy-term-viewport-wrap must set width: auto !important with margins');
  assert.ok(/margin:\s*8px 10px 4px 10px\s*!important/.test(vpWrapMatch[1]), '.agy-term-viewport-wrap must inset via margin rather than padding');
  const toolbar = hostEl.querySelector('[data-testid="terminal-mobile-toolbar"]');
  assert.ok(toolbar, 'mobile terminal toolbar must mount inside active terminal host');
  assert.ok(toolbar.querySelector('[data-term-key="up"]'), 'Up arrow key must exist');
  assert.ok(toolbar.querySelector('[data-term-key="down"]'), 'Down arrow key must exist');
  assert.ok(toolbar.querySelector('[data-term-key="left"]'), 'Left arrow key must exist');
  assert.ok(toolbar.querySelector('[data-term-key="right"]'), 'Right arrow key must exist');
  assert.ok(toolbar.querySelector('[data-term-key="ctrl_c"]'), 'Ctrl+C key must exist');

  // Tap Down arrow in DECCKM mode
  mockTerm.modes.applicationCursorKeysMode = true;
  api.sendKey('down');
  assert.strictEqual(inputsSent.pop(), '\x1bOB', 'sendKey(down) must respect applicationCursorKeysMode');

  // Sticky Ctrl + hardware keydown 'l' -> \x0c
  api.sendKey('ctrl');
  assert.strictEqual(api.isStickyCtrlArmed(), true);
  let prevented = false;
  doc.dispatch('keydown', {
    target: textarea,
    key: 'l',
    cancelable: true,
    preventDefault: () => { prevented = true; },
    stopImmediatePropagation: () => {},
    stopPropagation: () => {},
  });
  assert.strictEqual(prevented, true);
  assert.strictEqual(api.isStickyCtrlArmed(), false);
  assert.strictEqual(inputsSent.pop(), '\x0c', 'sticky Ctrl + keydown(l) must send \\x0c');

  // Sticky Ctrl + Android Gboard IME input 'c' -> \x03
  api.sendKey('ctrl');
  setTimeout(() => {}, 0); // advance beyond dedupe only via distinct call below
  // Verify IME input event directly
  let imStopped = false;
  // Wait 40ms synchronously for dedupe window
  const t0 = Date.now();
  while (Date.now() - t0 < 40) {}
  doc.dispatch('input', {
    target: textarea,
    data: 'c',
    cancelable: false,
    stopImmediatePropagation: () => { imStopped = true; },
    stopPropagation: () => {},
  });
  assert.strictEqual(imStopped, true, 'Android IME sticky Ctrl must stop propagation before xterm reads raw char');
  assert.strictEqual(inputsSent.pop(), '\x03', 'sticky Ctrl + Android IME input(c) must send \\x03');

  // Sticky Ctrl + Android Gboard composing IME: input(isComposing/insertCompositionText) must NOT disarm early;
  // compositionend commits ^C cleanly without leaking literal char.
  api.sendKey('ctrl');
  const t1 = Date.now();
  while (Date.now() - t1 < 40) {}
  textarea.value = 'c';
  const beforeComposeInputs = inputsSent.length;
  doc.dispatch('input', {
    target: textarea,
    data: 'c',
    isComposing: true,
    inputType: 'insertCompositionText',
    cancelable: false,
    stopImmediatePropagation: () => {},
    stopPropagation: () => {},
  });
  assert.strictEqual(api.isStickyCtrlArmed(), true, 'composing input must keep sticky Ctrl armed until compositionend');
  assert.strictEqual(inputsSent.length, beforeComposeInputs, 'composing input must not fire ctrl sequence mid-composition');
  let compEndStopped = false;
  doc.dispatch('compositionend', {
    target: textarea,
    data: 'c',
    cancelable: false,
    stopImmediatePropagation: () => { compEndStopped = true; },
    stopPropagation: () => {},
  });
  assert.strictEqual(compEndStopped, true, 'compositionend must stop propagation before xterm CompositionHelper');
  assert.strictEqual(api.isStickyCtrlArmed(), false, 'compositionend must disarm sticky Ctrl');
  assert.strictEqual(textarea.value, '', 'compositionend must clear textarea.value');
  assert.strictEqual(inputsSent.pop(), '\x03', 'sticky Ctrl + compositionend(c) must send \\x03');

  // Text-node touch target inside .agy-term-toolbar must NOT trigger terminal touch scroll
  const toolbarBtn = toolbar.querySelector('[data-term-key="up"]');
  const textNodeTarget = { nodeType: 3, parentElement: toolbarBtn };
  const scrollsBeforeToolbarTouch = scrollDeltas.length;
  containerEl.dispatch('touchstart', { touches: [{ clientX: 180, clientY: 200 }], target: textNodeTarget });
  containerEl.dispatch('touchmove', { touches: [{ clientX: 180, clientY: 260 }], target: textNodeTarget, cancelable: true, preventDefault: () => {}, stopPropagation: () => {} });
  containerEl.dispatch('touchend', { touches: [], changedTouches: [{ clientX: 180, clientY: 260 }], cancelable: true, preventDefault: () => {} });
  assert.strictEqual(scrollDeltas.length, scrollsBeforeToolbarTouch, 'Text-node touch inside toolbar must not start terminal scroll');

  // Vertical touch drag DOWN on terminal scrolls UP into scrollback (negative lines)
  containerEl.dispatch('touchstart', { touches: [{ clientX: 180, clientY: 200 }], target: containerEl });
  containerEl.dispatch('touchmove', { touches: [{ clientX: 181, clientY: 260 }], target: containerEl, cancelable: true, preventDefault: () => {}, stopPropagation: () => {} });
  containerEl.dispatch('touchend', { touches: [], changedTouches: [{ clientX: 181, clientY: 260 }], cancelable: true, preventDefault: () => {} });
  assert.ok(scrollDeltas.some((d) => d < 0), `vertical drag down must scroll history up, got ${JSON.stringify(scrollDeltas)}`);
  const bottomBtn = containerEl.querySelector('[data-testid="terminal-scroll-bottom-btn"]');
  assert.ok(bottomBtn && bottomBtn.classList.contains('visible'), 'Jump-to-bottom pill must show when scrolled up');

  // Alternate screen vertical drag sends Up/Down arrow sequences
  mockTerm.buffer.active.type = 'alternate';
  mockTerm.modes.applicationCursorKeysMode = false;
  const beforeAltInputs = inputsSent.length;
  containerEl.dispatch('touchstart', { touches: [{ clientX: 180, clientY: 300 }], target: containerEl });
  containerEl.dispatch('touchmove', { touches: [{ clientX: 180, clientY: 240 }], target: containerEl, cancelable: true, preventDefault: () => {}, stopPropagation: () => {} });
  containerEl.dispatch('touchend', { touches: [], changedTouches: [{ clientX: 180, clientY: 240 }], cancelable: true, preventDefault: () => {} });
  assert.ok(inputsSent.length > beforeAltInputs && inputsSent[inputsSent.length - 1].includes('\x1b[B'),
    'alternate screen touch drag up must translate to Down arrow sequences');
  mockTerm.buffer.active.type = 'normal';

  // Buffer extraction joins wrapped lines cleanly without breaking URLs
  const extracted = api.extractBufferText(mockTerm);
  assert.ok(extracted.includes('https://github.com/login/device in your browser...'),
    `extractBufferText must rejoin wrapped URLs, got: ${extracted}`);
  assert.ok(extracted.includes('3E78-1CD1'), 'extractBufferText must preserve one-time code');

  // Quick-copy chip extraction detects device code + URL without false positives
  const chips = api.extractQuickChips(extracted + '\nAUTO-EXEC HTTP-POST');
  const chipVals = chips.map((c) => c.value);
  assert.ok(chipVals.includes('3E78-1CD1'), `quick chips must include 3E78-1CD1, got ${JSON.stringify(chipVals)}`);
  assert.ok(chipVals.includes('https://github.com/login/device'), `quick chips must include URL, got ${JSON.stringify(chipVals)}`);
  assert.ok(!chipVals.includes('AUTO-EXEC'), 'quick chips must not false-positive on plain uppercase hyphenated words');

  // Select & Copy modal opens, excludes .agy-term-copy-pre / [data-agy-no-swipe-dismiss] from swipe-dismiss,
  // and closes cleanly on handle swipe or Android Back
  {
    const webOptCode = fs.readFileSync(process.argv[4], 'utf8');
    // Install __agAttachSwipeDismiss into this sandbox via web_optimizations bundle
    let mockSelectionText = '';
    win.getSelection = () => ({ toString: () => mockSelectionText });
    win.document = doc;
    doc.removeEventListener = (type, fn) => {
      const arr = docListeners.get(type);
      if (!arr) return;
      const idx = arr.indexOf(fn);
      if (idx >= 0) arr.splice(idx, 1);
    };
    const savedBack = win.__agHandleAndroidBack;
    vm.runInContext(webOptCode, ctx);
    win.__agHandleAndroidBack = savedBack;
    assert.strictEqual(typeof win.__agAttachSwipeDismiss, 'function', '__agAttachSwipeDismiss must be installed');

    assert.strictEqual(api.openSelectModal(mockTerm), true);
    const sheet = body.querySelector('[data-testid="terminal-select-copy-sheet"]');
    const pre = body.querySelector('[data-testid="terminal-select-copy-text"]');
    const textWrap = body.querySelector('.agy-term-copy-text-wrap');
    const handle = body.querySelector('.agy-sheet-handle');
    assert.ok(sheet && pre && textWrap && handle, 'Select & Copy modal elements must mount');
    assert.strictEqual(pre.getAttribute('data-agy-no-swipe-dismiss'), '1');
    assert.strictEqual(textWrap.getAttribute('data-agy-no-swipe-dismiss'), '1');
    textWrap.scrollTop = 0;

    // 1. Dragging downward on <pre> (and Text node inside <pre>) at scrollTop=0 must NOT preventDefault or swipe-dismiss
    let prePrevented = false;
    sheet.dispatch('touchstart', { touches: [{ clientX: 120, clientY: 200 }], target: pre });
    sheet.dispatch('touchmove', { touches: [{ clientX: 120, clientY: 360 }], target: pre, cancelable: true, preventDefault: () => { prePrevented = true; } });
    sheet.dispatch('touchend', { touches: [], target: pre });
    assert.strictEqual(prePrevented, false, 'touch drag on .agy-term-copy-pre must not call preventDefault (blocks text selection)');
    assert.strictEqual(sheet.style.transform || '', '', 'touch drag on .agy-term-copy-pre must not translate/dismiss sheet');

    let preTextPrevented = false;
    const preTextNode = { nodeType: 3, parentElement: pre };
    sheet.dispatch('touchstart', { touches: [{ clientX: 120, clientY: 200 }], target: preTextNode });
    sheet.dispatch('touchmove', { touches: [{ clientX: 120, clientY: 360 }], target: preTextNode, cancelable: true, preventDefault: () => { preTextPrevented = true; } });
    sheet.dispatch('touchend', { touches: [], target: preTextNode });
    assert.strictEqual(preTextPrevented, false, 'touch drag on Text node inside .agy-term-copy-pre must not trigger swipe-dismiss');

    // 2. Dragging downward on sheet body while text selection is active must NOT swipe-dismiss
    mockSelectionText = '3E78-1CD1';
    let selPrevented = false;
    sheet.dispatch('touchstart', { touches: [{ clientX: 120, clientY: 200 }], target: sheet });
    sheet.dispatch('touchmove', { touches: [{ clientX: 120, clientY: 360 }], target: sheet, cancelable: true, preventDefault: () => { selPrevented = true; } });
    sheet.dispatch('touchend', { touches: [], target: sheet });
    assert.strictEqual(selPrevented, false, 'body swipe-dismiss must yield while text selection is active');
    mockSelectionText = '';

    // 3. Dragging downward on .agy-sheet-handle STILL translates/dismisses cleanly
    let handlePrevented = false;
    sheet.dispatch('touchstart', { touches: [{ clientX: 120, clientY: 100 }], target: handle });
    sheet.dispatch('touchmove', { touches: [{ clientX: 120, clientY: 260 }], target: handle, cancelable: true, preventDefault: () => { handlePrevented = true; } });
    assert.strictEqual(handlePrevented, true, 'dragging on .agy-sheet-handle must engage swipe-dismiss');
    sheet.dispatch('touchend', { touches: [], target: handle });

    // Re-open & verify Android Back closes cleanly
    assert.strictEqual(api.openSelectModal(mockTerm), true);
    assert.ok(body.querySelector('[data-testid="terminal-select-copy-sheet"]'), 'Select & Copy modal must mount');
    assert.strictEqual(win.__agHandleAndroidBack(), true, 'Android Back must close Select & Copy modal');
    assert.strictEqual(body.querySelector('[data-testid="terminal-select-copy-sheet"]'), null, 'Select & Copy modal must unmount on Back');
  }

  // Re-registering same term with a NEW containerEl unregisters cleanly and rebinds to new container
  {
    const hostEl2 = makeMockEl('div');
    hostEl2.setAttribute('data-testid', 'terminal-active');
    const containerEl2 = makeMockEl('div');
    hostEl2.appendChild(containerEl2);
    body.appendChild(hostEl2);

    api.registerTerminal(mockTerm, containerEl2, () => {}, () => {});
    assert.strictEqual(containerEl.classList.contains('agy-term-viewport-wrap'), false,
      're-registering term with new containerEl must clean up old containerEl classes');
    assert.strictEqual(containerEl.querySelector('[data-testid="terminal-scroll-bottom-btn"]'), null,
      're-registering term with new containerEl must remove old scroll-bottom button');
    assert.strictEqual(containerEl2.classList.contains('agy-term-viewport-wrap'), true,
      're-registering term with new containerEl must attach classes to new containerEl');
    assert.ok(containerEl2.querySelector('[data-testid="terminal-scroll-bottom-btn"]'),
      're-registering term with new containerEl must mount scroll-bottom button on new containerEl');
    assert.ok(hostEl2.querySelector('[data-testid="terminal-mobile-toolbar"]'),
      're-registering term with new containerEl must mount toolbar on new hostEl');
  }

  // Copy & Paste via AndroidBridge
  Promise.all([
    api.copyText('3E78-1CD1'),
    api.pasteFromClipboard(mockTerm),
  ]).then(() => {
    assert.ok(copiedCalls.includes('3E78-1CD1'), 'copyText must call token-gated Android.copyToClipboard');
    assert.deepStrictEqual(pastedTexts, ['pasted-token-xyz'], 'pasteFromClipboard must read Android.readClipboard and call term.paste');

    // Desktop browser (wide, no Android bridge, maxTouchPoints=0) must NOT auto-show mobile toolbar
    win.Android = null;
    win.innerWidth = 1440;
    ctx.navigator.maxTouchPoints = 0;
    assert.strictEqual(api.shouldShowMobileToolbar(), false, 'pure desktop browser must not auto-show mobile toolbar');
    api.unregisterTerminal(mockTerm);
  }).catch((err) => {
    console.error(err);
    process.exit(1);
  });
}
EOF
fi

# patch_main.py determinism, idempotency, and fail-closed verification (on disposable copies).
if command -v python3 >/dev/null 2>&1; then
    cp -f "$TMP/web/main.js" "$TMP/parity_py.js"
    PYTHONDONTWRITEBYTECODE=1 python3 -B "$TMP/web/patch_main.py" "$TMP/parity_py.js" >/dev/null
    py_sha="$(sha256sum "$TMP/parity_py.js" | cut -d' ' -f1)"
    gen_sha="$(sha256sum "$TMP/web/generated/main.js" | cut -d' ' -f1)"
    if [ "$py_sha" != "$gen_sha" ]; then
        echo "generated/main.js SHA-256 mismatch: expected=$py_sha got=$gen_sha" >&2
        exit 1
    fi

    # Idempotency check
    PYTHONDONTWRITEBYTECODE=1 python3 -B "$TMP/web/patch_main.py" "$TMP/parity_py.js" >/dev/null
    [ "$(sha256sum "$TMP/parity_py.js" | cut -d' ' -f1)" = "$py_sha" ] || {
        echo "patch_main.py is not idempotent" >&2; exit 1; }

    # Fail-closed check: breaking any mandatory sub-patch must exit non-zero
    # and must not leave a half-patched file written to disk.
    PYTHONDONTWRITEBYTECODE=1 python3 -B - "$TMP/web/main.js" "$TMP" <<'EOF'
import os, sys
src_path, tmp_dir = sys.argv[1], sys.argv[2]
with open(src_path, "r", encoding="utf-8", newline="") as f:
    raw = f.read()

cases = [
    ("onboarding_sandbox", '/*__agCloudRemoteByokFilterPatch*/', '/*BROKEN_MARKER*/'),
    ("vpd_c1", "H.createElement(wve,{fileContents:t,fileUri:a,\ncustomNotFoundView:f,", "H.createElement(wve,{fileContents:t_BROKEN,fileUri:a,\ncustomNotFoundView:f,"),
    ("hybrid_locked", "function Ube(a){var b=[];", "function Ube_BROKEN(a){var b=[];"),
    ("portrait_aux", '/*__agDesktopPortraitPatch*/', '/*BROKEN_MARKER*/'),
    ("appearance", 'label:"Desktop Mode",description:"Use desktop viewport', 'label:"BROKEN_MODE",description:"Use desktop viewport'),
    ("terminal_resize", '/*__agTerminalMobilePatch*/', '/*BROKEN_MARKER*/'),
    ("overview_browser", '/*__agOverviewBrowserPatch*/', '/*BROKEN_MARKER*/'),
    ("i18n_catalog_path", 'let q=n.pathname.slice(0,-8);if(q.endsWith("/generated"))q=q.slice(0,-10);/*__agI18nCatalogPathPatch*/if(!q.startsWith("//")){', 'let q=n.pathname.slice(0,-9);if(!q.startsWith("//")){'),
]
for name, old, new in cases:
    assert old in raw, f"selftest setup failed: {old!r} not in main.js"
    mutated = raw.replace(old, new, 1)
    out = os.path.join(tmp_dir, f"fail_{name}_py.js")
    with open(out, "w", encoding="utf-8", newline="") as wf:
        wf.write(mutated)
EOF

    for name in onboarding_sandbox vpd_c1 hybrid_locked portrait_aux appearance terminal_resize overview_browser i18n_catalog_path; do
        f_py="$TMP/fail_${name}_py.js"
        pre_py="$(sha256sum "$f_py" | cut -d' ' -f1)"
        if PYTHONDONTWRITEBYTECODE=1 python3 -B "$TMP/web/patch_main.py" "$f_py" >/dev/null 2>&1; then
            echo "Fail-closed regression: patch_main.py exited 0 when '$name' was broken" >&2
            exit 1
        fi
        [ "$(sha256sum "$f_py" | cut -d' ' -f1)" = "$pre_py" ] || {
            echo "Fail-closed regression: patch_main.py modified file on failure ($name)" >&2; exit 1; }
    done
fi

# Verify H1 regression: mobile Project Settings switch cases patch $Fc (not DU title mapper)
# and L1 regression: --color-overlay-default color-mix() fallback present in custom CSS without :has(.
if command -v python3 >/dev/null 2>&1; then
    PYTHONDONTWRITEBYTECODE=1 python3 -B - "$TMP/web/generated/main.js" "$TMP/web/patch_main.py" <<'PYEOF'
import importlib.util, re, sys
gen_main_path, patcher_path = sys.argv[1], sys.argv[2]
with open(gen_main_path, "r", encoding="utf-8") as f:
    gen = f.read()

spec = importlib.util.spec_from_file_location("patch_main_mod", patcher_path)
pm = importlib.util.module_from_spec(spec)
spec.loader.exec_module(pm)

# 1. DU title mapper must remain untouched (no React JSX injected before return chrome.i18n.getMessage("4656036546691046912"))
du_pf = 'case "Provide Feedback":return chrome.i18n.getMessage("4656036546691046912")'
assert du_pf in gen, "DU Provide Feedback title mapping missing"
assert 'return H.createElement(' not in gen[gen.find(du_pf) - 160 : gen.find(du_pf)], \
    "H1 regression: DU title mapper was erroneously patched with React JSX"

# 2. Injected cases must appear exactly once, inside $Fc, immediately before case "Provide Feedback":return <react>.createElement(
assert gen.count(pm.MOBILE_PROJECT_SETTINGS_CASES) == 1, "H1 regression: expected exactly 1 injected switch case group"
cases_at, pf_at = pm._mobile_project_settings_switch_anchor(gen)
assert cases_at != -1 and pf_at > cases_at, "H1 regression: switch cases not anchored inside $Fc"
assert re.match(r'case "Provide Feedback":return [A-Za-z0-9_$]+\.createElement\(', gen[pf_at:pf_at + 80]), \
    "H1 regression: injected cases must sit immediately before $Fc's createElement branch"

# 3. Verifier must reject a broken file where cases were mistakenly injected into DU instead of $Fc
bad_gen = gen.replace(
    pm.MOBILE_PROJECT_SETTINGS_CASES + gen[cases_at + len(pm.MOBILE_PROJECT_SETTINGS_CASES):pf_at],
    "",
    1,
).replace(
    du_pf,
    pm.MOBILE_PROJECT_SETTINGS_CASES + 'return H.createElement(X,null);' + du_pf,
    1,
)
assert pm._mobile_project_settings_switch_anchor(bad_gen) == (-1, -1), \
    "H1 regression: verifier failed to reject DU-injected mobile project settings cases"
PYEOF
fi

grep -Fq '@supports not (color: color-mix(in srgb, red, red))' "$TMP/web/generated/patches/web_optimizations.js" || {
    echo "L1 regression: color-mix() fallback missing in web_optimizations.js" >&2; exit 1; }
grep -Fq -- '--color-overlay-default: rgba(0, 0, 0, 0.5)' "$TMP/web/generated/patches/web_optimizations.js" || {
    echo "L1 regression: --color-overlay-default fallback missing in web_optimizations.js" >&2; exit 1; }

# V7 regression: no onboarding card may keep the fixed 480px width. Upstream ships two
# variants of the same card (`items-center` and `items-stretch`); both must be rewritten,
# and `w-[480px] max-w-full` covers all four upstream card classes while ignoring the
# unrelated `max-w-[480px]` / `w-[480px] rounded-xl` usages.
if grep -Fq 'w-[480px] max-w-full' "$TMP/web/generated/main.js"; then
    echo "V7 regression: onboarding card still 480px wide (items-stretch variant not patched)" >&2
    exit 1
fi
grep -Fq 'w-full max-w-[440px] box-border max-h-[440px] overflow-y-auto [scrollbar-gutter:stable_both-edges] p-6 flex flex-col items-stretch gap-4 mb-4' \
    "$TMP/web/generated/main.js" || {
    echo "V7 regression: items-stretch onboarding card variant missing from generated/main.js" >&2; exit 1; }

# V19 regression: every `inset:` in the hand-written patch CSS must be preceded by the four
# longhand properties (Chrome 87 has no `inset` shorthand). `ai_models_menu` is the reference.
if command -v python3 >/dev/null 2>&1; then
    PYTHONDONTWRITEBYTECODE=1 python3 -B - "$TMP/web/src/patches" <<'PYEOF'
import os, sys
root = sys.argv[1]
bad = []
for dirpath, _dirnames, filenames in os.walk(root):
    for name in sorted(filenames):
        if not name.endswith('.js'):
            continue
        path = os.path.join(dirpath, name)
        with open(path, 'r', encoding='utf-8', errors='replace') as f:
            lines = f.read().splitlines()
        for idx, line in enumerate(lines):
            if 'inset:' not in line:
                continue
            prev = lines[idx - 1] if idx > 0 else ''
            # The longhands may sit on the same declaration line (as in ai_models_menu) or
            # on the line directly above it; either way they must precede the shorthand.
            scope = prev + ' ' + line
            if not all(prop + ':' in scope for prop in ('top', 'right', 'bottom', 'left')):
                bad.append('%s:%d %s' % (os.path.relpath(path, root), idx + 1, line.strip()))
if bad:
    print('V19 regression: `inset:` without top/right/bottom/left fallback:', file=sys.stderr)
    for entry in bad:
        print('  ' + entry, file=sys.stderr)
    sys.exit(1)
PYEOF
fi

# V21 regression: the hand-written patch CSS must stay `:has()`-free (RELEASE_NOTES claims it).
if grep -rn -- ':has(' "$TMP/web/src/patches" >/dev/null 2>&1; then
    echo "V21 regression: ':has(' found in hand-written patch CSS" >&2
    grep -rn -- ':has(' "$TMP/web/src/patches" >&2
    exit 1
fi

bash "$TMP/web/tests/test_context_quota_byok.sh" "$TMP/web" "$ROOT"
bash "$TMP/web/tests/test_remote_byok.sh" "$TMP/web"
bash "$TMP/web/tests/test_agent_notifications.sh" "$TMP/web"
bash "$TMP/web/tests/test_catalogue.sh" "$TMP/web"
bash "$TMP/web/tests/test_local_hf_ui.sh" "$TMP/web"

echo "web build selftest: OK"
