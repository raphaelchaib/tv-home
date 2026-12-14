package com.mihir.tvhome;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

/**
 * Trakt device-code login. The TV shows a short code, the owner types it at trakt.tv/activate, and
 * this thread polls until the account is linked — no password ever reaches the TV.
 */
final class TraktLogin {

    private static volatile boolean running;

    private TraktLogin() { }

    /**
     * Starts the flow (blocking for one request — call it off the UI thread) and returns the code to
     * show, as JSON, or "error: ...". The polling continues in its own thread.
     */
    static String start(Context ctx) {
        TraktClient.Config c = TraktClient.loadConfig(ctx);
        if (!c.usable()) return "error: " + c.missing();
        if (TraktClient.linked(ctx)) return "{\"linked\":true}";
        if (running) return "error: pairing already in progress";
        try {
            final TraktClient.DeviceCode d = TraktClient.requestDeviceCode(c);
            running = true;
            final Context app = ctx.getApplicationContext();
            Thread t = new Thread(() -> poll(app, c, d), "trakt-login");
            t.setDaemon(true);
            t.start();
            MainActivity a = MainActivity.current();
            if (a != null) a.showTraktCode(d.userCode, d.url);
            return new JSONObject()
                    .put("user_code", d.userCode)
                    .put("url", d.url)
                    .put("expires_in", d.expiresIn)
                    .toString();
        } catch (Exception e) {
            return "error: " + e.getClass().getSimpleName();
        }
    }

    private static void poll(Context ctx, TraktClient.Config c, TraktClient.DeviceCode d) {
        long until = System.currentTimeMillis() + d.expiresIn * 1000L;
        String state = "pending";
        try {
            while (System.currentTimeMillis() < until) {
                try {
                    Thread.sleep(Math.max(2, d.interval) * 1000L);
                } catch (InterruptedException e) {
                    return;
                }
                state = TraktClient.pollToken(ctx, c, d);
                if ("ok".equals(state) || "expired".equals(state)
                        || "denied".equals(state) || state.startsWith("error")) break;
            }
        } finally {
            running = false;
        }
        final String result = state;
        TraktSync.invalidate();
        Handler h = new Handler(Looper.getMainLooper());
        h.post(() -> {
            MainActivity a = MainActivity.current();
            if (a != null) a.onTraktLoginFinished(result);
        });
    }
}
