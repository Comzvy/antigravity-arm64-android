package com.agy.ai.local;

import android.webkit.JavascriptInterface;

import com.agy.ai.AiProfileStore;
import com.agy.bridge.AndroidBridge;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-JVM unit tests for HuggingFaceCatalog, LocalModelStore, and LocalLlmManager.
 */
public final class LocalLlmTest {

    private static final Charset UTF_8 = Charset.forName("UTF-8");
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

    private static void assertEquals(String label, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + ": expected <" + expected + "> but got <" + actual + ">");
        }
        passed++;
    }

    private static void assertThrows(String label, Runnable r) {
        boolean threw = false;
        try {
            r.run();
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        assertTrue(label, threw);
    }

    private static File createTempDir(String prefix) throws IOException {
        File dir = Files.createTempDirectory(prefix).toFile();
        dir.deleteOnExit();
        return dir;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursive(c);
                }
            }
        }
        f.delete();
    }

    private static void testCatalogAndValidation() {
        List<HuggingFaceCatalog.CatalogEntry> catalog = HuggingFaceCatalog.getCuratedCatalog();
        assertEquals("curated catalog size", 7, catalog.size());

        HuggingFaceCatalog.CatalogEntry qwen4b = HuggingFaceCatalog.findCuratedByRepo("unsloth/Qwen3-4B-GGUF");
        assertTrue("Qwen3-4B curated present", qwen4b != null);
        assertTrue("Qwen3-4B recommended", qwen4b.recommended);
        assertTrue("Qwen3-4B thinking", qwen4b.thinking);
        assertFalse("Qwen3-4B vision", qwen4b.vision);

        assertTrue("valid repoId", HuggingFaceCatalog.validateRepoId("unsloth/Qwen3-4B-GGUF"));
        assertFalse("traversal repoId", HuggingFaceCatalog.validateRepoId("../evil/repo"));
        assertFalse("empty repoId", HuggingFaceCatalog.validateRepoId(""));
        assertFalse("no slash repoId", HuggingFaceCatalog.validateRepoId("single-name"));

        assertTrue("valid gguf filename", HuggingFaceCatalog.validateGgufFilename("Qwen3-4B-Q4_K_M.gguf"));
        assertFalse("traversal filename", HuggingFaceCatalog.validateGgufFilename("../Qwen3.gguf"));
        assertFalse("slash filename", HuggingFaceCatalog.validateGgufFilename("dir/Qwen3.gguf"));
        assertFalse("non-gguf filename", HuggingFaceCatalog.validateGgufFilename("model.safetensors"));

        assertEquals("quant Q4_K_M", "Q4_K_M", HuggingFaceCatalog.extractQuantizationTag("Qwen3-4B-Q4_K_M.gguf"));
        assertEquals("quant IQ4_XS", "IQ4_XS", HuggingFaceCatalog.extractQuantizationTag("Model-IQ4_XS.gguf"));
        assertEquals("quant F16", "F16", HuggingFaceCatalog.extractQuantizationTag("model-f16.gguf"));

        String dlUrl = HuggingFaceCatalog.buildDownloadUrl("unsloth/Qwen3-4B-GGUF", "Qwen3-4B-Q4_K_M.gguf");
        assertEquals("download URL",
                "https://huggingface.co/unsloth/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q4_K_M.gguf?download=true",
                dlUrl);

        assertTrue("allow huggingface.co", HuggingFaceCatalog.isAllowedDownloadRedirectUrl(
                "https://huggingface.co/unsloth/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q4_K_M.gguf"));
        assertTrue("allow cas-bridge.xethub.hf.co", HuggingFaceCatalog.isAllowedDownloadRedirectUrl(
                "https://cas-bridge.xethub.hf.co/xet-bridge-us/abc/file?token=xyz"));
        assertTrue("allow cloudfront", HuggingFaceCatalog.isAllowedDownloadRedirectUrl(
                "https://d12345.cloudfront.net/path/file.gguf"));
        assertFalse("reject http", HuggingFaceCatalog.isAllowedDownloadRedirectUrl(
                "http://huggingface.co/a/b.gguf"));
        assertFalse("reject localhost", HuggingFaceCatalog.isAllowedDownloadRedirectUrl(
                "https://localhost/a/b.gguf"));
        assertFalse("reject loopback ipv4", HuggingFaceCatalog.isAllowedDownloadRedirectUrl(
                "https://127.0.0.1/a/b.gguf"));
        assertFalse("reject private ipv4", HuggingFaceCatalog.isAllowedDownloadRedirectUrl(
                "https://192.168.1.10/a/b.gguf"));
        assertFalse("reject userinfo", HuggingFaceCatalog.isAllowedDownloadRedirectUrl(
                "https://user:pass@huggingface.co/a/b.gguf"));
        assertFalse("reject non-allowlisted host", HuggingFaceCatalog.isAllowedDownloadRedirectUrl(
                "https://evil.example.com/a/b.gguf"));

        JSONObject compatOk = HuggingFaceCatalog.computeCompatibility(1110L * 1024 * 1024, 12288, 9000, 30000);
        assertEquals("compat ok", "compatible", compatOk.optString("level"));
        assertTrue("storage ok", compatOk.optBoolean("storageOk"));

        JSONObject compatTight = HuggingFaceCatalog.computeCompatibility(2500L * 1024 * 1024, 6144, 3000, 20000);
        assertEquals("compat tight", "tight", compatTight.optString("level"));

        JSONObject compatLargeRam = HuggingFaceCatalog.computeCompatibility(5030L * 1024 * 1024, 6144, 4000, 50000);
        assertEquals("compat too_large ram", "too_large", compatLargeRam.optString("level"));

        JSONObject compatLargeStorage = HuggingFaceCatalog.computeCompatibility(2500L * 1024 * 1024, 12288, 9000, 1000);
        assertEquals("compat too_large storage", "too_large", compatLargeStorage.optString("level"));
        assertFalse("storageOk false", compatLargeStorage.optBoolean("storageOk"));

        // Pixel 8a realistic MemAvailable (~2150 MB on 7573 MB RAM): Qwen3-4B must NOT be recommended/safe, Qwen3-1.7B fits
        JSONObject qwen4bPixel = qwen4b.toJson(7573, 2150, 30000);
        JSONObject qwen4bCompat = qwen4bPixel.optJSONObject("compatibility");
        assertTrue("Qwen3-4B compat present", qwen4bCompat != null);
        assertEquals("Qwen3-4B on 2150MB avail is too_large",
                "too_large", qwen4bCompat.optString("level"));
        assertFalse("Qwen3-4B JSON recommended=false when too_large", qwen4bPixel.optBoolean("recommended", true));
        assertTrue("compatibility includes kvCacheMb",
                qwen4bCompat.optLong("kvCacheMb", 0L) > 300L);

        HuggingFaceCatalog.CatalogEntry qwen17b = HuggingFaceCatalog.findCuratedByRepo("unsloth/Qwen3-1.7B-GGUF");
        assertTrue("Qwen3-1.7B curated present", qwen17b != null);
        JSONObject qwen17bPixel = qwen17b.toJson(7573, 2150, 30000);
        JSONObject qwen17bCompat = qwen17bPixel.optJSONObject("compatibility");
        assertTrue("Qwen3-1.7B compat present", qwen17bCompat != null);
        assertEquals("Qwen3-1.7B on 2150MB avail is compatible",
                "compatible", qwen17bCompat.optString("level"));
    }

    private static void testGgufMagicAndModelSlug() throws Exception {
        File dir = createTempDir("local-llm-magic-");
        try {
            File valid = new File(dir, "valid.gguf");
            try (FileOutputStream fos = new FileOutputStream(valid)) {
                fos.write(new byte[]{'G', 'G', 'U', 'F', 3, 0, 0, 0});
            }
            assertTrue("valid GGUF magic", LocalModelStore.isValidGgufHeader(valid));

            File bad = new File(dir, "bad.gguf");
            try (FileOutputStream fos = new FileOutputStream(bad)) {
                fos.write(new byte[]{'H', 'T', 'M', 'L', '<', '!'});
            }
            assertFalse("invalid GGUF magic", LocalModelStore.isValidGgufHeader(bad));

            File tooShort = new File(dir, "short.gguf");
            try (FileOutputStream fos = new FileOutputStream(tooShort)) {
                fos.write(new byte[]{'G', 'G', 'U'});
            }
            assertFalse("short GGUF file", LocalModelStore.isValidGgufHeader(tooShort));

            String slug = LocalModelStore.makeLocalModelId("unsloth/Qwen3-4B-GGUF", "Qwen3-4B-Q4_K_M.gguf");
            assertTrue("safe slug", LocalModelStore.isSafeModelId(slug));
            assertFalse("slug no slash", slug.contains("/"));
            assertThrows("reject traversal repoId in slug",
                    () -> LocalModelStore.makeLocalModelId("../a/b", "m.gguf"));
            assertThrows("reject traversal filename in slug",
                    () -> LocalModelStore.makeLocalModelId("a/b", "../m.gguf"));
        } finally {
            deleteRecursive(dir);
        }
    }

    private static void testConfigPermissionsAndTokenRedaction() throws Exception {
        File filesDir = createTempDir("local-llm-cfg-");
        try {
            JSONObject initial = LocalModelStore.loadConfig(filesDir, 8192);
            assertEquals("default port", 45172, initial.optInt("port"));
            assertEquals("default ctx 8GB", 8192, initial.optInt("contextSize"));
            assertEquals("default kv", "q8_0", initial.optString("kvCacheQuant"));
            assertEquals("default backend", "cpu", initial.optString("backend"));
            assertEquals("default idle", 300, initial.optInt("idleTimeoutSec"));
            assertTrue("default compactLocalPrompt", initial.optBoolean("compactLocalPrompt"));
            assertEquals("default maxLocalTools", 24, initial.optInt("maxLocalTools"));
            assertEquals("default reasoningBudget", 0, initial.optInt("reasoningBudget", -99));

            JSONObject largeRam = LocalModelStore.loadConfig(filesDir, 12288);
            assertEquals("default ctx 12GB", 16384, largeRam.optInt("contextSize"));

            JSONObject rbPatch = new JSONObject().put("reasoningBudget", 512);
            JSONObject afterRb = LocalModelStore.updateSettings(filesDir, rbPatch, 8192);
            assertEquals("reasoningBudget updated to 512", 512, afterRb.optInt("reasoningBudget"));
            assertEquals("redacted settings exposes reasoningBudget", 512,
                    LocalModelStore.toRedactedSettingsJson(afterRb).optInt("reasoningBudget"));
            JSONObject rbUnlimited = LocalModelStore.updateSettings(filesDir, new JSONObject().put("reasoningBudget", -1), 8192);
            assertEquals("reasoningBudget -1 unrestricted allowed", -1, rbUnlimited.optInt("reasoningBudget"));
            JSONObject rbReset = LocalModelStore.updateSettings(filesDir, new JSONObject().put("reasoningBudget", 0), 8192);
            assertEquals("reasoningBudget reset to 0", 0, rbReset.optInt("reasoningBudget"));

            JSONObject setTok = new JSONObject();
            setTok.put("hfToken", "hf_secret_12345");
            LocalModelStore.updateSettings(filesDir, setTok, 8192);

            File cfgFile = LocalModelStore.getConfigFile(filesDir);
            assertTrue("config file exists", cfgFile.isFile());
            try {
                Set<PosixFilePermission> perms = Files.getPosixFilePermissions(cfgFile.toPath());
                assertFalse("not group readable", perms.contains(PosixFilePermission.GROUP_READ));
                assertFalse("not others readable", perms.contains(PosixFilePermission.OTHERS_READ));
                assertTrue("owner readable", perms.contains(PosixFilePermission.OWNER_READ));
                assertTrue("owner writable", perms.contains(PosixFilePermission.OWNER_WRITE));
            } catch (UnsupportedOperationException ignored) {
            }

            JSONObject reloaded = LocalModelStore.loadConfig(filesDir, 8192);
            assertEquals("token persisted", "hf_secret_12345", reloaded.optString("hfToken"));

            JSONObject redacted = LocalModelStore.toRedactedSettingsJson(reloaded);
            assertTrue("hasHfToken true", redacted.optBoolean("hasHfToken"));
            assertFalse("hfToken key absent from redacted JSON", redacted.has("hfToken"));
            assertFalse("raw token absent from redacted string", redacted.toString().contains("hf_secret_12345"));

            // Blank update preserves existing token
            JSONObject blankUpdate = new JSONObject();
            blankUpdate.put("hfToken", "   ");
            blankUpdate.put("idleTimeoutSec", 600);
            JSONObject afterBlank = LocalModelStore.updateSettings(filesDir, blankUpdate, 8192);
            assertEquals("blank update preserves token", "hf_secret_12345", afterBlank.optString("hfToken"));
            assertEquals("other setting updated", 600, afterBlank.optInt("idleTimeoutSec"));

            // Explicit clearHfToken clears token
            JSONObject clearUpdate = new JSONObject();
            clearUpdate.put("clearHfToken", true);
            JSONObject afterClear = LocalModelStore.updateSettings(filesDir, clearUpdate, 8192);
            assertEquals("token cleared", "", afterClear.optString("hfToken"));
            assertFalse("hasHfToken false after clear", LocalModelStore.toRedactedSettingsJson(afterClear).optBoolean("hasHfToken"));
        } finally {
            deleteRecursive(filesDir);
        }
    }

    private static void testResumableDownloadLoopback() throws Exception {
        File dir = createTempDir("local-llm-dl-");
        try {
            // 1. Test 206 resume with Range header
            final byte[] fullPayload = "GGUF\u0003\u0000\u0000\u0000hello-local-model-bytes".getBytes(UTF_8);
            final AtomicReference<String> seenRange = new AtomicReference<>("");
            final AtomicReference<String> seenAuth = new AtomicReference<>("");

            try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
                int port = server.getLocalPort();
                Thread t = new Thread(() -> {
                    try (Socket s = server.accept()) {
                        BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), UTF_8));
                        String line;
                        int startOffset = 0;
                        while ((line = br.readLine()) != null && !line.isEmpty()) {
                            if (line.toLowerCase().startsWith("range:")) {
                                seenRange.set(line);
                                String val = line.substring(line.indexOf('=') + 1).replace("-", "").trim();
                                startOffset = Integer.parseInt(val);
                            } else if (line.toLowerCase().startsWith("authorization:")) {
                                seenAuth.set(line);
                            }
                        }
                        int remaining = fullPayload.length - startOffset;
                        OutputStream out = s.getOutputStream();
                        String header = "HTTP/1.1 206 Partial Content\r\n"
                                + "Content-Length: " + remaining + "\r\n"
                                + "Connection: close\r\n\r\n";
                        out.write(header.getBytes(UTF_8));
                        out.write(fullPayload, startOffset, remaining);
                        out.flush();
                    } catch (IOException ignored) {
                    }
                });
                t.setDaemon(true);
                t.start();

                File target = new File(dir, "resumed.gguf");
                File part = new File(target.getAbsolutePath() + ".part");
                try (FileOutputStream fos = new FileOutputStream(part)) {
                    fos.write(fullPayload, 0, 8);
                }

                long size = LocalModelStore.downloadToFile(
                        "http://127.0.0.1:" + port + "/model.gguf",
                        target,
                        "hf_test_tok",
                        new AtomicBoolean(false),
                        url -> url.startsWith("http://127.0.0.1:"),
                        null);
                assertEquals("resumed size", (long) fullPayload.length, size);
                assertTrue("range header sent", seenRange.get().contains("bytes=8-"));
                assertTrue("auth header sent", seenAuth.get().contains("Bearer hf_test_tok"));
                assertTrue("target exists", target.isFile());
                assertFalse("part removed", part.exists());
                assertTrue("target has valid GGUF magic", LocalModelStore.isValidGgufHeader(target));
            }

            // 2. Test corrupt GGUF rejection (and .part cleanup)
            try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
                int port = server.getLocalPort();
                Thread t = new Thread(() -> {
                    try (Socket s = server.accept()) {
                        BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), UTF_8));
                        while (true) {
                            String line = br.readLine();
                            if (line == null || line.isEmpty()) break;
                        }
                        byte[] bad = "NOT_A_GGUF_FILE".getBytes(UTF_8);
                        OutputStream out = s.getOutputStream();
                        out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + bad.length + "\r\nConnection: close\r\n\r\n").getBytes(UTF_8));
                        out.write(bad);
                        out.flush();
                    } catch (IOException ignored) {
                    }
                });
                t.setDaemon(true);
                t.start();

                File target = new File(dir, "corrupt.gguf");
                File part = new File(target.getAbsolutePath() + ".part");
                boolean rejected = false;
                try {
                    LocalModelStore.downloadToFile(
                            "http://127.0.0.1:" + port + "/corrupt.gguf",
                            target,
                            "",
                            new AtomicBoolean(false),
                            url -> url.startsWith("http://127.0.0.1:"),
                            null);
                } catch (IOException e) {
                    rejected = e.getMessage() != null && e.getMessage().toLowerCase().contains("gguf");
                }
                assertTrue("corrupt GGUF rejected", rejected);
                assertFalse("corrupt target not created", target.exists());
                assertFalse("corrupt part cleaned up", part.exists());
            }

            // 3. Test 401 gated model error
            try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
                int port = server.getLocalPort();
                Thread t = new Thread(() -> {
                    try (Socket s = server.accept()) {
                        BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), UTF_8));
                        while (true) {
                            String line = br.readLine();
                            if (line == null || line.isEmpty()) break;
                        }
                        OutputStream out = s.getOutputStream();
                        out.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(UTF_8));
                        out.flush();
                    } catch (IOException ignored) {
                    }
                });
                t.setDaemon(true);
                t.start();

                File target = new File(dir, "gated.gguf");
                boolean gatedErr = false;
                try {
                    LocalModelStore.downloadToFile(
                            "http://127.0.0.1:" + port + "/gated.gguf",
                            target,
                            "",
                            new AtomicBoolean(false),
                            url -> url.startsWith("http://127.0.0.1:"),
                            null);
                } catch (IOException e) {
                    gatedErr = e.getMessage() != null && e.getMessage().toLowerCase().contains("gated");
                }
                assertTrue("401 produces clear gated message", gatedErr);
            }
        } finally {
            deleteRecursive(dir);
        }
    }

    private static void testCommandBuilderIdleAndProfileSync() throws Exception {
        List<String> cpuCmd = LocalLlmManager.buildServerCommand(
                "/data/usr/bin/llama-server", 45172, "/data/local_models/m.gguf", "qwen3-4b",
                8192, 4, "q8_0", "cpu");
        assertTrue("cpu host flag", cpuCmd.contains("--host") && cpuCmd.contains("127.0.0.1"));
        assertEquals("cpu single slot -np 1", "1", cpuCmd.get(cpuCmd.indexOf("-np") + 1));
        assertEquals("cpu batch cap -b 512", "512", cpuCmd.get(cpuCmd.indexOf("-b") + 1));
        assertEquals("cpu ubatch cap -ub 256", "256", cpuCmd.get(cpuCmd.indexOf("-ub") + 1));
        assertTrue("cpu jinja flag", cpuCmd.contains("--jinja"));
        assertTrue("cpu cache-reuse", cpuCmd.contains("--cache-reuse") && cpuCmd.contains("256"));
        assertTrue("cpu flash-attn auto", cpuCmd.contains("--flash-attn") && cpuCmd.contains("auto"));
        assertEquals("cpu ngl 0", "0", cpuCmd.get(cpuCmd.indexOf("-ngl") + 1));
        assertEquals("default reasoning-budget 0", "0", cpuCmd.get(cpuCmd.indexOf("--reasoning-budget") + 1));

        List<String> gpuCmd = LocalLlmManager.buildServerCommand(
                "/data/usr/bin/llama-server", 45172, "/data/local_models/m.gguf", "qwen3-4b",
                8192, 4, "q8_0", "vulkan", 1024);
        assertEquals("vulkan ngl 99", "99", gpuCmd.get(gpuCmd.indexOf("-ngl") + 1));
        assertEquals("explicit reasoning-budget 1024", "1024", gpuCmd.get(gpuCmd.indexOf("--reasoning-budget") + 1));
        List<String> unlimCmd = LocalLlmManager.buildServerCommand(
                "/data/usr/bin/llama-server", 45172, "/data/local_models/m.gguf", "qwen3-4b",
                8192, 4, "q8_0", "cpu", -1);
        assertEquals("unrestricted reasoning-budget -1", "-1", unlimCmd.get(unlimCmd.indexOf("--reasoning-budget") + 1));

        // Idle unload checks
        long now = 1_000_000L;
        assertFalse("idle disabled when 0", LocalLlmManager.shouldUnloadForIdle(now, now - 500_000L, 0, 0));
        assertFalse("idle blocked by in-flight", LocalLlmManager.shouldUnloadForIdle(now, now - 500_000L, 300, 1));
        assertFalse("idle not elapsed", LocalLlmManager.shouldUnloadForIdle(now, now - 100_000L, 300, 0));
        assertTrue("idle elapsed triggers unload", LocalLlmManager.shouldUnloadForIdle(now, now - 301_000L, 300, 0));

        // Profile sync
        JSONObject existing = new JSONObject();
        JSONArray existingProfiles = new JSONArray();
        existingProfiles.put(new JSONObject().put("id", "other-prof").put("name", "Other"));
        existing.put("profiles", existingProfiles);

        JSONObject localCfg = new JSONObject()
                .put("port", 45172)
                .put("compactLocalPrompt", true)
                .put("maxLocalTools", 24);
        JSONArray downloaded = new JSONArray();
        downloaded.put(new JSONObject()
                .put("id", "unsloth-qwen3-4b")
                .put("displayName", "Qwen3 4B")
                .put("supportsThinking", true)
                .put("supportsImages", false));

        JSONObject synced = LocalLlmManager.buildProfileConfig(existing, localCfg, downloaded, 8192);
        JSONArray profiles = synced.getJSONArray("profiles");
        assertEquals("other + local profiles", 2, profiles.length());
        JSONObject localProf = profiles.getJSONObject(1);
        assertEquals("local profile id", "local-huggingface", localProf.optString("id"));
        assertEquals("local profile baseUrl", "http://127.0.0.1:45172/v1", localProf.optString("baseUrl"));
        assertEquals("local profile wireProtocol", "openai", localProf.optString("wireProtocol"));
        assertTrue("local profile enabled", localProf.optBoolean("enabled"));
        assertTrue("managedLocalLlm flag", localProf.optBoolean("managedLocalLlm"));
        assertTrue("compactLocalPrompt flag", localProf.optBoolean("compactLocalPrompt"));
        assertEquals("maxLocalTools", 24, localProf.optInt("maxLocalTools"));
        JSONObject m0 = localProf.getJSONArray("models").getJSONObject(0);
        assertEquals("model modelId schema", "unsloth-qwen3-4b", m0.optString("modelId"));
        assertEquals("model displayName schema", "Qwen3 4B", m0.optString("displayName"));
        assertFalse("model legacy id absent", m0.has("id"));
        assertFalse("model legacy name absent", m0.has("name"));
        assertEquals("model maxTokens", 8192, m0.optInt("maxTokens"));
        assertEquals("model maxOutputTokens", 4096, m0.optInt("maxOutputTokens"));
        assertTrue("model supportsThinking", m0.optBoolean("supportsThinking"));
        assertFalse("model supportsImages", m0.optBoolean("supportsImages"));
        assertTrue("model supportedEfforts array present", m0.optJSONArray("supportedEfforts") != null);
        assertEquals("model supportedEfforts empty array", 0, m0.optJSONArray("supportedEfforts").length());

        // Removing all models removes local-huggingface while preserving other profiles
        JSONObject cleared = LocalLlmManager.buildProfileConfig(synced, localCfg, new JSONArray(), 8192);
        assertEquals("only other profile remains", 1, cleared.getJSONArray("profiles").length());
        assertEquals("other profile preserved", "other-prof",
                cleared.getJSONArray("profiles").getJSONObject(0).optString("id"));
    }

    private static void testProfileRoundTripAndCatalogCompatibility() throws Exception {
        // Case 1: Brand-new user who never enabled cloud BYOK (enabled=false, no profiles)
        JSONObject freshCfg = new JSONObject();
        freshCfg.put("enabled", false);
        freshCfg.put("multiProviderMode", false);
        freshCfg.put("profiles", new JSONArray());

        JSONObject localCfg = new JSONObject()
                .put("port", 45172)
                .put("compactLocalPrompt", true)
                .put("maxLocalTools", 18);
        JSONArray downloaded = new JSONArray();
        downloaded.put(new JSONObject()
                .put("id", "unsloth-qwen3-4b")
                .put("displayName", "Qwen3 4B")
                .put("supportsThinking", true)
                .put("supportsImages", false));

        JSONObject built = LocalLlmManager.buildProfileConfig(freshCfg, localCfg, downloaded, 12288);
        assertTrue("fresh user gets enabled=true for local models", built.optBoolean("enabled", false));
        assertEquals("fresh user activeProfileId set to local-huggingface",
                LocalLlmManager.LOCAL_PROFILE_ID, built.optString("activeProfileId"));

        // Direct normalizeProfileJson round-trip + maxLocalTools bounds clamping
        JSONObject rawLocalProf = built.getJSONArray("profiles").getJSONObject(0);
        JSONObject normProf = AiProfileStore.normalizeProfileJson(rawLocalProf, new JSONObject(), 0);
        assertTrue("normalizeProfileJson preserves managedLocalLlm", normProf.optBoolean("managedLocalLlm", false));
        assertTrue("normalizeProfileJson preserves compactLocalPrompt", normProf.optBoolean("compactLocalPrompt", false));
        assertEquals("normalizeProfileJson preserves maxLocalTools", 18, normProf.optInt("maxLocalTools", -1));

        JSONObject lowTools = new JSONObject(rawLocalProf.toString()).put("maxLocalTools", 1);
        assertEquals("maxLocalTools lower clamp", AiProfileStore.MIN_LOCAL_TOOLS,
                AiProfileStore.normalizeProfileJson(lowTools, new JSONObject(), 0).optInt("maxLocalTools", -1));
        JSONObject highTools = new JSONObject(rawLocalProf.toString()).put("maxLocalTools", 999);
        assertEquals("maxLocalTools upper clamp", AiProfileStore.MAX_LOCAL_TOOLS,
                AiProfileStore.normalizeProfileJson(highTools, new JSONObject(), 0).optInt("maxLocalTools", -1));

        // Full AiProfileStore.migrateAndNormalizeConfig -> extractSpecs round-trip
        JSONObject defaults = new JSONObject();
        defaults.put("enabled", false);
        defaults.put("activeProvider", "gemini");
        defaults.put("providers", new JSONObject());
        JSONObject normalized = AiProfileStore.migrateAndNormalizeConfig(defaults, built);
        assertTrue("normalized config remains enabled", normalized.optBoolean("enabled", false));
        assertEquals("normalized activeProfileId preserved",
                LocalLlmManager.LOCAL_PROFILE_ID, normalized.optString("activeProfileId"));

        List<AiProfileStore.ProfileSpec> specs = AiProfileStore.extractSpecs(normalized);
        assertEquals("one extracted profile spec", 1, specs.size());
        AiProfileStore.ProfileSpec spec = specs.get(0);
        assertEquals("spec id", LocalLlmManager.LOCAL_PROFILE_ID, spec.id);
        assertTrue("spec isUsableProfile", AiProfileStore.isUsableProfile(spec));
        assertEquals("spec enabledModelIds count", 1, spec.enabledModelIds.size());
        assertEquals("spec enabledModelIds[0]", "unsloth-qwen3-4b", spec.enabledModelIds.get(0));
        assertTrue("spec thinkingModelIds contains model", spec.thinkingModelIds.contains("unsloth-qwen3-4b"));
        assertTrue("spec rawJson retains managedLocalLlm", spec.rawJson.optBoolean("managedLocalLlm", false));
        assertTrue("spec rawJson retains compactLocalPrompt", spec.rawJson.optBoolean("compactLocalPrompt", false));
        assertEquals("spec rawJson retains maxLocalTools", 18, spec.rawJson.optInt("maxLocalTools", -1));

        // Verify CloudCodeHybridProxy catalog injection contract fields on normalized models array
        JSONObject m0 = spec.rawJson.getJSONArray("models").getJSONObject(0);
        assertEquals("catalog modelId present", "unsloth-qwen3-4b", m0.optString("modelId", ""));
        assertEquals("catalog displayName present", "Qwen3 4B", m0.optString("displayName", ""));
        assertTrue("catalog model enabled", m0.optBoolean("enabled", false));

        // Case 2: Existing usable cloud profile + new local model -> enables multiProviderMode without clobbering activeProfileId
        JSONObject cloudCfg = new JSONObject();
        cloudCfg.put("enabled", true);
        cloudCfg.put("multiProviderMode", false);
        cloudCfg.put("activeProfileId", "cloud-gemini");
        JSONArray cloudProfs = new JSONArray();
        cloudProfs.put(new JSONObject()
                .put("id", "cloud-gemini")
                .put("name", "My Gemini")
                .put("providerId", "gemini")
                .put("apiKey", "AIzaFakeKey123")
                .put("baseUrl", "https://generativelanguage.googleapis.com")
                .put("wireProtocol", "genai")
                .put("enabled", true)
                .put("models", new JSONArray().put(new JSONObject()
                        .put("modelId", "gemini-2.5-flash")
                        .put("displayName", "Gemini 2.5 Flash")
                        .put("enabled", true))));
        cloudCfg.put("profiles", cloudProfs);

        JSONObject combined = LocalLlmManager.buildProfileConfig(cloudCfg, localCfg, downloaded, 8192);
        assertTrue("combined enables multiProviderMode", combined.optBoolean("multiProviderMode", false));
        assertEquals("combined keeps cloud activeProfileId", "cloud-gemini", combined.optString("activeProfileId"));
        assertEquals("combined has 2 profiles", 2, combined.getJSONArray("profiles").length());

        // Case 3: Deleting last local model when no other profiles exist disables BYOK cleanly
        JSONObject afterDeleteOnly = LocalLlmManager.buildProfileConfig(built, localCfg, new JSONArray(), 8192);
        assertEquals("no profiles left", 0, afterDeleteOnly.getJSONArray("profiles").length());
        assertFalse("enabled reset to false when only local profile removed", afterDeleteOnly.optBoolean("enabled", true));
        assertEquals("activeProfileId cleared", "", afterDeleteOnly.optString("activeProfileId"));
    }

    private static void testBeginEndRequestIdleProtection() {
        LocalLlmManager.resetInFlightForTest();
        assertEquals("initial in-flight 0", 0, LocalLlmManager.getInFlightRequestCount());

        LocalLlmManager.beginRequest();
        LocalLlmManager.beginRequest();
        assertEquals("two in-flight requests", 2, LocalLlmManager.getInFlightRequestCount());
        long fakeNow = System.currentTimeMillis() + 600_000L;
        assertFalse("idle unload blocked while 2 requests in flight",
                LocalLlmManager.shouldUnloadForIdle(fakeNow, fakeNow - 500_000L, 300,
                        LocalLlmManager.getInFlightRequestCount()));

        LocalLlmManager.endRequest();
        assertEquals("one in-flight request remaining", 1, LocalLlmManager.getInFlightRequestCount());
        assertFalse("idle unload still blocked while 1 request in flight",
                LocalLlmManager.shouldUnloadForIdle(fakeNow, fakeNow - 500_000L, 300,
                        LocalLlmManager.getInFlightRequestCount()));

        LocalLlmManager.endRequest();
        assertEquals("zero in-flight requests", 0, LocalLlmManager.getInFlightRequestCount());
        assertTrue("idle unload allowed once all requests ended and timeout elapsed",
                LocalLlmManager.shouldUnloadForIdle(fakeNow, fakeNow - 500_000L, 300,
                        LocalLlmManager.getInFlightRequestCount()));

        // Extra endRequest never goes negative
        LocalLlmManager.endRequest();
        assertEquals("in-flight floored at 0", 0, LocalLlmManager.getInFlightRequestCount());
    }

    private static void testCorruptConfigAndHfTokenHardening() throws Exception {
        File filesDir = createTempDir("local-llm-corrupt-");
        try {
            File cfgFile = LocalModelStore.getConfigFile(filesDir);
            String secret = "hf_super_secret_do_not_log_98765";
            try (FileOutputStream fos = new FileOutputStream(cfgFile)) {
                fos.write(("{\"hfToken\": \"" + secret + "\", broken json").getBytes(UTF_8));
            }
            // Corrupt config falls back to safe defaults without throwing or logging raw hfToken
            final AtomicReference<String> capturedLog = new AtomicReference<>("");
            LocalModelStore.testLogSink = (level, msg) -> capturedLog.set(level + ":" + msg);
            try {
                JSONObject recovered = LocalModelStore.loadConfig(filesDir, 8192);
                assertEquals("recovered default port", LocalModelStore.DEFAULT_PORT, recovered.optInt("port"));
                assertEquals("recovered empty hfToken", "", recovered.optString("hfToken"));
                assertTrue("warning was logged", !capturedLog.get().isEmpty());
                assertFalse("logged warning does not leak hfToken", capturedLog.get().contains(secret));
            } finally {
                LocalModelStore.testLogSink = null;
            }

            // redactSecret strips raw token from error strings
            String scrubbed = LocalModelStore.redactSecret("Error near " + secret + " at offset 12", secret, "fallback");
            assertFalse("scrubbed error does not contain secret", scrubbed.contains(secret));
            assertTrue("scrubbed error contains REDACTED", scrubbed.contains("[REDACTED]"));

            // CRLF injection in hfToken is rejected by updateSettings
            JSONObject badTok = new JSONObject().put("hfToken", "hf_good\r\nX-Injected: 1");
            JSONObject afterBad = LocalModelStore.updateSettings(filesDir, badTok, 8192);
            assertEquals("CRLF hfToken rejected", "", afterBad.optString("hfToken"));
        } finally {
            deleteRecursive(filesDir);
        }
    }

    private static void testHubRedirectValidationAndAuthStripping() throws Exception {
        // CRLF and backslash rejection in URL allowlist
        assertFalse("reject CR in redirect URL",
                HuggingFaceCatalog.isAllowedDownloadRedirectUrl("https://huggingface.co/a\rb"));
        assertFalse("reject LF in redirect URL",
                HuggingFaceCatalog.isAllowedDownloadRedirectUrl("https://huggingface.co/a\nb"));
        assertFalse("reject backslash in redirect URL",
                HuggingFaceCatalog.isAllowedDownloadRedirectUrl("https://huggingface.co\\@evil.com/a"));

        // 1. Disallowed redirect target is blocked and never followed
        try (ServerSocket serverA = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            int portA = serverA.getLocalPort();
            Thread tA = new Thread(() -> {
                try (Socket s = serverA.accept()) {
                    BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), UTF_8));
                    String line;
                    while ((line = br.readLine()) != null && !line.isEmpty()) {
                        // drain
                    }
                    OutputStream out = s.getOutputStream();
                    out.write(("HTTP/1.1 302 Found\r\nLocation: https://evil.example.com/steal\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes(UTF_8));
                    out.flush();
                } catch (IOException ignored) {
                }
            });
            tA.setDaemon(true);
            tA.start();

            boolean blocked = false;
            try {
                HuggingFaceCatalog.fetchHubJson(
                        "http://127.0.0.1:" + portA + "/api/models",
                        "hf_secret_hub_1",
                        url -> url.startsWith("http://127.0.0.1:"));
            } catch (IOException e) {
                blocked = e.getMessage() != null && e.getMessage().toLowerCase().contains("blocked");
            }
            assertTrue("disallowed hub redirect blocked", blocked);
        }

        // 2. Cross-host redirect strips Authorization header (127.0.0.1 -> localhost)
        final AtomicReference<String> hostAAuth = new AtomicReference<>("");
        final AtomicReference<String> hostBAuth = new AtomicReference<>("");
        try (ServerSocket serverA = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
             ServerSocket serverB = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            int portA = serverA.getLocalPort();
            int portB = serverB.getLocalPort();

            Thread tA = new Thread(() -> {
                try (Socket s = serverA.accept()) {
                    BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), UTF_8));
                    String line;
                    while ((line = br.readLine()) != null && !line.isEmpty()) {
                        if (line.toLowerCase().startsWith("authorization:")) {
                            hostAAuth.set(line);
                        }
                    }
                    OutputStream out = s.getOutputStream();
                    String resp = "HTTP/1.1 302 Found\r\nLocation: http://localhost:" + portB
                            + "/final\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                    out.write(resp.getBytes(UTF_8));
                    out.flush();
                } catch (IOException ignored) {
                }
            });
            Thread tB = new Thread(() -> {
                try (Socket s = serverB.accept()) {
                    BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), UTF_8));
                    String line;
                    while ((line = br.readLine()) != null && !line.isEmpty()) {
                        if (line.toLowerCase().startsWith("authorization:")) {
                            hostBAuth.set(line);
                        }
                    }
                    byte[] body = "{\"ok\":true}".getBytes(UTF_8);
                    OutputStream out = s.getOutputStream();
                    String resp = "HTTP/1.1 200 OK\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
                    out.write(resp.getBytes(UTF_8));
                    out.write(body);
                    out.flush();
                } catch (IOException ignored) {
                }
            });
            tA.setDaemon(true);
            tB.setDaemon(true);
            tA.start();
            tB.start();

            String body = HuggingFaceCatalog.fetchHubJson(
                    "http://127.0.0.1:" + portA + "/api/models",
                    "hf_secret_hub_token_xyz",
                    url -> url.startsWith("http://127.0.0.1:") || url.startsWith("http://localhost:"));
            assertEquals("cross-host redirect body", "{\"ok\":true}", body);
            assertTrue("initial host received Bearer token", hostAAuth.get().contains("Bearer hf_secret_hub_token_xyz"));
            assertEquals("cross-host redirect stripped Authorization header", "", hostBAuth.get());
        }
    }

    private static void testPropsCapAndBridgeJsEscaping() throws Exception {
        // Valid /props stream
        byte[] validProps = "{\"default_generation_settings\":{\"n_ctx\":12288}}".getBytes(UTF_8);
        assertEquals("valid props n_ctx parsed", 12288,
                LocalLlmManager.parseEffectiveContextFromStream(new ByteArrayInputStream(validProps)));

        // Oversized (>256 KiB) /props stream capped safely to 0
        byte[] oversized = new byte[300 * 1024];
        for (int i = 0; i < oversized.length; i++) {
            oversized[i] = ' ';
        }
        assertEquals("oversized props stream returns 0", 0,
                LocalLlmManager.parseEffectiveContextFromStream(new ByteArrayInputStream(oversized)));

        // AndroidBridge JS escaping for U+2028, U+2029, and </script>
        String raw = "{\"msg\":\"a\u2028b\u2029</script>\"}";
        String escaped = AndroidBridge.escapeJsonForEvaluateJavascript(raw);
        assertFalse("U+2028 escaped", escaped.contains("\u2028"));
        assertFalse("U+2029 escaped", escaped.contains("\u2029"));
        assertFalse("</ escaped", escaped.contains("</"));
        assertTrue("contains \\u2028 sequence", escaped.contains("\\u2028"));
        assertTrue("contains \\u2029 sequence", escaped.contains("\\u2029"));
        assertTrue("contains <\\/ sequence", escaped.contains("<\\/"));
        assertEquals("null payload defaults to {}", "{}", AndroidBridge.escapeJsonForEvaluateJavascript(null));

        // AndroidBridge async startLocalLlmServer (2-arg) + startLocalLlmServerWithOptions (4-arg, no overload!)
        Method m2 = AndroidBridge.class.getMethod("startLocalLlmServer", String.class, String.class);
        assertTrue("2-arg startLocalLlmServer has @JavascriptInterface",
                m2.isAnnotationPresent(JavascriptInterface.class));
        Method m4 = AndroidBridge.class.getMethod("startLocalLlmServerWithOptions",
                String.class, String.class, String.class, int.class);
        assertTrue("4-arg startLocalLlmServerWithOptions has @JavascriptInterface",
                m4.isAnnotationPresent(JavascriptInterface.class));
        boolean legacyOverloadExists = false;
        try {
            AndroidBridge.class.getMethod("startLocalLlmServer",
                    String.class, String.class, String.class, int.class);
            legacyOverloadExists = true;
        } catch (NoSuchMethodException expected) {
        }
        assertFalse("4-arg overloaded startLocalLlmServer eliminated", legacyOverloadExists);

        Constructor<AndroidBridge> ctor = AndroidBridge.class.getDeclaredConstructor(com.agy.bridge.ThemeBridge.class);
        ctor.setAccessible(true);
        AndroidBridge bridge = ctor.newInstance(new Object[]{null});
        JSONObject unauth = new JSONObject(bridge.startLocalLlmServerWithOptions("bad-token", "m1", "cpu", 4096));
        assertFalse("unauth startLocalLlmServerWithOptions rejected", unauth.optBoolean("ok", true));
        JSONObject unauth2 = new JSONObject(bridge.startLocalLlmServer("bad-token", "m1"));
        assertFalse("unauth 2-arg startLocalLlmServer rejected", unauth2.optBoolean("ok", true));
        String validToken = bridge.getBlobBridgeToken();
        JSONObject nullCtxBridge = new JSONObject(bridge.startLocalLlmServerWithOptions(validToken, "m1", "cpu", 4096));
        assertFalse("valid token with null appContext fails safely", nullCtxBridge.optBoolean("ok", true));

        // Async stopLocalLlmServer returns immediately with {ok:true, stopping:true}
        JSONObject unauthStop = new JSONObject(bridge.stopLocalLlmServer("bad-token"));
        assertFalse("unauth stopLocalLlmServer rejected", unauthStop.optBoolean("ok", true));
        JSONObject okStop = new JSONObject(bridge.stopLocalLlmServer(validToken));
        assertTrue("async stopLocalLlmServer returns ok=true", okStop.optBoolean("ok", false));
        assertTrue("async stopLocalLlmServer returns stopping=true", okStop.optBoolean("stopping", false));

        // Async deleteLocalLlmModel rejects bad token and null appContext cleanly
        JSONObject unauthDel = new JSONObject(bridge.deleteLocalLlmModel("bad-token", "m1"));
        assertFalse("unauth deleteLocalLlmModel rejected", unauthDel.optBoolean("ok", true));
        JSONObject nullCtxDel = new JSONObject(bridge.deleteLocalLlmModel(validToken, "m1"));
        assertFalse("null ctx deleteLocalLlmModel fails safely", nullCtxDel.optBoolean("ok", true));

        // Async start with null context returns immediately with ok=false
        JSONObject nullCtxRes = LocalLlmManager.startServerAsync(null, "m1", "cpu", 4096, null);
        assertFalse("null ctx startServerAsync returns ok=false", nullCtxRes.optBoolean("ok", true));
    }

    private static void testPreflightRamGuardReuseAndProfileDurability() throws Exception {
        long mb = 1024L * 1024L;

        // 1. KV cache & total RAM estimation scale monotonically with ctx and kvQuant
        long kv8kQ8 = LocalLlmManager.estimateKvCacheMb(2382L * mb, 8192, "q8_0");
        long kv32kQ8 = LocalLlmManager.estimateKvCacheMb(2382L * mb, 32768, "q8_0");
        long kv8kQ4 = LocalLlmManager.estimateKvCacheMb(2382L * mb, 8192, "q4_0");
        long kv8kF16 = LocalLlmManager.estimateKvCacheMb(2382L * mb, 8192, "f16");
        assertTrue("32k KV > 8k KV", kv32kQ8 > kv8kQ8 * 3L);
        assertTrue("f16 KV > q8_0 KV > q4_0 KV", kv8kF16 > kv8kQ8 && kv8kQ8 > kv8kQ4);

        // 2. Pre-flight RAM guard: Qwen3-1.7B at 32768 on Pixel 8a (7573 MB total, 2150 MB avail, 2048 MB swap) auto-clamps
        LocalLlmManager.RamPreflightResult clampRes = LocalLlmManager.evaluateMemoryPreflight(
                1057L * mb, 32768, "q8_0", 7573L, 2150L, 2048L);
        assertTrue("Qwen3-1.7B 32k auto-clamp succeeds", clampRes.ok);
        assertTrue("Qwen3-1.7B 32k was clamped", clampRes.clamped);
        assertTrue("clamped ctx < 32768 and >= 4096", clampRes.resolvedCtxSize <= 16384 && clampRes.resolvedCtxSize >= 4096);
        assertTrue("clamped estimated RAM <= safeBudget", clampRes.estimatedRamMb <= clampRes.safeBudgetMb);
        assertTrue("clamp warning non-empty", !clampRes.warning.isEmpty());

        // Under tighter live MemAvailable (~1750 MB), Qwen3-1.7B 32k clamps further down to <= 8192
        LocalLlmManager.RamPreflightResult tightClampRes = LocalLlmManager.evaluateMemoryPreflight(
                1057L * mb, 32768, "q8_0", 7573L, 1750L, 1024L);
        assertTrue("Qwen3-1.7B tight auto-clamp succeeds", tightClampRes.ok);
        assertTrue("Qwen3-1.7B tight clamped <= 8192", tightClampRes.clamped && tightClampRes.resolvedCtxSize <= 8192);

        // 3. Pre-flight RAM guard: Qwen3-4B (2382 MB) on Pixel 8a (2150 MB avail) rejected cleanly BEFORE spawning
        LocalLlmManager.RamPreflightResult oomRes = LocalLlmManager.evaluateMemoryPreflight(
                2382L * mb, 32768, "q8_0", 7573L, 2150L, 2048L);
        assertFalse("Qwen3-4B on 2150MB avail blocked before spawn", oomRes.ok);
        assertTrue("OOM error mentions RAM/LMK",
                oomRes.error.contains("RAM") && oomRes.error.contains("LMK"));

        // 4. Pre-flight RAM guard: Qwen3-4B on 12 GB device (7500 MB avail) at 16384 passes unclamped
        LocalLlmManager.RamPreflightResult okRes = LocalLlmManager.evaluateMemoryPreflight(
                2382L * mb, 16384, "q8_0", 12288L, 7500L, 4096L);
        assertTrue("Qwen3-4B on 12GB device passes", okRes.ok);
        assertFalse("Qwen3-4B on 12GB not clamped", okRes.clamped);
        assertEquals("Qwen3-4B keeps 16384 ctx", 16384, okRes.resolvedCtxSize);

        // 5. IN_FLIGHT_REQUESTS protects alive server even when probeHealth returns false
        assertTrue("in-flight > 0 reuses alive server even when probeHealth fails",
                LocalLlmManager.shouldReuseRunningServer(
                        true, "qwen3-1.7b", "qwen3-1.7b",
                        "cpu", "cpu", "cpu",
                        45172, 45172, false, false,
                        1, false, false));

        // 6. GPU -> CPU fallback does NOT cause restart loop on subsequent requests
        assertTrue("vulkan request compatible with cpu fallback from vulkan",
                LocalLlmManager.isBackendCompatibleWithRunning("vulkan", "cpu", "vulkan"));
        assertTrue("cpu request compatible with cpu fallback from vulkan",
                LocalLlmManager.isBackendCompatibleWithRunning("cpu", "cpu", "vulkan"));
        assertFalse("opencl request not compatible with cpu fallback from vulkan",
                LocalLlmManager.isBackendCompatibleWithRunning("opencl", "cpu", "vulkan"));
        assertTrue("shouldReuseRunningServer reuses cpu fallback for vulkan request",
                LocalLlmManager.shouldReuseRunningServer(
                        true, "qwen3-1.7b", "qwen3-1.7b",
                        "vulkan", "cpu", "vulkan",
                        45172, 45172, true, true,
                        0, true, false));

        // 7. ensureModelLoadedForRequest (reuseForRequest=true) reuses healthy loaded model even if ctxOverride differed
        assertTrue("reuseForRequest reuses healthy matching model despite ctxOverride mismatch",
                LocalLlmManager.shouldReuseRunningServer(
                        true, "qwen3-1.7b", "qwen3-1.7b",
                        "cpu", "cpu", "cpu",
                        45172, 45172, false, false,
                        0, true, true));

        // 8. AiProfileStore defense-in-depth auto-restores stripped local-huggingface fields
        JSONObject strippedLocal = new JSONObject()
                .put("id", LocalLlmManager.LOCAL_PROFILE_ID)
                .put("name", "Local HF")
                .put("providerId", "custom")
                .put("baseUrl", "http://127.0.0.1:45172/v1")
                .put("wireProtocol", "openai")
                .put("enabled", true)
                .put("models", new JSONArray().put(new JSONObject()
                        .put("modelId", "qwen3-1.7b").put("displayName", "Qwen3 1.7B").put("enabled", true)));
        JSONObject restoredNorm = AiProfileStore.normalizeProfileJson(strippedLocal, new JSONObject(), 0);
        assertTrue("normalizeProfileJson restores managedLocalLlm", restoredNorm.optBoolean("managedLocalLlm", false));
        assertTrue("normalizeProfileJson restores compactLocalPrompt", restoredNorm.optBoolean("compactLocalPrompt", false));
        assertEquals("normalizeProfileJson restores maxLocalTools=24",
                AiProfileStore.DEFAULT_MAX_LOCAL_TOOLS, restoredNorm.optInt("maxLocalTools", -1));

        // Respect explicit compactLocalPrompt=false when user intentionally disables it
        JSONObject explicitFalse = new JSONObject(strippedLocal.toString()).put("compactLocalPrompt", false);
        JSONObject normExplicitFalse = AiProfileStore.normalizeProfileJson(explicitFalse, new JSONObject(), 0);
        assertFalse("normalizeProfileJson respects explicit compactLocalPrompt=false",
                normExplicitFalse.optBoolean("compactLocalPrompt", true));
        assertTrue("normalizeProfileJson still keeps managedLocalLlm=true",
                normExplicitFalse.optBoolean("managedLocalLlm", false));

        // extractSpecs also restores missing fields directly on raw stripped JSON
        List<AiProfileStore.ProfileSpec> restoredSpecs = AiProfileStore.extractSpecs(
                new JSONObject().put("profiles", new JSONArray().put(strippedLocal)));
        assertEquals("one restored spec", 1, restoredSpecs.size());
        assertTrue("extractSpecs restores managedLocalLlm", restoredSpecs.get(0).rawJson.optBoolean("managedLocalLlm", false));
        assertTrue("extractSpecs restores compactLocalPrompt", restoredSpecs.get(0).rawJson.optBoolean("compactLocalPrompt", false));
        assertEquals("extractSpecs restores maxLocalTools=24",
                AiProfileStore.DEFAULT_MAX_LOCAL_TOOLS, restoredSpecs.get(0).rawJson.optInt("maxLocalTools", -1));

        // 9. AiProfileHealth never permanently exhausts local-huggingface on HTTP 400 "insufficient" / context overflow
        com.agy.ai.AiProfileHealth health = new com.agy.ai.AiProfileHealth();
        long now = 10_000_000L;
        com.agy.ai.AiProfileHealth.FailureDecision raw400Insuff = com.agy.ai.AiProfileHealth.classifyHttpFailure(
                400, "{\"error\":\"insufficient context window\"}", null, 60_000L, now);
        health.recordFailure(LocalLlmManager.LOCAL_PROFILE_ID, raw400Insuff, now);
        assertFalse("local-huggingface never hardBlocked on HTTP 400 insufficient",
                health.isHardBlocked(LocalLlmManager.LOCAL_PROFILE_ID, now + 100L));
        assertFalse("local-huggingface not in cooldown on HTTP 400 insufficient",
                health.isInCooldown(LocalLlmManager.LOCAL_PROFILE_ID, now + 100L));
        com.agy.ai.AiProfileHealth.FailureDecision localProfDecision = com.agy.ai.AiProfileHealth.classifyHttpFailureForProfile(
                LocalLlmManager.LOCAL_PROFILE_ID, 400, "{\"error\":\"insufficient\"}", null, 60_000L, now);
        assertFalse("classifyHttpFailureForProfile never permanent for local", localProfDecision.permanent);
        assertFalse("classifyHttpFailureForProfile never fails over to cloud for local 400", localProfDecision.shouldFailover);

        // Transient 503 on local-huggingface is capped <= MAX_LOCAL_TRANSIENT_COOLDOWN_MS (5s)
        com.agy.ai.AiProfileHealth.FailureDecision raw503 = com.agy.ai.AiProfileHealth.classifyHttpFailure(
                503, "Loading model", null, 60_000L, now);
        health.recordFailure(LocalLlmManager.LOCAL_PROFILE_ID, raw503, now);
        health.recordFailure(LocalLlmManager.LOCAL_PROFILE_ID, raw503, now);
        health.recordFailure(LocalLlmManager.LOCAL_PROFILE_ID, raw503, now);
        assertFalse("local-huggingface 503 cooldown expires after 5s cap",
                health.isInCooldown(LocalLlmManager.LOCAL_PROFILE_ID,
                        now + com.agy.ai.AiProfileHealth.MAX_LOCAL_TRANSIENT_COOLDOWN_MS + 1L));

        // Legacy persisted exhausted state for local-huggingface is dropped on restore
        com.agy.ai.AiProfileHealth restoredHealth = new com.agy.ai.AiProfileHealth();
        String poisonedPersist = "{\"profiles\":{\"local-huggingface\":{\"status\":\"exhausted\",\"permanent\":true,\"cooldownUntilMs\":9223372036854775807}}}";
        restoredHealth.loadFromPersistJson(poisonedPersist, now);
        assertFalse("poisoned persisted local-huggingface cleared on load",
                restoredHealth.isHardBlocked(LocalLlmManager.LOCAL_PROFILE_ID, now));
    }

    private static void testRuntimeInstallCommandLinkerParsingAndLogOffset() throws Exception {
        String cpuCmd = LocalLlmManager.buildRuntimeInstallCommand("cpu");
        assertTrue("cpu install command updates pkg and installs openssl+libcurl+curl+libc+++llama-cpp",
                cpuCmd.equals("pkg update && pkg install openssl libcurl curl libc++ llama-cpp"));

        String vkCmd = LocalLlmManager.buildRuntimeInstallCommand("vulkan");
        assertTrue("vulkan install command includes vulkan backend and android loader",
                vkCmd.contains("llama-cpp-backend-vulkan") && vkCmd.contains("vulkan-loader-android")
                        && vkCmd.contains("openssl"));

        String clCmd = LocalLlmManager.buildRuntimeInstallCommand("opencl");
        assertTrue("opencl install command includes opencl backend and ocl-icd",
                clCmd.contains("llama-cpp-backend-opencl") && clCmd.contains("ocl-icd")
                        && clCmd.contains("openssl"));

        String linkerLog = "starting...\n"
                + "CANNOT LINK EXECUTABLE \"/data/user/0/com.agy/files/usr/bin/llama-server\": "
                + "library \"libssl.so.4\" not found: needed by /data/user/0/com.agy/files/usr/lib/libllama-server-impl.so in namespace (default)\n";
        String extracted = LocalLlmManager.extractLinkerError(linkerLog);
        assertTrue("extractLinkerError finds CANNOT LINK EXECUTABLE libssl.so.4",
                extracted.contains("CANNOT LINK EXECUTABLE") && extracted.contains("libssl.so.4"));
        assertEquals("extractLinkerError returns empty on healthy log",
                "", LocalLlmManager.extractLinkerError("llama-server listening on 127.0.0.1:45172\n"));

        File dir = createTempDir("agy-log-offset");
        try {
            File logFile = new File(dir, "llama-server.log");
            String oldPart = "CANNOT LINK EXECUTABLE \"/usr/bin/llama-server\": library \"libssl.so.4\" not found\n";
            try (FileOutputStream fos = new FileOutputStream(logFile)) {
                fos.write(oldPart.getBytes(UTF_8));
            }
            long offset = logFile.length();
            String newPart = "main: server is listening on http://127.0.0.1:45172\n";
            try (FileOutputStream fos = new FileOutputStream(logFile, true)) {
                fos.write(newPart.getBytes(UTF_8));
            }
            String tailFromOffset = LocalLlmManager.readLogFromOffset(logFile, offset, 4096);
            assertEquals("readLogFromOffset reads only newly appended run output", newPart, tailFromOffset);
            assertEquals("stale historical linker error ignored via readLogFromOffset",
                    "", LocalLlmManager.extractLinkerError(tailFromOffset));
        } finally {
            deleteRecursive(dir);
        }
    }

    public static void main(String[] args) throws Exception {
        testCatalogAndValidation();
        testGgufMagicAndModelSlug();
        testConfigPermissionsAndTokenRedaction();
        testResumableDownloadLoopback();
        testCommandBuilderIdleAndProfileSync();
        testProfileRoundTripAndCatalogCompatibility();
        testBeginEndRequestIdleProtection();
        testCorruptConfigAndHfTokenHardening();
        testHubRedirectValidationAndAuthStripping();
        testPropsCapAndBridgeJsEscaping();
        testPreflightRamGuardReuseAndProfileDurability();
        testRuntimeInstallCommandLinkerParsingAndLogOffset();
        System.out.println("LocalLlmTest: " + passed + " assertions passed.");
    }
}
