#!/usr/bin/env bash
# 08_sign.sh - Signs the aligned APK using apksigner (v2/v3 only; v1 disabled for minSdk 24+).
#
# Signing modes (V13):
#   --release : release signing is enforced. A release keystore is mandatory, the git-tracked
#               tools/debug.keystore and the default debug credentials are rejected, and the
#               signing certificate SHA-256 must be pinned via AGY_EXPECTED_CERT_SHA256.
#   --dev     : local/dev signing, debug keystore allowed (unchanged behaviour).
# Mode resolution: --release/--dev flag, then AGY_SIGN_MODE, then a request for release
# enforcement (AGY_REQUIRE_RELEASE_KEYSTORE=1 or a non-empty AGY_EXPECTED_CERT_SHA256).
# Without any of those the script keeps the legacy permissive (dev) behaviour.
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

MODE=""
MODE_SOURCE=""
POSITIONAL=()
for arg in "$@"; do
    case "$arg" in
        --release|-r) MODE="release"; MODE_SOURCE="--release" ;;
        --dev|-d)     MODE="dev";     MODE_SOURCE="--dev" ;;
        *)            POSITIONAL+=("$arg") ;;
    esac
done
if [ "${#POSITIONAL[@]}" -gt 0 ]; then
    set -- "${POSITIONAL[@]}"
else
    set --
fi

if [ -z "$MODE" ]; then
    case "${AGY_SIGN_MODE:-}" in
        release) MODE="release"; MODE_SOURCE="AGY_SIGN_MODE=release" ;;
        dev)     MODE="dev";     MODE_SOURCE="AGY_SIGN_MODE=dev" ;;
        "")      ;;
        *) echo "Error: AGY_SIGN_MODE must be 'release' or 'dev' (got '${AGY_SIGN_MODE}')." >&2; exit 1 ;;
    esac
fi
if [ -z "$MODE" ]; then
    if [ "${AGY_REQUIRE_RELEASE_KEYSTORE:-0}" = "1" ] || [ -n "${AGY_EXPECTED_CERT_SHA256:-}" ]; then
        MODE="release"; MODE_SOURCE="release enforcement requested via env"
    else
        MODE="dev"; MODE_SOURCE="default (no release enforcement requested)"
    fi
fi

ALIGNED_APK="${1:-$BUILD_DIR/aligned.apk}"
OUT_APK="${2:-$DIST_DIR/antigravity.apk}"
KEYSTORE="${3:-${AGY_KEYSTORE_PATH:-$TOOLS_DIR/debug.keystore}}"
KEY_ALIAS="${4:-${AGY_KEY_ALIAS:-androiddebugkey}}"
KEY_PASS="${5:-${AGY_KEY_PASS:-android}}"
STORE_PASS="${6:-${AGY_STORE_PASS:-android}}"
EXPECTED_SHA256="${AGY_EXPECTED_CERT_SHA256:-}"

if [ "$MODE" = "release" ]; then
    # Release mode is fail-closed: signing cannot be silently downgraded to the debug key.
    REQUIRE_RELEASE="1"
else
    REQUIRE_RELEASE="${AGY_REQUIRE_RELEASE_KEYSTORE:-0}"
    echo "[WARN] [08_sign] dev signing mode ($MODE_SOURCE): release keystore enforcement is disabled." >&2
fi

[ -f "$KEYSTORE" ] || { echo "Error: Keystore not found: $KEYSTORE" >&2; exit 1; }

KS_BASE="$(basename "$KEYSTORE")"
if [ "$REQUIRE_RELEASE" = "1" ]; then
    if [ "$KS_BASE" = "debug.keystore" ] || [ "$KEY_ALIAS" = "androiddebugkey" ] || [ "$STORE_PASS" = "android" ] || [ "$KEY_PASS" = "android" ]; then
        echo "Error: AGY_REQUIRE_RELEASE_KEYSTORE=1 forbids signing with debug.keystore/default credentials." >&2
        exit 1
    fi
    if [ -n "${TOOLS_DIR:-}" ] && [ -f "$TOOLS_DIR/debug.keystore" ]; then
        TOOLS_DEBUG_KS="$(cd "$TOOLS_DIR" && pwd)/debug.keystore"
        KS_REAL="$(cd "$(dirname "$KEYSTORE")" && pwd)/$KS_BASE"
        if [ "$KS_REAL" = "$TOOLS_DEBUG_KS" ]; then
            echo "Error: release signing must not use the git-tracked debug keystore ($TOOLS_DEBUG_KS)." >&2
            exit 1
        fi
    fi
fi

if [ "$MODE" = "release" ] && [ -z "$EXPECTED_SHA256" ]; then
    echo "Error: release signing requires AGY_EXPECTED_CERT_SHA256 (pinned signing certificate SHA-256)." >&2
    exit 1
fi

echo "[*] [08_sign] Signing APK with $KS_BASE (alias=$KEY_ALIAS, mode=$MODE, v2/v3 only)..."
mkdir -p "$(dirname "$OUT_APK")"

# Pass passwords via environment variables so they never appear in /proc/<pid>/cmdline.
AGY_SIGN_STORE_PASS="$STORE_PASS" \
AGY_SIGN_KEY_PASS="$KEY_PASS" \
apksigner sign \
    --v1-signing-enabled false \
    --v2-signing-enabled true \
    --v3-signing-enabled true \
    --ks "$KEYSTORE" \
    --ks-key-alias "$KEY_ALIAS" \
    --ks-pass "env:AGY_SIGN_STORE_PASS" \
    --key-pass "env:AGY_SIGN_KEY_PASS" \
    --out "$OUT_APK" \
    "$ALIGNED_APK"

if [ -n "$EXPECTED_SHA256" ]; then
    ACTUAL_SHA256="$(apksigner verify --print-certs "$OUT_APK" | awk '/certificate SHA-256 digest:/ {print tolower($NF); exit}')"
    EXPECTED_NORM="$(printf '%s' "$EXPECTED_SHA256" | tr -d ':' | tr '[:upper:]' '[:lower:]')"
    if [ "$ACTUAL_SHA256" != "$EXPECTED_NORM" ]; then
        echo "Error: Signed APK cert SHA-256 mismatch (got '$ACTUAL_SHA256', expected '$EXPECTED_NORM')" >&2
        rm -f "$OUT_APK" "${OUT_APK}.idsig"
        exit 1
    fi
    echo "[OK] [08_sign] Verified signing cert SHA-256: $ACTUAL_SHA256"
fi

echo "[OK] [08_sign] Signed APK created: $OUT_APK ($(stat -c%s "$OUT_APK") bytes)"
