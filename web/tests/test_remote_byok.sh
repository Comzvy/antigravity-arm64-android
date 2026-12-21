#!/usr/bin/env bash
# Automated verification for Issue #2: Remote Desktop Android API Keys (BYOK)
# Covers:
# 1. patch_main.py: window.__agUserStatusRefresh hook & sPd Remote Desktop Custom API Key integration
#    (empty CTA, populated BYOK rows, Local Android & Cloud Remote non-regression, fail-closed checks)
# 2. remote_desktop/transport.js: async bridge calls, token gating, older APK guards,
#    __onAgRemoteByokResult / __onAgRemoteByokStateChanged callbacks, and auto UserStatus refresh
# 3. remote_desktop/modal.js + switcher.js + public-api.js: mode switching (Loopback / Direct LAN),
#    LAN IP chips, custom host override, Auto-enable toggle, Enable/Re-sync/Disable,
#    Boq-blocked fallback + 1-tap copy, URL token masking, XSS safety, and switcher BYOK badge
# 4. remote_desktop/styles.js: Chromium <105 CSS safety (zero :has()) & color-mix fallbacks
set -euo pipefail

WEB_DIR="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"

[ -f "$WEB_DIR/generated/main.js" ] || { echo "test_remote_byok: generated/main.js missing" >&2; exit 1; }
[ -f "$WEB_DIR/generated/patches/remote_desktop.js" ] || { echo "test_remote_byok: generated/patches/remote_desktop.js missing" >&2; exit 1; }

# 1. Static markers in generated/main.js & generated/patches/remote_desktop.js
grep -Fq 'window.__agUserStatusRefresh=()=>{try{_agHelpers.resetCaches();return _agRefreshUs()}catch(_){}};' "$WEB_DIR/generated/main.js" || {
    echo "test_remote_byok: window.__agUserStatusRefresh missing from generated/main.js" >&2; exit 1; }
grep -Fq 'byok-remote-enable-row' "$WEB_DIR/generated/main.js" || {
    echo "test_remote_byok: byok-remote-enable-row missing from generated/main.js" >&2; exit 1; }
grep -Fq '+ Use Android API Keys on Desktop...' "$WEB_DIR/generated/main.js" || {
    echo "test_remote_byok: Remote BYOK CTA missing from generated/main.js" >&2; exit 1; }
grep -Fq 'window.__agRemoteDesktop?.openByokSettings' "$WEB_DIR/generated/main.js" || {
    echo "test_remote_byok: openByokSettings hook missing from generated/main.js" >&2; exit 1; }

# 2. Chromium <105 CSS safety (no :has() anywhere in remote_desktop styles/bundle)
if grep -Fq ':has(' "$WEB_DIR/src/patches/remote_desktop/styles.js" || grep -Fq ':has(' "$WEB_DIR/generated/patches/remote_desktop.js"; then
    echo "test_remote_byok: Chromium <105 regression — :has() found in remote_desktop CSS" >&2
    exit 1
fi

# 3. Fail-closed patch_main.py check for our hooks
if command -v python3 >/dev/null 2>&1; then
    TMP_DIR="${TMPDIR:-${HOME:-.}/.tmp}"
    mkdir -p "$TMP_DIR"
    FAIL_TMP="$(mktemp -d "$TMP_DIR/agy-rbyok-fail.XXXXXX")"
    trap 'rm -rf "$FAIL_TMP"' EXIT
    PYTHONDONTWRITEBYTECODE=1 python3 -B - "$WEB_DIR/main.js" "$WEB_DIR/patch_main.py" "$FAIL_TMP" <<'PYEOF'
import hashlib, os, subprocess, sys

src_path, patcher_path, tmp_dir = sys.argv[1], sys.argv[2], sys.argv[3]
with open(src_path, "r", encoding="utf-8", newline="") as f:
    raw = f.read()

cases = [
    ("us_target", "let {userStatus:B}=n(await m(k?a.getUserStatus({forceRefresh:!0}):a.getUserStatus()));if(!(f()||x<t.minValidFetchSeq||x<t.latestAppliedSeq)){if(B){/*__agGoogleAccountsPatch*/",
                  "let {userStatus:B}=n(await m(k?a.getUserStatus_BROKEN({forceRefresh:!0}):a.getUserStatus()));if(!(f()||x<t.minValidFetchSeq||x<t.latestAppliedSeq)){if(B){"),
    ("spd_target", "var Xbe=({upgrade:a}={})=>{var {groups:b,refreshModels:c,customModels:d,onAddCustomModel:f,onEditCustomModel:g,showCustomModelHeader:h,bestOfNConfig:k,isModelListLoading:l,emptyMessage:m,isCloudRemote:_agCloud}=p2(),n=k?.isBestOfNEnabled??!1,p=a!==void 0&&!n,{available:q,locked:r}=H.useMemo(()=>p?Ube(b):{available:b,locked:[]},[p,b]);if(l)return H.createElement(vbe,{refreshModels:c});/*__agHybridModelsPatch*/",
                   "var Xbe_BROKEN=({upgrade:a}={})=>{var {groups:b,refreshModels:c,"),
]
for name, old, new in cases:
    assert old in raw, f"Missing anchor {name}"
    out = os.path.join(tmp_dir, f"fail_{name}.js")
    mut = raw.replace(old, new, 1)
    with open(out, "w", encoding="utf-8", newline="") as wf:
        wf.write(mut)
    pre = hashlib.sha256(mut.encode("utf-8")).hexdigest()
    res = subprocess.run([sys.executable, "-B", patcher_path, out], capture_output=True)
    assert res.returncode != 0, f"patch_main.py unexpectedly succeeded when {name} was broken"
    with open(out, "rb") as rf:
        post = hashlib.sha256(rf.read()).hexdigest()
    assert pre == post, f"patch_main.py modified file on failure ({name})"
PYEOF
fi

# 4. Behavioral Node.js verification suite
if command -v node >/dev/null 2>&1; then
    node - "$WEB_DIR" <<'NODE_EOF'
'use strict';

const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const assert = require('node:assert/strict');

const webDir = process.argv[2];

// Minimal DOM implementation for testing modal.js / switcher.js / styles.js without jsdom
function createMiniDom() {
  const docListeners = {};

  function matchesSimple(el, selector) {
    const parts = selector.split(',').map((s) => s.trim()).filter(Boolean);
    for (const part of parts) {
      let ok = true;
      let rest = part;
      // tag prefix
      const tagMatch = /^([a-zA-Z0-9_-]+)/.exec(rest);
      if (tagMatch) {
        if (el.tagName !== tagMatch[1].toUpperCase()) ok = false;
        rest = rest.slice(tagMatch[0].length);
      }
      // classes
      const clsMatches = rest.match(/\.[a-zA-Z0-9_-]+/g) || [];
      for (const c of clsMatches) {
        const name = c.slice(1);
        if (!el.classList.contains(name)) ok = false;
      }
      // id
      const idMatch = /#([a-zA-Z0-9_-]+)/.exec(rest);
      if (idMatch && el.id !== idMatch[1]) ok = false;
      // attributes
      const attrRe = /\[([^=\]]+)(?:=["']?([^"'\]]*)["']?)?\]/g;
      let m;
      while ((m = attrRe.exec(rest)) !== null) {
        const k = m[1];
        const expected = m[2];
        const actual = el.getAttribute(k);
        if (expected === undefined) {
          if (actual === null) ok = false;
        } else if (actual !== expected) {
          ok = false;
        }
      }
      if (ok) return true;
    }
    return false;
  }

  function createEl(tagName) {
    const el = {
      tagName: String(tagName || 'div').toUpperCase(),
      id: '',
      type: '',
      value: '',
      checked: false,
      disabled: false,
      placeholder: '',
      title: '',
      scrollTop: 0,
      style: {},
      children: [],
      parentNode: null,
      parentElement: null,
      _attrs: {},
      _listeners: {},
      _text: '',
      _className: '',
      _scrolledIntoView: false,
      _innerHtmlAssignments: [],
      get className() { return this._className; },
      set className(v) { this._className = String(v || ''); },
      classList: {
        add(c) {
          const list = el._className.split(/\s+/).filter(Boolean);
          if (!list.includes(c)) list.push(c);
          el._className = list.join(' ');
        },
        remove(c) {
          el._className = el._className.split(/\s+/).filter((x) => x && x !== c).join(' ');
        },
        contains(c) {
          return el._className.split(/\s+/).includes(c);
        }
      },
      get textContent() {
        if (this.children.length === 0) return this._text;
        return this._text + this.children.map((c) => c.textContent).join('');
      },
      set textContent(v) {
        this._text = String(v == null ? '' : v);
        this.children.forEach((c) => { c.parentNode = null; c.parentElement = null; });
        this.children = [];
      },
      get innerHTML() { return this.textContent; },
      set innerHTML(v) {
        const s = String(v == null ? '' : v);
        this._innerHtmlAssignments.push(s);
        if (s !== '') {
          throw new Error('Unexpected non-empty innerHTML assignment: ' + s.slice(0, 80));
        }
        this.textContent = '';
      },
      setAttribute(k, v) {
        const sv = String(v);
        this._attrs[k] = sv;
        if (k === 'id') this.id = sv;
        if (k === 'title') this.title = sv;
      },
      getAttribute(k) {
        if (k === 'id' && this.id) return this.id;
        if (k === 'title' && this.title) return this.title;
        return Object.prototype.hasOwnProperty.call(this._attrs, k) ? this._attrs[k] : null;
      },
      appendChild(child) {
        if (child.parentNode) child.parentNode.removeChild(child);
        child.parentNode = this;
        child.parentElement = this;
        this.children.push(child);
        return child;
      },
      insertBefore(child, ref) {
        if (child.parentNode) child.parentNode.removeChild(child);
        child.parentNode = this;
        child.parentElement = this;
        const idx = ref ? this.children.indexOf(ref) : -1;
        if (idx === -1) this.children.push(child);
        else this.children.splice(idx, 0, child);
        return child;
      },
      removeChild(child) {
        const idx = this.children.indexOf(child);
        if (idx !== -1) {
          this.children.splice(idx, 1);
          child.parentNode = null;
          child.parentElement = null;
        }
        return child;
      },
      contains(node) {
        if (node === this) return true;
        for (const c of this.children) {
          if (c.contains(node)) return true;
        }
        return false;
      },
      addEventListener(type, fn) {
        this._listeners[type] = this._listeners[type] || [];
        this._listeners[type].push(fn);
      },
      dispatchEvent(ev) {
        const list = (this._listeners[ev.type] || []).slice();
        const eventObj = Object.assign({
          target: this,
          currentTarget: this,
          preventDefault() {},
          stopPropagation() {},
          stopImmediatePropagation() {}
        }, ev);
        for (const fn of list) fn.call(this, eventObj);
        return true;
      },
      click() {
        if (this.disabled) return;
        this.dispatchEvent({ type: 'click' });
      },
      focus() {
        doc.activeElement = this;
      },
      select() {},
      scrollIntoView() {
        this._scrolledIntoView = true;
      },
      querySelectorAll(sel) {
        const out = [];
        function walk(node) {
          for (const c of node.children) {
            if (matchesSimple(c, sel)) out.push(c);
            walk(c);
          }
        }
        walk(this);
        return out;
      },
      querySelector(sel) {
        return this.querySelectorAll(sel)[0] || null;
      },
      cloneNode(deep) {
        const copy = createEl(this.tagName);
        copy.className = this.className;
        copy._attrs = Object.assign({}, this._attrs);
        copy._text = this._text;
        if (deep) {
          for (const c of this.children) copy.appendChild(c.cloneNode(true));
        }
        return copy;
      }
    };
    return el;
  }

  const documentElement = createEl('html');
  const head = createEl('head');
  const body = createEl('body');
  documentElement.appendChild(head);
  documentElement.appendChild(body);

  const doc = {
    readyState: 'complete',
    documentElement,
    head,
    body,
    activeElement: null,
    createElement: createEl,
    getElementById(id) {
      return documentElement.querySelector('#' + id);
    },
    querySelector(sel) {
      return documentElement.querySelector(sel);
    },
    querySelectorAll(sel) {
      return documentElement.querySelectorAll(sel);
    },
    addEventListener(type, fn) {
      docListeners[type] = docListeners[type] || [];
      docListeners[type].push(fn);
    },
    execCommand() { return true; }
  };

  return doc;
}

async function run() {
  const mainJs = fs.readFileSync(path.join(webDir, 'generated/main.js'), 'utf8');
  const transportSrc = fs.readFileSync(path.join(webDir, 'src/patches/remote_desktop/transport.js'), 'utf8');
  const stylesSrc = fs.readFileSync(path.join(webDir, 'src/patches/remote_desktop/styles.js'), 'utf8');
  const remoteBundle = fs.readFileSync(path.join(webDir, 'generated/patches/remote_desktop.js'), 'utf8');

  // -------------------------------------------------------------------------
  // A. Verify color-mix() in styles.js always has an rgba() fallback before it
  // -------------------------------------------------------------------------
  {
    const lines = stylesSrc.split('\n');
    for (let i = 0; i < lines.length; i++) {
      if (lines[i].includes('color-mix(')) {
        const ctx = (lines[i - 1] || '') + '\n' + lines[i];
        assert.ok(ctx.includes('rgba('), `color-mix() on styles.js:${i + 1} must have an rgba() fallback for Chromium <111`);
      }
    }
  }

  // -------------------------------------------------------------------------
  // B. Verify generated/main.js XZd Remote Desktop + Local + Cloud Remote behavior
  // -------------------------------------------------------------------------
  {
    const isV242X = mainJs.includes('var Xbe=({upgrade:a}={})=>{');
    const startIdx = isV242X ? mainJs.indexOf('var Xbe=({upgrade:a}={})=>{') : mainJs.indexOf('var XZd=({upgrade:a}={})=>{');
    assert.ok(startIdx !== -1, 'Patched Xbe/XZd must exist in generated/main.js');
    const endIdx = isV242X ? mainJs.indexOf('};var Ybe=', startIdx) : mainJs.indexOf('};var YZd=', startIdx);
    assert.ok(endIdx !== -1, 'End of Xbe/XZd must exist in generated/main.js');
    const spdCode = mainJs.slice(startIdx, endIdx + 1);

    function collectNodes(tree, predicate, out = []) {
      if (!tree) return out;
      if (Array.isArray(tree)) {
        for (const item of tree) collectNodes(item, predicate, out);
        return out;
      }
      if (typeof tree === 'object') {
        if (predicate(tree)) out.push(tree);
        if (tree.children) collectNodes(tree.children, predicate, out);
      }
      return out;
    }

    function textOf(node) {
      if (node == null || typeof node === 'boolean') return '';
      if (typeof node === 'string' || typeof node === 'number') return String(node);
      if (Array.isArray(node)) return node.map(textOf).join('');
      if (typeof node === 'object' && node.children) return textOf(node.children);
      return '';
    }

    function renderSpd({ groups, isCloudRemote = false, isRemoteControl = false, hasLocalAi = false, hasOpenByok = false, isBestOfN = false }) {
      let localModalOpened = 0;
      let remoteByokOpened = 0;
      const sandbox = {
        window: {
          __APP_CONFIG__: isRemoteControl ? { isRemoteControl: true } : {},
          __agAiModels: hasLocalAi ? { openModal: () => {} } : undefined,
          __agOpenAiModelsModal: hasLocalAi ? () => { localModalOpened++; } : undefined,
          __agRemoteDesktop: hasOpenByok ? { openByokSettings: () => { remoteByokOpened++; } } : undefined,
        },
        chrome: {
          i18n: {
            getMessage: (k) => ({
              '8895648895441360863': 'Best of N Models',
              '8494656798977736743': 'Model',
              '5939862093425408963': 'No models available',
            }[k] || k),
          },
        },
        H: {
          Fragment: 'Fragment',
          useMemo: (fn) => fn(),
          createElement: (type, props, ...children) => ({ type, props: props || {}, children })
        },
        qV: () => ({
          groups,
          refreshModels: () => {},
          customModels: [],
          onAddCustomModel: () => {},
          onEditCustomModel: () => {},
          showCustomModelHeader: false,
          bestOfNConfig: { isBestOfNEnabled: isBestOfN },
          isModelListLoading: false,
          emptyMessage: undefined,
          isCloudRemote
        }),
        UZd: (g) => ({ available: g, locked: [] }),
        Ube: (g) => ({ available: g, locked: [] }),
        vZd: 'vZd', vbe: 'vbe',
        TZd: 'TZd', Tbe: 'Tbe',
        uZd: 'uZd', ube: 'ube',
        WZd: 'WZd', Wbe: 'Wbe',
        yZd: 'yZd', ybe: 'ybe',
        GZd: 'GZd', Gbe: 'Gbe',
        OZd: 'OZd', Obe: 'Obe',
        QK: 'QK', oM: 'oM',
        MK: 'MK', kM: 'kM',
        p2: () => ({
          groups,
          refreshModels: () => {},
          customModels: [],
          onAddCustomModel: () => {},
          onEditCustomModel: () => {},
          showCustomModelHeader: false,
          bestOfNConfig: { isBestOfNEnabled: isBestOfN },
          isModelListLoading: false,
          emptyMessage: 'Empty',
          isCloudRemote
        }),
      };
      const tree = vm.runInNewContext(`${spdCode}; (typeof Xbe!=="undefined"?Xbe:XZd)({});`, sandbox, { filename: 'Xbe_eval.js' });
      return { tree, getLocalOpened: () => localModalOpened, getRemoteOpened: () => remoteByokOpened };
    }

    const googleOnly = [{ groupName: 'Google', options: [{ modelId: 'gemini-2.5-pro', value: 1001, label: 'Gemini 2.5 Pro' }] }];
    const mixed = [{
      groupName: 'All',
      options: [
        { modelId: 'gemini-2.5-pro', value: 1001, label: 'Gemini 2.5 Pro' },
        { modelId: 'agy-byok::p1::gpt-4o', value: 2500, label: 'GPT-4o' },
        { modelId: 'agy-byok::p2::claude-4', value: 2501, label: 'Claude 4' },
      ]
    }];

    // B1: Remote Desktop with 0 BYOK models shows CTA + Android Keys button
    {
      const res = renderSpd({ groups: googleOnly, isRemoteControl: true, hasLocalAi: false, hasOpenByok: true });
      const hdrs = collectNodes(res.tree, (n) => n.props && n.props['data-testid'] === 'byok-section-header');
      assert.equal(hdrs.length, 1, 'Remote Desktop with 0 BYOK models must render Custom API Key section');
      assert.ok(textOf(hdrs[0]).includes('Custom API Key'));

      const manageBtns = collectNodes(res.tree, (n) => n.props && n.props['data-testid'] === 'byok-remote-manage-btn');
      assert.equal(manageBtns.length, 1, 'Remote Desktop header must show Android Keys button');
      assert.equal(textOf(manageBtns[0]), 'Android Keys');
      manageBtns[0].props.onClick({ stopPropagation() {} });
      assert.equal(res.getRemoteOpened(), 1, 'Clicking Android Keys must invoke openByokSettings()');

      const ctaRows = collectNodes(res.tree, (n) => n.props && n.props['data-testid'] === 'byok-remote-enable-row');
      assert.equal(ctaRows.length, 1, 'Remote Desktop with 0 BYOK models must render enable CTA row');
      assert.equal(textOf(ctaRows[0]), '+ Use Android API Keys on Desktop...');
      ctaRows[0].props.onClick();
      assert.equal(res.getRemoteOpened(), 2, 'Clicking enable CTA row must invoke openByokSettings()');
    }

    // B2: Remote Desktop with populated BYOK models renders oPd BYOK group + Android Keys header button
    {
      const res = renderSpd({ groups: mixed, isRemoteControl: true, hasLocalAi: false, hasOpenByok: true });
      const byokOpds = collectNodes(res.tree, (n) => (n.type === 'Tbe' || n.type === 'TZd') && n.props.group && n.props.group.groupName === 'Custom API Key');
      assert.equal(byokOpds.length, 1, 'Remote Desktop must render injected BYOK models via oRd');
      assert.equal(byokOpds[0].props.group.options.length, 2);
      const ctaRows = collectNodes(res.tree, (n) => n.props && n.props['data-testid'] === 'byok-remote-enable-row');
      assert.equal(ctaRows.length, 0, 'Empty CTA must not show when BYOK models are populated');
    }

    // B3: Remote Desktop + Best of N hides Custom API Key section
    {
      const res = renderSpd({ groups: googleOnly, isRemoteControl: true, hasOpenByok: true, isBestOfN: true });
      const hdrs = collectNodes(res.tree, (n) => n.props && n.props['data-testid'] === 'byok-section-header');
      assert.equal(hdrs.length, 0, 'Best of N mode must hide Custom API Key section');
    }

    // B4: Remote Desktop + Cloud Remote with 0 BYOK models hides Custom API Key section
    {
      const res = renderSpd({ groups: googleOnly, isRemoteControl: true, isCloudRemote: true, hasOpenByok: true });
      const hdrs = collectNodes(res.tree, (n) => n.props && n.props['data-testid'] === 'byok-section-header');
      assert.equal(hdrs.length, 0, 'Cloud Remote must not show Remote BYOK enable CTA');
    }

    // B5: Local Android non-regression
    {
      const res = renderSpd({ groups: googleOnly, isRemoteControl: false, hasLocalAi: true, hasOpenByok: true });
      const manageBtns = collectNodes(res.tree, (n) => n.props && n.props['data-testid'] === 'byok-local-manage-btn');
      assert.equal(manageBtns.length, 1, 'Local Android must keep Manage button');
      assert.equal(textOf(manageBtns[0]), 'Manage');
      manageBtns[0].props.onClick({ stopPropagation() {} });
      assert.equal(res.getLocalOpened(), 1, 'Local Android Manage must invoke __agOpenAiModelsModal');
      assert.ok(textOf(res.tree).includes('+ Configure API Key models...'), 'Local Android empty CTA intact');
    }

    // B6: Local Android + Cloud Remote non-regression
    {
      const res = renderSpd({ groups: googleOnly, isRemoteControl: false, isCloudRemote: true, hasLocalAi: true });
      const badges = collectNodes(res.tree, (n) => n.props && n.props['data-testid'] === 'byok-cloud-disabled-badge');
      assert.equal(badges.length, 1, 'Cloud Remote badge intact');
      const notes = collectNodes(res.tree, (n) => n.props && n.props['data-testid'] === 'byok-cloud-disabled-note');
      assert.equal(notes.length, 1, 'Cloud Remote note intact');
    }
  }

  // -------------------------------------------------------------------------
  // C. transport.js Remote BYOK bridge helpers, token gating, callbacks & auto-refresh
  // -------------------------------------------------------------------------
  {
    let refreshCount = 0;
    let lastEnableCall = null;
    let lastDisableCall = null;
    let lastSavePrefsCall = null;

    const stateObj = {
      ok: true,
      enabled: false,
      active: false,
      busy: false,
      mode: 'loopback',
      autoSync: false,
      lanHostOverride: '',
      detectedLanIps: ['192.168.1.42', '100.88.1.5'],
      activeUrl: '',
      modelCount: 3,
      hasAndroidProfiles: true,
      status: 'idle',
      message: '',
      boqBlocked: false
    };

    const bridge = {
      getRemoteByokState(tok) {
        assert.equal(tok, 'secret-remote-tok');
        return JSON.stringify(stateObj);
      },
      saveRemoteByokPrefs(tok, json) {
        assert.equal(tok, 'secret-remote-tok');
        const p = JSON.parse(json);
        lastSavePrefsCall = p;
        Object.assign(stateObj, p);
        return JSON.stringify(stateObj);
      },
      enableRemoteByokAsync(tok, optionsJson, reqId) {
        assert.equal(tok, 'secret-remote-tok');
        lastEnableCall = { options: JSON.parse(optionsJson), reqId };
      },
      disableRemoteByokAsync(tok, reqId) {
        assert.equal(tok, 'secret-remote-tok');
        lastDisableCall = { reqId };
      }
    };

    const sandbox = {
      window: null,
      __APP_CONFIG__: { isRemoteControl: false }, // skip WS install in standalone transport test
      __AG_REMOTE_BRIDGE_TOKEN__: 'secret-remote-tok',
      AgyRemoteBridge: bridge,
      __agUserStatusRefresh: () => { refreshCount++; },
      setTimeout,
      clearTimeout,
      Date,
      JSON,
      Object,
      Array,
      Promise,
      Number,
      String,
      Boolean,
      isFinite,
      Math,
      console
    };
    sandbox.window = sandbox;

    const api = vm.runInNewContext(
      `(function(){\n${transportSrc}\nreturn { isRemoteByokSupported, getRemoteByokState, saveRemoteByokPrefs, enableRemoteByok, disableRemoteByok, onRemoteByokStateChange };\n})()`,
      sandbox,
      { filename: 'transport.js' }
    );

    assert.equal(api.isRemoteByokSupported(), true);
    const initial = api.getRemoteByokState();
    assert.equal(initial.active, false);
    assert.equal(initial.modelCount, 3);
    assert.deepEqual(Array.from(initial.detectedLanIps), ['192.168.1.42', '100.88.1.5']);
    assert.equal(refreshCount, 0, 'Initial state read must not spuriously refresh UserStatus');

    const observed = [];
    const unsub = api.onRemoteByokStateChange((st) => observed.push(st));

    const saved = api.saveRemoteByokPrefs({ mode: 'lan', autoSync: true, lanHostOverride: ' 100.88.1.5 ' });
    assert.deepEqual(JSON.parse(JSON.stringify(lastSavePrefsCall)), { mode: 'lan', autoSync: true, lanHostOverride: '100.88.1.5' });
    assert.equal(saved.mode, 'lan');
    assert.equal(saved.autoSync, true);
    assert.equal(refreshCount, 0, 'Saving prefs must not trigger UserStatus refresh');

    // Enable async -> live syncing push -> final active result -> triggers UserStatus refresh ONCE
    const enPromise = api.enableRemoteByok({ mode: 'loopback', autoSync: false, lanHostOverride: '' });
    assert.ok(lastEnableCall && lastEnableCall.reqId.startsWith('rc-byok-en-'));
    sandbox.__onAgRemoteByokStateChanged({ ...stateObj, busy: true, status: 'syncing', message: 'Deploying loopback bridge...' });
    assert.equal(refreshCount, 0, 'Intermediate syncing state must not trigger refresh');

    const activeState = {
      ...stateObj,
      ok: true,
      enabled: true,
      active: true,
      busy: false,
      mode: 'loopback',
      activeUrl: 'http://127.0.0.1:45169/cloudcode',
      status: 'active',
      message: 'Active via Desktop Loopback'
    };
    sandbox.__onAgRemoteByokStateChanged(activeState);
    assert.equal(refreshCount, 1, 'Transition to active=true must automatically call __agUserStatusRefresh');

    sandbox.__onAgRemoteByokResult(lastEnableCall.reqId, JSON.stringify(activeState));
    const enRes = await enPromise;
    assert.equal(enRes.active, true);
    assert.equal(refreshCount, 1, 'Immediate duplicate active result within 350ms must not double-refresh');

    // Disable async -> transition active=true -> active=false -> MUST call __agUserStatusRefresh immediately
    const disPromise = api.disableRemoteByok();
    assert.ok(lastDisableCall && lastDisableCall.reqId.startsWith('rc-byok-dis-'));
    sandbox.__onAgRemoteByokResult(lastDisableCall.reqId, {
      ...stateObj,
      ok: true,
      enabled: false,
      active: false,
      busy: false,
      activeUrl: '',
      status: 'idle',
      message: 'Restored default Google CloudCode URL'
    });
    const disRes = await disPromise;
    assert.equal(disRes.active, false);
    assert.equal(refreshCount, 2, 'Disabling from active must immediately call __agUserStatusRefresh');

    unsub();
    const countBeforeUnsub = observed.length;
    sandbox.__onAgRemoteByokStateChanged({ ...stateObj, active: false });
    assert.equal(observed.length, countBeforeUnsub, 'Unsubscribed listener must not fire');

    // Verify __AGY_REMOTE_BRIDGE_TOKEN__ fallback compatibility & older APK guard
    const legacySandbox = {
      window: null,
      __APP_CONFIG__: { isRemoteControl: false },
      __AGY_REMOTE_BRIDGE_TOKEN__: 'alt-tok',
      AgyRemoteBridge: { getWorkspaceState: () => '{}' }, // older APK without BYOK methods
      setTimeout, clearTimeout, Date, JSON, Object, Array, Promise, Number, String, Boolean, isFinite, Math, console
    };
    legacySandbox.window = legacySandbox;
    const legacyApi = vm.runInNewContext(
      `(function(){\n${transportSrc}\nreturn { isRemoteByokSupported, getRemoteByokState, enableRemoteByok, disableRemoteByok };\n})()`,
      legacySandbox
    );
    assert.equal(legacyApi.isRemoteByokSupported(), false, 'Older APK without BYOK methods must report unsupported');
    assert.equal(legacyApi.getRemoteByokState().status, 'unavailable');
    assert.equal((await legacyApi.enableRemoteByok({})).ok, false);
    assert.equal((await legacyApi.disableRemoteByok()).ok, false);
  }

  // -------------------------------------------------------------------------
  // D. Full bundled remote_desktop.js UI: modal, switcher badge, modes, IP chips,
  //    Boq-blocked fallback + copy, URL masking, XSS safety, Local non-regression
  // -------------------------------------------------------------------------
  {
    const doc = createMiniDom();
    const topTrigger = doc.createElement('button');
    topTrigger.setAttribute('data-testid', 'instance-selector-trigger');
    doc.body.appendChild(topTrigger);

    const navItem = doc.createElement('button');
    navItem.setAttribute('data-testid', 'settings-nav-item-Remote');
    doc.body.appendChild(navItem);

    let copiedClipboardText = '';
    let pendingEnableReqId = '';
    let pendingDisableReqId = '';
    let lastEnableOptions = null;
    let lastSavedPrefs = null;
    let userStatusRefreshCalls = 0;

    let bridgeState = {
      ok: true,
      enabled: false,
      active: false,
      busy: false,
      mode: 'loopback',
      autoSync: false,
      lanHostOverride: '',
      detectedLanIps: ['192.168.1.42', '100.88.1.5', '<img src=x onerror=alert(1)>'],
      activeUrl: '',
      modelCount: 2,
      hasAndroidProfiles: true,
      status: 'idle',
      message: '',
      boqBlocked: false
    };

    const sandbox = {
      window: null,
      document: doc,
      navigator: {
        clipboard: {
          writeText(txt) {
            copiedClipboardText = txt;
            return Promise.resolve();
          }
        }
      },
      localStorage: { getItem: () => null, setItem: () => {}, removeItem: () => {} },
      URL,
      MutationObserver: function () { this.observe = () => {}; this.disconnect = () => {}; },
      __APP_CONFIG__: { isRemoteControl: true },
      __AG_REMOTE_TARGET__: { uuid: 'desk-12345678', name: 'Workstation <script>x</script>', sessionId: 's1' },
      __AG_REMOTE_BRIDGE_TOKEN__: 'tok-remote-ui',
      __agUserStatusRefresh: () => { userStatusRefreshCalls++; },
      AgyRemoteBridge: {
        getWorkspaceState: (tok) => {
          assert.equal(tok, 'tok-remote-ui');
          return JSON.stringify({ ok: true, activeWorkspace: 'desktop', connected: true, uuid: 'desk-12345678', name: 'Workstation <script>x</script>' });
        },
        getRemoteConfig: () => JSON.stringify({ ok: true, lastUuid: 'desk-12345678', desktops: [] }),
        fetchRemoteInstancesAsync: (tok, reqId) => {
          setTimeout(() => {
            sandbox.__onAgRemoteInstancesResult(reqId, { ok: true, instances: [{ uuid: 'desk-12345678', name: 'Workstation', status: 'online' }] });
          }, 0);
        },
        getRemoteByokState: (tok) => {
          assert.equal(tok, 'tok-remote-ui');
          return JSON.stringify(bridgeState);
        },
        saveRemoteByokPrefs: (tok, json) => {
          assert.equal(tok, 'tok-remote-ui');
          lastSavedPrefs = JSON.parse(json);
          bridgeState = { ...bridgeState, ...lastSavedPrefs };
          return JSON.stringify(bridgeState);
        },
        enableRemoteByokAsync: (tok, optsJson, reqId) => {
          assert.equal(tok, 'tok-remote-ui');
          lastEnableOptions = JSON.parse(optsJson);
          pendingEnableReqId = reqId;
        },
        disableRemoteByokAsync: (tok, reqId) => {
          assert.equal(tok, 'tok-remote-ui');
          pendingDisableReqId = reqId;
        }
      },
      setTimeout, clearTimeout, Date, JSON, Object, Array, Promise, Number, String, Boolean, isFinite, Math, console
    };
    sandbox.window = sandbox;

    vm.runInNewContext(remoteBundle, sandbox, { filename: 'remote_desktop.js' });

    // Security check: mutating BYOK bridge methods must not be exposed on window.__agRemoteDesktop
    assert.equal(typeof sandbox.__agRemoteDesktop.openByokSettings, 'function');
    assert.equal(sandbox.__agRemoteDesktop.enableByok, undefined);
    assert.equal(sandbox.__agRemoteDesktop.disableByok, undefined);
    assert.equal(sandbox.__agRemoteDesktop.saveByokPrefs, undefined);

    // Open straight to BYOK settings
    sandbox.__agRemoteDesktop.openByokSettings();
    const byokSec = doc.querySelector('[data-testid="agy-remote-byok-section"]');
    assert.ok(byokSec, 'openByokSettings must render agy-remote-byok-section');
    assert.ok(doc.querySelector('.agy-remote-byok-card-focus'), 'openByokSettings must apply focus highlight class');
    assert.equal(doc.querySelector('[data-testid="agy-remote-byok-status-pill"]').textContent, 'Off');
    assert.ok(doc.querySelector('[data-testid="agy-remote-byok-mode-desc"]').textContent.includes('127.0.0.1:45169'));
    assert.equal(doc.querySelector('[data-testid="agy-remote-byok-lan-box"]'), null, 'LAN box must be hidden in loopback mode');

    // Wait one tick for scrollIntoView
    await new Promise((r) => setTimeout(r, 10));
    assert.equal(byokSec._scrolledIntoView, true, 'openByokSettings must scroll BYOK section into view');

    // Switch to Direct LAN / Tailscale mode
    doc.querySelector('[data-testid="agy-remote-byok-mode-lan"]').click();
    assert.equal(lastSavedPrefs.mode, 'lan');
    assert.ok(doc.querySelector('[data-testid="agy-remote-byok-mode-desc"]').textContent.includes('Zero files on Desktop'));
    const chips = doc.querySelectorAll('[data-testid="agy-remote-byok-ip-chip"]');
    assert.equal(chips.length, 3, 'All detected LAN IPs rendered as chips');
    // XSS check: malicious chip text is plain textContent, zero non-empty innerHTML
    assert.equal(chips[2].textContent, '<img src=x onerror=alert(1)>');

    // Tap Tailscale IP chip -> fills input & saves prefs
    chips[1].click();
    assert.equal(lastSavedPrefs.lanHostOverride, '100.88.1.5');
    assert.equal(doc.querySelector('[data-testid="agy-remote-byok-lan-input"]').value, '100.88.1.5');

    // Type custom override + change -> must NOT destroy Enable button
    const lanInput = doc.querySelector('[data-testid="agy-remote-byok-lan-input"]');
    const enableBtnBefore = doc.querySelector('[data-testid="agy-remote-byok-enable-btn"]');
    lanInput.value = '127.0.0.1';
    lanInput.dispatchEvent({ type: 'input' });
    lanInput.dispatchEvent({ type: 'change' });
    assert.equal(lastSavedPrefs.lanHostOverride, '127.0.0.1');
    assert.strictEqual(doc.querySelector('[data-testid="agy-remote-byok-enable-btn"]'), enableBtnBefore,
      'LAN input change must not tear down Enable button mid-tap');

    // Invalid lanHostOverride on lanInput change MUST render the error box (not swallow under suppressByokSelfRender)
    const origSavePrefs = sandbox.AgyRemoteBridge.saveRemoteByokPrefs;
    sandbox.AgyRemoteBridge.saveRemoteByokPrefs = (tok, json) => {
      const p = JSON.parse(json);
      if (p.lanHostOverride && p.lanHostOverride.includes('://')) {
        return JSON.stringify({ ...bridgeState, ok: false, status: 'error', message: 'Invalid host/IP override (no URL scheme allowed).' });
      }
      return origSavePrefs(tok, json);
    };
    lanInput.value = 'http://192.168.1.5';
    lanInput.dispatchEvent({ type: 'input' });
    lanInput.dispatchEvent({ type: 'change' });
    const lanErrBox = doc.querySelector('[data-testid="agy-remote-byok-error"]');
    assert.ok(lanErrBox, 'Invalid lanHostOverride must render error box');
    assert.ok(lanErrBox.textContent.includes('Invalid host/IP override'), 'Error box must display validation message');
    // Entering a valid host clears the error box cleanly
    const lanInputAfterErr = doc.querySelector('[data-testid="agy-remote-byok-lan-input"]');
    lanInputAfterErr.value = '127.0.0.1';
    lanInputAfterErr.dispatchEvent({ type: 'input' });
    lanInputAfterErr.dispatchEvent({ type: 'change' });
    assert.equal(doc.querySelector('[data-testid="agy-remote-byok-error"]'), null,
      'Valid lanHostOverride after error must clear error box');
    sandbox.AgyRemoteBridge.saveRemoteByokPrefs = origSavePrefs;
    const enableBtnAfterErr = doc.querySelector('[data-testid="agy-remote-byok-enable-btn"]');

    // Toggle Auto-enable
    const autoCb = doc.querySelector('[data-testid="agy-remote-byok-autosync"]');
    autoCb.checked = true;
    autoCb.dispatchEvent({ type: 'change' });
    assert.equal(lastSavedPrefs.autoSync, true);

    // Click Enable on Desktop -> Syncing... -> Active with LAN token URL (masked in DOM!) + Switcher badge!
    enableBtnAfterErr.click();
    assert.deepEqual(JSON.parse(JSON.stringify(lastEnableOptions)), { mode: 'lan', autoSync: true, lanHostOverride: '127.0.0.1' });
    assert.equal(doc.querySelector('[data-testid="agy-remote-byok-status-pill"]').textContent, 'Syncing...');

    const secretLanToken = 'deadbeef0123456789abcdef0123456789abcdef0123456789abcdef01234567';
    bridgeState = {
      ...bridgeState,
      ok: true,
      enabled: true,
      active: true,
      busy: false,
      activeUrl: 'http://192.168.1.42:45168/cloudcode/' + secretLanToken,
      status: 'active',
      message: 'Synced <script>alert(1)</script> cleanly'
    };
    sandbox.__onAgRemoteByokResult(pendingEnableReqId, bridgeState);
    await new Promise((r) => setTimeout(r, 10));

    assert.equal(doc.querySelector('[data-testid="agy-remote-byok-status-pill"]').textContent, 'Active · 2 models');
    assert.equal(doc.querySelector('[data-testid="agy-remote-byok-enable-btn"]').textContent, 'Re-sync Keys');
    assert.equal(doc.querySelector('[data-testid="agy-remote-byok-disable-btn"]').disabled, false);
    const activeUrlText = doc.querySelector('[data-testid="agy-remote-byok-active-url"]').textContent;
    assert.ok(!activeUrlText.includes(secretLanToken), 'Secret LAN path token must be masked in DOM');
    assert.ok(activeUrlText.includes('http://192.168.1.42:45168/cloudcode/•••'));
    assert.equal(userStatusRefreshCalls, 1, 'Activating BYOK must refresh UserStatus');

    // Verify switcher top-bar & nav BYOK badges appear!
    assert.ok(topTrigger.querySelector('[data-agy-remote-byok-badge="1"]'), 'Top-bar switcher must show BYOK badge when active');
    assert.ok(navItem.querySelector('[data-agy-remote-nav-byok="1"]'), 'Remote settings nav must show BYOK badge when active');

    // Click Disable -> resets to Off and removes BYOK badges
    doc.querySelector('[data-testid="agy-remote-byok-disable-btn"]').click();
    assert.ok(pendingDisableReqId.startsWith('rc-byok-dis-'));
    bridgeState = { ...bridgeState, enabled: false, active: false, busy: false, activeUrl: '', status: 'idle', message: '' };
    sandbox.__onAgRemoteByokResult(pendingDisableReqId, bridgeState);
    await new Promise((r) => setTimeout(r, 10));

    assert.equal(doc.querySelector('[data-testid="agy-remote-byok-status-pill"]').textContent, 'Off');
    assert.equal(topTrigger.querySelector('[data-agy-remote-byok-badge="1"]'), null, 'Top-bar BYOK badge must clear on disable');
    assert.equal(navItem.querySelector('[data-agy-remote-nav-byok="1"]'), null, 'Nav BYOK badge must clear on disable');
    assert.equal(userStatusRefreshCalls, 2, 'Disabling BYOK must refresh UserStatus');

    // Test Boq-blocked fallback + 1-tap copy command
    bridgeState = {
      ...bridgeState,
      ok: false,
      active: false,
      boqBlocked: true,
      status: 'error',
      message: 'PERMISSION_DENIED from Google Relay'
    };
    sandbox.__onAgRemoteByokStateChanged(bridgeState);
    assert.equal(doc.querySelector('[data-testid="agy-remote-byok-status-pill"]').textContent, 'Error');
    const boqFallback = doc.querySelector('[data-testid="agy-remote-byok-boq-fallback"]');
    assert.ok(boqFallback, 'Boq-blocked state must show fallback box');
    const cmdText = doc.querySelector('[data-testid="agy-remote-byok-boq-cmd"]').textContent;
    assert.equal(cmdText, 'CLOUD_CODE_URL=http://127.0.0.1:45169/cloudcode antigravity');
    doc.querySelector('[data-testid="agy-remote-byok-copy-cmd"]').click();
    await new Promise((r) => setTimeout(r, 10));
    assert.equal(copiedClipboardText, 'CLOUD_CODE_URL=http://127.0.0.1:45169/cloudcode antigravity');
    assert.equal(doc.querySelector('[data-testid="agy-remote-byok-copy-cmd"]').textContent, 'Copied!');

    // Test 0 Android profiles warning notice + disabled Enable button
    bridgeState = {
      ...bridgeState,
      ok: true,
      boqBlocked: false,
      status: 'idle',
      hasAndroidProfiles: false,
      modelCount: 0,
      message: ''
    };
    sandbox.__onAgRemoteByokStateChanged(bridgeState);
    assert.ok(doc.querySelector('[data-testid="agy-remote-byok-no-profiles"]'), 'Zero Android profiles must show setup hint');
    assert.equal(doc.querySelector('[data-testid="agy-remote-byok-enable-btn"]').disabled, true);

    sandbox.__agRemoteDesktop.closeModal();
  }

  // -------------------------------------------------------------------------
  // E. Local Android modal non-regression: openModal(false) hides Remote BYOK section
  // -------------------------------------------------------------------------
  {
    const doc = createMiniDom();
    const sandbox = {
      window: null,
      document: doc,
      localStorage: { getItem: () => null, setItem: () => {}, removeItem: () => {} },
      URL,
      MutationObserver: function () { this.observe = () => {}; this.disconnect = () => {}; },
      __APP_CONFIG__: { isRemoteControl: false },
      __AG_NATIVE_BRIDGE_TOKEN__: 'tok-local',
      Android: {
        getRemoteWorkspaceState: () => JSON.stringify({ ok: true, activeWorkspace: 'local', connected: false, uuid: '', name: '' }),
        getRemoteConfig: () => JSON.stringify({ ok: true, lastUuid: '', desktops: [] }),
        fetchRemoteInstancesAsync: (tok, reqId) => {
          setTimeout(() => { sandbox.__onAgRemoteInstancesResult(reqId, { ok: true, instances: [] }); }, 0);
        }
      },
      setTimeout, clearTimeout, Date, JSON, Object, Array, Promise, Number, String, Boolean, isFinite, Math, console
    };
    sandbox.window = sandbox;
    vm.runInNewContext(remoteBundle, sandbox, { filename: 'remote_desktop_local.js' });
    sandbox.__agRemoteDesktop.openModal();
    assert.equal(doc.querySelector('[data-testid="agy-remote-byok-section"]'), null,
      'Local Android openModal() must not clutter modal with Remote BYOK section');
    sandbox.__agRemoteDesktop.closeModal();
  }

  // -------------------------------------------------------------------------
  // F. Timeout fallbacks (enableRemoteByok / disableRemoteByok) & single __agUserStatusRefresh
  // -------------------------------------------------------------------------
  {
    const timers = [];
    let refreshCalls = 0;
    const sandbox = {
      window: null,
      __AG_REMOTE_BRIDGE_TOKEN__: 'tok-timeout-test',
      __agUserStatusRefresh: () => { refreshCalls++; },
      AgyRemoteBridge: {
        getRemoteByokState: () => JSON.stringify({ ok: true, enabled: false, active: false, busy: false, mode: 'loopback', status: 'idle', message: '' }),
        enableRemoteByokAsync: () => { /* intentionally never invokes callback */ },
        disableRemoteByokAsync: () => { /* intentionally never invokes callback */ },
      },
      setTimeout: (fn, ms) => { const id = timers.length + 1; timers.push({ id, fn, ms, cleared: false }); return id; },
      clearTimeout: (id) => { const t = timers.find((x) => x.id === id); if (t) t.cleared = true; },
      Date, JSON, Object, Array, Promise, Number, String, Boolean, isFinite, Math, console
    };
    sandbox.window = sandbox;
    vm.runInNewContext(transportSrc + '\nthis.__exports = { enableRemoteByok, disableRemoteByok };', sandbox, { filename: 'transport_timeout.js' });

    // Enable timeout fallback resolves cleanly with error state
    const enPromise = sandbox.__exports.enableRemoteByok({ mode: 'loopback' });
    assert.equal(timers.length, 1);
    assert.equal(timers[0].ms, 45000);
    timers[0].fn();
    const enRes = await enPromise;
    assert.equal(enRes.ok, false);
    assert.ok(enRes.message.includes('Timed out enabling'));

    // Disable timeout fallback resolves cleanly with error state
    const disPromise = sandbox.__exports.disableRemoteByok();
    assert.equal(timers.length, 2);
    assert.equal(timers[1].ms, 20000);
    timers[1].fn();
    const disRes = await disPromise;
    assert.equal(disRes.ok, false);
    assert.ok(disRes.message.includes('Timed out disabling'));

    // Back-to-back __onAgRemoteByokStateChanged(state, true) + __onAgRemoteByokResult(reqId, state) fires refresh ONCE
    const activeState = { ok: true, enabled: true, active: true, busy: false, mode: 'loopback', activeUrl: 'http://127.0.0.1:45169/cloudcode', modelCount: 2, status: 'active', message: 'Active' };
    sandbox.__onAgRemoteByokStateChanged(activeState, true);
    sandbox.__onAgRemoteByokResult('req-dedup', activeState);
    assert.equal(refreshCalls, 1, 'StateChanged(forceRefresh=true) + Result back-to-back must trigger __agUserStatusRefresh exactly once');
  }

  console.log('test_remote_byok: ALL CHECKS PASSED');
}

run().catch((err) => {
  console.error(err);
  process.exit(1);
});
NODE_EOF
fi
