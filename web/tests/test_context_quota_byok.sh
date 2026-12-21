#!/usr/bin/env bash
# Automated verification for:
# 1. Item 3: Context & Quota Indicator (patch_main.py + context_indicator bundle + BYOK usageMetadata)
# 2. Item 1 Opsional: Cloud Remote BYOK filtering (BACKEND_TYPE_REMOTE_AICODE=2/remote-agent)
# 3. Item 1 Opsi 1: agy-byok-bundle-v1 PBKDF2-SHA256 + AES-256-GCM export/import, Node crypto interop,
#    strict schema validation, and zero localStorage secret leakage.
set -euo pipefail

WEB_DIR="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
REPO_ROOT="${2:-$(cd "$WEB_DIR/.." && pwd)}"

[ -f "$WEB_DIR/generated/main.js" ] || { echo "test_context_quota_byok: generated/main.js missing" >&2; exit 1; }
[ -f "$WEB_DIR/generated/patches/context_indicator.js" ] || { echo "test_context_quota_byok: generated/patches/context_indicator.js missing" >&2; exit 1; }
[ -f "$WEB_DIR/generated/patches/ai_models_menu.js" ] || { echo "test_context_quota_byok: generated/patches/ai_models_menu.js missing" >&2; exit 1; }

# 1. Verify index.html and src.manifest load context_indicator.js after media_zoom.js
grep -Fq 'src="./generated/patches/context_indicator.js"' "$WEB_DIR/index.html" || {
    echo "context_indicator.js missing from web/index.html" >&2; exit 1; }
grep -Fq 'bundle iife patches/context_indicator.js' "$WEB_DIR/src.manifest" || {
    echo "context_indicator.js missing from web/src.manifest" >&2; exit 1; }

# 2. Verify fail-closed markers in patched generated/main.js
grep -Fq '__agContextIndicatorPatch' "$WEB_DIR/generated/main.js" || {
    echo "__agContextIndicatorPatch missing from generated/main.js" >&2; exit 1; }
grep -Fq '__agCloudRemoteByokFilterPatch' "$WEB_DIR/generated/main.js" || {
    echo "__agCloudRemoteByokFilterPatch missing from generated/main.js" >&2; exit 1; }
grep -Fq 'Local / Desktop only' "$WEB_DIR/generated/main.js" || {
    echo "'Local / Desktop only' label missing from generated/main.js" >&2; exit 1; }
grep -Fq '(_isLoc()?12E4:2E4)' "$WEB_DIR/generated/main.js" || {
    echo "Local HF 120s stream stall watchdog widening missing from generated/main.js" >&2; exit 1; }
grep -Fq '"local-hf-section-header"' "$WEB_DIR/generated/main.js" || {
    echo "Local HF Model Picker section missing from generated/main.js" >&2; exit 1; }
grep -Fq '_isLocalHf?"Local HF":"Custom API Key"' "$WEB_DIR/generated/main.js" || {
    echo "Local HF badge in context indicator missing from generated/main.js" >&2; exit 1; }

# 3. Verify Java BYOK usageMetadata enhancements (when repo app/ is accessible)
if [ -f "$REPO_ROOT/app/src/main/java/com/agy/ai/GeminiWireTranslator.java" ]; then
    grep -Fq 'cachedContentTokenCount' "$REPO_ROOT/app/src/main/java/com/agy/ai/GeminiWireTranslator.java" || {
        echo "cachedContentTokenCount missing in GeminiWireTranslator.java" >&2; exit 1; }
    grep -Fq 'cache_read_input_tokens' "$REPO_ROOT/app/src/main/java/com/agy/ai/GeminiWireTranslator.java" || {
        echo "Anthropic cache_read_input_tokens handling missing in GeminiWireTranslator.java" >&2; exit 1; }
    grep -Fq 'flushPendingOpenAiToolCalls(tcIds, tcNames, tcArgs, tcOverflowed, gFinish, usage, clientOut, metrics)' "$REPO_ROOT/app/src/main/java/com/agy/ai/GeminiWireTranslator.java" || {
        echo "OpenAI tool-call usage forwarding missing in GeminiWireTranslator.java" >&2; exit 1; }
    grep -Fq 'int approxPromptTokens = ' "$REPO_ROOT/app/src/main/java/com/agy/ai/CloudCodeHybridProxy.java" && \
    grep -Fq 'approxPromptTokens);' "$REPO_ROOT/app/src/main/java/com/agy/ai/CloudCodeHybridProxy.java" || {
        echo "approxPromptTokens forwarding missing in CloudCodeHybridProxy.java" >&2; exit 1; }
fi

# 4. Fail-closed patch_main.py check for our new Context/Quota & Cloud Remote anchors
if command -v python3 >/dev/null 2>&1; then
    TMP_DIR="${TMPDIR:-${HOME:-.}/.tmp}"
    mkdir -p "$TMP_DIR"
    FAIL_TMP="$(mktemp -d "$TMP_DIR/agy-ctx-fail.XXXXXX")"
    trap 'rm -rf "$FAIL_TMP"' EXIT
    PYTHONDONTWRITEBYTECODE=1 python3 -B - "$WEB_DIR/main.js" "$WEB_DIR/patch_main.py" "$FAIL_TMP" <<'PYEOF'
import os, subprocess, sys, hashlib
src_path, patcher_path, tmp_dir = sys.argv[1], sys.argv[2], sys.argv[3]
with open(src_path, "r", encoding="utf-8", newline="") as f:
    raw = f.read()

cases = [
    ("ctx_jyd", "/*__agContextIndicatorPatch*/", "/*BROKEN_MARKER*/"),
    ("ctx_ehd", "contextUsageIndicator:xcb?H.createElement(P8d,{conversationId:d,currentModelConfig:Ba}):void 0,",
                "contextUsageIndicator:xcb?H.createElement(P8d_BROKEN,{conversationId:d,currentModelConfig:Ba}):void 0,"),
    ("cloud_mdd", "/*__agCloudRemoteByokFilterPatch*/", "/*BROKEN_MARKER*/"),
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

# 5. Deep behavioral tests via Node.js (Context Indicator touch/Back, Cloud Remote logic,
#    and agy-byok-bundle-v1 WebCrypto <-> node:crypto interop + schema validation + zero localStorage leaks)
if command -v node >/dev/null 2>&1; then
    node - "$WEB_DIR" <<'NODE_EOF'
'use strict';

const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const assert = require('node:assert/strict');
const nodeCrypto = require('node:crypto');

const webDir = process.argv[2];

async function run() {
  // -------------------------------------------------------------------------
  // A. Context & Quota Indicator bundle runtime test (styles, IME tap guard, Android Back)
  // -------------------------------------------------------------------------
  {
    const ctxBundle = fs.readFileSync(path.join(webDir, 'generated/patches/context_indicator.js'), 'utf8');
    const listeners = {};
    let appendedStyle = null;
    let backDispatchedKey = null;
    let prevBackCalls = 0;
    let inputBlurred = false;
    let buttonClicks = 0;
    let popoverOpen = false;

    const editableInput = {
      tagName: 'DIV',
      isContentEditable: true,
      blur() { inputBlurred = true; doc.activeElement = null; }
    };

    const indicatorBtn = {
      tagName: 'BUTTON',
      disabled: false,
      isConnected: true,
      getAttribute(k) {
        if (k === 'data-testid') return 'context-usage-indicator';
        if (k === 'aria-expanded') return popoverOpen ? 'true' : 'false';
        return null;
      },
      hasAttribute() { return popoverOpen; },
      closest(sel) {
        return sel.includes('context-usage-indicator') ? indicatorBtn : null;
      },
      click() {
        buttonClicks++;
        popoverOpen = !popoverOpen;
      }
    };

    const doc = {
      activeElement: editableInput,
      documentElement: {
        getAttribute(k) { return k === 'data-agy-kb-open' ? 'true' : null; },
        appendChild(el) { appendedStyle = el; }
      },
      head: {
        appendChild(el) { appendedStyle = el; }
      },
      getElementById(id) { return appendedStyle && appendedStyle.id === id ? appendedStyle : null; },
      createElement(tag) {
        const attrs = {};
        return {
          tagName: tag.toUpperCase(),
          id: '',
          textContent: '',
          setAttribute(k, v) { attrs[k] = v; },
          getAttribute(k) { return attrs[k]; }
        };
      },
      addEventListener(type, fn) {
        listeners[type] = listeners[type] || [];
        listeners[type].push(fn);
      },
      querySelector(sel) {
        if (popoverOpen && (sel.includes('context-usage-panel') || sel.includes('data-popover-popup'))) {
          return { id: 'mock-popover' };
        }
        return null;
      },
      dispatchEvent(ev) {
        backDispatchedKey = ev.key;
        popoverOpen = false;
        return true;
      }
    };

    let fakeNow = 1000;
    let nextTimerId = 1;
    const fakeTimers = new Map();
    function fakeSetTimeout(fn, ms) {
      const id = nextTimerId++;
      fakeTimers.set(id, { fn, at: fakeNow + Math.max(0, Number(ms) || 0) });
      return id;
    }
    function fakeClearTimeout(id) {
      fakeTimers.delete(id);
    }
    function advanceClock(ms) {
      const target = fakeNow + ms;
      while (true) {
        let nextId = null;
        let nextAt = Infinity;
        for (const [id, entry] of fakeTimers.entries()) {
          if (entry.at <= target && entry.at < nextAt) {
            nextAt = entry.at;
            nextId = id;
          }
        }
        if (nextId === null) break;
        const entry = fakeTimers.get(nextId);
        fakeTimers.delete(nextId);
        fakeNow = entry.at;
        entry.fn();
      }
      fakeNow = target;
    }
    const FakeDate = Object.assign(function (...args) {
      return args.length ? new Date(...args) : new Date(fakeNow);
    }, { now: () => fakeNow });

    const sandbox = {
      window: null,
      document: doc,
      KeyboardEvent: function (type, init) { this.type = type; Object.assign(this, init); },
      setTimeout: fakeSetTimeout,
      clearTimeout: fakeClearTimeout,
      Date: FakeDate,
      console
    };
    sandbox.window = sandbox;
    sandbox.__agHandleAndroidBack = function () { prevBackCalls++; return false; };

    vm.runInNewContext(ctxBundle, sandbox, { filename: 'context_indicator.js' });

    assert.equal(sandbox.__agContextIndicator.__installed, true, 'context_indicator must install');
    assert.ok(appendedStyle && appendedStyle.textContent.includes('min(320px, calc(100vw - 16px))'),
      'viewport clamping CSS must be injected');
    assert.ok(!appendedStyle.textContent.includes(':has('),
      'context_indicator CSS must avoid :has() so Chromium <105 never discards selector blocks');
    assert.ok(appendedStyle.textContent.includes('button[data-testid="context-usage-indicator"]'),
      'indicator button visibility CSS must be injected');

    // 1. mousedown while composer editable is focused must preventDefault to avoid IME collapse blur
    let mousedownPrevented = false;
    listeners.mousedown.forEach(fn => fn({
      target: indicatorBtn,
      preventDefault() { mousedownPrevented = true; }
    }));
    assert.equal(mousedownPrevented, true, 'mousedown must preventDefault while editor focused');

    // 2. Touchstart + touchend WITHOUT trusted click (simulating IME viewport shift swallowing tap)
    listeners.touchstart.forEach(fn => fn({
      touches: [{ clientX: 300, clientY: 500 }],
      target: indicatorBtn
    }));
    listeners.touchend.forEach(fn => fn({
      changedTouches: [{ clientX: 301, clientY: 501 }]
    }));
    advanceClock(120);
    assert.equal(inputBlurred, true, 'editable input must blur on tap');
    assert.equal(buttonClicks, 1, 'synthetic fallback click must open popover when IME ate tap');
    assert.equal(popoverOpen, true, 'popover must be open');

    // 3. Hardware Back must dismiss open Base UI popover via Escape
    const handled = sandbox.__agHandleAndroidBack();
    assert.equal(handled, true, 'Android Back must consume open popover');
    assert.equal(backDispatchedKey, 'Escape', 'Android Back must dispatch Escape');
    assert.equal(popoverOpen, false, 'popover must close on Back');
    assert.equal(prevBackCalls, 0, 'chained back handler not called when popover consumed Back');

    // 4. When popover is closed, Back falls through to previous handler
    sandbox.__agHandleAndroidBack();
    assert.equal(prevBackCalls, 1, 'Back must chain to previous handler when popover closed');

    // 5. Normal tap where trusted click fires must NOT double-toggle with a duplicate synthetic click
    inputBlurred = false;
    doc.activeElement = editableInput;
    const clicksBeforeNormal = buttonClicks;
    listeners.touchstart.forEach(fn => fn({
      touches: [{ clientX: 300, clientY: 500 }],
      target: indicatorBtn
    }));
    listeners.touchend.forEach(fn => fn({
      changedTouches: [{ clientX: 300, clientY: 500 }]
    }));
    listeners.click.forEach(fn => fn({
      target: indicatorBtn,
      isTrusted: true,
      preventDefault() {},
      stopPropagation() {}
    }));
    advanceClock(120);
    assert.equal(buttonClicks, clicksBeforeNormal, 'trusted click must not trigger duplicate synthetic click');
    assert.equal(inputBlurred, true, 'trusted click must blur active editable composer');
  }

  // -------------------------------------------------------------------------
  // B. Cloud Remote BYOK filter scope matrix verification
  // -------------------------------------------------------------------------
  {
    const mainJs = fs.readFileSync(path.join(webDir, 'generated/main.js'), 'utf8');
    // Verify exact expression exists in generated/main.js
    const expr = '_agIsCloudRemote=q===void 0&&(r==="remote-agent"||(_agCidRes!==void 0?(_agBt===2||_agBt===3):_agDraftCloud))';
    const exprV242 = '_agIsCloudRemote=q===void 0&&(r==="remote-agent"||_agBt===2||_agBt===3)';
    assert.ok(mainJs.includes(exprV242) || mainJs.includes(expr), 'Exact _agIsCloudRemote predicate must exist in generated/main.js');
    assert.ok(mainJs.includes('_agPms=Md()?.core.projectManagementService,') || mainJs.includes('_agPms=Ld()?.core.projectManagementService,'),
      'ice/ERd must read projectManagementService via null-safe Md/Ld()?.core.projectManagementService');
    assert.ok(!mainJs.includes('_agPms=qo(),'),
      'ERd must not call throwing qo() outside CoreProvider');
    const byokPredSrc = '_agIsByokOpt=fa=>!!(fa&&((typeof fa.modelId==="string"&&(fa.modelId.indexOf("agy-byok::")===0||fa.modelId==="gemini-pro-orchestrator-hybrid"))||fa.tagTitle==="Hybrid"||(typeof fa.value==="number"&&fa.value>=2500&&fa.value<=2650)))';
    assert.ok(mainJs.includes(byokPredSrc),
      '_agIsByokOpt in mDd must include synthetic Hybrid Orchestrator (modelId, tagTitle, enum 2650)');
    assert.ok(mainJs.includes('selectOrchestrator:()=>{if(_agOrchOpt&&!(a.isCloudRemote&&(_agOrchOpt.modelId==="gemini-pro-orchestrator-hybrid"||_agOrchOpt.tagTitle==="Hybrid"||_agOrchOpt.value===2650))&&typeof b==="function")'),
      '__agOrchestratorBridge.selectOrchestrator must refuse synthetic Hybrid Orchestrator on Cloud Remote');

    const evalByokOpt = ia => !!(ia && ((typeof ia.modelId === 'string' && (ia.modelId.indexOf('agy-byok::') === 0 || ia.modelId === 'gemini-pro-orchestrator-hybrid')) || ia.tagTitle === 'Hybrid' || (typeof ia.value === 'number' && ia.value >= 2500 && ia.value <= 2650)));
    assert.equal(evalByokOpt({ modelId: 'agy-byok::p1::gpt-4o', value: 2500 }), true);
    assert.equal(evalByokOpt({ modelId: 'gemini-pro-orchestrator-hybrid', tagTitle: 'Hybrid', value: 2650 }), true,
      'synthetic Hybrid Orchestrator must be blocked/auto-switched on Cloud Remote');
    assert.equal(evalByokOpt({ modelId: 'custom-orch', tagTitle: 'Hybrid', value: 99 }), true,
      'Hybrid tagTitle option must be blocked/auto-switched on Cloud Remote');
    assert.equal(evalByokOpt({ modelId: 'gemini-pro-orchestrator', tagTitle: 'Orchestrator', value: 1001 }), false,
      'standard Google Orchestrator must remain allowed on Cloud Remote');
    assert.equal(evalByokOpt({ modelId: 'claude-sonnet-4-5', value: 1026 }), false,
      'standard Google model must remain allowed on Cloud Remote');

    function evalCloudRemote({ q, r, cid, bt, draftBt, draftEnv, draftOk = true, cloudEn = true }) {
      const vZ = (a, b, c = true) => (c ? a === 2 || b?.type === 'cloud' : false);
      const _agDraftCloud = draftOk && (vZ(draftBt, draftEnv, cloudEn) || draftBt === 2 || draftBt === 3);
      return q === undefined && (r === 'remote-agent' || (cid !== undefined ? (bt === 2 || bt === 3) : _agDraftCloud));
    }

    assert.equal(evalCloudRemote({ q: undefined, r: undefined, cid: 'c1', bt: 1 }), false, 'Local Android chat keeps BYOK enabled');
    assert.equal(evalCloudRemote({ q: 'desktop-mac', r: 'desktop-mac', cid: 'c2', bt: 4 }), false, 'Paired Remote Desktop (with q) keeps BYOK enabled');
    assert.equal(evalCloudRemote({ q: undefined, r: undefined, cid: 'c3', bt: 4 }), false, 'Paired Remote Desktop (bt=4) keeps BYOK enabled');
    assert.equal(evalCloudRemote({ q: undefined, r: 'remote-agent', cid: 'c4', bt: 2 }), true, 'Cloud Remote (remote-agent) disables BYOK');
    assert.equal(evalCloudRemote({ q: undefined, r: undefined, cid: 'c5', bt: 2 }), true, 'Cloud Remote (bt=2, no override) disables BYOK');
    assert.equal(evalCloudRemote({ q: undefined, r: undefined, cid: 'c6', bt: 3 }), true, 'Cloud Remote (bt=3) disables BYOK');
    assert.equal(evalCloudRemote({ q: undefined, r: undefined, cid: undefined, draftBt: 2 }), true, 'New Cloud Remote chat disables BYOK');
    assert.equal(evalCloudRemote({ q: undefined, r: undefined, cid: undefined, draftBt: 1, draftEnv: { type: 'cloud' } }), true, 'New chat with cloud env disables BYOK');
    assert.equal(evalCloudRemote({ q: undefined, r: undefined, cid: undefined, draftBt: 1, draftEnv: { type: 'sot' } }), false, 'New local chat keeps BYOK enabled');
    assert.equal(evalCloudRemote({ q: 'desktop-win', r: 'desktop-win', cid: undefined, draftBt: 4 }), false, 'New Paired Remote Desktop chat keeps BYOK enabled');
  }

  // -------------------------------------------------------------------------
  // C. BYOK Profile Bundle (agy-byok-bundle-v1) WebCrypto + Node interop + Security
  // -------------------------------------------------------------------------
  {
    const configSrc = fs.readFileSync(path.join(webDir, 'src/patches/ai_models_menu/config.js'), 'utf8');
    const localStorageMap = new Map();
    const savedBridgeCalls = [];
    const savedBlobs = [];
    let clipboardText = '';

    const mockSandbox = {
      window: null,
      document: {
        querySelectorAll() { return []; }
      },
      localStorage: {
        getItem(k) { return localStorageMap.has(k) ? localStorageMap.get(k) : null; },
        setItem(k, v) { localStorageMap.set(k, String(v)); },
        removeItem(k) { localStorageMap.delete(k); }
      },
      crypto: globalThis.crypto,
      TextEncoder,
      TextDecoder,
      btoa: s => Buffer.from(s, 'binary').toString('base64'),
      atob: s => Buffer.from(s, 'base64').toString('binary'),
      Uint8Array,
      Promise,
      Date,
      JSON,
      Math,
      Number,
      String,
      Boolean,
      Array,
      Object,
      Error,
      RegExp,
      isNaN,
      isFinite,
      setTimeout,
      clearTimeout,
      console,
      __AG_NATIVE_BRIDGE_TOKEN__: 'test-bridge-token',
      Android: {
        getAiConfig() { return '{}'; },
        saveAiConfig(tok, jsonStr) {
          assert.equal(tok, 'test-bridge-token');
          savedBridgeCalls.push(jsonStr);
          return true;
        },
        saveBlob(tok, dataUrl, filename, mime) {
          assert.equal(tok, 'test-bridge-token');
          savedBlobs.push({ dataUrl, filename, mime });
        },
        copyToClipboard(tok, text) {
          assert.equal(tok, 'test-bridge-token');
          clipboardText = text;
          return true;
        },
        readClipboard(tok) {
          assert.equal(tok, 'test-bridge-token');
          return clipboardText;
        }
      }
    };
    mockSandbox.window = mockSandbox;

    // Wrap config.js in a function returning its internal bundle helpers (mirrors IIFE scope without polluting window)
    const harness = `(function(){\n${configSrc}\nreturn {\n` +
      `exportByokBundle, importByokBundle, inspectByokBundleText, validateImportedAiConfig,\n` +
      `mergeImportedProfilesIntoConfig, saveAiConfigToBridge, downloadJsonBundleFile,\n` +
      `copyBundleTextToClipboard, readBundleTextFromClipboard, getDefaultConfig\n};})()`;
    const api = vm.runInNewContext(harness, mockSandbox, { filename: 'ai_models_menu/config.js' });

    // Build realistic multi-profile BYOK config with secrets & custom headers
    const sampleCfg = {
      schemaVersion: 2,
      enabled: true,
      activeProvider: 'multi',
      activeProfileId: 'prof_or_1',
      autoFailover: true,
      failoverCooldownSeconds: 300,
      multiProviderMode: true,
      profiles: [
        {
          id: 'prof_or_1',
          name: 'OpenRouter Main',
          providerId: 'openrouter',
          apiKey: 'sk-or-v1-TOPSECRET-ANDROID-KEY-9876543210',
          baseUrl: 'https://openrouter.ai/api/v1',
          wireProtocol: 'openai',
          customHeaders: { 'X-Custom-Auth': 'bearer-secret-hdr-42' },
          models: [
            {
              modelId: 'anthropic/claude-sonnet-4',
              displayName: 'Claude 4 Sonnet',
              supportsThinking: true,
              enabled: true,
              maxTokens: 200000,
              maxOutputTokens: 64000,
              supportedEfforts: ['none', 'low', 'medium', 'high']
            }
          ],
          enabled: true,
          priority: 0
        },
        {
          id: 'prof_anth_2',
          name: 'Anthropic Backup',
          providerId: 'anthropic',
          apiKey: 'sk-ant-api03-BACKUP-SECRET-KEY-123456',
          baseUrl: 'https://api.anthropic.com/v1',
          wireProtocol: 'anthropic',
          customHeaders: {},
          models: [
            {
              modelId: 'claude-sonnet-4-5-20250929',
              displayName: 'Claude 4.5 Sonnet',
              supportsThinking: true,
              enabled: true,
              maxTokens: 200000,
              maxOutputTokens: 64000
            }
          ],
          enabled: true,
          priority: 1
        }
      ]
    };
    const sampleSlotMap = {
      'agy-byok::prof_or_1::anthropic/claude-sonnet-4::effort=high': 1500,
      'agy-byok::prof_anth_2::claude-sonnet-4-5-20250929': 1501
    };

    // C1. Plaintext export & import round-trip
    const plainBundle = await api.exportByokBundle(sampleCfg, { slotMap: sampleSlotMap });
    assert.equal(plainBundle.format, 'agy-byok-bundle-v1');
    assert.equal(plainBundle.version, 1);
    assert.equal(plainBundle.encrypted, false);
    assert.ok(!Number.isNaN(Date.parse(plainBundle.exportedAt)), 'exportedAt must be valid ISO-8601');
    assert.deepEqual(JSON.parse(JSON.stringify(plainBundle.slotMap)), sampleSlotMap);
    assert.equal(plainBundle.config.profiles.length, 2);

    const plainJson = JSON.stringify(plainBundle);
    const plainInsp = api.inspectByokBundleText(plainJson);
    assert.equal(plainInsp.ok, true);
    assert.equal(plainInsp.encrypted, false);
    assert.equal(plainInsp.profileCount, 2);

    const plainImp = await api.importByokBundle(plainJson, '');
    assert.equal(plainImp.ok, true);
    assert.equal(plainImp.encrypted, false);
    assert.equal(plainImp.profileCount, 2);
    assert.equal(plainImp.config.profiles[0].apiKey, 'sk-or-v1-TOPSECRET-ANDROID-KEY-9876543210');
    assert.equal(plainImp.config.profiles[0].customHeaders['X-Custom-Auth'], 'bearer-secret-hdr-42');
    assert.deepEqual(JSON.parse(JSON.stringify(plainImp.slotMap)), sampleSlotMap);

    // C2. Encrypted export (WebCrypto PBKDF2-SHA256 200k + AES-256-GCM 12B IV)
    const passphrase = 'correct-horse-battery-staple-🔐';
    const encBundle = await api.exportByokBundle(sampleCfg, { passphrase, slotMap: sampleSlotMap });
    assert.equal(encBundle.format, 'agy-byok-bundle-v1');
    assert.equal(encBundle.version, 1);
    assert.equal(encBundle.encrypted, true);
    assert.equal(encBundle.kdf, 'PBKDF2-SHA256');
    assert.equal(encBundle.iterations, 200000);
    assert.equal(encBundle.cipher, 'AES-256-GCM');
    assert.equal(Buffer.from(encBundle.salt, 'base64').length, 16, 'salt must be 16 bytes');
    assert.equal(Buffer.from(encBundle.iv, 'base64').length, 12, 'iv must be 12 bytes');
    assert.ok(Buffer.from(encBundle.ciphertext, 'base64').length > 16, 'ciphertext must include 16B GCM tag');

    const encJson = JSON.stringify(encBundle);
    assert.ok(!encJson.includes('TOPSECRET-ANDROID-KEY'), 'encrypted bundle must never leak API key');
    assert.ok(!encJson.includes('bearer-secret-hdr-42'), 'encrypted bundle must never leak customHeaders');
    assert.ok(!encJson.includes(passphrase), 'encrypted bundle must never include passphrase');

    // C3. Cross-verify WebCrypto -> raw node:crypto decryption (Desktop Companion Proxy interop!)
    {
      const saltBuf = Buffer.from(encBundle.salt, 'base64');
      const ivBuf = Buffer.from(encBundle.iv, 'base64');
      const rawCtTag = Buffer.from(encBundle.ciphertext, 'base64');
      const ctOnly = rawCtTag.subarray(0, rawCtTag.length - 16);
      const authTag = rawCtTag.subarray(rawCtTag.length - 16);
      const derivedKey = nodeCrypto.pbkdf2Sync(Buffer.from(passphrase, 'utf8'), saltBuf, encBundle.iterations, 32, 'sha256');
      const decipher = nodeCrypto.createDecipheriv('aes-256-gcm', derivedKey, ivBuf);
      decipher.setAuthTag(authTag);
      const decryptedStr = Buffer.concat([decipher.update(ctOnly), decipher.final()]).toString('utf8');
      const innerObj = JSON.parse(decryptedStr);
      assert.equal(innerObj.config.profiles[0].apiKey, 'sk-or-v1-TOPSECRET-ANDROID-KEY-9876543210');
      assert.equal(innerObj.config.profiles[1].apiKey, 'sk-ant-api03-BACKUP-SECRET-KEY-123456');
      assert.deepEqual(innerObj.slotMap, sampleSlotMap);
    }

    // C4. Cross-verify raw node:crypto -> WebCrypto importByokBundle decryption (Desktop -> Android!)
    {
      const nodeSalt = nodeCrypto.randomBytes(16);
      const nodeIv = nodeCrypto.randomBytes(12);
      const nodePass = 'desktop-to-android-passphrase-42';
      const nodeKey = nodeCrypto.pbkdf2Sync(Buffer.from(nodePass, 'utf8'), nodeSalt, 200000, 32, 'sha256');
      const cipher = nodeCrypto.createCipheriv('aes-256-gcm', nodeKey, nodeIv);
      const innerBytes = Buffer.from(JSON.stringify({ config: sampleCfg, slotMap: sampleSlotMap }), 'utf8');
      const ct = Buffer.concat([cipher.update(innerBytes), cipher.final()]);
      const tag = cipher.getAuthTag();
      const desktopBundle = {
        format: 'agy-byok-bundle-v1',
        version: 1,
        encrypted: true,
        exportedAt: new Date().toISOString(),
        kdf: 'PBKDF2-SHA256',
        iterations: 200000,
        salt: nodeSalt.toString('base64'),
        cipher: 'AES-256-GCM',
        iv: nodeIv.toString('base64'),
        ciphertext: Buffer.concat([ct, tag]).toString('base64')
      };
      const importedFromDesktop = await api.importByokBundle(JSON.stringify(desktopBundle), nodePass);
      assert.equal(importedFromDesktop.ok, true, 'Android importer must decrypt Desktop node:crypto bundle');
      assert.equal(importedFromDesktop.encrypted, true);
      assert.equal(importedFromDesktop.config.profiles[0].apiKey, 'sk-or-v1-TOPSECRET-ANDROID-KEY-9876543210');
      assert.deepEqual(JSON.parse(JSON.stringify(importedFromDesktop.slotMap)), sampleSlotMap);
    }

    // C4b. Cross-verify Desktop Companion Proxy's published interop test vector (board #33)
    {
      const desktopVectorJson = JSON.stringify({
        format: 'agy-byok-bundle-v1',
        version: 1,
        encrypted: true,
        exportedAt: '2026-12-08T00:00:00.000Z',
        kdf: 'PBKDF2-SHA256',
        iterations: 200000,
        salt: 'AQIDBAUGBwgJCgsMDQ4PEA==',
        cipher: 'AES-256-GCM',
        iv: 'oaKjpKWmp6ipqqus',
        ciphertext: '2RZMHWD3iT1S76NX4aPYUsUYucHSmK0Z3FHxS3oN1vllsjdFoSG+Qh7hUWbSkvhziBungqxOAT0EtyRisHJSeCUuEW435sYv8v7N5DyXL1bjeI3QdK5AU2Q3kC+0hVWfZ2PFiwWVu/L5r0XgcQBFPXWlecxTVCrFhmpx4B+qTQtqRI/pNtBEOK4v0TZLps2RKDRcSKvfYkJMUcJ194+VY6b2pjw1Fqkinf5KVIwjB12BVC4eYbe2By1k2luCRFfBvtFnSrgxaoAPNpAKPFXm4mPRyFIbOCC2brlTs0ZKIZ5z542crzfp5AOcutNlEoq/c5PL5d5wO4+A+qXqrKXAZAoRwnTUGBIEeJFY3M10aAKPcJQK35dX9cOIbNpXqN1eWsLQ1WlE4Xv5hnVphiwVfQYnf2GZKOhLpsj2LF4Y2RW3C+stffJBixm/3ovCgM5WacHkWIxiB6/KH6Z4gZnRvHM6b2J4YHTRpSL0wcJaCM9iVmc='
      });
      const vecRes = await api.importByokBundle(desktopVectorJson, 'antigravity-interop-2026');
      assert.equal(vecRes.ok, true, `Must decrypt Desktop Companion vector: ${vecRes.error || ''}`);
      assert.equal(vecRes.encrypted, true);
      assert.equal(vecRes.config.profiles[0].apiKey, 'sk-interop-demo-key');
      assert.equal(vecRes.slotMap['agy-byok::auto::gpt-4.1'], 1500);
    }

    // C5. WebCrypto round-trip + wrong passphrase + missing passphrase + tampered ciphertext rejection
    const encInsp = api.inspectByokBundleText(encJson);
    assert.equal(encInsp.ok, true);
    assert.equal(encInsp.encrypted, true);

    const missingPassRes = await api.importByokBundle(encJson, '');
    assert.equal(missingPassRes.ok, false);
    assert.equal(missingPassRes.needsPassphrase, true);

    const wrongPassRes = await api.importByokBundle(encJson, 'wrong-passphrase');
    assert.equal(wrongPassRes.ok, false);
    assert.match(wrongPassRes.error, /Wrong passphrase/i);

    const tampered = JSON.parse(encJson);
    const ctMut = Buffer.from(tampered.ciphertext, 'base64');
    ctMut[0] ^= 0xff;
    tampered.ciphertext = ctMut.toString('base64');
    const tamperRes = await api.importByokBundle(JSON.stringify(tampered), passphrase);
    assert.equal(tamperRes.ok, false);

    const okEncImp = await api.importByokBundle(encJson, passphrase);
    assert.equal(okEncImp.ok, true);
    assert.equal(okEncImp.config.profiles[1].name, 'Anthropic Backup');

    // C6. Strict schema validation rejections (incl. PBKDF2 [100k, 2M] bounds & customHeaders RFC 7230/CRLF/hop-by-hop)
    const badInputs = [
      '',
      'not json',
      '[]',
      JSON.stringify({ format: 'wrong-format', version: 1, encrypted: false, config: sampleCfg }),
      JSON.stringify({ format: 'agy-byok-bundle-v1', version: 99, encrypted: false, config: sampleCfg }),
      JSON.stringify({ format: 'agy-byok-bundle-v1', version: 1, encrypted: true, kdf: 'MD5', iterations: 200000, salt: encBundle.salt, cipher: 'AES-256-GCM', iv: encBundle.iv, ciphertext: encBundle.ciphertext }),
      JSON.stringify({ format: 'agy-byok-bundle-v1', version: 1, encrypted: true, kdf: 'PBKDF2-SHA256', iterations: 5, salt: encBundle.salt, cipher: 'AES-256-GCM', iv: encBundle.iv, ciphertext: encBundle.ciphertext }),
      JSON.stringify({ format: 'agy-byok-bundle-v1', version: 1, encrypted: true, kdf: 'PBKDF2-SHA256', iterations: 10000, salt: encBundle.salt, cipher: 'AES-256-GCM', iv: encBundle.iv, ciphertext: encBundle.ciphertext }),
      JSON.stringify({ format: 'agy-byok-bundle-v1', version: 1, encrypted: true, kdf: 'PBKDF2-SHA256', iterations: 99999, salt: encBundle.salt, cipher: 'AES-256-GCM', iv: encBundle.iv, ciphertext: encBundle.ciphertext }),
      JSON.stringify({ format: 'agy-byok-bundle-v1', version: 1, encrypted: true, kdf: 'PBKDF2-SHA256', iterations: 2000001, salt: encBundle.salt, cipher: 'AES-256-GCM', iv: encBundle.iv, ciphertext: encBundle.ciphertext }),
      JSON.stringify({ format: 'agy-byok-bundle-v1', version: 1, encrypted: false, config: { profiles: [] } }),
      JSON.stringify({ format: 'agy-byok-bundle-v1', version: 1, encrypted: false, config: { profiles: [{ providerId: 'openai', baseUrl: 'javascript:alert(1)', apiKey: 'k' }] } }),
      JSON.stringify({ format: 'agy-byok-bundle-v1', version: 1, encrypted: false, config: { profiles: [{ providerId: 'openai', wireProtocol: 'ftp', apiKey: 'k' }] } }),
      JSON.stringify({ format: 'agy-byok-bundle-v1', version: 1, encrypted: false, config: { profiles: [{ providerId: 'openai', apiKey: 'k', customHeaders: { 'Bad Header': 'ok' } }] } }),
      JSON.stringify({ format: 'agy-byok-bundle-v1', version: 1, encrypted: false, config: { profiles: [{ providerId: 'openai', apiKey: 'k', customHeaders: { 'X:Inject': 'ok' } }] } }),
      JSON.stringify({ format: 'agy-byok-bundle-v1', version: 1, encrypted: false, config: { profiles: [{ providerId: 'openai', apiKey: 'k', customHeaders: { 'X-Test': 'val\r\nEvil: 1' } }] } }),
      JSON.stringify({ format: 'agy-byok-bundle-v1', version: 1, encrypted: false, config: { profiles: [{ providerId: 'openai', apiKey: 'k', customHeaders: { 'X-Test': 'val\nEvil: 1' } }] } }),
      JSON.stringify({ format: 'agy-byok-bundle-v1', version: 1, encrypted: false, config: { profiles: [{ providerId: 'openai', apiKey: 'k', customHeaders: { 'X-Test': 'val\x00nul' } }] } }),
      JSON.stringify({ format: 'agy-byok-bundle-v1', version: 1, encrypted: false, config: { profiles: [{ providerId: 'openai', apiKey: 'k', customHeaders: { 'Host': 'evil.example' } }] } }),
      JSON.stringify({ format: 'agy-byok-bundle-v1', version: 1, encrypted: false, config: { profiles: [{ providerId: 'openai', apiKey: 'k', customHeaders: { 'Content-Length': '0' } }] } }),
      JSON.stringify({ format: 'agy-byok-bundle-v1', version: 1, encrypted: false, config: { profiles: [{ providerId: 'openai', apiKey: 'k', customHeaders: { 'Transfer-Encoding': 'chunked' } }] } }),
      JSON.stringify({ format: 'agy-byok-bundle-v1', version: 1, encrypted: false, config: sampleCfg, slotMap: { 'agy-byok::x': 9999 } }),
    ];
    for (const bad of badInputs) {
      const r = await api.importByokBundle(bad, passphrase);
      assert.equal(r.ok, false, `Must reject invalid bundle: ${bad.slice(0, 110)}`);
    }

    // C6b. PBKDF2 lower bound 100_000 is accepted (exact boundary check)
    {
      const minSalt = nodeCrypto.randomBytes(16);
      const minIv = nodeCrypto.randomBytes(12);
      const minKey = nodeCrypto.pbkdf2Sync(Buffer.from('bound-pass', 'utf8'), minSalt, 100000, 32, 'sha256');
      const cph = nodeCrypto.createCipheriv('aes-256-gcm', minKey, minIv);
      const ct = Buffer.concat([cph.update(Buffer.from(JSON.stringify({ config: sampleCfg, slotMap: {} }), 'utf8')), cph.final()]);
      const minBundle = {
        format: 'agy-byok-bundle-v1',
        version: 1,
        encrypted: true,
        exportedAt: new Date().toISOString(),
        kdf: 'PBKDF2-SHA256',
        iterations: 100000,
        salt: minSalt.toString('base64'),
        cipher: 'AES-256-GCM',
        iv: minIv.toString('base64'),
        ciphertext: Buffer.concat([ct, cph.getAuthTag()]).toString('base64')
      };
      const minRes = await api.importByokBundle(JSON.stringify(minBundle), 'bound-pass');
      assert.equal(minRes.ok, true, `Must accept PBKDF2 iterations=100000: ${minRes.error || ''}`);
    }

    // C6c. wireProtocol aliases ('gemini', 'google-genai' -> 'genai'; 'messages' -> 'anthropic') normalize cleanly
    {
      const aliasBundle = {
        format: 'agy-byok-bundle-v1',
        version: 1,
        encrypted: false,
        config: {
          profiles: [
            { id: 'p_gem', name: 'Gem Alias', providerId: 'gemini', apiKey: 'AIza-test', baseUrl: 'https://generativelanguage.googleapis.com', wireProtocol: 'gemini', customHeaders: { 'X-Custom-Auth_1.0': 'ok-val' } },
            { id: 'p_ggen', name: 'GoogleGenAI Alias', providerId: 'gemini', apiKey: 'AIza-test2', baseUrl: 'https://generativelanguage.googleapis.com', wireProtocol: 'google-genai' },
            { id: 'p_msg', name: 'Messages Alias', providerId: 'anthropic', apiKey: 'sk-ant-test', baseUrl: 'https://api.anthropic.com/v1', wireProtocol: 'messages' },
          ]
        }
      };
      const aliasRes = await api.importByokBundle(JSON.stringify(aliasBundle), '');
      assert.equal(aliasRes.ok, true, `Must accept wireProtocol aliases: ${aliasRes.error || ''}`);
      assert.equal(aliasRes.config.profiles[0].wireProtocol, 'genai');
      assert.equal(aliasRes.config.profiles[1].wireProtocol, 'genai');
      assert.equal(aliasRes.config.profiles[2].wireProtocol, 'anthropic');
    }

    // C6d. Modal transfer passphrase reset on disabled-mode toggle & after successful Download/Copy
    {
      const aiBundleSrc = fs.readFileSync(path.join(webDir, 'generated/patches/ai_models_menu.js'), 'utf8');
      function makeModalEl(tag) {
        const listeners = {};
        const attrs = {};
        const el = {
          tagName: String(tag || 'div').toUpperCase(),
          id: '',
          className: '',
          style: {},
          children: [],
          parentNode: null,
          textContent: '',
          value: '',
          type: '',
          disabled: false,
          set innerHTML(_v) { this.children = []; },
          setAttribute(k, v) { attrs[k] = String(v); },
          getAttribute(k) { return k in attrs ? attrs[k] : null; },
          appendChild(c) { c.parentNode = this; this.children.push(c); return c; },
          removeChild(c) {
            const idx = this.children.indexOf(c);
            if (idx >= 0) this.children.splice(idx, 1);
            c.parentNode = null;
            return c;
          },
          remove() { if (this.parentNode) this.parentNode.removeChild(this); },
          addEventListener(t, fn) {
            listeners[t] = listeners[t] || [];
            listeners[t].push(fn);
          },
          dispatch(t, ev = {}) {
            for (const fn of (listeners[t] || [])) fn(Object.assign({ target: el, preventDefault() {}, stopPropagation() {} }, ev));
          },
          querySelector(sel) {
            for (const c of this.children) {
              if (sel.startsWith('[data-testid="') && c.getAttribute('data-testid') === sel.slice(14, -2)) return c;
              const nested = c.querySelector(sel);
              if (nested) return nested;
            }
            return null;
          },
          querySelectorAll(sel) {
            const out = [];
            const walk = (n) => {
              for (const c of n.children) {
                if (sel.startsWith('[data-testid="') && c.getAttribute('data-testid') === sel.slice(14, -2)) out.push(c);
                walk(c);
              }
            };
            walk(this);
            return out;
          },
        };
        return el;
      }
      const mBody = makeModalEl('body');
      const mHead = makeModalEl('head');
      const mDoc = {
        readyState: 'complete',
        body: mBody,
        head: mHead,
        documentElement: makeModalEl('html'),
        createElement: makeModalEl,
        getElementById: (id) => mHead.children.find((c) => c.id === id) || mBody.children.find((c) => c.id === id) || null,
        querySelector: (sel) => mBody.querySelector(sel),
        querySelectorAll: (sel) => mBody.querySelectorAll(sel),
        addEventListener() {},
        removeEventListener() {},
      };
      const disabledCfg = Object.assign({}, sampleCfg, { enabled: false });
      const modalBlobs = [];
      const modalCopied = [];
      const mWin = {
        window: null,
        document: mDoc,
        crypto: globalThis.crypto,
        TextEncoder,
        TextDecoder,
        btoa: s => Buffer.from(s, 'binary').toString('base64'),
        atob: s => Buffer.from(s, 'base64').toString('binary'),
        Uint8Array,
        Promise,
        Date,
        JSON,
        Math,
        Number,
        String,
        Boolean,
        Array,
        Object,
        Error,
        RegExp,
        isNaN,
        isFinite,
        setTimeout,
        clearTimeout,
        setInterval: () => 0,
        clearInterval: () => {},
        addEventListener() {},
        removeEventListener() {},
        console,
        __APP_CONFIG__: {},
        __AG_NATIVE_BRIDGE_TOKEN__: 'tok-modal',
        MutationObserver: function () { this.observe = () => {}; this.disconnect = () => {}; },
        Android: {
          getAiConfig: () => JSON.stringify(disabledCfg),
          saveAiConfig: () => true,
          getAiProfileHealth: () => '{"ok":true,"profiles":{},"recentSwitches":[],"activeProfileId":""}',
          saveBlob: (_t, dataUrl, fname) => { modalBlobs.push({ dataUrl, fname }); },
          copyToClipboard: (_t, txt) => { modalCopied.push(txt); return true; },
          readClipboard: () => '',
        },
      };
      mWin.window = mWin;
      vm.runInNewContext(aiBundleSrc, mWin, { filename: 'ai_models_menu.js' });
      mWin.__agAiModels.openModal();

      // Disabled-mode Export toggle must reset passphrase on close/reopen
      mBody.querySelector('[data-testid="byok-export-btn"]').dispatch('click');
      let passEl = mBody.querySelector('[data-testid="byok-export-passphrase"]');
      assert.ok(passEl, 'disabled-mode Export must open transfer panel');
      passEl.value = 'sensitive-secret-1';
      passEl.dispatch('input');
      // Toggle Export off, then open again -> passphrase must be cleared
      mBody.querySelector('[data-testid="byok-export-btn"]').dispatch('click');
      mBody.querySelector('[data-testid="byok-export-btn"]').dispatch('click');
      passEl = mBody.querySelector('[data-testid="byok-export-passphrase"]');
      assert.equal(passEl.value, '', 'disabled-mode Export toggle must call resetTransferState() and clear exportPassphrase');

      async function waitUntil(pred, timeoutMs = 10000) {
        const deadline = Date.now() + timeoutMs;
        while (!pred() && Date.now() < deadline) {
          await new Promise((r) => setTimeout(r, 15));
        }
        // Flush any queued Promise.then() continuation (e.g. copyBundleTextToClipboard().then(...))
        await new Promise((r) => setTimeout(r, 0));
      }

      // Successful Download must clear exportPassphrase
      passEl.value = 'sensitive-secret-2';
      passEl.dispatch('input');
      mBody.querySelector('[data-testid="byok-export-download"]').dispatch('click');
      await waitUntil(() => modalBlobs.length >= 1);
      assert.equal(modalBlobs.length, 1, 'Download must save bundle blob');
      passEl = mBody.querySelector('[data-testid="byok-export-passphrase"]');
      assert.equal(passEl.value, '', 'successful Download must clear exportPassphrase');

      // Successful Copy JSON must clear exportPassphrase
      passEl.value = 'sensitive-secret-3';
      passEl.dispatch('input');
      mBody.querySelector('[data-testid="byok-export-copy"]').dispatch('click');
      await waitUntil(() => modalCopied.length >= 1);
      assert.equal(modalCopied.length, 1, 'Copy JSON must copy bundle to clipboard');
      passEl = mBody.querySelector('[data-testid="byok-export-passphrase"]');
      assert.equal(passEl.value, '', 'successful Copy JSON must clear exportPassphrase');
      mWin.__agAiModels.closeModal();
    }

    // Prototype pollution guard
    const protoPolluteJson = '{"format":"agy-byok-bundle-v1","version":1,"encrypted":false,"config":{"__proto__":{"polluted":true},"profiles":[{"id":"p1","name":"Safe","providerId":"openai","apiKey":"sk-safe","baseUrl":"https://api.openai.com/v1","wireProtocol":"openai","models":[{"modelId":"gpt-4o","enabled":true}]}]}}';
    const ppRes = await api.importByokBundle(protoPolluteJson, '');
    assert.equal(ppRes.ok, true);
    assert.equal(({}).polluted, undefined, 'Object.prototype must not be polluted');

    // C7. Merge vs Replace behavior
    const existingCfg = {
      enabled: true,
      activeProfileId: 'existing_1',
      profiles: [{
        id: 'existing_1',
        name: 'Existing DeepSeek',
        providerId: 'deepseek',
        apiKey: 'sk-existing-ds',
        baseUrl: 'https://api.deepseek.com/v1',
        wireProtocol: 'openai',
        customHeaders: {},
        models: [{ modelId: 'deepseek-chat', enabled: true }],
        enabled: true,
        priority: 0
      }]
    };
    const mergedCfg = api.mergeImportedProfilesIntoConfig(existingCfg, okEncImp.config, 'merge');
    assert.equal(mergedCfg.profiles.length, 3, 'Merge must preserve existing + append imported profiles');
    const replacedCfg = api.mergeImportedProfilesIntoConfig(existingCfg, okEncImp.config, 'replace');
    assert.equal(replacedCfg.profiles.length, 2, 'Replace must swap to imported profiles');

    // C8. Delivery helpers + ZERO localStorage secret leakage
    const dlRes = api.downloadJsonBundleFile(encJson, 'agy-byok-test.enc.json');
    assert.equal(dlRes.ok, true);
    assert.equal(savedBlobs.length, 1);
    assert.equal(savedBlobs[0].filename, 'agy-byok-test.enc.json');
    assert.ok(savedBlobs[0].dataUrl.startsWith('data:application/json;base64,'));

    assert.equal(await api.copyBundleTextToClipboard(encJson), true);
    assert.equal(await api.readBundleTextFromClipboard(), encJson);

    assert.equal(api.saveAiConfigToBridge(replacedCfg), true);
    assert.equal(savedBridgeCalls.length, 1);

    // Assert localStorage NEVER received any secret keys or custom headers
    for (const [k, v] of localStorageMap.entries()) {
      assert.ok(!v.includes('TOPSECRET-ANDROID-KEY'), `API key leaked into localStorage[${k}]`);
      assert.ok(!v.includes('BACKUP-SECRET-KEY'), `Backup API key leaked into localStorage[${k}]`);
      assert.ok(!v.includes('bearer-secret-hdr-42'), `customHeaders leaked into localStorage[${k}]`);
      assert.ok(!v.includes(passphrase), `passphrase leaked into localStorage[${k}]`);
    }
  }

  // -------------------------------------------------------------------------
  // D. Local HF watchdog threshold (120s local vs 20s cloud) & model classification
  // -------------------------------------------------------------------------
  {
    const patchedMain = fs.readFileSync(path.join(webDir, 'generated/main.js'), 'utf8');
    assert.ok(patchedMain.includes('window.__agConvModelIds'), 'ERd/gNd must record per-conversation modelId');
    assert.ok(patchedMain.includes('(_isLoc()?12E4:2E4)'), 'Watchdog must use 120s for Local HF and 20s for cloud');
    assert.ok(patchedMain.includes('groupName:"Local HF"'), 'sRd must group Local HF models separately from Custom API Key');
    assert.ok(patchedMain.includes('_isLocalHf?"Local HF":"Custom API Key"'), 'gNd must label Local HF models as Local HF');

    // Verify exact predicate behavior matches patched expression
    const isLocalHf = (o) => !!(o && typeof o.modelId === 'string' && o.modelId.indexOf('agy-byok::local-huggingface::') === 0);
    const stallThresholdMs = (convId, convMap, activeModelId) => {
      const m = (convMap && convMap[convId]) || activeModelId || '';
      return (typeof m === 'string' && m.indexOf('agy-byok::local-huggingface::') === 0) ? 12e4 : 2e4;
    };
    assert.equal(isLocalHf({ modelId: 'agy-byok::local-huggingface::qwen3-1.7b' }), true);
    assert.equal(isLocalHf({ modelId: 'agy-byok::openai::gpt-4o' }), false);
    assert.equal(stallThresholdMs('c1', { c1: 'agy-byok::local-huggingface::qwen3-1.7b' }, ''), 120000);
    assert.equal(stallThresholdMs('c2', { c2: 'agy-byok::openai::gpt-4o' }, 'agy-byok::local-huggingface::qwen3-1.7b'), 20000);
    assert.equal(stallThresholdMs('c3', {}, 'agy-byok::local-huggingface::qwen3-4b'), 120000);
  }
}

// ---------------------------------------------------------------------------
// E. Hybrid Orchestrator auto-pick ranking (BYOK planner/executor)
// ---------------------------------------------------------------------------
{
  const modalSrc = fs.readFileSync(path.join(webDir, 'src/patches/ai_models_menu/modal.js'), 'utf8');
  const fnMatch = modalSrc.match(/function pickPreferredOrchOption\(list, wantByok\) \{[\s\S]*?\n    \}/);
  assert.ok(fnMatch, 'pickPreferredOrchOption must exist in modal.js');
  const makePicker = (oState) => new Function('oState', `return (${fnMatch[0]});`)(oState);

  // Kimi-style effort entry (supportedEfforts [low,high], defaultEffort high) vs a
  // plain DeepSeek entry with no effort variant. The plain entry must win.
  const kimi = { value: 2501, modelId: 'agy-byok::tokenplan::kimi', isByok: true, effort: 'high', defaultEffort: 'high' };
  const deepseek = { value: 2502, modelId: 'agy-byok::tokenplan::deepseek', isByok: true, effort: '', defaultEffort: '' };
  const googlePro = { value: 1001, modelId: 'gemini-2.5-pro', isByok: false, effort: 'high', defaultEffort: 'high' };

  const pickNoSelection = makePicker({ selectedModelId: '' });
  assert.equal(pickNoSelection([kimi, deepseek], true), deepseek,
    'A plain BYOK entry must outrank an effort variant when no chat model is selected');

  // The model actually in use must win over both.
  const pickKimi = makePicker({ selectedModelId: kimi.modelId });
  assert.equal(pickKimi([deepseek, kimi], true), kimi,
    'The currently selected BYOK model must win even if it is an effort variant');
  const pickDeepseek = makePicker({ selectedModelId: deepseek.modelId });
  assert.equal(pickDeepseek([kimi, deepseek], true), deepseek,
    'The currently selected plain BYOK model must win over an effort variant');

  // Google-side ranking must stay unchanged (defaultEffort still ranks first).
  const googleLow = { value: 1002, modelId: 'gemini-2.5-flash', isByok: false, effort: 'low', defaultEffort: '' };
  assert.equal(pickNoSelection([googleLow, googlePro], false), googlePro,
    'Google-side ranking must still prefer the defaultEffort variant');
  assert.equal(pickNoSelection([kimi, deepseek], false), null,
    'A Google-side pick must never return a BYOK option');
}

// ---------------------------------------------------------------------------
// F. Hybrid Orchestrator saved-pair replay is one-shot and success-gated
// ---------------------------------------------------------------------------
{
  const patchedMain = fs.readFileSync(path.join(webDir, 'generated/main.js'), 'utf8');
  assert.ok(patchedMain.includes('window.__agHybReplayDone'),
    'Replay must be latched so a failed write cannot re-arm every effect tick');
  const replay = patchedMain.slice(patchedMain.indexOf('window.__agHybReplayDone'),
    patchedMain.indexOf('window.__agHybReplayDone') + 900);
  assert.ok(replay.includes('window.__agHybReplayDone=!0'),
    'Replay latch must be set before the await');
  assert.ok(replay.includes('if(!_ok)return'),
    'Replay must dispatch only when setModels resolves truthy (setModels resolves false, never rejects)');

  // Behavioral model of the guard: at most one dispatch even when setModels fails.
  // Modelled synchronously (top-level block, so no await here).
  let dispatches = 0;
  const runReplay = (state, setModelsSync) => {
    const win = state.win;
    if (win.__agHybReplayDone) return;
    const cfg = state.cfg;
    if (!(cfg && cfg.enabled === true && state.pv === 0 && state.ev === 0)) return;
    const pp = Number(cfg.plannerValue || 0), pe = Number(cfg.executorValue || 0);
    if (!pp && !pe) return;
    win.__agHybReplayDone = true;
    if (!setModelsSync(pp, pe)) return;
    dispatches++;
  };
  const failing = { win: {}, cfg: { enabled: true, plannerValue: 2501, executorValue: 2502 }, pv: 0, ev: 0 };
  for (let i = 0; i < 5; i++) runReplay(failing, () => false);
  assert.equal(dispatches, 0, 'A failing setModels must never dispatch (no loop)');
  const succeeding = { win: {}, cfg: { enabled: true, plannerValue: 2501, executorValue: 2502 }, pv: 0, ev: 0 };
  for (let i = 0; i < 5; i++) runReplay(succeeding, () => true);
  assert.equal(dispatches, 1, 'Replay must dispatch exactly once across repeated effect runs');
  runReplay({ win: {}, cfg: { enabled: false, plannerValue: 2501, executorValue: 2502 }, pv: 0, ev: 0 }, () => true);
  assert.equal(dispatches, 1, 'Replay must not resurrect a pair after Hybrid was turned OFF');
}


// ---------------------------------------------------------------------------
// G. Hybrid Orchestrator quota/send-guard bypass for BYOK planner+executor
// ---------------------------------------------------------------------------
{
  const patchedMain = fs.readFileSync(path.join(webDir, 'generated/main.js'), 'utf8');
  assert.ok(patchedMain.includes('_agQS=P;if(_agHybOn&&G){') || patchedMain.includes('_agQS=S;if(_agHybOn&&D){'),
    'tbe/QQd must compute effective Hybrid quota option (_agQS) for planner/executor');
  assert.ok(patchedMain.includes('Ecb=(0,H.useMemo)(()=>{if(q&&(dg||r))return!0;try{var _hc=null;') || patchedMain.includes('I7a=(0,H.useMemo)(()=>{if(q&&(ed||r))return!0;try{var _hc=null;'),
    'pWd send guard must evaluate Hybrid planner/executor BYOK bypass');
  assert.ok(patchedMain.includes('_agMo=Fl(JB)') || patchedMain.includes('_agMo=vl(XA)'),
    'pWd send guard must subscribe to modelOptions via Fl(JB)/vl(XA)');
  assert.ok(patchedMain.includes('_pc=Eb?.plannerConfig') || patchedMain.includes('_pc=Jb?.plannerConfig'),
    'pWd send guard must read Eb/Jb.plannerConfig instead of dead ia.planModel');
  assert.ok(!patchedMain.includes('ia.planModel'),
    'pWd send guard must not reference dead v2.41.1 ia.planModel');
  assert.ok(patchedMain.includes('_agOrchOpt=(function(){if(_agHybOn){'),
    'Hybrid orchestrator option must prefer synthetic Hybrid option when available');

  // Behavioral model of QQd effective quota target selection.
  const isByokOpt = o => !!(o && (
    (typeof o.modelId === 'string' && o.modelId.indexOf('agy-byok::') === 0) ||
    (typeof o.value === 'number' && o.value >= 2500 && o.value <= 2650)
  ));
  const pickQuotaTarget = (selected, hybridOn, hasExecutor, planner, executor) => {
    let qs = selected;
    if (hybridOn && hasExecutor) {
      const q = [planner, executor].filter(Boolean);
      if (q.length) {
        const nonByok = q.find(o => !isByokOpt(o));
        qs = nonByok || q[0] || selected;
      }
    }
    return qs;
  };
  const exhaustedOrch = { value: 1, modelId: 'gemini-pro-orchestrator', quotaInfo: { remainingFraction: 0 } };
  const byokPlanner = { value: 2501, modelId: 'agy-byok::p::gpt-4.1' };
  const byokExec = { value: 2502, modelId: 'agy-byok::p::claude' };
  assert.equal(
    pickQuotaTarget(exhaustedOrch, true, true, byokPlanner, byokExec),
    byokPlanner,
    'Hybrid BYOK planner/executor must use BYOK option as quota target (not exhausted orchestrator)'
  );
  // The real assertion for mixed pair uses the non-BYOK option object.
  const googlePlanner = { value: 20, modelId: 'gemini-2.5-pro-high' };
  assert.equal(
    pickQuotaTarget(exhaustedOrch, true, true, googlePlanner, byokExec),
    googlePlanner,
    'Mixed Google planner + BYOK executor keeps Google quota target'
  );
  assert.equal(
    pickQuotaTarget(exhaustedOrch, false, true, byokPlanner, byokExec),
    exhaustedOrch,
    'Hybrid OFF keeps selected model quota target'
  );

  // Behavioral model of pWd I7a hybrid send-guard decision (matches patched main.js).
  const isOrchOpt = o => !!(o && (o.modelId === 'gemini-pro-orchestrator' || o.modelId === 'gemini-pro-orchestrator-hybrid'));
  const evalQuotaBlock = (opt, useAiCredits, availCredits, minCredits) => {
    if (!opt || !opt.quotaInfo || opt.quotaInfo.remainingFraction > 0) return { code: undefined };
    if (useAiCredits && availCredits !== undefined && minCredits !== undefined && availCredits >= minCredits) {
      return { code: undefined };
    }
    return { code: 'MODEL_QUOTA_LIMIT_EXCEEDED' };
  };
  const evalSendGuard = ({
    hybridOn, va, modelOptions, pm, em, useAiCredits = false, availCredits, minCredits, byokOnly = false,
  }) => {
    const isB = v => typeof v === 'number' && v >= 2500 && v <= 2650;
    const isBO = o => !!(o && (byokOnly || (typeof o.modelId === 'string' && o.modelId.indexOf('agy-byok::') === 0) || isB(o.value)));
    if (hybridOn && isOrchOpt(va)) {
      const pO = pm ? modelOptions.find(o => o && o.value === pm) : undefined;
      const eO = em ? modelOptions.find(o => o && o.value === em) : undefined;
      const pB = (pm !== 0 && isB(pm)) || isBO(pO);
      const eB = (em !== 0 && isB(em)) || isBO(eO);
      if (pB && eB) return true;
      const gOpts = [pO, eO].filter(o => o && !isBO(o) && !isOrchOpt(o));
      if (gOpts.length > 0) {
        return gOpts.every(o => !evalQuotaBlock(o, useAiCredits, availCredits, minCredits).code);
      }
      if (va && (va.modelId === 'gemini-pro-orchestrator-hybrid' || va.tagTitle === 'Hybrid')) return true;
    }
    return !evalQuotaBlock(va, useAiCredits, availCredits, minCredits).code;
  };
  const syntheticHybrid = { value: 2650, modelId: 'gemini-pro-orchestrator-hybrid', tagTitle: 'Hybrid' };
  const healthyGoogle = { value: 20, modelId: 'gemini-2.5-pro-high', quotaInfo: { remainingFraction: 0.8 } };
  const exhaustedGoogle = { value: 21, modelId: 'gemini-2.5-pro-exhausted', quotaInfo: { remainingFraction: 0 } };
  const allModels = [exhaustedOrch, syntheticHybrid, healthyGoogle, exhaustedGoogle, byokPlanner, byokExec];
  assert.equal(evalSendGuard({
    hybridOn: true, va: exhaustedOrch, modelOptions: allModels, pm: byokPlanner.value, em: byokExec.value,
  }), true, 'Hybrid ON + BYOK pair + exhausted native Orchestrator must bypass send guard');
  assert.equal(evalSendGuard({
    hybridOn: true, va: exhaustedOrch, modelOptions: allModels, pm: healthyGoogle.value, em: byokExec.value,
  }), true, 'Hybrid ON + mixed healthy Google planner + BYOK executor must unblock send even when native Orchestrator is exhausted');
  assert.equal(evalSendGuard({
    hybridOn: true, va: syntheticHybrid, modelOptions: allModels, pm: exhaustedGoogle.value, em: byokExec.value,
  }), false, 'Hybrid ON + mixed exhausted Google planner + BYOK executor must honor Google quota even on synthetic Hybrid option');
  assert.equal(evalSendGuard({
    hybridOn: true, va: syntheticHybrid, modelOptions: allModels, pm: exhaustedGoogle.value, em: byokExec.value,
    useAiCredits: true, availCredits: 100, minCredits: 10,
  }), true, 'Hybrid ON + mixed exhausted Google planner with sufficient AI credits must allow send');
  assert.equal(evalSendGuard({
    hybridOn: false, va: exhaustedOrch, modelOptions: allModels, pm: byokPlanner.value, em: byokExec.value,
  }), false, 'Hybrid OFF must still enforce exhausted quota');
}

// ---------------------------------------------------------------------------
// H. BYOK-only model display names & hold-and-drag profile reordering
// ---------------------------------------------------------------------------
async function runByokDisplayAndDragTests() {
  const aiBundleSrc = fs.readFileSync(path.join(webDir, 'generated/patches/ai_models_menu.js'), 'utf8');
  const patchedMain = fs.readFileSync(path.join(webDir, 'generated/main.js'), 'utf8');

  // H1. Patched main.js display formatter & BYOK-only section header invariants
  assert.ok(patchedMain.includes('_agFmtModel=(s,o)=>'), 'main.js must define central _agFmtModel display helper');
  assert.ok(patchedMain.includes('xa=E?_agFmtModel(E.label,E):xa;') || patchedMain.includes('ra=S?_agFmtModel(S.label,S):ra;'), 'tbe/tZd composer pill must format selected model label');
  assert.ok(patchedMain.includes('ea.map(wa=>_agFmtModel(wa.label,wa)).join(", ")') || patchedMain.includes('sa.map(ma=>_agFmtModel(ma.label,ma)).join(", ")'), 'tbe/tZd Best-of-N pill must format model labels');
  assert.ok(patchedMain.includes('function n_(a){return m_(a?.modelId||a?.label)}') || patchedMain.includes('function fV(a){return eV(a?.modelId||a?.label)}'), 'n_/fV must recognize gateway orchestrator by modelId or label');
  assert.ok(
    patchedMain.includes('(_gGroups.length>0&&(_byokOpts.length>0||_localHfOpts.length>0))?"Google Account":v'),
    'XZd must not render an empty Google Account header in BYOK-only mode'
  );

  // H2. Secret-free BYOK-only display-name resolution (Combine All 1 vs 2+ enabled, Active Pool, Local HF, synthetic IDs, Hybrid passthrough)
  {
    let hybridFlag = false;
    let storedCfg = {
      enabled: true,
      multiProviderMode: true,
      activeProfileId: 'prof_mxogu57m_619oe',
      profiles: [
        {
          id: 'prof_disabled_1',
          name: 'Appverse.id',
          providerId: 'custom',
          apiKey: 'sk-secret-appverse',
          baseUrl: 'https://appverse.id/v1',
          wireProtocol: 'openai',
          customHeaders: { 'X-Secret': 'hdr-secret-1' },
          enabled: false,
          priority: 0,
          models: [{ modelId: 'llama-3.3-70b-versatile', displayName: 'Llama 3.3 70B', enabled: true }]
        },
        {
          id: 'prof_mxogu57m_619oe',
          name: 'Centrouter.com',
          providerId: 'custom',
          apiKey: 'gsk_secret_centrouter',
          baseUrl: 'https://centrouter.com/v1',
          wireProtocol: 'openai',
          customHeaders: {},
          enabled: true,
          priority: 1,
          models: [
            { modelId: 'llama-3.3-70b-versatile', displayName: 'Llama 3.3 70B', enabled: true },
            { modelId: 'models/gemini-2.5-pro', displayName: 'Gemini 2.5 Pro Custom', enabled: true },
            { modelId: 'raw-only-model', displayName: 'raw-only-model', enabled: true }
          ]
        },
        {
          id: 'local-huggingface',
          name: 'Local Hugging Face (llama.cpp)',
          providerId: 'custom',
          apiKey: '',
          baseUrl: 'http://127.0.0.1:45190/v1',
          wireProtocol: 'openai',
          managedLocalLlm: true,
          enabled: false,
          priority: 2,
          models: [{ modelId: 'qwen2.5-coder-3b.gguf', displayName: 'Qwen2.5 Coder 3B (Q4_K_M)', enabled: true }]
        }
      ]
    };

    const makeWin = () => {
      const storage = new Map();
      const win = {
        __AG_NATIVE_BRIDGE_TOKEN__: 'tok-byok-display',
        __APP_CONFIG__: {},
        MutationObserver: class { observe() {} disconnect() {} },
        localStorage: {
          getItem: (k) => (storage.has(k) ? storage.get(k) : null),
          setItem: (k, v) => storage.set(k, String(v)),
          removeItem: (k) => storage.delete(k)
        },
        document: {
          body: { contains: () => false, appendChild: () => {} },
          head: { appendChild: () => {} },
          documentElement: { appendChild: () => {} },
          getElementById: () => null,
          querySelector: () => null,
          querySelectorAll: () => [],
          createElement: () => ({ setAttribute() {}, style: {}, appendChild() {}, addEventListener() {} }),
          addEventListener: () => {}
        },
        addEventListener: () => {},
        removeEventListener: () => {},
        setTimeout,
        clearTimeout,
        setInterval,
        clearInterval,
        Date,
        JSON,
        Math,
        Object,
        Array,
        String,
        Number,
        Boolean,
        RegExp,
        Promise,
        console,
        Android: {
          getAiConfig: () => JSON.stringify(storedCfg),
          saveAiConfig: (_t, json) => { storedCfg = JSON.parse(json); return true; },
          isHybridAiMode: () => hybridFlag,
          getAiProfileHealth: () => '{"ok":true,"profiles":{},"recentSwitches":[]}'
        }
      };
      win.window = win;
      vm.runInNewContext(aiBundleSrc, win, { filename: 'ai_models_menu_display.js' });
      return win;
    };

    const win = makeWin();
    // Security invariants: frozen facade, no secret accessors exposed
    assert.equal(Object.isFrozen(win.__agAiModels), true);
    assert.equal(win.__agAiModels.getConfig, undefined);
    assert.equal(win.__agAiModels.saveConfig, undefined);
    assert.equal(typeof win.__agAiModels.formatModelLabel, 'function');
    assert.equal(win.__agIsByokOnlyMode(), true);

    // 1 enabled profile + Combine All: resolves clean displayName without prof_ prefix or redundant [Profile] tag
    assert.equal(
      win.__agFormatModelLabel('prof_mxogu57m_619oe::llama-3.3-70b-versatile'),
      'Llama 3.3 70B',
      'Single enabled profile in Combine All must resolve clean displayName without prof_ prefix'
    );
    assert.equal(
      win.__agFormatModelLabel('local-huggingface::qwen2.5-coder-3b.gguf'),
      'Qwen2.5 Coder 3B (Q4_K_M)',
      'local-huggingface:: prefix must resolve to Local HF displayName'
    );
    assert.equal(win.__agIsLocalHfModel('local-huggingface::qwen2.5-coder-3b.gguf'), true);
    assert.equal(win.__agFormatModelLabel('byok-setup-required'), 'Configure API Key (BYOK)');
    assert.equal(win.__agFormatModelLabel('gemini-pro-orchestrator-hybrid'), 'Hybrid Orchestrator');

    // Unknown prof_ prefix fallback still strips prof_<id>::
    assert.equal(
      win.__agFormatModelLabel('prof_unknown_99::deepseek-r1'),
      'deepseek-r1',
      'Unknown prof_ prefix must still strip internal profile prefix'
    );

    // Enable 2nd profile in Combine All -> appends [Profile Name] tag (matching Hybrid catalog)
    storedCfg.profiles[0].enabled = true;
    win.__onAgAiProfileSwitched({ toId: 'prof_mxogu57m_619oe' });
    assert.equal(
      win.__agFormatModelLabel('prof_mxogu57m_619oe::llama-3.3-70b-versatile'),
      'Llama 3.3 70B [Centrouter.com]',
      'Combine All with 2+ enabled profiles must append [Profile Name] tag'
    );

    // Active Pool (multiProviderMode: false) in BYOK-only mode resolves unprefixed rawId to custom displayName
    storedCfg.multiProviderMode = false;
    win.__onAgAiProfileSwitched({ toId: 'prof_mxogu57m_619oe' });
    assert.equal(
      win.__agFormatModelLabel('llama-3.3-70b-versatile'),
      'Llama 3.3 70B',
      'Active Pool BYOK-only must resolve unprefixed modelId to custom displayName'
    );
    assert.equal(
      win.__agFormatModelLabel('models/gemini-2.5-pro'),
      'Gemini 2.5 Pro Custom',
      'Active Pool BYOK-only must normalize models/ prefix and resolve displayName'
    );
    assert.equal(
      win.__agFormatModelLabel('raw-only-model'),
      'raw-only-model',
      'Unedited displayName === modelId keeps raw label'
    );

    // Hybrid mode (Google signed in) leaves non-prefixed Google model names untouched
    hybridFlag = true;
    win.__onAgAiProfileSwitched({ toId: 'prof_mxogu57m_619oe' });
    assert.equal(win.__agIsByokOnlyMode(), false);
    assert.equal(win.__agFormatModelLabel('Gemini 2.5 Pro'), 'Gemini 2.5 Pro');
  }

  // H3. Hold-and-drag ("tahan lalu geser") profile reordering in Profiles tab
  {
    function makeDragNode(tag) {
      const attrs = new Map();
      const listeners = new Map();
      const classes = new Set();
      let _text = '';
      let _rect = { top: 0, height: 74, bottom: 74, left: 0, width: 320, right: 320 };
      const node = {
        nodeType: 1,
        tagName: String(tag || 'div').toUpperCase(),
        children: [],
        parentNode: null,
        get parentElement() { return this.parentNode; },
        style: {},
        scrollTop: 0,
        scrollHeight: 400,
        clientHeight: 400,
        offsetHeight: 74,
        disabled: false,
        checked: false,
        value: '',
        tabIndex: -1,
        get className() { return Array.from(classes).join(' '); },
        set className(v) {
          classes.clear();
          String(v || '').split(/\s+/).filter(Boolean).forEach((c) => classes.add(c));
        },
        classList: {
          add: (...cs) => cs.forEach((c) => classes.add(c)),
          remove: (...cs) => cs.forEach((c) => classes.delete(c)),
          contains: (c) => classes.has(c)
        },
        setAttribute: (k, v) => attrs.set(k, String(v)),
        getAttribute: (k) => (attrs.has(k) ? attrs.get(k) : null),
        removeAttribute: (k) => attrs.delete(k),
        get textContent() { return _text || this.children.map((c) => c.textContent).join(''); },
        set textContent(v) { _text = String(v == null ? '' : v); this.children = []; },
        set innerHTML(v) { _text = ''; this.children = []; attrs.set('__innerHTML', String(v || '')); },
        get innerHTML() { return attrs.get('__innerHTML') || ''; },
        appendChild(ch) { ch.parentNode = this; this.children.push(ch); return ch; },
        removeChild(ch) {
          const i = this.children.indexOf(ch);
          if (i >= 0) this.children.splice(i, 1);
          ch.parentNode = null;
          return ch;
        },
        remove() { if (this.parentNode) this.parentNode.removeChild(this); },
        contains(other) {
          let cur = other;
          while (cur) { if (cur === this) return true; cur = cur.parentNode; }
          return false;
        },
        matches(sel) {
          return sel.split(',').some((raw) => {
            const s = raw.trim();
            if (!s) return false;
            if (s.startsWith('.')) return classes.has(s.slice(1));
            const attrM = /^\[([^=\]]+)(?:="([^"]*)")?\]$/.exec(s);
            if (attrM) return attrs.has(attrM[1]) && (attrM[2] === undefined || attrs.get(attrM[1]) === attrM[2]);
            return this.tagName.toLowerCase() === s.toLowerCase();
          });
        },
        closest(sel) {
          let cur = this;
          while (cur) {
            if (cur.matches && cur.matches(sel)) return cur;
            cur = cur.parentNode;
          }
          return null;
        },
        addEventListener(ev, fn) {
          if (!listeners.has(ev)) listeners.set(ev, []);
          listeners.get(ev).push(fn);
        },
        removeEventListener(ev, fn) {
          const arr = listeners.get(ev);
          if (!arr) return;
          const idx = arr.indexOf(fn);
          if (idx >= 0) arr.splice(idx, 1);
        },
        dispatch(ev, payload = {}) {
          const eventObj = {
            type: ev,
            target: payload.target || this,
            currentTarget: this,
            cancelable: true,
            defaultPrevented: false,
            stopped: false,
            preventDefault() { this.defaultPrevented = true; },
            stopPropagation() { this.stopped = true; },
            ...payload
          };
          for (const fn of (listeners.get(ev) || []).slice()) fn.call(this, eventObj);
          return eventObj;
        },
        setRect(r) { _rect = { ..._rect, ...r }; },
        getBoundingClientRect() { return _rect; },
        querySelectorAll(sel) {
          const out = [];
          const walk = (n) => {
            for (const ch of n.children) {
              if (ch.matches && ch.matches(sel)) out.push(ch);
              walk(ch);
            }
          };
          walk(this);
          return out;
        },
        querySelector(sel) { return this.querySelectorAll(sel)[0] || null; },
        focus() {}
      };
      return node;
    }

    let nowMs = 10000;
    let nextTimerId = 1;
    const timers = new Map();
    const FakeDate = function (...a) { return a.length ? new Date(...a) : new Date(nowMs); };
    FakeDate.now = () => nowMs;
    const setTimeoutFake = (fn, delay) => {
      const id = nextTimerId++;
      timers.set(id, { id, fn, runAt: nowMs + Math.max(0, Number(delay) || 0) });
      return id;
    };
    const clearTimeoutFake = (id) => { timers.delete(id); };
    const advanceClock = (ms) => {
      const target = nowMs + ms;
      while (true) {
        let next = null;
        for (const t of timers.values()) {
          if (t.runAt <= target && (!next || t.runAt < next.runAt)) next = t;
        }
        if (!next) break;
        timers.delete(next.id);
        nowMs = next.runAt;
        next.fn();
      }
      nowMs = target;
    };

    const haptics = [];
    let savedConfig = null;
    const initialCfg = {
      enabled: true,
      multiProviderMode: true,
      activeProfileId: 'p4',
      profiles: [
        { id: 'p1', name: 'Appverse.id', providerId: 'custom', apiKey: 'sk-1', baseUrl: 'https://a.test/v1', wireProtocol: 'openai', enabled: false, priority: 0, models: [{ modelId: 'm1', enabled: true }] },
        { id: 'p2', name: 'Appverse.id Saldo', providerId: 'custom', apiKey: 'sk-2', baseUrl: 'https://b.test/v1', wireProtocol: 'openai', enabled: false, priority: 1, models: [{ modelId: 'm2', enabled: true }] },
        { id: 'p3', name: 'Opengateway.ai', providerId: 'custom', apiKey: 'sk-3', baseUrl: 'https://c.test/v1', wireProtocol: 'openai', enabled: false, priority: 2, models: [{ modelId: 'm3', enabled: true }] },
        { id: 'p4', name: 'Centrouter.com', providerId: 'custom', apiKey: 'gsk_4', baseUrl: 'https://d.test/v1', wireProtocol: 'openai', enabled: true, priority: 3, models: [{ modelId: 'm4', enabled: true }] }
      ]
    };

    const mBody = makeDragNode('body');
    const mHead = makeDragNode('head');
    const docListeners = new Map();
    const mDoc = {
      body: mBody,
      head: mHead,
      documentElement: mHead,
      getElementById: (id) => mHead.children.find((c) => c.id === id) || null,
      createElement: (tag) => makeDragNode(tag),
      querySelector: (sel) => mBody.querySelector(sel),
      querySelectorAll: (sel) => mBody.querySelectorAll(sel),
      addEventListener: (ev, fn) => {
        if (!docListeners.has(ev)) docListeners.set(ev, []);
        docListeners.get(ev).push(fn);
      },
      removeEventListener: (ev, fn) => {
        const arr = docListeners.get(ev);
        if (!arr) return;
        const idx = arr.indexOf(fn);
        if (idx >= 0) arr.splice(idx, 1);
      }
    };
    let swipeCanDismiss = null;
    const dWin = {
      __AG_NATIVE_BRIDGE_TOKEN__: 'tok-drag-test',
      __APP_CONFIG__: {},
      MutationObserver: class { observe() {} disconnect() {} },
      __agAttachSwipeDismiss: (_bd, _sh, _close, opts) => {
        swipeCanDismiss = opts && opts.canDismiss;
        return { destroy() {}, dismissAnimated() {} };
      },
      document: mDoc,
      localStorage: { getItem: () => null, setItem() {}, removeItem() {} },
      addEventListener() {},
      removeEventListener() {},
      setTimeout: setTimeoutFake,
      clearTimeout: clearTimeoutFake,
      setInterval: () => 999,
      clearInterval() {},
      Date: FakeDate,
      JSON,
      Math,
      Object,
      Array,
      String,
      Number,
      Boolean,
      RegExp,
      Promise,
      console,
      Android: {
        getAiConfig: () => JSON.stringify(initialCfg),
        saveAiConfig: (_t, json) => { savedConfig = JSON.parse(json); return true; },
        isHybridAiMode: () => true,
        getAiProfileHealth: () => '{"ok":true,"profiles":{},"recentSwitches":[]}',
        performHapticFeedback: (_t, type) => { haptics.push(type); }
      }
    };
    dWin.window = dWin;
    vm.runInNewContext(aiBundleSrc, dWin, { filename: 'ai_models_menu_drag.js' });
    dWin.__agAiModels.openModal(null, 'profiles');

    const profList = mBody.querySelector('.agy-ai-profiles-list');
    assert.ok(profList, 'Profiles list must render');
    const cards = profList.querySelectorAll('.agy-ai-profile-card');
    assert.equal(cards.length, 4, 'All 4 profile cards must render');

    // Old ↑ / ↓ buttons must be removed; grip indicators must be present
    const allBtns = profList.querySelectorAll('button');
    assert.equal(allBtns.some((b) => b.textContent === '↑' || b.textContent === '↓'), false, '↑/↓ buttons must be replaced by hold-and-drag');
    const grips = profList.querySelectorAll('[data-agy-prof-grip="1"]');
    assert.equal(grips.length, 4, 'Each profile card must render a drag grip when >1 profiles exist');

    // Assign vertical geometry to cards (80px pitch)
    cards.forEach((c, idx) => c.setRect({ top: 100 + idx * 80, height: 74, bottom: 174 + idx * 80 }));

    // Quick movement (>8px) before hold timeout must cancel drag (normal scroll preserved)
    profList.dispatch('touchstart', { touches: [{ clientX: 50, clientY: 360 }], target: cards[3] });
    profList.dispatch('touchmove', { touches: [{ clientX: 50, clientY: 340 }], target: cards[3] });
    advanceClock(300);
    assert.equal(cards[3].classList.contains('dragging'), false, 'Quick scroll movement must cancel hold-to-drag');
    assert.equal(haptics.length, 0, 'Cancelled hold must not fire haptic');

    // Press-and-hold on #4 (Centrouter.com) for 250ms, drag up past #1 (Appverse.id), release
    profList.dispatch('touchstart', { touches: [{ clientX: 50, clientY: 377 }], target: cards[3] });
    advanceClock(250);
    assert.equal(cards[3].classList.contains('dragging'), true, 'Holding >=240ms must enter active dragging state');
    assert.equal(profList.classList.contains('is-reordering'), true, 'List must gain is-reordering class');
    assert.equal(swipeCanDismiss(), false, 'Sheet swipe-dismiss must be blocked while dragging profile');
    assert.equal(haptics[0], 'long_press', 'Entering drag must trigger long_press haptic');

    const moveEv = profList.dispatch('touchmove', { touches: [{ clientX: 50, clientY: 110 }], target: cards[3] });
    assert.equal(moveEv.defaultPrevented, true, 'Active drag touchmove must preventDefault');
    assert.equal(moveEv.stopped, true, 'Active drag touchmove must stopPropagation so swipe-dismiss does not move sheet');
    assert.ok(haptics.includes('tap'), 'Crossing slot midpoint must trigger tap haptic');

    profList.dispatch('touchend', { changedTouches: [{ clientX: 50, clientY: 110 }], target: cards[3] });
    assert.equal(swipeCanDismiss(), true, 'Sheet swipe-dismiss must re-enable after drop');

    // Re-rendered cards must have Centrouter.com at #1
    const afterList = mBody.querySelector('.agy-ai-profiles-list');
    const afterCards = afterList.querySelectorAll('.agy-ai-profile-card');
    assert.deepEqual(
      afterCards.map((c) => c.getAttribute('data-agy-profile-id')),
      ['p4', 'p1', 'p2', 'p3'],
      'Dropping #4 above #1 must reorder profiles to [p4, p1, p2, p3]'
    );

    // Immediate synthetic click after drop must NOT switch away from Profiles tab
    afterCards[0].dispatch('click');
    assert.ok(mBody.querySelector('.agy-ai-profiles-list'), 'Post-drag synthetic click must be suppressed');

    // Save & Apply must persist updated priorities 0..3
    const saveBtn = mBody.querySelectorAll('button').find((b) => b.textContent === 'Save & Apply');
    assert.ok(saveBtn, 'Save & Apply button must exist');
    saveBtn.dispatch('click');
    assert.ok(savedConfig, 'Save & Apply must call saveAiConfig');
    assert.deepEqual(
      savedConfig.profiles.map((p) => [p.id, p.priority]),
      [['p4', 0], ['p1', 1], ['p2', 2], ['p3', 3]],
      'Saved config must persist new hold-and-drag profile priority order'
    );
    dWin.__agAiModels.closeModal();
  }
}

run().then(() => runByokDisplayAndDragTests()).then(() => {
  console.log('context_quota_byok selftest: OK');
}).catch(err => {
  console.error(err);
  process.exit(1);
});
NODE_EOF
else
    echo "test_context_quota_byok: node not found" >&2
    exit 1
fi
