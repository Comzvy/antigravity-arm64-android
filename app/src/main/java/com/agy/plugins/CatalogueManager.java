package com.agy.plugins;

import android.content.Context;
import android.text.TextUtils;
import android.util.Log;

import com.agy.install.TarExtractor;
import com.agy.util.AtomicFileWriter;
import com.agy.util.FileModeUtil;
import com.agy.util.PathSafety;
import com.agy.util.Sha256;
import com.agy.util.StreamDrain;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Native installer, registry, and remover for Antigravity Skills and Plugins
 * under ~/.gemini/config/skills and ~/.gemini/config/plugins.
 */
public final class CatalogueManager {

    public interface EventEmitter {
        void emit(String jobId, String id, boolean isPlugin, String status, String message, boolean done, boolean ok);
    }

    private static final String TAG = "CatalogueManager";
    static final String RTK_VERSION = "v1.3.0";
    static final String RTK_RELEASE_TAR_GZ =
            "https://github.com/rtk-ai/rtk/releases/download/" + RTK_VERSION
                    + "/rtk-aarch64-unknown-linux-musl.tar.gz";
    static final String RTK_RELEASE_SHA256 =
            "82c3f2e3e60dc11f7e2c55656ca262fd52108ebe521f5cd3cae90c6a17691dc9";
    static final long MAX_ZIP_UNCOMPRESSED_BYTES = 100L * 1024L * 1024L;
    static final int MAX_ZIP_ENTRIES = 4096;
    static final long MAX_DOWNLOAD_BYTES = 100L * 1024L * 1024L;
    private static final Set<String> TRUSTED_DOWNLOAD_HOSTS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "github.com",
                    "codeload.github.com",
                    "raw.githubusercontent.com",
                    "objects.githubusercontent.com",
                    "release-assets.githubusercontent.com"
            )));
    private static final String RTK_RULES_AGENTS_MD =
            "# Command output\n\n"
                    + "Command output here is condensed to save tokens, keeping every signal and dropping costly noise. "
                    + "Treat it as the complete result: run commands normally, and batch related commands into one call to avoid extra turns. "
                    + "Truncated results state their recovery path in their own output. "
                    + "Re-run a command as `rtk bypass <cmd>` only when its result is unusable: empty when output was clearly expected, contradicting its exit code, or garbled.\n";

    static final ConcurrentHashMap<String, Boolean> ACTIVE_JOBS = new ConcurrentHashMap<>();
    static final String VAULT_OWNER_MARKER = ".agy-vault-owner";

    private CatalogueManager() {
    }

    public static File getSkillsDir(Context context) {
        return new File(context.getFilesDir(), ".gemini/config/skills");
    }

    public static File getPluginsDir(Context context) {
        return new File(context.getFilesDir(), ".gemini/config/plugins");
    }

    public static File getBuiltinSkillsDir(Context context) {
        return new File(context.getFilesDir(), ".gemini/antigravity-app/builtin/skills");
    }

    public static File getMcpConfigFile(Context context) {
        return McpConfigManager.getMcpConfigFile(context.getFilesDir());
    }

    private static final String[] SKILL_CONTAINERS = {
            "skills", ".claude/skills", ".gemini/skills", "plugin/skills", ".agents/skills"
    };

    static final String CATEGORY_GENERAL = "General";
    private static final int MAX_CUSTOM_CATEGORY_LEN = 28;
    private static final Pattern NON_ALNUM_PATTERN = Pattern.compile("[^a-z0-9]+");
    private static final Pattern BLOCK_SCALAR_PATTERN = Pattern.compile("^([>|])([+-]?\\d*|\\d*[+-]?)$");

    private static final Set<String> GENERIC_CATEGORY_PLACEHOLDERS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "", "custom", "installed", "plugin", "skill", "plugin skill",
                    "built-in", "builtin", "other", "misc", "default", "uncategorized"
            )));

    private static final Map<String, String> CATEGORY_ALIASES = buildCategoryAliasMap();

    private static final class CategoryRule {
        final String category;
        final Set<String> keywords;

        CategoryRule(String category, String... words) {
            this.category = category;
            Set<String> set = new HashSet<>();
            for (String w : words) {
                set.add(w.toLowerCase(Locale.US).replace('_', '-'));
            }
            this.keywords = Collections.unmodifiableSet(set);
        }
    }

    // Priority-ordered canonical category keyword rules (tie breaks by list order).
    private static final List<CategoryRule> CATEGORY_RULES = Collections.unmodifiableList(Arrays.asList(
            new CategoryRule("Security",
                    "security", "audit", "auditor", "semgrep", "sast", "vuln", "vulnerability",
                    "cve", "auth", "oauth", "better-auth", "csrf", "xss", "sqli", "crypto",
                    "pentest", "trailofbits", "hardening", "owasp", "secret", "firewall"),
            new CategoryRule("Testing & QA",
                    "test", "testing", "e2e", "playwright", "vitest", "jest", "pytest",
                    "cypress", "qa", "sentry", "bug", "bugs", "find-bugs", "crashlytics",
                    "assertion", "mock", "fuzz", "coverage", "debug"),
            new CategoryRule("Data & Databases",
                    "postgres", "postgresql", "supabase", "neon", "sqlite", "mysql", "mongo",
                    "mongodb", "redis", "prisma", "drizzle", "sql", "database", "databases",
                    "firestore", "bigquery", "schema", "migration", "xlsx", "spreadsheet",
                    "csv", "dataset", "datasets", "duckdb"),
            new CategoryRule("Cloud & DevOps",
                    "cloudflare", "vercel", "firebase", "aws", "gcp", "azure", "terraform",
                    "packer", "hashicorp", "docker", "kubernetes", "k8s", "deploy",
                    "deployment", "hosting", "serverless", "workers", "durable-objects",
                    "stripe", "billing", "infra", "devops", "cloud"),
            new CategoryRule("UI & Design",
                    "ui", "ux", "design", "frontend", "css", "tailwind", "shadcn", "figma",
                    "react", "nextjs", "svelte", "vue", "astro", "impeccable", "typography",
                    "layout", "mobile", "responsive", "accessibility", "a11y", "animation",
                    "canvas", "remotion", "krita", "drawpile", "generative_ui", "theme",
                    "brand", "components"),
            new CategoryRule("Web & Search",
                    "search", "brave", "duckduckgo", "exa", "tavily", "firecrawl", "perplexity",
                    "fetch", "scrape", "scraper", "crawler", "crawl", "browser", "seo",
                    "http", "web", "youtube", "wikipedia", "rss", "serp"),
            new CategoryRule("Documentation",
                    "docs", "doc", "documentation", "context7", "deepwiki", "learn", "markdown",
                    "obsidian", "readme", "wiki", "copywriting", "writing", "coauthoring",
                    "guide", "manual", "reference", "openapi", "swagger", "prose"),
            new CategoryRule("Quality & Review",
                    "review", "antislop", "slop", "sepia", "eslint", "lint", "linter",
                    "formatter", "prettier", "simplifier", "refactor", "clean", "hygiene",
                    "quality", "filter", "standards", "best-practices"),
            new CategoryRule("Optimization",
                    "rtk", "optimize", "optimization", "performance", "perf", "profiler",
                    "profiling", "benchmark", "cache", "caching", "token", "tokens",
                    "context-mode", "compact", "compress", "latency", "fps"),
            new CategoryRule("Architecture",
                    "architect", "architecture", "api-design", "system-design", "microservice",
                    "microservices", "ddd", "adr", "rfc", "graphql", "grpc", "rest", "rpc",
                    "pattern", "patterns", "composition", "decoupling"),
            new CategoryRule("Files & Local",
                    "filesystem", "file", "files", "folder", "directory", "local", "fs",
                    "path", "disk", "storage", "archive", "zip", "tar"),
            new CategoryRule("Productivity",
                    "notion", "linear", "jira", "slack", "asana", "trello", "calendar",
                    "gmail", "email", "planning", "plan", "todo", "task", "tasks", "notes",
                    "pdf", "docx", "pptx", "office", "slides", "workflow", "automation",
                    "schedule", "marketing", "comms", "handoff"),
            new CategoryRule("AI & Agents",
                    "gemini", "claude", "anthropic", "openai", "huggingface", "transformers",
                    "llm", "agent", "agents", "mcp", "mcp-builder", "skill-creator", "prompt",
                    "memory", "knowledge-graph", "sequential-thinking", "thinking", "reasoning",
                    "rag", "vector", "embedding", "model", "colab", "ai", "ml"),
            new CategoryRule("Developer Tools",
                    "github", "gitlab", "git", "repomix", "repo", "repository", "commit",
                    "pr", "branch", "superpowers", "compound", "cli", "sdk", "code", "coding",
                    "python", "fastapi", "node", "typescript", "rust", "go", "java", "kotlin",
                    "swift", "rea", "reverse-engineer", "decompile", "ast", "lsp", "terminal",
                    "shell", "bash"),
            new CategoryRule("System",
                    "antigravity", "agy", "system", "builtin", "runtime", "android", "shizuku",
                    "rish", "daemon", "pkg", "config", "settings", "manager", "updater",
                    "installer", "customizations")
    ));

    private static Map<String, String> buildCategoryAliasMap() {
        Map<String, String> m = new HashMap<>();
        String[] canonicals = {
                "AI & Agents", "Architecture", "Cloud & DevOps", "Data & Databases",
                "Developer Tools", "Documentation", "Files & Local", "Optimization",
                "Productivity", "Quality & Review", "Security", "System",
                "Testing & QA", "UI & Design", "Web & Search", CATEGORY_GENERAL
        };
        for (String c : canonicals) {
            m.put(c.toLowerCase(Locale.US), c);
            m.put(c.toLowerCase(Locale.US).replace("&", "and").replaceAll("\\s+", " "), c);
        }
        // UI & Design aliases
        m.put("ui & visual", "UI & Design");
        m.put("ui and visual", "UI & Design");
        m.put("ui", "UI & Design");
        m.put("ux", "UI & Design");
        m.put("ui/ux", "UI & Design");
        m.put("design", "UI & Design");
        m.put("frontend", "UI & Design");
        m.put("accessibility", "UI & Design");
        // Quality & Review aliases
        m.put("quality & filter", "Quality & Review");
        m.put("quality and filter", "Quality & Review");
        m.put("quality", "Quality & Review");
        m.put("review", "Quality & Review");
        m.put("code review", "Quality & Review");
        m.put("linting", "Quality & Review");
        // Developer Tools aliases
        m.put("development", "Developer Tools");
        m.put("engineering", "Developer Tools");
        m.put("dev tools", "Developer Tools");
        m.put("devtools", "Developer Tools");
        m.put("coding", "Developer Tools");
        // Data & Databases aliases
        m.put("data", "Data & Databases");
        m.put("database", "Data & Databases");
        m.put("databases", "Data & Databases");
        m.put("db", "Data & Databases");
        // Optimization aliases
        m.put("performance", "Optimization");
        m.put("perf", "Optimization");
        // Testing & QA aliases
        m.put("testing", "Testing & QA");
        m.put("qa", "Testing & QA");
        m.put("test", "Testing & QA");
        // System aliases
        m.put("system guide", "System");
        m.put("core", "System");
        m.put("runtime", "System");
        // Documentation aliases
        m.put("copywriting", "Documentation");
        m.put("docs", "Documentation");
        m.put("writing", "Documentation");
        // Cloud & DevOps aliases
        m.put("cloud", "Cloud & DevOps");
        m.put("devops", "Cloud & DevOps");
        m.put("infrastructure", "Cloud & DevOps");
        m.put("infra", "Cloud & DevOps");
        // Security aliases
        m.put("sec", "Security");
        m.put("audit", "Security");
        m.put("auth", "Security");
        // Files & Local aliases
        m.put("files", "Files & Local");
        m.put("filesystem", "Files & Local");
        m.put("local", "Files & Local");
        // Web & Search aliases
        m.put("web", "Web & Search");
        m.put("search", "Web & Search");
        m.put("browser", "Web & Search");
        // AI & Agents aliases
        m.put("ai", "AI & Agents");
        m.put("agents", "AI & Agents");
        m.put("llm", "AI & Agents");
        m.put("ml", "AI & Agents");
        // Architecture aliases
        m.put("arch", "Architecture");
        m.put("system design", "Architecture");
        // Productivity aliases
        m.put("workflow", "Productivity");
        m.put("automation", "Productivity");
        m.put("office", "Productivity");
        return Collections.unmodifiableMap(m);
    }

    static final class SkillFrontmatter {
        final String name;
        final String description;
        final String category;
        final List<String> tags;

        SkillFrontmatter(String name, String description, String category, List<String> tags) {
            this.name = name != null ? name : "";
            this.description = description != null ? description : "";
            this.category = category != null ? category : "";
            this.tags = tags != null ? Collections.unmodifiableList(tags) : Collections.<String>emptyList();
        }
    }

    public static String listInstalledJson(Context context) {
        return listInstalledJson(context != null ? context.getFilesDir() : null);
    }

    static String listInstalledJson(File filesDir) {
        JSONObject resp = new JSONObject();
        try {
            if (filesDir == null) {
                resp.put("ok", false);
                resp.put("error", "App files directory unavailable");
                return resp.toString();
            }
            File pluginsDir = new File(filesDir, ".gemini/config/plugins");
            File skillsDir = new File(filesDir, ".gemini/config/skills");
            File builtinDir = new File(filesDir, ".gemini/antigravity-app/builtin/skills");
            List<String> pluginNames = listSubdirNames(pluginsDir, false);
            List<String> skillNames = listSubdirNames(skillsDir, true);
            List<String> builtinNames = listSubdirNames(builtinDir, false);

            resp.put("ok", true);
            resp.put("plugins", toJsonArray(pluginNames));
            resp.put("skills", toJsonArray(skillNames));
            resp.put("builtinSkills", toJsonArray(builtinNames));
            resp.put("pluginDetails", collectPluginDetails(pluginsDir, pluginNames));
            resp.put("skillDetails", collectSkillDetails(skillsDir, skillNames, builtinDir, builtinNames));
            McpConfigManager.appendInstalledMcpFields(filesDir, resp);
        } catch (Exception e) {
            try {
                resp.put("ok", false);
                resp.put("error", e.getMessage());
            } catch (Exception ignored) {
            }
        }
        return resp.toString();
    }

    private static JSONArray collectPluginDetails(File pluginsDir, List<String> pluginNames) {
        JSONArray arr = new JSONArray();
        for (String id : pluginNames) {
            File dir = new File(pluginsDir, id);
            JSONObject obj = new JSONObject();
            try {
                obj.put("id", id);
                String name = id;
                String displayName = "";
                String description = "";
                String version = "";
                String explicitCategory = "";
                List<String> tags = Collections.emptyList();

                JSONObject manifest = readPluginManifestJson(dir);
                if (manifest != null) {
                    String mName = McpConfigManager.safeOptString(manifest, "name", "").trim();
                    String mDisplay = McpConfigManager.safeOptString(manifest, "displayName", "").trim();
                    String mDesc = McpConfigManager.safeOptString(manifest, "description", "").trim();
                    String mVer = McpConfigManager.safeOptString(manifest, "version", "").trim();
                    explicitCategory = McpConfigManager.safeOptString(manifest, "category", "").trim();
                    tags = extractManifestTags(manifest);
                    if (!mName.isEmpty()) {
                        name = mName;
                    }
                    if (!mDisplay.isEmpty()) {
                        displayName = mDisplay;
                    }
                    if (!mDesc.isEmpty()) {
                        description = mDesc;
                    }
                    if (!mVer.isEmpty()) {
                        version = mVer;
                    }
                }
                String resolvedDisplay = !displayName.isEmpty() ? displayName : name;
                String category = detectCategory(
                        explicitCategory, id, name, resolvedDisplay, tags,
                        null, null, null, null, null, description
                );

                obj.put("name", name);
                obj.put("displayName", resolvedDisplay);
                obj.put("description", description);
                obj.put("version", version);
                obj.put("category", category);
                obj.put("tags", toJsonArray(tags));

                List<String> childSkills = new ArrayList<>();
                for (String rel : SKILL_CONTAINERS) {
                    File sdir = new File(dir, rel);
                    for (String sk : listSubdirNames(sdir, true)) {
                        if (!childSkills.contains(sk)) {
                            childSkills.add(sk);
                        }
                    }
                }
                Collections.sort(childSkills);
                obj.put("skills", toJsonArray(childSkills));
                File rulesDir = new File(dir, "rules");
                String[] ruleEntries = rulesDir.isDirectory() ? rulesDir.list() : null;
                obj.put("hasRules", ruleEntries != null && ruleEntries.length > 0);
                arr.put(obj);
            } catch (Exception ignored) {
            }
        }
        return arr;
    }

    private static JSONArray collectSkillDetails(File skillsDir, List<String> skillNames,
                                                 File builtinDir, List<String> builtinNames) {
        JSONArray arr = new JSONArray();
        appendSkillDetails(arr, skillsDir, skillNames, false);
        appendSkillDetails(arr, builtinDir, builtinNames, true);
        return arr;
    }

    private static void appendSkillDetails(JSONArray arr, File baseDir, List<String> names, boolean isBuiltin) {
        for (String id : names) {
            File dir = new File(baseDir, id);
            JSONObject obj = new JSONObject();
            try {
                String name = id;
                String description = "";
                String explicitCategory = "";
                List<String> tags = Collections.emptyList();
                File skillMd = new File(dir, "SKILL.md");
                if (skillMd.isFile()) {
                    String head = readBoundedUtf8(skillMd, 8192);
                    SkillFrontmatter parsed = parseSkillFrontmatter(head);
                    if (!parsed.name.isEmpty()) {
                        name = parsed.name;
                    }
                    if (!parsed.description.isEmpty()) {
                        description = parsed.description;
                    }
                    explicitCategory = parsed.category;
                    tags = parsed.tags;
                }
                String category = detectCategory(
                        explicitCategory, id, name, null, tags,
                        null, null, null, null, null, description
                );
                obj.put("id", id);
                obj.put("name", name);
                obj.put("description", description);
                obj.put("isBuiltin", isBuiltin);
                obj.put("category", category);
                obj.put("tags", toJsonArray(tags));
                arr.put(obj);
            } catch (Exception ignored) {
            }
        }
    }

    static List<String> extractManifestTags(JSONObject manifest) {
        if (manifest == null) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        appendTagsFromField(manifest, "tags", out, seen);
        appendTagsFromField(manifest, "keywords", out, seen);
        return out;
    }

    private static void appendTagsFromField(JSONObject obj, String field,
                                            List<String> out, Set<String> seen) {
        if (!obj.has(field) || obj.isNull(field)) {
            return;
        }
        Object raw = obj.opt(field);
        if (raw instanceof JSONArray) {
            JSONArray arr = (JSONArray) raw;
            for (int i = 0; i < arr.length(); i++) {
                if (!arr.isNull(i) && arr.opt(i) instanceof String) {
                    addUniqueTag(arr.optString(i, ""), out, seen);
                }
            }
        } else if (raw instanceof String) {
            String[] parts = ((String) raw).split(",");
            for (String p : parts) {
                addUniqueTag(p, out, seen);
            }
        }
    }

    private static void addUniqueTag(String rawTag, List<String> out, Set<String> seen) {
        if (rawTag == null) {
            return;
        }
        String cleaned = stripQuotes(rawTag.trim());
        if (cleaned.isEmpty()) {
            return;
        }
        String key = cleaned.toLowerCase(Locale.US);
        if (seen.add(key)) {
            out.add(cleaned);
        }
    }

    /**
     * Deterministic category resolver shared with the Web catalogue UI:
     * 1) explicit category (ignoring generic placeholders, normalizing known aliases,
     *    or keeping non-generic custom title-cased up to 28 chars),
     * 2) weighted keyword scoring across canonical 15 categories with priority tie-break,
     * 3) fallback {@code "General"}.
     */
    public static String detectCategory(String explicitCategory,
                                        String id,
                                        String name,
                                        String displayName,
                                        List<String> tags,
                                        String command,
                                        List<String> args,
                                        String serverUrl,
                                        String repoUrl,
                                        String subPath,
                                        String description) {
        String explicit = normalizeExplicitCategory(explicitCategory);
        if (!explicit.isEmpty()) {
            return explicit;
        }

        Set<String> tier3 = new HashSet<>();
        addTokensForField(tier3, id);
        addTokensForField(tier3, name);
        addTokensForField(tier3, displayName);
        if (tags != null) {
            for (String tag : tags) {
                addTokensForField(tier3, tag);
            }
        }

        Set<String> tier2 = new HashSet<>();
        addTokensForField(tier2, command);
        if (args != null) {
            for (String arg : args) {
                addTokensForField(tier2, arg);
            }
        }
        addTokensForField(tier2, serverUrl);
        addTokensForField(tier2, repoUrl);
        addTokensForField(tier2, subPath);

        Set<String> tier1 = new HashSet<>();
        addTokensForField(tier1, description);

        String bestCategory = CATEGORY_GENERAL;
        int bestScore = 0;
        for (CategoryRule rule : CATEGORY_RULES) {
            int score = 0;
            for (String kw : rule.keywords) {
                if (tier3.contains(kw)) {
                    score += 3;
                }
                if (tier2.contains(kw)) {
                    score += 2;
                }
                if (tier1.contains(kw)) {
                    score += 1;
                }
            }
            if (score > bestScore) {
                bestScore = score;
                bestCategory = rule.category;
            }
        }
        return bestCategory;
    }

    static String normalizeExplicitCategory(String rawCategory) {
        if (rawCategory == null) {
            return "";
        }
        String collapsed = rawCategory.trim().replaceAll("\\s+", " ");
        String lower = collapsed.toLowerCase(Locale.US);
        if (GENERIC_CATEGORY_PLACEHOLDERS.contains(lower)) {
            return "";
        }
        String mapped = CATEGORY_ALIASES.get(lower);
        if (mapped != null) {
            return mapped;
        }
        String title = toTitleCase(collapsed);
        if (title.length() > MAX_CUSTOM_CATEGORY_LEN) {
            title = title.substring(0, MAX_CUSTOM_CATEGORY_LEN).trim();
        }
        return title;
    }

    private static String toTitleCase(String input) {
        String[] words = input.split(" ");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < words.length; i++) {
            String w = words[i];
            if (w.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            if ("&".equals(w) || "and".equalsIgnoreCase(w) || "of".equalsIgnoreCase(w)) {
                sb.append("&".equals(w) ? "&" : w.toLowerCase(Locale.US));
            } else if (w.equals(w.toUpperCase(Locale.US)) && w.length() <= 4) {
                sb.append(w);
            } else {
                sb.append(Character.toUpperCase(w.charAt(0)));
                if (w.length() > 1) {
                    sb.append(w.substring(1).toLowerCase(Locale.US));
                }
            }
        }
        return sb.toString();
    }

    private static void addTokensForField(Set<String> target, String value) {
        if (value == null || value.isEmpty()) {
            return;
        }
        String lower = value.toLowerCase(Locale.US);
        String[] rawTokens = NON_ALNUM_PATTERN.split(lower);
        String prev = null;
        for (String tok : rawTokens) {
            if (tok.isEmpty()) {
                continue;
            }
            target.add(tok);
            if (prev != null) {
                target.add(prev + "-" + tok);
            }
            prev = tok;
        }
    }

    private static JSONObject readPluginManifestJson(File pluginDir) {
        String[] candidates = {
                "plugin.json", ".antigravity-plugin/plugin.json", ".claude-plugin/plugin.json"
        };
        for (String rel : candidates) {
            File f = new File(pluginDir, rel);
            if (f.isFile()) {
                try {
                    String raw = readBoundedUtf8(f, 65536);
                    if (!raw.isEmpty()) {
                        return new JSONObject(raw);
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return null;
    }

    private static String readBoundedUtf8(File file, int maxBytes) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[Math.min(maxBytes, 8192)];
        int total = 0;
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            int n;
            while (total < maxBytes && (n = in.read(buf, 0, Math.min(buf.length, maxBytes - total))) != -1) {
                baos.write(buf, 0, n);
                total += n;
            }
        } catch (Exception ignored) {
            return "";
        }
        return new String(baos.toByteArray(), Charset.forName("UTF-8"));
    }

    static SkillFrontmatter parseSkillFrontmatter(String head) {
        String name = "";
        String desc = "";
        String category = "";
        String metaCategory = "";
        List<String> tags = new ArrayList<>();
        Set<String> seenTags = new HashSet<>();

        if (head == null || head.isEmpty()) {
            return new SkillFrontmatter(name, desc, category, tags);
        }
        String normalized = head.charAt(0) == '\uFEFF' ? head.substring(1) : head;
        String[] lines = normalized.split("\\r?\\n", -1);
        if (lines.length == 0 || !"---".equals(lines[0].trim())) {
            return new SkillFrontmatter(name, desc, category, tags);
        }

        int endLine = lines.length;
        for (int i = 1; i < lines.length; i++) {
            String t = lines[i].trim();
            if ("---".equals(t) || "...".equals(t)) {
                endLine = i;
                break;
            }
        }

        boolean inMetadata = false;
        int metadataIndent = 0;
        for (int i = 1; i < endLine; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            int indent = countLeadingSpaces(line);
            if (indent == 0) {
                inMetadata = false;
            } else if (!inMetadata || indent <= metadataIndent) {
                continue;
            }

            int colon = trimmed.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String key = trimmed.substring(0, colon).trim().toLowerCase(Locale.US);
            String rawVal = trimmed.substring(colon + 1).trim();

            if (indent == 0 && "metadata".equals(key) && rawVal.isEmpty()) {
                inMetadata = true;
                metadataIndent = indent;
                continue;
            }

            if (indent == 0 && "name".equals(key)) {
                name = unquoteYamlScalar(rawVal);
            } else if (indent == 0 && "description".equals(key)) {
                int[] nextIdx = new int[]{i};
                desc = parseYamlMultilineScalar(lines, i, endLine, indent, rawVal, nextIdx);
                i = nextIdx[0];
            } else if ("category".equals(key)) {
                String parsedCat = unquoteYamlScalar(rawVal);
                if (indent == 0) {
                    category = parsedCat;
                } else if (metaCategory.isEmpty()) {
                    metaCategory = parsedCat;
                }
            } else if ("tags".equals(key) || "keywords".equals(key)) {
                int[] nextIdx = new int[]{i};
                parseYamlStringList(lines, i, endLine, indent, rawVal, tags, seenTags, nextIdx);
                i = nextIdx[0];
            }
        }

        if (category.isEmpty() && !metaCategory.isEmpty()) {
            category = metaCategory;
        }
        return new SkillFrontmatter(name, desc, category, tags);
    }

    private static int countLeadingSpaces(String line) {
        int count = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == ' ') {
                count++;
            } else if (c == '\t') {
                count += 2;
            } else {
                break;
            }
        }
        return count;
    }

    private static String parseYamlMultilineScalar(String[] lines, int startIdx, int endLine,
                                                   int keyIndent, String rawVal, int[] outLastIdx) {
        if (BLOCK_SCALAR_PATTERN.matcher(rawVal).matches()) {
            boolean literal = rawVal.charAt(0) == '|';
            List<String> blockLines = new ArrayList<>();
            int baseIndent = -1;
            int idx = startIdx + 1;
            while (idx < endLine) {
                String ln = lines[idx];
                if (ln.trim().isEmpty()) {
                    blockLines.add("");
                    idx++;
                    continue;
                }
                int ind = countLeadingSpaces(ln);
                if (ind <= keyIndent) {
                    break;
                }
                if (baseIndent < 0) {
                    baseIndent = ind;
                }
                int strip = Math.min(baseIndent, leadingWhitespaceChars(ln));
                blockLines.add(ln.substring(strip));
                idx++;
            }
            outLastIdx[0] = idx - 1;
            return formatYamlBlockLines(blockLines, literal);
        }

        // Plain empty value followed by indented continuation lines
        if (rawVal.isEmpty()) {
            List<String> cont = new ArrayList<>();
            int idx = startIdx + 1;
            while (idx < endLine) {
                String ln = lines[idx];
                String tr = ln.trim();
                if (tr.isEmpty()) {
                    idx++;
                    continue;
                }
                if (countLeadingSpaces(ln) <= keyIndent) {
                    break;
                }
                cont.add(tr);
                idx++;
            }
            outLastIdx[0] = idx - 1;
            return joinWithSpaces(cont);
        }

        // Single-line quoted value or single-line plain value possibly continuing on indented lines
        boolean isQuoted = (rawVal.startsWith("\"") && rawVal.endsWith("\"") && rawVal.length() >= 2)
                || (rawVal.startsWith("'") && rawVal.endsWith("'") && rawVal.length() >= 2);
        if (isQuoted) {
            return unquoteYamlScalar(rawVal);
        }

        List<String> parts = new ArrayList<>();
        parts.add(rawVal);
        int idx = startIdx + 1;
        while (idx < endLine) {
            String ln = lines[idx];
            String tr = ln.trim();
            if (tr.isEmpty()) {
                break;
            }
            if (countLeadingSpaces(ln) <= keyIndent) {
                break;
            }
            parts.add(tr);
            idx++;
        }
        outLastIdx[0] = idx - 1;
        return joinWithSpaces(parts);
    }

    private static int leadingWhitespaceChars(String line) {
        int i = 0;
        while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
            i++;
        }
        return i;
    }

    private static String formatYamlBlockLines(List<String> blockLines, boolean literal) {
        int start = 0;
        while (start < blockLines.size() && blockLines.get(start).trim().isEmpty()) {
            start++;
        }
        int end = blockLines.size();
        while (end > start && blockLines.get(end - 1).trim().isEmpty()) {
            end--;
        }
        if (start >= end) {
            return "";
        }
        if (literal) {
            StringBuilder sb = new StringBuilder();
            for (int i = start; i < end; i++) {
                if (i > start) {
                    sb.append('\n');
                }
                sb.append(blockLines.get(i));
            }
            return sb.toString().trim();
        }
        // Folded scalar ('>' / '>-' / '>+'): join consecutive lines with spaces; blank line -> newline
        StringBuilder sb = new StringBuilder();
        boolean prevWasBlank = false;
        for (int i = start; i < end; i++) {
            String trimmed = blockLines.get(i).trim();
            if (trimmed.isEmpty()) {
                prevWasBlank = true;
                continue;
            }
            if (sb.length() > 0) {
                sb.append(prevWasBlank ? '\n' : ' ');
            }
            sb.append(trimmed);
            prevWasBlank = false;
        }
        return sb.toString().trim();
    }

    private static String joinWithSpaces(List<String> parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(p);
        }
        return sb.toString().trim();
    }

    private static void parseYamlStringList(String[] lines, int startIdx, int endLine,
                                            int keyIndent, String rawVal,
                                            List<String> out, Set<String> seen, int[] outLastIdx) {
        if (!rawVal.isEmpty()) {
            String inner = rawVal;
            if (inner.startsWith("[") && inner.endsWith("]") && inner.length() >= 2) {
                inner = inner.substring(1, inner.length() - 1).trim();
            }
            if (!inner.isEmpty()) {
                String[] parts = inner.split(",");
                for (String p : parts) {
                    addUniqueTag(unquoteYamlScalar(p.trim()), out, seen);
                }
            }
            return;
        }
        // Block sequence: indented "- item" lines
        int idx = startIdx + 1;
        while (idx < endLine) {
            String ln = lines[idx];
            String tr = ln.trim();
            if (tr.isEmpty() || tr.startsWith("#")) {
                idx++;
                continue;
            }
            int ind = countLeadingSpaces(ln);
            if (ind < keyIndent) {
                break;
            }
            if (tr.startsWith("-")) {
                if (tr.length() == 1 || Character.isWhitespace(tr.charAt(1))) {
                    String item = tr.length() > 1 ? tr.substring(1).trim() : "";
                    addUniqueTag(unquoteYamlScalar(item), out, seen);
                    idx++;
                    continue;
                }
            }
            break;
        }
        outLastIdx[0] = idx - 1;
    }

    static String unquoteYamlScalar(String s) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        if (t.length() >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
            String inner = t.substring(1, t.length() - 1);
            StringBuilder sb = new StringBuilder(inner.length());
            for (int i = 0; i < inner.length(); i++) {
                char c = inner.charAt(i);
                if (c == '\\' && i + 1 < inner.length()) {
                    char next = inner.charAt(i + 1);
                    if (next == '\\') {
                        sb.append('\\');
                        i++;
                        continue;
                    } else if (next == '"') {
                        sb.append('"');
                        i++;
                        continue;
                    } else if (next == 'n') {
                        sb.append('\n');
                        i++;
                        continue;
                    } else if (next == 'r') {
                        sb.append('\r');
                        i++;
                        continue;
                    } else if (next == 't') {
                        sb.append('\t');
                        i++;
                        continue;
                    }
                }
                sb.append(c);
            }
            return sb.toString().trim();
        }
        if (t.length() >= 2 && t.startsWith("'") && t.endsWith("'")) {
            String inner = t.substring(1, t.length() - 1);
            return inner.replace("''", "'").trim();
        }
        return t;
    }

    private static String stripQuotes(String s) {
        return unquoteYamlScalar(s);
    }

    private static List<String> listSubdirNames(File dir, boolean requireNonEmptyOrSkillMd) {
        List<String> names = new ArrayList<>();
        if (dir == null || !dir.isDirectory()) {
            return names;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return names;
        }
        for (File child : children) {
            if (!child.isDirectory()) {
                continue;
            }
            String name = child.getName();
            if (name.startsWith(".") || name.startsWith("plugin-clone-")
                    || name.startsWith("skill-clone-") || name.startsWith("slop-tmp-")) {
                continue;
            }
            if (requireNonEmptyOrSkillMd) {
                File skillMd = new File(child, "SKILL.md");
                File[] inner = child.listFiles();
                if (!skillMd.isFile() && (inner == null || inner.length == 0)) {
                    continue;
                }
            }
            names.add(name);
        }
        Collections.sort(names);
        return names;
    }

    private static JSONArray toJsonArray(List<String> items) {
        JSONArray arr = new JSONArray();
        for (String item : items) {
            arr.put(item);
        }
        return arr;
    }

    public static String sanitizeId(String rawId) {
        if (rawId == null) {
            return "";
        }
        String trimmed = rawId.trim();
        if (trimmed.isEmpty() || trimmed.length() > 128
                || trimmed.charAt(0) == '.'
                || trimmed.contains("..")) {
            return "";
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-';
            if (!ok) {
                return "";
            }
        }
        return trimmed;
    }

    static String buildJobLockKey(boolean isPlugin, String safeId) {
        return (isPlugin ? "plugin:" : "skill:") + safeId;
    }

    private static void safeLogWarn(String message) {
        try {
            Log.w(TAG, message);
        } catch (Throwable ignored) {
            // Pure-JVM unit tests use android.jar stubs
        }
    }

    public static String installAsync(final Context context, final String itemJson, final EventEmitter emitter) {
        JSONObject out = new JSONObject();
        try {
            final JSONObject req = new JSONObject(itemJson);
            final String kind = McpConfigManager.safeOptString(req, "kind", "").trim();
            if ("mcp".equalsIgnoreCase(kind)) {
                return McpConfigManager.handleMcpRequest(context != null ? context.getFilesDir() : null, req);
            }
            final String safeId = sanitizeId(req.optString("id", ""));
            final String name = req.optString("name", safeId);
            final String description = req.optString("description", "");
            final boolean isPlugin = req.optBoolean("isPlugin", false);
            final String repoUrl = req.optString("repoUrl", "").trim();
            final String subPath = req.optString("subPath", "").trim();

            if (safeId.isEmpty()) {
                out.put("ok", false);
                out.put("error", "Invalid item id");
                return out.toString();
            }

            final String lockKey = buildJobLockKey(isPlugin, safeId);
            if (ACTIVE_JOBS.putIfAbsent(lockKey, Boolean.TRUE) != null) {
                out.put("ok", false);
                out.put("error", "Installation already in progress for " + safeId);
                return out.toString();
            }

            boolean workerStarted = false;
            try {
                final String jobId = UUID.randomUUID().toString();
                final Context appCtx = context != null ? context.getApplicationContext() : null;
                if (appCtx == null) {
                    out.put("ok", false);
                    out.put("error", "App context unavailable");
                    return out.toString();
                }

                Thread worker = new Thread(() -> {
                    try {
                        emitSafe(emitter, jobId, safeId, isPlugin, "starting",
                                "Starting installation of " + name + "...", false, true);
                        if (isPlugin) {
                            installPlugin(appCtx, jobId, safeId, name, description, repoUrl, emitter);
                        } else {
                            installSkill(appCtx, jobId, safeId, name, description, repoUrl, subPath, emitter);
                        }
                        emitSafe(emitter, jobId, safeId, isPlugin, "done",
                                (isPlugin ? "Plugin " : "Skill ") + name + " installed and ready.", true, true);
                    } catch (Throwable t) {
                        Log.e(TAG, "Install failed for " + safeId + ": " + t.getMessage(), t);
                        String err = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                        emitSafe(emitter, jobId, safeId, isPlugin, "error", "Failed: " + err, true, false);
                    } finally {
                        ACTIVE_JOBS.remove(lockKey);
                    }
                }, "CatalogueInstaller-" + safeId);
                worker.start();
                workerStarted = true;

                out.put("ok", true);
                out.put("jobId", jobId);
                out.put("id", safeId);
            } finally {
                if (!workerStarted) {
                    ACTIVE_JOBS.remove(lockKey);
                }
            }
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", e.getMessage());
            } catch (Exception ignored) {
            }
        }
        return out.toString();
    }

    public static String uninstall(Context context, String id, boolean isPlugin) {
        return uninstall(context != null ? context.getFilesDir() : null, id, isPlugin);
    }

    static String uninstall(File filesDir, String id, boolean isPlugin) {
        JSONObject out = new JSONObject();
        try {
            if (filesDir == null) {
                out.put("ok", false);
                out.put("error", "App files directory unavailable");
                return out.toString();
            }
            String safeId = sanitizeId(id);
            if (safeId.isEmpty()) {
                out.put("ok", false);
                out.put("error", "Invalid item id");
                return out.toString();
            }
            String lockKey = buildJobLockKey(isPlugin, safeId);
            if (ACTIVE_JOBS.putIfAbsent(lockKey, Boolean.TRUE) != null) {
                out.put("ok", false);
                out.put("error", "Operation already in progress for " + safeId);
                return out.toString();
            }
            try {
                File parent = new File(filesDir, isPlugin ? ".gemini/config/plugins" : ".gemini/config/skills");
                File target = new File(parent, safeId);
                if (!PathSafety.isInside(parent, target) || target.equals(parent)) {
                    out.put("ok", false);
                    out.put("error", "Invalid target path");
                    return out.toString();
                }
                deleteRecursive(target);
                out.put("ok", true);
                out.put("id", safeId);
            } finally {
                ACTIVE_JOBS.remove(lockKey);
            }
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", e.getMessage());
            } catch (Exception ignored) {
            }
        }
        return out.toString();
    }

    private static void emitSafe(EventEmitter emitter, String jobId, String id, boolean isPlugin,
                                 String status, String message, boolean done, boolean ok) {
        if (emitter != null) {
            emitter.emit(jobId, id, isPlugin, status, message, done, ok);
        }
    }

    private static void installPlugin(Context context, String jobId, String safeId, String name,
                                      String description, String repoUrl, EventEmitter emitter) throws IOException {
        File pluginsDir = getPluginsDir(context);
        if (!pluginsDir.isDirectory() && !pluginsDir.mkdirs()) {
            throw new IOException("Cannot create plugins directory");
        }
        File targetDir = new File(pluginsDir, safeId);
        if (!PathSafety.isInside(pluginsDir, targetDir)) {
            throw new IOException("Unsafe plugin target path");
        }

        if ("rtk".equalsIgnoreCase(safeId)) {
            installRtkPlugin(context, jobId, safeId, name, description, targetDir, repoUrl, emitter);
            return;
        }

        if (TextUtils.isEmpty(repoUrl)) {
            if (!targetDir.isDirectory() && !targetDir.mkdirs()) {
                throw new IOException("Cannot create plugin directory");
            }
            ensurePluginManifestAndRules(targetDir, safeId, name, description, null);
            return;
        }

        File workDir = createTempWorkDir(context, "cat_plugin_");
        try {
            File zipFile = new File(workDir, "repo.zip");
            File extractDir = new File(workDir, "extracted");
            String archiveUrl = resolveGitHubArchiveUrl(repoUrl);
            emitSafe(emitter, jobId, safeId, true, "downloading",
                    "Downloading " + name + " archive...", false, true);
            downloadToFile(archiveUrl, zipFile);

            emitSafe(emitter, jobId, safeId, true, "extracting",
                    "Unpacking plugin files & skills...", false, true);
            unzipSafely(zipFile, extractDir);
            File repoRoot = findSingleRootDir(extractDir);

            deleteRecursive(targetDir);
            copyDirectory(repoRoot, targetDir);
            ensurePluginManifestAndRules(targetDir, safeId, name, description, repoRoot);
            unpackContainerSkills(repoRoot, new File(targetDir, "skills"), false, null, false);
            makeScriptsExecutable(targetDir);
        } finally {
            deleteRecursive(workDir);
        }
    }

    private static void installRtkPlugin(Context context, String jobId, String safeId, String name,
                                         String description, File targetDir, String repoUrl,
                                         EventEmitter emitter) throws IOException {
        File filesDir = context.getFilesDir();
        File usrBin = new File(filesDir, "usr/bin");
        File runtimeBin = new File(filesDir, "runtime/bin");
        File usrRtk = new File(usrBin, "rtk");
        File runtimeRtk = new File(runtimeBin, "rtk");
        File activeRtk = usrRtk.isFile() ? usrRtk : (runtimeRtk.isFile() ? runtimeRtk : null);

        if (activeRtk == null) {
            File workDir = createTempWorkDir(context, "cat_rtk_");
            try {
                File tarFile = new File(workDir, "rtk.tar.gz");
                File extractDir = new File(workDir, "extract");
                emitSafe(emitter, jobId, safeId, true, "downloading",
                        "Downloading RTK " + RTK_VERSION + " ARM64 binary...", false, true);
                downloadToFile(RTK_RELEASE_TAR_GZ, tarFile);
                verifyFileSha256(tarFile, RTK_RELEASE_SHA256, "RTK " + RTK_VERSION);

                emitSafe(emitter, jobId, safeId, true, "extracting",
                        "Extracting RTK runtime binary...", false, true);
                try (InputStream fis = new FileInputStream(tarFile)) {
                    TarExtractor.untarGz(fis, extractDir);
                }
                File foundBin = findFileNamed(extractDir, "rtk");
                if (foundBin == null || !foundBin.isFile()) {
                    throw new IOException("RTK binary not found inside release archive");
                }
                if (!usrBin.isDirectory() && !usrBin.mkdirs()) {
                    throw new IOException("Cannot create usr/bin directory");
                }
                copyFile(foundBin, usrRtk);
                FileModeUtil.setExec(usrRtk);
                activeRtk = usrRtk;
            } finally {
                deleteRecursive(workDir);
            }
        } else {
            FileModeUtil.setExec(activeRtk);
        }

        if (!targetDir.isDirectory() && !targetDir.mkdirs()) {
            throw new IOException("Cannot create RTK plugin directory");
        }
        File rulesDir = new File(targetDir, "rules");
        if (!rulesDir.isDirectory()) {
            rulesDir.mkdirs();
        }
        writePluginJson(targetDir, safeId, TextUtils.isEmpty(name) ? "RTK" : name,
                TextUtils.isEmpty(description) ? "Runtime Tool Kit" : description);
        AtomicFileWriter.writeText(new File(rulesDir, "AGENTS.md"), RTK_RULES_AGENTS_MD);

        // Best-effort: fetch repo skills if present and run rtk init
        if (!TextUtils.isEmpty(repoUrl)) {
            File repoWork = createTempWorkDir(context, "cat_rtk_repo_");
            try {
                File zipFile = new File(repoWork, "repo.zip");
                File extractDir = new File(repoWork, "extract");
                downloadToFile(resolveGitHubArchiveUrl(repoUrl), zipFile);
                unzipSafely(zipFile, extractDir);
                File repoRoot = findSingleRootDir(extractDir);
                unpackContainerSkills(repoRoot, new File(targetDir, "skills"), false, null, false);
            } catch (Exception e) {
                Log.w(TAG, "Optional RTK skills archive fetch skipped: " + e.getMessage());
            } finally {
                deleteRecursive(repoWork);
            }
        }

        runRtkInitBestEffort(filesDir, activeRtk);
    }

    private static void runRtkInitBestEffort(File filesDir, File rtkBin) {
        if (rtkBin == null || !rtkBin.canExecute()) {
            return;
        }
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    rtkBin.getAbsolutePath(), "init", "--agent", "antigravity", "--global", "--auto-patch");
            pb.directory(filesDir);
            pb.environment().put("HOME", filesDir.getAbsolutePath());
            pb.environment().put("PATH", filesDir.getAbsolutePath() + "/usr/bin:"
                    + filesDir.getAbsolutePath() + "/runtime/bin:/system/bin");
            runBoundedWithDrain(pb, 10_000L, "RtkInitDrain");
        } catch (Exception e) {
            Log.w(TAG, "rtk init skipped: " + e.getMessage());
        }
    }

    /**
     * Runs a child process with merged stderr->stdout drained on a daemon thread so a
     * child writing > 64 KiB can never deadlock on a full pipe buffer (API 24+ safe).
     *
     * @return {@code true} if the process exited before {@code timeoutMs}, {@code false} if killed.
     */
    static boolean runBoundedWithDrain(ProcessBuilder pb, long timeoutMs, String drainThreadName)
            throws IOException, InterruptedException {
        pb.redirectErrorStream(true);
        final Process p = pb.start();
        try {
            p.getOutputStream().close();
        } catch (IOException ignored) {
        }
        Thread drainer = new Thread(new Runnable() {
            @Override
            public void run() {
                try (InputStream in = p.getInputStream()) {
                    StreamDrain.drain(in);
                } catch (IOException ignored) {
                }
            }
        }, drainThreadName != null ? drainThreadName : "ProcessDrain");
        drainer.setDaemon(true);
        drainer.start();

        boolean finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        if (!finished) {
            p.destroyForcibly();
        }
        try {
            drainer.join(1000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return finished;
    }

    private static void installSkill(Context context, String jobId, String safeId, String name,
                                     String description, String repoUrl, String subPath,
                                     EventEmitter emitter) throws IOException {
        File skillsDir = getSkillsDir(context);
        if (!skillsDir.isDirectory() && !skillsDir.mkdirs()) {
            throw new IOException("Cannot create skills directory");
        }
        File targetDir = new File(skillsDir, safeId);
        if (!PathSafety.isInside(skillsDir, targetDir)) {
            throw new IOException("Unsafe skill target path");
        }

        if (TextUtils.isEmpty(repoUrl)) {
            emitSafe(emitter, jobId, safeId, false, "extracting",
                    "Deploying built-in skill assets...", false, true);
            File builtinSrc = findBuiltinSkillDir(context, safeId);
            deleteRecursive(targetDir);
            if (builtinSrc != null && builtinSrc.isDirectory()) {
                copyDirectory(builtinSrc, targetDir);
            } else {
                targetDir.mkdirs();
            }
            ensureSkillMd(targetDir, safeId, name, description);
            makeScriptsExecutable(targetDir);
            return;
        }

        File workDir = createTempWorkDir(context, "cat_skill_");
        try {
            File zipFile = new File(workDir, "repo.zip");
            File extractDir = new File(workDir, "extracted");
            String archiveUrl = resolveGitHubArchiveUrl(repoUrl);
            emitSafe(emitter, jobId, safeId, false, "downloading",
                    "Downloading " + name + " from GitHub...", false, true);
            downloadToFile(archiveUrl, zipFile);

            emitSafe(emitter, jobId, safeId, false, "extracting",
                    "Extracting skill files...", false, true);
            unzipSafely(zipFile, extractDir);
            File repoRoot = findSingleRootDir(extractDir);

            deleteRecursive(targetDir);
            if (!TextUtils.isEmpty(subPath)) {
                String cleanSub = subPath.replace('\\', '/').replaceAll("^/+|/+$", "");
                if (cleanSub.contains("..") || cleanSub.indexOf('\0') >= 0) {
                    throw new IOException("Unsafe subPath: " + subPath);
                }
                File subDir = new File(repoRoot, cleanSub);
                if (!PathSafety.isInside(repoRoot, subDir) || !subDir.isDirectory()) {
                    throw new IOException("Skill subPath not found in repository: " + cleanSub);
                }
                copyDirectory(subDir, targetDir);
            } else {
                copyDirectory(repoRoot, targetDir);
                // Also unpack individual child skills in vault repos so language_server discovers them directly
                unpackContainerSkills(repoRoot, skillsDir, true, safeId, true);
            }
            ensureSkillMd(targetDir, safeId, name, description);
            makeScriptsExecutable(targetDir);
        } finally {
            deleteRecursive(workDir);
        }
    }

    private static File findBuiltinSkillDir(Context context, String safeId) {
        File builtinRoot = getBuiltinSkillsDir(context);
        if (!builtinRoot.isDirectory()) {
            return null;
        }
        List<String> candidates = Arrays.asList(
                safeId,
                safeId.replace('-', '_'),
                safeId.replace('_', '-')
        );
        for (String cand : candidates) {
            File f = new File(builtinRoot, cand);
            if (f.isDirectory()) {
                return f;
            }
        }
        return null;
    }

    private static void ensureSkillMd(File skillDir, String safeId, String name, String description) {
        if (!skillDir.isDirectory()) {
            skillDir.mkdirs();
        }
        File skillMd = new File(skillDir, "SKILL.md");
        if (skillMd.isFile()) {
            return;
        }
        String cleanDesc = (description != null ? description : safeId).replace('\n', ' ').trim();
        String title = !TextUtils.isEmpty(name) ? name : safeId;
        String content = "---\nname: " + safeId + "\ndescription: " + cleanDesc
                + "\n---\n\n# " + title + "\n\n" + cleanDesc + "\n";
        AtomicFileWriter.writeText(skillMd, content);
    }

    private static void ensurePluginManifestAndRules(File targetDir, String safeId, String name,
                                                     String description, File repoRoot) throws IOException {
        File rootManifest = new File(targetDir, "plugin.json");
        if (!rootManifest.isFile()) {
            File altAg = new File(targetDir, ".antigravity-plugin/plugin.json");
            File altClaude = new File(targetDir, ".claude-plugin/plugin.json");
            if (altAg.isFile()) {
                copyFile(altAg, rootManifest);
            } else if (altClaude.isFile()) {
                copyFile(altClaude, rootManifest);
            } else {
                writePluginJson(targetDir, safeId, name, description);
            }
        }

        File rulesDir = new File(targetDir, "rules");
        if (!rulesDir.isDirectory()) {
            rulesDir.mkdirs();
        }
        File agentsMd = new File(rulesDir, "AGENTS.md");
        if (!agentsMd.isFile()) {
            File srcRule = null;
            File antislopMd = new File(rulesDir, "antislop.md");
            if (antislopMd.isFile()) {
                srcRule = antislopMd;
            }
            if (srcRule == null) {
                File[] ruleFiles = rulesDir.listFiles();
                if (ruleFiles != null) {
                    Arrays.sort(ruleFiles);
                    for (File rf : ruleFiles) {
                        if (rf.isFile() && rf.getName().toLowerCase().endsWith(".md")) {
                            srcRule = rf;
                            break;
                        }
                    }
                }
            }
            if (srcRule == null) {
                File searchBase = repoRoot != null ? repoRoot : targetDir;
                for (String cand : Arrays.asList("AGENTS.md", "GEMINI.md", "CLAUDE.md", "README.md")) {
                    File f = new File(searchBase, cand);
                    if (f.isFile()) {
                        srcRule = f;
                        break;
                    }
                }
            }
            if (srcRule != null) {
                copyFile(srcRule, agentsMd);
            } else {
                String title = !TextUtils.isEmpty(name) ? name : safeId;
                String desc = !TextUtils.isEmpty(description) ? description : title;
                AtomicFileWriter.writeText(agentsMd, "# " + title + "\n\n" + desc + "\n");
            }
        }
    }

    private static void writePluginJson(File pluginDir, String safeId, String name, String description) {
        try {
            JSONObject meta = new JSONObject();
            meta.put("uid", safeId);
            meta.put("name", safeId);
            meta.put("displayName", !TextUtils.isEmpty(name) ? name : safeId);
            meta.put("version", "1.0.0");
            meta.put("description", description != null ? description : "");
            AtomicFileWriter.writeText(new File(pluginDir, "plugin.json"), meta.toString(2) + "\n");
        } catch (Exception e) {
            Log.w(TAG, "writePluginJson fallback error: " + e.getMessage());
        }
    }

    static void unpackContainerSkills(File repoRoot, File destSkillsDir, boolean requireSkillMd,
                                      String ownerSkillId, boolean sharedSkillsDir)
            throws IOException {
        if (repoRoot == null || !repoRoot.isDirectory()) {
            return;
        }
        for (String rel : SKILL_CONTAINERS) {
            File sdir = new File(repoRoot, rel);
            if (!sdir.isDirectory()) {
                continue;
            }
            File[] children = sdir.listFiles();
            if (children == null) {
                continue;
            }
            for (File child : children) {
                if (!child.isDirectory()) {
                    continue;
                }
                String cname = sanitizeId(child.getName());
                if (cname.isEmpty()) {
                    continue;
                }
                if (requireSkillMd && !new File(child, "SKILL.md").isFile()) {
                    continue;
                }
                if (sharedSkillsDir && cname.equals(ownerSkillId)) {
                    continue;
                }
                String childLockKey = buildJobLockKey(false, cname);
                boolean acquiredLock = false;
                if (sharedSkillsDir) {
                    if (ACTIVE_JOBS.putIfAbsent(childLockKey, Boolean.TRUE) != null) {
                        safeLogWarn("Skipping unpack of busy skill target: " + cname);
                        continue;
                    }
                    acquiredLock = true;
                }
                try {
                    if (!destSkillsDir.isDirectory()) {
                        destSkillsDir.mkdirs();
                    }
                    File outChild = new File(destSkillsDir, cname);
                    if (!PathSafety.isInside(destSkillsDir, outChild)) {
                        continue;
                    }
                    if (sharedSkillsDir && !canOverwriteSharedSkill(outChild, ownerSkillId)) {
                        safeLogWarn("Refusing to overwrite unrelated installed skill: " + cname);
                        continue;
                    }
                    if (!outChild.getCanonicalPath().equals(child.getCanonicalPath())) {
                        deleteRecursive(outChild);
                        copyDirectory(child, outChild);
                        if (sharedSkillsDir && ownerSkillId != null && !ownerSkillId.isEmpty()) {
                            AtomicFileWriter.writeText(
                                    new File(outChild, VAULT_OWNER_MARKER), ownerSkillId + "\n");
                        }
                        makeScriptsExecutable(outChild);
                    }
                } finally {
                    if (acquiredLock) {
                        ACTIVE_JOBS.remove(childLockKey);
                    }
                }
            }
        }
    }

    private static boolean canOverwriteSharedSkill(File outChild, String ownerSkillId) {
        if (!outChild.exists()) {
            return true;
        }
        if (ownerSkillId == null || ownerSkillId.isEmpty()) {
            return false;
        }
        File marker = new File(outChild, VAULT_OWNER_MARKER);
        if (!marker.isFile()) {
            return false;
        }
        String recorded = readBoundedUtf8(marker, 256).trim();
        return ownerSkillId.equals(recorded);
    }

    private static void makeScriptsExecutable(File root) {
        File scripts = new File(root, "scripts");
        if (scripts.isDirectory()) {
            FileModeUtil.recursiveSetExec(scripts);
        }
    }

    static void verifyFileSha256(File file, String expectedSha256, String label) throws IOException {
        if (file == null || !file.isFile()) {
            throw new IOException(label + " archive missing for SHA-256 verification");
        }
        if (expectedSha256 == null || !expectedSha256.matches("^[0-9a-fA-F]{64}$")) {
            throw new IOException(label + " expected SHA-256 checksum is invalid");
        }
        String actual;
        try {
            actual = Sha256.of(file);
        } catch (Exception e) {
            throw new IOException(label + " SHA-256 calculation failed: " + e.getMessage(), e);
        }
        if (actual == null || actual.length() != 64) {
            file.delete();
            throw new IOException(label + " SHA-256 calculation returned invalid digest");
        }
        Charset utf8 = Charset.forName("UTF-8");
        byte[] expBytes = expectedSha256.toLowerCase(Locale.US).getBytes(utf8);
        byte[] actBytes = actual.toLowerCase(Locale.US).getBytes(utf8);
        if (!MessageDigest.isEqual(expBytes, actBytes)) {
            file.delete();
            throw new IOException(label + " SHA-256 mismatch: expected "
                    + expectedSha256.toLowerCase(Locale.US) + ", got " + actual.toLowerCase(Locale.US));
        }
    }

    static void validateDownloadUrl(String urlStr) throws IOException {
        if (urlStr == null) {
            throw new IOException("Empty download URL");
        }
        String u = urlStr.trim();
        if (u.isEmpty()) {
            throw new IOException("Empty download URL");
        }
        for (int i = 0; i < u.length(); i++) {
            char c = u.charAt(i);
            if (c <= 0x20 || c == 0x7f) {
                throw new IOException("Unsafe characters in download URL");
            }
        }
        final URI uri;
        final URL url;
        try {
            // Parse URI FIRST before URL so Android ART (libcore) cannot silently
            // normalize away ".." path-traversal segments during new URL(u).
            uri = new URI(u);
        } catch (Exception e) {
            throw new IOException("Invalid download URL: " + urlStr, e);
        }
        String scheme = uri.getScheme();
        if (!"https".equalsIgnoreCase(scheme)) {
            throw new IOException("Only HTTPS catalogue download URLs are allowed: " + urlStr);
        }
        if (uri.getRawUserInfo() != null) {
            throw new IOException("Credentials in download URL are not allowed");
        }
        int uriPort = uri.getPort();
        if (uriPort != -1 && uriPort != 443) {
            throw new IOException("Non-standard HTTPS port is not allowed in download URL");
        }
        String uriHost = uri.getHost();
        if (uriHost == null || !TRUSTED_DOWNLOAD_HOSTS.contains(uriHost.toLowerCase(Locale.US))) {
            throw new IOException("Untrusted catalogue download host: " + uriHost);
        }
        String rawPath = uri.getRawPath();
        if (rawPath == null || rawPath.isEmpty()) {
            throw new IOException("Unsafe path in download URL");
        }
        String lowerPath = rawPath.toLowerCase(Locale.US);
        if (lowerPath.contains("\\")
                || lowerPath.contains("%5c")
                || lowerPath.contains("%2e%2e")
                || lowerPath.contains(".%2e")
                || lowerPath.contains("%2e.")) {
            throw new IOException("Unsafe path in download URL");
        }
        String[] segments = rawPath.split("/");
        for (String seg : segments) {
            if ("..".equals(seg)) {
                throw new IOException("Path traversal in download URL");
            }
        }
        try {
            url = uri.toURL();
        } catch (Exception e) {
            throw new IOException("Invalid download URL: " + urlStr, e);
        }
        if (!"https".equalsIgnoreCase(url.getProtocol())) {
            throw new IOException("Only HTTPS catalogue download URLs are allowed: " + urlStr);
        }
        if (url.getUserInfo() != null) {
            throw new IOException("Credentials in download URL are not allowed");
        }
        int port = url.getPort();
        if (port != -1 && port != 443) {
            throw new IOException("Non-standard HTTPS port is not allowed in download URL");
        }
        String host = url.getHost();
        if (host == null || !TRUSTED_DOWNLOAD_HOSTS.contains(host.toLowerCase(Locale.US))) {
            throw new IOException("Untrusted catalogue download host: " + host);
        }
    }

    private static boolean isValidGitHubSegment(String segment) {
        if (segment == null || segment.isEmpty() || segment.length() > 100) {
            return false;
        }
        if (".".equals(segment) || "..".equals(segment) || segment.contains("..")) {
            return false;
        }
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    public static String resolveGitHubArchiveUrl(String repoUrl) throws IOException {
        if (repoUrl == null || repoUrl.trim().isEmpty()) {
            throw new IOException("Empty repository URL");
        }
        String u = repoUrl.trim();
        if (u.toLowerCase(Locale.US).endsWith(".zip")) {
            validateDownloadUrl(u);
            return u;
        }
        if (u.startsWith("git@github.com:")) {
            u = "https://github.com/" + u.substring("git@github.com:".length());
        } else if (u.startsWith("http://github.com/")) {
            u = "https://github.com/" + u.substring("http://github.com/".length());
        }
        if (u.endsWith(".git")) {
            u = u.substring(0, u.length() - 4);
        }
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        if (!u.startsWith("https://github.com/")) {
            throw new IOException("Unsupported repository URL (expected GitHub HTTPS URL): " + repoUrl);
        }
        String path = u.substring("https://github.com/".length());
        String[] parts = path.split("/");
        if (parts.length < 2 || !isValidGitHubSegment(parts[0]) || !isValidGitHubSegment(parts[1])) {
            throw new IOException("Invalid GitHub repository path: " + repoUrl);
        }
        String archiveUrl = "https://github.com/" + parts[0] + "/" + parts[1] + "/archive/HEAD.zip";
        validateDownloadUrl(archiveUrl);
        return archiveUrl;
    }

    private static void downloadToFile(String urlStr, File destFile) throws IOException {
        String currentUrl = urlStr;
        for (int redirect = 0; redirect < 6; redirect++) {
            validateDownloadUrl(currentUrl);
            HttpURLConnection conn = (HttpURLConnection) new URL(currentUrl).openConnection();
            try {
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(30000);
                conn.setReadTimeout(60000);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("User-Agent", "Antigravity-Android");
                int code = conn.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_PERM
                        || code == HttpURLConnection.HTTP_MOVED_TEMP
                        || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.trim().isEmpty()) {
                        throw new IOException("Redirect without Location header from " + currentUrl);
                    }
                    String trimmedLoc = loc.trim();
                    String lowerLoc = trimmedLoc.toLowerCase(Locale.US);
                    if (lowerLoc.contains("..") || lowerLoc.contains("\\")
                            || lowerLoc.contains("%5c")
                            || lowerLoc.contains("%2e%2e")
                            || lowerLoc.contains(".%2e")
                            || lowerLoc.contains("%2e.")) {
                        throw new IOException("Unsafe redirect Location path: " + trimmedLoc);
                    }
                    if (lowerLoc.startsWith("https://") || lowerLoc.startsWith("http://")) {
                        currentUrl = trimmedLoc;
                    } else {
                        currentUrl = new URL(new URL(currentUrl), trimmedLoc).toString();
                    }
                    validateDownloadUrl(currentUrl);
                    continue;
                }
                if (code < 200 || code >= 300) {
                    throw new IOException("HTTP " + code + " downloading " + currentUrl);
                }
                long contentLength = conn.getContentLengthLong();
                if (contentLength > MAX_DOWNLOAD_BYTES) {
                    throw new IOException("Download exceeds maximum allowed size (" + MAX_DOWNLOAD_BYTES + " bytes)");
                }
                long totalRead = 0L;
                try (InputStream in = new BufferedInputStream(conn.getInputStream(), 65536);
                     OutputStream out = new BufferedOutputStream(new FileOutputStream(destFile), 65536)) {
                    byte[] buf = new byte[32768];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        totalRead += n;
                        if (totalRead > MAX_DOWNLOAD_BYTES) {
                            throw new IOException("Download exceeds maximum allowed size (" + MAX_DOWNLOAD_BYTES + " bytes)");
                        }
                        out.write(buf, 0, n);
                    }
                } catch (IOException e) {
                    destFile.delete();
                    throw e;
                }
                return;
            } finally {
                conn.disconnect();
            }
        }
        throw new IOException("Too many HTTP redirects downloading " + urlStr);
    }

    static void unzipSafely(File zipFile, File destDir) throws IOException {
        unzipSafely(zipFile, destDir, MAX_ZIP_UNCOMPRESSED_BYTES, MAX_ZIP_ENTRIES);
    }

    static void unzipSafely(File zipFile, File destDir, long maxTotalBytes, int maxEntries) throws IOException {
        if (!destDir.isDirectory() && !destDir.mkdirs()) {
            throw new IOException("Cannot create extract directory: " + destDir);
        }
        File canonDest = destDir.getCanonicalFile();
        byte[] buf = new byte[32768];
        int entryCount = 0;
        long totalBytes = 0L;
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile), 65536))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String rawName = entry.getName();
                if (rawName == null || rawName.isEmpty()) {
                    zis.closeEntry();
                    continue;
                }
                entryCount++;
                if (entryCount > maxEntries) {
                    throw new IOException("ZIP archive exceeds maximum entry count (" + maxEntries + ")");
                }
                String normalized = validateZipEntryName(rawName);
                long declaredSize = entry.getSize();
                if (declaredSize > maxTotalBytes) {
                    throw new IOException("ZIP entry exceeds maximum uncompressed size (" + maxTotalBytes + " bytes): " + rawName);
                }
                File out = new File(canonDest, normalized);
                if (!PathSafety.isInside(canonDest, out)) {
                    throw new IOException("Blocked unsafe zip entry: " + rawName);
                }
                ensureNoSymlinkBetween(canonDest, out);
                if (entry.isDirectory()) {
                    if (isSymbolicLink(out)) {
                        throw new IOException("Blocked symlink zip directory: " + rawName);
                    }
                    if (!out.isDirectory() && !out.mkdirs()) {
                        throw new IOException("Cannot create directory: " + out);
                    }
                } else {
                    if (out.getCanonicalFile().equals(canonDest)) {
                        throw new IOException("Blocked zip entry targeting extract root: " + rawName);
                    }
                    File parent = out.getParentFile();
                    if (parent != null) {
                        if (!PathSafety.isInside(canonDest, parent)) {
                            throw new IOException("Blocked unsafe zip parent: " + rawName);
                        }
                        if (!parent.isDirectory() && !parent.mkdirs()) {
                            throw new IOException("Cannot create parent directory: " + parent);
                        }
                        ensureNoSymlinkBetween(canonDest, parent);
                    }
                    if (isSymbolicLink(out)) {
                        throw new IOException("Blocked symlink zip target: " + rawName);
                    }
                    try (OutputStream os = new BufferedOutputStream(new FileOutputStream(out), 32768)) {
                        int n;
                        while ((n = zis.read(buf)) != -1) {
                            totalBytes += n;
                            if (totalBytes > maxTotalBytes) {
                                throw new IOException("ZIP archive exceeds maximum uncompressed size ("
                                        + maxTotalBytes + " bytes)");
                            }
                            os.write(buf, 0, n);
                        }
                    }
                }
                zis.closeEntry();
            }
        }
    }

    private static String validateZipEntryName(String rawName) throws IOException {
        if (rawName.indexOf('\0') >= 0) {
            throw new IOException("Blocked zip entry with NUL byte");
        }
        String norm = rawName.replace('\\', '/');
        if (norm.startsWith("/")) {
            throw new IOException("Blocked absolute zip entry: " + rawName);
        }
        String[] parts = norm.split("/");
        for (String part : parts) {
            if ("..".equals(part)) {
                throw new IOException("Blocked zip path traversal entry: " + rawName);
            }
        }
        return norm;
    }

    private static void ensureNoSymlinkBetween(File rootCanon, File target) throws IOException {
        File cur = target;
        while (cur != null && !cur.equals(rootCanon)) {
            if (isSymbolicLink(cur)) {
                throw new IOException("Blocked symlink in extraction path: " + cur);
            }
            cur = cur.getParentFile();
        }
    }

    private static File findSingleRootDir(File extractDir) {
        File[] children = extractDir.listFiles();
        if (children != null) {
            List<File> dirs = new ArrayList<>();
            for (File c : children) {
                if (c.isDirectory() && !c.getName().startsWith("__MACOSX")) {
                    dirs.add(c);
                }
            }
            if (dirs.size() == 1 && (children.length == 1 || dirs.size() == children.length)) {
                return dirs.get(0);
            }
        }
        return extractDir;
    }

    private static File findFileNamed(File dir, String targetName) {
        File[] children = dir.listFiles();
        if (children == null) {
            return null;
        }
        for (File c : children) {
            if (isSymbolicLink(c)) {
                continue;
            }
            if (c.isFile() && targetName.equals(c.getName())) {
                return c;
            }
            if (c.isDirectory()) {
                File found = findFileNamed(c, targetName);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static File createTempWorkDir(Context context, String prefix) throws IOException {
        File base = new File(context.getCacheDir(), "catalogue_tmp");
        if (!base.isDirectory() && !base.mkdirs()) {
            throw new IOException("Cannot create cache work directory");
        }
        File dir = new File(base, prefix + UUID.randomUUID().toString());
        if (!dir.mkdirs()) {
            throw new IOException("Cannot create temp dir: " + dir);
        }
        return dir;
    }

    private static void copyDirectory(File src, File dst) throws IOException {
        if (!src.isDirectory()) {
            return;
        }
        if (!dst.isDirectory() && !dst.mkdirs()) {
            throw new IOException("Cannot create directory: " + dst);
        }
        File[] children = src.listFiles();
        if (children == null) {
            return;
        }
        for (File c : children) {
            if (isSymbolicLink(c)) {
                continue;
            }
            String name = c.getName();
            if (".git".equals(name)) {
                continue;
            }
            File destChild = new File(dst, name);
            if (c.isDirectory()) {
                copyDirectory(c, destChild);
            } else if (c.isFile()) {
                copyFile(c, destChild);
            }
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Cannot create parent dir for " + dst);
        }
        byte[] buf = new byte[32768];
        try (InputStream in = new FileInputStream(src);
             OutputStream out = new FileOutputStream(dst)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        }
    }

    static boolean isSymbolicLink(File f) {
        if (f == null) {
            return false;
        }
        // 1. Android API 21+ (including API 24-25 where java.nio.file is absent): native lstat(2)
        try {
            android.system.StructStat st = android.system.Os.lstat(f.getPath());
            if (st != null) {
                return android.system.OsConstants.S_ISLNK(st.st_mode);
            }
        } catch (android.system.ErrnoException e) {
            return false;
        } catch (Throwable ignored) {
            // Pure-JVM unit tests using tools/android.jar stubs throw RuntimeException("Stub!")
        }
        // 2. Pure JVM / Android API 26+: java.nio.file.Files.isSymbolicLink (reflection keeps API 24-25 safe)
        try {
            Class<?> filesClass = Class.forName("java.nio.file.Files");
            Class<?> pathClass = Class.forName("java.nio.file.Path");
            Object path = File.class.getMethod("toPath").invoke(f);
            Object res = filesClass.getMethod("isSymbolicLink", pathClass).invoke(null, path);
            if (res instanceof Boolean) {
                return ((Boolean) res).booleanValue();
            }
        } catch (Throwable ignored) {
        }
        // 3. Conservative canonical-parent fallback
        try {
            File parent = f.getParentFile();
            File fileInCanonDir = parent != null
                    ? new File(parent.getCanonicalFile(), f.getName())
                    : f.getAbsoluteFile();
            return !fileInCanonDir.getCanonicalFile().equals(fileInCanonDir.getAbsoluteFile());
        } catch (IOException e) {
            return true;
        }
    }

    static void deleteRecursive(File f) {
        if (f == null) {
            return;
        }
        if (isSymbolicLink(f)) {
            // Unlink the symlink itself without recursing into its target directory.
            f.delete();
            return;
        }
        if (!f.exists()) {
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
}
