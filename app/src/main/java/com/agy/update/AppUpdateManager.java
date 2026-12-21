package com.agy.update;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import com.agy.runtime.RuntimeConfig;
import com.agy.util.AppFileProvider;
import com.agy.util.Sha256;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Zero-dependency in-app GitHub Releases updater for Antigravity Android.
 *
 * Polls {@code Comzvy/antigravity-arm64-android} GitHub Releases (with ETag
 * {@code If-None-Match} caching), selects the official
 * {@code antigravity-v*-arm64.apk} asset, streams resumable HTTP {@code Range}
 * downloads into {@code cacheDir/updates/}, verifies exact byte size, SHA-256
 * checksum (against GitHub asset digest and/or {@code SHA256SUMS.txt}), APK
 * package name, versionCode, and signing certificate, then hands the verified
 * APK to the Android system package installer via {@link AppFileProvider} only
 * on an explicit user install tap.
 */
public final class AppUpdateManager {

    private static final String TAG = "AppUpdateManager";

    public static final String REPO_OWNER = "Comzvy";
    public static final String REPO_NAME = "antigravity-arm64-android";
    public static final String REPO_URL = "https://github.com/Comzvy/antigravity-arm64-android";
    public static final String RELEASES_PAGE_URL = "https://github.com/Comzvy/antigravity-arm64-android/releases";
    public static final String API_BASE = "https://api.github.com";

    static final String UPDATES_CACHE_SUBDIR = "updates";
    static final String PARTIAL_SUFFIX = ".part";
    static final int MAX_RELEASE_JSON_BYTES = 4 * 1024 * 1024; // 4 MiB
    static final int MAX_CHECKSUM_BYTES = 256 * 1024; // 256 KiB
    static final long MAX_APK_DOWNLOAD_BYTES = 512L * 1024L * 1024L; // 512 MiB
    static final int MAX_REDIRECTS = 5;
    static final int MAX_DOWNLOAD_RETRIES = 5;
    static final long RETRY_BASE_DELAY_MS = 1_000L;
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 20_000;
    private static final long PROGRESS_EMIT_INTERVAL_MS = 150L;
    private static final long AUTO_CHECK_MIN_INTERVAL_MS = 5L * 60L * 1000L; // 5 min guard

    private static final String PREFS_NAME = "agy_app_updater";
    private static final String KEY_AUTO_CHECK = "auto_check";
    private static final String KEY_INCLUDE_PRERELEASES = "include_prereleases";
    private static final String KEY_LAST_CHECK_AT_MS = "last_check_at_ms";
    private static final String KEY_ETAG_URL = "etag_url";
    private static final String KEY_ETAG_VALUE = "etag_value";
    private static final String KEY_ETAG_BODY = "etag_body";

    private static final Pattern ANDROID_APK_PATTERN = Pattern.compile(
            "^antigravity-v.*-arm64\\.apk$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern HEX_SHA256_PATTERN = Pattern.compile("^[0-9a-fA-F]{64}$");

    private static final Set<String> ALLOWED_GITHUB_EXACT = new LinkedHashSet<>();
    static {
        ALLOWED_GITHUB_EXACT.add("github.com");
        ALLOWED_GITHUB_EXACT.add("api.github.com");
        ALLOWED_GITHUB_EXACT.add("objects.githubusercontent.com");
        ALLOWED_GITHUB_EXACT.add("release-assets.githubusercontent.com");
    }
    private static final String[] ALLOWED_GITHUB_SUFFIXES = new String[] {
            ".github.com",
            ".githubusercontent.com"
    };

    public interface StateListener {
        void onStateChanged(String stateJson);
    }

    public static final class ReleaseInfo {
        public final String tagName;
        public final String version;
        public final String name;
        public final String notes;
        public final String releaseUrl;
        public final String publishedAt;
        public final boolean prerelease;
        public final String assetName;
        public final String assetUrl;
        public final long assetSize;
        public final String assetSha256;
        public final String checksumsUrl;

        public ReleaseInfo(String tagName, String version, String name, String notes,
                           String releaseUrl, String publishedAt, boolean prerelease,
                           String assetName, String assetUrl, long assetSize,
                           String assetSha256, String checksumsUrl) {
            this.tagName = tagName;
            this.version = version;
            this.name = name;
            this.notes = notes;
            this.releaseUrl = releaseUrl;
            this.publishedAt = publishedAt;
            this.prerelease = prerelease;
            this.assetName = assetName;
            this.assetUrl = assetUrl;
            this.assetSize = assetSize;
            this.assetSha256 = assetSha256;
            this.checksumsUrl = checksumsUrl;
        }

        public ReleaseInfo withSha256(String sha256) {
            return new ReleaseInfo(tagName, version, name, notes, releaseUrl, publishedAt,
                    prerelease, assetName, assetUrl, assetSize, sha256, checksumsUrl);
        }

        public JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("tagName", tagName);
                obj.put("version", version);
                obj.put("name", name);
                obj.put("notes", notes);
                obj.put("releaseUrl", releaseUrl);
                obj.put("publishedAt", publishedAt);
                obj.put("prerelease", prerelease);
                obj.put("assetName", assetName);
                obj.put("assetUrl", assetUrl);
                obj.put("assetSize", assetSize);
                obj.put("assetSha256", assetSha256);
            } catch (Exception ignored) {
            }
            return obj;
        }
    }

    static final class StateSnapshot {
        boolean ok = true;
        String packageName = "com.agy";
        String currentVersion = RuntimeConfig.APP_VERSION_NAME;
        int currentVersionCode = RuntimeConfig.APP_VERSION_CODE;
        String state = "idle"; // idle|checking|up-to-date|available|downloading|verifying|ready|error
        boolean checking = false;
        boolean updateAvailable = false;
        boolean autoCheck = true;
        boolean includePrereleases = false;
        String lastCheckAt = "";
        int progressPercent = 0;
        long downloadedBytes = 0L;
        long totalBytes = 0L;
        String downloadedPath = "";
        boolean checksumVerified = false;
        boolean needsInstallPermission = false;
        boolean canRequestPackageInstalls = true;
        String message = "";
        String lastError = "";
        ReleaseInfo latestRelease = null;

        StateSnapshot copy() {
            StateSnapshot s = new StateSnapshot();
            s.ok = ok;
            s.packageName = packageName;
            s.currentVersion = currentVersion;
            s.currentVersionCode = currentVersionCode;
            s.state = state;
            s.checking = checking;
            s.updateAvailable = updateAvailable;
            s.autoCheck = autoCheck;
            s.includePrereleases = includePrereleases;
            s.lastCheckAt = lastCheckAt;
            s.progressPercent = progressPercent;
            s.downloadedBytes = downloadedBytes;
            s.totalBytes = totalBytes;
            s.downloadedPath = downloadedPath;
            s.checksumVerified = checksumVerified;
            s.needsInstallPermission = needsInstallPermission;
            s.canRequestPackageInstalls = canRequestPackageInstalls;
            s.message = message;
            s.lastError = lastError;
            s.latestRelease = latestRelease;
            return s;
        }

        String toJsonString() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("ok", ok);
                obj.put("platform", "android");
                obj.put("packageName", packageName);
                obj.put("currentVersion", currentVersion);
                obj.put("currentVersionCode", currentVersionCode);
                obj.put("state", state);
                obj.put("checking", checking);
                obj.put("updateAvailable", updateAvailable);
                obj.put("autoCheck", autoCheck);
                obj.put("includePrereleases", includePrereleases);
                obj.put("lastCheckAt", lastCheckAt);
                obj.put("progressPercent", progressPercent);
                obj.put("downloadedBytes", downloadedBytes);
                obj.put("totalBytes", totalBytes);
                obj.put("downloadedPath", downloadedPath);
                obj.put("checksumVerified", checksumVerified);
                obj.put("needsInstallPermission", needsInstallPermission);
                obj.put("canRequestPackageInstalls", canRequestPackageInstalls);
                obj.put("message", message);
                obj.put("lastError", lastError);
                obj.put("latestRelease", latestRelease != null ? latestRelease.toJson() : JSONObject.NULL);
            } catch (Exception ignored) {
            }
            return obj.toString();
        }
    }

    private static final class AndroidPrefs {
        private final SharedPreferences prefs;

        AndroidPrefs(Context context) {
            this.prefs = context.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        }

        boolean getAutoCheck() {
            return prefs.getBoolean(KEY_AUTO_CHECK, true);
        }

        void setAutoCheck(boolean value) {
            prefs.edit().putBoolean(KEY_AUTO_CHECK, value).apply();
        }

        boolean getIncludePrereleases() {
            return prefs.getBoolean(KEY_INCLUDE_PRERELEASES, false);
        }

        void setIncludePrereleases(boolean value) {
            prefs.edit().putBoolean(KEY_INCLUDE_PRERELEASES, value).apply();
        }

        long getLastCheckAtMs() {
            return prefs.getLong(KEY_LAST_CHECK_AT_MS, 0L);
        }

        void setLastCheckAtMs(long ms) {
            prefs.edit().putLong(KEY_LAST_CHECK_AT_MS, ms).apply();
        }

        String getCachedEtag(String url) {
            if (!url.equals(prefs.getString(KEY_ETAG_URL, null))) {
                return null;
            }
            return prefs.getString(KEY_ETAG_VALUE, null);
        }

        String getCachedBody(String url) {
            if (!url.equals(prefs.getString(KEY_ETAG_URL, null))) {
                return null;
            }
            return prefs.getString(KEY_ETAG_BODY, null);
        }

        void saveEtagCache(String url, String etag, String body) {
            if (body == null || body.length() > 512 * 1024) {
                return;
            }
            prefs.edit()
                    .putString(KEY_ETAG_URL, url)
                    .putString(KEY_ETAG_VALUE, etag)
                    .putString(KEY_ETAG_BODY, body)
                    .apply();
        }

        void clearEtagCache() {
            prefs.edit()
                    .remove(KEY_ETAG_URL)
                    .remove(KEY_ETAG_VALUE)
                    .remove(KEY_ETAG_BODY)
                    .apply();
        }
    }

    private static final class HttpFetchResult {
        final int statusCode;
        final String body;
        final String etag;

        HttpFetchResult(int statusCode, String body, String etag) {
            this.statusCode = statusCode;
            this.body = body;
            this.etag = etag;
        }
    }

    private static final Object LOCK = new Object();
    private static final CopyOnWriteArrayList<StateListener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "agy-app-updater");
            t.setDaemon(true);
            return t;
        }
    });

    private static volatile Future<?> activeDownloadFuture = null;
    private static volatile HttpURLConnection activeDownloadConn = null;
    private static final AtomicBoolean downloadCancelled = new AtomicBoolean(false);
    private static final AtomicLong downloadGeneration = new AtomicLong(0L);
    private static final AtomicBoolean startupCheckedThisSession = new AtomicBoolean(false);

    private static StateSnapshot snapshot = new StateSnapshot();

    private AppUpdateManager() {
    }

    public static void addStateListener(StateListener listener) {
        if (listener != null && !LISTENERS.contains(listener)) {
            LISTENERS.add(listener);
        }
    }

    public static void removeStateListener(StateListener listener) {
        if (listener != null) {
            LISTENERS.remove(listener);
        }
    }

    public static void onAppStartup(Context context) {
        if (context == null) {
            return;
        }
        final Context appCtx = context.getApplicationContext();
        final File cacheDir = appCtx.getCacheDir();
        final AndroidPrefs prefs = new AndroidPrefs(appCtx);
        final String pkg = appCtx.getPackageName();
        final boolean canInstall = canRequestPackageInstalls(appCtx);

        EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                clearStaleCache(cacheDir);
            }
        });

        boolean shouldCheck;
        synchronized (LOCK) {
            syncPrefsIntoSnapshotLocked(prefs, pkg, canInstall);
            shouldCheck = snapshot.autoCheck && startupCheckedThisSession.compareAndSet(false, true);
        }
        if (shouldCheck) {
            checkForUpdatesAsync(appCtx, false);
        }
    }

    public static void onHostResumed(Context context) {
        if (context == null) {
            return;
        }
        Context appCtx = context.getApplicationContext();
        AndroidPrefs prefs = new AndroidPrefs(appCtx);
        boolean canInstall = canRequestPackageInstalls(appCtx);
        String emitJson = null;
        synchronized (LOCK) {
            syncPrefsIntoSnapshotLocked(prefs, appCtx.getPackageName(), canInstall);
            if (snapshot.needsInstallPermission && canInstall) {
                snapshot.needsInstallPermission = false;
                snapshot.canRequestPackageInstalls = true;
                if ("ready".equals(snapshot.state) && snapshot.latestRelease != null) {
                    snapshot.message = "Update v" + snapshot.latestRelease.version + " verified and ready to install.";
                }
                emitJson = snapshot.toJsonString();
            }
        }
        if (emitJson != null) {
            emitState(emitJson);
        }
    }

    public static String getStateJson(Context context) {
        if (context == null) {
            return new StateSnapshot().toJsonString();
        }
        Context appCtx = context.getApplicationContext();
        AndroidPrefs prefs = new AndroidPrefs(appCtx);
        boolean canInstall = canRequestPackageInstalls(appCtx);
        synchronized (LOCK) {
            syncPrefsIntoSnapshotLocked(prefs, appCtx.getPackageName(), canInstall);
            return snapshot.toJsonString();
        }
    }

    public static String updatePreferences(Context context, String prefsJson) {
        if (context == null) {
            return "{\"ok\":false,\"lastError\":\"Context unavailable\"}";
        }
        final Context appCtx = context.getApplicationContext();
        final AndroidPrefs prefs = new AndroidPrefs(appCtx);
        final boolean canInstall = canRequestPackageInstalls(appCtx);
        boolean prereleaseChanged = false;
        String outJson;
        synchronized (LOCK) {
            syncPrefsIntoSnapshotLocked(prefs, appCtx.getPackageName(), canInstall);
            if (prefsJson != null && !prefsJson.trim().isEmpty()) {
                JSONObject obj;
                try {
                    obj = new JSONObject(prefsJson);
                } catch (Exception e) {
                    StateSnapshot err = snapshot.copy();
                    err.ok = false;
                    err.lastError = "Invalid preferences JSON";
                    return err.toJsonString();
                }
                if (obj.has("autoCheck")) {
                    boolean nextAuto = obj.optBoolean("autoCheck", snapshot.autoCheck);
                    prefs.setAutoCheck(nextAuto);
                    snapshot.autoCheck = nextAuto;
                }
                if (obj.has("includePrereleases")) {
                    boolean candidate = obj.optBoolean("includePrereleases", snapshot.includePrereleases);
                    if (candidate != snapshot.includePrereleases) {
                        prereleaseChanged = true;
                        prefs.setIncludePrereleases(candidate);
                        prefs.clearEtagCache();
                        snapshot.includePrereleases = candidate;
                    }
                }
                snapshot.ok = true;
            }
            outJson = snapshot.toJsonString();
        }
        emitState(outJson);
        if (prereleaseChanged) {
            checkForUpdatesAsync(appCtx, true);
        }
        return outJson;
    }

    public static String checkForUpdatesAsync(Context context, boolean force) {
        if (context == null) {
            return "{\"ok\":false,\"lastError\":\"Context unavailable\"}";
        }
        final Context appCtx = context.getApplicationContext();
        final AndroidPrefs prefs = new AndroidPrefs(appCtx);
        final String pkg = appCtx.getPackageName();
        final boolean canInstall = canRequestPackageInstalls(appCtx);

        String startJson;
        synchronized (LOCK) {
            syncPrefsIntoSnapshotLocked(prefs, pkg, canInstall);
            if (snapshot.checking || "downloading".equals(snapshot.state) || "verifying".equals(snapshot.state)) {
                return snapshot.toJsonString();
            }
            long lastMs = prefs.getLastCheckAtMs();
            long now = System.currentTimeMillis();
            if (!force && lastMs > 0L && (now - lastMs) < AUTO_CHECK_MIN_INTERVAL_MS && snapshot.latestRelease != null) {
                return snapshot.toJsonString();
            }
            snapshot.ok = true;
            snapshot.checking = true;
            if (!"ready".equals(snapshot.state)) {
                snapshot.state = "checking";
            }
            snapshot.lastError = "";
            snapshot.message = "Checking GitHub Releases...";
            startJson = snapshot.toJsonString();
        }
        emitState(startJson);
        EXECUTOR.submit(new Runnable() {
            @Override
            public void run() {
                runCheckBlocking(prefs, pkg, canInstall);
            }
        });
        return startJson;
    }

    private static void runCheckBlocking(AndroidPrefs prefs, String packageName, boolean canInstall) {
        boolean includePre;
        synchronized (LOCK) {
            syncPrefsIntoSnapshotLocked(prefs, packageName, canInstall);
            includePre = snapshot.includePrereleases;
        }
        String currentVer = normalizeVersion(RuntimeConfig.APP_VERSION_NAME);
        long nowMs = System.currentTimeMillis();
        String checkedIso = formatIsoUtc(nowMs);

        try {
            ReleaseInfo release = fetchBestRelease(prefs, includePre);
            prefs.setLastCheckAtMs(nowMs);
            String outJson;
            synchronized (LOCK) {
                String prevReadyPath = snapshot.downloadedPath;
                String prevReadyVer = snapshot.latestRelease != null ? snapshot.latestRelease.version : "";
                snapshot.ok = true;
                snapshot.checking = false;
                snapshot.lastCheckAt = checkedIso;
                snapshot.lastError = "";
                if (release == null) {
                    snapshot.updateAvailable = false;
                    snapshot.state = "up-to-date";
                    snapshot.message = "No published GitHub Releases found yet.";
                    snapshot.latestRelease = null;
                } else if (isNewerVersion(release.version, currentVer)) {
                    boolean stillReady = "ready".equals(snapshot.state)
                            && prevReadyVer.equals(release.version)
                            && !prevReadyPath.isEmpty()
                            && new File(prevReadyPath).isFile();
                    snapshot.updateAvailable = true;
                    snapshot.state = stillReady ? "ready" : "available";
                    snapshot.downloadedPath = stillReady ? prevReadyPath : "";
                    snapshot.checksumVerified = stillReady;
                    snapshot.progressPercent = stillReady ? 100 : 0;
                    snapshot.message = stillReady
                            ? ("Update v" + release.version + " verified and ready to install.")
                            : ("Antigravity v" + release.version + " is available.");
                    snapshot.latestRelease = release;
                } else {
                    snapshot.updateAvailable = false;
                    snapshot.state = "up-to-date";
                    snapshot.downloadedPath = "";
                    snapshot.checksumVerified = false;
                    snapshot.progressPercent = 0;
                    snapshot.downloadedBytes = 0L;
                    snapshot.totalBytes = 0L;
                    snapshot.message = "You are on the latest version (v" + currentVer + ").";
                    snapshot.latestRelease = release;
                }
                outJson = snapshot.toJsonString();
            }
            emitState(outJson);
        } catch (Exception e) {
            String errMsg = e.getMessage() != null && !e.getMessage().trim().isEmpty()
                    ? e.getMessage().trim()
                    : e.getClass().getSimpleName();
            safeLogW("Update check failed: " + errMsg);
            String outJson;
            synchronized (LOCK) {
                snapshot.ok = false;
                snapshot.checking = false;
                snapshot.state = snapshot.updateAvailable ? "available" : "error";
                snapshot.lastCheckAt = checkedIso;
                snapshot.lastError = errMsg;
                snapshot.message = errMsg;
                outJson = snapshot.toJsonString();
            }
            emitState(outJson);
        }
    }

    public static String startDownloadAsync(Context context) {
        if (context == null) {
            return "{\"ok\":false,\"lastError\":\"Context unavailable\"}";
        }
        final Context appCtx = context.getApplicationContext();
        final File cacheDir = appCtx.getCacheDir();
        final String pkg = appCtx.getPackageName();
        final boolean canInstall = canRequestPackageInstalls(appCtx);

        final ReleaseInfo release;
        final long jobGen;
        String startedJson;
        synchronized (LOCK) {
            ReleaseInfo rel = snapshot.latestRelease;
            if (rel == null || !snapshot.updateAvailable) {
                StateSnapshot err = snapshot.copy();
                err.ok = false;
                err.lastError = "No update available to download.";
                return err.toJsonString();
            }
            if (rel.assetUrl == null || rel.assetUrl.isEmpty()) {
                StateSnapshot err = snapshot.copy();
                err.ok = false;
                err.lastError = "This release has no matching Android ARM64 APK asset.";
                return err.toJsonString();
            }
            if ("downloading".equals(snapshot.state) || "verifying".equals(snapshot.state)) {
                return snapshot.toJsonString();
            }
            if ("ready".equals(snapshot.state)
                    && !snapshot.downloadedPath.isEmpty()
                    && new File(snapshot.downloadedPath).isFile()) {
                return snapshot.toJsonString();
            }
            release = rel;
            jobGen = downloadGeneration.incrementAndGet();
            downloadCancelled.set(false);
            snapshot.ok = true;
            snapshot.packageName = pkg;
            snapshot.canRequestPackageInstalls = canInstall;
            snapshot.state = "downloading";
            snapshot.progressPercent = 0;
            snapshot.downloadedBytes = 0L;
            snapshot.totalBytes = Math.max(0L, rel.assetSize);
            snapshot.checksumVerified = false;
            snapshot.needsInstallPermission = false;
            snapshot.lastError = "";
            snapshot.message = "Downloading Antigravity v" + rel.version + "...";
            startedJson = snapshot.toJsonString();
        }
        emitState(startedJson);

        final Future<?> prevFuture = activeDownloadFuture;
        activeDownloadFuture = EXECUTOR.submit(new Runnable() {
            @Override
            public void run() {
                if (prevFuture != null) {
                    try {
                        prevFuture.get();
                    } catch (Throwable ignored) {
                    }
                }
                if (downloadGeneration.get() != jobGen || downloadCancelled.get()) {
                    return;
                }
                runDownloadBlocking(appCtx, release, cacheDir, pkg, canInstall, jobGen);
            }
        });
        return startedJson;
    }

    private static boolean isCancelled(long jobGen) {
        return downloadCancelled.get() || downloadGeneration.get() != jobGen;
    }

    private static void runDownloadBlocking(Context appCtx, ReleaseInfo release, File cacheDir,
                                            String packageName, boolean canInstall, long jobGen) {
        File updatesDir = new File(cacheDir, UPDATES_CACHE_SUBDIR);
        if (!updatesDir.exists()) {
            updatesDir.mkdirs();
        }
        String safeFileName = sanitizeApkFileName(release.assetName, release.version);
        File target = new File(updatesDir, safeFileName);
        File partial = new File(updatesDir, safeFileName + PARTIAL_SUFFIX);
        File etagFile = new File(updatesDir, safeFileName + PARTIAL_SUFFIX + ".etag");

        File[] existing = updatesDir.listFiles();
        if (existing != null) {
            for (File f : existing) {
                if (!f.equals(partial) && !f.equals(etagFile)) {
                    try {
                        f.delete();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        int attempt = 0;
        while (true) {
            try {
                boolean completed = transferResumable(release.assetUrl, partial, etagFile, release.assetSize, jobGen);
                if (!completed || isCancelled(jobGen)) {
                    finishCancelled(jobGen);
                    return;
                }

                String verifyingJson;
                synchronized (LOCK) {
                    snapshot.state = "verifying";
                    snapshot.progressPercent = 100;
                    snapshot.message = "Verifying SHA-256 checksum & APK package...";
                    verifyingJson = snapshot.toJsonString();
                }
                emitState(verifyingJson);

                String expectedSha = release.assetSha256;
                if ((expectedSha == null || expectedSha.isEmpty())
                        && release.checksumsUrl != null && !release.checksumsUrl.isEmpty()) {
                    try {
                        HttpFetchResult sumRes = fetchTextWithEtag(release.checksumsUrl, null, MAX_CHECKSUM_BYTES);
                        if (sumRes.statusCode >= 200 && sumRes.statusCode <= 299) {
                            String parsed = parseSha256Sums(sumRes.body, release.assetName);
                            if (parsed != null) {
                                expectedSha = parsed;
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }

                String verifyErr = verifyDownloadedApk(partial, release.assetSize, expectedSha,
                        resolveArchivePackageName(appCtx, partial), packageName);
                if (verifyErr == null) {
                    verifyErr = verifyArchiveSigningAndVersion(appCtx, partial, packageName);
                }
                if (verifyErr != null) {
                    try {
                        partial.delete();
                        etagFile.delete();
                    } catch (Throwable ignored) {
                    }
                    finishDownloadError(verifyErr);
                    return;
                }

                if (target.exists()) {
                    target.delete();
                }
                if (!partial.renameTo(target)) {
                    throw new IOException("Failed to finalize downloaded APK");
                }
                try {
                    etagFile.delete();
                } catch (Throwable ignored) {
                }

                String readyJson;
                synchronized (LOCK) {
                    snapshot.ok = true;
                    snapshot.packageName = packageName;
                    snapshot.canRequestPackageInstalls = canInstall;
                    snapshot.state = "ready";
                    snapshot.progressPercent = 100;
                    snapshot.downloadedBytes = target.length();
                    snapshot.totalBytes = release.assetSize > 0L ? release.assetSize : target.length();
                    snapshot.downloadedPath = target.getAbsolutePath();
                    snapshot.checksumVerified = expectedSha != null && !expectedSha.isEmpty();
                    snapshot.needsInstallPermission = false;
                    snapshot.lastError = "";
                    snapshot.message = "Update v" + release.version + " verified and ready to install.";
                    if (expectedSha != null && !expectedSha.isEmpty()
                            && (release.assetSha256 == null || release.assetSha256.isEmpty())) {
                        snapshot.latestRelease = release.withSha256(expectedSha);
                    }
                    readyJson = snapshot.toJsonString();
                }
                emitState(readyJson);
                return;
            } catch (IOException e) {
                if (isCancelled(jobGen)) {
                    finishCancelled(jobGen);
                    return;
                }
                attempt++;
                if (attempt > MAX_DOWNLOAD_RETRIES) {
                    finishDownloadError(e.getMessage() != null ? e.getMessage() : "Download failed");
                    return;
                }
                try {
                    Thread.sleep(RETRY_BASE_DELAY_MS << (attempt - 1));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    finishCancelled(jobGen);
                    return;
                }
            } catch (Exception e) {
                if (isCancelled(jobGen)) {
                    finishCancelled(jobGen);
                    return;
                }
                finishDownloadError(e.getMessage() != null ? e.getMessage() : "Download failed");
                return;
            }
        }
    }

    private static boolean transferResumable(String url, File partial, File etagFile,
                                             long expectedSize, long jobGen) throws IOException {
        if (isCancelled(jobGen)) {
            return false;
        }
        long have = partial.isFile() ? partial.length() : 0L;
        if (have > MAX_APK_DOWNLOAD_BYTES || (expectedSize > 0L && have > expectedSize)) {
            partial.delete();
            etagFile.delete();
            throw new IOException("Partial download size exceeded expected bounds; restarting");
        }

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept-Encoding", "identity");
        headers.put("User-Agent", "Antigravity-Android/" + normalizeVersion(RuntimeConfig.APP_VERSION_NAME));
        if (have > 0L) {
            headers.put("Range", "bytes=" + have + "-");
            String savedEtag = readSmallFileUtf8(etagFile);
            if (!savedEtag.isEmpty() && !savedEtag.startsWith("W/")) {
                headers.put("If-Range", savedEtag);
            }
        }

        HttpURLConnection conn = openValidatedConnection(url, headers);
        activeDownloadConn = conn;
        try {
            if (isCancelled(jobGen)) {
                return false;
            }
            int code = conn.getResponseCode();
            if (code == 416) {
                Long total = parseContentRangeTotal(conn.getHeaderField("Content-Range"));
                if (total != null && total == have && have > 0L) {
                    return true;
                }
                partial.delete();
                etagFile.delete();
                throw new IOException("Server rejected byte range; restarting download");
            }
            if (isTransientStatus(code)) {
                throw new IOException("Download interrupted: HTTP " + code);
            }
            if (code < 200 || code > 299) {
                throw new IllegalStateException("Download failed: HTTP " + code);
            }

            String respEtag = conn.getHeaderField("ETag");
            if (respEtag != null) {
                respEtag = respEtag.trim();
                if (!respEtag.isEmpty() && !respEtag.startsWith("W/")) {
                    writeSmallFileUtf8(etagFile, respEtag);
                }
            }

            boolean resumed = (code == 206 && have > 0L);
            if (resumed) {
                Long rangeStart = parseContentRangeStart(conn.getHeaderField("Content-Range"));
                if (rangeStart == null || rangeStart != have) {
                    partial.delete();
                    etagFile.delete();
                    throw new IOException("Server resumed from unexpected offset");
                }
            }

            long offset = resumed ? have : 0L;
            long remaining = parseContentLength(conn);
            long total = remaining > 0L ? (offset + remaining) : Math.max(0L, expectedSize);
            if (total > MAX_APK_DOWNLOAD_BYTES) {
                throw new IllegalStateException("APK size exceeds 512 MiB safety limit");
            }

            long written = offset;
            long lastEmitMs = 0L;
            int lastEmitPct = -1;

            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(partial, resumed)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    if (isCancelled(jobGen)) {
                        return false;
                    }
                    if (read > 0) {
                        written += read;
                        if (written > MAX_APK_DOWNLOAD_BYTES) {
                            throw new IllegalStateException("Download exceeded 512 MiB safety limit");
                        }
                        out.write(buffer, 0, read);
                        int pct = total > 0L ? (int) Math.min(100L, Math.max(0L, (written * 100L) / total)) : 0;
                        long now = System.currentTimeMillis();
                        if (pct != lastEmitPct && (now - lastEmitMs >= PROGRESS_EMIT_INTERVAL_MS || pct == 100)) {
                            lastEmitMs = now;
                            lastEmitPct = pct;
                            String progressJson;
                            synchronized (LOCK) {
                                if (isCancelled(jobGen)) {
                                    return false;
                                }
                                snapshot.state = "downloading";
                                snapshot.progressPercent = pct;
                                snapshot.downloadedBytes = written;
                                snapshot.totalBytes = total;
                                snapshot.message = total > 0L
                                        ? ("Downloading update (" + pct + "%)...")
                                        : "Downloading update...";
                                progressJson = snapshot.toJsonString();
                            }
                            emitState(progressJson);
                        }
                    }
                }
            }
            if (total > 0L && written != total) {
                throw new IOException("Connection closed early (" + written + " / " + total + " bytes)");
            }
            return true;
        } finally {
            activeDownloadConn = null;
            try {
                conn.disconnect();
            } catch (Throwable ignored) {
            }
        }
    }

    public static String cancelDownload() {
        long gen = downloadGeneration.incrementAndGet();
        downloadCancelled.set(true);
        HttpURLConnection conn = activeDownloadConn;
        if (conn != null) {
            try {
                conn.disconnect();
            } catch (Throwable ignored) {
            }
        }
        return finishCancelled(gen);
    }

    private static String finishCancelled(long jobGen) {
        String outJson;
        synchronized (LOCK) {
            if (downloadGeneration.get() != jobGen) {
                return snapshot.toJsonString();
            }
            ReleaseInfo rel = snapshot.latestRelease;
            snapshot.ok = true;
            snapshot.state = (rel != null && snapshot.updateAvailable) ? "available" : "idle";
            snapshot.progressPercent = 0;
            snapshot.lastError = "";
            snapshot.message = (rel != null && snapshot.updateAvailable)
                    ? ("Download paused. Tap Download to resume v" + rel.version + ".")
                    : "Download cancelled.";
            outJson = snapshot.toJsonString();
        }
        emitState(outJson);
        return outJson;
    }

    private static void finishDownloadError(String errMsg) {
        safeLogW("Update download failed: " + errMsg);
        String outJson;
        synchronized (LOCK) {
            snapshot.ok = false;
            snapshot.state = "error";
            snapshot.lastError = errMsg;
            snapshot.message = errMsg;
            outJson = snapshot.toJsonString();
        }
        emitState(outJson);
    }

    /**
     * Hands the verified update APK in {@code cacheDir/updates/} to the Android
     * system package installer. Must only be triggered by an explicit user tap.
     */
    public static String installReadyUpdate(Context context) {
        if (context == null) {
            return "{\"ok\":false,\"lastError\":\"Context unavailable\"}";
        }
        Context appCtx = context.getApplicationContext();
        String expectedPkg = appCtx.getPackageName();
        File apkFile;
        try {
            String path;
            String state;
            synchronized (LOCK) {
                path = snapshot.downloadedPath;
                state = snapshot.state;
            }
            if (!"ready".equals(state) || path == null || path.isEmpty()) {
                return markInstallFailed("No verified update APK is ready to install.");
            }
            File updatesRoot = new File(appCtx.getCacheDir(), UPDATES_CACHE_SUBDIR).getCanonicalFile();
            apkFile = new File(path).getCanonicalFile();
            if (!apkFile.getPath().startsWith(updatesRoot.getPath() + File.separator) || !apkFile.isFile()) {
                return markInstallFailed("Downloaded update file is no longer available. Please download again.");
            }
            String archivePkg = resolveArchivePackageName(appCtx, apkFile);
            if (archivePkg == null || !archivePkg.equals(expectedPkg)) {
                try {
                    apkFile.delete();
                } catch (Throwable ignored) {
                }
                String reason = archivePkg == null
                        ? "Downloaded file is not a valid Android APK archive"
                        : ("Downloaded APK is for " + archivePkg + ", not " + expectedPkg);
                finishDownloadError(reason);
                return getStateJson(appCtx);
            }
        } catch (IOException e) {
            return markInstallFailed("Failed to locate update APK: " + e.getMessage());
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !canRequestPackageInstalls(appCtx)) {
            boolean openedSettings = false;
            try {
                Intent settingsIntent = new Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + expectedPkg));
                settingsIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                appCtx.startActivity(settingsIntent);
                openedSettings = true;
            } catch (Exception e) {
                safeLogW("Failed to open unknown app sources settings: " + e.getMessage());
            }
            if (openedSettings) {
                return markNeedsInstallPermission(
                        true,
                        false,
                        "Enable 'Install unknown apps' for Antigravity, then tap Install Now again.");
            }
        }

        try {
            Uri contentUri = AppFileProvider.getUriForFile(appCtx, apkFile);
            Intent installIntent = new Intent(Intent.ACTION_VIEW);
            installIntent.setDataAndType(contentUri, "application/vnd.android.package-archive");
            installIntent.putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true);
            installIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                appCtx.startActivity(installIntent);
            } catch (ActivityNotFoundException e) {
                @SuppressWarnings("deprecation")
                Intent fallback = new Intent(Intent.ACTION_INSTALL_PACKAGE);
                fallback.setDataAndType(contentUri, "application/vnd.android.package-archive");
                fallback.putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true);
                fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                appCtx.startActivity(fallback);
            }
            return markNeedsInstallPermission(
                    false,
                    canRequestPackageInstalls(appCtx),
                    "System installer opened for " + apkFile.getName() + ".");
        } catch (Exception e) {
            String msg = "Could not launch installer: "
                    + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            safeLogW(msg);
            return markInstallFailed(msg);
        }
    }

    private static String markNeedsInstallPermission(boolean needsPermission, boolean canRequest, String message) {
        String outJson;
        synchronized (LOCK) {
            snapshot.ok = true;
            snapshot.needsInstallPermission = needsPermission;
            snapshot.canRequestPackageInstalls = canRequest;
            snapshot.lastError = "";
            snapshot.message = message;
            outJson = snapshot.toJsonString();
        }
        emitState(outJson);
        return outJson;
    }

    private static String markInstallFailed(String errMsg) {
        String outJson;
        synchronized (LOCK) {
            snapshot.ok = false;
            snapshot.lastError = errMsg;
            snapshot.message = errMsg;
            outJson = snapshot.toJsonString();
        }
        emitState(outJson);
        return outJson;
    }

    private static void clearStaleCache(File cacheDir) {
        synchronized (LOCK) {
            if ("downloading".equals(snapshot.state)
                    || "verifying".equals(snapshot.state)
                    || "ready".equals(snapshot.state)) {
                return;
            }
        }
        File dir = new File(cacheDir, UPDATES_CACHE_SUBDIR);
        if (!dir.isDirectory()) {
            return;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (!f.getName().endsWith(PARTIAL_SUFFIX)) {
                try {
                    f.delete();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static ReleaseInfo fetchBestRelease(AndroidPrefs prefs, boolean includePrereleases) throws IOException {
        String baseRepo = API_BASE + "/repos/" + REPO_OWNER + "/" + REPO_NAME;
        String primaryUrl = includePrereleases
                ? (baseRepo + "/releases?per_page=15")
                : (baseRepo + "/releases/latest");
        HttpFetchResult primaryRes = fetchTextWithEtag(primaryUrl, prefs, MAX_RELEASE_JSON_BYTES);
        if (primaryRes.statusCode == 404) {
            if (!includePrereleases) {
                HttpFetchResult listRes = fetchTextWithEtag(baseRepo + "/releases?per_page=15", prefs, MAX_RELEASE_JSON_BYTES);
                if (listRes.statusCode == 404) {
                    return null;
                }
                if (listRes.statusCode < 200 || listRes.statusCode > 299) {
                    throw new IOException("GitHub API returned HTTP " + listRes.statusCode);
                }
                return resolveChecksumsIfNeeded(selectReleaseCandidate(listRes.body, false));
            }
            return null;
        }
        if (primaryRes.statusCode == 403 || primaryRes.statusCode == 429) {
            throw new IOException("GitHub API rate limit reached (HTTP " + primaryRes.statusCode + "). Try again later.");
        }
        if (primaryRes.statusCode < 200 || primaryRes.statusCode > 299) {
            throw new IOException("GitHub API returned HTTP " + primaryRes.statusCode);
        }

        ReleaseInfo candidate = selectReleaseCandidate(primaryRes.body, includePrereleases);
        if (!includePrereleases && (candidate == null || candidate.assetUrl.isEmpty())) {
            HttpFetchResult listRes = fetchTextWithEtag(baseRepo + "/releases?per_page=15", prefs, MAX_RELEASE_JSON_BYTES);
            if (listRes.statusCode >= 200 && listRes.statusCode <= 299) {
                ReleaseInfo fallback = selectReleaseCandidate(listRes.body, false);
                if (fallback != null && !fallback.assetUrl.isEmpty()) {
                    candidate = fallback;
                }
            }
        }
        return resolveChecksumsIfNeeded(candidate);
    }

    private static ReleaseInfo resolveChecksumsIfNeeded(ReleaseInfo candidate) {
        if (candidate == null || candidate.assetName.isEmpty()) {
            return candidate;
        }
        if (!candidate.assetSha256.isEmpty() || candidate.checksumsUrl.isEmpty()) {
            return candidate;
        }
        try {
            HttpFetchResult res = fetchTextWithEtag(candidate.checksumsUrl, null, MAX_CHECKSUM_BYTES);
            if (res.statusCode >= 200 && res.statusCode <= 299) {
                String sha = parseSha256Sums(res.body, candidate.assetName);
                if (sha != null && !sha.isEmpty()) {
                    return candidate.withSha256(sha);
                }
            }
        } catch (Exception ignored) {
        }
        return candidate;
    }

    private static HttpFetchResult fetchTextWithEtag(String url, AndroidPrefs prefs, int maxBytes) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/vnd.github+json");
        headers.put("X-GitHub-Api-Version", "2022-11-28");
        headers.put("User-Agent", "Antigravity-Android/" + normalizeVersion(RuntimeConfig.APP_VERSION_NAME));
        String cachedEtag = prefs != null ? prefs.getCachedEtag(url) : null;
        String cachedBody = prefs != null ? prefs.getCachedBody(url) : null;
        if (cachedEtag != null && !cachedEtag.isEmpty() && cachedBody != null && !cachedBody.isEmpty()) {
            headers.put("If-None-Match", cachedEtag);
        }

        HttpURLConnection conn = openValidatedConnection(url, headers);
        try {
            int code = conn.getResponseCode();
            if (code == 304 && cachedBody != null && !cachedBody.isEmpty()) {
                return new HttpFetchResult(200, cachedBody, cachedEtag);
            }
            InputStream stream = (code >= 200 && code <= 299) ? conn.getInputStream() : conn.getErrorStream();
            byte[] bytes = stream != null ? readAllBounded(stream, maxBytes) : new byte[0];
            String body = new String(bytes, StandardCharsets.UTF_8);
            String etag = conn.getHeaderField("ETag");
            if (etag != null) {
                etag = etag.trim();
                if (etag.isEmpty()) {
                    etag = null;
                }
            }
            if (code >= 200 && code <= 299 && etag != null && prefs != null) {
                prefs.saveEtagCache(url, etag, body);
            }
            return new HttpFetchResult(code, body, etag);
        } finally {
            try {
                conn.disconnect();
            } catch (Throwable ignored) {
            }
        }
    }

    private static HttpURLConnection openValidatedConnection(String initialUrl, Map<String, String> headers)
            throws IOException {
        String currentUrl = initialUrl;
        int redirects = 0;
        while (true) {
            if (!isAllowedGitHubUrl(currentUrl)) {
                throw new SecurityException("Blocked untrusted updater URL host");
            }
            HttpURLConnection conn = (HttpURLConnection) new URL(currentUrl).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setUseCaches(false);
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                conn.setRequestProperty(entry.getKey(), entry.getValue());
            }
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.trim().isEmpty()) {
                    throw new IOException("Redirect without Location header");
                }
                redirects++;
                if (redirects > MAX_REDIRECTS) {
                    throw new IOException("Too many redirects while contacting GitHub");
                }
                currentUrl = URI.create(currentUrl).resolve(location.trim()).toString();
                continue;
            }
            return conn;
        }
    }

    static boolean isAllowedGitHubUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            return false;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme())) {
                return false;
            }
            if (uri.getUserInfo() != null && !uri.getUserInfo().isEmpty()) {
                return false;
            }
            String host = uri.getHost();
            if (host == null) {
                return false;
            }
            host = host.toLowerCase(Locale.US);
            while (host.endsWith(".")) {
                host = host.substring(0, host.length() - 1);
            }
            if (host.isEmpty()) {
                return false;
            }
            if (ALLOWED_GITHUB_EXACT.contains(host)) {
                return true;
            }
            for (String suffix : ALLOWED_GITHUB_SUFFIXES) {
                if (host.endsWith(suffix) && host.length() > suffix.length()) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    static boolean matchesAndroidApkName(String name) {
        return name != null && ANDROID_APK_PATTERN.matcher(name.trim()).matches();
    }

    static String normalizeVersion(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "0.0.0";
        }
        String trimmed = raw.trim();
        if ((trimmed.startsWith("v") || trimmed.startsWith("V"))
                && trimmed.length() > 1
                && Character.isDigit(trimmed.charAt(1))) {
            return trimmed.substring(1);
        }
        return trimmed;
    }

    static boolean isNewerVersion(String latest, String current) {
        if (latest == null || latest.trim().isEmpty()) {
            return false;
        }
        String lNorm = stripBuildMeta(normalizeVersion(latest));
        String cNorm = stripBuildMeta(normalizeVersion(current));

        int lDash = lNorm.indexOf('-');
        int cDash = cNorm.indexOf('-');
        String[] lCore = (lDash >= 0 ? lNorm.substring(0, lDash) : lNorm).split("\\.");
        String[] cCore = (cDash >= 0 ? cNorm.substring(0, cDash) : cNorm).split("\\.");

        int maxCore = Math.max(lCore.length, cCore.length);
        for (int i = 0; i < maxCore; i++) {
            int a = i < lCore.length ? parseLeadingInt(lCore[i]) : 0;
            int b = i < cCore.length ? parseLeadingInt(cCore[i]) : 0;
            if (a != b) {
                return a > b;
            }
        }

        String lPreStr = lDash >= 0 ? lNorm.substring(lDash + 1) : "";
        String cPreStr = cDash >= 0 ? cNorm.substring(cDash + 1) : "";
        if (lPreStr.isEmpty() && cPreStr.isEmpty()) {
            return false;
        }
        if (lPreStr.isEmpty()) {
            return true;
        }
        if (cPreStr.isEmpty()) {
            return false;
        }
        String[] lPre = lPreStr.split("\\.");
        String[] cPre = cPreStr.split("\\.");
        int maxPre = Math.max(lPre.length, cPre.length);
        for (int i = 0; i < maxPre; i++) {
            if (i >= lPre.length) return false;
            if (i >= cPre.length) return true;
            String a = lPre[i];
            String b = cPre[i];
            if (a.equals(b)) continue;
            Integer aNum = tryParseInt(a);
            Integer bNum = tryParseInt(b);
            if (aNum != null && bNum != null) return aNum > bNum;
            if (aNum != null) return false;
            if (bNum != null) return true;
            return a.compareToIgnoreCase(b) > 0;
        }
        return false;
    }

    private static String stripBuildMeta(String s) {
        int plus = s.indexOf('+');
        return plus >= 0 ? s.substring(0, plus) : s;
    }

    private static int parseLeadingInt(String seg) {
        if (seg == null) return 0;
        int end = 0;
        while (end < seg.length() && Character.isDigit(seg.charAt(end))) {
            end++;
        }
        if (end == 0) return 0;
        try {
            return Integer.parseInt(seg.substring(0, end));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static Integer tryParseInt(String s) {
        try {
            return Integer.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static ReleaseInfo selectReleaseCandidate(String rawJson, boolean includePrereleases) {
        if (rawJson == null || rawJson.trim().isEmpty()) {
            return null;
        }
        String trimmed = rawJson.trim();
        List<JSONObject> objects = new ArrayList<>();
        try {
            if (trimmed.startsWith("[")) {
                JSONArray arr = new JSONArray(trimmed);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject obj = arr.optJSONObject(i);
                    if (obj != null) objects.add(obj);
                }
            } else if (trimmed.startsWith("{")) {
                objects.add(new JSONObject(trimmed));
            } else {
                return null;
            }
        } catch (Exception e) {
            return null;
        }

        ReleaseInfo bestWithApk = null;
        ReleaseInfo bestFallback = null;
        for (JSONObject obj : objects) {
            if (obj.optBoolean("draft", false)) continue;
            boolean isPre = obj.optBoolean("prerelease", false);
            if (isPre && !includePrereleases) continue;
            ReleaseInfo parsed = parseReleaseObject(obj);
            if (parsed == null) continue;
            if (!parsed.assetUrl.isEmpty()) {
                if (bestWithApk == null || isNewerVersion(parsed.version, bestWithApk.version)) {
                    bestWithApk = parsed;
                }
            } else if (bestFallback == null || isNewerVersion(parsed.version, bestFallback.version)) {
                bestFallback = parsed;
            }
        }
        return bestWithApk != null ? bestWithApk : bestFallback;
    }

    private static ReleaseInfo parseReleaseObject(JSONObject obj) {
        String tag = obj.optString("tag_name", "").trim();
        if (tag.isEmpty()) return null;
        String version = normalizeVersion(tag);
        if (version.isEmpty() || !Character.isDigit(version.charAt(0))) return null;
        String name = obj.optString("name", "").trim();
        if (name.isEmpty()) name = "Antigravity " + tag;
        String notes = obj.optString("body", "").trim();
        String releaseUrl = obj.optString("html_url", "").trim();
        if (releaseUrl.isEmpty()) releaseUrl = RELEASES_PAGE_URL;
        String publishedAt = obj.optString("published_at", "").trim();
        boolean prerelease = obj.optBoolean("prerelease", false);

        String apkName = "";
        String apkUrl = "";
        long apkSize = 0L;
        String apkSha256 = "";
        String checksumsUrl = "";

        JSONArray assets = obj.optJSONArray("assets");
        if (assets != null) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.optJSONObject(i);
                if (asset == null) continue;
                String aName = asset.optString("name", "").trim();
                String aUrl = asset.optString("browser_download_url", "").trim();
                String aState = asset.optString("state", "uploaded").trim();
                if (aName.isEmpty() || aUrl.isEmpty()) continue;
                if (!aState.isEmpty() && !"uploaded".equalsIgnoreCase(aState)) continue;

                if ("SHA256SUMS.txt".equalsIgnoreCase(aName)) {
                    checksumsUrl = aUrl;
                    continue;
                }
                if (apkUrl.isEmpty() && matchesAndroidApkName(aName)) {
                    apkName = aName;
                    apkUrl = aUrl;
                    apkSize = Math.max(0L, asset.optLong("size", 0L));
                    String digest = asset.optString("digest", "").trim();
                    if (digest.toLowerCase(Locale.US).startsWith("sha256:")) {
                        String candidate = digest.substring("sha256:".length()).trim().toLowerCase(Locale.US);
                        if (HEX_SHA256_PATTERN.matcher(candidate).matches()) {
                            apkSha256 = candidate;
                        }
                    }
                }
            }
        }

        return new ReleaseInfo(tag, version, name, notes, releaseUrl, publishedAt, prerelease,
                apkName, apkUrl, apkSize, apkSha256, checksumsUrl);
    }

    static String parseSha256Sums(String content, String targetAssetName) {
        if (content == null || targetAssetName == null) return null;
        String targetBase = baseName(targetAssetName.trim());
        String[] lines = content.split("\n");
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int wsIdx = -1;
            for (int i = 0; i < line.length(); i++) {
                char c = line.charAt(i);
                if (c == ' ' || c == '\t') {
                    wsIdx = i;
                    break;
                }
            }
            if (wsIdx != 64) continue;
            String hash = line.substring(0, 64).toLowerCase(Locale.US);
            if (!HEX_SHA256_PATTERN.matcher(hash).matches()) continue;
            String rest = line.substring(wsIdx).trim();
            if (rest.startsWith("*")) {
                rest = rest.substring(1).trim();
            }
            if (baseName(rest).equalsIgnoreCase(targetBase)) {
                return hash;
            }
        }
        return null;
    }

    static String verifyDownloadedApk(File file, long expectedSize, String expectedSha256,
                                      String archivePackageName, String expectedPackageName) {
        if (file == null || !file.isFile()) {
            return "Downloaded APK file is missing";
        }
        if (expectedSize > 0L && file.length() != expectedSize) {
            return "Downloaded APK size mismatch (" + file.length() + " vs " + expectedSize + " bytes)";
        }
        if (expectedSha256 == null || expectedSha256.trim().isEmpty()) {
            return "Downloaded APK missing required SHA-256 checksum";
        }
        String actual;
        try {
            actual = Sha256.of(file);
        } catch (Exception e) {
            return "Failed to compute SHA-256 checksum: " + e.getMessage();
        }
        if (!expectedSha256.trim().equalsIgnoreCase(actual)) {
            return "Downloaded APK failed SHA-256 verification";
        }
        if (archivePackageName == null) {
            return "Downloaded file is not a valid Android APK archive";
        }
        if (!archivePackageName.equals(expectedPackageName)) {
            return "Downloaded APK package (" + archivePackageName + ") does not match installed app (" + expectedPackageName + ")";
        }
        return null;
    }

    private static boolean canRequestPackageInstalls(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                return context.getPackageManager().canRequestPackageInstalls();
            } catch (Throwable ignored) {
                return true;
            }
        }
        return true;
    }

    @SuppressWarnings("deprecation")
    private static String resolveArchivePackageName(Context context, File file) {
        try {
            PackageInfo info = context.getPackageManager().getPackageArchiveInfo(file.getAbsolutePath(), 0);
            return info != null ? info.packageName : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static Set<String> extractSigningCertDigests(PackageInfo info) throws Exception {
        Set<String> out = new LinkedHashSet<>();
        if (info == null) return out;
        Signature[] sigs;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            SigningInfo si = info.signingInfo;
            if (si != null) {
                sigs = si.hasMultipleSigners() ? si.getApkContentsSigners() : si.getSigningCertificateHistory();
            } else {
                sigs = info.signatures;
            }
        } else {
            sigs = info.signatures;
        }
        if (sigs == null) return out;
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (Signature sig : sigs) {
            if (sig == null) continue;
            byte[] digest = md.digest(sig.toByteArray());
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format(Locale.US, "%02x", b & 0xff));
            }
            out.add(sb.toString());
        }
        return out;
    }

    @SuppressWarnings("deprecation")
    private static long extractLongVersionCode(PackageInfo info) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return info.getLongVersionCode();
        }
        return info.versionCode;
    }

    @SuppressWarnings("deprecation")
    private static String verifyArchiveSigningAndVersion(Context context, File file, String expectedPackageName) {
        try {
            PackageManager pm = context.getPackageManager();
            int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? PackageManager.GET_SIGNING_CERTIFICATES
                    : PackageManager.GET_SIGNATURES;
            PackageInfo installed = pm.getPackageInfo(expectedPackageName, flags);
            PackageInfo archive = pm.getPackageArchiveInfo(file.getAbsolutePath(), flags);
            if (archive == null) {
                return "Downloaded file is not a valid Android APK archive";
            }
            long installedVer = extractLongVersionCode(installed);
            long archiveVer = extractLongVersionCode(archive);
            if (archiveVer < installedVer) {
                return "Downloaded APK versionCode (" + archiveVer + ") is older than installed (" + installedVer + ")";
            }
            Set<String> installedCerts = extractSigningCertDigests(installed);
            Set<String> archiveCerts = extractSigningCertDigests(archive);
            boolean match = false;
            for (String c : installedCerts) {
                if (archiveCerts.contains(c)) {
                    match = true;
                    break;
                }
            }
            if (!match) {
                return "Downloaded APK signing certificate does not match installed app";
            }
            return null;
        } catch (Throwable t) {
            return "Failed to verify downloaded APK signature: "
                    + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
        }
    }

    private static Long parseContentRangeStart(String header) {
        if (header == null) return null;
        String trimmed = header.trim();
        if (!trimmed.toLowerCase(Locale.US).startsWith("bytes ")) return null;
        String range = trimmed.substring("bytes ".length()).trim();
        int dash = range.indexOf('-');
        if (dash <= 0) return null;
        try {
            return Long.valueOf(range.substring(0, dash).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Long parseContentRangeTotal(String header) {
        if (header == null) return null;
        int slash = header.lastIndexOf('/');
        if (slash < 0 || slash + 1 >= header.length()) return null;
        try {
            return Long.valueOf(header.substring(slash + 1).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static long parseContentLength(HttpURLConnection conn) {
        String header = conn.getHeaderField("Content-Length");
        if (header != null) {
            try {
                long parsed = Long.parseLong(header.trim());
                if (parsed >= 0L) return parsed;
            } catch (NumberFormatException ignored) {
            }
        }
        try {
            return conn.getContentLengthLong();
        } catch (Throwable ignored) {
            return conn.getContentLength();
        }
    }

    private static boolean isTransientStatus(int code) {
        return code == 408 || code == 425 || code == 429 || code >= 500;
    }

    private static String sanitizeApkFileName(String assetName, String version) {
        String base = baseName(assetName != null ? assetName.trim() : "");
        if (matchesAndroidApkName(base) && !base.contains("..")) {
            return base;
        }
        String cleanVer = version != null ? version.replaceAll("[^0-9A-Za-z._-]", "") : "";
        return "antigravity-v" + (cleanVer.isEmpty() ? "update" : cleanVer) + "-arm64.apk";
    }

    private static String baseName(String path) {
        int s1 = path.lastIndexOf('/');
        int s2 = path.lastIndexOf('\\');
        int idx = Math.max(s1, s2);
        return idx >= 0 ? path.substring(idx + 1) : path;
    }

    private static byte[] readAllBounded(InputStream input, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int total = 0;
        try {
            int n;
            while ((n = input.read(buf)) != -1) {
                if (n > 0) {
                    total += n;
                    if (total > maxBytes) {
                        throw new IOException("GitHub response exceeded " + maxBytes + " byte safety cap");
                    }
                    out.write(buf, 0, n);
                }
            }
        } finally {
            try {
                input.close();
            } catch (Throwable ignored) {
            }
        }
        return out.toByteArray();
    }

    private static String readSmallFileUtf8(File file) {
        if (!file.isFile() || file.length() > 8192) return "";
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[(int) file.length()];
            int read = in.read(buf);
            if (read <= 0) return "";
            return new String(buf, 0, read, StandardCharsets.UTF_8).trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static void writeSmallFileUtf8(File file, String content) {
        try (FileOutputStream out = new FileOutputStream(file, false)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    private static void syncPrefsIntoSnapshotLocked(AndroidPrefs prefs, String packageName, boolean canInstall) {
        snapshot.packageName = packageName;
        snapshot.currentVersion = normalizeVersion(RuntimeConfig.APP_VERSION_NAME);
        snapshot.currentVersionCode = RuntimeConfig.APP_VERSION_CODE;
        if (prefs != null) {
            snapshot.autoCheck = prefs.getAutoCheck();
            snapshot.includePrereleases = prefs.getIncludePrereleases();
            long lastMs = prefs.getLastCheckAtMs();
            if (lastMs > 0L) {
                snapshot.lastCheckAt = formatIsoUtc(lastMs);
            }
        }
        snapshot.canRequestPackageInstalls = canInstall;
    }

    private static void emitState(String json) {
        for (StateListener listener : LISTENERS) {
            try {
                listener.onStateChanged(json);
            } catch (Throwable ignored) {
            }
        }
    }

    private static String formatIsoUtc(long ms) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(new Date(ms));
    }

    private static void safeLogW(String msg) {
        try {
            Log.w(TAG, msg);
        } catch (Throwable ignored) {
        }
    }
}
