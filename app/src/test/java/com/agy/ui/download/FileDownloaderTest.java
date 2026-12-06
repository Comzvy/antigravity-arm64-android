package com.agy.ui.download;

import android.content.pm.PackageManager;
import android.os.Build;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Pure-JVM unit tests for {@link FileDownloader} Android 11+ permission decision
 * logic and synchronized FIFO pending download task queue.
 */
public final class FileDownloaderTest {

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

    private static void testStoragePermissionSdkDecision() {
        // Pre-Marshmallow (< API 23): install-time permission always granted
        assertTrue("API 21 granted without runtime flags",
                FileDownloader.isStoragePermissionGrantedForSdk(21, false, false));

        // Android 6..10 (API 23..29): checks WRITE_EXTERNAL_STORAGE
        assertFalse("API 23 denied without WRITE_EXTERNAL_STORAGE",
                FileDownloader.isStoragePermissionGrantedForSdk(Build.VERSION_CODES.M, false, false));
        assertFalse("API 29 denied when only manager flag true",
                FileDownloader.isStoragePermissionGrantedForSdk(29, true, false));
        assertTrue("API 28 granted with WRITE_EXTERNAL_STORAGE",
                FileDownloader.isStoragePermissionGrantedForSdk(28, false, true));
        assertTrue("API 29 granted with WRITE_EXTERNAL_STORAGE",
                FileDownloader.isStoragePermissionGrantedForSdk(29, false, true));

        // Android 11+ (API 30+): checks Environment.isExternalStorageManager(), NOT WRITE_EXTERNAL_STORAGE
        assertTrue("API 30 granted when All Files Access granted (WRITE_EXTERNAL_STORAGE denied)",
                FileDownloader.isStoragePermissionGrantedForSdk(Build.VERSION_CODES.R, true, false));
        assertTrue("API 33 granted when All Files Access granted (WRITE_EXTERNAL_STORAGE denied)",
                FileDownloader.isStoragePermissionGrantedForSdk(33, true, false));
        assertTrue("API 34 granted when All Files Access granted (WRITE_EXTERNAL_STORAGE denied)",
                FileDownloader.isStoragePermissionGrantedForSdk(34, true, false));
        assertFalse("API 30 denied when All Files Access missing even if legacy flag true",
                FileDownloader.isStoragePermissionGrantedForSdk(Build.VERSION_CODES.R, false, true));
        assertFalse("API 34 denied when All Files Access missing",
                FileDownloader.isStoragePermissionGrantedForSdk(34, false, false));

        // Runtime permission result helper
        assertFalse("null grantResults denied", FileDownloader.isPermissionResultGranted(null));
        assertFalse("empty grantResults denied", FileDownloader.isPermissionResultGranted(new int[0]));
        assertFalse("PERMISSION_DENIED rejected",
                FileDownloader.isPermissionResultGranted(new int[]{PackageManager.PERMISSION_DENIED}));
        assertTrue("PERMISSION_GRANTED accepted",
                FileDownloader.isPermissionResultGranted(new int[]{PackageManager.PERMISSION_GRANTED}));
    }

    private static void testPendingQueueFifoAndNoOverwrite() throws Exception {
        FileDownloader.clearPendingTasks();
        assertEq("queue starts empty", 0, FileDownloader.pendingTaskCount());

        // Null tasks are safely ignored
        FileDownloader.enqueuePendingTask(null);
        assertEq("null enqueue ignored", 0, FileDownloader.pendingTaskCount());

        FileDownloader.DownloadTask t1 = new FileDownloader.DownloadTask(
                "https://example.com/a.zip", "UA", "attachment; filename=a.zip", "application/zip", 10, null);
        FileDownloader.DownloadTask t2 = new FileDownloader.DownloadTask(
                "https://example.com/b.png", "UA", "attachment; filename=b.png", "image/png", 20, null);
        FileDownloader.DownloadTask t3 = new FileDownloader.DownloadTask(
                null, null, "blob.txt", "text/plain", 0, "aGVsbG8=");

        FileDownloader.enqueuePendingTask(t1);
        FileDownloader.enqueuePendingTask(t2);
        FileDownloader.enqueuePendingTask(t3);
        assertEq("all 3 queued without overwrite", 3, FileDownloader.pendingTaskCount());

        List<FileDownloader.DownloadTask> drained = FileDownloader.drainPendingTasks();
        assertEq("drained count", 3, drained.size());
        assertEq("FIFO #1", "https://example.com/a.zip", drained.get(0).url);
        assertEq("FIFO #2", "https://example.com/b.png", drained.get(1).url);
        assertEq("FIFO #3 blob", "aGVsbG8=", drained.get(2).base64Data);
        assertEq("queue empty after drain", 0, FileDownloader.pendingTaskCount());
        assertEq("second drain returns empty", 0, FileDownloader.drainPendingTasks().size());

        // Denial clears all queued tasks
        FileDownloader.enqueuePendingTask(t1);
        FileDownloader.enqueuePendingTask(t2);
        assertEq("2 queued before clear", 2, FileDownloader.pendingTaskCount());
        FileDownloader.clearPendingTasks();
        assertEq("queue empty after clear", 0, FileDownloader.pendingTaskCount());

        // Concurrent enqueue from multiple threads loses zero tasks
        final int threads = 4;
        final int perThread = 15;
        final CountDownLatch startGate = new CountDownLatch(1);
        final CountDownLatch doneGate = new CountDownLatch(threads);
        List<Thread> workers = new ArrayList<>();
        for (int th = 0; th < threads; th++) {
            final int id = th;
            Thread worker = new Thread(() -> {
                try {
                    startGate.await(3, TimeUnit.SECONDS);
                    for (int i = 0; i < perThread; i++) {
                        FileDownloader.enqueuePendingTask(new FileDownloader.DownloadTask(
                                "https://example.com/" + id + "_" + i, null, null, null, i, null));
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    doneGate.countDown();
                }
            });
            workers.add(worker);
            worker.start();
        }
        startGate.countDown();
        assertTrue("concurrent enqueue threads finished", doneGate.await(5, TimeUnit.SECONDS));
        List<FileDownloader.DownloadTask> concurrentDrained = FileDownloader.drainPendingTasks();
        assertEq("no tasks lost under concurrent enqueue", threads * perThread, concurrentDrained.size());
        assertEq("queue empty after concurrent drain", 0, FileDownloader.pendingTaskCount());
    }

    private static void testApkAutoOpenBlocked() {
        assertFalse("null file never auto-opened",
                FileDownloader.shouldAutoOpenDownloadedFile(null, "text/plain"));
        assertFalse(".apk never auto-opened (octet-stream)",
                FileDownloader.shouldAutoOpenDownloadedFile(
                        new java.io.File("/sdcard/Download/update.apk"), "application/octet-stream"));
        assertFalse(".APK uppercase never auto-opened (null mime)",
                FileDownloader.shouldAutoOpenDownloadedFile(
                        new java.io.File("/sdcard/Download/RELEASE.APK"), null));
        assertFalse(".apks never auto-opened",
                FileDownloader.shouldAutoOpenDownloadedFile(
                        new java.io.File("/sdcard/Download/bundle.apks"), "application/octet-stream"));
        assertFalse(".xapk never auto-opened",
                FileDownloader.shouldAutoOpenDownloadedFile(
                        new java.io.File("/sdcard/Download/bundle.xapk"), "application/octet-stream"));
        assertFalse("package-archive MIME never auto-opened even with .bin extension",
                FileDownloader.shouldAutoOpenDownloadedFile(
                        new java.io.File("/sdcard/Download/payload.bin"),
                        "application/vnd.android.package-archive"));
        assertFalse("package-archive MIME with charset never auto-opened",
                FileDownloader.shouldAutoOpenDownloadedFile(
                        new java.io.File("/sdcard/Download/payload.bin"),
                        "application/vnd.android.package-archive; charset=binary"));

        // Non-APK files still auto-open normally
        assertTrue(".pdf auto-opens",
                FileDownloader.shouldAutoOpenDownloadedFile(
                        new java.io.File("/sdcard/Download/report.pdf"), "application/pdf"));
        assertTrue(".png auto-opens",
                FileDownloader.shouldAutoOpenDownloadedFile(
                        new java.io.File("/sdcard/Download/photo.png"), "image/png"));
        assertTrue(".zip auto-opens",
                FileDownloader.shouldAutoOpenDownloadedFile(
                        new java.io.File("/sdcard/Download/archive.zip"), "application/zip"));
        assertTrue(".txt auto-opens",
                FileDownloader.shouldAutoOpenDownloadedFile(
                        new java.io.File("/sdcard/Download/notes.txt"), "text/plain"));
    }

    public static void main(String[] args) throws Exception {
        testStoragePermissionSdkDecision();
        testPendingQueueFifoAndNoOverwrite();
        testApkAutoOpenBlocked();
        System.out.println("FileDownloaderTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
