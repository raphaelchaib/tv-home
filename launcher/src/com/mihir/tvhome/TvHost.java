package com.mihir.tvhome;

import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.media.tv.TvContract;
import android.media.tv.TvInputInfo;
import android.media.tv.TvInputManager;
import android.net.Uri;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** MCP tool implementations; usable both from the activity and from {@link McpService}. */
public final class TvHost implements McpServer.Host {

    private final Context ctx;

    public TvHost(Context context) {
        ctx = context.getApplicationContext();
    }

    @Override public String statusJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("time", new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date()));
            String last = null;
            UsageStatsManager usm = (UsageStatsManager)
                    ctx.getSystemService(Context.USAGE_STATS_SERVICE);
            long now = System.currentTimeMillis();
            if (usm != null) {
                UsageEvents events = usm.queryEvents(now - 60000, now);
                UsageEvents.Event ev = new UsageEvents.Event();
                while (events.hasNextEvent()) {
                    events.getNextEvent(ev);
                    if (ev.getEventType() == UsageEvents.Event.ACTIVITY_RESUMED) {
                        last = ev.getPackageName();
                    }
                }
            }
            o.put("foreground", last == null ? JSONObject.NULL
                    : (ctx.getPackageName().equals(last) ? "home" : last));
            MediaController c = activeController();
            if (c != null) {
                JSONObject m = new JSONObject();
                m.put("package", c.getPackageName());
                MediaMetadata md = c.getMetadata();
                if (md != null && md.getDescription().getTitle() != null) {
                    m.put("title", md.getDescription().getTitle().toString());
                }
                PlaybackState ps = c.getPlaybackState();
                m.put("state", ps == null ? "none" : stateName(ps.getState()));
                o.put("media", m);
            } else {
                o.put("media", JSONObject.NULL);
            }
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                o.put("volume", am.getStreamVolume(AudioManager.STREAM_MUSIC));
                o.put("volumeMax", am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            }
            return o.toString();
        } catch (Exception e) {
            return "error: " + e.getClass().getSimpleName();
        }
    }

    @Override public String appsJson() {
        try {
            JSONArray arr = new JSONArray();
            PackageManager pm = ctx.getPackageManager();
            Intent q = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
            for (ResolveInfo ri : pm.queryIntentActivities(q, 0)) {
                arr.put(new JSONObject()
                        .put("package", ri.activityInfo.packageName)
                        .put("label", String.valueOf(ri.loadLabel(pm))));
            }
            return arr.toString();
        } catch (Exception e) {
            return "[]";
        }
    }

    @Override public String screenJson() {
        TvAccessibilityService s = TvAccessibilityService.instance;
        return s == null ? "[]" : s.observeJson();
    }

    @Override public boolean launch(String pkg) {
        try {
            PackageManager pm = ctx.getPackageManager();
            Intent i = pm.getLeanbackLaunchIntentForPackage(pkg);
            if (i == null) i = pm.getLaunchIntentForPackage(pkg);
            if (i == null) return false;
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Override public boolean media(String action) {
        MediaController c = activeController();
        if (c == null || c.getTransportControls() == null) return false;
        MediaController.TransportControls t = c.getTransportControls();
        switch (action) {
            case "play": t.play(); return true;
            case "pause": t.pause(); return true;
            case "next": t.skipToNext(); return true;
            case "previous": t.skipToPrevious(); return true;
            default: return false;
        }
    }

    @Override public boolean volume(String action, int value) {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return false;
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        int target;
        switch (action) {
            case "mute": target = 0; break;
            case "level": target = value; break;
            case "down": target = cur - 1; break;
            default: target = cur + 1; break;
        }
        am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.max(0, Math.min(max, target)), 0);
        return true;
    }

    @Override public boolean input(String name) {
        TvInputManager tim = (TvInputManager) ctx.getSystemService(Context.TV_INPUT_SERVICE);
        if (tim == null) return false;
        String want = name == null ? "" : name.toLowerCase(Locale.ROOT);
        for (TvInputInfo t : tim.getTvInputList()) {
            if (!t.isPassthroughInput() || t.isHidden(ctx)) continue;
            CharSequence label = t.loadLabel(ctx);
            if (want.isEmpty() || String.valueOf(label).toLowerCase(Locale.ROOT).contains(want)) {
                Intent i = new Intent(Intent.ACTION_VIEW,
                        TvContract.buildChannelUriForPassthroughInput(t.getId()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try { ctx.startActivity(i); return true; } catch (RuntimeException e) { return false; }
            }
        }
        return false;
    }

    @Override public boolean click(String query) {
        TvAccessibilityService s = TvAccessibilityService.instance;
        return s != null && s.clickText(query);
    }

    @Override public boolean global(String action) {
        TvAccessibilityService s = TvAccessibilityService.instance;
        return s != null && s.globalAction(action);
    }

    @Override public boolean type(String text) {
        TvAccessibilityService s = TvAccessibilityService.instance;
        return s != null && s.typeText(text);
    }

    @Override public boolean openUri(String uri) {
        if (uri == null) return false;
        String scheme = Uri.parse(uri).getScheme();
        if (scheme == null) return false;
        // Refuse the schemes that can read local data or build an arbitrary intent.
        switch (scheme.toLowerCase(Locale.ROOT)) {
            case "file": case "content": case "intent": case "javascript": case "data":
            case "about": case "android-app": case "package": case "market":
                return false;
            default:
                break;
        }
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(uri));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Override public String profilesStatus() {
        // Read-only: the modes live in the launcher process; this asks it when it is running.
        MainActivity a = MainActivity.current();
        return a == null ? "error: launcher not running" : a.profilesJson();
    }

    @Override public String traktStatus() {
        try {
            TraktClient.Config c = TraktClient.loadConfig(ctx);
            return new JSONObject()
                    .put("configured", c.usable())
                    .put("linked", TraktClient.linked(ctx))
                    .put("items", TraktSync.cachedItems().size())
                    .toString();
        } catch (Exception e) {
            return "error: " + e.getClass().getSimpleName();
        }
    }

    @Override public String traktLogin() {
        return TraktLogin.start(ctx);
    }

    @Override public boolean traktLogout() {
        TraktClient.logout(ctx);
        TraktSync.clear();
        return true;
    }

    @Override public void message(String text) {
        Toast.makeText(ctx, text, Toast.LENGTH_LONG).show();
    }

    private MediaController activeController() {
        MediaSessionManager msm = (MediaSessionManager)
                ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
        if (msm == null) return null;
        MediaController idle = null;
        try {
            List<MediaController> list = msm.getActiveSessions(
                    new ComponentName(ctx, MediaListenerService.class));
            for (MediaController c : list) {
                PlaybackState ps = c.getPlaybackState();
                if (ps == null) continue;
                if (ps.getState() == PlaybackState.STATE_PLAYING
                        || ps.getState() == PlaybackState.STATE_PAUSED) return c;
                // Suspended streamers keep a metadata-bearing session in state NONE; its transport
                // controls still work, so report it rather than claiming nothing is open.
                if (idle == null && c.getMetadata() != null
                        && c.getMetadata().getDescription().getTitle() != null) idle = c;
            }
        } catch (SecurityException ignored) { }
        return idle;
    }

    private static String stateName(int st) {
        switch (st) {
            case PlaybackState.STATE_PLAYING: return "playing";
            case PlaybackState.STATE_PAUSED: return "paused";
            case PlaybackState.STATE_BUFFERING: return "buffering";
            case PlaybackState.STATE_STOPPED: return "stopped";
            default: return "none";
        }
    }
}
