package com.mihir.tvhome;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadata;
import android.media.AudioManager;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.media.tv.TvContract;
import android.media.tv.TvInputInfo;
import android.media.tv.TvInputManager;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Apple TV style home screen: clock top-left, pills top-right, the focused dock app's name over an
 * ambient glow, a dock of pinned apps, and every other app in a grid that scrolls up on Down.
 * Plain framework views only (no AndroidX), no network, no background work.
 */
public class MainActivity extends Activity {

    // Dock, hidden apps, Live TV and grid width come from res/values/config.xml.
    private String[] dockApps;
    private final List<String> dockPinned = new ArrayList<>();
    private final Set<String> hidden = new HashSet<>();
    private String liveTvPkg, inputPickerPkg;
    private int cols;

    static final class App {
        String pkg, label;
        ComponentName component;
        ActivityInfo info;
        Drawable art;
        boolean isBanner;
        int color;
    }

    /** One Watch Next entry: a title the user stopped part-way through. */
    static final class WatchItem {
        String title, pkg, intentUri, artFile, sub;
        long positionMs, durationMs, engagedAt;
        App app;
        Bitmap thumb;
    }

    private final Map<String, Integer> colorCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, App> appByPkg = new HashMap<>();
    private String lastDynamicSig = "";
    private String npArtUri;
    private boolean npPlaying;

    /** Small LRU of cover art fetched from the URL the session declares. */
    private final Map<String, Bitmap> artCache =
            new LinkedHashMap<String, Bitmap>(4, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Bitmap> e) {
                    return size() > 4;
                }
            };

    /** Small LRU of decoded continue-watching thumbnails (worker thread only). */
    private final Map<String, Bitmap> thumbCache =
            new LinkedHashMap<String, Bitmap>(8, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Bitmap> e) {
                    return size() > 8;
                }
            };
    private final List<View> dockCards = new ArrayList<>();
    private final List<View> gridCards = new ArrayList<>();
    private final List<View> recentCards = new ArrayList<>();
    private final List<View> progressCards = new ArrayList<>();
    private final List<View> pills = new ArrayList<>();

    private HomeScrollView scroll;
    private LinearLayout content, dockRow;
    private FrameLayout hero;
    private LinearLayout grid;
    private LinearLayout recentRow;
    private HorizontalScrollView progressScroll;
    private LinearLayout progressList;
    private TextView recentLabel, progressLabel;
    private View glow;
    private ImageView wallBack, wallFront;
    private View gridShade;
    private String[] wallpapers = new String[0];
    private int wallIndex = -1;
    private long wallChangedAt;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable rotateWallpaper = this::nextWallpaper;
    static final long WALLPAPER_INTERVAL_MS = 10 * 60 * 1000;
    /** How many in-progress titles the "continue watching" row keeps around. */
    static final int WATCH_MAX = 15;
    private TextView greeting, clock, ampm, date, title, wifiPill, appsLabel, weatherView, settingsPill;
    private String weatherCity, weatherText;
    private long weatherFetchedAt;
    private boolean bingEnabled;
    private String bingDay;
    private String photosFolder;
    private final Map<Integer, String> keyMap = new HashMap<>();
    private final Runnable weatherLoad = this::refreshWeather;
    private final Runnable bingLoad = this::useBingWallpaper;

    // MCP server (AI control over the LAN), off unless the owner long-presses Settings.
    private McpServer mcp;
    private static final int MCP_PORT = 8765;
    private volatile java.util.List<App> appsSnapshot = java.util.Collections.emptyList();
    private int glowColor = 0xFF3A3A3A;
    private ValueAnimator glowAnim;
    private int lastFocusedId = View.NO_ID;
    private int lastDockFocusId = View.NO_ID;
    private boolean entrancePending = true;
    private int packageSeq;
    private int buildGeneration;
    private PopupWindow inputsPopup;

    // "Now playing" card, fed by the active media session.
    private LinearLayout nowPlayingRow;
    private ImageView npArt;
    private TextView npTitle, npArtist;
    private NowPlayingBar npBar;
    private GradientDrawable npBg;
    private LinearLayout npButtons;
    private MediaIcon npPrev, npPlay, npNext;
    private CoverView cover;
    private Bitmap coverBitmap;
    private boolean coverWanted;
    private static final long COVER_DELAY_MS = 400;      // show: quick fade in
    private static final long COVER_HIDE_DELAY_MS = 1200; // hide: tolerate track-change transients
    private static final long COVER_FADE_MS = 700;
    /** Debounced show/hide so a quick pause/play does not flash the backdrop. */
    private final Runnable coverSync = () -> {
        if (cover == null) return;
        cover.animate().cancel();
        if (coverWanted) {
            if (coverBitmap == null) return;
            cover.setCover(coverBitmap);
            if (cover.getVisibility() != View.VISIBLE) {
                cover.setAlpha(0f);
                cover.setVisibility(View.VISIBLE);
            }
            cover.animate().alpha(1f).setDuration(COVER_FADE_MS).start();
        } else if (cover.getVisibility() == View.VISIBLE) {
            cover.animate().alpha(0f).setDuration(COVER_FADE_MS).withEndAction(() -> {
                if (!coverWanted) cover.setVisibility(View.GONE);
            }).start();
        }
    };

    private void requestCover(boolean show, Bitmap bm) {
        boolean visible = cover != null
                && cover.getVisibility() == View.VISIBLE
                && cover.getAlpha() > 0.01f;
        if (show && bm != null && visible) {
            // Same playback session, new track: swap the art at once, no delay.
            coverWanted = true;
            coverBitmap = bm;
            handler.removeCallbacks(coverSync);
            cover.animate().cancel();
            cover.setCover(bm);
            cover.setAlpha(1f);
            return;
        }
        coverWanted = show;
        if (bm != null) coverBitmap = bm;
        handler.removeCallbacks(coverSync);
        handler.postDelayed(coverSync, show ? COVER_DELAY_MS : COVER_HIDE_DELAY_MS);
    }
    private MediaController npController;
    private String npPackage;
    private long npDuration, npPosition;
    private float npSpeed;
    private long npUpdatedAt;
    private final Runnable npTick = new Runnable() {
        @Override public void run() {
            if (nowPlayingRow == null || nowPlayingRow.getVisibility() != View.VISIBLE) return;
            tickNowPlaying();
            handler.postDelayed(this, 2000);
        }
    };
    private final MediaController.Callback npCallback = new MediaController.Callback() {
        @Override public void onMetadataChanged(MediaMetadata md) { refreshNowPlaying(); }
        @Override public void onPlaybackStateChanged(PlaybackState ps) { refreshNowPlaying(); }
        @Override public void onSessionDestroyed() { hideNowPlaying(); }
    };

    // App discovery, label/banner loading and glow colour sampling are slow on a low-end TV, so they
    // run on one worker thread; only attaching views happens on the UI thread.
    private final java.util.concurrent.ExecutorService io =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    // Banners/icons load independently per package; a small pool keeps a slow disk from serialising.
    private final java.util.concurrent.ExecutorService artPool =
            java.util.concurrent.Executors.newFixedThreadPool(3);
    private final Runnable rebuildNow = this::rebuildApps;

    private final BroadcastReceiver tick = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { updateClock(); updateWifi(); }
    };
    private final BroadcastReceiver packages = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { requestAppsRebuild(); }
    };

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        dockApps = getResources().getStringArray(R.array.dock_apps);
        dockPinned.addAll(readPinnedDock());
        weatherCity = getString(R.string.weather_city).trim();
        bingEnabled = getResources().getBoolean(R.bool.bing_wallpaper);
        photosFolder = getString(R.string.photos_folder).trim();
        for (String m : getResources().getStringArray(R.array.key_map)) {
            int eq = m.indexOf('=');
            if (eq <= 0) continue;
            int code = KeyEvent.keyCodeFromString(m.substring(0, eq).trim());
            if (code != KeyEvent.KEYCODE_UNKNOWN) keyMap.put(code, m.substring(eq + 1).trim());
        }
        hidden.addAll(Arrays.asList(getResources().getStringArray(R.array.hidden_apps)));
        hidden.add(getPackageName());
        liveTvPkg = getString(R.string.live_tv_package);
        inputPickerPkg = getString(R.string.input_picker_package);
        cols = getResources().getInteger(R.integer.columns);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        setContentView(buildUi());
        android.content.pm.ChangedPackages cp = getPackageManager().getChangedPackages(0);
        if (cp != null) packageSeq = cp.getSequenceNumber();
        rebuildAppsNow();
        SharedPreferences mcpSp = getSharedPreferences("mcp", MODE_PRIVATE);
        if (mcpSp.getBoolean("enabled", false)) handler.post(() -> startMcp(false));

        IntentFilter pf = new IntentFilter();
        pf.addAction(Intent.ACTION_PACKAGE_ADDED);
        pf.addAction(Intent.ACTION_PACKAGE_REMOVED);
        pf.addAction(Intent.ACTION_PACKAGE_CHANGED);
        pf.addDataScheme("package");
        registerReceiver(packages, pf);
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter tf = new IntentFilter(Intent.ACTION_TIME_TICK);
        tf.addAction(Intent.ACTION_TIME_CHANGED);
        tf.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        tf.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        registerReceiver(tick, tf);
        updateClock();
        updateWifi();
        View last = lastFocusedId == View.NO_ID ? null : findViewById(lastFocusedId);
        if (last == null && !dockCards.isEmpty()) last = dockCards.get(0);
        if (last != null) last.requestFocus();
        // Catch installs/removals that happened while another app was in front.
        refreshAppsIfChanged();
        // New photo on return if the current one has been up for the full interval.
        // Own photos win over Bing, which wins over the bundled rotation.
        wallpapers = loadWallpaperList();
        boolean ownPhotos = wallpapers.length > 0
                && (wallpapers[0].startsWith("@") || wallpapers[0].startsWith("content://"));
        if (ownPhotos) {
            if (wallIndex < 0 || SystemClock.elapsedRealtime() - wallChangedAt >= WALLPAPER_INTERVAL_MS) nextWallpaper();
            else scheduleWallpaper(WALLPAPER_INTERVAL_MS - (SystemClock.elapsedRealtime() - wallChangedAt));
        } else if (bingEnabled) {
            handler.removeCallbacks(bingLoad);
            handler.postDelayed(bingLoad, 1500); // let the first frames settle
        } else if (wallIndex < 0 || SystemClock.elapsedRealtime() - wallChangedAt >= WALLPAPER_INTERVAL_MS) nextWallpaper();
        else scheduleWallpaper(WALLPAPER_INTERVAL_MS - (SystemClock.elapsedRealtime() - wallChangedAt));
        refreshNowPlaying();
        refreshDynamicRows();
        handler.removeCallbacks(weatherLoad);
        handler.postDelayed(weatherLoad, 2500);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(rotateWallpaper);
        unregisterReceiver(tick);
        if (inputsPopup != null) inputsPopup.dismiss();
        stopNowPlaying();
    }

    @Override
    protected void onDestroy() {
        unregisterReceiver(packages);
        stopNowPlaying();
        stopMcp();
        handler.removeCallbacks(coverSync);
        io.shutdownNow();
        artPool.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        // The launcher owns the biggest bitmaps on the TV; give memory back when Android asks.
        if (level >= TRIM_MEMORY_RUNNING_MODERATE) colorCache.clear();
        if (level >= TRIM_MEMORY_UI_HIDDEN && wallBack != null) wallBack.setImageDrawable(null);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // Home pressed while already home: jump back to the first dock app.
        if (inputsPopup != null) inputsPopup.dismiss();
        if (!dockCards.isEmpty()) dockCards.get(0).requestFocus();
        scroll.smoothScrollTo(0, 0);
    }

    @Override
    public void onBackPressed() {
        // Home has nowhere to go back to; Back from the grid returns to the dock.
        if (scroll.getScrollY() > 0 && !dockCards.isEmpty()) dockCards.get(0).requestFocus();
    }

    // ---------------------------------------------------------------- layout

    private View buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        // Wallpaper: two stacked layers so a new photo can crossfade in over the old one.
        wallBack = wallpaperLayer();
        wallFront = wallpaperLayer();
        root.addView(wallBack, new FrameLayout.LayoutParams(-1, -1));
        root.addView(wallFront, new FrameLayout.LayoutParams(-1, -1));
        // Cover art as the backdrop while something plays: left, large, fading to the right.
        cover = new CoverView(this);
        cover.setVisibility(View.GONE);
        root.addView(cover, new FrameLayout.LayoutParams(-1, -1));
        // Scrim: darker at the top (clock, pills) and bottom (dock) so text stays readable.
        View scrim = new View(this);
        scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xB3000000, 0x40000000, 0x26000000, 0x8C000000, 0xE6000000}));
        root.addView(scrim, new FrameLayout.LayoutParams(-1, -1));
        gridShade = new View(this);
        gridShade.setBackgroundColor(0xB3000000);
        gridShade.setAlpha(0f);
        root.addView(gridShade, new FrameLayout.LayoutParams(-1, -1));
        wallpapers = loadWallpaperList();

        glow = new View(this);
        root.addView(glow, new FrameLayout.LayoutParams(-1, -1));
        setGlow(glowColor);

        scroll = new HomeScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setFillViewport(true);
        // The glow is a full-screen radial gradient; stop compositing it once the grid is in view.
        scroll.setOnScrollChangeListener((v, sx, sy, ox, oy) ->
                glow.setVisibility(sy > dp(240) ? View.GONE : View.VISIBLE));
        root.addView(scroll, new FrameLayout.LayoutParams(-1, -1));

        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setClipChildren(false);
        content.setClipToPadding(false);
        scroll.addView(content, new FrameLayout.LayoutParams(-1, -2));

        // Hero: exactly one screen tall, header on top, title + dock at the bottom.
        hero = new FrameLayout(this);
        hero.setClipChildren(false);
        int screenH = getResources().getDisplayMetrics().heightPixels;
        content.addView(hero, new LinearLayout.LayoutParams(-1, screenH));

        View header = buildHeader();
        header.setAlpha(0f); // revealed by playEntrance once the app list is resolved
        hero.addView(header, lp(-1, -2, Gravity.TOP, dp(48), dp(36), dp(48), 0));

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setClipChildren(false);
        bottom.setClipToPadding(false);
        hero.addView(bottom, lp(-1, -2, Gravity.BOTTOM, dp(48), 0, dp(48), dp(30)));

        // Now playing: card above the dock, hidden when nothing is playing.
        nowPlayingRow = new LinearLayout(this);
        nowPlayingRow.setOrientation(LinearLayout.HORIZONTAL);
        nowPlayingRow.setGravity(Gravity.CENTER_VERTICAL);
        npBg = new GradientDrawable();
        npBg.setCornerRadius(dp(18));
        npBg.setOrientation(GradientDrawable.Orientation.LEFT_RIGHT);
        npBg.setColors(new int[]{0xE61C1C1E, 0xF2000000});
        npBg.setStroke(dp(1), 0x26FFFFFF);
        nowPlayingRow.setBackground(npBg);
        nowPlayingRow.setPadding(dp(10), dp(10), dp(12), dp(10));
        nowPlayingRow.setElevation(dp(12));
        nowPlayingRow.setVisibility(View.GONE);
        nowPlayingRow.setId(View.generateViewId());
        nowPlayingRow.setFocusable(true);
        nowPlayingRow.setClickable(true);
        nowPlayingRow.setOnClickListener(v -> { if (npPackage != null) openPackage(npPackage); });
        nowPlayingRow.setOnFocusChangeListener((v, has) -> {
            npBg.setStroke(dp(2), has ? 0xFFFFFFFF : 0x26FFFFFF);
            v.setBackground(npBg);
            v.animate().scaleX(has ? 1.04f : 1f).scaleY(has ? 1.04f : 1f).setDuration(180).start();
        });

        int artSize = dp(72);
        FrameLayout artBox = new FrameLayout(this);
        npArt = new ImageView(this);
        npArt.setScaleType(ImageView.ScaleType.CENTER_CROP);
        npArt.setClipToOutline(true);
        npArt.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(14));
            }
        });
        artBox.addView(npArt, new FrameLayout.LayoutParams(artSize, artSize));
        View artRing = new View(this);
        GradientDrawable artRingBg = new GradientDrawable();
        artRingBg.setCornerRadius(dp(14));
        artRingBg.setStroke(dp(1), 0x40FFFFFF);
        artRing.setBackground(artRingBg);
        artBox.addView(artRing, new FrameLayout.LayoutParams(artSize, artSize));
        nowPlayingRow.addView(artBox, new LinearLayout.LayoutParams(artSize, artSize));

        LinearLayout npText = new LinearLayout(this);
        npText.setOrientation(LinearLayout.VERTICAL);
        npTitle = text(13, "sans-serif-medium", Color.WHITE);
        npTitle.setSingleLine(true);
        npTitle.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        npTitle.setMarqueeRepeatLimit(-1);
        npTitle.setSelected(true); // scrolls only when the title is wider than the card
        npArtist = text(10, "sans-serif", 0xB3FFFFFF);
        npArtist.setSingleLine(true);
        npArtist.setEllipsize(TextUtils.TruncateAt.END);
        npBar = new NowPlayingBar(this);
        int npWidth = dp(170);
        npText.addView(npTitle, new LinearLayout.LayoutParams(npWidth, -2));
        npText.addView(npArtist, new LinearLayout.LayoutParams(npWidth, -2));
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(npWidth, dp(4));
        barLp.topMargin = dp(6);
        npText.addView(npBar, barLp);
        LinearLayout.LayoutParams npTextLp = new LinearLayout.LayoutParams(-2, -2);
        npTextLp.leftMargin = dp(12);
        nowPlayingRow.addView(npText, npTextLp);

        npButtons = new LinearLayout(this);
        npButtons.setOrientation(LinearLayout.HORIZONTAL);
        npButtons.setGravity(Gravity.CENTER_VERTICAL);
        npButtons.setVisibility(View.GONE);
        npPrev = npButton(MediaIcon.PREV, 0);
        npPlay = npButton(MediaIcon.PLAY, 1);
        npNext = npButton(MediaIcon.NEXT, 2);
        for (MediaIcon b : new MediaIcon[]{npPrev, npPlay, npNext}) {
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(34), dp(26));
            blp.leftMargin = dp(4);
            npButtons.addView(b, blp);
        }
        LinearLayout.LayoutParams npbLp = new LinearLayout.LayoutParams(-2, -2);
        npbLp.leftMargin = dp(12);
        nowPlayingRow.addView(npButtons, npbLp);

        // Sits under the top-right pills, not above the dock.
        hero.addView(nowPlayingRow, lp(-2, -2, Gravity.END | Gravity.TOP,
                dp(48), dp(80), dp(48), 0));

        title = text(34, "sans-serif-light", Color.WHITE);
        title.setAlpha(0f); // revealed with the entrance animation
        title.setShadowLayer(dp(18), 0, 0, 0x66000000);
        title.setSingleLine(true);
        bottom.addView(title, new LinearLayout.LayoutParams(-2, -2));
        ((LinearLayout.LayoutParams) title.getLayoutParams()).setMargins(dp(8), 0, 0, dp(14));

        dockRow = new LinearLayout(this);
        dockRow.setOrientation(LinearLayout.HORIZONTAL);
        dockRow.setGravity(Gravity.CENTER);
        dockRow.setClipChildren(false);
        dockRow.setClipToPadding(false);
        dockRow.setPadding(0, 0, 0, 0);
        dockRow.setBackground(null);
        LinearLayout.LayoutParams dockLp = new LinearLayout.LayoutParams(-2, -2);
        dockLp.gravity = Gravity.START;
        dockLp.leftMargin = dp(8);
        bottom.addView(dockRow, dockLp);

        // In-progress titles: right under the dock, only when there is data.
        progressLabel = text(11, "sans-serif-medium", 0x99FFFFFF);
        progressLabel.setText("CONTINUAR ASSISTINDO");
        progressLabel.setLetterSpacing(0.22f);
        progressLabel.setVisibility(View.GONE);
        content.addView(progressLabel, llp(-2, -2, dp(68), dp(4), 0, dp(14)));

        progressScroll = new HorizontalScrollView(this);
        progressScroll.setHorizontalScrollBarEnabled(false);
        progressScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        progressScroll.setClipChildren(false);
        progressScroll.setClipToPadding(false);
        progressScroll.setPadding(0, dp(10), 0, dp(6));
        progressScroll.setVisibility(View.GONE);
        progressList = new LinearLayout(this);
        progressList.setOrientation(LinearLayout.HORIZONTAL);
        progressList.setClipChildren(false);
        progressList.setClipToPadding(false);
        progressList.setPadding(0, 0, dp(24), 0);
        progressScroll.addView(progressList, new FrameLayout.LayoutParams(-2, -2));
        content.addView(progressScroll, llp(-1, -2, dp(68), 0, dp(48), dp(30)));

        // Recently used apps: below in-progress, above the full app list.
        recentLabel = text(11, "sans-serif-medium", 0x99FFFFFF);
        recentLabel.setText("RECENTES");
        recentLabel.setLetterSpacing(0.22f);
        recentLabel.setVisibility(View.GONE);
        content.addView(recentLabel, llp(-2, -2, dp(68), dp(4), 0, dp(14)));

        recentRow = new LinearLayout(this);
        recentRow.setOrientation(LinearLayout.HORIZONTAL);
        recentRow.setClipChildren(false);
        recentRow.setClipToPadding(false);
        recentRow.setVisibility(View.GONE);
        content.addView(recentRow, llp(-1, -2, dp(68), 0, dp(68), dp(30)));

        appsLabel = text(11, "sans-serif-medium", 0x99FFFFFF);
        appsLabel.setText("ALL APPS");
        appsLabel.setLetterSpacing(0.22f);
        content.addView(appsLabel, llp(-2, -2, dp(68), dp(8), 0, dp(18)));

        grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setClipChildren(false);
        grid.setClipToPadding(false);
        content.addView(grid, llp(-1, -2, dp(68), 0, dp(68), dp(160)));
        return root;
    }

    private View buildHeader() {
        FrameLayout header = new FrameLayout(this);
        header.setClipChildren(false);

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        greeting = text(10, "sans-serif-medium", 0xB3FFFFFF);
        greeting.setLetterSpacing(0.25f);
        greeting.setSingleLine(true);
        greeting.setPadding(0, 0, dp(16), 0);
        left.addView(greeting);

        LinearLayout clockRow = new LinearLayout(this);
        clockRow.setGravity(Gravity.BOTTOM);
        clock = text(54, "sans-serif-thin", Color.WHITE);
        clock.setIncludeFontPadding(false);
        clockRow.addView(clock);
        ampm = text(12, "sans-serif-light", 0xCCFFFFFF);
        clockRow.addView(ampm, llp(-2, -2, dp(6), 0, 0, dp(8)));
        left.addView(clockRow, llp(-2, -2, 0, dp(2), 0, dp(2)));

        date = text(10, "sans-serif-medium", 0x99FFFFFF);
        date.setSingleLine(true);
        date.setPadding(0, 0, dp(16), 0); // letterSpacing is not counted in the measured width
        date.setLetterSpacing(0.22f);
        left.addView(date);

        weatherView = text(10, "sans-serif-medium", 0xB3FFFFFF);
        weatherView.setSingleLine(true);
        weatherView.setLetterSpacing(0.12f);
        weatherView.setVisibility(View.GONE);
        left.addView(weatherView, llp(-2, -2, 0, dp(7), 0, 0));

        for (TextView t : new TextView[]{greeting, clock, ampm, date, weatherView}) {
            t.setShadowLayer(dp(10), 0, dp(1), 0xB3000000);
        }
        header.addView(left, new FrameLayout.LayoutParams(dp(420), -2, Gravity.START | Gravity.TOP));

        LinearLayout right = new LinearLayout(this);
        right.setGravity(Gravity.CENTER_VERTICAL);
        right.setClipChildren(false);
        TextView voice = pill("", "🎤");
        voice.setOnClickListener(v -> launchVoice());
        TextView inputs = pill("Inputs", "⇥");
        inputs.setOnClickListener(v -> showInputs(v));
        wifiPill = pill("Wi-Fi", "◉");
        wifiPill.setOnClickListener(v -> launch(new Intent(Settings.ACTION_WIFI_SETTINGS)));
        settingsPill = pill("Settings", "⚙");
        settingsPill.setOnClickListener(v -> launch(new Intent(Settings.ACTION_SETTINGS)));
        settingsPill.setOnLongClickListener(v -> { toggleMcp(); return true; });
        for (TextView p : new TextView[]{voice, inputs, wifiPill, settingsPill}) {
            right.addView(p, llp(-2, dp(30), dp(10), 0, 0, 0));
            pills.add(p);
        }
        header.addView(right, new FrameLayout.LayoutParams(-2, -2, Gravity.END | Gravity.TOP));
        return header;
    }

    private TextView pill(String label, String glyph) {
        TextView p = text(11, "sans-serif-medium", 0xE6FFFFFF);
        p.setText(glyph + "  " + label);
        p.setGravity(Gravity.CENTER);
        p.setPadding(dp(14), 0, dp(14), 0);
        p.setFocusable(true);
        p.setId(View.generateViewId());
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(15));
        bg.setColor(0x66000000);
        bg.setStroke(dp(1), 0x33FFFFFF);
        p.setBackground(bg);
        p.setOnFocusChangeListener((v, has) -> {
            bg.setColor(has ? 0xF2FFFFFF : 0x66000000);
            ((TextView) v).setTextColor(has ? 0xFF111111 : 0xE6FFFFFF);
            v.animate().scaleX(has ? 1.08f : 1f).scaleY(has ? 1.08f : 1f)
                    .setInterpolator(new OvershootInterpolator(2f)).setDuration(220).start();
            if (has) { lastFocusedId = v.getId(); scroll.smoothScrollTo(0, 0); fadeGlow(1f); }
        });
        return p;
    }

    // ---------------------------------------------------------------- apps

    /** Rebuild after a short quiet period: package broadcasts arrive in bursts at boot. */
    private void requestAppsRebuild() {
        handler.removeCallbacks(rebuildNow);
        handler.postDelayed(rebuildNow, 220);
    }

    private void rebuildAppsNow() {
        handler.removeCallbacks(rebuildNow);
        rebuildNow.run();
    }

    private void refreshAppsIfChanged() {
        android.content.pm.ChangedPackages cp = getPackageManager().getChangedPackages(packageSeq);
        if (cp != null) requestAppsRebuild();
    }

    private void rebuildApps() {
        final int gen = ++buildGeneration;
        io.execute(() -> {
            final AppSet set = resolveApps();
            runOnUiThread(() -> {
                if (gen == buildGeneration && !isDestroyed()) applyApps(set);
            });
        });
    }

    /** Result of the expensive, off-UI-thread half of a rebuild. */
    private static final class AppSet {
        final List<App> dock = new ArrayList<>();
        final List<App> rest = new ArrayList<>();
        final List<App> recent = new ArrayList<>();
        final List<WatchItem> watch = new ArrayList<>();
    }

    /** Worker thread: package query, label/banner load and glow colour sampling. */
    private AppSet resolveApps() {
        PackageManager pm = getPackageManager();
        Intent q = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
        Map<String, App> byPkg = new HashMap<>();
        for (ResolveInfo ri : pm.queryIntentActivities(q, 0)) {
            ActivityInfo ai = ri.activityInfo;
            if (hidden.contains(ai.packageName) || byPkg.containsKey(ai.packageName)) continue;
            App a = new App();
            a.pkg = ai.packageName;
            a.label = String.valueOf(ri.loadLabel(pm));
            a.component = new ComponentName(ai.packageName, ai.name);
            a.info = ai;
            byPkg.put(a.pkg, a);
        }
        // Load banners/icons/glow colours in parallel; each app owns its own record, so no sharing.
        List<App> all = new ArrayList<>(byPkg.values());
        List<java.util.concurrent.Future<?>> pending = new ArrayList<>(all.size());
        for (final App a : all) pending.add(artPool.submit(() -> loadArt(a)));
        for (java.util.concurrent.Future<?> f : pending) {
            try { f.get(); } catch (Exception ignored) { }
        }
        AppSet set = new AppSet();
        Map<String, App> allApps = new HashMap<>(byPkg);
        int dockMax = Math.min(dockPinned.size(), 8);
        for (int i = 0; i < dockMax; i++) {
            App a = byPkg.remove(dockPinned.get(i));
            if (a != null) set.dock.add(a);
        }
        set.rest.addAll(byPkg.values());
        Collections.sort(set.rest, (x, y) -> x.label.compareToIgnoreCase(y.label));

        // Recently used apps, newest first (needs usage access; empty without it).
        set.recent.addAll(computeRecent(allApps));
        set.watch.addAll(computeProgress(allApps));
        return set;
    }

    /** Worker thread: Watch Next rows plus the media-session history, newest first. */
    private List<WatchItem> computeProgress(Map<String, App> apps) {
        List<WatchItem> all = new ArrayList<>(queryWatchNext(apps));
        try {
            SharedPreferences sp = getSharedPreferences(MediaListenerService.PREFS, MODE_PRIVATE);
            JSONArray arr = new JSONArray(sp.getString(MediaListenerService.KEY, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                WatchItem w = new WatchItem();
                w.pkg = o.optString("pkg");
                w.title = o.optString("title");
                w.positionMs = o.optLong("pos");
                w.durationMs = o.optLong("dur");
                w.engagedAt = o.optLong("ts");
                w.artFile = o.optString("art");
                w.sub = o.optString("sub");
                if (MediaListenerService.isMusic(w.pkg)) continue;
                if (w.title.isEmpty() || w.pkg.isEmpty()) continue;
                w.app = apps.get(w.pkg);
                w.thumb = loadThumb(w.artFile);
                all.add(w);
            }
        } catch (Exception ignored) { }
        Map<String, WatchItem> best = new LinkedHashMap<>();
        for (WatchItem w : all) {
            String key = w.pkg + "|" + w.title;
            WatchItem prev = best.get(key);
            if (prev == null || w.engagedAt > prev.engagedAt) best.put(key, w);
        }
        List<WatchItem> out = new ArrayList<>(best.values());
        Collections.sort(out, (x, y) -> Long.compare(y.engagedAt, x.engagedAt));
        while (out.size() > WATCH_MAX) out.remove(out.size() - 1);
        return out;
    }

    /** Worker thread: Watch Next rows, newest engagement first. Needs READ_TV_LISTINGS. */
    private List<WatchItem> queryWatchNext(Map<String, App> apps) {
        List<WatchItem> out = new ArrayList<>();
        // Android TV uses watch-next-programs; this vendor build answers to watch_next_program.
        String[] uris = {"content://android.media.tv/watch_next_program",
                         "content://android.media.tv/watch-next-programs"};
        for (String u : uris) {
            Cursor c = null;
            try {
                c = getContentResolver().query(Uri.parse(u), null, null, null, null);
                if (c == null) continue;
                int iTitle = c.getColumnIndex("title");
                int iIntent = c.getColumnIndex("intent_uri");
                int iPkg = c.getColumnIndex("package_name");
                int iPos = c.getColumnIndex("last_playback_position_millis");
                int iDur = c.getColumnIndex("duration_millis");
                int iEng = c.getColumnIndex("last_engagement_time_utc_millis");
                Map<String, WatchItem> seen = new HashMap<>();
                while (c.moveToNext()) {
                    WatchItem w = new WatchItem();
                    w.title = iTitle >= 0 ? c.getString(iTitle) : null;
                    w.intentUri = iIntent >= 0 ? c.getString(iIntent) : null;
                    w.pkg = iPkg >= 0 ? c.getString(iPkg) : null;
                    w.positionMs = iPos >= 0 ? c.getLong(iPos) : 0;
                    w.durationMs = iDur >= 0 ? c.getLong(iDur) : 0;
                    w.engagedAt = iEng >= 0 ? c.getLong(iEng) : 0;
                    if (w.title == null || (w.intentUri == null && w.pkg == null)) continue;
                    if (w.durationMs > 0 && w.positionMs >= w.durationMs) continue; // finished
                    w.app = w.pkg != null ? apps.get(w.pkg) : null;
                    String key = w.pkg + "|" + w.title;
                    WatchItem prev = seen.get(key);
                    if (prev == null || w.engagedAt > prev.engagedAt) seen.put(key, w);
                }
                out.addAll(seen.values());
                Collections.sort(out, (x, y) -> Long.compare(y.engagedAt, x.engagedAt));
                while (out.size() > WATCH_MAX) out.remove(out.size() - 1);
            } catch (RuntimeException ignored) {
                out.clear();
            } finally {
                if (c != null) c.close();
            }
            if (!out.isEmpty()) break;
        }
        return out;
    }

    /** Worker thread: decode a thumbnail once at card size, in 565, and keep the last few. */
    private Bitmap loadThumb(String file) {
        if (file == null || file.isEmpty()) return null;
        synchronized (thumbCache) {
            Bitmap cached = thumbCache.get(file);
            if (cached != null && !cached.isRecycled()) return cached;
        }
        Bitmap bm = null;
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inPreferredConfig = Bitmap.Config.RGB_565;
            o.inSampleSize = 2; // files are stored at 640px wide; a 226px card does not need more
            bm = BitmapFactory.decodeFile(new java.io.File(getFilesDir(), file).getAbsolutePath(), o);
        } catch (RuntimeException ignored) { }
        if (bm != null) synchronized (thumbCache) { thumbCache.put(file, bm); }
        return bm;
    }

    /** Dock from the TV itself (long-press a tile), falling back to config.xml. */
    private List<String> readPinnedDock() {
        List<String> out = new ArrayList<>();
        String raw = getSharedPreferences("dock", MODE_PRIVATE).getString("pinned", null);
        if (raw == null) {
            out.addAll(Arrays.asList(getResources().getStringArray(R.array.dock_apps)));
            return out;
        }
        for (String s : raw.split(",")) {
            if (!s.trim().isEmpty()) out.add(s.trim());
        }
        return out;
    }

    private void toggleDock(App app) {
        if (dockPinned.contains(app.pkg)) {
            dockPinned.remove(app.pkg);
        } else if (dockPinned.size() >= 8) {
            android.widget.Toast.makeText(this, "Dock cheio (máx. 8)", android.widget.Toast.LENGTH_SHORT).show();
            return;
        } else {
            // Apps from config.xml keep their original position instead of jumping to the end.
            int pos = Arrays.asList(dockApps).indexOf(app.pkg);
            if (pos >= 0 && pos <= dockPinned.size()) dockPinned.add(pos, app.pkg);
            else dockPinned.add(app.pkg);
        }
        getSharedPreferences("dock", MODE_PRIVATE).edit()
                .putString("pinned", TextUtils.join(",", dockPinned)).apply();
        requestAppsRebuild();
    }

    private void openAppInfo(App app) {
        launch(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + app.pkg)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    /** Hold OK on a tile: pin/unpin from the dock, app info, open. */
    private void showTileActions(View anchor, App app) {
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(8), dp(8), dp(8), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(16));
        bg.setColor(0xF02A2A2E);
        bg.setStroke(dp(1), 0x26FFFFFF);
        list.setBackground(bg);

        PopupWindow pw = new PopupWindow(list, dp(300), -2, true);
        boolean pinned = dockPinned.contains(app.pkg);
        List<TextView> rows = new ArrayList<>();
        rows.add(inputRow(pinned ? "Remover do dock" : "Fixar no dock", () -> toggleDock(app)));
        rows.add(inputRow("Informações do app", () -> openAppInfo(app)));
        rows.add(inputRow("Abrir", () -> openPackage(app.pkg)));
        for (TextView r : rows) {
            r.setOnClickListener(v -> { pw.dismiss(); ((Runnable) r.getTag()).run(); });
            list.addView(r, new LinearLayout.LayoutParams(-1, dp(40)));
        }
        for (int i = 0; i < rows.size(); i++) {
            TextView r = rows.get(i);
            r.setNextFocusUpId(rows.get(Math.max(0, i - 1)).getId());
            r.setNextFocusDownId(rows.get(Math.min(rows.size() - 1, i + 1)).getId());
            r.setNextFocusLeftId(r.getId());
            r.setNextFocusRightId(r.getId());
        }
        pw.setOutsideTouchable(true);
        pw.setElevation(dp(16));
        pw.setOnDismissListener(() -> anchor.requestFocus());
        pw.showAtLocation(anchor, Gravity.CENTER, 0, 0);
        rows.get(0).requestFocus();
    }

    /** Worker thread: recently used launcher apps, newest first. */
    private List<App> computeRecent(Map<String, App> apps) {
        List<App> out = new ArrayList<>();
        Map<String, Long> lastUsed = recentLastUsed();
        if (lastUsed.isEmpty()) return out;
        List<Map.Entry<String, Long>> byTime = new ArrayList<>(lastUsed.entrySet());
        Collections.sort(byTime, (x, y) -> Long.compare(y.getValue(), x.getValue()));
        for (Map.Entry<String, Long> e : byTime) {
            if (out.size() >= cols) break;
            App a = apps.get(e.getKey());
            if (a != null) out.add(a);
        }
        return out;
    }

    /** Worker thread: last-used time per package, or empty when usage access is not granted. */
    private Map<String, Long> recentLastUsed() {
        Map<String, Long> out = new HashMap<>();
        try {
            UsageStatsManager usm = (UsageStatsManager) getSystemService(USAGE_STATS_SERVICE);
            if (usm == null) return out;
            long now = System.currentTimeMillis();
            List<UsageStats> stats = usm.queryUsageStats(
                    UsageStatsManager.INTERVAL_BEST, now - 30L * 24 * 60 * 60 * 1000, now);
            if (stats == null) return out;
            for (UsageStats s : stats) {
                long t = s.getLastTimeUsed();
                if (t <= 0) continue;
                Long prev = out.get(s.getPackageName());
                if (prev == null || t > prev) out.put(s.getPackageName(), t);
            }
        } catch (RuntimeException ignored) { }
        return out;
    }

    /** Worker thread: banner/icon and glow colour for one app. */
    private void loadArt(App a) {
        PackageManager pm = getPackageManager();
        Drawable banner = a.info.loadBanner(pm);
        if (banner == null) banner = a.info.applicationInfo.loadBanner(pm);
        a.isBanner = banner != null;
        a.art = banner != null ? shrink(banner) : a.info.loadIcon(pm);
        a.color = sampleColor(a.pkg, a.art);
    }

    /** Banners come at full panel size (1280x720); the cards are ~226px wide. Keep the memory. */
    private Drawable shrink(Drawable d) {
        try {
            Bitmap bm = null;
            if (d instanceof android.graphics.drawable.BitmapDrawable) {
                bm = ((android.graphics.drawable.BitmapDrawable) d).getBitmap();
            }
            if (bm != null && bm.getWidth() > 384) {
                int h = Math.max(1, bm.getHeight() * 384 / bm.getWidth());
                Bitmap small = Bitmap.createScaledBitmap(bm, 384, h, true);
                return new android.graphics.drawable.BitmapDrawable(getResources(), small);
            }
        } catch (RuntimeException ignored) { }
        return d;
    }

    /** UI thread: attach the resolved apps and restore focus. */
    private void applyApps(AppSet set) {
        List<App> dock = set.dock, rest = set.rest;
        android.content.pm.ChangedPackages cp = getPackageManager().getChangedPackages(packageSeq);
        if (cp != null) packageSeq = cp.getSequenceNumber();

        dockRow.removeAllViews();
        grid.removeAllViews();
        recentRow.removeAllViews();
        dockCards.clear();
        gridCards.clear();
        recentCards.clear();

        // Fixed-width tiles (capped) keep the band short: 4 apps are 150dp, 8 shrink to fit.
        int gap = dp(10);
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int available = screenW - dp(96) - dp(16);
        int count = Math.max(1, dock.size());
        int tileW = Math.min(dp(150), (available - gap * (count - 1)) / count);
        for (int i = 0; i < dock.size(); i++) {
            View tile = tile(dock.get(i), dockCards, true);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(tileW, -2);
            p.setMargins(i == 0 ? 0 : gap, 0, 0, 0);
            dockRow.addView(tile, p);
        }

        LinearLayout row = null;
        for (int i = 0; i < rest.size(); i++) {
            if (i % cols == 0) {
                row = new LinearLayout(this);
                row.setClipChildren(false);
                row.setClipToPadding(false);
                grid.addView(row, llp(-1, -2, 0, 0, 0, dp(26)));
            }
            View tile = tile(rest.get(i), gridCards, false);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -2, 1f);
            p.setMargins(i % cols == 0 ? 0 : dp(10), 0, i % cols == cols - 1 ? 0 : dp(10), 0);
            row.addView(tile, p);
        }
        // Pad the last row so tiles keep their width.
        if (row != null) for (int i = rest.size() % cols; i != 0 && i < cols; i++) {
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, 1, 1f);
            p.setMargins(dp(10), 0, i == cols - 1 ? 0 : dp(10), 0);
            row.addView(new View(this), p);
        }
        appByPkg.clear();
        for (App a : dock) appByPkg.put(a.pkg, a);
        for (App a : rest) appByPkg.put(a.pkg, a);
        List<App> snap = new ArrayList<>(dock);
        snap.addAll(rest);
        appsSnapshot = java.util.Collections.unmodifiableList(snap);
        applyRecent(set.recent);
        applyWatch(set.watch);

        appsLabel.setVisibility(rest.isEmpty() ? View.GONE : View.VISIBLE);
        wireFocus();

        if (!dock.isEmpty()) { title.setText(dock.get(0).label); setGlow(dock.get(0).color); }
        View last = lastFocusedId == View.NO_ID ? null : findViewById(lastFocusedId);
        if (last != null) last.requestFocus();
        else if (!dockCards.isEmpty()) dockCards.get(0).requestFocus();
        lastDynamicSig = dynamicSignature(set.recent, set.watch);
        if (entrancePending) { entrancePending = false; playEntrance(); }
    }

    /** UI thread: rebuild the "RECENTES" row from a resolved list. */
    private void applyRecent(List<App> recent) {
        recentRow.removeAllViews();
        recentCards.clear();
        if (!recent.isEmpty()) {
            for (int i = 0; i < recent.size(); i++) {
                View tile = tile(recent.get(i), recentCards, false);
                LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -2, 1f);
                p.setMargins(i == 0 ? 0 : dp(10), 0, i == recent.size() - 1 ? 0 : dp(10), 0);
                recentRow.addView(tile, p);
            }
            for (int i = recent.size(); i < cols; i++) {
                LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, 1, 1f);
                p.setMargins(dp(10), 0, i == cols - 1 ? 0 : dp(10), 0);
                recentRow.addView(new View(this), p);
            }
        }
        recentRow.setVisibility(recent.isEmpty() ? View.GONE : View.VISIBLE);
        recentLabel.setVisibility(recent.isEmpty() ? View.GONE : View.VISIBLE);
    }

    /** UI thread: rebuild the horizontally scrolled "CONTINUAR ASSISTINDO" row. */
    private void applyWatch(List<WatchItem> watch) {
        progressList.removeAllViews();
        progressCards.clear();
        for (int i = 0; i < watch.size(); i++) {
            WatchItem w = watch.get(i);
            float frac = w.durationMs > 0 ? (float) w.positionMs / w.durationMs : -1f;
            View tile = watchTile(w, frac);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(170), -2);
            p.setMargins(i == 0 ? 0 : dp(10), 0, 0, 0);
            progressList.addView(tile, p);
        }
        boolean has = !watch.isEmpty();
        progressScroll.setVisibility(has ? View.VISIBLE : View.GONE);
        progressLabel.setVisibility(has ? View.VISIBLE : View.GONE);
    }

    /**
     * Coming back from an app changes usage order (and may add Watch Next rows) without changing the
     * package list, so refresh just those two rows instead of rebuilding every tile.
     */
    private void refreshDynamicRows() {
        if (appByPkg.isEmpty()) return; // first full build still running; it fills the rows
        final Map<String, App> snapshot = new HashMap<>(appByPkg);
        final int gen = buildGeneration;
        io.execute(() -> {
            final List<App> recent = computeRecent(snapshot);
            final List<WatchItem> watch = computeProgress(snapshot);
            final String sig = dynamicSignature(recent, watch);
            runOnUiThread(() -> {
                if (gen != buildGeneration || isDestroyed()) return;
                if (sig.equals(lastDynamicSig)) return; // nothing changed: keep the views
                lastDynamicSig = sig;
                applyRecent(recent);
                applyWatch(watch);
                wireFocus();
                if (getCurrentFocus() == null && !dockCards.isEmpty()) dockCards.get(0).requestFocus();
            });
        });
    }

    private static String dynamicSignature(List<App> recent, List<WatchItem> watch) {
        StringBuilder sb = new StringBuilder();
        for (App a : recent) sb.append(a.pkg).append(';');
        sb.append('|');
        for (WatchItem w : watch) {
            sb.append(w.pkg).append(':').append(w.title).append(':')
                    .append(w.positionMs / 1000).append(';');
        }
        return sb.toString();
    }

    /** A 16:9 card with the app's banner; the name shows under it while focused. */
    private View tile(App app, List<View> bucket, boolean inDock) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setClipChildren(false);
        box.setClipToPadding(false);

        FrameLayout card = new AspectFrame(this);
        card.setId(View.generateViewId());
        card.setFocusable(true);
        card.setClickable(true);
        card.setTag(app);
        card.setContentDescription(app.label);
        card.setClipToOutline(true);
        card.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(10));
            }
        });
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(app.isBanner ? 0xFF1C1C1E : darken(app.color, 0.45f));
        card.setBackground(bg);

        ImageView img = new ImageView(this);
        img.setImageDrawable(app.art);
        if (app.isBanner) {
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            card.addView(img, new FrameLayout.LayoutParams(-1, -1));
        } else {
            img.setScaleType(ImageView.ScaleType.FIT_CENTER);
            card.addView(img, new FrameLayout.LayoutParams(-1, -1));
            img.setPadding(dp(22), dp(14), dp(22), dp(14));
        }

        // Focus ring and sheen, drawn above the art.
        GradientDrawable ring = new GradientDrawable();
        ring.setCornerRadius(dp(10));
        ring.setStroke(dp(2), 0xE6FFFFFF);
        ring.setOrientation(GradientDrawable.Orientation.TL_BR);
        ring.setColors(new int[]{0x26FFFFFF, 0x00FFFFFF, 0x00FFFFFF});
        View shine = new View(this);
        shine.setBackground(ring);
        shine.setAlpha(0f);
        card.addView(shine, new FrameLayout.LayoutParams(-1, -1));

        box.addView(card, new LinearLayout.LayoutParams(-1, -2));

        TextView label = text(11, "sans-serif-medium", Color.WHITE);
        label.setText(app.label);
        label.setSingleLine(true);
        label.setGravity(Gravity.CENTER);
        label.setAlpha(0f);
        if (!inDock) box.addView(label, llp(-1, -2, 0, dp(10), 0, 0));

        card.setOnClickListener(v -> launch(new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
                .setComponent(app.component)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)));
        card.setOnLongClickListener(v -> { showTileActions(v, app); return true; });
        card.setOnFocusChangeListener((v, has) -> {
            float s = has ? (inDock ? 1.12f : 1.1f) : 1f;
            v.animate().scaleX(s).scaleY(s).translationZ(has ? dp(14) : 0)
                    .setInterpolator(has ? new OvershootInterpolator(1.8f) : new DecelerateInterpolator())
                    .setDuration(has ? 320 : 200).start();
            shine.animate().alpha(has ? 1f : 0f).setDuration(160).start();
            label.animate().alpha(has ? 1f : 0f).translationY(has ? dp(4) : 0).setDuration(200).start();
            if (!has) return;
            lastFocusedId = v.getId();
            if (inDock) {
                // Remember where we came from so Down from the now-playing card returns here.
                lastDockFocusId = v.getId();
                if (nowPlayingRow != null) nowPlayingRow.setNextFocusDownId(v.getId());
                if (npPrev != null) {
                    npPrev.setNextFocusDownId(v.getId());
                    npPlay.setNextFocusDownId(v.getId());
                    npNext.setNextFocusDownId(v.getId());
                }
                title.setText(app.label);
                title.animate().alpha(1f).setDuration(200).start();
                animateGlow(app.color);
                fadeGlow(1f);
                scroll.smoothScrollTo(0, 0);
            } else {
                fadeGlow(0.35f);
                title.animate().alpha(0f).setDuration(200).start();
                scrollToRow(box);
            }
        });

        bucket.add(card);
        return box;
    }

    /** Card for a Watch Next title: the app's art, the title underneath and a resume progress line. */
    private View watchTile(WatchItem w, float fraction) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setClipChildren(false);
        box.setClipToPadding(false);

        FrameLayout card = new AspectFrame(this);
        card.setId(View.generateViewId());
        card.setFocusable(true);
        card.setClickable(true);
        card.setContentDescription(w.title);
        card.setClipToOutline(true);
        card.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(10));
            }
        });
        int base = w.app != null ? w.app.color : 0xFF3A3A3A;
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(w.app != null && w.app.isBanner ? 0xFF1C1C1E : darken(base, 0.45f));
        card.setBackground(bg);

        if (w.thumb != null) {
            ImageView img = new ImageView(this);
            img.setImageBitmap(w.thumb);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            card.addView(img, new FrameLayout.LayoutParams(-1, -1));
        } else if (w.app != null && w.app.art != null) {
            ImageView img = new ImageView(this);
            img.setImageDrawable(w.app.art);
            if (w.app.isBanner) {
                img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            } else {
                img.setScaleType(ImageView.ScaleType.FIT_CENTER);
                img.setPadding(dp(18), dp(10), dp(18), dp(10));
            }
            card.addView(img, new FrameLayout.LayoutParams(-1, -1));
        }

        if (fraction >= 0f) {
            // The art can be white (YouTube), so darken the bottom strip before drawing the bar.
            View scrim = new View(this);
            scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{0x00000000, 0x59000000}));
            FrameLayout.LayoutParams scrimLp = new FrameLayout.LayoutParams(-1, dp(40), Gravity.BOTTOM);
            card.addView(scrim, scrimLp);

            NowPlayingBar bar = new NowPlayingBar(this);
            bar.setProgress(fraction);
            FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(-1, dp(6), Gravity.BOTTOM);
            barLp.leftMargin = dp(10);
            barLp.rightMargin = dp(10);
            barLp.bottomMargin = dp(10);
            card.addView(bar, barLp);
        }

        GradientDrawable ring = new GradientDrawable();
        ring.setCornerRadius(dp(10));
        ring.setStroke(dp(2), 0xE6FFFFFF);
        ring.setOrientation(GradientDrawable.Orientation.TL_BR);
        ring.setColors(new int[]{0x26FFFFFF, 0x00FFFFFF, 0x00FFFFFF});
        View shine = new View(this);
        shine.setBackground(ring);
        shine.setAlpha(0f);
        card.addView(shine, new FrameLayout.LayoutParams(-1, -1));

        box.addView(card, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        TextView label = text(11, "sans-serif-medium", Color.WHITE);
        label.setText(w.title);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        label.setMarqueeRepeatLimit(-1);
        label.setGravity(Gravity.CENTER);
        labels.addView(label, new LinearLayout.LayoutParams(-1, -2));
        if (w.sub != null && !w.sub.isEmpty()) {
            TextView sub = text(10, "sans-serif", 0xB3FFFFFF);
            sub.setText(w.sub);
            sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            sub.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, -2);
            slp.topMargin = dp(1);
            labels.addView(sub, slp);
        }
        box.addView(labels, llp(-1, -2, 0, dp(8), 0, 0));

        card.setOnClickListener(v -> openWatch(w));
        card.setOnFocusChangeListener((v, has) -> {
            float s = has ? 1.1f : 1f;
            v.animate().scaleX(s).scaleY(s).translationZ(has ? dp(14) : 0)
                    .setInterpolator(has ? new OvershootInterpolator(1.8f) : new DecelerateInterpolator())
                    .setDuration(has ? 320 : 200).start();
            shine.animate().alpha(has ? 1f : 0f).setDuration(160).start();
            label.setSelected(has); // marquee the full title while the card is focused
            if (!has) return;
            lastFocusedId = v.getId();
            fadeGlow(0.35f);
            title.animate().alpha(0f).setDuration(200).start();
            scrollToRow(box);
        });

        progressCards.add(card);
        return box;
    }

    /** Watch Next hands back a per-title intent; fall back to the app when it does not resolve. */
    private void openWatch(WatchItem w) {
        if (w.intentUri != null) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(w.intentUri))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return;
            } catch (RuntimeException ignored) { }
        }
        if (w.pkg != null) openPackage(w.pkg);
    }

    /** Explicit D-pad targets: one row per press, ends of rows and of the top bar don't wrap. */
    private void wireFocus() {
        if (pills.isEmpty()) return;
        int d = dockCards.size(), g = gridCards.size();
        int rc = recentCards.size(), pc = progressCards.size();
        boolean np = nowPlayingRow != null && nowPlayingRow.getVisibility() == View.VISIBLE;
        boolean npButtonsOn = np && npButtons != null && npButtons.getVisibility() == View.VISIBLE;
        // Entering the now playing card lands on play/pause when the controls are available.
        int npEntryId = npButtonsOn ? npPlay.getId() : (np ? nowPlayingRow.getId() : View.NO_ID);
        // Pills sit right above the now playing card; Down goes there first, then to the
        // dock card that was focused before (or the middle one when nothing was).
        int dockFallback = lastDockFocusId != View.NO_ID && findViewById(lastDockFocusId) != null
                ? lastDockFocusId
                : d > 0 ? dockCards.get(Math.min(d - 1, d / 2)).getId() : View.NO_ID;
        int pillsDownId = np ? npEntryId : (dockFallback != View.NO_ID ? dockFallback : pills.get(0).getId());
        for (int i = 0; i < pills.size(); i++) {
            View p = pills.get(i);
            p.setNextFocusLeftId(i == 0 ? p.getId() : pills.get(i - 1).getId());
            p.setNextFocusRightId(i == pills.size() - 1 ? p.getId() : pills.get(i + 1).getId());
            p.setNextFocusUpId(p.getId());
            p.setNextFocusDownId(pillsDownId);
        }
        int topId = pills.get(0).getId();
        for (int i = 0; i < d; i++) {
            View c = dockCards.get(i);
            c.setNextFocusUpId(np ? npEntryId : topId);
            c.setNextFocusLeftId(i == 0 ? c.getId() : dockCards.get(i - 1).getId());
            c.setNextFocusRightId(i == d - 1 ? c.getId() : dockCards.get(i + 1).getId());
            c.setNextFocusDownId(pc > 0 ? progressCards.get(Math.min(i, pc - 1)).getId()
                    : rc > 0 ? recentCards.get(Math.min(i, rc - 1)).getId()
                    : g > 0 ? gridCards.get(Math.min(i, g - 1)).getId() : c.getId());
        }
        if (np) {
            View down = lastDockFocusId != View.NO_ID ? findViewById(lastDockFocusId) : null;
            if (down == null && d > 0) down = dockCards.get(d - 1);
            int downId = down != null ? down.getId() : topId;
            nowPlayingRow.setNextFocusUpId(topId);
            nowPlayingRow.setNextFocusDownId(downId);
            nowPlayingRow.setNextFocusLeftId(nowPlayingRow.getId());
            nowPlayingRow.setNextFocusRightId(npButtonsOn ? npPrev.getId() : nowPlayingRow.getId());
            if (npButtonsOn) {
                // card -> prev -> play -> next -> card
                npPrev.setNextFocusLeftId(nowPlayingRow.getId());
                npPrev.setNextFocusRightId(npPlay.getId());
                npPlay.setNextFocusLeftId(npPrev.getId());
                npPlay.setNextFocusRightId(npNext.getId());
                npNext.setNextFocusLeftId(npPlay.getId());
                npNext.setNextFocusRightId(nowPlayingRow.getId());
                for (View b : new View[]{npPrev, npPlay, npNext}) {
                    b.setNextFocusUpId(topId);
                    b.setNextFocusDownId(downId);
                }
            }
        }
        for (int i = 0; i < rc; i++) {
            View c = recentCards.get(i);
            c.setNextFocusUpId(pc > 0 ? progressCards.get(Math.min(i, pc - 1)).getId()
                    : d > 0 ? dockCards.get(Math.min(i, d - 1)).getId() : topId);
            c.setNextFocusDownId(g > 0 ? gridCards.get(Math.min(i, g - 1)).getId() : c.getId());
            c.setNextFocusLeftId(i == 0 ? c.getId() : recentCards.get(i - 1).getId());
            c.setNextFocusRightId(i == rc - 1 ? c.getId() : recentCards.get(i + 1).getId());
        }
        for (int i = 0; i < pc; i++) {
            View c = progressCards.get(i);
            c.setNextFocusUpId(d > 0 ? dockCards.get(Math.min(i, d - 1)).getId() : topId);
            c.setNextFocusDownId(rc > 0 ? recentCards.get(Math.min(i, rc - 1)).getId()
                    : g > 0 ? gridCards.get(Math.min(i, g - 1)).getId() : c.getId());
            c.setNextFocusLeftId(i == 0 ? c.getId() : progressCards.get(i - 1).getId());
            c.setNextFocusRightId(i == pc - 1 ? c.getId() : progressCards.get(i + 1).getId());
        }
        int lastRow = (g - 1) / cols;
        for (int j = 0; j < g; j++) {
            View c = gridCards.get(j);
            int r = j / cols, col = j % cols;
            c.setNextFocusUpId(r != 0 ? gridCards.get(j - cols).getId()
                    : rc > 0 ? recentCards.get(Math.min(col, rc - 1)).getId()
                    : pc > 0 ? progressCards.get(Math.min(col, pc - 1)).getId()
                    : d > 0 ? dockCards.get(Math.min(col, d - 1)).getId() : topId);
            c.setNextFocusDownId(j + cols < g ? gridCards.get(j + cols).getId()
                    : r < lastRow ? gridCards.get(g - 1).getId() : c.getId());
            c.setNextFocusLeftId(col == 0 ? c.getId() : gridCards.get(j - 1).getId());
            c.setNextFocusRightId(col == cols - 1 || j == g - 1 ? c.getId() : gridCards.get(j + 1).getId());
        }
    }

    private void scrollToRow(View tileBox) {
        int y = 0;
        for (View v = tileBox; v != null && v != content; v = (View) v.getParent()) y += v.getTop();
        // One rule for every row: pin it near the top, so repeated Down always scrolls forward
        // (the old "first grid row shows the dock" case made the view jump back up).
        int target = y - dp(50);
        int max = Math.max(0, content.getHeight() - scroll.getHeight());
        scroll.smoothScrollTo(0, Math.max(0, Math.min(target, max)));
    }

    // ---------------------------------------------------------------- inputs

    private void showInputs(View anchor) {
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(8), dp(8), dp(8), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(16));
        bg.setColor(0xF02A2A2E);
        bg.setStroke(dp(1), 0x26FFFFFF);
        list.setBackground(bg);

        PopupWindow pw = new PopupWindow(list, dp(200), -2, true);
        List<TextView> rows = new ArrayList<>();

        TvInputManager tim = (TvInputManager) getSystemService(TV_INPUT_SERVICE);
        List<TvInputInfo> inputs = new ArrayList<>();
        if (tim != null) for (TvInputInfo t : tim.getTvInputList()) {
            if (t.isPassthroughInput() && !t.isHidden(this)) inputs.add(t);
        }
        Collections.sort(inputs, (x, y) -> inputLabel(x).compareToIgnoreCase(inputLabel(y)));
        String current = Settings.Global.getString(getContentResolver(), "com.realtek.tv_current_input_id");
        for (TvInputInfo t : inputs) {
            String label = inputLabel(t);
            if (current != null && current.equals(t.getId())) label = "• " + label;
            rows.add(inputRow(label, () -> {
                Intent i = new Intent(Intent.ACTION_VIEW, TvContract.buildChannelUriForPassthroughInput(t.getId()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (!launch(i)) openPackage(inputPickerPkg);
            }));
        }
        if (isInstalled(liveTvPkg)) rows.add(inputRow("Live TV", () -> openPackage(liveTvPkg)));
        if (inputs.isEmpty() && isInstalled(inputPickerPkg)) rows.add(inputRow("All sources…", () -> openPackage(inputPickerPkg)));

        if (rows.isEmpty()) rows.add(inputRow("Settings", () -> launch(new Intent(Settings.ACTION_SETTINGS))));
        for (TextView r : rows) {
            r.setOnClickListener(v -> { pw.dismiss(); ((Runnable) v.getTag()).run(); });
            list.addView(r, new LinearLayout.LayoutParams(-1, dp(36)));
        }
        for (int i = 0; i < rows.size(); i++) {
            TextView r = rows.get(i);
            r.setNextFocusUpId(rows.get(Math.max(0, i - 1)).getId());
            r.setNextFocusDownId(rows.get(Math.min(rows.size() - 1, i + 1)).getId());
            r.setNextFocusLeftId(r.getId());
            r.setNextFocusRightId(r.getId());
        }
        pw.setOutsideTouchable(true);
        pw.setElevation(dp(16));
        pw.setOnDismissListener(() -> { inputsPopup = null; anchor.requestFocus(); });
        inputsPopup = pw;
        pw.showAsDropDown(anchor, 0, dp(8), Gravity.START);
        rows.get(0).requestFocus();
    }

    private String inputLabel(TvInputInfo t) {
        CharSequence c = t.loadCustomLabel(this);
        if (c == null || c.length() == 0) c = t.loadLabel(this);
        return String.valueOf(c);
    }

    private TextView inputRow(String label, Runnable action) {
        TextView r = text(13, "sans-serif", Color.WHITE);
        r.setText(label);
        r.setTag(action);
        r.setId(View.generateViewId());
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(14), 0, dp(14), 0);
        r.setFocusable(true);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        bg.setColor(Color.TRANSPARENT);
        r.setBackground(bg);
        r.setOnFocusChangeListener((v, has) -> {
            bg.setColor(has ? 0xF2FFFFFF : Color.TRANSPARENT);
            r.setTextColor(has ? 0xFF111111 : Color.WHITE);
        });
        return r;
    }

    // ---------------------------------------------------------------- now playing

    /** Read the active media session and render it; falls back to the newest history entry. */
    private void refreshNowPlaying() {
        List<MediaController> sessions = null;
        MediaSessionManager msm = (MediaSessionManager) getSystemService(MEDIA_SESSION_SERVICE);
        if (msm != null) {
            try {
                sessions = msm.getActiveSessions(new ComponentName(this, MediaListenerService.class));
            } catch (SecurityException e) {
                // Notification-listener access not granted yet: fall through to the history.
            }
        }
        MediaController playing = null, paused = null;
        if (sessions != null) {
            for (MediaController c : sessions) {
                PlaybackState ps = c.getPlaybackState();
                if (ps == null) continue;
                int st = ps.getState();
                if (st == PlaybackState.STATE_PLAYING) { playing = c; break; }
                if (paused == null && (st == PlaybackState.STATE_PAUSED
                        || st == PlaybackState.STATE_BUFFERING)) paused = c;
            }
        }
        if (playing != null) { bindNowPlaying(playing); return; }
        // A live paused session still has working transport controls, so prefer it over history.
        if (paused != null) { bindNowPlaying(paused); return; }

        WatchItem last = newestHistory();
        long ageMs = last == null ? Long.MAX_VALUE : System.currentTimeMillis() - last.engagedAt;
        // Right after leaving an app its session is already gone; keep showing what it was.
        if (last != null && ageMs <= 30L * 60 * 1000) { stopNowPlaying(); renderHistory(last); return; }
        if (last != null && ageMs <= 24L * 3600 * 1000) { stopNowPlaying(); renderHistory(last); return; }
        hideNowPlaying();
    }

    /** Newest entry of the session history the listener recorded, or null. */
    private WatchItem newestHistory() {
        try {
            SharedPreferences sp = getSharedPreferences(MediaListenerService.PREFS, MODE_PRIVATE);
            JSONArray arr = new JSONArray(sp.getString(MediaListenerService.KEY, "[]"));
            if (arr.length() == 0) return null;
            JSONObject o = arr.getJSONObject(0);
            WatchItem w = new WatchItem();
            w.pkg = o.optString("pkg");
            w.title = o.optString("title");
            w.sub = o.optString("sub");
            w.artFile = o.optString("art");
            w.positionMs = o.optLong("pos");
            w.durationMs = o.optLong("dur");
            w.engagedAt = o.optLong("ts");
            return w.pkg.isEmpty() || w.title.isEmpty() ? null : w;
        } catch (Exception e) {
            return null;
        }
    }

    /** Render a history entry as if it were playing: same card, frozen progress, click opens the app. */
    private void renderHistory(WatchItem w) {
        npPackage = w.pkg;
        npTitle.setText(w.title);
        npArtist.setText(w.sub == null ? "" : w.sub);
        Bitmap bm = null;
        if (w.artFile != null && !w.artFile.isEmpty()) {
            try {
                bm = BitmapFactory.decodeFile(new java.io.File(getFilesDir(), w.artFile).getAbsolutePath());
            } catch (RuntimeException ignored) { }
        }
        if (bm != null) {
            npArt.setImageBitmap(bm);
        } else {
            try { npArt.setImageDrawable(getPackageManager().getApplicationIcon(w.pkg)); }
            catch (PackageManager.NameNotFoundException e) { npArt.setImageDrawable(null); }
        }
        boolean focused = nowPlayingRow.hasFocus(); // ring while the widget or one of its controls has focus
        npBg.setColors(new int[]{withAlpha(artTint(bm), 0.92f), 0xF2000000});
        npBg.setStroke(dp(focused ? 2 : 1), focused ? 0xFFFFFFFF : 0x26FFFFFF);
        nowPlayingRow.setBackground(npBg);
        npPosition = w.positionMs;
        npDuration = w.durationMs;
        npSpeed = 0f;
        npUpdatedAt = 0;
        npArtUri = null;
        npPlaying = false;
        tickNowPlaying();
        npButtons.setVisibility(View.GONE);
        requestCover(false, null);
        nowPlayingRow.setVisibility(View.VISIBLE);
        wireFocus();
        if (getCurrentFocus() == null) nowPlayingRow.requestFocus();
    }

    private void bindNowPlaying(MediaController c) {
        if (npController != c) {
            if (npController != null) {
                try { npController.unregisterCallback(npCallback); } catch (RuntimeException ignored) { }
            }
            npController = c;
            c.registerCallback(npCallback);
        }
        MediaMetadata md = c.getMetadata();
        if (md == null) { hideNowPlaying(); return; }
        npPackage = c.getPackageName();
        CharSequence title = md.getDescription().getTitle();
        CharSequence artist = md.getDescription().getSubtitle();
        if (artist == null) artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST);
        npTitle.setText(title != null ? title : "Tocando agora");
        npArtist.setText(artist != null ? artist : "");
        Bitmap art = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
        if (art == null) art = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
        if (art == null) art = md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
        if (art != null) {
            npArt.setImageBitmap(art);
        } else {
            try { npArt.setImageDrawable(getPackageManager().getApplicationIcon(c.getPackageName())); }
            catch (PackageManager.NameNotFoundException e) { npArt.setImageDrawable(null); }
        }
        String artUri = md.getString(MediaMetadata.METADATA_KEY_ART_URI);
        if (artUri == null) artUri = md.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI);
        npArtUri = artUri;
        // Tint the card with a dark version of the cover so the art and the card feel like one piece.
        boolean focused = nowPlayingRow.hasFocus(); // ring while the widget or one of its controls has focus
        npBg.setColors(new int[]{withAlpha(artTint(art), 0.92f), 0xF2000000});
        npBg.setStroke(dp(focused ? 2 : 1), focused ? 0xFFFFFFFF : 0x26FFFFFF);
        nowPlayingRow.setBackground(npBg);
        PlaybackState ps = c.getPlaybackState();
        if (ps != null) {
            npPosition = ps.getPosition();
            npSpeed = ps.getPlaybackSpeed();
            npUpdatedAt = ps.getLastPositionUpdateTime();
        }
        npDuration = md.getLong(MediaMetadata.METADATA_KEY_DURATION);
        int st = ps == null ? PlaybackState.STATE_NONE : ps.getState();
        // Buffering is still "playing" for the backdrop: a track change must not flash it off.
        boolean playing = st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING;
        npPlaying = playing;
        npButtons.setVisibility(View.VISIBLE);
        npPlay.setKind(playing ? MediaIcon.PLAYING : MediaIcon.PLAY);
        if (playing && art != null) {
            requestCover(true, art);
        } else {
            requestCover(false, null);
        }
        // The session sometimes points at a much larger copy than the inline bitmap (Spotify does).
        if (artUri != null && (artUri.startsWith("http://") || artUri.startsWith("https://"))) {
            loadRemoteArt(artUri);
        }
        nowPlayingRow.setVisibility(View.VISIBLE);
        wireFocus();
        tickNowPlaying();
        handler.removeCallbacks(npTick);
        handler.postDelayed(npTick, 2000);
    }

    /** Dark, muted tint of the cover, used as the card background. */
    private int artTint(Bitmap bm) {
        if (bm == null) return 0xFF1C1C1E;
        try {
            Bitmap one = Bitmap.createScaledBitmap(bm, 1, 1, true);
            int c = one.getPixel(0, 0);
            one.recycle();
            float[] hsv = new float[3];
            Color.colorToHSV(c, hsv);
            hsv[1] = Math.min(0.75f, Math.max(0.35f, hsv[1]));
            hsv[2] = 0.26f;
            return Color.HSVToColor(hsv);
        } catch (RuntimeException e) {
            return 0xFF1C1C1E;
        }
    }

    /** Fetch the larger cover the session declares, on a worker, and cache it. */
    private void loadRemoteArt(final String url) {
        Bitmap cached;
        synchronized (artCache) { cached = artCache.get(url); }
        if (cached != null) { applyRemoteArt(cached); return; }
        io.execute(() -> {
            Bitmap bm = null;
            try {
                java.net.HttpURLConnection conn =
                        (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                conn.setConnectTimeout(4000);
                conn.setReadTimeout(6000);
                conn.setInstanceFollowRedirects(true);
                try (java.io.InputStream in = conn.getInputStream()) {
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inPreferredConfig = Bitmap.Config.RGB_565;
                    bm = BitmapFactory.decodeStream(in, null, o);
                }
                conn.disconnect();
            } catch (Exception ignored) { }
            final Bitmap result = bm;
            if (result == null) return;
            synchronized (artCache) { artCache.put(url, result); }
            runOnUiThread(() -> {
                if (!isDestroyed() && url.equals(npArtUri)) applyRemoteArt(result);
            });
        });
    }

    private void applyRemoteArt(Bitmap bm) {
        npArt.setImageBitmap(bm);
        if (npPlaying) requestCover(true, bm);
    }

    private void tickNowPlaying() {        if (npBar == null) return;
        if (npDuration <= 0) { npBar.setProgress(0f); return; }
        long pos = npPosition;
        if (npSpeed > 0f && npUpdatedAt > 0L) {
            pos += (long) (npSpeed * (SystemClock.elapsedRealtime() - npUpdatedAt));
        }
        npBar.setProgress(pos / (float) npDuration);
    }

    private void hideNowPlaying() {
        handler.removeCallbacks(npTick);
        if (nowPlayingRow != null) nowPlayingRow.setVisibility(View.GONE);
        requestCover(false, null);
        wireFocus();
    }

    private void stopNowPlaying() {
        handler.removeCallbacks(npTick);
        if (npController != null) {
            try { npController.unregisterCallback(npCallback); } catch (RuntimeException ignored) { }
            npController = null;
        }
    }

    // ---------------------------------------------------------------- status

    private void updateClock() {
        Calendar now = Calendar.getInstance();
        int h = now.get(Calendar.HOUR_OF_DAY);
        greeting.setText(h < 5 ? "GOOD NIGHT" : h < 12 ? "GOOD MORNING" : h < 17 ? "GOOD AFTERNOON" : "GOOD EVENING");
        boolean is24 = android.text.format.DateFormat.is24HourFormat(this);
        clock.setText(new SimpleDateFormat(is24 ? "H:mm" : "h:mm", Locale.getDefault()).format(now.getTime()));
        ampm.setText(is24 ? "" : (h < 12 ? "AM" : "PM"));
        date.setText(new SimpleDateFormat("EEEE  d MMMM", Locale.getDefault()).format(now.getTime()).toUpperCase(Locale.getDefault()));
    }

    private void updateWifi() {
        String name = "Wi-Fi";
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wm != null && wm.getConnectionInfo() != null) {
                String s = wm.getConnectionInfo().getSSID();
                if (s != null && !s.contains("unknown ssid")) name = s.replace("\"", "");
                if (wm.getConnectionInfo().getNetworkId() == -1) name = "Offline";
            }
        } catch (SecurityException ignored) { }
        wifiPill.setText("◉  " + name);
    }

    // ---------------------------------------------------------------- weather

    private static final long WEATHER_TTL_MS = 30 * 60 * 1000;

    /** Open-Meteo under the clock: current temperature plus today's high/low. No API key. */
    private void refreshWeather() {
        if (weatherCity.isEmpty()) return;
        if (weatherText != null && SystemClock.elapsedRealtime() - weatherFetchedAt < WEATHER_TTL_MS) return;
        final String city = weatherCity;
        io.execute(() -> {
            final String txt = fetchWeather(city);
            if (txt == null) return;
            runOnUiThread(() -> {
                if (isDestroyed() || weatherView == null) return;
                weatherText = txt;
                weatherFetchedAt = SystemClock.elapsedRealtime();
                weatherView.setText(txt);
                weatherView.setVisibility(View.VISIBLE);
            });
        });
    }

    private String fetchWeather(String city) {
        try {
            SharedPreferences sp = getSharedPreferences("weather", MODE_PRIVATE);
            Double lat = null, lon = null;
            if (city.equals(sp.getString("city", ""))) {
                float la = sp.getFloat("lat", 0f), lo = sp.getFloat("lon", 0f);
                if (la != 0f && lo != 0f) { lat = (double) la; lon = (double) lo; }
            }
            if (lat == null || lon == null) {
                JSONObject geo = getJson("https://geocoding-api.open-meteo.com/v1/search?count=1&language=pt&format=json&name="
                        + java.net.URLEncoder.encode(city, "UTF-8"));
                JSONArray arr = geo.optJSONArray("results");
                if (arr == null || arr.length() == 0) return null;
                JSONObject r = arr.getJSONObject(0);
                lat = r.getDouble("latitude");
                lon = r.getDouble("longitude");
                sp.edit().putString("city", city)
                        .putFloat("lat", lat.floatValue()).putFloat("lon", lon.floatValue()).apply();
            }
            JSONObject w = getJson(String.format(Locale.US,
                    "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f"
                            + "&current=temperature_2m&daily=temperature_2m_max,temperature_2m_min"
                            + "&timezone=auto&forecast_days=1", lat, lon));
            double now = w.getJSONObject("current").getDouble("temperature_2m");
            JSONObject daily = w.getJSONObject("daily");
            double max = daily.getJSONArray("temperature_2m_max").getDouble(0);
            double min = daily.getJSONArray("temperature_2m_min").getDouble(0);
            return String.format(Locale.getDefault(), "%.0f° · máx %.0f° / mín %.0f°", now, max, min);
        } catch (Exception e) {
            return null;
        }
    }

    private JSONObject getJson(String url) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setConnectTimeout(6000);
        c.setReadTimeout(8000);
        try (java.io.InputStream in = c.getInputStream()) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new JSONObject(out.toString("UTF-8"));
        } finally {
            c.disconnect();
        }
    }

    // ---------------------------------------------------------------- AI control (MCP)

    private final McpServer.Host mcpHost = new McpServer.Host() {
        @Override public String statusJson() { return mcpStatusJson(); }
        @Override public String appsJson() { return mcpAppsJson(); }
        @Override public boolean launch(String pkg) { return openPackageOk(pkg); }
        @Override public boolean media(String action) { return mcpMedia(action); }
        @Override public boolean volume(String action, int value) { return mcpVolume(action, value); }
        @Override public boolean input(String name) { return mcpInput(name); }
        @Override public void message(String text) {
            runOnUiThread(() -> android.widget.Toast.makeText(MainActivity.this, text,
                    android.widget.Toast.LENGTH_LONG).show());
        }
        @Override public String screenJson() {
            TvAccessibilityService s = TvAccessibilityService.instance;
            return s == null ? "[]" : s.observeJson();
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
    };

    private void toggleMcp() {
        SharedPreferences sp = getSharedPreferences("mcp", MODE_PRIVATE);
        if (sp.getBoolean("enabled", false)) {
            stopMcp();
            sp.edit().putBoolean("enabled", false).apply();
        } else {
            startMcp(true);
        }
    }

    private void startMcp(boolean showDialog) {
        SharedPreferences sp = getSharedPreferences("mcp", MODE_PRIVATE);
        String token = sp.getString("token", null);
        if (token == null || token.length() < 16) {
            token = randomToken();
            sp.edit().putString("token", token).apply();
        }
        String code = String.format(Locale.US, "%06d", new java.util.Random().nextInt(1000000));
        try {
            if (mcp == null) mcp = new McpServer();
            mcp.start(MCP_PORT, token, code, mcpHost);
            sp.edit().putBoolean("enabled", true).apply();
            updateSettingsPill();
            if (showDialog) {
                new android.app.AlertDialog.Builder(this)
                        .setTitle("Controle por IA (MCP)")
                        .setMessage("Porta " + MCP_PORT
                                + "\nCódigo de pareamento: " + code
                                + "\n\nPOST http://<ip-da-tv>:" + MCP_PORT + "/pair   {\"code\":\"" + code + "\"}"
                                + "\nDepois: POST /mcp com Authorization: Bearer <token>"
                                + "\n\nDesligue segurando OK em Settings.")
                        .setPositiveButton("OK", null)
                        .show();
            } else {
                android.widget.Toast.makeText(this, "MCP ativo · código " + code,
                        android.widget.Toast.LENGTH_LONG).show();
            }
        } catch (Exception e) {
            android.widget.Toast.makeText(this, "MCP indisponível", android.widget.Toast.LENGTH_LONG).show();
        }
    }

    private void stopMcp() {
        if (mcp != null) mcp.stop();
        updateSettingsPill();
    }

    private void updateSettingsPill() {
        if (settingsPill == null) return;
        boolean on = mcp != null && mcp.isRunning();
        settingsPill.setText(on ? "⚙  Settings ●" : "⚙  Settings");
    }

    private static String randomToken() {
        java.util.Random r = new java.util.Random();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 32; i++) sb.append("0123456789abcdef".charAt(r.nextInt(16)));
        return sb.toString();
    }

    private String mcpStatusJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("time", new java.text.SimpleDateFormat("HH:mm", Locale.getDefault())
                    .format(new java.util.Date()));
            String lastPkg = null;
            UsageStatsManager usm = (UsageStatsManager) getSystemService(USAGE_STATS_SERVICE);
            long now = System.currentTimeMillis();
            if (usm != null) {
                UsageEvents events = usm.queryEvents(now - 60000, now);
                UsageEvents.Event ev = new UsageEvents.Event();
                while (events.hasNextEvent()) {
                    events.getNextEvent(ev);
                    if (ev.getEventType() == UsageEvents.Event.ACTIVITY_RESUMED) {
                        lastPkg = ev.getPackageName();
                    }
                }
            }
            String fg = lastPkg == null
                    ? (hasWindowFocus() ? "home" : null)
                    : (getPackageName().equals(lastPkg) ? "home" : lastPkg);
            o.put("foreground", fg == null ? JSONObject.NULL : fg);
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
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am != null) {
                o.put("volume", am.getStreamVolume(AudioManager.STREAM_MUSIC));
                o.put("volumeMax", am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            }
            return o.toString();
        } catch (Exception e) {
            return "error: " + e.getClass().getSimpleName();
        }
    }

    private String mcpAppsJson() {
        try {
            JSONArray arr = new JSONArray();
            for (App a : appsSnapshot) {
                arr.put(new JSONObject().put("package", a.pkg).put("label", a.label));
            }
            return arr.toString();
        } catch (Exception e) {
            return "[]";
        }
    }

    private boolean openPackageOk(String pkg) {
        try {
            Intent i = getPackageManager().getLeanbackLaunchIntentForPackage(pkg);
            if (i == null) i = getPackageManager().getLaunchIntentForPackage(pkg);
            return i != null && launch(i);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private MediaController activeController() {
        if (npController != null) return npController;
        MediaSessionManager msm = (MediaSessionManager) getSystemService(MEDIA_SESSION_SERVICE);
        if (msm == null) return null;
        try {
            for (MediaController c : msm.getActiveSessions(
                    new ComponentName(this, MediaListenerService.class))) {
                PlaybackState ps = c.getPlaybackState();
                if (ps != null && (ps.getState() == PlaybackState.STATE_PLAYING
                        || ps.getState() == PlaybackState.STATE_PAUSED)) return c;
            }
        } catch (SecurityException ignored) { }
        return null;
    }

    private boolean mcpMedia(String action) {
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

    private boolean mcpVolume(String action, int value) {
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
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

    private boolean mcpInput(String name) {
        TvInputManager tim = (TvInputManager) getSystemService(TV_INPUT_SERVICE);
        if (tim == null) return false;
        String want = name == null ? "" : name.toLowerCase(Locale.ROOT);
        for (TvInputInfo t : tim.getTvInputList()) {
            if (!t.isPassthroughInput() || t.isHidden(this)) continue;
            String label = inputLabel(t).toLowerCase(Locale.ROOT);
            if (want.isEmpty() || label.contains(want)) {
                Intent i = new Intent(Intent.ACTION_VIEW,
                        TvContract.buildChannelUriForPassthroughInput(t.getId()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                return launch(i);
            }
        }
        return false;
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

    // ---------------------------------------------------------------- glow

    private void setGlow(int color) {
        glowColor = color;
        GradientDrawable g = new GradientDrawable();
        g.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        g.setGradientCenter(0.5f, 0.78f);
        g.setGradientRadius(getResources().getDisplayMetrics().widthPixels * 0.62f);
        g.setColors(new int[]{withAlpha(color, 0.5f), withAlpha(color, 0.14f), Color.TRANSPARENT});
        glow.setBackground(g);
    }

    private void animateGlow(int to) {
        if (glowAnim != null) glowAnim.cancel();
        glowAnim = ValueAnimator.ofObject(new ArgbEvaluator(), glowColor, to);
        glowAnim.setDuration(450);
        glowAnim.addUpdateListener(a -> setGlow((int) a.getAnimatedValue()));
        glowAnim.start();
    }

    private void fadeGlow(float alpha) {
        glow.animate().alpha(alpha).setDuration(300).start();
        // The grid sits over the photo's busiest middle part, so dim it while browsing apps.
        gridShade.animate().alpha(alpha < 1f ? 1f : 0f).setDuration(300).start();
    }

    // ---------------------------------------------------------------- wallpaper

    private ImageView wallpaperLayer() {
        ImageView v = new ImageView(this);
        v.setScaleType(ImageView.ScaleType.CENTER_CROP);
        return v;
    }

    /** Decode the next photo off the main thread, then crossfade it in over the current one. */
    private void nextWallpaper() {
        handler.removeCallbacks(rotateWallpaper);
        if (wallpapers.length == 0) return;
        if (wallIndex < 0) wallIndex = getPreferences(MODE_PRIVATE).getInt("wallpaper", -1);
        wallIndex = (wallIndex + 1) % wallpapers.length;
        getPreferences(MODE_PRIVATE).edit().putInt("wallpaper", wallIndex).apply();
        wallChangedAt = SystemClock.elapsedRealtime();
        final String entry = wallpapers[wallIndex];
        final int reqW = getResources().getDisplayMetrics().widthPixels;
        new Thread(() -> {
            final Bitmap bm = decodeWallpaper(entry, reqW);
            runOnUiThread(() -> showWallpaper(bm));
        }).start();
        scheduleWallpaper(WALLPAPER_INTERVAL_MS);
    }

    /** MediaStore listing: direct File access to /sdcard/Pictures is blocked by scoped storage. */
    private String[] loadWallpaperList() {
        List<String> list = new ArrayList<>();
        if (hasMediaPermission()) {
            try {
                android.net.Uri collection = android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
                String sel = android.provider.MediaStore.Images.Media.RELATIVE_PATH + " LIKE ?";
                String[] args = { "Pictures/tvhome%" };
                try (android.database.Cursor c = getContentResolver().query(collection,
                        new String[]{ android.provider.MediaStore.Images.Media._ID }, sel, args,
                        android.provider.MediaStore.Images.Media.DATE_ADDED + " ASC")) {
                    if (c != null) {
                        int idCol = c.getColumnIndexOrThrow(android.provider.MediaStore.Images.Media._ID);
                        while (c.moveToNext()) {
                            list.add("content://media/external/images/media/" + c.getLong(idCol));
                        }
                    }
                }
            } catch (RuntimeException ignored) { }
        }
        if (list.isEmpty()) {
            try {
                list.addAll(Arrays.asList(getAssets().list("wallpapers")));
            } catch (java.io.IOException ignored) { }
        }
        return list.toArray(new String[0]);
    }

    private boolean hasMediaPermission() {
        String perm = Build.VERSION.SDK_INT >= 33
                ? android.Manifest.permission.READ_MEDIA_IMAGES
                : android.Manifest.permission.READ_EXTERNAL_STORAGE;
        return checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }

    private Bitmap decodeWallpaper(String entry, int reqW) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        openWallpaper(entry, bounds);
        int sample = 1;
        while (bounds.outWidth / (sample * 2) >= reqW) sample *= 2;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inPreferredConfig = Bitmap.Config.RGB_565;
        o.inSampleSize = sample;
        Bitmap bm = openWallpaper(entry, o);
        if (bm != null && bm.getWidth() > reqW * 3 / 2) {
            int nh = Math.max(1, Math.round(bm.getHeight() * (reqW / (float) bm.getWidth())));
            Bitmap scaled = Bitmap.createScaledBitmap(bm, reqW, nh, true);
            if (scaled != bm) { bm.recycle(); bm = scaled; }
        }
        return bm;
    }

    /** One entry can be an asset name, a @file path or a content:// URI from MediaStore. */
    private Bitmap openWallpaper(String entry, BitmapFactory.Options o) {
        try {
            if (entry.startsWith("content://")) {
                try (java.io.InputStream in = getContentResolver().openInputStream(Uri.parse(entry))) {
                    return in == null ? null : BitmapFactory.decodeStream(in, null, o);
                }
            }
            if (entry.startsWith("@")) {
                return BitmapFactory.decodeFile(entry.substring(1), o);
            }
            try (java.io.InputStream in = getAssets().open("wallpapers/" + entry)) {
                return BitmapFactory.decodeStream(in, null, o);
            }
        } catch (Exception e) {
            return null;
        }
    }

    private void showWallpaper(Bitmap bm) {
        if (bm == null || isDestroyed()) return;
        // Swap roles: the old front becomes the back, the new photo fades in on top.
        ImageView old = wallFront;
        wallFront = wallBack;
        wallBack = old;
        ViewGroup root = (ViewGroup) wallFront.getParent();
        root.removeView(wallFront);
        root.addView(wallFront, 1, new FrameLayout.LayoutParams(-1, -1));
        wallFront.setImageBitmap(bm);
        wallFront.setAlpha(0f);
        wallFront.animate().alpha(1f).setDuration(firstWallpaper ? 600 : 2000).withEndAction(() -> {
            wallBack.setImageDrawable(null); // release the previous photo
        }).start();
        firstWallpaper = false;
    }

    private boolean firstWallpaper = true;

    private void scheduleWallpaper(long delay) {
        handler.removeCallbacks(rotateWallpaper);
        handler.postDelayed(rotateWallpaper, Math.max(1000, delay));
    }

    /** Bing's photo of the day, cached per date; falls back to the bundled photos when offline. */
    private void useBingWallpaper() {
        final String day = new java.text.SimpleDateFormat("yyyyMMdd", Locale.US).format(new java.util.Date());
        if (day.equals(bingDay)) return;
        bingDay = day;
        io.execute(() -> {
            java.io.File f = new java.io.File(getFilesDir(), "bing_" + day + ".jpg");
            if (!f.exists() || f.length() == 0) {
                String url = fetchBingPhotoUrl();
                if (url != null) downloadTo(url, f);
            }
            Bitmap bm = null;
            if (f.exists() && f.length() > 0) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inPreferredConfig = Bitmap.Config.RGB_565;
                bm = BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            }
            final Bitmap result0 = bm;
            if (result0 == null) {
                runOnUiThread(() -> { if (!isDestroyed()) { bingDay = null; nextWallpaper(); } });
                return;
            }
            final Bitmap result = downscale(result0);
            runOnUiThread(() -> { if (!isDestroyed()) showWallpaper(result); });
        });
    }

    private Bitmap downscale(Bitmap bm) {
        try {
            int reqW = getResources().getDisplayMetrics().widthPixels;
            if (bm != null && bm.getWidth() > reqW * 3 / 2) {
                int nh = Math.max(1, Math.round(bm.getHeight() * (reqW / (float) bm.getWidth())));
                Bitmap s = Bitmap.createScaledBitmap(bm, reqW, nh, true);
                if (s != bm) { bm.recycle(); return s; }
            }
        } catch (RuntimeException ignored) { }
        return bm;
    }

    private String fetchBingPhotoUrl() {
        try {
            JSONObject j = getJson("https://www.bing.com/HPImageArchive.aspx?format=js&idx=0&n=1&mkt=pt-BR");
            String u = j.getJSONArray("images").getJSONObject(0).getString("url");
            return "https://www.bing.com" + u;
        } catch (Exception e) {
            return null;
        }
    }

    private void downloadTo(String url, java.io.File f) {
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(15000);
            c.setInstanceFollowRedirects(true);
            try (java.io.InputStream in = c.getInputStream();
                 java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            c.disconnect();
            java.io.File[] old = getFilesDir().listFiles((dir, name) ->
                    name.startsWith("bing_") && !name.equals(f.getName()));
            if (old != null) for (java.io.File o : old) o.delete();
        } catch (Exception ignored) { }
    }

    /** Average the banner's vivid pixels, then push saturation so the glow reads as a colour. */
    private int sampleColor(String pkg, Drawable d) {
        Integer cached = colorCache.get(pkg);
        if (cached != null) return cached;
        int color = 0xFF3A3A3A;
        try {
            Bitmap bm = Bitmap.createBitmap(24, 14, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bm);
            d.setBounds(0, 0, 24, 14);
            d.draw(c);
            float[] hsv = new float[3];
            double r = 0, g = 0, b = 0, w = 0;
            for (int y = 0; y < 14; y++) for (int x = 0; x < 24; x++) {
                int p = bm.getPixel(x, y);
                if (Color.alpha(p) < 128) continue;
                Color.colorToHSV(p, hsv);
                double weight = 0.05 + hsv[1] * hsv[2];
                r += Color.red(p) * weight; g += Color.green(p) * weight; b += Color.blue(p) * weight; w += weight;
            }
            bm.recycle();
            if (w > 0) {
                Color.colorToHSV(Color.rgb((int) (r / w), (int) (g / w), (int) (b / w)), hsv);
                if (hsv[1] > 0.12f) { hsv[1] = Math.max(hsv[1], 0.75f); hsv[2] = 0.85f; }
                else { hsv[1] = 0f; hsv[2] = 0.45f; }
                color = Color.HSVToColor(hsv);
            }
        } catch (RuntimeException ignored) { }
        colorCache.put(pkg, color);
        return color;
    }

    // ---------------------------------------------------------------- entrance

    private void playEntrance() {
        View header = hero.getChildAt(0);
        header.setAlpha(0f);
        header.setTranslationY(-dp(12));
        header.animate().alpha(1f).translationY(0).setDuration(500).setStartDelay(80).start();
        title.setAlpha(0f);
        title.animate().alpha(1f).setDuration(500).setStartDelay(200).start();
        for (int i = 0; i < dockRow.getChildCount(); i++) {
            View t = dockRow.getChildAt(i);
            t.setAlpha(0f);
            t.setTranslationY(dp(24));
            t.animate().alpha(1f).translationY(0).setInterpolator(new DecelerateInterpolator(2f))
                    .setDuration(450).setStartDelay(160 + i * 60L).start();
        }
    }

    // ---------------------------------------------------------------- helpers

    /** Flat vector button for the now-playing card's transport controls. */
    private MediaIcon npButton(int kind, int which) {
        MediaIcon b = new MediaIcon(this, kind);
        b.setFocusable(true);
        b.setClickable(true);
        b.setDefaultFocusHighlightEnabled(false);
        b.setId(View.generateViewId());
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(13));
        bg.setColor(0x00000000);
        b.setBackground(bg);
        b.setOnClickListener(v -> transport(which));
        b.setOnFocusChangeListener((v, has) -> {
            // Focused control: white pill, black icon.
            bg.setColor(has ? 0xFFFFFFFF : 0x00000000);
            b.setActive(has);
            v.animate().scaleX(has ? 1.06f : 1f).scaleY(has ? 1.06f : 1f)
                    .setDuration(140).start();
        });
        return b;
    }

    /** 0 = previous, 1 = play/pause, 2 = next. */
    private void transport(int which) {
        if (npController == null) return;
        MediaController.TransportControls t = npController.getTransportControls();
        if (t == null) return;
        if (which == 0) {
            t.skipToPrevious();
        } else if (which == 2) {
            t.skipToNext();
        } else {
            PlaybackState ps = npController.getPlaybackState();
            if (ps != null && ps.getState() == PlaybackState.STATE_PLAYING) t.pause();
            else t.play();
        }
    }

    /** Opens the Google Assistant voice overlay. */
    private void launchVoice() {
        if (launch(new Intent(Intent.ACTION_VOICE_COMMAND))) return;
        launch(new Intent("android.intent.action.ASSIST"));
    }

    private boolean launch(Intent i) {
        try {
            if (!i.hasCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean isInstalled(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private void openPackage(String pkg) {
        Intent i = getPackageManager().getLeanbackLaunchIntentForPackage(pkg);
        if (i == null) i = getPackageManager().getLaunchIntentForPackage(pkg);
        if (i != null) launch(i);
    }

    private TextView text(float sp, String family, int color) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTypeface(Typeface.create(family, Typeface.NORMAL));
        t.setTextColor(color);
        return t;
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static FrameLayout.LayoutParams lp(int w, int h, int gravity, int l, int t, int r, int b) {
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(w, h, gravity);
        p.setMargins(l, t, r, b);
        return p;
    }

    private static LinearLayout.LayoutParams llp(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMargins(l, t, r, b);
        return p;
    }

    private static int withAlpha(int c, float a) {
        return Color.argb(Math.round(a * 255), Color.red(c), Color.green(c), Color.blue(c));
    }

    private static int darken(int c, float f) {
        return Color.rgb((int) (Color.red(c) * f), (int) (Color.green(c) * f), (int) (Color.blue(c) * f));
    }

    private boolean performKeyAction(String action) {
        if (action == null) return false;
        if (action.startsWith("app:")) {
            openPackage(action.substring(4));
            return true;
        }
        switch (action) {
            case "inputs":
                if (pills.size() > 1) { showInputs(pills.get(1)); return true; }
                return false;
            case "assist":
                launchVoice();
                return true;
            case "home":
                scroll.smoothScrollTo(0, 0);
                if (!dockCards.isEmpty()) dockCards.get(0).requestFocus();
                return true;
            default:
                return false;
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getAction() == KeyEvent.ACTION_UP && performKeyAction(keyMap.get(e.getKeyCode()))) {
            return true;
        }
        // Menu key on the remote opens the Inputs dropdown.
        if (e.getKeyCode() == KeyEvent.KEYCODE_MENU && e.getAction() == KeyEvent.ACTION_UP && !pills.isEmpty()) {
            showInputs(pills.get(0));
            return true;
        }
        // The tuner key no longer has a handler (globalkeyhandler is disabled): use it for Inputs.
        if ((e.getKeyCode() == KeyEvent.KEYCODE_GUIDE || e.getKeyCode() == KeyEvent.KEYCODE_TV)
                && e.getAction() == KeyEvent.ACTION_UP && pills.size() > 1) {
            showInputs(pills.get(1));
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    /** Flat vector transport icons; the emoji glyphs render in colour (yellow pause) on this TV. */
    static final class MediaIcon extends View {
        static final int PREV = 0, PLAY = 1, PLAYING = 2, NEXT = 3;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int kind;
        MediaIcon(Context c, int kind) {
            super(c);
            this.kind = kind;
            p.setColor(0xB3FFFFFF);
        }
        void setKind(int k) { kind = k; invalidate(); }
        void setActive(boolean active) {
            p.setColor(active ? 0xFF111111 : 0xB3FFFFFF);
            invalidate();
        }
        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            float s = Math.min(w, h) * 0.5f;
            float cx = w / 2f, cy = h / 2f;
            Path path = new Path();
            switch (kind) {
                case PREV:
                    triangle(path, cx - s * 0.45f, cy, s * 0.55f, true);
                    triangle(path, cx + s * 0.35f, cy, s * 0.55f, true);
                    break;
                case NEXT:
                    triangle(path, cx - s * 0.35f, cy, s * 0.55f, false);
                    triangle(path, cx + s * 0.45f, cy, s * 0.55f, false);
                    break;
                case PLAYING:
                    float bw = s * 0.22f, gap = s * 0.14f;
                    path.addRect(cx - gap - bw, cy - s * 0.62f, cx - gap, cy + s * 0.62f, Path.Direction.CW);
                    path.addRect(cx + gap, cy - s * 0.62f, cx + gap + bw, cy + s * 0.62f, Path.Direction.CW);
                    break;
                default:
                    // Play triangles look left-heavy; centre it and nudge right optically.
                    triangle(path, cx + s * 0.05f, cy, s * 0.64f, false);
                    break;
            }
            c.drawPath(path, p);
        }
        private static void triangle(Path path, float cx, float cy, float r, boolean left) {
            if (left) {
                path.moveTo(cx + r * 0.55f, cy - r);
                path.lineTo(cx + r * 0.55f, cy + r);
                path.lineTo(cx - r * 0.55f, cy);
            } else {
                path.moveTo(cx - r * 0.55f, cy - r);
                path.lineTo(cx - r * 0.55f, cy + r);
                path.lineTo(cx + r * 0.55f, cy);
            }
            path.close();
        }
    }

    /** Backdrop while media plays: cover art pinned left at full height, fading into the dark right. */
    static final class CoverView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
        private Bitmap bmp;
        CoverView(Context c) { super(c); }
        void setCover(Bitmap b) { bmp = b; invalidate(); }

        @Override protected void onDraw(Canvas c) {
            c.drawColor(0xFF0A0A0A);
            if (bmp == null || bmp.isRecycled() || getWidth() <= 0 || getHeight() <= 0) return;
            float scale = getHeight() / (float) bmp.getHeight();
            float dw = bmp.getWidth() * scale, dh = getHeight();
            float maxW = getWidth() * 0.62f;
            if (dw > maxW) {
                scale = maxW / bmp.getWidth();
                dw = maxW;
                dh = bmp.getHeight() * scale;
            }
            float top = (getHeight() - dh) / 2f;
            c.drawBitmap(bmp, null, new RectF(0, top, dw, top + dh), paint);
            float fadeStart = dw * 0.58f;
            if (fadeStart < dw) {
                Paint gp = new Paint();
                gp.setShader(new LinearGradient(fadeStart, 0, dw, 0,
                        0x000A0A0A, 0xFF0A0A0A, Shader.TileMode.CLAMP));
                c.drawRect(fadeStart, 0, dw, getHeight(), gp);
            }
        }
    }

    /** Thin rounded progress line for the now-playing card. */
    static final class NowPlayingBar extends View {
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float progress;
        NowPlayingBar(Context c) {
            super(c);
            bg.setColor(0x33FFFFFF);
            fg.setColor(0xFFFFFFFF);
        }
        void setProgress(float p) {
            float v = Math.max(0f, Math.min(1f, p));
            if (Math.abs(v - progress) < 0.002f) return;
            progress = v;
            invalidate();
        }
        @Override protected void onDraw(Canvas c) {
            float h = getResources().getDisplayMetrics().density * 3f;
            float y = (getHeight() - h) / 2f, r = h / 2f;
            c.drawRoundRect(0, y, getWidth(), y + h, r, r, bg);
            if (progress > 0f) c.drawRoundRect(0, y, getWidth() * progress, y + h, r, r, fg);
        }
    }

    /** 16:9 container. */
    static final class AspectFrame extends FrameLayout {
        AspectFrame(Context c) { super(c); }
        @Override protected void onMeasure(int w, int h) {
            int width = MeasureSpec.getSize(w);
            super.onMeasure(w, MeasureSpec.makeMeasureSpec(width * 9 / 16, MeasureSpec.EXACTLY));
        }
    }

    /** ScrollView that never auto-scrolls to the focused child; the activity scrolls it by row. */
    static final class HomeScrollView extends android.widget.ScrollView {
        HomeScrollView(Context c) { super(c); }
        @Override protected int computeScrollDeltaToGetChildRectOnScreen(android.graphics.Rect r) { return 0; }
    }
}
