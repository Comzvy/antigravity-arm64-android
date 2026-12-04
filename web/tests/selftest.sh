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

echo "web build selftest: OK"
