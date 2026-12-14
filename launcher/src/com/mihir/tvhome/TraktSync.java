package com.mihir.tvhome;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Bridges Trakt into the launcher: the playback list that feeds "continue watching" and the
 * scrobbling driven by whatever media session is active.
 *
 * Every call is a no-op unless the owner linked an account, and every network failure is swallowed:
 * Trakt is a convenience layer, never a dependency of the home screen.
 */
final class TraktSync {

    private static final long PLAYBACK_TTL_MS = 5 * 60 * 1000L;
    private static final long IDS_TTL_MS = 12 * 3600 * 1000L;
    private static final long MIN_ACTION_GAP_MS = 20 * 1000L;

    private static volatile List<Item> cached = new ArrayList<>();
    private static volatile long cachedAt;

    // scrobble state
    private static String lastTitle;
    private static String lastAction;
    private static long lastActionAt;
    private static double lastProgress;
    private static String lastIdsKey;

    static final class Item {
        String title = "";
        String sub = "";
        String imdb = "";
        String type = "movie";     // movie | show
        double progress;           // 0..100
        long pausedAt;
    }

    private TraktSync() { }

    // ---------------------------------------------------------------- playback row

    static boolean ready(Context ctx) {
        return TraktClient.loadConfig(ctx).usable() && TraktClient.linked(ctx);
    }

    /** Cached playback list (empty on any failure). Safe to call from a worker thread. */
    static List<Item> items(Context ctx) {
        if (!ready(ctx)) return cached;
        if (cachedAt > 0 && System.currentTimeMillis() - cachedAt < PLAYBACK_TTL_MS) return cached;
        refresh(ctx);
        return cached;
    }

    static void refresh(Context ctx) {
        TraktClient.Config c = TraktClient.loadConfig(ctx);
        if (!c.usable() || !TraktClient.linked(ctx)) return;
        JSONArray arr = TraktClient.playback(ctx, c);
        if (arr == null) return;   // keep the previous list; a hiccup must not empty the row
        List<Item> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            Item it = new Item();
            String type = o.optString("type", "movie");
            JSONObject movie = o.optJSONObject("movie");
            JSONObject show = o.optJSONObject("show");
            JSONObject ep = o.optJSONObject("episode");
            JSONObject media = movie != null ? movie : show;
            if (media == null) continue;
            it.title = media.optString("title", "");
            if (it.title.isEmpty()) continue;
            it.type = movie != null ? "movie" : "show";
            JSONObject ids = media.optJSONObject("ids");
            it.imdb = ids == null ? "" : ids.optString("imdb", "");
            it.progress = o.optDouble("progress", 0);
            if (ep != null) {
                it.sub = "T" + ep.optInt("season") + "E" + ep.optInt("number");
                String name = ep.optString("title", "");
                if (!name.isEmpty()) it.sub += " · " + name;
            }
            it.pausedAt = parsePausedAt(o.optString("paused_at", ""));
            if (it.pausedAt <= 0) it.pausedAt = System.currentTimeMillis() - i * 1000L;
            out.add(it);
        }
        cached = out;
        cachedAt = System.currentTimeMillis();
    }

    /** Last list fetched, never blocking: used while the home is being built. */
    static List<Item> cachedItems() {
        return cached;
    }

    /** "2026-12-13T21:00:00.000Z" -> epoch millis (0 when it cannot be parsed). */
    private static long parsePausedAt(String iso) {
        if (iso == null || iso.isEmpty()) return 0;
        try {
            java.text.SimpleDateFormat f =
                    new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US);
            f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            String cut = iso.length() > 19 ? iso.substring(0, 19) : iso;
            return f.parse(cut).getTime();
        } catch (Exception e) {
            return 0;
        }
    }

    static void invalidate() {
        cachedAt = 0;
    }

    /** After logout: the row must not keep showing another account's titles. */
    static void clear() {
        cached = new ArrayList<>();
        cachedAt = 0;
    }

    // ---------------------------------------------------------------- scrobbling

    /** Called on a worker thread every ~30 s with the current session (null title = nothing open). */
    static void session(Context ctx, String title, String type, boolean playing, double progress) {
        if (!ready(ctx)) return;
        TraktClient.Config c = TraktClient.loadConfig(ctx);

        if (title == null || title.isEmpty()) {
            if (lastTitle != null) {
                scrobble(ctx, c, "stop", lastTitle, lastIdsKey, lastProgress);
                lastTitle = null;
                lastAction = null;
                lastIdsKey = null;
            }
            return;
        }
        if (progress <= 0 || progress >= 96) return;   // not started, or finished

        if (!title.equals(lastTitle)) {
            if (lastTitle != null) scrobble(ctx, c, "stop", lastTitle, lastIdsKey, lastProgress);
            lastTitle = title;
            lastAction = null;
            lastIdsKey = null;
        }
        lastProgress = progress;

        boolean started = "start".equals(lastAction);
        if (playing && !started && progress < 80
                && System.currentTimeMillis() - lastActionAt > MIN_ACTION_GAP_MS) {
            lastIdsKey = idsKey(ctx, title, type);
            if (scrobble(ctx, c, "start", title, lastIdsKey, progress)) {
                lastAction = "start";
                lastActionAt = System.currentTimeMillis();
            }
        } else if (!playing && started
                && System.currentTimeMillis() - lastActionAt > MIN_ACTION_GAP_MS) {
            if (scrobble(ctx, c, "pause", title, lastIdsKey, progress)) {
                lastAction = "pause";
                lastActionAt = System.currentTimeMillis();
            }
        }
    }

    /** "movie:tt0133093" / "show:tt0903747", resolved once per title and cached for 12 h. */
    private static String idsKey(Context ctx, String title, String type) {
        if (lastIdsKey != null && title.equals(lastTitle)) return lastIdsKey;
        SharedPreferences sp = ctx.getSharedPreferences("trakt_ids", Context.MODE_PRIVATE);
        String key = sp.getString(title, null);
        if (key != null) return key;
        TraktClient.Config c = TraktClient.loadConfig(ctx);
        String t = "show".equals(type) || "episode".equals(type) ? "show" : "movie";
        JSONObject ids = TraktClient.findIds(ctx, c, title, t);
        if (ids == null && "show".equals(t)) ids = TraktClient.findIds(ctx, c, title, "movie");
        if (ids == null) return null;
        String imdb = ids.optJSONObject("ids") == null ? "" : ids.optJSONObject("ids").optString("imdb", "");
        if (imdb.isEmpty()) return null;
        key = t + ":" + imdb;
        sp.edit().putString(title, key).apply();
        return key;
    }

    private static boolean scrobble(Context ctx, TraktClient.Config c, String action,
                                   String title, String idsKey, double progress) {
        if (idsKey == null) return false;
        int colon = idsKey.indexOf(':');
        if (colon <= 0) return false;
        String type = idsKey.substring(0, colon);
        String imdb = idsKey.substring(colon + 1);
        try {
            JSONObject item = new JSONObject().put("ids", new JSONObject().put("imdb", imdb))
                    .put("title", title);
            return TraktClient.scrobble(ctx, c, action, type, item, progress);
        } catch (Exception e) {
            return false;
        }
    }
}
