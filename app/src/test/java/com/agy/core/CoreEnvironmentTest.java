package com.agy.core;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;

/**
 * Pure-JVM unit tests for {@link CoreEnvironment} adaptive {@code GOMEMLIMIT}
 * tiering, explicit override preservation, and {@code /proc/meminfo} parsing.
 */
public final class CoreEnvironmentTest {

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

    private static void testComputeGoMemLimitTiers() {
        long gib = CoreEnvironment.GIB;
        assertEq("unknown 0 -> 1024MiB", "1024MiB", CoreEnvironment.computeGoMemLimit(0L));
        assertEq("negative -> 1024MiB", "1024MiB", CoreEnvironment.computeGoMemLimit(-1L));
        assertEq("3 GiB -> 768MiB", "768MiB", CoreEnvironment.computeGoMemLimit(3L * gib));
        assertEq("3.7 GiB -> 768MiB", "768MiB", CoreEnvironment.computeGoMemLimit(3_900_000_000L));
        assertEq("exact 4 GiB -> 768MiB", "768MiB", CoreEnvironment.computeGoMemLimit(4L * gib));
        assertEq("4 GiB + 1 -> 1024MiB", "1024MiB", CoreEnvironment.computeGoMemLimit(4L * gib + 1L));
        assertEq("exact 6 GiB -> 1024MiB", "1024MiB", CoreEnvironment.computeGoMemLimit(6L * gib));
        assertEq("6 GiB + 1 -> 1536MiB", "1536MiB", CoreEnvironment.computeGoMemLimit(6L * gib + 1L));
        assertEq("exact 8 GiB -> 1536MiB", "1536MiB", CoreEnvironment.computeGoMemLimit(8L * gib));
        assertEq("8 GiB + 1 -> 2048MiB", "2048MiB", CoreEnvironment.computeGoMemLimit(8L * gib + 1L));
        assertEq("12 GiB -> 2048MiB", "2048MiB", CoreEnvironment.computeGoMemLimit(12L * gib));
        assertEq("16 GiB -> 2048MiB", "2048MiB", CoreEnvironment.computeGoMemLimit(16L * gib));
    }

    private static void testApplyRespectsUserOverride() {
        long gib = CoreEnvironment.GIB;
        Map<String, String> env = new HashMap<>();
        CoreEnvironment.applyGoMemLimit(env, 4L * gib);
        assertEq("sets GOMEMLIMIT when absent", "768MiB", env.get("GOMEMLIMIT"));

        // Blank override is treated as unset
        Map<String, String> blankEnv = new HashMap<>();
        blankEnv.put("GOMEMLIMIT", "   ");
        CoreEnvironment.applyGoMemLimit(blankEnv, 12L * gib);
        assertEq("blank override replaced", "2048MiB", blankEnv.get("GOMEMLIMIT"));

        // Explicit user override is never overwritten
        Map<String, String> userEnv = new HashMap<>();
        userEnv.put("GOMEMLIMIT", "3072MiB");
        CoreEnvironment.applyGoMemLimit(userEnv, 4L * gib);
        assertEq("explicit override preserved", "3072MiB", userEnv.get("GOMEMLIMIT"));

        // Null-safe
        CoreEnvironment.applyGoMemLimit(null, 8L * gib);
        passed++;
    }

    private static void testProcMemInfoParsing() throws Exception {
        String sample = "MemTotal:        7812400 kB\n"
                + "MemFree:          512000 kB\n"
                + "MemAvailable:    3200000 kB\n";
        assertEq("standard kB MemTotal", 7812400L * 1024L, CoreEnvironment.parseMemTotalBytes(sample));
        assertEq("7.45 GiB maps to 1536MiB", "1536MiB",
                CoreEnvironment.computeGoMemLimit(CoreEnvironment.parseMemTotalBytes(sample)));

        assertEq("CRLF and mB unit", 4096L * 1024L * 1024L,
                CoreEnvironment.parseMemTotalBytes("Foo: 1 kB\r\nMemTotal: 4096 mB\r\n"));
        assertEq("missing MemTotal -> 0", 0L, CoreEnvironment.parseMemTotalBytes("MemFree: 1234 kB\n"));
        assertEq("malformed MemTotal -> 0", 0L, CoreEnvironment.parseMemTotalBytes("MemTotal: notanumber kB\n"));
        assertEq("empty -> 0", 0L, CoreEnvironment.parseMemTotalBytes(""));
        assertEq("null -> 0", 0L, CoreEnvironment.parseMemTotalBytes(null));

        File tmpDir = createTempDir("agy-meminfo-");
        File tmp = new File(tmpDir, "meminfo.txt");
        try {
            Files.write(tmp.toPath(), sample.getBytes(StandardCharsets.UTF_8));
            assertEq("readTotalRamFromMemInfo reads file", 7812400L * 1024L,
                    CoreEnvironment.readTotalRamFromMemInfo(tmp));
        } finally {
            tmp.delete();
            tmpDir.delete();
        }
        assertEq("missing file -> 0", 0L,
                CoreEnvironment.readTotalRamFromMemInfo(new File("/nonexistent/agy/meminfo")));
        assertTrue("detectTotalRamBytes(null) does not throw",
                CoreEnvironment.detectTotalRamBytes(null) >= 0L);
    }

    private static File createTempDir(String prefix) throws Exception {
        String home = System.getenv("HOME");
        String[] candidates = {
                System.getProperty("java.io.tmpdir"),
                System.getenv("TMPDIR"),
                home != null && !home.isEmpty() ? (home + "/tmp") : null,
                "/data/user/0/com.agy/cache",
                System.getProperty("user.dir")
        };
        for (String dir : candidates) {
            if (dir != null && !dir.isEmpty()) {
                File f = new File(dir);
                if (f.isDirectory() && f.canWrite()) {
                    return Files.createTempDirectory(f.toPath(), prefix).toFile();
                }
            }
        }
        return Files.createTempDirectory(prefix).toFile();
    }

    public static void main(String[] args) throws Exception {
        testComputeGoMemLimitTiers();
        testApplyRespectsUserOverride();
        testProcMemInfoParsing();
        System.out.println("CoreEnvironmentTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
