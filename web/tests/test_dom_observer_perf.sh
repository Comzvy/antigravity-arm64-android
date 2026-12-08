#!/usr/bin/env bash
# Automated verification for shared MutationObserver scheduler & streaming DOM perf (#4.1a).
set -euo pipefail

WEB_DIR="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"

GEN_OPT="$WEB_DIR/generated/patches/web_optimizations.js"
GEN_TOUCH="$WEB_DIR/generated/patches/touch_model_menu.js"
GEN_AI="$WEB_DIR/generated/patches/ai_models_menu.js"
GEN_GA="$WEB_DIR/generated/patches/google_accounts.js"
GEN_CAT="$WEB_DIR/generated/patches/catalogue.js"
GEN_REM="$WEB_DIR/generated/patches/remote_desktop.js"

if [ ! -f "$GEN_OPT" ] || [ ! -f "$GEN_CAT" ] || [ ! -f "$GEN_TOUCH" ]; then
    bash "$WEB_DIR/build.sh" >/dev/null
fi

for f in "$GEN_OPT" "$GEN_TOUCH" "$GEN_AI" "$GEN_GA" "$GEN_CAT" "$GEN_REM"; do
    [ -s "$f" ] || { echo "Missing generated bundle: $f" >&2; exit 1; }
done

# 1. Verify load order in web/index.html: web_optimizations.js loads BEFORE all 5 injector patches.
opt_line="$(grep -n 'generated/patches/web_optimizations.js' "$WEB_DIR/index.html" | head -n1 | cut -d: -f1)"
for patch in touch_model_menu ai_models_menu google_accounts catalogue remote_desktop; do
    p_line="$(grep -n "generated/patches/${patch}.js" "$WEB_DIR/index.html" | head -n1 | cut -d: -f1)"
    if [ -z "$opt_line" ] || [ -z "$p_line" ] || [ "$opt_line" -ge "$p_line" ]; then
        echo "Load order regression: web_optimizations.js ($opt_line) must load before ${patch}.js ($p_line)" >&2
        exit 1
    fi
done

# 2. Verify full-document querySelectorAll('div, p, span') walks are eliminated from injectors.
for f in "$GEN_CAT" "$GEN_AI" "$GEN_GA" "$GEN_REM" "$GEN_TOUCH"; do
    if grep -Fq "querySelectorAll('div, p, span')" "$f" || grep -Fq 'querySelectorAll("div, p, span")' "$f"; then
        echo "Perf regression: document-wide querySelectorAll('div, p, span') still present in $f" >&2
        exit 1
    fi
done

if ! command -v node >/dev/null 2>&1; then
    echo "dom observer perf test: skipped (node not found)"
    exit 0
fi

for f in "$GEN_OPT" "$GEN_TOUCH" "$GEN_AI" "$GEN_GA" "$GEN_CAT" "$GEN_REM"; do
    node --check "$f"
done

node - "$GEN_OPT" "$GEN_TOUCH" "$GEN_AI" "$GEN_GA" "$GEN_CAT" "$GEN_REM" <<'EOF'
const assert = require('assert');
const fs = require('fs');
const vm = require('vm');

const codes = {
  web_optimizations: fs.readFileSync(process.argv[2], 'utf8'),
  touch_model_menu: fs.readFileSync(process.argv[3], 'utf8'),
  ai_models_menu: fs.readFileSync(process.argv[4], 'utf8'),
  google_accounts: fs.readFileSync(process.argv[5], 'utf8'),
  catalogue: fs.readFileSync(process.argv[6], 'utf8'),
  remote_desktop: fs.readFileSync(process.argv[7], 'utf8'),
};

function createFakeClock(startMs = 50000) {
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
  function setTimeoutFn(fn, ms = 0) {
    const id = nextId++;
    timers.set(id, { fn, due: now + Math.max(0, Number(ms) || 0) });
    return id;
  }
  function clearTimeoutFn(id) {
    timers.delete(id);
  }
  function advance(ms) {
    const target = now + ms;
    while (true) {
      let earliestId = null;
      let earliest = null;
      for (const [id, t] of timers.entries()) {
        if (t.due <= target && (!earliest || t.due < earliest.due)) {
          earliest = t;
          earliestId = id;
        }
      }
      if (!earliest) break;
      now = earliest.due;
      timers.delete(earliestId);
      earliest.fn();
    }
    now = target;
  }
  return {
    get now() { return now; },
    Date: FakeDate,
    setTimeout: setTimeoutFn,
    clearTimeout: clearTimeoutFn,
    timers,
    advance,
  };
}

function createMiniDom({ enableTreeWalker = true } = {}) {
  let qsaCalls = 0;
  let nonLeafTextContentReads = 0;
  const textContentTraps = new Map();
  const docListeners = new Map();
  const mutationQueue = [];
  const activeObservers = [];
  let observerConstructions = 0;

  class MiniText {
    constructor(value) {
      this.nodeType = 3;
      this.nodeValue = String(value);
      this.parentNode = null;
      this.parentElement = null;
    }
    cloneNode() {
      return new MiniText(this.nodeValue);
    }
  }

  function matchSingleSelector(el, rawSel) {
    if (!el || el.nodeType !== 1) return false;
    let s = rawSel.trim();
    if (!s) return false;

    // Support simple descendant combinator ("a b") by checking rightmost then ancestor
    const spaceIdx = s.lastIndexOf(' ');
    if (spaceIdx !== -1) {
      const right = s.slice(spaceIdx + 1).trim();
      const left = s.slice(0, spaceIdx).trim();
      if (!matchSingleSelector(el, right)) return false;
      let p = el.parentElement;
      while (p) {
        if (matchSingleSelector(p, left)) return true;
        p = p.parentElement;
      }
      return false;
    }

    // Parse compound simple selector: tag? (#id | .cls | [attr(=|*=|^=)"val"] | [attr])*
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
        const classes = String(el.className || '').split(/\s+/);
        if (!classes.includes(m[1])) return false;
        rest = rest.slice(m[0].length);
      } else if (rest[0] === '[') {
        const close = rest.indexOf(']');
        if (close === -1) return false;
        const inner = rest.slice(1, close);
        rest = rest.slice(close + 1);
        const attrMatch = inner.match(/^([a-zA-Z0-9_-]+)(?:(\*=|\^=|=)["']([^"']*)["'])?$/);
        if (!attrMatch) return false;
        const [, attrName, op, val] = attrMatch;
        const actual = attrName === 'class'
          ? (el.className || '')
          : attrName === 'id'
            ? (el.id || '')
            : el.getAttribute(attrName);
        if (!op) {
          if (actual === null || actual === undefined) return false;
        } else if (op === '=') {
          if (actual !== val) return false;
        } else if (op === '*=') {
          if (actual === null || actual === undefined || String(actual).indexOf(val) === -1) return false;
        } else if (op === '^=') {
          if (actual === null || actual === undefined || String(actual).indexOf(val) !== 0) return false;
        }
      } else {
        return false;
      }
    }
    return true;
  }

  function matchSelectorList(el, selectorList) {
    const parts = String(selectorList || '').split(',');
    for (let i = 0; i < parts.length; i++) {
      if (matchSingleSelector(el, parts[i])) return true;
    }
    return false;
  }

  function emitChildListMutation(target, addedNodes, removedNodes) {
    const rec = { type: 'childList', target, addedNodes, removedNodes };
    mutationQueue.push(rec);
  }

  function flushMutations() {
    if (mutationQueue.length === 0) return;
    const batch = mutationQueue.splice(0, mutationQueue.length);
    for (const obs of activeObservers) {
      if (!obs.root) continue;
      const relevant = batch.filter((r) => obs.root === r.target || obs.root.contains(r.target));
      if (relevant.length > 0) obs.cb(relevant, obs);
    }
  }

  class MiniElement {
    constructor(tagName) {
      this.nodeType = 1;
      this.tagName = String(tagName || 'div').toUpperCase();
      this.id = '';
      this._className = '';
      this.attributes = Object.create(null);
      this.style = {};
      this.childNodes = [];
      this.parentNode = null;
      this.parentElement = null;
      this.listeners = Object.create(null);
      this.isContentEditable = false;
      const self = this;
      this.classList = {
        add(...cls) {
          const cur = self._className ? self._className.split(/\s+/).filter(Boolean) : [];
          for (const c of cls) if (!cur.includes(c)) cur.push(c);
          self._className = cur.join(' ');
        },
        remove(...cls) {
          const cur = self._className ? self._className.split(/\s+/).filter(Boolean) : [];
          self._className = cur.filter((c) => !cls.includes(c)).join(' ');
        },
        contains(c) {
          return self._className.split(/\s+/).includes(c);
        },
      };
    }
    get className() { return this._className; }
    set className(v) { this._className = String(v || ''); }
    get children() { return this.childNodes.filter((n) => n.nodeType === 1); }
    get childElementCount() { return this.children.length; }
    get firstChild() { return this.childNodes[0] || null; }
    get nextSibling() {
      if (!this.parentNode) return null;
      const idx = this.parentNode.childNodes.indexOf(this);
      return idx !== -1 ? (this.parentNode.childNodes[idx + 1] || null) : null;
    }
    get nextElementSibling() {
      if (!this.parentNode) return null;
      const idx = this.parentNode.childNodes.indexOf(this);
      if (idx === -1) return null;
      for (let i = idx + 1; i < this.parentNode.childNodes.length; i++) {
        if (this.parentNode.childNodes[i].nodeType === 1) return this.parentNode.childNodes[i];
      }
      return null;
    }
    get isConnected() {
      let cur = this;
      while (cur) {
        if (cur === documentElement) return true;
        cur = cur.parentNode;
      }
      return false;
    }
    get textContent() {
      if (this.childElementCount > 0) {
        nonLeafTextContentReads++;
        if (textContentTraps.has(this)) {
          textContentTraps.set(this, textContentTraps.get(this) + 1);
        }
      }
      return this.childNodes.map((n) => (n.nodeType === 3 ? n.nodeValue : n.textContent)).join('');
    }
    set textContent(v) {
      const removed = this.childNodes.slice();
      for (const r of removed) { r.parentNode = null; r.parentElement = null; }
      this.childNodes = [];
      const added = [];
      if (v !== '' && v !== null && v !== undefined) {
        const tn = new MiniText(String(v));
        tn.parentNode = this;
        tn.parentElement = this;
        this.childNodes.push(tn);
        added.push(tn);
      }
      if (this.isConnected) emitChildListMutation(this, added, removed);
    }
    set innerHTML(v) {
      const removed = this.childNodes.slice();
      for (const r of removed) { r.parentNode = null; r.parentElement = null; }
      this.childNodes = [];
      if (v) {
        const tn = new MiniText(String(v));
        tn.parentNode = this;
        tn.parentElement = this;
        this.childNodes.push(tn);
      }
      if (this.isConnected) emitChildListMutation(this, this.childNodes.slice(), removed);
    }
    setAttribute(k, v) {
      const val = String(v);
      if (k === 'id') this.id = val;
      else if (k === 'class') this._className = val;
      else if (k === 'contenteditable') this.isContentEditable = val === 'true' || val === '';
      this.attributes[k] = val;
    }
    getAttribute(k) {
      if (k === 'id') return this.id || null;
      if (k === 'class') return this._className || null;
      return Object.prototype.hasOwnProperty.call(this.attributes, k) ? this.attributes[k] : null;
    }
    hasAttribute(k) {
      return this.getAttribute(k) !== null;
    }
    appendChild(child) {
      if (child.parentNode) child.parentNode.removeChild(child);
      child.parentNode = this;
      child.parentElement = this;
      this.childNodes.push(child);
      if (this.isConnected) emitChildListMutation(this, [child], []);
      return child;
    }
    insertBefore(child, ref) {
      if (!ref) return this.appendChild(child);
      if (child.parentNode) child.parentNode.removeChild(child);
      const idx = this.childNodes.indexOf(ref);
      child.parentNode = this;
      child.parentElement = this;
      if (idx === -1) this.childNodes.push(child);
      else this.childNodes.splice(idx, 0, child);
      if (this.isConnected) emitChildListMutation(this, [child], []);
      return child;
    }
    removeChild(child) {
      const idx = this.childNodes.indexOf(child);
      if (idx === -1) return child;
      this.childNodes.splice(idx, 1);
      child.parentNode = null;
      child.parentElement = null;
      if (this.isConnected) emitChildListMutation(this, [], [child]);
      return child;
    }
    remove() {
      if (this.parentNode) this.parentNode.removeChild(this);
    }
    cloneNode(deep = false) {
      const copy = new MiniElement(this.tagName);
      copy.id = this.id;
      copy._className = this._className;
      copy.attributes = Object.assign(Object.create(null), this.attributes);
      copy.style = Object.assign({}, this.style);
      if (deep) {
        for (const c of this.childNodes) {
          const cc = c.cloneNode(true);
          cc.parentNode = copy;
          cc.parentElement = copy;
          copy.childNodes.push(cc);
        }
      }
      return copy;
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
      const walk = (node) => {
        for (const c of node.childNodes) {
          if (c.nodeType !== 1) continue;
          if (matchSelectorList(c, sel)) out.push(c);
          walk(c);
        }
      };
      walk(this);
      return out;
    }
    querySelector(sel) {
      const list = this.querySelectorAll(sel);
      return list[0] || null;
    }
    addEventListener(type, fn) {
      if (!this.listeners[type]) this.listeners[type] = [];
      this.listeners[type].push(fn);
    }
    removeEventListener(type, fn) {
      if (!this.listeners[type]) return;
      this.listeners[type] = this.listeners[type].filter((f) => f !== fn);
    }
  }

  const documentElement = new MiniElement('html');
  const head = new MiniElement('head');
  const body = new MiniElement('body');
  const root = new MiniElement('div');
  root.setAttribute('id', 'root');
  documentElement.appendChild(head);
  documentElement.appendChild(body);
  body.appendChild(root);
  mutationQueue.length = 0;

  const doc = {
    readyState: 'complete',
    visibilityState: 'visible',
    documentElement,
    head,
    body,
    createElement: (tag) => new MiniElement(tag),
    createTextNode: (t) => new MiniText(t),
    getElementById: (id) => documentElement.querySelector('#' + id),
    querySelector: (sel) => documentElement.querySelector(sel),
    querySelectorAll: (sel) => {
      qsaCalls++;
      return documentElement.querySelectorAll(sel);
    },
    addEventListener: (ev, fn) => {
      if (!docListeners.has(ev)) docListeners.set(ev, []);
      docListeners.get(ev).push(fn);
    },
    removeEventListener: (ev, fn) => {
      if (!docListeners.has(ev)) return;
      docListeners.set(ev, docListeners.get(ev).filter((f) => f !== fn));
    },
    dispatchEvent: (ev) => {
      const list = (docListeners.get(ev.type) || []).slice();
      for (const fn of list) fn(ev);
    },
  };

  if (enableTreeWalker) {
    doc.createTreeWalker = (walkRoot, whatToShow) => {
      const collected = [];
      const walk = (n) => {
        for (const c of n.childNodes) {
          if (whatToShow === 4 && c.nodeType === 3) collected.push(c);
          if (c.nodeType === 1) walk(c);
        }
      };
      walk(walkRoot);
      let idx = 0;
      return {
        nextNode() {
          return idx < collected.length ? collected[idx++] : null;
        },
      };
    };
  }

  class FakeMutationObserver {
    constructor(cb) {
      observerConstructions++;
      this.cb = cb;
      this.root = null;
      this.disconnected = false;
      activeObservers.push(this);
    }
    observe(target) {
      this.root = target;
      this.disconnected = false;
    }
    disconnect() {
      this.root = null;
      this.disconnected = true;
    }
  }

  return {
    doc,
    root,
    body,
    FakeMutationObserver,
    flushMutations,
    rawDeliver: (records) => {
      for (const obs of activeObservers) {
        if (obs.root) obs.cb(records, obs);
      }
    },
    trapTextContent: (el) => { textContentTraps.set(el, 0); },
    getTrapReads: (el) => textContentTraps.get(el) || 0,
    resetCounters: () => { qsaCalls = 0; nonLeafTextContentReads = 0; },
    get qsaCalls() { return qsaCalls; },
    get nonLeafTextContentReads() { return nonLeafTextContentReads; },
    get observerConstructions() { return observerConstructions; },
    get activeObservers() { return activeObservers; },
  };
}

function bootAllPatches({ enableTreeWalker = true, savedAccounts = [], readyState = 'complete', remoteWorkspace = null } = {}) {
  const clock = createFakeClock();
  const dom = createMiniDom({ enableTreeWalker });
  dom.doc.readyState = readyState;
  const winListeners = new Map();
  const store = new Map();
  const localStorage = {
    getItem: (k) => (store.has(k) ? store.get(k) : null),
    setItem: (k, v) => { store.set(k, String(v)); },
    removeItem: (k) => { store.delete(k); },
  };

  const wsState = remoteWorkspace
    ? { activeWorkspace: 'desktop', connected: true, uuid: remoteWorkspace.uuid || 'desk-1', name: remoteWorkspace.name || 'My Desktop' }
    : { activeWorkspace: 'local', connected: false, uuid: '', name: '' };

  const win = {
    __APP_CONFIG__: remoteWorkspace ? { isRemoteControl: true } : {},
    __AG_REMOTE_TARGET__: remoteWorkspace ? { uuid: wsState.uuid, name: wsState.name } : null,
    __AG_NATIVE_BRIDGE_TOKEN__: 'tok-perf',
    document: dom.doc,
    localStorage,
    navigator: { maxTouchPoints: 5 },
    innerWidth: 412,
    innerHeight: 915,
    location: { origin: 'https://127.0.0.1:45157', href: 'https://127.0.0.1:45157/', reload: () => {} },
    Android: {
      getGoogleAccounts: () => JSON.stringify({
        ok: true,
        hasDiskToken: savedAccounts.length > 0,
        activeAccountId: savedAccounts[0]?.id || '',
        pendingAddAccount: false,
        accounts: savedAccounts,
      }),
      getAiConfig: () => JSON.stringify({ enabled: false, profiles: [], providers: {} }),
      getWorkspaceState: () => JSON.stringify(wsState),
    },
    addEventListener: (ev, fn) => {
      if (!winListeners.has(ev)) winListeners.set(ev, []);
      winListeners.get(ev).push(fn);
    },
    removeEventListener: (ev, fn) => {
      if (!winListeners.has(ev)) return;
      winListeners.set(ev, winListeners.get(ev).filter((f) => f !== fn));
    },
    MutationObserver: dom.FakeMutationObserver,
    setTimeout: clock.setTimeout,
    clearTimeout: clock.clearTimeout,
    Date: clock.Date,
  };

  const ctx = {
    window: win,
    document: dom.doc,
    navigator: win.navigator,
    localStorage,
    URL,
    Date: clock.Date,
    setTimeout: clock.setTimeout,
    clearTimeout: clock.clearTimeout,
    MutationObserver: dom.FakeMutationObserver,
    console: { log: () => {}, warn: () => {}, error: () => {} },
  };
  vm.createContext(ctx);

  // Load in exact web/index.html order: web_optimizations first, then all 5 injectors
  vm.runInContext(codes.web_optimizations, ctx);
  vm.runInContext(codes.touch_model_menu, ctx);
  vm.runInContext(codes.ai_models_menu, ctx);
  vm.runInContext(codes.google_accounts, ctx);
  vm.runInContext(codes.catalogue, ctx);
  vm.runInContext(codes.remote_desktop, ctx);

  return { clock, dom, win, ctx };
}

// =========================================================================
// TEST 1: Exactly 1 shared MutationObserver across all 5 modules (not 5!)
// =========================================================================
{
  const { clock, dom, win } = bootAllPatches({
    enableTreeWalker: true,
    savedAccounts: [
      { id: 'acc-1', email: 'alice@example.com', active: true },
      { id: 'acc-2', email: 'bob@example.com', active: false },
    ],
  });

  assert.strictEqual(dom.observerConstructions, 1,
    `Expected exactly 1 shared MutationObserver across all 5 patches, got ${dom.observerConstructions}`);
  assert.strictEqual(dom.activeObservers[0].root, dom.body,
    'Shared MutationObserver must observe document.body');

  const sched = win.__agDomScheduler;
  assert.ok(sched && sched.__installed === true, 'window.__agDomScheduler must be installed');
  const initStats = sched.getStats();
  assert.strictEqual(initStats.observerCount, 1);
  assert.strictEqual(initStats.subscriberCount, 5, 'All 5 patches must register with shared scheduler');
  assert.deepStrictEqual(
    Array.from(initStats.subscriberIds).sort(),
    ['ai_models_menu', 'catalogue', 'google_accounts', 'remote_desktop', 'touch_model_menu']
  );

  // =========================================================================
  // TEST 2: Simulated chat token streaming bursts -> ZERO injector scans!
  // =========================================================================
  const convView = dom.doc.createElement('div');
  convView.setAttribute('data-testid', 'conversation-view');
  const turnWrap = dom.doc.createElement('div');
  turnWrap.setAttribute('data-turn-content', 'latest');
  const agentResp = dom.doc.createElement('div');
  agentResp.setAttribute('data-testid', 'agent-response');
  const stepRows = dom.doc.createElement('div');
  stepRows.setAttribute('data-step-rows', 'true');
  const bubble = dom.doc.createElement('div');
  bubble.setAttribute('data-testid', 'agent-message-bubble');
  const prose = dom.doc.createElement('div');
  prose.className = 'prose flex flex-col max-w-2xl space-y-6';
  bubble.appendChild(prose);
  stepRows.appendChild(bubble);
  agentResp.appendChild(stepRows);
  turnWrap.appendChild(agentResp);
  convView.appendChild(turnWrap);

  const composerEditor = dom.doc.createElement('div');
  composerEditor.setAttribute('contenteditable', 'true');
  convView.appendChild(composerEditor);

  const sidebar = dom.doc.createElement('div');
  sidebar.setAttribute('data-testid', 'conversation-list-sidebar');
  const termPanel = dom.doc.createElement('div');
  termPanel.setAttribute('data-testid', 'bottom-terminal-panel');
  const xterm = dom.doc.createElement('div');
  xterm.className = 'xterm';
  termPanel.appendChild(xterm);

  dom.root.appendChild(convView);
  dom.root.appendChild(sidebar);
  dom.root.appendChild(termPanel);
  dom.flushMutations();
  clock.advance(600); // settle initial shell mount (sidebar mount wakes remote boot check once)

  // Now arm traps on huge chat containers & reset counters
  dom.trapTextContent(dom.root);
  dom.trapTextContent(convView);
  dom.trapTextContent(agentResp);
  dom.trapTextContent(bubble);
  dom.trapTextContent(prose);
  dom.resetCounters();
  const dispatchesBeforeStream = sched.getStats().dispatches;
  const ignoredBeforeStream = sched.getStats().batchesIgnoredAsStreaming;

  // Simulate 200 rapid streaming mutations over 5 seconds (tokens, markdown links, tool steps,
  // terminal output, sidebar spinner updates, and user typing in composer!)
  for (let i = 0; i < 200; i++) {
    const chunk = dom.doc.createElement('span');
    chunk.textContent = `token_${i} `;
    prose.appendChild(chunk);

    if (i % 20 === 0) {
      const code = dom.doc.createElement('pre');
      const copyBtn = dom.doc.createElement('button');
      copyBtn.textContent = 'Copy';
      const link = dom.doc.createElement('a');
      link.textContent = 'here';
      code.appendChild(copyBtn);
      code.appendChild(link);
      agentResp.appendChild(code);
    }
    if (i % 25 === 0) {
      const newTurn = dom.doc.createElement('div');
      const turnInner = dom.doc.createElement('div');
      turnInner.setAttribute('data-turn-content', 'latest');
      turnInner.textContent = `Turn ${i}`;
      newTurn.appendChild(turnInner);
      convView.appendChild(newTurn);
    }
    if (i % 30 === 0) {
      const row = dom.doc.createElement('div');
      row.textContent = `row spinner ${i}`;
      sidebar.appendChild(row);
      const line = dom.doc.createElement('div');
      line.textContent = `$ output ${i}`;
      xterm.appendChild(line);
      const typed = dom.doc.createElement('span');
      typed.textContent = 'a';
      composerEditor.appendChild(typed);
    }
    dom.flushMutations();
    clock.advance(25);
  }
  clock.advance(2000);

  const afterStreamStats = sched.getStats();
  assert.strictEqual(afterStreamStats.dispatches, dispatchesBeforeStream,
    `Chat streaming must trigger 0 injector dispatches, got ${afterStreamStats.dispatches - dispatchesBeforeStream}`);
  assert.strictEqual(dom.qsaCalls, 0,
    `Chat streaming must trigger 0 document.querySelectorAll scans, got ${dom.qsaCalls}`);
  assert.strictEqual(clock.timers.size, 0,
    'Chat streaming must not leave any pending debounce timers');
  assert.ok(afterStreamStats.batchesIgnoredAsStreaming >= ignoredBeforeStream + 200,
    'Streaming batches must be classified and ignored as streaming');
  assert.strictEqual(dom.getTrapReads(convView), 0, 'conversation-view.textContent must never be read');
  assert.strictEqual(dom.getTrapReads(agentResp), 0, 'agent-response.textContent must never be read');
  assert.strictEqual(dom.getTrapReads(prose), 0, 'prose.textContent must never be read');
  assert.strictEqual(agentResp.querySelector('[data-agy-ai-login-btn]'), null,
    'Chat markdown "here" link must never get a "Use API Key" button injected');

  // =========================================================================
  // TEST 3: Opening Settings injects ALL Settings UI & NEVER flattens non-leaf
  //         chat containers (nor non-leaf <span> with <a>Learn more</a>!)
  // =========================================================================
  const settingsRoot = dom.doc.createElement('div');
  const settingsSidebar = dom.doc.createElement('div');
  settingsSidebar.setAttribute('data-testid', 'settings-sidebar');
  const navList = dom.doc.createElement('div');
  for (const navName of ['General', 'Models', 'Appearance', 'App']) {
    const row = dom.doc.createElement('div');
    const btn = dom.doc.createElement('button');
    btn.setAttribute('data-testid', `settings-nav-item-${navName}`);
    const sp = dom.doc.createElement('span');
    sp.textContent = navName;
    btn.appendChild(sp);
    row.appendChild(btn);
    navList.appendChild(row);
  }
  settingsSidebar.appendChild(navList);
  settingsRoot.appendChild(settingsSidebar);

  // Settings -> Models & Usage column
  const modelsCol = dom.doc.createElement('div');
  modelsCol.className = 'p-6 flex flex-col gap-4 w-full max-w-2xl mx-auto';
  const modelsDesc = dom.doc.createElement('div');
  modelsDesc.textContent = 'Manage your model quota and credits.';
  const modelsStack = dom.doc.createElement('div');
  modelsStack.className = 'flex flex-col gap-8 w-full';
  modelsCol.appendChild(modelsDesc);
  modelsCol.appendChild(modelsStack);
  settingsRoot.appendChild(modelsCol);

  // Settings -> Account column
  const acctCol = dom.doc.createElement('div');
  acctCol.className = 'p-6 flex flex-col gap-4 w-full max-w-2xl mx-auto';
  const acctDesc = dom.doc.createElement('div');
  acctDesc.textContent = 'Manage your plan, credentials, and general preferences.';
  const acctStack = dom.doc.createElement('div');
  acctStack.className = 'flex flex-col gap-8 w-full';
  acctCol.appendChild(acctDesc);
  acctCol.appendChild(acctStack);
  settingsRoot.appendChild(acctCol);

  // Settings -> Customizations header with non-leaf <span> + <a>Learn more</a> AND .space-y-6 body
  const custHeaderCol = dom.doc.createElement('div');
  custHeaderCol.className = 'p-6 flex flex-col gap-4 w-full max-w-2xl mx-auto';
  const custSpan = dom.doc.createElement('span');
  custSpan.appendChild(dom.doc.createTextNode('Configure default behaviors, skills, and MCP servers.'));
  const learnMore = dom.doc.createElement('a');
  learnMore.textContent = 'Learn more';
  custSpan.appendChild(learnMore);
  custHeaderCol.appendChild(custSpan);
  const custSpace = dom.doc.createElement('div');
  custSpace.className = 'space-y-6';
  const bwgDesc = dom.doc.createElement('p');
  bwgDesc.textContent = 'Browse and enable plugins from the Build With Google catalog.';
  custSpace.appendChild(bwgDesc);
  custHeaderCol.appendChild(custSpace);
  settingsRoot.appendChild(custHeaderCol);

  // Settings -> App Remote Control section
  const appWrap = dom.doc.createElement('div');
  const rcSection = dom.doc.createElement('div');
  rcSection.setAttribute('id', 'remote-control');
  appWrap.appendChild(rcSection);
  settingsRoot.appendChild(appWrap);

  dom.trapTextContent(custSpan);
  dom.trapTextContent(custHeaderCol);
  dom.trapTextContent(custSpace);

  const touchRowsBeforeSettings = win.__agTouchModelMenu.probe().rows;
  dom.root.appendChild(settingsRoot);
  dom.flushMutations();
  clock.advance(150);

  // Verify all Settings UI injections succeeded!
  assert.ok(settingsSidebar.querySelector('[data-agy-catalogue-nav="1"]'),
    'Catalogue Skills & Plugins nav item must be injected into Settings sidebar');
  assert.ok(settingsSidebar.querySelector('[data-testid="settings-nav-item-SkillsPlugins"]'),
    'Skills & Plugins nav button testid must be set');
  assert.ok(settingsSidebar.querySelector('[data-agy-remote-nav="1"]'),
    'Remote Desktop nav item must be injected into Settings sidebar');
  assert.ok(settingsSidebar.querySelector('[data-testid="settings-nav-item-Remote"]'),
    'Remote nav button testid must be set');
  assert.ok(modelsCol.querySelector('[data-agy-ai-models-card="1"]'),
    'AI Models inline card must be injected into Models & Usage');
  assert.ok(acctCol.querySelector('[data-agy-google-accounts-card="1"]'),
    'Google Accounts inline card must be injected into Settings -> Account');
  assert.ok(custHeaderCol.querySelector('[data-agy-catalogue-card="1"]'),
    'Catalogue card must be injected into Settings -> Customizations (matching non-leaf <span> via TextNode)');
  assert.ok(custSpace.querySelector('[data-agy-catalogue-card="1"]'),
    'Catalogue card must be injected into .space-y-6 Build With Google section');
  assert.ok(appWrap.querySelector('[data-agy-remote-card="1"]'),
    'Remote Desktop inline card must be injected after #remote-control');

  // Verify ZERO non-leaf .textContent flattening on chat containers or non-leaf spans!
  assert.strictEqual(dom.getTrapReads(dom.root), 0, '#root.textContent must NEVER be read');
  assert.strictEqual(dom.getTrapReads(convView), 0, 'conversation-view.textContent must NEVER be read during Settings scan');
  assert.strictEqual(dom.getTrapReads(agentResp), 0, 'agent-response.textContent must NEVER be read during Settings scan');
  assert.strictEqual(dom.getTrapReads(prose), 0, 'prose.textContent must NEVER be read during Settings scan');
  assert.strictEqual(dom.getTrapReads(custSpan), 0, 'non-leaf <span>.textContent must NEVER be read');
  assert.strictEqual(dom.getTrapReads(custHeaderCol), 0, 'non-leaf host column .textContent must NEVER be read');
  assert.strictEqual(win.__agTouchModelMenu.probe().rows, touchRowsBeforeSettings);

  // Verify self-injected card/nav mutations did NOT trigger bounce re-scans!
  const dispatchesAfterSettings = sched.getStats().dispatches;
  dom.flushMutations(); // flush mutations generated by our own card/nav insertions
  clock.advance(1000);
  assert.strictEqual(sched.getStats().dispatches, dispatchesAfterSettings,
    'Self-injected DOM nodes must not trigger cascading bounce re-scans');

  // =========================================================================
  // TEST 4: Opening Customizations / Plugins page ([data-testid="plugins-tabs"])
  // =========================================================================
  const pluginsSticky = dom.doc.createElement('div');
  const pluginsMaxW = dom.doc.createElement('div');
  pluginsMaxW.className = 'max-w-4xl mx-auto';
  const pluginsTabs = dom.doc.createElement('nav');
  pluginsTabs.setAttribute('data-testid', 'plugins-tabs');
  pluginsMaxW.appendChild(pluginsTabs);
  pluginsSticky.appendChild(pluginsMaxW);
  const pluginsBody = dom.doc.createElement('div');
  const pluginsPage = dom.doc.createElement('div');
  pluginsPage.appendChild(pluginsSticky);
  pluginsPage.appendChild(pluginsBody);

  dom.root.appendChild(pluginsPage);
  dom.flushMutations();
  clock.advance(150);
  assert.ok(pluginsBody.querySelector('[data-agy-catalogue-card="1"]'),
    'Opening Customizations/Plugins page must inject Catalogue card cleanly');

  // =========================================================================
  // TEST 5: Welcome screen & inline feature-banner inside conversation-view
  // =========================================================================
  const welcomePanel = dom.doc.createElement('div');
  welcomePanel.className = 'entrance-auth-panel';
  const googleBtn = dom.doc.createElement('button');
  const iconWrap = dom.doc.createElement('div');
  googleBtn.appendChild(iconWrap);
  googleBtn.appendChild(dom.doc.createTextNode('Continue with Google'));
  welcomePanel.appendChild(googleBtn);

  const dispatchesBeforeAuth = sched.getStats().dispatches;
  dom.root.appendChild(welcomePanel);
  dom.flushMutations();
  clock.advance(150);

  const aiWelcomeBtn = welcomePanel.querySelector('[data-agy-ai-login-btn="1"]');
  const gaWelcomeBtn = welcomePanel.querySelector('[data-agy-google-accounts-login-btn="1"]');
  assert.ok(aiWelcomeBtn && aiWelcomeBtn.textContent === 'Without Account',
    'Welcome screen must inject "Without Account" button');
  assert.ok(gaWelcomeBtn && gaWelcomeBtn.textContent === 'Saved Accounts (2)',
    'Welcome screen must inject "Saved Accounts (2)" button');
  assert.strictEqual(sched.getStats().dispatches - dispatchesBeforeAuth, 2,
    'Welcome screen mount should wake ONLY ai_models_menu and google_accounts (2 dispatches)');

  // Inline auth feature-banner mounted INSIDE conversation-view composer area
  const banner = dom.doc.createElement('div');
  banner.setAttribute('data-testid', 'feature-banner');
  banner.appendChild(dom.doc.createTextNode('To use the agent, please login '));
  const hereBtn = dom.doc.createElement('button');
  hereBtn.textContent = 'here';
  banner.appendChild(hereBtn);
  convView.appendChild(banner);
  dom.flushMutations();
  clock.advance(150);

  const inlineApiBtn = banner.querySelector('[data-agy-ai-login-btn="1"]');
  assert.ok(inlineApiBtn && inlineApiBtn.textContent === 'Use API Key',
    'Inline feature-banner inside conversation-view must still receive "Use API Key" button');

  // =========================================================================
  // TEST 6: Opening Model Picker wakes ONLY touch_model_menu (1 dispatch)
  // =========================================================================
  const popper = dom.doc.createElement('div');
  popper.setAttribute('data-radix-popper-content-wrapper', '');
  const panel = dom.doc.createElement('div');
  panel.setAttribute('data-testid', 'model-selector-panel');
  const menuRow = dom.doc.createElement('div');
  menuRow.setAttribute('role', 'menuitem');
  const effortGroup = dom.doc.createElement('span');
  effortGroup.setAttribute('data-testid', 'model-selector-effort-group');
  effortGroup.textContent = 'Claude Opus';
  menuRow.appendChild(effortGroup);
  const upgradeBtn = dom.doc.createElement('button');
  upgradeBtn.textContent = 'Upgrade';
  panel.appendChild(menuRow);
  panel.appendChild(upgradeBtn);
  popper.appendChild(panel);

  const dispatchesBeforePicker = sched.getStats().dispatches;
  dom.body.appendChild(popper);
  dom.flushMutations();
  clock.advance(150);

  assert.strictEqual(sched.getStats().dispatches - dispatchesBeforePicker, 1,
    'Opening Model Picker must wake ONLY touch_model_menu (1 dispatch, not all 5)');
  assert.strictEqual(menuRow.__agTouchManaged, true,
    'touch_model_menu must register capture handlers on effort-group row');
  assert.strictEqual(win.__agTouchModelMenu.probe().rows, 1);

  // =========================================================================
  // TEST 7: Mixed batch (streaming record + Settings record in same frame)
  // =========================================================================
  const extraAcctCol = dom.doc.createElement('div');
  extraAcctCol.className = 'p-6 flex flex-col gap-4 w-full max-w-2xl mx-auto';
  const extraDesc = dom.doc.createElement('div');
  extraDesc.textContent = 'Manage your model quota and credits.';
  extraAcctCol.appendChild(extraDesc);

  const streamChunk = dom.doc.createElement('span');
  streamChunk.textContent = 'more streaming tokens';
  prose.appendChild(streamChunk);
  dom.root.appendChild(extraAcctCol);
  dom.flushMutations(); // single batch containing BOTH streaming + settings mount
  clock.advance(150);
  assert.ok(extraAcctCol.querySelector('[data-agy-ai-models-card="1"]'),
    'Mixed mutation batch with streaming + Settings must still wake Settings injector');

  // =========================================================================
  // TEST 8: Visibility deferral, subscriber deduping, and clean teardown
  // =========================================================================
  let customCalls = 0;
  sched.subscribe('custom-test', () => { customCalls++; }, {
    debounceMs: 50,
    contexts: ['settings'],
    runOnStart: false,
  });
  // Re-subscribing same ID must dedupe cleanly
  sched.subscribe('custom-test', () => { customCalls += 10; }, {
    debounceMs: 50,
    contexts: ['settings'],
    runOnStart: false,
  });
  assert.strictEqual(sched.getStats().subscriberCount, 6, 'Re-subscribing same ID must not create duplicate entry');

  // Hidden tab defers dispatch until visible
  dom.doc.visibilityState = 'hidden';
  sched.notify(['settings']);
  clock.advance(300);
  assert.strictEqual(customCalls, 0, 'Hidden document must defer subscriber dispatch');

  dom.doc.visibilityState = 'visible';
  dom.doc.dispatchEvent({ type: 'visibilitychange' });
  clock.advance(100);
  assert.strictEqual(customCalls, 10, 'Returning to visible must flush deferred subscriber with deduped callback');

  // Destroy disconnects observer cleanly
  sched.destroy();
  assert.strictEqual(sched.getStats().subscriberCount, 0);
  assert.strictEqual(sched.getStats().observerActive, false);
  assert.strictEqual(dom.activeObservers[0].disconnected, true,
    'destroy() must disconnect the shared MutationObserver');
}

// =========================================================================
// TEST 9: Non-TreeWalker fallback ALSO never reads non-leaf .textContent
// =========================================================================
{
  const { clock, dom } = bootAllPatches({ enableTreeWalker: false });
  assert.strictEqual(dom.observerConstructions, 1, 'Fallback DOM must still use 1 shared MutationObserver');

  const hugeChat = dom.doc.createElement('div');
  hugeChat.setAttribute('data-testid', 'agent-response');
  const chatInner = dom.doc.createElement('div');
  chatInner.className = 'space-y-6 flex flex-col max-w-2xl';
  for (let i = 0; i < 60; i++) {
    const p = dom.doc.createElement('p');
    p.textContent = `Message chunk ${i}`;
    chatInner.appendChild(p);
  }
  hugeChat.appendChild(chatInner);
  dom.root.appendChild(hugeChat);

  const custCol = dom.doc.createElement('div');
  custCol.className = 'flex flex-col max-w-2xl';
  const nonLeafSpan = dom.doc.createElement('span');
  nonLeafSpan.appendChild(dom.doc.createTextNode('Configure default behaviors, skills, and MCP servers.'));
  const a = dom.doc.createElement('a');
  a.textContent = 'Learn more';
  nonLeafSpan.appendChild(a);
  custCol.appendChild(nonLeafSpan);

  dom.trapTextContent(hugeChat);
  dom.trapTextContent(chatInner);
  dom.trapTextContent(custCol);
  dom.trapTextContent(nonLeafSpan);

  dom.root.appendChild(custCol);
  dom.flushMutations();
  clock.advance(150);

  assert.ok(custCol.querySelector('[data-agy-catalogue-card="1"]'),
    'Non-TreeWalker fallback must still inject Catalogue card for non-leaf <span> description');
  assert.strictEqual(dom.getTrapReads(hugeChat), 0, 'Non-TreeWalker fallback must never read chat container .textContent');
  assert.strictEqual(dom.getTrapReads(chatInner), 0, 'Non-TreeWalker fallback must never read nested chat .textContent');
  assert.strictEqual(dom.getTrapReads(custCol), 0, 'Non-TreeWalker fallback must never read host column .textContent');
  assert.strictEqual(dom.getTrapReads(nonLeafSpan), 0, 'Non-TreeWalker fallback must never read non-leaf <span> .textContent');
}

// =========================================================================
// TEST 10: DOMContentLoaded boot sequence (readyState === 'loading') creates 1 observer
// =========================================================================
{
  const { dom, win } = bootAllPatches({ readyState: 'loading' });
  assert.strictEqual(dom.observerConstructions, 0, 'No observer should be constructed before DOMContentLoaded');
  dom.doc.readyState = 'interactive';
  dom.doc.dispatchEvent({ type: 'DOMContentLoaded' });
  assert.strictEqual(dom.observerConstructions, 1, 'Exactly 1 shared observer must be created on DOMContentLoaded');
  assert.strictEqual(win.__agDomScheduler.getStats().subscriberCount, 5);
}

// =========================================================================
// TEST 11: Remote Desktop boot overlay dismissal (sidebar alone!), topbar
//          trigger patch & streaming dormancy (incl. inner sidebar mutations)
// =========================================================================
{
  const { clock, dom, win } = bootAllPatches({
    remoteWorkspace: { uuid: 'desk-99', name: 'Studio Mac' },
  });
  assert.strictEqual(dom.observerConstructions, 1);
  assert.ok(dom.doc.getElementById('agy-remote-status-overlay'),
    'Remote Desktop boot overlay must show before sidebar loads');

  // 11a. Mount conversation-list-sidebar ALONE (no instance-selector-trigger in batch!)
  const dispatchesBeforeSidebar = win.__agDomScheduler.getStats().dispatches;
  const sidebar = dom.doc.createElement('div');
  sidebar.setAttribute('data-testid', 'conversation-list-sidebar');
  dom.root.appendChild(sidebar);
  dom.flushMutations();
  clock.advance(150);

  assert.strictEqual(dom.doc.getElementById('agy-remote-status-overlay'), null,
    'Remote boot overlay must hide when conversation-list-sidebar mounts alone');
  assert.strictEqual(win.__agDomScheduler.getStats().dispatches - dispatchesBeforeSidebar, 1,
    'Mounting conversation-list-sidebar alone must wake ONLY remote_desktop (1 dispatch)');

  // 11b. Mutations INSIDE already-mounted conversation-list-sidebar must stay 100% dormant!
  const beforeSidebarStream = win.__agDomScheduler.getStats().dispatches;
  dom.resetCounters();
  for (let i = 0; i < 30; i++) {
    const row = dom.doc.createElement('div');
    row.textContent = `conv_row_spinner_${i}`;
    sidebar.appendChild(row);
    dom.flushMutations();
    clock.advance(20);
  }
  clock.advance(600);
  assert.strictEqual(win.__agDomScheduler.getStats().dispatches, beforeSidebarStream,
    'Inner conversation-list-sidebar streaming mutations must trigger 0 injector dispatches');
  assert.strictEqual(dom.qsaCalls, 0);

  // 11c. Mount topbar trigger + conversation-view separately, then stream chat tokens
  const topbar = dom.doc.createElement('header');
  const instTrigger = dom.doc.createElement('button');
  instTrigger.setAttribute('data-testid', 'instance-selector-trigger');
  instTrigger.textContent = 'Local';
  topbar.appendChild(instTrigger);

  const convView = dom.doc.createElement('div');
  convView.setAttribute('data-testid', 'conversation-view');
  const agentResp = dom.doc.createElement('div');
  agentResp.setAttribute('data-testid', 'agent-response');
  convView.appendChild(agentResp);

  dom.root.appendChild(topbar);
  dom.root.appendChild(convView);
  dom.flushMutations();
  clock.advance(150);

  assert.strictEqual(instTrigger.getAttribute('data-agy-instance-trigger-patched'), '1',
    'Desktop instance-selector-trigger must be patched');
  assert.strictEqual(instTrigger.getAttribute('data-agy-instance-name'), 'Studio Mac');

  // Subsequent chat streaming in Remote Desktop mode must stay 100% dormant!
  const beforeStream = win.__agDomScheduler.getStats().dispatches;
  dom.resetCounters();
  for (let i = 0; i < 50; i++) {
    const sp = dom.doc.createElement('span');
    sp.textContent = `remote_tok_${i}`;
    agentResp.appendChild(sp);
    dom.flushMutations();
    clock.advance(20);
  }
  clock.advance(1000);
  assert.strictEqual(win.__agDomScheduler.getStats().dispatches, beforeStream,
    'Remote Desktop mode chat streaming must trigger 0 injector dispatches');
  assert.strictEqual(dom.qsaCalls, 0);
}

// =========================================================================
// TEST 12: Mobile Settings nav + all remaining Catalogue anchors (h1 + split text)
// =========================================================================
{
  const { clock, dom } = bootAllPatches();

  // Mobile Settings list (no [data-testid="settings-sidebar"] ancestor)
  const mobileNav = dom.doc.createElement('div');
  const mobModels = dom.doc.createElement('button');
  mobModels.setAttribute('data-testid', 'settings-nav-item-Models');
  const mobApp = dom.doc.createElement('button');
  mobApp.setAttribute('data-testid', 'settings-nav-item-App');
  mobileNav.appendChild(mobModels);
  mobileNav.appendChild(mobApp);

  // h1 Customizations header
  const h1Wrap = dom.doc.createElement('div');
  const h1Box = dom.doc.createElement('div');
  h1Box.className = 'max-w-4xl';
  const h1 = dom.doc.createElement('h1');
  h1.textContent = 'Customizations';
  h1Box.appendChild(h1);
  h1Wrap.appendChild(h1Box);
  const h1Body = dom.doc.createElement('div');
  const h1Page = dom.doc.createElement('div');
  h1Page.appendChild(h1Wrap);
  h1Page.appendChild(h1Body);

  // Split text nodes for "Plugins are packaged collections..." + "When enabled, the agent..."
  const bwgCol = dom.doc.createElement('div');
  bwgCol.className = 'space-y-6';
  const bwgP = dom.doc.createElement('p');
  bwgP.appendChild(dom.doc.createTextNode('Plugins are packaged collections of skills and MCPs to help the Agent in '));
  bwgP.appendChild(dom.doc.createTextNode('Antigravity'));
  bwgP.appendChild(dom.doc.createTextNode(' work with Google developer products.'));
  bwgCol.appendChild(bwgP);

  const defCol = dom.doc.createElement('div');
  defCol.className = 'space-y-6';
  const defDesc = dom.doc.createElement('div');
  defDesc.textContent = 'When enabled, the agent will include default customizations, including default skills.';
  defCol.appendChild(defDesc);

  dom.root.appendChild(mobileNav);
  dom.root.appendChild(h1Page);
  dom.root.appendChild(bwgCol);
  dom.root.appendChild(defCol);
  dom.flushMutations();
  clock.advance(150);

  assert.ok(mobileNav.querySelector('[data-agy-catalogue-nav="1"]'), 'Mobile Settings nav must get Skills & Plugins button');
  assert.ok(mobileNav.querySelector('[data-agy-remote-nav="1"]'), 'Mobile Settings nav must get Remote button');
  assert.ok(h1Body.querySelector('[data-agy-catalogue-card="1"]'), 'h1 Customizations page must get Catalogue card');
  assert.ok(bwgCol.querySelector('[data-agy-catalogue-card="1"]'), 'Split-text Build With Google page must get Catalogue card');
  assert.ok(defCol.querySelector('[data-agy-catalogue-card="1"]'), 'Default Customizations description must get Catalogue card');
}

// =========================================================================
// TEST 13: dom-scheduler regression fixes (late sidebar trigger, conv-view
//          Settings descendant, agy-mz-/agy-term-/agy-ctx- ignore, media-viewer)
// =========================================================================
{
  const { clock, dom, win } = bootAllPatches({
    remoteWorkspace: { uuid: 'desk-13', name: 'Work Mac' },
  });
  const sched = win.__agDomScheduler;

  // 13a. Late/async instance-selector-trigger mount INSIDE already-mounted conversation-list-sidebar
  const sidebar = dom.doc.createElement('div');
  sidebar.setAttribute('data-testid', 'conversation-list-sidebar');
  dom.root.appendChild(sidebar);
  dom.flushMutations();
  clock.advance(150);

  const lateWrap = dom.doc.createElement('div');
  const lateTrigger = dom.doc.createElement('button');
  lateTrigger.setAttribute('data-testid', 'instance-selector-trigger');
  lateTrigger.textContent = 'Local';
  lateWrap.appendChild(lateTrigger);

  const dispatchesBeforeLate = sched.getStats().dispatches;
  sidebar.appendChild(lateWrap);
  dom.flushMutations();
  clock.advance(150);
  assert.ok(sched.getStats().dispatches > dispatchesBeforeLate,
    'Late instance-selector-trigger inside conversation-list-sidebar must wake remote_desktop');
  assert.strictEqual(lateTrigger.getAttribute('data-agy-instance-trigger-patched'), '1',
    'Late instance-selector-trigger inside conversation-list-sidebar must be patched');

  // 13b. Wrapper containing descendant SEL_SETTINGS_EXPLICIT inside conversation-view must wake settings/remote
  const convView = dom.doc.createElement('div');
  convView.setAttribute('data-testid', 'conversation-view');
  dom.root.appendChild(convView);
  dom.flushMutations();
  clock.advance(150);

  let settingsDrawerWoke = 0;
  sched.subscribe('test-settings-desc', () => { settingsDrawerWoke++; }, {
    contexts: ['settings'],
    debounceMs: 20,
    runOnStart: false,
  });

  const drawerOverlayWrap = dom.doc.createElement('div');
  const drawerEl = dom.doc.createElement('div');
  drawerEl.setAttribute('data-testid', 'settings-menu-drawer');
  drawerOverlayWrap.appendChild(drawerEl);
  convView.appendChild(drawerOverlayWrap);
  dom.flushMutations();
  clock.advance(100);
  assert.strictEqual(settingsDrawerWoke, 1,
    'Mounting wrapper with descendant settings-menu-drawer inside conversation-view must wake settings');
  sched.unsubscribe('test-settings-desc');

  // 13c. Patch-owned agy-mz-*, agy-term-*, agy-ctx-* buttons/overlays outside conversation-view
  //      must be ignored by isOwnSingleElement and trigger 0 dispatches (must NOT wake auth!)
  const dispatchesBeforeOwn = sched.getStats().dispatches;
  const mzBtn = dom.doc.createElement('button');
  mzBtn.className = 'agy-mz-btn';
  const termBtn = dom.doc.createElement('button');
  termBtn.className = 'agy-term-scroll-bottom-btn';
  const ctxOverlay = dom.doc.createElement('div');
  ctxOverlay.className = 'agy-ctx-popover';
  const ctxInnerBtn = dom.doc.createElement('button');
  ctxOverlay.appendChild(ctxInnerBtn);
  dom.body.appendChild(mzBtn);
  dom.body.appendChild(termBtn);
  dom.body.appendChild(ctxOverlay);
  dom.flushMutations();
  clock.advance(200);
  assert.strictEqual(sched.getStats().dispatches, dispatchesBeforeOwn,
    'Mounting agy-mz-*, agy-term-*, agy-ctx-* elements on body must trigger 0 injector dispatches');

  // 13d. Dedicated media-viewer context wakes ONLY media-viewer subscriber on mount & removal
  //      (even when decorated with agy-mz-enhanced / agy-mz-viewport-enhanced!)
  let mediaViewerWakes = 0;
  sched.subscribe('test-media-viewer', () => { mediaViewerWakes++; }, {
    contexts: ['media-viewer'],
    debounceMs: 32,
    maxWaitMs: 150,
    runOnStart: false,
  });

  const modalEl = dom.doc.createElement('div');
  modalEl.setAttribute('data-testid', 'media-modal');
  const modalCloseBtn = dom.doc.createElement('button');
  modalCloseBtn.setAttribute('data-testid', 'media-modal-close');
  modalEl.appendChild(modalCloseBtn);

  const dispatchesBeforeModal = sched.getStats().dispatches;
  dom.body.appendChild(modalEl);
  dom.flushMutations();
  clock.advance(100);
  assert.strictEqual(mediaViewerWakes, 1, 'Mounting media-modal must wake media-viewer subscriber');
  assert.strictEqual(sched.getStats().dispatches - dispatchesBeforeModal, 1,
    'Mounting media-modal must wake ONLY media-viewer (not auth/settings/remote)');

  // Decorate modal with agy-mz-enhanced and inject own .agy-mz-toolbar -> 0 re-dispatch!
  modalEl.classList.add('agy-mz-enhanced');
  const ownMzToolbar = dom.doc.createElement('div');
  ownMzToolbar.className = 'agy-mz-toolbar';
  modalEl.appendChild(ownMzToolbar);
  dom.flushMutations();
  clock.advance(100);
  assert.strictEqual(mediaViewerWakes, 1, 'Injecting .agy-mz-toolbar inside media-modal must not re-wake media-viewer');

  // Removing decorated media-modal from body must wake media-viewer to prune
  dom.body.removeChild(modalEl);
  dom.flushMutations();
  clock.advance(100);
  assert.strictEqual(mediaViewerWakes, 2, 'Removing .agy-mz-enhanced media-modal must wake media-viewer to prune');

  // Mounting & removing image-file-viewer inside .agy-mz-viewport-enhanced zoomable-media-viewport
  const vpEl = dom.doc.createElement('div');
  vpEl.setAttribute('data-testid', 'zoomable-media-viewport');
  const vpLayer = dom.doc.createElement('div');
  vpLayer.setAttribute('data-testid', 'media-transform-layer');
  vpEl.appendChild(vpLayer);
  dom.root.appendChild(vpEl);
  dom.flushMutations();
  clock.advance(100);
  assert.strictEqual(mediaViewerWakes, 3, 'Mounting zoomable-media-viewport must wake media-viewer');

  vpEl.classList.add('agy-mz-viewport-enhanced');
  const imgViewer = dom.doc.createElement('div');
  imgViewer.setAttribute('data-testid', 'image-file-viewer');
  vpLayer.appendChild(imgViewer);
  dom.flushMutations();
  clock.advance(100);
  assert.strictEqual(mediaViewerWakes, 4, 'Late mount of image-file-viewer inside decorated viewport must wake media-viewer');

  vpLayer.removeChild(imgViewer);
  dom.flushMutations();
  clock.advance(100);
  assert.strictEqual(mediaViewerWakes, 5, 'Unmounting image-file-viewer inside decorated viewport must wake media-viewer');
  sched.unsubscribe('test-media-viewer');
}

console.log('dom observer perf & consolidation tests: OK');
EOF
