#!/usr/bin/env bash
# run_all.sh - Runs syntax validation and tests for modules/builder.
set -euo pipefail

if ! command -v javac >/dev/null 2>&1 || ! command -v java >/dev/null 2>&1; then
    for jvm_bin in \
        "${JAVA_HOME:-}/bin" \
        "${PREFIX:-}/lib/jvm"/*/bin \
        "${HOME:-}/usr/lib/jvm"/*/bin; do
        if [ -x "$jvm_bin/javac" ] && [ -x "$jvm_bin/java" ]; then
            export PATH="$jvm_bin:$PATH"
            export JAVA_HOME="${JAVA_HOME:-$(cd "$jvm_bin/.." && pwd)}"
            break
        fi
    done
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BUILDER_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"

GREEN='\033[0;32m'
BLUE='\033[0;34m'
NC='\033[0m'

echo -e "${BLUE}=== [1/2] Syntax Validation (Python & Shell) ===${NC}"
python3 -B - "$BUILDER_DIR" <<'PY'
import ast, pathlib, sys
count = 0
for p in sorted(pathlib.Path(sys.argv[1]).rglob("*.py")):
    ast.parse(p.read_text(encoding="utf-8"), filename=str(p))
    count += 1
print(f"  [OK] ast.parse: {sys.argv[1]} ({count} files)")
PY

find "$BUILDER_DIR" -name "*.sh" | while read -r shfile; do
    bash -n "$shfile"
    echo "  [OK] bash -n: $(basename "$shfile")"
done

echo -e "\n${BLUE}=== [2/2] Running Python Unit Tests ===${NC}"
for test_file in "$SCRIPT_DIR"/test_*.py; do
    echo -e "${BLUE}--> Running $(basename "$test_file")...${NC}"
    python3 -B "$test_file"
done

echo -e "\n${GREEN}=== ALL BUILDER MODULE TESTS PASSED ===${NC}\n"
