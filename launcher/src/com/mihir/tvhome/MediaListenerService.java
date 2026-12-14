package com.mihir.tvhome;

import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;
import android.util.Log;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Holds notification-listener access (the permission Android requires before an app may read media
 * sessions) and records what is playing while it plays.
 *
 * The native source for "continue watching" is Watch Next (TvContract.WatchNextPrograms), but this
 * vendor's TvProvider registers the table as watch_next_program instead of the standard
 * watch-next-programs, so apps such as YouTube — which use the standard constant — get
 * "Unknown URI" and the table stays empty. Media sessions are the working fallback: YouTube
 * publishes a session with title and position while a video plays and destroys it on Home, so we
 * sample here, where we can still see it, and keep a small history the launcher renders.
 */
public class MediaListenerService extends NotificationListenerService {

    static final String PREFS = "np_history";
    static final String KEY = "items";
    private static final int MAX_ITEMS = 20;
    private static final long SAMPLE_MS = 15000;

    /** The "continue watching" row is for video: music players are excluded. */
    private static final Set<String> MUSIC_PACKAGES = new HashSet<>(Arrays.asList(
            "com.spotify.tv.android",
            "com.google.android.youtube.tvmusic"));

    /** Known video apps on Android TV; anything else qualifies via the HAS_VIDEO/VIDEO_* keys. */
    private static final Set<String> VIDEO_PACKAGES = new HashSet<>(Arrays.asList(
            "com.google.android.youtube.tv",
            "com.netflix.ninja",
            "com.amazon.amazonvideo.livingroom",
            "com.apple.atve.androidtv.appletv",
            "br.com.claro.now.smarttvclient",
            "com.rtk.mediabrowser"));

    static boolean isMusic(String pkg) {
        return pkg != null && MUSIC_PACKAGES.contains(pkg);
    }

    static boolean isVideo(String pkg, MediaMetadata md) {
        if (pkg == null) return false;
        if (MUSIC_PACKAGES.contains(pkg)) return false;
        if (VIDEO_PACKAGES.contains(pkg)) return true;
        if (md == null) return false;
        // Video apps advertise these keys; MediaMetadataCompat constants are not in the framework.
        Set<String> keys = md.keySet();
        return keys.contains("android.media.metadata.VIDEO_WIDTH")
                || keys.contains("android.media.metadata.VIDEO_HEIGHT")
                || keys.contains("android.media.metadata.HAS_VIDEO");
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<MediaController> tracked = new ArrayList<>();
    // Trakt work never runs on the main thread and never blocks the poll.
    private final java.util.concurrent.ExecutorService trakt =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private MediaSessionManager msm;

    private final MediaController.Callback cb = new MediaController.Callback() {
        @Override public void onMetadataChanged(MediaMetadata metadata) { snapshotAll(); }
        @Override public void onPlaybackStateChanged(PlaybackState state) { snapshotAll(); }
        @Override public void onSessionDestroyed() { snapshotAll(); }
    };

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            pollSessions();
            handler.postDelayed(this, SAMPLE_MS);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        msm = (MediaSessionManager) getSystemService(MEDIA_SESSION_SERVICE);
        // Best effort: prompt updates while playing. The poll below does not depend on it.
        if (msm != null) {
            try {
                msm.addOnActiveSessionsChangedListener(controllers -> pollSessions(), null);
            } catch (RuntimeException e) {
                Log.d("TVHOME", "session listener unavailable: " + e.getClass().getSimpleName());
            }
        }
        handler.post(tick);
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        untrack();
        trakt.shutdownNow();
        super.onDestroy();
    }

    /** Re-read the active sessions and snapshot them. Works even if the change listener failed. */
    private void pollSessions() {
        if (msm == null) return;
        try {
            List<MediaController> now = msm.getActiveSessions(
                    new ComponentName(this, MediaListenerService.class));
            untrack();
            boolean anyVideo = false;
            for (MediaController c : now) {
                if (getPackageName().equals(c.getPackageName())) continue;
                tracked.add(c);
                try { c.registerCallback(cb); } catch (RuntimeException ignored) { }
                MediaMetadata md = c.getMetadata();
                if (md != null && isVideo(c.getPackageName(), md)) anyVideo = true;
            }
            snapshotAll();
            if (!anyVideo) scrobble(null, false, 0);

        } catch (SecurityException e) {
            Log.d("TVHOME", "active sessions denied");
        }
    }

    private void untrack() {
        for (MediaController c : tracked) {
            try { c.unregisterCallback(cb); } catch (RuntimeException ignored) { }
        }
        tracked.clear();
    }

    private void snapshotAll() {
        for (MediaController c : new ArrayList<>(tracked)) record(c);
    }

    private void record(MediaController c) {
        try {
            MediaMetadata md = c.getMetadata();
            PlaybackState ps = c.getPlaybackState();
            if (md == null || ps == null) return;
            if (!isVideo(c.getPackageName(), md)) return; // music is not "continue watching"
            CharSequence title = md.getDescription().getTitle();
            if (title == null || title.length() == 0) return;
            long duration = md.getLong(MediaMetadata.METADATA_KEY_DURATION);
            long pos = ps.getPosition();
            if (ps.getPlaybackSpeed() > 0 && ps.getState() == PlaybackState.STATE_PLAYING
                    && ps.getLastPositionUpdateTime() > 0) {
                pos += (long) (ps.getPlaybackSpeed()
                        * (SystemClock.elapsedRealtime() - ps.getLastPositionUpdateTime()));
            }
            // YouTube TV publishes title + position but no duration, so duration is optional.
            if (pos < 5000) return; // barely started
            if (duration > 0 && pos > duration - 5000) return; // finished
            CharSequence sub = md.getDescription().getSubtitle();
            if (sub == null || sub.length() == 0) sub = md.getString(MediaMetadata.METADATA_KEY_ARTIST);
            if (sub == null || sub.length() == 0) sub = md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
            if (sub == null || sub.length() == 0) sub = md.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE);
            String art = saveArt(md, c.getPackageName() + "|" + title);
            boolean playing = ps.getState() == PlaybackState.STATE_PLAYING;
            upsert(c.getPackageName(), title.toString(), sub == null ? "" : sub.toString(), pos, duration, art, playing);
            if (duration > 0) scrobble(title.toString(), playing, pos * 100.0 / duration);
        } catch (RuntimeException ignored) { }
    }

    /**
     * Feeds the Trakt state machine (no-op unless the owner linked an account). Trakt only ever sees
     * the title and the percentage, never the app or the position in bytes.
     */
    private void scrobble(String title, boolean playing, double progress) {
        if (!TraktSync.ready(this)) return;
        final Context app = getApplicationContext();
        try {
            trakt.execute(() -> TraktSync.session(app, title, "video", playing, progress));
        } catch (RuntimeException ignored) { }
    }

    /** Persist the session artwork (video thumbnail or album cover) next to the app's files. */
    private String saveArt(MediaMetadata md, String key) {
        Bitmap art = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
        if (art == null) art = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
        if (art == null) art = md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
        if (art == null) return null;
        try {
            int w = art.getWidth(), h = art.getHeight();
            if (w > 640 && h > 0) {
                Bitmap small = Bitmap.createScaledBitmap(art, 640, Math.max(1, h * 640 / w), true);
                if (small != art) { art.recycle(); art = small; }
            }
            String name = "np_" + Math.abs(key.hashCode()) + ".jpg";
            java.io.File f = new java.io.File(getFilesDir(), name);
            if (!f.exists() || f.length() == 0) {
                try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                    art.compress(Bitmap.CompressFormat.JPEG, 88, out);
                }
            }
            return name;
        } catch (Exception e) {
            return null;
        }
    }

    private void upsert(String pkg, String title, String sub, long pos, long duration, String art,
                        boolean playing) {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        try {
            JSONArray old = new JSONArray(sp.getString(KEY, "[]"));
            String prevSub = null, prevArt = null;
            long prevTs = 0, prevPos = -1;
            JSONArray rest = new JSONArray();
            for (int i = 0; i < old.length(); i++) {
                JSONObject o = old.getJSONObject(i);
                if (pkg.equals(o.optString("pkg")) && title.equals(o.optString("title"))) {
                    prevSub = o.optString("sub");
                    prevArt = o.optString("art");
                    prevTs = o.optLong("ts");
                    prevPos = o.optLong("pos");
                } else if (rest.length() < MAX_ITEMS - 1) {
                    rest.put(o);
                }
            }
            // A later sample may drop the subtitle/art; keep what we already knew.
            if ((sub == null || sub.isEmpty()) && prevSub != null) sub = prevSub;
            if ((art == null || art.isEmpty()) && prevArt != null) art = prevArt;

            JSONArray next = new JSONArray();
            JSONObject item = new JSONObject();
            item.put("pkg", pkg);
            item.put("title", title);
            item.put("sub", sub == null ? "" : sub);
            item.put("pos", pos);
            item.put("dur", duration);
            item.put("art", art == null ? "" : art);
            // "Most recent" means the last thing actually playing, not the furthest position:
            // restarting a title from the beginning must still move it to the front.
            long ts = (playing || prevTs == 0) ? System.currentTimeMillis() : prevTs;
            item.put("ts", ts);
            next.put(item);
            for (int i = 0; i < rest.length(); i++) next.put(rest.getJSONObject(i));
            sp.edit().putString(KEY, next.toString()).apply();
        } catch (Exception ignored) { }
    }
}
