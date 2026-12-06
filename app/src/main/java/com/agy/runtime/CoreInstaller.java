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
import java.util.UUID;

/** Phase 1: extract + verify the core runtime and the web UI (fail-closed). */
public final class CoreInstaller {

    private static final String TAG = "CoreInstaller";
    static final String RUNTIME_OLD_PREFIX = ".runtime-old-";
    static final String RUNTIME_STAGE_PREFIX = ".runtime-stage-";
    private static final int MAX_DIR_REMOVE_PASSES = 3;

    private CoreInstaller() {
    }

    public static void installCore(RuntimeManager rm) {
        final Context ctx = rm.appContext();
        final File filesDir = ctx.getFilesDir();
        final File runtimeDir = rm.getRuntimeDir();
        final String expectedHash = getAssetManifestHash(ctx);

        // Serialize runtime/ eviction, staging, swap, wrapper and bridge writes against
        // background EnvInstallThread (ShellBridgeInstaller.install) and any
        // overlapping retry/restart calls across RuntimeManager instances.
        synchronized (ShellBridgeInstaller.class) {
            cleanupStaleRuntimeDirs(filesDir, ANDROID_FS);
            boolean upToDate = isRuntimeUpToDate(rm, expectedHash);

            if (!upToDate) {
                Log.i(TAG, "extracting assets/runtime (first launch or runtime update)");
                try {
                    replaceRuntimeDir(filesDir, runtimeDir, new StageInstaller() {
                        @Override
                        public void populateStage(File stageDir) throws IOException {
                            AssetUnpacker.unpackTree(
                                    ctx.getAssets(), RuntimePaths.RUNTIME_ASSET, stageDir);
                            FileModeUtil.recursiveSetReadableExecutable(new File(stageDir, "bin"));
                            FileModeUtil.recursiveSetReadableExecutable(new File(stageDir, "lib"));
                            String manifestError = ManifestVerifier.verifyError(ctx, stageDir);
                            if (manifestError != null) {
                                throw new IllegalStateException(
                                        "runtime integrity check failed: " + manifestError);
                            }
                            writeMarker(stageDir, RuntimePaths.RUNTIME_MARKER, expectedHash);
                        }
                    }, ANDROID_FS);
                } catch (IOException e) {
                    throw new IllegalStateException(
                            "cannot unpack assets/runtime into " + runtimeDir
                                    + ": " + e.getMessage(), e);
                }
            } else {
                Log.i(TAG, "runtime up to date (manifest hash matched); skipping extract");
            }
            // Always ensure fallback shells and open-url shims are installed
            // in runtime/bin immediately regardless of whether the bionic prefix is extracted.
            ShellBridgeInstaller.installFallbackBridges(rm.getBinDir(), ctx);
            ShellBridgeInstaller.installOpenUrlShims(rm.getBinDir(), ctx);
            installCoreExecutableWrapper(rm);
            // If the env prefix survived a previous launch, atomically refresh any
            // APK-managed overlay binaries (agy-{daemon,fix-paths,notify,upgrade})
            // before regenerating bridges or launching agy-daemon.
            if (EnvInstaller.isInstalled(ctx)) {
                OverlaySync.SyncResult overlaySync = OverlaySync.syncIfNeeded(ctx);
                ShellBridgeInstaller.install(rm, overlaySync.changed);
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
        try (java.io.InputStream in = new java.io.FileInputStream(marker)) {
            String actual = com.agy.util.IoUtil.readAll(in, "UTF-8").trim();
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

    enum EntryKind {
        MISSING, FILE, DIRECTORY, SYMLINK
    }

    static final class StatInfo {
        final EntryKind kind;
        final int mode;

        StatInfo(EntryKind kind, int mode) {
            this.kind = kind;
            this.mode = mode;
        }
    }

    interface StageInstaller {
        void populateStage(File stageDir) throws IOException;
    }

    interface FsOps {
        StatInfo lstat(File path) throws IOException;
        void ensureOwnerRwx(File dir, int currentMode);
        String[] list(File dir);
        void remove(File path) throws IOException;
        boolean rename(File from, File to);
        void mkdirs(File dir) throws IOException;
    }

    static final FsOps ANDROID_FS = new FsOps() {
        @Override
        public StatInfo lstat(File path) throws IOException {
            try {
                StructStat st = Os.lstat(path.getAbsolutePath());
                if (OsConstants.S_ISLNK(st.st_mode)) {
                    return new StatInfo(EntryKind.SYMLINK, st.st_mode);
                }
                if (OsConstants.S_ISDIR(st.st_mode)) {
                    return new StatInfo(EntryKind.DIRECTORY, st.st_mode);
                }
                return new StatInfo(EntryKind.FILE, st.st_mode);
            } catch (ErrnoException e) {
                if (e.errno == OsConstants.ENOENT) {
                    return new StatInfo(EntryKind.MISSING, 0);
                }
                throw new IOException("cannot stat " + path + ": " + e.getMessage(), e);
            }
        }

        @Override
        public void ensureOwnerRwx(File dir, int currentMode) {
            if ((currentMode & 0700) != 0700) {
                try {
                    Os.chmod(dir.getAbsolutePath(), (currentMode & 0777) | 0700);
                } catch (ErrnoException e) {
                    logWarn("cannot chmod directory before wipe " + dir + ": " + e.getMessage());
                }
            }
        }

        @Override
        public String[] list(File dir) {
            return dir.list();
        }

        @Override
        public void remove(File target) throws IOException {
            removeEntry(target);
        }

        @Override
        public boolean rename(File from, File to) {
            try {
                Os.rename(from.getAbsolutePath(), to.getAbsolutePath());
                return true;
            } catch (Throwable ignored) {
                return from.renameTo(to);
            }
        }

        @Override
        public void mkdirs(File dir) throws IOException {
            if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
                throw new IOException("cannot create " + dir);
            }
        }
    };

    private static void logWarn(String msg) {
        try {
            Log.w(TAG, msg);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Best-effort cleanup of leftover {@code .runtime-old-*} and {@code .runtime-stage-*}
     * directories inside {@code filesDir}. Never aborts startup if an evicted directory
     * is still temporarily busy on Android 10+.
     */
    static void cleanupStaleRuntimeDirs(File filesDir, FsOps fs) {
        if (filesDir == null || fs == null) {
            return;
        }
        String[] names = fs.list(filesDir);
        if (names == null || names.length == 0) {
            return;
        }
        String filesPath;
        String geminiPath;
        try {
            filesPath = filesDir.getCanonicalPath();
            geminiPath = new File(filesDir, RuntimePaths.GEMINI_DIR).getCanonicalPath();
        } catch (IOException e) {
            logWarn("cannot canonicalize filesDir for stale runtime cleanup: " + e.getMessage());
            return;
        }
        for (String name : names) {
            if (name == null) {
                continue;
            }
            if (name.startsWith(RUNTIME_OLD_PREFIX) || name.startsWith(RUNTIME_STAGE_PREFIX)) {
                wipeQuietly(filesPath, geminiPath, new File(filesDir, name), fs);
            }
        }
    }

    /**
     * Stages a fresh runtime into {@code filesDir/.runtime-stage-<uuid>}, verifies/populates
     * it via {@code installer}, evicts any existing {@code runtimeDir} out of the way via O(1)
     * {@code rename()} to {@code filesDir/.runtime-old-<uuid>} (falling back to in-place wipe
     * only if rename fails), swaps the staged directory into {@code runtimeDir}, and deletes
     * the evicted old directory best-effort.
     *
     * <p>Evicting via {@code rename()} avoids Issue #3 ({@code cannot delete existing runtime dir}
     * on Android 10 when old runtime entries are stubborn or transiently busy) and guarantees
     * that a failed unpack/verification never destroys the previous working runtime.
     */
    static void replaceRuntimeDir(File filesDir, File runtimeDir, StageInstaller installer, FsOps fs)
            throws IOException {
        if (filesDir == null || runtimeDir == null || installer == null || fs == null) {
            throw new IOException("invalid runtime replacement arguments");
        }
        fs.mkdirs(filesDir);
        String filesPath = filesDir.getCanonicalPath();
        String geminiPath = new File(filesDir, RuntimePaths.GEMINI_DIR).getCanonicalPath();

        String token = UUID.randomUUID().toString();
        File stageDir = new File(filesDir, RUNTIME_STAGE_PREFIX + token);
        assertSafeToWipe(filesPath, geminiPath, stageDir, false);
        fs.mkdirs(stageDir);

        boolean stageCommitted = false;
        File evictedOldDir = null;
        try {
            installer.populateStage(stageDir);

            StatInfo existing = fs.lstat(runtimeDir);
            if (existing.kind != EntryKind.MISSING) {
                assertSafeToWipe(filesPath, geminiPath, runtimeDir, existing.kind == EntryKind.SYMLINK);
                File candidateOld = new File(filesDir, RUNTIME_OLD_PREFIX + token);
                assertSafeToWipe(filesPath, geminiPath, candidateOld, false);
                if (fs.rename(runtimeDir, candidateOld)) {
                    evictedOldDir = candidateOld;
                } else {
                    logWarn("cannot rename existing runtime " + runtimeDir + " to " + candidateOld
                            + "; falling back to multi-pass in-place wipe");
                    wipeRecursiveMultiPass(filesPath, geminiPath, runtimeDir, fs);
                }
            }

            if (!fs.rename(stageDir, runtimeDir)) {
                if (evictedOldDir != null) {
                    if (!fs.rename(evictedOldDir, runtimeDir)) {
                        logWarn("rollback rename failed from " + evictedOldDir + " to " + runtimeDir);
                    } else {
                        evictedOldDir = null;
                    }
                }
                throw new IOException("cannot move staged runtime " + stageDir + " into " + runtimeDir);
            }
            stageCommitted = true;
        } finally {
            if (!stageCommitted) {
                wipeQuietly(filesPath, geminiPath, stageDir, fs);
            }
            if (stageCommitted && evictedOldDir != null) {
                wipeQuietly(filesPath, geminiPath, evictedOldDir, fs);
            }
        }
    }

    private static void wipeQuietly(String filesPath, String geminiPath, File target, FsOps fs) {
        try {
            wipeRecursiveMultiPass(filesPath, geminiPath, target, fs);
        } catch (IOException e) {
            logWarn("deferred cleanup of " + target + " (" + e.getMessage() + ")");
        }
    }

    static void wipeRecursiveMultiPass(String filesPath, String geminiPath, File dir, FsOps fs)
            throws IOException {
        IOException lastErr = null;
        for (int pass = 0; pass < MAX_DIR_REMOVE_PASSES; pass++) {
            try {
                wipeRecursive(filesPath, geminiPath, dir, fs);
                return;
            } catch (IOException e) {
                lastErr = e;
            }
        }
        if (lastErr != null) {
            throw lastErr;
        }
    }

    private static void wipeRecursive(String filesPath, String geminiPath, File dir, FsOps fs)
            throws IOException {
        StatInfo st = fs.lstat(dir);
        if (st.kind == EntryKind.MISSING) {
            assertSafeToWipe(filesPath, geminiPath, dir, false);
            return;
        }

        boolean isSymlink = st.kind == EntryKind.SYMLINK;
        boolean isDir = st.kind == EntryKind.DIRECTORY;
        assertSafeToWipe(filesPath, geminiPath, dir, isSymlink);

        // Never follow symlinks (live or dangling, such as runtime/agy-ex after
        // runtime/bin is removed): unlink the symlink itself and never recurse
        // into list().
        if (isDir) {
            // Ensure owner rwx so read-only subdirs inside runtime/ can be listed and deleted.
            fs.ensureOwnerRwx(dir, st.mode);
            String[] childNames = fs.list(dir);
            if (childNames == null) {
                throw new IOException("cannot list " + dir);
            }
            for (String childName : childNames) {
                wipeRecursive(filesPath, geminiPath, new File(dir, childName), fs);
            }
        }

        fs.remove(dir);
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
