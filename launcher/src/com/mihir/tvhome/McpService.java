package com.mihir.tvhome;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/**
 * Keeps the MCP server alive while another app is in front. The server still lives in this process,
 * but as a foreground service the system does not reclaim it when the launcher activity stops, which
 * is what makes screen control usable: the agent asks for the screen while a video app is open.
 *
 * Started and stopped from the Settings pill (long press) and from the saved preference on boot of
 * the launcher. Everything stays off until the owner turns it on.
 */
public class McpService extends Service {

    static final String ACTION_STOP = "com.mihir.tvhome.mcp.STOP";
    static final int PORT = 8765;

    private static volatile McpService instance;
    private static volatile String lastCode;
    private static volatile long codeUntil;

    private McpServer server;

    /** The live server, or null when it is off. */
    static McpServer server() {
        McpService s = instance;
        return s == null ? null : s.server;
    }

    static boolean isRunning() {
        McpServer s = server();
        return s != null && s.isRunning();
    }

    /** Pairing code currently shown on the TV, or null once it expired. */
    static String currentCode() {
        return System.currentTimeMillis() < codeUntil ? lastCode : null;
    }

    static void setCode(String code) {
        lastCode = code;
        codeUntil = System.currentTimeMillis() + 5 * 60 * 1000L;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            shutdown();
            return START_NOT_STICKY;
        }
        startInForeground();
        int port = intent == null ? PORT : intent.getIntExtra("port", PORT);
        String token = intent == null ? null : intent.getStringExtra("token");
        String code = intent == null ? null : intent.getStringExtra("code");
        if (token == null) {
            // Restarted by the system (START_STICKY) with no extras: reuse the stored token.
            token = getSharedPreferences("mcp", MODE_PRIVATE).getString("token", null);
        }
        if (code != null) setCode(code);
        instance = this;
        if (server == null) server = new McpServer();
        try {
            server.start(port, token, code, new TvHost(this));
        } catch (Exception e) {
            shutdown();
        }
        return START_STICKY;
    }

    private void startInForeground() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel("mcp") == null) {
                nm.createNotificationChannel(new NotificationChannel("mcp", "Home AI control",
                        NotificationManager.IMPORTANCE_MIN));
            }
            startForeground(42, new Notification.Builder(this, "mcp")
                    .setContentTitle("Controle por IA (MCP)")
                    .setContentText("Porta " + PORT + " · desligue segurando OK em Settings")
                    .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                    .setOngoing(true)
                    .build());
        }
    }

    /** Public so the launcher can turn it off from the pill. */
    public static void stop(android.content.Context ctx) {
        ctx.stopService(new Intent(ctx, McpService.class));
    }

    private void shutdown() {
        if (server != null) { server.stop(); server = null; }
        instance = null;
        lastCode = null;
        codeUntil = 0;
        stopForeground(true);
        stopSelf();
    }

    @Override public void onDestroy() {
        shutdown();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
