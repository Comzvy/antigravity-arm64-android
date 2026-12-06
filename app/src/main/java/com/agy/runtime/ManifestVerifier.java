package com.agy.runtime;

import android.content.Context;

import com.agy.util.IoUtil;
import com.agy.util.Sha256;

import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.util.Iterator;

/** Verifies every runtime file against assets/runtime/manifest.json (fail-closed). */
public final class ManifestVerifier {

    private ManifestVerifier() {
    }

    /** Returns null on success, or a human-readable reason on the first failure. */
    public static String verifyError(Context appContext, File runtimeDir) {
        try (InputStream raw = appContext.getAssets().open(RuntimePaths.MANIFEST_ASSET)) {
            return verifyError(raw, runtimeDir);
        } catch (Exception e) {
            return "manifest unreadable: " + e.getMessage();
        }
    }

    /**
     * Verifies every file listed in the manifest stream against {@code runtimeDir},
     * including the core executable ({@code liblanguage_server.so}).
     */
    static String verifyError(InputStream manifestStream, File runtimeDir) {
        if (manifestStream == null || runtimeDir == null) {
            return "manifest unreadable: missing input";
        }
        try {
            JSONObject root = new JSONObject(IoUtil.readAll(manifestStream, "UTF-8"));
            JSONObject files = root.optJSONObject("files");
            if (files == null) {
                files = root; // accept a flat {path: sha256} object too
            }
            Iterator<String> keys = files.keys();
            while (keys.hasNext()) {
                String relative = keys.next();
                if (relative.endsWith("manifest.json")) {
                    continue;
                }
                String expected = files.isNull(relative) ? null : files.optString(relative, null);
                if (expected == null || expected.isEmpty()) {
                    return "missing expected hash for " + relative;
                }
                File target = new File(runtimeDir, relative);
                if (!target.isFile()) {
                    return "missing runtime file: " + relative;
                }
                String actual = Sha256.of(target);
                if (!expected.equalsIgnoreCase(actual)) {
                    return "hash mismatch for " + relative
                            + " (expected=" + expected + " actual=" + actual + ")";
                }
            }
            return null;
        } catch (Exception e) {
            return "manifest unreadable: " + e.getMessage();
        }
    }
}
