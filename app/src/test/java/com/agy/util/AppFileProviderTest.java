package com.agy.util;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;

/**
 * Pure-JVM unit tests for {@link AppFileProvider} canonical-path containment
 * and sensitive internal file denylist (#32).
 */
public final class AppFileProviderTest {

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
                    return Files.createTempDirectory(p, "agy-fileprovider-test-");
                }
            }
        }
        Path fallback = Paths.get(System.getProperty("user.dir", "."), ".tmp-test");
        Files.createDirectories(fallback);
        return Files.createTempDirectory(fallback, "agy-fileprovider-test-");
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

    private static void assertBlocked(String label, String rawPath,
                                      File filesDir, File cacheDir, File appDataDir,
                                      File extStorage) throws IOException {
        boolean threw = false;
        try {
            AppFileProvider.resolveAllowedFile(rawPath, filesDir, cacheDir, appDataDir, extStorage, null, null);
        } catch (SecurityException expected) {
            threw = true;
        }
        assertTrue(label + " blocked with SecurityException", threw);
    }

    private static void testDenylistAndBypassResistance() throws Exception {
        Path root = createTempRoot();
        try {
            Path appData = root.resolve("data/com.agy");
            Path filesDir = appData.resolve("files");
            Path cacheDir = appData.resolve("cache");
            Path sharedPrefs = appData.resolve("shared_prefs");
            Path geminiDir = filesDir.resolve(".gemini");
            Path logsDir = filesDir.resolve("logs");
            Path browserDir = filesDir.resolve(".config/cd4a");
            Path extStorage = root.resolve("sdcard");
            Path outside = root.resolve("outside");

            Files.createDirectories(filesDir);
            Files.createDirectories(cacheDir);
            Files.createDirectories(sharedPrefs);
            Files.createDirectories(geminiDir);
            Files.createDirectories(logsDir);
            Files.createDirectories(browserDir);
            Files.createDirectories(extStorage.resolve("Download"));
            Files.createDirectories(outside);

            Path okInternal = filesDir.resolve("projects/readme.txt");
            Files.createDirectories(okInternal.getParent());
            Files.write(okInternal, "hello".getBytes(StandardCharsets.UTF_8));
            Path okExternal = extStorage.resolve("Download/report.pdf");
            Files.write(okExternal, "%PDF".getBytes(StandardCharsets.UTF_8));
            // External project having a folder named shared_prefs must remain allowed
            Path okExternalPrefs = extStorage.resolve("Documents/app/shared_prefs/sample.xml");
            Files.createDirectories(okExternalPrefs.getParent());
            Files.write(okExternalPrefs, "<map/>".getBytes(StandardCharsets.UTF_8));
            Path okExternalBackupNote = extStorage.resolve("Download/agy-backups.txt");
            Files.write(okExternalBackupNote, "notes".getBytes(StandardCharsets.UTF_8));

            Path aiPrefs = sharedPrefs.resolve("agy_ai_models_prefs.xml");
            Files.write(aiPrefs, "<map><string name=\"key\">secret</string></map>".getBytes(StandardCharsets.UTF_8));
            Path geminiConfigDir = geminiDir.resolve("config");
            Files.createDirectories(geminiConfigDir);
            Path mcpConfig = geminiConfigDir.resolve("mcp_config.json");
            Files.write(mcpConfig, "{\"mcpServers\":{}}".getBytes(StandardCharsets.UTF_8));
            Path localLlmConfig = geminiConfigDir.resolve("local_llm_config.json");
            Files.write(localLlmConfig, "{\"hfToken\":\"hf_secret\"}".getBytes(StandardCharsets.UTF_8));
            Path agyBackupsDir = filesDir.resolve("agy-backups");
            Files.createDirectories(agyBackupsDir);
            Path agyBackupArchive = agyBackupsDir.resolve("latest.tar.gz");
            Files.write(agyBackupArchive, "archive".getBytes(StandardCharsets.UTF_8));
            Path bashHistory = filesDir.resolve(".bash_history");
            Files.write(bashHistory, "export TOKEN=1\n".getBytes(StandardCharsets.UTF_8));
            Path accountsVault = geminiDir.resolve("agy-google-accounts.json");
            Files.write(accountsVault, "{}".getBytes(StandardCharsets.UTF_8));
            Path accountsTmp = geminiDir.resolve("agy-google-accounts.json.tmp");
            Files.write(accountsTmp, "{}".getBytes(StandardCharsets.UTF_8));
            Path oauthToken = geminiDir.resolve("jetski-standalone-oauth-token");
            Files.write(oauthToken, "tok".getBytes(StandardCharsets.UTF_8));
            Path oauthTokenUnified = geminiDir.resolve("jetski-standalone-oauth-token-unified");
            Files.write(oauthTokenUnified, "tok-unified".getBytes(StandardCharsets.UTF_8));
            Path oauthTokenUnifiedSession = geminiDir.resolve("jetski-standalone-oauth-token-unified-session");
            Files.write(oauthTokenUnifiedSession, "".getBytes(StandardCharsets.UTF_8));
            Path gwToken = logsDir.resolve("gateway.token");
            Files.write(gwToken, "deadbeef".getBytes(StandardCharsets.UTF_8));
            Path browserState = logsDir.resolve("agent_browser.state");
            Files.write(browserState, "secret".getBytes(StandardCharsets.UTF_8));
            Path devToolsPort = browserDir.resolve("DevToolsActivePort");
            Files.write(devToolsPort, "45170\n/devtools/browser/abc\n".getBytes(StandardCharsets.UTF_8));
            Path outsideSecret = outside.resolve("secret.txt");
            Files.write(outsideSecret, "outside".getBytes(StandardCharsets.UTF_8));

            // Symlinks trying to evade the denylist or escape allowed roots
            Path symToPrefs = cacheDir.resolve("innocent.xml");
            Files.createSymbolicLink(symToPrefs, aiPrefs);
            Path symToGateway = filesDir.resolve("public.txt");
            Files.createSymbolicLink(symToGateway, gwToken);
            Path symToOutside = filesDir.resolve("escape.txt");
            Files.createSymbolicLink(symToOutside, outsideSecret);
            Path symToLocalLlm = cacheDir.resolve("local-llm.json");
            Files.createSymbolicLink(symToLocalLlm, localLlmConfig);
            Path symToBackup = cacheDir.resolve("backup.tar.gz");
            Files.createSymbolicLink(symToBackup, agyBackupArchive);

            File fFiles = filesDir.toFile();
            File fCache = cacheDir.toFile();
            File fAppData = appData.toFile();
            File fExt = extStorage.toFile();

            // 1. Legitimate files allowed
            File resolvedInternal = AppFileProvider.resolveAllowedFile(
                    okInternal.toString(), fFiles, fCache, fAppData, fExt, null, null);
            assertEq("allowed internal project file", okInternal.toFile().getCanonicalFile(), resolvedInternal);

            File resolvedExternal = AppFileProvider.resolveAllowedFile(
                    okExternal.toString(), fFiles, fCache, fAppData, fExt, null, null);
            assertEq("allowed external download file", okExternal.toFile().getCanonicalFile(), resolvedExternal);

            File resolvedExtPrefs = AppFileProvider.resolveAllowedFile(
                    okExternalPrefs.toString(), fFiles, fCache, fAppData, fExt, null, null);
            assertEq("external project shared_prefs allowed",
                    okExternalPrefs.toFile().getCanonicalFile(), resolvedExtPrefs);

            File resolvedExtBackupNote = AppFileProvider.resolveAllowedFile(
                    okExternalBackupNote.toString(), fFiles, fCache, fAppData, fExt, null, null);
            assertEq("external Download/agy-backups.txt allowed",
                    okExternalBackupNote.toFile().getCanonicalFile(), resolvedExtBackupNote);

            // 2. Direct sensitive paths blocked
            assertBlocked("shared_prefs dir", sharedPrefs.toString(), fFiles, fCache, fAppData, fExt);
            assertBlocked("shared_prefs xml", aiPrefs.toString(), fFiles, fCache, fAppData, fExt);
            assertBlocked(".gemini/config/mcp_config.json", mcpConfig.toString(), fFiles, fCache, fAppData, fExt);
            assertBlocked(".gemini/config/local_llm_config.json", localLlmConfig.toString(), fFiles, fCache, fAppData, fExt);
            assertBlocked("agy-backups dir", agyBackupsDir.toString(), fFiles, fCache, fAppData, fExt);
            assertBlocked("agy-backups/latest.tar.gz", agyBackupArchive.toString(), fFiles, fCache, fAppData, fExt);
            assertBlocked(".bash_history", bashHistory.toString(), fFiles, fCache, fAppData, fExt);
            assertBlocked(".gemini/agy-google-accounts.json", accountsVault.toString(), fFiles, fCache, fAppData, fExt);
            assertBlocked(".gemini/agy-google-accounts.json.tmp", accountsTmp.toString(), fFiles, fCache, fAppData, fExt);
            assertBlocked("jetski-standalone-oauth-token", oauthToken.toString(), fFiles, fCache, fAppData, fExt);
            assertBlocked("jetski-standalone-oauth-token-unified", oauthTokenUnified.toString(), fFiles, fCache, fAppData, fExt);
            assertBlocked("jetski-standalone-oauth-token-unified-session", oauthTokenUnifiedSession.toString(), fFiles, fCache, fAppData, fExt);
            assertBlocked("logs/gateway.token", gwToken.toString(), fFiles, fCache, fAppData, fExt);
            assertBlocked("logs/agent_browser.state", browserState.toString(), fFiles, fCache, fAppData, fExt);
            assertBlocked("DevToolsActivePort", devToolsPort.toString(), fFiles, fCache, fAppData, fExt);

            // 3. Traversal (..) bypasses blocked
            assertBlocked(".. into shared_prefs",
                    filesDir.toString() + "/../shared_prefs/agy_ai_models_prefs.xml", fFiles, fCache, fAppData, fExt);
            assertBlocked(".. into gateway.token",
                    filesDir.toString() + "/projects/../logs/gateway.token", fFiles, fCache, fAppData, fExt);
            assertBlocked(".. outside allowed roots",
                    filesDir.toString() + "/../../../outside/secret.txt", fFiles, fCache, fAppData, fExt);

            // 4. Symlink bypasses blocked
            assertBlocked("symlink to shared_prefs", symToPrefs.toString(), fFiles, fCache, fAppData, fExt);
            assertBlocked("symlink to gateway.token", symToGateway.toString(), fFiles, fCache, fAppData, fExt);
            assertBlocked("symlink outside roots", symToOutside.toString(), fFiles, fCache, fAppData, fExt);
            assertBlocked("symlink to local_llm_config.json", symToLocalLlm.toString(), fFiles, fCache, fAppData, fExt);
            assertBlocked("symlink to agy-backups/latest.tar.gz", symToBackup.toString(), fFiles, fCache, fAppData, fExt);

            // 5. Fallback when appDataDir is null still derives parent/shared_prefs from filesDir
            assertBlocked("shared_prefs blocked even with null appDataDir",
                    aiPrefs.toString(), fFiles, fCache, null, fExt);
        } finally {
            deleteTree(root);
        }
    }

    public static void main(String[] args) throws Exception {
        testDenylistAndBypassResistance();
        System.out.println("AppFileProviderTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
