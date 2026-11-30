package com.agy.nativebridge;

/**
 * JNI bridge to libagy_native.so (Rust ARMv8.0-A native accelerators).
 * Every method has a safe Java fallback if the native library is unavailable.
 */
public final class AgyNative {

    private static final boolean LOADED;

    static {
        boolean ok = false;
        try {
            System.loadLibrary("agy_native");
            ok = true;
        } catch (Throwable ignored) {
        }
        LOADED = ok;
    }

    private AgyNative() {
    }

    public static boolean isAvailable() {
        return LOADED;
    }

    public static native String nativeSha256File(String path);

    public static native boolean nativeKillOrphanCores(int myPid);

    public static native int nativePrepareEnvTree(String rootDir, String targetPrefix);

    public static native String nativeSafeUrl(String url);

    public static native String nativeRedactLine(String line);

    public static native String nativeLogRedact(String line);

    public static native String nativeNormalizeRemoteUrl(String raw);

    public static native String nativeExtractInstanceId(String raw);

    /**
     * Permanent extensible Rust feature dispatcher. New pure-logic/crypto/protocol/fs
     * features live in rust/libagy_native/src/features/<name>.rs without adding new JNI glue.
     */
    public static native String nativeDispatch(String feature, String action, String payloadJson);

    public static native String nativeVersion();
}
