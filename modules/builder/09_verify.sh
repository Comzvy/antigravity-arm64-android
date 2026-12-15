#!/usr/bin/env bash
# 09_verify.sh - Verifies APK signature scheme and integrity using apksigner.
#
# Modes (V13):
#   --release : asserts the v2/v3 signature schemes, verifies against --min-sdk-version 24 and
#               requires the signing certificate SHA-256 to match AGY_EXPECTED_CERT_SHA256.
#   --dev     : plain verbose verification (unchanged behaviour).
# Mode resolution: --release/--dev flag, then AGY_SIGN_MODE, then a request for release
# enforcement (AGY_REQUIRE_RELEASE_KEYSTORE=1 or a non-empty AGY_EXPECTED_CERT_SHA256).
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

APK="${1:-$DIST_DIR/antigravity.apk}"
MIN_SDK="${AGY_MIN_SDK_VERSION:-24}"
EXPECTED_SHA256="${AGY_EXPECTED_CERT_SHA256:-}"

echo "[*] [09_verify] Verifying APK signature (mode=$MODE)..."
[ -f "$APK" ] || { echo "Error: APK not found: $APK" >&2; exit 1; }

if [ "$MODE" != "release" ]; then
    echo "[WARN] [09_verify] dev verify mode ($MODE_SOURCE): signature scheme/cert assertions are disabled." >&2
    apksigner verify --verbose "$APK"
    if [ -n "$EXPECTED_SHA256" ]; then
        ACTUAL_SHA256="$(apksigner verify --print-certs "$APK" | awk '/certificate SHA-256 digest:/ {print tolower($NF); exit}')"
        EXPECTED_NORM="$(printf '%s' "$EXPECTED_SHA256" | tr -d ':' | tr '[:upper:]' '[:lower:]')"
        if [ "$ACTUAL_SHA256" != "$EXPECTED_NORM" ]; then
            echo "Error: APK cert SHA-256 mismatch (got '$ACTUAL_SHA256', expected '$EXPECTED_NORM')." >&2
            exit 1
        fi
        echo "[OK] [09_verify] Verified signing cert SHA-256: $ACTUAL_SHA256"
    fi
    echo "[SUCCESS] [09_verify] APK verification PASSED: $APK"
    exit 0
fi

# --- release mode: fail-closed assertions ---
if [ -z "$EXPECTED_SHA256" ]; then
    echo "Error: release verification requires AGY_EXPECTED_CERT_SHA256 (pinned signing certificate SHA-256)." >&2
    exit 1
fi
if ! [[ "$MIN_SDK" =~ ^[0-9]+$ ]]; then
    echo "Error: AGY_MIN_SDK_VERSION must be an integer (got '$MIN_SDK')." >&2
    exit 1
fi

if ! VERIFY_OUT="$(apksigner verify --verbose --min-sdk-version "$MIN_SDK" "$APK")"; then
    echo "Error: apksigner verify failed for $APK (min-sdk-version $MIN_SDK)." >&2
    printf '%s\n' "$VERIFY_OUT" >&2
    exit 1
fi
printf '%s\n' "$VERIFY_OUT"

assert_scheme() {
    local label="$1" pattern="$2" expected="$3" line
    line="$(printf '%s\n' "$VERIFY_OUT" | grep -F -- "$pattern" | head -n1 || true)"
    if [ -z "$line" ]; then
        echo "Error: apksigner output is missing the $label scheme line; cannot assert the signature scheme." >&2
        exit 1
    fi
    case "$line" in
        *": $expected") ;;
        *) echo "Error: expected $label scheme = $expected, got '$line'." >&2; exit 1 ;;
    esac
}

assert_scheme "v1" "Verified using v1 scheme (JAR signing):" "false"
assert_scheme "v2" "Verified using v2 scheme (APK Signature Scheme v2):" "true"
assert_scheme "v3" "Verified using v3 scheme (APK Signature Scheme v3):" "true"

ACTUAL_SHA256="$(apksigner verify --print-certs "$APK" | awk '/certificate SHA-256 digest:/ {print tolower($NF); exit}')"
EXPECTED_NORM="$(printf '%s' "$EXPECTED_SHA256" | tr -d ':' | tr '[:upper:]' '[:lower:]')"
if [ -z "$ACTUAL_SHA256" ]; then
    echo "Error: unable to read the signing certificate SHA-256 from $APK." >&2
    exit 1
fi
if [ "$ACTUAL_SHA256" != "$EXPECTED_NORM" ]; then
    echo "Error: APK cert SHA-256 mismatch (got '$ACTUAL_SHA256', expected '$EXPECTED_NORM')." >&2
    exit 1
fi

echo "[OK] [09_verify] v2/v3 asserted, min-sdk $MIN_SDK, cert SHA-256 $ACTUAL_SHA256"
echo "[SUCCESS] [09_verify] APK verification PASSED: $APK"
