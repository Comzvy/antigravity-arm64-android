package com.agy.ai.local;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Build;
import android.os.StatFs;
import android.system.Os;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Local GGUF model storage, atomic 0600 config persistence (with hfToken redaction),
 * device resource inspection, and resumable Hugging Face downloader.
 */
public final class LocalModelStore {

    private static final String TAG = "LocalModelStore";
    private static final Charset UTF_8 = Charset.forName("UTF-8");
    private static final int MAX_REDIRECTS = 5;
    private static final int MAX_CONFIG_BYTES = 2 * 1024 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 60_000;
    private static final long PROGRESS_THROTTLE_MS = 250L;
    private static final long MB = 1024L * 1024L;
    public static final int DEFAULT_PORT = 45172;
    public static final int DEFAULT_IDLE_TIMEOUT_SEC = 300;
    public static final int DEFAULT_MAX_LOCAL_TOOLS = 24;
    public static final int DEFAULT_REASONING_BUDGET = 0;
    public static final String DEFAULT_KV_CACHE_QUANT = "q8_0";
    public static final String DEFAULT_BACKEND = "cpu";

    private static final Object CONFIG_LOCK = new Object();
    private static final ConcurrentHashMap<String, AtomicBoolean> ACTIVE_CANCEL_FLAGS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, JSONObject> ACTIVE_PROGRESS = new ConcurrentHashMap<>();

    interface LogSink {
        void onLog(String level, String message);
    }

    static volatile LogSink testLogSink;

    private static void safeLogW(String msg) {
        LogSink sink = testLogSink;
        if (sink != null) {
            sink.onLog("W", msg);
        }
        try {
            Log.w(TAG, msg);
        } catch (Throwable ignored) {
            // Pure-JVM unit tests use android.jar stubs where android.util.Log throws RuntimeException("Stub!").
        }
    }

    private static void safeLogE(String msg) {
        LogSink sink = testLogSink;
        if (sink != null) {
            sink.onLog("E", msg);
        }
        try {
            Log.e(TAG, msg);
        } catch (Throwable ignored) {
        }
    }

    public interface DownloadListener {
        void onProgress(String modelId, long downloadedBytes, long totalBytes, double bytesPerSec);
        void onComplete(String modelId, JSONObject modelRecord);
        void onError(String modelId, String error, boolean cancelled);
    }

    interface RedirectValidator {
        boolean isAllowed(String url);
    }

    public static final class DeviceResources {
        public final long totalRamMb;
        public final long availRamMb;
        public final long freeStorageMb;
        public final int cpuCores;

        public DeviceResources(long totalRamMb, long availRamMb, long freeStorageMb, int cpuCores) {
            this.totalRamMb = totalRamMb;
            this.availRamMb = availRamMb;
            this.freeStorageMb = freeStorageMb;
            this.cpuCores = cpuCores;
        }

        public JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("totalRamMb", totalRamMb);
                obj.put("availRamMb", availRamMb);
                obj.put("freeStorageMb", freeStorageMb);
                obj.put("cpuCores", cpuCores);
            } catch (Exception ignored) {
            }
            return obj;
        }
    }

    private LocalModelStore() {
    }

    public static File getModelsDir(Context context) {
        return getModelsDir(context.getFilesDir());
    }

    static File getModelsDir(File filesDir) {
        File dir = new File(filesDir, "local_models");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    public static File getConfigFile(Context context) {
        return getConfigFile(context.getFilesDir());
    }

    static File getConfigFile(File filesDir) {
        File configDir = new File(new File(filesDir, ".gemini"), "config");
        if (!configDir.exists()) {
            configDir.mkdirs();
        }
        return new File(configDir, "local_llm_config.json");
    }

    public static int defaultContextSizeForRam(long totalRamMb) {
        return (totalRamMb > 0L && totalRamMb <= 9000L) ? 8192 : 16384;
    }

    public static int defaultThreads() {
        int procs = Runtime.getRuntime().availableProcessors();
        return Math.max(2, Math.min(6, procs - 2));
    }

    /**
     * Generates a safe filesystem/model slug from repoId and filename.
     * Rejects path traversal attempts.
     */
    public static String makeLocalModelId(String repoId, String filename) {
        if (!HuggingFaceCatalog.validateRepoId(repoId)) {
            throw new IllegalArgumentException("Invalid repoId: " + repoId);
        }
        if (!HuggingFaceCatalog.validateGgufFilename(filename)) {
            throw new IllegalArgumentException("Invalid GGUF filename: " + filename);
        }
        String base = filename.trim();
        if (base.toLowerCase(Locale.US).endsWith(".gguf")) {
            base = base.substring(0, base.length() - 5);
        }
        String raw = (repoId.trim() + "--" + base).toLowerCase(Locale.US);
        String slug = raw.replaceAll("[^a-z0-9._-]+", "-")
                .replaceAll("\\.{2,}", ".")
                .replaceAll("-{2,}", "-")
                .replaceAll("^[._-]+|[._-]+$", "");
        if (slug.isEmpty() || slug.contains("..") || slug.contains("/") || slug.contains("\\")) {
            throw new IllegalArgumentException("Could not derive safe model ID");
        }
        if (slug.length() > 140) {
            slug = slug.substring(0, 140);
        }
        return slug;
    }

    public static boolean isSafeModelId(String modelId) {
        if (modelId == null) {
            return false;
        }
        String s = modelId.trim();
        if (s.isEmpty() || s.length() > 160) {
            return false;
        }
        if (s.contains("..") || s.contains("/") || s.contains("\\") || s.indexOf('\0') >= 0) {
            return false;
        }
        return s.matches("^[A-Za-z0-9][A-Za-z0-9._-]*$");
    }

    public static File getModelFile(Context context, String modelId) {
        return getModelFile(context.getFilesDir(), modelId);
    }

    static File getModelFile(File filesDir, String modelId) {
        if (!isSafeModelId(modelId)) {
            throw new IllegalArgumentException("Unsafe modelId: " + modelId);
        }
        return new File(getModelsDir(filesDir), modelId.trim() + ".gguf");
    }

    public static boolean isValidGgufHeader(File file) {
        if (file == null || !file.isFile() || file.length() < 4L) {
            return false;
        }
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(file);
            byte[] magic = new byte[4];
            int read = 0;
            while (read < 4) {
                int n = fis.read(magic, read, 4 - read);
                if (n < 0) {
                    return false;
                }
                read += n;
            }
            return magic[0] == 'G' && magic[1] == 'G' && magic[2] == 'U' && magic[3] == 'F';
        } catch (IOException e) {
            return false;
        } finally {
            if (fis != null) {
                try {
                    fis.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    public static DeviceResources readDeviceResources(Context context) {
        long totalRamMb = 0L;
        long availRamMb = 0L;
        long freeStorageMb = 0L;
        int cpuCores = Math.max(1, Runtime.getRuntime().availableProcessors());

        if (context != null) {
            try {
                ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                    am.getMemoryInfo(mi);
                    if (mi.totalMem > 0L) {
                        totalRamMb = mi.totalMem / MB;
                    }
                    if (mi.availMem > 0L) {
                        availRamMb = mi.availMem / MB;
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        if (totalRamMb <= 0L || availRamMb <= 0L) {
            long[] procMem = readProcMemInfoMb();
            if (totalRamMb <= 0L) {
                totalRamMb = procMem[0];
            }
            if (availRamMb <= 0L) {
                availRamMb = procMem[1];
            }
        }

        File targetDir = context != null ? context.getFilesDir() : new File(".");
        try {
            StatFs sf = new StatFs(targetDir.getAbsolutePath());
            long availBytes;
            if (Build.VERSION.SDK_INT >= 18) {
                availBytes = sf.getAvailableBytes();
            } else {
                availBytes = (long) sf.getAvailableBlocks() * (long) sf.getBlockSize();
            }
            if (availBytes > 0L) {
                freeStorageMb = availBytes / MB;
            }
        } catch (Throwable ignored) {
        }

        if (freeStorageMb <= 0L) {
            try {
                long usable = targetDir.getUsableSpace();
                if (usable > 0L) {
                    freeStorageMb = usable / MB;
                }
            } catch (Throwable ignored) {
            }
        }

        return new DeviceResources(totalRamMb, availRamMb, freeStorageMb, cpuCores);
    }

    private static long[] readProcMemInfoMb() {
        long totalKb = 0L;
        long availKb = 0L;
        long freeKb = 0L;
        BufferedReader br = null;
        try {
            br = new BufferedReader(new FileReader("/proc/meminfo"));
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("MemTotal:")) {
                    totalKb = parseMemInfoKb(line);
                } else if (line.startsWith("MemAvailable:")) {
                    availKb = parseMemInfoKb(line);
                } else if (line.startsWith("MemFree:")) {
                    freeKb = parseMemInfoKb(line);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (IOException ignored) {
                }
            }
        }
        long resolvedAvailKb = availKb > 0L ? availKb : freeKb;
        return new long[]{totalKb / 1024L, resolvedAvailKb / 1024L};
    }

    /**
     * Reads {@code SwapFree} (in MB) from {@code /proc/meminfo}, or {@code 0} if unavailable.
     */
    public static long readSwapFreeMb() {
        BufferedReader br = null;
        try {
            br = new BufferedReader(new FileReader("/proc/meminfo"));
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("SwapFree:")) {
                    return parseMemInfoKb(line) / 1024L;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (IOException ignored) {
                }
            }
        }
        return 0L;
    }

    private static long parseMemInfoKb(String line) {
        String[] parts = line.trim().split("\\s+");
        if (parts.length >= 2) {
            try {
                return Long.parseLong(parts[1]);
            } catch (NumberFormatException ignored) {
            }
        }
        return 0L;
    }

    public static JSONObject loadConfig(Context context) {
        DeviceResources res = readDeviceResources(context);
        return loadConfig(context.getFilesDir(), res.totalRamMb);
    }

    static JSONObject loadConfig(File filesDir, long totalRamMb) {
        synchronized (CONFIG_LOCK) {
            JSONObject cfg = new JSONObject();
            File f = getConfigFile(filesDir);
            if (f.isFile() && f.length() > 0L) {
                try {
                    String raw = readFileUtf8(f);
                    if (!raw.trim().isEmpty()) {
                        cfg = new JSONObject(raw);
                    }
                } catch (Exception e) {
                    // Never log e.getMessage(): JSONTokener.syntaxError embeds raw file content including hfToken.
                    safeLogW("Failed to parse local_llm_config.json (" + e.getClass().getSimpleName() + "), using defaults.");
                    cfg = new JSONObject();
                }
            }
            return applyDefaults(cfg, totalRamMb);
        }
    }

    public static boolean saveConfig(Context context, JSONObject cfg) {
        DeviceResources res = readDeviceResources(context);
        return saveConfig(context.getFilesDir(), cfg, res.totalRamMb);
    }

    static boolean saveConfig(File filesDir, JSONObject cfg, long totalRamMb) {
        synchronized (CONFIG_LOCK) {
            try {
                JSONObject normalized = applyDefaults(cfg != null ? new JSONObject(cfg.toString()) : new JSONObject(), totalRamMb);
                File target = getConfigFile(filesDir);
                writeAtomicPrivateFile(target, normalized.toString(2).getBytes(UTF_8));
                return true;
            } catch (Exception e) {
                safeLogE("Failed to save local_llm_config.json (" + e.getClass().getSimpleName() + ")");
                return false;
            }
        }
    }

    private static JSONObject applyDefaults(JSONObject cfg, long totalRamMb) {
        try {
            if (!cfg.has("port")) cfg.put("port", DEFAULT_PORT);
            if (!cfg.has("contextSize")) cfg.put("contextSize", defaultContextSizeForRam(totalRamMb));
            if (!cfg.has("threads")) cfg.put("threads", defaultThreads());
            if (!cfg.has("kvCacheQuant")) cfg.put("kvCacheQuant", DEFAULT_KV_CACHE_QUANT);
            if (!cfg.has("backend")) cfg.put("backend", DEFAULT_BACKEND);
            if (!cfg.has("idleTimeoutSec")) cfg.put("idleTimeoutSec", DEFAULT_IDLE_TIMEOUT_SEC);
            if (!cfg.has("compactLocalPrompt")) cfg.put("compactLocalPrompt", true);
            if (!cfg.has("maxLocalTools")) cfg.put("maxLocalTools", DEFAULT_MAX_LOCAL_TOOLS);
            if (!cfg.has("reasoningBudget")) cfg.put("reasoningBudget", DEFAULT_REASONING_BUDGET);
            if (!cfg.has("activeModelId")) cfg.put("activeModelId", "");
            if (!cfg.has("hfToken")) cfg.put("hfToken", "");
            if (!cfg.has("models") || cfg.optJSONArray("models") == null) {
                cfg.put("models", new JSONArray());
            }

            // Clamp numeric bounds safely
            int port = cfg.optInt("port", DEFAULT_PORT);
            if (port < 1024 || port > 65535) port = DEFAULT_PORT;
            cfg.put("port", port);

            int ctx = cfg.optInt("contextSize", defaultContextSizeForRam(totalRamMb));
            if (ctx < 1024) ctx = 1024;
            if (ctx > 131072) ctx = 131072;
            cfg.put("contextSize", ctx);

            int threads = cfg.optInt("threads", defaultThreads());
            if (threads < 1) threads = 1;
            if (threads > 16) threads = 16;
            cfg.put("threads", threads);

            int idle = cfg.optInt("idleTimeoutSec", DEFAULT_IDLE_TIMEOUT_SEC);
            if (idle < 0) idle = 0;
            cfg.put("idleTimeoutSec", idle);

            int maxTools = cfg.optInt("maxLocalTools", DEFAULT_MAX_LOCAL_TOOLS);
            if (maxTools < 4) maxTools = 4;
            if (maxTools > 128) maxTools = 128;
            cfg.put("maxLocalTools", maxTools);

            int reasoningBudget = cfg.optInt("reasoningBudget", DEFAULT_REASONING_BUDGET);
            if (reasoningBudget < -1) reasoningBudget = -1;
            if (reasoningBudget > 32768) reasoningBudget = 32768;
            cfg.put("reasoningBudget", reasoningBudget);

            String backend = cfg.optString("backend", DEFAULT_BACKEND).trim().toLowerCase(Locale.US);
            if (!"cpu".equals(backend) && !"vulkan".equals(backend) && !"opencl".equals(backend)) {
                backend = DEFAULT_BACKEND;
            }
            cfg.put("backend", backend);

            String kv = cfg.optString("kvCacheQuant", DEFAULT_KV_CACHE_QUANT).trim().toLowerCase(Locale.US);
            if (!"f16".equals(kv) && !"q8_0".equals(kv) && !"q4_0".equals(kv)) {
                kv = DEFAULT_KV_CACHE_QUANT;
            }
            cfg.put("kvCacheQuant", kv);
        } catch (Exception ignored) {
        }
        return cfg;
    }

    /**
     * Updates settings while preserving an existing hfToken on blank input
     * unless {@code clearHfToken: true} is explicitly provided.
     */
    public static JSONObject updateSettings(Context context, JSONObject patch) {
        DeviceResources res = readDeviceResources(context);
        return updateSettings(context.getFilesDir(), patch, res.totalRamMb);
    }

    static JSONObject updateSettings(File filesDir, JSONObject patch, long totalRamMb) {
        synchronized (CONFIG_LOCK) {
            JSONObject cfg = loadConfig(filesDir, totalRamMb);
            if (patch == null) {
                return cfg;
            }
            try {
                if (patch.has("port")) cfg.put("port", patch.optInt("port", cfg.optInt("port", DEFAULT_PORT)));
                if (patch.has("contextSize")) cfg.put("contextSize", patch.optInt("contextSize", cfg.optInt("contextSize")));
                if (patch.has("threads")) cfg.put("threads", patch.optInt("threads", cfg.optInt("threads")));
                if (patch.has("kvCacheQuant")) cfg.put("kvCacheQuant", patch.optString("kvCacheQuant", DEFAULT_KV_CACHE_QUANT));
                if (patch.has("backend")) cfg.put("backend", patch.optString("backend", DEFAULT_BACKEND));
                if (patch.has("idleTimeoutSec")) cfg.put("idleTimeoutSec", patch.optInt("idleTimeoutSec", DEFAULT_IDLE_TIMEOUT_SEC));
                if (patch.has("compactLocalPrompt")) cfg.put("compactLocalPrompt", patch.optBoolean("compactLocalPrompt", true));
                if (patch.has("maxLocalTools")) cfg.put("maxLocalTools", patch.optInt("maxLocalTools", DEFAULT_MAX_LOCAL_TOOLS));
                if (patch.has("reasoningBudget")) cfg.put("reasoningBudget", patch.optInt("reasoningBudget", DEFAULT_REASONING_BUDGET));
                if (patch.has("activeModelId")) {
                    String nextActive = patch.optString("activeModelId", "").trim();
                    if (nextActive.isEmpty() || isSafeModelId(nextActive)) {
                        cfg.put("activeModelId", nextActive);
                    }
                }
                if (patch.optBoolean("clearHfToken", false)) {
                    cfg.put("hfToken", "");
                } else if (patch.has("hfToken")) {
                    String candidate = patch.optString("hfToken", "").trim();
                    if (!candidate.isEmpty() && isSafeHeaderValue(candidate)) {
                        cfg.put("hfToken", candidate);
                    }
                }
                saveConfig(filesDir, cfg, totalRamMb);
            } catch (Exception e) {
                safeLogE("Failed to update settings (" + e.getClass().getSimpleName() + ")");
            }
            return loadConfig(filesDir, totalRamMb);
        }
    }

    /**
     * Returns a redacted settings JSON object with {@code hasHfToken} only — never exposes {@code hfToken}.
     */
    public static JSONObject toRedactedSettingsJson(JSONObject cfg) {
        JSONObject out = new JSONObject();
        if (cfg == null) {
            return out;
        }
        try {
            out.put("port", cfg.optInt("port", DEFAULT_PORT));
            out.put("contextSize", cfg.optInt("contextSize", 8192));
            out.put("threads", cfg.optInt("threads", defaultThreads()));
            out.put("kvCacheQuant", cfg.optString("kvCacheQuant", DEFAULT_KV_CACHE_QUANT));
            out.put("backend", cfg.optString("backend", DEFAULT_BACKEND));
            out.put("idleTimeoutSec", cfg.optInt("idleTimeoutSec", DEFAULT_IDLE_TIMEOUT_SEC));
            out.put("compactLocalPrompt", cfg.optBoolean("compactLocalPrompt", true));
            out.put("maxLocalTools", cfg.optInt("maxLocalTools", DEFAULT_MAX_LOCAL_TOOLS));
            out.put("reasoningBudget", cfg.optInt("reasoningBudget", DEFAULT_REASONING_BUDGET));
            out.put("activeModelId", cfg.optString("activeModelId", ""));
            String tok = cfg.optString("hfToken", "").trim();
            out.put("hasHfToken", !tok.isEmpty());
        } catch (Exception ignored) {
        }
        return out;
    }

    public static String getHfToken(Context context) {
        JSONObject cfg = loadConfig(context);
        return cfg.optString("hfToken", "").trim();
    }

    public static JSONArray getDownloadedModels(Context context) {
        return getDownloadedModels(context.getFilesDir(), readDeviceResources(context).totalRamMb);
    }

    static JSONArray getDownloadedModels(File filesDir, long totalRamMb) {
        JSONObject cfg = loadConfig(filesDir, totalRamMb);
        JSONArray stored = cfg.optJSONArray("models");
        JSONArray valid = new JSONArray();
        if (stored == null) {
            return valid;
        }
        for (int i = 0; i < stored.length(); i++) {
            JSONObject m = stored.optJSONObject(i);
            if (m == null) {
                continue;
            }
            String modelId = m.optString("id", "").trim();
            if (!isSafeModelId(modelId)) {
                continue;
            }
            File f = getModelFile(filesDir, modelId);
            if (f.isFile() && f.length() > 0L) {
                try {
                    JSONObject copy = new JSONObject(m.toString());
                    copy.put("filePath", f.getAbsolutePath());
                    copy.put("sizeBytes", f.length());
                    copy.put("sizeMb", Math.max(1L, (f.length() + MB - 1) / MB));
                    valid.put(copy);
                } catch (Exception ignored) {
                }
            }
        }
        return valid;
    }

    public static JSONObject findDownloadedModel(Context context, String modelId) {
        if (!isSafeModelId(modelId)) {
            return null;
        }
        JSONArray models = getDownloadedModels(context);
        for (int i = 0; i < models.length(); i++) {
            JSONObject m = models.optJSONObject(i);
            if (m != null && modelId.trim().equals(m.optString("id", ""))) {
                return m;
            }
        }
        return null;
    }

    public static void upsertDownloadedModel(Context context, JSONObject modelRecord) {
        DeviceResources res = readDeviceResources(context);
        upsertDownloadedModel(context.getFilesDir(), modelRecord, res.totalRamMb);
    }

    static void upsertDownloadedModel(File filesDir, JSONObject modelRecord, long totalRamMb) {
        if (modelRecord == null) {
            return;
        }
        String id = modelRecord.optString("id", "").trim();
        if (!isSafeModelId(id)) {
            return;
        }
        synchronized (CONFIG_LOCK) {
            JSONObject cfg = loadConfig(filesDir, totalRamMb);
            JSONArray oldArr = cfg.optJSONArray("models");
            JSONArray newArr = new JSONArray();
            boolean replaced = false;
            if (oldArr != null) {
                for (int i = 0; i < oldArr.length(); i++) {
                    JSONObject m = oldArr.optJSONObject(i);
                    if (m == null) {
                        continue;
                    }
                    if (id.equals(m.optString("id", ""))) {
                        newArr.put(modelRecord);
                        replaced = true;
                    } else {
                        newArr.put(m);
                    }
                }
            }
            if (!replaced) {
                newArr.put(modelRecord);
            }
            try {
                cfg.put("models", newArr);
                if (cfg.optString("activeModelId", "").trim().isEmpty()) {
                    cfg.put("activeModelId", id);
                }
            } catch (Exception ignored) {
            }
            saveConfig(filesDir, cfg, totalRamMb);
        }
    }

    public static boolean deleteModel(Context context, String modelId) {
        DeviceResources res = readDeviceResources(context);
        return deleteModel(context.getFilesDir(), modelId, res.totalRamMb);
    }

    static boolean deleteModel(File filesDir, String modelId, long totalRamMb) {
        if (!isSafeModelId(modelId)) {
            return false;
        }
        String cleanId = modelId.trim();
        cancelDownload(cleanId);
        File modelFile = getModelFile(filesDir, cleanId);
        File partFile = new File(modelFile.getAbsolutePath() + ".part");
        boolean deletedAny = false;
        if (modelFile.exists()) {
            deletedAny = modelFile.delete() || deletedAny;
        }
        if (partFile.exists()) {
            deletedAny = partFile.delete() || deletedAny;
        }
        synchronized (CONFIG_LOCK) {
            JSONObject cfg = loadConfig(filesDir, totalRamMb);
            JSONArray oldArr = cfg.optJSONArray("models");
            JSONArray newArr = new JSONArray();
            String nextActive = "";
            boolean removed = false;
            if (oldArr != null) {
                for (int i = 0; i < oldArr.length(); i++) {
                    JSONObject m = oldArr.optJSONObject(i);
                    if (m == null) continue;
                    String mid = m.optString("id", "");
                    if (cleanId.equals(mid)) {
                        removed = true;
                    } else {
                        newArr.put(m);
                        if (nextActive.isEmpty()) {
                            nextActive = mid;
                        }
                    }
                }
            }
            try {
                cfg.put("models", newArr);
                if (cleanId.equals(cfg.optString("activeModelId", ""))) {
                    cfg.put("activeModelId", nextActive);
                }
            } catch (Exception ignored) {
            }
            saveConfig(filesDir, cfg, totalRamMb);
            return deletedAny || removed;
        }
    }

    public static JSONArray getActiveDownloadsSnapshot() {
        JSONArray arr = new JSONArray();
        for (JSONObject progress : ACTIVE_PROGRESS.values()) {
            arr.put(progress);
        }
        return arr;
    }

    public static boolean cancelDownload(String modelId) {
        if (modelId == null || modelId.trim().isEmpty()) {
            return false;
        }
        AtomicBoolean flag = ACTIVE_CANCEL_FLAGS.get(modelId.trim());
        if (flag != null) {
            flag.set(true);
            return true;
        }
        return false;
    }

    public static void downloadModelAsync(final Context context, final JSONObject spec, final DownloadListener listener) {
        final String repoId = spec != null ? spec.optString("repoId", "").trim() : "";
        final String filename = spec != null ? spec.optString("filename", "").trim() : "";
        final String modelId;
        try {
            modelId = makeLocalModelId(repoId, filename);
        } catch (IllegalArgumentException e) {
            if (listener != null) {
                listener.onError("", e.getMessage(), false);
            }
            return;
        }

        final AtomicBoolean cancelFlag = new AtomicBoolean(false);
        AtomicBoolean existing = ACTIVE_CANCEL_FLAGS.putIfAbsent(modelId, cancelFlag);
        if (existing != null) {
            if (listener != null) {
                listener.onError(modelId, "Download already in progress for " + modelId, false);
            }
            return;
        }

        final String hfToken = getHfToken(context);
        final File targetFile = getModelFile(context, modelId);
        final String downloadUrl = HuggingFaceCatalog.buildDownloadUrl(repoId, filename);

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    long totalBytes = downloadToFile(
                            downloadUrl,
                            targetFile,
                            hfToken,
                            cancelFlag,
                            new RedirectValidator() {
                                @Override
                                public boolean isAllowed(String url) {
                                    return HuggingFaceCatalog.isAllowedDownloadRedirectUrl(url);
                                }
                            },
                            new DownloadListener() {
                                @Override
                                public void onProgress(String ignored, long downloaded, long total, double bps) {
                                    JSONObject p = new JSONObject();
                                    try {
                                        p.put("modelId", modelId);
                                        p.put("repoId", repoId);
                                        p.put("filename", filename);
                                        p.put("downloadedBytes", downloaded);
                                        p.put("totalBytes", total);
                                        p.put("bytesPerSec", bps);
                                    } catch (Exception ignoredEx) {
                                    }
                                    ACTIVE_PROGRESS.put(modelId, p);
                                    if (listener != null) {
                                        listener.onProgress(modelId, downloaded, total, bps);
                                    }
                                }

                                @Override
                                public void onComplete(String ignored, JSONObject rec) {
                                }

                                @Override
                                public void onError(String ignored, String error, boolean cancelled) {
                                }
                            }
                    );

                    JSONObject record = new JSONObject();
                    record.put("id", modelId);
                    record.put("repoId", repoId);
                    record.put("filename", filename);
                    String displayName = spec != null ? spec.optString("displayName", "").trim() : "";
                    if (displayName.isEmpty()) {
                        HuggingFaceCatalog.CatalogEntry curated = HuggingFaceCatalog.findCuratedByRepo(repoId);
                        displayName = curated != null ? curated.displayName : filename.replace(".gguf", "");
                    }
                    record.put("displayName", displayName);
                    record.put("filePath", targetFile.getAbsolutePath());
                    record.put("sizeBytes", totalBytes > 0L ? totalBytes : targetFile.length());
                    record.put("sizeMb", Math.max(1L, (targetFile.length() + MB - 1) / MB));
                    record.put("quantization", HuggingFaceCatalog.extractQuantizationTag(filename));
                    record.put("supportsThinking", spec != null && spec.has("thinking")
                            ? spec.optBoolean("thinking")
                            : HuggingFaceCatalog.inferThinkingSupport(repoId, filename));
                    record.put("supportsImages", spec != null && spec.has("vision")
                            ? spec.optBoolean("vision")
                            : HuggingFaceCatalog.inferVisionSupport(repoId, filename));
                    record.put("downloadedAt", System.currentTimeMillis());

                    upsertDownloadedModel(context, record);
                    if (listener != null) {
                        listener.onComplete(modelId, record);
                    }
                } catch (DownloadCancelledException e) {
                    if (listener != null) {
                        listener.onError(modelId, "Download cancelled", true);
                    }
                } catch (Exception e) {
                    if (listener != null) {
                        listener.onError(modelId, redactSecret(e.getMessage(), hfToken, "Download failed"), false);
                    }
                } finally {
                    ACTIVE_PROGRESS.remove(modelId);
                    ACTIVE_CANCEL_FLAGS.remove(modelId, cancelFlag);
                }
            }
        }, "AgyHfDownload-" + modelId);
        t.setDaemon(true);
        t.start();
    }

    static final class DownloadCancelledException extends IOException {
        DownloadCancelledException() {
            super("Download cancelled");
        }
    }

    /**
     * Resumable download into {@code targetFile + ".part"} with manual redirect allowlisting,
     * Authorization header stripping on cross-host redirects, GGUF magic verification, and atomic rename.
     */
    static long downloadToFile(String initialUrl,
                               File targetFile,
                               String hfToken,
                               AtomicBoolean cancelFlag,
                               RedirectValidator validator,
                               DownloadListener progressListener) throws IOException {
        File parent = targetFile.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        File partFile = new File(targetFile.getAbsolutePath() + ".part");
        long offset = partFile.isFile() ? partFile.length() : 0L;

        String currentUrl = initialUrl;
        String initialHost = extractHostLower(initialUrl);
        String cleanToken = hfToken != null ? hfToken.trim() : "";
        boolean sendAuth = !cleanToken.isEmpty() && isSafeHeaderValue(cleanToken);

        HttpURLConnection conn = null;
        try {
            int responseCode = -1;
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                if (cancelFlag != null && cancelFlag.get()) {
                    throw new DownloadCancelledException();
                }
                if (validator != null && !validator.isAllowed(currentUrl)) {
                    throw new IOException("Blocked disallowed download URL.");
                }
                conn = (HttpURLConnection) new URL(currentUrl).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("User-Agent", "Antigravity-Android/2.0");
                String currentHost = extractHostLower(currentUrl);
                if (sendAuth && initialHost != null && initialHost.equals(currentHost)) {
                    conn.setRequestProperty("Authorization", "Bearer " + cleanToken);
                }
                if (offset > 0L) {
                    conn.setRequestProperty("Range", "bytes=" + offset + "-");
                }

                responseCode = conn.getResponseCode();
                if (responseCode == 301 || responseCode == 302 || responseCode == 303
                        || responseCode == 307 || responseCode == 308) {
                    String location = conn.getHeaderField("Location");
                    conn.disconnect();
                    conn = null;
                    if (hop == MAX_REDIRECTS) {
                        throw new IOException("Too many redirects while downloading model.");
                    }
                    if (location == null || location.trim().isEmpty() || !isSafeHeaderValue(location)) {
                        throw new IOException("Redirect missing or invalid Location header.");
                    }
                    String nextUrl;
                    try {
                        URI resolved = URI.create(currentUrl).resolve(location.trim());
                        nextUrl = resolved.toString();
                    } catch (IllegalArgumentException e) {
                        throw new IOException("Invalid redirect Location header.");
                    }
                    if (validator != null && !validator.isAllowed(nextUrl)) {
                        throw new IOException("Blocked disallowed redirect URL.");
                    }
                    String nextHost = extractHostLower(nextUrl);
                    if (initialHost == null || !initialHost.equals(nextHost)) {
                        // Never leak HF Bearer token to third-party/CDN hosts.
                        sendAuth = false;
                    }
                    currentUrl = nextUrl;
                    continue;
                }
                break;
            }

            if (responseCode == 401 || responseCode == 403) {
                throw new IOException("Access denied (HTTP " + responseCode + "). This model may be gated on Hugging Face — configure a valid HF token and accept the model license.");
            }
            if (responseCode == 416 && offset > 0L) {
                // Assume partial file is already complete; verify GGUF header below.
                if (isValidGgufHeader(partFile)) {
                    moveAtomically(partFile, targetFile);
                    return targetFile.length();
                } else {
                    partFile.delete();
                    throw new IOException("Existing partial file was corrupted and removed. Please retry download.");
                }
            }
            if (responseCode != 200 && responseCode != 206) {
                throw new IOException("Download failed with HTTP " + responseCode);
            }

            boolean append = (responseCode == 206 && offset > 0L);
            if (!append) {
                offset = 0L;
            }
            long contentLength = getContentLengthLongSafe(conn);
            long totalBytes = contentLength > 0L ? (offset + contentLength) : -1L;

            InputStream in = conn.getInputStream();
            FileOutputStream fos = new FileOutputStream(partFile, append);
            try {
                byte[] buffer = new byte[64 * 1024];
                long downloaded = offset;
                long startMs = System.currentTimeMillis();
                long lastEmitMs = 0L;
                long bytesSinceStart = 0L;
                int n;
                while ((n = in.read(buffer)) != -1) {
                    if (cancelFlag != null && cancelFlag.get()) {
                        throw new DownloadCancelledException();
                    }
                    fos.write(buffer, 0, n);
                    downloaded += n;
                    bytesSinceStart += n;
                    long now = System.currentTimeMillis();
                    if (progressListener != null && (now - lastEmitMs >= PROGRESS_THROTTLE_MS)) {
                        double elapsedSec = Math.max(0.001d, (now - startMs) / 1000.0d);
                        progressListener.onProgress("", downloaded, totalBytes, bytesSinceStart / elapsedSec);
                        lastEmitMs = now;
                    }
                }
                fos.flush();
                try {
                    fos.getFD().sync();
                } catch (IOException ignored) {
                }
                if (progressListener != null) {
                    double elapsedSec = Math.max(0.001d, (System.currentTimeMillis() - startMs) / 1000.0d);
                    progressListener.onProgress("", downloaded, totalBytes, bytesSinceStart / elapsedSec);
                }
            } finally {
                try {
                    fos.close();
                } catch (IOException ignored) {
                }
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }

            if (!isValidGgufHeader(partFile)) {
                partFile.delete();
                throw new IOException("Downloaded file is not a valid GGUF binary (bad magic header).");
            }

            moveAtomically(partFile, targetFile);
            return targetFile.length();
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static long getContentLengthLongSafe(HttpURLConnection conn) {
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                return conn.getContentLengthLong();
            }
        } catch (Throwable ignored) {
        }
        String cl = conn.getHeaderField("Content-Length");
        if (cl != null) {
            try {
                return Long.parseLong(cl.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return -1L;
    }

    private static String extractHostLower(String urlStr) {
        try {
            URI u = URI.create(urlStr);
            return u.getHost() != null ? u.getHost().toLowerCase(Locale.US) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Atomically writes sensitive file contents with 0600 permissions applied BEFORE writing bytes.
     */
    static void writeAtomicPrivateFile(File target, byte[] data) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        File tmp = new File(parent, target.getName() + ".tmp." + System.nanoTime());
        if (!tmp.createNewFile()) {
            throw new IOException("Could not create temp file: " + tmp.getName());
        }
        applyMode0600(tmp);
        FileOutputStream fos = new FileOutputStream(tmp);
        try {
            fos.write(data);
            fos.flush();
            try {
                fos.getFD().sync();
            } catch (IOException ignored) {
            }
        } catch (IOException e) {
            try {
                fos.close();
            } catch (IOException ignored) {
            }
            tmp.delete();
            throw e;
        }
        fos.close();
        moveAtomically(tmp, target);
        applyMode0600(target);
    }

    private static void applyMode0600(File file) {
        boolean applied = false;
        try {
            Os.chmod(file.getAbsolutePath(), 0600);
            applied = true;
        } catch (Throwable ignored) {
            // Pure-JVM unit tests lack android.system.Os implementation.
        }
        if (!applied) {
            try {
                file.setReadable(false, false);
                file.setWritable(false, false);
                file.setExecutable(false, false);
                file.setReadable(true, true);
                file.setWritable(true, true);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void moveAtomically(File src, File dest) throws IOException {
        try {
            Files.move(src.toPath(), dest.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return;
        } catch (Throwable ignored) {
            // Fallback for filesystems that do not support ATOMIC_MOVE across mounts/APIs.
        }
        if (dest.exists() && !dest.delete()) {
            // Ignore and try renameTo anyway.
        }
        if (!src.renameTo(dest)) {
            InputStream in = new FileInputStream(src);
            OutputStream out = new FileOutputStream(dest);
            try {
                byte[] buf = new byte[32 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                out.flush();
            } finally {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
                try {
                    out.close();
                } catch (IOException ignored) {
                }
            }
            src.delete();
        }
    }

    private static boolean isSafeHeaderValue(String value) {
        if (value == null) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0') {
                return false;
            }
        }
        return true;
    }

    static String redactSecret(String message, String secret, String fallback) {
        if (message == null || message.trim().isEmpty()) {
            return fallback;
        }
        String out = message;
        if (secret != null && !secret.trim().isEmpty()) {
            out = out.replace(secret.trim(), "[REDACTED]");
        }
        return out;
    }

    private static String readFileUtf8(File file) throws IOException {
        FileInputStream fis = new FileInputStream(file);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = fis.read(buf)) != -1) {
                total += n;
                if (total > MAX_CONFIG_BYTES) {
                    throw new IOException("Config file exceeds size limit.");
                }
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), UTF_8);
        } finally {
            try {
                fis.close();
            } catch (IOException ignored) {
            }
        }
    }
}
