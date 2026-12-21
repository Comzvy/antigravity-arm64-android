#!/usr/bin/env bash
# Automated verification for Terminal Mobile Copy/Paste, Closure-minified
# xterm.js buffer extraction, and native in-place Android selection overlay.
set -euo pipefail

WEB_DIR="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
GEN_TERM="$WEB_DIR/generated/patches/terminal_mobile.js"
GEN_MAIN="$WEB_DIR/generated/main.js"
ORIG_MAIN="$WEB_DIR/main.js"

need_build=0
if [ ! -f "$GEN_TERM" ] || [ ! -f "$GEN_MAIN" ]; then
    need_build=1
else
    for srcf in "$WEB_DIR/src/patches/terminal_mobile/"*.js "$WEB_DIR/src.manifest"; do
        if [ -f "$srcf" ] && [ "$srcf" -nt "$GEN_TERM" ]; then
            need_build=1
            break
        fi
    done
    if [ "$WEB_DIR/patch_main.py" -nt "$GEN_MAIN" ] || [ "$ORIG_MAIN" -nt "$GEN_MAIN" ]; then
        need_build=1
    fi
fi
if [ "$need_build" -eq 1 ]; then
    bash "$WEB_DIR/build.sh" >/dev/null
fi

[ -s "$GEN_TERM" ] || { echo "Missing generated bundle: $GEN_TERM" >&2; exit 1; }
[ -s "$GEN_MAIN" ] || { echo "Missing generated main.js: $GEN_MAIN" >&2; exit 1; }
grep -Fq 'src="./generated/patches/terminal_mobile.js"' "$WEB_DIR/index.html" || {
    echo "terminal_mobile.js script tag missing in web/index.html" >&2; exit 1; }

if ! command -v node >/dev/null 2>&1; then
    echo "node is required for test_terminal_mobile.sh" >&2
    exit 1
fi

node --check "$GEN_TERM"

node - "$GEN_TERM" "$ORIG_MAIN" "$GEN_MAIN" <<'EOF'
const assert = require('assert');
const fs = require('fs');
const vm = require('vm');

const bundleCode = fs.readFileSync(process.argv[2], 'utf8');
const origMainJs = fs.readFileSync(process.argv[3], 'utf8');
const genMainJs = fs.readFileSync(process.argv[4], 'utf8');

// ============================================================================
// 1. Verify REAL web/main.js Closure-compiled xterm.js buffer internals
// ============================================================================
assert.ok(
  /var [A-Za-z0-9_$]+=class\{constructor\(a,b\)\{this\.JSC\$\d+__buffer=a;this\.type=b\}/.test(origMainJs),
  'Expected Closure-compiled buffer wrapper in web/main.js'
);
assert.ok(
  !origMainJs.includes('getLine('),
  'eRc.prototype.getLine is devirtualized by Closure Compiler in web/main.js'
);
assert.ok(
  origMainJs.includes('get buffer(){return this.buffers.active}'),
  'Core xterm Terminal exposes core.buffer -> buffers.active in web/main.js'
);
assert.ok(
  origMainJs.includes('translateToString(') && origMainJs.includes('.isWrapped'),
  'Core xterm BufferLine exposes translateToString and isWrapped in web/main.js'
);
assert.ok(
  genMainJs.includes('__agTerminalMobilePatch') &&
  genMainJs.includes('window.__agTerminalMobile.registerTerminal(a,b,c,_sched)'),
  'generated/main.js must contain terminal_mobile useAutoResize hook'
);

// ============================================================================
// 2. Full DOM / Selection / Event / AndroidBridge sandbox
// ============================================================================
function createSandbox({ android = true, innerWidth = 412, innerHeight = 890, maxTouchPoints = 5 } = {}) {
  const docListeners = new Map();
  const winListeners = new Map();
  let nowMs = 10000;
  let rafSeq = 1;
  const rafQueue = new Map();
  let timerSeq = 1;
  const timers = new Map();

  function makeClassList(el) {
    const set = new Set();
    return {
      add(...cls) { cls.forEach((c) => c && set.add(c)); el._className = Array.from(set).join(' '); },
      remove(...cls) { cls.forEach((c) => set.delete(c)); el._className = Array.from(set).join(' '); },
      contains(c) { return set.has(c); },
      _setFromString(s) {
        set.clear();
        String(s || '').split(/\s+/).filter(Boolean).forEach((c) => set.add(c));
        el._className = Array.from(set).join(' ');
      }
    };
  }

  function makeEl(tag, rectOverride) {
    const attrs = Object.create(null);
    const children = [];
    const listeners = new Map();
    const style = {};
    let textVal = '';
    const el = {
      nodeType: 1,
      tagName: String(tag || 'div').toUpperCase(),
      id: '',
      _className: '',
      style,
      parentNode: null,
      parentElement: null,
      children,
      childNodes: children,
      isConnected: false,
      value: '',
      clientWidth: rectOverride ? rectOverride.width : 390,
      clientHeight: rectOverride ? rectOverride.height : 408,
      scrollTop: 0,
      scrollHeight: 400,
      blurredCount: 0,
      focusedCount: 0,
      _textNode: null,
      get firstChild() {
        if (children.length > 0) return children[0];
        return el._textNode;
      },
      get className() { return el._className; },
      set className(v) { el.classList._setFromString(v); },
      get textContent() { return children.length > 0 ? children.map((c) => c.textContent || '').join('') : textVal; },
      set textContent(v) {
        textVal = String(v == null ? '' : v);
        children.length = 0;
        el._textNode = textVal.length > 0 ? {
          nodeType: 3,
          nodeValue: textVal,
          parentNode: el,
          parentElement: el,
          get textContent() { return this.nodeValue; }
        } : null;
        if (el._onTextWrite) el._onTextWrite(textVal);
      },
      setAttribute(k, v) { attrs[k] = String(v); },
      getAttribute(k) { return k in attrs ? attrs[k] : null; },
      hasAttribute(k) { return k in attrs; },
      appendChild(child) {
        if (child.parentNode && child.parentNode !== el) {
          child.parentNode.removeChild(child);
        }
        child.parentNode = el;
        child.parentElement = el;
        children.push(child);
        markConnected(child, el.isConnected);
        return child;
      },
      removeChild(child) {
        const i = children.indexOf(child);
        if (i >= 0) children.splice(i, 1);
        child.parentNode = null;
        child.parentElement = null;
        markConnected(child, false);
        return child;
      },
      remove() {
        if (el.parentNode) el.parentNode.removeChild(el);
      },
      contains(node) {
        let cur = node;
        while (cur) {
          if (cur === el) return true;
          cur = cur.parentNode || cur.parentElement || null;
        }
        return false;
      },
      matches(sel) {
        return sel.split(',').map((s) => s.trim()).filter(Boolean).some((part) => {
          if (part.startsWith('.')) return el.classList.contains(part.slice(1));
          const dm = part.match(/^\[([^=\]]+)="([^"]*)"\]$/);
          if (dm) return attrs[dm[1]] === dm[2];
          if (/^[a-z0-9_-]+$/i.test(part)) return el.tagName === part.toUpperCase();
          return false;
        });
      },
      closest(sel) {
        let cur = el;
        while (cur) {
          if (cur.matches && cur.matches(sel)) return cur;
          cur = cur.parentElement;
        }
        return null;
      },
      querySelector(sel) {
        return el.querySelectorAll(sel)[0] || null;
      },
      querySelectorAll(sel) {
        const out = [];
        // Handle simple parent > child selectors like '.xterm-rows > div'
        const directMatch = sel.match(/^\.([a-zA-Z0-9_-]+)\s*>\s*([a-zA-Z0-9_-]+)$/);
        if (directMatch) {
          const parentCls = directMatch[1];
          const childTag = directMatch[2].toUpperCase();
          const walkDirect = (n) => {
            for (const c of n.children) {
              if (c.classList.contains(parentCls)) {
                for (const gc of c.children) {
                  if (gc.tagName === childTag) out.push(gc);
                }
              }
              walkDirect(c);
            }
          };
          walkDirect(el);
          return out;
        }
        const walk = (n) => {
          for (const c of n.children) {
            if (c.matches(sel)) out.push(c);
            walk(c);
          }
        };
        walk(el);
        return out;
      },
      getBoundingClientRect() {
        if (rectOverride) return Object.assign({}, rectOverride);
        return { left: 0, top: 0, right: 0, bottom: 0, width: 0, height: 0 };
      },
      addEventListener(type, fn, opts) {
        const capture = typeof opts === 'boolean' ? opts : Boolean(opts && opts.capture);
        if (!listeners.has(type)) listeners.set(type, []);
        listeners.get(type).push({ fn, capture });
      },
      removeEventListener(type, fn, opts) {
        const capture = typeof opts === 'boolean' ? opts : Boolean(opts && opts.capture);
        const arr = listeners.get(type);
        if (!arr) return;
        const idx = arr.findIndex((x) => x.fn === fn && x.capture === capture);
        if (idx >= 0) arr.splice(idx, 1);
      },
      _listeners: listeners,
      blur() {
        el.blurredCount++;
        if (doc.activeElement === el) doc.activeElement = body;
      },
      focus() {
        el.focusedCount++;
        doc.activeElement = el;
      },
      click() {
        dispatchDomEvent(el, 'click', { cancelable: true });
      }
    };
    el.classList = makeClassList(el);
    return el;
  }

  function markConnected(node, val) {
    node.isConnected = val;
    if (node.children) {
      for (const c of node.children) markConnected(c, val);
    }
  }

  const htmlEl = makeEl('html');
  htmlEl.isConnected = true;
  const head = makeEl('head');
  const body = makeEl('body');
  htmlEl.appendChild(head);
  htmlEl.appendChild(body);

  let currentRange = null;
  const selectionObj = {
    get isCollapsed() { return !currentRange; },
    get rangeCount() { return currentRange ? 1 : 0; },
    get anchorNode() { return currentRange ? currentRange.startContainer : null; },
    get focusNode() { return currentRange ? currentRange.endContainer : null; },
    getRangeAt(i) {
      if (i !== 0 || !currentRange) throw new Error('No range');
      return currentRange;
    },
    removeAllRanges() { currentRange = null; },
    addRange(r) { currentRange = r; },
    toString() {
      if (!currentRange) return '';
      if (currentRange._rawToString) return currentRange._rawToString();
      const s = currentRange.startContainer;
      const e = currentRange.endContainer;
      if (s === e && s.nodeType === 3) {
        return s.nodeValue.slice(currentRange.startOffset, currentRange.endOffset);
      }
      return 'selected-fallback';
    }
  };

  function makeRange() {
    const r = {
      startContainer: null,
      startOffset: 0,
      endContainer: null,
      endOffset: 0,
      _rect: { left: 24, top: 150, right: 240, bottom: 168, width: 216, height: 18 },
      setStart(n, o) { r.startContainer = n; r.startOffset = o; },
      setEnd(n, o) { r.endContainer = n; r.endOffset = o; },
      getBoundingClientRect() { return Object.assign({}, r._rect); }
    };
    return r;
  }

  function dispatchDomEvent(target, type, props = {}) {
    const path = [];
    let cur = target && target.nodeType === 3 ? target.parentNode : target;
    while (cur) {
      path.push(cur);
      cur = cur.parentNode;
    }
    const ev = Object.assign({
      type,
      target,
      cancelable: true,
      defaultPrevented: false,
      _stopped: false,
      _immStopped: false,
      preventDefault() { if (ev.cancelable) ev.defaultPrevented = true; },
      stopPropagation() { ev._stopped = true; },
      stopImmediatePropagation() { ev._stopped = true; ev._immStopped = true; }
    }, props);

    // 1. Document capture
    const dArr = (docListeners.get(type) || []).slice();
    for (const item of dArr) {
      if (item.capture) {
        item.fn(ev);
        if (ev._immStopped) return ev;
      }
    }
    if (ev._stopped) return ev;

    // 2. Ancestors capture (top-down)
    for (let i = path.length - 1; i >= 0; i--) {
      const node = path[i];
      const arr = (node._listeners.get(type) || []).slice();
      for (const item of arr) {
        if (item.capture) {
          item.fn(ev);
          if (ev._immStopped) return ev;
        }
      }
      if (ev._stopped) return ev;
    }

    // 3. Target + ancestors bubble (bottom-up)
    for (let i = 0; i < path.length; i++) {
      const node = path[i];
      const arr = (node._listeners.get(type) || []).slice();
      for (const item of arr) {
        if (!item.capture) {
          item.fn(ev);
          if (ev._immStopped) return ev;
        }
      }
      if (ev._stopped) return ev;
    }

    // 4. Document bubble
    for (const item of dArr) {
      if (!item.capture) {
        item.fn(ev);
        if (ev._immStopped) return ev;
      }
    }
    return ev;
  }

  const doc = {
    readyState: 'complete',
    documentElement: htmlEl,
    head,
    body,
    activeElement: body,
    createElement: makeEl,
    createRange: makeRange,
    getElementById(id) {
      const walk = (n) => {
        if (n.id === id) return n;
        for (const c of n.children) {
          const hit = walk(c);
          if (hit) return hit;
        }
        return null;
      };
      return walk(htmlEl);
    },
    querySelector(sel) { return htmlEl.querySelector(sel); },
    querySelectorAll(sel) { return htmlEl.querySelectorAll(sel); },
    addEventListener(type, fn, opts) {
      const capture = typeof opts === 'boolean' ? opts : Boolean(opts && opts.capture);
      if (!docListeners.has(type)) docListeners.set(type, []);
      docListeners.get(type).push({ fn, capture });
    },
    removeEventListener(type, fn, opts) {
      const capture = typeof opts === 'boolean' ? opts : Boolean(opts && opts.capture);
      const arr = docListeners.get(type);
      if (!arr) return;
      const idx = arr.findIndex((x) => x.fn === fn && x.capture === capture);
      if (idx >= 0) arr.splice(idx, 1);
    },
    dispatch(type, props) {
      return dispatchDomEvent(body, type, props);
    }
  };

  const bridgeState = {
    copied: [],
    clipboard: 'echo "pasted-from-android"',
    haptics: [],
    toasts: [],
    terminalContextCalls: []
  };

  const androidBridge = android ? {
    copyToClipboard(tok, text) {
      assert.strictEqual(tok, 'tok-secret-123');
      bridgeState.copied.push(text);
      bridgeState.clipboard = text;
      return true;
    },
    readClipboard(tok) {
      assert.strictEqual(tok, 'tok-secret-123');
      return bridgeState.clipboard;
    },
    performHapticFeedback(tok, kind) {
      assert.strictEqual(tok, 'tok-secret-123');
      bridgeState.haptics.push(kind);
    },
    showToast(tok, msg) {
      assert.strictEqual(tok, 'tok-secret-123');
      bridgeState.toasts.push(msg);
    },
    setTerminalContextActive(tok, active) {
      assert.strictEqual(tok, 'tok-secret-123');
      bridgeState.terminalContextCalls.push(Boolean(active));
    }
  } : null;

  const vvListeners = new Map();
  const win = {
    document: doc,
    innerWidth,
    innerHeight,
    visualViewport: {
      width: innerWidth,
      height: innerHeight,
      addEventListener(type, fn) {
        if (!vvListeners.has(type)) vvListeners.set(type, []);
        vvListeners.get(type).push(fn);
      }
    },
    Android: androidBridge,
    __AG_NATIVE_BRIDGE_TOKEN__: 'tok-secret-123',
    getSelection() { return selectionObj; },
    getComputedStyle(el) {
      return {
        display: (el.style && el.style.display) || 'block',
        visibility: (el.style && el.style.visibility) || 'visible',
        fontFamily: (el.style && el.style.fontFamily) || 'monospace',
        fontSize: (el.style && el.style.fontSize) || '13px',
        fontWeight: (el.style && el.style.fontWeight) || 'normal',
        letterSpacing: (el.style && el.style.letterSpacing) || 'normal'
      };
    },
    addEventListener(type, fn) {
      if (!winListeners.has(type)) winListeners.set(type, []);
      winListeners.get(type).push(fn);
    },
    localStorage: {
      _map: Object.create(null),
      getItem(k) { return k in this._map ? this._map[k] : null; },
      setItem(k, v) { this._map[k] = String(v); }
    },
    requestAnimationFrame(fn) {
      const id = rafSeq++;
      rafQueue.set(id, fn);
      return id;
    },
    cancelAnimationFrame(id) {
      rafQueue.delete(id);
    },
    __agHandleAndroidBack: () => false
  };

  const sandboxDate = { now: () => nowMs };
  const ctx = {
    window: win,
    document: doc,
    navigator: { maxTouchPoints },
    console,
    Date: sandboxDate,
    Math,
    Promise,
    Object,
    Array,
    String,
    Number,
    Boolean,
    RegExp,
    Error,
    isFinite,
    isNaN,
    parseInt,
    parseFloat,
    requestAnimationFrame: win.requestAnimationFrame,
    cancelAnimationFrame: win.cancelAnimationFrame,
    setTimeout(fn, ms) {
      const id = timerSeq++;
      timers.set(id, { fn, at: nowMs + (ms || 0) });
      return id;
    },
    clearTimeout(id) { timers.delete(id); },
    setInterval(fn, ms) { return timerSeq++; },
    clearInterval(id) {}
  };
  vm.createContext(ctx);
  vm.runInContext(bundleCode, ctx);

  function flushRafs() {
    const entries = Array.from(rafQueue.entries());
    rafQueue.clear();
    for (const [, fn] of entries) fn();
  }

  function advanceTime(ms) {
    nowMs += ms;
    const due = Array.from(timers.entries())
      .filter(([, t]) => t.at <= nowMs)
      .sort((a, b) => a[1].at - b[1].at);
    for (const [id, t] of due) {
      timers.delete(id);
      t.fn();
    }
    flushRafs();
  }

  return {
    win, doc, body, head, ctx,
    api: win.__agTerminalMobile,
    bridgeState,
    makeEl,
    makeRange,
    selectionObj,
    dispatchDomEvent,
    flushRafs,
    advanceTime,
    setNow(v) { nowMs = v; },
    setRange(r) { currentRange = r; },
    fireViewportResize(nextHeight) {
      if (typeof nextHeight === 'number') {
        win.innerHeight = nextHeight;
        win.visualViewport.height = nextHeight;
      }
      for (const fn of (vvListeners.get('resize') || []).slice()) fn();
    }
  };
}

function makeBufferLine(rawText, isWrapped = false) {
  return {
    isWrapped,
    translateToString(trimRight) {
      return trimRight ? rawText.replace(/[ ]+$/, '') : rawText;
    }
  };
}

/**
 * Creates a terminal mock matching the EXACT Closure-compiled web/main.js xterm.js shape:
 * - `term.buffer.active` is a `YPc` wrapper WITH NO `getLine` method!
 * - `term._core.buffer` / `term._core.buffers.active` holds `.lines.get(i)`, `.ydisp`, `.ybase`, `.x`, `.y`
 * - `term.element` has `.xterm-screen`, `.xterm-rows` (with `_setDefaultSpacing` `letterSpacing`),
 *   and xterm's real `contextmenu` listener (which focuses/selects `textarea` if not stopped!).
 */
function makeClosureMinifiedTerm(sb, {
  normalLines,
  altLines = [],
  rows = 6,
  cols = 40,
  ydisp = 0,
  ybase = 0,
  useAlt = false,
  omitCore = false
}) {
  const hostEl = sb.makeEl('div');
  hostEl.setAttribute('data-testid', 'terminal-active');
  const containerEl = sb.makeEl('div', { left: 10, top: 60, right: 400, bottom: 468, width: 390, height: 408 });
  const xtermEl = sb.makeEl('div');
  xtermEl.className = 'terminal xterm xterm-dom-renderer-owner-1';
  const viewportEl = sb.makeEl('div');
  viewportEl.className = 'xterm-viewport';
  const screenEl = sb.makeEl('div', { left: 10, top: 60, right: 350, bottom: 162, width: 340, height: 102 });
  screenEl.className = 'xterm-screen';
  const rowsEl = sb.makeEl('div');
  rowsEl.className = 'xterm-rows';
  rowsEl.style.fontFamily = 'JetBrains Mono, monospace';
  rowsEl.style.fontSize = '13px';
  rowsEl.style.letterSpacing = '0.35px';
  const textarea = sb.makeEl('textarea');
  textarea.className = 'xterm-helper-textarea';

  screenEl.appendChild(rowsEl);
  xtermEl.appendChild(viewportEl);
  xtermEl.appendChild(screenEl);
  containerEl.appendChild(xtermEl);
  hostEl.appendChild(containerEl);
  sb.body.appendChild(hostEl);

  const normalCoreBuf = {
    ydisp,
    ybase,
    x: 10,
    y: 1,
    lines: {
      get length() { return normalLines.length; },
      get(i) { return i >= 0 && i < normalLines.length ? normalLines[i] : undefined; }
    }
  };
  const altCoreBuf = {
    ydisp: 0,
    ybase: 0,
    x: 0,
    y: 0,
    lines: {
      get length() { return altLines.length; },
      get(i) { return i >= 0 && i < altLines.length ? altLines[i] : undefined; }
    }
  };
  const buffers = {
    normal: normalCoreBuf,
    alt: altCoreBuf,
    get active() { return useAlt ? altCoreBuf : normalCoreBuf; }
  };

  // Exact Closure-compiled YPc wrapper: NO getLine() method!
  class YPcMock {
    constructor(coreBuf, type) {
      this.JSC$15809__buffer = coreBuf;
      this.type = type;
    }
    get cursorY() { return this.JSC$15809__buffer.y; }
    get cursorX() { return this.JSC$15809__buffer.x; }
    get viewportY() { return this.JSC$15809__buffer.ydisp; }
    get baseY() { return this.JSC$15809__buffer.ybase; }
    get length() { return this.JSC$15809__buffer.lines.length; }
  }
  const pubNormal = new YPcMock(normalCoreBuf, 'normal');
  const pubAlt = new YPcMock(altCoreBuf, 'alternate');

  const renderHandlers = [];
  const scrollHandlers = [];
  const resizeHandlers = [];
  const bufChangeHandlers = [];
  const pasted = [];
  const inputs = [];
  const scrollDeltas = [];
  let xtermContextMenuReached = 0;
  let xtermMouseDownReached = 0;
  let xtermCopyReached = 0;

  // Simulate upstream xterm's toxic contextmenu + mousedown + copy listeners on term.element!
  xtermEl.addEventListener('contextmenu', () => {
    xtermContextMenuReached++;
    textarea.focus();
  });
  xtermEl.addEventListener('mousedown', (ev) => {
    xtermMouseDownReached++;
    ev.preventDefault();
  });
  xtermEl.addEventListener('copy', () => {
    xtermCopyReached++;
  });

  const term = {
    cols,
    rows,
    element: xtermEl,
    textarea,
    options: { fontFamily: 'JetBrains Mono, monospace', fontSize: 13, fontWeight: '400', letterSpacing: 0 },
    modes: { applicationCursorKeysMode: false },
    buffer: {
      get active() { return useAlt ? pubAlt : pubNormal; },
      normal: pubNormal,
      alternate: pubAlt,
      onBufferChange(fn) {
        bufChangeHandlers.push(fn);
        return { dispose() {} };
      }
    },
    _core: omitCore ? null : {
      get buffer() { return buffers.active; },
      buffers,
      _renderService: {
        dimensions: {
          css: {
            cell: { width: 8.5, height: 17 },
            canvas: { width: 340, height: rows * 17 }
          }
        }
      }
    },
    focus() { textarea.focus(); },
    blur() { textarea.blur(); },
    paste(t) { pasted.push(t); },
    input(s) { inputs.push(s); },
    hasSelection() { return false; },
    getSelection() { return ''; },
    clearSelection() {},
    scrollLines(n) {
      scrollDeltas.push(n);
      normalCoreBuf.ydisp = Math.max(0, Math.min(normalCoreBuf.ybase, normalCoreBuf.ydisp + n));
      scrollHandlers.forEach((fn) => fn(normalCoreBuf.ydisp));
    },
    scrollToBottom() {
      normalCoreBuf.ydisp = normalCoreBuf.ybase;
      scrollHandlers.forEach((fn) => fn(normalCoreBuf.ydisp));
    },
    onRender(fn) { renderHandlers.push(fn); return { dispose() {} }; },
    onScroll(fn) { scrollHandlers.push(fn); return { dispose() {} }; },
    onResize(fn) { resizeHandlers.push(fn); return { dispose() {} }; },
    // Helpers for test control
    _fireRender() { renderHandlers.forEach((fn) => fn({ start: 0, end: rows - 1 })); },
    _setAlt(v) { useAlt = v; bufChangeHandlers.forEach((fn) => fn(term.buffer.active)); },
    _stats: () => ({
      pasted, inputs, scrollDeltas,
      xtermContextMenuReached, xtermMouseDownReached, xtermCopyReached
    })
  };

  return { hostEl, containerEl, xtermEl, screenEl, rowsEl, textarea, term, normalCoreBuf };
}

// ============================================================================
// 3. Test Closure-minified buffer extraction + soft-wrap + alt + DOM fallback
// ============================================================================
{
  const sb = createSandbox({ android: true });
  const lines = [
    makeBufferLine('bash-5.3$ ls -la                        ', false),
    makeBufferLine('Open https://github.com/login/', false),
    makeBufferLine('device in your browser                  ', true),
    makeBufferLine('One-time code: 3E78-1CD1                ', false),
    makeBufferLine('bash-5.3$                               ', false),
    makeBufferLine('                                        ', false)
  ];
  const altLines = [
    makeBufferLine('VIM - alternate buffer line 1           ', false),
    makeBufferLine('~                                       ', false)
  ];

  const t1 = makeClosureMinifiedTerm(sb, { normalLines: lines, altLines, rows: 6, ydisp: 0, ybase: 0 });
  assert.strictEqual(typeof t1.term.buffer.active.getLine, 'undefined',
    'Test mock must mirror real web/main.js where YPc has NO getLine() method');

  const extracted = sb.api.extractBufferText(t1.term);
  assert.ok(extracted.includes('bash-5.3$ ls -la'), `Expected prompt line, got: ${extracted}`);
  assert.ok(
    extracted.includes('Open https://github.com/login/device in your browser'),
    `Soft-wrapped URL must rejoin cleanly, got: ${extracted}`
  );
  assert.ok(extracted.includes('3E78-1CD1'), `Expected code line, got: ${extracted}`);

  // Alternate screen extraction
  t1.term._setAlt(true);
  const altExtracted = sb.api.extractBufferText(t1.term);
  assert.ok(altExtracted.includes('VIM - alternate buffer line 1'), `Expected alt buffer text, got: ${altExtracted}`);
  t1.term._setAlt(false);

  // Closure-mangled YPc WITHOUT `_core` (exercises JSC$*__buffer scan)
  const tNoCore = makeClosureMinifiedTerm(sb, { normalLines: lines, rows: 6, omitCore: true });
  assert.ok(
    sb.api.extractBufferText(tNoCore.term).includes('Open https://github.com/login/device in your browser'),
    'YPc without _core must still extract via internal buffer scan'
  );

  // DOM `.xterm-rows` fallback when buffer is missing completely
  const domOnlyTerm = {
    rows: 2,
    element: sb.makeEl('div')
  };
  const domRows = sb.makeEl('div');
  domRows.className = 'xterm-rows';
  const r0 = sb.makeEl('div'); r0.textContent = 'bash-5.3$ echo dom-fallback   ';
  const r1 = sb.makeEl('div'); r1.textContent = 'dom-fallback                  ';
  domRows.appendChild(r0);
  domRows.appendChild(r1);
  domOnlyTerm.element.appendChild(domRows);
  assert.strictEqual(
    sb.api.extractBufferText(domOnlyTerm),
    'bash-5.3$ echo dom-fallback\ndom-fallback',
    'DOM .xterm-rows fallback must recover visible terminal text'
  );
}

// ============================================================================
// 4. Test Native In-Place Overlay, Zero-Thrash Diffing, Long-Press Selection,
//    Keyboard Blur, Soft-Wrap Copy, Empty-Space Paste Pill, ActionMode Bridge,
//    Tap Focus, Scroll Coordination, Back Button, and Select & Copy Sheet
// ============================================================================
(async () => {
  const sb = createSandbox({ android: true });
  const lines = [
    makeBufferLine('bash-5.3$ curl -fsSL https://example.com/', false),
    makeBufferLine('very/long/path/install.sh | bash         ', true),
    makeBufferLine('One-time code: 3E78-1CD1                 ', false),
    makeBufferLine('bash-5.3$                                ', false),
    makeBufferLine('                                         ', false),
    makeBufferLine('                                         ', false)
  ];
  const t = makeClosureMinifiedTerm(sb, { normalLines: lines, rows: 6, ydisp: 1, ybase: 2 });

  // Register terminal
  sb.api.registerTerminal(t.term, t.containerEl, () => {}, () => {});

  // 4A. Overlay mounted inside .xterm-screen with exact metrics & DomRenderer letterSpacing
  const layer = t.screenEl.querySelector('[data-testid="terminal-select-layer"]');
  assert.ok(layer, 'Native selection overlay must mount inside .xterm-screen');
  assert.strictEqual(layer.classList.contains('active'), true, 'Overlay must be active on Android WebView');
  assert.strictEqual(t.xtermEl.classList.contains('agy-term-native-select'), true, '.xterm must get native-select class');
  assert.strictEqual(layer.style.width, '340px');
  assert.strictEqual(layer.style.height, '102px');
  assert.strictEqual(layer.style.letterSpacing, '0.35px', 'Overlay must mirror DomRenderer _setDefaultSpacing letterSpacing');

  // Scroll to top (ydisp=0) so all 4 lines are visible in overlay
  t.normalCoreBuf.ydisp = 0;
  sb.api.syncSelectionOverlay(t.term);
  assert.strictEqual(layer.children.length, 6, 'Overlay must render 1 row div per terminal row');
  assert.strictEqual(layer.children[0].textContent, 'bash-5.3$ curl -fsSL https://example.com/');
  assert.strictEqual(layer.children[0].getAttribute('data-wrapped'), '0');
  assert.strictEqual(layer.children[1].textContent, 'very/long/path/install.sh | bash');
  assert.strictEqual(layer.children[1].getAttribute('data-wrapped'), '1');
  assert.strictEqual(layer.children[2].textContent, 'One-time code: 3E78-1CD1');
  assert.strictEqual(layer.children[4].textContent, '');

  // 4B. Zero-thrash diffing: firing onRender with identical text causes ZERO textContent writes
  let textWriteCount = 0;
  for (const rowDiv of layer.children) {
    rowDiv._onTextWrite = () => { textWriteCount++; };
  }
  t.term._fireRender();
  sb.flushRafs();
  assert.strictEqual(textWriteCount, 0, 'Unchanged cursor-blink render must perform 0 row text writes');

  // 4C. Long-press on terminal text: native GestureLongPress selects across soft-wrapped rows 0..1!
  t.term.focus();
  assert.ok(sb.doc.activeElement === t.textarea, 'Terminal textarea starts focused');

  sb.dispatchDomEvent(layer.children[0], 'touchstart', {
    touches: [{ clientX: 140, clientY: 75 }]
  });
  assert.deepStrictEqual(
    sb.bridgeState.terminalContextCalls,
    [true],
    'Touching terminal must notify Android.setTerminalContextActive(token, true) before GestureLongPress'
  );

  // Chromium selects "https://example.com/" (row 0 offset 21..41) through "very/long/path/install.sh" (row 1 offset 0..25)
  const range = sb.makeRange();
  range.setStart(layer.children[0].firstChild, 21);
  range.setEnd(layer.children[1].firstChild, 25);
  range._rect = { left: 40, top: 150, right: 280, bottom: 184, width: 240, height: 34 };
  sb.setRange(range);
  sb.doc.dispatch('selectionchange');
  sb.flushRafs();

  // Verify keyboard was blurred so Gboard doesn't cover native blue handles!
  assert.ok(t.textarea.blurredCount >= 1, 'Activating terminal selection must blur term.textarea');
  assert.ok(sb.doc.activeElement !== t.textarea, 'Textarea must no longer be activeElement during selection');
  assert.strictEqual(sb.api.isTerminalSelectionActive(), true);

  // Verify Select & Copy bottom sheet did NOT pop up on long-press!
  assert.strictEqual(sb.body.querySelector('[data-testid="terminal-select-copy-sheet"]'), null,
    'Long-press on terminal text must NOT open the modal sheet');

  // Verify Chromium contextmenu is stopped BEFORE xterm's JMc handler WITHOUT calling preventDefault()!
  const ctxEv = sb.dispatchDomEvent(layer.children[0], 'contextmenu', { clientX: 140, clientY: 75 });
  assert.strictEqual(t.term._stats().xtermContextMenuReached, 0,
    'contextmenu must be stopped before xterm element listener (which steals selection & opens keyboard)');
  assert.strictEqual(ctxEv.defaultPrevented, false,
    'contextmenu must NOT call preventDefault so Chromium native selection & ActionMode run');

  // Verify overlay freezes during selection so incoming writes / cursor blinks NEVER break handles
  lines[0] = makeBufferLine('MUTATED-DURING-SELECTION', false);
  t.term._fireRender();
  sb.flushRafs();
  assert.strictEqual(layer.children[0].textContent, 'bash-5.3$ curl -fsSL https://example.com/',
    'Overlay DOM must freeze while native selection is active');

  // Verify floating action pill appears below teardrop handles (clear of top ActionMode bar!)
  const pill = sb.body.querySelector('[data-testid="terminal-selection-pill"]');
  assert.ok(pill, 'Floating selection action pill must appear');
  assert.strictEqual(pill.getAttribute('data-pill-mode'), 'selection');
  assert.ok(pill.querySelector('[data-testid="terminal-pill-copy-btn"]'));
  assert.ok(pill.querySelector('[data-testid="terminal-pill-paste-btn"]'));
  assert.ok(pill.querySelector('[data-testid="terminal-pill-select-all-btn"]'));
  assert.ok(pill.querySelector('[data-testid="terminal-pill-full-output-btn"]'));
  const pillTop = parseInt(pill.style.top, 10);
  assert.ok(pillTop >= 220, `Selection pill must sit below teardrop handles (not overlap top ActionMode), got top=${pillTop}`);

  // Also test bottom-of-terminal selection placement (near toolbar -> moves pill cleanly to top of terminal, clear of ActionMode!)
  range._rect = { left: 40, top: 410, right: 260, bottom: 432, width: 220, height: 22 };
  sb.doc.dispatch('selectionchange');
  sb.flushRafs();
  const bottomSelPillTop = parseInt(pill.style.top, 10);
  assert.ok(bottomSelPillTop <= 90, `Bottom-line selection pill must move to top of terminal clear of ActionMode, got top=${bottomSelPillTop}`);
  range._rect = { left: 40, top: 150, right: 280, bottom: 184, width: 240, height: 34 };

  // 4D. Native ActionMode `Copy` (copy event) joins soft-wrapped rows cleanly & calls AndroidBridge!
  let setDataValue = null;
  const copyEv = sb.dispatchDomEvent(layer.children[0], 'copy', {
    clipboardData: {
      setData(mime, val) { if (mime === 'text/plain') setDataValue = val; }
    }
  });
  assert.strictEqual(setDataValue, 'https://example.com/very/long/path/install.sh',
    `copy event must rejoin soft-wrapped rows without newline, got: ${JSON.stringify(setDataValue)}`);
  assert.strictEqual(copyEv.defaultPrevented, true, 'copy event must preventDefault after setting cleaned clipboardData');
  assert.strictEqual(t.term._stats().xtermCopyReached, 0, 'copy event must not fall through to xterm copy listener');
  assert.ok(
    sb.bridgeState.copied.includes('https://example.com/very/long/path/install.sh'),
    'copy event must also sync through Android.copyToClipboard'
  );

  // Restore line 0 and verify Android Back clears selection + hides pill + unfreezes overlay!
  lines[0] = makeBufferLine('bash-5.3$ curl -fsSL https://example.com/', false);
  assert.strictEqual(sb.win.__agHandleAndroidBack(), true, 'Android Back must dismiss active terminal selection/pill');
  assert.strictEqual(sb.api.isTerminalSelectionActive(), false);
  assert.strictEqual(sb.body.querySelector('[data-testid="terminal-selection-pill"]'), null);
  sb.flushRafs();

  // 4D-2. Regression #59.1: Pill Copy tap survives mid-tap selectionchange collapse (Android WebView)
  {
    const rWrap = sb.makeRange();
    rWrap.setStart(layer.children[0].firstChild, 21);
    rWrap.setEnd(layer.children[1].firstChild, 25);
    rWrap._rect = { left: 40, top: 150, right: 280, bottom: 184, width: 240, height: 34 };
    sb.setRange(rWrap);
    sb.doc.dispatch('selectionchange');
    sb.flushRafs();

    const livePill = sb.body.querySelector('[data-testid="terminal-selection-pill"]');
    const copyBtn = livePill && livePill.querySelector('[data-testid="terminal-pill-copy-btn"]');
    assert.ok(copyBtn, 'Copy pill button must be mounted');

    const copiedBefore = sb.bridgeState.copied.length;
    // Touchstart + pointerdown on Copy button, THEN WebView collapses DOM selection before touchend/click!
    sb.dispatchDomEvent(copyBtn, 'touchstart', { touches: [{ clientX: 80, clientY: 240 }] });
    const pdEv = sb.dispatchDomEvent(copyBtn, 'pointerdown', { clientX: 80, clientY: 240 });
    assert.strictEqual(pdEv.defaultPrevented, true, 'pointerdown on pill must preventDefault to protect selection');
    sb.setRange(null);
    sb.doc.dispatch('selectionchange');
    // Pill MUST stay mounted mid-tap so touchend fires Copy with snapshotted wrapped text!
    assert.ok(sb.body.querySelector('[data-testid="terminal-selection-pill"]'),
      'Mid-tap selectionchange collapse must NOT unmount pill before touchend');
    sb.dispatchDomEvent(copyBtn, 'touchend', { touches: [], changedTouches: [{ clientX: 80, clientY: 240 }] });
    // Follow-up synthetic click must be deduped (copy fires exactly once)
    sb.dispatchDomEvent(copyBtn, 'click', { clientX: 80, clientY: 240 });
    assert.strictEqual(sb.bridgeState.copied.length, copiedBefore + 1, 'Pill Copy must fire exactly once (click deduped)');
    assert.strictEqual(
      sb.bridgeState.copied[sb.bridgeState.copied.length - 1],
      'https://example.com/very/long/path/install.sh',
      'Pill Copy must copy full snapshotted soft-wrapped text even if selection collapsed mid-tap'
    );
    assert.strictEqual(sb.body.querySelector('[data-testid="terminal-selection-pill"]'), null, 'Pill must hide after Copy');
  }

  // 4D-3. Regression #59.2: Re-selecting Word B at dt=420ms while Word A was selected must NOT clear Word B on touchend
  {
    const rA = sb.makeRange();
    rA.setStart(layer.children[0].firstChild, 0);
    rA.setEnd(layer.children[0].firstChild, 8);
    sb.setRange(rA);
    sb.doc.dispatch('selectionchange');
    sb.flushRafs();
    assert.strictEqual(sb.api.getTerminalSelectionText(t.term), 'bash-5.3');

    // User long-presses Word B ("3E78-1CD1" on row 2) while Word A is already selected
    sb.dispatchDomEvent(layer.children[2], 'touchstart', { touches: [{ clientX: 170, clientY: 110 }] });
    sb.advanceTime(400);
    const rB = sb.makeRange();
    rB.setStart(layer.children[2].firstChild, 15);
    rB.setEnd(layer.children[2].firstChild, 24);
    sb.setRange(rB);
    sb.doc.dispatch('selectionchange');
    sb.flushRafs();
    sb.advanceTime(20); // dt = 420ms (previously < 450ms cleared the new selection!)
    sb.dispatchDomEvent(layer.children[2], 'touchend', { touches: [], changedTouches: [{ clientX: 170, clientY: 110 }] });
    assert.strictEqual(sb.api.isTerminalSelectionActive(), true, 'Re-selecting Word B at dt=420ms must preserve Word B selection');
    assert.strictEqual(sb.api.getTerminalSelectionText(t.term), '3E78-1CD1');
    assert.ok(sb.body.querySelector('[data-testid="terminal-selection-pill"]'), 'Pill must stay visible after re-selecting Word B');

    // Fast dismissal tap (dt=60ms, no selectionchange) STILL clears Word B cleanly
    sb.dispatchDomEvent(layer.children[0], 'touchstart', { touches: [{ clientX: 50, clientY: 75 }] });
    sb.advanceTime(60);
    sb.dispatchDomEvent(layer.children[0], 'touchend', { touches: [], changedTouches: [{ clientX: 50, clientY: 75 }] });
    assert.strictEqual(sb.api.isTerminalSelectionActive(), false, 'Fast tap (<300ms, no selectionchange) must still dismiss selection');
    assert.strictEqual(sb.body.querySelector('[data-testid="terminal-selection-pill"]'), null);
  }

  // 4D-4. Regression #59.3: contextmenu before selectionchange (50ms later) must NOT flash empty pill
  {
    sb.dispatchDomEvent(layer.children[2], 'contextmenu', { clientX: 170, clientY: 110 });
    sb.advanceTime(50);
    assert.strictEqual(sb.body.querySelector('[data-testid="terminal-selection-pill"]'), null,
      'emptyContextTimer (90ms) must not flash empty pill at 50ms before selectionchange arrives');
    const rC = sb.makeRange();
    rC.setStart(layer.children[2].firstChild, 15);
    rC.setEnd(layer.children[2].firstChild, 24);
    sb.setRange(rC);
    sb.doc.dispatch('selectionchange');
    sb.advanceTime(60);
    const p = sb.body.querySelector('[data-testid="terminal-selection-pill"]');
    assert.ok(p && p.getAttribute('data-pill-mode') === 'selection',
      'Late selectionchange (50ms after contextmenu) must settle cleanly into selection pill');
    sb.api.clearTerminalSelection();
  }

  // 4E. Long-press on EMPTY terminal space -> compact Paste | Select All | Full Output pill!
  sb.dispatchDomEvent(layer.children[4], 'touchstart', {
    touches: [{ clientX: 160, clientY: 220 }]
  });
  sb.advanceTime(540);
  const emptyPill = sb.body.querySelector('[data-testid="terminal-selection-pill"]');
  assert.ok(emptyPill, 'Long-press on empty terminal space must open compact Paste pill');
  assert.strictEqual(emptyPill.getAttribute('data-pill-mode'), 'empty');
  assert.strictEqual(emptyPill.querySelector('[data-testid="terminal-pill-copy-btn"]'), null, 'Empty pill omits Copy');
  assert.ok(emptyPill.querySelector('[data-testid="terminal-pill-paste-btn"]'), 'Empty pill includes Paste');
  assert.ok(emptyPill.querySelector('[data-testid="terminal-pill-select-all-btn"]'), 'Empty pill includes Select All');
  assert.ok(emptyPill.querySelector('[data-testid="terminal-pill-full-output-btn"]'), 'Empty pill includes Full Output');

  // Tap Select All in empty pill -> selects rows 0..3 (skipping trailing empty rows 4..5!)
  emptyPill.querySelector('[data-testid="terminal-pill-select-all-btn"]').click();
  assert.strictEqual(sb.api.isTerminalSelectionActive(), true);
  assert.strictEqual(
    sb.api.getTerminalSelectionText(t.term),
    'bash-5.3$ curl -fsSL https://example.com/very/long/path/install.sh | bash\nOne-time code: 3E78-1CD1\nbash-5.3$',
    'Select All must select non-empty rows and join soft wraps cleanly'
  );

  // 4F. Android native ActionMode `Paste` bridge parity: pasteFromClipboard() with 0 args
  sb.bridgeState.clipboard = 'git status';
  const pastedOk = await sb.api.pasteFromClipboard();
  assert.strictEqual(pastedOk, true);
  assert.ok(t.term._stats().pasted.includes('git status'), '0-arg pasteFromClipboard must paste into active terminal');
  assert.strictEqual(sb.api.isTerminalSelectionActive(), false, 'pasteFromClipboard must clear active selection');
  assert.strictEqual(sb.body.querySelector('[data-testid="terminal-selection-pill"]'), null, 'pasteFromClipboard must dismiss pill');
  assert.ok(sb.doc.activeElement === t.textarea, 'pasteFromClipboard must refocus terminal textarea');

  // 4G. Short tap with NO selection focuses terminal; short tap WITH selection clears without focusing!
  t.term.blur();
  assert.ok(sb.doc.activeElement !== t.textarea, 'blur must clear activeElement');
  sb.dispatchDomEvent(layer.children[0], 'touchstart', { touches: [{ clientX: 90, clientY: 80 }] });
  sb.advanceTime(60);
  sb.dispatchDomEvent(layer.children[0], 'touchend', { touches: [], changedTouches: [{ clientX: 90, clientY: 80 }] });
  sb.dispatchDomEvent(layer.children[0], 'click', { clientX: 90, clientY: 80 });
  assert.ok(sb.doc.activeElement === t.textarea, 'Clean short tap must focus terminal so keyboard opens');

  // Now show empty pill, blur keyboard, short-tap to dismiss -> must NOT refocus keyboard!
  t.term.blur();
  sb.dispatchDomEvent(layer.children[4], 'touchstart', { touches: [{ clientX: 160, clientY: 220 }] });
  sb.advanceTime(540);
  assert.ok(sb.body.querySelector('[data-testid="terminal-selection-pill"]'));
  sb.dispatchDomEvent(layer.children[0], 'touchstart', { touches: [{ clientX: 90, clientY: 80 }] });
  sb.advanceTime(50);
  sb.dispatchDomEvent(layer.children[0], 'touchend', { touches: [], changedTouches: [{ clientX: 90, clientY: 80 }] });
  sb.dispatchDomEvent(layer.children[0], 'click', { clientX: 90, clientY: 80 });
  assert.strictEqual(sb.body.querySelector('[data-testid="terminal-selection-pill"]'), null, 'Tap must dismiss floating pill');
  assert.ok(sb.doc.activeElement !== t.textarea, 'Dismissal tap must NOT pop up soft keyboard');

  // 4H. Vertical swipe scrolls smoothly and cancels any selection/pill
  t.normalCoreBuf.ybase = 4;
  t.normalCoreBuf.ydisp = 4;
  sb.dispatchDomEvent(layer.children[0], 'touchstart', { touches: [{ clientX: 180, clientY: 200 }] });
  sb.dispatchDomEvent(layer.children[0], 'touchmove', { touches: [{ clientX: 180, clientY: 260 }] });
  sb.dispatchDomEvent(layer.children[0], 'touchend', { touches: [], changedTouches: [{ clientX: 180, clientY: 260 }] });
  assert.ok(t.term._stats().scrollDeltas.some((d) => d < 0), 'Vertical swipe down must scroll terminal scrollback up');
  sb.advanceTime(600);
  assert.strictEqual(sb.body.querySelector('[data-testid="terminal-selection-pill"]'), null,
    'Vertical swipe must cancel empty-space long-press timer');

  // 4H-2. Regression M16: hold-and-drag text selection must NOT be hijacked or cleared by scroll.js
  {
    const deltasBefore = t.term._stats().scrollDeltas.length;
    sb.dispatchDomEvent(layer.children[0], 'touchstart', { touches: [{ clientX: 120, clientY: 160 }] });
    // Simulate Chromium GestureLongPress firing selectionchange mid-touch while finger is still down
    const rHold = sb.makeRange();
    rHold.setStart(layer.children[0].firstChild, 0);
    rHold.setEnd(layer.children[0].firstChild, 8);
    rHold._rect = { left: 40, top: 150, right: 160, bottom: 170, width: 120, height: 20 };
    sb.setRange(rHold);
    sb.doc.dispatch('selectionchange');
    sb.flushRafs();
    // Now drag vertically > 8px to extend selection across rows
    const moveEv = sb.dispatchDomEvent(layer.children[1], 'touchmove', { touches: [{ clientX: 120, clientY: 220 }] });
    assert.strictEqual(moveEv.defaultPrevented, false, 'M16: hold-and-drag touchmove must not be preventDefault()ed into scroll');
    assert.strictEqual(t.term._stats().scrollDeltas.length, deltasBefore, 'M16: hold-and-drag must not scroll terminal');
    assert.strictEqual(sb.api.isTerminalSelectionActive(), true, 'M16: hold-and-drag must keep native selection active');
    sb.dispatchDomEvent(layer.children[1], 'touchend', { touches: [], changedTouches: [{ clientX: 120, clientY: 220 }] });
    assert.strictEqual(sb.api.isTerminalSelectionActive(), true, 'M16: selection must remain active after drag touchend');
  }

  // 4H-3. Regression M17: refitAllVisibleTerminals skips fitFn while selectionFrozen, repositions pill, and flushes deferred refit on clear
  {
    const sbM17 = createSandbox({ android: true, innerWidth: 390, innerHeight: 500, maxTouchPoints: 5 });
    const tm = makeClosureMinifiedTerm(sbM17, { normalLines: lines, rows: 6 });
    let fitCalls = 0;
    sbM17.api.registerTerminal(tm.term, tm.containerEl, () => {}, () => { fitCalls++; });
    sbM17.advanceTime(30); // flush initial post-registration toolbar fit
    const m17Layer = tm.screenEl.querySelector('[data-testid="terminal-select-layer"]');
    const rF = sbM17.makeRange();
    rF.setStart(m17Layer.children[0].firstChild, 0);
    rF.setEnd(m17Layer.children[0].firstChild, 8);
    rF._rect = { left: 40, top: 150, right: 160, bottom: 170, width: 120, height: 20 };
    sbM17.setRange(rF);
    sbM17.doc.dispatch('selectionchange');
    sbM17.flushRafs();
    const fitBeforeResize = fitCalls;
    // Simulate Gboard closing -> visualViewport grows from 500 to 844
    sbM17.fireViewportResize(844);
    sbM17.advanceTime(120);
    assert.strictEqual(fitCalls, fitBeforeResize, 'M17: refitAllVisibleTerminals must skip fitFn while selectionFrozen is true');
    assert.ok(sbM17.body.querySelector('[data-testid="terminal-selection-pill"]'), 'M17: selection pill remains visible after viewport resize');
    // Clearing selection must flush the deferred refit once
    sbM17.win.__agHandleAndroidBack();
    assert.strictEqual(fitCalls, fitBeforeResize + 1, 'M17: clearing selection must flush deferred fitFn');
  }

  // 4H-4. Regression L15: sticky Ctrl input handler must ignore deleteContentBackward with residual textarea.value
  {
    const sbL15 = createSandbox({ android: true, innerWidth: 390, innerHeight: 844, maxTouchPoints: 5 });
    const tl = makeClosureMinifiedTerm(sbL15, { normalLines: lines, rows: 6 });
    const sent = [];
    tl.term.input = (seq) => { sent.push(seq); };
    sbL15.api.registerTerminal(tl.term, tl.containerEl, () => {}, () => {});
    const ctrlBtn = sbL15.body.querySelector('[data-term-key="ctrl"]')
      || sbL15.body.querySelectorAll('button').find((b) => b.textContent === 'Ctrl');
    assert.ok(ctrlBtn, 'Ctrl toolbar button must exist');
    sbL15.dispatchDomEvent(ctrlBtn, 'click');
    tl.textarea.value = 'c';
    sbL15.dispatchDomEvent(tl.textarea, 'input', { inputType: 'deleteContentBackward', data: null });
    assert.strictEqual(sent.length, 0, 'L15: deleteContentBackward must not consume residual textarea text as Ctrl+C');
    // Subsequent real char input still fires Ctrl+C
    sbL15.dispatchDomEvent(tl.textarea, 'input', { inputType: 'insertText', data: 'c' });
    assert.strictEqual(sent[0], '\x03', 'L15: sticky Ctrl must still send Ctrl+C on real insertText');
  }

  // 4I. Touching outside terminal (e.g. Conversation) resets native terminal context to false (deduped)
  const convEl = sb.makeEl('div');
  convEl.setAttribute('data-testid', 'chat-container');
  sb.body.appendChild(convEl);
  sb.dispatchDomEvent(convEl, 'touchstart', { touches: [{ clientX: 100, clientY: 100 }] });
  assert.strictEqual(
    sb.bridgeState.terminalContextCalls[sb.bridgeState.terminalContextCalls.length - 1],
    false,
    'Touching Conversation outside terminal must call setTerminalContextActive(token, false)'
  );
  const countAfterFalse = sb.bridgeState.terminalContextCalls.length;
  sb.dispatchDomEvent(convEl, 'touchstart', { touches: [{ clientX: 110, clientY: 110 }] });
  assert.strictEqual(sb.bridgeState.terminalContextCalls.length, countAfterFalse,
    'setTerminalContextActive must be deduped on unchanged state');

  // 4J. Select & Copy bottom sheet: never empty on Closure-minified buffer, blurs keyboard, has Paste button
  t.term.focus();
  assert.ok(sb.doc.activeElement === t.textarea, 'textarea must be focused before opening sheet');
  assert.strictEqual(sb.api.openSelectModal(t.term), true);
  assert.ok(sb.doc.activeElement !== t.textarea, 'openSelectCopyModal must blur terminal/keyboard');
  const pre = sb.body.querySelector('[data-testid="terminal-select-copy-text"]');
  assert.ok(pre && !pre.textContent.includes('(Terminal output is empty)'),
    `Select & Copy sheet must NEVER show empty placeholder when buffer has text, got: ${pre && pre.textContent}`);
  assert.ok(pre.textContent.includes('https://example.com/very/long/path/install.sh'),
    'Select & Copy sheet must display rejoined soft-wrapped text');
  const sheetPasteBtn = sb.body.querySelector('[data-testid="terminal-sheet-paste-btn"]');
  assert.ok(sheetPasteBtn, 'Select & Copy sheet must include a Paste button');
  sb.bridgeState.clipboard = 'sheet-pasted-cmd';
  sheetPasteBtn.click();
  await Promise.resolve();
  assert.strictEqual(sb.body.querySelector('[data-testid="terminal-select-copy-sheet"]'), null, 'Sheet Paste must close sheet');
  assert.ok(t.term._stats().pasted.includes('sheet-pasted-cmd'), 'Sheet Paste must paste clipboard into terminal');

  // ============================================================================
  // 5. Desktop / Mouse Safety + Chromium <105 CSS Safety
  // ============================================================================
  const desk = createSandbox({ android: false, innerWidth: 1440, innerHeight: 900, maxTouchPoints: 0 });
  const td = makeClosureMinifiedTerm(desk, { normalLines: lines, rows: 6 });
  desk.api.registerTerminal(td.term, td.containerEl, () => {}, () => {});
  const deskLayer = td.screenEl.querySelector('[data-testid="terminal-select-layer"]');
  assert.strictEqual(deskLayer.classList.contains('active'), false, 'Desktop browser must NOT activate touch selection overlay');
  assert.strictEqual(td.xtermEl.classList.contains('agy-term-native-select'), false);
  desk.dispatchDomEvent(td.xtermEl, 'mousedown', { button: 0 });
  desk.dispatchDomEvent(td.xtermEl, 'contextmenu', { button: 2 });
  assert.strictEqual(td.term._stats().xtermMouseDownReached, 1, 'Desktop mousedown must reach xterm untouched');
  assert.strictEqual(td.term._stats().xtermContextMenuReached, 1, 'Desktop contextmenu must reach xterm untouched');

  // CSS sanity & Chromium <105 safety (balanced braces, zero :has())
  const styleEl = sb.doc.getElementById('agy-terminal-mobile-styles');
  assert.ok(styleEl && styleEl.textContent.length > 1000, 'Terminal mobile styles must be injected');
  const css = styleEl.textContent;
  assert.ok(!css.includes(':has('), 'CSS must not use :has() for Chromium <105 compatibility');
  let depth = 0;
  for (const ch of css) {
    if (ch === '{') depth++;
    else if (ch === '}') {
      depth--;
      assert.ok(depth >= 0, 'Unbalanced closing brace in terminal_mobile styles');
    }
  }
  assert.strictEqual(depth, 0, 'Unbalanced braces in terminal_mobile styles');

  console.log('test_terminal_mobile: OK');
})().catch((err) => {
  console.error(err);
  process.exit(1);
});
EOF
