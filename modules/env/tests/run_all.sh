#!/usr/bin/env bash
# run_all.sh - Runs syntax validation and all unit tests for modules/env.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ENV_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

GREEN='\033[0;32m'
RED='\033[0;31m'
BLUE='\033[0;34m'
NC='\033[0m'

echo -e "${BLUE}=== [1/2] Syntax Validation (Python & Shell) ===${NC}"

python3 -B - "$ENV_ROOT" <<'PY'
import ast, pathlib, sys
count = 0
for p in sorted(pathlib.Path(sys.argv[1]).rglob("*.py")):
    ast.parse(p.read_text(encoding="utf-8"), filename=str(p))
    count += 1
print(f"  [OK] ast.parse: {sys.argv[1]} ({count} files)")
PY

find "$ENV_ROOT" -name "*.sh" | while read -r shfile; do
    bash -n "$shfile"
    echo "  [OK] bash -n: $(basename "$shfile")"
done

echo -e "\n${BLUE}=== [2/2] Running Python Unit Tests ===${NC}"
for test_file in "$SCRIPT_DIR"/test_*.py; do
    echo -e "${BLUE}--> Running $(basename "$test_file")...${NC}"
    python3 -B "$test_file"
done

echo -e "\n${GREEN}=== ALL ENV MODULE TESTS PASSED (Level 999999+1) ===${NC}\n"
