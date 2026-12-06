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

echo -e "${BLUE}>>> [1/9] Checking bundled core TLS certificate expiry...${NC}"
CERT_FILE="$PROJECT_ROOT/app/src/main/res/raw/agy_core_cert.pem"
[ -f "$CERT_FILE" ] || { echo "[ERROR] Missing bundled TLS cert: $CERT_FILE" >&2; exit 1; }
if command -v openssl >/dev/null 2>&1; then
    CERT_END="$(openssl x509 -in "$CERT_FILE" -noout -enddate)"
    if ! openssl x509 -in "$CERT_FILE" -noout -checkend $((30 * 86400)); then
        echo "[ERROR] Bundled TLS cert expired or expires within 30 days ($CERT_END)" >&2
        exit 1
    fi
    if ! openssl x509 -in "$CERT_FILE" -noout -checkend $((60 * 86400)); then
        echo "[WARNING] Bundled TLS cert expires within 60 days ($CERT_END)" >&2
    fi
    echo "[OK] Bundled TLS cert valid for >30 days ($CERT_END)"
else
    python3 -B - "$CERT_FILE" <<'PY'
import ssl, sys, time
cert_path = sys.argv[1]
info = ssl._ssl._test_decode_cert(cert_path)
not_after = info.get("notAfter")
if not not_after:
    print(f"[ERROR] Unable to read notAfter from {cert_path}", file=sys.stderr)
    sys.exit(1)
remaining = ssl.cert_time_to_seconds(not_after) - time.time()
days = int(remaining // 86400)
if remaining < 30 * 86400:
    print(f"[ERROR] Bundled TLS cert expired or expires within 30 days (notAfter={not_after}, {days}d left)", file=sys.stderr)
    sys.exit(1)
if remaining < 60 * 86400:
    print(f"[WARNING] Bundled TLS cert expires within 60 days (notAfter={not_after}, {days}d left)", file=sys.stderr)
print(f"[OK] Bundled TLS cert valid for >30 days (notAfter={not_after}, {days}d left)")
PY
fi

echo -e "\n${BLUE}>>> [2/9] Testing modules/core...${NC}"
bash "$PROJECT_ROOT/modules/core/tests/run_all.sh"

echo -e "\n${BLUE}>>> [3/9] Testing modules/patches...${NC}"
bash "$PROJECT_ROOT/modules/patches/tests/run_all.sh"

echo -e "\n${BLUE}>>> [4/9] Testing modules/io...${NC}"
bash "$PROJECT_ROOT/modules/io/tests/run_all.sh"

echo -e "\n${BLUE}>>> [5/9] Testing modules/env...${NC}"
bash "$PROJECT_ROOT/modules/env/tests/run_all.sh"

echo -e "\n${BLUE}>>> [6/9] Testing modules/builder...${NC}"
bash "$PROJECT_ROOT/modules/builder/tests/run_all.sh"

echo -e "\n${BLUE}>>> [7/9] Testing web bundles & patches...${NC}"
PYTHONDONTWRITEBYTECODE=1 bash "$PROJECT_ROOT/web/tests/selftest.sh"

echo -e "\n${BLUE}>>> [8/9] Testing rust workspace (cargo test)...${NC}"
if [ -z "${CARGO_TARGET_DIR:-}" ] && [[ "$PROJECT_ROOT" == /storage/* ]]; then
    TMP_BASE="${TMPDIR:-${HOME:-/tmp}/.tmp}"
    mkdir -p "$TMP_BASE"
    CARGO_TEST_TMP="$(mktemp -d "$TMP_BASE/agy-cargo-test.XXXXXX")"
    CARGO_TARGET_DIR="$CARGO_TEST_TMP" cargo test --manifest-path "$PROJECT_ROOT/rust/Cargo.toml"
else
    cargo test --manifest-path "$PROJECT_ROOT/rust/Cargo.toml"
fi

echo -e "\n${BLUE}>>> [9/9] Running Live E2E Server & Runtime Test...${NC}"
bash "$PROJECT_ROOT/modules/runner/test_e2e.sh"

echo -e "\n${GREEN}================================================================${NC}"
echo -e "${GREEN}  ALL MODULES IN ANTIGRAVITY V2 FULLY VERIFIED AND PASSING!     ${NC}"
echo -e "${GREEN}================================================================${NC}\n"
