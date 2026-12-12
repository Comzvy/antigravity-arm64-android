#!/usr/bin/env bash
# Automated verification for Image & Diagram Zoom/Pan (patches/media_zoom.js).
set -euo pipefail

WEB_DIR="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
GEN_MEDIA_ZOOM="$WEB_DIR/generated/patches/media_zoom.js"

need_build=0
if [ ! -f "$GEN_MEDIA_ZOOM" ]; then
    need_build=1
else
    for srcf in "$WEB_DIR/src/patches/media_zoom/"*.js "$WEB_DIR/src.manifest"; do
        if [ -f "$srcf" ] && [ "$srcf" -nt "$GEN_MEDIA_ZOOM" ]; then
            need_build=1
            break
        fi
    done
fi
if [ "$need_build" -eq 1 ]; then
    bash "$WEB_DIR/build.sh" >/dev/null
fi

[ -s "$GEN_MEDIA_ZOOM" ] || { echo "Missing generated bundle: $GEN_MEDIA_ZOOM" >&2; exit 1; }
grep -Fq 'src="./generated/patches/media_zoom.js"' "$WEB_DIR/index.html" || {
    echo "media_zoom.js script tag missing in web/index.html" >&2; exit 1; }

# Ensure media_zoom.js loads before bridge.core.js and deferred main.js in index.html
mz_line="$(grep -n 'generated/patches/media_zoom.js' "$WEB_DIR/index.html" | head -n1 | cut -d: -f1)"
bridge_line="$(grep -n 'generated/bridge.core.js' "$WEB_DIR/index.html" | head -n1 | cut -d: -f1)"
main_line="$(grep -n 'generated/main.js' "$WEB_DIR/index.html" | head -n1 | cut -d: -f1)"
[ "$mz_line" -lt "$bridge_line" ] && [ "$mz_line" -lt "$main_line" ] || {
    echo "media_zoom.js must load before bridge.core.js and main.js in web/index.html" >&2; exit 1; }

grep -Fq 'media_zoom/' "$WEB_DIR/README.md" || {
    echo "web/README.md missing media_zoom/ documentation" >&2; exit 1; }

if command -v node >/dev/null 2>&1; then
    node --check "$GEN_MEDIA_ZOOM"
    node - "$GEN_MEDIA_ZOOM" "$WEB_DIR/main.js" <<'EOF'
const assert = require('assert');
const fs = require('fs');
const vm = require('vm');

const mediaZoomCode = fs.readFileSync(process.argv[2], 'utf8');
const mainJs = fs.readFileSync(process.argv[3], 'utf8');

// ---------------------------------------------------------------------------
// Minimal DOM + Event + Clock harness for deterministic tests
// ---------------------------------------------------------------------------
function createClassList(el) {
  const set = new Set();
  const sync = () => { el._className = Array.from(set).join(' '); };
  return {
    add(...names) { for (const n of names) if (n) set.add(n); sync(); },
    remove(...names) { for (const n of names) set.delete(n); sync(); },
    contains(n) { return set.has(n); },
    _syncFromString(str) {
      set.clear();
      for (const tok of String(str || '').split(/\s+/)) if (tok) set.add(tok);
    },
  };
}

function matchesSimple(el, sel) {
  sel = sel.trim();
  if (!sel) return false;
  // Support :not([attr])
  const notMatch = /^(.*):not\(\[([^\]=]+)\]\)$/.exec(sel);
  if (notMatch) {
    if (el.hasAttribute(notMatch[2])) return false;
    sel = notMatch[1].trim();
  }
  // Handle tag + optional [attr] or .class chains
  const parts = [];
  const re = /([a-zA-Z0-9_-]+)|(\.[a-zA-Z0-9_-]+)|(#[a-zA-Z0-9_-]+)|(\[[^\]=]+(?:="[^"]*")?\])/g;
  let m;
  let consumed = '';
  while ((m = re.exec(sel)) !== null) {
    parts.push(m[0]);
    consumed += m[0];
  }
  if (consumed !== sel || parts.length === 0) return false;
  for (const p of parts) {
    if (p.startsWith('.')) {
      if (!el.classList.contains(p.slice(1))) return false;
    } else if (p.startsWith('#')) {
      if (el.id !== p.slice(1)) return false;
    } else if (p.startsWith('[')) {
      const am = /^\[([^\]=]+)(?:="([^"]*)")?\]$/.exec(p);
      if (!am) return false;
      const k = am[1];
      const v = am[2];
      if (!el.hasAttribute(k)) return false;
      if (v !== undefined && el.getAttribute(k) !== v) return false;
    } else {
      if ((el.tagName || '').toLowerCase() !== p.toLowerCase()) return false;
    }
  }
  return true;
}

function matchesSelector(el, selectorList) {
  if (!el || el.nodeType !== 1) return false;
  for (const raw of String(selectorList).split(',')) {
    const sel = raw.trim();
    if (!sel) continue;
    // Direct descendant `a > b` or space descendant not needed for simple tests, handle simple tokens
    if (matchesSimple(el, sel)) return true;
  }
  return false;
}

function createHarness({ isRemoteControl = false, useHead = true, token = 'tok-mz-789' } = {}) {
  let fakeNow = 10000;
  let nextTimerId = 1;
  const timers = new Map();
  const haptics = [];
  const listenerCounts = { win: 0, doc: 0 };

  function makeEventTarget(counterKey) {
    const map = new Map(); // `${type}:${capture}` -> Set(fn)
    return {
      _listeners: map,
      addEventListener(type, fn, opts) {
        const cap = typeof opts === 'boolean' ? opts : Boolean(opts && opts.capture);
        const key = `${type}:${cap}`;
        if (!map.has(key)) map.set(key, new Set());
        if (!map.get(key).has(fn)) {
          map.get(key).add(fn);
          if (counterKey) listenerCounts[counterKey]++;
        }
      },
      removeEventListener(type, fn, opts) {
        const cap = typeof opts === 'boolean' ? opts : Boolean(opts && opts.capture);
        const key = `${type}:${cap}`;
        if (map.has(key) && map.get(key).delete(fn)) {
          if (counterKey) listenerCounts[counterKey]--;
        }
      },
      dispatch(type, ev = {}, { captureOnly = false } = {}) {
        const event = Object.assign({
          type,
          target: this,
          currentTarget: this,
          defaultPrevented: false,
          cancelable: true,
          _stopped: false,
          _immediateStopped: false,
          preventDefault() { this.defaultPrevented = true; },
          stopPropagation() { this._stopped = true; },
          stopImmediatePropagation() { this._stopped = true; this._immediateStopped = true; },
        }, ev);
        const invokeOn = (node, cap) => {
          const set = node._listeners && node._listeners.get(`${type}:${cap}`);
          if (!set) return;
          event.currentTarget = node;
          for (const fn of Array.from(set)) {
            if (event._immediateStopped) break;
            fn.call(node, event);
          }
        };
        // Real DOM ancestor path propagation (doc -> ... -> target) for Elements
        if (this.nodeType === 1) {
          const ancestors = [];
          let cur = this.parentNode;
          while (cur) {
            ancestors.unshift(cur);
            cur = cur.parentNode;
          }
          if (this.ownerDocument && ancestors[0] !== this.ownerDocument) {
            ancestors.unshift(this.ownerDocument);
          }
          // 1. Capture phase on ancestors
          for (const anc of ancestors) {
            if (event._stopped) break;
            invokeOn(anc, true);
          }
          // 2. AT_TARGET phase on this element (capture then bubble)
          if (!event._stopped) {
            invokeOn(this, true);
            if (!captureOnly && !event._immediateStopped) {
              invokeOn(this, false);
            }
          }
          // 3. Bubble phase on ancestors
          if (!captureOnly && !event._stopped) {
            for (let i = ancestors.length - 1; i >= 0; i--) {
              if (event._stopped) break;
              invokeOn(ancestors[i], false);
            }
          }
          return event;
        }
        const phases = captureOnly ? [true] : [true, false];
        for (const cap of phases) {
          if (event._immediateStopped) break;
          invokeOn(this, cap);
        }
        return event;
      },
    };
  }

  function makeElement(tag, ownerDoc) {
    const attrs = {};
    const target = makeEventTarget(null);
    const el = {
      _listeners: target._listeners,
      addEventListener: target.addEventListener,
      removeEventListener: target.removeEventListener,
      dispatch: target.dispatch,
      nodeType: 1,
      tagName: String(tag).toUpperCase(),
      ownerDocument: ownerDoc,
      parentNode: null,
      get parentElement() { return this.parentNode && this.parentNode.nodeType === 1 ? this.parentNode : null; },
      children: [],
      get firstElementChild() { return this.children[0] || null; },
      style: {},
      _className: '',
      get className() { return this._className; },
      set className(v) { this._className = String(v || ''); this.classList._syncFromString(this._className); },
      id: '',
      textContent: '',
      disabled: false,
      src: '',
      alt: '',
      complete: true,
      naturalWidth: 0,
      naturalHeight: 0,
      offsetWidth: 0,
      offsetHeight: 0,
      clientWidth: 0,
      clientHeight: 0,
      _rect: { left: 0, top: 0, width: 0, height: 0 },
      _connected: false,
      get isConnected() {
        let cur = this;
        while (cur) {
          if (cur === ownerDoc.documentElement || cur === ownerDoc.body || cur === ownerDoc.head) return true;
          cur = cur.parentNode;
        }
        return this._connected;
      },
      setAttribute(k, v) {
        attrs[k] = String(v);
        if (k === 'id') this.id = String(v);
        if (k === 'class') this.className = String(v);
        if (k === 'src') this.src = String(v);
        if (k === 'alt') this.alt = String(v);
      },
      getAttribute(k) {
        if (k === 'id' && this.id) return this.id;
        if (k === 'class') return this._className;
        if (k === 'src' && !(k in attrs) && this.src) return this.src;
        if (k === 'alt' && !(k in attrs) && this.alt) return this.alt;
        return k in attrs ? attrs[k] : null;
      },
      hasAttribute(k) { return k in attrs; },
      removeAttribute(k) { delete attrs[k]; },
      appendChild(child) {
        if (child.parentNode) child.parentNode.removeChild(child);
        child.parentNode = this;
        this.children.push(child);
        return child;
      },
      insertBefore(child, ref) {
        if (child.parentNode) child.parentNode.removeChild(child);
        child.parentNode = this;
        const idx = this.children.indexOf(ref);
        if (idx >= 0) this.children.splice(idx, 0, child);
        else this.children.push(child);
        return child;
      },
      removeChild(child) {
        const idx = this.children.indexOf(child);
        if (idx >= 0) this.children.splice(idx, 1);
        child.parentNode = null;
        return child;
      },
      contains(node) {
        let cur = node;
        while (cur) {
          if (cur === this) return true;
          cur = cur.parentNode;
        }
        return false;
      },
      closest(sel) {
        let cur = this;
        while (cur && cur.nodeType === 1) {
          if (matchesSelector(cur, sel)) return cur;
          cur = cur.parentNode;
        }
        return null;
      },
      matches(sel) { return matchesSelector(this, sel); },
      querySelectorAll(sel) {
        const out = [];
        const walk = (node) => {
          for (const ch of node.children) {
            if (matchesSelector(ch, sel)) out.push(ch);
            walk(ch);
          }
        };
        walk(this);
        return out;
      },
      querySelector(sel) { return this.querySelectorAll(sel)[0] || null; },
      getBoundingClientRect() {
        return {
          left: this._rect.left,
          top: this._rect.top,
          width: this._rect.width || this.offsetWidth || this.clientWidth,
          height: this._rect.height || this.offsetHeight || this.clientHeight,
          right: this._rect.left + (this._rect.width || this.offsetWidth || this.clientWidth),
          bottom: this._rect.top + (this._rect.height || this.offsetHeight || this.clientHeight),
        };
      },
      click() {
        return this.dispatch('click', { button: 0 });
      },
      focus() {},
      cloneNode() {
        const c = makeElement(this.tagName, ownerDoc);
        Object.assign(c, { offsetWidth: this.offsetWidth, offsetHeight: this.offsetHeight, _rect: { ...this._rect } });
        c.outerHTML = `<svg xmlns="http://www.w3.org/2000/svg" width="${this._rect.width || 200}" height="${this._rect.height || 100}"><rect/></svg>`;
        return c;
      },
    };
    el.classList = createClassList(el);
    return el;
  }

  const docTarget = makeEventTarget('doc');
  const winTarget = makeEventTarget('win');

  const doc = Object.assign(docTarget, {
    readyState: 'complete',
    createElement(tag) { return makeElement(tag, doc); },
    createElementNS(_ns, tag) { return makeElement(tag, doc); },
    querySelectorAll(sel) { return this.documentElement.querySelectorAll(sel); },
    querySelector(sel) { return this.documentElement.querySelector(sel); },
    getElementById(id) { return this.querySelector('#' + id); },
    dispatchEvent(ev) { return this.dispatch(ev.type || 'keydown', ev); },
  });

  doc.documentElement = makeElement('html', doc);
  doc.head = useHead ? makeElement('head', doc) : null;
  if (doc.head) doc.documentElement.appendChild(doc.head);
  doc.body = makeElement('body', doc);
  doc.documentElement.appendChild(doc.body);

  const win = Object.assign(winTarget, {
    document: doc,
    __APP_CONFIG__: isRemoteControl ? { isRemoteControl: true } : {},
    __AG_NATIVE_BRIDGE_TOKEN__: token,
    Android: isRemoteControl ? null : {
      performHapticFeedback(tok, type) { haptics.push([tok, type]); },
    },
    getSelection() { return { toString: () => '' }; },
  });
  doc.defaultView = win;

  const setTimer = (fn, ms, repeat = false) => {
    const id = nextTimerId++;
    timers.set(id, { fn, at: fakeNow + (ms || 0), ms: ms || 0, repeat });
    return id;
  };
  const clearTimer = (id) => { timers.delete(id); };
  const advanceTime = (ms) => {
    const target = fakeNow + ms;
    while (true) {
      let earliest = null;
      let earliestId = null;
      for (const [id, t] of timers.entries()) {
        if (t.at <= target && (!earliest || t.at < earliest.at)) {
          earliest = t;
          earliestId = id;
        }
      }
      if (!earliest) break;
      fakeNow = earliest.at;
      if (earliest.repeat) earliest.at = fakeNow + earliest.ms;
      else timers.delete(earliestId);
      earliest.fn(fakeNow);
    }
    fakeNow = target;
  };

  class FakeMutationObserver {
    constructor(cb) { this.cb = cb; }
    observe() {}
    disconnect() {}
  }

  const ctx = {
    window: win,
    document: doc,
    navigator: { clipboard: { writeText: () => Promise.resolve() } },
    performance: { now: () => fakeNow },
    Date: Object.assign(function (...a) { return new Date(...a); }, { now: () => fakeNow }),
    setTimeout: (fn, ms) => setTimer(fn, ms, false),
    clearTimeout: clearTimer,
    setInterval: (fn, ms) => setTimer(fn, ms, true),
    clearInterval: clearTimer,
    requestAnimationFrame: (fn) => setTimer(() => fn(fakeNow), 16, false),
    cancelAnimationFrame: clearTimer,
    MutationObserver: FakeMutationObserver,
    KeyboardEvent: function (type, init) { return Object.assign({ type }, init); },
    console,
  };
  vm.createContext(ctx);
  vm.runInContext(mediaZoomCode, ctx);

  return { win, doc, haptics, listenerCounts, advanceTime, setNow: (t) => { fakeNow = t; }, api: win.__agMediaZoom };
}

// ===========================================================================
// 1. Upstream main.js DOM anchor verification
// ===========================================================================
const upstreamAnchors = [
  '"data-testid":"media-modal"',
  '"data-testid":"media-modal-stage"',
  '"data-testid":"media-modal-image"',
  '"data-testid":"media-modal-zoom-controls"',
  '"data-testid":"media-modal-copy"',
  '"data-testid":"media-modal-download"',
  '"data-testid":"media-modal-close"',
  '"data-testid":"zoomable-media-viewport"',
  '"data-testid":"media-viewport-toolbar"',
  '"data-testid":"media-viewport-stage"',
  '"data-testid":"image-file-viewer"',
  '"data-testid":"context-menu-popup"',
  'mermaid-wrapper relative my-4',
];
for (const anchor of upstreamAnchors) {
  assert.ok(mainJs.includes(anchor), `upstream main.js anchor missing: ${anchor}`);
}

// ===========================================================================
// 2. Installation, idempotency, Remote Control support & CSS theme neutrality
// ===========================================================================
const localEnv = createHarness({ isRemoteControl: false, useHead: true });
assert.strictEqual(localEnv.api.installed, true, 'mediaZoom API must be installed');
assert.strictEqual(localEnv.win.AGY.mediaZoom, localEnv.api, 'AGY.mediaZoom alias must match');
assert.strictEqual(localEnv.api.MIN_ZOOM, 0.25);
assert.strictEqual(localEnv.api.MAX_ZOOM, 10);
assert.strictEqual(localEnv.api.install(localEnv.win, localEnv.doc), false, 'repeat install must be idempotent');

const styleEl = localEnv.doc.getElementById('agy-media-zoom-styles');
assert.ok(styleEl, 'style element must be injected');
const css = styleEl.textContent;
assert.ok(css.length > 1000, 'generated CSS must be substantial');

// Brace/paren balance
let braceDepth = 0;
let parenDepth = 0;
for (const ch of css) {
  if (ch === '{') braceDepth++;
  else if (ch === '}') { braceDepth--; assert.ok(braceDepth >= 0, 'unbalanced } in media_zoom CSS'); }
  else if (ch === '(') parenDepth++;
  else if (ch === ')') { parenDepth--; assert.ok(parenDepth >= 0, 'unbalanced ) in media_zoom CSS'); }
}
assert.strictEqual(braceDepth, 0, 'unclosed { in media_zoom CSS');
assert.strictEqual(parenDepth, 0, 'unclosed ( in media_zoom CSS');

// Strict CSS theme neutrality (no hardcoded hex/rgb/hsl colors) & Chromium <105/<111 safety
assert.ok(!/#[0-9a-fA-F]{3,8}\b/.test(css), 'media_zoom CSS must not hardcode hex colors');
assert.ok(!/\brgba?\s*\(/i.test(css), 'media_zoom CSS must not hardcode rgb/rgba colors');
assert.ok(!/\bhsla?\s*\(/i.test(css), 'media_zoom CSS must not hardcode hsl/hsla colors');
assert.ok(!css.includes(':has('), 'media_zoom CSS must avoid :has() for Chromium <105 compatibility');
assert.ok(css.includes('.agy-mz-upstream-zoom-hidden'), 'media_zoom CSS must hide upstream viewport zoom controls via explicit helper class');
assert.ok(css.includes('background: var(--background);\n  background: color-mix(in srgb, var(--background) 82%, transparent);'),
  'media_zoom lightbox overlay must declare fallback background before color-mix()');
assert.ok(css.includes('var(--card)') && css.includes('var(--foreground)') && css.includes('var(--border)'),
  'media_zoom CSS must use native Antigravity theme tokens');
assert.ok(css.includes('touch-action: none !important;'), 'viewer stage must enforce touch-action: none');
assert.ok(css.includes('@media (max-width: 640px)'), 'mobile viewport media query must be present');

// CSS must suppress Android WebView native long-press image callout on modal, stage, overlay, and media
function assertCssBlockContains(cssText, selector, decl) {
  const idx = cssText.indexOf(selector + ' {');
  assert.ok(idx >= 0, `CSS selector missing: ${selector}`);
  const end = cssText.indexOf('}', idx);
  assert.ok(end > idx, `CSS block unclosed for: ${selector}`);
  const block = cssText.slice(idx, end);
  assert.ok(block.includes(decl), `CSS block ${selector} must include ${decl}`);
}
assertCssBlockContains(css, '[data-testid="media-modal"].agy-mz-enhanced:not([data-closed])', '-webkit-touch-callout: none !important;');
assertCssBlockContains(css, '[data-testid="media-modal"].agy-mz-enhanced [data-testid="media-modal-stage"]', '-webkit-touch-callout: none !important;');
assertCssBlockContains(css, '[data-testid="media-modal"].agy-mz-enhanced [data-testid="media-modal-image"]', '-webkit-touch-callout: none !important;');
assertCssBlockContains(css, '[data-testid="zoomable-media-viewport"].agy-mz-viewport-enhanced [data-testid="image-file-viewer"] img', '-webkit-touch-callout: none !important;');
assertCssBlockContains(css, '.agy-mz-overlay', '-webkit-touch-callout: none !important;');
assertCssBlockContains(css, '.agy-mz-stage', '-webkit-touch-callout: none !important;');
assertCssBlockContains(css, '.agy-mz-media-img', '-webkit-touch-callout: none !important;');

// Remote Control mode without document.head also installs cleanly
const remoteEnv = createHarness({ isRemoteControl: true, useHead: false });
assert.strictEqual(remoteEnv.api.installed, true, 'must install cleanly in Remote Control without document.head');
assert.ok(remoteEnv.doc.getElementById('agy-media-zoom-styles'), 'style must inject into documentElement when head is null');

// ===========================================================================
// 3. Pure gesture math verification (pinch midpoint, pan bounds, double-tap,
//    zoom limits/steps, actual size, wheel, inertia)
// ===========================================================================
const M = localEnv.api.math;

// 3a. Zoom limits & steps (25% .. 1000%, well past upstream 400%)
assert.strictEqual(M.clampZoom(0.05), 0.25);
assert.strictEqual(M.clampZoom(25), 10);
assert.strictEqual(M.clampZoom(6.5), 6.5);
assert.strictEqual(M.getNextZoomStep(4, 1), 6, 'zoom in must step past 400% to 600%');
assert.strictEqual(M.getNextZoomStep(6, 1), 8);
assert.strictEqual(M.getNextZoomStep(8, 1), 10);
assert.strictEqual(M.getNextZoomStep(10, 1), 10);
assert.strictEqual(M.getNextZoomStep(0.5, -1), 0.25);
assert.strictEqual(M.getNextZoomStep(0.25, -1), 0.25);

// 3b. Pan bounds clamping for wide Mermaid flowchart (348x70 on 360x680 portrait mobile)
const wideFitBounds = M.computePanBounds(360, 680, 348, 70, 1);
assert.deepStrictEqual({ ...wideFitBounds }, { maxX: 0, maxY: 0 }, 'at Fit 1x pan bounds must be locked at 0');

const wide4xBounds = M.computePanBounds(360, 680, 348, 70, 4);
assert.ok(wide4xBounds.maxX > 500, `wide diagram at 400% must pan edge-to-edge horizontally, got maxX=${wide4xBounds.maxX}`);
assert.strictEqual(wide4xBounds.maxY, 0, 'wide diagram shorter than stage height must stay vertically centered');

const wide10xBounds = M.computePanBounds(360, 680, 348, 70, 10);
assert.ok(wide10xBounds.maxX > 1500, 'wide diagram at 1000% must allow full horizontal pan');
assert.ok(wide10xBounds.maxY > 0, 'wide diagram taller than stage at 1000% must allow vertical pan');

const clampedOffscreen = M.clampPan(99999, -99999, 360, 680, 348, 70, 10);
assert.strictEqual(clampedOffscreen.x, wide10xBounds.maxX, 'pan X must clamp to +maxX');
assert.strictEqual(clampedOffscreen.y, -wide10xBounds.maxY, 'pan Y must clamp to -maxY');

// 3c. Pinch midpoint anchoring (exact content point glued under moving midpoint)
const squareMetrics = { stageW: 360, stageH: 680, baseW: 340, baseH: 340, naturalW: 1200, naturalH: 1200 };
const startState = { scale: 2, tx: -40, ty: 20 };
const startMid = { x: 60, y: -50 };
const currMid = { x: 80, y: -30 };
// Content point under startMid: p = (startMid - t0) / s0 = (50, -35)
const px = (startMid.x - startState.tx) / startState.scale;
const py = (startMid.y - startState.ty) / startState.scale;
const pinched = M.computePinchTransform(startState, startMid, 100, currMid, 200, squareMetrics);
assert.strictEqual(pinched.scale, 4, 'doubling finger distance must double scale from 2x to 4x');
// Check where p maps: q = s1 * p + t1 should equal currMid (within bounds)
assert.ok(Math.abs(pinched.scale * px + pinched.tx - currMid.x) < 1e-6, 'pinch must anchor X at moving midpoint');
assert.ok(Math.abs(pinched.scale * py + pinched.ty - currMid.y) < 1e-6, 'pinch must anchor Y at moving midpoint');

// Zero-distance guard must not produce NaN
const safeZeroPinch = M.computePinchTransform({ scale: 1, tx: 0, ty: 0 }, { x: 0, y: 0 }, 0, { x: 10, y: 10 }, 0, squareMetrics);
assert.ok(Number.isFinite(safeZeroPinch.scale) && Number.isFinite(safeZeroPinch.tx), 'zero pinch dist must remain finite');

// 3d. Double-tap smart zoom & reset
const mermaidMetrics = { stageW: 360, stageH: 680, baseW: 348, baseH: 70, naturalW: 1600, naturalH: 320 };
const dtMermaid = M.computeSmartDoubleTapScale({ scale: 1, tx: 0, ty: 0 }, mermaidMetrics);
assert.strictEqual(dtMermaid.isReset, false);
assert.ok(dtMermaid.targetScale >= 3.0 && dtMermaid.targetScale <= 4.5,
  `wide Mermaid double-tap should pick readable 3x-4.5x zoom, got ${dtMermaid.targetScale}`);

const dtNormal = M.computeSmartDoubleTapScale({ scale: 1, tx: 0, ty: 0 }, { stageW: 360, stageH: 680, baseW: 340, baseH: 340, naturalW: 600, naturalH: 600 });
assert.strictEqual(dtNormal.isReset, false);
assert.strictEqual(dtNormal.targetScale, 2.5);

const dtReset = M.computeSmartDoubleTapScale({ scale: 3.5, tx: -120, ty: 0 }, mermaidMetrics);
assert.deepStrictEqual({ ...dtReset }, { targetScale: 1, isReset: true }, 'double-tap when zoomed in must reset to Fit');

const dtResetZoomedOut = M.computeSmartDoubleTapScale({ scale: 0.5, tx: 0, ty: 0 }, mermaidMetrics);
assert.deepStrictEqual({ ...dtResetZoomedOut }, { targetScale: 1, isReset: true }, 'double-tap when zoomed out must reset to Fit');

// 3e. 1:1 actual size computation
const actualMermaid = M.computeActualSizeScale(mermaidMetrics);
assert.ok(Math.abs(actualMermaid - 4.6) < 0.05, `expected ~4.6x native 1:1 for 1600/348 Mermaid, got ${actualMermaid}`);
assert.strictEqual(M.computeActualSizeScale({ baseW: 340, baseH: 340, naturalW: 300, naturalH: 300 }), 2.5);

// 3f. Inertia physics decays and clamps cleanly at edge
let inertiaState = { scale: 4, tx: 0, ty: 0 };
let ivx = 2.0;
let ivy = 0;
let steps = 0;
while (steps < 300) {
  const res = M.stepInertia(inertiaState, ivx, ivy, 16.67, mermaidMetrics);
  inertiaState = { scale: 4, tx: res.tx, ty: res.ty };
  ivx = res.vx;
  ivy = res.vy;
  steps++;
  if (res.done) break;
}
assert.ok(inertiaState.tx > 0 && inertiaState.tx <= wide4xBounds.maxX, 'inertia must advance within bounds');
assert.strictEqual(ivx, 0, 'inertia must terminate with zero velocity');

// ===========================================================================
// 4. Inline DOM filtering (must inspect content media, NEVER hijack UI chrome)
// ===========================================================================
function makeNodeIn(doc, parent, tag, attrs = {}, rect = { width: 300, height: 200 }, extra = {}) {
  const el = doc.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) el.setAttribute(k, v);
  el._rect = { left: 0, top: 0, width: rect.width, height: rect.height };
  el.offsetWidth = rect.width;
  el.offsetHeight = rect.height;
  Object.assign(el, extra);
  parent.appendChild(el);
  return el;
}

const fdoc = localEnv.doc;
const prose = makeNodeIn(fdoc, fdoc.body, 'div', { class: 'prose' }, { width: 360, height: 600 });

// Eligible: inline Markdown image with explicit width/height (not wrapped in upstream trigger)
const goodImg = makeNodeIn(fdoc, prose, 'img', { src: 'data:image/png;base64,AAA', alt: 'Architecture photo' }, { width: 320, height: 180 }, { naturalWidth: 800, naturalHeight: 450 });
assert.strictEqual(localEnv.api.isInspectableInlineMedia(goodImg), true, 'eligible inline Markdown img must pass');

// Eligible: substantial inline SVG diagram inside .prose
const goodSvg = makeNodeIn(fdoc, prose, 'svg', { 'aria-label': 'System flow' }, { width: 280, height: 140 });
assert.strictEqual(localEnv.api.isInspectableInlineMedia(goodSvg), true, 'substantial content inline SVG must pass');
const svgChild = makeNodeIn(fdoc, goodSvg, 'rect', {}, { width: 50, height: 30 });
assert.strictEqual(localEnv.api.findInspectableInlineTarget(svgChild), goodSvg, 'tapping SVG child must resolve to parent SVG');

// Rejected: <= 48px small icons / images
const tiny48 = makeNodeIn(fdoc, prose, 'img', { src: 'https://example.com/a.png', alt: 'small' }, { width: 48, height: 48 }, { naturalWidth: 48, naturalHeight: 48 });
assert.strictEqual(localEnv.api.isInspectableInlineMedia(tiny48), false, '48x48 image must be rejected');
const tiny40x100 = makeNodeIn(fdoc, prose, 'img', { src: 'https://example.com/b.png' }, { width: 40, height: 100 });
assert.strictEqual(localEnv.api.isInspectableInlineMedia(tiny40x100), false, 'width <= 48px must be rejected');

// Rejected: avatars, badges, icons, aria-hidden, broken images, data-agy-no-zoom
const avatarImg = makeNodeIn(fdoc, prose, 'img', { src: 'https://example.com/u.png', class: 'rounded-full avatar', alt: 'User avatar' }, { width: 64, height: 64 });
assert.strictEqual(localEnv.api.isInspectableInlineMedia(avatarImg), false, 'avatar image must be rejected');
const badgeImg = makeNodeIn(fdoc, prose, 'img', { src: 'https://example.com/b.png', class: 'status-badge' }, { width: 80, height: 60 });
assert.strictEqual(localEnv.api.isInspectableInlineMedia(badgeImg), false, 'badge image must be rejected');
const hiddenImg = makeNodeIn(fdoc, prose, 'img', { src: 'https://example.com/h.png', 'aria-hidden': 'true' }, { width: 200, height: 200 });
assert.strictEqual(localEnv.api.isInspectableInlineMedia(hiddenImg), false, 'aria-hidden image must be rejected');
const brokenImg = makeNodeIn(fdoc, prose, 'img', { src: 'https://example.com/broken.png' }, { width: 200, height: 200 }, { complete: true, naturalWidth: 0 });
assert.strictEqual(localEnv.api.isInspectableInlineMedia(brokenImg), false, 'broken image must be rejected');
const noZoomImg = makeNodeIn(fdoc, prose, 'img', { src: 'https://example.com/nz.png', 'data-agy-no-zoom': 'true' }, { width: 240, height: 180 });
assert.strictEqual(localEnv.api.isInspectableInlineMedia(noZoomImg), false, 'data-agy-no-zoom image must be rejected');

// Rejected: images inside interactive controls (button, a[href], role=button, header)
const btn = makeNodeIn(fdoc, prose, 'button', {}, { width: 200, height: 100 });
const btnImg = makeNodeIn(fdoc, btn, 'img', { src: 'https://example.com/btn.png' }, { width: 120, height: 80 });
assert.strictEqual(localEnv.api.isInspectableInlineMedia(btnImg), false, 'image inside <button> must be rejected');

const link = makeNodeIn(fdoc, prose, 'a', { href: 'https://example.com' }, { width: 200, height: 100 });
const linkImg = makeNodeIn(fdoc, link, 'img', { src: 'https://example.com/l.png' }, { width: 160, height: 90 });
assert.strictEqual(localEnv.api.isInspectableInlineMedia(linkImg), false, 'image inside <a href> must be rejected');

// Rejected: upstream Mermaid & carousel lightbox triggers (avoid double lightbox!)
const mermaidWrap = makeNodeIn(fdoc, prose, 'div', { class: 'mermaid-wrapper', role: 'button', 'aria-label': 'Open Mermaid diagram preview' }, { width: 340, height: 120 });
const mermaidImg = makeNodeIn(fdoc, mermaidWrap, 'img', { src: 'data:image/svg+xml;base64,PHN2Zz48L3N2Zz4=', alt: 'Mermaid diagram' }, { width: 340, height: 120 });
assert.strictEqual(localEnv.api.isInspectableInlineMedia(mermaidImg), false, 'upstream Mermaid trigger must not be double-hijacked');

const carouselWrap = makeNodeIn(fdoc, prose, 'div', { 'data-carousel-media-src': 'a.png' }, { width: 340, height: 200 });
const carouselImg = makeNodeIn(fdoc, carouselWrap, 'img', { src: 'https://example.com/c.png' }, { width: 340, height: 200 });
assert.strictEqual(localEnv.api.isInspectableInlineMedia(carouselImg), false, 'upstream carousel media must not be double-hijacked');

// Rejected: inline SVG outside content scope or too small
const looseSvg = makeNodeIn(fdoc, fdoc.body, 'svg', {}, { width: 200, height: 120 });
assert.strictEqual(localEnv.api.isInspectableInlineMedia(looseSvg), false, 'SVG outside content scope must be rejected');
const smallSvg = makeNodeIn(fdoc, prose, 'svg', {}, { width: 64, height: 48 });
assert.strictEqual(localEnv.api.isInspectableInlineMedia(smallSvg), false, 'small SVG (<96x64) must be rejected');

// Rejected: plugin detail / accounts images
const pluginTab = makeNodeIn(fdoc, fdoc.body, 'div', { id: 'plugin-detail-tabpanel' }, { width: 360, height: 500 });
const pluginImg = makeNodeIn(fdoc, pluginTab, 'img', { src: 'https://example.com/plugin.png' }, { width: 72, height: 72 });
assert.strictEqual(localEnv.api.isInspectableInlineMedia(pluginImg), false, 'plugin detail card image must be rejected');

// Rejected: clickable upstream <img>s without button/a/role=button (SUb cursor-zoom-in, ImageAnswer cursor-pointer, onclick, React __reactProps$ onClick)
const subDiffImg = makeNodeIn(fdoc, prose, 'img', { src: 'data:image/png;base64,BBB', class: 'max-w-full object-contain cursor-zoom-in' }, { width: 300, height: 200 });
assert.strictEqual(localEnv.api.isInspectableInlineMedia(subDiffImg), false, 'SUb cursor-zoom-in img must be rejected');

const answerImg = makeNodeIn(fdoc, prose, 'img', { src: 'https://example.com/ans.png', class: 'w-full rounded-sm cursor-pointer' }, { width: 240, height: 240 });
assert.strictEqual(localEnv.api.isInspectableInlineMedia(answerImg), false, 'ImageAnswer cursor-pointer img must be rejected');

const onclickAttrImg = makeNodeIn(fdoc, prose, 'img', { src: 'https://example.com/oc.png', onclick: 'openZoom()' }, { width: 240, height: 180 });
assert.strictEqual(localEnv.api.isInspectableInlineMedia(onclickAttrImg), false, 'img with [onclick] attribute must be rejected');

const reactClickImg = makeNodeIn(fdoc, prose, 'img', { src: 'https://example.com/rc.png' }, { width: 260, height: 180 }, { __reactProps$test123: { onClick: () => {} } });
assert.strictEqual(localEnv.api.isInspectableInlineMedia(reactClickImg), false, 'img with React __reactProps$.onClick must be rejected');

const zoomWrapOuter = makeNodeIn(fdoc, prose, 'div', { class: 'group/img cursor-zoom-in' }, { width: 300, height: 200 });
const zoomWrapInner = makeNodeIn(fdoc, zoomWrapOuter, 'div', {}, { width: 300, height: 200 });
const zoomWrapImg = makeNodeIn(fdoc, zoomWrapInner, 'img', { src: 'https://example.com/wrap.png' }, { width: 300, height: 200 });
assert.strictEqual(localEnv.api.isInspectableInlineMedia(zoomWrapImg), false, 'img inside cursor-zoom-in wrapper must be rejected');

// ===========================================================================
// 5. End-to-end upstream [data-testid="media-modal"] enhancement lifecycle
// ===========================================================================
function mountMockMediaModal(env) {
  const d = env.doc;
  const modal = makeNodeIn(d, d.body, 'div', { 'data-testid': 'media-modal', role: 'dialog', 'data-open': '' }, { width: 360, height: 800 });
  const header = makeNodeIn(d, modal, 'div', { 'data-testid': 'media-modal-header' }, { width: 360, height: 56 });
  let copyClicked = 0, downloadClicked = 0, closeClicked = 0;
  const copyBtn = makeNodeIn(d, header, 'button', { 'data-testid': 'media-modal-copy' }, { width: 36, height: 36 });
  copyBtn.addEventListener('click', () => { copyClicked++; });
  const downloadBtn = makeNodeIn(d, header, 'button', { 'data-testid': 'media-modal-download' }, { width: 36, height: 36 });
  downloadBtn.addEventListener('click', () => { downloadClicked++; });
  const closeBtn = makeNodeIn(d, header, 'button', { 'data-testid': 'media-modal-close' }, { width: 36, height: 36 });
  closeBtn.addEventListener('click', () => { closeClicked++; if (modal.parentNode) modal.parentNode.removeChild(modal); });

  const bodyWrap = makeNodeIn(d, modal, 'div', {}, { width: 360, height: 744 });
  const stage = makeNodeIn(d, bodyWrap, 'div', { 'data-testid': 'media-modal-stage' }, { width: 360, height: 680 });
  let backdropDismissed = 0;
  let upstreamStageWheelFired = 0;
  stage.addEventListener('click', (ev) => { if (!ev._stopped && ev.target === stage) backdropDismissed++; });
  // Simulate upstream rqb registering wheel listener on stage BEFORE media_zoom scans
  stage.addEventListener('wheel', () => { upstreamStageWheelFired++; }, { passive: false });

  const innerWrap = makeNodeIn(d, stage, 'div', {}, { width: 360, height: 680 });
  const img = makeNodeIn(d, innerWrap, 'img', {
    'data-testid': 'media-modal-image',
    src: 'data:image/svg+xml;base64,PHN2Zz48L3N2Zz4=',
    class: 'rounded-lg border border-border bg-card p-4',
  }, { width: 348, height: 70 }, { naturalWidth: 1600, naturalHeight: 320 });

  const footerBar = makeNodeIn(d, bodyWrap, 'div', {}, { width: 360, height: 64 });
  makeNodeIn(d, footerBar, 'div', { 'data-testid': 'media-modal-zoom-controls' }, { width: 150, height: 40 });

  return {
    modal, stage, innerWrap, img, footerBar, copyBtn, downloadBtn, closeBtn,
    getCounts: () => ({ copyClicked, downloadClicked, closeClicked, backdropDismissed, upstreamStageWheelFired }),
  };
}

const m1 = mountMockMediaModal(localEnv);
localEnv.api.scan(localEnv.doc);

assert.strictEqual(m1.modal.classList.contains('agy-mz-enhanced'), true, 'media-modal must be marked enhanced');
assert.strictEqual(localEnv.api.getActiveCount().modals, 1);

// Copy / Download buttons remain untouched and functional
m1.copyBtn.click();
m1.downloadBtn.click();
assert.strictEqual(m1.getCounts().copyClicked, 1, 'upstream Copy button must stay intact');
assert.strictEqual(m1.getCounts().downloadClicked, 1, 'upstream Download button must stay intact');

// Upgraded zoom controls step well past 400% all the way to 1000%
const zoomInBtn = m1.footerBar.querySelector('[data-testid="agy-mz-zoom-in"]');
const zoomOutBtn = m1.footerBar.querySelector('[data-testid="agy-mz-zoom-out"]');
const zoomResetBtn = m1.footerBar.querySelector('[data-testid="agy-mz-zoom-reset"]');
const zoomFitBtn = m1.footerBar.querySelector('[data-testid="agy-mz-zoom-fit"]');
assert.ok(zoomInBtn && zoomOutBtn && zoomResetBtn && zoomFitBtn, 'all upgraded zoom pill controls must mount');
assert.strictEqual(zoomResetBtn.textContent, '100%');
assert.strictEqual(zoomFitBtn.textContent, '1:1');

for (let i = 0; i < 12; i++) zoomInBtn.click();
assert.strictEqual(zoomResetBtn.textContent, '1000%', 'zoom must reach 1000% max (past upstream 400%)');
assert.strictEqual(zoomInBtn.disabled, true, '+ button must disable at 1000%');
assert.strictEqual(zoomFitBtn.textContent, 'Fit', 'mode button must show Fit when zoomed');
assert.ok(m1.innerWrap.style.transform.includes('scale(10)'), `transform must scale to 10, got ${m1.innerWrap.style.transform}`);

// Tap % readout resets cleanly to 100% Fit
zoomResetBtn.click();
assert.strictEqual(zoomResetBtn.textContent, '100%', 'tapping % readout must reset to 100% Fit');
assert.strictEqual(zoomFitBtn.textContent, '1:1');

// Tap 1:1 jumps straight to readable native ratio (~460%) for 1600px Mermaid on 348px mobile
zoomFitBtn.click();
assert.strictEqual(zoomResetBtn.textContent, '460%', '1:1 must zoom 1600px Mermaid on 348px stage to ~460%');
zoomFitBtn.click();
assert.strictEqual(zoomResetBtn.textContent, '100%', 'tapping Fit must return to 100%');

// Step down to 25% minimum
for (let i = 0; i < 5; i++) zoomOutBtn.click();
assert.strictEqual(zoomResetBtn.textContent, '25%', 'zoom out must reach 25% minimum');
assert.strictEqual(zoomOutBtn.disabled, true, '- button must disable at 25%');
zoomResetBtn.click();

// Two-finger pinch-to-zoom + 2->1 finger pan handoff
const pinchStart = m1.stage.dispatch('touchstart', {
  touches: [
    { identifier: 1, clientX: 130, clientY: 340, target: m1.img },
    { identifier: 2, clientX: 230, clientY: 340, target: m1.img },
  ],
});
assert.strictEqual(pinchStart.defaultPrevented, true, '2-finger pinch touchstart must call preventDefault');
m1.stage.dispatch('touchmove', {
  touches: [
    { identifier: 1, clientX: 30, clientY: 340, target: m1.img },
    { identifier: 2, clientX: 330, clientY: 340, target: m1.img },
  ],
});
localEnv.advanceTime(20);
assert.strictEqual(zoomResetBtn.textContent, '300%', 'tripling pinch distance must zoom to 300%');

// Lift finger 2, keep finger 1 -> pan right without jump
m1.stage.dispatch('touchend', {
  touches: [{ identifier: 1, clientX: 30, clientY: 340, target: m1.img }],
  changedTouches: [{ identifier: 2, clientX: 330, clientY: 340, target: m1.img }],
});
m1.stage.dispatch('touchmove', {
  touches: [{ identifier: 1, clientX: 180, clientY: 340, target: m1.img }],
});
localEnv.advanceTime(20);
assert.ok(m1.innerWrap.style.transform.includes('translate3d(150px, 0px, 0)'),
  `2->1 finger pan must translate +150px cleanly, got ${m1.innerWrap.style.transform}`);
m1.stage.dispatch('touchend', {
  touches: [],
  changedTouches: [{ identifier: 1, clientX: 180, clientY: 340, target: m1.img }],
});

// Stray click while zoomed must NOT dismiss modal
const strayClick = m1.stage.dispatch('click', { target: m1.stage });
assert.strictEqual(strayClick._stopped, true, 'click while zoomed must be suppressed');
assert.strictEqual(m1.getCounts().backdropDismissed, 0, 'modal must not close on zoomed click');

// Double-tap resets to Fit, then double-tap zooms in at tap point
localEnv.advanceTime(600);
m1.stage.dispatch('touchstart', { touches: [{ identifier: 3, clientX: 220, clientY: 340, target: m1.img }] });
m1.stage.dispatch('touchend', { touches: [], changedTouches: [{ identifier: 3, clientX: 220, clientY: 340, target: m1.img }] });
localEnv.advanceTime(120);
m1.stage.dispatch('touchstart', { touches: [{ identifier: 4, clientX: 222, clientY: 341, target: m1.img }] });
m1.stage.dispatch('touchend', { touches: [], changedTouches: [{ identifier: 4, clientX: 222, clientY: 341, target: m1.img }] });
assert.strictEqual(zoomResetBtn.textContent, '100%', 'double-tap when zoomed must reset to 100% Fit');

localEnv.advanceTime(400);
m1.stage.dispatch('touchstart', { touches: [{ identifier: 5, clientX: 240, clientY: 340, target: m1.img }] });
m1.stage.dispatch('touchend', { touches: [], changedTouches: [{ identifier: 5, clientX: 240, clientY: 340, target: m1.img }] });
localEnv.advanceTime(120);
m1.stage.dispatch('touchstart', { touches: [{ identifier: 6, clientX: 241, clientY: 340, target: m1.img }] });
m1.stage.dispatch('touchend', { touches: [], changedTouches: [{ identifier: 6, clientX: 241, clientY: 340, target: m1.img }] });
assert.ok(parseInt(zoomResetBtn.textContent, 10) >= 300, `double-tap on wide Mermaid must smart-zoom >=300%, got ${zoomResetBtn.textContent}`);

// Hold-to-repeat on '+' button advances multiple steps and stops on release
zoomResetBtn.click();
assert.strictEqual(zoomResetBtn.textContent, '100%');
zoomInBtn.dispatch('touchstart', { touches: [{ clientX: 200, clientY: 760 }] });
localEnv.advanceTime(600); // 340ms delay + ~2 repeats
zoomInBtn.dispatch('touchend', { touches: [] });
const afterHoldPct = parseInt(zoomResetBtn.textContent, 10);
assert.ok(afterHoldPct >= 150, `hold-to-repeat + must advance multiple steps, got ${afterHoldPct}%`);
// Follow-up synthetic click immediately after hold must be suppressed; subsequent tap after settle works
zoomInBtn.click();
assert.strictEqual(parseInt(zoomResetBtn.textContent, 10), afterHoldPct, 'click right after hold-repeat must not double-step');
localEnv.advanceTime(200);
zoomResetBtn.click();

// Cursor-anchored wheel zoom on desktop zooms smoothly past 100% toward cursor
// AND must block pre-registered upstream AT_TARGET wheel listener on stage (even when ev.target === stage!)
m1.stage.dispatch('wheel', { deltaY: -180, deltaMode: 0, ctrlKey: true, clientX: 280, clientY: 340 });
localEnv.advanceTime(20);
const afterWheelPct = parseInt(zoomResetBtn.textContent, 10);
assert.ok(afterWheelPct > 120, `wheel scroll up must zoom in, got ${afterWheelPct}%`);
assert.ok(m1.innerWrap.style.transform.includes('translate3d(-'),
  `wheel zoom anchored right of center must shift tx negative, got ${m1.innerWrap.style.transform}`);
assert.strictEqual(m1.getCounts().upstreamStageWheelFired, 0, 'pre-registered upstream stage wheel listener must NOT fire');

// Double-tap on empty stage while zoomed OUT (50%) must reset cleanly to 100% Fit
m1.modal.dispatch('keydown', { key: '0' });
zoomOutBtn.click(); // 75%
zoomOutBtn.click(); // 50%
assert.strictEqual(zoomResetBtn.textContent, '50%');
localEnv.advanceTime(600);
m1.stage.dispatch('touchstart', { touches: [{ identifier: 11, clientX: 40, clientY: 80, target: m1.stage }] });
m1.stage.dispatch('touchend', { touches: [], changedTouches: [{ identifier: 11, clientX: 40, clientY: 80, target: m1.stage }] });
localEnv.advanceTime(120);
m1.stage.dispatch('touchstart', { touches: [{ identifier: 12, clientX: 41, clientY: 81, target: m1.stage }] });
m1.stage.dispatch('touchend', { touches: [], changedTouches: [{ identifier: 12, clientX: 41, clientY: 81, target: m1.stage }] });
assert.strictEqual(zoomResetBtn.textContent, '100%', 'double-tap on empty stage while zoomed out (50%) must reset to 100% Fit');

// Inline inspector must NOT open .agy-mz-overlay while upstream media-modal is open
fdoc.dispatch('click', { button: 0, target: goodImg });
assert.strictEqual(localEnv.api.isInlineLightboxOpen(), false, 'inline lightbox must not open while upstream media-modal is active');

// Keyboard shortcuts: 0 resets, ArrowLeft at Fit passes through, + zooms in, ArrowLeft when zoomed pans
m1.modal.dispatch('keydown', { key: '0' });
assert.strictEqual(zoomResetBtn.textContent, '100%', 'key 0 must reset to 100% Fit');
const arrowAtFit = m1.modal.dispatch('keydown', { key: 'ArrowLeft' });
assert.strictEqual(arrowAtFit.defaultPrevented, false, 'ArrowLeft at Fit must pass through to gallery nav');
m1.modal.dispatch('keydown', { key: '+' });
m1.modal.dispatch('keydown', { key: '+' });
assert.ok(parseInt(zoomResetBtn.textContent, 10) >= 150, 'key + must zoom in');
const arrowWhenZoomed = m1.modal.dispatch('keydown', { key: 'ArrowLeft' });
assert.strictEqual(arrowWhenZoomed.defaultPrevented, true, 'ArrowLeft when zoomed must pan and preventDefault');
m1.modal.dispatch('keydown', { key: '0' });

// Desktop mouse double-click zooms in cleanly and second double-click resets to Fit
localEnv.advanceTime(600);
m1.stage.dispatch('dblclick', { clientX: 240, clientY: 340 });
assert.ok(parseInt(zoomResetBtn.textContent, 10) >= 300, 'mouse dblclick at Fit must smart-zoom');
m1.stage.dispatch('dblclick', { clientX: 240, clientY: 340 });
assert.strictEqual(zoomResetBtn.textContent, '100%', 'mouse dblclick when zoomed must reset to Fit');

// Android Back closes upstream media-modal cleanly and leaks zero active modals
assert.strictEqual(localEnv.win.__agHandleAndroidBack(), true, 'Android Back must close upstream media-modal');
assert.strictEqual(m1.getCounts().closeClicked, 1, 'Android Back must trigger media-modal-close');
localEnv.api.scan(localEnv.doc);
assert.strictEqual(localEnv.api.getActiveCount().modals, 0, 'closed modal must be pruned cleanly');

// Repeated open/close cycles must not leak window or document listeners
const baseWinListeners = localEnv.listenerCounts.win;
const baseDocListeners = localEnv.listenerCounts.doc;
for (let cycle = 0; cycle < 5; cycle++) {
  const m = mountMockMediaModal(localEnv);
  localEnv.api.scan(localEnv.doc);
  assert.strictEqual(localEnv.api.getActiveCount().modals, 1);
  m.closeBtn.click();
  localEnv.api.scan(localEnv.doc);
}
assert.strictEqual(localEnv.api.getActiveCount().modals, 0);
assert.strictEqual(localEnv.listenerCounts.win, baseWinListeners, 'repeated open/close must leak zero window listeners');
assert.strictEqual(localEnv.listenerCounts.doc, baseDocListeners, 'repeated open/close must leak zero document listeners');

// ===========================================================================
// 6. Standalone [data-testid="zoomable-media-viewport"] enhancement:
//    - Deferred [data-testid="image-file-viewer"] mounting (no media-transform-layer fallback)
//    - Pre-registered #root mousedown capture (React 18 Mpd onMouseDownCapture) blocked in Pan mode
//    - Pre-registered stage wheel blocked
//    - Interactive comment controls inside image-file-viewer preserved when zoomed
// ===========================================================================
const fakeRoot = makeNodeIn(fdoc, fdoc.body, 'div', { id: 'root' }, { width: 360, height: 800 });
let rootMouseDownCaptureCount = 0;
fakeRoot.addEventListener('mousedown', () => { rootMouseDownCaptureCount++; }, true);

const vp = makeNodeIn(fdoc, fakeRoot, 'div', { 'data-testid': 'zoomable-media-viewport' }, { width: 360, height: 600 });
const vpToolbar = makeNodeIn(fdoc, vp, 'div', { 'data-testid': 'media-viewport-toolbar' }, { width: 360, height: 40 });
const upstreamZoomGroup = makeNodeIn(fdoc, vpToolbar, 'div', {}, { width: 120, height: 28 });
makeNodeIn(fdoc, upstreamZoomGroup, 'span', { 'data-testid': 'media-zoom-percent' }, { width: 40, height: 20 });
const panBtn = makeNodeIn(fdoc, vpToolbar, 'button', { 'data-testid': 'media-mode-pan', 'aria-pressed': 'false' }, { width: 40, height: 28 });
const vpStage = makeNodeIn(fdoc, vp, 'div', { 'data-testid': 'media-viewport-stage' }, { width: 360, height: 560 });
let vpUpstreamWheelCount = 0;
vpStage.addEventListener('wheel', () => { vpUpstreamWheelCount++; }, { passive: false });
const vpLayer = makeNodeIn(fdoc, vpStage, 'div', { 'data-testid': 'media-transform-layer' }, { width: 360, height: 560 });

// Before image-file-viewer mounts (blob still loading), must NOT attach to React-owned media-transform-layer
localEnv.api.scan(localEnv.doc);
assert.strictEqual(localEnv.api.getActiveCount().viewports, 0, 'must wait for image-file-viewer before enhancing viewport');
assert.strictEqual(vp.classList.contains('agy-mz-viewport-enhanced'), false);

// Now blob resolves and Zpd mounts image-file-viewer
const vpViewer = makeNodeIn(fdoc, vpLayer, 'div', { 'data-testid': 'image-file-viewer' }, { width: 360, height: 560 });
makeNodeIn(fdoc, vpViewer, 'img', { src: 'blob:img' }, { width: 340, height: 240 }, { naturalWidth: 1360, naturalHeight: 960 });
const commentPinBtn = makeNodeIn(fdoc, vpViewer, 'button', { 'aria-label': 'Open comment' }, { width: 28, height: 28 });
const commentInput = makeNodeIn(fdoc, vpViewer, 'textarea', {}, { width: 160, height: 60 });
let commentPinClicked = 0;
commentPinBtn.addEventListener('click', () => { commentPinClicked++; });

localEnv.api.scan(localEnv.doc);
assert.strictEqual(localEnv.api.getActiveCount().viewports, 1, 'must enhance once image-file-viewer mounts');
assert.strictEqual(vp.classList.contains('agy-mz-viewport-enhanced'), true);
assert.strictEqual(upstreamZoomGroup.classList.contains('agy-mz-upstream-zoom-hidden'), true,
  'enhancing viewport must toggle .agy-mz-upstream-zoom-hidden on upstream zoom group');
const vpZoomIn = vpToolbar.querySelector('[data-testid="agy-mz-zoom-in"]');
const vpReadout = vpToolbar.querySelector('[data-testid="agy-mz-zoom-reset"]');
assert.ok(vpZoomIn && vpReadout, 'standalone viewport must receive upgraded zoom controls');
for (let i = 0; i < 8; i++) vpZoomIn.click();
assert.ok(parseInt(vpReadout.textContent, 10) > 400, `viewport zoom must exceed 400%, got ${vpReadout.textContent}`);
assert.ok(vpViewer.style.transform.includes('scale('), 'transform must apply to image-file-viewer, not media-transform-layer');
assert.strictEqual(vpLayer.style.transform || '', '', 'React-owned media-transform-layer style must stay untouched');

// Pre-registered stage wheel must NOT fire on viewport stage
vpStage.dispatch('wheel', { deltaY: -120, deltaMode: 0, ctrlKey: true, clientX: 180, clientY: 280 });
localEnv.advanceTime(20);
assert.strictEqual(vpUpstreamWheelCount, 0, 'pre-registered viewport wheel listener must NOT fire');

// Annotate mode (pan aria-pressed=false) must NOT hijack left-button mouse drag (#root receives it)
rootMouseDownCaptureCount = 0;
const annotateMouseDown = vpStage.dispatch('mousedown', { button: 0, clientX: 100, clientY: 100 });
assert.strictEqual(annotateMouseDown.defaultPrevented, false, 'Annotate mode left mouse drag must pass through');
assert.strictEqual(rootMouseDownCaptureCount, 1, 'Annotate mode mousedown must reach #root capture');

// Pan mode (pan aria-pressed=true) MUST intercept at doc capture BEFORE #root onMouseDownCapture
panBtn.setAttribute('aria-pressed', 'true');
rootMouseDownCaptureCount = 0;
const panMouseDown = vpStage.dispatch('mousedown', { button: 0, clientX: 100, clientY: 100 });
assert.strictEqual(panMouseDown.defaultPrevented, true, 'Pan mode left mouse drag must be handled by controller');
assert.strictEqual(rootMouseDownCaptureCount, 0, 'Pan mode mousedown must block React #root onMouseDownCapture');
localEnv.win.dispatch('mouseup', {});

// Interactive comment pins & textareas inside image-file-viewer stay clickable/focusable even when zoomed
commentPinBtn.click();
assert.strictEqual(commentPinClicked, 1, 'comment pin button inside zoomed image-file-viewer must stay clickable');
const pinMouseDown = commentPinBtn.dispatch('mousedown', { button: 0, clientX: 120, clientY: 140 });
assert.strictEqual(pinMouseDown.defaultPrevented, false, 'mousedown on comment pin button must not be hijacked');
const inputWheel = commentInput.dispatch('wheel', { deltaY: 40, deltaMode: 0, clientX: 120, clientY: 140 });
assert.strictEqual(inputWheel.defaultPrevented, false, 'wheel inside comment textarea must not be hijacked');

// Viewport image suppresses contextmenu, while editable comment textarea preserves native contextmenu
let vpImgCtxBubbled = 0;
let vpTextareaCtxBubbled = 0;
const vpImg = vpViewer.querySelector('img');
vpStage.addEventListener('contextmenu', () => { vpImgCtxBubbled++; });
commentInput.addEventListener('contextmenu', () => { vpTextareaCtxBubbled++; });
const vpImgCtx = vpImg.dispatch('contextmenu', { clientX: 140, clientY: 160 });
assert.strictEqual(vpImgCtx.defaultPrevented, true, 'contextmenu on viewport image must be prevented');
assert.strictEqual(vpImgCtx._immediateStopped, true, 'contextmenu on viewport image must stopImmediatePropagation');
assert.strictEqual(vpImgCtxBubbled, 0, 'contextmenu on viewport image must not bubble to stage');
const vpInputCtx = commentInput.dispatch('contextmenu', { clientX: 140, clientY: 160 });
assert.strictEqual(vpInputCtx.defaultPrevented, false, 'contextmenu inside comment textarea must stay enabled');
assert.strictEqual(vpTextareaCtxBubbled, 1, 'comment textarea contextmenu handler must run');

// Unmounting image-file-viewer alone cleanly prunes viewport entry
vpLayer.removeChild(vpViewer);
localEnv.api.scan(localEnv.doc);
assert.strictEqual(localEnv.api.getActiveCount().viewports, 0, 'unmounting image-file-viewer must prune viewport');
assert.strictEqual(upstreamZoomGroup.classList.contains('agy-mz-upstream-zoom-hidden'), false,
  'pruning viewport must clean up .agy-mz-upstream-zoom-hidden');

fakeRoot.parentNode.removeChild(fakeRoot);
localEnv.api.scan(localEnv.doc);
assert.strictEqual(localEnv.listenerCounts.win, baseWinListeners, 'viewport teardown must leak zero window listeners');
assert.strictEqual(localEnv.listenerCounts.doc, baseDocListeners, 'viewport teardown must leak zero document listeners');

// ===========================================================================
// 7. Tap-to-inspect inline lightbox + Escape & Android Back + Haptic token
// ===========================================================================
// Tapping an eligible inline image opens standalone lightbox
fdoc.dispatch('click', { button: 0, target: goodImg });
assert.strictEqual(localEnv.api.isInlineLightboxOpen(), true, 'tapping eligible inline img must open inline lightbox');
const inlineOverlay = fdoc.querySelector('[data-testid="agy-media-zoom-lightbox"]');
assert.ok(inlineOverlay, 'inline lightbox overlay must mount');
assert.strictEqual(inlineOverlay.getAttribute('role'), 'dialog');
assert.strictEqual(inlineOverlay.getAttribute('data-state'), 'open');

// Token-gated haptic feedback check
assert.ok(localEnv.haptics.length > 0 && localEnv.haptics.every(([tok]) => tok === 'tok-mz-789'),
  `performHapticFeedback must pass __AG_NATIVE_BRIDGE_TOKEN__, got ${JSON.stringify(localEnv.haptics)}`);

// Android Back closes inline lightbox cleanly
assert.strictEqual(localEnv.win.__agHandleAndroidBack(), true, 'Android Back must close inline lightbox');
assert.strictEqual(localEnv.api.isInlineLightboxOpen(), false, 'inline lightbox must be closed after Back');
assert.strictEqual(fdoc.querySelector('[data-testid="agy-media-zoom-lightbox"]'), null);

// Opening on inline SVG and closing via Escape key
fdoc.dispatch('click', { button: 0, target: svgChild });
assert.strictEqual(localEnv.api.isInlineLightboxOpen(), true, 'tapping inline content SVG must open inline lightbox');
fdoc.dispatch('keydown', { key: 'Escape' });
assert.strictEqual(localEnv.api.isInlineLightboxOpen(), false, 'Escape key must close inline lightbox');

// Tapping a small avatar or button image must NEVER open inline lightbox
fdoc.dispatch('click', { button: 0, target: avatarImg });
assert.strictEqual(localEnv.api.isInlineLightboxOpen(), false, 'tapping avatar must not open lightbox');
fdoc.dispatch('click', { button: 0, target: btnImg });
assert.strictEqual(localEnv.api.isInlineLightboxOpen(), false, 'tapping button image must not open lightbox');

// Scrolling (>10px touchmove) followed by stray click must NOT open inline lightbox
fdoc.dispatch('touchstart', { touches: [{ clientX: 100, clientY: 200 }] });
fdoc.dispatch('touchmove', { touches: [{ clientX: 100, clientY: 240 }] });
fdoc.dispatch('click', { button: 0, target: goodImg });
assert.strictEqual(localEnv.api.isInlineLightboxOpen(), false, 'scroll drag must not open inline lightbox');

// ===========================================================================
// 7b. Context menu & touch long-press suppression (media-modal + inline lightbox)
//     - Blocks upstream React onContextMenu / onContextMenuCapture & native WebView callout
//     - Blocks upstream Base UI ContextMenu.Trigger 500ms touchstart long-press timer
//     - Dismisses already-open [data-testid="context-menu-popup"] on zoom/pinch start
//     - Preserves Copy / Download / Close & zoom toolbar controls
//     - Preserves normal contextmenu outside modal/lightbox (prose, link, sidebar, terminal)
//     - Leaks zero listeners on destroy/close
// ===========================================================================
{
  const preWinCount = localEnv.listenerCounts.win;
  const preDocCount = localEnv.listenerCounts.doc;

  // Outside elements that must keep normal context menus intact
  const outsideText = makeNodeIn(fdoc, prose, 'p', {}, { width: 300, height: 24 });
  const outsideLink = makeNodeIn(fdoc, prose, 'a', { href: 'https://example.com/docs' }, { width: 120, height: 20 });
  const outsideSidebar = makeNodeIn(fdoc, fdoc.body, 'div', { 'data-testid': 'sidebar' }, { width: 240, height: 600 });
  const outsideTerm = makeNodeIn(fdoc, fdoc.body, 'div', { class: 'xterm' }, { width: 360, height: 220 });

  let outsideTextCtx = 0;
  let outsideLinkCtx = 0;
  let outsideSidebarCtx = 0;
  let outsideTermCtx = 0;
  outsideText.addEventListener('contextmenu', () => { outsideTextCtx++; });
  outsideLink.addEventListener('contextmenu', () => { outsideLinkCtx++; });
  outsideSidebar.addEventListener('contextmenu', () => { outsideSidebarCtx++; });
  outsideTerm.addEventListener('contextmenu', () => { outsideTermCtx++; });

  // Simulate React 18 delegated listeners on document.body (portal container)
  let reactBodyCtxCapture = 0;
  let reactBodyCtxBubble = 0;
  let reactBodyTouchStartBubble = 0;
  const onBodyCtxCap = () => { reactBodyCtxCapture++; };
  const onBodyCtxBub = () => { reactBodyCtxBubble++; };
  const onBodyTouchStartBub = () => { reactBodyTouchStartBubble++; };
  fdoc.body.addEventListener('contextmenu', onBodyCtxCap, true);
  fdoc.body.addEventListener('contextmenu', onBodyCtxBub, false);
  fdoc.body.addEventListener('touchstart', onBodyTouchStartBub, false);

  // 7b-1: Enhanced upstream media-modal suppresses contextmenu + touchstart long-press trigger
  const mc = mountMockMediaModal(localEnv);
  let imgCtxBubble = 0;
  let stageCtxBubble = 0;
  let modalCtxBubble = 0;
  mc.img.addEventListener('contextmenu', () => { imgCtxBubble++; });
  mc.stage.addEventListener('contextmenu', () => { stageCtxBubble++; });
  mc.modal.addEventListener('contextmenu', () => { modalCtxBubble++; });

  localEnv.api.scan(fdoc);
  assert.strictEqual(mc.modal.classList.contains('agy-mz-enhanced'), true);

  for (const [label, target] of [['media-modal-image', mc.img], ['media-modal-stage', mc.stage], ['media-modal', mc.modal]]) {
    const ev = target.dispatch('contextmenu', { clientX: 180, clientY: 360 });
    assert.strictEqual(ev.defaultPrevented, true, `contextmenu on ${label} must set defaultPrevented`);
    assert.strictEqual(ev._stopped, true, `contextmenu on ${label} must stopPropagation`);
    assert.strictEqual(ev._immediateStopped, true, `contextmenu on ${label} must stopImmediatePropagation`);
  }
  assert.strictEqual(reactBodyCtxCapture, 0, 'media-modal contextmenu must be blocked before React body capture');
  assert.strictEqual(reactBodyCtxBubble, 0, 'media-modal contextmenu must be blocked before React body bubble');
  assert.strictEqual(imgCtxBubble, 0, 'media-modal-image contextmenu listener must not fire');
  assert.strictEqual(stageCtxBubble, 0, 'media-modal-stage contextmenu listener must not fire');
  assert.strictEqual(modalCtxBubble, 0, 'media-modal contextmenu listener must not fire');

  // Touchstart (1-finger hold & 2-finger pinch) on media-modal-image must NOT bubble to React body (Base UI nrb 500ms timer)
  mc.img.dispatch('touchstart', { touches: [{ identifier: 21, clientX: 160, clientY: 320, target: mc.img }] });
  mc.img.dispatch('touchstart', {
    touches: [
      { identifier: 21, clientX: 120, clientY: 320, target: mc.img },
      { identifier: 22, clientX: 240, clientY: 320, target: mc.img },
    ],
  });
  mc.img.dispatch('touchmove', {
    touches: [
      { identifier: 21, clientX: 60, clientY: 320, target: mc.img },
      { identifier: 22, clientX: 300, clientY: 320, target: mc.img },
    ],
  });
  localEnv.advanceTime(20);
  mc.img.dispatch('touchend', { touches: [], changedTouches: [{ identifier: 21, clientX: 60, clientY: 320, target: mc.img }] });
  assert.strictEqual(reactBodyTouchStartBubble, 0, 'touchstart on media-modal-image must not reach React ContextMenu.Trigger');

  // Already-open upstream [data-testid="context-menu-popup"] is dismissed when pinch/zoom starts
  const openMenuPopup = makeNodeIn(fdoc, fdoc.body, 'div', { 'data-testid': 'context-menu-popup', role: 'menu', 'data-open': '' }, { width: 180, height: 120 });
  let popupDismissedByEsc = 0;
  const onDocEscDismiss = (ev) => {
    if (ev.key === 'Escape' && openMenuPopup.parentNode) {
      popupDismissedByEsc++;
      openMenuPopup.parentNode.removeChild(openMenuPopup);
    }
  };
  fdoc.addEventListener('keydown', onDocEscDismiss);
  mc.stage.dispatch('touchstart', {
    touches: [
      { identifier: 31, clientX: 140, clientY: 340, target: mc.img },
      { identifier: 32, clientX: 220, clientY: 340, target: mc.img },
    ],
  });
  assert.strictEqual(popupDismissedByEsc, 1, 'starting pinch zoom must dismiss already-open context-menu-popup');
  assert.strictEqual(fdoc.querySelector('[data-testid="context-menu-popup"]'), null, 'context-menu-popup must be closed');
  mc.stage.dispatch('touchend', { touches: [], changedTouches: [{ identifier: 31, clientX: 140, clientY: 340, target: mc.img }] });
  fdoc.removeEventListener('keydown', onDocEscDismiss);

  // Header Copy / Download / Close and bottom zoom toolbar (- / % / + / Fit) stay 100% functional
  const mcZoomIn = mc.footerBar.querySelector('[data-testid="agy-mz-zoom-in"]');
  const mcZoomOut = mc.footerBar.querySelector('[data-testid="agy-mz-zoom-out"]');
  const mcZoomReset = mc.footerBar.querySelector('[data-testid="agy-mz-zoom-reset"]');
  const mcZoomFit = mc.footerBar.querySelector('[data-testid="agy-mz-zoom-fit"]');
  mc.copyBtn.click();
  mc.downloadBtn.click();
  assert.strictEqual(mc.getCounts().copyClicked, 1, 'Copy button must remain functional');
  assert.strictEqual(mc.getCounts().downloadClicked, 1, 'Download button must remain functional');
  mcZoomReset.click();
  assert.strictEqual(mcZoomReset.textContent, '100%');
  mcZoomIn.click();
  assert.notStrictEqual(mcZoomReset.textContent, '100%', '+ button must remain functional');
  mcZoomFit.click();
  assert.strictEqual(mcZoomReset.textContent, '100%', 'Fit button must reset cleanly');
  mcZoomOut.click();
  assert.strictEqual(mcZoomReset.textContent, '75%', '- button must remain functional');
  mcZoomReset.click();

  // Normal context menus OUTSIDE media-modal remain completely unaffected even while modal is mounted
  for (const [label, el] of [['prose text', outsideText], ['link', outsideLink], ['sidebar', outsideSidebar], ['terminal', outsideTerm]]) {
    const ev = el.dispatch('contextmenu', { clientX: 40, clientY: 40 });
    assert.strictEqual(ev.defaultPrevented, false, `contextmenu on outside ${label} must NOT be prevented while modal is open`);
    assert.strictEqual(ev._stopped, false, `contextmenu on outside ${label} must NOT stop propagation`);
  }
  assert.strictEqual(outsideTextCtx, 1, 'prose text contextmenu must still fire');
  assert.strictEqual(outsideLinkCtx, 1, 'link contextmenu must still fire');
  assert.strictEqual(outsideSidebarCtx, 1, 'sidebar contextmenu must still fire');
  assert.strictEqual(outsideTermCtx, 1, 'terminal contextmenu must still fire');

  // Close media-modal and verify zero listener leaks & that contextmenu on a detached modal is no longer intercepted
  mc.closeBtn.click();
  assert.strictEqual(mc.getCounts().closeClicked, 1, 'Close button must remain functional');
  localEnv.api.scan(fdoc);
  assert.strictEqual(localEnv.api.getActiveCount().modals, 0);
  assert.strictEqual(localEnv.listenerCounts.win, preWinCount, 'media-modal close must leak zero window listeners');
  assert.strictEqual(localEnv.listenerCounts.doc, preDocCount, 'media-modal close must leak zero document listeners');
  assert.strictEqual(mc.stage._listeners.get('touchstart:true')?.size || 0, 0, 'stage capture touchstart listener must be removed on destroy');
  assert.strictEqual(mc.stage._listeners.get('touchmove:true')?.size || 0, 0, 'stage capture touchmove listener must be removed on destroy');

  // 7b-2: Race window guard — freshly mounted unenhanced media-modal enhances synchronously on first touchstart
  const mcFresh = mountMockMediaModal(localEnv);
  reactBodyTouchStartBubble = 0;
  mcFresh.img.dispatch('touchstart', { touches: [{ identifier: 41, clientX: 160, clientY: 320, target: mcFresh.img }] });
  assert.strictEqual(mcFresh.modal.classList.contains('agy-mz-enhanced'), true, 'touchstart inside unenhanced media-modal must enhance synchronously');
  assert.strictEqual(reactBodyTouchStartBubble, 0, 'first touchstart during debounce window must still block React ContextMenu.Trigger');
  mcFresh.img.dispatch('touchend', { touches: [], changedTouches: [{ identifier: 41, clientX: 160, clientY: 320, target: mcFresh.img }] });
  mcFresh.closeBtn.click();
  localEnv.api.scan(fdoc);
  assert.strictEqual(localEnv.listenerCounts.doc, preDocCount, 'fresh modal teardown must leak zero document listeners');

  // 7b-3: Standalone inline lightbox (.agy-mz-overlay) suppresses contextmenu & dismisses open menu without closing lightbox
  localEnv.advanceTime(500);
  fdoc.dispatch('click', { button: 0, target: goodImg });
  assert.strictEqual(localEnv.api.isInlineLightboxOpen(), true, 'inline lightbox must open');
  const lbOverlay = fdoc.querySelector('[data-testid="agy-media-zoom-lightbox"]');
  const lbStage = lbOverlay.querySelector('[data-testid="agy-mz-lightbox-stage"]');
  const lbImg = lbOverlay.querySelector('[data-testid="agy-mz-lightbox-image"]');
  const lbClose = lbOverlay.querySelector('[data-testid="agy-mz-lightbox-close"]');
  const lbZoomIn = lbOverlay.querySelector('[data-testid="agy-mz-zoom-in"]');
  const lbZoomReset = lbOverlay.querySelector('[data-testid="agy-mz-zoom-reset"]');

  reactBodyCtxCapture = 0;
  reactBodyCtxBubble = 0;
  let lbImgCtx = 0;
  let lbStageCtx = 0;
  let lbOverlayCtx = 0;
  lbImg.addEventListener('contextmenu', () => { lbImgCtx++; });
  lbStage.addEventListener('contextmenu', () => { lbStageCtx++; });
  lbOverlay.addEventListener('contextmenu', () => { lbOverlayCtx++; });

  for (const [label, target] of [['lightbox-image', lbImg], ['lightbox-stage', lbStage], ['lightbox-overlay', lbOverlay]]) {
    const ev = target.dispatch('contextmenu', { clientX: 180, clientY: 340 });
    assert.strictEqual(ev.defaultPrevented, true, `contextmenu on ${label} must set defaultPrevented`);
    assert.strictEqual(ev._stopped, true, `contextmenu on ${label} must stopPropagation`);
    assert.strictEqual(ev._immediateStopped, true, `contextmenu on ${label} must stopImmediatePropagation`);
  }
  assert.strictEqual(reactBodyCtxCapture, 0, 'inline lightbox contextmenu must not reach body capture');
  assert.strictEqual(reactBodyCtxBubble, 0, 'inline lightbox contextmenu must not reach body bubble');
  assert.strictEqual(lbImgCtx, 0, 'inline lightbox img bubble contextmenu must not fire');
  assert.strictEqual(lbStageCtx, 0, 'inline lightbox stage bubble contextmenu must not fire');
  assert.strictEqual(lbOverlayCtx, 0, 'inline lightbox overlay bubble contextmenu must not fire');

  // Dismissing an already-open context-menu-popup on zoom inside inline lightbox must NOT close the inline lightbox
  const lbOpenPopup = makeNodeIn(fdoc, fdoc.body, 'div', { 'data-testid': 'context-menu-popup', role: 'menu', 'data-open': '' }, { width: 180, height: 120 });
  let lbPopupDismissed = 0;
  const onLbEscDismiss = (ev) => {
    if (ev.key === 'Escape' && lbOpenPopup.parentNode) {
      lbPopupDismissed++;
      lbOpenPopup.parentNode.removeChild(lbOpenPopup);
    }
  };
  fdoc.addEventListener('keydown', onLbEscDismiss);
  lbZoomIn.click();
  assert.strictEqual(lbPopupDismissed, 1, 'zooming inside inline lightbox must dismiss open context-menu-popup');
  assert.strictEqual(localEnv.api.isInlineLightboxOpen(), true, 'internal context-menu Escape dismiss must NOT close inline lightbox');
  assert.notStrictEqual(lbZoomReset.textContent, '100%', 'inline lightbox zoom + button must remain functional');
  fdoc.removeEventListener('keydown', onLbEscDismiss);

  // Outside contextmenu stays unaffected while inline lightbox is open
  const outWhileLb = outsideText.dispatch('contextmenu', { clientX: 20, clientY: 20 });
  assert.strictEqual(outWhileLb.defaultPrevented, false, 'outside contextmenu must stay unaffected while inline lightbox is open');
  assert.strictEqual(outsideTextCtx, 2);

  // Close inline lightbox via Close button and verify zero listener leaks
  lbClose.click();
  assert.strictEqual(localEnv.api.isInlineLightboxOpen(), false, 'inline lightbox Close button must remain functional');
  assert.strictEqual(localEnv.listenerCounts.win, preWinCount, 'inline lightbox close must leak zero window listeners');
  assert.strictEqual(localEnv.listenerCounts.doc, preDocCount, 'inline lightbox close must leak zero document listeners');

  // Clean up test listeners & helper nodes
  fdoc.body.removeEventListener('contextmenu', onBodyCtxCap, true);
  fdoc.body.removeEventListener('contextmenu', onBodyCtxBub, false);
  fdoc.body.removeEventListener('touchstart', onBodyTouchStartBub, false);
  for (const n of [outsideText, outsideLink, outsideSidebar, outsideTerm]) {
    if (n.parentNode) n.parentNode.removeChild(n);
  }
}

// ===========================================================================
// 8. Security: URI scheme allowlist + inline SVG XSS sanitization
// ===========================================================================
{
  const api = localEnv.api;
  assert.strictEqual(api.isSafeMediaSrc('https://example.com/diagram.png'), true);
  assert.strictEqual(api.isSafeMediaSrc('http://127.0.0.1:45157/a.webp'), true);
  assert.strictEqual(api.isSafeMediaSrc('blob:https://127.0.0.1/abc'), true);
  assert.strictEqual(api.isSafeMediaSrc('data:image/png;base64,AAAA'), true);
  assert.strictEqual(api.isSafeMediaSrc('data:image/svg+xml;charset=utf-8,%3Csvg%3E%3C/svg%3E'), true);
  assert.strictEqual(api.isSafeMediaSrc('/assets/pic.jpg'), true);
  assert.strictEqual(api.isSafeMediaSrc('./rel.gif'), true);
  assert.strictEqual(api.isSafeMediaSrc('../parent.avif'), true);

  for (const badSrc of [
    '',
    'javascript:alert(1)',
    '  JAVASCRIPT:alert(1)',
    'vbscript:msgbox(1)',
    'data:text/html,<script>alert(1)</script>',
    'data:text/html;base64,PHNjcmlwdD4=',
    'file:///etc/passwd',
    '//evil.example/img.png',
    'https://example.com/a\r\n.png',
  ]) {
    assert.strictEqual(api.isSafeMediaSrc(badSrc), false, `must reject unsafe media src: ${JSON.stringify(badSrc)}`);
  }

  // Unloaded img with javascript: src must be rejected by both filter & extractInlineMediaInfo
  const xssImg = makeNodeIn(fdoc, prose, 'img', { src: 'javascript:alert(1)' }, { width: 320, height: 180 }, { complete: false, naturalWidth: 0 });
  assert.strictEqual(api.isInspectableInlineMedia(xssImg), false, 'javascript: img must never be inspectable');
  assert.strictEqual(api.extractInlineMediaInfo(xssImg), null, 'extractInlineMediaInfo must reject javascript: src');

  // Public API openInlineLightbox, downloadInlineMedia, copyInlineMediaToClipboard must reject unsafe schemes
  assert.strictEqual(api.openInlineLightbox({ src: 'javascript:alert(1)', alt: 'xss' }, fdoc), false,
    'openInlineLightbox must reject javascript: src');
  assert.strictEqual(api.isInlineLightboxOpen(), false);
  assert.strictEqual(api.downloadInlineMedia(fdoc, 'javascript:alert(1)', 'evil.png'), false,
    'downloadInlineMedia must reject javascript: src');
  assert.strictEqual(api.downloadInlineMedia(fdoc, 'data:text/html,<script>alert(1)</script>', 'evil.html'), false,
    'downloadInlineMedia must reject data:text/html');
  let copyResult = null;
  api.copyInlineMediaToClipboard('javascript:alert(1)', (ok) => { copyResult = ok; });
  assert.strictEqual(copyResult, false, 'copyInlineMediaToClipboard must reject javascript: src');

  // SVG sanitization: strip <script>, <foreignObject>, on* attributes, and javascript:/data:text/html hrefs
  function makeRealishSvgNode(tag, attrs = {}, children = []) {
    const attrMap = Object.assign({}, attrs);
    const node = {
      nodeType: 1,
      tagName: tag,
      localName: tag.toLowerCase(),
      parentNode: null,
      childNodes: [],
      get children() { return this.childNodes; },
      get attributes() {
        return Object.keys(attrMap).map((k) => ({ name: k, value: attrMap[k] }));
      },
      getAttribute(k) { return Object.prototype.hasOwnProperty.call(attrMap, k) ? attrMap[k] : null; },
      setAttribute(k, v) { attrMap[k] = String(v); },
      removeAttribute(k) { delete attrMap[k]; },
      appendChild(c) { c.parentNode = this; this.childNodes.push(c); return c; },
      removeChild(c) {
        const i = this.childNodes.indexOf(c);
        if (i >= 0) this.childNodes.splice(i, 1);
        c.parentNode = null;
        return c;
      },
      getBoundingClientRect() { return { left: 0, top: 0, width: 320, height: 180 }; },
      cloneNode(deep) {
        const clonedKids = deep ? this.childNodes.map((c) => c.cloneNode(true)) : [];
        return makeRealishSvgNode(this.tagName, attrMap, clonedKids);
      },
      get outerHTML() {
        const attrStr = Object.keys(attrMap).map((k) => ` ${k}="${attrMap[k]}"`).join('');
        const inner = this.childNodes.map((c) => c.outerHTML).join('');
        return `<${this.tagName}${attrStr}>${inner}</${this.tagName}>`;
      },
    };
    for (const c of children) node.appendChild(c);
    return node;
  }

  const maliciousSvg = makeRealishSvgNode('svg', { onload: 'alert(1)', viewBox: '0 0 320 180' }, [
    makeRealishSvgNode('script', {}, []),
    makeRealishSvgNode('foreignObject', {}, [makeRealishSvgNode('body', { onclick: 'evil()' }, [])]),
    makeRealishSvgNode('rect', { width: '100', height: '50', onclick: 'steal()', onerror: 'bad()' }, []),
    makeRealishSvgNode('a', { href: 'javascript:alert(2)', 'xlink:href': '  java\tscript:alert(3)' }, [
      makeRealishSvgNode('path', { d: 'M0 0L10 10' }, []),
    ]),
    makeRealishSvgNode('image', { 'xlink:href': 'data:text/html;base64,PHNjcmlwdD4=' }, []),
    makeRealishSvgNode('set', { attributeName: 'href', to: 'javascript:alert(4)' }, []),
    makeRealishSvgNode('a', { href: '#safe-node' }, []),
  ]);

  const sanitizedDataUrl = api.serializeSvgToDataUrl(maliciousSvg);
  assert.ok(sanitizedDataUrl && sanitizedDataUrl.startsWith('data:image/svg+xml;charset=utf-8,'),
    'serializeSvgToDataUrl must return valid svg data URL');
  const decodedSvg = decodeURIComponent(sanitizedDataUrl.slice('data:image/svg+xml;charset=utf-8,'.length));
  assert.ok(!/<script/i.test(decodedSvg), `serialized SVG must strip <script>, got: ${decodedSvg}`);
  assert.ok(!/<foreignObject/i.test(decodedSvg), `serialized SVG must strip <foreignObject>, got: ${decodedSvg}`);
  assert.ok(!/\bonload=/i.test(decodedSvg), `serialized SVG must strip onload=, got: ${decodedSvg}`);
  assert.ok(!/\bonclick=/i.test(decodedSvg), `serialized SVG must strip onclick=, got: ${decodedSvg}`);
  assert.ok(!/\bonerror=/i.test(decodedSvg), `serialized SVG must strip onerror=, got: ${decodedSvg}`);
  assert.ok(!/javascript:/i.test(decodedSvg), `serialized SVG must strip javascript: href, got: ${decodedSvg}`);
  assert.ok(!/data:text\/html/i.test(decodedSvg), `serialized SVG must strip data:text/html href, got: ${decodedSvg}`);
  assert.ok(!/<set\b/i.test(decodedSvg), `serialized SVG must strip <set attributeName="href">, got: ${decodedSvg}`);
  assert.ok(decodedSvg.includes('d="M0 0L10 10"'), 'serialized SVG must preserve benign <path> geometry');
  assert.ok(decodedSvg.includes('href="#safe-node"'), 'serialized SVG must preserve benign fragment href');
  // Original live SVG must not be mutated
  assert.strictEqual(maliciousSvg.childNodes.length, 7, 'sanitize must only mutate cloned SVG, not live DOM');
}

localEnv.api.teardown();

// ===========================================================================
// 9. Performance: __agDomScheduler integration + fallback streaming filter & maxWaitMs
// ===========================================================================
{
  // 9a. When window.__agDomScheduler is present, media_zoom subscribes to 'media-viewer'
  //     and constructs ZERO extra MutationObservers.
  let fallbackObsConstructed = 0;
  let subscribedId = null;
  let subscribedOpts = null;
  let subscribedCb = null;
  let unsubCalled = false;

  const schedEnvDoc = (() => {
    const h = createHarness();
    h.api.teardown();
    return h;
  })();
  // Fresh context with __agDomScheduler pre-installed
  const miniWin = {
    document: schedEnvDoc.doc,
    __APP_CONFIG__: {},
    __agDomScheduler: {
      __installed: true,
      subscribe(id, cb, opts) {
        subscribedId = id;
        subscribedCb = cb;
        subscribedOpts = opts;
        return () => { unsubCalled = true; };
      },
    },
    addEventListener() {},
    removeEventListener() {},
    getSelection() { return { toString: () => '' }; },
  };
  schedEnvDoc.doc.defaultView = miniWin;
  class CountingMO {
    constructor() { fallbackObsConstructed++; }
    observe() {}
    disconnect() {}
  }
  const sCtx = {
    window: miniWin,
    document: schedEnvDoc.doc,
    navigator: {},
    performance: { now: () => 1000 },
    Date,
    setTimeout,
    clearTimeout,
    setInterval,
    clearInterval,
    MutationObserver: CountingMO,
    console,
  };
  vm.createContext(sCtx);
  vm.runInContext(mediaZoomCode, sCtx);
  assert.strictEqual(fallbackObsConstructed, 0, 'media_zoom must NOT construct its own MutationObserver when __agDomScheduler exists');
  assert.strictEqual(subscribedId, 'media_zoom');
  assert.deepStrictEqual(Array.from(subscribedOpts.contexts), ['media-viewer']);
  assert.strictEqual(subscribedOpts.maxWaitMs, 150, 'media_zoom must set maxWaitMs=150 to prevent streaming starvation');
  miniWin.__agMediaZoom.teardown();
  assert.strictEqual(unsubCalled, true, 'teardownMediaZoom must unsubscribe from __agDomScheduler');

  // 9b. Fallback observer (when __agDomScheduler is absent) ignores chat streaming mutations
  //     and enforces maxWaitMs=150ms so fast continuous media mutations never starve scan.
  let fbNow = 20000;
  let fbNextId = 1;
  const fbTimers = new Map();
  let fbObsCb = null;
  let qsaCalls = 0;

  const fbEnv = createHarness();
  fbEnv.api.teardown();
  const fbDoc = fbEnv.doc;
  const origQsa = fbDoc.querySelectorAll.bind(fbDoc);
  fbDoc.querySelectorAll = (sel) => {
    qsaCalls++;
    return origQsa(sel);
  };
  const fbWin = {
    document: fbDoc,
    __APP_CONFIG__: {},
    addEventListener() {},
    removeEventListener() {},
    getSelection() { return { toString: () => '' }; },
  };
  fbDoc.defaultView = fbWin;
  class CapturingMO {
    constructor(cb) { fbObsCb = cb; }
    observe() {}
    disconnect() {}
  }
  const fbSetTimer = (fn, ms) => {
    const id = fbNextId++;
    fbTimers.set(id, { fn, at: fbNow + (ms || 0) });
    return id;
  };
  const fbClearTimer = (id) => fbTimers.delete(id);
  const fbAdvance = (ms) => {
    const target = fbNow + ms;
    while (true) {
      let earliest = null;
      let earliestId = null;
      for (const [id, t] of fbTimers.entries()) {
        if (t.at <= target && (!earliest || t.at < earliest.at)) {
          earliest = t;
          earliestId = id;
        }
      }
      if (!earliest) break;
      fbNow = earliest.at;
      fbTimers.delete(earliestId);
      earliest.fn();
    }
    fbNow = target;
  };
  const fbCtx = {
    window: fbWin,
    document: fbDoc,
    navigator: {},
    performance: { now: () => fbNow },
    Date: Object.assign(function (...a) { return new Date(...a); }, { now: () => fbNow }),
    setTimeout: fbSetTimer,
    clearTimeout: fbClearTimer,
    setInterval: () => 0,
    clearInterval: () => {},
    MutationObserver: CapturingMO,
    console,
  };
  vm.createContext(fbCtx);
  vm.runInContext(mediaZoomCode, fbCtx);
  assert.ok(typeof fbObsCb === 'function', 'fallback observer must install when __agDomScheduler is absent');

  // Stream 50 chunks into [data-testid="agent-response"] -> must trigger ZERO scans!
  const streamBox = makeNodeIn(fbDoc, fbDoc.body, 'div', { 'data-testid': 'agent-response' }, { width: 360, height: 300 });
  qsaCalls = 0;
  for (let i = 0; i < 50; i++) {
    const sp = makeNodeIn(fbDoc, streamBox, 'span', {}, { width: 50, height: 16 });
    fbObsCb([{ target: streamBox, addedNodes: [sp], removedNodes: [] }]);
    fbAdvance(10);
  }
  fbAdvance(500);
  assert.strictEqual(qsaCalls, 0, 'fallback observer must ignore chat streaming mutations (0 scans)');

  // Continuous relevant media-modal mutations every 15ms (< 32ms debounce) must NOT starve beyond 150ms maxWaitMs!
  const burstModal = makeNodeIn(fbDoc, fbDoc.body, 'div', { 'data-testid': 'media-modal' }, { width: 360, height: 700 });
  qsaCalls = 0;
  for (let i = 0; i < 12; i++) {
    fbObsCb([{ target: fbDoc.body, addedNodes: [burstModal], removedNodes: [] }]);
    fbAdvance(15); // 12 * 15ms = 180ms > 150ms maxWaitMs, every interval < 32ms debounce
  }
  assert.ok(qsaCalls > 0, 'fallback scheduleScan must fire within maxWaitMs=150ms even under continuous 15ms mutations');
  fbWin.__agMediaZoom.teardown();
}

console.log('media_zoom selftest: OK');
EOF
fi
