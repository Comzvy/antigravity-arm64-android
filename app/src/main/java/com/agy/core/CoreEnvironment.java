package com.agy.core;

import android.util.Log;

import com.agy.runtime.RuntimeManager;

import java.io.File;
import java.util.Map;

/** Builds the environment for the glibc core child process. */
public final class CoreEnvironment {

    private static final String TAG = "CoreEnvironment";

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
        Log.i(TAG, "core env: HOME=" + files.getAbsolutePath()
                + " appDataDir=" + rm.getAppDataDir().getAbsolutePath()
                + " projectsDir=" + rm.getProjectsDir().getAbsolutePath()
                + " TMPDIR=" + rm.appContext().getCacheDir().getAbsolutePath());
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
}
