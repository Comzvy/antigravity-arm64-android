package com.agy.runtime;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;

import com.agy.install.EnvInstaller;
import com.agy.util.AssetUnpacker;
import com.agy.util.FileModeUtil;
import com.agy.util.ShellQuote;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/** Phase 1: extract + verify the core runtime and the web UI (fail-closed). */
public final class CoreInstaller {

    private static final String TAG = "CoreInstaller";

    private CoreInstaller() {
    }

    public static void installCore(RuntimeManager rm) {
        Context ctx = rm.appContext();
        File runtimeDir = rm.getRuntimeDir();
        String expectedHash = getAssetManifestHash(ctx);

        // Serialize runtime/ wipe, unpack, wrapper and bridge writes against
        // background EnvInstallThread (ShellBridgeInstaller.install) and any
        // overlapping retry/restart calls across RuntimeManager instances.
        synchronized (ShellBridgeInstaller.class) {
            boolean upToDate = isRuntimeUpToDate(rm, expectedHash);

            if (!upToDate) {
                Log.i(TAG, "extracting assets/runtime (first launch or runtime update)");
                try {
                    wipe(rm, runtimeDir);
                    AssetUnpacker.unpackTree(ctx.getAssets(), RuntimePaths.RUNTIME_ASSET, runtimeDir);
                } catch (IOException e) {
                    throw new IllegalStateException(
                            "cannot unpack assets/runtime into " + runtimeDir
                                    + ": " + e.getMessage(), e);
                }
                FileModeUtil.recursiveSetReadableExecutable(rm.getBinDir());
                FileModeUtil.recursiveSetReadableExecutable(rm.getLibDir());
                String manifestError = ManifestVerifier.verifyError(ctx, runtimeDir);
                if (manifestError != null) {
                    throw new IllegalStateException(
                            "runtime integrity check failed: " + manifestError);
                }
                writeMarker(rm.getRuntimeDir(), RuntimePaths.RUNTIME_MARKER, expectedHash);
            } else {
                Log.i(TAG, "runtime up to date (manifest hash matched); skipping extract");
            }
            // Always ensure fallback shells and open-url shims are installed
            // in runtime/bin immediately regardless of whether the bionic prefix is extracted.
            ShellBridgeInstaller.installFallbackBridges(rm.getBinDir(), ctx);
            ShellBridgeInstaller.installOpenUrlShims(rm.getBinDir(), ctx);
            installCoreExecutableWrapper(rm);
            // If the env prefix survived a previous launch, its bridges are cheap to
            // (re)write now. A fresh env install rewrites them when it finishes.
            if (EnvInstaller.isInstalled(ctx)) {
                ShellBridgeInstaller.install(rm);
            }
        }
        if (!isWebExtracted(rm)) {
            try {
                AssetUnpacker.unpackTree(ctx.getAssets(), RuntimePaths.WEB_ASSET, rm.getWebDir());
                writeMarker(rm.getWebDir(), RuntimePaths.WEB_MARKER);
            } catch (IOException e) {
                throw new IllegalStateException(
                        "cannot unpack assets/web into " + rm.getWebDir()
                                + ": " + e.getMessage(), e);
            }
        }
        // Exec bits are set once at extraction (and on every generated bridge), so
        // no recursive chmod is needed on a warm launch.
        rm.writeNetworkConfig();
        rm.startNetworkMonitor();
        OnboardingSeeder.seed(ctx, rm.getAppDataDir(), rm.getProjectsDir());
    }

    /**
     * Writes {@code runtime/bin/agy-core} (0755) and atomically links
     * {@code runtime/agy-ex} to it on every launch so Go's patched
     * {@code os.executable()} resolves cleanly for {@code plugin-cli} and {@code agentapi}.
     */
    private static void installCoreExecutableWrapper(RuntimeManager rm) {
        File bin = rm.getBinDir();
        if (!bin.isDirectory() && !bin.mkdirs() && !bin.isDirectory()) {
            Log.w(TAG, "cannot create " + bin + "; skipping agy-core wrapper");
            return;
        }
        File loader = new File(bin, RuntimePaths.LOADER_NAME);
        File core = new File(bin, RuntimePaths.CORE_NAME);
        File lib = rm.getLibDir();
        File lseCompat = new File(lib, "liblse_compat.so");
        File cert = rm.getCertFile();
        File agyCore = new File(bin, "agy-core");

        StringBuilder sb = new StringBuilder();
        sb.append("#!/system/bin/sh\n");
        sb.append("# AGY core wrapper for os.executable() -> runtime/agy-ex\n");
        sb.append("unset LD_PRELOAD\n");
        sb.append("unset LD_LIBRARY_PATH\n");
        sb.append("export GODEBUG=netdns=go\n");
        sb.append("export SSL_CERT_FILE=").append(ShellQuote.quote(cert.getAbsolutePath())).append('\n');
        sb.append("exec ").append(ShellQuote.quote(loader.getAbsolutePath()))
                .append(" --library-path ").append(ShellQuote.quote(lib.getAbsolutePath()));
        if (lseCompat.isFile()) {
            sb.append(" --preload ").append(ShellQuote.quote(lseCompat.getAbsolutePath()));
        }
        sb.append(' ').append(ShellQuote.quote(core.getAbsolutePath()))
                .append(" \"$@\"\n");

        File tmpCore = new File(bin, "agy-core.tmp");
        try (OutputStream out = new FileOutputStream(tmpCore)) {
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException e) {
            deleteQuietly(tmpCore);
            Log.w(TAG, "cannot write " + agyCore + ": " + e.getMessage());
            return;
        }
        FileModeUtil.setExec(tmpCore);
        try {
            Os.rename(tmpCore.getAbsolutePath(), agyCore.getAbsolutePath());
        } catch (Exception e) {
            if (!tmpCore.renameTo(agyCore)) {
                deleteQuietly(agyCore);
                if (!tmpCore.renameTo(agyCore)) {
                    deleteQuietly(tmpCore);
                    Log.w(TAG, "cannot install " + agyCore + ": " + e.getMessage());
                    return;
                }
            }
        }

        File runtimeDir = rm.getRuntimeDir();
        if (!runtimeDir.isDirectory() && !runtimeDir.mkdirs() && !runtimeDir.isDirectory()) {
            Log.w(TAG, "cannot create " + runtimeDir + "; skipping agy-ex symlink");
            return;
        }
        File agyEx = new File(runtimeDir, "agy-ex");
        File tmpEx = new File(runtimeDir, "agy-ex.tmp");
        try {
            deleteQuietly(tmpEx);
            Os.symlink(agyCore.getAbsolutePath(), tmpEx.getAbsolutePath());
            try {
                Os.rename(tmpEx.getAbsolutePath(), agyEx.getAbsolutePath());
            } catch (Exception renameErr) {
                deleteQuietly(agyEx);
                Os.symlink(agyCore.getAbsolutePath(), agyEx.getAbsolutePath());
                deleteQuietly(tmpEx);
            }
        } catch (Exception e) {
            deleteQuietly(tmpEx);
            Log.w(TAG, "cannot create symlink " + agyEx + " -> " + agyCore + ": " + e.getMessage());
        }
    }

    private static void deleteQuietly(File file) {
        if (file == null) {
            return;
        }
        try {
            Os.remove(file.getAbsolutePath());
        } catch (Exception ignored) {
            file.delete();
        }
    }

    private static boolean isRuntimeUpToDate(RuntimeManager rm, String expectedHash) {
        if (expectedHash == null || expectedHash.isEmpty()) {
            return false;
        }
        File marker = new File(rm.getRuntimeDir(), RuntimePaths.RUNTIME_MARKER);
        File core = new File(rm.getBinDir(), RuntimePaths.CORE_NAME);
        File loader = new File(rm.getBinDir(), RuntimePaths.LOADER_NAME);
        File lseCompat = new File(rm.getLibDir(), "liblse_compat.so");
        if (!marker.isFile() || !core.isFile() || !loader.isFile() || !lseCompat.isFile()) {
            return false;
        }
        try {
            String actual = com.agy.util.IoUtil.readAll(new java.io.FileInputStream(marker), "UTF-8").trim();
            return expectedHash.equals(actual);
        } catch (Exception e) {
            return false;
        }
    }

    private static String getAssetManifestHash(Context ctx) {
        try (java.io.InputStream in = ctx.getAssets().open(RuntimePaths.MANIFEST_ASSET)) {
            return com.agy.util.Sha256.of(in);
        } catch (Exception e) {
            Log.w(TAG, "cannot hash asset manifest: " + e.getMessage());
            return "";
        }
    }

    public static boolean hasExtractedWebBundle(File webDir) {
        if (webDir == null) {
            return false;
        }
        return new File(webDir, RuntimePaths.WEB_MARKER).isFile()
                && new File(webDir, "index.html").isFile()
                && new File(webDir, "generated/main.js").isFile();
    }

    private static boolean isWebExtracted(RuntimeManager rm) {
        File webDir = rm.getWebDir();
        if (!hasExtractedWebBundle(webDir)) {
            return false;
        }
        File marker = new File(webDir, RuntimePaths.WEB_MARKER);
        try {
            long lastUpdate = rm.appContext().getPackageManager()
                    .getPackageInfo(rm.appContext().getPackageName(), 0).lastUpdateTime;
            if (marker.lastModified() < lastUpdate) {
                Log.i(TAG, "APK updated; refreshing assets/web");
                return false;
            }
        } catch (Exception ignored) {
        }
        return true;
    }

    private static void writeMarker(File dir, String name) {
        writeMarker(dir, name, "1");
    }

    private static void writeMarker(File dir, String name, String content) {
        try {
            com.agy.util.AtomicFileWriter.writeText(new File(dir, name), content + "\n");
        } catch (Exception e) {
            Log.w(TAG, "cannot write marker " + name + ": " + e.getMessage());
        }
    }

    private static void wipe(RuntimeManager rm, File dir) throws IOException {
        File files = rm.appContext().getFilesDir();
        String filesPath = files.getCanonicalPath();
        String geminiPath = new File(files, RuntimePaths.GEMINI_DIR).getCanonicalPath();
        wipeRecursive(filesPath, geminiPath, dir);
    }

    private static void wipeRecursive(String filesPath, String geminiPath, File dir)
            throws IOException {
        StructStat st;
        try {
            st = Os.lstat(dir.getAbsolutePath());
        } catch (ErrnoException e) {
            if (e.errno == OsConstants.ENOENT) {
                assertSafeToWipe(filesPath, geminiPath, dir, false);
                return;
            }
            throw new IOException("cannot stat " + dir + ": " + e.getMessage(), e);
        }

        boolean isSymlink = OsConstants.S_ISLNK(st.st_mode);
        boolean isDir = OsConstants.S_ISDIR(st.st_mode);
        assertSafeToWipe(filesPath, geminiPath, dir, isSymlink);

        // Never follow symlinks (live or dangling, such as runtime/agy-ex after
        // runtime/bin is removed): unlink the symlink itself and never recurse
        // into list().
        if (isDir) {
            // Ensure owner rwx so read-only subdirs inside runtime/ can be listed and deleted.
            if ((st.st_mode & 0700) != 0700) {
                try {
                    Os.chmod(dir.getAbsolutePath(), (st.st_mode & 0777) | 0700);
                } catch (ErrnoException e) {
                    Log.w(TAG, "cannot chmod directory before wipe " + dir + ": " + e.getMessage());
                }
            }
            String[] childNames = dir.list();
            if (childNames == null) {
                throw new IOException("cannot list " + dir);
            }
            for (String childName : childNames) {
                wipeRecursive(filesPath, geminiPath, new File(dir, childName));
            }
        }

        removeEntry(dir);
    }

    private static void removeEntry(File target) throws IOException {
        String path = target.getAbsolutePath();
        try {
            Os.remove(path);
            return;
        } catch (ErrnoException e) {
            if (e.errno == OsConstants.ENOENT) {
                return;
            }
            if (target.delete()) {
                return;
            }
            String detail = OsConstants.errnoName(e.errno);
            if (detail == null) {
                detail = "errno=" + e.errno;
            }
            if (e.errno == OsConstants.ENOTEMPTY) {
                String[] remaining = target.list();
                if (remaining != null && remaining.length > 0) {
                    StringBuilder sb = new StringBuilder();
                    int limit = Math.min(remaining.length, 5);
                    for (int i = 0; i < limit; i++) {
                        if (i > 0) {
                            sb.append(", ");
                        }
                        sb.append(remaining[i]);
                    }
                    if (remaining.length > limit) {
                        sb.append(", ... (").append(remaining.length).append(" total)");
                    }
                    detail += " (remaining: " + sb + ")";
                }
            }
            throw new IOException("cannot delete " + target + " (" + detail + ")", e);
        }
    }

    /**
     * Hard safety net: only regenerable state may be wiped. Refuses the app
     * files dir itself, the {@code $HOME/.gemini} user data, any ancestor of it,
     * and anything outside {@code getFilesDir()}.
     *
     * For symlinks, validates the link's own location (canonical parent + leaf
     * name) instead of resolving the symlink target, so dangling or external
     * symlinks inside {@code runtime/} are unlinked safely without ever touching
     * their targets.
     */
    private static void assertSafeToWipe(
            String filesPath, String geminiPath, File dir, boolean isSymlink) throws IOException {
        File abs = dir.getAbsoluteFile();
        File parent = abs.getParentFile();
        String name = abs.getName();
        if (parent == null || name.isEmpty() || ".".equals(name) || "..".equals(name)) {
            throw new IOException("refusing to wipe unsafe path: " + dir);
        }
        String parentCanonical = parent.getCanonicalPath();
        String entryPath = parentCanonical.endsWith(File.separator)
                ? parentCanonical + name
                : parentCanonical + File.separator + name;
        assertPathWithinRegenerableFiles(dir, filesPath, geminiPath, entryPath);

        if (!isSymlink) {
            assertPathWithinRegenerableFiles(dir, filesPath, geminiPath, abs.getCanonicalPath());
        }
    }

    private static void assertPathWithinRegenerableFiles(
            File original, String filesPath, String geminiPath, String target) throws IOException {
        String filesPrefix = filesPath.endsWith(File.separator)
                ? filesPath
                : filesPath + File.separator;
        if (!target.startsWith(filesPrefix)) {
            throw new IOException("refusing to wipe outside filesDir: " + original);
        }
        if (target.equals(geminiPath)
                || target.startsWith(geminiPath + File.separator)
                || geminiPath.startsWith(target + File.separator)) {
            throw new IOException("refusing to wipe user data under .gemini: " + original);
        }
    }
}
