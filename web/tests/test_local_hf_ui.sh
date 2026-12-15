#!/usr/bin/env bash
# Tests for the Local Hugging Face GGUF Gallery & llama.cpp UI inside ai_models_menu.
set -euo pipefail
WEB_DIR="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"

LOCAL_HF_SRC="$WEB_DIR/src/patches/ai_models_menu/local_hf.js"
MODAL_SRC="$WEB_DIR/src/patches/ai_models_menu/modal.js"
STYLES_SRC="$WEB_DIR/src/patches/ai_models_menu/styles.js"
BUNDLE="$WEB_DIR/generated/patches/ai_models_menu.js"

# Auto-build bundle if missing or stale
need_build=0
if [ ! -f "$BUNDLE" ]; then
    need_build=1
else
    for srcf in "$WEB_DIR/src/patches/ai_models_menu/"*.js; do
        if [ "$srcf" -nt "$BUNDLE" ]; then
            need_build=1
            break
        fi
    done
fi
if [ "$need_build" -eq 1 ]; then
    bash "$WEB_DIR/build.sh" >/dev/null
fi

# 1. Static guards
if grep -Fq 'innerHTML' "$LOCAL_HF_SRC"; then
    echo "Security regression: innerHTML found in $LOCAL_HF_SRC" >&2
    exit 1
fi
if grep -Fq 'insertAdjacentHTML' "$LOCAL_HF_SRC"; then
    echo "Security regression: insertAdjacentHTML found in $LOCAL_HF_SRC" >&2
    exit 1
fi
if grep -Fq 'localStorage' "$LOCAL_HF_SRC"; then
    echo "Privacy regression: localStorage found in $LOCAL_HF_SRC" >&2
    exit 1
fi
if grep -Eq 'console\.(log|warn|error|info|debug)' "$LOCAL_HF_SRC"; then
    echo "Privacy regression: console.* found in $LOCAL_HF_SRC" >&2
    exit 1
fi
if grep -Fq ':has(' "$STYLES_SRC"; then
    echo "CSS compat regression: :has( selector found in $STYLES_SRC" >&2
    exit 1
fi
if ! grep -Fq 'top: 0; right: 0; bottom: 0; left: 0; inset: 0;' "$STYLES_SRC"; then
    echo "CSS compat regression: missing top/right/bottom/left fallback before inset: 0 in $STYLES_SRC" >&2
    exit 1
fi

command -v node >/dev/null 2>&1 || { echo "node required for test_local_hf_ui.sh" >&2; exit 0; }
node --check "$BUNDLE"

# 2. Node MiniDOM functional & XSS safety tests
node - "$BUNDLE" <<'EOF'
const fs = require('fs');
const vm = require('vm');
const assert = require('assert');
const code = fs.readFileSync(process.argv[2], 'utf8');

function matchesSelector(el, sel) {
  if (!el || !el.tagName) return false;
  sel = sel.trim();
  const attrRe = /\[([a-zA-Z0-9_-]+)(?:="([^"]*)")?\]/g;
  const attrs = [];
  let rest = sel.replace(attrRe, (_, k, v) => {
    attrs.push([k, v]);
    return '';
  });
  const classMatches = [];
  rest = rest.replace(/\.([a-zA-Z0-9_-]+)/g, (_, cls) => {
    classMatches.push(cls);
    return '';
  });
  const idMatch = rest.match(/#([a-zA-Z0-9_-]+)/);
  if (idMatch) {
    rest = rest.replace(idMatch[0], '');
    if (el.id !== idMatch[1]) return false;
  }
  const tag = rest.trim().toLowerCase();
  if (tag && el.tagName.toLowerCase() !== tag) return false;
  for (const [k, v] of attrs) {
    const actual = el.getAttribute(k);
    if (v === undefined) {
      if (actual === null) return false;
    } else if (actual !== v) {
      return false;
    }
  }
  for (const cls of classMatches) {
    if (!el.classList.contains(cls)) return false;
  }
  return true;
}

class MiniElement {
  constructor(tagName) {
    this.tagName = String(tagName || 'div').toUpperCase();
    this.children = [];
    this.parentNode = null;
    this._attrs = new Map();
    this._listeners = new Map();
    this.style = {};
    this._text = '';
    this.value = '';
    this.checked = false;
    this.disabled = false;
    this.type = '';
    this.placeholder = '';
    this.title = '';
    this.id = '';
    this.scrollTop = 0;
    this.className = '';
    this.classList = {
      contains: (c) => this.className.split(/\s+/).filter(Boolean).includes(c),
      add: (...cs) => {
        const set = new Set(this.className.split(/\s+/).filter(Boolean));
        cs.forEach((c) => set.add(c));
        this.className = Array.from(set).join(' ');
      },
      remove: (...cs) => {
        const set = new Set(this.className.split(/\s+/).filter(Boolean));
        cs.forEach((c) => set.delete(c));
        this.className = Array.from(set).join(' ');
      },
    };
  }
  get firstChild() { return this.children[0] || null; }
  get textContent() {
    if (this.children.length === 0) return this._text;
    return this._text + this.children.map((c) => c.textContent).join('');
  }
  set textContent(v) {
    this._text = String(v === undefined || v === null ? '' : v);
    this.children = [];
  }
  get innerHTML() { return this._text; }
  set innerHTML(v) {
    this._text = String(v || '');
    this.children = [];
  }
  setAttribute(k, v) {
    this._attrs.set(k, String(v));
    if (k === 'id') this.id = String(v);
    if (k === 'class') this.className = String(v);
  }
  getAttribute(k) {
    if (k === 'id' && this.id) return this.id;
    return this._attrs.has(k) ? this._attrs.get(k) : null;
  }
  removeAttribute(k) { this._attrs.delete(k); }
  appendChild(child) {
    if (!child) return child;
    if (child.parentNode) child.parentNode.removeChild(child);
    child.parentNode = this;
    this.children.push(child);
    return child;
  }
  removeChild(child) {
    const idx = this.children.indexOf(child);
    if (idx >= 0) {
      this.children.splice(idx, 1);
      child.parentNode = null;
    }
    return child;
  }
  remove() {
    if (this.parentNode) this.parentNode.removeChild(this);
  }
  contains(node) {
    let cur = node;
    while (cur) {
      if (cur === this) return true;
      cur = cur.parentNode;
    }
    return false;
  }
  addEventListener(type, fn) {
    if (!this._listeners.has(type)) this._listeners.set(type, []);
    this._listeners.get(type).push(fn);
  }
  removeEventListener(type, fn) {
    const arr = this._listeners.get(type);
    if (!arr) return;
    const idx = arr.indexOf(fn);
    if (idx >= 0) arr.splice(idx, 1);
  }
  dispatchEvent(ev) {
    const evt = ev || { type: '' };
    evt.target = evt.target || this;
    evt.preventDefault = evt.preventDefault || (() => {});
    evt.stopPropagation = evt.stopPropagation || (() => {});
    const arr = this._listeners.get(evt.type) || [];
    for (const fn of arr) fn.call(this, evt);
  }
  click() {
    if (this.disabled) return;
    this.dispatchEvent({ type: 'click', target: this });
  }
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
  }
  querySelector(sel) {
    return this.querySelectorAll(sel)[0] || null;
  }
}

function createHarness(android) {
  const head = new MiniElement('head');
  const body = new MiniElement('body');
  const docEl = new MiniElement('html');
  docEl.appendChild(head);
  docEl.appendChild(body);
  const winListeners = new Map();
  let nextTimerId = 1;
  const activeTimers = new Map();
  const doc = {
    readyState: 'complete',
    head,
    body,
    documentElement: docEl,
    createElement: (tag) => new MiniElement(tag),
    getElementById: (id) => docEl.querySelector('#' + id),
    querySelector: (sel) => docEl.querySelector(sel),
    querySelectorAll: (sel) => docEl.querySelectorAll(sel),
    addEventListener: () => {},
    removeEventListener: () => {},
  };
  const win = {
    __APP_CONFIG__: {},
    __AG_NATIVE_BRIDGE_TOKEN__: 'tok-hf-123',
    Android: android,
    localStorage: { getItem: () => null, setItem: () => {}, removeItem: () => {} },
    addEventListener: (ev, fn) => {
      if (!winListeners.has(ev)) winListeners.set(ev, []);
      winListeners.get(ev).push(fn);
    },
    removeEventListener: (ev, fn) => {
      if (!winListeners.has(ev)) return;
      winListeners.set(ev, winListeners.get(ev).filter((f) => f !== fn));
    },
    dispatchEvent: (ev) => {
      const list = (winListeners.get(ev.type) || []).slice();
      for (const fn of list) fn(ev);
    },
    matchMedia: () => ({ matches: false, addEventListener: () => {}, removeEventListener: () => {} }),
  };
  const ctx = {
    window: win,
    document: doc,
    localStorage: win.localStorage,
    console,
    setTimeout: (fn, ms) => {
      const id = nextTimerId++;
      activeTimers.set(id, { fn, ms });
      return id;
    },
    clearTimeout: (id) => { activeTimers.delete(id); },
    setInterval: () => 1,
    clearInterval: () => {},
    requestAnimationFrame: (fn) => fn(),
    MutationObserver: function () { this.observe = () => {}; this.disconnect = () => {}; },
  };
  vm.createContext(ctx);
  vm.runInContext(code, ctx);
  return { win, doc, body, activeTimers };
}

function makeBaseState(overrides) {
  return Object.assign({
    runtimeInstalled: false,
    availableBackends: ['cpu', 'vulkan'],
    totalRamMb: 8192,
    availRamMb: 5120,
    freeStorageMb: 24576,
    serverStatus: 'stopped',
    activeModelId: '',
    activeContextSize: 0,
    recentLog: '',
    activeDownloads: [],
    downloadedModels: [],
    curatedModels: [
      {
        repoId: 'unsloth/Qwen3-4B-GGUF',
        filename: 'Qwen3-4B-Q4_K_M.gguf',
        displayName: 'Qwen3 4B',
        sizeMb: 2500,
        quantization: 'Q4_K_M',
        recommended: true,
        compatibility: { level: 'compatible', estimatedRamMb: 3600 },
      },
      {
        repoId: 'unsloth/Qwen3-8B-GGUF',
        filename: 'Qwen3-8B-Q4_K_M.gguf',
        displayName: 'Qwen3 8B',
        sizeMb: 5030,
        quantization: 'Q4_K_M',
        recommended: false,
        compatibility: { level: 'tight', estimatedRamMb: 6800 },
      },
    ],
    contextSize: 8192,
    kvCacheQuant: 'q8_0',
    backend: 'cpu',
    idleTimeoutSec: 300,
    compactLocalPrompt: true,
    hasHfToken: true,
  }, overrides || {});
}

// Test 1: Initial load, RAM/storage, runtime install CTA, curated cards, footer hides Save & Apply
{
  const calls = [];
  let state = makeBaseState();
  const h = createHarness({
    getAiConfig: () => JSON.stringify({ enabled: true, profiles: [] }),
    getLocalLlmState: (tok) => { calls.push(['getLocalLlmState', tok]); return JSON.stringify(state); },
    installLocalLlmRuntime: (tok, backend) => { calls.push(['installLocalLlmRuntime', tok, backend]); return true; },
  });
  h.win.__agAiModels.openModal(null, 'local');

  assert.ok(calls.some((c) => c[0] === 'getLocalLlmState' && c[1] === 'tok-hf-123'), 'getLocalLlmState called with token');
  const txt = h.body.textContent;
  assert.ok(txt.includes('5.0 GB / 8.0 GB'), 'RAM bar text must show avail / total GB');
  assert.ok(txt.includes('24.0 GB'), 'Free storage must be shown');
  assert.ok(txt.includes('Local HF'), 'Local HF tab must be rendered');
  assert.ok(!txt.includes('Save & Apply'), 'Save & Apply button must be hidden on Local HF tab');
  assert.ok(h.body.querySelector('[data-agy-hf-refresh="1"]'), 'Refresh footer button must exist');
  assert.ok(h.body.querySelector('[data-agy-hf-close="1"]'), 'Close footer button must exist');
  assert.ok(h.body.querySelector('[data-agy-hf-curated="unsloth/Qwen3-4B-GGUF"]'), 'Curated card must render');

  const installBtn = h.body.querySelector('[data-agy-hf-install-runtime="1"]');
  assert.ok(installBtn, 'Install llama.cpp button must render when runtimeInstalled=false');
  installBtn.click();
  assert.deepStrictEqual(calls.find((c) => c[0] === 'installLocalLlmRuntime'), ['installLocalLlmRuntime', 'tok-hf-123', 'cpu']);
}

// Test 2: Live HF search, Choose Quantization, Download, Progress Event, XSS safety
{
  const calls = [];
  const state = makeBaseState({ runtimeInstalled: true });
  const h = createHarness({
    getAiConfig: () => JSON.stringify({ enabled: true, profiles: [] }),
    getLocalLlmState: () => JSON.stringify(state),
    searchHuggingFaceModels: (tok, reqId, q) => { calls.push(['search', tok, reqId, q]); },
    listHuggingFaceRepoFiles: (tok, reqId, repoId) => { calls.push(['files', tok, reqId, repoId]); },
    downloadLocalLlmModel: (tok, specJson) => { calls.push(['download', tok, JSON.parse(specJson)]); },
    cancelLocalLlmDownload: (tok, modelId) => { calls.push(['cancel', tok, modelId]); },
  });
  h.win.__agAiModels.openModal(null, 'local');

  const searchInput = h.body.querySelector('[data-agy-hf-search="1"]');
  searchInput.value = 'qwen3';
  searchInput.dispatchEvent({ type: 'input', target: searchInput });
  h.body.querySelector('[data-agy-hf-search-btn="1"]').click();

  const searchCall = calls.find((c) => c[0] === 'search');
  assert.ok(searchCall && searchCall[1] === 'tok-hf-123' && searchCall[3] === 'qwen3');

  const xssRepo = 'evil/<img src=x onerror=alert(1)>-GGUF';
  h.win.__onAgLocalLlmSearchResult({
    requestId: searchCall[2],
    ok: true,
    results: [
      { repoId: xssRepo, downloads: 1234, likes: 56, gated: true },
    ],
  });
  assert.strictEqual(h.body.querySelectorAll('img').length, 0, 'XSS payload must never create <img> elements');
  assert.ok(h.body.querySelector(`[data-agy-hf-repo="${xssRepo}"]`), 'Repo card rendered safely');
  assert.ok(h.body.textContent.includes('Gated'), 'Gated pill must appear');

  h.body.querySelector(`[data-agy-hf-inspect-repo="${xssRepo}"]`).click();
  const filesCall = calls.find((c) => c[0] === 'files');
  assert.ok(filesCall && filesCall[3] === xssRepo);

  h.win.__onAgLocalLlmFilesResult({
    requestId: filesCall[2],
    repoId: xssRepo,
    ok: true,
    files: [
      { filename: 'model-Q4_K_M.gguf', quant: 'Q4_K_M', sizeBytes: 1000 * 1024 * 1024, sizeMb: 1000, compatibility: { level: 'compatible' } },
    ],
  });

  const dlBtn = h.body.querySelector(`[data-agy-hf-download-file="${xssRepo}/model-Q4_K_M.gguf"]`);
  assert.ok(dlBtn, 'Download button for GGUF file must render');
  dlBtn.click();
  const dlCall = calls.find((c) => c[0] === 'download');
  assert.ok(dlCall && dlCall[2].repoId === xssRepo && dlCall[2].filename === 'model-Q4_K_M.gguf');

  // Progress bar update via __onAgLocalLlmEvent
  h.win.__onAgLocalLlmEvent({
    type: 'download_progress',
    modelId: `${xssRepo}/model-Q4_K_M.gguf`,
    displayName: 'XSS Test',
    downloadedBytes: 500 * 1024 * 1024,
    totalBytes: 1000 * 1024 * 1024,
    percent: 50,
  });
  const fill = h.body.querySelector('.agy-hf-progress-fill');
  assert.ok(fill && fill.style.width === '50%', 'Progress bar fill width must update to 50%');

  const cancelBtn = h.body.querySelector(`[data-agy-hf-cancel-dl="${xssRepo}/model-Q4_K_M.gguf"]`);
  assert.ok(cancelBtn, 'Cancel download button must exist');
  cancelBtn.click();
  assert.ok(calls.some((c) => c[0] === 'cancel' && c[2] === `${xssRepo}/model-Q4_K_M.gguf`));
}

// Test 3: Start/Stop/Delete downloaded model & Save Settings (keep blank token + clear token)
{
  const calls = [];
  const state = makeBaseState({
    runtimeInstalled: true,
    serverStatus: 'running',
    activeModelId: 'qwen3-4b',
    activeContextSize: 8192,
    totalRamMb: 7577,
    availRamMb: 1331,
    recentLog: 'llama-server ready',
    downloadedModels: [
      { id: 'qwen3-4b', displayName: 'Qwen3 4B', quant: 'Q4_K_M', sizeMb: 2500 },
      { id: 'qwen3-1.7b', displayName: 'Qwen3 1.7B', quant: 'Q4_K_M', sizeMb: 1055 },
      { id: 'llama-3b', displayName: 'Llama 3.2 3B', quant: 'Q4_K_M', sizeMb: 2020 },
    ],
  });
  const h = createHarness({
    getAiConfig: () => JSON.stringify({ enabled: true, profiles: [] }),
    getLocalLlmState: () => JSON.stringify(state),
    startLocalLlmServer: (tok, id) => { calls.push(['start', tok, id]); },
    stopLocalLlmServer: (tok) => { calls.push(['stop', tok]); },
    deleteLocalLlmModel: (tok, id) => { calls.push(['delete', tok, id]); },
    saveLocalLlmSettings: (tok, json) => { calls.push(['saveSettings', tok, JSON.parse(json)]); },
  });
  h.win.__agAiModels.openModal(null, 'local');

  assert.ok(h.body.querySelector('[data-agy-hf-local-model="qwen3-4b"]'));
  const qwen17Card = h.body.querySelector('[data-agy-hf-local-model="qwen3-1.7b"]');
  assert.ok(qwen17Card, 'qwen3-1.7b downloaded card must render');
  assert.ok(!qwen17Card.textContent.includes('Too Large'), '1.03 GB model on 7.4 GB total / 1.3 GB avail device must not show Too Large');
  assert.ok(qwen17Card.textContent.includes('Tight RAM'), '1.03 GB model on 1.3 GB avail device should show Tight RAM');
  h.body.querySelector('[data-agy-hf-start-model="llama-3b"]').click();
  assert.deepStrictEqual(calls.find((c) => c[0] === 'start'), ['start', 'tok-hf-123', 'llama-3b']);

  h.body.querySelector('[data-agy-hf-stop-server="1"]').click();
  assert.deepStrictEqual(calls.find((c) => c[0] === 'stop'), ['stop', 'tok-hf-123']);

  h.body.querySelector('[data-agy-hf-delete-model="llama-3b"]').click();
  assert.deepStrictEqual(calls.find((c) => c[0] === 'delete'), ['delete', 'tok-hf-123', 'llama-3b']);

  // Expand collapsible settings
  const toggleBtn = h.body.querySelector('.agy-hf-settings-toggle');
  assert.ok(toggleBtn, 'Settings toggle button must exist');
  toggleBtn.click();

  // Save with blank token (must preserve existing token -> omit hfToken & clearHfToken)
  h.body.querySelector('[data-agy-hf-save-settings="1"]').click();
  const save1 = calls.filter((c) => c[0] === 'saveSettings')[0];
  assert.ok(save1, 'First saveSettings call recorded');
  assert.strictEqual(save1[2].hfToken, undefined, 'Blank token must be omitted');
  assert.strictEqual(save1[2].clearHfToken, undefined, 'clearHfToken must not be set when keeping token');

  // Click Clear Token and save again
  h.body.querySelector('[data-agy-hf-clear-token="1"]').click();
  h.body.querySelector('[data-agy-hf-save-settings="1"]').click();
  const save2 = calls.filter((c) => c[0] === 'saveSettings')[1];
  assert.ok(save2 && save2[2].clearHfToken === true, 'clearHfToken must be true after clicking Clear Token');
}

// Test 4: Graceful fallback when Android bridge is unavailable
{
  const h = createHarness(undefined);
  h.win.__agAiModels.openModal(null, 'local');
  assert.ok(h.body.textContent.includes('unavailable'), 'Missing bridge notice must be shown');
}

// Test 5: Real nested Java LocalLlmManager.getStateJson() schema, 2-arg HF callbacks, Java install_* events, and onOrchBridgeReady safety
{
  const calls = [];
  let nestedState = {
    ok: true,
    runtime: {
      installed: false,
      installing: false,
      binaryPath: '/usr/bin/llama-server',
      backends: { cpu: true, vulkan: true, opencl: false },
    },
    server: {
      state: 'stopped',
      running: false,
      port: 11435,
      baseUrl: 'http://127.0.0.1:11435/v1',
      loadedModelId: '',
      loadedBackend: '',
      effectiveContextSize: 0,
      lastError: '',
    },
    settings: {
      contextSize: 6144,
      kvCacheQuant: 'q8_0',
      backend: 'cpu',
      idleTimeoutSec: 300,
      compactLocalPrompt: true,
      activeModelId: '',
      hasHfToken: false,
    },
    device: { totalRamMb: 12288, availRamMb: 7168, freeStorageMb: 32768, cpuCores: 8 },
    catalog: [
      {
        id: 'unsloth/Qwen3-4B-GGUF',
        repoId: 'unsloth/Qwen3-4B-GGUF',
        filename: 'Qwen3-4B-Q4_K_M.gguf',
        displayName: 'Qwen3 4B',
        sizeMb: 2500,
        quantization: 'Q4_K_M',
        recommended: true,
        compatibility: { level: 'compatible', estimatedRamMb: 3600 },
      },
    ],
    models: [
      {
        id: 'unsloth-qwen3-1.7b-gguf-qwen3-1.7b-q4_k_m',
        repoId: 'unsloth/Qwen3-1.7B-GGUF',
        filename: 'Qwen3-1.7B-Q4_K_M.gguf',
        displayName: 'Qwen3 1.7B',
        sizeMb: 1110,
        quantization: 'Q4_K_M',
      },
    ],
    activeDownloads: [],
  };

  const h = createHarness({
    getAiConfig: () => JSON.stringify({ enabled: true, profiles: [] }),
    getLocalLlmState: () => JSON.stringify(nestedState),
    installLocalLlmRuntime: (tok, backend) => { calls.push(['install', tok, backend]); },
    searchHuggingFaceModels: (tok, reqId, q) => { calls.push(['search', tok, reqId, q]); },
    listHuggingFaceRepoFiles: (tok, reqId, repoId) => { calls.push(['files', tok, reqId, repoId]); },
  });
  h.win.__agAiModels.openModal(null, 'local');

  // Regression guard: orchestrator bridge events must NOT throw ReferenceError on Local HF tab
  assert.doesNotThrow(() => {
    h.win.dispatchEvent({ type: 'agy:orchestrator-bridge-ready' });
    h.win.dispatchEvent({ type: 'agy:hybrid-orch-changed' });
  }, 'onOrchBridgeReady must not throw on Local HF tab');

  assert.ok(h.body.textContent.includes('7.0 GB / 12.0 GB'), 'Nested device RAM rendered');
  assert.ok(h.body.querySelector('[data-agy-hf-curated="unsloth/Qwen3-4B-GGUF"]'), 'Nested catalog[] curated model rendered');
  assert.ok(h.body.querySelector('[data-agy-hf-local-model="unsloth-qwen3-1.7b-gguf-qwen3-1.7b-q4_k_m"]'), 'Nested models[] downloaded model rendered');

  // Custom contextSize (6144) preserved in settings select
  h.body.querySelector('.agy-hf-settings-toggle').click();
  const ctxSel = h.body.querySelector('[data-agy-hf-ctx="1"]');
  assert.ok(ctxSel && ctxSel.children.some((o) => o.value === '6144' && o.selected), 'Custom contextSize option preserved');

  // Java install_start / install_log / install_done events
  h.win.__onAgLocalLlmEvent({ type: 'install_start', message: 'Running: pkg install llama-cpp' });
  assert.ok(h.body.querySelector('[data-agy-hf-install-runtime="1"]').disabled, 'Install button disabled during install_start');
  h.win.__onAgLocalLlmEvent({ type: 'install_log', message: 'Unpacking llama-cpp...' });
  assert.ok(h.body.textContent.includes('Unpacking llama-cpp...'), 'Install log rendered');
  nestedState.runtime.installed = true;
  h.win.__onAgLocalLlmEvent({ type: 'install_done', ok: true, backend: 'cpu' });
  assert.strictEqual(h.body.querySelector('[data-agy-hf-install-runtime="1"]'), null, 'Install CTA replaced after install_done');

  // 2-argument Java callbacks for search and files (including error without repoId)
  const searchInput = h.body.querySelector('[data-agy-hf-search="1"]');
  searchInput.value = 'gemma';
  searchInput.dispatchEvent({ type: 'input', target: searchInput });
  h.body.querySelector('[data-agy-hf-search-btn="1"]').click();
  const sCall = calls.find((c) => c[0] === 'search');
  h.win.__onAgLocalLlmSearchResult(sCall[2], {
    ok: true,
    models: [{ repoId: 'unsloth/gemma-3-4b-it-GGUF', downloads: 500, likes: 12, gated: false }],
  });
  assert.ok(h.body.querySelector('[data-agy-hf-repo="unsloth/gemma-3-4b-it-GGUF"]'), '2-arg search result rendered');

  h.body.querySelector('[data-agy-hf-inspect-repo="unsloth/gemma-3-4b-it-GGUF"]').click();
  const fCall = calls.find((c) => c[0] === 'files');
  h.win.__onAgLocalLlmFilesResult(fCall[2], { ok: false, error: 'HTTP 403 gated repo', files: [] });
  assert.ok(h.body.textContent.includes('HTTP 403 gated repo'), '2-arg files error without repoId resolved by requestId');
}

// Test 6: Async startLocalLlmServer contract (starting -> server_starting -> server_error -> retry -> server_started, alreadyRunning, sync compat, timer cleanup, catalog refresh)
{
  let refreshUserCount = 0;
  let refreshCatalogCount = 0;
  let startResponse = null;
  let state = {
    ok: true,
    runtime: { installed: true, installing: false, backends: { cpu: true } },
    server: { state: 'stopped', running: false, loadedModelId: '', effectiveContextSize: 0, lastError: '' },
    settings: { contextSize: 8192, kvCacheQuant: 'q8_0', backend: 'cpu', idleTimeoutSec: 300, compactLocalPrompt: true, hasHfToken: false },
    device: { totalRamMb: 8192, availRamMb: 5120, freeStorageMb: 20480 },
    catalog: [],
    models: [
      { id: 'qwen3-4b', displayName: 'Qwen3 4B', quant: 'Q4_K_M', sizeMb: 2500 },
      { id: 'llama-3b', displayName: 'Llama 3.2 3B', quant: 'Q4_K_M', sizeMb: 2020 },
    ],
    activeDownloads: [],
  };

  const h = createHarness({
    getAiConfig: () => JSON.stringify({ enabled: true, profiles: [] }),
    getLocalLlmState: () => JSON.stringify(state),
    startLocalLlmServer: (tok, id) => {
      assert.strictEqual(tok, 'tok-hf-123');
      return typeof startResponse === 'function' ? startResponse(id) : JSON.stringify(startResponse);
    },
    stopLocalLlmServer: () => {
      state.server.state = 'stopped';
      state.server.running = false;
      state.server.loadedModelId = '';
      return true;
    },
  });
  h.win.__agUserStatusRefresh = () => { refreshUserCount++; return Promise.reject(new Error('ignored')); };
  h.win.__agGoogleAccounts = { refreshCatalog: () => { refreshCatalogCount++; } };
  h.win.__agAiModels.openModal(null, 'local');

  // 6a. Immediate error {ok:false, error:...}
  startResponse = { ok: false, error: 'Model file missing' };
  h.body.querySelector('[data-agy-hf-start-model="llama-3b"]').click();
  assert.ok(h.body.textContent.includes('Model file missing'), 'Immediate start error shown');
  assert.strictEqual(h.body.querySelector('[data-agy-hf-start-model="llama-3b"]').disabled, false, 'Button remains enabled after immediate error');
  assert.strictEqual(h.activeTimers.size, 0, 'No watchdog timer armed on immediate error');

  // 6b. Async start -> starting:true -> server_starting -> server_error
  startResponse = { ok: true, starting: true, modelId: 'llama-3b' };
  h.body.querySelector('[data-agy-hf-start-model="llama-3b"]').click();
  assert.strictEqual(h.body.querySelector('[data-agy-hf-start-model="llama-3b"]').textContent, 'Starting...', 'Target button shows Starting...');
  assert.strictEqual(h.body.querySelector('[data-agy-hf-start-model="llama-3b"]').disabled, true, 'Target button disabled while starting');
  assert.strictEqual(h.body.querySelector('[data-agy-hf-start-model="qwen3-4b"]').disabled, true, 'Other model button disabled while starting');
  assert.ok(h.body.querySelector('[data-agy-hf-stop-server="1"]'), 'Stop Server available while starting');
  assert.strictEqual(h.activeTimers.size, 1, 'Watchdog timer armed while starting');

  state.server.state = 'starting';
  state.server.loadedModelId = 'llama-3b';
  h.win.__onAgLocalLlmEvent({ type: 'server_starting', modelId: 'llama-3b', runtimeMode: 'cpu' });
  assert.ok(h.body.textContent.includes('Starting Llama 3.2 3B (cpu)...'), 'server_starting updates status with runtimeMode');

  state.server.state = 'error';
  state.server.running = false;
  state.server.lastError = 'Out of memory';
  h.win.__onAgLocalLlmEvent({ type: 'server_error', ok: false, modelId: 'llama-3b', error: 'Out of memory' });
  assert.ok(h.body.textContent.includes('Out of memory'), 'server_error displays error');
  assert.strictEqual(h.body.querySelector('[data-agy-hf-start-model="llama-3b"]').disabled, false, 'Button re-enabled after server_error');
  assert.strictEqual(h.body.querySelector('[data-agy-hf-start-model="llama-3b"]').textContent, 'Load', 'Button label reset to Load after server_error');
  assert.strictEqual(h.activeTimers.size, 0, 'Watchdog timer cleared on server_error');

  // 6c. Async start -> server_started refreshes UI & Model Picker
  startResponse = { ok: true, starting: true, modelId: 'llama-3b' };
  h.body.querySelector('[data-agy-hf-start-model="llama-3b"]').click();
  assert.strictEqual(h.activeTimers.size, 1);

  state.server = { state: 'running', running: true, loadedModelId: 'llama-3b', effectiveContextSize: 8192, lastError: '' };
  h.win.__onAgLocalLlmEvent({
    type: 'server_started',
    ok: true,
    modelId: 'llama-3b',
    status: state.server,
  });
  assert.strictEqual(h.body.querySelector('[data-agy-hf-start-model="llama-3b"]').textContent, 'Loaded', 'Model shows Loaded on server_started');
  assert.strictEqual(h.body.querySelector('[data-agy-hf-start-model="llama-3b"]').disabled, true);
  assert.strictEqual(h.body.querySelector('[data-agy-hf-start-model="qwen3-4b"]').disabled, false, 'Other model Load button enabled after server_started');
  assert.strictEqual(h.activeTimers.size, 0, 'Watchdog timer cleared on server_started');
  assert.ok(refreshCatalogCount >= 1 && refreshUserCount === 0, 'Model Picker & catalog refreshed via single deduplicated path on server_started');

  // 6d. alreadyRunning response
  const prevRefreshes = refreshCatalogCount;
  startResponse = { ok: true, alreadyRunning: true, status: state.server };
  h.body.querySelector('[data-agy-hf-start-model="qwen3-4b"]').click();
  assert.ok(h.body.textContent.includes('already running'), 'alreadyRunning message shown');
  assert.strictEqual(h.activeTimers.size, 0, 'No timer armed on alreadyRunning');
  assert.ok(refreshCatalogCount > prevRefreshes, 'Refresh triggered on alreadyRunning');

  // 6e. Backwards-compatible synchronous {ok:true, status:{...}} without starting:true
  state.server = { state: 'running', running: true, loadedModelId: 'qwen3-4b', effectiveContextSize: 8192, lastError: '' };
  startResponse = { ok: true, status: state.server };
  h.body.querySelector('[data-agy-hf-start-model="qwen3-4b"]').click();
  assert.strictEqual(h.body.querySelector('[data-agy-hf-start-model="qwen3-4b"]').textContent, 'Loaded', 'Sync mock response transitions to Loaded');
  assert.strictEqual(h.activeTimers.size, 0, 'No timer armed on sync response');

  // 6f. Closing modal while starting clears watchdog timer cleanly (zero timer leaks)
  startResponse = { ok: true, starting: true, modelId: 'llama-3b' };
  h.body.querySelector('[data-agy-hf-start-model="llama-3b"]').click();
  assert.strictEqual(h.activeTimers.size, 1, 'Watchdog timer active before close');
  h.body.querySelector('[data-agy-hf-close="1"]').click();
  assert.strictEqual(h.activeTimers.size, 0, 'Watchdog timer cleared on modal close');
}

// Test 7: Optimistic download slug reconciliation, selector-injection safety, download_complete refresh, and saveLocalLlmSettings {ok:false}
{
  let refreshCount = 0;
  let dlCalls = 0;
  const state = makeBaseState({ runtimeInstalled: true });
  const h = createHarness({
    getAiConfig: () => JSON.stringify({ enabled: true, profiles: [] }),
    getLocalLlmState: () => JSON.stringify(state),
    downloadLocalLlmModel: () => { dlCalls++; },
    saveLocalLlmSettings: () => JSON.stringify({ ok: false, error: 'Disk full' }),
  });
  h.win.__agUserStatusRefresh = () => { refreshCount++; };
  h.win.__agAiModels.openModal(null, 'local');

  // Trigger curated download -> button disables with Downloading..., second click prevented
  const curBtn = h.body.querySelector('[data-agy-hf-download-curated="unsloth/Qwen3-4B-GGUF"]');
  curBtn.click();
  assert.strictEqual(dlCalls, 1);
  const curBtnAfter = h.body.querySelector('[data-agy-hf-download-curated="unsloth/Qwen3-4B-GGUF"]');
  assert.strictEqual(curBtnAfter.disabled, true, 'Curated download button disabled while downloading');
  assert.strictEqual(curBtnAfter.textContent, 'Downloading...', 'Curated button text shows Downloading...');

  // Native Java emits derived slug modelId -> optimistic key reconciled without duplicate cards
  h.win.__onAgLocalLlmEvent({
    type: 'download_progress',
    modelId: 'unsloth-qwen3-4b-gguf-qwen3-4b-q4_k_m',
    downloadedBytes: 500 * 1024 * 1024,
    totalBytes: 2500 * 1024 * 1024,
  });
  assert.strictEqual(h.body.querySelectorAll('[data-agy-hf-dl-card]').length, 1, 'Optimistic download reconciled to single card');

  // Special characters in modelId must not throw CSS selector SyntaxError
  assert.doesNotThrow(() => {
    h.win.__onAgLocalLlmEvent({
      type: 'download_progress',
      modelId: 'weird"\\]id[x]',
      downloadedBytes: 100,
      totalBytes: 200,
    });
    h.win.__onAgLocalLlmEvent({
      type: 'download_progress',
      modelId: 'weird"\\]id[x]',
      downloadedBytes: 150,
      totalBytes: 200,
    });
  }, 'Untrusted modelId must not break DOM progress lookup');

  // download_complete triggers __agUserStatusRefresh
  h.win.__onAgLocalLlmEvent({
    type: 'download_complete',
    modelId: 'unsloth-qwen3-4b-gguf-qwen3-4b-q4_k_m',
    model: { displayName: 'Qwen3 4B', repoId: 'unsloth/Qwen3-4B-GGUF', filename: 'Qwen3-4B-Q4_K_M.gguf' },
  });
  assert.ok(refreshCount >= 1, 'download_complete must trigger __agUserStatusRefresh');

  // saveLocalLlmSettings {ok:false} displays error instead of claiming saved
  h.body.querySelector('.agy-hf-settings-toggle').click();
  h.body.querySelector('[data-agy-hf-save-settings="1"]').click();
  assert.ok(h.body.textContent.includes('Disk full'), 'saveLocalLlmSettings {ok:false} error must be shown');
  assert.ok(!h.body.textContent.includes('Local engine settings saved.'), 'Must not claim saved on ok:false');
}

// Test 8: config.js mergeConfigs preserves managedLocalLlm, compactLocalPrompt, maxLocalTools & never clobbers providers.custom
{
  let savedConfigJson = null;
  let testedIds = [];
  let liveBridgeConfig = {
    enabled: true,
    activeProfileId: 'prof_cloud_1',
    providers: {
      custom: {
        name: 'Custom Endpoint',
        apiKey: 'sk-custom-user-key',
        baseUrl: 'https://my-ollama.example.com/v1',
        wireProtocol: 'openai',
        customHeaders: { 'X-Custom': '1' },
        models: [{ modelId: 'my-custom-model', displayName: 'My Custom', enabled: true }],
      },
    },
    profiles: [
      {
        id: 'prof_cloud_1',
        name: 'OpenAI Key',
        providerId: 'openai',
        apiKey: 'sk-openai-123456',
        baseUrl: 'https://api.openai.com/v1',
        wireProtocol: 'openai',
        models: [{ modelId: 'gpt-4o', displayName: 'GPT-4o', enabled: true }],
        enabled: true,
        priority: 0,
      },
      {
        id: 'local-huggingface',
        name: 'Local Hugging Face',
        providerId: 'custom',
        apiKey: '',
        baseUrl: 'http://127.0.0.1:45172/v1',
        wireProtocol: 'openai',
        models: [{ modelId: 'qwen3-1.7b', displayName: 'Qwen3 1.7B', enabled: true, maxTokens: 8192 }],
        enabled: true,
        priority: 1,
        // Intentionally omit managedLocalLlm/compactLocalPrompt to verify defaults, include maxLocalTools
        maxLocalTools: 16,
      },
    ],
  };

  const h = createHarness({
    getAiConfig: () => JSON.stringify(liveBridgeConfig),
    saveAiConfig: (tok, jsonStr) => {
      savedConfigJson = JSON.parse(jsonStr);
      return true;
    },
    testAiProfileAsync: (tok, reqId, profId) => {
      testedIds.push(profId);
      setTimeout(() => {
        if (typeof h.win.__onAgAiProfileTestResult === 'function') {
          h.win.__onAgAiProfileTestResult(reqId, JSON.stringify({ ok: true, latencyMs: 12 }));
        }
      }, 0);
      return true;
    },
    getLocalLlmState: () => JSON.stringify(makeBaseState({ runtimeInstalled: true })),
  });

  h.win.__agAiModels.openModal(null, 'profiles');

  // Verify local-huggingface card is marked managed, has Local HF button, and no Edit/Delete/Copy
  const localCard = h.body.querySelector('[data-agy-managed-local-card="local-huggingface"]');
  assert.ok(localCard, 'Managed Local HF profile card must render with data-agy-managed-local-card');
  assert.ok(localCard.textContent.includes('Managed by Local HF tab'), 'Managed local subtitle must appear');
  assert.ok(localCard.querySelector('[data-agy-manage-local-hf="1"]'), 'Managed local card must have Local HF button');
  const cardBtns = localCard.querySelectorAll('button').map((b) => b.textContent);
  assert.ok(!cardBtns.includes('Edit') && !cardBtns.includes('Delete') && !cardBtns.includes('Copy'),
    'Managed local profile must not expose Edit/Delete/Copy buttons');

  // Test All must exclude local-huggingface and only test cloud profiles
  const testAllBtn = h.body.querySelectorAll('button').find((b) => b.textContent === 'Test All');
  assert.ok(testAllBtn, 'Test All button must exist');
  testAllBtn.click();
  assert.deepStrictEqual(testedIds, ['prof_cloud_1'], 'Test All must skip local-huggingface managed profile');

  // Simulate LocalLlmManager.syncAiProfile writing a new model + updated maxLocalTools while user visits Local HF tab
  localCard.querySelector('[data-agy-manage-local-hf="1"]').click();
  liveBridgeConfig.profiles[1].models.push({ modelId: 'qwen3-4b', displayName: 'Qwen3 4B', enabled: true, maxTokens: 16384 });
  liveBridgeConfig.profiles[1].managedLocalLlm = true;
  liveBridgeConfig.profiles[1].compactLocalPrompt = true;
  liveBridgeConfig.profiles[1].maxLocalTools = 24;

  // Switch back to Profiles tab -> must reload fresh cfg from AndroidBridge
  const profilesTabBtn = h.body.querySelectorAll('.agy-ai-tab').find((b) => b.textContent.startsWith('Profiles'));
  assert.ok(profilesTabBtn, 'Profiles tab button must exist');
  profilesTabBtn.click();

  // Save from Profiles tab -> must preserve managedLocalLlm, compactLocalPrompt, maxLocalTools, new models, and NOT clobber providers.custom
  const saveProfilesBtn = h.body.querySelectorAll('button').find((b) => b.textContent.includes('Save'));
  assert.ok(saveProfilesBtn, 'Save button must exist');
  saveProfilesBtn.click();
  assert.ok(savedConfigJson, 'saveAiConfig must have been called');
  const savedLocal = savedConfigJson.profiles.find((p) => p.id === 'local-huggingface');
  assert.ok(savedLocal, 'local-huggingface profile must remain present after Save');
  assert.strictEqual(savedLocal.managedLocalLlm, true, 'managedLocalLlm must be preserved');
  assert.strictEqual(savedLocal.compactLocalPrompt, true, 'compactLocalPrompt must be preserved');
  assert.strictEqual(savedLocal.maxLocalTools, 24, 'maxLocalTools must be preserved');
  assert.strictEqual(savedLocal.models.length, 2, 'Freshly synced Local HF models must not be overwritten by stale snapshot');
  assert.strictEqual(savedConfigJson.providers.custom.baseUrl, 'https://my-ollama.example.com/v1',
    'local-huggingface must not clobber providers.custom.baseUrl');
  assert.strictEqual(savedConfigJson.providers.custom.apiKey, 'sk-custom-user-key',
    'local-huggingface must not clobber providers.custom.apiKey');
}

// Test 9: Local HF settings (reasoningBudget, maxLocalTools, RAM warning, restartRequired + Reload/startLocalLlmServerWithOptions),
//         async stop/delete, in-place install_log throttling, server.recentLog, and download bytesPerSec speed
{
  let savedSettingsPayload = null;
  let startWithOptsArgs = null;
  let stopCalls = 0;
  let deleteCalls = 0;
  const state = {
    ok: true,
    runtime: { installed: true, installing: false, backends: { cpu: true } },
    server: {
      state: 'running',
      running: true,
      loadedModelId: 'qwen3-4b',
      effectiveContextSize: 8192,
      lastError: '',
      recentLog: 'llama_model_load: loaded Qwen3-4B successfully',
    },
    settings: {
      contextSize: 8192,
      kvCacheQuant: 'q8_0',
      backend: 'cpu',
      idleTimeoutSec: 300,
      compactLocalPrompt: true,
      reasoningBudget: 0,
      maxLocalTools: 24,
      hasHfToken: false,
    },
    device: { totalRamMb: 7573, availRamMb: 2150, freeStorageMb: 20480 },
    catalog: [],
    models: [
      { id: 'qwen3-4b', displayName: 'Qwen3 4B', quant: 'Q4_K_M', sizeMb: 2382 },
    ],
    activeDownloads: [],
  };

  const h = createHarness({
    getAiConfig: () => JSON.stringify({ enabled: true, profiles: [] }),
    getLocalLlmState: () => JSON.stringify(state),
    saveLocalLlmSettings: (tok, payloadStr) => {
      savedSettingsPayload = JSON.parse(payloadStr);
      state.settings.contextSize = savedSettingsPayload.contextSize;
      state.settings.reasoningBudget = savedSettingsPayload.reasoningBudget;
      state.settings.maxLocalTools = savedSettingsPayload.maxLocalTools;
      return JSON.stringify({ ok: true, restartRequired: true });
    },
    startLocalLlmServer: () => JSON.stringify({ ok: true, starting: true, modelId: 'qwen3-4b' }),
    startLocalLlmServerWithOptions: (tok, id, rtMode, ctxOv) => {
      startWithOptsArgs = [id, rtMode, ctxOv];
      return JSON.stringify({ ok: true, starting: true, modelId: id });
    },
    stopLocalLlmServer: () => {
      stopCalls++;
      return JSON.stringify({ ok: true, stopping: true });
    },
    deleteLocalLlmModel: (tok, id) => {
      deleteCalls++;
      return JSON.stringify({ ok: true, deleting: true, modelId: id });
    },
  });

  h.win.__agAiModels.openModal(null, 'local');

  // 9a. Nested server.recentLog renders Show Server Log button
  const showLogBtn = h.body.querySelectorAll('button').find((b) => b.textContent === 'Show Server Log');
  assert.ok(showLogBtn, 'Show Server Log button must render for data.server.recentLog');
  showLogBtn.click();
  assert.ok(h.body.textContent.includes('loaded Qwen3-4B successfully'), 'Nested server.recentLog must display');

  // 9b. download_progress renders bytesPerSec speed
  h.win.__onAgLocalLlmEvent({
    type: 'download_progress',
    modelId: 'speed-test-model',
    displayName: 'Speed Model',
    downloadedBytes: 256 * 1024 * 1024,
    totalBytes: 1024 * 1024 * 1024,
    bytesPerSec: 12.5 * 1024 * 1024,
  });
  assert.ok(h.body.textContent.includes('12.5 MB/s'), 'Download progress must render bytesPerSec speed');

  // 9c. Settings: live RAM, reasoningBudget, maxLocalTools, high-RAM warning on 32768 ctx, autoRestart + restartRequired + Reload
  h.body.querySelector('.agy-hf-settings-toggle').click();
  assert.ok(h.body.querySelector('[data-agy-hf-live-ram="1"]'), 'Live RAM readout must appear in settings');

  const ctxSel = h.body.querySelector('[data-agy-hf-ctx="1"]');
  ctxSel.value = '32768';
  ctxSel.dispatchEvent({ type: 'change', target: ctxSel });
  assert.ok(h.body.querySelector('[data-agy-hf-ram-warning="1"]'), 'High-RAM warning must appear for 32768 ctx on 2.1GB available RAM');

  const rbSel = h.body.querySelector('[data-agy-hf-reasoning-budget="1"]');
  assert.ok(rbSel, 'Reasoning budget select must exist');
  rbSel.value = '512';
  rbSel.dispatchEvent({ type: 'change', target: rbSel });

  const toolsSel = h.body.querySelector('[data-agy-hf-max-tools="1"]');
  assert.ok(toolsSel, 'Max local tools select must exist');
  toolsSel.value = '16';
  toolsSel.dispatchEvent({ type: 'change', target: toolsSel });

  h.body.querySelector('[data-agy-hf-save-settings="1"]').click();
  assert.strictEqual(savedSettingsPayload.reasoningBudget, 512, 'reasoningBudget must be saved');
  assert.strictEqual(savedSettingsPayload.maxLocalTools, 16, 'maxLocalTools must be saved');
  assert.strictEqual(savedSettingsPayload.autoRestart, true, 'autoRestart must be true while server is running');
  assert.ok(h.body.textContent.includes('Reload'), 'restartRequired must prompt user to Reload');

  const reloadBtn = h.body.querySelector('[data-agy-hf-reload-model="qwen3-4b"]');
  assert.ok(reloadBtn && !reloadBtn.disabled, 'Reload button must be enabled on loaded model card');
  reloadBtn.click();
  assert.deepStrictEqual(startWithOptsArgs, ['qwen3-4b', 'cpu', 32768],
    'Reload button must invoke startLocalLlmServerWithOptions with current backend and contextSize');

  // Complete restart -> running again
  state.server.state = 'running';
  state.server.running = true;
  h.win.__onAgLocalLlmEvent({ type: 'server_started', ok: true, modelId: 'qwen3-4b', status: state.server });

  // 9d. Async stopLocalLlmServer -> Stopping... -> server_stopped
  h.body.querySelector('[data-agy-hf-stop-server="1"]').click();
  assert.strictEqual(stopCalls, 1);
  const stopAfter = h.body.querySelector('[data-agy-hf-stop-server="1"]');
  assert.ok(stopAfter && stopAfter.disabled && stopAfter.textContent === 'Stopping...',
    'Async stop must disable Stop button as Stopping... until server_stopped');
  state.server.state = 'stopped';
  state.server.running = false;
  state.server.loadedModelId = '';
  h.win.__onAgLocalLlmEvent({ type: 'server_stopped', ok: true });
  assert.strictEqual(h.body.querySelector('[data-agy-hf-stop-server="1"]'), null,
    'server_stopped must clear stopping state and remove Stop button');

  // 9e. Async deleteLocalLlmModel -> Deleting... -> model_deleted
  h.body.querySelector('[data-agy-hf-delete-model="qwen3-4b"]').click();
  assert.strictEqual(deleteCalls, 1);
  const delAfter = h.body.querySelector('[data-agy-hf-delete-model="qwen3-4b"]');
  assert.ok(delAfter && delAfter.disabled && delAfter.textContent === 'Deleting...',
    'Async delete must keep button disabled as Deleting... until model_deleted');
  state.models = [];
  h.win.__onAgLocalLlmEvent({ type: 'model_deleted', ok: true, modelId: 'qwen3-4b' });
  assert.strictEqual(h.body.querySelector('[data-agy-hf-local-model="qwen3-4b"]'), null,
    'model_deleted must refresh state and remove deleted model card');

  // 9f. In-place install_log update (no full modal DOM teardown on every log line)
  state.runtime.installed = false;
  h.win.__agAiModels.openModal(null, 'local');
  h.win.__onAgLocalLlmEvent({ type: 'install_start', message: 'Starting pkg install...' });
  const logNodeBefore = h.body.querySelector('[data-agy-hf-install-log="1"]');
  assert.ok(logNodeBefore, 'install_start must render install log node');
  h.win.__onAgLocalLlmEvent({ type: 'install_log', line: 'Downloading llama-cpp 45%' });
  h.win.__onAgLocalLlmEvent({ type: 'install_log', line: 'Downloading llama-cpp 90%' });
  const logNodeAfter = h.body.querySelector('[data-agy-hf-install-log="1"]');
  assert.strictEqual(logNodeBefore, logNodeAfter, 'install_log must update <pre> in-place without tearing down modal DOM');
  assert.ok(logNodeAfter.textContent.includes('Downloading llama-cpp 90%'), 'In-place install log must contain latest line');
}

// --- 10. Installed runtime linker-error Repair button + Settings backend update button ---
{
  const repairCalls = [];
  const state = {
    ok: true,
    runtime: {
      installed: true,
      installing: false,
      needsRepair: true,
      linkerError: 'CANNOT LINK EXECUTABLE "/usr/bin/llama-server": library "libssl.so.4" not found',
      backends: { cpu: true, vulkan: false, opencl: false },
    },
    server: {
      state: 'error',
      running: false,
      loadedModelId: '',
      lastError: 'llama-server linker error: CANNOT LINK EXECUTABLE "/usr/bin/llama-server": library "libssl.so.4" not found',
      recentLog: 'CANNOT LINK EXECUTABLE "/usr/bin/llama-server": library "libssl.so.4" not found',
    },
    device: { totalRamMb: 7577, availRamMb: 1945, freeStorageMb: 15155 },
    settings: { contextSize: 8192, kvCacheQuant: 'q4_0', backend: 'cpu', idleTimeoutSec: 300, compactLocalPrompt: true },
    catalog: [],
    models: [],
    activeDownloads: [],
  };

  const h = createHarness({
    getLocalLlmState: () => JSON.stringify(state),
    installLocalLlmRuntime: (tok, backend) => {
      repairCalls.push(backend);
      return JSON.stringify({ ok: true, installing: true });
    },
  });

  h.win.__agAiModels.openModal(null, 'local');

  const repairBtn = h.body.querySelector('[data-agy-hf-repair-runtime="1"]');
  assert.ok(repairBtn && !repairBtn.disabled, 'Repair / Update Runtime button must render when installed runtime has linker error');
  repairBtn.click();
  assert.deepStrictEqual(repairCalls, ['cpu'], 'Repair button must invoke installLocalLlmRuntime with selected backend');

  // Complete repair -> button clears and Settings exposes Update / Install Runtime
  state.runtime.needsRepair = false;
  state.runtime.linkerError = '';
  state.server.state = 'stopped';
  state.server.lastError = '';
  state.server.recentLog = '';
  h.win.__onAgLocalLlmEvent({ type: 'install_done', ok: true, backend: 'cpu' });

  h.body.querySelector('.agy-hf-settings-toggle').click();
  const backendSel = h.body.querySelector('[data-agy-hf-backend="1"]');
  backendSel.value = 'vulkan';
  backendSel.dispatchEvent({ type: 'change', target: backendSel });
  const reinstallBtn = h.body.querySelector('[data-agy-hf-reinstall-runtime="1"]');
  assert.ok(reinstallBtn && reinstallBtn.textContent.includes('VULKAN'),
    'Settings must render Update / Install VULKAN Runtime button when runtime is installed');
  reinstallBtn.click();
  assert.deepStrictEqual(repairCalls, ['cpu', 'vulkan'],
    'Settings Update / Install Runtime button must invoke installLocalLlmRuntime for chosen draft backend');
}
EOF
echo "test_local_hf_ui: ALL TESTS PASSED"
