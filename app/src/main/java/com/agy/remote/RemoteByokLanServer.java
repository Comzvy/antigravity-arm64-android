package com.agy.remote;

import android.content.Context;
import android.util.Log;

import com.agy.ai.CloudCodeHybridProxy;
import com.agy.core.CoreServerService;
import com.agy.core.WakeLockHolder;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Isolated opt-in LAN / Hotspot / Tailscale CloudCode BYOK bridge server (Mode B).
 *
 * <p>Security properties:
 * <ul>
 *   <li>Runs on its own ephemeral {@code 0.0.0.0:0} {@link ServerSocket} ONLY while the user
 *       explicitly enables Direct LAN Remote BYOK — never exposes {@code SystemGatewayServer}
 *       ({@code 127.0.0.1:45160}).</li>
 *   <li>Generates a fresh 32-byte (64-hex) random per-session path token on every {@link #start()}
 *       and verifies {@code /cloudcode/<token>/...} in constant time via
 *       {@link MessageDigest#isEqual(byte[], byte[])}.</li>
 *   <li>Rejects any request carrying a browser {@code Origin} or {@code Sec-Fetch-Site} header
 *       ({@code 403}) or CORS-safelisted mutating {@code Content-Type} ({@code 415}).</li>
 *   <li>Delegates stripped {@code /cloudcode/...} requests to
 *       {@link CloudCodeHybridProxy#handle(Context, String, String, Map, byte[], Socket, OutputStream, boolean)}
 *       with {@code strictOAuthPassthrough = true} so Desktop's Google OAuth token and
 *       {@code cloudaicompanionProject} are never overwritten by Android's local account state.</li>
 * </ul>
 */
public final class RemoteByokLanServer {

    private static final String TAG = "RemoteByokLanServer";
    private static final int TOKEN_BYTE_LENGTH = 32;
    private static final int BODY_READ_TIMEOUT_MS = 180_000;
    /**
     * Absolute (not per-{@code read()}) wall-clock deadline for receiving the complete pre-auth
     * request header block. A slowloris client that dribbles one byte at a time is disconnected
     * once this elapses, regardless of how many individual socket reads it stretches out.
     */
    static final int DEFAULT_PREAUTH_HEADER_DEADLINE_MS = 15_000;
    private static final int MAX_HEADER_LINE_BYTES = 16 * 1024;
    private static final int MAX_HEADERS = 128;
    static final int MAX_BODY_BYTES = 64 * 1024 * 1024;
    /**
     * Hard upper bound on concurrently served connections. The listener may be reachable on the
     * LAN before the per-session path token is validated, so an unbounded cached pool would let
     * any peer exhaust Android's thread budget. Extra connections beyond this are closed immediately.
     */
    static final int MAX_CONCURRENT_CONNECTIONS = 24;
    private static final int CLIENT_BUFFER_BYTES = 8192;

    /** Internal delegate hook for unit testing without live Google/BYOK upstreams. */
    interface RequestDelegate {
        void handle(String method,
                    String strippedPath,
                    Map<String, String> headers,
                    byte[] bodyBytes,
                    Socket clientSock,
                    OutputStream clientOut) throws IOException;
    }

    /** Represents a candidate local network interface address for priority sorting. */
    static final class InterfaceCandidate {
        final String interfaceName;
        final String hostAddress;

        InterfaceCandidate(String interfaceName, String hostAddress) {
            this.interfaceName = interfaceName != null ? interfaceName : "";
            this.hostAddress = hostAddress != null ? hostAddress : "";
        }
    }

    /** Result of validating and stripping a {@code /cloudcode/<token>/...} request target. */
    static final class PathMatchResult {
        final boolean ok;
        final int rejectStatus;
        final String rejectMessage;
        final String strippedPath;

        private PathMatchResult(boolean ok, int rejectStatus, String rejectMessage, String strippedPath) {
            this.ok = ok;
            this.rejectStatus = rejectStatus;
            this.rejectMessage = rejectMessage;
            this.strippedPath = strippedPath;
        }

        static PathMatchResult allowed(String strippedPath) {
            return new PathMatchResult(true, 200, "", strippedPath);
        }

        static PathMatchResult rejected(int status, String message) {
            return new PathMatchResult(false, status, message, "");
        }
    }

    private final Context appContext;
    private volatile InetAddress bindAddress;
    private volatile InetAddress activeBindAddress;
    private final RequestDelegate delegate;
    private final Set<Socket> activeSockets =
            Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());

    private volatile ServerSocket serverSocket;
    private volatile Thread acceptThread;
    private volatile ExecutorService connExecutor;
    private volatile boolean running = false;
    private volatile int boundPort = 0;
    private volatile String activeToken = "";
    private volatile int preAuthHeaderDeadlineMs = DEFAULT_PREAUTH_HEADER_DEADLINE_MS;

    public RemoteByokLanServer(Context context) {
        this.appContext = context != null && context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        this.bindAddress = null; // 0.0.0.0 wildcard
        this.delegate = new RequestDelegate() {
            @Override
            public void handle(String method,
                               String strippedPath,
                               Map<String, String> headers,
                               byte[] bodyBytes,
                               Socket clientSock,
                               OutputStream clientOut) {
                acquireWakeLeaseSafe();
                try {
                    CloudCodeHybridProxy.handle(
                            appContext, method, strippedPath, headers, bodyBytes, clientSock, clientOut, true);
                } finally {
                    releaseWakeLeaseSafe();
                }
            }
        };
    }

    /** Package-private constructor for pure-JVM unit tests. */
    RemoteByokLanServer(InetAddress bindAddress, RequestDelegate delegate) {
        this.appContext = null;
        this.bindAddress = bindAddress;
        this.delegate = delegate;
    }

    /**
     * Pins the listener to a specific local interface address (loopback for {@code adb reverse},
     * or the exact Wi-Fi / Hotspot / Tailscale address the user selected) instead of binding the
     * {@code 0.0.0.0} wildcard. Passing {@code null} restores wildcard binding.
     */
    public synchronized void setBindAddress(InetAddress address) {
        this.bindAddress = address;
    }

    public synchronized InetAddress getBindAddress() {
        return this.bindAddress;
    }

    /**
     * Resolves {@code selectedHost} to a local {@link InetAddress} when it refers to loopback
     * ({@code 127.0.0.0/8}, {@code ::1}, {@code localhost}) or an IP literal currently assigned to
     * an active local network interface (such as Tailscale {@code 100.64.0.0/10} or Wi-Fi LAN).
     * Returns {@code null} (meaning {@code 0.0.0.0} wildcard fallback) for non-local hostnames or
     * external/NAT addresses that cannot be bound locally.
     */
    public static InetAddress resolveLocalBindAddress(String selectedHost) {
        String clean = sanitizeLanHostOverride(selectedHost);
        if (clean == null || clean.isEmpty()) {
            return null;
        }
        try {
            if ("localhost".equalsIgnoreCase(clean)) {
                return InetAddress.getLoopbackAddress();
            }
            if (isValidIpv4(clean)) {
                int[] octets = parseIpv4Octets(clean);
                if (octets != null && octets[0] == 127) {
                    return InetAddress.getByName(clean);
                }
                return findLocalInterfaceAddress(clean);
            }
            if (isValidIpv6Literal(clean)) {
                InetAddress parsed = InetAddress.getByName(clean);
                if (parsed.isLoopbackAddress()) {
                    return parsed;
                }
                return findLocalInterfaceAddress(parsed.getHostAddress());
            }
        } catch (Throwable ignored) {
        }
        // Non-local hostname -> fall back to 0.0.0.0 wildcard
        return null;
    }

    private static InetAddress findLocalInterfaceAddress(String canonicalIp) {
        if (canonicalIp == null || canonicalIp.isEmpty()) {
            return null;
        }
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (nif == null) {
                    continue;
                }
                try {
                    if (!nif.isUp()) {
                        continue;
                    }
                } catch (Throwable ignored) {
                    continue;
                }
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs != null && addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr == null) {
                        continue;
                    }
                    String host = addr.getHostAddress();
                    if (host == null) {
                        continue;
                    }
                    int pct = host.indexOf('%');
                    if (pct >= 0) {
                        host = host.substring(0, pct);
                    }
                    if (canonicalIp.equalsIgnoreCase(host)) {
                        return addr;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Package-private: shortens the pre-auth header deadline for fast, deterministic tests. */
    void setPreAuthHeaderDeadlineMsForTest(int ms) {
        this.preAuthHeaderDeadlineMs = ms > 0 ? ms : DEFAULT_PREAUTH_HEADER_DEADLINE_MS;
    }

    /**
     * Starts the isolated LAN bridge listener on an ephemeral port with a freshly generated
     * 32-byte (64-hex) per-session path token. Idempotent while already running.
     */
    public synchronized int start() throws IOException {
        InetAddress target = bindAddress;
        boolean sameBind = (target == null)
                ? (activeBindAddress == null)
                : target.equals(activeBindAddress);
        ServerSocket existing = serverSocket;
        if (running && boundPort > 0 && existing != null && !existing.isClosed()
                && activeToken != null && !activeToken.isEmpty()) {
            if (sameBind) {
                return boundPort;
            }
            stop();
        }

        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        if (target != null) {
            ss.bind(new InetSocketAddress(target, 0), 32);
        } else {
            ss.bind(new InetSocketAddress(0), 32);
        }

        final String sessionToken = generateHexToken(TOKEN_BYTE_LENGTH);
        this.serverSocket = ss;
        this.activeBindAddress = target;
        this.boundPort = ss.getLocalPort();
        this.activeToken = sessionToken;
        this.running = true;

        // Bounded cached pool: threads are created on demand up to the cap and expire when idle,
        // but a pre-auth connection flood can never exceed MAX_CONCURRENT_CONNECTIONS threads.
        this.connExecutor = new ThreadPoolExecutor(
                0, MAX_CONCURRENT_CONNECTIONS, 30L, TimeUnit.SECONDS,
                new SynchronousQueue<Runnable>(),
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "AgyRemoteByokLanConn");
                        t.setDaemon(true);
                        return t;
                    }
                });

        final ServerSocket acceptSock = ss;
        this.acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop(acceptSock);
            }
        }, "AgyRemoteByokLanAccept");
        this.acceptThread.setDaemon(true);
        this.acceptThread.start();

        logInfo("Started isolated Remote BYOK LAN bridge on port " + this.boundPort);
        return this.boundPort;
    }

    /** Stops the LAN bridge immediately, invalidates the session token, and closes active sockets. */
    public synchronized void stop() {
        running = false;
        boundPort = 0;
        activeToken = "";
        activeBindAddress = null;

        ServerSocket ss = serverSocket;
        serverSocket = null;
        if (ss != null) {
            try {
                ss.close();
            } catch (Throwable ignored) {
            }
        }
        Thread at = acceptThread;
        acceptThread = null;
        if (at != null) {
            at.interrupt();
        }
        for (Socket s : activeSockets) {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
        activeSockets.clear();
        ExecutorService exec = connExecutor;
        connExecutor = null;
        if (exec != null) {
            exec.shutdownNow();
        }
    }

    /**
     * Stops the server only if its currently active token matches {@code expectedToken}.
     * Prevents a stale/cancelled worker thread from stopping a newer session's LAN listener.
     */
    synchronized void stopIfTokenMatches(String expectedToken) {
        if (expectedToken == null || expectedToken.isEmpty()) {
            return;
        }
        String cur = activeToken;
        if (cur != null && !cur.isEmpty()
                && MessageDigest.isEqual(
                        cur.getBytes(StandardCharsets.UTF_8),
                        expectedToken.getBytes(StandardCharsets.UTF_8))) {
            stop();
        }
    }

    public boolean isRunning() {
        ServerSocket ss = serverSocket;
        return running && boundPort > 0 && ss != null && !ss.isClosed();
    }

    public int getPort() {
        return isRunning() ? boundPort : 0;
    }

    /** Package-private: NEVER expose raw token to JavaScript or user-facing logs. */
    String getActiveToken() {
        return isRunning() ? activeToken : "";
    }

    /** Builds the real Desktop {@code SetCloudCodeURL} value containing the per-session token. */
    public static String buildActualCloudCodeUrl(String host, int port, String token) {
        String formattedHost = formatHostForUrl(host);
        if (formattedHost.isEmpty() || port <= 0 || port > 65535 || token == null || token.isEmpty()) {
            return "";
        }
        return "http://" + formattedHost + ":" + port + "/cloudcode/" + token;
    }

    /** Builds the UI-safe redacted URL shown in {@code getRemoteByokState}. */
    public static String buildRedactedCloudCodeUrl(String host, int port) {
        String formattedHost = formatHostForUrl(host);
        if (formattedHost.isEmpty() || port <= 0 || port > 65535) {
            return "";
        }
        return "http://" + formattedHost + ":" + port + "/cloudcode/<token>";
    }

    /**
     * Trims and validates a user-supplied LAN host override (IPv4, IPv6, or RFC 1123 hostname).
     * Rejects whitespace, control characters, URL schemes/paths/userinfo/ports, or invalid syntax
     * by returning {@code null}. Returns {@code ""} when input is null or blank.
     */
    public static String sanitizeLanHostOverride(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= 0x20 || c >= 0x7F) {
                return null;
            }
            if (c == '/' || c == '\\' || c == '?' || c == '#' || c == '@'
                    || c == '%' || c == '"' || c == '\'' || c == '<' || c == '>'
                    || c == ';' || c == ',') {
                return null;
            }
        }
        // Unwrap bracketed IPv6 literal if provided
        if (trimmed.startsWith("[") || trimmed.endsWith("]")) {
            if (!trimmed.startsWith("[") || !trimmed.endsWith("]") || trimmed.length() < 4) {
                return null;
            }
            String inner = trimmed.substring(1, trimmed.length() - 1);
            return isValidIpv6Literal(inner) ? inner : null;
        }
        if (isValidIpv4(trimmed)) {
            return trimmed;
        }
        if (trimmed.indexOf(':') >= 0) {
            return isValidIpv6Literal(trimmed) ? trimmed : null;
        }
        if (isValidHostname(trimmed)) {
            return trimmed;
        }
        return null;
    }

    public static boolean isValidLanHost(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return false;
        }
        String sanitized = sanitizeLanHostOverride(raw);
        return sanitized != null && !sanitized.isEmpty();
    }

    static String formatHostForUrl(String host) {
        String clean = sanitizeLanHostOverride(host);
        if (clean == null || clean.isEmpty()) {
            return "";
        }
        if (clean.indexOf(':') >= 0) {
            return "[" + clean + "]";
        }
        return clean;
    }

    static boolean isValidIpv4(String s) {
        if (s == null || s.isEmpty() || s.length() > 15) {
            return false;
        }
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) {
                return false;
            }
            if (p.length() > 1 && p.charAt(0) == '0') {
                return false;
            }
            int val = 0;
            for (int i = 0; i < p.length(); i++) {
                char c = p.charAt(i);
                if (c < '0' || c > '9') {
                    return false;
                }
                val = val * 10 + (c - '0');
            }
            if (val < 0 || val > 255) {
                return false;
            }
        }
        return true;
    }

    static boolean isValidIpv6Literal(String s) {
        if (s == null || s.length() < 2 || s.length() > 45) {
            return false;
        }
        int colonCount = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean hex = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F');
            if (c == ':') {
                colonCount++;
            } else if (!hex && c != '.') {
                return false;
            }
        }
        if (colonCount < 2) {
            return false;
        }
        // Reject triple colons or multiple "::" compressions
        if (s.contains(":::")) {
            return false;
        }
        int firstCompress = s.indexOf("::");
        if (firstCompress >= 0 && s.indexOf("::", firstCompress + 2) >= 0) {
            return false;
        }
        // Reject single leading or trailing colon (not "::")
        if ((s.startsWith(":") && !s.startsWith("::"))
                || (s.endsWith(":") && !s.endsWith("::"))) {
            return false;
        }
        String[] halves = firstCompress >= 0
                ? new String[]{s.substring(0, firstCompress), s.substring(firstCompress + 2)}
                : new String[]{s};
        int groupCount = 0;
        for (int h = 0; h < halves.length; h++) {
            String half = halves[h];
            if (half.isEmpty()) {
                continue;
            }
            String[] groups = half.split(":", -1);
            for (int g = 0; g < groups.length; g++) {
                String grp = groups[g];
                if (grp.isEmpty()) {
                    return false;
                }
                boolean isLastOverall = (h == halves.length - 1) && (g == groups.length - 1);
                if (grp.indexOf('.') >= 0) {
                    if (!isLastOverall || !isValidIpv4(grp)) {
                        return false;
                    }
                    groupCount += 2;
                } else {
                    if (grp.length() > 4) {
                        return false;
                    }
                    for (int i = 0; i < grp.length(); i++) {
                        char c = grp.charAt(i);
                        boolean hex = (c >= '0' && c <= '9')
                                || (c >= 'a' && c <= 'f')
                                || (c >= 'A' && c <= 'F');
                        if (!hex) {
                            return false;
                        }
                    }
                    groupCount += 1;
                }
            }
        }
        if (firstCompress >= 0) {
            return groupCount < 8;
        }
        return groupCount == 8;
    }

    static boolean isValidHostname(String s) {
        if (s == null || s.isEmpty() || s.length() > 253) {
            return false;
        }
        if (s.startsWith(".") || s.endsWith(".")) {
            return false;
        }
        String[] labels = s.split("\\.", -1);
        boolean allNumeric = true;
        for (String label : labels) {
            if (label.isEmpty() || label.length() > 63) {
                return false;
            }
            if (label.charAt(0) == '-' || label.charAt(label.length() - 1) == '-') {
                return false;
            }
            for (int i = 0; i < label.length(); i++) {
                char c = label.charAt(i);
                boolean alpha = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
                boolean digit = (c >= '0' && c <= '9');
                if (!alpha && !digit && c != '-') {
                    return false;
                }
                if (!digit) {
                    allNumeric = false;
                }
            }
        }
        // Pure dotted-numeric strings must have matched isValidIpv4 above
        return !allNumeric;
    }

    /**
     * Enumerates active non-loopback IPv4 addresses on this device, prioritized for Desktop
     * reachability: Tailscale/CGNAT ({@code 100.64.0.0/10} on VPN/tun), Wi-Fi/Hotspot
     * ({@code wlan*}/{@code ap*}/{@code swlan*}), USB/Ethernet, and other RFC1918 interfaces.
     * Excludes cellular carrier interfaces ({@code rmnet*}, {@code ccmni*}, {@code clat*}, etc.).
     */
    public static List<String> detectReachableLanIps() {
        List<InterfaceCandidate> candidates = new ArrayList<InterfaceCandidate>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (nif == null) {
                    continue;
                }
                try {
                    if (!nif.isUp() || nif.isLoopback()) {
                        continue;
                    }
                } catch (Throwable ignored) {
                    continue;
                }
                String ifName = nif.getName() != null ? nif.getName() : "";
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs != null && addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (!(addr instanceof Inet4Address)) {
                        continue;
                    }
                    if (addr.isLoopbackAddress() || addr.isLinkLocalAddress()
                            || addr.isAnyLocalAddress() || addr.isMulticastAddress()) {
                        continue;
                    }
                    String host = addr.getHostAddress();
                    if (host != null && isValidIpv4(host)) {
                        candidates.add(new InterfaceCandidate(ifName, host));
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return prioritizeLanCandidates(candidates);
    }

    /** Pure priority sorter for LAN IPv4 candidates (unit-testable without live NICs). */
    static List<String> prioritizeLanCandidates(List<InterfaceCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return Collections.emptyList();
        }
        List<InterfaceCandidate> filtered = new ArrayList<InterfaceCandidate>();
        for (InterfaceCandidate c : candidates) {
            if (c == null || !isValidIpv4(c.hostAddress)) {
                continue;
            }
            if (isExcludedInterfaceName(c.interfaceName)) {
                continue;
            }
            if (isLoopbackOrLinkLocalIpv4(c.hostAddress)) {
                continue;
            }
            filtered.add(c);
        }
        Collections.sort(filtered, new Comparator<InterfaceCandidate>() {
            @Override
            public int compare(InterfaceCandidate a, InterfaceCandidate b) {
                int sa = scoreCandidate(a);
                int sb = scoreCandidate(b);
                if (sa != sb) {
                    return Integer.compare(sa, sb);
                }
                return a.hostAddress.compareTo(b.hostAddress);
            }
        });
        Set<String> dedup = new LinkedHashSet<String>();
        for (InterfaceCandidate c : filtered) {
            dedup.add(c.hostAddress);
        }
        return new ArrayList<String>(dedup);
    }

    private static boolean isExcludedInterfaceName(String rawName) {
        if (rawName == null) {
            return false;
        }
        String n = rawName.trim().toLowerCase(Locale.US);
        return n.startsWith("lo")
                || n.startsWith("rmnet")
                || n.startsWith("v4-rmnet")
                || n.startsWith("r_rmnet")
                || n.startsWith("ccmni")
                || n.startsWith("clat")
                || n.startsWith("pdp")
                || n.startsWith("wwan")
                || n.startsWith("dummy")
                || n.startsWith("sit")
                || n.startsWith("ip6tnl");
    }

    private static int scoreCandidate(InterfaceCandidate c) {
        String iface = c.interfaceName.trim().toLowerCase(Locale.US);
        String ip = c.hostAddress;
        boolean cgnat = isCgnat100Ipv4(ip);
        boolean rfc1918 = isRfc1918Ipv4(ip);
        boolean isVpn = iface.startsWith("tailscale") || iface.startsWith("tun")
                || iface.startsWith("utun") || iface.startsWith("wg");
        boolean isWifi = iface.startsWith("wlan") || iface.startsWith("ap")
                || iface.startsWith("swlan") || iface.startsWith("softap")
                || iface.startsWith("wifi") || iface.startsWith("wl");
        boolean isWiredOrUsb = iface.startsWith("eth") || iface.startsWith("en")
                || iface.startsWith("rndis") || iface.startsWith("usb") || iface.startsWith("ncm");

        if (cgnat && isVpn) return 10;
        if (cgnat) return 15;
        if (isWifi && rfc1918) return 20;
        if (isWiredOrUsb && rfc1918) return 25;
        if (isVpn && rfc1918) return 28;
        if (rfc1918) return 35;
        if (isWifi) return 40;
        if (isWiredOrUsb) return 45;
        return 60;
    }

    static boolean isCgnat100Ipv4(String ip) {
        int[] o = parseIpv4Octets(ip);
        return o != null && o[0] == 100 && o[1] >= 64 && o[1] <= 127;
    }

    static boolean isRfc1918Ipv4(String ip) {
        int[] o = parseIpv4Octets(ip);
        if (o == null) return false;
        if (o[0] == 192 && o[1] == 168) return true;
        if (o[0] == 10) return true;
        return o[0] == 172 && o[1] >= 16 && o[1] <= 31;
    }

    private static boolean isLoopbackOrLinkLocalIpv4(String ip) {
        int[] o = parseIpv4Octets(ip);
        if (o == null) return true;
        if (o[0] == 127 || o[0] == 0) return true;
        return o[0] == 169 && o[1] == 254;
    }

    private static int[] parseIpv4Octets(String ip) {
        if (!isValidIpv4(ip)) return null;
        String[] parts = ip.split("\\.");
        return new int[]{
                Integer.parseInt(parts[0]),
                Integer.parseInt(parts[1]),
                Integer.parseInt(parts[2]),
                Integer.parseInt(parts[3])
        };
    }

    /** Constant-time token verification backed by {@link MessageDigest#isEqual(byte[], byte[])}. */
    static boolean constantTimeTokenEquals(String expected, String provided) {
        if (expected == null || expected.isEmpty() || provided == null || provided.isEmpty()) {
            return false;
        }
        byte[] a = expected.getBytes(StandardCharsets.UTF_8);
        byte[] b = provided.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(a, b);
    }

    /**
     * Validates an incoming request target against the active per-session path token and strips
     * {@code /<token>} to produce the canonical {@code /cloudcode/...} path for
     * {@link CloudCodeHybridProxy}.
     */
    static PathMatchResult validateAndStripTokenPath(String rawRequestTarget, String expectedToken) {
        if (rawRequestTarget == null || rawRequestTarget.isEmpty()) {
            return PathMatchResult.rejected(404, "Not found");
        }
        String pathPart = rawRequestTarget;
        String queryPart = "";
        int qIdx = rawRequestTarget.indexOf('?');
        if (qIdx >= 0) {
            pathPart = rawRequestTarget.substring(0, qIdx);
            queryPart = rawRequestTarget.substring(qIdx);
        }

        if ("/cloudcode".equals(pathPart)) {
            return PathMatchResult.rejected(403, "Forbidden: missing bridge token");
        }
        if (!pathPart.startsWith("/cloudcode/")) {
            return PathMatchResult.rejected(404, "Not found");
        }

        String afterPrefix = pathPart.substring("/cloudcode/".length());
        int nextSlash = afterPrefix.indexOf('/');
        String providedToken = nextSlash >= 0 ? afterPrefix.substring(0, nextSlash) : afterPrefix;
        String remainder = nextSlash >= 0 ? afterPrefix.substring(nextSlash) : "/";
        if (remainder.isEmpty()) {
            remainder = "/";
        }

        if (!constantTimeTokenEquals(expectedToken, providedToken)) {
            return PathMatchResult.rejected(403, "Forbidden: invalid bridge token");
        }

        String stripped = "/cloudcode" + remainder + queryPart;
        return PathMatchResult.allowed(stripped);
    }

    /** Rejects browser cross-origin / fetch-metadata requests (key presence, even if empty). */
    static boolean hasForbiddenBrowserHeaders(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return false;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String k = entry.getKey();
            if (k == null) {
                continue;
            }
            String kl = k.trim().toLowerCase(Locale.US);
            if ("origin".equals(kl) || "sec-fetch-site".equals(kl)) {
                return true;
            }
        }
        return false;
    }

    static boolean isCorsSafelistedMediaType(String contentTypeValue) {
        if (contentTypeValue == null) {
            return false;
        }
        int semi = contentTypeValue.indexOf(';');
        String media = (semi >= 0 ? contentTypeValue.substring(0, semi) : contentTypeValue)
                .trim().toLowerCase(Locale.US);
        return "text/plain".equals(media)
                || "application/x-www-form-urlencoded".equals(media)
                || "multipart/form-data".equals(media);
    }

    static boolean isForbiddenCorsContentType(String method, Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return false;
        }
        String m = method != null ? method.toUpperCase(Locale.US) : "";
        if (!"POST".equals(m) && !"PUT".equals(m) && !"PATCH".equals(m)) {
            return false;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String k = entry.getKey();
            if (k != null && "content-type".equalsIgnoreCase(k.trim())) {
                if (isCorsSafelistedMediaType(entry.getValue())) {
                    return true;
                }
            }
        }
        return false;
    }

    private void acceptLoop(ServerSocket ss) {
        while (running && !ss.isClosed()) {
            try {
                final Socket client = ss.accept();
                if (!running) {
                    closeQuietly(client);
                    break;
                }
                ExecutorService exec = connExecutor;
                if (exec == null || exec.isShutdown()) {
                    closeQuietly(client);
                    break;
                }
                activeSockets.add(client);
                try {
                    exec.submit(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                handleClient(client);
                            } finally {
                                activeSockets.remove(client);
                            }
                        }
                    });
                } catch (RejectedExecutionException saturated) {
                    // Pool is at MAX_CONCURRENT_CONNECTIONS (pre-auth flood) or was shut down by
                    // stop() between the isShutdown() check and submit(): drop this connection and
                    // keep accepting rather than leaking the socket or killing the accept loop.
                    activeSockets.remove(client);
                    closeQuietly(client);
                    if (exec.isShutdown() || !running) {
                        ExecutorService cur = connExecutor;
                        if (cur == null || cur.isShutdown()) {
                            break;
                        }
                    }
                }
            } catch (IOException e) {
                if (running) {
                    logWarn("LAN bridge accept error: " + e.getMessage());
                }
                break;
            } catch (Throwable t) {
                // Never let one bad accept kill the listener.
                if (running) {
                    logWarn("LAN bridge accept unexpected error: " + t.getMessage());
                }
            }
        }
    }

    private static void closeQuietly(Socket client) {
        if (client == null) {
            return;
        }
        try {
            client.close();
        } catch (Throwable ignored) {
        }
    }

    private void handleClient(Socket client) {
        try (Socket sock = client;
             BufferedInputStream in = new BufferedInputStream(sock.getInputStream(), CLIENT_BUFFER_BYTES);
             OutputStream out = sock.getOutputStream()) {

            int deadlineMs = preAuthHeaderDeadlineMs;
            sock.setSoTimeout(Math.max(1, deadlineMs));
            final long headerDeadlineNanos = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(deadlineMs);
            String reqLine = readHeaderLine(sock, in, headerDeadlineNanos);
            if (reqLine == null || reqLine.isEmpty()) {
                return;
            }
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) {
                writeJsonError(out, 400, "Bad Request", "Malformed HTTP request line");
                return;
            }
            String method = parts[0].toUpperCase(Locale.US);
            String rawPath = parts[1];

            Map<String, String> headers = new LinkedHashMap<String, String>();
            long contentLength = 0L;
            boolean sawContentLength = false;
            boolean sawTransferEncoding = false;
            boolean isChunked = false;
            boolean expectContinue = false;
            boolean sawForbiddenBrowserHeader = false;
            boolean sawForbiddenCorsContentType = false;
            boolean isMutatingMethod = "POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method);
            int headerCount = 0;
            String line;
            while ((line = readHeaderLine(sock, in, headerDeadlineNanos)) != null && !line.isEmpty()) {
                headerCount++;
                if (headerCount > MAX_HEADERS) {
                    writeJsonError(out, 431, "Request Header Fields Too Large", "Too many headers");
                    return;
                }
                int colonIdx = line.indexOf(':');
                if (colonIdx <= 0) {
                    continue;
                }
                String hName = line.substring(0, colonIdx).trim();
                String hVal = line.substring(colonIdx + 1).trim();
                if (hName.isEmpty()) {
                    continue;
                }
                String lowerName = hName.toLowerCase(Locale.US);
                if ("origin".equals(lowerName) || "sec-fetch-site".equals(lowerName)) {
                    sawForbiddenBrowserHeader = true;
                } else if ("content-type".equals(lowerName) && isMutatingMethod
                        && isCorsSafelistedMediaType(hVal)) {
                    sawForbiddenCorsContentType = true;
                }
                headers.put(hName, hVal);
                if ("content-length".equals(lowerName)) {
                    long parsedCl;
                    try {
                        parsedCl = Long.parseLong(hVal);
                    } catch (NumberFormatException e) {
                        writeJsonError(out, 400, "Bad Request", "Invalid Content-Length");
                        return;
                    }
                    if (sawContentLength && parsedCl != contentLength) {
                        writeJsonError(out, 400, "Bad Request", "Conflicting Content-Length headers");
                        return;
                    }
                    sawContentLength = true;
                    contentLength = parsedCl;
                } else if ("transfer-encoding".equals(lowerName)) {
                    sawTransferEncoding = true;
                    if (hVal.toLowerCase(Locale.US).contains("chunked")) {
                        isChunked = true;
                    }
                } else if ("expect".equals(lowerName)
                        && hVal.toLowerCase(Locale.US).contains("100-continue")) {
                    expectContinue = true;
                }
            }

            // 1. Browser CSRF / cross-origin protection (immune to duplicate/empty header overwrite)
            if (sawForbiddenBrowserHeader || hasForbiddenBrowserHeaders(headers)) {
                writeJsonError(out, 403, "Forbidden", "Browser Origin and Sec-Fetch-Site headers are not permitted");
                return;
            }

            // 1b. Request smuggling (RFC 9112 §6.3): Content-Length + Transfer-Encoding is ambiguous
            if (sawTransferEncoding && sawContentLength) {
                writeJsonError(out, 400, "Bad Request",
                        "Content-Length and Transfer-Encoding must not be combined");
                return;
            }

            // 2. Path & per-session constant-time token check
            PathMatchResult match = validateAndStripTokenPath(rawPath, activeToken);
            if (!match.ok) {
                writeJsonError(out, match.rejectStatus,
                        match.rejectStatus == 404 ? "Not Found" : "Forbidden",
                        match.rejectMessage);
                return;
            }

            // 3. Reject CORS-safelisted form/text content-types on mutating requests (immune to duplicates)
            if (sawForbiddenCorsContentType || isForbiddenCorsContentType(method, headers)) {
                writeJsonError(out, 415, "Unsupported Media Type", "Use application/json");
                return;
            }

            if (contentLength < 0L) {
                writeJsonError(out, 400, "Bad Request", "Negative Content-Length");
                return;
            }
            if (contentLength > MAX_BODY_BYTES) {
                writeJsonError(out, 413, "Payload Too Large", "Request body exceeds maximum size");
                return;
            }

            if (expectContinue) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }

            sock.setSoTimeout(BODY_READ_TIMEOUT_MS);
            byte[] bodyBytes;
            try {
                bodyBytes = readRequestBodyBytes(in, (int) contentLength, isChunked);
            } catch (PayloadTooLargeException ptl) {
                writeJsonError(out, 413, "Payload Too Large", ptl.getMessage());
                return;
            } catch (IOException bodyErr) {
                writeJsonError(out, 400, "Bad Request", "Failed to read request body");
                return;
            }

            if (delegate != null) {
                delegate.handle(method, match.strippedPath, headers, bodyBytes, sock, out);
            }
        } catch (SocketTimeoutException slowLoris) {
            // Pre-auth header deadline exceeded: drop the connection silently.
            logWarn("LAN bridge dropped slow/incomplete client before authentication");
        } catch (Throwable t) {
            logWarn("LAN bridge client error: " + t.getMessage());
        }
    }

    private static final class PayloadTooLargeException extends IOException {
        PayloadTooLargeException(String msg) {
            super(msg);
        }
    }

    private static String readHeaderLine(InputStream in) throws IOException {
        return readHeaderLine(null, in, Long.MAX_VALUE);
    }

    /**
     * Reads one CRLF/LF-terminated line. When {@code deadlineNanos} is finite, updates the socket's
     * {@code SO_TIMEOUT} to the remaining wall-clock budget before any blocking network read and
     * throws {@link SocketTimeoutException} once the deadline passes, defeating byte-by-byte
     * slowloris clients.
     */
    private static String readHeaderLine(Socket sock, InputStream in, long deadlineNanos) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int b;
        int prev = -1;
        while (true) {
            if (deadlineNanos != Long.MAX_VALUE) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    throw new SocketTimeoutException("Absolute header deadline exceeded");
                }
                if (sock != null && in.available() == 0) {
                    int remainingMs = (int) Math.min(Integer.MAX_VALUE,
                            Math.max(1L, (remainingNanos + 999_999L) / 1_000_000L));
                    sock.setSoTimeout(remainingMs);
                }
            }
            b = in.read();
            if (b == -1) {
                break;
            }
            if (b == '\n') {
                byte[] arr = baos.toByteArray();
                int len = arr.length;
                if (len > 0 && prev == '\r') {
                    len--;
                }
                return new String(arr, 0, len, StandardCharsets.ISO_8859_1);
            }
            if (baos.size() >= MAX_HEADER_LINE_BYTES) {
                throw new IOException("Header line too long");
            }
            baos.write(b);
            prev = b;
        }
        if (baos.size() == 0) {
            return null;
        }
        return new String(baos.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static byte[] readRequestBodyBytes(InputStream in, int contentLength, boolean isChunked)
            throws IOException {
        if (isChunked) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            long total = 0L;
            while (true) {
                String sizeLine = readHeaderLine(in);
                if (sizeLine == null) {
                    throw new IOException("Unexpected EOF in chunk size");
                }
                int semi = sizeLine.indexOf(';');
                String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
                if (hex.isEmpty()) {
                    throw new IOException("Empty chunk size");
                }
                long chunkSizeLong;
                try {
                    chunkSizeLong = Long.parseLong(hex, 16);
                } catch (NumberFormatException e) {
                    throw new IOException("Invalid chunk size: " + hex);
                }
                if (chunkSizeLong < 0L) {
                    throw new IOException("Negative chunk size");
                }
                if (chunkSizeLong == 0L) {
                    // Consume optional trailer lines until blank line (bounded like headers)
                    String trailer;
                    int trailerCount = 0;
                    while ((trailer = readHeaderLine(in)) != null && !trailer.isEmpty()) {
                        trailerCount++;
                        if (trailerCount > MAX_HEADERS) {
                            throw new IOException("Too many chunked trailer fields");
                        }
                    }
                    break;
                }
                // Comparison form that cannot overflow: MAX_BODY_BYTES - total is always >= 0 here
                if (chunkSizeLong > MAX_BODY_BYTES - total) {
                    throw new PayloadTooLargeException("Chunked payload exceeds maximum size");
                }
                int chunkSize = (int) chunkSizeLong;
                byte[] buf = new byte[Math.min(chunkSize, 8192)];
                int remaining = chunkSize;
                while (remaining > 0) {
                    int r = in.read(buf, 0, Math.min(buf.length, remaining));
                    if (r == -1) {
                        throw new IOException("Unexpected EOF in chunked body");
                    }
                    baos.write(buf, 0, r);
                    remaining -= r;
                }
                total += chunkSizeLong;
                // Consume CRLF after chunk payload
                readHeaderLine(in);
            }
            return baos.toByteArray();
        }
        if (contentLength <= 0) {
            return new byte[0];
        }
        if (contentLength > MAX_BODY_BYTES) {
            throw new PayloadTooLargeException("Payload too large: " + contentLength);
        }
        byte[] payload = new byte[contentLength];
        int read = 0;
        while (read < contentLength) {
            int r = in.read(payload, read, contentLength - read);
            if (r == -1) {
                throw new IOException("Unexpected EOF reading request body");
            }
            read += r;
        }
        return payload;
    }

    private static void writeJsonError(OutputStream out, int status, String reason, String message)
            throws IOException {
        String escaped = message != null
                ? message.replace("\\", "\\\\").replace("\"", "\\\"")
                : "Error";
        String json = "{\"error\":{\"code\":" + status + ",\"message\":\"" + escaped + "\"}}";
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        String hdr = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static String generateHexToken(int byteCount) {
        byte[] bytes = new byte[byteCount];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(byteCount * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        }
        return sb.toString();
    }

    private static void acquireWakeLeaseSafe() {
        try {
            CoreServerService.acquireWakeLease(
                    WakeLockHolder.LEASE_AI_STREAM,
                    WakeLockHolder.STREAM_LEASE_TIMEOUT_MS);
        } catch (Throwable ignored) {
        }
    }

    private static void releaseWakeLeaseSafe() {
        try {
            CoreServerService.releaseWakeLease(WakeLockHolder.LEASE_AI_STREAM);
        } catch (Throwable ignored) {
        }
    }

    private static void logInfo(String msg) {
        try {
            Log.i(TAG, msg);
        } catch (Throwable ignored) {
        }
    }

    private static void logWarn(String msg) {
        try {
            Log.w(TAG, msg);
        } catch (Throwable ignored) {
        }
    }
}
