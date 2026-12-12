package com.agy.plugins;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Pure-JVM unit tests for {@link CatalogueManager} security hardening (#27):
 * pinned RTK release + SHA-256 verification, HTTPS allowlisted catalogue URL validation,
 * bounded zip-bomb & traversal extraction, symlink-safe recursive delete, and
 * deadlock-free process output draining.
 */
public final class CatalogueManagerTest {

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
                    return Files.createTempDirectory(p, "agy-catalogue-test-");
                }
            }
        }
        Path fallback = Paths.get(System.getProperty("user.dir", "."), ".tmp-test");
        Files.createDirectories(fallback);
        return Files.createTempDirectory(fallback, "agy-catalogue-test-");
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

    private static void testPinnedRtkReleaseAndSha256() throws Exception {
        assertFalse("RTK URL does not use floating releases/latest",
                CatalogueManager.RTK_RELEASE_TAR_GZ.contains("/releases/latest/"));
        assertTrue("RTK URL contains pinned version",
                CatalogueManager.RTK_RELEASE_TAR_GZ.contains("/releases/download/" + CatalogueManager.RTK_VERSION + "/"));
        assertTrue("RTK SHA-256 is 64-char lowercase hex",
                CatalogueManager.RTK_RELEASE_SHA256.matches("^[0-9a-f]{64}$"));
        // Verify pinned URL itself passes download allowlist
        CatalogueManager.validateDownloadUrl(CatalogueManager.RTK_RELEASE_TAR_GZ);
        passed++;

        Path root = createTempRoot();
        try {
            File sample = root.resolve("sample.tar.gz").toFile();
            byte[] payload = "rtk-test-payload".getBytes(StandardCharsets.UTF_8);
            Files.write(sample.toPath(), payload);
            String expectedSha = com.agy.util.Sha256.of(sample);

            // Matching digest passes
            CatalogueManager.verifyFileSha256(sample, expectedSha, "RTK test");
            assertTrue("verified file kept on match", sample.isFile());

            // Mismatched digest fails closed and deletes tampered file
            boolean threw = false;
            try {
                CatalogueManager.verifyFileSha256(sample,
                        "0000000000000000000000000000000000000000000000000000000000000000", "RTK test");
            } catch (IOException expected) {
                threw = true;
                assertTrue("mismatch mentions SHA-256", expected.getMessage().contains("SHA-256"));
            }
            assertTrue("mismatched digest throws IOException", threw);
            assertFalse("tampered file deleted on mismatch", sample.exists());

            // Invalid expected checksum fails closed
            Files.write(sample.toPath(), payload);
            boolean threwInvalid = false;
            try {
                CatalogueManager.verifyFileSha256(sample, "not-a-sha", "RTK test");
            } catch (IOException expected) {
                threwInvalid = true;
            }
            assertTrue("invalid expected checksum rejected", threwInvalid);
        } finally {
            deleteTree(root);
        }
    }

    private static void testDownloadUrlValidation() throws Exception {
        // Valid GitHub repo URLs & trusted HTTPS zip hosts
        assertEq("resolve .git URL",
                "https://github.com/rtk-ai/rtk/archive/HEAD.zip",
                CatalogueManager.resolveGitHubArchiveUrl("https://github.com/rtk-ai/rtk.git"));
        assertEq("resolve ssh URL",
                "https://github.com/obra/superpowers/archive/HEAD.zip",
                CatalogueManager.resolveGitHubArchiveUrl("git@github.com:obra/superpowers.git"));
        assertEq("resolve http github upgraded to https",
                "https://github.com/pbakaus/impeccable/archive/HEAD.zip",
                CatalogueManager.resolveGitHubArchiveUrl("http://github.com/pbakaus/impeccable"));

        String[] allowedZipUrls = {
                "https://github.com/rtk-ai/rtk/archive/HEAD.zip",
                "https://codeload.github.com/rtk-ai/rtk/zip/refs/heads/main.zip",
                "https://raw.githubusercontent.com/org/repo/main/plugin.zip",
                "https://objects.githubusercontent.com/github-production-release-asset/1/asset.zip",
                "https://release-assets.githubusercontent.com/github-production-release-asset/1/asset.zip"
        };
        for (String ok : allowedZipUrls) {
            assertEq("allow trusted zip URL " + ok, ok, CatalogueManager.resolveGitHubArchiveUrl(ok));
        }

        // Rejected unsafe URLs
        String[] rejectedUrls = {
                "",
                "   ",
                "http://github.com/org/repo/archive/HEAD.zip",
                "http://127.0.0.1:45160/evil.zip",
                "file:///etc/passwd#.zip",
                "ftp://github.com/org/repo/a.zip",
                "https://evil.example.com/plugin.zip",
                "https://github.com.evil.com/org/repo/a.zip",
                "https://user:pass@github.com/org/repo/a.zip",
                "https://github.com:8443/org/repo/a.zip",
                "https://github.com/org/repo/../../secret.zip",
                "https://github.com/org/repo/%2e%2e/secret.zip",
                "https://github.com/org/repo/%2e%2E/secret.zip",
                "https://github.com/org/repo/%2E%2e/secret.zip",
                "https://github.com/org/repo/.%2e/secret.zip",
                "https://github.com/org/repo/%2e./secret.zip",
                "https://github.com/org/repo/%5csecret.zip",
                "https://github.com/org/repo/%5Csecret.zip",
                "https://github.com/../etc/passwd",
                "https://github.com/org/repo\n.zip"
        };
        for (String bad : rejectedUrls) {
            boolean threw = false;
            try {
                CatalogueManager.resolveGitHubArchiveUrl(bad);
            } catch (IOException expected) {
                threw = true;
            }
            assertTrue("reject unsafe catalogue URL <" + bad + ">", threw);
        }
    }

    private static File writeZip(Path path, String[][] entries) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(path.toFile()))) {
            for (String[] kv : entries) {
                zos.putNextEntry(new ZipEntry(kv[0]));
                if (!kv[0].endsWith("/")) {
                    zos.write(kv[1].getBytes(StandardCharsets.UTF_8));
                }
                zos.closeEntry();
            }
        }
        return path.toFile();
    }

    private static void testUnzipBoundsAndTraversalProtection() throws Exception {
        Path root = createTempRoot();
        try {
            // 1. Valid archive succeeds
            File okZip = writeZip(root.resolve("ok.zip"), new String[][]{
                    {"repo-main/", ""},
                    {"repo-main/SKILL.md", "# Test Skill\n"}
            });
            File okOut = root.resolve("ok-out").toFile();
            CatalogueManager.unzipSafely(okZip, okOut, 1024 * 1024, 32);
            assertTrue("valid zip extracted", new File(okOut, "repo-main/SKILL.md").isFile());

            // 2. Zip-bomb exceeding max uncompressed bytes is rejected
            byte[] zeros = new byte[4096];
            File bombZip = root.resolve("bomb-size.zip").toFile();
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(bombZip))) {
                zos.putNextEntry(new ZipEntry("repo-main/big.bin"));
                for (int i = 0; i < 4; i++) {
                    zos.write(zeros); // 16 KiB uncompressed
                }
                zos.closeEntry();
            }
            boolean threwSize = false;
            try {
                CatalogueManager.unzipSafely(bombZip, root.resolve("bomb-size-out").toFile(), 8192, 32);
            } catch (IOException expected) {
                threwSize = true;
                assertTrue("size cap message mentions uncompressed size",
                        expected.getMessage().contains("uncompressed size"));
            }
            assertTrue("zip-bomb exceeding byte cap rejected", threwSize);

            // 3. Zip exceeding max entry count is rejected
            File manyZip = root.resolve("many.zip").toFile();
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(manyZip))) {
                for (int i = 0; i < 12; i++) {
                    zos.putNextEntry(new ZipEntry("repo-main/f" + i + ".txt"));
                    zos.write("x".getBytes(StandardCharsets.UTF_8));
                    zos.closeEntry();
                }
            }
            boolean threwCount = false;
            try {
                CatalogueManager.unzipSafely(manyZip, root.resolve("many-out").toFile(), 1024 * 1024, 10);
            } catch (IOException expected) {
                threwCount = true;
                assertTrue("entry cap message mentions entry count",
                        expected.getMessage().contains("entry count"));
            }
            assertTrue("zip exceeding entry cap rejected", threwCount);

            // 4. Zip slip ../ and backslash traversal rejected
            String[] badNames = {"../escape.txt", "a/../../escape.txt", "..\\escape.txt", "/etc/evil.txt"};
            for (int i = 0; i < badNames.length; i++) {
                File badZip = writeZip(root.resolve("bad-" + i + ".zip"), new String[][]{
                        {badNames[i], "pwned"}
                });
                boolean threwTraversal = false;
                try {
                    CatalogueManager.unzipSafely(badZip, root.resolve("bad-out-" + i).toFile(), 1024 * 1024, 32);
                } catch (IOException expected) {
                    threwTraversal = true;
                }
                assertTrue("zip traversal rejected: " + badNames[i], threwTraversal);
            }

            // 5. Pre-existing symlink inside extract dir pointing outside is blocked
            Path outside = root.resolve("outside-target");
            Files.createDirectories(outside);
            Path symExtract = root.resolve("sym-extract");
            Files.createDirectories(symExtract);
            Files.createSymbolicLink(symExtract.resolve("sub"), outside);
            File symZip = writeZip(root.resolve("sym.zip"), new String[][]{
                    {"sub/pwn.txt", "escape"}
            });
            boolean threwSym = false;
            try {
                CatalogueManager.unzipSafely(symZip, symExtract.toFile(), 1024 * 1024, 32);
            } catch (IOException expected) {
                threwSym = true;
            }
            assertTrue("symlink escape during unzip rejected", threwSym);
            assertFalse("outside dir untouched on symlink escape", Files.exists(outside.resolve("pwn.txt")));
        } finally {
            deleteTree(root);
        }
    }

    private static void testDeleteRecursiveIsSymlinkSafe() throws Exception {
        Path root = createTempRoot();
        try {
            Path outside = root.resolve("outside-keep");
            Files.createDirectories(outside);
            Path sentinel = outside.resolve("keep.txt");
            Files.write(sentinel, "safe".getBytes(StandardCharsets.UTF_8));

            Path pluginDir = root.resolve("plugin-to-delete");
            Files.createDirectories(pluginDir);
            Files.write(pluginDir.resolve("a.txt"), "delete-me".getBytes(StandardCharsets.UTF_8));
            Path dirLink = pluginDir.resolve("link-to-outside");
            Files.createSymbolicLink(dirLink, outside);
            Path danglingLink = pluginDir.resolve("dangling");
            Files.createSymbolicLink(danglingLink, root.resolve("missing-target"));

            CatalogueManager.deleteRecursive(pluginDir.toFile());

            assertFalse("plugin dir deleted", Files.exists(pluginDir, LinkOption.NOFOLLOW_LINKS));
            assertFalse("symlink unlinked", Files.exists(dirLink, LinkOption.NOFOLLOW_LINKS));
            assertFalse("dangling symlink unlinked", Files.exists(danglingLink, LinkOption.NOFOLLOW_LINKS));
            assertTrue("outside dir preserved", Files.isDirectory(outside));
            assertTrue("outside sentinel preserved", Files.isRegularFile(sentinel));
        } finally {
            deleteTree(root);
        }
    }

    private static void testRunBoundedWithDrainPrevents64kDeadlock() throws Exception {
        String sh = new File("/system/bin/sh").canExecute() ? "/system/bin/sh" : "/bin/sh";
        // Emit > 128 KiB across stdout and stderr (2x Linux 64 KiB pipe buffer)
        String script = "i=0; line='0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef'; "
                + "while [ $i -lt 1200 ]; do echo \"$line\"; echo \"$line\" >&2; i=$((i+1)); done";
        ProcessBuilder pb = new ProcessBuilder(sh, "-c", script);
        long start = System.currentTimeMillis();
        boolean finished = CatalogueManager.runBoundedWithDrain(pb, 8000L, "TestRtkDrain");
        long elapsed = System.currentTimeMillis() - start;
        assertTrue("process writing >128KiB stdout+stderr finished without pipe deadlock", finished);
        assertTrue("completed well before timeout (elapsed=" + elapsed + "ms)", elapsed < 7500L);
    }

    private static void testYamlMultilineFrontmatterAndTags() {
        // 1. Folded multiline description: >- with trailing keys & body
        String foldedMd = "\uFEFF---\n"
                + "name: firebase-firestore\n"
                + "description: >-\n"
                + "  Design Firestore collections, indexes, and\n"
                + "  security rules for scalable mobile apps.\n"
                + "disable-slash-command: true\n"
                + "category: Data & Databases\n"
                + "tags: [firestore, \"nosql\", 'firebase']\n"
                + "keywords: database, schema\n"
                + "---\n"
                + "\n"
                + "# Body\n"
                + "description: should-not-overwrite\n";
        CatalogueManager.SkillFrontmatter fm1 = CatalogueManager.parseSkillFrontmatter(foldedMd);
        assertEq("folded name", "firebase-firestore", fm1.name);
        assertEq("folded description",
                "Design Firestore collections, indexes, and security rules for scalable mobile apps.",
                fm1.description);
        assertEq("explicit category", "Data & Databases", fm1.category);
        assertEq("merged tags+keywords count", 5, fm1.tags.size());
        assertEq("tag 0", "firestore", fm1.tags.get(0));
        assertEq("tag 1", "nosql", fm1.tags.get(1));
        assertEq("tag 4", "schema", fm1.tags.get(4));

        // 2. Literal multiline description: | preserving line breaks + block sequence tags
        String literalMd = "---\n"
                + "name: audit-context-building\n"
                + "description: |\n"
                + "  Line one of literal description.\n"
                + "  Line two with details.\n"
                + "tags:\n"
                + "  - security\n"
                + "  - \"audit\"\n"
                + "  - owasp\n"
                + "---\n";
        CatalogueManager.SkillFrontmatter fm2 = CatalogueManager.parseSkillFrontmatter(literalMd);
        assertEq("literal name", "audit-context-building", fm2.name);
        assertEq("literal description",
                "Line one of literal description.\nLine two with details.",
                fm2.description);
        assertEq("block sequence tags", Arrays.asList("security", "audit", "owasp"), fm2.tags);

        // 3. Plain multiline continuation + nested metadata category & tags
        String plainContMd = "---\n"
                + "name: cloudflare-workers\n"
                + "description: Build edge workers\n"
                + "  with durable objects.\n"
                + "metadata:\n"
                + "  category: cloud\n"
                + "  tags:\n"
                + "    - workers\n"
                + "    - serverless\n"
                + "---\n";
        CatalogueManager.SkillFrontmatter fm3 = CatalogueManager.parseSkillFrontmatter(plainContMd);
        assertEq("plain continuation description",
                "Build edge workers with durable objects.",
                fm3.description);
        assertEq("nested metadata category", "cloud", fm3.category);
        assertEq("nested metadata tags", Arrays.asList("workers", "serverless"), fm3.tags);

        // 4. Folded multi-paragraph with blank line
        String multiParaMd = "---\n"
                + "name: demo\n"
                + "description: >\n"
                + "  Para one line one\n"
                + "  para one line two.\n"
                + "\n"
                + "  Para two.\n"
                + "---\n";
        CatalogueManager.SkillFrontmatter fm4 = CatalogueManager.parseSkillFrontmatter(multiParaMd);
        assertEq("multi-paragraph folded",
                "Para one line one para one line two.\nPara two.",
                fm4.description);

        // 5. Missing frontmatter returns empty safely
        CatalogueManager.SkillFrontmatter fm5 = CatalogueManager.parseSkillFrontmatter("# Just markdown\n");
        assertEq("no frontmatter name empty", "", fm5.name);
        assertEq("no frontmatter desc empty", "", fm5.description);
    }

    private static void testDetectCategoryAllCanonicalAndEdgeCases() {
        // Explicit aliases normalize to exact canonical names
        assertEq("alias ui & visual", "UI & Design",
                CatalogueManager.detectCategory("UI & Visual", "x", null, null, null, null, null, null, null, null, null));
        assertEq("alias accessibility", "UI & Design",
                CatalogueManager.detectCategory("accessibility", "x", null, null, null, null, null, null, null, null, null));
        assertEq("alias quality & filter", "Quality & Review",
                CatalogueManager.detectCategory("Quality & Filter", "x", null, null, null, null, null, null, null, null, null));
        assertEq("alias development", "Developer Tools",
                CatalogueManager.detectCategory("development", "x", null, null, null, null, null, null, null, null, null));
        assertEq("alias engineering", "Developer Tools",
                CatalogueManager.detectCategory("Engineering", "x", null, null, null, null, null, null, null, null, null));
        assertEq("alias data", "Data & Databases",
                CatalogueManager.detectCategory("data", "x", null, null, null, null, null, null, null, null, null));
        assertEq("alias performance", "Optimization",
                CatalogueManager.detectCategory("performance", "x", null, null, null, null, null, null, null, null, null));
        assertEq("alias testing", "Testing & QA",
                CatalogueManager.detectCategory("testing", "x", null, null, null, null, null, null, null, null, null));
        assertEq("alias system guide", "System",
                CatalogueManager.detectCategory("System Guide", "x", null, null, null, null, null, null, null, null, null));
        assertEq("alias copywriting", "Documentation",
                CatalogueManager.detectCategory("copywriting", "x", null, null, null, null, null, null, null, null, null));

        // Generic placeholders are ignored and fall through to keyword scoring
        String[] generics = {
                "", "custom", "installed", "plugin", "skill", "Plugin Skill",
                "built-in", "builtin", "other", "misc", "default", "uncategorized"
        };
        for (String g : generics) {
            assertEq("generic placeholder ignored: " + g, "Security",
                    CatalogueManager.detectCategory(g, "semgrep-audit", null, null, null,
                            null, null, null, null, null, null));
        }

        // Custom non-generic category is title-cased and truncated to max 28 chars
        assertEq("custom title-cased", "Robotics & Hardware",
                CatalogueManager.detectCategory("robotics & hardware", "x", null, null, null, null, null, null, null, null, null));
        assertEq("custom uppercase acronym preserved", "Robotics & IOT",
                CatalogueManager.detectCategory("robotics & IOT", "x", null, null, null, null, null, null, null, null, null));
        String longCat = CatalogueManager.detectCategory(
                "very long custom category label exceeding limit", "x",
                null, null, null, null, null, null, null, null, null);
        assertTrue("custom category max 28 chars", longCat.length() <= 28 && !longCat.isEmpty());

        // All 15 canonical categories via deterministic keyword scoring
        assertEq("cat Security", "Security",
                CatalogueManager.detectCategory(null, "better-auth-best-practices", null, null, null,
                        null, null, null, null, null, "OWASP hardening"));
        assertEq("cat Testing & QA", "Testing & QA",
                CatalogueManager.detectCategory(null, "sentry-find-bugs", null, null, null,
                        null, null, null, null, null, "Playwright e2e tests"));
        assertEq("cat Data & Databases", "Data & Databases",
                CatalogueManager.detectCategory(null, "postgres", null, null, null,
                        "npx", Arrays.asList("-y", "@modelcontextprotocol/server-postgres"), null, null, null, null));
        assertEq("cat Cloud & DevOps", "Cloud & DevOps",
                CatalogueManager.detectCategory(null, "vercel-deploy", null, null, null,
                        null, null, "https://mcp.vercel.com", null, null, null));
        assertEq("cat UI & Design", "UI & Design",
                CatalogueManager.detectCategory(null, "generative_ui", null, null, null,
                        null, null, null, null, null, "Interactive frontend components"));
        assertEq("cat Web & Search", "Web & Search",
                CatalogueManager.detectCategory(null, "brave-search", null, null, null,
                        "npx", Arrays.asList("-y", "@modelcontextprotocol/server-brave-search"), null, null, null, null));
        assertEq("cat Documentation", "Documentation",
                CatalogueManager.detectCategory(null, "context7", null, null, null,
                        null, null, "https://mcp.context7.com/mcp", null, null, "Up-to-date library docs"));
        assertEq("cat Quality & Review", "Quality & Review",
                CatalogueManager.detectCategory(null, "eslint", null, null, null,
                        "npx", Arrays.asList("-y", "@eslint/mcp"), null, null, null, "Linting and hygiene"));
        assertEq("cat Optimization", "Optimization",
                CatalogueManager.detectCategory(null, "context-mode", null, null, null,
                        null, null, null, null, null, "Reduce token usage and latency"));
        assertEq("cat Architecture", "Architecture",
                CatalogueManager.detectCategory(null, "architect-review", null, null, null,
                        null, null, null, null, null, "Microservices API design and GraphQL patterns"));
        assertEq("cat Files & Local", "Files & Local",
                CatalogueManager.detectCategory(null, "filesystem", null, null, null,
                        "npx", Arrays.asList("-y", "@modelcontextprotocol/server-filesystem", "/storage"), null, null, null, null));
        assertEq("cat Productivity", "Productivity",
                CatalogueManager.detectCategory(null, "notion", null, null, null,
                        null, null, "https://mcp.notion.com/mcp", null, null, "Tasks and notes"));
        assertEq("cat AI & Agents", "AI & Agents",
                CatalogueManager.detectCategory(null, "sequential-thinking", null, null, null,
                        "npx", Arrays.asList("-y", "@modelcontextprotocol/server-sequential-thinking"), null, null, null, null));
        assertEq("cat Developer Tools", "Developer Tools",
                CatalogueManager.detectCategory(null, "repomix", null, null, null,
                        "npx", Arrays.asList("-y", "repomix", "--mcp"), null, null, null, "Pack repository code"));
        assertEq("cat System", "System",
                CatalogueManager.detectCategory(null, "agy-customizations", null, null, null,
                        null, null, null, null, null, "Antigravity runtime settings"));
        assertEq("fallback General", "General",
                CatalogueManager.detectCategory(null, "xyzzy-quux", "Xyzzy", null, null,
                        null, null, null, null, null, "Completely unrelated novelty item"));

        // Weight test: tier-3 id/tags (weight 3) beats tier-1 description (weight 1)
        assertEq("weight tier 3 beats tier 1", "Developer Tools",
                CatalogueManager.detectCategory(null, "git-helper", null, null, Collections.singletonList("commit"),
                        null, null, null, null, null, "security audit"));

        // Priority tie-breaking test: equal score (3 vs 3) picks Security (#1) over System (#15)
        assertEq("priority tie-break Security over System", "Security",
                CatalogueManager.detectCategory(null, "security-daemon", null, null, null,
                        null, null, null, null, null, null));
    }

    private static void testListInstalledJsonCategoriesTagsAndSecretRedaction() throws Exception {
        Path root = createTempRoot();
        try {
            File filesDir = root.toFile();

            // 1. Plugin with explicit alias category + tags + keywords
            File p1 = new File(filesDir, ".gemini/config/plugins/my-ui-kit");
            assertTrue("mkdir p1", p1.mkdirs());
            Files.write(new File(p1, "plugin.json").toPath(),
                    ("{\"name\":\"my-ui-kit\",\"displayName\":\"My UI Kit\",\"version\":\"1.2.0\","
                            + "\"description\":\"Design system\",\"category\":\"UI & Visual\","
                            + "\"tags\":[\"tailwind\"],\"keywords\":[\"components\",\"Tailwind\"]}")
                            .getBytes(StandardCharsets.UTF_8));

            // 2. Plugin with .claude-plugin/plugin.json and generic category -> auto-detected
            File p2 = new File(filesDir, ".gemini/config/plugins/sentry-skills/.claude-plugin");
            assertTrue("mkdir p2", p2.mkdirs());
            Files.write(new File(p2, "plugin.json").toPath(),
                    ("{\"name\":\"sentry-skills\",\"description\":\"Find bugs and monitor crashes\","
                            + "\"category\":\"custom\"}").getBytes(StandardCharsets.UTF_8));

            // 3. User skill with multiline YAML >- and block tags
            File s1 = new File(filesDir, ".gemini/config/skills/neon-postgres");
            assertTrue("mkdir s1", s1.mkdirs());
            Files.write(new File(s1, "SKILL.md").toPath(),
                    ("---\nname: neon-postgres\ndescription: >-\n  Serverless Postgres best practices\n"
                            + "  for migrations and pooling.\ntags:\n  - postgres\n  - neon\n---\n# Neon\n")
                            .getBytes(StandardCharsets.UTF_8));

            // 4. Builtin skill with literal | description
            File b1 = new File(filesDir, ".gemini/antigravity-app/builtin/skills/agy-customizations");
            assertTrue("mkdir b1", b1.mkdirs());
            Files.write(new File(b1, "SKILL.md").toPath(),
                    ("---\nname: agy-customizations\ndescription: |\n  Guide to Antigravity settings\n"
                            + "  and runtime customizations.\n---\n").getBytes(StandardCharsets.UTF_8));

            // 5. mcp_config.json with secrets in env, headers, inline args, db URI, and query params
            File mcpFile = McpConfigManager.getMcpConfigFile(filesDir);
            assertTrue("mcp parent exists", mcpFile.getParentFile().isDirectory() || mcpFile.getParentFile().mkdirs());
            String secretEnv = "ghp_SUPER_SECRET_ENV_TOKEN_999";
            String secretHeader = "Bearer sk_SUPER_SECRET_HEADER_888";
            String secretFlagVal = "tok_INLINE_FLAG_SECRET_777";
            String secretSplitVal = "pwd_SPLIT_ARG_SECRET_666";
            String secretPgPass = "pg_DB_PASS_555";
            String secretQueryVal = "qkey_QUERY_SECRET_444";
            String secretUserPass = "alice:url_PASS_333";

            String rawMcpJson = "{\n"
                    + "  \"mcpServers\": {\n"
                    + "    \"postgres\": {\n"
                    + "      \"command\": \"npx\",\n"
                    + "      \"args\": [\n"
                    + "        \"-y\",\n"
                    + "        \"@modelcontextprotocol/server-postgres\",\n"
                    + "        \"postgresql://admin:" + secretPgPass + "@db.internal:5432/prod\",\n"
                    + "        \"--api-key=" + secretFlagVal + "\",\n"
                    + "        \"--password\",\n"
                    + "        \"" + secretSplitVal + "\"\n"
                    + "      ],\n"
                    + "      \"env\": {\n"
                    + "        \"GITHUB_PERSONAL_ACCESS_TOKEN\": \"" + secretEnv + "\",\n"
                    + "        \"EMPTY_VAR\": \"\"\n"
                    + "      },\n"
                    + "      \"disabled\": false,\n"
                    + "      \"disabledTools\": [\"drop_table\"]\n"
                    + "    },\n"
                    + "    \"context7\": {\n"
                    + "      \"serverUrl\": \"https://" + secretUserPass + "@mcp.context7.com/mcp?mode=fast&api_key=" + secretQueryVal + "\",\n"
                    + "      \"headers\": {\n"
                    + "        \"Authorization\": \"" + secretHeader + "\",\n"
                    + "        \"X-Custom\": \"nonempty\"\n"
                    + "      }\n"
                    + "    }\n"
                    + "  }\n"
                    + "}\n";
            Files.write(mcpFile.toPath(), rawMcpJson.getBytes(StandardCharsets.UTF_8));

            String listedRaw = CatalogueManager.listInstalledJson(filesDir);

            // Strict secret safety: NONE of the raw secrets may appear anywhere in output JSON
            assertFalse("env secret redacted", listedRaw.contains(secretEnv));
            assertFalse("header secret redacted", listedRaw.contains(secretHeader));
            assertFalse("inline flag secret redacted", listedRaw.contains(secretFlagVal));
            assertFalse("split arg secret redacted", listedRaw.contains(secretSplitVal));
            assertFalse("postgres password redacted", listedRaw.contains(secretPgPass));
            assertFalse("query key secret redacted", listedRaw.contains(secretQueryVal));
            assertFalse("url userinfo secret redacted", listedRaw.contains(secretUserPass));

            JSONObject listed = new JSONObject(listedRaw);
            assertTrue("listInstalledJson ok", listed.getBoolean("ok"));

            // Check plugins have category + tags
            JSONArray pDetails = listed.getJSONArray("pluginDetails");
            assertEq("pluginDetails length", 2, pDetails.length());
            JSONObject uiPlugin = pDetails.getJSONObject(0);
            assertEq("p1 id", "my-ui-kit", uiPlugin.getString("id"));
            assertEq("p1 category normalized", "UI & Design", uiPlugin.getString("category"));
            assertEq("p1 tags deduped", 2, uiPlugin.getJSONArray("tags").length());
            JSONObject sentryPlugin = pDetails.getJSONObject(1);
            assertEq("p2 auto-detected category", "Testing & QA", sentryPlugin.getString("category"));

            // Check skills have fixed multiline descriptions, category, and tags
            JSONArray sDetails = listed.getJSONArray("skillDetails");
            assertEq("skillDetails length", 2, sDetails.length());
            JSONObject neonSkill = sDetails.getJSONObject(0);
            assertEq("s1 multiline desc",
                    "Serverless Postgres best practices for migrations and pooling.",
                    neonSkill.getString("description"));
            assertEq("s1 category", "Data & Databases", neonSkill.getString("category"));
            assertEq("s1 tags length", 2, neonSkill.getJSONArray("tags").length());
            JSONObject builtinSkill = sDetails.getJSONObject(1);
            assertTrue("b1 isBuiltin", builtinSkill.getBoolean("isBuiltin"));
            assertEq("b1 literal desc",
                    "Guide to Antigravity settings\nand runtime customizations.",
                    builtinSkill.getString("description"));
            assertEq("b1 category", "System", builtinSkill.getString("category"));

            // Check sorted mcpServers and redacted mcpDetails
            JSONArray mcpIds = listed.getJSONArray("mcpServers");
            assertEq("mcpServers count", 2, mcpIds.length());
            assertEq("mcpServers[0] sorted", "context7", mcpIds.getString(0));
            assertEq("mcpServers[1] sorted", "postgres", mcpIds.getString(1));

            JSONArray mcpDetails = listed.getJSONArray("mcpDetails");
            JSONObject c7 = mcpDetails.getJSONObject(0);
            assertEq("c7 transport", "remote", c7.getString("transport"));
            assertEq("c7 redacted serverUrl",
                    "https://<redacted>@mcp.context7.com/mcp?mode=fast&api_key=<redacted>",
                    c7.getString("serverUrl"));
            assertFalse("c7 has no raw headers object", c7.has("headers"));
            assertEq("c7 headerKeys count", 2, c7.getJSONArray("headerKeys").length());
            assertEq("c7 headerKeys[0]", "Authorization", c7.getJSONArray("headerKeys").getString(0));
            assertEq("c7 headerConfiguredCount", 2, c7.getInt("headerConfiguredCount"));
            assertEq("c7 category", "Documentation", c7.getString("category"));
            assertTrue("c7 has tags array", c7.has("tags"));

            JSONObject pg = mcpDetails.getJSONObject(1);
            assertEq("pg transport", "stdio", pg.getString("transport"));
            assertFalse("pg has no raw env object", pg.has("env"));
            assertEq("pg envKeys count", 2, pg.getJSONArray("envKeys").length());
            assertEq("pg envConfiguredCount (only non-empty)", 1, pg.getInt("envConfiguredCount"));
            assertEq("pg disabledTools[0]", "drop_table", pg.getJSONArray("disabledTools").getString(0));
            JSONArray pgArgs = pg.getJSONArray("args");
            assertEq("pg arg[0] untouched", "-y", pgArgs.getString(0));
            assertEq("pg arg[1] untouched", "@modelcontextprotocol/server-postgres", pgArgs.getString(1));
            assertEq("pg arg[2] db URI redacted", "postgresql://<redacted>", pgArgs.getString(2));
            assertEq("pg arg[3] inline flag redacted", "--api-key=<redacted>", pgArgs.getString(3));
            assertEq("pg arg[4] flag kept", "--password", pgArgs.getString(4));
            assertEq("pg arg[5] split secret redacted", "<redacted>", pgArgs.getString(5));
            assertEq("pg category", "Data & Databases", pg.getString("category"));
        } finally {
            deleteTree(root);
        }
    }

    private static void testMcpInstallUpdateToggleUninstallAndPreservation() throws Exception {
        Path root = createTempRoot();
        try {
            File filesDir = root.toFile();
            File mcpFile = McpConfigManager.getMcpConfigFile(filesDir);
            assertTrue("mkdir config dir", mcpFile.getParentFile().mkdirs());

            // Pre-populate mcp_config.json with top-level extra key + existing server with unknown fields
            String seed = "{\n"
                    + "  \"customTopLevel\": {\"version\": 7},\n"
                    + "  \"mcpServers\": {\n"
                    + "    \"keep-me\": {\n"
                    + "      \"serverUrl\": \"https://mcp.exa.ai/mcp\"\n"
                    + "    },\n"
                    + "    \"github\": {\n"
                    + "      \"command\": \"npx\",\n"
                    + "      \"args\": [\"-y\", \"@modelcontextprotocol/server-github\"],\n"
                    + "      \"env\": {\"GITHUB_PERSONAL_ACCESS_TOKEN\": \"ghp_initial_secret\"},\n"
                    + "      \"cwd\": \"/data/work\",\n"
                    + "      \"disabled\": true,\n"
                    + "      \"disabledTools\": [\"delete_repo\"],\n"
                    + "      \"enabledTools\": [\"list_issues\"],\n"
                    + "      \"toolConfig\": {\"timeout\": 30},\n"
                    + "      \"oauth\": {\"clientId\": \"cid-1\"},\n"
                    + "      \"extraUnknown\": \"must-survive\"\n"
                    + "    }\n"
                    + "  }\n"
                    + "}\n";
            Files.write(mcpFile.toPath(), seed.getBytes(StandardCharsets.UTF_8));

            // 1. Reconfigure github with __AGY_KEEP_EXISTING__ env -> preserves secret + all extra fields
            JSONObject updateGithub = new JSONObject();
            updateGithub.put("kind", "mcp");
            updateGithub.put("mcpAction", "install");
            updateGithub.put("id", "github");
            updateGithub.put("transport", "stdio");
            updateGithub.put("command", "npx");
            updateGithub.put("args", new JSONArray(Arrays.asList("-y", "@modelcontextprotocol/server-github")));
            JSONObject keepEnv = new JSONObject();
            keepEnv.put("GITHUB_PERSONAL_ACCESS_TOKEN", McpConfigManager.KEEP_EXISTING_SENTINEL);
            keepEnv.put("NEW_EMPTY_IGNORED", "");
            updateGithub.put("env", keepEnv);

            String resp1Raw = McpConfigManager.handleMcpRequest(filesDir, updateGithub);
            assertFalse("install response leaks no secret", resp1Raw.contains("ghp_initial_secret"));
            JSONObject resp1 = new JSONObject(resp1Raw);
            assertTrue("resp1 ok", resp1.getBoolean("ok"));
            assertTrue("resp1 sync", resp1.getBoolean("sync"));
            assertEq("resp1 kind", "mcp", resp1.getString("kind"));
            assertEq("resp1 action", "install", resp1.getString("action"));
            assertEq("resp1 id", "github", resp1.getString("id"));
            assertTrue("resp1 preserves disabled=true when omitted",
                    resp1.getJSONObject("mcp").getBoolean("disabled"));

            // Verify POSIX 0600 permissions and no leftover .tmp files
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(mcpFile.toPath());
            assertEq("mcp_config.json mode is strictly 0600 (2 perms)", 2, perms.size());
            assertTrue("owner read", perms.contains(PosixFilePermission.OWNER_READ));
            assertTrue("owner write", perms.contains(PosixFilePermission.OWNER_WRITE));
            for (String fn : mcpFile.getParentFile().list()) {
                assertFalse("no leftover temp file: " + fn, fn.endsWith(".tmp"));
            }

            // Inspect raw disk JSON to verify secret + extra fields + top-level + other server preserved
            JSONObject disk1 = new JSONObject(new String(Files.readAllBytes(mcpFile.toPath()), StandardCharsets.UTF_8));
            assertEq("top-level customTopLevel preserved", 7,
                    disk1.getJSONObject("customTopLevel").getInt("version"));
            assertTrue("other server keep-me preserved",
                    disk1.getJSONObject("mcpServers").has("keep-me"));
            JSONObject ghDisk = disk1.getJSONObject("mcpServers").getJSONObject("github");
            assertEq("existing env secret preserved", "ghp_initial_secret",
                    ghDisk.getJSONObject("env").getString("GITHUB_PERSONAL_ACCESS_TOKEN"));
            assertFalse("empty new env key not persisted",
                    ghDisk.getJSONObject("env").has("NEW_EMPTY_IGNORED"));
            assertEq("cwd preserved", "/data/work", ghDisk.getString("cwd"));
            assertTrue("disabled preserved", ghDisk.getBoolean("disabled"));
            assertEq("disabledTools preserved", "delete_repo", ghDisk.getJSONArray("disabledTools").getString(0));
            assertEq("enabledTools preserved", "list_issues", ghDisk.getJSONArray("enabledTools").getString(0));
            assertEq("toolConfig preserved", 30, ghDisk.getJSONObject("toolConfig").getInt("timeout"));
            assertEq("oauth preserved", "cid-1", ghDisk.getJSONObject("oauth").getString("clientId"));
            assertEq("extraUnknown preserved", "must-survive", ghDisk.getString("extraUnknown"));

            // 2. Install postgres with secret-in-arg, then reconfigure with __AGY_KEEP_EXISTING__ in args[2]
            JSONObject installPg = new JSONObject();
            installPg.put("kind", "mcp");
            installPg.put("id", "postgres");
            installPg.put("transport", "stdio");
            installPg.put("command", "npx");
            installPg.put("args", new JSONArray(Arrays.asList(
                    "-y", "@modelcontextprotocol/server-postgres", "postgres://alice:pgSecret99@db.host:5432/app")));
            String pgRespRaw = McpConfigManager.handleMcpRequest(filesDir, installPg);
            assertFalse("pg install response redacts db url", pgRespRaw.contains("pgSecret99"));
            assertTrue("pg install ok", new JSONObject(pgRespRaw).getBoolean("ok"));

            JSONObject reconfigPg = new JSONObject();
            reconfigPg.put("kind", "mcp");
            reconfigPg.put("mcpAction", "install");
            reconfigPg.put("id", "postgres");
            reconfigPg.put("transport", "stdio");
            reconfigPg.put("command", "npx");
            reconfigPg.put("args", new JSONArray(Arrays.asList(
                    "-y", "@modelcontextprotocol/server-postgres", McpConfigManager.KEEP_EXISTING_SENTINEL)));
            JSONObject reconfigPgResp = new JSONObject(McpConfigManager.handleMcpRequest(filesDir, reconfigPg));
            assertTrue("pg reconfigure with arg sentinel ok", reconfigPgResp.getBoolean("ok"));

            JSONObject disk2 = new JSONObject(new String(Files.readAllBytes(mcpFile.toPath()), StandardCharsets.UTF_8));
            assertEq("pg secret arg preserved on disk",
                    "postgres://alice:pgSecret99@db.host:5432/app",
                    disk2.getJSONObject("mcpServers").getJSONObject("postgres").getJSONArray("args").getString(2));

            // Sentinel in arg when no existing arg exists MUST fail closed
            JSONObject badSentinelArg = new JSONObject();
            badSentinelArg.put("kind", "mcp");
            badSentinelArg.put("id", "brand-new-pg");
            badSentinelArg.put("transport", "stdio");
            badSentinelArg.put("command", "npx");
            badSentinelArg.put("args", new JSONArray(Arrays.asList("-y", McpConfigManager.KEEP_EXISTING_SENTINEL)));
            JSONObject badSentinelResp = new JSONObject(McpConfigManager.handleMcpRequest(filesDir, badSentinelArg));
            assertFalse("sentinel arg without existing entry fails closed", badSentinelResp.getBoolean("ok"));

            // 3. Remote server headers preservation + clearHeaderKeys
            JSONObject installRemote = new JSONObject();
            installRemote.put("kind", "mcp");
            installRemote.put("id", "private-mcp");
            installRemote.put("transport", "remote");
            installRemote.put("serverUrl", "https://mcp.private.example/mcp");
            JSONObject hdrs = new JSONObject();
            hdrs.put("Authorization", "Bearer my-remote-secret");
            hdrs.put("X-Tenant", "acme");
            installRemote.put("headers", hdrs);
            assertTrue("remote install ok",
                    new JSONObject(McpConfigManager.handleMcpRequest(filesDir, installRemote)).getBoolean("ok"));

            JSONObject updateRemote = new JSONObject();
            updateRemote.put("kind", "mcp");
            updateRemote.put("id", "private-mcp");
            updateRemote.put("transport", "remote");
            updateRemote.put("serverUrl", "https://mcp.private.example/v2/mcp");
            JSONObject hdrsKeep = new JSONObject();
            hdrsKeep.put("Authorization", "");
            updateRemote.put("headers", hdrsKeep);
            updateRemote.put("clearHeaderKeys", new JSONArray(Collections.singletonList("X-Tenant")));
            assertTrue("remote update ok",
                    new JSONObject(McpConfigManager.handleMcpRequest(filesDir, updateRemote)).getBoolean("ok"));

            JSONObject disk3 = new JSONObject(new String(Files.readAllBytes(mcpFile.toPath()), StandardCharsets.UTF_8));
            JSONObject remDisk = disk3.getJSONObject("mcpServers").getJSONObject("private-mcp");
            assertEq("remote header preserved on blank", "Bearer my-remote-secret",
                    remDisk.getJSONObject("headers").getString("Authorization"));
            assertFalse("cleared header removed", remDisk.getJSONObject("headers").has("X-Tenant"));

            // 4. clearEnvKeys removes existing env key
            JSONObject clearGithubEnv = new JSONObject();
            clearGithubEnv.put("kind", "mcp");
            clearGithubEnv.put("id", "github");
            clearGithubEnv.put("transport", "stdio");
            clearGithubEnv.put("command", "npx");
            clearGithubEnv.put("clearEnvKeys", new JSONArray(Collections.singletonList("GITHUB_PERSONAL_ACCESS_TOKEN")));
            assertTrue("clearEnvKeys ok",
                    new JSONObject(McpConfigManager.handleMcpRequest(filesDir, clearGithubEnv)).getBoolean("ok"));
            JSONObject disk4 = new JSONObject(new String(Files.readAllBytes(mcpFile.toPath()), StandardCharsets.UTF_8));
            assertFalse("github env removed when empty after clear",
                    disk4.getJSONObject("mcpServers").getJSONObject("github").has("env"));

            // 5. Toggle preserves all fields & secrets
            JSONObject toggleOn = new JSONObject();
            toggleOn.put("kind", "mcp");
            toggleOn.put("mcpAction", "toggle");
            toggleOn.put("id", "github");
            toggleOn.put("enabled", true);
            JSONObject toggleResp = new JSONObject(McpConfigManager.handleMcpRequest(filesDir, toggleOn));
            assertTrue("toggle ok", toggleResp.getBoolean("ok"));
            assertEq("toggle action", "toggle", toggleResp.getString("action"));
            assertFalse("github now enabled (disabled=false)",
                    toggleResp.getJSONObject("mcp").getBoolean("disabled"));

            JSONObject disk5 = new JSONObject(new String(Files.readAllBytes(mcpFile.toPath()), StandardCharsets.UTF_8));
            JSONObject ghToggled = disk5.getJSONObject("mcpServers").getJSONObject("github");
            assertFalse("disk disabled=false", ghToggled.getBoolean("disabled"));
            assertEq("extraUnknown survived toggle", "must-survive", ghToggled.getString("extraUnknown"));

            // Toggle non-existent id fails cleanly
            JSONObject toggleMissing = new JSONObject();
            toggleMissing.put("kind", "mcp");
            toggleMissing.put("mcpAction", "toggle");
            toggleMissing.put("id", "does-not-exist");
            toggleMissing.put("enabled", true);
            assertFalse("toggle missing fails",
                    new JSONObject(McpConfigManager.handleMcpRequest(filesDir, toggleMissing)).getBoolean("ok"));

            // 6. Uninstall removes target & is idempotent, preserving other servers
            JSONObject uninst = new JSONObject();
            uninst.put("kind", "mcp");
            uninst.put("mcpAction", "uninstall");
            uninst.put("id", "postgres");
            JSONObject uninstResp = new JSONObject(McpConfigManager.handleMcpRequest(filesDir, uninst));
            assertTrue("uninstall ok", uninstResp.getBoolean("ok"));
            assertEq("uninstall action", "uninstall", uninstResp.getString("action"));
            // Second uninstall is idempotent
            assertTrue("second uninstall idempotent",
                    new JSONObject(McpConfigManager.handleMcpRequest(filesDir, uninst)).getBoolean("ok"));

            JSONObject disk6 = new JSONObject(new String(Files.readAllBytes(mcpFile.toPath()), StandardCharsets.UTF_8));
            assertFalse("postgres removed", disk6.getJSONObject("mcpServers").has("postgres"));
            assertTrue("github still present", disk6.getJSONObject("mcpServers").has("github"));
            assertTrue("keep-me still present", disk6.getJSONObject("mcpServers").has("keep-me"));

            // 7. Corrupt mcp_config.json fails closed on write (does not overwrite user file)
            Files.write(mcpFile.toPath(), "{not-valid-json".getBytes(StandardCharsets.UTF_8));
            JSONObject writeOnCorrupt = new JSONObject(McpConfigManager.handleMcpRequest(filesDir, installPg));
            assertFalse("corrupt config fails closed", writeOnCorrupt.getBoolean("ok"));
            assertEq("corrupt file untouched", "{not-valid-json",
                    new String(Files.readAllBytes(mcpFile.toPath()), StandardCharsets.UTF_8));
        } finally {
            deleteTree(root);
        }
    }

    private static void testMcpValidationSecurity() throws Exception {
        Path root = createTempRoot();
        try {
            File filesDir = root.toFile();
            File usrBin = new File(filesDir, "usr/bin");
            File runtimeBin = new File(filesDir, "runtime/bin");
            File outsideDir = new File(filesDir, "outside");
            assertTrue("mkdir usrBin", usrBin.mkdirs());
            assertTrue("mkdir runtimeBin", runtimeBin.mkdirs());
            assertTrue("mkdir outsideDir", outsideDir.mkdirs());

            File validUsrTool = new File(usrBin, "custom-mcp");
            Files.write(validUsrTool.toPath(), "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8));
            File validRuntimeTool = new File(runtimeBin, "rt-mcp");
            Files.write(validRuntimeTool.toPath(), "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8));
            File shellInUsrBin = new File(usrBin, "bash");
            Files.write(shellInUsrBin.toPath(), "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8));
            File outsideTool = new File(outsideDir, "evil-bin");
            Files.write(outsideTool.toPath(), "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8));
            Path symlinkEscape = new File(usrBin, "escape-mcp").toPath();
            Files.createSymbolicLink(symlinkEscape, outsideTool.toPath());

            // 1. ID validation
            String[] badIds = {
                    null, "", ".", "..", "a..b", "__proto__", "constructor", "prototype",
                    "CONSTRUCTOR", "../evil", "a/b", "a\\b", "bad id", "bad\nid", "-flag",
                    "_leading", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
            };
            for (String bad : badIds) {
                assertFalse("reject bad mcp id <" + bad + ">", McpConfigManager.isValidMcpId(bad));
            }
            String[] goodIds = {"context7", "github-mcp-server", "my_server.v1", "A1"};
            for (String good : goodIds) {
                assertTrue("accept valid mcp id <" + good + ">", McpConfigManager.isValidMcpId(good));
            }

            // 2. Command validation
            String[] allowedCmds = {
                    "npx", "node", "python3", "python", "uvx",
                    validUsrTool.getAbsolutePath(), validRuntimeTool.getAbsolutePath()
            };
            for (String okCmd : allowedCmds) {
                assertEq("accept allowed command", okCmd,
                        McpConfigManager.validateMcpCommand(filesDir, okCmd));
            }
            String[] badCmds = {
                    "", "sh", "bash", "zsh", "curl", "rm", "/bin/sh", "/system/bin/sh",
                    "npx; id", "npx && rm -rf /", "npx --version", "npx\nwhoami",
                    shellInUsrBin.getAbsolutePath(),
                    outsideTool.getAbsolutePath(),
                    symlinkEscape.toFile().getAbsolutePath(),
                    usrBin.getAbsolutePath() + "/../outside/evil-bin"
            };
            for (String badCmd : badCmds) {
                boolean threw = false;
                try {
                    McpConfigManager.validateMcpCommand(filesDir, badCmd);
                } catch (IllegalArgumentException expected) {
                    threw = true;
                }
                assertTrue("reject unsafe command <" + badCmd + ">", threw);
            }

            // 3. Remote serverUrl validation
            String[] allowedUrls = {
                    "https://mcp.context7.com/mcp",
                    "https://mcp.stripe.com",
                    "http://127.0.0.1:8080/mcp",
                    "http://localhost:3000/mcp",
                    "http://[::1]:8080/mcp"
            };
            for (String okUrl : allowedUrls) {
                assertEq("accept allowed serverUrl", okUrl,
                        McpConfigManager.validateMcpServerUrl(okUrl));
            }
            String[] badUrls = {
                    "", "   ", "http://mcp.example.com/mcp", "http://127.0.0.1.evil.com/mcp",
                    "ftp://mcp.example.com/mcp", "file:///etc/passwd", "javascript:alert(1)",
                    "https://user:pass@mcp.example.com/mcp",
                    "https://mcp.example.com/mcp\r\nX-Injected: 1",
                    "https://mcp.example.com/mcp with space"
            };
            for (String badUrl : badUrls) {
                boolean threw = false;
                try {
                    McpConfigManager.validateMcpServerUrl(badUrl);
                } catch (IllegalArgumentException expected) {
                    threw = true;
                }
                assertTrue("reject unsafe serverUrl <" + badUrl + ">", threw);
            }

            // 4. Control chars in args, headers, env keys & prototype keys rejected via handleMcpRequest
            JSONObject badArgReq = new JSONObject();
            badArgReq.put("kind", "mcp");
            badArgReq.put("id", "bad-args");
            badArgReq.put("transport", "stdio");
            badArgReq.put("command", "npx");
            badArgReq.put("args", new JSONArray(Collections.singletonList("line1\nline2")));
            assertFalse("reject newline in arg",
                    new JSONObject(McpConfigManager.handleMcpRequest(filesDir, badArgReq)).getBoolean("ok"));

            JSONObject badEnvKeyReq = new JSONObject();
            badEnvKeyReq.put("kind", "mcp");
            badEnvKeyReq.put("id", "bad-env");
            badEnvKeyReq.put("transport", "stdio");
            badEnvKeyReq.put("command", "npx");
            JSONObject badEnv = new JSONObject();
            badEnv.put("__proto__", "pollute");
            badEnvKeyReq.put("env", badEnv);
            assertFalse("reject __proto__ env key",
                    new JSONObject(McpConfigManager.handleMcpRequest(filesDir, badEnvKeyReq)).getBoolean("ok"));

            JSONObject badHdrValReq = new JSONObject();
            badHdrValReq.put("kind", "mcp");
            badHdrValReq.put("id", "bad-hdr");
            badHdrValReq.put("transport", "remote");
            badHdrValReq.put("serverUrl", "https://mcp.example.com/mcp");
            JSONObject badHdr = new JSONObject();
            badHdr.put("Authorization", "Bearer abc\r\nX-Evil: 1");
            badHdrValReq.put("headers", badHdr);
            assertFalse("reject CRLF in header value",
                    new JSONObject(McpConfigManager.handleMcpRequest(filesDir, badHdrValReq)).getBoolean("ok"));

            // Too many args (>32) rejected
            JSONObject tooManyArgs = new JSONObject();
            tooManyArgs.put("kind", "mcp");
            tooManyArgs.put("id", "many-args");
            tooManyArgs.put("transport", "stdio");
            tooManyArgs.put("command", "npx");
            JSONArray bigArr = new JSONArray();
            for (int i = 0; i < 33; i++) {
                bigArr.put("a" + i);
            }
            tooManyArgs.put("args", bigArr);
            assertFalse("reject >32 args",
                    new JSONObject(McpConfigManager.handleMcpRequest(filesDir, tooManyArgs)).getBoolean("ok"));

            // Verify installAsync routes kind=mcp synchronously without invoking EventEmitter
            final boolean[] emitterCalled = new boolean[]{false};
            CatalogueManager.EventEmitter guardEmitter = new CatalogueManager.EventEmitter() {
                @Override
                public void emit(String jobId, String id, boolean isPlugin, String status,
                                 String message, boolean done, boolean ok) {
                    emitterCalled[0] = true;
                }
            };
            String syncNullCtxResp = CatalogueManager.installAsync(
                    null, "{\"kind\":\"mcp\",\"id\":\"context7\",\"serverUrl\":\"https://mcp.context7.com/mcp\"}",
                    guardEmitter);
            JSONObject syncNullObj = new JSONObject(syncNullCtxResp);
            assertFalse("sync mcp null ctx fails cleanly", syncNullObj.getBoolean("ok"));
            assertTrue("sync mcp returns sync=true", syncNullObj.getBoolean("sync"));
            assertEq("sync mcp returns kind=mcp", "mcp", syncNullObj.getString("kind"));
            assertFalse("sync mcp never invokes EventEmitter", emitterCalled[0]);

            // Verify additional inline arg redaction patterns (--url=postgres://, --token -dashSecret,
            // uppercase schemes, query email '@', and password containing '@')
            JSONArray extraArgs = new JSONArray(Arrays.asList(
                    "-y",
                    "shadcn@latest",
                    "--url=postgres://u:p@host:5432/db",
                    "--endpoint=https://api.example.com/mcp?v=2&token=secretTok",
                    "--token",
                    "-dashPrefixedSecretToken",
                    "HTTPS://api.example.com/mcp?api_key=UPPER_SECRET&mode=fast",
                    "--endpoint=HTTPS://api.example.com/mcp?token=UPPER_FLAG_SECRET",
                    "https://mcp.example.com?email=alice@example.com",
                    "https://user:p@ss@host.example.com/mcp?api_key=k1"
            ));
            JSONArray redactedExtra = McpConfigManager.redactArgs(extraArgs);
            assertEq("benign npm tag untouched", "shadcn@latest", redactedExtra.getString(1));
            assertEq("--url=postgres redacted", "--url=postgres://<redacted>", redactedExtra.getString(2));
            assertEq("--endpoint query token redacted",
                    "--endpoint=https://api.example.com/mcp?v=2&token=<redacted>", redactedExtra.getString(3));
            assertEq("--token flag kept", "--token", redactedExtra.getString(4));
            assertEq("dash-prefixed split token redacted", "<redacted>", redactedExtra.getString(5));
            assertEq("uppercase HTTPS scheme query secret redacted",
                    "HTTPS://api.example.com/mcp?api_key=<redacted>&mode=fast", redactedExtra.getString(6));
            assertEq("uppercase --endpoint=HTTPS scheme token redacted",
                    "--endpoint=HTTPS://api.example.com/mcp?token=<redacted>", redactedExtra.getString(7));
            assertEq("query email @ not over-matched as userinfo",
                    "https://mcp.example.com?email=alice@example.com", redactedExtra.getString(8));
            assertEq("password containing @ fully redacted",
                    "https://<redacted>@host.example.com/mcp?api_key=<redacted>", redactedExtra.getString(9));
            assertFalse("no partial @-password leak", redactedExtra.getString(9).contains("ss"));

            // Verify stale legacy "url" key is removed on remote update and remote->stdio conversion
            File legacyMcpFile = McpConfigManager.getMcpConfigFile(filesDir);
            assertTrue("legacy parent exists",
                    legacyMcpFile.getParentFile().isDirectory() || legacyMcpFile.getParentFile().mkdirs());
            Files.write(legacyMcpFile.toPath(),
                    ("{\"mcpServers\":{\"legacy-remote\":{\"url\":\"https://old.example.com/mcp\","
                            + "\"disabledTools\":[\"t1\"]}}}").getBytes(StandardCharsets.UTF_8));
            JSONObject updateLegacyRemote = new JSONObject();
            updateLegacyRemote.put("kind", "mcp");
            updateLegacyRemote.put("id", "legacy-remote");
            updateLegacyRemote.put("transport", "remote");
            updateLegacyRemote.put("serverUrl", "https://new.example.com/mcp");
            assertTrue("update legacy remote ok",
                    new JSONObject(McpConfigManager.handleMcpRequest(filesDir, updateLegacyRemote)).getBoolean("ok"));
            JSONObject diskAfterRemote = new JSONObject(
                    new String(Files.readAllBytes(legacyMcpFile.toPath()), StandardCharsets.UTF_8));
            JSONObject updatedLegacyRemote = diskAfterRemote.getJSONObject("mcpServers").getJSONObject("legacy-remote");
            assertFalse("stale legacy url removed on remote update", updatedLegacyRemote.has("url"));
            assertEq("new serverUrl set", "https://new.example.com/mcp", updatedLegacyRemote.getString("serverUrl"));
            assertEq("disabledTools preserved on legacy update", "t1",
                    updatedLegacyRemote.getJSONArray("disabledTools").getString(0));

            // Re-seed legacy url and convert remote -> stdio
            Files.write(legacyMcpFile.toPath(),
                    ("{\"mcpServers\":{\"legacy-to-stdio\":{\"url\":\"https://old.example.com/mcp\","
                            + "\"disabledTools\":[\"t2\"]}}}").getBytes(StandardCharsets.UTF_8));
            JSONObject convertToStdio = new JSONObject();
            convertToStdio.put("kind", "mcp");
            convertToStdio.put("id", "legacy-to-stdio");
            convertToStdio.put("transport", "stdio");
            convertToStdio.put("command", "npx");
            convertToStdio.put("args", new JSONArray(Arrays.asList("-y", "repomix", "--mcp")));
            JSONObject convResp = new JSONObject(McpConfigManager.handleMcpRequest(filesDir, convertToStdio));
            assertTrue("convert legacy remote->stdio ok", convResp.getBoolean("ok"));
            assertEq("converted detail reports stdio transport", "stdio",
                    convResp.getJSONObject("mcp").getString("transport"));
            assertEq("converted detail serverUrl empty", "",
                    convResp.getJSONObject("mcp").getString("serverUrl"));
            JSONObject diskAfterStdio = new JSONObject(
                    new String(Files.readAllBytes(legacyMcpFile.toPath()), StandardCharsets.UTF_8));
            JSONObject convertedDisk = diskAfterStdio.getJSONObject("mcpServers").getJSONObject("legacy-to-stdio");
            assertFalse("stale legacy url removed on remote->stdio conversion", convertedDisk.has("url"));
            assertFalse("serverUrl absent on stdio", convertedDisk.has("serverUrl"));
            assertEq("disabledTools preserved on conversion", "t2",
                    convertedDisk.getJSONArray("disabledTools").getString(0));
        } finally {
            deleteTree(root);
        }
    }

    private static void testMcpAuditHardeningRegressions() throws Exception {
        Path root = createTempRoot();
        try {
            File filesDir = root.toFile();
            File mcpFile = McpConfigManager.getMcpConfigFile(filesDir);
            assertTrue("mkdir mcp config parent",
                    mcpFile.getParentFile().isDirectory() || mcpFile.getParentFile().mkdirs());

            // 1. Corrupt JSON in appendInstalledMcpFields & handleMcpRequest must NEVER log raw secrets
            String rawSecret = "sk_CORRUPT_LOGCAT_SECRET_DO_NOT_LEAK_98765";
            String corruptPayload = "{\"mcpServers\":{\"bad\":{\"env\":{\"API_KEY\":\"" + rawSecret + "\"}";
            Files.write(mcpFile.toPath(), corruptPayload.getBytes(StandardCharsets.UTF_8));
            final List<String> loggedWarnings = new ArrayList<>();
            McpConfigManager.testWarnLogger = new McpConfigManager.WarnLogger() {
                @Override
                public void warn(String message) {
                    loggedWarnings.add(message);
                }
            };
            try {
                String listed = CatalogueManager.listInstalledJson(filesDir);
                assertFalse("listInstalledJson leaks no corrupt secret", listed.contains(rawSecret));
                assertTrue("corrupt JSON logged warning", !loggedWarnings.isEmpty());
                for (String w : loggedWarnings) {
                    assertFalse("appendInstalledMcpFields log leaks no secret: " + w, w.contains(rawSecret));
                    assertFalse("appendInstalledMcpFields log leaks no raw json: " + w, w.contains("API_KEY"));
                }

                loggedWarnings.clear();
                JSONObject installOnCorrupt = new JSONObject();
                installOnCorrupt.put("kind", "mcp");
                installOnCorrupt.put("id", "other");
                installOnCorrupt.put("transport", "stdio");
                installOnCorrupt.put("command", "npx");
                String corruptResp = McpConfigManager.handleMcpRequest(filesDir, installOnCorrupt);
                assertFalse("corrupt write fails closed", new JSONObject(corruptResp).getBoolean("ok"));
                assertFalse("corrupt write response leaks no secret", corruptResp.contains(rawSecret));
                for (String w : loggedWarnings) {
                    assertFalse("handleMcpRequest log leaks no secret: " + w, w.contains(rawSecret));
                }

                // Direct Android JSONTokener.syntaxError message sanitization check
                org.json.JSONException androidStyleErr = new org.json.JSONException(
                        "Unterminated object at character 42 of " + corruptPayload);
                String sanitized = McpConfigManager.sanitizeJsonParseError(androidStyleErr);
                assertTrue("sanitized error keeps char pos", sanitized.contains("at character 42"));
                assertFalse("sanitized error drops raw secret", sanitized.contains(rawSecret));
            } finally {
                McpConfigManager.testWarnLogger = null;
            }

            // 2. Extended inline arg redaction (-H/--header, --key/--pwd/--pat, embedded URLs, -h safe)
            JSONArray auditArgs = new JSONArray(Arrays.asList(
                    "-H", "X-Api-Key: secretHdr1",
                    "--header", "X-Auth-Token: secretHdr2",
                    "--header", "Cookie: sid=secretCookie3",
                    "-H=Authorization: Bearer secretHdr4",
                    "--header=X-Api-Key: secretHdr5",
                    "-h", "localhost",
                    "--key=secretKey6",
                    "--key", "secretKey7",
                    "--pwd=secretPwd8",
                    "--pwd", "secretPwd9",
                    "--pat=ghp_secretPat10",
                    "--pat", "ghp_secretPat11",
                    "X-Api-Key: standaloneSecret12",
                    "X-Auth-Token: standaloneSecret13",
                    "Cookie: sid=standaloneSecret14",
                    "URL=https://api.example.com/mcp?api_key=embedSecret15&mode=fast",
                    "--config={\"url\":\"https://api.example.com/mcp?token=jsonSecret16&v=1\"}",
                    "WS=wss://rt.example.com/stream?token=wsSecret17"
            ));
            JSONArray red = McpConfigManager.redactArgs(auditArgs);
            String redAll = red.toString();
            String[] forbidden = {
                    "secretHdr1", "secretHdr2", "secretCookie3", "secretHdr4", "secretHdr5",
                    "secretKey6", "secretKey7", "secretPwd8", "secretPwd9",
                    "ghp_secretPat10", "ghp_secretPat11",
                    "standaloneSecret12", "standaloneSecret13", "standaloneSecret14",
                    "embedSecret15", "jsonSecret16", "wsSecret17"
            };
            for (String s : forbidden) {
                assertFalse("extended arg redaction hides " + s, redAll.contains(s));
            }
            assertEq("-H value redacted", "<redacted>", red.getString(1));
            assertEq("--header X-Auth-Token redacted", "<redacted>", red.getString(3));
            assertEq("--header Cookie redacted", "<redacted>", red.getString(5));
            assertEq("-H= redacted", "-H=<redacted>", red.getString(6));
            assertEq("--header= redacted", "--header=<redacted>", red.getString(7));
            assertEq("lowercase -h host preserved", "localhost", red.getString(9));
            assertEq("--key= redacted", "--key=<redacted>", red.getString(10));
            assertEq("--key split redacted", "<redacted>", red.getString(12));
            assertEq("--pwd= redacted", "--pwd=<redacted>", red.getString(13));
            assertEq("--pwd split redacted", "<redacted>", red.getString(15));
            assertEq("--pat= redacted", "--pat=<redacted>", red.getString(16));
            assertEq("--pat split redacted", "<redacted>", red.getString(18));
            assertEq("standalone X-Api-Key redacted", "X-Api-Key: <redacted>", red.getString(19));
            assertEq("standalone X-Auth-Token redacted", "X-Auth-Token: <redacted>", red.getString(20));
            assertEq("standalone Cookie redacted", "Cookie: <redacted>", red.getString(21));
            assertEq("URL= embedded query secret redacted",
                    "URL=https://api.example.com/mcp?api_key=<redacted>&mode=fast", red.getString(22));
            assertEq("JSON flag embedded URL token redacted",
                    "--config={\"url\":\"https://api.example.com/mcp?token=<redacted>&v=1\"}", red.getString(23));
            assertEq("wss:// embedded URL token redacted",
                    "WS=wss://rt.example.com/stream?token=<redacted>", red.getString(24));

            // 3. Dangerous loader/interpreter/path env keys rejected
            Files.write(mcpFile.toPath(), "{\"mcpServers\":{}}".getBytes(StandardCharsets.UTF_8));
            String[] dangerousKeys = {
                    "PATH", "LD_PRELOAD", "LD_LIBRARY_PATH", "LD_AUDIT",
                    "DYLD_INSERT_LIBRARIES", "NODE_OPTIONS",
                    "PYTHONPATH", "PYTHONSTARTUP", "PYTHONHOME", "PYTHONUSERBASE",
                    "BASH_ENV", "ENV", "IFS", "PERL5OPT", "RUBYOPT", "UV_PYTHON"
            };
            for (String dk : dangerousKeys) {
                assertTrue("isDangerousEnvKey(" + dk + ")", McpConfigManager.isDangerousEnvKey(dk));
                JSONObject req = new JSONObject();
                req.put("kind", "mcp");
                req.put("id", "env-test");
                req.put("transport", "stdio");
                req.put("command", "npx");
                JSONObject env = new JSONObject();
                env.put(dk, "/tmp/evil");
                req.put("env", env);
                JSONObject resp = new JSONObject(McpConfigManager.handleMcpRequest(filesDir, req));
                assertFalse("reject dangerous env key " + dk, resp.getBoolean("ok"));
            }
            assertFalse("safe env key allowed", McpConfigManager.isDangerousEnvKey("GITHUB_PERSONAL_ACCESS_TOKEN"));

            // 4. cwd validation, clearing with "", and stdio -> remote cwd removal
            assertEq("normalize valid cwd", "/data/work/proj", McpConfigManager.validateCwd("/data//work/proj/"));
            assertEq("root cwd valid", "/", McpConfigManager.validateCwd("/"));
            assertEq("empty cwd allowed to clear", "", McpConfigManager.validateCwd(""));
            String[] badCwds = {"relative/dir", "../escape", "/data/../etc", "/data/./work", "/data\\work"};
            for (String badCwd : badCwds) {
                boolean threw = false;
                try {
                    McpConfigManager.validateCwd(badCwd);
                } catch (IllegalArgumentException expected) {
                    threw = true;
                }
                assertTrue("reject bad cwd <" + badCwd + ">", threw);
            }

            JSONObject stdioWithCwd = new JSONObject();
            stdioWithCwd.put("kind", "mcp");
            stdioWithCwd.put("id", "cwd-srv");
            stdioWithCwd.put("transport", "stdio");
            stdioWithCwd.put("command", "npx");
            stdioWithCwd.put("cwd", "/data/work");
            assertTrue("install stdio with cwd ok",
                    new JSONObject(McpConfigManager.handleMcpRequest(filesDir, stdioWithCwd)).getBoolean("ok"));

            // Clearing cwd with "" removes cwd on disk
            JSONObject clearCwd = new JSONObject();
            clearCwd.put("kind", "mcp");
            clearCwd.put("id", "cwd-srv");
            clearCwd.put("transport", "stdio");
            clearCwd.put("command", "npx");
            clearCwd.put("cwd", "");
            assertTrue("clear cwd with empty string ok",
                    new JSONObject(McpConfigManager.handleMcpRequest(filesDir, clearCwd)).getBoolean("ok"));
            JSONObject diskCleared = new JSONObject(
                    new String(Files.readAllBytes(mcpFile.toPath()), StandardCharsets.UTF_8));
            assertFalse("cwd removed when set to empty string",
                    diskCleared.getJSONObject("mcpServers").getJSONObject("cwd-srv").has("cwd"));

            // Re-add cwd, then convert stdio -> remote -> cwd must be removed
            assertTrue("re-set cwd ok",
                    new JSONObject(McpConfigManager.handleMcpRequest(filesDir, stdioWithCwd)).getBoolean("ok"));
            JSONObject convertRemote = new JSONObject();
            convertRemote.put("kind", "mcp");
            convertRemote.put("id", "cwd-srv");
            convertRemote.put("transport", "remote");
            convertRemote.put("serverUrl", "https://mcp.example.com/mcp");
            assertTrue("convert stdio->remote ok",
                    new JSONObject(McpConfigManager.handleMcpRequest(filesDir, convertRemote)).getBoolean("ok"));
            JSONObject diskConverted = new JSONObject(
                    new String(Files.readAllBytes(mcpFile.toPath()), StandardCharsets.UTF_8));
            assertFalse("stale cwd removed on stdio->remote conversion",
                    diskConverted.getJSONObject("mcpServers").getJSONObject("cwd-srv").has("cwd"));
        } finally {
            deleteTree(root);
        }
    }

    private static void testCatalogueHardeningRegressions() throws Exception {
        // 1. sanitizeId rejects leading '.' and unsafe chars
        String[] badIds = {null, "", "   ", ".", "..", ".hidden", ".git", "a..b", "a/b", "a\\b", "bad id", "../evil"};
        for (String bad : badIds) {
            assertEq("sanitizeId rejects <" + bad + ">", "", CatalogueManager.sanitizeId(bad));
        }
        assertEq("sanitizeId accepts valid id", "my-skill_v1.2", CatalogueManager.sanitizeId("  my-skill_v1.2  "));

        // 2. unquoteYamlScalar single-pass escape order (\\n stays literal \n, \n becomes newline)
        assertEq("escaped backslash before n stays literal",
                "a\\nb", CatalogueManager.unquoteYamlScalar("\"a\\\\nb\""));
        assertEq("newline escape becomes newline",
                "line1\nline2", CatalogueManager.unquoteYamlScalar("\"line1\\nline2\""));
        assertEq("escaped quote unquoted",
                "say \"hi\"", CatalogueManager.unquoteYamlScalar("\"say \\\"hi\\\"\""));
        assertEq("single-quoted escaped apostrophe",
                "it's", CatalogueManager.unquoteYamlScalar("'it''s'"));

        // 3. ACTIVE_JOBS lock in uninstall() and unpackContainerSkills() + unrelated skill preservation
        Path root = createTempRoot();
        try {
            File filesDir = root.toFile();
            File skillsDir = new File(filesDir, ".gemini/config/skills");
            File existingSkill = new File(skillsDir, "user-skill");
            assertTrue("mkdir user-skill", existingSkill.mkdirs());
            Files.write(new File(existingSkill, "SKILL.md").toPath(),
                    "---\nname: user-skill\ndescription: original\n---\n".getBytes(StandardCharsets.UTF_8));

            // Busy skill locked in ACTIVE_JOBS cannot be uninstalled
            String lockKey = CatalogueManager.buildJobLockKey(false, "user-skill");
            CatalogueManager.ACTIVE_JOBS.put(lockKey, Boolean.TRUE);
            try {
                JSONObject busyResp = new JSONObject(CatalogueManager.uninstall(filesDir, "user-skill", false));
                assertFalse("uninstall rejects busy target", busyResp.getBoolean("ok"));
                assertTrue("busy skill directory preserved", existingSkill.isDirectory());
            } finally {
                CatalogueManager.ACTIVE_JOBS.remove(lockKey);
            }

            // Prepare vault repo containing 3 child skills: user-skill (unrelated), busy-child, fresh-child
            File repoRoot = root.resolve("vault-repo").toFile();
            File childUnrelated = new File(repoRoot, "skills/user-skill");
            File childBusy = new File(repoRoot, "skills/busy-child");
            File childFresh = new File(repoRoot, "skills/fresh-child");
            assertTrue("mkdir childUnrelated", childUnrelated.mkdirs());
            assertTrue("mkdir childBusy", childBusy.mkdirs());
            assertTrue("mkdir childFresh", childFresh.mkdirs());
            Files.write(new File(childUnrelated, "SKILL.md").toPath(), "OVERWRITTEN".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(childBusy, "SKILL.md").toPath(), "BUSY".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(childFresh, "SKILL.md").toPath(), "FRESH_V1".getBytes(StandardCharsets.UTF_8));

            String busyChildKey = CatalogueManager.buildJobLockKey(false, "busy-child");
            CatalogueManager.ACTIVE_JOBS.put(busyChildKey, Boolean.TRUE);
            try {
                CatalogueManager.unpackContainerSkills(repoRoot, skillsDir, true, "my-vault", true);
            } finally {
                CatalogueManager.ACTIVE_JOBS.remove(busyChildKey);
            }

            // Unrelated skill MUST NOT be overwritten
            String userSkillContent = new String(
                    Files.readAllBytes(new File(existingSkill, "SKILL.md").toPath()), StandardCharsets.UTF_8);
            assertTrue("unrelated skill not clobbered", userSkillContent.contains("original"));
            // Busy child skill MUST be skipped
            assertFalse("busy child skill skipped during unpack", new File(skillsDir, "busy-child").exists());
            // Fresh child skill unpacked and marked owned by my-vault
            assertEq("fresh child unpacked", "FRESH_V1", new String(
                    Files.readAllBytes(new File(skillsDir, "fresh-child/SKILL.md").toPath()), StandardCharsets.UTF_8));
            assertEq("fresh child owner marker recorded", "my-vault", new String(
                    Files.readAllBytes(new File(skillsDir, "fresh-child/" + CatalogueManager.VAULT_OWNER_MARKER).toPath()),
                    StandardCharsets.UTF_8).trim());
            // Re-unpacking same vault updates its own child skill
            Files.write(new File(childFresh, "SKILL.md").toPath(), "FRESH_V2".getBytes(StandardCharsets.UTF_8));
            CatalogueManager.unpackContainerSkills(repoRoot, skillsDir, true, "my-vault", true);
            assertEq("same vault updates own child skill", "FRESH_V2", new String(
                    Files.readAllBytes(new File(skillsDir, "fresh-child/SKILL.md").toPath()), StandardCharsets.UTF_8));
            // Active lock released after unpack
            assertFalse("fresh-child lock released",
                    CatalogueManager.ACTIVE_JOBS.containsKey(CatalogueManager.buildJobLockKey(false, "fresh-child")));

            // Free uninstall succeeds and releases lock
            JSONObject freeResp = new JSONObject(CatalogueManager.uninstall(filesDir, "user-skill", false));
            assertTrue("uninstall succeeds when unlocked", freeResp.getBoolean("ok"));
            assertFalse("uninstalled skill removed", existingSkill.exists());
            assertFalse("uninstall releases lock", CatalogueManager.ACTIVE_JOBS.containsKey(lockKey));

            // Plugin hasRules true/false check (single rulesDir.list() path)
            File pluginWithRules = new File(filesDir, ".gemini/config/plugins/p-rules/rules");
            assertTrue("mkdir p-rules", pluginWithRules.mkdirs());
            Files.write(new File(pluginWithRules, "AGENTS.md").toPath(), "# rules\n".getBytes(StandardCharsets.UTF_8));
            File pluginEmptyRules = new File(filesDir, ".gemini/config/plugins/p-empty/rules");
            assertTrue("mkdir p-empty", pluginEmptyRules.mkdirs());
            JSONObject listed = new JSONObject(CatalogueManager.listInstalledJson(filesDir));
            JSONArray pDetails = listed.getJSONArray("pluginDetails");
            assertEq("p-empty hasRules false", false, pDetails.getJSONObject(0).getBoolean("hasRules"));
            assertEq("p-rules hasRules true", true, pDetails.getJSONObject(1).getBoolean("hasRules"));
        } finally {
            deleteTree(root);
        }
    }

    public static void main(String[] args) throws Exception {
        testPinnedRtkReleaseAndSha256();
        testDownloadUrlValidation();
        testUnzipBoundsAndTraversalProtection();
        testDeleteRecursiveIsSymlinkSafe();
        testRunBoundedWithDrainPrevents64kDeadlock();
        testYamlMultilineFrontmatterAndTags();
        testDetectCategoryAllCanonicalAndEdgeCases();
        testListInstalledJsonCategoriesTagsAndSecretRedaction();
        testMcpInstallUpdateToggleUninstallAndPreservation();
        testMcpValidationSecurity();
        testMcpAuditHardeningRegressions();
        testCatalogueHardeningRegressions();
        System.out.println("CatalogueManagerTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
