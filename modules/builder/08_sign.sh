#!/usr/bin/env bash
# 08_sign.sh - Signs the aligned APK using apksigner (v2/v3 only; v1 disabled for minSdk 24+).
set -euo pipefail

ALIGNED_APK="${1:-$BUILD_DIR/aligned.apk}"
OUT_APK="${2:-$DIST_DIR/antigravity.apk}"
KEYSTORE="${3:-${AGY_KEYSTORE_PATH:-$TOOLS_DIR/debug.keystore}}"
KEY_ALIAS="${4:-${AGY_KEY_ALIAS:-androiddebugkey}}"
KEY_PASS="${5:-${AGY_KEY_PASS:-android}}"
STORE_PASS="${6:-${AGY_STORE_PASS:-android}}"
REQUIRE_RELEASE="${AGY_REQUIRE_RELEASE_KEYSTORE:-0}"
EXPECTED_SHA256="${AGY_EXPECTED_CERT_SHA256:-}"

[ -f "$KEYSTORE" ] || { echo "Error: Keystore not found: $KEYSTORE" >&2; exit 1; }

if [ "$REQUIRE_RELEASE" = "1" ]; then
    KS_BASE="$(basename "$KEYSTORE")"
    if [ "$KS_BASE" = "debug.keystore" ] || [ "$KEY_ALIAS" = "androiddebugkey" ] || [ "$STORE_PASS" = "android" ] || [ "$KEY_PASS" = "android" ]; then
        echo "Error: AGY_REQUIRE_RELEASE_KEYSTORE=1 forbids signing with debug.keystore/default credentials." >&2
        exit 1
    fi
fi

echo "[*] [08_sign] Signing APK with $(basename "$KEYSTORE") (alias=$KEY_ALIAS, v2/v3 only)..."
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
