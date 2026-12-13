package com.agy.ai.local;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Curated Android ARM64 GGUF catalog, strict Hugging Face URL/filename validation,
 * device compatibility estimation, and live HF Hub API queries.
 */
public final class HuggingFaceCatalog {

    private static final Charset UTF_8 = Charset.forName("UTF-8");
    private static final int HUB_CONNECT_TIMEOUT_MS = 10_000;
    private static final int HUB_READ_TIMEOUT_MS = 15_000;
    private static final int MAX_HUB_RESPONSE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_REDIRECTS = 5;
    private static final long MB = 1024L * 1024L;

    interface RedirectValidator {
        boolean isAllowed(String url);
    }

    private static final Pattern REPO_ID_PATTERN =
            Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,95}/[A-Za-z0-9][A-Za-z0-9._-]{0,95}$");
    private static final Pattern GGUF_FILENAME_PATTERN =
            Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,180}\\.gguf$", Pattern.CASE_INSENSITIVE);
    private static final Pattern QUANT_PATTERN =
            Pattern.compile("(?i)(?:^|[-_.])(IQ[1-4]_[A-Z0-9]+|Q[2-8]_[A-Z0-9_]+|F16|F32|BF16|MXFP4)(?:$|[-_.])");
    private static final Pattern IPV4_PATTERN =
            Pattern.compile("^\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}$");

    private static final String[] ALLOWED_HOST_EXACT = new String[]{
            "huggingface.co",
            "www.huggingface.co",
            "hf.co",
            "cdn-lfs.huggingface.co",
            "cdn-lfs.hf.co",
            "cas-bridge.xethub.hf.co",
            "xethub.hf.co"
    };

    private static final String[] ALLOWED_HOST_SUFFIX = new String[]{
            ".huggingface.co",
            ".hf.co",
            ".xethub.hf.co",
            ".cloudfront.net",
            ".amazonaws.com"
    };

    public static final class CatalogEntry {
        public final String repoId;
        public final String filename;
        public final String displayName;
        public final String description;
        public final long sizeMb;
        public final long minRamMb;
        public final boolean thinking;
        public final boolean vision;
        public final boolean recommended;
        public final String quantization;

        public CatalogEntry(String repoId, String filename, String displayName, String description,
                            long sizeMb, long minRamMb, boolean thinking, boolean vision,
                            boolean recommended, String quantization) {
            this.repoId = repoId;
            this.filename = filename;
            this.displayName = displayName;
            this.description = description;
            this.sizeMb = sizeMb;
            this.minRamMb = minRamMb;
            this.thinking = thinking;
            this.vision = vision;
            this.recommended = recommended;
            this.quantization = quantization;
        }

        public JSONObject toJson(long totalRamMb, long availRamMb, long freeStorageMb) {
            JSONObject obj = new JSONObject();
            try {
                long fileBytes = sizeMb * MB;
                obj.put("id", repoId);
                obj.put("repoId", repoId);
                obj.put("filename", filename);
                obj.put("displayName", displayName);
                obj.put("description", description);
                obj.put("sizeMb", sizeMb);
                obj.put("sizeBytes", fileBytes);
                obj.put("minRamMb", minRamMb);
                obj.put("thinking", thinking);
                obj.put("vision", vision);
                JSONObject compat = computeCompatibility(fileBytes, totalRamMb, availRamMb, freeStorageMb);
                boolean safeRecommended = recommended && "compatible".equals(compat.optString("level", ""));
                obj.put("recommended", safeRecommended);
                obj.put("quantization", quantization);
                obj.put("curated", true);
                obj.put("compatibility", compat);
            } catch (Exception ignored) {
            }
            return obj;
        }
    }

    private static final List<CatalogEntry> CURATED_CATALOG;

    static {
        List<CatalogEntry> list = new ArrayList<>();
        list.add(new CatalogEntry(
                "unsloth/Qwen3-1.7B-GGUF",
                "Qwen3-1.7B-Q4_K_M.gguf",
                "Qwen3 1.7B",
                "Fast lightweight reasoning model ideal for 4 GB+ phones.",
                1110L, 4096L, true, false, false, "Q4_K_M"));
        list.add(new CatalogEntry(
                "unsloth/Qwen3-4B-GGUF",
                "Qwen3-4B-Q4_K_M.gguf",
                "Qwen3 4B",
                "Best overall balance of reasoning, coding, and memory usage.",
                2500L, 6144L, true, false, true, "Q4_K_M"));
        list.add(new CatalogEntry(
                "bartowski/Qwen2.5-Coder-3B-Instruct-GGUF",
                "Qwen2.5-Coder-3B-Instruct-Q4_K_M.gguf",
                "Qwen2.5 Coder 3B",
                "Compact coding specialist tuned for tool calls and edits.",
                1930L, 6144L, false, false, false, "Q4_K_M"));
        list.add(new CatalogEntry(
                "unsloth/gemma-3-4b-it-GGUF",
                "gemma-3-4b-it-Q4_K_M.gguf",
                "Gemma 3 4B Instruct",
                "Strong general assistant with clean instruction following.",
                2490L, 8192L, false, false, false, "Q4_K_M"));
        list.add(new CatalogEntry(
                "bartowski/Llama-3.2-3B-Instruct-GGUF",
                "Llama-3.2-3B-Instruct-Q4_K_M.gguf",
                "Llama 3.2 3B Instruct",
                "Responsive everyday chat and summarization model.",
                2020L, 6144L, false, false, false, "Q4_K_M"));
        list.add(new CatalogEntry(
                "bartowski/Qwen2.5-Coder-7B-Instruct-GGUF",
                "Qwen2.5-Coder-7B-Instruct-Q4_K_M.gguf",
                "Qwen2.5 Coder 7B",
                "High-quality code generation for 12 GB+ devices.",
                4680L, 12288L, false, false, false, "Q4_K_M"));
        list.add(new CatalogEntry(
                "unsloth/Qwen3-8B-GGUF",
                "Qwen3-8B-Q4_K_M.gguf",
                "Qwen3 8B",
                "Top local reasoning quality for flagship 12 GB+ phones.",
                5030L, 12288L, true, false, false, "Q4_K_M"));
        CURATED_CATALOG = Collections.unmodifiableList(list);
    }

    private HuggingFaceCatalog() {
    }

    public static List<CatalogEntry> getCuratedCatalog() {
        return CURATED_CATALOG;
    }

    public static JSONArray getCuratedCatalogJson(long totalRamMb, long availRamMb, long freeStorageMb) {
        JSONArray arr = new JSONArray();
        for (CatalogEntry entry : CURATED_CATALOG) {
            arr.put(entry.toJson(totalRamMb, availRamMb, freeStorageMb));
        }
        return arr;
    }

    public static CatalogEntry findCuratedByRepo(String repoId) {
        if (repoId == null) {
            return null;
        }
        String norm = repoId.trim();
        for (CatalogEntry entry : CURATED_CATALOG) {
            if (entry.repoId.equalsIgnoreCase(norm)) {
                return entry;
            }
        }
        return null;
    }

    public static boolean validateRepoId(String repoId) {
        if (repoId == null) {
            return false;
        }
        String s = repoId.trim();
        if (s.isEmpty() || s.contains("..") || s.contains("\\") || s.contains("//")) {
            return false;
        }
        return REPO_ID_PATTERN.matcher(s).matches();
    }

    public static boolean validateGgufFilename(String filename) {
        if (filename == null) {
            return false;
        }
        String s = filename.trim();
        if (s.isEmpty() || s.contains("..") || s.contains("/") || s.contains("\\") || s.indexOf('\0') >= 0) {
            return false;
        }
        return GGUF_FILENAME_PATTERN.matcher(s).matches();
    }

    public static String buildDownloadUrl(String repoId, String filename) {
        if (!validateRepoId(repoId)) {
            throw new IllegalArgumentException("Invalid Hugging Face repo ID: " + repoId);
        }
        if (!validateGgufFilename(filename)) {
            throw new IllegalArgumentException("Invalid GGUF filename: " + filename);
        }
        return "https://huggingface.co/" + repoId.trim() + "/resolve/main/" + filename.trim() + "?download=true";
    }

    /**
     * Strictly allows only HTTPS Hugging Face / CDN URLs and rejects HTTP, userinfo,
     * loopback hostnames, literal private/loopback IPs, and non-standard schemes.
     */
    public static boolean isAllowedDownloadRedirectUrl(String rawUrl) {
        if (rawUrl == null) {
            return false;
        }
        String trimmed = rawUrl.trim();
        if (trimmed.isEmpty() || trimmed.length() > 4096) {
            return false;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= 0x1F || c == 0x7F || c == '\\') {
                return false;
            }
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            return false;
        }
        String scheme = uri.getScheme();
        if (scheme == null || !"https".equalsIgnoreCase(scheme)) {
            return false;
        }
        if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isEmpty()) {
            return false;
        }
        int port = uri.getPort();
        if (port != -1 && port != 443) {
            return false;
        }
        String host = uri.getHost();
        if (host == null || host.trim().isEmpty()) {
            return false;
        }
        String h = host.trim().toLowerCase(Locale.US);
        if (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        if (h.isEmpty()
                || "localhost".equals(h)
                || h.endsWith(".localhost")
                || h.endsWith(".local")
                || h.endsWith(".internal")
                || h.contains(":")
                || h.startsWith("[")) {
            return false;
        }
        if (IPV4_PATTERN.matcher(h).matches()) {
            return false;
        }
        // Reject raw numeric hosts or loopback/private literals if somehow parsed.
        try {
            if (isDisallowedIpLiteral(h)) {
                return false;
            }
        } catch (Exception ignored) {
            return false;
        }
        return isAllowlistedHost(h);
    }

    private static boolean isAllowlistedHost(String lowerHost) {
        for (String exact : ALLOWED_HOST_EXACT) {
            if (lowerHost.equals(exact)) {
                return true;
            }
        }
        for (String suffix : ALLOWED_HOST_SUFFIX) {
            if (lowerHost.endsWith(suffix) && lowerHost.length() > suffix.length()) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDisallowedIpLiteral(String host) {
        // Only inspect hosts that look like numeric IP literals without doing DNS lookups.
        boolean allNumericOrDot = true;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (!((c >= '0' && c <= '9') || c == '.')) {
                allNumericOrDot = false;
                break;
            }
        }
        if (!allNumericOrDot) {
            return false;
        }
        try {
            InetAddress addr = InetAddress.getByName(host);
            return addr.isAnyLocalAddress()
                    || addr.isLoopbackAddress()
                    || addr.isLinkLocalAddress()
                    || addr.isSiteLocalAddress()
                    || addr.isMulticastAddress();
        } catch (Exception e) {
            return true;
        }
    }

    public static String extractQuantizationTag(String filename) {
        if (filename == null || filename.trim().isEmpty()) {
            return "UNKNOWN";
        }
        String base = filename.trim();
        if (base.toLowerCase(Locale.US).endsWith(".gguf")) {
            base = base.substring(0, base.length() - 5);
        }
        Matcher m = QUANT_PATTERN.matcher(base);
        String found = null;
        while (m.find()) {
            found = m.group(1);
        }
        return found != null ? found.toUpperCase(Locale.US) : "UNKNOWN";
    }

    public static boolean inferThinkingSupport(String repoId, String filename) {
        CatalogEntry curated = findCuratedByRepo(repoId);
        if (curated != null) {
            return curated.thinking;
        }
        String s = ((repoId != null ? repoId : "") + " " + (filename != null ? filename : "")).toLowerCase(Locale.US);
        return s.contains("qwen3") || s.contains("r1") || s.contains("thinking") || s.contains("reasoning") || s.contains("qwq");
    }

    public static boolean inferVisionSupport(String repoId, String filename) {
        CatalogEntry curated = findCuratedByRepo(repoId);
        if (curated != null) {
            return curated.vision;
        }
        String s = ((repoId != null ? repoId : "") + " " + (filename != null ? filename : "")).toLowerCase(Locale.US);
        return s.contains("mmproj") || s.contains("vision") || s.contains("-vl") || s.contains("_vl") || s.contains("llava");
    }

    /**
     * Estimates memory footprint including GGUF weights, KV cache (for default device context),
     * and llama.cpp runtime/compute buffers, plus realistic live MemAvailable and storage checks.
     */
    public static JSONObject computeCompatibility(long fileBytes, long totalRamMb, long availRamMb, long freeStorageMb) {
        int defaultCtx = LocalModelStore.defaultContextSizeForRam(totalRamMb);
        return computeCompatibility(fileBytes, totalRamMb, availRamMb, freeStorageMb,
                defaultCtx, LocalModelStore.DEFAULT_KV_CACHE_QUANT);
    }

    public static JSONObject computeCompatibility(long fileBytes, long totalRamMb, long availRamMb,
                                                  long freeStorageMb, int contextSize, String kvCacheQuant) {
        JSONObject out = new JSONObject();
        try {
            long fileMb = Math.max(1L, (fileBytes + MB - 1) / MB);
            int safeCtx = contextSize > 0 ? contextSize : LocalModelStore.defaultContextSizeForRam(totalRamMb);
            long kvCacheMb = LocalLlmManager.estimateKvCacheMb(fileBytes, safeCtx, kvCacheQuant);
            long estimatedRamMb = LocalLlmManager.estimateRequiredRamMb(fileBytes, safeCtx, kvCacheQuant);
            long requiredStorageMb = fileMb + 512L;
            boolean storageOk = freeStorageMb <= 0L || freeStorageMb >= requiredStorageMb;

            // Realistic MemAvailable ceiling: exceeding live MemAvailable by more than ~1 GB (or 45%)
            // risks Android lmkd SIGKILL of com.agy on mobile devices.
            long availHardCeilingMb = availRamMb > 0L
                    ? Math.max(availRamMb + 1024L, Math.round(availRamMb * 1.45d))
                    : Long.MAX_VALUE;

            String level;
            String warning = "";
            if (!storageOk) {
                level = "too_large";
                warning = "Not enough free storage (need ~" + requiredStorageMb + " MB, have " + freeStorageMb + " MB).";
            } else if (totalRamMb > 0L && estimatedRamMb > (long) (totalRamMb * 0.72d)) {
                level = "too_large";
                warning = "Estimated RAM (~" + estimatedRamMb + " MB incl. " + kvCacheMb + " MB KV @" + safeCtx
                        + ") exceeds safe capacity for " + totalRamMb + " MB RAM.";
            } else if (availRamMb > 0L && estimatedRamMb > availHardCeilingMb) {
                level = "too_large";
                warning = "Estimated RAM (~" + estimatedRamMb + " MB incl. " + kvCacheMb + " MB KV @" + safeCtx
                        + ") exceeds available RAM (" + availRamMb + " MB) and may trigger Force Close (LMK).";
            } else if ((totalRamMb > 0L && estimatedRamMb > (long) (totalRamMb * 0.55d))
                    || (availRamMb > 0L && estimatedRamMb > availRamMb)) {
                level = "tight";
                warning = "Memory will be tight (~" + estimatedRamMb + " MB incl. " + kvCacheMb + " MB KV @" + safeCtx
                        + "). Close background apps or lower context size.";
            } else {
                level = "compatible";
            }

            out.put("level", level);
            out.put("estimatedRamMb", estimatedRamMb);
            out.put("kvCacheMb", kvCacheMb);
            out.put("contextSize", safeCtx);
            out.put("storageOk", storageOk);
            out.put("warning", warning);
        } catch (Exception ignored) {
        }
        return out;
    }

    public static JSONObject searchModels(String query, String hfToken) {
        JSONObject result = new JSONObject();
        try {
            String q = query != null ? query.trim() : "";
            StringBuilder urlBuilder = new StringBuilder("https://huggingface.co/api/models?filter=gguf&sort=downloads&direction=-1&limit=25");
            if (!q.isEmpty()) {
                urlBuilder.append("&search=").append(URLEncoder.encode(q, "UTF-8"));
            }
            String body = fetchHubJson(urlBuilder.toString(), hfToken);
            JSONArray raw = new JSONArray(body);
            JSONArray models = new JSONArray();
            for (int i = 0; i < raw.length(); i++) {
                JSONObject item = raw.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                String id = item.optString("id", item.optString("modelId", "")).trim();
                if (!validateRepoId(id)) {
                    continue;
                }
                JSONObject m = new JSONObject();
                m.put("repoId", id);
                m.put("id", id);
                m.put("downloads", item.optLong("downloads", 0L));
                m.put("likes", item.optLong("likes", 0L));
                m.put("gated", item.optBoolean("gated", false));
                m.put("private", item.optBoolean("private", false));
                m.put("lastModified", item.optString("lastModified", ""));
                m.put("curated", findCuratedByRepo(id) != null);
                models.put(m);
            }
            result.put("ok", true);
            result.put("query", q);
            result.put("models", models);
        } catch (Exception e) {
            try {
                result.put("ok", false);
                String errMsg = (e instanceof org.json.JSONException)
                        ? "Invalid JSON response from Hugging Face API."
                        : LocalModelStore.redactSecret(e.getMessage(), hfToken, "Search failed");
                result.put("error", errMsg);
                result.put("models", new JSONArray());
            } catch (Exception ignored) {
            }
        }
        return result;
    }

    public static JSONObject listRepoGgufFiles(String repoId, String hfToken,
                                               long totalRamMb, long availRamMb, long freeStorageMb) {
        JSONObject result = new JSONObject();
        try {
            if (!validateRepoId(repoId)) {
                result.put("ok", false);
                result.put("error", "Invalid Hugging Face repository ID.");
                result.put("files", new JSONArray());
                return result;
            }
            String cleanRepo = repoId.trim();
            String apiUrl = "https://huggingface.co/api/models/" + cleanRepo + "?blobs=true";
            String body = fetchHubJson(apiUrl, hfToken);
            JSONObject repo = new JSONObject(body);
            JSONArray siblings = repo.optJSONArray("siblings");
            List<JSONObject> parsed = new ArrayList<>();
            if (siblings != null) {
                for (int i = 0; i < siblings.length(); i++) {
                    JSONObject sib = siblings.optJSONObject(i);
                    if (sib == null) {
                        continue;
                    }
                    String rfilename = sib.optString("rfilename", "").trim();
                    if (!validateGgufFilename(rfilename)) {
                        continue;
                    }
                    // Skip multimodal projector helper files from primary model selection.
                    if (rfilename.toLowerCase(Locale.US).startsWith("mmproj")) {
                        continue;
                    }
                    long sizeBytes = sib.optLong("size", -1L);
                    if (sizeBytes <= 0L) {
                        JSONObject lfs = sib.optJSONObject("lfs");
                        if (lfs != null) {
                            sizeBytes = lfs.optLong("size", 0L);
                        }
                    }
                    long sizeMb = sizeBytes > 0L ? Math.max(1L, (sizeBytes + MB - 1) / MB) : 0L;
                    JSONObject fObj = new JSONObject();
                    fObj.put("repoId", cleanRepo);
                    fObj.put("filename", rfilename);
                    fObj.put("sizeBytes", Math.max(0L, sizeBytes));
                    fObj.put("sizeMb", sizeMb);
                    fObj.put("quantization", extractQuantizationTag(rfilename));
                    fObj.put("thinking", inferThinkingSupport(cleanRepo, rfilename));
                    fObj.put("vision", inferVisionSupport(cleanRepo, rfilename));
                    fObj.put("downloadUrl", buildDownloadUrl(cleanRepo, rfilename));
                    fObj.put("compatibility", computeCompatibility(Math.max(0L, sizeBytes), totalRamMb, availRamMb, freeStorageMb));
                    parsed.add(fObj);
                }
            }
            Collections.sort(parsed, new Comparator<JSONObject>() {
                @Override
                public int compare(JSONObject a, JSONObject b) {
                    boolean aq4 = "Q4_K_M".equals(a.optString("quantization", ""));
                    boolean bq4 = "Q4_K_M".equals(b.optString("quantization", ""));
                    if (aq4 != bq4) {
                        return aq4 ? -1 : 1;
                    }
                    return Long.compare(a.optLong("sizeBytes", 0L), b.optLong("sizeBytes", 0L));
                }
            });
            JSONArray files = new JSONArray();
            for (JSONObject f : parsed) {
                files.put(f);
            }
            result.put("ok", true);
            result.put("repoId", cleanRepo);
            result.put("gated", repo.optBoolean("gated", false));
            result.put("files", files);
        } catch (Exception e) {
            try {
                result.put("ok", false);
                String errMsg = (e instanceof org.json.JSONException)
                        ? "Invalid JSON response from Hugging Face API."
                        : LocalModelStore.redactSecret(e.getMessage(), hfToken, "Failed to list repo files");
                result.put("error", errMsg);
                result.put("files", new JSONArray());
            } catch (Exception ignored) {
            }
        }
        return result;
    }

    private static String fetchHubJson(String urlStr, String hfToken) throws IOException {
        return fetchHubJson(urlStr, hfToken, new RedirectValidator() {
            @Override
            public boolean isAllowed(String url) {
                return isAllowedDownloadRedirectUrl(url);
            }
        });
    }

    static String fetchHubJson(String initialUrl, String hfToken, RedirectValidator validator) throws IOException {
        if (initialUrl == null || !isSafeHeaderOrUrl(initialUrl)) {
            throw new IOException("Blocked invalid Hugging Face URL.");
        }
        String currentUrl = initialUrl.trim();
        String initialHost = extractHostLower(currentUrl);
        String cleanToken = hfToken != null ? hfToken.trim() : "";
        boolean sendAuth = !cleanToken.isEmpty() && isSafeHeaderOrUrl(cleanToken);

        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            int code = -1;
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                if (validator != null && !validator.isAllowed(currentUrl)) {
                    throw new IOException("Blocked non-allowlisted Hugging Face URL.");
                }
                conn = (HttpURLConnection) new URL(currentUrl).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(HUB_CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(HUB_READ_TIMEOUT_MS);
                conn.setRequestProperty("Accept", "application/json");
                conn.setRequestProperty("User-Agent", "Antigravity-Android/2.0");
                String currentHost = extractHostLower(currentUrl);
                if (sendAuth && initialHost != null && initialHost.equals(currentHost)) {
                    conn.setRequestProperty("Authorization", "Bearer " + cleanToken);
                }

                code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = conn.getHeaderField("Location");
                    conn.disconnect();
                    conn = null;
                    if (hop == MAX_REDIRECTS) {
                        throw new IOException("Too many redirects from Hugging Face API.");
                    }
                    if (location == null || location.trim().isEmpty() || !isSafeHeaderOrUrl(location)) {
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
                        throw new IOException("Blocked disallowed Hugging Face redirect URL.");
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

            if (code == 401 || code == 403) {
                throw new IOException("Hugging Face returned HTTP " + code + ". This repository may be gated — add a valid HF token in settings.");
            }
            if (code < 200 || code >= 300) {
                throw new IOException("Hugging Face API returned HTTP " + code);
            }
            in = conn.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_HUB_RESPONSE_BYTES) {
                    throw new IOException("Hugging Face response exceeded size limit.");
                }
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), UTF_8);
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static boolean isSafeHeaderOrUrl(String value) {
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

    private static String extractHostLower(String urlStr) {
        try {
            URI u = URI.create(urlStr);
            return u.getHost() != null ? u.getHost().toLowerCase(Locale.US) : null;
        } catch (Exception e) {
            return null;
        }
    }
}
