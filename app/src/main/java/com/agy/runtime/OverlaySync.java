package com.agy.runtime;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.res.AssetManager;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;

import com.agy.install.EnvBundleManifest;
import com.agy.install.EnvInstaller;
import com.agy.install.EnvPaths;
import com.agy.util.AtomicFileWriter;
import com.agy.util.PathSafety;
import com.agy.util.Sha256;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Atomically refreshes APK-managed overlay files under {@code $PREFIX} (especially
 * {@code $PREFIX/bin/agy-{daemon,fix-paths,notify,upgrade}}) on in-place APK upgrades.
 *
 * <p>Unlike {@link com.agy.util.AssetUnpacker#copyFile} (which opens destination files
 * directly with {@link FileOutputStream} and fails with {@code ETXTBSY} when
 * {@code agy-daemon} or another overlay executable is running), every changed file is
 * written to a sibling temp file, chmod'd to {@code 0755}/{@code 0644}, and swapped into
 * place via atomic POSIX {@code rename(2)}.
 *
 * <p>Warm boots with matching {@code overlay_sha256}, matching APK {@code lastUpdateTime},
 * and intact executable {@code bin/agy-*} binaries return immediately as a no-op.
 */
public final class OverlaySync {

    private static final String TAG = "OverlaySync";
    static final String SYNC_MARKER = ".agy-overlay-sync";
    private static final String SYNC_SCHEMA = "1";
    private static final int MAX_OVERLAY_FILE_BYTES = 32 * 1024 * 1024;
    private static final String[] CRITICAL_BINS = {
            "bin/agy-daemon",
            "bin/agy-fix-paths",
            "bin/agy-notify",
            "bin/agy-upgrade"
    };
    private static final AtomicBoolean PENDING_DAEMON_RESTART = new AtomicBoolean(false);

    public static final class SyncResult {
        public static final SyncResult NO_OP = new SyncResult(false, false, 0);

        public final boolean changed;
        public final boolean daemonUpdated;
        public final int updatedFiles;

        public SyncResult(boolean changed, boolean daemonUpdated, int updatedFiles) {
            this.changed = changed;
            this.daemonUpdated = daemonUpdated;
            this.updatedFiles = updatedFiles;
        }
    }

    /** Minimal asset reader abstraction so overlay sync is directly testable on pure JVM. */
    interface AssetSource {
        String[] list(String assetPath) throws IOException;
        InputStream open(String assetPath) throws IOException;
    }

    private OverlaySync() {
    }

    /** Consumes the flag set when {@code bin/agy-daemon} was atomically replaced on this boot. */
    public static boolean consumePendingDaemonRestart() {
        return PENDING_DAEMON_RESTART.getAndSet(false);
    }

    /**
     * Refreshes APK-managed overlay files in {@code $PREFIX} if the installed overlay marker,
     * APK update timestamp, or managed {@code bin/agy-*} binaries are stale/missing.
     */
    public static synchronized SyncResult syncIfNeeded(Context context) {
        if (context == null) {
            return SyncResult.NO_OP;
        }
        Context app = context.getApplicationContext();
        if (app == null) {
            app = context;
        }
        if (!EnvInstaller.isInstalled(app)) {
            return SyncResult.NO_OP;
        }
        File prefix = EnvInstaller.prefix(app);
        try {
            AssetManager assets = app.getAssets();
            EnvBundleManifest manifest = EnvBundleManifest.load(assets);
            long apkLastUpdateTime = resolveApkLastUpdateTime(app);
            SyncResult result = syncIfNeeded(
                    prefix, manifest.overlaySha256, apkLastUpdateTime, androidAssetSource(assets));
            if (result.daemonUpdated) {
                PENDING_DAEMON_RESTART.set(true);
            }
            if (result.changed) {
                logInfo("refreshed " + result.updatedFiles + " overlay file(s) atomically"
                        + " (overlay=" + manifest.overlaySha256.substring(0, 12)
                        + ", daemonUpdated=" + result.daemonUpdated + ")");
            }
            return result;
        } catch (Throwable e) {
            logWarn("overlay sync failed (continuing): " + e.getMessage());
            return SyncResult.NO_OP;
        }
    }

    static synchronized SyncResult syncIfNeeded(File prefix, String expectedOverlaySha256,
                                                long apkLastUpdateTime, AssetSource source)
            throws IOException {
        if (prefix == null || !prefix.isDirectory() || source == null) {
            return SyncResult.NO_OP;
        }
        if (expectedOverlaySha256 == null || expectedOverlaySha256.isEmpty()) {
            return SyncResult.NO_OP;
        }
        if (isFastPathUpToDate(prefix, expectedOverlaySha256, apkLastUpdateTime)) {
            return SyncResult.NO_OP;
        }

        List<String> relPaths = new ArrayList<>();
        collectOverlayFiles(source, EnvPaths.ASSET_OVERLAY, "", relPaths);
        if (relPaths.isEmpty()) {
            throw new IOException("missing or empty asset tree: " + EnvPaths.ASSET_OVERLAY);
        }

        File canonPrefix = prefix.getCanonicalFile();
        Map<String, Long> binSizes = new LinkedHashMap<>();
        int updatedFiles = 0;
        boolean daemonUpdated = false;

        for (String relPath : relPaths) {
            File dest = new File(canonPrefix, relPath);
            if (!PathSafety.isInside(canonPrefix, dest)) {
                throw new IOException("unsafe overlay destination path: " + relPath);
            }
            // Preserve live DNS written by NetworkConfigWriter when already populated.
            if ("etc/resolv.conf".equals(relPath) && dest.isFile() && dest.length() > 0) {
                continue;
            }
            byte[] assetBytes = readAssetBounded(source, EnvPaths.ASSET_OVERLAY + "/" + relPath);
            boolean exec = needsExecMode(relPath);
            boolean updated = syncSingleFileAtomically(dest, assetBytes, exec);
            if (updated) {
                updatedFiles++;
                if ("bin/agy-daemon".equals(relPath)) {
                    daemonUpdated = true;
                }
            }
            if (isTrackedCriticalBin(relPath)) {
                binSizes.put(relPath, (long) assetBytes.length);
            }
        }

        // Keep $PREFIX/.installed's overlay_sha256 aligned so EnvInstaller.updateManagedLayers()
        // does not attempt a redundant non-atomic overwrite over a running agy-daemon.
        updateInstalledMarkerOverlaySha(canonPrefix, expectedOverlaySha256);
        writeSyncMarker(canonPrefix, expectedOverlaySha256, apkLastUpdateTime, binSizes);
        return new SyncResult(updatedFiles > 0, daemonUpdated, updatedFiles);
    }

    private static boolean isFastPathUpToDate(File prefix, String expectedOverlaySha256,
                                              long apkLastUpdateTime) {
        File syncMarker = new File(prefix, SYNC_MARKER);
        if (!syncMarker.isFile()) {
            return false;
        }
        Properties syncProps = readProperties(syncMarker);
        if (!SYNC_SCHEMA.equals(syncProps.getProperty("schema"))
                || !expectedOverlaySha256.equals(syncProps.getProperty("overlay_sha256"))
                || !Long.toString(apkLastUpdateTime).equals(syncProps.getProperty("apk_last_update"))) {
            return false;
        }
        File installedMarker = new File(prefix, EnvPaths.MARKER);
        if (installedMarker.isFile()) {
            Properties installedProps = readProperties(installedMarker);
            if (!expectedOverlaySha256.equals(installedProps.getProperty("overlay_sha256"))) {
                return false;
            }
        }
        for (String relBin : CRITICAL_BINS) {
            String expectedSizeStr = syncProps.getProperty("size." + relBin);
            if (expectedSizeStr == null || expectedSizeStr.isEmpty()) {
                continue;
            }
            File binFile = new File(prefix, relBin);
            if (!binFile.isFile() || isSymbolicLink(binFile) || !binFile.canExecute()) {
                return false;
            }
            try {
                long expectedSize = Long.parseLong(expectedSizeStr);
                if (binFile.length() != expectedSize) {
                    return false;
                }
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return true;
    }

    private static void collectOverlayFiles(AssetSource source, String assetPath, String relPrefix,
                                            List<String> outRelPaths) throws IOException {
        String[] children = source.list(assetPath);
        if (children == null || children.length == 0) {
            if (!relPrefix.isEmpty()) {
                outRelPaths.add(relPrefix);
            }
            return;
        }
        for (String child : children) {
            if (child == null || child.isEmpty() || ".".equals(child) || "..".equals(child)) {
                continue;
            }
            String nextAsset = assetPath + "/" + child;
            String nextRel = relPrefix.isEmpty() ? child : relPrefix + "/" + child;
            collectOverlayFiles(source, nextAsset, nextRel, outRelPaths);
        }
    }

    private static byte[] readAssetBounded(AssetSource source, String assetPath) throws IOException {
        try (InputStream in = source.open(assetPath);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[32768];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_OVERLAY_FILE_BYTES) {
                    throw new IOException("overlay asset exceeds size limit: " + assetPath);
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static boolean syncSingleFileAtomically(File dest, byte[] expectedBytes, boolean executable)
            throws IOException {
        boolean unchanged = false;
        if (dest.isFile() && !isSymbolicLink(dest) && dest.length() == expectedBytes.length) {
            try {
                String expectedSha = Sha256.of(new ByteArrayInputStream(expectedBytes));
                String actualSha = Sha256.of(dest);
                if (expectedSha != null && expectedSha.equals(actualSha)) {
                    unchanged = true;
                }
            } catch (Exception ignored) {
            }
        }
        if (unchanged) {
            if (executable && !dest.canExecute()) {
                applyPermissions(dest, true);
                return true;
            }
            return false;
        }

        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("cannot create overlay directory: " + parent);
        }
        File tmp = new File(parent, "." + dest.getName() + ".agy-tmp-" + UUID.randomUUID());
        boolean committed = false;
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(expectedBytes);
                fos.flush();
                try {
                    fos.getFD().sync();
                } catch (IOException ignored) {
                }
            }
            applyPermissions(tmp, executable);
            atomicReplace(tmp, dest);
            committed = true;
            return true;
        } finally {
            if (!committed) {
                tmp.delete();
            }
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void atomicReplace(File tmp, File dest) throws IOException {
        // 1. Android POSIX rename(2): atomically replaces even a running ELF binary (no ETXTBSY).
        try {
            Os.rename(tmp.getAbsolutePath(), dest.getAbsolutePath());
            return;
        } catch (Throwable ignored) {
            // Pure-JVM android.jar stub throws RuntimeException("Stub!"); fall through.
        }
        // 2. Pure JVM / API 26+ reflection fallback: Files.move(ATOMIC_MOVE, REPLACE_EXISTING).
        try {
            Class<?> filesClass = Class.forName("java.nio.file.Files");
            Class<?> pathClass = Class.forName("java.nio.file.Path");
            Class<?> copyOptionClass = Class.forName("java.nio.file.CopyOption");
            Class<?> stdCopyOptionClass = Class.forName("java.nio.file.StandardCopyOption");
            Object atomicMove = Enum.valueOf(
                    (Class<Enum>) stdCopyOptionClass, "ATOMIC_MOVE");
            Object replaceExisting = Enum.valueOf(
                    (Class<Enum>) stdCopyOptionClass, "REPLACE_EXISTING");
            Object options = java.lang.reflect.Array.newInstance(copyOptionClass, 2);
            java.lang.reflect.Array.set(options, 0, atomicMove);
            java.lang.reflect.Array.set(options, 1, replaceExisting);
            Object srcPath = File.class.getMethod("toPath").invoke(tmp);
            Object dstPath = File.class.getMethod("toPath").invoke(dest);
            filesClass.getMethod("move", pathClass, pathClass, options.getClass())
                    .invoke(null, srcPath, dstPath, options);
            return;
        } catch (Throwable ignored) {
        }
        if (tmp.renameTo(dest)) {
            return;
        }
        throw new IOException("cannot atomically replace overlay file: " + dest);
    }

    private static void applyPermissions(File file, boolean executable) {
        int mode = executable ? 0755 : 0644;
        try {
            Os.chmod(file.getAbsolutePath(), mode);
        } catch (Throwable ignored) {
        }
        file.setReadable(true, false);
        file.setWritable(true, true);
        file.setExecutable(executable, false);
    }

    private static boolean needsExecMode(String relPath) {
        return relPath.startsWith("bin/") || relPath.endsWith(".so");
    }

    private static boolean isTrackedCriticalBin(String relPath) {
        for (String bin : CRITICAL_BINS) {
            if (bin.equals(relPath)) {
                return true;
            }
        }
        return false;
    }

    private static void updateInstalledMarkerOverlaySha(File prefix, String overlaySha256) {
        File marker = new File(prefix, EnvPaths.MARKER);
        if (!marker.isFile()) {
            return;
        }
        Properties current = readProperties(marker);
        if (overlaySha256.equals(current.getProperty("overlay_sha256"))) {
            return;
        }
        String existingText;
        try (FileInputStream in = new FileInputStream(marker)) {
            existingText = com.agy.util.IoUtil.readAll(in, "UTF-8");
        } catch (IOException e) {
            return;
        }
        String[] lines = existingText.split("\\r?\\n");
        StringBuilder updated = new StringBuilder();
        boolean replaced = false;
        for (String line : lines) {
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("overlay_sha256=")) {
                updated.append("overlay_sha256=").append(overlaySha256).append('\n');
                replaced = true;
            } else {
                updated.append(line).append('\n');
            }
        }
        if (!replaced) {
            updated.append("overlay_sha256=").append(overlaySha256).append('\n');
        }
        AtomicFileWriter.writeText(marker, updated.toString());
    }

    private static void writeSyncMarker(File prefix, String overlaySha256, long apkLastUpdateTime,
                                        Map<String, Long> binSizes) {
        StringBuilder sb = new StringBuilder();
        sb.append("schema=").append(SYNC_SCHEMA).append('\n');
        sb.append("overlay_sha256=").append(overlaySha256).append('\n');
        sb.append("apk_last_update=").append(apkLastUpdateTime).append('\n');
        for (Map.Entry<String, Long> entry : binSizes.entrySet()) {
            sb.append("size.").append(entry.getKey()).append('=').append(entry.getValue()).append('\n');
        }
        AtomicFileWriter.writeText(new File(prefix, SYNC_MARKER), sb.toString());
    }

    private static Properties readProperties(File file) {
        Properties props = new Properties();
        try (FileInputStream in = new FileInputStream(file)) {
            props.load(in);
        } catch (Exception ignored) {
        }
        return props;
    }

    private static long resolveApkLastUpdateTime(Context context) {
        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            return info != null ? info.lastUpdateTime : 0L;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static AssetSource androidAssetSource(final AssetManager assets) {
        return new AssetSource() {
            @Override
            public String[] list(String assetPath) throws IOException {
                return assets.list(assetPath);
            }

            @Override
            public InputStream open(String assetPath) throws IOException {
                return assets.open(assetPath);
            }
        };
    }

    private static boolean isSymbolicLink(File f) {
        if (f == null) {
            return false;
        }
        try {
            StructStat st = Os.lstat(f.getPath());
            if (st != null) {
                return OsConstants.S_ISLNK(st.st_mode);
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> filesClass = Class.forName("java.nio.file.Files");
            Class<?> pathClass = Class.forName("java.nio.file.Path");
            Object path = File.class.getMethod("toPath").invoke(f);
            Object res = filesClass.getMethod("isSymbolicLink", pathClass).invoke(null, path);
            if (res instanceof Boolean) {
                return ((Boolean) res).booleanValue();
            }
        } catch (Throwable ignored) {
        }
        try {
            File parent = f.getParentFile();
            File inCanonParent = parent != null
                    ? new File(parent.getCanonicalFile(), f.getName())
                    : f.getAbsoluteFile();
            return !inCanonParent.getCanonicalFile().equals(inCanonParent.getAbsoluteFile());
        } catch (IOException e) {
            return true;
        }
    }

    private static void logInfo(String msg) {
        try {
            Log.i(TAG, msg);
        } catch (Throwable ignored) {
        }
    }

    private static void logWarn(String msg) {
        try {
            Log.w(TAG, msg);
        } catch (Throwable ignored) {
        }
    }
}
