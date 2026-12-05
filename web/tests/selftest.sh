#!/usr/bin/env bash
# Build web assets on a disposable copy and prove upstream main.js stays intact.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP_DIR="${TMPDIR:-${HOME:-.}/.tmp}"
mkdir -p "$TMP_DIR"
TMP="$(mktemp -d "$TMP_DIR/agy-web-test.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT
cp -a "$ROOT/web" "$TMP/web"
before="$(sha256sum "$TMP/web/main.js" | cut -d' ' -f1)"
bash "$TMP/web/build.sh"
after="$(sha256sum "$TMP/web/main.js" | cut -d' ' -f1)"
[ "$before" = "$after" ] || { echo "web/build.sh modified source main.js" >&2; exit 1; }
[ -s "$TMP/web/generated/main.js" ] || { echo "generated/main.js missing" >&2; exit 1; }
grep -Fq 'src="./generated/main.js"' "$TMP/web/index.html"

# Verify no double IIFE wrappers in generated bundles (excluding vendor main.js)
for f in "$TMP"/web/generated/boot/*.js "$TMP"/web/generated/patches/*.js; do
    [ -f "$f" ] || continue
    if awk '
        BEGIN { iife_opens = 0; in_block = 0 }
        {
            line = $0
            if (in_block) {
                if (line ~ /\*\//) { sub(/^.*\*\//, "", line); in_block = 0 }
                else next
            }
            if (line ~ /\/\*/) { sub(/\/\*.*$/, "", line); in_block = 1 }
            sub(/^[ \t]+/, "", line)
            if (line ~ /^\(function/) iife_opens++
        }
        END { if (iife_opens > 1) exit 0; exit 1 }
    ' "$f"; then
        echo "Double IIFE wrapper detected in $f" >&2
        exit 1
    fi
done

# Orchestrator rows must not read v.kind after v is reassigned to icon details (blank-screen crash).
if grep -Fq '_isP=_showHyb&&(v.kind===' "$TMP/web/generated/main.js"; then
    echo "Hybrid orchestrator row regressed: reads v.kind after v was reassigned" >&2
    exit 1
fi
grep -Fq '_isFam=v.kind===' "$TMP/web/generated/main.js" || {
    echo "Hybrid orchestrator row fix missing (_isFam snapshot not found)" >&2; exit 1; }
grep -Fq '_showB&&_bR.length>0' "$TMP/web/generated/main.js" || {
    echo "BYOK-only orchestrator rows gating missing (_showB not found)" >&2; exit 1; }

# Welcome screen must render a single "Without Account" button instead of legacy dual BYOK buttons.
grep -Fq 'Without Account' "$TMP/web/generated/patches/ai_models_menu.js" || {
    echo "Welcome screen 'Without Account' button missing in generated/patches/ai_models_menu.js" >&2; exit 1; }
if grep -Fq 'Use API Key (No Google Login)' "$TMP/web/generated/patches/ai_models_menu.js"; then
    echo "Legacy 'Use API Key (No Google Login)' button still present in generated/patches/ai_models_menu.js" >&2
    exit 1
fi
if grep -Fq 'Skip Login (BYOK Mode)' "$TMP/web/generated/patches/ai_models_menu.js"; then
    echo "Legacy 'Skip Login (BYOK Mode)' button still present in generated/patches/ai_models_menu.js" >&2
    exit 1
fi
if grep -Fq 'data-agy-ai-skip-btn' "$TMP/web/generated/patches/ai_models_menu.js"; then
    echo "Legacy data-agy-ai-skip-btn marker still present in generated/patches/ai_models_menu.js" >&2
    exit 1
fi
grep -Fq "'Use API Key'" "$TMP/web/generated/patches/ai_models_menu.js" || {
    echo "Inline 'Use API Key' button missing in generated/patches/ai_models_menu.js" >&2; exit 1; }

# Side Question "Insert into main conversation" must persist draft while occluded and close mobile/popover sheet.
grep -Fq '__agSideQuestionInsertPatch' "$TMP/web/generated/main.js" || {
    echo "Side Question insert patch missing (__agSideQuestionInsertPatch not found)" >&2; exit 1; }

if command -v node >/dev/null 2>&1; then
    node - "$TMP/web/generated/main.js" <<'EOF'
const fs = require('fs');
const vm = require('vm');
const assert = require('assert');
const code = fs.readFileSync(process.argv[2], 'utf8');
const start = code.indexOf('function Wid(){');
assert.ok(start !== -1, 'function Wid not found');
const end = code.indexOf('};function p3(', start);
assert.ok(end !== -1, 'end of function Wid not found');
const widSrc = code.slice(start, end + 1);

function runCase({ presentation, initialDraft, staleEditorNodes, media }) {
  const drafts = {};
  if (initialDraft) drafts['c1'] = initialDraft;
  let editorNodes = staleEditorNodes ? [...staleEditorNodes] : [];
  let closedScope = null;
  let maximized = presentation === 'maximized';
  const dispatched = [];

  const editor = {
    _rootElement: { contains: () => false },
    setEditorState(state) {
      editorNodes = [...state.root.children];
    },
    update(fn) {
      fn();
    },
    getEditorState() {
      return { toJSON: () => ({ root: { children: [...editorNodes] } }) };
    },
  };
  const inputRef = { current: { lexicalRef: { current: editor }, getMediaAttachments: () => media || [] } };
  const o3 = new Map([['c1', new Set([inputRef])]]);
  const panelScope = { kind: 'cascadeId', cascadeId: 'c1' };

  const ctx = {
    F: { useCallback: (fn) => fn },
    Zp: () => () => {},
    am: () => ({
      getState: () => ({ inputDrafts: { drafts } }),
      dispatch: (act) => {
        dispatched.push(act);
        if (act.type === 'setInputDraft') drafts[act.payload.scope] = act.payload.draft;
        if (act.type === 'setSidePanelMaximized') maximized = act.payload;
      },
    }),
    SZ: () => (ps) => { closedScope = ps; },
    SP: () => panelScope,
    KOc: () => presentation,
    o3,
    tw: (_ed, json) => json,
    Cw: () => ({ setDirection() {}, clear() { editorNodes = []; } }),
    H0a: (_ed, items) => { editorNodes.push(...items); },
    hB: (json) => json,
    jzd: (m) => [...m],
    b1a: (payload) => ({ type: 'setInputDraft', payload }),
    fu: (payload) => ({ type: 'setSidePanelMaximized', payload }),
    document: { activeElement: null },
  };
  vm.createContext(ctx);
  vm.runInContext(widSrc, ctx);
  const insert = ctx.Wid();
  const ok = insert('c1', [{ type: 'sideQuestionQuote', text: 'Answer' }]);
  assert.strictEqual(ok, true, `Wid() should return true for ${presentation}`);

  // Simulate kzd.onReveal() overwriting the Lexical editor from Redux inputDrafts when un-occluded.
  const isOccluded = presentation === 'stacked' || presentation === 'popover' || presentation === 'maximized';
  if (isOccluded) {
    const saved = drafts['c1'];
    editorNodes = saved ? [...saved.editorStateJson.root.children] : [];
  }
  return { editorNodes, drafts, closedScope, maximized, dispatched };
}

// 1. Mobile bottom sheet ("stacked"): persists inserted item across onReveal() and closes sheet.
const stacked = runCase({ presentation: 'stacked', initialDraft: undefined, staleEditorNodes: [] });
assert.strictEqual(stacked.editorNodes.length, 1, 'stacked: inserted quote must survive onReveal');
assert.strictEqual(stacked.editorNodes[0].text, 'Answer');
assert.deepStrictEqual(stacked.closedScope, { kind: 'cascadeId', cascadeId: 'c1' }, 'stacked: must close bottom sheet');

// 2. Narrow desktop popover ("popover"): appends to existing draft, survives onReveal(), and closes popover.
const popover = runCase({
  presentation: 'popover',
  initialDraft: { editorStateJson: { root: { children: [{ type: 'text', text: 'Existing' }] } }, media: ['img1'] },
  staleEditorNodes: [],
});
assert.strictEqual(popover.editorNodes.length, 2, 'popover: must preserve existing draft and append quote');
assert.strictEqual(popover.editorNodes[0].text, 'Existing');
assert.strictEqual(popover.editorNodes[1].text, 'Answer');
assert.deepStrictEqual(popover.drafts['c1'].media, ['img1'], 'popover: must preserve media attachments');
assert.deepStrictEqual(popover.closedScope, { kind: 'cascadeId', cascadeId: 'c1' }, 'popover: must close drawer');

// 3. Maximized aux pane ("maximized"): persists quote and unmaximizes instead of closing aux pane.
const max = runCase({ presentation: 'maximized', initialDraft: undefined, staleEditorNodes: [{ type: 'stale' }] });
assert.strictEqual(max.editorNodes.length, 1, 'maximized: must clear stale editor and persist quote');
assert.strictEqual(max.editorNodes[0].text, 'Answer');
assert.strictEqual(max.maximized, false, 'maximized: must unmaximize to docked view');
assert.strictEqual(max.closedScope, null, 'maximized: must not close aux pane');

// 4. Docked side-by-side ("docked"): inserts directly without closing or unmaximizing.
const docked = runCase({ presentation: 'docked', initialDraft: undefined, staleEditorNodes: [{ type: 'text', text: 'Keep' }] });
assert.strictEqual(docked.editorNodes.length, 2, 'docked: must append directly to live editor');
assert.strictEqual(docked.closedScope, null, 'docked: must keep aux pane open');
assert.strictEqual(docked.dispatched.length, 0, 'docked: must not dispatch occluded sync/close actions');
EOF
fi

echo "web build selftest: OK"
