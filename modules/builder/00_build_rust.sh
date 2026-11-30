#!/usr/bin/env bash
# 00_build_rust.sh - Compiles native ARMv8.0-A Rust binaries and libagy_native.so.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="${PROJECT_ROOT:-$(cd "$SCRIPT_DIR/../.." && pwd)}"
RUST_DIR="$PROJECT_ROOT/rust"
OVERLAY_BIN="$PROJECT_ROOT/env/overlay/bin"
JNILIBS_DIR="$PROJECT_ROOT/app/src/main/jniLibs/arm64-v8a"
TARGET="aarch64-linux-android"

if ! command -v cargo >/dev/null 2>&1; then
    echo "[ERROR] cargo not found in PATH" >&2
    exit 1
fi

# Auto-detect linker for aarch64-linux-android (Termux/AGY on-device vs CI NDK)
if [ -z "${CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER:-}" ]; then
    if command -v aarch64-linux-android-clang >/dev/null 2>&1; then
        export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="aarch64-linux-android-clang"
    elif [ -n "${ANDROID_NDK_HOME:-}" ] && [ -d "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" ]; then
        NDK_BIN="$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -maxdepth 3 -name "aarch64-linux-android24-clang" -type f | head -n 1)"
        if [ -n "$NDK_BIN" ]; then
            export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$NDK_BIN"
            export CC_aarch64_linux_android="$NDK_BIN"
        fi
    fi
fi

echo "[*] [00_build_rust] Building Rust workspace ($TARGET, ARMv8.0-A -lse)..."
cargo build --manifest-path "$RUST_DIR/Cargo.toml" --release --target "$TARGET"

OUT_DIR="$RUST_DIR/target/$TARGET/release"
mkdir -p "$OVERLAY_BIN" "$JNILIBS_DIR"

for bin in agy-daemon agy-fix-paths agy-notify agy-upgrade; do
    if [ ! -f "$OUT_DIR/$bin" ]; then
        echo "[ERROR] Missing compiled Rust binary: $OUT_DIR/$bin" >&2
        exit 1
    fi
    cp -f "$OUT_DIR/$bin" "$OVERLAY_BIN/$bin"
    chmod 0755 "$OVERLAY_BIN/$bin"
    echo "  [OK] $OVERLAY_BIN/$bin ($(stat -c%s "$OVERLAY_BIN/$bin") bytes)"
done

SO_SRC="$OUT_DIR/libagy_native.so"
if [ ! -f "$SO_SRC" ]; then
    echo "[ERROR] Missing compiled JNI library: $SO_SRC" >&2
    exit 1
fi
cp -f "$SO_SRC" "$JNILIBS_DIR/libagy_native.so"
chmod 0755 "$JNILIBS_DIR/libagy_native.so"
echo "  [OK] $JNILIBS_DIR/libagy_native.so ($(stat -c%s "$JNILIBS_DIR/libagy_native.so") bytes)"

# Verify dynamic dependencies only use standard Android Bionic libs
if command -v readelf >/dev/null 2>&1; then
    for artifact in "$OVERLAY_BIN/agy-daemon" "$OVERLAY_BIN/agy-fix-paths" "$OVERLAY_BIN/agy-notify" "$OVERLAY_BIN/agy-upgrade" "$JNILIBS_DIR/libagy_native.so"; do
        bad_deps="$(readelf -d "$artifact" 2>/dev/null | grep '(NEEDED)' | grep -vE 'libc\.so|libdl\.so|libm\.so' || true)"
        if [ -n "$bad_deps" ]; then
            echo "[ERROR] Unexpected shared library dependency in $artifact:" >&2
            echo "$bad_deps" >&2
            exit 1
        fi
    done
    echo "  [OK] Verified Bionic-only NEEDED libraries (libc.so, libdl.so, libm.so)"
fi

# Refresh env/dist/env if overlay changed
if [ -f "$PROJECT_ROOT/env/build.sh" ]; then
    echo "[*] [00_build_rust] Refreshing env assets..."
    bash "$PROJECT_ROOT/env/build.sh" assets
fi
