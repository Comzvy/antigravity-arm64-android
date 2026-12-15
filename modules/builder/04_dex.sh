#!/usr/bin/env bash
# 04_dex.sh - Converts compiled Java bytecode into classes.dex via D8/R8.
set -euo pipefail

if ! command -v java >/dev/null 2>&1; then
    for jvm_bin in \
        "${JAVA_HOME:-}/bin" \
        "${PREFIX:-}/lib/jvm"/*/bin \
        "${HOME:-}/usr/lib/jvm"/*/bin; do
        if [ -x "$jvm_bin/java" ]; then
            export PATH="$jvm_bin:$PATH"
            export JAVA_HOME="${JAVA_HOME:-$(cd "$jvm_bin/.." && pwd)}"
            break
        fi
    done
fi

DEX_DIR="${1:-$BUILD_DIR/dex}"
OBJ_DIR="${2:-$BUILD_DIR/obj}"
R8_JAR="${3:-$TOOLS_DIR/r8.jar}"
ANDROID_JAR="${4:-$TOOLS_DIR/android.jar}"
MIN_API="${5:-24}"

BUILD_DIR="${BUILD_DIR:-$(dirname "$OBJ_DIR")}"
CLASS_LIST="$BUILD_DIR/class_files.txt"

echo "[*] [04_dex] Running D8 dexer..."
mkdir -p "$DEX_DIR" "$BUILD_DIR"

# D8 @argfile reads one raw path per line without whitespace splitting (quotes are treated literally),
# so unquoted one-per-line entries safely preserve paths containing spaces while avoiding ARG_MAX.
find "$OBJ_DIR" -type f -name '*.class' | LC_ALL=C sort > "$CLASS_LIST"
[ -s "$CLASS_LIST" ] || { echo "Error: no class files found under $OBJ_DIR" >&2; exit 1; }

java -cp "$R8_JAR" com.android.tools.r8.D8 \
    --output "$DEX_DIR" \
    --lib "$ANDROID_JAR" \
    --min-api "$MIN_API" \
    "@$CLASS_LIST"

[ -f "$DEX_DIR/classes.dex" ] || { echo "Error: D8 did not produce classes.dex" >&2; exit 1; }
echo "[OK] [04_dex] Produced $(stat -c%s "$DEX_DIR/classes.dex") bytes classes.dex"
