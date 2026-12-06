package com.agy.net;

import java.io.FileDescriptor;
import java.lang.reflect.Method;
import java.net.Socket;

/**
 * Pure-Java Linux TCP keepalive & user-timeout tuner shared by {@code CloudCodeHybridProxy}
 * and {@code LoopbackHttpProxy}.
 *
 * <p>Deliberately free of {@code android.*} compile-time imports so JVM unit tests run
 * directly without the Android runtime while Android devices tune real kernel socket FDs
 * via {@code android.system.Os.setsockoptInt}.
 */
public final class TcpKeepAlive {

    /** Idle seconds before kernel sends first TCP keepalive probe (Android default is 7200s). */
    public static final int TCP_KEEPIDLE_SEC = 30;
    /** Seconds between unacknowledged TCP keepalive probes. */
    public static final int TCP_KEEPINTVL_SEC = 10;
    /** Unacknowledged TCP keepalive probes before failing a dead half-open peer (~60s total). */
    public static final int TCP_KEEPCNT_PROBES = 3;
    /** Linux TCP_USER_TIMEOUT in milliseconds (caps unacked retransmission/probe stall at 60s). */
    public static final int TCP_USER_TIMEOUT_MS = 60_000;

    public static final String MODE_ANDROID_OS = "android-os";
    public static final String MODE_JDK_EXTENDED = "jdk-extended";
    public static final String MODE_DEFAULT_ONLY = "default-only";

    // Linux ABI socket option constants (identical across arm64/arm/x86/x86_64).
    private static final int LINUX_IPPROTO_TCP = 6;
    private static final int LINUX_TCP_KEEPIDLE = 4;
    private static final int LINUX_TCP_KEEPINTVL = 5;
    private static final int LINUX_TCP_KEEPCNT = 6;
    private static final int LINUX_TCP_USER_TIMEOUT = 18;

    private TcpKeepAlive() {
    }

    /** Functional hook for setting integer socket options (unit-testable outside Android). */
    public interface IntSockOptSetter {
        void set(int level, int option, int value) throws Exception;
    }

    /**
     * Applies Linux TCP keepalive & user-timeout options via the supplied {@code setsockoptInt}
     * callback: {@code TCP_KEEPIDLE=30s}, {@code TCP_KEEPINTVL=10s}, {@code TCP_KEEPCNT=3},
     * and best-effort {@code TCP_USER_TIMEOUT=60000ms}.
     *
     * @return {@code true} if the three core keepalive options were applied successfully.
     */
    public static boolean applyLinuxOptions(IntSockOptSetter setter) {
        if (setter == null) {
            return false;
        }
        try {
            setter.set(LINUX_IPPROTO_TCP, LINUX_TCP_KEEPIDLE, TCP_KEEPIDLE_SEC);
            setter.set(LINUX_IPPROTO_TCP, LINUX_TCP_KEEPINTVL, TCP_KEEPINTVL_SEC);
            setter.set(LINUX_IPPROTO_TCP, LINUX_TCP_KEEPCNT, TCP_KEEPCNT_PROBES);
        } catch (Throwable ignored) {
            return false;
        }
        try {
            setter.set(LINUX_IPPROTO_TCP, LINUX_TCP_USER_TIMEOUT, TCP_USER_TIMEOUT_MS);
        } catch (Throwable ignored) {
            // Optional on restricted/older kernels; core keepalive probes are already active.
        }
        return true;
    }

    /**
     * Enables {@code SO_KEEPALIVE} and tunes kernel keepalive intervals on {@code s}.
     *
     * @return {@code true} if kernel keepalive intervals were applied (Android Os or JDK options).
     */
    public static boolean configure(Socket s) {
        return !MODE_DEFAULT_ONLY.equals(configureWithMode(s));
    }

    /**
     * Enables {@code SO_KEEPALIVE} and tunes kernel keepalive intervals on {@code s},
     * returning which tuning backend succeeded ({@link #MODE_ANDROID_OS},
     * {@link #MODE_JDK_EXTENDED}, or {@link #MODE_DEFAULT_ONLY}).
     */
    public static String configureWithMode(Socket s) {
        if (s == null) {
            return MODE_DEFAULT_ONLY;
        }
        try {
            s.setKeepAlive(true);
        } catch (Exception ignored) {
        }
        if (applyAndroidOsOptions(s)) {
            return MODE_ANDROID_OS;
        }
        if (applyJdkExtendedOptions(s)) {
            return MODE_JDK_EXTENDED;
        }
        return MODE_DEFAULT_ONLY;
    }

    public static int getAndroidSdkInt() {
        try {
            Class<?> buildVer = Class.forName("android.os.Build$VERSION");
            return buildVer.getField("SDK_INT").getInt(null);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static boolean applyAndroidOsOptions(Socket s) {
        int sdk = getAndroidSdkInt();
        if (sdk <= 0) {
            return false;
        }
        final Method setsockoptInt;
        try {
            Class<?> osClass = Class.forName("android.system.Os");
            setsockoptInt = osClass.getMethod("setsockoptInt", FileDescriptor.class, int.class, int.class, int.class);
        } catch (Throwable ignored) {
            return false;
        }

        // API 29+ (Android 10+): ParcelFileDescriptor.fromSocket() returns a dup() of the socket FD,
        // so closing it in finally safely closes only the duplicate while the live Socket stays open.
        if (sdk >= 29) {
            Object pfd = null;
            Class<?> pfdClass = null;
            try {
                pfdClass = Class.forName("android.os.ParcelFileDescriptor");
                pfd = pfdClass.getMethod("fromSocket", Socket.class).invoke(null, s);
                if (pfd != null) {
                    Object fdObj = pfdClass.getMethod("getFileDescriptor").invoke(pfd);
                    if (fdObj instanceof FileDescriptor) {
                        final FileDescriptor fd = (FileDescriptor) fdObj;
                        if (fd.valid()) {
                            return applyLinuxOptions(new IntSockOptSetter() {
                                @Override
                                public void set(int level, int option, int value) throws Exception {
                                    setsockoptInt.invoke(null, fd, level, option, value);
                                }
                            });
                        }
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (pfd != null && pfdClass != null) {
                    try {
                        pfdClass.getMethod("close").invoke(pfd);
                    } catch (Throwable ignored) {
                    }
                }
            }
            return false;
        }

        // API 24-28: ParcelFileDescriptor.fromSocket() wraps the Socket's own FileDescriptor
        // without dup(), so closing it would close the live socket. Extract without taking ownership.
        try {
            Method m = s.getClass().getMethod("getFileDescriptor$");
            Object fdObj = m.invoke(s);
            if (fdObj instanceof FileDescriptor) {
                final FileDescriptor fd = (FileDescriptor) fdObj;
                if (fd.valid()) {
                    return applyLinuxOptions(new IntSockOptSetter() {
                        @Override
                        public void set(int level, int option, int value) throws Exception {
                            setsockoptInt.invoke(null, fd, level, option, value);
                        }
                    });
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean applyJdkExtendedOptions(Socket s) {
        try {
            Class<?> eso = Class.forName("jdk.net.ExtendedSocketOptions");
            Class<?> sockOptClass = Class.forName("java.net.SocketOption");
            Method setOption = Socket.class.getMethod("setOption", sockOptClass, Object.class);
            Object optIdle = eso.getField("TCP_KEEPIDLE").get(null);
            Object optIntvl = eso.getField("TCP_KEEPINTERVAL").get(null);
            Object optCnt = eso.getField("TCP_KEEPCOUNT").get(null);
            setOption.invoke(s, optIdle, Integer.valueOf(TCP_KEEPIDLE_SEC));
            setOption.invoke(s, optIntvl, Integer.valueOf(TCP_KEEPINTVL_SEC));
            setOption.invoke(s, optCnt, Integer.valueOf(TCP_KEEPCNT_PROBES));
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
