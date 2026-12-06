package com.agy.runtime;

import com.agy.install.EnvPaths;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-JVM unit tests for {@link OverlaySync} (#33-Java):
 * atomic refresh of {@code $PREFIX/bin/agy-*} binaries on APK upgrade,
 * fast no-op on warm boot, preservation of live {@code etc/resolv.conf} and
 * {@code .installed} metadata, and self-healing on binary drift.
 */
public final class OverlaySyncTest {

    private static int passed = 0;

    private static void assertEq(String label, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + ": expected <" + expected + "> but got <" + actual + ">");
        }
        passed++;
    }

    private static void assertTrue(String label, boolean cond) {
        if (!cond) {
            throw new AssertionError(label + ": expected true");
        }
        passed++;
    }

    private static void assertFalse(String label, boolean cond) {
        if (cond) {
            throw new AssertionError(label + ": expected false");
        }
        passed++;
    }

    private static Path createTempRoot() throws IOException {
        String[] candidates = {
                System.getProperty("java.io.tmpdir"),
                System.getenv("TMPDIR"),
                System.getenv("PREFIX") != null ? System.getenv("PREFIX") + "/tmp" : null,
                "/tmp"
        };
        for (String c : candidates) {
            if (c != null && !c.isEmpty()) {
                Path p = Paths.get(c);
                if (Files.isDirectory(p) && Files.isWritable(p)) {
                    return Files.createTempDirectory(p, "agy-overlay-sync-test-");
                }
            }
        }
        Path fallback = Paths.get(System.getProperty("user.dir", "."), ".tmp-test");
        Files.createDirectories(fallback);
        return Files.createTempDirectory(fallback, "agy-overlay-sync-test-");
    }

    private static void deleteTree(Path root) throws IOException {
        if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.walk(root)
                .sorted(Comparator.reverseOrder())
                .forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                    }
                });
    }

    private static final class MapAssetSource implements OverlaySync.AssetSource {
        private final Map<String, byte[]> files = new LinkedHashMap<>();
        final AtomicInteger openCount = new AtomicInteger(0);

        void put(String assetPath, String content) {
            files.put(assetPath, content.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public String[] list(String assetPath) {
            String prefix = assetPath.endsWith("/") ? assetPath : assetPath + "/";
            Set<String> children = new TreeSet<>();
            for (String key : files.keySet()) {
                if (key.startsWith(prefix)) {
                    String rest = key.substring(prefix.length());
                    int slash = rest.indexOf('/');
                    children.add(slash >= 0 ? rest.substring(0, slash) : rest);
                }
            }
            return children.toArray(new String[0]);
        }

        @Override
        public InputStream open(String assetPath) throws IOException {
            openCount.incrementAndGet();
            byte[] data = files.get(assetPath);
            if (data == null) {
                throw new IOException("missing fake asset: " + assetPath);
            }
            return new ByteArrayInputStream(data);
        }
    }

    private static void testUpgradeRefreshWarmBootNoOpAndDriftHeal() throws Exception {
        Path root = createTempRoot();
        try {
            File prefix = root.resolve("usr").toFile();
            File binDir = new File(prefix, "bin");
            File etcDir = new File(prefix, "etc");
            assertTrue("mkdir bin", binDir.mkdirs());
            assertTrue("mkdir etc", etcDir.mkdirs());

            // Pre-upgrade state: stale agy-* binaries (including 33 KB older agy-upgrade!)
            Files.write(new File(binDir, "agy-daemon").toPath(), "old-daemon-v1".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(binDir, "agy-fix-paths").toPath(), "old-fix-paths-v1".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(binDir, "agy-notify").toPath(), "old-notify-v1".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(binDir, "agy-upgrade").toPath(), "old-upgrade-v1".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(etcDir, "resolv.conf").toPath(), "nameserver 8.8.4.4\n".getBytes(StandardCharsets.UTF_8));

            String oldOverlaySha = "1111111111111111111111111111111111111111111111111111111111111111";
            String newOverlaySha = "2222222222222222222222222222222222222222222222222222222222222222";
            String pkgSha = "3333333333333333333333333333333333333333333333333333333333333333";

            Files.write(new File(prefix, EnvPaths.MARKER).toPath(),
                    ("schema=2\noverlay_sha256=" + oldOverlaySha + "\npkg_sha256=" + pkgSha + "\n")
                            .getBytes(StandardCharsets.UTF_8));

            MapAssetSource assets = new MapAssetSource();
            assets.put("env/overlay/bin/agy-daemon", "new-daemon-v2-binary-payload");
            assets.put("env/overlay/bin/agy-fix-paths", "new-fix-paths-v2-binary-payload");
            assets.put("env/overlay/bin/agy-notify", "new-notify-v2-binary-payload");
            assets.put("env/overlay/bin/agy-upgrade", "new-upgrade-v2-binary-payload-much-newer");
            assets.put("env/overlay/etc/profile.d/00-env.sh", "export PATH=\"$PREFIX/bin:/system/bin\"\n");
            assets.put("env/overlay/etc/resolv.conf", "nameserver 1.1.1.1\n");

            // 1. Upgrade sync atomically replaces all stale binaries with 0755 permissions
            OverlaySync.SyncResult r1 = OverlaySync.syncIfNeeded(prefix, newOverlaySha, 1000L, assets);
            assertTrue("upgrade reported changed", r1.changed);
            assertTrue("upgrade reported daemonUpdated", r1.daemonUpdated);
            assertEq("updated 5 files (skipping existing resolv.conf)", 5, r1.updatedFiles);

            assertEq("agy-daemon refreshed", "new-daemon-v2-binary-payload",
                    new String(Files.readAllBytes(new File(binDir, "agy-daemon").toPath()), StandardCharsets.UTF_8));
            assertEq("agy-upgrade refreshed", "new-upgrade-v2-binary-payload-much-newer",
                    new String(Files.readAllBytes(new File(binDir, "agy-upgrade").toPath()), StandardCharsets.UTF_8));
            assertTrue("agy-daemon executable", new File(binDir, "agy-daemon").canExecute());
            assertTrue("agy-fix-paths executable", new File(binDir, "agy-fix-paths").canExecute());
            assertTrue("agy-notify executable", new File(binDir, "agy-notify").canExecute());
            assertTrue("agy-upgrade executable", new File(binDir, "agy-upgrade").canExecute());

            // Live resolv.conf must NOT be clobbered
            assertEq("existing resolv.conf preserved", "nameserver 8.8.4.4\n",
                    new String(Files.readAllBytes(new File(etcDir, "resolv.conf").toPath()), StandardCharsets.UTF_8));

            // .installed overlay_sha256 updated while pkg_sha256 preserved
            Properties installed = new Properties();
            try (FileInputStream in = new FileInputStream(new File(prefix, EnvPaths.MARKER))) {
                installed.load(in);
            }
            assertEq(".installed overlay_sha256 updated", newOverlaySha, installed.getProperty("overlay_sha256"));
            assertEq(".installed pkg_sha256 preserved", pkgSha, installed.getProperty("pkg_sha256"));

            // No leftover temp files in bin/
            for (String name : binDir.list()) {
                assertFalse("no temp file left behind: " + name, name.contains(".agy-tmp-"));
            }

            // 2. Normal warm boot is a fast no-op (zero asset streams opened!)
            assets.openCount.set(0);
            OverlaySync.SyncResult r2 = OverlaySync.syncIfNeeded(prefix, newOverlaySha, 1000L, assets);
            assertFalse("warm boot no-op changed=false", r2.changed);
            assertFalse("warm boot no-op daemonUpdated=false", r2.daemonUpdated);
            assertEq("warm boot opened zero assets", 0, assets.openCount.get());

            // 3. In-place APK reinstall (newer lastUpdateTime) re-verifies and skips identical files
            assets.put("env/overlay/bin/agy-upgrade", "new-upgrade-v3-hotfix");
            OverlaySync.SyncResult r3 = OverlaySync.syncIfNeeded(prefix, newOverlaySha, 2000L, assets);
            assertTrue("in-place APK timestamp change refreshed drifted binary", r3.changed);
            assertFalse("unchanged daemon did not set daemonUpdated", r3.daemonUpdated);
            assertEq("only 1 changed binary rewritten", 1, r3.updatedFiles);
            assertEq("agy-upgrade v3 landed", "new-upgrade-v3-hotfix",
                    new String(Files.readAllBytes(new File(binDir, "agy-upgrade").toPath()), StandardCharsets.UTF_8));

            // 4. Size drift / corruption on disk heals even with same manifest + APK timestamp
            Files.write(new File(binDir, "agy-upgrade").toPath(), "truncated".getBytes(StandardCharsets.UTF_8));
            OverlaySync.SyncResult r4 = OverlaySync.syncIfNeeded(prefix, newOverlaySha, 2000L, assets);
            assertTrue("size drift healed automatically", r4.changed);
            assertEq("agy-upgrade restored", "new-upgrade-v3-hotfix",
                    new String(Files.readAllBytes(new File(binDir, "agy-upgrade").toPath()), StandardCharsets.UTF_8));
        } finally {
            deleteTree(root);
        }
    }

    public static void main(String[] args) throws Exception {
        testUpgradeRefreshWarmBootNoOpAndDriftHeal();
        System.out.println("OverlaySyncTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
