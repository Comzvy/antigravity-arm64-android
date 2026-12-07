#!/usr/bin/env bash
# Automated verification for Plugin & Customizations responsive layout & copy fixes.
set -euo pipefail

WEB_DIR="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
GEN_PLUGIN="$WEB_DIR/generated/patches/plugin_layout.js"
GEN_CATALOGUE="$WEB_DIR/generated/patches/catalogue.js"

if [ ! -f "$GEN_PLUGIN" ] || [ ! -f "$GEN_CATALOGUE" ]; then
    bash "$WEB_DIR/build.sh" >/dev/null
fi

[ -s "$GEN_PLUGIN" ] || { echo "Missing generated bundle: $GEN_PLUGIN" >&2; exit 1; }
grep -Fq 'src="./generated/patches/plugin_layout.js"' "$WEB_DIR/index.html" || {
    echo "plugin_layout.js script tag missing in web/index.html" >&2; exit 1; }

# Ensure plugin_layout.js loads before deferred main.js in index.html
plugin_line="$(grep -n 'generated/patches/plugin_layout.js' "$WEB_DIR/index.html" | head -n1 | cut -d: -f1)"
main_line="$(grep -n 'generated/main.js' "$WEB_DIR/index.html" | head -n1 | cut -d: -f1)"
[ "$plugin_line" -lt "$main_line" ] || {
    echo "plugin_layout.js must load before main.js in web/index.html" >&2; exit 1; }

# Catalogue typo & card action wrapping regressions
if grep -Fq 'condensates' "$WEB_DIR/src/patches/catalogue/config.js" || grep -Fq 'condensates' "$GEN_CATALOGUE"; then
    echo "Typo 'condensates' still present in catalogue" >&2; exit 1
fi
grep -Fq 'condenses command output' "$GEN_CATALOGUE" || {
    echo "Expected corrected copy 'condenses command output' missing in generated catalogue.js" >&2; exit 1; }
if grep -Fq "actions.style.flexWrap = 'nowrap'" "$WEB_DIR/src/patches/catalogue/modal.js" || grep -Fq "actions.style.flexWrap = 'nowrap'" "$GEN_CATALOGUE"; then
    echo "Catalogue card action row still forces flexWrap = 'nowrap'" >&2; exit 1
fi

if command -v node >/dev/null 2>&1; then
    node --check "$GEN_PLUGIN"
    node - "$GEN_PLUGIN" "$WEB_DIR/main.js" <<'EOF'
const assert = require('assert');
const fs = require('fs');
const vm = require('vm');

const pluginLayoutCode = fs.readFileSync(process.argv[2], 'utf8');
const mainJs = fs.readFileSync(process.argv[3], 'utf8');

function runBundle({ isRemoteControl = false, useHead = true } = {}) {
  const appended = [];
  const makeNode = (tag) => {
    const attrs = {};
    return {
      tagName: tag.toUpperCase(),
      id: '',
      textContent: '',
      attrs,
      setAttribute(k, v) { attrs[k] = String(v); },
      getAttribute(k) { return k in attrs ? attrs[k] : null; },
    };
  };
  const host = { appendChild(el) { appended.push(el); return el; } };
  const doc = {
    head: useHead ? host : null,
    documentElement: host,
    createElement: makeNode,
    getElementById(id) { return appended.find((el) => el.id === id) || null; },
    querySelector(sel) {
      if (sel === 'style[data-agy="plugin-layout-fixes"]') {
        return appended.find((el) => el.attrs['data-agy'] === 'plugin-layout-fixes') || null;
      }
      return null;
    },
  };
  const win = {
    document: doc,
    __APP_CONFIG__: isRemoteControl ? { isRemoteControl: true } : {},
  };
  const ctx = { window: win, document: doc, console };
  vm.createContext(ctx);
  vm.runInContext(pluginLayoutCode, ctx);
  return { win, doc, appended };
}

// 1. Installs cleanly in local WebView and is idempotent
const localRun = runBundle({ isRemoteControl: false, useHead: true });
assert.strictEqual(localRun.appended.length, 1, 'must inject exactly one style element');
assert.strictEqual(localRun.appended[0].id, 'agy-plugin-layout-styles');
assert.strictEqual(localRun.appended[0].getAttribute('data-agy'), 'plugin-layout-fixes');
assert.strictEqual(localRun.win.__agPluginLayout.installed, true);
assert.strictEqual(localRun.win.__agPluginLayout.install(localRun.doc), false, 'repeat install must be idempotent');
assert.strictEqual(localRun.appended.length, 1, 'repeat install must not duplicate style element');

// 2. Also installs cleanly in Remote Control mobile views and without document.head
const remoteRun = runBundle({ isRemoteControl: true, useHead: false });
assert.strictEqual(remoteRun.appended.length, 1, 'must also inject in Remote Control mode');

const css = localRun.appended[0].textContent;
assert.ok(css.length > 500, 'generated CSS must be non-empty');

// 3. Validate CSS syntax balance & theme neutrality (no hardcoded light/dark colors)
let braceDepth = 0;
let parenDepth = 0;
for (const ch of css) {
  if (ch === '{') braceDepth++;
  else if (ch === '}') {
    braceDepth--;
    assert.ok(braceDepth >= 0, 'unbalanced closing brace in plugin layout CSS');
  } else if (ch === '(') parenDepth++;
  else if (ch === ')') {
    parenDepth--;
    assert.ok(parenDepth >= 0, 'unbalanced closing paren in plugin layout CSS');
  }
}
assert.strictEqual(braceDepth, 0, 'unclosed brace block in plugin layout CSS');
assert.strictEqual(parenDepth, 0, 'unclosed paren in plugin layout CSS');
assert.ok(!/#[0-9a-fA-F]{3,8}\b/.test(css), 'must not hardcode hex colors (breaks light/dark theme)');
assert.ok(!/\brgba?\s*\(/i.test(css), 'must not hardcode rgb/rgba colors (breaks light/dark theme)');
assert.ok(!/\bhsla?\s*\(/i.test(css), 'must not hardcode hsl/hsla colors (breaks light/dark theme)');

// 4. Verify upstream main.js DOM anchors still match our CSS selectors
const upstreamAnchors = [
  '"aria-label":"Accounts"',
  '"aria-label":"Signed-in accounts"',
  'flex flex-wrap items-center gap-3',
  'min-w-0 flex-1',
  'mt-1 truncate text-sm text-muted-foreground',
  '"Scopes:"',
  'className:"break-all"',
  'placeholder:"Paste code"',
  'data-testid":"mcp-server-browser-sign-in"',
  'data-testid":"mcp-server-row"',
  'data-testid":"plugin-connection-cloud"',
  'id:"plugin-detail-tabpanel"',
  'data-testid":"plugin-context-provider-list"',
  'data-testid":"plugin-permission-default-row"',
  'w-full max-w-4xl mx-auto px-8 py-6',
];
for (const anchor of upstreamAnchors) {
  assert.ok(mainJs.includes(anchor), `upstream main.js anchor missing: ${anchor}`);
}

// 5. Parse CSS into base rules vs @media (max-width: 640px) rules and verify
//    actual flexbox wrapping math across mobile (360/390/430), narrow modal (460),
//    and desktop (1280) viewports.
const mediaMarker = '@media (max-width: 640px) {';
const mediaStart = css.indexOf(mediaMarker);
assert.ok(mediaStart > 0, 'missing @media (max-width: 640px) block');
const baseCss = css.slice(0, mediaStart);
const mobileCss = css.slice(mediaStart + mediaMarker.length, css.lastIndexOf('}'));

function parseRuleProps(cssChunk, selectorSubstring) {
  const props = {};
  const ruleRe = /([^{}]+)\{([^{}]*)\}/g;
  let m;
  while ((m = ruleRe.exec(cssChunk)) !== null) {
    const sel = m[1].replace(/\/\*[\s\S]*?\*\//g, '').trim();
    if (!sel.includes(selectorSubstring)) continue;
    for (const decl of m[2].split(';')) {
      const idx = decl.indexOf(':');
      if (idx === -1) continue;
      const k = decl.slice(0, idx).trim().toLowerCase();
      const v = decl.slice(idx + 1).replace(/!important/i, '').trim();
      if (k) props[k] = v;
    }
  }
  return props;
}

const baseInfoProps = parseRuleProps(baseCss, 'section[aria-label="Accounts"] div.flex.flex-wrap > div.min-w-0.flex-1');
const mobileInfoProps = parseRuleProps(mobileCss, 'section[aria-label="Accounts"] div.flex.flex-wrap > div.min-w-0.flex-1');
const mobileTruncateProps = parseRuleProps(mobileCss, 'section[aria-label="Accounts"] p.truncate');
const baseScopeProps = parseRuleProps(baseCss, 'section[aria-label="Accounts"] ul:not([aria-label]) li.break-all');
const mobileInputProps = parseRuleProps(mobileCss, 'section[aria-label="Accounts"] input[type="text"]');
const mobilePagePadProps = parseRuleProps(mobileCss, 'div.max-w-4xl.px-8:has(#plugin-detail-tabpanel)');

const baseBasisMatch = /^1\s+1\s+(\d+)px$/.exec(baseInfoProps.flex || '');
assert.ok(baseBasisMatch, `expected numeric base flex-basis on Accounts info col, got: ${baseInfoProps.flex}`);
const baseFlexBasis = Number(baseBasisMatch[1]);
assert.ok(baseFlexBasis >= 240 && baseFlexBasis <= 300, `base flex-basis ${baseFlexBasis}px out of sweet spot`);

assert.strictEqual(mobileInfoProps.flex, '1 1 100%', 'mobile Accounts info col must stack full width');
assert.strictEqual(mobileTruncateProps['white-space'], 'normal', 'mobile Used for / Domains must not nowrap-truncate');
assert.strictEqual(mobileTruncateProps['overflow-wrap'], 'anywhere', 'mobile Used for / Domains must wrap cleanly');
assert.strictEqual(baseScopeProps['overflow-wrap'], 'anywhere', 'Scopes URLs must use overflow-wrap: anywhere');
assert.strictEqual(baseScopeProps['word-break'], 'normal', 'Scopes URLs must override aggressive break-all');
assert.ok(/^1\s+1\s+\d+px$/.test(mobileInputProps.flex || ''), 'mobile Paste code input must flex to fill row');
assert.strictEqual(mobileInputProps['min-width'], '0', 'mobile Paste code input must allow shrinking via min-width: 0');
assert.strictEqual(mobilePagePadProps['padding-inline'], '4px', 'mobile Plugin Detail wrapper must reclaim px-8 margin');

// Simulate flexbox wrapping for google OAUTH card (krc = 160px input + 8px gap + 68px Submit = 236px, gap-3 = 12px)
function simulateOAuthCard(viewportWidth, cardInnerWidthOverride) {
  const isMobile = viewportWidth <= 640;
  const outerPadPerSide = isMobile ? (4 + 16) : (32 + 16); // px-8->4px + I3 px-4
  const cardPadPerSide = 12; // p-3
  const containerWidth = cardInnerWidthOverride ?? (viewportWidth - outerPadPerSide * 2 - cardPadPerSide * 2);
  const krcWidth = 236;
  const gap = 12;

  const infoFlexBasis = isMobile ? containerWidth : Math.min(containerWidth, baseFlexBasis);
  const wraps = (infoFlexBasis + gap + krcWidth) > containerWidth;
  const infoFinalWidth = wraps ? containerWidth : (containerWidth - krcWidth - gap);
  const inputFinalWidth = wraps ? (containerWidth - 68 - 8) : 160;
  return { containerWidth, wraps, infoFinalWidth, inputFinalWidth };
}

for (const vw of [360, 390, 430]) {
  const sim = simulateOAuthCard(vw);
  assert.strictEqual(sim.wraps, true, `viewport ${vw}px must wrap controls onto next row`);
  assert.ok(sim.infoFinalWidth >= 290, `viewport ${vw}px info col too narrow: ${sim.infoFinalWidth}px`);
  assert.ok(sim.inputFinalWidth >= 200, `viewport ${vw}px Paste code input too narrow: ${sim.inputFinalWidth}px`);
}

// Narrow modal inside desktop viewport (> 640px) still wraps instead of crushing
const narrowModal = simulateOAuthCard(900, 440);
assert.strictEqual(narrowModal.wraps, true, 'narrow 440px modal on desktop must still wrap');
assert.strictEqual(narrowModal.infoFinalWidth, 440, 'narrow modal info col must get full 440px width');

// Standard wide desktop keeps side-by-side layout intact
const desktop = simulateOAuthCard(1280, 760);
assert.strictEqual(desktop.wraps, false, 'wide desktop OAuth card must remain side-by-side');
assert.strictEqual(desktop.infoFinalWidth, 760 - 236 - 12, 'wide desktop info col must fill remaining width');

console.log('plugin_layout selftest: OK');
EOF
fi
