#!/usr/bin/env bash
# Comprehensive automated verification for Skills, Plugins & MCP Catalogue:
#   - Item #2: Expanded verified GitHub catalog (zero Marketplace plugin duplicates)
#   - Item #3: Automatic category detection (15 canonical categories) & dynamic typed filter chips
#   - Item #5: MCP tab, secret-safe reconfigure (__AGY_KEEP_EXISTING__), & live ConnectRPC sync
set -euo pipefail

WEB_DIR="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
GEN_CAT="$WEB_DIR/generated/patches/catalogue.js"

need_build=0
if [ ! -f "$GEN_CAT" ]; then
    need_build=1
else
    for srcf in "$WEB_DIR/src/patches/catalogue/"*.js; do
        if [ "$srcf" -nt "$GEN_CAT" ]; then
            need_build=1
            break
        fi
    done
fi
if [ "$need_build" -eq 1 ]; then
    bash "$WEB_DIR/build.sh" >/dev/null
fi
[ -s "$GEN_CAT" ] || { echo "Missing generated bundle: $GEN_CAT" >&2; exit 1; }

# Static regression & safety guards
if grep -Fq 'condensates' "$WEB_DIR/src/patches/catalogue/config.js" || grep -Fq 'condensates' "$GEN_CAT"; then
    echo "Regression: typo 'condensates' found in catalogue" >&2
    exit 1
fi
grep -Fq 'condenses command output' "$GEN_CAT" || {
    echo "Regression: expected 'condenses command output' missing in rtk description" >&2
    exit 1
}
if grep -Fq "actions.style.flexWrap = 'nowrap'" "$WEB_DIR/src/patches/catalogue/modal.js" || grep -Fq "actions.style.flexWrap = 'nowrap'" "$GEN_CAT"; then
    echo "Regression: actions.style.flexWrap = 'nowrap' found in catalogue" >&2
    exit 1
fi
if grep -Fq 'innerHTML' "$WEB_DIR/src/patches/catalogue/"*.js; then
    echo "Security regression: innerHTML usage found in web/src/patches/catalogue/" >&2
    exit 1
fi
if grep -Fq ':has(' "$WEB_DIR/src/patches/catalogue/styles.js"; then
    echo "CSS compatibility regression: :has() selector found in styles.js" >&2
    exit 1
fi

command -v node >/dev/null 2>&1 || { echo "node is required for test_catalogue.sh" >&2; exit 1; }
node --check "$GEN_CAT"

node - "$GEN_CAT" <<'EOF'
const assert = require('assert');
const fs = require('fs');
const vm = require('vm');

const catalogueCode = fs.readFileSync(process.argv[2], 'utf8');

function createMiniDom() {
  class MiniText {
    constructor(val) {
      this.nodeType = 3;
      this.nodeValue = String(val);
      this.parentNode = null;
      this.parentElement = null;
    }
    cloneNode() { return new MiniText(this.nodeValue); }
  }

  function matchSingle(el, sel) {
    if (!el || el.nodeType !== 1) return false;
    let s = sel.trim();
    if (!s) return false;
    const tagM = s.match(/^[a-zA-Z][a-zA-Z0-9-]*/);
    if (tagM) {
      if (el.tagName !== tagM[0].toUpperCase()) return false;
      s = s.slice(tagM[0].length);
    }
    while (s.length > 0) {
      if (s[0] === '#') {
        const m = s.match(/^#([a-zA-Z0-9_-]+)/);
        if (!m || el.id !== m[1]) return false;
        s = s.slice(m[0].length);
      } else if (s[0] === '.') {
        const m = s.match(/^\.([a-zA-Z0-9_-]+)/);
        if (!m || !String(el.className || '').split(/\s+/).includes(m[1])) return false;
        s = s.slice(m[0].length);
      } else if (s[0] === '[') {
        const close = s.indexOf(']');
        if (close === -1) return false;
        const inner = s.slice(1, close);
        s = s.slice(close + 1);
        const am = inner.match(/^([a-zA-Z0-9_-]+)(?:=["']([^"']*)["'])?$/);
        if (!am) return false;
        const val = el.getAttribute(am[1]);
        if (am[2] === undefined) {
          if (val === null) return false;
        } else if (val !== am[2]) {
          return false;
        }
      } else {
        return false;
      }
    }
    return true;
  }

  class MiniElement {
    constructor(tag) {
      this.nodeType = 1;
      this.tagName = String(tag || 'div').toUpperCase();
      this.id = '';
      this.className = '';
      this.type = '';
      this.value = '';
      this.placeholder = '';
      this.disabled = false;
      this.autocomplete = '';
      this.scrollTop = 0;
      this.style = {};
      this.attrs = Object.create(null);
      this.childNodes = [];
      this.parentNode = null;
      this.parentElement = null;
      this.listeners = Object.create(null);
      const self = this;
      this.classList = {
        add(...cs) {
          const cur = self.className ? self.className.split(/\s+/).filter(Boolean) : [];
          for (const c of cs) if (!cur.includes(c)) cur.push(c);
          self.className = cur.join(' ');
        },
        remove(...cs) {
          const cur = self.className ? self.className.split(/\s+/).filter(Boolean) : [];
          self.className = cur.filter((c) => !cs.includes(c)).join(' ');
        },
        contains(c) { return String(self.className || '').split(/\s+/).includes(c); },
      };
    }
    get children() { return this.childNodes.filter((n) => n.nodeType === 1); }
    get childElementCount() { return this.children.length; }
    get firstChild() { return this.childNodes[0] || null; }
    get isConnected() {
      let cur = this;
      while (cur) {
        if (cur === docEl) return true;
        cur = cur.parentNode;
      }
      return false;
    }
    get textContent() {
      return this.childNodes.map((n) => (n.nodeType === 3 ? n.nodeValue : n.textContent)).join('');
    }
    set textContent(v) {
      for (const c of this.childNodes) { c.parentNode = null; c.parentElement = null; }
      this.childNodes = [];
      if (v !== '' && v !== null && v !== undefined) {
        const t = new MiniText(String(v));
        t.parentNode = this;
        t.parentElement = this;
        this.childNodes.push(t);
      }
    }
    setAttribute(k, v) {
      const val = String(v);
      if (k === 'id') this.id = val;
      else if (k === 'class') this.className = val;
      this.attrs[k] = val;
    }
    getAttribute(k) {
      if (k === 'id') return this.id || null;
      if (k === 'class') return this.className || null;
      return Object.prototype.hasOwnProperty.call(this.attrs, k) ? this.attrs[k] : null;
    }
    appendChild(child) {
      if (child.parentNode) child.parentNode.removeChild(child);
      child.parentNode = this;
      child.parentElement = this;
      this.childNodes.push(child);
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
      return child;
    }
    removeChild(child) {
      const idx = this.childNodes.indexOf(child);
      if (idx !== -1) this.childNodes.splice(idx, 1);
      child.parentNode = null;
      child.parentElement = null;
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
    addEventListener(type, fn) {
      if (!this.listeners[type]) this.listeners[type] = [];
      this.listeners[type].push(fn);
    }
    removeEventListener(type, fn) {
      if (!this.listeners[type]) return;
      this.listeners[type] = this.listeners[type].filter((f) => f !== fn);
    }
    click() {
      if (this.disabled) return;
      const list = (this.listeners.click || []).slice();
      for (const fn of list) fn({ target: this, preventDefault() {}, stopPropagation() {} });
    }
    input(val) {
      this.value = String(val);
      const list = (this.listeners.input || []).slice();
      for (const fn of list) fn({ target: this });
    }
    focus() { doc.activeElement = this; }
    setSelectionRange() {}
    querySelectorAll(selList) {
      const parts = String(selList).split(',');
      const out = [];
      const walk = (n) => {
        for (const c of n.childNodes) {
          if (c.nodeType !== 1) continue;
          if (parts.some((p) => matchSingle(c, p))) out.push(c);
          walk(c);
        }
      };
      walk(this);
      return out;
    }
    querySelector(selList) { return this.querySelectorAll(selList)[0] || null; }
  }

  const docEl = new MiniElement('html');
  const head = new MiniElement('head');
  const body = new MiniElement('body');
  docEl.appendChild(head);
  docEl.appendChild(body);

  const docListeners = new Map();
  const doc = {
    readyState: 'complete',
    activeElement: null,
    documentElement: docEl,
    head,
    body,
    createElement: (tag) => new MiniElement(tag),
    createElementNS: (_ns, tag) => new MiniElement(tag),
    createTextNode: (t) => new MiniText(t),
    getElementById: (id) => docEl.querySelector('#' + id),
    querySelector: (sel) => docEl.querySelector(sel),
    querySelectorAll: (sel) => docEl.querySelectorAll(sel),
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
  return { doc, head, body };
}

function createHarness({ diskState, storeState, rpcHandler } = {}) {
  const { doc, head, body } = createMiniDom();
  const winListeners = new Map();
  const dispatchedEvents = [];
  const bridgeCalls = [];
  const rpcCalls = [];
  const storeActions = [];
  const timers = [];

  const disk = Object.assign({
    ok: true,
    plugins: [],
    skills: [],
    builtinSkills: ['antigravity-guide', 'agy-customizations'],
    pluginDetails: [],
    skillDetails: [],
    mcpServers: [],
    mcpDetails: [],
  }, diskState || {});

  const storeSubs = [];
  const store = storeState ? {
    getState: () => storeState,
    subscribe: (fn) => { storeSubs.push(fn); return () => {}; },
    refresh: () => { storeActions.push(['refresh']); },
    togglePlugin: (pl, en) => { storeActions.push(['togglePlugin', pl.name, en]); return { ok: true }; },
    uninstallPlugin: (id) => { storeActions.push(['uninstallPlugin', id]); return { ok: true }; },
    uninstallSkill: (id) => { storeActions.push(['uninstallSkill', id]); return { ok: true }; },
    getPluginId: (pl) => pl.id || pl.name || '',
    getSkillId: (sk) => sk.id || sk.name || '',
    navigateToInstalled: () => { storeActions.push(['navigateToInstalled']); return true; },
    navigateToPlugin: (id) => { storeActions.push(['navigateToPlugin', id]); return true; },
  } : null;

  const win = {
    __APP_CONFIG__: {},
    __AG_NATIVE_BRIDGE_TOKEN__: 'tok-test-cat',
    __agCustomizationsStore: store,
    document: doc,
    Android: {
      listInstalledCatalogue: (tok) => {
        assert.strictEqual(tok, 'tok-test-cat', 'bridge token must be passed to listInstalledCatalogue');
        return JSON.stringify(disk);
      },
      installCatalogueItem: (tok, itemJson) => {
        assert.strictEqual(tok, 'tok-test-cat', 'bridge token must be passed to installCatalogueItem');
        const parsed = JSON.parse(itemJson);
        bridgeCalls.push({ fn: 'installCatalogueItem', payload: parsed });
        if (parsed.kind === 'mcp') {
          if (parsed.mcpAction === 'install') {
            if (!disk.mcpServers.includes(parsed.id)) disk.mcpServers.push(parsed.id);
            const idx = disk.mcpDetails.findIndex((d) => d.id === parsed.id);
            const existing = idx >= 0 ? disk.mcpDetails[idx] : null;
            const envKeys = parsed.env ? Object.keys(parsed.env).sort() : (existing ? existing.envKeys : []);
            const headerKeys = parsed.headers ? Object.keys(parsed.headers).sort() : (existing ? existing.headerKeys : []);
            const nextDetail = {
              id: parsed.id,
              name: parsed.id,
              transport: parsed.transport,
              command: parsed.command || '',
              args: parsed.args || [],
              serverUrl: parsed.serverUrl || '',
              disabled: typeof parsed.disabled === 'boolean' ? parsed.disabled : Boolean(existing && existing.disabled),
              envKeys,
              headerKeys,
              envConfiguredCount: envKeys.length,
              headerConfiguredCount: headerKeys.length,
            };
            if (idx >= 0) disk.mcpDetails[idx] = nextDetail;
            else disk.mcpDetails.push(nextDetail);
            return JSON.stringify({ ok: true, sync: true, kind: 'mcp', action: 'install', id: parsed.id, mcp: nextDetail });
          }
          if (parsed.mcpAction === 'toggle') {
            const d = disk.mcpDetails.find((x) => x.id === parsed.id);
            if (d) d.disabled = !parsed.enabled;
            return JSON.stringify({ ok: true, sync: true, kind: 'mcp', action: 'toggle', id: parsed.id, mcp: d });
          }
          if (parsed.mcpAction === 'uninstall') {
            disk.mcpServers = disk.mcpServers.filter((x) => x !== parsed.id);
            disk.mcpDetails = disk.mcpDetails.filter((x) => x.id !== parsed.id);
            return JSON.stringify({ ok: true, sync: true, kind: 'mcp', action: 'uninstall', id: parsed.id });
          }
        }
        return JSON.stringify({ ok: true, id: parsed.id });
      },
      uninstallCatalogueItem: (tok, id, isPlugin) => {
        assert.strictEqual(tok, 'tok-test-cat');
        bridgeCalls.push({ fn: 'uninstallCatalogueItem', id, isPlugin });
        return JSON.stringify({ ok: true });
      },
      restartCoreForCatalogue: (tok) => {
        assert.strictEqual(tok, 'tok-test-cat');
        bridgeCalls.push({ fn: 'restartCoreForCatalogue' });
        return true;
      },
    },
    addEventListener: (ev, fn) => {
      if (!winListeners.has(ev)) winListeners.set(ev, []);
      winListeners.get(ev).push(fn);
    },
    removeEventListener: (ev, fn) => {
      if (!winListeners.has(ev)) return;
      winListeners.set(ev, winListeners.get(ev).filter((f) => f !== fn));
    },
    dispatchEvent: (ev) => {
      dispatchedEvents.push(ev.type);
      const list = (winListeners.get(ev.type) || []).slice();
      for (const fn of list) fn(ev);
    },
  };

  async function mockFetch(url, opts) {
    const body = opts && opts.body ? JSON.parse(opts.body) : {};
    rpcCalls.push({ url, method: opts && opts.method, headers: opts && opts.headers, body });
    if (typeof rpcHandler === 'function') {
      return rpcHandler(url, body, opts);
    }
    return {
      ok: true,
      status: 200,
      json: async () => ({ states: [] }),
      text: async () => '{}',
    };
  }

  class FakeCustomEvent {
    constructor(type, init) {
      this.type = type;
      this.detail = init && init.detail;
    }
  }

  const ctx = {
    window: win,
    document: doc,
    URL,
    fetch: mockFetch,
    CustomEvent: FakeCustomEvent,
    Promise,
    setTimeout: (fn, ms) => {
      const entry = { fn, ms, cleared: false };
      timers.push(entry);
      return entry;
    },
    clearTimeout: (entry) => { if (entry) entry.cleared = true; },
    MutationObserver: function () { this.observe = () => {}; this.disconnect = () => {}; },
    console: { log: () => {}, warn: () => {}, error: () => {} },
  };
  vm.createContext(ctx);
  vm.runInContext(catalogueCode, ctx);

  return {
    win,
    doc,
    head,
    body,
    disk,
    store,
    bridgeCalls,
    rpcCalls,
    storeActions,
    dispatchedEvents,
    timers,
    flushTimers: () => {
      const pending = timers.splice(0, timers.length);
      for (const t of pending) if (!t.cleared) t.fn();
    },
  };
}

function flushMicrotasks() {
  return new Promise((resolve) => setImmediate(resolve));
}

(async () => {
  // =========================================================================
  // 1. Curated Catalogue Integrity & ZERO Google Agent Marketplace Duplicates
  // =========================================================================
  {
    const h = createHarness();
    const cat = h.win.__agCatalogue;
    assert.ok(cat && cat.__installed === true, 'window.__agCatalogue must be installed');
    assert.strictEqual(typeof cat.validateRepoUrl, 'function', 'validateRepoUrl must stay exported');
    assert.strictEqual(typeof cat.detectCategory, 'function', 'detectCategory must be exported');
    assert.strictEqual(typeof cat.buildFilterChips, 'function', 'buildFilterChips must be exported');
    assert.strictEqual(typeof cat.validateMcpConfig, 'function', 'validateMcpConfig must be exported');
    assert.strictEqual(cat.CANONICAL_CATEGORIES.length, 15, 'must define exact 15 canonical categories');

    const canonicalSet = new Set(cat.CANONICAL_CATEGORIES);

    // Plugins: 18 non-Marketplace GitHub plugins, zero duplicates, zero Marketplace collisions
    assert.strictEqual(cat.PLUGINS.length, 18, `expected 18 non-Marketplace curated plugins, got ${cat.PLUGINS.length}`);
    const pluginIds = new Set();
    const forbiddenMarketplaceIds = [
      'superpowers', 'cloudflare', 'cloudflare-skills', 'firebase', 'firebase-agent-skills',
      'supabase', 'supabase-agent-skills', 'vercel-plugin', 'vercel-agent-skills',
      'sentry', 'sentry-skills', 'gemini-api', 'gemini-skills', 'expo', 'expo-skills',
      'context7', 'chrome-devtools-plugin', 'canva', 'mobbin', 'figma', 'notion', 'linear',
      'stripe', 'netlify', 'railway', 'zapier', 'n8n-skills', 'unity', 'flutter',
      'android-cli-plugin', 'gdocs', 'gsheets', 'gmail', 'gdrive', 'mumo', 'clerk'
    ];
    const forbiddenMarketplaceRepos = [
      'obra/superpowers', 'cloudflare/skills', 'firebase/agent-skills',
      'supabase/agent-skills', 'vercel-labs/agent-skills', 'getsentry/skills',
      'google-gemini/gemini-skills', 'expo/skills'
    ];
    for (const p of cat.PLUGINS) {
      assert.ok(p.id && !pluginIds.has(p.id), `duplicate or empty plugin id: ${p.id}`);
      pluginIds.add(p.id);
      assert.ok(canonicalSet.has(p.category), `plugin ${p.id} category not canonical: ${p.category}`);
      assert.strictEqual(cat.validateRepoUrl(p.repoUrl, p.subPath || '').ok, true, `invalid plugin repoUrl: ${p.id} -> ${p.repoUrl}`);
      assert.strictEqual(cat.isMarketplaceExcludedPlugin(p), false, `Marketplace duplicate plugin found in CATALOGUE_PLUGINS: ${p.id}`);
      assert.ok(!forbiddenMarketplaceIds.includes(p.id.toLowerCase()), `forbidden Marketplace plugin id present: ${p.id}`);
      for (const badRepo of forbiddenMarketplaceRepos) {
        assert.ok(!p.repoUrl.toLowerCase().includes(badRepo), `forbidden Marketplace repo present in CATALOGUE_PLUGINS: ${p.id} -> ${p.repoUrl}`);
      }
      assert.ok(p.description && p.description.length > 15, `plugin ${p.id} missing description`);
    }
    const rtk = cat.PLUGINS.find((p) => p.id === 'rtk');
    assert.ok(rtk && rtk.description.includes('condenses command output'), 'rtk description must preserve "condenses command output"');

    // Skills: 48 curated skills (23 existing + 25 new), zero duplicates, all valid URLs & canonical categories
    assert.strictEqual(cat.SKILLS.length, 48, `expected 48 curated skills, got ${cat.SKILLS.length}`);
    const skillIds = new Set();
    for (const s of cat.SKILLS) {
      assert.ok(s.id && !skillIds.has(s.id), `duplicate or empty skill id: ${s.id}`);
      skillIds.add(s.id);
      assert.ok(canonicalSet.has(s.category), `skill ${s.id} category not canonical: ${s.category}`);
      if (s.repoUrl) {
        assert.strictEqual(cat.validateRepoUrl(s.repoUrl, s.subPath || '').ok, true, `invalid skill repoUrl/subPath: ${s.id}`);
      }
    }

    // MCP Servers: 29 curated Android-ARM64-safe servers (14 remote + 15 local npx), zero uvx
    assert.strictEqual(cat.MCPS.length, 29, `expected 29 curated MCP servers, got ${cat.MCPS.length}`);
    const mcpIds = new Set();
    let remoteCount = 0;
    let stdioCount = 0;
    for (const m of cat.MCPS) {
      assert.ok(m.id && !mcpIds.has(m.id), `duplicate or empty MCP id: ${m.id}`);
      mcpIds.add(m.id);
      assert.ok(canonicalSet.has(m.category), `MCP ${m.id} category not canonical: ${m.category}`);
      assert.ok(m.description && m.description.length > 15, `MCP ${m.id} missing description`);
      if (m.transport === 'remote') {
        remoteCount++;
        assert.strictEqual(cat.validateMcpConfig({ id: m.id, transport: 'remote', serverUrl: m.serverUrl }).ok, true, `invalid remote MCP: ${m.id}`);
      } else {
        stdioCount++;
        assert.strictEqual(m.command, 'npx', `local MCP ${m.id} must use npx (no uvx): got ${m.command}`);
        assert.notStrictEqual(m.command, 'uvx', `uvx is banned on Android ARM64: ${m.id}`);
        assert.strictEqual(cat.validateMcpConfig({ id: m.id, transport: 'stdio', command: m.command, args: m.args }).ok, true, `invalid stdio MCP: ${m.id}`);
      }
    }
    assert.strictEqual(remoteCount, 14, 'expected 14 remote MCP servers');
    assert.strictEqual(stdioCount, 15, 'expected 15 local npx MCP servers');
    const ghMcp = cat.MCPS.find((m) => m.id === 'github');
    assert.ok(ghMcp && Array.isArray(ghMcp.aliases) && ghMcp.aliases.includes('github-mcp-server'), 'github MCP must alias github-mcp-server');

    // Styles: verify CSS syntax balance and absence of :has()
    cat.openModal('plugins');
    const styleEl = h.doc.getElementById('agy-catalogue-styles');
    assert.ok(styleEl && styleEl.textContent.length > 500, 'catalogue style element must be injected');
    let depth = 0;
    for (const ch of styleEl.textContent) {
      if (ch === '{') depth++;
      else if (ch === '}') { depth--; assert.ok(depth >= 0); }
    }
    assert.strictEqual(depth, 0, 'unbalanced CSS braces in styles.js');
    assert.ok(!styleEl.textContent.includes(':has('), 'must not use :has()');
    cat.closeModal();
  }

  // =========================================================================
  // 2. Auto-Category Detection across ALL 15 Canonical Categories + Edge Cases
  // =========================================================================
  {
    const h = createHarness();
    const detect = h.win.__agCatalogue.detectCategory;

    const keywordCases = [
      [{ id: 'semgrep-sast', category: 'Custom', description: 'Find CVE vulnerabilities' }, 'Security'],
      [{ id: 'vitest-runner', category: 'Installed', description: 'Run e2e assertions and coverage' }, 'Testing & QA'],
      [{ id: 'my-pg-mcp', category: '', command: 'npx', args: ['-y', '@modelcontextprotocol/server-postgres'] }, 'Data & Databases'],
      [{ id: 'cf-workers-deploy', category: 'Plugin Skill', description: 'Deploy serverless workers' }, 'Cloud & DevOps'],
      [{ id: 'tailwind-a11y', category: 'Built-in', description: 'Responsive typography and layout' }, 'UI & Design'],
      [{ id: 'brave-crawler', category: 'Misc', description: 'Live web search and scraper' }, 'Web & Search'],
      [{ id: 'obsidian-wiki', category: 'Other', description: 'Technical markdown documentation' }, 'Documentation'],
      [{ id: 'eslint-slop-guard', category: 'Default', description: 'Linter and code review standards' }, 'Quality & Review'],
      [{ id: 'perf-profiler', category: 'Uncategorized', description: 'Memory latency cache benchmark' }, 'Optimization'],
      [{ id: 'api-design-adr', description: 'Microservices decoupling and GraphQL patterns' }, 'Architecture'],
      [{ id: 'local-fs-sync', description: 'Directory storage path archive zip' }, 'Files & Local'],
      [{ id: 'notion-linear-sync', description: 'Manage tasks, notes, calendar, and slides' }, 'Productivity'],
      [{ id: 'gemini-rag-agent', description: 'LLM prompt reasoning and vector embeddings' }, 'AI & Agents'],
      [{ id: 'git-repomix-cli', description: 'Repository commits, branches, and AST tools' }, 'Developer Tools'],
      [{ id: 'agy-daemon-pkg', description: 'Android Shizuku rish runtime config manager' }, 'System'],
    ];
    for (const [input, expected] of keywordCases) {
      assert.strictEqual(detect(input), expected, `detectCategory(${JSON.stringify(input)}) expected ${expected}`);
    }

    // Alias mapping
    assert.strictEqual(detect({ id: 'x', category: 'UI & Visual' }), 'UI & Design');
    assert.strictEqual(detect({ id: 'x', category: 'Quality & Filter' }), 'Quality & Review');
    assert.strictEqual(detect({ id: 'x', category: 'Development' }), 'Developer Tools');
    assert.strictEqual(detect({ id: 'x', category: 'Engineering' }), 'Developer Tools');
    assert.strictEqual(detect({ id: 'x', category: 'Data' }), 'Data & Databases');
    assert.strictEqual(detect({ id: 'x', category: 'Performance' }), 'Optimization');
    assert.strictEqual(detect({ id: 'x', category: 'Testing' }), 'Testing & QA');
    assert.strictEqual(detect({ id: 'x', category: 'System Guide' }), 'System');
    assert.strictEqual(detect({ id: 'x', category: 'Copywriting' }), 'Documentation');
    assert.strictEqual(detect({ id: 'x', category: 'Accessibility' }), 'UI & Design');

    // Priority tie-breaking: stripe (Cloud & DevOps #4) beats mcp (AI & Agents #13)
    assert.strictEqual(detect({ id: 'custom-remote', serverUrl: 'https://mcp.stripe.com' }), 'Cloud & DevOps');

    // Non-generic custom category preserved & title-cased (max 28 chars)
    assert.strictEqual(detect({ id: 'x', category: 'game dev' }), 'Game Dev');
    assert.strictEqual(detect({ id: 'x', category: 'a very long custom category name exceeding limit' }).length <= 28, true);

    // Unlabelled generic GitHub repo does NOT falsely match "github" host -> fallback General
    assert.strictEqual(detect({
      id: 'mystery-widget',
      repoUrl: 'https://github.com/alice/mystery-widget.git',
      description: 'An uncategorized sample widget'
    }), 'General');
  }

  // =========================================================================
  // 3. Installed Google Marketplace Plugin Live Sync (1x in Installed & 1x in Plugins)
  // =========================================================================
  {
    const h = createHarness({
      diskState: {
        plugins: ['superpowers', 'ponytail'],
        pluginDetails: [
          { id: 'superpowers', name: 'superpowers', displayName: 'Superpowers', description: 'TDD and debugging workflows', skills: ['systematic-debugging'] },
          { id: 'ponytail', name: 'ponytail', displayName: 'Ponytail', description: 'Anti-bloat YAGNI', repoUrl: 'https://github.com/DietrichGebert/ponytail.git', skills: ['ponytail-audit'] },
        ],
        mcpServers: ['custom-pg'],
        mcpDetails: [
          { id: 'custom-pg', name: 'custom-pg', transport: 'stdio', command: 'npx', args: ['-y', '@modelcontextprotocol/server-postgres', '***'], disabled: false, envKeys: [], headerKeys: [] },
        ],
      },
      storeState: {
        installedPlugins: [
          {
            id: 'cloudflare',
            name: 'cloudflare',
            displayName: 'Cloudflare',
            description: 'Build and deploy Cloudflare Workers and D1.',
            installedFrom: { id: 'antigravity-plugins-partners/plugin/cloudflare' },
            disabled: false,
          },
          {
            id: 'superpowers',
            name: 'superpowers',
            displayName: 'Superpowers',
            description: 'TDD, systematic debugging, and parallel subagents.',
            installedFrom: { id: 'antigravity-plugins-partners/plugin/superpowers', repository: 'https://github.com/obra/superpowers.git' },
            disabled: true,
          },
        ],
        installedSkills: [],
      },
    });

    const synced = h.win.__agCatalogue.getSyncedState();

    // Cloudflare (Marketplace-only installed) appears EXACTLY ONCE in both installedPlugins and plugins!
    const cfInstalled = synced.installedPlugins.filter((p) => p.id === 'cloudflare');
    const cfAll = synced.plugins.filter((p) => p.id === 'cloudflare');
    assert.strictEqual(cfInstalled.length, 1, 'installed Marketplace plugin cloudflare must appear once in Installed');
    assert.strictEqual(cfAll.length, 1, 'installed Marketplace plugin cloudflare must appear once in Plugins');
    assert.strictEqual(cfAll[0].isInstalled, true);
    assert.strictEqual(cfAll[0].isInCatalogue, false);
    assert.strictEqual(cfAll[0].category, 'Cloud & DevOps', 'Marketplace plugin cloudflare must auto-categorize');

    // Superpowers (Marketplace + disk) appears EXACTLY ONCE in both installedPlugins and plugins (no GitHub duplicate!)
    const spInstalled = synced.installedPlugins.filter((p) => p.id === 'superpowers');
    const spAll = synced.plugins.filter((p) => p.id === 'superpowers');
    assert.strictEqual(spInstalled.length, 1, 'Marketplace plugin superpowers must appear once in Installed');
    assert.strictEqual(spAll.length, 1, 'Marketplace plugin superpowers must appear once in Plugins');
    assert.strictEqual(spAll[0].disabled, true, 'synced disabled state must be preserved');
    assert.strictEqual(spAll[0].category, 'Developer Tools', 'superpowers must auto-categorize to Developer Tools');

    // Curated ponytail merged with disk copy -> appears once
    assert.strictEqual(synced.plugins.filter((p) => p.id === 'ponytail').length, 1, 'ponytail must merge into single card');

    // Custom mcp_config.json server auto-categorized
    const customPg = synced.installedMcps.find((m) => m.id === 'custom-pg');
    assert.ok(customPg, 'custom disk MCP must appear in installedMcps');
    assert.strictEqual(customPg.category, 'Data & Databases', 'manual mcp_config.json postgres server must auto-categorize');

    // Verify rendered modal shows cloudflare & superpowers ONCE on Installed tab AND ONCE on Plugins tab
    h.win.__agCatalogue.openModal('installed');
    await flushMicrotasks();
    const installedCards = h.body.querySelectorAll('.agy-cat-card');
    const cfCardsInst = installedCards.filter((c) => c.querySelector('.agy-cat-name')?.textContent === 'Cloudflare');
    const spCardsInst = installedCards.filter((c) => c.querySelector('.agy-cat-name')?.textContent === 'Superpowers');
    assert.strictEqual(cfCardsInst.length, 1, 'Installed tab DOM must render Cloudflare once');
    assert.strictEqual(spCardsInst.length, 1, 'Installed tab DOM must render Superpowers once');
    // MCP Servers section header must be present on Installed tab
    const secHeaders = h.body.querySelectorAll('.agy-cat-section-label').map((e) => e.textContent);
    assert.ok(secHeaders.some((t) => t.startsWith('MCP Servers (1)')), `expected MCP Servers (1) section, got ${secHeaders}`);

    // Switch to Plugins tab and confirm Cloudflare & Superpowers appear once each with Enable/Disable buttons
    const pluginsTabBtn = h.body.querySelector('[data-agy-cat-tab="plugins"]');
    pluginsTabBtn.click();
    const plugCards = h.body.querySelectorAll('.agy-cat-card');
    assert.strictEqual(plugCards.filter((c) => c.querySelector('.agy-cat-name')?.textContent === 'Cloudflare').length, 1, 'Plugins tab must render Cloudflare once');
    assert.strictEqual(plugCards.filter((c) => c.querySelector('.agy-cat-name')?.textContent === 'Superpowers').length, 1, 'Plugins tab must render Superpowers once');
    h.win.__agCatalogue.closeModal();
  }

  // =========================================================================
  // 4. Dynamic Typed Filter Chips (Non-Empty Only + Auto-Reset on Disappear)
  // =========================================================================
  {
    const h = createHarness({
      diskState: {
        plugins: [],
        skills: [],
        builtinSkills: ['antigravity-guide'],
        mcpServers: ['semgrep'],
        mcpDetails: [
          { id: 'semgrep', name: 'Semgrep Security', transport: 'remote', serverUrl: 'https://mcp.semgrep.ai/mcp', disabled: false, envKeys: [], headerKeys: [] },
        ],
      },
    });
    const cat = h.win.__agCatalogue;
    const synced = cat.getSyncedState();

    // Plugins tab with 0 installed plugins -> must NOT include status:installed chip
    const plugChips = cat.buildFilterChips('plugins', synced.plugins);
    assert.strictEqual(plugChips[0].key, 'all');
    assert.ok(!plugChips.some((c) => c.key === 'status:installed'), 'must omit Installed chip when 0 plugins installed');
    assert.ok(plugChips.every((c) => c.count > 0), 'no empty chips allowed on Plugins tab');

    // Verify category chips are alphabetically sorted
    const catLabels = plugChips.filter((c) => c.kind === 'category').map((c) => c.label);
    assert.deepStrictEqual(catLabels, catLabels.slice().sort((a, b) => a.localeCompare(b)), 'category chips must be sorted alphabetically');

    // Installed tab has 0 plugins, builtin curated skills (System + UI & Design), 1 MCP (Security) -> no type:plugins chip!
    const instItems = synced.installedPlugins.concat(synced.installedSkills, synced.installedMcps);
    const instChips = cat.buildFilterChips('installed', instItems);
    assert.ok(!instChips.some((c) => c.key === 'type:plugins'), 'must omit Plugins chip when 0 installed plugins');
    assert.ok(instChips.some((c) => c.key === 'type:mcp' && c.count === 1), 'must include MCP chip with count 1');
    assert.ok(instChips.some((c) => c.key === 'cat:Security' && c.count === 1), 'Installed tab must include detected category Security');
    assert.ok(instChips.some((c) => c.key === 'cat:System' && c.count >= 1), 'Installed tab must include detected category System');

    // Native filter button & bottom sheet test in DOM:
    // - horizontal .agy-cat-chips bar must NOT be rendered
    // - filter button opens bottom sheet with Category section & cat:Security option
    // - selecting cat:Security narrows to 1 card, closes sheet, activates filter button & pill
    // - clear button resets filter to All
    // - re-selecting cat:Security then removing semgrep auto-resets to All & hides pill/option
    // - closeModal() while filter sheet is open removes .agy-cat-filter-backdrop
    cat.openModal('installed');
    await flushMicrotasks();
    assert.strictEqual(h.body.querySelector('.agy-cat-chips'), null, 'horizontal .agy-cat-chips bar must not be rendered');
    const filterBtn = h.body.querySelector('[data-agy-cat-filter-btn="1"]');
    assert.ok(filterBtn, 'filter button must be rendered next to search bar');
    assert.strictEqual(filterBtn.getAttribute('aria-expanded'), 'false');

    filterBtn.click();
    let filterSheet = h.body.querySelector('[data-agy-cat-filter-sheet="1"]');
    assert.ok(filterSheet, 'filter bottom sheet must open when filter button is clicked');
    assert.strictEqual(filterBtn.getAttribute('aria-expanded'), 'true');
    assert.ok(filterSheet.querySelectorAll('.agy-cat-filter-section').some((el) => el.textContent === 'Category'), 'filter sheet must include Category section heading');

    const secOption = filterSheet.querySelector('[data-agy-filter-key="cat:Security"]');
    assert.ok(secOption, 'Security filter option must exist in sheet on Installed tab');
    secOption.click();
    assert.strictEqual(h.body.querySelector('[data-agy-cat-filter-sheet="1"]'), null, 'selecting a filter option must close the bottom sheet');
    assert.strictEqual(h.body.querySelectorAll('.agy-cat-card').length, 1, 'Security filter must narrow to 1 card');
    assert.ok(h.body.querySelector('[data-agy-cat-filter-btn="1"]').classList.contains('active'), 'filter button must have .active class when non-all filter is selected');
    const activePill = h.body.querySelector('[data-agy-cat-active-filter="1"]');
    assert.ok(activePill, 'active filter pill must render when non-all filter is selected');

    const clearBtn = h.body.querySelector('[data-agy-cat-filter-clear="1"]');
    assert.ok(clearBtn, 'clear filter button must exist inside active pill');
    clearBtn.click();
    assert.strictEqual(h.body.querySelector('[data-agy-cat-active-filter="1"]'), null, 'clearing filter must hide active filter pill');
    assert.ok(!h.body.querySelector('[data-agy-cat-filter-btn="1"]').classList.contains('active'), 'filter button must lose .active class after clearing filter');
    assert.ok(h.body.querySelectorAll('.agy-cat-card').length > 1, 'clearing filter must restore all installed cards');

    // Re-select cat:Security then remove semgrep -> auto-reset to All
    h.body.querySelector('[data-agy-cat-filter-btn="1"]').click();
    h.body.querySelector('[data-agy-filter-key="cat:Security"]').click();
    assert.strictEqual(h.body.querySelectorAll('.agy-cat-card').length, 1, 'Security filter must narrow to 1 card before removal');

    const semgrepCard = h.body.querySelector('[data-agy-mcp-id="semgrep"]');
    const removeBtn = semgrepCard.querySelectorAll('button').find((b) => b.textContent === 'Remove');
    assert.ok(removeBtn, 'Remove button must exist on installed disk MCP card');
    removeBtn.click();
    await flushMicrotasks();

    assert.strictEqual(h.body.querySelector('[data-agy-cat-active-filter="1"]'), null, 'active filter pill must hide after auto-reset to All');
    assert.ok(!h.body.querySelector('[data-agy-cat-filter-btn="1"]').classList.contains('active'), 'filter button must reset to inactive when selected category disappears');
    assert.ok(h.body.querySelectorAll('.agy-cat-card').length >= 1, 'remaining installed items must reappear after auto-reset');

    // Reopen sheet and confirm cat:Security is gone, then verify closeModal() removes open sheet backdrop
    h.body.querySelector('[data-agy-cat-filter-btn="1"]').click();
    assert.ok(h.body.querySelector('.agy-cat-filter-backdrop'), 'filter backdrop must be present when sheet is open');
    assert.strictEqual(h.body.querySelector('[data-agy-filter-key="cat:Security"]'), null, 'Security option must disappear once empty');
    const allOpt = h.body.querySelector('[data-agy-filter-key="all"]');
    assert.ok(allOpt && allOpt.classList.contains('active'), 'filter must auto-reset to All when selected category disappears');
    cat.closeModal();
    assert.strictEqual(h.body.querySelector('.agy-cat-filter-backdrop'), null, 'closeModal() must remove open filter sheet backdrop');
  }

  // =========================================================================
  // 5. MCP Install, Reconfigure (__AGY_KEEP_EXISTING__), Toggle, OAuth & ConnectRPC Sync
  // =========================================================================
  {
    let liveStates = [
      {
        spec: { serverName: 'notion', serverUrl: 'https://mcp.notion.com/mcp', disabled: false },
        status: 'MCP_SERVER_STATUS_ERROR',
        error: '401 Unauthorized <img src=x onerror=alert(1)>',
        authUrl: 'https://mcp.notion.com/oauth/authorize',
        hasAuthToken: false,
        tools: [],
      },
      {
        spec: { serverName: 'github-mcp-server', command: 'npx', args: ['-y', '@modelcontextprotocol/server-github'], disabled: false },
        status: 2, // READY
        tools: [{ name: 'list_issues' }, { name: 'create_pr' }, { name: 'get_file' }],
      },
      {
        spec: { serverName: 'plugin-mcp', serverUrl: 'https://mcp.plugin.example/mcp', pluginName: 'figma' },
        status: 'READY',
        tools: [{ name: 'get_design' }],
      },
    ];
    let toggleRpcFail = false;

    const h = createHarness({
      diskState: {
        mcpServers: ['notion', 'github-mcp-server', 'postgres'],
        mcpDetails: [
          { id: 'notion', name: 'Notion', transport: 'remote', serverUrl: 'https://mcp.notion.com/mcp', disabled: false, envKeys: [], headerKeys: [] },
          { id: 'github-mcp-server', name: 'GitHub', transport: 'stdio', command: 'npx', args: ['-y', '@modelcontextprotocol/server-github'], disabled: false, envKeys: ['GITHUB_PERSONAL_ACCESS_TOKEN'], headerKeys: [] },
          { id: 'postgres', name: 'PostgreSQL (RO)', transport: 'stdio', command: 'npx', args: ['-y', '@modelcontextprotocol/server-postgres', '***'], disabled: false, envKeys: [], headerKeys: [] },
        ],
      },
      storeState: { installedPlugins: [], installedSkills: [] },
      rpcHandler: async (url, body) => {
        if (url.endsWith('/GetMcpServerStates')) {
          return { ok: true, status: 200, json: async () => ({ states: liveStates }), text: async () => '' };
        }
        if (url.endsWith('/ToggleMcpServer')) {
          if (toggleRpcFail) {
            return { ok: false, status: 500, json: async () => ({}), text: async () => 'unimplemented' };
          }
          const st = liveStates.find((s) => s.spec && s.spec.serverName === body.serverName);
          if (st) st.spec.disabled = !body.enabled;
          return { ok: true, status: 200, json: async () => ({}), text: async () => '{}' };
        }
        if (url.endsWith('/RefreshMcpServers')) {
          return { ok: true, status: 200, json: async () => ({}), text: async () => '{}' };
        }
        return { ok: true, status: 200, json: async () => ({}), text: async () => '{}' };
      },
    });

    const cat = h.win.__agCatalogue;
    cat.openModal('mcp');
    await flushMicrotasks();

    // Verify GetMcpServerStates was called with Connect headers
    const getStatesCall = h.rpcCalls.find((c) => c.url === 'exa.language_server_pb.LanguageServerService/GetMcpServerStates');
    assert.ok(getStatesCall, 'opening MCP tab must call GetMcpServerStates');
    assert.strictEqual(getStatesCall.headers['Connect-Protocol-Version'], '1');

    // Alias matching: github curated card adopts github-mcp-server and shows Ready · 3 tools
    const ghCard = h.body.querySelector('[data-agy-mcp-id="github-mcp-server"]');
    assert.ok(ghCard, 'github curated MCP must match alias github-mcp-server');
    assert.ok(ghCard.textContent.includes('Ready · 3 tools'), `expected Ready · 3 tools on github card, got: ${ghCard.textContent}`);
    assert.strictEqual(h.body.querySelector('[data-agy-mcp-id="github"]'), null, 'must not render duplicate github card when alias matches');

    // Plugin-provided MCP shows Via plugin: figma and has no Remove button
    const pluginMcpCard = h.body.querySelector('[data-agy-mcp-id="plugin-mcp"]');
    assert.ok(pluginMcpCard && pluginMcpCard.textContent.includes('Via plugin: figma'));
    assert.strictEqual(pluginMcpCard.querySelectorAll('button').filter((b) => b.textContent === 'Remove').length, 0);

    // OAuth needsAuth -> Sign in -> Installed button calls store.navigateToInstalled()
    const notionCard = h.body.querySelector('[data-agy-mcp-id="notion"]');
    assert.ok(notionCard && notionCard.textContent.includes('Needs sign-in'), 'notion must show Needs sign-in pill');
    const signInBtn = notionCard.querySelectorAll('button').find((b) => b.textContent === 'Sign in -> Installed');
    assert.ok(signInBtn, 'OAuth MCP needing auth must render Sign in -> Installed button');

    // 1-tap install keyless remote MCP (context7) -> bridge + RefreshMcpServers
    const c7Card = h.body.querySelector('[data-agy-mcp-id="context7"]');
    const c7InstallBtn = c7Card.querySelectorAll('button').find((b) => b.textContent === 'Install');
    assert.ok(c7InstallBtn, 'context7 keyless remote MCP must have 1-tap Install button');
    c7InstallBtn.click();
    await flushMicrotasks();

    const c7Bridge = h.bridgeCalls.find((c) => c.payload && c.payload.id === 'context7');
    assert.ok(c7Bridge, 'context7 install must call Android.installCatalogueItem');
    assert.deepStrictEqual(c7Bridge.payload, {
      kind: 'mcp',
      mcpAction: 'install',
      id: 'context7',
      transport: 'remote',
      serverUrl: 'https://mcp.context7.com/mcp',
    });
    const refreshCall = h.rpcCalls.find((c) => c.url.endsWith('/RefreshMcpServers') && c.body.serverName === 'context7');
    assert.ok(refreshCall && refreshCall.body.shallow === false, 'MCP install must call RefreshMcpServers({ shallow: false, serverName })');

    // Reconfigure github-mcp-server leaving secret blank -> sends __AGY_KEEP_EXISTING__!
    const ghCfgBtn = h.body.querySelector('[data-agy-mcp-id="github-mcp-server"]').querySelectorAll('button').find((b) => b.textContent === 'Configure');
    ghCfgBtn.click();
    const ghForm = h.body.querySelector('[data-agy-mcp-config-form="github-mcp-server"]');
    assert.ok(ghForm, 'inline MCP config form must open');
    const ghInput = ghForm.querySelector('[data-agy-mcp-var="GITHUB_PERSONAL_ACCESS_TOKEN"]');
    assert.strictEqual(ghInput.type, 'password', 'secret variable must use password input');
    assert.ok(ghInput.placeholder.includes('leave blank to keep'), 'reconfigure secret placeholder must explain keep behavior');
    const ghSaveBtn = ghForm.querySelectorAll('button').find((b) => b.textContent === 'Save Changes');
    ghSaveBtn.click();
    await flushMicrotasks();

    const ghSaveCall = h.bridgeCalls.filter((c) => c.payload && c.payload.id === 'github-mcp-server' && c.payload.mcpAction === 'install').pop();
    assert.ok(ghSaveCall, 'github reconfigure must call bridge');
    assert.strictEqual(ghSaveCall.payload.env.GITHUB_PERSONAL_ACCESS_TOKEN, '__AGY_KEEP_EXISTING__', 'blank secret on reconfigure must send __AGY_KEEP_EXISTING__');

    // Reconfigure postgres leaving secret arg blank -> sends __AGY_KEEP_EXISTING__ in args[2]!
    const pgCfgBtn = h.body.querySelector('[data-agy-mcp-id="postgres"]').querySelectorAll('button').find((b) => b.textContent === 'Configure');
    pgCfgBtn.click();
    const pgForm = h.body.querySelector('[data-agy-mcp-config-form="postgres"]');
    const pgInput = pgForm.querySelector('[data-agy-mcp-var="POSTGRES_URL"]');
    assert.strictEqual(pgInput.type, 'password', 'postgres URL arg secret must use password input');
    pgForm.querySelectorAll('button').find((b) => b.textContent === 'Save Changes').click();
    await flushMicrotasks();

    const pgSaveCall = h.bridgeCalls.filter((c) => c.payload && c.payload.id === 'postgres').pop();
    assert.deepStrictEqual(pgSaveCall.payload.args, ['-y', '@modelcontextprotocol/server-postgres', '__AGY_KEEP_EXISTING__'], 'blank secret arg on reconfigure must send __AGY_KEEP_EXISTING__');

    // Reconfigure custom MCP with masked arg ('--api-key=***') + envKey -> preserves both via __AGY_KEEP_EXISTING__
    h.disk.mcpServers.push('custom-masked');
    h.disk.mcpDetails.push({
      id: 'custom-masked',
      name: 'custom-masked',
      transport: 'stdio',
      command: 'npx',
      args: ['-y', 'my-masked-mcp', '--api-key=***'],
      disabled: false,
      envKeys: ['EXTRA_SECRET'],
      headerKeys: [],
    });
    await cat.refreshMcpStates();
    await flushMicrotasks();
    const cmCard = h.body.querySelector('[data-agy-mcp-id="custom-masked"]');
    assert.ok(cmCard, 'custom masked MCP card must render');
    cmCard.querySelectorAll('button').find((b) => b.textContent === 'Configure').click();
    const cmForm = h.body.querySelector('[data-agy-mcp-config-form="custom-masked"]');
    cmForm.querySelectorAll('button').find((b) => b.textContent === 'Save Changes').click();
    await flushMicrotasks();
    const cmSaveCall = h.bridgeCalls.filter((c) => c.payload && c.payload.id === 'custom-masked').pop();
    assert.deepStrictEqual(cmSaveCall.payload.args, ['-y', 'my-masked-mcp', '__AGY_KEEP_EXISTING__'], 'masked arg must map to __AGY_KEEP_EXISTING__ on reconfigure');
    assert.strictEqual(cmSaveCall.payload.env.EXTRA_SECRET, '__AGY_KEEP_EXISTING__', 'custom envKey must map to __AGY_KEEP_EXISTING__ on reconfigure');

    // Toggle MCP Disable -> bridge toggle + ToggleMcpServer RPC
    const ghDisableBtn = h.body.querySelector('[data-agy-mcp-id="github-mcp-server"]').querySelectorAll('button').find((b) => b.textContent === 'Disable');
    ghDisableBtn.click();
    await flushMicrotasks();
    const toggleBridge = h.bridgeCalls.find((c) => c.payload && c.payload.mcpAction === 'toggle' && c.payload.id === 'github-mcp-server');
    assert.deepStrictEqual(toggleBridge.payload, { kind: 'mcp', mcpAction: 'toggle', id: 'github-mcp-server', enabled: false });
    const toggleRpc = h.rpcCalls.find((c) => c.url.endsWith('/ToggleMcpServer') && c.body.serverName === 'github-mcp-server');
    assert.deepStrictEqual(toggleRpc.body, { serverName: 'github-mcp-server', enabled: false });

    // Toggle fallback to RefreshMcpServers when ToggleMcpServer RPC fails
    toggleRpcFail = true;
    const rpcCountBefore = h.rpcCalls.length;
    const ghEnableBtn = h.body.querySelector('[data-agy-mcp-id="github-mcp-server"]').querySelectorAll('button').find((b) => b.textContent === 'Enable');
    ghEnableBtn.click();
    await flushMicrotasks();
    const fallbackCalls = h.rpcCalls.slice(rpcCountBefore);
    assert.ok(fallbackCalls.some((c) => c.url.endsWith('/ToggleMcpServer')), 'must try ToggleMcpServer first');
    assert.ok(fallbackCalls.some((c) => c.url.endsWith('/RefreshMcpServers') && c.body.serverName === 'github-mcp-server'), 'must fall back to RefreshMcpServers when ToggleMcpServer fails');

    // Custom MCP form validation & add (Remote HTTPS + Local npx)
    h.body.querySelector('[data-agy-toggle-custom-mcp="1"]').click();
    const customForm = h.body.querySelector('[data-agy-custom-mcp-form="1"]');
    assert.ok(customForm, 'Custom MCP form must open');
    customForm.querySelector('[data-agy-custom-mcp-url="1"]').input('http://evil.example/mcp');
    customForm.querySelectorAll('button').find((b) => b.textContent === 'Add MCP Server').click();
    assert.ok(h.body.querySelector('.agy-cat-status.err'), 'non-HTTPS remote URL must be rejected');

    h.body.querySelector('[data-agy-custom-mcp-url="1"]').input('https://mcp.acme.dev/mcp');
    h.body.querySelector('[data-agy-custom-mcp-form="1"]').querySelectorAll('button').find((b) => b.textContent === 'Add MCP Server').click();
    await flushMicrotasks();
    const acmeBridge = h.bridgeCalls.find((c) => c.payload && c.payload.id === 'acme');
    assert.ok(acmeBridge && acmeBridge.payload.serverUrl === 'https://mcp.acme.dev/mcp', 'valid custom remote MCP must derive ID and save');

    // Local npx custom MCP form: reject shell metachars, accept valid npm package + extra args
    h.body.querySelector('[data-agy-toggle-custom-mcp="1"]').click();
    const customForm2 = h.body.querySelector('[data-agy-custom-mcp-form="1"]');
    customForm2.querySelectorAll('button').find((b) => b.textContent === 'Local npx').click();
    const localForm = h.body.querySelector('[data-agy-custom-mcp-form="1"]');
    localForm.querySelector('[data-agy-custom-mcp-pkg="1"]').input('evil;rm -rf /');
    localForm.querySelectorAll('button').find((b) => b.textContent === 'Add MCP Server').click();
    assert.ok(h.body.querySelector('.agy-cat-status.err'), 'shell metacharacters in npx package must be rejected');

    h.body.querySelector('[data-agy-custom-mcp-pkg="1"]').input('@acme/mcp-notes@latest');
    h.body.querySelector('[data-agy-focus-id="custom-mcp:npxArgs"]').input('--read-only');
    h.body.querySelector('[data-agy-focus-id="custom-mcp:envName"]').input('ACME_TOKEN');
    h.body.querySelector('[data-agy-focus-id="custom-mcp:envValue"]').input('sec-val-1');
    h.body.querySelector('[data-agy-custom-mcp-form="1"]').querySelectorAll('button').find((b) => b.textContent === 'Add MCP Server').click();
    await flushMicrotasks();
    const npxBridge = h.bridgeCalls.find((c) => c.payload && c.payload.id === 'notes');
    assert.ok(npxBridge, 'valid custom npx MCP must derive ID and save');
    assert.deepStrictEqual(npxBridge.payload, {
      kind: 'mcp',
      mcpAction: 'install',
      id: 'notes',
      transport: 'stdio',
      command: 'npx',
      args: ['-y', '@acme/mcp-notes@latest', '--read-only'],
      env: { ACME_TOKEN: 'sec-val-1' },
    });

    // Fresh install of required-secret MCP (brave-search) with blank secret must fail validation
    const braveCard = h.body.querySelector('[data-agy-mcp-id="brave-search"]');
    braveCard.querySelectorAll('button').find((b) => b.textContent === 'Configure').click();
    const braveForm = h.body.querySelector('[data-agy-mcp-config-form="brave-search"]');
    braveForm.querySelectorAll('button').find((b) => b.textContent === 'Save & Install').click();
    assert.ok(h.body.querySelector('.agy-cat-status.err'), 'fresh install missing required secret must show error');

    // Verify XSS safety: untrusted HTML in liveError never creates IMG/SCRIPT elements
    assert.strictEqual(h.body.querySelectorAll('img').length, 0, 'untrusted liveError HTML must never inject DOM elements');
    assert.strictEqual(h.body.querySelectorAll('script').length, 0, 'untrusted strings must never inject script elements');

    // Click Sign in -> Installed on notion -> navigates to Installed and closes modal
    const notionBtn = h.body.querySelector('[data-agy-mcp-id="notion"]').querySelectorAll('button').find((b) => b.textContent === 'Sign in -> Installed');
    notionBtn.click();
    assert.ok(h.storeActions.some((a) => a[0] === 'navigateToInstalled'), 'Sign in -> Installed must call store.navigateToInstalled()');
    assert.strictEqual(h.body.querySelector('.agy-cat-backdrop'), null, 'clicking Sign in -> Installed must close modal');
  }

  // =========================================================================
  // 6. Core Offline Fallback (Reload Core) + MCP Config Validation Security
  // =========================================================================
  {
    const h = createHarness({
      rpcHandler: async () => { throw new TypeError('Failed to fetch'); },
    });
    const cat = h.win.__agCatalogue;

    // Security validation checks
    assert.strictEqual(cat.validateMcpConfig({ id: '__proto__', transport: 'remote', serverUrl: 'https://mcp.exa.ai/mcp' }).ok, false);
    assert.strictEqual(cat.validateMcpConfig({ id: '../bad', transport: 'remote', serverUrl: 'https://mcp.exa.ai/mcp' }).ok, false);
    assert.strictEqual(cat.validateMcpConfig({ id: 'ok-id', transport: 'remote', serverUrl: 'http://evil.com/mcp' }).ok, false);
    assert.strictEqual(cat.validateMcpConfig({ id: 'ok-local', transport: 'remote', serverUrl: 'http://127.0.0.1:8080/mcp' }).ok, true);
    assert.strictEqual(cat.validateMcpConfig({ id: 'ok-shell', transport: 'stdio', command: 'sh', args: ['-c', 'id'] }).ok, false);
    assert.strictEqual(cat.validateMcpConfig({ id: 'ok-uvx', transport: 'stdio', command: 'uvx', args: ['mcp-server-fetch'] }).ok, false);
    assert.strictEqual(cat.validateMcpConfig({ id: 'ok-env', transport: 'stdio', command: 'npx', args: ['-y', 'pkg'], env: { 'BAD-KEY': '1' } }).ok, false);
    assert.strictEqual(cat.validateMcpConfig({ id: 'ok-hdr', transport: 'remote', serverUrl: 'https://mcp.exa.ai/mcp', headers: { Authorization: 'Bearer ok\r\nEvil: 1' } }).ok, false);

    // Offline install shows Reload Core fallback
    cat.openModal('mcp');
    await flushMicrotasks();
    const exaCard = h.body.querySelector('[data-agy-mcp-id="exa"]');
    exaCard.querySelectorAll('button').find((b) => b.textContent === 'Install').click();
    await flushMicrotasks();
    const footerEl = h.body.querySelector('.agy-cat-footer');
    const reloadBtn = footerEl && footerEl.querySelectorAll('button').find((b) => b.textContent === 'Reload Core');
    assert.ok(reloadBtn, 'Core RPC offline fallback must expose Reload Core button');
    cat.closeModal();
  }

  // =========================================================================
  // 7. Regressions M19 (secret arg/URI redaction), M20 (post-close timer/render
  //    guard + store rejection catch), and L14 (null-proto maps + bindStore)
  // =========================================================================
  {
    // 7a. M19: Secret target:'arg' liveSpec.args & embedded URI creds/query secrets redacted in meta & search
    const h = createHarness({
      rpcHandler: async (url) => {
        if (url.includes('GetMcpServerStates')) {
          return {
            ok: true,
            status: 200,
            json: async () => ({
              states: [
                {
                  status: 'MCP_SERVER_STATUS_READY',
                  spec: {
                    serverName: 'postgres',
                    command: 'npx',
                    args: ['-y', '@modelcontextprotocol/server-postgres', 'postgresql://admin:SuperSecret99@db.internal:5432/prod'],
                  },
                },
                {
                  status: 'MCP_SERVER_STATUS_READY',
                  spec: {
                    serverName: 'constructor',
                    serverUrl: 'https://bot:TopSecretPass@mcp.example.com/sse?api_key=XYZSECRET77&mode=ro',
                  },
                },
              ],
            }),
          };
        }
        return { ok: true, status: 200, json: async () => ({}) };
      },
    });
    const cat = h.win.__agCatalogue;
    cat.openModal('mcp');
    await flushMicrotasks();

    const pgCard = h.body.querySelector('[data-agy-mcp-id="postgres"]');
    assert.ok(pgCard, 'M19: postgres card must render');
    const pgMeta = pgCard.querySelector('.agy-cat-meta');
    assert.ok(pgMeta && pgMeta.textContent.includes('***'), 'M19: secret arg position must be masked');
    assert.ok(!pgMeta.textContent.includes('SuperSecret99'), 'M19: plaintext DB password must never appear in .agy-cat-meta');

    // L14: serverName 'constructor' must not collide with Object.prototype in seenMcps/liveMcpByKey
    const ctorCard = h.body.querySelector('[data-agy-mcp-id="constructor"]');
    assert.ok(ctorCard, 'L14: MCP named "constructor" must not collide with Object.prototype');
    const ctorMeta = ctorCard.querySelector('.agy-cat-meta');
    assert.ok(ctorMeta && !ctorMeta.textContent.includes('TopSecretPass') && !ctorMeta.textContent.includes('XYZSECRET77'),
      'M19: embedded URI credentials and sensitive query params must be scrubbed from .agy-cat-meta');
    assert.ok(ctorMeta.textContent.includes('mode=ro'), 'M19: non-sensitive query params stay visible');

    // Search haystack must NOT match secret values
    h.body.querySelector('[data-agy-cat-search="1"]').input('SuperSecret99');
    assert.strictEqual(h.body.querySelector('[data-agy-mcp-id="postgres"]'), null,
      'M19: search haystack must not index secret arg values');
    h.body.querySelector('[data-agy-cat-search="1"]').input('XYZSECRET77');
    assert.strictEqual(h.body.querySelector('[data-agy-mcp-id="constructor"]'), null,
      'M19: search haystack must not index sensitive URI query tokens');
    cat.closeModal();
  }

  {
    // 7b. M20: Closing modal before RefreshMcpServers resolves must NOT schedule t1/t2 timers or re-render detached modal
    let resolveRefresh;
    let getStatesCalls = 0;
    const h = createHarness({
      rpcHandler: (url) => {
        if (url.includes('RefreshMcpServers')) {
          return new Promise((res) => { resolveRefresh = res; });
        }
        if (url.includes('GetMcpServerStates')) {
          getStatesCalls++;
          return Promise.resolve({
            ok: true,
            status: 200,
            json: async () => ({
              states: getStatesCalls === 1
                ? []
                : [{ status: 'MCP_SERVER_STATUS_PENDING', spec: { serverName: 'exa', serverUrl: 'https://mcp.exa.ai/mcp' } }],
            }),
          });
        }
        return Promise.resolve({ ok: true, status: 200, json: async () => ({}) });
      },
    });
    const cat = h.win.__agCatalogue;
    cat.openModal('mcp');
    await flushMicrotasks();
    const detachedBackdrop = h.body.querySelector('.agy-cat-backdrop');
    const exaCard = h.body.querySelector('[data-agy-mcp-id="exa"]');
    exaCard.querySelectorAll('button').find((b) => b.textContent === 'Install').click();

    // Close modal WHILE RefreshMcpServers is still pending
    cat.closeModal();
    const timersBeforeResolve = h.timers.length;
    const statesCallsBeforeResolve = getStatesCalls;

    resolveRefresh({ ok: true, status: 200, json: async () => ({}) });
    await flushMicrotasks();
    assert.strictEqual(h.timers.length, timersBeforeResolve,
      'M20: resolving RefreshMcpServers after closeModal() must NOT schedule post-close poll timers');
    assert.strictEqual(getStatesCalls, statesCallsBeforeResolve,
      'M20: resolving RefreshMcpServers after closeModal() must NOT invoke GetMcpServerStates');
    assert.strictEqual(h.body.querySelector('.agy-cat-backdrop'), null,
      'M20: detached modal must remain closed');
    assert.ok(detachedBackdrop, 'sanity: backdrop existed before close');
  }

  {
    // 7c. M20 + L14: Rejecting store.togglePlugin / uninstallPlugin / uninstallSkill caught cleanly,
    //     disk bridge uninstall still runs, and repeated store-ready disposes prior subscriptions
    let unsubCount = 0;
    const h = createHarness({
      diskState: {
        plugins: ['my-plug'],
        skills: ['my-skill'],
      },
      storeState: {
        installedPlugins: [{ id: 'my-plug', name: 'my-plug', displayName: 'My Plug', path: '/p/plugins/my-plug', disabled: false }],
        installedSkills: [{ id: 'my-skill', name: 'my-skill', path: '/s/skills/my-skill' }],
        processingIds: new Set(),
      },
    });
    h.store.subscribe = () => () => { unsubCount++; };
    h.store.togglePlugin = () => Promise.reject(new Error('toggle boom'));
    h.store.uninstallPlugin = () => Promise.reject(new Error('uninstall plugin boom'));
    h.store.uninstallSkill = () => Promise.reject(new Error('uninstall skill boom'));

    const cat = h.win.__agCatalogue;
    // Open modal and verify repeated store-ready disposes prior subscription
    cat.openModal('plugins');
    await flushMicrotasks();
    h.win.dispatchEvent({ type: 'agy:customizations-store-ready' });
    h.win.dispatchEvent({ type: 'agy:customizations-store-ready' });
    assert.ok(unsubCount >= 2, 'L14: repeated store-ready must dispose prior store subscription');

    const plugCard = h.body.querySelectorAll('.agy-cat-card').find((c) => c.textContent.includes('My Plug'));
    assert.ok(plugCard, 'plugin card must exist');
    plugCard.querySelectorAll('button').find((b) => b.textContent === 'Disable').click();
    await flushMicrotasks();
    assert.ok(h.body.querySelector('.agy-cat-status.err') && h.body.querySelector('.agy-cat-status.err').textContent.includes('toggle boom'),
      'M20: rejected store.togglePlugin must be caught and shown as error status');

    const plugCard2 = h.body.querySelectorAll('.agy-cat-card').find((c) => c.textContent.includes('My Plug'));
    plugCard2.querySelectorAll('button').find((b) => b.textContent === 'Remove').click();
    await flushMicrotasks();
    assert.ok(h.bridgeCalls.some((c) => c.fn === 'uninstallCatalogueItem' && c.id === 'my-plug' && c.isPlugin === true),
      'M20: rejected store.uninstallPlugin must still fall back to uninstallCatalogueItemViaBridge');

    h.body.querySelector('[data-agy-cat-tab="skills"]').click();
    await flushMicrotasks();
    const skillCard = h.body.querySelectorAll('.agy-cat-card').find((c) => c.textContent.includes('my-skill'));
    assert.ok(skillCard, 'skill card must exist');
    skillCard.querySelectorAll('button').find((b) => b.textContent === 'Remove').click();
    await flushMicrotasks();
    assert.ok(h.bridgeCalls.some((c) => c.fn === 'uninstallCatalogueItem' && c.id === 'my-skill' && c.isPlugin === false),
      'M20: rejected store.uninstallSkill must still fall back to uninstallCatalogueItemViaBridge');
    cat.closeModal();
  }

  {
    // 7d. 0bd3a25 L1 + L2: Filter sheet focus management & activeClearBtn safeRender()
    const h = createHarness();
    const cat = h.win.__agCatalogue;
    cat.openModal('skills');
    await flushMicrotasks();

    const filterBtn = h.body.querySelector('[data-agy-cat-filter-btn="1"]');
    assert.ok(filterBtn, 'L2: filter button must exist');
    filterBtn.click();

    const filterSheet = h.body.querySelector('[data-agy-cat-filter-sheet="1"]');
    assert.ok(filterSheet, 'L2: filter sheet must open');
    assert.ok(
      h.doc.activeElement && (h.doc.activeElement === filterSheet || filterSheet.contains(h.doc.activeElement)),
      'L2: opening filter sheet must move focus into the sheet'
    );

    // Close via Escape and verify focus restores to connected filterBtn
    h.doc.dispatchEvent({ type: 'keydown', key: 'Escape', preventDefault() {}, stopPropagation() {} });
    assert.strictEqual(h.body.querySelector('[data-agy-cat-filter-sheet="1"]'), null, 'L2: Escape closes filter sheet');
    assert.strictEqual(h.doc.activeElement, filterBtn, 'L2: closing filter sheet must restore focus to filterBtn');

    // Open again, select a non-all category option, verify active filter pill & connected filterBtn focus
    filterBtn.click();
    const nonAllOpt = h.body.querySelectorAll('[data-agy-filter-key]').find((o) => o.getAttribute('data-agy-filter-key') !== 'all');
    assert.ok(nonAllOpt, 'L1/L2: non-all filter option must exist');
    nonAllOpt.click();

    const activePill = h.body.querySelector('[data-agy-cat-active-filter="1"]');
    assert.ok(activePill, 'L1: active filter pill must render after selecting a category');
    const newFilterBtn = h.body.querySelector('[data-agy-cat-filter-btn="1"]');
    assert.strictEqual(h.doc.activeElement, newFilterBtn, 'L2: focus preserved on filterBtn after option select');

    // Click activeClearBtn -> clears filter cleanly via safeRender()
    const clearBtn = h.body.querySelector('[data-agy-cat-filter-clear="1"]');
    assert.ok(clearBtn, 'L1: active filter clear button must exist');
    clearBtn.click();
    assert.strictEqual(h.body.querySelector('[data-agy-cat-active-filter="1"]'), null, 'L1: clicking clear removes active filter pill');

    // Static check: activeClearBtn uses safeRender(), not bare render()
    const clearIdx = catalogueCode.indexOf("data-agy-cat-filter-clear");
    assert.ok(clearIdx > 0, 'L1: activeClearBtn marker found in bundle');
    const clearSnippet = catalogueCode.slice(clearIdx, clearIdx + 300);
    assert.ok(clearSnippet.includes('safeRender()'), 'L1: activeClearBtn click handler must call safeRender()');

    cat.closeModal();
  }

  // =========================================================================
  // 8. v2.41.1 Marketplace Exclusions & 16-Locale (id) i18n Injection Hooks
  // =========================================================================
  {
    for (const id of ['whenever', 'smarter-drafter', 'ideals', 'res-ipsa', 'vasara', 'directcase', 'palo-alto-networks', 'firecrawl', 'obsidian', 'bird', 'solve-intelligence']) {
      assert.ok(
        catalogueCode.includes(`'${id}'`) || catalogueCode.includes(`"${id}"`),
        `v2.41.1 MARKETPLACE_PLUGIN_EXCLUSIONS must include partner plugin '${id}'`
      );
    }
    for (const msgKey of ['250988847003766180', '3373756209692544891', '2892827040344319988']) {
      assert.ok(
        catalogueCode.includes(msgKey),
        `catalogue inject must support chrome.i18n message key ${msgKey}`
      );
    }
    const path = require('path');
    const webDir = path.resolve(path.dirname(process.argv[2]), '../..');
    const aiCode = fs.readFileSync(path.join(webDir, 'generated/patches/ai_models_menu.js'), 'utf8');
    const gaCode = fs.readFileSync(path.join(webDir, 'generated/patches/google_accounts.js'), 'utf8');
    const plCode = fs.readFileSync(path.join(webDir, 'generated/patches/plugin_layout.js'), 'utf8');
    const optCode = fs.readFileSync(path.join(webDir, 'generated/patches/web_optimizations.js'), 'utf8');
    const idCatalog = JSON.parse(fs.readFileSync(path.join(webDir, 'i18n/id.json'), 'utf8'));
    assert.ok(idCatalog['589244118619405065'] && idCatalog['2892827040344319988'] && idCatalog['4045493859610305799'], 'id.json must contain settings/customizations/login i18n messages');
    assert.ok(aiCode.includes('589244118619405065') && aiCode.includes('4045493859610305799') && aiCode.includes('google_signin'), 'ai_models_menu must support i18n keys & google_signin fallback');
    assert.ok(gaCode.includes('2342578607648927638') && gaCode.includes('4045493859610305799'), 'google_accounts must support i18n settings & login keys');
    assert.ok(plCode.includes('agy-pl-accounts-section') && plCode.includes('agy-pl-connections-section'), 'plugin_layout must support i18n-aware class tagging');
    assert.ok(optCode.includes('chat-composer-attach'), 'web_optimizations taps.js must match v2.41.1 chat-composer-attach');
  }

  console.log('test_catalogue.sh: ALL CHECKS PASSED');
})();
EOF
