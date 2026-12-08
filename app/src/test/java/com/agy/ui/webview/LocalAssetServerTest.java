package com.agy.ui.webview;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Pure-JVM unit tests for {@link LocalAssetServer} versioned V8 bytecode caching,
 * {@link AppHtmlInjector} URL rewriting, and {@link WebViewLifecycle} timer pause predicates.
 */
public final class LocalAssetServerTest {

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

    private static void testCacheControlHeaders() {
        // Versioned static assets receive immutable 1-year Cache-Control for V8 bytecode caching
        String[] versionedAssets = {
                "/generated/main.js",
                "/generated/patches/web_optimizations.js",
                "/prism_bundle.js",
                "/compiled_tailwind.css",
                "/jetbox.css",
                "/fonts/inter.woff2",
                "/icons/logo.svg",
                "/dark.png"
        };
        for (String path : versionedAssets) {
            assertEq("versioned " + path + " is immutable",
                    LocalAssetServer.CACHE_CONTROL_IMMUTABLE,
                    LocalAssetServer.resolveCacheControl(path, "v=42-abcdef012345"));
            assertEq("versioned with extra query " + path + " is immutable",
                    LocalAssetServer.CACHE_CONTROL_IMMUTABLE,
                    LocalAssetServer.resolveCacheControl(path, "foo=1&v=42-abcdef012345"));
            assertEq("unversioned " + path + " stays no-store",
                    LocalAssetServer.CACHE_CONTROL_NO_STORE,
                    LocalAssetServer.resolveCacheControl(path, null));
            assertEq("empty ?v= on " + path + " stays no-store",
                    LocalAssetServer.CACHE_CONTROL_NO_STORE,
                    LocalAssetServer.resolveCacheControl(path, "v="));
        }

        // HTML and root MUST NEVER be cached even with ?v=
        assertEq("root no-store", LocalAssetServer.CACHE_CONTROL_NO_STORE,
                LocalAssetServer.resolveCacheControl("/", "v=42-abc"));
        assertEq("index.html no-store", LocalAssetServer.CACHE_CONTROL_NO_STORE,
                LocalAssetServer.resolveCacheControl("/index.html", "v=42-abc"));
        assertEq("nested htm no-store", LocalAssetServer.CACHE_CONTROL_NO_STORE,
                LocalAssetServer.resolveCacheControl("/sub/frame.htm", "v=42-abc"));

        // Dynamic / JSON endpoints stay no-store even with ?v=
        assertEq("json no-store", LocalAssetServer.CACHE_CONTROL_NO_STORE,
                LocalAssetServer.resolveCacheControl("/config.json", "v=42-abc"));
        assertEq("invalid token chars rejected", LocalAssetServer.CACHE_CONTROL_NO_STORE,
                LocalAssetServer.resolveCacheControl("/generated/main.js", "v=bad\"token"));
    }

    private static void testDeterministicAssetVersionBustsOnBundleChange() throws Exception {
        File webDir = Files.createTempDirectory("agy-web-ver-").toFile();
        try {
            File genDir = new File(webDir, "generated");
            File patchesDir = new File(genDir, "patches");
            assertTrue("mkdir patches", patchesDir.mkdirs());

            File mainJs = new File(genDir, "main.js");
            File patchJs = new File(patchesDir, "startup_ready.js");
            Files.write(mainJs.toPath(), "console.log('v1');".getBytes(StandardCharsets.UTF_8));
            Files.write(patchJs.toPath(), "window.__ready=1;".getBytes(StandardCharsets.UTF_8));

            String v1 = LocalAssetServer.computeAssetVersion(webDir, 42, 1_700_000_000_000L);
            String v1Repeat = LocalAssetServer.computeAssetVersion(webDir, 42, 1_700_000_000_000L);
            assertEq("deterministic across repeated calls", v1, v1Repeat);
            assertTrue("version token starts with appVersionCode", v1.startsWith("42-"));
            assertTrue("version token passes sanitizer", LocalAssetServer.sanitizeVersionToken(v1) != null);

            // Rebuilding APK (versionCode or lastUpdateTime) busts cache immediately
            String vBumpCode = LocalAssetServer.computeAssetVersion(webDir, 43, 1_700_000_000_000L);
            assertFalse("versionCode bump changes token", v1.equals(vBumpCode));
            String vBumpTime = LocalAssetServer.computeAssetVersion(webDir, 42, 1_700_000_001_000L);
            assertFalse("apkLastUpdateTime bump changes token", v1.equals(vBumpTime));

            // Updating main.js content/size busts cache immediately
            Files.write(mainJs.toPath(), "console.log('v2-rebuilt-bundle');".getBytes(StandardCharsets.UTF_8));
            String vAfterMain = LocalAssetServer.computeAssetVersion(webDir, 42, 1_700_000_000_000L);
            assertFalse("rebuilt main.js changes token", v1.equals(vAfterMain));

            // Updating a patch script busts cache immediately
            Files.write(patchJs.toPath(), "window.__ready=2;console.log('patched');".getBytes(StandardCharsets.UTF_8));
            String vAfterPatch = LocalAssetServer.computeAssetVersion(webDir, 42, 1_700_000_000_000L);
            assertFalse("updated patch changes token", vAfterMain.equals(vAfterPatch));

            // Null/missing dir safely returns a valid token
            String fallback = LocalAssetServer.computeAssetVersion(null, 42, 0L);
            assertTrue("null webDir returns valid token", LocalAssetServer.sanitizeVersionToken(fallback) != null);
        } finally {
            deleteRecursive(webDir);
        }
    }

    private static void testHtmlVersionRewriting() {
        String sampleHtml = "<!doctype html><html><head>"
                + "<link rel=\"icon\" href=\"data:image/svg+xml,%3Csvg/%3E\" />"
                + "<link rel=\"preconnect\" href=\"https://www.gstatic.com\" />"
                + "<link rel=\"stylesheet\" href=\"./jetbox.css\" />"
                + "<link rel=\"stylesheet\" href=\"./compiled_tailwind.css\" />"
                + "<script src=\"./generated/boot/theme-bootstrap.js\"></script>"
                + "<script defer src=\"./prism_bundle.js\"></script>"
                + "<script defer src=\"./generated/main.js\"></script>"
                + "<script src=\"./already.js?v=custom1\"></script>"
                + "<link rel=\"prefetch\" href=\"./index.html\" />"
                + "</head><body></body></html>";

        String rewritten = AppHtmlInjector.appendAssetVersionToHtml(sampleHtml, "42-a1b2c3d4e5f6");
        assertTrue("jetbox.css versioned", rewritten.contains("href=\"./jetbox.css?v=42-a1b2c3d4e5f6\""));
        assertTrue("tailwind versioned", rewritten.contains("href=\"./compiled_tailwind.css?v=42-a1b2c3d4e5f6\""));
        assertTrue("boot script versioned", rewritten.contains("src=\"./generated/boot/theme-bootstrap.js?v=42-a1b2c3d4e5f6\""));
        assertTrue("prism_bundle versioned", rewritten.contains("src=\"./prism_bundle.js?v=42-a1b2c3d4e5f6\""));
        assertTrue("main.js versioned", rewritten.contains("src=\"./generated/main.js?v=42-a1b2c3d4e5f6\""));
        assertTrue("data URI untouched", rewritten.contains("href=\"data:image/svg+xml,%3Csvg/%3E\""));
        assertTrue("https preconnect untouched", rewritten.contains("href=\"https://www.gstatic.com\""));
        assertTrue("already versioned untouched", rewritten.contains("src=\"./already.js?v=custom1\""));
        assertTrue("html link untouched", rewritten.contains("href=\"./index.html\""));

        // Idempotent on second pass
        assertEq("idempotent rewrite", rewritten,
                AppHtmlInjector.appendAssetVersionToHtml(rewritten, "42-a1b2c3d4e5f6"));

        // Query + fragment preservation
        assertEq("preserves existing query and fragment",
                "./app.js?mode=1&v=42-abc#sec",
                AppHtmlInjector.appendVersionToUrl("./app.js?mode=1#sec", "42-abc"));
    }

    private static void testWebViewTimerPausePredicate() {
        assertTrue("pause when completely idle",
                WebViewLifecycle.shouldPauseTimers(false, false, false, false));
        assertFalse("keep alive during voice",
                WebViewLifecycle.shouldPauseTimers(true, false, false, false));
        assertFalse("keep alive during stream",
                WebViewLifecycle.shouldPauseTimers(false, true, false, false));
        assertFalse("keep alive during remote desktop",
                WebViewLifecycle.shouldPauseTimers(false, false, true, false));
        assertFalse("keep alive during pending permission prompt",
                WebViewLifecycle.shouldPauseTimers(false, false, false, true));
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        f.delete();
    }

    public static void main(String[] args) throws Exception {
        testCacheControlHeaders();
        testDeterministicAssetVersionBustsOnBundleChange();
        testHtmlVersionRewriting();
        testWebViewTimerPausePredicate();
        System.out.println("LocalAssetServerTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
