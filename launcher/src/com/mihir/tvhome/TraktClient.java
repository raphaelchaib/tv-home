package com.mihir.tvhome;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Trakt integration: device-code login (no password ever touches the TV), token refresh, the
 * playback list for "continue watching" and scrobbling from the media session.
 *
 * Nothing is hardcoded: the API application credentials live in the app's own folder
 * (/sdcard/Android/data/com.mihir.tvhome/files/trakt.json):
 *
 *   {"client_id":"...","client_secret":"..."}
 *
 * The access/refresh tokens are kept in the app's private storage. Without trakt.json every method
 * degrades to a "not configured" answer and the launcher behaves exactly as before.
 */
final class TraktClient {

    private static final String DEFAULT_API = "https://api.trakt.tv";
    private static final String REDIRECT = "urn:ietf:wg:oauth:2.0:oob";
    private static final String TOKEN_FILE = "trakt_token.json";

    static final class Config {
        String api = DEFAULT_API;
        String clientId = "";
        String clientSecret = "";

        boolean usable() {
            return !clientId.isEmpty() && !clientSecret.isEmpty();
        }

        String missing() {
            return "Falta trakt.json com client_id e client_secret.";
        }
    }

    static final class DeviceCode {
        String deviceCode = "";
        String userCode = "";
        String url = "";
        int interval = 5;
        int expiresIn = 600;
    }

    private TraktClient() { }

    // ---------------------------------------------------------------- config / token

    static Config loadConfig(Context ctx) {
        Config c = new Config();
        File f = new File(ctx.getExternalFilesDir(null), "trakt.json");
        if (!f.isFile()) return c;
        try (InputStream in = new FileInputStream(f)) {
            JSONObject o = new JSONObject(readAll(in));
            c.clientId = o.optString("client_id", "").trim();
            c.clientSecret = o.optString("client_secret", "").trim();
            String api = o.optString("api", "").trim();
            if (!api.isEmpty()) c.api = api;
        } catch (Exception ignored) { }
        return c;
    }

    static boolean linked(Context ctx) {
        JSONObject t = readToken(ctx);
        return t != null && (!t.optString("access_token", "").isEmpty()
                || !t.optString("refresh_token", "").isEmpty());
    }

    static void logout(Context ctx) {
        new File(ctx.getFilesDir(), TOKEN_FILE).delete();
    }

    private static JSONObject readToken(Context ctx) {
        File f = new File(ctx.getFilesDir(), TOKEN_FILE);
        if (!f.isFile()) return null;
        try (InputStream in = new FileInputStream(f)) {
            return new JSONObject(readAll(in));
        } catch (Exception e) {
            return null;
        }
    }

    private static void saveToken(Context ctx, JSONObject body) {
        try {
            long created = body.optLong("created_at", System.currentTimeMillis() / 1000);
            long expiresIn = body.optLong("expires_in", 7776000);
            JSONObject t = new JSONObject()
                    .put("access_token", body.optString("access_token", ""))
                    .put("refresh_token", body.optString("refresh_token", ""))
                    .put("expires_at", created * 1000 + expiresIn * 1000);
            try (FileOutputStream out = new FileOutputStream(new File(ctx.getFilesDir(), TOKEN_FILE))) {
                out.write(t.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) { }
    }

    // ---------------------------------------------------------------- device login

    /** Step 1: the TV shows {@link DeviceCode#userCode} and the owner types it at the URL. */
    static DeviceCode requestDeviceCode(Config c) throws Exception {
        JSONObject body = new JSONObject().put("client_id", c.clientId);
        JSONObject r = new JSONObject(post(c, "/oauth/device/code", body, null, true));
        DeviceCode d = new DeviceCode();
        d.deviceCode = r.optString("device_code", "");
        d.userCode = r.optString("user_code", "");
        d.url = r.optString("verification_url", "https://trakt.tv/activate");
        d.interval = Math.max(2, r.optInt("interval", 5));
        d.expiresIn = r.optInt("expires_in", 600);
        if (d.deviceCode.isEmpty()) throw new Exception("device_code missing");
        return d;
    }

    /** Step 2: poll until the owner approves. Returns one of the states below. */
    static String pollToken(Context ctx, Config c, DeviceCode d) {
        try {
            JSONObject body = new JSONObject()
                    .put("code", d.deviceCode)
                    .put("client_id", c.clientId)
                    .put("client_secret", c.clientSecret);
            HttpResult r = postResult(c, "/oauth/device/token", body, null, true);
            if (r.code == 200) {
                saveToken(ctx, new JSONObject(r.body));
                return "ok";
            }
            String err = new JSONObject(r.body).optString("error", "");
            if ("authorization_pending".equals(err)) return "pending";
            if ("slow_down".equals(err)) return "slow_down";
            if ("expired_token".equals(err)) return "expired";
            if ("access_denied".equals(err)) return "denied";
            return "error: " + (err.isEmpty() ? "HTTP " + r.code : err);
        } catch (Exception e) {
            return "error: " + e.getClass().getSimpleName();
        }
    }

    // ---------------------------------------------------------------- api

    /** /sync/playback: what the owner is in the middle of, across devices. Null when unavailable. */
    static JSONArray playback(Context ctx, Config c) {
        try {
            String body = get(ctx, c, "/sync/playback?limit=20");
            return body == null ? null : new JSONArray(body);
        } catch (Exception e) {
            return null;
        }
    }

    /** Title -> Trakt ids (type is "movie" or "show"); null when nothing matches. */
    static JSONObject findIds(Context ctx, Config c, String query, String type) {
        try {
            String q = java.net.URLEncoder.encode(query, "UTF-8");
            String body = get(ctx, c, "/search/" + type + "?query=" + q + "&limit=1");
            if (body == null) return null;
            JSONArray arr = new JSONArray(body);
            if (arr.length() == 0) return null;
            JSONObject first = arr.getJSONObject(0);
            JSONObject o = first.optJSONObject(type);
            return o == null ? null : o;
        } catch (Exception e) {
            return null;
        }
    }

    /** action: start | pause | stop. item: the object returned by {@link #findIds}. */
    static boolean scrobble(Context ctx, Config c, String action, String type,
                            JSONObject item, double progress) {
        try {
            if (item == null) return false;
            JSONObject body = new JSONObject();
            body.put(type, item);
            body.put("progress", Math.max(0, Math.min(100, progress)));
            HttpResult r = postResult(c, "/scrobble/" + action, body, token(ctx, c), false);
            return r.code == 200 || r.code == 201;
        } catch (Exception e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- http plumbing

    private static final class HttpResult {
        int code;
        String body = "";
    }

    private static String get(Context ctx, Config c, String path) throws Exception {
        HttpResult r = request("GET", c, path, null, token(ctx, c), false);
        return r.code == 200 ? r.body : null;
    }

    private static String post(Config c, String path, JSONObject body, String token,
                               boolean publicKey) throws Exception {
        return postResult(c, path, body, token, publicKey).body;
    }

    private static HttpResult postResult(Config c, String path, JSONObject body, String token,
                                         boolean publicKey) throws Exception {
        return request("POST", c, path, body, token, publicKey);
    }

    /**
     * Bearer token, refreshing once when it is about to expire. Returns null when the owner is not
     * linked yet, so every caller can simply skip its work.
     */
    private static String token(Context ctx, Config c) {
        JSONObject t = readToken(ctx);
        if (t == null) return null;
        long expiresAt = t.optLong("expires_at", 0);
        String access = t.optString("access_token", "");
        if (System.currentTimeMillis() < expiresAt - 60000 && !access.isEmpty()) return access;
        String refresh = t.optString("refresh_token", "");
        if (refresh.isEmpty()) return access.isEmpty() ? null : access;
        try {
            JSONObject body = new JSONObject()
                    .put("refresh_token", refresh)
                    .put("client_id", c.clientId)
                    .put("client_secret", c.clientSecret)
                    .put("redirect_uri", REDIRECT)
                    .put("grant_type", "refresh_token");
            HttpResult r = postResult(c, "/oauth/token", body, null, true);
            if (r.code == 200) {
                saveToken(ctx, new JSONObject(r.body));
                return readToken(ctx) == null ? null : readToken(ctx).optString("access_token", "");
            }
        } catch (Exception ignored) { }
        return access.isEmpty() ? null : access;
    }

    private static HttpResult request(String method, Config c, String path, JSONObject body,
                                      String token, boolean publicKey) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(c.api + path).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(15000);
            conn.setRequestMethod(method);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("trakt-api-version", "2");
            conn.setRequestProperty("trakt-api-key", c.clientId);
            conn.setRequestProperty("User-Agent", "tvhome/1.2");
            if (token != null && !token.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + token);
            }
            if (body != null) {
                conn.setDoOutput(true);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
            }
            HttpResult r = new HttpResult();
            r.code = conn.getResponseCode();
            InputStream in = r.code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            r.body = in == null ? "" : readAll(in);
            return r;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toString("UTF-8");
    }
}
