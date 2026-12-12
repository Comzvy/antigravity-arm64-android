#!/usr/bin/env bash
# Tests for the Local Hugging Face GGUF Gallery & llama.cpp UI inside ai_models_menu.
set -euo pipefail
WEB_DIR="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"

LOCAL_HF_SRC="$WEB_DIR/src/patches/ai_models_menu/local_hf.js"
STYLES_SRC="$WEB_DIR/src/patches/ai_models_menu/styles.js"
BUNDLE="$WEB_DIR/generated/patches/ai_models_menu.js"

# 1. Static guards
if grep -Fq 'innerHTML' "$LOCAL_HF_SRC"; then
    echo "Security regression: innerHTML found in $LOCAL_HF_SRC" >&2
    exit 1
fi
if grep -Fq ':has(' "$STYLES_SRC"; then
    echo "CSS compat regression: :has( selector found in $STYLES_SRC" >&2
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
    addEventListener: () => {},
    removeEventListener: () => {},
    matchMedia: () => ({ matches: false, addEventListener: () => {}, removeEventListener: () => {} }),
  };
  const ctx = {
    window: win,
    document: doc,
    localStorage: win.localStorage,
    console,
    setTimeout: () => 1,
    clearTimeout: () => {},
    setInterval: () => 1,
    clearInterval: () => {},
    requestAnimationFrame: (fn) => fn(),
    MutationObserver: function () { this.observe = () => {}; this.disconnect = () => {}; },
  };
  vm.createContext(ctx);
  vm.runInContext(code, ctx);
  return { win, doc, body };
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
    recentLog: 'llama-server ready',
    downloadedModels: [
      { id: 'qwen3-4b', displayName: 'Qwen3 4B', quant: 'Q4_K_M', sizeMb: 2500 },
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
EOF
echo "test_local_hf_ui: ALL TESTS PASSED"
