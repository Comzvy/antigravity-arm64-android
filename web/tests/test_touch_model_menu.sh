#!/usr/bin/env bash
#
# web/tests/test_touch_model_menu.sh - Regression tests for Model Picker touch
# submenus (Google Account effort groups, Orchestrator, BYOK ::effort= groups)
# across Mobile Bottom Sheet (KK.isMobile === true) and Desktop Base UI Popup
# (KK.isMobile === false), plus dom-scheduler streaming dormancy & real main.js checks.
#
set -euo pipefail

WEB_DIR="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
GEN_MAIN="$WEB_DIR/generated/main.js"
GEN_WEB_OPT="$WEB_DIR/generated/patches/web_optimizations.js"
GEN_TOUCH="$WEB_DIR/generated/patches/touch_model_menu.js"

for f in "$GEN_MAIN" "$GEN_WEB_OPT" "$GEN_TOUCH"; do
    [ -s "$f" ] || { echo "test_touch_model_menu: missing generated artifact: $f" >&2; exit 1; }
done

command -v node >/dev/null 2>&1 || { echo "test_touch_model_menu: node required" >&2; exit 1; }

node - "$GEN_MAIN" "$GEN_WEB_OPT" "$GEN_TOUCH" <<'EOF'
const fs = require('fs');
const vm = require('vm');
const assert = require('assert');

const mainCode = fs.readFileSync(process.argv[2], 'utf8');
const webOptCode = fs.readFileSync(process.argv[3], 'utf8');
const touchCode = fs.readFileSync(process.argv[4], 'utf8');

// =========================================================================
// PART 1: Verify real patched generated/main.js contracts (no pure mocks)
// =========================================================================
{
  // 1a. Mobile bottom sheet JK/KK/b_d narrow portrait gating (360-412px portrait -> isMobile=true)
  assert.ok(
    mainCode.includes('var _agNarrowMenu=Kfc()<2,m=VL()||(_agNarrowMenu&&UL()),')
    || mainCode.includes('function JK({children:a,open:b,onOpenChange:c,onOpenChangeComplete:d,handle:f,ownsHighlight:g=!1,onHighlightExit:h,searchQuery:k,onSearchQueryChange:l}){var _agNarrowMenu=dcc()<2,m=wK()||(_agNarrowMenu&&vK()),'),
    'JK/hM must switch to mobile bottom sheet on narrow touch viewports'
  );
  assert.ok(
    mainCode.includes('var ace=["impression"],bce=({modelListFootnote:a,footerExtra:b})=>{var _agNarrowMenu=Kfc()<2,c=VL()||(_agNarrowMenu&&UL()),')
    || mainCode.includes('var a_d=["impression"],b_d=({modelListFootnote:a,footerExtra:b})=>{var _agNarrowMenu=dcc()<2,c=wK()||(_agNarrowMenu&&vK()),'),
    'bce/b_d must match JK/hM mobile bottom-sheet height gating on narrow touch viewports'
  );

  // 1b. UK/sM mobile <button onClick={() => h.push(n.id)}> and desktop submenu trigger touch handling
  assert.ok(
    mainCode.includes('return h?.isMobile&&n?H.createElement("button",{type:"button",disabled:d,onClick:()=>{h.push(n.id)},'),
    'UK/sM mobile branch must render native <button type="button" onClick={() => h.push(n.id)}>'
  );
  assert.ok(
    mainCode.includes('onPointerDown:q=>{k.current=q.pointerType==="touch"},onPointerCancel:()=>{k.current=!1},onKeyDown:()=>{k.current=!1},onClick:q=>{q.stopPropagation();q=k.current;k.current=!1;q||c?.()},'),
    'UK/sM desktop branch must suppress touch onDesktopClick'
  );

  // 1c. Base UI submenu trigger uses ignoreMouse: true, event: "mousedown" & mouseOnly: true
  assert.ok(
    mainCode.includes('mouseOnly:!0,move:!0,restMs:m,')
    && mainCode.includes('isClosing:()=>u.select("transitionStatus")==="ending"});')
    && mainCode.includes('event:"mousedown",toggle:!l,ignoreMouse:l,stickIfOpen:!1})'),
    'Base UI submenu trigger must wire mouseOnly hover + touch mousedown click'
  );

  // 1d. Model Picker effortGroup (Google Account + grouped BYOK ::effort=), Orchestrator, and PK selection
  assert.ok(
    mainCode.includes('"data-testid":"model-selector-effort-group-row",\n"data-model-base":u.effortGroup.base'),
    'SZd effortGroup must render model-selector-effort-group-row'
  );
  assert.ok(
    mainCode.includes('"data-testid":"model-selector-effort-group","data-model-base":u.effortGroup.base'),
    'SZd effortGroup must render model-selector-effort-group label'
  );
  assert.ok(
    mainCode.includes('"data-testid":"model-selector-orchestrator","data-model-label":"Orchestrator"'),
    'SZd orchestrator must render model-selector-orchestrator'
  );
  assert.ok(
    mainCode.includes('^(agy-byok::.+?)::effort=(none|minimal|low|medium|high|xhigh|max)$'),
    'BYOK ::effort= grouping must feed into the effortGroup index'
  );
  assert.ok(
    mainCode.includes('={fallbackAxisSide:"end"}'),
    'Desktop submenu LK positioner must flip/shift within viewport bounds'
  );
}

// =========================================================================
// Lightweight DOM + full event capture/bubble + fake clock harness
// =========================================================================
function createFakeClock() {
  let now = 10000;
  let nextId = 1;
  const timers = new Map();

  function FakeDate(...args) {
    if (!(this instanceof FakeDate)) return new Date(now).toString();
    return args.length === 0 ? new Date(now) : new Date(...args);
  }
  FakeDate.now = () => now;
  FakeDate.UTC = Date.UTC;
  FakeDate.parse = Date.parse;
  FakeDate.prototype = Date.prototype;

  function setTimeoutFn(fn, delay) {
    const id = nextId++;
    timers.set(id, { id, fn, runAt: now + Math.max(0, Number(delay) || 0) });
    return id;
  }

  function clearTimeoutFn(id) {
    timers.delete(id);
  }

  function advance(ms) {
    const target = now + Math.max(0, Number(ms) || 0);
    while (true) {
      let next = null;
      for (const t of timers.values()) {
        if (t.runAt <= target && (!next || t.runAt < next.runAt || (t.runAt === next.runAt && t.id < next.id))) {
          next = t;
        }
      }
      if (!next) break;
      timers.delete(next.id);
      now = next.runAt;
      next.fn();
    }
    now = target;
  }

  return {
    get now() { return now; },
    Date: FakeDate,
    setTimeout: setTimeoutFn,
    clearTimeout: clearTimeoutFn,
    advance,
  };
}

function createEvent(type, init = {}) {
  const ev = {
    type,
    bubbles: init.bubbles !== false,
    cancelable: init.cancelable !== false,
    composed: !!init.composed,
    button: typeof init.button === 'number' ? init.button : 0,
    buttons: typeof init.buttons === 'number' ? init.buttons : 0,
    clientX: typeof init.clientX === 'number' ? init.clientX : 0,
    clientY: typeof init.clientY === 'number' ? init.clientY : 0,
    movementX: typeof init.movementX === 'number' ? init.movementX : 0,
    movementY: typeof init.movementY === 'number' ? init.movementY : 0,
    pointerType: init.pointerType !== undefined ? init.pointerType : '',
    pointerId: typeof init.pointerId === 'number' ? init.pointerId : 1,
    isPrimary: init.isPrimary !== false,
    key: init.key || '',
    code: init.code || '',
    keyCode: init.keyCode || 0,
    which: init.which || 0,
    touches: init.touches || null,
    changedTouches: init.changedTouches || null,
    target: null,
    currentTarget: null,
    defaultPrevented: false,
    propagationStopped: false,
    immediatePropagationStopped: false,
    preventDefault() { this.defaultPrevented = true; },
    stopPropagation() { this.propagationStopped = true; },
    stopImmediatePropagation() {
      this.propagationStopped = true;
      this.immediatePropagationStopped = true;
    },
  };
  return ev;
}

function createDomHarness() {
  const mutationQueue = [];
  const activeObservers = [];
  const docListeners = [];

  function matchSingleSelector(el, rawSel) {
    if (!el || el.nodeType !== 1) return false;
    const s = rawSel.trim();
    if (!s) return false;
    let rest = s;
    const tagMatch = rest.match(/^[a-zA-Z][a-zA-Z0-9-]*/);
    if (tagMatch) {
      if (el.tagName !== tagMatch[0].toUpperCase()) return false;
      rest = rest.slice(tagMatch[0].length);
    }
    while (rest.length > 0) {
      if (rest[0] === '#') {
        const m = rest.match(/^#([a-zA-Z0-9_-]+)/);
        if (!m || el.id !== m[1]) return false;
        rest = rest.slice(m[0].length);
      } else if (rest[0] === '.') {
        const m = rest.match(/^\.([a-zA-Z0-9_-]+)/);
        if (!m) return false;
        if (!String(el.className || '').split(/\s+/).includes(m[1])) return false;
        rest = rest.slice(m[0].length);
      } else if (rest[0] === '[') {
        const close = rest.indexOf(']');
        if (close === -1) return false;
        const inner = rest.slice(1, close);
        rest = rest.slice(close + 1);
        const attrMatch = inner.match(/^([a-zA-Z0-9_-]+)(?:(\*=|\^=|=)["']([^"']*)["'])?$/);
        if (!attrMatch) return false;
        const [, attrName, op, val] = attrMatch;
        const actual = attrName === 'class' ? (el.className || '') : attrName === 'id' ? (el.id || '') : el.getAttribute(attrName);
        if (!op) {
          if (actual === null || actual === undefined) return false;
        } else if (op === '=') {
          if (actual !== val) return false;
        } else if (op === '*=') {
          if (actual == null || String(actual).indexOf(val) === -1) return false;
        } else if (op === '^=') {
          if (actual == null || String(actual).indexOf(val) !== 0) return false;
        }
      } else {
        return false;
      }
    }
    return true;
  }

  function matchSelectorList(el, list) {
    return String(list || '').split(',').some((part) => matchSingleSelector(el, part));
  }

  function emitChildListMutation(target, addedNodes, removedNodes) {
    mutationQueue.push({ type: 'childList', target, addedNodes, removedNodes });
  }

  function flushMutations() {
    if (!mutationQueue.length) return;
    const batch = mutationQueue.splice(0, mutationQueue.length);
    for (const obs of activeObservers) {
      if (!obs.root) continue;
      const relevant = batch.filter((r) => obs.root === r.target || obs.root.contains(r.target));
      if (relevant.length) obs.cb(relevant, obs);
    }
  }

  class MiniElement {
    constructor(tagName) {
      this.nodeType = 1;
      this.tagName = String(tagName || 'div').toUpperCase();
      this.id = '';
      this.className = '';
      this.attributes = Object.create(null);
      this.style = { setProperty() {} };
      this.childNodes = [];
      this.parentNode = null;
      this.parentElement = null;
      this.disabled = false;
      this._listeners = [];
      this.focused = false;
    }
    get children() { return this.childNodes.filter((n) => n.nodeType === 1); }
    get childElementCount() { return this.children.length; }
    get isConnected() {
      let cur = this;
      while (cur) {
        if (cur === doc.documentElement || cur === doc.body) return true;
        cur = cur.parentNode;
      }
      return false;
    }
    setAttribute(name, val) {
      const s = String(val);
      this.attributes[name] = s;
      if (name === 'id') this.id = s;
      if (name === 'class') this.className = s;
      if (name === 'disabled') this.disabled = true;
    }
    getAttribute(name) {
      if (name === 'id' && this.id) return this.id;
      if (name === 'class' && this.className) return this.className;
      return Object.prototype.hasOwnProperty.call(this.attributes, name) ? this.attributes[name] : null;
    }
    hasAttribute(name) {
      return this.getAttribute(name) !== null;
    }
    removeAttribute(name) {
      delete this.attributes[name];
      if (name === 'disabled') this.disabled = false;
    }
    appendChild(child) {
      if (child.parentNode) child.parentNode.removeChild(child);
      child.parentNode = this;
      child.parentElement = this;
      this.childNodes.push(child);
      emitChildListMutation(this, [child], []);
      return child;
    }
    removeChild(child) {
      const idx = this.childNodes.indexOf(child);
      if (idx === -1) return child;
      this.childNodes.splice(idx, 1);
      child.parentNode = null;
      child.parentElement = null;
      emitChildListMutation(this, [], [child]);
      return child;
    }
    contains(other) {
      let cur = other;
      while (cur) {
        if (cur === this) return true;
        cur = cur.parentNode;
      }
      return false;
    }
    matches(sel) {
      return matchSelectorList(this, sel);
    }
    closest(sel) {
      let cur = this;
      while (cur && cur.nodeType === 1) {
        if (matchSelectorList(cur, sel)) return cur;
        cur = cur.parentElement;
      }
      return null;
    }
    querySelectorAll(sel) {
      const out = [];
      (function walk(node) {
        for (const c of node.childNodes) {
          if (c.nodeType === 1) {
            if (matchSelectorList(c, sel)) out.push(c);
            walk(c);
          }
        }
      })(this);
      return out;
    }
    querySelector(sel) {
      return this.querySelectorAll(sel)[0] || null;
    }
    getBoundingClientRect() {
      return { left: 10, top: 20, width: 280, height: 44, right: 290, bottom: 64 };
    }
    focus() {
      this.focused = true;
      doc.activeElement = this;
    }
    addEventListener(type, fn, opts) {
      const capture = typeof opts === 'boolean' ? opts : !!(opts && opts.capture);
      this._listeners.push({ type, fn, capture });
    }
    removeEventListener(type, fn, opts) {
      const capture = typeof opts === 'boolean' ? opts : !!(opts && opts.capture);
      this._listeners = this._listeners.filter((l) => !(l.type === type && l.fn === fn && l.capture === capture));
    }
    dispatchEvent(ev) {
      ev.target = this;
      const path = [];
      let cur = this;
      while (cur) {
        path.push(cur);
        cur = cur.parentElement;
      }
      // Capture phase: root -> target
      for (let i = path.length - 1; i >= 0; i--) {
        const node = path[i];
        ev.currentTarget = node;
        for (const l of node._listeners.slice()) {
          if (l.type === ev.type && l.capture) {
            l.fn.call(node, ev);
            if (ev.immediatePropagationStopped) return !ev.defaultPrevented;
          }
        }
        if (ev.propagationStopped) return !ev.defaultPrevented;
      }
      // Bubble phase: target -> root (only if bubbles, or target itself)
      const endIdx = ev.bubbles ? path.length : 1;
      for (let i = 0; i < endIdx; i++) {
        const node = path[i];
        ev.currentTarget = node;
        for (const l of node._listeners.slice()) {
          if (l.type === ev.type && !l.capture) {
            l.fn.call(node, ev);
            if (ev.immediatePropagationStopped) return !ev.defaultPrevented;
          }
        }
        if (ev.propagationStopped) return !ev.defaultPrevented;
      }
      return !ev.defaultPrevented;
    }
  }

  const html = new MiniElement('html');
  const head = new MiniElement('head');
  const body = new MiniElement('body');
  const root = new MiniElement('div');
  root.setAttribute('id', 'root');
  html.appendChild(head);
  html.appendChild(body);
  body.appendChild(root);
  mutationQueue.length = 0;

  const doc = {
    readyState: 'complete',
    visibilityState: 'visible',
    documentElement: html,
    head,
    body,
    activeElement: null,
    createElement: (tag) => new MiniElement(tag),
    querySelector: (sel) => html.querySelector(sel),
    querySelectorAll: (sel) => html.querySelectorAll(sel),
    addEventListener: (type, fn, opts) => {
      const capture = typeof opts === 'boolean' ? opts : !!(opts && opts.capture);
      docListeners.push({ type, fn, capture });
    },
    removeEventListener: () => {},
  };

  class MockMutationObserver {
    constructor(cb) {
      this.cb = cb;
      this.root = null;
      activeObservers.push(this);
    }
    observe(target) { this.root = target; }
    disconnect() { this.root = null; }
  }

  return { doc, body, root, flushMutations, MockMutationObserver };
}

function bootEnv({ maxTouchPoints = 5 } = {}) {
  const clock = createFakeClock();
  const dom = createDomHarness();
  const win = {
    document: dom.doc,
    navigator: { maxTouchPoints },
    innerWidth: 412,
    innerHeight: 915,
    ontouchstart: null,
    matchMedia: (q) => ({ matches: q.includes('coarse'), addEventListener() {}, removeEventListener() {} }),
    addEventListener() {},
    removeEventListener() {},
    setTimeout: clock.setTimeout,
    clearTimeout: clock.clearTimeout,
    MutationObserver: dom.MockMutationObserver,
    PointerEvent: function PointerEvent(type, init) { return createEvent(type, init); },
    MouseEvent: function MouseEvent(type, init) { return createEvent(type, init); },
    KeyboardEvent: function KeyboardEvent(type, init) { return createEvent(type, init); },
  };
  win.window = win;

  const ctx = {
    window: win,
    document: dom.doc,
    navigator: win.navigator,
    console: { log() {}, warn() {}, error() {} },
    Date: clock.Date,
    setTimeout: clock.setTimeout,
    clearTimeout: clock.clearTimeout,
    MutationObserver: dom.MockMutationObserver,
    PointerEvent: win.PointerEvent,
    MouseEvent: win.MouseEvent,
    KeyboardEvent: win.KeyboardEvent,
  };
  vm.createContext(ctx);
  vm.runInContext(webOptCode, ctx);
  vm.runInContext(touchCode, ctx);
  return { win, dom, clock, sched: win.__agDomScheduler, touch: win.__agTouchModelMenu };
}

// =========================================================================
// TEST 2: Mobile Bottom Sheet (Pixel 8a portrait — exact reproduction!)
// =========================================================================
{
  const { dom, clock, sched, touch } = bootEnv({ maxTouchPoints: 5 });

  // Build exact v2.39.0 GK -> OK -> fGb -> xPd mobile bottom-sheet DOM
  const sheet = dom.doc.createElement('div');
  sheet.setAttribute('data-testid', 'bottom-sheet');
  sheet.setAttribute('data-bottom-sheet-popup', '');
  const panel = dom.doc.createElement('div');
  panel.setAttribute('data-testid', 'model-selector-panel');
  sheet.appendChild(panel);

  const pushedIds = [];
  let selectedModel = 'qwen4-35b-a3b-abliterated-effort-high';
  let sheetOpen = true;

  function addMobileEffortRow(baseName, effortLabel, id) {
    const btn = dom.doc.createElement('button');
    btn.setAttribute('type', 'button');
    btn.setAttribute('data-testid', 'model-selector-effort-group-row');
    btn.setAttribute('data-model-base', baseName);
    btn.addEventListener('click', () => {
      pushedIds.push(id);
      // Simulate OK portal rendering effort options inside bottom sheet
      const opt = dom.doc.createElement('button');
      opt.setAttribute('type', 'button');
      const optSpan = dom.doc.createElement('span');
      optSpan.setAttribute('data-testid', 'model-selector-effort-option');
      optSpan.setAttribute('data-effort', 'high');
      opt.appendChild(optSpan);
      opt.addEventListener('click', () => {
        selectedModel = `${baseName} High`;
        sheetOpen = false;
      });
      sheet.appendChild(opt);
    });
    const innerSpan = dom.doc.createElement('span');
    innerSpan.className = 'flex min-w-0 flex-1 items-center gap-1.5 truncate';
    const labelSpan = dom.doc.createElement('span');
    labelSpan.setAttribute('data-testid', 'model-selector-effort-group');
    labelSpan.setAttribute('data-model-base', baseName);
    innerSpan.appendChild(labelSpan);
    const effSpan = dom.doc.createElement('span');
    effSpan.className = 'shrink-0 opacity-70 text-sm';
    innerSpan.appendChild(effSpan);
    btn.appendChild(innerSpan);
    panel.appendChild(btn);
    return { btn, innerSpan, labelSpan };
  }

  const neon = addMobileEffortRow('Gemini 4 Neon', 'Medium', 'submenu-neon');
  const carbon = addMobileEffortRow('Gemini 4 Carbon', 'Medium', 'submenu-carbon');
  const opus = addMobileEffortRow('Claude Opus 5.5', 'Medium', 'submenu-opus');
  const byokGrouped = addMobileEffortRow('Qwen 4 35B', 'High', 'submenu-byok-qwen');

  // Orchestrator row in mobile bottom sheet
  const orchBtn = dom.doc.createElement('button');
  orchBtn.setAttribute('type', 'button');
  orchBtn.setAttribute('data-testid', 'model-selector-orchestrator');
  orchBtn.setAttribute('data-model-label', 'Orchestrator');
  orchBtn.addEventListener('click', () => { pushedIds.push('submenu-orchestrator'); });
  const orchInner = dom.doc.createElement('span');
  orchInner.className = 'flex min-w-0 flex-1 items-center gap-1.5 truncate';
  orchBtn.appendChild(orchInner);
  panel.appendChild(orchBtn);

  // Mount bottom sheet into document.body (outside #root, just like Base UI dtb portal!)
  const dispatchesBefore = sched.getStats().dispatches;
  dom.body.appendChild(sheet);
  dom.flushMutations();
  clock.advance(120);

  assert.strictEqual(sched.getStats().dispatches - dispatchesBefore, 1,
    'Mounting Model Picker bottom sheet must wake touch_model_menu once');
  const p = touch.probe();
  assert.strictEqual(p.rows, 0, 'Mobile bottom-sheet rows must NOT be registered for desktop interception');
  assert.strictEqual(p.groups, 4, 'All 4 effort groups (3 Google + 1 BYOK) must be counted in probe().groups');
  assert.strictEqual(p.nativeMobileRows, 5, 'All 5 native mobile submenu buttons must be tracked in nativeMobileRows');

  // Verify NO blocking listeners were attached to either <button> or inner <span>!
  for (const row of [neon, carbon, opus, byokGrouped]) {
    assert.strictEqual(row.btn.__agTouchManaged, undefined, 'Mobile <button> must not be hijacked');
    assert.strictEqual(row.innerSpan.__agTouchManaged, undefined, 'Inner label <span> inside mobile <button> must NEVER be hijacked');
  }
  assert.strictEqual(orchBtn.__agTouchManaged, undefined);

  // Simulate user tapping directly on the inner label <span> of Gemini 4 Neon (exact pixel tap!)
  const pd = createEvent('pointerdown', { pointerType: 'touch', clientX: 120, clientY: 200 });
  const md = createEvent('mousedown', { clientX: 120, clientY: 200 });
  const clk = createEvent('click', { pointerType: 'touch', clientX: 120, clientY: 200 });
  neon.labelSpan.dispatchEvent(pd);
  neon.labelSpan.dispatchEvent(md);
  neon.labelSpan.dispatchEvent(clk);

  assert.strictEqual(pd.defaultPrevented, false, 'pointerdown on mobile effort row must NOT be prevented');
  assert.strictEqual(clk.defaultPrevented, false, 'click on mobile effort row must NOT be prevented');
  assert.strictEqual(clk.propagationStopped, false, 'click on mobile effort row must bubble to <button>');
  assert.deepStrictEqual(pushedIds, ['submenu-neon'], 'Tapping Gemini 4 Neon must invoke native h.push(n.id)');

  // Now tap the rendered effort option and verify model switches & sheet closes
  const effortOpt = sheet.querySelector('[data-testid="model-selector-effort-option"]');
  assert.ok(effortOpt, 'Effort option must mount in bottom sheet after tap');
  effortOpt.dispatchEvent(createEvent('click', { pointerType: 'touch' }));
  assert.strictEqual(selectedModel, 'Gemini 4 Neon High');
  assert.strictEqual(sheetOpen, false);

  // Also verify Claude Opus 5.5, BYOK ::effort= grouped row, and Orchestrator taps all reach native onClick
  opus.labelSpan.dispatchEvent(createEvent('click', { pointerType: 'touch' }));
  byokGrouped.labelSpan.dispatchEvent(createEvent('click', { pointerType: 'touch' }));
  orchInner.dispatchEvent(createEvent('click', { pointerType: 'touch' }));
  assert.deepStrictEqual(pushedIds, ['submenu-neon', 'submenu-opus', 'submenu-byok-qwen', 'submenu-orchestrator']);
  assert.strictEqual(touch.probe().opens, 0, 'Native mobile bottom-sheet taps must never invoke synthetic desktop openSubmenu');

  // Defense-in-depth: even a <button> effort row WITHOUT [data-bottom-sheet-popup] must NEVER be hijacked!
  const looseBtn = dom.doc.createElement('button');
  looseBtn.setAttribute('type', 'button');
  looseBtn.setAttribute('data-testid', 'model-selector-effort-group-row');
  const looseWrap = dom.doc.createElement('span');
  const looseLabel = dom.doc.createElement('span');
  looseLabel.setAttribute('data-testid', 'model-selector-effort-group');
  looseWrap.appendChild(looseLabel);
  looseBtn.appendChild(looseWrap);
  let looseClicks = 0;
  looseBtn.addEventListener('click', () => { looseClicks++; });
  dom.body.appendChild(looseBtn);
  dom.flushMutations();
  clock.advance(120);
  looseLabel.dispatchEvent(createEvent('click', { pointerType: 'touch' }));
  assert.strictEqual(looseClicks, 1, 'Native <button> without role="menuitem" must never fall back to parentElement interception');
  assert.strictEqual(looseWrap.__agTouchManaged, undefined);
}

// =========================================================================
// TEST 3: Desktop Base UI Popup (KK.isMobile === false, e.g., tablet/landscape)
// =========================================================================
{
  const { dom, clock, sched, touch } = bootEnv({ maxTouchPoints: 5 });

  const popup = dom.doc.createElement('div');
  popup.setAttribute('role', 'menu');
  const panel = dom.doc.createElement('div');
  panel.setAttribute('data-testid', 'model-selector-panel');
  popup.appendChild(panel);

  function createDesktopArbRow({ testId, modelBase, withEffortSpan = true, autoOpenOnTouchMousedown = true, disabled = false }) {
    const row = dom.doc.createElement('div');
    row.setAttribute('role', 'menuitem');
    row.setAttribute('aria-haspopup', 'menu');
    row.setAttribute('aria-expanded', 'false');
    row.setAttribute('data-testid', testId);
    if (modelBase) row.setAttribute('data-model-base', modelBase);
    if (disabled) row.setAttribute('aria-disabled', 'true');

    if (withEffortSpan) {
      const span = dom.doc.createElement('span');
      span.setAttribute('data-testid', 'model-selector-effort-group');
      span.setAttribute('data-model-base', modelBase);
      row.appendChild(span);
    }

    // Simulate real Base UI arb + JF + XK handlers!
    const state = {
      pointerType: '',
      xkTouch: false,
      desktopClicks: 0,
      jfOpens: 0,
      hoverPointerTypes: [],
      arrowRights: 0,
    };
    row.addEventListener('pointerdown', (e) => {
      state.pointerType = e.pointerType;
      state.xkTouch = e.pointerType === 'touch';
    });
    row.addEventListener('mousedown', (e) => {
      if (disabled) return;
      // JF: ignoreMouse=true -> opens when pointerType === 'touch'
      if (state.pointerType === 'touch' && (autoOpenOnTouchMousedown || e.__agTouchSynthetic)) {
        state.jfOpens++;
        row.setAttribute('aria-expanded', 'true');
      }
    });
    row.addEventListener('click', () => {
      const wasTouch = state.xkTouch;
      state.xkTouch = false;
      if (!wasTouch && !disabled) state.desktopClicks++;
    });
    row.addEventListener('pointerenter', (e) => {
      state.hoverPointerTypes.push(e.pointerType);
    });
    row.addEventListener('keydown', (e) => {
      if (e.key === 'ArrowRight') state.arrowRights++;
    });

    panel.appendChild(row);
    return { row, state };
  }

  const rowA = createDesktopArbRow({ testId: 'model-selector-effort-group-row', modelBase: 'Gemini 4 Neon', autoOpenOnTouchMousedown: true });
  const rowB = createDesktopArbRow({ testId: 'model-selector-effort-group-row', modelBase: 'Claude Opus 5.5', autoOpenOnTouchMousedown: false });
  const rowNoJf = createDesktopArbRow({ testId: 'model-selector-effort-group-row', modelBase: 'BYOK DeepSeek', autoOpenOnTouchMousedown: false });
  // Make rowNoJf NOT open on synthetic JF press either, to verify mouse-typed hover + ArrowRight retry!
  rowNoJf.row._listeners = rowNoJf.row._listeners.filter((l) => l.type !== 'mousedown');
  const rowDisabled = createDesktopArbRow({ testId: 'model-selector-effort-group-row', modelBase: 'Locked Model', disabled: true });
  const rowOrch = createDesktopArbRow({ testId: 'model-selector-orchestrator', withEffortSpan: false, autoOpenOnTouchMousedown: true });

  dom.body.appendChild(popup);
  dom.flushMutations();
  clock.advance(120);

  assert.strictEqual(rowA.row.__agTouchManaged, true);
  assert.strictEqual(rowA.row.__agTouchMode, 'baseui-fallback');
  assert.strictEqual(rowOrch.row.__agTouchManaged, true);
  assert.strictEqual(touch.probe().rows, 5);

  // 3a. Desktop mouse click on hybrid touch device MUST pass through unblocked to onDesktopClick!
  rowA.row.dispatchEvent(createEvent('pointerdown', { pointerType: 'mouse' }));
  rowA.row.dispatchEvent(createEvent('mousedown', {}));
  rowA.row.dispatchEvent(createEvent('click', { pointerType: 'mouse' }));
  clock.advance(300);
  assert.strictEqual(rowA.state.desktopClicks, 1, 'Mouse click on desktop Base UI row must trigger onDesktopClick');
  assert.strictEqual(rowA.state.jfOpens, 0, 'Mouse click must not trigger touch JF open');
  assert.strictEqual(touch.probe().opens, 0, 'Mouse click must never trigger touch fallback');

  // 3b. Native touch tap on Base UI arb works UNBLOCKED and does not double-fire synthetic fallback!
  rowA.row.dispatchEvent(createEvent('pointerdown', { pointerType: 'touch', clientX: 50, clientY: 50 }));
  rowA.row.dispatchEvent(createEvent('mousedown', { clientX: 50, clientY: 50 }));
  rowA.row.dispatchEvent(createEvent('pointerup', { pointerType: 'touch', clientX: 50, clientY: 50 }));
  rowA.row.dispatchEvent(createEvent('click', { pointerType: 'touch', clientX: 50, clientY: 50 }));
  assert.strictEqual(rowA.state.jfOpens, 1, 'Native touch tap must reach Base UI JF mousedown unblocked');
  assert.strictEqual(rowA.state.desktopClicks, 1, 'XK must suppress onDesktopClick on touch');
  assert.strictEqual(rowA.row.getAttribute('aria-expanded'), 'true');
  clock.advance(300);
  assert.strictEqual(touch.probe().opens, 0, 'When Base UI opens natively, fallback must stay silent');

  // 3c. Touch fallback recovery when WebView drops compatibility mousedown (even while sibling rowA options exist in DOM!)
  const siblingOpt = dom.doc.createElement('span');
  siblingOpt.setAttribute('data-testid', 'model-selector-effort-option');
  dom.body.appendChild(siblingOpt);
  rowB.row.dispatchEvent(createEvent('pointerdown', { pointerType: 'touch', clientX: 50, clientY: 100 }));
  rowB.row.dispatchEvent(createEvent('pointerup', { pointerType: 'touch', clientX: 50, clientY: 100 }));
  // Note: no mousedown fired!
  assert.strictEqual(rowB.row.getAttribute('aria-expanded'), 'false');
  clock.advance(100);
  assert.strictEqual(rowB.state.jfOpens, 1, 'Fallback must dispatch synthetic pointerdown(touch)+mousedown to trigger JF');
  assert.strictEqual(rowB.row.getAttribute('aria-expanded'), 'true', 'Row B must open even when sibling options exist');
  assert.strictEqual(touch.probe().opens, 1);

  // 3d. Secondary fallback retry must use mouse-typed pointerType ('mouse', NOT 'touch'!) + ArrowRight
  clock.advance(400); // past reopenGuardMs
  rowNoJf.row.dispatchEvent(createEvent('pointerdown', { pointerType: 'touch', clientX: 50, clientY: 150 }));
  rowNoJf.row.dispatchEvent(createEvent('pointerup', { pointerType: 'touch', clientX: 50, clientY: 150 }));
  clock.advance(350);
  assert.ok(rowNoJf.state.hoverPointerTypes.includes('mouse'),
    'Hover fallback must use pointerType="mouse" so Base UI cob(mouseOnly:true) accepts it');
  assert.ok(!rowNoJf.state.hoverPointerTypes.includes('touch'),
    'Hover fallback must NEVER send pointerType="touch" to cob(mouseOnly:true)');
  assert.ok(rowNoJf.state.arrowRights >= 1, 'Retry fallback must dispatch ArrowRight');

  // 3e. Touch scroll/drag (dy > 12px) must NOT trigger fallback
  clock.advance(400);
  const opensBeforeDrag = touch.probe().opens;
  rowNoJf.row.dispatchEvent(createEvent('pointerdown', { pointerType: 'touch', clientX: 50, clientY: 150 }));
  rowNoJf.row.dispatchEvent(createEvent('pointerup', { pointerType: 'touch', clientX: 50, clientY: 200 }));
  clock.advance(300);
  assert.strictEqual(touch.probe().opens, opensBeforeDrag, 'Touch scroll gesture must not open submenu');

  // 3f. Disabled row must never trigger fallback
  rowDisabled.row.dispatchEvent(createEvent('pointerdown', { pointerType: 'touch', clientX: 50, clientY: 220 }));
  rowDisabled.row.dispatchEvent(createEvent('pointerup', { pointerType: 'touch', clientX: 50, clientY: 220 }));
  clock.advance(300);
  assert.strictEqual(touch.probe().opens, opensBeforeDrag, 'Disabled row must never open submenu');

  // 3g. Standalone portaled Orchestrator submenu with nested effort-family row wakes ONLY touch_model_menu
  const orchSub = dom.doc.createElement('div');
  orchSub.setAttribute('role', 'menu');
  const orchFam = dom.doc.createElement('div');
  orchFam.setAttribute('role', 'menuitem');
  orchFam.setAttribute('aria-haspopup', 'menu');
  orchFam.setAttribute('aria-expanded', 'false');
  orchFam.setAttribute('data-testid', 'orchestrator-picker-row');
  orchFam.setAttribute('data-model-base', 'Gemini 4 Neon');
  orchSub.appendChild(orchFam);
  const dBefore = sched.getStats().dispatches;
  dom.body.appendChild(orchSub);
  dom.flushMutations();
  clock.advance(120);
  assert.strictEqual(sched.getStats().dispatches - dBefore, 1,
    'Portaled Orchestrator submenu must wake touch_model_menu via dom-scheduler');
  assert.strictEqual(orchFam.__agTouchManaged, true);
  assert.strictEqual(orchFam.__agTouchMode, 'baseui-fallback');
}

// =========================================================================
// TEST 4: Legacy [role="menuitem"] (no aria-haspopup) — touch-only, mouse untouched
// =========================================================================
{
  const { dom, clock, touch } = bootEnv({ maxTouchPoints: 5 });
  const popper = dom.doc.createElement('div');
  const panel = dom.doc.createElement('div');
  panel.setAttribute('data-testid', 'model-selector-panel');
  const legacyRow = dom.doc.createElement('div');
  legacyRow.setAttribute('role', 'menuitem');
  const legacyLabel = dom.doc.createElement('span');
  legacyLabel.setAttribute('data-testid', 'model-selector-effort-group');
  legacyRow.appendChild(legacyLabel);
  panel.appendChild(legacyRow);
  popper.appendChild(panel);

  let mouseClicks = 0;
  let touchClicksSeenByBubble = 0;
  const hoverPointerTypes = [];
  legacyRow.addEventListener('click', (e) => {
    if (e.pointerType === 'mouse') mouseClicks++;
    if (e.pointerType === 'touch') touchClicksSeenByBubble++;
  });
  legacyRow.addEventListener('pointerenter', (e) => {
    hoverPointerTypes.push(e.pointerType);
  });

  dom.body.appendChild(popper);
  dom.flushMutations();
  clock.advance(120);
  assert.strictEqual(legacyRow.__agTouchManaged, true);
  assert.strictEqual(legacyRow.__agTouchMode, 'legacy-touch');

  // Mouse click passes through untouched
  legacyRow.dispatchEvent(createEvent('pointerdown', { pointerType: 'mouse' }));
  legacyRow.dispatchEvent(createEvent('click', { pointerType: 'mouse' }));
  assert.strictEqual(mouseClicks, 1, 'Legacy menuitem must NOT hijack mouse clicks');

  // Touch tap is intercepted and dispatches mouse-typed hover
  legacyRow.dispatchEvent(createEvent('pointerdown', { pointerType: 'touch' }));
  legacyRow.dispatchEvent(createEvent('click', { pointerType: 'touch' }));
  assert.strictEqual(touchClicksSeenByBubble, 0, 'Legacy menuitem intercepts touch select-default');
  assert.ok(hoverPointerTypes.includes('mouse'), 'Legacy hover sequence must use pointerType="mouse"');
  assert.strictEqual(touch.probe().opens, 1);
}

// =========================================================================
// TEST 5: Chat streaming dormancy (0 touch_model_menu dispatches during streaming)
// =========================================================================
{
  const { dom, clock, sched } = bootEnv({ maxTouchPoints: 5 });
  const conv = dom.doc.createElement('div');
  conv.setAttribute('data-testid', 'conversation-view');
  const resp = dom.doc.createElement('div');
  resp.setAttribute('data-testid', 'agent-response');
  conv.appendChild(resp);
  dom.root.appendChild(conv);
  dom.flushMutations();
  clock.advance(200);

  const dispatchesBefore = sched.getStats().dispatches;
  for (let i = 0; i < 40; i++) {
    const tok = dom.doc.createElement('span');
    resp.appendChild(tok);
    dom.flushMutations();
  }
  clock.advance(500);
  assert.strictEqual(sched.getStats().dispatches, dispatchesBefore,
    'Active chat streaming must produce 0 model-picker/dom-scheduler dispatches');
}

// =========================================================================
// TEST 6 (M18): Tapping an already-open Base UI submenu closes it cleanly
// (never snaps back open) and user pointer/close cancels pending open retries
// =========================================================================
{
  const { dom, clock, touch } = bootEnv({ maxTouchPoints: 5 });
  const panel = dom.doc.createElement('div');
  panel.setAttribute('data-testid', 'model-selector-panel');
  const rowA = dom.doc.createElement('div');
  rowA.setAttribute('role', 'menuitem');
  rowA.setAttribute('aria-haspopup', 'menu');
  rowA.setAttribute('aria-expanded', 'true');
  rowA.setAttribute('data-popup-open', '');
  rowA.setAttribute('data-testid', 'model-selector-effort-group');
  const rowB = dom.doc.createElement('div');
  rowB.setAttribute('role', 'menuitem');
  rowB.setAttribute('aria-haspopup', 'menu');
  rowB.setAttribute('aria-expanded', 'false');
  rowB.setAttribute('data-testid', 'model-selector-orchestrator');
  panel.appendChild(rowA);
  panel.appendChild(rowB);
  dom.body.appendChild(panel);
  dom.flushMutations();
  clock.advance(120);

  assert.strictEqual(rowA.__agTouchMode, 'baseui-fallback');
  const opensBefore = touch.probe().opens;

  // 6a. Tap already-open Base UI rowA: native closes it during gesture, then pointerup/touchend/click fire
  rowA.dispatchEvent(createEvent('pointerdown', { pointerType: 'touch', clientX: 100, clientY: 40 }));
  rowA.dispatchEvent(createEvent('touchstart', { touches: [{ clientX: 100, clientY: 40 }] }));
  rowA.setAttribute('aria-expanded', 'false');
  rowA.removeAttribute('data-popup-open');
  rowA.dispatchEvent(createEvent('pointerup', { pointerType: 'touch', clientX: 100, clientY: 40 }));
  rowA.dispatchEvent(createEvent('touchend', { changedTouches: [{ clientX: 100, clientY: 40 }] }));
  rowA.dispatchEvent(createEvent('click', { pointerType: 'touch', clientX: 100, clientY: 40 }));
  clock.advance(350);
  assert.strictEqual(touch.probe().opens, opensBefore,
    'M18: tapping an already-open Base UI submenu trigger must NOT arm fallback to re-open it');

  // 6b. Trigger openSubmenu fallback on rowB, then user taps elsewhere within 50ms -> 90ms/220ms retries cancelled
  let arrowRightCount = 0;
  rowB.addEventListener('keydown', (e) => {
    if (e.key === 'ArrowRight') arrowRightCount++;
  });
  rowB.dispatchEvent(createEvent('pointerdown', { pointerType: 'touch', clientX: 100, clientY: 90 }));
  rowB.dispatchEvent(createEvent('pointerup', { pointerType: 'touch', clientX: 100, clientY: 90 }));
  clock.advance(100); // triggers fallback -> openSubmenu(rowB) which schedules 90ms/220ms retries
  assert.strictEqual(touch.probe().opens, opensBefore + 1);
  // Before 90ms retry fires, user starts another pointer interaction (tapping rowA)
  clock.advance(40);
  rowA.dispatchEvent(createEvent('pointerdown', { pointerType: 'touch', clientX: 100, clientY: 40 }));
  clock.advance(300);
  assert.strictEqual(arrowRightCount, 0,
    'M18: pending 90ms/220ms openSubmenu retries must be cancelled when another pointer interaction starts');
}

console.log('test_touch_model_menu: ALL TESTS PASSED');
EOF
