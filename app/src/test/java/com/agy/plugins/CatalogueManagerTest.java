package com.agy.plugins;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Pure-JVM unit tests for {@link CatalogueManager} security hardening (#27):
 * pinned RTK release + SHA-256 verification, HTTPS allowlisted catalogue URL validation,
 * bounded zip-bomb & traversal extraction, symlink-safe recursive delete, and
 * deadlock-free process output draining.
 */
public final class CatalogueManagerTest {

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
                    return Files.createTempDirectory(p, "agy-catalogue-test-");
                }
            }
        }
        Path fallback = Paths.get(System.getProperty("user.dir", "."), ".tmp-test");
        Files.createDirectories(fallback);
        return Files.createTempDirectory(fallback, "agy-catalogue-test-");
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

    private static void testPinnedRtkReleaseAndSha256() throws Exception {
        assertFalse("RTK URL does not use floating releases/latest",
                CatalogueManager.RTK_RELEASE_TAR_GZ.contains("/releases/latest/"));
        assertTrue("RTK URL contains pinned version",
                CatalogueManager.RTK_RELEASE_TAR_GZ.contains("/releases/download/" + CatalogueManager.RTK_VERSION + "/"));
        assertTrue("RTK SHA-256 is 64-char lowercase hex",
                CatalogueManager.RTK_RELEASE_SHA256.matches("^[0-9a-f]{64}$"));
        // Verify pinned URL itself passes download allowlist
        CatalogueManager.validateDownloadUrl(CatalogueManager.RTK_RELEASE_TAR_GZ);
        passed++;

        Path root = createTempRoot();
        try {
            File sample = root.resolve("sample.tar.gz").toFile();
            byte[] payload = "rtk-test-payload".getBytes(StandardCharsets.UTF_8);
            Files.write(sample.toPath(), payload);
            String expectedSha = com.agy.util.Sha256.of(sample);

            // Matching digest passes
            CatalogueManager.verifyFileSha256(sample, expectedSha, "RTK test");
            assertTrue("verified file kept on match", sample.isFile());

            // Mismatched digest fails closed and deletes tampered file
            boolean threw = false;
            try {
                CatalogueManager.verifyFileSha256(sample,
                        "0000000000000000000000000000000000000000000000000000000000000000", "RTK test");
            } catch (IOException expected) {
                threw = true;
                assertTrue("mismatch mentions SHA-256", expected.getMessage().contains("SHA-256"));
            }
            assertTrue("mismatched digest throws IOException", threw);
            assertFalse("tampered file deleted on mismatch", sample.exists());

            // Invalid expected checksum fails closed
            Files.write(sample.toPath(), payload);
            boolean threwInvalid = false;
            try {
                CatalogueManager.verifyFileSha256(sample, "not-a-sha", "RTK test");
            } catch (IOException expected) {
                threwInvalid = true;
            }
            assertTrue("invalid expected checksum rejected", threwInvalid);
        } finally {
            deleteTree(root);
        }
    }

    private static void testDownloadUrlValidation() throws Exception {
        // Valid GitHub repo URLs & trusted HTTPS zip hosts
        assertEq("resolve .git URL",
                "https://github.com/rtk-ai/rtk/archive/HEAD.zip",
                CatalogueManager.resolveGitHubArchiveUrl("https://github.com/rtk-ai/rtk.git"));
        assertEq("resolve ssh URL",
                "https://github.com/obra/superpowers/archive/HEAD.zip",
                CatalogueManager.resolveGitHubArchiveUrl("git@github.com:obra/superpowers.git"));
        assertEq("resolve http github upgraded to https",
                "https://github.com/pbakaus/impeccable/archive/HEAD.zip",
                CatalogueManager.resolveGitHubArchiveUrl("http://github.com/pbakaus/impeccable"));

        String[] allowedZipUrls = {
                "https://github.com/rtk-ai/rtk/archive/HEAD.zip",
                "https://codeload.github.com/rtk-ai/rtk/zip/refs/heads/main.zip",
                "https://raw.githubusercontent.com/org/repo/main/plugin.zip",
                "https://objects.githubusercontent.com/github-production-release-asset/1/asset.zip",
                "https://release-assets.githubusercontent.com/github-production-release-asset/1/asset.zip"
        };
        for (String ok : allowedZipUrls) {
            assertEq("allow trusted zip URL " + ok, ok, CatalogueManager.resolveGitHubArchiveUrl(ok));
        }

        // Rejected unsafe URLs
        String[] rejectedUrls = {
                "",
                "   ",
                "http://github.com/org/repo/archive/HEAD.zip",
                "http://127.0.0.1:45160/evil.zip",
                "file:///etc/passwd#.zip",
                "ftp://github.com/org/repo/a.zip",
                "https://evil.example.com/plugin.zip",
                "https://github.com.evil.com/org/repo/a.zip",
                "https://user:pass@github.com/org/repo/a.zip",
                "https://github.com:8443/org/repo/a.zip",
                "https://github.com/org/repo/../../secret.zip",
                "https://github.com/org/repo/%2e%2e/secret.zip",
                "https://github.com/org/repo/%2e%2E/secret.zip",
                "https://github.com/org/repo/%2E%2e/secret.zip",
                "https://github.com/org/repo/.%2e/secret.zip",
                "https://github.com/org/repo/%2e./secret.zip",
                "https://github.com/org/repo/%5csecret.zip",
                "https://github.com/org/repo/%5Csecret.zip",
                "https://github.com/../etc/passwd",
                "https://github.com/org/repo\n.zip"
        };
        for (String bad : rejectedUrls) {
            boolean threw = false;
            try {
                CatalogueManager.resolveGitHubArchiveUrl(bad);
            } catch (IOException expected) {
                threw = true;
            }
            assertTrue("reject unsafe catalogue URL <" + bad + ">", threw);
        }
    }

    private static File writeZip(Path path, String[][] entries) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(path.toFile()))) {
            for (String[] kv : entries) {
                zos.putNextEntry(new ZipEntry(kv[0]));
                if (!kv[0].endsWith("/")) {
                    zos.write(kv[1].getBytes(StandardCharsets.UTF_8));
                }
                zos.closeEntry();
            }
        }
        return path.toFile();
    }

    private static void testUnzipBoundsAndTraversalProtection() throws Exception {
        Path root = createTempRoot();
        try {
            // 1. Valid archive succeeds
            File okZip = writeZip(root.resolve("ok.zip"), new String[][]{
                    {"repo-main/", ""},
                    {"repo-main/SKILL.md", "# Test Skill\n"}
            });
            File okOut = root.resolve("ok-out").toFile();
            CatalogueManager.unzipSafely(okZip, okOut, 1024 * 1024, 32);
            assertTrue("valid zip extracted", new File(okOut, "repo-main/SKILL.md").isFile());

            // 2. Zip-bomb exceeding max uncompressed bytes is rejected
            byte[] zeros = new byte[4096];
            File bombZip = root.resolve("bomb-size.zip").toFile();
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(bombZip))) {
                zos.putNextEntry(new ZipEntry("repo-main/big.bin"));
                for (int i = 0; i < 4; i++) {
                    zos.write(zeros); // 16 KiB uncompressed
                }
                zos.closeEntry();
            }
            boolean threwSize = false;
            try {
                CatalogueManager.unzipSafely(bombZip, root.resolve("bomb-size-out").toFile(), 8192, 32);
            } catch (IOException expected) {
                threwSize = true;
                assertTrue("size cap message mentions uncompressed size",
                        expected.getMessage().contains("uncompressed size"));
            }
            assertTrue("zip-bomb exceeding byte cap rejected", threwSize);

            // 3. Zip exceeding max entry count is rejected
            File manyZip = root.resolve("many.zip").toFile();
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(manyZip))) {
                for (int i = 0; i < 12; i++) {
                    zos.putNextEntry(new ZipEntry("repo-main/f" + i + ".txt"));
                    zos.write("x".getBytes(StandardCharsets.UTF_8));
                    zos.closeEntry();
                }
            }
            boolean threwCount = false;
            try {
                CatalogueManager.unzipSafely(manyZip, root.resolve("many-out").toFile(), 1024 * 1024, 10);
            } catch (IOException expected) {
                threwCount = true;
                assertTrue("entry cap message mentions entry count",
                        expected.getMessage().contains("entry count"));
            }
            assertTrue("zip exceeding entry cap rejected", threwCount);

            // 4. Zip slip ../ and backslash traversal rejected
            String[] badNames = {"../escape.txt", "a/../../escape.txt", "..\\escape.txt", "/etc/evil.txt"};
            for (int i = 0; i < badNames.length; i++) {
                File badZip = writeZip(root.resolve("bad-" + i + ".zip"), new String[][]{
                        {badNames[i], "pwned"}
                });
                boolean threwTraversal = false;
                try {
                    CatalogueManager.unzipSafely(badZip, root.resolve("bad-out-" + i).toFile(), 1024 * 1024, 32);
                } catch (IOException expected) {
                    threwTraversal = true;
                }
                assertTrue("zip traversal rejected: " + badNames[i], threwTraversal);
            }

            // 5. Pre-existing symlink inside extract dir pointing outside is blocked
            Path outside = root.resolve("outside-target");
            Files.createDirectories(outside);
            Path symExtract = root.resolve("sym-extract");
            Files.createDirectories(symExtract);
            Files.createSymbolicLink(symExtract.resolve("sub"), outside);
            File symZip = writeZip(root.resolve("sym.zip"), new String[][]{
                    {"sub/pwn.txt", "escape"}
            });
            boolean threwSym = false;
            try {
                CatalogueManager.unzipSafely(symZip, symExtract.toFile(), 1024 * 1024, 32);
            } catch (IOException expected) {
                threwSym = true;
            }
            assertTrue("symlink escape during unzip rejected", threwSym);
            assertFalse("outside dir untouched on symlink escape", Files.exists(outside.resolve("pwn.txt")));
        } finally {
            deleteTree(root);
        }
    }

    private static void testDeleteRecursiveIsSymlinkSafe() throws Exception {
        Path root = createTempRoot();
        try {
            Path outside = root.resolve("outside-keep");
            Files.createDirectories(outside);
            Path sentinel = outside.resolve("keep.txt");
            Files.write(sentinel, "safe".getBytes(StandardCharsets.UTF_8));

            Path pluginDir = root.resolve("plugin-to-delete");
            Files.createDirectories(pluginDir);
            Files.write(pluginDir.resolve("a.txt"), "delete-me".getBytes(StandardCharsets.UTF_8));
            Path dirLink = pluginDir.resolve("link-to-outside");
            Files.createSymbolicLink(dirLink, outside);
            Path danglingLink = pluginDir.resolve("dangling");
            Files.createSymbolicLink(danglingLink, root.resolve("missing-target"));

            CatalogueManager.deleteRecursive(pluginDir.toFile());

            assertFalse("plugin dir deleted", Files.exists(pluginDir, LinkOption.NOFOLLOW_LINKS));
            assertFalse("symlink unlinked", Files.exists(dirLink, LinkOption.NOFOLLOW_LINKS));
            assertFalse("dangling symlink unlinked", Files.exists(danglingLink, LinkOption.NOFOLLOW_LINKS));
            assertTrue("outside dir preserved", Files.isDirectory(outside));
            assertTrue("outside sentinel preserved", Files.isRegularFile(sentinel));
        } finally {
            deleteTree(root);
        }
    }

    private static void testRunBoundedWithDrainPrevents64kDeadlock() throws Exception {
        String sh = new File("/system/bin/sh").canExecute() ? "/system/bin/sh" : "/bin/sh";
        // Emit > 128 KiB across stdout and stderr (2x Linux 64 KiB pipe buffer)
        String script = "i=0; line='0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef'; "
                + "while [ $i -lt 1200 ]; do echo \"$line\"; echo \"$line\" >&2; i=$((i+1)); done";
        ProcessBuilder pb = new ProcessBuilder(sh, "-c", script);
        long start = System.currentTimeMillis();
        boolean finished = CatalogueManager.runBoundedWithDrain(pb, 8000L, "TestRtkDrain");
        long elapsed = System.currentTimeMillis() - start;
        assertTrue("process writing >128KiB stdout+stderr finished without pipe deadlock", finished);
        assertTrue("completed well before timeout (elapsed=" + elapsed + "ms)", elapsed < 7500L);
    }

    public static void main(String[] args) throws Exception {
        testPinnedRtkReleaseAndSha256();
        testDownloadUrlValidation();
        testUnzipBoundsAndTraversalProtection();
        testDeleteRecursiveIsSymlinkSafe();
        testRunBoundedWithDrainPrevents64kDeadlock();
        System.out.println("CatalogueManagerTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
