#!/usr/bin/env bash
# test_all_modules.sh - Master test runner for the complete Antigravity v2 modular project.

set -euo pipefail

export PYTHONDONTWRITEBYTECODE=1

PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

CARGO_TEST_TMP=""
cleanup() {
    if [ -n "$CARGO_TEST_TMP" ] && [ -d "$CARGO_TEST_TMP" ]; then
        rm -rf "$CARGO_TEST_TMP"
    fi
}
trap cleanup EXIT

GREEN='\033[0;32m'
BLUE='\033[0;34m'
NC='\033[0m'

echo -e "\n${BLUE}================================================================${NC}"
echo -e "${BLUE}  ANTIGRAVITY V2 - FULL MODULAR TEST SUITE (Level 999999+1)     ${NC}"
echo -e "${BLUE}================================================================${NC}\n"

echo -e "${BLUE}>>> [1/8] Testing modules/core...${NC}"
bash "$PROJECT_ROOT/modules/core/tests/run_all.sh"

echo -e "\n${BLUE}>>> [2/8] Testing modules/patches...${NC}"
bash "$PROJECT_ROOT/modules/patches/tests/run_all.sh"

echo -e "\n${BLUE}>>> [3/8] Testing modules/io...${NC}"
bash "$PROJECT_ROOT/modules/io/tests/run_all.sh"

echo -e "\n${BLUE}>>> [4/8] Testing modules/env...${NC}"
bash "$PROJECT_ROOT/modules/env/tests/run_all.sh"

echo -e "\n${BLUE}>>> [5/8] Testing modules/builder...${NC}"
bash "$PROJECT_ROOT/modules/builder/tests/run_all.sh"

echo -e "\n${BLUE}>>> [6/8] Testing web bundles & patches...${NC}"
PYTHONDONTWRITEBYTECODE=1 bash "$PROJECT_ROOT/web/tests/selftest.sh"

echo -e "\n${BLUE}>>> [7/8] Testing rust workspace (cargo test)...${NC}"
if [ -z "${CARGO_TARGET_DIR:-}" ] && [[ "$PROJECT_ROOT" == /storage/* ]]; then
    TMP_BASE="${TMPDIR:-${HOME:-/tmp}/.tmp}"
    mkdir -p "$TMP_BASE"
    CARGO_TEST_TMP="$(mktemp -d "$TMP_BASE/agy-cargo-test.XXXXXX")"
    CARGO_TARGET_DIR="$CARGO_TEST_TMP" cargo test --manifest-path "$PROJECT_ROOT/rust/Cargo.toml"
else
    cargo test --manifest-path "$PROJECT_ROOT/rust/Cargo.toml"
fi

echo -e "\n${BLUE}>>> [8/8] Running Live E2E Server & Runtime Test...${NC}"
bash "$PROJECT_ROOT/modules/runner/test_e2e.sh"

echo -e "\n${GREEN}================================================================${NC}"
echo -e "${GREEN}  ALL MODULES IN ANTIGRAVITY V2 FULLY VERIFIED AND PASSING!     ${NC}"
echo -e "${GREEN}================================================================${NC}\n"
