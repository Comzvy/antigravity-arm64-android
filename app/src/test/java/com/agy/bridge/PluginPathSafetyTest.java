package com.agy.bridge;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;

/**
 * Pure-JVM unit tests for {@link AndroidBridge} local plugin UID validation,
 * canonical containment, and symlink-safe recursive deletion.
 */
public final class PluginPathSafetyTest {

    private static int passed = 0;

    private static void assertEq(String label, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + ": expected <" + expected + "> but got <" + actual + ">");
        }
        passed++;
    }

    private static void assertNull(String label, Object actual) {
        if (actual != null) {
            throw new AssertionError(label + ": expected null but got <" + actual + ">");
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

    private static void testSanitizePluginUid() {
        String[] rejected = {
                null,
                "",
                "   ",
                ".",
                "..",
                ".hidden",
                "..hidden",
                "../x",
                "..\\x",
                "a/../b",
                "a/b",
                "a\\b",
                "foo..bar",
                "bad\0uid",
                "space uid",
                "plugin:1"
        };
        for (String bad : rejected) {
            assertNull("reject unsafe uid <" + bad + ">", AndroidBridge.sanitizePluginUid(bad));
        }

        assertEq("accept kebab uid", "gemini-api-dev", AndroidBridge.sanitizePluginUid("gemini-api-dev"));
        assertEq("accept trimmed uid", "android_developer", AndroidBridge.sanitizePluginUid("  android_developer "));
        assertEq("accept internal single dot", "plugin.v1", AndroidBridge.sanitizePluginUid("plugin.v1"));
        assertEq("accept alphanumeric uid", "MyPlugin_123", AndroidBridge.sanitizePluginUid("MyPlugin_123"));
    }

    private static Path resolveWritableTempBase() throws Exception {
        String[] candidates = {
                System.getProperty("java.io.tmpdir"),
                System.getenv("TMPDIR"),
                System.getenv("PREFIX") != null ? System.getenv("PREFIX") + "/tmp" : null,
                "/tmp"
        };
        for (String c : candidates) {
            if (c != null && !c.isEmpty()) {
                Path p = java.nio.file.Paths.get(c);
                if (Files.isDirectory(p) && Files.isWritable(p)) {
                    return p;
                }
            }
        }
        Path fallback = java.nio.file.Paths.get(System.getProperty("user.dir", "."), ".tmp-test");
        Files.createDirectories(fallback);
        return fallback;
    }

    private static void testResolveSafePluginDirAndSymlinkDelete() throws Exception {
        Path tmpBase = resolveWritableTempBase();
        Path tmpRoot = Files.createTempDirectory(tmpBase, "agy-plugin-safety-");
        try {
            Path pluginsPath = tmpRoot.resolve("plugins");
            Path outsidePath = tmpRoot.resolve("outside");
            Files.createDirectories(pluginsPath);
            Files.createDirectories(outsidePath);

            Path outsideSentinel = outsidePath.resolve("important.txt");
            Files.write(outsideSentinel, "do-not-delete".getBytes(StandardCharsets.UTF_8));

            File pluginsDir = pluginsPath.toFile();
            assertNull("resolve rejects '..'", AndroidBridge.resolveSafePluginDir(pluginsDir, ".."));
            assertNull("resolve rejects '.'", AndroidBridge.resolveSafePluginDir(pluginsDir, "."));
            assertNull("resolve rejects '.hidden'", AndroidBridge.resolveSafePluginDir(pluginsDir, ".hidden"));
            assertNull("resolve rejects '../x'", AndroidBridge.resolveSafePluginDir(pluginsDir, "../x"));

            File validDir = AndroidBridge.resolveSafePluginDir(pluginsDir, "gemini-api-dev");
            assertTrue("resolve accepts valid uid", validDir != null);
            assertEq("resolved dir name", "gemini-api-dev", validDir.getName());

            // Top-level symlink inside plugins/ pointing outside must be rejected by resolveSafePluginDir
            Path topLevelEscape = pluginsPath.resolve("escape-plugin");
            Files.createSymbolicLink(topLevelEscape, outsidePath);
            assertNull("resolve rejects symlink escaping pluginsDir",
                    AndroidBridge.resolveSafePluginDir(pluginsDir, "escape-plugin"));
            assertTrue("outside sentinel untouched after rejected resolve", Files.exists(outsideSentinel));

            // Direct deleteRecursive on a symlink to an outside directory unlinks only the symlink
            AndroidBridge.deleteRecursive(topLevelEscape.toFile());
            assertFalse("top-level symlink itself unlinked",
                    Files.exists(topLevelEscape, LinkOption.NOFOLLOW_LINKS));
            assertTrue("outside directory preserved after deleting symlink", Files.isDirectory(outsidePath));
            assertTrue("outside sentinel preserved after deleting symlink", Files.exists(outsideSentinel));

            // Real plugin directory containing a nested symlink to outside_dir AND a dangling symlink
            Path pluginPath = pluginsPath.resolve("normal-plugin");
            Files.createDirectories(pluginPath);
            Path ownFile = pluginPath.resolve("plugin.json");
            Files.write(ownFile, "{\"uid\":\"normal-plugin\"}".getBytes(StandardCharsets.UTF_8));
            Path nestedSymlink = pluginPath.resolve("nested-link");
            Files.createSymbolicLink(nestedSymlink, outsidePath);
            Path danglingSymlink = pluginPath.resolve("dangling-link");
            Files.createSymbolicLink(danglingSymlink, tmpRoot.resolve("does-not-exist-target"));

            AndroidBridge.deleteRecursive(pluginPath.toFile());

            assertFalse("plugin directory removed", Files.exists(pluginPath, LinkOption.NOFOLLOW_LINKS));
            assertFalse("nested symlink removed", Files.exists(nestedSymlink, LinkOption.NOFOLLOW_LINKS));
            assertFalse("dangling symlink removed", Files.exists(danglingSymlink, LinkOption.NOFOLLOW_LINKS));
            assertTrue("outside directory STILL intact after recursive delete", Files.isDirectory(outsidePath));
            assertTrue("outside sentinel STILL intact after recursive delete", Files.exists(outsideSentinel));
            assertEq("outside sentinel content unchanged",
                    "do-not-delete",
                    new String(Files.readAllBytes(outsideSentinel), StandardCharsets.UTF_8));
        } finally {
            Files.walk(tmpRoot)
                    .sorted(Comparator.reverseOrder())
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (Exception ignored) {
                        }
                    });
        }
    }

    public static void main(String[] args) throws Exception {
        testSanitizePluginUid();
        testResolveSafePluginDirAndSymlinkDelete();
        System.out.println("PluginPathSafetyTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
