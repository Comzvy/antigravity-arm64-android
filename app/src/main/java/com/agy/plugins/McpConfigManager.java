package com.agy.plugins;

import android.system.Os;
import android.util.Log;

import com.agy.util.PathSafety;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Thread-safe, secret-safe reader/writer for {@code ~/.gemini/config/mcp_config.json}.
 *
 * <p>All mutations execute synchronously under {@link #MCP_CONFIG_LOCK} using atomic
 * {@code 0600} sibling temp-file writes (permissions restricted BEFORE writing secret bytes,
 * flushed + fsynced, re-chmodded, and atomically renamed). Read outputs strictly redact
 * {@code env}/{@code headers} values, inline secret arguments, database URIs, embedded URI
 * credentials, and sensitive query parameters.
 */
final class McpConfigManager {

    private static final String TAG = "McpConfigManager";
    private static final Charset UTF_8 = Charset.forName("UTF-8");

    static final Object MCP_CONFIG_LOCK = new Object();
    static final String KEEP_EXISTING_SENTINEL = "__AGY_KEEP_EXISTING__";
    static final String REDACTED_PLACEHOLDER = "<redacted>";

    private static final int MAX_MCP_CONFIG_BYTES = 2 * 1024 * 1024;
    private static final int MAX_ARGS_COUNT = 32;
    private static final int MAX_ARG_LENGTH = 1024;
    private static final int MAX_MAP_ENTRIES = 64;
    private static final int MAX_VALUE_LENGTH = 8192;
    private static final int MAX_URL_LENGTH = 2048;
    private static final int MAX_COMMAND_LENGTH = 512;
    private static final int MAX_CWD_LENGTH = 1024;

    private static final Pattern VALID_ID_PATTERN =
            Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$");
    private static final Pattern VALID_ENV_KEY_PATTERN =
            Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,63}$");
    private static final Pattern VALID_HEADER_KEY_PATTERN =
            Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private static final Set<String> FORBIDDEN_KEYS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    ".", "..", "__proto__", "constructor", "prototype"
            )));

    private static final Set<String> ALLOWED_BARE_COMMANDS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "npx", "node", "python3", "python", "uvx"
            )));

    private static final Set<String> BLOCKED_SHELL_NAMES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "sh", "bash", "dash", "ash", "zsh", "ksh", "csh", "tcsh", "fish",
                    "su", "sudo", "rish", "env", "xargs"
            )));

    private static final Set<String> LOOPBACK_HOSTS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "127.0.0.1", "localhost", "::1", "[::1]"
            )));

    private static final Set<String> DANGEROUS_ENV_KEYS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "PATH", "LD_PRELOAD", "LD_LIBRARY_PATH", "NODE_OPTIONS",
                    "PYTHONPATH", "PYTHONSTARTUP", "BASH_ENV", "ENV",
                    "IFS", "PERL5OPT", "RUBYOPT", "UV_PYTHON"
            )));

    private static final Pattern SENSITIVE_FLAG_EQUALS = Pattern.compile(
            "(?i)^((?:--?(?:[a-z0-9_-]*(?:api[-_]?key|access[-_]?token|auth[-_]?token|"
                    + "refresh[-_]?token|client[-_]?secret|private[-_]?key|bearer|"
                    + "token|secret|password|passwd|auth|credential|dsn|"
                    + "connection[-_]?string|database[-_]?url|db[-_]?url|headers?)[a-z0-9_-]*|"
                    + "(?:[a-z0-9_-]*[-_])?(?:key|pwd|pat|sig|signature|cookie|session)(?:[-_][a-z0-9_-]*)?)|(?-i:-H))=)(.*)$");

    private static final Pattern SENSITIVE_FLAG_NAME = Pattern.compile(
            "(?i)^(--?(?:[a-z0-9_-]*(?:api[-_]?key|access[-_]?token|auth[-_]?token|"
                    + "refresh[-_]?token|client[-_]?secret|private[-_]?key|bearer|"
                    + "token|secret|password|passwd|auth|credential|dsn|"
                    + "connection[-_]?string|database[-_]?url|db[-_]?url|headers?)[a-z0-9_-]*|"
                    + "(?:[a-z0-9_-]*[-_])?(?:key|pwd|pat|sig|signature|cookie|session)(?:[-_][a-z0-9_-]*)?)|(?-i:-H))$");

    private static final Pattern SENSITIVE_ENV_STYLE_ARG = Pattern.compile(
            "(?i)^([A-Za-z_][A-Za-z0-9_]*(?:KEY|TOKEN|SECRET|PASSWORD|PASSWD|PWD|PAT|AUTH|CREDENTIAL|COOKIE|SESSION|SIGNATURE)[A-Za-z0-9_]*=)(.+)$");

    private static final Pattern DATABASE_URI_PATTERN = Pattern.compile(
            "(?i)^(postgres(?:ql)?|mysql|mariadb|mongodb(?:\\+srv)?|rediss?|amqps?|mssql|sqlserver)://.+$");

    private static final Pattern EMBEDDED_DATABASE_URI_PATTERN = Pattern.compile(
            "(?i)(postgres(?:ql)?|mysql|mariadb|mongodb(?:\\+srv)?|rediss?|amqps?|mssql|sqlserver)://[^\\s\"']+");

    private static final Pattern EMBEDDED_WEB_URL_PATTERN = Pattern.compile(
            "(?i)(?:https?|wss?)://[^\\s\"'<>}\\]]+");

    private static final Pattern URI_USERINFO_PATTERN = Pattern.compile(
            "(?i)^([a-z][a-z0-9+.-]*://)([^/?#\\s]+)@(.*)$");

    private static final Pattern EMBEDDED_URI_USERINFO_PATTERN = Pattern.compile(
            "(?i)([a-z][a-z0-9+.-]*://)([^/?#\\s]+)@");

    private static final Pattern AUTH_HEADER_PATTERN = Pattern.compile(
            "(?i)^((?:(?:proxy-)?authorization|cookie|set-cookie|x-[a-z0-9_-]*(?:key|token|secret|auth)[a-z0-9_-]*)\\s*:\\s*)(.+)$");

    private static final Pattern BEARER_TOKEN_PATTERN = Pattern.compile(
            "(?i)(\\bBearer\\s+)([^\\s,;]+)");

    private static final Pattern SENSITIVE_QUERY_KEY_PATTERN = Pattern.compile(
            "(?i)(?:key|token|secret|auth|password|passwd|pwd|pat|sig|signature|credential|bearer|session|cookie)");

    private static final Pattern JSON_SYNTAX_CHAR_POS = Pattern.compile("at character (\\d+)");

    interface WarnLogger {
        void warn(String message);
    }

    static volatile WarnLogger testWarnLogger = null;

    private McpConfigManager() {
    }

    static File getMcpConfigFile(File filesDir) {
        return new File(filesDir, ".gemini/config/mcp_config.json");
    }

    static String safeOptString(JSONObject obj, String key, String fallback) {
        if (obj == null || key == null || !obj.has(key) || obj.isNull(key)) {
            return fallback;
        }
        Object v = obj.opt(key);
        return v instanceof String ? (String) v : fallback;
    }

    /**
     * Populates {@code mcpServers} and redacted {@code mcpDetails} on {@code outResp}.
     * Never exposes raw {@code env}, {@code headers}, inline secret args, or secret query params.
     */
    static void appendInstalledMcpFields(File filesDir, JSONObject outResp) throws JSONException {
        JSONArray serverIds = new JSONArray();
        JSONArray details = new JSONArray();
        if (filesDir == null) {
            outResp.put("mcpServers", serverIds);
            outResp.put("mcpDetails", details);
            return;
        }
        synchronized (MCP_CONFIG_LOCK) {
            File configFile = getMcpConfigFile(filesDir);
            if (!configFile.isFile()) {
                outResp.put("mcpServers", serverIds);
                outResp.put("mcpDetails", details);
                return;
            }
            try {
                JSONObject root = readConfigObjectOrEmpty(configFile, false);
                JSONObject servers = root.optJSONObject("mcpServers");
                if (servers != null) {
                    List<String> ids = new ArrayList<>();
                    Iterator<?> it = servers.keys();
                    while (it.hasNext()) {
                        String id = String.valueOf(it.next());
                        if (servers.optJSONObject(id) != null) {
                            ids.add(id);
                        }
                    }
                    Collections.sort(ids);
                    for (String id : ids) {
                        JSONObject entry = servers.optJSONObject(id);
                        if (entry == null) {
                            continue;
                        }
                        serverIds.put(id);
                        details.put(buildRedactedMcpDetail(id, entry));
                    }
                }
            } catch (JSONException e) {
                logWarn("Failed reading mcp_config.json: " + sanitizeJsonParseError(e));
            } catch (Exception e) {
                logWarn("Failed reading mcp_config.json (" + e.getClass().getSimpleName() + ")");
            }
        }
        outResp.put("mcpServers", serverIds);
        outResp.put("mcpDetails", details);
    }

    /**
     * Synchronous handler for {@code kind == "mcp"} requests routed via
     * {@link CatalogueManager#installAsync}.
     */
    static String handleMcpRequest(File filesDir, JSONObject req) {
        if (filesDir == null) {
            return errorResponse("App files directory unavailable");
        }
        if (req == null) {
            return errorResponse("Empty MCP request");
        }
        String rawId = safeOptString(req, "id", "");
        if (!isValidMcpId(rawId)) {
            return errorResponse("Invalid MCP server id");
        }
        String id = rawId;
        String action = safeOptString(req, "mcpAction", "install").trim().toLowerCase(Locale.US);
        if (action.isEmpty()) {
            action = "install";
        }

        synchronized (MCP_CONFIG_LOCK) {
            try {
                if ("install".equals(action)) {
                    return handleInstallOrUpdate(filesDir, id, req);
                } else if ("toggle".equals(action)) {
                    return handleToggle(filesDir, id, req);
                } else if ("uninstall".equals(action)) {
                    return handleUninstall(filesDir, id);
                } else {
                    return errorResponse("Unsupported mcpAction: " + action);
                }
            } catch (IllegalArgumentException e) {
                return errorResponse(e.getMessage());
            } catch (JSONException e) {
                String safeDetail = sanitizeJsonParseError(e);
                logWarn("MCP action " + action + " failed for " + id + ": " + safeDetail);
                return errorResponse("MCP operation failed: " + safeDetail);
            } catch (Exception e) {
                String safeMsg = (e instanceof IOException && e.getMessage() != null && !e.getMessage().isEmpty())
                        ? e.getMessage()
                        : e.getClass().getSimpleName();
                logWarn("MCP action " + action + " failed for " + id + ": " + safeMsg);
                String msg = e.getMessage();
                return errorResponse(msg != null && !msg.isEmpty() ? msg : "MCP operation failed");
            }
        }
    }

    private static String handleInstallOrUpdate(File filesDir, String id, JSONObject req)
            throws IOException, JSONException {
        File configFile = getMcpConfigFile(filesDir);
        JSONObject root = readConfigObjectOrEmpty(configFile, true);
        JSONObject servers = getOrCreateServersObject(root);
        JSONObject existing = servers.optJSONObject(id);
        JSONObject updated = existing != null ? deepCopyObject(existing) : new JSONObject();

        String transport = safeOptString(req, "transport", "").trim().toLowerCase(Locale.US);
        if (transport.isEmpty()) {
            String probeUrl = safeOptString(req, "serverUrl", "").trim();
            String probeCmd = safeOptString(req, "command", "").trim();
            if (!probeUrl.isEmpty()) {
                transport = "remote";
            } else if (!probeCmd.isEmpty()) {
                transport = "stdio";
            } else {
                throw new IllegalArgumentException("Missing MCP transport (expected stdio or remote)");
            }
        }

        if ("remote".equals(transport)) {
            String serverUrl = validateMcpServerUrl(safeOptString(req, "serverUrl", ""));
            JSONObject existingHeaders = existing != null ? existing.optJSONObject("headers") : null;
            JSONObject mergedHeaders = mergeSecretMap(
                    existingHeaders,
                    req,
                    "headers",
                    "clearHeaderKeys",
                    VALID_HEADER_KEY_PATTERN,
                    "header"
            );

            // Clean stdio-only & legacy url keys; preserve extra/unknown fields.
            updated.remove("command");
            updated.remove("args");
            updated.remove("env");
            updated.remove("cwd");
            updated.remove("url");
            updated.put("serverUrl", serverUrl);
            if (mergedHeaders.length() > 0) {
                updated.put("headers", mergedHeaders);
            } else {
                updated.remove("headers");
            }
        } else if ("stdio".equals(transport)) {
            String command = validateMcpCommand(filesDir, safeOptString(req, "command", ""));
            JSONArray existingArgs = existing != null ? existing.optJSONArray("args") : null;
            JSONArray mergedArgs = mergeArgs(existingArgs, req);

            JSONObject existingEnv = existing != null ? existing.optJSONObject("env") : null;
            JSONObject mergedEnv = mergeSecretMap(
                    existingEnv,
                    req,
                    "env",
                    "clearEnvKeys",
                    VALID_ENV_KEY_PATTERN,
                    "env"
            );

            // Clean remote-only & legacy url keys if converting from remote -> stdio; preserve extra/unknown fields.
            updated.remove("serverUrl");
            updated.remove("url");
            updated.remove("headers");
            updated.put("command", command);
            if (mergedArgs != null) {
                updated.put("args", mergedArgs);
            }
            if (mergedEnv.length() > 0) {
                updated.put("env", mergedEnv);
            } else {
                updated.remove("env");
            }

            if (req.has("cwd")) {
                if (req.isNull("cwd")) {
                    updated.remove("cwd");
                } else {
                    Object cwdObj = req.opt("cwd");
                    if (!(cwdObj instanceof String)) {
                        throw new IllegalArgumentException("Invalid cwd value");
                    }
                    String cwd = validateCwd((String) cwdObj);
                    if (!cwd.isEmpty()) {
                        updated.put("cwd", cwd);
                    } else {
                        updated.remove("cwd");
                    }
                }
            }
        } else {
            throw new IllegalArgumentException("Unsupported MCP transport: " + transport);
        }

        if (req.has("disabled") && !req.isNull("disabled")) {
            Object dObj = req.opt("disabled");
            if (!(dObj instanceof Boolean)) {
                throw new IllegalArgumentException("disabled must be a boolean");
            }
            updated.put("disabled", ((Boolean) dObj).booleanValue());
        }

        servers.put(id, updated);
        root.put("mcpServers", servers);
        writeMcpConfigAtomically(configFile, root.toString(2) + "\n");

        return successResponse("install", id, buildRedactedMcpDetail(id, updated));
    }

    private static String handleToggle(File filesDir, String id, JSONObject req)
            throws IOException, JSONException {
        if (!req.has("enabled") || req.isNull("enabled") || !(req.opt("enabled") instanceof Boolean)) {
            throw new IllegalArgumentException("Toggle requires boolean 'enabled' field");
        }
        boolean enabled = ((Boolean) req.opt("enabled")).booleanValue();

        File configFile = getMcpConfigFile(filesDir);
        if (!configFile.isFile()) {
            throw new IllegalArgumentException("MCP server not found: " + id);
        }
        JSONObject root = readConfigObjectOrEmpty(configFile, true);
        JSONObject servers = getOrCreateServersObject(root);
        JSONObject existing = servers.optJSONObject(id);
        if (existing == null) {
            throw new IllegalArgumentException("MCP server not found: " + id);
        }

        JSONObject updated = deepCopyObject(existing);
        updated.put("disabled", !enabled);
        servers.put(id, updated);
        root.put("mcpServers", servers);
        writeMcpConfigAtomically(configFile, root.toString(2) + "\n");

        return successResponse("toggle", id, buildRedactedMcpDetail(id, updated));
    }

    private static String handleUninstall(File filesDir, String id)
            throws IOException, JSONException {
        File configFile = getMcpConfigFile(filesDir);
        if (!configFile.isFile()) {
            return successResponse("uninstall", id, null);
        }
        JSONObject root = readConfigObjectOrEmpty(configFile, true);
        JSONObject servers = root.optJSONObject("mcpServers");
        if (servers != null && servers.has(id)) {
            servers.remove(id);
            root.put("mcpServers", servers);
            writeMcpConfigAtomically(configFile, root.toString(2) + "\n");
        }
        return successResponse("uninstall", id, null);
    }

    static boolean isValidMcpId(String id) {
        if (id == null || id.isEmpty() || id.length() > 64) {
            return false;
        }
        if (containsControlChar(id) || id.contains("..")) {
            return false;
        }
        if (FORBIDDEN_KEYS.contains(id.toLowerCase(Locale.US))) {
            return false;
        }
        return VALID_ID_PATTERN.matcher(id).matches();
    }

    static String validateMcpCommand(File filesDir, String rawCommand) throws IOException {
        if (rawCommand == null || rawCommand.isEmpty()) {
            throw new IllegalArgumentException("Missing MCP command");
        }
        if (containsControlChar(rawCommand)) {
            throw new IllegalArgumentException("MCP command contains control characters");
        }
        String cmd = rawCommand.trim();
        if (cmd.isEmpty() || cmd.length() > MAX_COMMAND_LENGTH) {
            throw new IllegalArgumentException("Invalid MCP command length");
        }
        for (int i = 0; i < cmd.length(); i++) {
            char c = cmd.charAt(i);
            if (c <= 0x20 || c == 0x7f
                    || c == ';' || c == '|' || c == '&' || c == '$' || c == '`'
                    || c == '(' || c == ')' || c == '<' || c == '>' || c == '*'
                    || c == '?' || c == '\'' || c == '"' || c == '\\') {
                throw new IllegalArgumentException("MCP command contains unsafe characters");
            }
        }
        if (ALLOWED_BARE_COMMANDS.contains(cmd)) {
            return cmd;
        }
        if (!cmd.startsWith("/") || cmd.endsWith("/") || cmd.contains("..")) {
            throw new IllegalArgumentException("MCP command is not allowlisted: " + cmd);
        }
        if (filesDir == null) {
            throw new IllegalArgumentException("Cannot validate absolute MCP command path");
        }
        File cmdFile = new File(cmd);
        String baseName = cmdFile.getName().toLowerCase(Locale.US);
        if (baseName.isEmpty() || BLOCKED_SHELL_NAMES.contains(baseName)) {
            throw new IllegalArgumentException("Shell commands are not allowed for MCP: " + baseName);
        }
        File canonCmd = cmdFile.getCanonicalFile();
        String canonBase = canonCmd.getName().toLowerCase(Locale.US);
        if (canonBase.isEmpty() || BLOCKED_SHELL_NAMES.contains(canonBase)) {
            throw new IllegalArgumentException("Resolved shell command is not allowed for MCP");
        }
        if (canonCmd.isDirectory()) {
            throw new IllegalArgumentException("MCP command must not be a directory");
        }

        File usrBin = new File(filesDir, "usr/bin");
        File runtimeBin = new File(filesDir, "runtime/bin");
        boolean inUsrBin = PathSafety.isInside(usrBin, cmdFile)
                && !canonCmd.equals(usrBin.getCanonicalFile());
        boolean inRuntimeBin = PathSafety.isInside(runtimeBin, cmdFile)
                && !canonCmd.equals(runtimeBin.getCanonicalFile());
        if (!inUsrBin && !inRuntimeBin) {
            throw new IllegalArgumentException("MCP command path outside allowed bin directories");
        }
        return cmd;
    }

    static String validateMcpServerUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) {
            throw new IllegalArgumentException("Missing MCP serverUrl");
        }
        if (containsControlChar(rawUrl)) {
            throw new IllegalArgumentException("MCP serverUrl contains control characters");
        }
        String u = rawUrl.trim();
        if (u.isEmpty() || u.length() > MAX_URL_LENGTH) {
            throw new IllegalArgumentException("Invalid MCP serverUrl length");
        }
        for (int i = 0; i < u.length(); i++) {
            char c = u.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '\\') {
                throw new IllegalArgumentException("MCP serverUrl contains unsafe characters");
            }
        }

        final URI uri;
        try {
            uri = new URI(u);
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid MCP serverUrl format");
        }
        String scheme = uri.getScheme();
        if (scheme == null) {
            throw new IllegalArgumentException("MCP serverUrl missing scheme");
        }
        String lowerScheme = scheme.toLowerCase(Locale.US);
        if (!"https".equals(lowerScheme) && !"http".equals(lowerScheme)) {
            throw new IllegalArgumentException("Only HTTPS (or loopback HTTP) MCP serverUrl is allowed");
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("Embedded credentials in MCP serverUrl are not allowed");
        }
        String host = uri.getHost();
        if (host == null || host.trim().isEmpty() || host.length() > 253) {
            throw new IllegalArgumentException("Invalid host in MCP serverUrl");
        }
        String lowerHost = host.toLowerCase(Locale.US);
        if ("http".equals(lowerScheme) && !LOOPBACK_HOSTS.contains(lowerHost)) {
            throw new IllegalArgumentException("HTTP MCP serverUrl is only allowed for localhost/127.0.0.1");
        }
        int port = uri.getPort();
        if (port != -1 && (port < 1 || port > 65535)) {
            throw new IllegalArgumentException("Invalid port in MCP serverUrl");
        }

        try {
            URL parsedUrl = uri.toURL();
            if (parsedUrl.getUserInfo() != null) {
                throw new IllegalArgumentException("Embedded credentials in MCP serverUrl are not allowed");
            }
            String urlHost = parsedUrl.getHost();
            if (urlHost == null || !lowerHost.equals(urlHost.toLowerCase(Locale.US))) {
                throw new IllegalArgumentException("Inconsistent host in MCP serverUrl");
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid MCP serverUrl");
        }
        return u;
    }

    static String validateCwd(String rawCwd) {
        if (rawCwd == null) {
            return "";
        }
        if (containsControlChar(rawCwd)) {
            throw new IllegalArgumentException("MCP cwd contains control characters");
        }
        String cwd = rawCwd.trim();
        if (cwd.isEmpty()) {
            return "";
        }
        if (cwd.length() > MAX_CWD_LENGTH) {
            throw new IllegalArgumentException("MCP cwd exceeds maximum length");
        }
        if (!cwd.startsWith("/") || cwd.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("MCP cwd must be an absolute path");
        }
        String[] parts = cwd.split("/", -1);
        StringBuilder normalized = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            String seg = parts[i];
            if (seg.isEmpty()) {
                continue;
            }
            if (".".equals(seg) || "..".equals(seg)) {
                throw new IllegalArgumentException("MCP cwd must be a normalized path without '.' or '..'");
            }
            normalized.append('/').append(seg);
        }
        return normalized.length() == 0 ? "/" : normalized.toString();
    }

    private static JSONArray mergeArgs(JSONArray existingArgs, JSONObject req) throws JSONException {
        if (!req.has("args") || req.isNull("args")) {
            return existingArgs != null ? new JSONArray(existingArgs.toString()) : null;
        }
        Object rawObj = req.opt("args");
        if (!(rawObj instanceof JSONArray)) {
            throw new IllegalArgumentException("MCP args must be an array");
        }
        JSONArray incoming = (JSONArray) rawObj;
        if (incoming.length() > MAX_ARGS_COUNT) {
            throw new IllegalArgumentException("MCP args exceeds maximum count (" + MAX_ARGS_COUNT + ")");
        }
        JSONArray out = new JSONArray();
        for (int i = 0; i < incoming.length(); i++) {
            if (incoming.isNull(i) || !(incoming.opt(i) instanceof String)) {
                throw new IllegalArgumentException("MCP arg at index " + i + " must be a string");
            }
            String arg = incoming.getString(i);
            if (arg.length() > MAX_ARG_LENGTH) {
                throw new IllegalArgumentException("MCP arg at index " + i + " exceeds maximum length");
            }
            if (containsControlChar(arg)) {
                throw new IllegalArgumentException("MCP arg at index " + i + " contains control characters");
            }
            if (KEEP_EXISTING_SENTINEL.equals(arg)) {
                if (existingArgs != null && i < existingArgs.length()
                        && !existingArgs.isNull(i) && (existingArgs.opt(i) instanceof String)) {
                    out.put(existingArgs.getString(i));
                } else {
                    throw new IllegalArgumentException(
                            "Cannot keep existing argument at index " + i + ": no existing value");
                }
            } else if (arg.endsWith("=" + KEEP_EXISTING_SENTINEL)) {
                String prefix = arg.substring(0, arg.length() - KEEP_EXISTING_SENTINEL.length());
                if (existingArgs != null && i < existingArgs.length()
                        && !existingArgs.isNull(i) && (existingArgs.opt(i) instanceof String)
                        && existingArgs.getString(i).startsWith(prefix)) {
                    out.put(existingArgs.getString(i));
                } else {
                    throw new IllegalArgumentException(
                            "Cannot keep existing flag argument at index " + i + ": no matching existing value");
                }
            } else if (arg.contains(KEEP_EXISTING_SENTINEL)) {
                throw new IllegalArgumentException("Invalid keep-existing sentinel in arg at index " + i);
            } else {
                out.put(arg);
            }
        }
        return out;
    }

    private static JSONObject mergeSecretMap(JSONObject existingMap,
                                             JSONObject req,
                                             String mapKey,
                                             String clearKeysField,
                                             Pattern keyPattern,
                                             String label) throws JSONException {
        JSONObject merged = existingMap != null ? deepCopyObject(existingMap) : new JSONObject();

        Set<String> cleared = new HashSet<>();
        if (req.has(clearKeysField) && !req.isNull(clearKeysField)) {
            Object clearObj = req.opt(clearKeysField);
            if (!(clearObj instanceof JSONArray)) {
                throw new IllegalArgumentException(clearKeysField + " must be an array");
            }
            JSONArray clearArr = (JSONArray) clearObj;
            for (int i = 0; i < clearArr.length(); i++) {
                if (clearArr.isNull(i) || !(clearArr.opt(i) instanceof String)) {
                    continue;
                }
                String ck = clearArr.getString(i);
                merged.remove(ck);
                cleared.add(ck);
            }
        }

        if (req.has(mapKey) && !req.isNull(mapKey)) {
            Object incomingObj = req.opt(mapKey);
            if (!(incomingObj instanceof JSONObject)) {
                throw new IllegalArgumentException("MCP " + mapKey + " must be an object");
            }
            JSONObject incoming = (JSONObject) incomingObj;
            Iterator<?> it = incoming.keys();
            while (it.hasNext()) {
                String key = String.valueOf(it.next());
                if (containsControlChar(key)
                        || FORBIDDEN_KEYS.contains(key.toLowerCase(Locale.US))
                        || !keyPattern.matcher(key).matches()) {
                    throw new IllegalArgumentException("Invalid MCP " + label + " key: " + key);
                }
                if ("env".equals(mapKey) && isDangerousEnvKey(key)) {
                    throw new IllegalArgumentException("Dangerous MCP env key is not allowed: " + key);
                }
                if (incoming.isNull(key) || !(incoming.opt(key) instanceof String)) {
                    throw new IllegalArgumentException("MCP " + label + " value must be a string for " + key);
                }
                String val = incoming.getString(key);
                if (val.length() > MAX_VALUE_LENGTH) {
                    throw new IllegalArgumentException("MCP " + label + " value exceeds maximum length for " + key);
                }
                if (val.indexOf('\0') >= 0 || val.indexOf('\r') >= 0 || val.indexOf('\n') >= 0) {
                    throw new IllegalArgumentException("MCP " + label + " value contains control characters for " + key);
                }
                if (val.isEmpty() || KEEP_EXISTING_SENTINEL.equals(val)) {
                    if (existingMap != null && existingMap.has(key) && !existingMap.isNull(key)
                            && !cleared.contains(key)) {
                        merged.put(key, safeOptString(existingMap, key, ""));
                    } else {
                        merged.remove(key);
                    }
                } else {
                    merged.put(key, val);
                }
            }
        }

        if (merged.length() > MAX_MAP_ENTRIES) {
            throw new IllegalArgumentException("MCP " + mapKey + " exceeds maximum count (" + MAX_MAP_ENTRIES + ")");
        }
        return merged;
    }

    static JSONObject buildRedactedMcpDetail(String id, JSONObject entry) throws JSONException {
        JSONObject detail = new JSONObject();
        String explicitName = safeOptString(entry, "name", "").trim();
        String name = explicitName.isEmpty() ? id : explicitName;
        String rawServerUrl = safeOptString(entry, "serverUrl", "").trim();
        if (rawServerUrl.isEmpty()) {
            rawServerUrl = safeOptString(entry, "url", "").trim();
        }
        String command = safeOptString(entry, "command", "").trim();
        String transport = !rawServerUrl.isEmpty() ? "remote" : "stdio";

        String redactedUrl = rawServerUrl.isEmpty() ? "" : redactServerUrl(rawServerUrl);
        JSONArray redactedArgs = redactArgs(entry.optJSONArray("args"));

        List<String> envKeys = new ArrayList<>();
        int envConfiguredCount = 0;
        JSONObject envObj = entry.optJSONObject("env");
        if (envObj != null) {
            Iterator<?> it = envObj.keys();
            while (it.hasNext()) {
                String k = String.valueOf(it.next());
                envKeys.add(k);
                String v = safeOptString(envObj, k, "");
                if (!v.isEmpty()) {
                    envConfiguredCount++;
                }
            }
            Collections.sort(envKeys);
        }

        List<String> headerKeys = new ArrayList<>();
        int headerConfiguredCount = 0;
        JSONObject headersObj = entry.optJSONObject("headers");
        if (headersObj != null) {
            Iterator<?> it = headersObj.keys();
            while (it.hasNext()) {
                String k = String.valueOf(it.next());
                headerKeys.add(k);
                String v = safeOptString(headersObj, k, "");
                if (!v.isEmpty()) {
                    headerConfiguredCount++;
                }
            }
            Collections.sort(headerKeys);
        }

        JSONArray disabledTools = new JSONArray();
        JSONArray rawDisabledTools = entry.optJSONArray("disabledTools");
        if (rawDisabledTools != null) {
            for (int i = 0; i < rawDisabledTools.length(); i++) {
                if (!rawDisabledTools.isNull(i) && rawDisabledTools.opt(i) instanceof String) {
                    disabledTools.put(rawDisabledTools.getString(i));
                }
            }
        }

        List<String> redactedArgsList = new ArrayList<>();
        for (int i = 0; i < redactedArgs.length(); i++) {
            redactedArgsList.add(redactedArgs.optString(i, ""));
        }
        String explicitCategory = safeOptString(entry, "category", "").trim();
        List<String> tags = CatalogueManager.extractManifestTags(entry);
        String category = CatalogueManager.detectCategory(
                explicitCategory,
                id,
                name,
                "",
                tags,
                command,
                redactedArgsList,
                redactedUrl,
                null,
                null,
                safeOptString(entry, "description", "")
        );

        detail.put("id", id);
        detail.put("name", name);
        detail.put("transport", transport);
        detail.put("command", command);
        detail.put("args", redactedArgs);
        detail.put("serverUrl", redactedUrl);
        detail.put("disabled", entry.optBoolean("disabled", false));
        detail.put("disabledTools", disabledTools);
        detail.put("envKeys", toJsonArray(envKeys));
        detail.put("headerKeys", toJsonArray(headerKeys));
        detail.put("envConfiguredCount", envConfiguredCount);
        detail.put("headerConfiguredCount", headerConfiguredCount);
        detail.put("category", category);
        detail.put("tags", toJsonArray(tags));
        return detail;
    }

    static JSONArray redactArgs(JSONArray rawArgs) {
        JSONArray out = new JSONArray();
        if (rawArgs == null) {
            return out;
        }
        boolean redactNextValue = false;
        for (int i = 0; i < rawArgs.length(); i++) {
            if (rawArgs.isNull(i) || !(rawArgs.opt(i) instanceof String)) {
                redactNextValue = false;
                continue;
            }
            String arg = rawArgs.optString(i, "");
            if (redactNextValue) {
                redactNextValue = false;
                if (!arg.startsWith("--")) {
                    out.put(REDACTED_PLACEHOLDER);
                    continue;
                }
            }
            if (SENSITIVE_FLAG_NAME.matcher(arg).matches()) {
                redactNextValue = true;
                out.put(arg);
                continue;
            }
            out.put(redactSingleArg(arg));
        }
        return out;
    }

    static String redactSingleArg(String arg) {
        if (arg == null || arg.isEmpty()) {
            return "";
        }
        Matcher flagEq = SENSITIVE_FLAG_EQUALS.matcher(arg);
        if (flagEq.matches()) {
            return flagEq.group(1) + REDACTED_PLACEHOLDER;
        }
        Matcher dbUri = DATABASE_URI_PATTERN.matcher(arg);
        if (dbUri.matches()) {
            return dbUri.group(1) + "://" + REDACTED_PLACEHOLDER;
        }
        Matcher envStyle = SENSITIVE_ENV_STYLE_ARG.matcher(arg);
        if (envStyle.matches()) {
            return envStyle.group(1) + REDACTED_PLACEHOLDER;
        }
        Matcher authHdr = AUTH_HEADER_PATTERN.matcher(arg);
        if (authHdr.matches()) {
            return authHdr.group(1) + REDACTED_PLACEHOLDER;
        }
        if (URI_USERINFO_PATTERN.matcher(arg).matches()) {
            return redactServerUrl(arg);
        }
        if (startsWithWebSchemeIgnoreCase(arg)) {
            return redactServerUrl(arg);
        }
        if (arg.startsWith("-")) {
            int eq = arg.indexOf('=');
            if (eq > 1 && eq + 1 < arg.length()) {
                String prefix = arg.substring(0, eq + 1);
                String rhs = arg.substring(eq + 1);
                if (DATABASE_URI_PATTERN.matcher(rhs).matches()
                        || URI_USERINFO_PATTERN.matcher(rhs).matches()
                        || startsWithWebSchemeIgnoreCase(rhs)) {
                    return prefix + redactServerUrl(rhs);
                }
            }
        }
        String result = arg;
        if (EMBEDDED_DATABASE_URI_PATTERN.matcher(result).find()) {
            result = EMBEDDED_DATABASE_URI_PATTERN.matcher(result).replaceAll("$1://" + REDACTED_PLACEHOLDER);
        }
        if (EMBEDDED_WEB_URL_PATTERN.matcher(result).find()) {
            Matcher m = EMBEDDED_WEB_URL_PATTERN.matcher(result);
            StringBuffer sb = new StringBuffer();
            while (m.find()) {
                m.appendReplacement(sb, Matcher.quoteReplacement(redactServerUrl(m.group())));
            }
            m.appendTail(sb);
            result = sb.toString();
        }
        if (EMBEDDED_URI_USERINFO_PATTERN.matcher(result).find()) {
            result = EMBEDDED_URI_USERINFO_PATTERN.matcher(result).replaceAll("$1" + REDACTED_PLACEHOLDER + "@");
        }
        if (BEARER_TOKEN_PATTERN.matcher(result).find()) {
            result = BEARER_TOKEN_PATTERN.matcher(result).replaceAll("$1" + REDACTED_PLACEHOLDER);
        }
        return result;
    }

    static boolean isDangerousEnvKey(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        return DANGEROUS_ENV_KEYS.contains(key)
                || key.startsWith("LD_")
                || key.startsWith("DYLD_")
                || key.startsWith("PYTHON");
    }

    static String sanitizeJsonParseError(JSONException e) {
        if (e == null) {
            return "malformed JSON (JSONException)";
        }
        String rawMsg = e.getMessage();
        if (rawMsg != null) {
            Matcher m = JSON_SYNTAX_CHAR_POS.matcher(rawMsg);
            if (m.find()) {
                return "malformed JSON (JSONException at character " + m.group(1) + ")";
            }
        }
        return "malformed JSON (" + e.getClass().getSimpleName() + ")";
    }

    private static boolean startsWithWebSchemeIgnoreCase(String s) {
        if (s == null) {
            return false;
        }
        return s.regionMatches(true, 0, "https://", 0, 8)
                || s.regionMatches(true, 0, "http://", 0, 7)
                || s.regionMatches(true, 0, "wss://", 0, 6)
                || s.regionMatches(true, 0, "ws://", 0, 5);
    }

    static String redactServerUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) {
            return "";
        }
        Matcher dbUri = DATABASE_URI_PATTERN.matcher(rawUrl);
        if (dbUri.matches()) {
            return dbUri.group(1) + "://" + REDACTED_PLACEHOLDER;
        }

        String working = rawUrl;
        // Strip/mask embedded userinfo before splitting query/fragment
        Matcher userInfo = URI_USERINFO_PATTERN.matcher(working);
        if (userInfo.matches()) {
            working = userInfo.group(1) + REDACTED_PLACEHOLDER + "@" + userInfo.group(3);
        }

        String fragment = "";
        int hashIdx = working.indexOf('#');
        if (hashIdx >= 0) {
            fragment = working.substring(hashIdx + 1);
            working = working.substring(0, hashIdx);
            if (!fragment.isEmpty()) {
                fragment = "#" + redactQueryLikeParams(fragment);
            } else {
                fragment = "#";
            }
        }

        int qIdx = working.indexOf('?');
        if (qIdx < 0) {
            return working + fragment;
        }
        String base = working.substring(0, qIdx);
        String query = working.substring(qIdx + 1);
        return base + "?" + redactQueryLikeParams(query) + fragment;
    }

    private static String redactQueryLikeParams(String query) {
        if (query == null || query.isEmpty()) {
            return "";
        }
        String[] parts = query.split("&", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                sb.append('&');
            }
            String part = parts[i];
            int eq = part.indexOf('=');
            if (eq > 0) {
                String k = part.substring(0, eq);
                if (SENSITIVE_QUERY_KEY_PATTERN.matcher(k).find()) {
                    sb.append(k).append('=').append(REDACTED_PLACEHOLDER);
                } else {
                    sb.append(part);
                }
            } else {
                sb.append(part);
            }
        }
        return sb.toString();
    }

    /**
     * Atomically writes {@code mcp_config.json} with strict {@code 0600} permissions:
     * creates sibling temp file, applies {@code Os.chmod(tmp, 0600)} + Java owner-only fallback
     * BEFORE writing bytes, flushes + fsyncs, re-applies {@code 0600}, renames atomically,
     * and deletes temp on any failure.
     */
    static void writeMcpConfigAtomically(File target, String content) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Cannot create MCP config directory: " + parent);
        }
        File tmp = new File(parent, target.getName() + "." + UUID.randomUUID().toString() + ".tmp");
        boolean renamed = false;
        try {
            if (!tmp.createNewFile()) {
                throw new IOException("Temp MCP config file already exists: " + tmp.getName());
            }
            // Enforce owner-only 0600 BEFORE writing any secret bytes
            applyOwnerOnly0600(tmp);

            byte[] bytes = content.getBytes(UTF_8);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(bytes);
                out.flush();
                out.getFD().sync();
            }

            // Re-apply 0600 before atomic replace
            applyOwnerOnly0600(tmp);

            if (!tmp.renameTo(target)) {
                throw new IOException("Atomic rename failed for " + target.getName());
            }
            renamed = true;
        } finally {
            if (!renamed && tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    private static void applyOwnerOnly0600(File file) {
        boolean chmodSucceeded = false;
        try {
            Os.chmod(file.getAbsolutePath(), 0600);
            chmodSucceeded = true;
        } catch (Throwable ignored) {
            // Pure-JVM android.jar stub throws RuntimeException("Stub!") or ErrnoException
        }
        if (!chmodSucceeded) {
            // Clear all group/other/exec bits first, then grant owner read+write only (0600)
            file.setReadable(false, false);
            file.setWritable(false, false);
            file.setExecutable(false, false);
            file.setReadable(true, true);
            file.setWritable(true, true);
        }
    }

    private static JSONObject readConfigObjectOrEmpty(File configFile, boolean failOnCorrupt)
            throws IOException, JSONException {
        if (!configFile.isFile()) {
            return new JSONObject();
        }
        String raw = readBoundedUtf8Strict(configFile, MAX_MCP_CONFIG_BYTES);
        if (raw.trim().isEmpty()) {
            return new JSONObject();
        }
        try {
            return new JSONObject(raw);
        } catch (JSONException e) {
            String safeDetail = sanitizeJsonParseError(e);
            if (failOnCorrupt) {
                throw new IOException("Existing mcp_config.json is " + safeDetail + "; refusing to overwrite");
            }
            throw new JSONException("mcp_config.json is " + safeDetail);
        }
    }

    private static JSONObject getOrCreateServersObject(JSONObject root) throws JSONException {
        if (!root.has("mcpServers") || root.isNull("mcpServers")) {
            JSONObject created = new JSONObject();
            root.put("mcpServers", created);
            return created;
        }
        Object existing = root.opt("mcpServers");
        if (!(existing instanceof JSONObject)) {
            throw new IllegalArgumentException("Existing mcp_config.json has non-object mcpServers field");
        }
        return (JSONObject) existing;
    }

    private static String readBoundedUtf8Strict(File file, int maxBytes) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    throw new IOException("mcp_config.json exceeds maximum allowed size");
                }
                baos.write(buf, 0, n);
            }
        }
        return new String(baos.toByteArray(), UTF_8);
    }

    private static JSONObject deepCopyObject(JSONObject src) throws JSONException {
        return new JSONObject(src.toString());
    }

    private static boolean containsControlChar(String s) {
        if (s == null) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return true;
            }
        }
        return false;
    }

    private static JSONArray toJsonArray(List<String> items) {
        JSONArray arr = new JSONArray();
        for (String item : items) {
            arr.put(item);
        }
        return arr;
    }

    private static String successResponse(String action, String id, JSONObject mcpDetail) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("sync", true);
            out.put("kind", "mcp");
            out.put("action", action);
            out.put("id", id);
            out.put("mcp", mcpDetail != null ? mcpDetail : JSONObject.NULL);
        } catch (Exception ignored) {
        }
        return out.toString();
    }

    private static String errorResponse(String error) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            out.put("sync", true);
            out.put("kind", "mcp");
            out.put("error", error != null ? error : "MCP request failed");
        } catch (Exception ignored) {
        }
        return out.toString();
    }

    private static void logWarn(String message) {
        WarnLogger hook = testWarnLogger;
        if (hook != null) {
            hook.warn(message);
        }
        try {
            Log.w(TAG, message);
        } catch (Throwable ignored) {
            // Pure-JVM unit tests use android.jar stubs
        }
    }
}
