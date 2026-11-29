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
}
