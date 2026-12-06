package com.agy.runtime;

import com.agy.util.Sha256;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-JVM unit tests for {@link CoreInstaller} atomic runtime staging/eviction
 * (Issue #3) and {@link ShellBridgeInstaller#isProtectedRuntimeBinary(String)}.
 */
public final class CoreInstallerTest {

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
        Path base = Paths.get(System.getProperty("java.io.tmpdir", "/tmp"));
        if (!Files.isDirectory(base) || !Files.isWritable(base)) {
            base = Paths.get(System.getProperty("user.dir", "."), ".tmp-test");
            Files.createDirectories(base);
        }
        return Files.createTempDirectory(base, "agy-core-installer-test");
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

    private static CoreInstaller.FsOps nioFs(final boolean failRename,
                                             final String undeletableName,
                                             final AtomicInteger removeAttempts) {
        return new CoreInstaller.FsOps() {
            @Override
            public CoreInstaller.StatInfo lstat(File path) {
                Path p = path.toPath();
                if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
                    return new CoreInstaller.StatInfo(CoreInstaller.EntryKind.MISSING, 0);
                }
                if (Files.isSymbolicLink(p)) {
                    return new CoreInstaller.StatInfo(CoreInstaller.EntryKind.SYMLINK, 0777);
                }
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    return new CoreInstaller.StatInfo(CoreInstaller.EntryKind.DIRECTORY, 0755);
                }
                return new CoreInstaller.StatInfo(CoreInstaller.EntryKind.FILE, 0644);
            }

            @Override
            public void ensureOwnerRwx(File dir, int currentMode) {
                dir.setReadable(true, true);
                dir.setWritable(true, true);
                dir.setExecutable(true, true);
            }

            @Override
            public String[] list(File dir) {
                return dir.list();
            }

            @Override
            public void remove(File path) throws IOException {
                if (removeAttempts != null) {
                    removeAttempts.incrementAndGet();
                }
                if (undeletableName != null && undeletableName.equals(path.getName())) {
                    throw new IOException("simulated EBUSY/ENOTEMPTY on " + path);
                }
                Files.deleteIfExists(path.toPath());
            }

            @Override
            public boolean rename(File from, File to) {
                if (failRename) {
                    return false;
                }
                try {
                    Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE);
                    return true;
                } catch (IOException e) {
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
    }

    /**
     * Issue #3 regression test: even when an entry inside the old runtime directory
     * refuses to be deleted (simulated Android 10 EBUSY/ENOTEMPTY), atomic rename eviction
     * moves the old runtime aside so the fresh runtime installs cleanly without failing startup.
     */
    private static void testAtomicEvictionSucceedsEvenWhenOldRuntimeCannotBeDeleted() throws Exception {
        Path root = createTempRoot();
        try {
            File filesDir = root.toFile();
            File runtimeDir = new File(filesDir, "runtime");
            File oldBin = new File(runtimeDir, "bin");
            assertTrue("mkdir old runtime/bin", oldBin.mkdirs());
            Files.write(new File(oldBin, "stubborn.bin").toPath(), "old".getBytes(StandardCharsets.UTF_8));
            // Also simulate dangling symlink inside old runtime/ (v2.38.1 agy-ex scenario)
            try {
                Files.createSymbolicLink(new File(runtimeDir, "agy-ex").toPath(),
                        new File(oldBin, "missing-target").toPath());
            } catch (UnsupportedOperationException | IOException ignored) {
                // Storage FS without symlink support (e.g. FUSE /sdcard) still tests stubborn file
            }

            CoreInstaller.FsOps stubbornFs = nioFs(false, "stubborn.bin", null);
            CoreInstaller.replaceRuntimeDir(filesDir, runtimeDir, new CoreInstaller.StageInstaller() {
                @Override
                public void populateStage(File stageDir) throws IOException {
                    File bin = new File(stageDir, "bin");
                    assertTrue("mkdir staged bin", bin.mkdirs());
                    Files.write(new File(bin, "language_server").toPath(),
                            "v2.38.2-core".getBytes(StandardCharsets.UTF_8));
                }
            }, stubbornFs);

            File newCore = new File(runtimeDir, "bin/language_server");
            assertTrue("new runtime core exists", newCore.isFile());
            String content = new String(Files.readAllBytes(newCore.toPath()), StandardCharsets.UTF_8);
            assertEq("new runtime content", "v2.38.2-core", content);

            // Evicted .runtime-old-* remains until next startup cleanup when stubborn file releases
            String[] entries = filesDir.list();
            boolean hasOldDir = false;
            boolean hasStageDir = false;
            if (entries != null) {
                for (String n : entries) {
                    if (n.startsWith(CoreInstaller.RUNTIME_OLD_PREFIX)) hasOldDir = true;
                    if (n.startsWith(CoreInstaller.RUNTIME_STAGE_PREFIX)) hasStageDir = true;
                }
            }
            assertTrue("evicted old runtime dir preserved for deferred cleanup", hasOldDir);
            assertFalse("no leftover stage dir after swap", hasStageDir);

            // Next launch cleans up the deferred .runtime-old-* once file is no longer busy
            CoreInstaller.cleanupStaleRuntimeDirs(filesDir, nioFs(false, null, null));
            String[] afterCleanup = filesDir.list();
            boolean oldRemains = false;
            if (afterCleanup != null) {
                for (String n : afterCleanup) {
                    if (n.startsWith(CoreInstaller.RUNTIME_OLD_PREFIX)) oldRemains = true;
                }
            }
            assertFalse("stale .runtime-old-* cleaned on next launch", oldRemains);
        } finally {
            deleteTree(root);
        }
    }

    /**
     * If staging fails (e.g. manifest verification error or I/O error), the existing runtime
     * must remain intact and the partial stage directory must be cleaned up.
     */
    private static void testFailedStagingPreservesExistingRuntimeAndCleansStage() throws Exception {
        Path root = createTempRoot();
        try {
            File filesDir = root.toFile();
            File runtimeDir = new File(filesDir, "runtime");
            assertTrue("mkdir existing runtime", runtimeDir.mkdirs());
            Files.write(new File(runtimeDir, "keep.txt").toPath(), "intact".getBytes(StandardCharsets.UTF_8));

            boolean threw = false;
            try {
                CoreInstaller.replaceRuntimeDir(filesDir, runtimeDir, new CoreInstaller.StageInstaller() {
                    @Override
                    public void populateStage(File stageDir) throws IOException {
                        Files.write(new File(stageDir, "partial.bin").toPath(),
                                "half".getBytes(StandardCharsets.UTF_8));
                        throw new IOException("simulated disk full");
                    }
                }, nioFs(false, null, null));
            } catch (IOException expected) {
                threw = true;
            }
            assertTrue("staging error propagated", threw);
            assertTrue("existing runtime preserved", new File(runtimeDir, "keep.txt").isFile());
            String[] entries = filesDir.list();
            boolean hasStage = false;
            if (entries != null) {
                for (String n : entries) {
                    if (n.startsWith(CoreInstaller.RUNTIME_STAGE_PREFIX)) hasStage = true;
                }
            }
            assertFalse("failed stage dir cleaned up", hasStage);
        } finally {
            deleteTree(root);
        }
    }

    /**
     * If final swap rename fails after evicting the old runtime, the old runtime must be
     * rolled back into place.
     */
    private static void testRollbackOnSwapFailure() throws Exception {
        Path root = createTempRoot();
        try {
            File filesDir = root.toFile();
            File runtimeDir = new File(filesDir, "runtime");
            assertTrue("mkdir existing runtime", runtimeDir.mkdirs());
            Files.write(new File(runtimeDir, "keep.txt").toPath(), "original".getBytes(StandardCharsets.UTF_8));

            final CoreInstaller.FsOps real = nioFs(false, null, null);
            final AtomicInteger renameCalls = new AtomicInteger(0);
            CoreInstaller.FsOps failSecondRename = new CoreInstaller.FsOps() {
                @Override public CoreInstaller.StatInfo lstat(File path) throws IOException { return real.lstat(path); }
                @Override public void ensureOwnerRwx(File dir, int currentMode) { real.ensureOwnerRwx(dir, currentMode); }
                @Override public String[] list(File dir) { return real.list(dir); }
                @Override public void remove(File path) throws IOException { real.remove(path); }
                @Override public void mkdirs(File dir) throws IOException { real.mkdirs(dir); }
                @Override
                public boolean rename(File from, File to) {
                    int call = renameCalls.incrementAndGet();
                    if (call == 2) {
                        // Fail stage -> runtime swap; allow eviction (#1) and rollback (#3)
                        return false;
                    }
                    return real.rename(from, to);
                }
            };

            boolean threw = false;
            try {
                CoreInstaller.replaceRuntimeDir(filesDir, runtimeDir, new CoreInstaller.StageInstaller() {
                    @Override
                    public void populateStage(File stageDir) throws IOException {
                        Files.write(new File(stageDir, "new.txt").toPath(), "staged".getBytes(StandardCharsets.UTF_8));
                    }
                }, failSecondRename);
            } catch (IOException expected) {
                threw = true;
            }
            assertTrue("swap failure threw IOException", threw);
            assertEq("rolled back original runtime", "original",
                    new String(Files.readAllBytes(new File(runtimeDir, "keep.txt").toPath()),
                            StandardCharsets.UTF_8));
        } finally {
            deleteTree(root);
        }
    }

    /**
     * Hard safety guard: refusing to wipe .gemini user data or paths outside filesDir.
     */
    private static void testSafetyGuardRefusesGeminiUserData() throws Exception {
        Path root = createTempRoot();
        try {
            File filesDir = root.toFile();
            File geminiDir = new File(filesDir, RuntimePaths.GEMINI_DIR);
            assertTrue("mkdir .gemini", geminiDir.mkdirs());
            Files.write(new File(geminiDir, "important.json").toPath(), "{}".getBytes(StandardCharsets.UTF_8));

            final AtomicBoolean touched = new AtomicBoolean(false);
            boolean threw = false;
            try {
                CoreInstaller.replaceRuntimeDir(filesDir, geminiDir, new CoreInstaller.StageInstaller() {
                    @Override
                    public void populateStage(File stageDir) {
                        touched.set(true);
                    }
                }, nioFs(false, null, null));
            } catch (IOException expected) {
                threw = true;
            }
            assertTrue("refused replacing .gemini", threw);
            assertTrue(".gemini user data untouched", new File(geminiDir, "important.json").isFile());
        } finally {
            deleteTree(root);
        }
    }

    private static void testProtectedRuntimeBinaries() {
        assertTrue("language_server protected", ShellBridgeInstaller.isProtectedRuntimeBinary(RuntimePaths.CORE_NAME));
        assertTrue("glibc loader protected", ShellBridgeInstaller.isProtectedRuntimeBinary(RuntimePaths.LOADER_NAME));
        assertTrue("agy-core protected", ShellBridgeInstaller.isProtectedRuntimeBinary("agy-core"));
        assertTrue("bash protected", ShellBridgeInstaller.isProtectedRuntimeBinary("bash"));
        assertTrue("sh protected", ShellBridgeInstaller.isProtectedRuntimeBinary("sh"));
        assertTrue("torch protected", ShellBridgeInstaller.isProtectedRuntimeBinary("torch"));
        assertTrue("bridge marker protected", ShellBridgeInstaller.isProtectedRuntimeBinary(".agy-bridges"));
        assertFalse("normal tool python3 not protected", ShellBridgeInstaller.isProtectedRuntimeBinary("python3"));
        assertFalse("normal tool git not protected", ShellBridgeInstaller.isProtectedRuntimeBinary("git"));
        assertFalse("null not protected", ShellBridgeInstaller.isProtectedRuntimeBinary(null));
    }

    private static void testManifestVerifierChecksCoreExecutableSha256() throws Exception {
        Path root = createTempRoot();
        try {
            File runtimeDir = root.toFile();
            File binDir = new File(runtimeDir, "bin");
            File libDir = new File(runtimeDir, "lib");
            assertTrue("mkdir bin", binDir.mkdirs());
            assertTrue("mkdir lib", libDir.mkdirs());

            File coreBin = new File(binDir, RuntimePaths.CORE_NAME);
            File compatLib = new File(libDir, "liblse_compat.so");
            byte[] validCoreBytes = "ELF-valid-core-bytes".getBytes(StandardCharsets.UTF_8);
            byte[] compatBytes = "ELF-compat-lib".getBytes(StandardCharsets.UTF_8);
            Files.write(coreBin.toPath(), validCoreBytes);
            Files.write(compatLib.toPath(), compatBytes);

            String coreSha = Sha256.of(coreBin);
            String compatSha = Sha256.of(compatLib);
            String manifestJson = "{\"schema\":1,\"files\":{"
                    + "\"bin/liblanguage_server.so\":\"" + coreSha + "\","
                    + "\"lib/liblse_compat.so\":\"" + compatSha + "\""
                    + "}}";

            // 1. Valid core executable passes SHA-256 verification
            String okErr = ManifestVerifier.verifyError(
                    new ByteArrayInputStream(manifestJson.getBytes(StandardCharsets.UTF_8)), runtimeDir);
            assertEq("valid manifest passes", null, okErr);

            // 2. Corrupted liblanguage_server.so with IDENTICAL non-zero length MUST be rejected!
            byte[] corruptCoreBytes = "ELF-CORRUPT-00-bytes".getBytes(StandardCharsets.UTF_8);
            assertEq("same non-zero length as valid core", validCoreBytes.length, corruptCoreBytes.length);
            Files.write(coreBin.toPath(), corruptCoreBytes);

            String corruptErr = ManifestVerifier.verifyError(
                    new ByteArrayInputStream(manifestJson.getBytes(StandardCharsets.UTF_8)), runtimeDir);
            assertTrue("corrupted core executable rejected",
                    corruptErr != null && corruptErr.contains("hash mismatch")
                            && corruptErr.contains("liblanguage_server.so"));

            // 3. Flat manifest format also verifies and rejects corrupted core executable
            String flatManifest = "{\"bin/liblanguage_server.so\":\"" + coreSha + "\"}";
            String flatErr = ManifestVerifier.verifyError(
                    new ByteArrayInputStream(flatManifest.getBytes(StandardCharsets.UTF_8)), runtimeDir);
            assertTrue("flat manifest rejects corrupted core",
                    flatErr != null && flatErr.contains("hash mismatch"));

            // 4. Restoring valid core passes flat manifest
            Files.write(coreBin.toPath(), validCoreBytes);
            String flatOk = ManifestVerifier.verifyError(
                    new ByteArrayInputStream(flatManifest.getBytes(StandardCharsets.UTF_8)), runtimeDir);
            assertEq("valid flat manifest passes", null, flatOk);

            // 5. Missing file fails closed
            assertTrue("delete core bin", coreBin.delete());
            String missingErr = ManifestVerifier.verifyError(
                    new ByteArrayInputStream(manifestJson.getBytes(StandardCharsets.UTF_8)), runtimeDir);
            assertTrue("missing core rejected",
                    missingErr != null && missingErr.contains("missing runtime file"));
        } finally {
            deleteTree(root);
        }
    }

    public static void main(String[] args) throws Exception {
        testAtomicEvictionSucceedsEvenWhenOldRuntimeCannotBeDeleted();
        testFailedStagingPreservesExistingRuntimeAndCleansStage();
        testRollbackOnSwapFailure();
        testSafetyGuardRefusesGeminiUserData();
        testProtectedRuntimeBinaries();
        testManifestVerifierChecksCoreExecutableSha256();
        System.out.println("CoreInstallerTest: " + passed + " assertions passed.");
    }
}
