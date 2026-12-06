package com.agy.core;

import java.io.File;

/**
 * Pure-JVM unit tests for {@link CoreServerService} daemon command execution
 * deadlock prevention (#27).
 */
public final class CoreServerServiceTest {

    private static int passed = 0;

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

    private static void testRunDaemonCommandDrainsLargeOutputWithoutDeadlock() throws Exception {
        String sh = new File("/system/bin/sh").canExecute() ? "/system/bin/sh" : "/bin/sh";
        String script = "i=0; line='0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef'; "
                + "while [ $i -lt 1200 ]; do echo \"$line\"; echo \"$line\" >&2; i=$((i+1)); done";
        ProcessBuilder pb = new ProcessBuilder(sh, "-c", script);
        long start = System.currentTimeMillis();
        boolean finished = CoreServerService.runDaemonCommand(pb, 8000L, "TestDaemonDrain");
        long elapsed = System.currentTimeMillis() - start;
        assertTrue("daemon command writing >128KiB finished cleanly", finished);
        assertTrue("completed without pipe deadlock (elapsed=" + elapsed + "ms)", elapsed < 7500L);
    }

    private static void testRunDaemonCommandEnforcesTimeout() throws Exception {
        String sh = new File("/system/bin/sh").canExecute() ? "/system/bin/sh" : "/bin/sh";
        ProcessBuilder pb = new ProcessBuilder(sh, "-c", "sleep 5");
        long start = System.currentTimeMillis();
        boolean finished = CoreServerService.runDaemonCommand(pb, 250L, "TestDaemonTimeout");
        long elapsed = System.currentTimeMillis() - start;
        assertFalse("slow daemon command times out", finished);
        assertTrue("timeout bounded (elapsed=" + elapsed + "ms)", elapsed < 3000L);
    }

    public static void main(String[] args) throws Exception {
        testRunDaemonCommandDrainsLargeOutputWithoutDeadlock();
        testRunDaemonCommandEnforcesTimeout();
        System.out.println("CoreServerServiceTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
