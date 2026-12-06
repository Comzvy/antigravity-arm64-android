#!/usr/bin/env bash
# 08_sign.sh - Signs the aligned APK using apksigner and debug.keystore (v2/v3 only; v1 disabled for minSdk 24+).
set -euo pipefail

ALIGNED_APK="${1:-$BUILD_DIR/aligned.apk}"
OUT_APK="${2:-$DIST_DIR/antigravity.apk}"
KEYSTORE="${3:-$TOOLS_DIR/debug.keystore}"
KEY_ALIAS="${4:-androiddebugkey}"
KEY_PASS="${5:-android}"
STORE_PASS="${6:-android}"

echo "[*] [08_sign] Signing APK with debug.keystore (v2/v3 only)..."
mkdir -p "$(dirname "$OUT_APK")"

apksigner sign \
    --v1-signing-enabled false \
    --v2-signing-enabled true \
    --v3-signing-enabled true \
    --ks "$KEYSTORE" \
    --ks-key-alias "$KEY_ALIAS" \
    --ks-pass "pass:$STORE_PASS" \
    --key-pass "pass:$KEY_PASS" \
    --out "$OUT_APK" \
    "$ALIGNED_APK"

echo "[OK] [08_sign] Signed APK created: $OUT_APK ($(stat -c%s "$OUT_APK") bytes)"
