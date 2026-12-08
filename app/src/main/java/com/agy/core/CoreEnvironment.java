package com.agy.core;

import android.app.ActivityManager;
import android.content.Context;
import android.util.Log;

import com.agy.runtime.RuntimeManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;

/** Builds the environment for the glibc core child process. */
public final class CoreEnvironment {

    private static final String TAG = "CoreEnvironment";
    static final long GIB = 1024L * 1024L * 1024L;
    static final String ENV_GOMEMLIMIT = "GOMEMLIMIT";
    static final String DEFAULT_UNKNOWN_GOMEMLIMIT = "1024MiB";

    private CoreEnvironment() {
    }

    public static void apply(RuntimeManager rm, ProcessBuilder pb) {
        File files = rm.appContext().getFilesDir();
        File bin = rm.getBinDir();
        Map<String, String> env = pb.environment();
        // HOME is the app files dir and never a temp dir; it is stable across
        // builds so the core always finds $HOME/.gemini (token, config, chats).
        env.put("HOME", files.getAbsolutePath());
        env.put("TMPDIR", rm.appContext().getCacheDir().getAbsolutePath());
        env.put("SSL_CERT_FILE", rm.getCertFile().getAbsolutePath());
        File prefix = new File(files, com.agy.install.EnvPaths.PREFIX_DIR);
        File prefixBin = new File(prefix, "bin");
        String inheritedPath = env.get("PATH");
        env.put("PATH", bin.getAbsolutePath()
                + ":" + prefixBin.getAbsolutePath()
                + (inheritedPath == null || inheritedPath.isEmpty() ? "" : ":" + inheritedPath));
        env.put("PREFIX", prefix.getAbsolutePath());
        env.put("TERMUX__PREFIX", prefix.getAbsolutePath());
        env.put("TERMUX__ROOTFS", "/");
        env.put("TERMUX_APP__DATA_DIR", files.getAbsolutePath());
        env.put("npm_config_update_notifier", "false");
        env.put("npm_config_loglevel", "error");
        // The core's PTY spawner uses $SHELL (or falls back to /bin/bash, which
        // does not exist on Android). Always use the runtime/bin/bash bridge
        // wrapper (which sets LD_LIBRARY_PATH=$PREFIX/lib and execs $PREFIX/bin/bash)
        // because LD_LIBRARY_PATH is unset in the glibc core process, so exec'ing
        // $PREFIX/bin/bash directly fails dynamic linking (libandroid-support.so).
        File runtimeBash = new File(bin, "bash");
        if (runtimeBash.isFile() && runtimeBash.canExecute()) {
            env.put("SHELL", runtimeBash.getAbsolutePath());
        } else {
            env.put("SHELL", "/system/bin/sh");
        }
        // PTY children need a terminal type, and the bootstrap prefix ships the
        // terminfo database that resolves it.
        env.put("TERM", "xterm-256color");
        File terminfo = new File(prefix, "share/terminfo");
        if (terminfo.isDirectory()) {
            env.put("TERMINFO", terminfo.getAbsolutePath());
        }
        env.put("LANG", "C.UTF-8");
        env.put("LC_ALL", "C.UTF-8");

        // Pure-Go resolver keeps DNS independent of Android's missing /etc.
        String godebug = env.get("GODEBUG");
        env.put("GODEBUG", godebug == null || godebug.isEmpty()
                ? "netdns=go" : godebug + ",netdns=go");

        // Adaptive Go soft heap limit so Go GC trims memory spikes before Android
        // LMK kills the app on 4-8 GB devices, while respecting explicit overrides.
        long totalRamBytes = detectTotalRamBytes(rm.appContext());
        applyGoMemLimit(env, totalRamBytes);
        Log.i(TAG, "core env: HOME=" + files.getAbsolutePath()
                + " appDataDir=" + rm.getAppDataDir().getAbsolutePath()
                + " projectsDir=" + rm.getProjectsDir().getAbsolutePath()
                + " TMPDIR=" + rm.appContext().getCacheDir().getAbsolutePath()
                + " GOMEMLIMIT=" + env.get(ENV_GOMEMLIMIT)
                + " totalRamMiB=" + (totalRamBytes > 0L ? (totalRamBytes / (1024L * 1024L)) : -1L));

        // Emits "ANTIGRAVITY_OPEN_URL: <url>" directly to stdout from language_server
        // so OpenUrlWatcher captures the auth URL and opens the external browser reliably.
        env.put("ANTIGRAVITY_VSCODE_HOST", "1");
        // Configure browser and desktop environment so core OAuth/open tools find the browser
        File xdgOpen = new File(bin, "xdg-open");
        env.put("BROWSER", xdgOpen.getAbsolutePath());
        env.put("DISPLAY", ":0");
        env.put("WAYLAND_DISPLAY", "wayland-0");
        env.put("XDG_CURRENT_DESKTOP", "X-Generic");
        env.put("XDG_DATA_DIRS", rm.getRuntimeDir().getAbsolutePath());
        env.put("XDG_DATA_HOME", new File(files, ".local/share").getAbsolutePath());
        env.put("XDG_CONFIG_HOME", new File(files, ".config").getAbsolutePath());
        // The glibc loader resolves libraries via --library-path; keep bionic's out of the way.
        env.remove("LD_LIBRARY_PATH");
        // Do NOT export LD_PRELOAD into the process environment!
        // liblse_compat.so is a GLIBC library; exporting it in env causes Bionic's
        // dynamic linker to crash when executing /system/bin/sh (xdg-open, bridges, termux).
        // RuntimeManager.coreCommand() already preloads it into language_server via the
        // glibc loader's CLI argument: --preload <path>/liblse_compat.so.
        env.remove("LD_PRELOAD");

        // Route outbound HTTP(S) from core and plugin-cli subprocesses through the local
        // SystemGateway proxy (which uses Android native DNS) while bypassing loopback.
        int gwPort = com.agy.ai.AiModelManager.resolveGatewayPort(rm.appContext());
        String proxyUrl = "http://127.0.0.1:" + gwPort;
        String noProxy = "127.0.0.1,localhost,::1";
        env.put("HTTP_PROXY", proxyUrl);
        env.put("http_proxy", proxyUrl);
        env.put("HTTPS_PROXY", proxyUrl);
        env.put("https_proxy", proxyUrl);
        env.put("NO_PROXY", noProxy);
        env.put("no_proxy", noProxy);

        // Apply user-configured AI Provider, API Key, and Model Gateway overrides.
        com.agy.ai.AiModelManager.applyEnvironment(rm.appContext(), env);
    }

    /**
     * Sets {@code GOMEMLIMIT} in {@code env} according to {@code totalRamBytes}
     * unless an explicit non-blank {@code GOMEMLIMIT} override is already present.
     */
    static void applyGoMemLimit(Map<String, String> env, long totalRamBytes) {
        if (env == null) {
            return;
        }
        String existing = env.get(ENV_GOMEMLIMIT);
        if (existing != null && !existing.trim().isEmpty()) {
            return;
        }
        env.put(ENV_GOMEMLIMIT, computeGoMemLimit(totalRamBytes));
    }

    /**
     * Maps device physical RAM to a conservative Go soft memory limit
     * ({@code 768MiB} on {@code <=4GiB}, {@code 1024MiB} on {@code <=6GiB},
     * {@code 1536MiB} on {@code <=8GiB}, {@code 2048MiB} on {@code >8GiB}).
     */
    static String computeGoMemLimit(long totalRamBytes) {
        if (totalRamBytes <= 0L) {
            return DEFAULT_UNKNOWN_GOMEMLIMIT;
        }
        if (totalRamBytes <= 4L * GIB) {
            return "768MiB";
        }
        if (totalRamBytes <= 6L * GIB) {
            return "1024MiB";
        }
        if (totalRamBytes <= 8L * GIB) {
            return "1536MiB";
        }
        return "2048MiB";
    }

    /**
     * Detects total device RAM in bytes via {@link ActivityManager#getMemoryInfo},
     * falling back to pure-Java parsing of {@code /proc/meminfo} when ActivityManager
     * is unavailable (e.g., unit tests or restricted contexts).
     */
    static long detectTotalRamBytes(Context context) {
        if (context != null) {
            try {
                ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
                    am.getMemoryInfo(info);
                    if (info.totalMem > 0L) {
                        return info.totalMem;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return readTotalRamFromMemInfo(new File("/proc/meminfo"));
    }

    static long readTotalRamFromMemInfo(File memInfoFile) {
        if (memInfoFile == null || !memInfoFile.isFile() || !memInfoFile.canRead()) {
            return 0L;
        }
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(memInfoFile), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                long parsed = parseMemTotalLine(line);
                if (parsed > 0L) {
                    return parsed;
                }
            }
        } catch (Throwable ignored) {
        }
        return 0L;
    }

    static long parseMemTotalBytes(String memInfoContent) {
        if (memInfoContent == null || memInfoContent.isEmpty()) {
            return 0L;
        }
        String[] lines = memInfoContent.split("\\r?\\n");
        for (String line : lines) {
            long parsed = parseMemTotalLine(line);
            if (parsed > 0L) {
                return parsed;
            }
        }
        return 0L;
    }

    private static long parseMemTotalLine(String line) {
        if (line == null) {
            return 0L;
        }
        String trimmed = line.trim();
        if (!trimmed.startsWith("MemTotal:")) {
            return 0L;
        }
        String rest = trimmed.substring("MemTotal:".length()).trim();
        if (rest.isEmpty()) {
            return 0L;
        }
        String[] parts = rest.split("\\s+");
        if (parts.length == 0) {
            return 0L;
        }
        try {
            long value = Long.parseLong(parts[0]);
            if (value <= 0L) {
                return 0L;
            }
            String unit = parts.length > 1 ? parts[1].toLowerCase(Locale.US) : "kb";
            if ("b".equals(unit)) {
                return value;
            }
            if ("mb".equals(unit)) {
                return value <= Long.MAX_VALUE / (1024L * 1024L) ? value * 1024L * 1024L : 0L;
            }
            if ("gb".equals(unit)) {
                return value <= Long.MAX_VALUE / GIB ? value * GIB : 0L;
            }
            // Linux /proc/meminfo standard unit is kB (1024 bytes).
            return value <= Long.MAX_VALUE / 1024L ? value * 1024L : 0L;
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }
}
