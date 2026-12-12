package com.agy.ai.local;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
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

            JSONObject largeRam = LocalModelStore.loadConfig(filesDir, 12288);
            assertEquals("default ctx 12GB", 16384, largeRam.optInt("contextSize"));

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
        assertTrue("cpu jinja flag", cpuCmd.contains("--jinja"));
        assertTrue("cpu cache-reuse", cpuCmd.contains("--cache-reuse") && cpuCmd.contains("256"));
        assertTrue("cpu flash-attn auto", cpuCmd.contains("--flash-attn") && cpuCmd.contains("auto"));
        assertEquals("cpu ngl 0", "0", cpuCmd.get(cpuCmd.indexOf("-ngl") + 1));

        List<String> gpuCmd = LocalLlmManager.buildServerCommand(
                "/data/usr/bin/llama-server", 45172, "/data/local_models/m.gguf", "qwen3-4b",
                8192, 4, "q8_0", "vulkan");
        assertEquals("vulkan ngl 99", "99", gpuCmd.get(gpuCmd.indexOf("-ngl") + 1));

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
        assertEquals("model maxTokens", 8192, m0.optInt("maxTokens"));
        assertEquals("model maxOutputTokens", 4096, m0.optInt("maxOutputTokens"));
        assertTrue("model supportsThinking", m0.optBoolean("supportsThinking"));
        assertFalse("model supportsImages", m0.optBoolean("supportsImages"));

        // Removing all models removes local-huggingface while preserving other profiles
        JSONObject cleared = LocalLlmManager.buildProfileConfig(synced, localCfg, new JSONArray(), 8192);
        assertEquals("only other profile remains", 1, cleared.getJSONArray("profiles").length());
        assertEquals("other profile preserved", "other-prof",
                cleared.getJSONArray("profiles").getJSONObject(0).optString("id"));
    }

    public static void main(String[] args) throws Exception {
        testCatalogAndValidation();
        testGgufMagicAndModelSlug();
        testConfigPermissionsAndTokenRedaction();
        testResumableDownloadLoopback();
        testCommandBuilderIdleAndProfileSync();
        System.out.println("LocalLlmTest: " + passed + " assertions passed.");
    }
}
