package com.agy.browser;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Seeds DevToolsActivePort and $XDG_CONFIG_HOME/cd4a/config.json so
 * chrome-devtools-mcp's --autoConnect takes the userDataDir branch on Android
 * instead of failing in @puppeteer/browsers detectBrowserPlatform().
 */
public final class CdpConfigSeeder {

    public static final int DEFAULT_EXTERNAL_CDP_PORT = 9222;
    public static final String WS_BROWSER_PATH = "/devtools/browser";

    private CdpConfigSeeder() {
    }

    public static File getBrowserUserDataDir(File filesDir) {
        return new File(filesDir, ".config/agy-browser");
    }

    public static File getChromeUserDataDir(File filesDir) {
        return new File(filesDir, ".config/google-chrome");
    }

    public static File getCd4aConfigFile(File filesDir) {
        return new File(filesDir, ".config/cd4a/config.json");
    }

    public static void writeDevToolsActivePort(File filesDir, int port) {
        writeDevToolsActivePort(filesDir, port, WS_BROWSER_PATH);
    }

    public static void writeDevToolsActivePort(File filesDir, int port, String wsBrowserPath) {
        if (filesDir == null || port <= 0 || port > 65535) {
            return;
        }
        String safePath = (wsBrowserPath != null && wsBrowserPath.startsWith("/"))
                ? wsBrowserPath
                : WS_BROWSER_PATH;
        String payload = port + "\n" + safePath + "\n";
        writeSecretTextAtomic(new File(getBrowserUserDataDir(filesDir), "DevToolsActivePort"), payload);
        writeSecretTextAtomic(new File(getChromeUserDataDir(filesDir), "DevToolsActivePort"), payload);
    }

    public static void removeDevToolsActivePort(File filesDir) {
        if (filesDir == null) {
            return;
        }
        deleteQuietly(new File(getBrowserUserDataDir(filesDir), "DevToolsActivePort"));
        deleteQuietly(new File(getChromeUserDataDir(filesDir), "DevToolsActivePort"));
    }

    public static void ensureCd4aConfig(File filesDir, File cacheDir) {
        if (filesDir == null) {
            return;
        }
        File configFile = getCd4aConfigFile(filesDir);
        String agyBrowserDir = getBrowserUserDataDir(filesDir).getAbsolutePath();
        String existing = readTextIfPresent(configFile);
        if (existing != null) {
            String trimmed = existing.trim();
            if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                if (CdpJsonUtil.hasTopLevelKey(trimmed, "browserUrl")
                        || CdpJsonUtil.hasTopLevelKey(trimmed, "wsEndpoint")
                        || CdpJsonUtil.hasTopLevelKey(trimmed, "executablePath")
                        || CdpJsonUtil.hasTopLevelKey(trimmed, "isolated")) {
                    return;
                }
                String userDataDir = CdpJsonUtil.extractStringField(trimmed, "userDataDir");
                if (userDataDir != null && !userDataDir.isEmpty() && !agyBrowserDir.equals(userDataDir)) {
                    return;
                }
                boolean hasFsScope = CdpJsonUtil.hasTopLevelKey(trimmed, "filesystemRoot")
                        || CdpJsonUtil.hasTopLevelKey(trimmed, "allowUnrestrictedPaths");
                if (agyBrowserDir.equals(userDataDir) && hasFsScope) {
                    return;
                }
                String merged = mergeIntoJsonObject(
                        trimmed,
                        agyBrowserDir,
                        userDataDir == null || userDataDir.isEmpty(),
                        !hasFsScope,
                        filesDir,
                        cacheDir);
                writeTextAtomic(configFile, merged);
                return;
            }
        }
        writeTextAtomic(configFile, buildFreshConfigJson(agyBrowserDir, filesDir, cacheDir));
    }

    public static int readExternalCdpPort(File filesDir, int defaultPort) {
        if (filesDir == null) {
            return defaultPort;
        }
        File portFile = new File(getBrowserUserDataDir(filesDir), "external_cdp_port");
        String raw = readTextIfPresent(portFile);
        if (raw == null) {
            return defaultPort;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            if (parsed > 0 && parsed <= 65535) {
                return parsed;
            }
        } catch (NumberFormatException ignored) {
        }
        return defaultPort;
    }

    private static String mergeIntoJsonObject(
            String trimmedObj,
            String agyBrowserDir,
            boolean addUserDataDir,
            boolean addFilesystemRoot,
            File filesDir,
            File cacheDir) {
        if (!addUserDataDir && !addFilesystemRoot) {
            return trimmedObj + "\n";
        }
        String inner = trimmedObj.substring(1, trimmedObj.length() - 1).trim();
        if (inner.isEmpty()) {
            return buildFreshConfigJson(agyBrowserDir, filesDir, cacheDir);
        }
        StringBuilder sb = new StringBuilder();
        sb.append("{\n  ");
        sb.append(inner);
        if (!inner.endsWith(",")) {
            sb.append(',');
        }
        if (addUserDataDir) {
            sb.append("\n  \"userDataDir\": ").append(CdpJsonUtil.escapeString(agyBrowserDir));
            if (addFilesystemRoot) {
                sb.append(',');
            }
        }
        if (addFilesystemRoot) {
            sb.append("\n  \"filesystemRoot\": ").append(buildFilesystemRootArrayJson(filesDir, cacheDir));
        }
        sb.append("\n}\n");
        return sb.toString();
    }

    private static String buildFreshConfigJson(String agyBrowserDir, File filesDir, File cacheDir) {
        return "{\n"
                + "  \"userDataDir\": " + CdpJsonUtil.escapeString(agyBrowserDir) + ",\n"
                + "  \"filesystemRoot\": " + buildFilesystemRootArrayJson(filesDir, cacheDir) + "\n"
                + "}\n";
    }

    private static String buildFilesystemRootArrayJson(File filesDir, File cacheDir) {
        Set<String> roots = new LinkedHashSet<>();
        roots.add(filesDir.getAbsolutePath());
        if (cacheDir != null) {
            roots.add(cacheDir.getAbsolutePath());
        }
        roots.add("/storage/emulated/0");
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (String root : roots) {
            if (!first) {
                sb.append(", ");
            }
            sb.append(CdpJsonUtil.escapeString(root));
            first = false;
        }
        sb.append(']');
        return sb.toString();
    }

    private static String readTextIfPresent(File file) {
        if (file == null || !file.isFile() || file.length() <= 0 || file.length() > 1024 * 1024) {
            return null;
        }
        try (FileInputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                baos.write(buf, 0, n);
            }
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    static void writeSecretTextAtomic(File target, String content) {
        File dir = target.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) {
            return;
        }
        File tmp = new File(dir, target.getName() + ".tmp");
        try {
            if (tmp.exists()) {
                deleteQuietly(tmp);
            }
            if (tmp.createNewFile()) {
                applyPrivateMode(tmp);
            }
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                applyPrivateMode(tmp);
                out.write(content.getBytes(StandardCharsets.UTF_8));
                out.flush();
                out.getFD().sync();
            }
            if (tmp.renameTo(target) || (target.delete() && tmp.renameTo(target))) {
                applyPrivateMode(target);
                return;
            }
        } catch (IOException ignored) {
        }
        deleteQuietly(tmp);
    }

    static void applyPrivateMode(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        try {
            Class<?> osClass = Class.forName("android.system.Os");
            osClass.getMethod("chmod", String.class, int.class).invoke(null, f.getAbsolutePath(), 0600);
        } catch (Throwable ignored) {
        }
        try {
            f.setReadable(false, false);
            f.setReadable(true, true);
            f.setWritable(false, false);
            f.setWritable(true, true);
        } catch (Throwable ignored) {
        }
    }

    private static void writeTextAtomic(File target, String content) {
        File dir = target.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) {
            return;
        }
        File tmp = new File(dir, target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        } catch (IOException e) {
            deleteQuietly(tmp);
            return;
        }
        if (tmp.renameTo(target)) {
            return;
        }
        if (target.delete() && tmp.renameTo(target)) {
            return;
        }
        deleteQuietly(tmp);
    }

    private static void deleteQuietly(File file) {
        if (file != null && file.exists()) {
            file.delete();
        }
    }
}
