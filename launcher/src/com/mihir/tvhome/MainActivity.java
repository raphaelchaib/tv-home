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
    private final List<String> dockPinned = new ArrayList<>();   // pkg or "folder:<id>"
    private final Map<String, Folder> folders = new LinkedHashMap<>();
    private int folderSeq;
    private final Set<String> hidden = new HashSet<>();        // config.xml baseline + active profile
    private final Set<String> baseHidden = new HashSet<>();    // config.xml + our own package
    private final Map<String, Profile> profiles = new LinkedHashMap<>();
    private String activeProfile;
    private TextView profilesPill;
    private boolean resumed;
    private static final String ACTION_SHOW_INPUTS = "com.mihir.tvhome.SHOW_INPUTS";

    /**
     * The vendor framework turns the remote's special keys into a GLOBAL_BUTTON broadcast instead
     * of delivering them to apps. The stock helper re-sent it to the tuner; we answer the Input key
     * ourselves so it opens the Inputs menu from anywhere (home or an HDMI input).
     */
    private final BroadcastReceiver globalKeys = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            KeyEvent ev = i == null ? null : i.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
            if (ev == null) return;
            Log.d("TVHOME", "gkey " + ev.getKeyCode() + " act=" + ev.getAction());
            if (ev.getKeyCode() == KeyEvent.KEYCODE_TV_INPUT && ev.getAction() == KeyEvent.ACTION_UP) {
                openInputsFromKey();
            }
        }
    };
    private String liveTvPkg, inputPickerPkg;
    private int cols;

    static final class App {
        String pkg, label;
        ComponentName component;
        ActivityInfo info;
        Drawable art;
        boolean isBanner;
        int color;
        // A dock folder is an entry too, so it travels through the same tile pipeline.
        boolean folder;
        final List<String> folderPkgs = new ArrayList<>();
        final List<App> folderApps = new ArrayList<>();
    }

    /** A launcher mode: its own dock, its own hidden apps and an optional 4-digit lock. */
    static final class Profile {
        String id, name, pin = "";
        final List<String> dock = new ArrayList<>();
        final List<String> hidden = new ArrayList<>();
    }

    /** A named group of app packages that occupies one dock slot. */
    static final class Folder {
        String id, name;
        final List<String> pkgs = new ArrayList<>();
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
    private String pendingFocusPkg;
    private static java.lang.ref.WeakReference<MainActivity> CURRENT;

    /** The running launcher, when there is one; the MCP service uses it to show dialogs. */
    static MainActivity current() {
        return CURRENT == null ? null : CURRENT.get();
    }
    // Ask AI
    private android.speech.SpeechRecognizer recognizer;
    private android.speech.tts.TextToSpeech tts;
    private String pendingSpeech;
    private android.app.AlertDialog askDialog;
    // Screensaver
    private View screenSaver;
    private TextView saverClock, saverDate;
    private ImageView saverPhoto;
    private int saverMinutes;
    private long lastInteraction;
    private int npRetries;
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
    private HorizontalScrollView discoverScroll;
    private LinearLayout discoverList;
    private TextView discoverLabel;
    private final List<View> discoverCards = new ArrayList<>();
    private final List<StremioClient.Item> discoverItems = new ArrayList<>();
    private final Map<String, Bitmap> posterCache = new HashMap<>();
    private boolean stremioRow;
    private String stremioCatalog;
    private long discoverFetchedAt;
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
    private TextView greeting, clock, ampm, date, title, wifiPill, appsLabel, weatherView, settingsPill, inputsPill;
    private String weatherCity, weatherText;
    private long weatherFetchedWall;   // wall clock: the cache must survive a reboot
    private boolean bingEnabled;
    private String bingDay;
    private String photosFolder;
    private final Map<Integer, String> keyMap = new HashMap<>();
    private final Runnable weatherLoad = this::refreshWeather;
    private final Runnable bingLoad = this::useBingWallpaper;

    // MCP server (AI control over the LAN) lives in McpService; off until Settings is long-pressed.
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
        saverMinutes = getResources().getInteger(R.integer.screensaver_minutes);
        stremioRow = getResources().getBoolean(R.bool.stremio_row);
        stremioCatalog = getString(R.string.stremio_catalog).trim();
        for (String m : getResources().getStringArray(R.array.key_map)) {
            int eq = m.indexOf('=');
            if (eq <= 0) continue;
            int code = KeyEvent.keyCodeFromString(m.substring(0, eq).trim());
            if (code != KeyEvent.KEYCODE_UNKNOWN) keyMap.put(code, m.substring(eq + 1).trim());
        }
        baseHidden.addAll(Arrays.asList(getResources().getStringArray(R.array.hidden_apps)));
        baseHidden.add(getPackageName());
        loadProfiles();
        liveTvPkg = getString(R.string.live_tv_package);
        inputPickerPkg = getString(R.string.input_picker_package);
        cols = getResources().getInteger(R.integer.columns);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        CURRENT = new java.lang.ref.WeakReference<>(this);
        setContentView(buildUi());
        updateProfilesPill();
        registerReceiver(globalKeys, new IntentFilter("android.intent.action.GLOBAL_BUTTON"));
        if (ACTION_SHOW_INPUTS.equals(getIntent().getAction())) {
            handler.postDelayed(this::openInputsMenu, 300);
        }
        android.content.pm.ChangedPackages cp = getPackageManager().getChangedPackages(0);
        if (cp != null) packageSeq = cp.getSequenceNumber();
        rebuildAppsNow();
        handler.postDelayed(this::restoreAccessibilityIfNeeded, 3000);
        SharedPreferences mcpSp = getSharedPreferences("mcp", MODE_PRIVATE);
        if (mcpSp.getBoolean("enabled", false) && !McpService.isRunning()) {
            handler.postDelayed(() -> startMcp(false), 1200);
        }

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
        resumed = true;
        IntentFilter tf = new IntentFilter(Intent.ACTION_TIME_TICK);
        tf.addAction(Intent.ACTION_TIME_CHANGED);
        tf.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        tf.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        registerReceiver(tick, tf);
        updateClock();
        updateWifi();
        View last = lastFocusedId == View.NO_ID ? null : findViewById(lastFocusedId);
        if (last == null && !dockCards.isEmpty()) last = dockCards.get(0);
        if (last != null && last.getVisibility() == View.VISIBLE) last.requestFocus();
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
            // Today's photo is already on disk most of the time: show it now. Only the first run of
            // the day waits, and that wait is what keeps the cold start free of network work.
            java.io.File cachedBing = new java.io.File(getFilesDir(), "bing_" + bingDayStamp() + ".jpg");
            handler.postDelayed(bingLoad, cachedBing.length() > 0 ? 0 : 1500);
        } else if (wallIndex < 0 || SystemClock.elapsedRealtime() - wallChangedAt >= WALLPAPER_INTERVAL_MS) nextWallpaper();
        else scheduleWallpaper(WALLPAPER_INTERVAL_MS - (SystemClock.elapsedRealtime() - wallChangedAt));
        npRetries = 0;
        refreshNowPlaying();
        refreshDynamicRows();
        updateSettingsPill();
        applyWeatherCache();
        handler.removeCallbacks(weatherLoad);
        handler.postDelayed(weatherLoad, 2500);
        lastInteraction = SystemClock.elapsedRealtime();
        handler.removeCallbacks(idleCheck);
        handler.postDelayed(idleCheck, 30000);
        if (stremioRow) {
            handler.removeCallbacks(discoverLoad);
            handler.postDelayed(discoverLoad, 3000);
        }
        if (TraktSync.ready(this)) {
            handler.removeCallbacks(traktRefresh);
            handler.postDelayed(traktRefresh, 4000);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        handler.removeCallbacks(rotateWallpaper);
        handler.removeCallbacks(weatherLoad);   // no network while another app is in front
        handler.removeCallbacks(idleCheck);
        hideScreensaver();
        unregisterReceiver(tick);
        if (inputsPopup != null) inputsPopup.dismiss();
        stopNowPlaying();
    }

    @Override
    protected void onDestroy() {
        unregisterReceiver(packages);
        try { unregisterReceiver(globalKeys); } catch (RuntimeException ignored) { }
        stopNowPlaying();
        // McpService is deliberately left running: that is what makes screen control work.
        handler.removeCallbacks(coverSync);
        stopVoice();
        if (tts != null) { tts.stop(); tts.shutdown(); tts = null; }
        if (current() == this) CURRENT = null;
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
        setIntent(intent);
        if (intent != null && ACTION_SHOW_INPUTS.equals(intent.getAction())) {
            handler.postDelayed(this::openInputsMenu, 200);
        }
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

        // Public catalog row (Stremio/Cinemeta): posters to browse, click opens the title.
        discoverLabel = text(11, "sans-serif-medium", 0x99FFFFFF);
        discoverLabel.setText(stremioRow ? "EM ALTA AGORA" : "");
        discoverLabel.setLetterSpacing(0.22f);
        discoverLabel.setVisibility(View.GONE);
        content.addView(discoverLabel, llp(-2, -2, dp(68), dp(4), 0, dp(14)));

        discoverScroll = new HorizontalScrollView(this);
        discoverScroll.setHorizontalScrollBarEnabled(false);
        discoverScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        discoverScroll.setClipChildren(false);
        discoverScroll.setClipToPadding(false);
        discoverScroll.setPadding(0, dp(10), 0, dp(6));
        discoverScroll.setVisibility(View.GONE);
        discoverList = new LinearLayout(this);
        discoverList.setOrientation(LinearLayout.HORIZONTAL);
        discoverList.setClipChildren(false);
        discoverList.setClipToPadding(false);
        discoverList.setPadding(0, 0, dp(24), 0);
        discoverScroll.addView(discoverList, new FrameLayout.LayoutParams(-2, -2));
        content.addView(discoverScroll, llp(-1, -2, dp(68), 0, dp(48), dp(30)));

        appsLabel = text(11, "sans-serif-medium", 0x99FFFFFF);
        appsLabel.setText("ALL APPS");
        appsLabel.setLetterSpacing(0.22f);
        content.addView(appsLabel, llp(-2, -2, dp(68), dp(8), 0, dp(18)));

        grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setClipChildren(false);
        grid.setClipToPadding(false);
        content.addView(grid, llp(-1, -2, dp(68), 0, dp(68), dp(160)));
        root.addView(buildScreensaver(), new FrameLayout.LayoutParams(-1, -1));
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
        TextView ask = pill("IA", "✦");
        ask.setOnClickListener(v -> askAi());
        TextView perfis = pill("", "");
        perfis.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_person, 0, 0, 0);
        perfis.setCompoundDrawablePadding(dp(7));
        perfis.setCompoundDrawableTintList(new android.content.res.ColorStateList(
                new int[][]{ { android.R.attr.state_focused }, {} },
                new int[]{ 0xFF111111, 0xE6FFFFFF }));
        perfis.setOnClickListener(v -> showProfiles());
        profilesPill = perfis;
        TextView voice = pill("", "🎤");
        voice.setOnClickListener(v -> launchVoice());
        TextView inputs = pill("Inputs", "⇥");
        inputs.setOnClickListener(v -> showInputs(v));
        inputsPill = inputs;
        wifiPill = pill("Wi-Fi", "◉");
        wifiPill.setOnClickListener(v -> launch(new Intent(Settings.ACTION_WIFI_SETTINGS)));
        settingsPill = pill("Settings", "⚙");
        settingsPill.setOnClickListener(v -> launch(new Intent(Settings.ACTION_SETTINGS)));
        settingsPill.setOnLongClickListener(v -> { toggleMcp(); return true; });
        for (TextView p : new TextView[]{ask, voice, perfis, inputs, wifiPill, settingsPill}) {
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
            String item = dockPinned.get(i);
            if (item.startsWith(FOLDER_PREFIX)) {
                Folder f = folders.get(item.substring(FOLDER_PREFIX.length()));
                if (f == null) continue;
                App folderApp = new App();
                folderApp.pkg = item;
                folderApp.label = f.name;
                folderApp.folder = true;
                folderApp.folderPkgs.addAll(f.pkgs);
                for (String child : f.pkgs) {
                    App c = byPkg.remove(child);   // inside a folder: not in the app grid
                    if (c != null) folderApp.folderApps.add(c);
                }
                if (folderApp.folderApps.isEmpty()) continue;
                folderApp.art = new FolderIconDrawable(folderApp.folderApps);
                folderApp.color = folderApp.folderApps.get(0).color;
                set.dock.add(folderApp);
            } else {
                App a = byPkg.remove(item);
                if (a != null) set.dock.add(a);
            }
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
        // Trakt playback: the same row, but across devices and for apps that expose no session.
        for (TraktSync.Item t : TraktSync.cachedItems()) {
            boolean dup = false;
            for (WatchItem w : all) {
                if (w.title != null && w.title.equalsIgnoreCase(t.title)) { dup = true; break; }
            }
            if (dup) continue;
            WatchItem w = new WatchItem();
            w.pkg = "";
            w.title = t.title;
            w.sub = t.sub;
            w.durationMs = 100000;
            w.positionMs = Math.round(t.progress * 1000);
            w.engagedAt = t.pausedAt;
            if (!t.imdb.isEmpty()) {
                w.intentUri = "stremio://detail/" + ("movie".equals(t.type) ? "movie" : "series")
                        + "/" + t.imdb;
                // Metahub poster by IMDb id: without it the tile would be an empty dark card.
                java.io.File pf = new java.io.File(getFilesDir(), "trakt_" + t.imdb + ".jpg");
                if (!pf.isFile() || pf.length() == 0) {
                    downloadTo(StremioClient.posterUrl(t.imdb), pf);
                }
                if (pf.length() > 0) {
                    w.artFile = pf.getName();
                    w.thumb = loadThumb(w.artFile);
                }
            }
            all.add(w);
        }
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
        SharedPreferences sp = getSharedPreferences("dock", MODE_PRIVATE);
        String raw = sp.getString("pinned", null);
        loadFolders(sp);
        if (raw == null) {
            out.addAll(Arrays.asList(getResources().getStringArray(R.array.dock_apps)));
            return out;
        }
        for (String s : raw.split(",")) {
            if (s.trim().isEmpty()) continue;
            // A folder whose payload was lost (uninstall, restore) must not leave a ghost slot.
            if (s.startsWith(FOLDER_PREFIX) && !folders.containsKey(s.substring(FOLDER_PREFIX.length()))) continue;
            out.add(s.trim());
        }
        return out;
    }

    private static final String FOLDER_PREFIX = "folder:";

    private void loadFolders(SharedPreferences sp) {
        folders.clear();
        try {
            org.json.JSONObject o = new org.json.JSONObject(sp.getString("folders", "{}"));
            for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
                String id = it.next();
                org.json.JSONObject f = o.optJSONObject(id);
                if (f == null) continue;
                Folder folder = new Folder();
                folder.id = id;
                folder.name = f.optString("name", id);
                org.json.JSONArray arr = f.optJSONArray("pkgs");
                if (arr != null) for (int i = 0; i < arr.length(); i++) folder.pkgs.add(arr.optString(i));
                if (!folder.pkgs.isEmpty()) folders.put(id, folder);
            }
        } catch (Exception ignored) { }
        folderSeq = sp.getInt("seq", folders.size());
    }

    /** Persists the dock order and every folder in one go. */
    private void saveDock() {
        try {
            org.json.JSONObject all = new org.json.JSONObject();
            for (Folder f : folders.values()) {
                org.json.JSONArray arr = new org.json.JSONArray();
                for (String p : f.pkgs) arr.put(p);
                all.put(f.id, new org.json.JSONObject().put("name", f.name).put("pkgs", arr));
            }
            getSharedPreferences("dock", MODE_PRIVATE).edit()
                    .putString("pinned", TextUtils.join(",", dockPinned))
                    .putString("folders", all.toString())
                    .putInt("seq", folderSeq)
                    .apply();
        } catch (Exception ignored) { }
    }

    private Folder folderOf(String pkg) {
        for (Folder f : folders.values()) if (f.pkgs.contains(pkg)) return f;
        return null;
    }

    private String dockItemOf(String pkg) {
        int i = dockPinned.indexOf(pkg);
        return i >= 0 ? pkg : null;
    }

    private void toggleDock(App app) {
        Folder parent = folderOf(app.pkg);
        if (parent != null) {                  // "Remover do dock" on a folder member
            removeFromFolder(app);
            return;
        }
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
        saveDock();
        requestAppsRebuild();
    }

    /** Move a dock entry one slot; the rebuild puts focus back on the tile that moved. */
    private void moveDock(App app, int delta) {
        int i = dockPinned.indexOf(app.pkg);
        int j = i + delta;
        if (i < 0 || j < 0 || j >= dockPinned.size()) return;
        java.util.Collections.swap(dockPinned, i, j);
        saveDock();
        pendingFocusPkg = app.pkg;
        requestAppsRebuild();
    }

    // ---------------------------------------------------------------- launcher profiles (modes)

    private static final String PROFILES_PREFS = "profiles";

    /** Loads the modes from prefs; the first run turns the current state into "Principal". */
    private void loadProfiles() {
        profiles.clear();
        SharedPreferences sp = getSharedPreferences(PROFILES_PREFS, MODE_PRIVATE);
        try {
            org.json.JSONObject o = new org.json.JSONObject(sp.getString("data", "{}"));
            activeProfile = o.optString("active", "");
            org.json.JSONObject map = o.optJSONObject("profiles");
            if (map != null) {
                for (java.util.Iterator<String> it = map.keys(); it.hasNext(); ) {
                    String id = it.next();
                    org.json.JSONObject j = map.optJSONObject(id);
                    if (j == null) continue;
                    Profile p = new Profile();
                    p.id = id;
                    p.name = j.optString("name", id);
                    p.pin = j.optString("pin", "");
                    readPkgList(j.optJSONArray("dock"), p.dock);
                    readPkgList(j.optJSONArray("hidden"), p.hidden);
                    profiles.put(id, p);
                }
            }
        } catch (Exception ignored) { }
        if (profiles.isEmpty()) {
            Profile p = new Profile();
            p.id = "p1";
            p.name = "Principal";
            p.dock.addAll(dockPinned);          // whatever config.xml + the dock prefs gave us
            profiles.put(p.id, p);
            activeProfile = p.id;
            saveProfiles();
        }
        if (!profiles.containsKey(activeProfile)) activeProfile = profiles.keySet().iterator().next();
        applyProfile();
    }

    private void readPkgList(org.json.JSONArray arr, List<String> into) {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            String v = arr.optString(i, "");
            if (!v.isEmpty()) into.add(v);
        }
    }

    /** Puts the active mode's dock and hidden list in place. */
    private void applyProfile() {
        Profile p = profiles.get(activeProfile);
        if (p == null) return;
        dockPinned.clear();
        dockPinned.addAll(p.dock);
        hidden.clear();
        hidden.addAll(baseHidden);
        hidden.addAll(p.hidden);
        updateProfilesPill();
    }

    private void updateProfilesPill() {
        if (profilesPill == null) return;
        // With a single mode there is nothing to choose, so the pill keeps the feature's name; the
        // real profile names appear on it only when there is more than one to switch between.
        Profile p = profiles.get(activeProfile);
        profilesPill.setText(p == null || profiles.size() <= 1 ? "Perfis" : p.name);
    }

    /** Persists every mode; the active one takes the dock as it is right now. */
    private void saveProfiles() {
        try {
            Profile cur = profiles.get(activeProfile);
            if (cur != null) {
                cur.dock.clear();
                cur.dock.addAll(dockPinned);
            }
            org.json.JSONObject map = new org.json.JSONObject();
            for (Profile p : profiles.values()) {
                org.json.JSONArray dock = new org.json.JSONArray();
                for (String d : p.dock) dock.put(d);
                org.json.JSONArray hid = new org.json.JSONArray();
                for (String h : p.hidden) hid.put(h);
                map.put(p.id, new org.json.JSONObject()
                        .put("name", p.name).put("pin", p.pin)
                        .put("dock", dock).put("hidden", hid));
            }
            getSharedPreferences(PROFILES_PREFS, MODE_PRIVATE).edit()
                    .putString("data", new org.json.JSONObject()
                            .put("active", activeProfile).put("profiles", map).toString())
                    .apply();
        } catch (Exception ignored) { }
        updateProfilesPill();
    }

    /** Read-only view of the modes, used by the MCP tool `profiles_status`. */
    String profilesJson() {
        try {
            org.json.JSONArray arr = new org.json.JSONArray();
            for (Profile p : profiles.values()) {
                arr.put(new org.json.JSONObject()
                        .put("id", p.id)
                        .put("name", p.name)
                        .put("active", p.id.equals(activeProfile))
                        .put("locked", !p.pin.isEmpty())
                        .put("dock", p.dock.size())
                        .put("hidden", new org.json.JSONArray(p.hidden)));
            }
            return new org.json.JSONObject()
                    .put("active", activeProfile).put("profiles", arr).toString();
        } catch (Exception e) {
            return "error: " + e.getClass().getSimpleName();
        }
    }

    /** Input key: open the Inputs menu here, or bring the launcher forward to show it. */
    private void openInputsFromKey() {
        if (resumed) runOnUiThread(this::openInputsMenu);
        else startActivity(new Intent(this, MainActivity.class)
                .setAction(ACTION_SHOW_INPUTS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    private void openInputsMenu() {
        if (inputsPill == null) return;
        inputsPill.requestFocus();
        showInputs(inputsPill);
    }

    private void showProfiles() {
        List<View> rows = new ArrayList<>();
        for (final Profile p : profiles.values()) {
            boolean active = p.id.equals(activeProfile);
            rows.add(inputRow((active ? "✓  " : "     ") + p.name, () -> switchProfile(p.id)));
        }
        rows.add(inputRow("Novo perfil…", this::newProfile));
        Profile cur = profiles.get(activeProfile);
        if (cur != null) {
            rows.add(inputRow("Renomear \"" + cur.name + "\"", () -> renameProfile(cur)));
            rows.add(inputRow(cur.pin.isEmpty() ? "Definir PIN" : "Alterar/remover PIN",
                    () -> setPin(cur)));
            rows.add(inputRow("Apps ocultos…", this::showHiddenApps));
            if (profiles.size() > 1) rows.add(inputRow("Remover perfil…", this::showRemoveProfile));
        }
        showMenuRows(rows, profilesPill);
    }

    private void switchProfile(String id) {
        Profile p = profiles.get(id);
        if (p == null || id.equals(activeProfile)) return;
        if (!p.pin.isEmpty()) { promptPin(p); return; }
        doSwitchProfile(id);
    }

    private void doSwitchProfile(String id) {
        saveProfiles();                  // the outgoing mode keeps the dock as it is
        activeProfile = id;
        applyProfile();
        saveProfiles();
        requestAppsRebuild();
        Profile p = profiles.get(id);
        toast("Perfil: " + (p == null ? id : p.name));
    }

    private void promptPin(Profile target) {
        android.widget.EditText input = new android.widget.EditText(this);
        input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER
                | android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        input.setHint("PIN de 4 dígitos");
        input.setTextColor(0xFFFFFFFF);
        new android.app.AlertDialog.Builder(this)
                .setTitle(target.name)
                .setView(input)
                .setPositiveButton("Entrar", (d, w) -> {
                    if (target.pin.equals(input.getText().toString().trim())) doSwitchProfile(target.id);
                    else toast("PIN incorreto");
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void newProfile() {
        android.widget.EditText input = new android.widget.EditText(this);
        input.setSingleLine(true);
        input.setHint("Nome do perfil");
        input.setTextColor(0xFFFFFFFF);
        new android.app.AlertDialog.Builder(this)
                .setTitle("Novo perfil")
                .setMessage("Começa com o dock atual; os apps ocultos deste perfil não são copiados.")
                .setView(input)
                .setPositiveButton("Criar", (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) return;
                    Profile p = new Profile();
                    p.id = "p" + (profiles.size() + 1) + "-" + System.currentTimeMillis() % 1000;
                    p.name = name;
                    saveProfiles();
                    p.dock.addAll(dockPinned);
                    profiles.put(p.id, p);
                    activeProfile = p.id;
                    applyProfile();
                    saveProfiles();
                    updateProfilesPill();
                    requestAppsRebuild();
                    toast("Perfil " + name + " criado");
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void renameProfile(Profile p) {
        android.widget.EditText input = new android.widget.EditText(this);
        input.setSingleLine(true);
        input.setText(p.name);
        input.setTextColor(0xFFFFFFFF);
        new android.app.AlertDialog.Builder(this)
                .setTitle("Nome do perfil")
                .setView(input)
                .setPositiveButton("Salvar", (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) return;
                    p.name = name;
                    saveProfiles();
                    requestAppsRebuild();
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void setPin(Profile p) {
        android.widget.EditText input = new android.widget.EditText(this);
        input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        input.setHint("4 dígitos (vazio remove)");
        input.setText(p.pin);
        input.setTextColor(0xFFFFFFFF);
        new android.app.AlertDialog.Builder(this)
                .setTitle("PIN de " + p.name)
                .setView(input)
                .setPositiveButton("Salvar", (d, w) -> {
                    String pin = input.getText().toString().trim();
                    if (!pin.isEmpty() && pin.length() != 4) { toast("Use 4 dígitos"); return; }
                    p.pin = pin;
                    saveProfiles();
                    toast(pin.isEmpty() ? "PIN removido" : "PIN definido");
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    /** You cannot delete the mode you are in, so the list offers the others. */
    private void showRemoveProfile() {
        List<View> rows = new ArrayList<>();
        for (final Profile p : profiles.values()) {
            if (p.id.equals(activeProfile)) continue;
            rows.add(inputRow("Remover " + p.name, () -> {
                profiles.remove(p.id);
                saveProfiles();
                updateProfilesPill();
                requestAppsRebuild();
                toast("Perfil " + p.name + " removido");
            }));
        }
        if (rows.isEmpty()) { toast("Nenhum outro perfil"); return; }
        showMenuRows(rows, profilesPill);
    }

    /** Hides the app in the active mode only — the mode's own "not for this person". */
    private void hideInProfile(App app) {
        Profile p = profiles.get(activeProfile);
        if (p == null) return;
        if (!p.hidden.contains(app.pkg)) p.hidden.add(app.pkg);
        hidden.add(app.pkg);
        saveProfiles();
        requestAppsRebuild();
        toast(app.label + " oculto em " + p.name);
    }

    private void showHiddenApps() {
        Profile p = profiles.get(activeProfile);
        if (p == null) return;
        List<View> rows = new ArrayList<>();
        for (final String pkg : new ArrayList<>(p.hidden)) {
            String label = pkg;
            try {
                label = String.valueOf(getPackageManager()
                        .getApplicationLabel(getPackageManager().getApplicationInfo(pkg, 0)));
            } catch (Exception ignored) { }
            final String shown = label;
            rows.add(inputRow("Mostrar " + shown, () -> {
                p.hidden.remove(pkg);
                hidden.remove(pkg);
                saveProfiles();
                requestAppsRebuild();
            }));
        }
        if (rows.isEmpty()) { toast("Nada oculto neste perfil"); return; }
        showMenuRows(rows, profilesPill);
    }

    // ---------------------------------------------------------------- dock folders

    private View dockMenuAnchor;

    /** Picks the second member of a new folder: "Criar pasta com…" is one choice, not a form. */
    private void createFolderWith(App app) {
        List<View> rows = new ArrayList<>();
        for (App a : appsSnapshot) {
            if (a.folder || a.pkg.equals(app.pkg)) continue;
            if (!dockPinned.contains(a.pkg) || folderOf(a.pkg) != null) continue;
            rows.add(inputRow("Juntar com " + a.label, () -> {
                Folder f = new Folder();
                f.id = "f" + (++folderSeq);
                f.name = "Pasta " + folderSeq;
                f.pkgs.add(app.pkg);
                f.pkgs.add(a.pkg);
                folders.put(f.id, f);
                int at = dockPinned.indexOf(app.pkg);
                if (at >= 0) dockPinned.set(at, FOLDER_PREFIX + f.id);
                else dockPinned.add(FOLDER_PREFIX + f.id);
                int other = dockPinned.indexOf(a.pkg);
                if (other >= 0) dockPinned.remove(other);
                saveDock();
                pendingFocusPkg = FOLDER_PREFIX + f.id;
                requestAppsRebuild();
            }));
        }
        if (rows.isEmpty()) { toast("Sem outro app no dock para juntar"); return; }
        showMenuRows(rows, dockMenuAnchor);
    }

    /** Moves a dock app into an existing folder. */
    private void addToFolder(App app) {
        List<View> rows = new ArrayList<>();
        for (Folder f : folders.values()) {
            rows.add(inputRow("→ " + f.name, () -> {
                f.pkgs.add(app.pkg);
                int i = dockPinned.indexOf(app.pkg);
                if (i >= 0) dockPinned.remove(i);
                saveDock();
                pendingFocusPkg = FOLDER_PREFIX + f.id;
                requestAppsRebuild();
            }));
        }
        if (rows.isEmpty()) { toast("Nenhuma pasta"); return; }
        showMenuRows(rows, dockMenuAnchor);
    }

    private void renameFolder(App folderApp) {
        final Folder f = folders.get(folderApp.pkg.substring(FOLDER_PREFIX.length()));
        if (f == null) return;
        android.widget.EditText input = new android.widget.EditText(this);
        input.setSingleLine(true);
        input.setText(f.name);
        input.setTextColor(0xFFFFFFFF);
        new android.app.AlertDialog.Builder(this)
                .setTitle("Nome da pasta")
                .setView(input)
                .setPositiveButton("Salvar", (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) return;
                    f.name = name;
                    saveDock();
                    pendingFocusPkg = folderApp.pkg;
                    requestAppsRebuild();
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    /** Puts the members back in the dock (order preserved, 8-item cap). */
    private void dissolveFolder(App folderApp) {
        String id = folderApp.pkg.substring(FOLDER_PREFIX.length());
        Folder f = folders.get(id);
        if (f == null) return;
        int at = dockPinned.indexOf(folderApp.pkg);
        List<String> items = new ArrayList<>(f.pkgs);
        if (at >= 0) dockPinned.remove(at);
        folders.remove(id);
        int pos = at < 0 ? dockPinned.size() : Math.min(at, dockPinned.size());
        for (String p : items) {
            if (dockPinned.size() >= 8) break;
            dockPinned.add(pos++, p);
        }
        saveDock();
        pendingFocusPkg = items.isEmpty() ? null : items.get(0);
        requestAppsRebuild();
    }

    /** Long-press inside a folder: the app goes back to being a dock entry (or the grid). */
    private void removeFromFolder(App child) {
        Folder f = folderOf(child.pkg);
        if (f == null) return;
        f.pkgs.remove(child.pkg);
        if (f.pkgs.size() <= 1) {
            App ghost = new App();
            ghost.pkg = FOLDER_PREFIX + f.id;
            dissolveFolder(ghost);
            toast(f.pkgs.isEmpty() ? "Pasta vazia removida" : "Pasta desfeita");
            return;
        }
        saveDock();
        toast("Fora da pasta " + f.name);
        requestAppsRebuild();
    }

    /** Folder contents: a compact list, long-press removes the member. */
    private void showFolder(App folderApp) {
        // Opening by click must not reuse a stale anchor: the dismiss handler focuses it back.
        if (getCurrentFocus() != null) dockMenuAnchor = getCurrentFocus();
        List<View> rows = new ArrayList<>();
        for (App a : folderApp.folderApps) {
            rows.add(appRow(a, () -> openPackage(a.pkg)));
        }
        rows.add(inputRow("Desfazer pasta", () -> dissolveFolder(folderApp)));
        if (rows.size() == 1) { toast("Pasta vazia"); return; }
        showMenuRows(rows, dockMenuAnchor);
    }

    /** One list row with the app icon; long-press takes it out of the folder. */
    private View appRow(App a, Runnable open) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), 0, dp(14), 0);
        row.setFocusable(true);
        row.setId(View.generateViewId());
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        bg.setColor(Color.TRANSPARENT);
        row.setBackground(bg);
        ImageView icon = new ImageView(this);
        icon.setImageDrawable(a.art);
        row.addView(icon, new LinearLayout.LayoutParams(dp(24), dp(24)));
        TextView label = text(13, "sans-serif-medium", Color.WHITE);
        label.setText(a.label);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
        lp.leftMargin = dp(12);
        row.addView(label, lp);
        row.setTag(open);
        row.setOnLongClickListener(v -> { removeFromFolder(a); return true; });
        row.setOnFocusChangeListener((v, has) -> {
            bg.setColor(has ? 0xF2FFFFFF : Color.TRANSPARENT);
            label.setTextColor(has ? 0xFF111111 : Color.WHITE);
        });
        return row;
    }

    private void openAppInfo(App app) {
        launch(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + app.pkg)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    /** Hold OK on a tile: pin/unpin from the dock, app info, open. */
    private void showTileActions(View anchor, App app) {
        List<View> rows = new ArrayList<>();
        dockMenuAnchor = anchor;
        if (app.folder) {
            rows.add(inputRow("Abrir pasta", () -> showFolder(app)));
            rows.add(inputRow("Renomear pasta", () -> renameFolder(app)));
            rows.add(inputRow("Desfazer pasta", () -> dissolveFolder(app)));
        } else {
            Folder parent = folderOf(app.pkg);
            boolean pinned = dockPinned.contains(app.pkg) || parent != null;
            if (parent != null) {
                rows.add(inputRow("Tirar da pasta", () -> removeFromFolder(app)));
            } else if (pinned) {
                int at = dockPinned.indexOf(app.pkg);
                rows.add(inputRow("Mover para a esquerda", at > 0 ? () -> moveDock(app, -1) : null));
                rows.add(inputRow("Mover para a direita",
                        at >= 0 && at < dockPinned.size() - 1 ? () -> moveDock(app, 1) : null));
                if (folders.size() < 4) rows.add(inputRow("Criar pasta com…", () -> createFolderWith(app)));
                if (!folders.isEmpty()) rows.add(inputRow("Mover para pasta", () -> addToFolder(app)));
            }
            rows.add(inputRow(pinned ? "Remover do dock" : "Fixar no dock", () -> toggleDock(app)));
            if (!pinned) rows.add(inputRow("Ocultar neste perfil", () -> hideInProfile(app)));
            rows.add(inputRow("Informações do app", () -> openAppInfo(app)));
            rows.add(inputRow("Abrir", () -> openPackage(app.pkg)));
        }
        showMenuRows(rows, anchor);
    }

    /** Centred popup menu with the same focus rules as the tile actions. */
    private void showMenuRows(List<? extends View> rows, View anchor) {
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(8), dp(8), dp(8), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(16));
        bg.setColor(0xF02A2A2E);
        bg.setStroke(dp(1), 0x26FFFFFF);
        list.setBackground(bg);

        PopupWindow pw = new PopupWindow(list, dp(320), -2, true);
        for (View r : rows) {
            r.setOnClickListener(v -> {
                pw.dismiss();
                Runnable action = (Runnable) r.getTag();
                if (action != null) action.run();
            });
            if (r.getTag() == null) {           // shown, but not reachable (e.g. dock edge)
                r.setAlpha(0.35f);
                r.setFocusable(false);
            }
            list.addView(r, new LinearLayout.LayoutParams(-1, r instanceof TextView ? dp(40) : dp(44)));
        }
        int firstEnabled = 0;
        while (firstEnabled < rows.size() && !rows.get(firstEnabled).isFocusable()) firstEnabled++;
        for (int i = 0; i < rows.size(); i++) {
            View r = rows.get(i);
            r.setNextFocusUpId(rows.get(Math.max(0, i - 1)).getId());
            r.setNextFocusDownId(rows.get(Math.min(rows.size() - 1, i + 1)).getId());
            r.setNextFocusLeftId(r.getId());
            r.setNextFocusRightId(r.getId());
        }
        pw.setOutsideTouchable(true);
        pw.setElevation(dp(16));
        View back = anchor != null ? anchor : getWindow().getDecorView();
        pw.setOnDismissListener(() -> {
            if (back.isAttachedToWindow()) back.requestFocus();
            else if (!dockCards.isEmpty()) dockCards.get(0).requestFocus();   // never fall through to a pill
        });
        pw.showAtLocation(back, Gravity.CENTER, 0, 0);
        if (!rows.isEmpty()) rows.get(Math.min(firstEnabled, rows.size() - 1)).requestFocus();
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
        if (pendingFocusPkg != null) {
            for (int i = 0; i < dock.size() && i < dockCards.size(); i++) {
                if (dock.get(i).pkg.equals(pendingFocusPkg)) { dockCards.get(i).requestFocus(); break; }
            }
            pendingFocusPkg = null;
        }
        View last = lastFocusedId == View.NO_ID ? null : findViewById(lastFocusedId);
        if (last != null && last.getVisibility() == View.VISIBLE) last.requestFocus();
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
        if (app.isBanner || app.folder) {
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

        card.setOnClickListener(v -> {
            if (app.folder) { showFolder(app); return; }
            launch(new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
                    .setComponent(app.component)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED));
        });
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
        int rc = recentCards.size(), pc = progressCards.size(), dc = discoverCards.size();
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
                    : dc > 0 ? discoverCards.get(Math.min(i, dc - 1)).getId()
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
            c.setNextFocusDownId(dc > 0 ? discoverCards.get(Math.min(i, dc - 1)).getId()
                    : g > 0 ? gridCards.get(Math.min(i, g - 1)).getId() : c.getId());
            c.setNextFocusLeftId(i == 0 ? c.getId() : recentCards.get(i - 1).getId());
            c.setNextFocusRightId(i == rc - 1 ? c.getId() : recentCards.get(i + 1).getId());
        }
        for (int i = 0; i < pc; i++) {
            View c = progressCards.get(i);
            c.setNextFocusUpId(d > 0 ? dockCards.get(Math.min(i, d - 1)).getId() : topId);
            c.setNextFocusDownId(rc > 0 ? recentCards.get(Math.min(i, rc - 1)).getId()
                    : dc > 0 ? discoverCards.get(Math.min(i, dc - 1)).getId()
                    : g > 0 ? gridCards.get(Math.min(i, g - 1)).getId() : c.getId());
            c.setNextFocusLeftId(i == 0 ? c.getId() : progressCards.get(i - 1).getId());
            c.setNextFocusRightId(i == pc - 1 ? c.getId() : progressCards.get(i + 1).getId());
        }
        for (int i = 0; i < dc; i++) {
            View c = discoverCards.get(i);
            c.setNextFocusUpId(rc > 0 ? recentCards.get(Math.min(i, rc - 1)).getId()
                    : pc > 0 ? progressCards.get(Math.min(i, pc - 1)).getId()
                    : d > 0 ? dockCards.get(Math.min(i, d - 1)).getId() : topId);
            c.setNextFocusDownId(g > 0 ? gridCards.get(Math.min(i, g - 1)).getId() : c.getId());
            c.setNextFocusLeftId(i == 0 ? c.getId() : discoverCards.get(i - 1).getId());
            c.setNextFocusRightId(i == dc - 1 ? c.getId() : discoverCards.get(i + 1).getId());
        }
        int lastRow = (g - 1) / cols;
        for (int j = 0; j < g; j++) {
            View c = gridCards.get(j);
            int r = j / cols, col = j % cols;
            c.setNextFocusUpId(r != 0 ? gridCards.get(j - cols).getId()
                    : dc > 0 ? discoverCards.get(Math.min(col, dc - 1)).getId()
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
        WatchItem last = newestHistory();
        MediaController playing = null, paused = null, idle = null, idleOther = null;
        if (sessions != null) {
            for (MediaController c : sessions) {
                PlaybackState ps = c.getPlaybackState();
                if (ps == null) continue;
                int st = ps.getState();
                if (st == PlaybackState.STATE_PLAYING) { playing = c; break; }
                if (paused == null && (st == PlaybackState.STATE_PAUSED
                        || st == PlaybackState.STATE_BUFFERING)) paused = c;
                // A streamer that was suspended (or restored after a reboot) keeps its session with
                // state NONE while publishing metadata, and its transport controls still work. That
                // is a live card with buttons, so it beats the frozen history entry.
                if (st == PlaybackState.STATE_NONE && c.getMetadata() != null
                        && c.getMetadata().getDescription().getTitle() != null) {
                    if (last != null && c.getPackageName().equals(last.pkg)) idle = c;
                    else if (idleOther == null) idleOther = c;
                }
            }
        }
        if (playing != null) { bindNowPlaying(playing); return; }
        // A live paused session still has working transport controls, so prefer it over history.
        if (paused != null) { bindNowPlaying(paused); return; }
        if (idle == null) idle = idleOther;
        if (idle != null) { bindNowPlaying(idle); return; }

        long ageMs = last == null ? Long.MAX_VALUE : System.currentTimeMillis() - last.engagedAt;
        // Right after leaving an app its session is already gone; keep showing what it was.
        if (last != null && ageMs <= 30L * 60 * 1000) { stopNowPlaying(); renderHistory(last); return; }
        if (last != null && ageMs <= 24L * 3600 * 1000) { stopNowPlaying(); renderHistory(last); return; }
        hideNowPlaying();
    }

    /**
     * Right after a cold start the notification listener may still be connecting, so the first
     * refresh finds no session and falls back to history (no transport controls). Look again a few
     * times instead of leaving a dead card on screen until the next resume.
     */
    private final Runnable npRecheck = new Runnable() {
        @Override public void run() {
            if (isFinishing() || isDestroyed()) return;
            refreshNowPlaying();
        }
    };

    private void scheduleNpRecheck() {
        if (npRetries >= 8) return;
        npRetries++;
        handler.removeCallbacks(npRecheck);
        handler.postDelayed(npRecheck, 2500);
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
        scheduleNpRecheck();
    }

    private void bindNowPlaying(MediaController c) {
        npRetries = 0;
        handler.removeCallbacks(npRecheck);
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
        handler.removeCallbacks(npRecheck);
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
    /**
     * Paints the last known reading straight away, before any network work. Without it the line is
     * blank until the deferred fetch answers, which reads as "the weather disappeared".
     */
    private void applyWeatherCache() {
        if (weatherText != null || weatherCity.isEmpty() || weatherView == null) return;
        SharedPreferences sp = getSharedPreferences("weather", MODE_PRIVATE);
        String cached = sp.getString("text", null);
        if (cached == null || cached.isEmpty()) return;
        weatherText = cached;
        weatherFetchedWall = sp.getLong("at", 0);
        weatherView.setText(cached);
        weatherView.setVisibility(View.VISIBLE);
    }

    private void refreshWeather() {
        if (weatherCity.isEmpty()) return;
        applyWeatherCache();
        if (weatherText != null) {
            long age = System.currentTimeMillis() - weatherFetchedWall;
            if (age < WEATHER_TTL_MS) {
                // Still fresh: try again when it expires, so an idle home does not go stale.
                handler.removeCallbacks(weatherLoad);
                handler.postDelayed(weatherLoad, WEATHER_TTL_MS - age + 1000);
                return;
            }
        }
        final String city = weatherCity;
        io.execute(() -> {
            final String txt = fetchWeather(city);
            if (txt == null) { Log.d("TVHOME", "weather: no data"); return; }
            runOnUiThread(() -> {
                if (isDestroyed() || weatherView == null) return;
                weatherText = txt;
                weatherFetchedWall = System.currentTimeMillis();
                weatherView.setText(txt);
                weatherView.setVisibility(View.VISIBLE);
                getSharedPreferences("weather", MODE_PRIVATE).edit()
                        .putString("text", txt).putLong("at", weatherFetchedWall).apply();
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
            Log.d("TVHOME", "weather failed: " + e.getClass().getSimpleName());
            return null;
        }
    }

    private String readFile(java.io.File f) {
        try (java.io.InputStream in = new java.io.FileInputStream(f)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (Exception e) {
            return null;
        }
    }

    private void writeFile(java.io.File f, String text) {
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
            out.write(text.getBytes("UTF-8"));
        } catch (Exception ignored) { }
    }

    private String getJsonRaw(String url) {
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(12000);
            c.setInstanceFollowRedirects(true);
            try (java.io.InputStream in = c.getInputStream()) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                return out.toString("UTF-8");
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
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

    /** The server itself lives in McpService so that it outlives this activity. */
    private void toggleMcp() {
        SharedPreferences sp = getSharedPreferences("mcp", MODE_PRIVATE);
        if (McpService.isRunning()) {
            stopMcp();
            sp.edit().putBoolean("enabled", false).apply();
            toast("Controle por IA desligado");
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
        Intent svc = new Intent(this, McpService.class)
                .putExtra("port", McpService.PORT)
                .putExtra("token", token)
                .putExtra("code", code);
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
            sp.edit().putBoolean("enabled", true).apply();
            handler.postDelayed(this::updateSettingsPill, 400);
            if (showDialog) {
                new android.app.AlertDialog.Builder(this)
                        .setTitle("Controle por IA (MCP)")
                        .setMessage("Porta " + McpService.PORT
                                + "\nCódigo de pareamento: " + code
                                + "\n\nPOST http://<ip-da-tv>:" + McpService.PORT + "/pair   {\"code\":\"" + code + "\"}"
                                + "\nDepois: POST /mcp com Authorization: Bearer <token>"
                                + "\n\nContinua ativo com outros apps abertos. Desligue segurando OK em Settings.")
                        .setPositiveButton("OK", null)
                        .show();
            } else {
                toast("MCP ativo · código " + code);
            }
        } catch (RuntimeException e) {
            sp.edit().putBoolean("enabled", false).apply();
            toast("MCP indisponível");
        }
    }

    private void stopMcp() {
        McpService.stop(this);
        handler.postDelayed(this::updateSettingsPill, 400);
    }

    private void updateSettingsPill() {
        if (settingsPill == null) return;
        settingsPill.setText(McpService.isRunning() ? "⚙  Settings ●" : "⚙  Settings");
    }

    /**
     * This TV forgets the accessibility grant when the app is force-stopped, which silently breaks
     * the screen tools. If the owner enabled it before, put our own component back in the list.
     * Requires WRITE_SECURE_SETTINGS (granted over ADB); without it this is a no-op.
     */
    private void restoreAccessibilityIfNeeded() {
        if (!getSharedPreferences("ai", MODE_PRIVATE).getBoolean("accessibility", false)) return;
        final String component = getPackageName() + "/" + TvAccessibilityService.class.getName();
        try {
            String cur = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (cur != null && cur.contains(component)) return;
            String next = (cur == null || cur.isEmpty() || "null".equals(cur))
                    ? component : cur + ":" + component;
            Settings.Secure.putString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next);
            Settings.Secure.putInt(getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            Log.d("TVHOME", "accessibility grant restored");
        } catch (SecurityException e) {
            Log.d("TVHOME", "accessibility restore denied: " + e.getClass().getSimpleName());
        }
    }

    private void toast(String text) {
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show();
    }

    private static String randomToken() {
        java.util.Random r = new java.util.Random();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 32; i++) sb.append("0123456789abcdef".charAt(r.nextInt(16)));
        return sb.toString();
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
    private static String bingDayStamp() {
        return new java.text.SimpleDateFormat("yyyyMMdd", Locale.US).format(new java.util.Date());
    }

    private void useBingWallpaper() {
        final String day = bingDayStamp();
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
    // ---------------------------------------------------------------- trakt

    private final Runnable traktRefresh = () -> io.execute(() -> {
        TraktSync.refresh(this);
        runOnUiThread(() -> {
            if (isDestroyed()) return;
            refreshDynamicRows();
        });
    });

    /** Shows the pairing code; the poller runs in its own thread (see TraktLogin). */
    void showTraktCode(String code, String url) {
        runOnUiThread(() -> new android.app.AlertDialog.Builder(this)
                .setTitle("Conectar ao Trakt")
                .setMessage("Acesse " + url + "\ne digite o código:\n\n" + code
                        + "\n\nA TV está aguardando…")
                .setPositiveButton("OK", null)
                .show());
    }

    void onTraktLoginFinished(String result) {
        runOnUiThread(() -> {
            if (isFinishedCompat()) return;
            toast("ok".equals(result) ? "Trakt conectado" : "Trakt: " + result);
            if ("ok".equals(result)) {
                TraktSync.invalidate();
                handler.post(traktRefresh);
            }
        });
    }

    private boolean isFinishedCompat() {
        return isDestroyed() || isFinishing();
    }

    // ---------------------------------------------------------------- public catalog row (Stremio)

    private final Runnable discoverLoad = this::loadDiscoverRow;

    /** Cache for 12 hours: the catalog changes slowly and the row must not cost a fetch per resume. */
    private void loadDiscoverRow() {
        if (!stremioRow || stremioCatalog.isEmpty()) return;
        if (!discoverItems.isEmpty()
                && SystemClock.elapsedRealtime() - discoverFetchedAt < 12L * 3600 * 1000) return;
        final String catalog = stremioCatalog;
        io.execute(() -> {
            final List<StremioClient.Item> items = fetchCatalog(catalog);
            for (StremioClient.Item it : items) {
                if (it.poster != null) it.poster = downloadPoster(it.poster);
            }
            runOnUiThread(() -> {
                if (isDestroyed() || items.isEmpty()) return;
                discoverFetchedAt = SystemClock.elapsedRealtime();
                discoverItems.clear();
                discoverItems.addAll(items);
                applyDiscover();
                wireFocus();
            });
        });
    }

    private List<StremioClient.Item> fetchCatalog(String catalog) {
        try {
            java.io.File f = new java.io.File(getFilesDir(), "catalog_"
                    + catalog.replace('/', '_') + ".json");
            String json = null;
            if (f.isFile() && System.currentTimeMillis() - f.lastModified() < 12L * 3600 * 1000) {
                json = readFile(f);
            }
            if (json == null) {
                json = getJsonRaw(StremioClient.url(catalog));
                if (json != null) writeFile(f, json);
            }
            return json == null ? new ArrayList<>() : StremioClient.parse(json, catalog);
        } catch (RuntimeException e) {
            return new ArrayList<>();
        }
    }

    /** Downloads and downscales a poster; returns a local path or null. */
    private String downloadPoster(String url) {
        String key = String.valueOf(url.hashCode());
        java.io.File f = new java.io.File(getFilesDir(), "poster_" + key + ".jpg");
        try {
            if (!f.isFile() || f.length() == 0) downloadTo(url, f);
            return f.length() > 0 ? f.getAbsolutePath() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Bitmap posterBitmap(String path, String key) {
        Bitmap cached = posterCache.get(key);
        if (cached != null) return cached;
        if (path == null) return null;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inPreferredConfig = Bitmap.Config.RGB_565;
        o.inSampleSize = 2;
        Bitmap bm = BitmapFactory.decodeFile(path, o);
        if (bm != null && posterCache.size() < 40) posterCache.put(key, bm);
        return bm;
    }

    /** UI thread: build the poster row from {@link #discoverItems}. */
    private void applyDiscover() {
        discoverList.removeAllViews();
        discoverCards.clear();
        for (int i = 0; i < discoverItems.size(); i++) {
            StremioClient.Item it = discoverItems.get(i);
            View tile = discoverTile(it);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(132), -2);
            p.setMargins(i == 0 ? 0 : dp(10), 0, 0, 0);
            discoverList.addView(tile, p);
        }
        boolean has = !discoverItems.isEmpty();
        discoverScroll.setVisibility(has ? View.VISIBLE : View.GONE);
        discoverLabel.setVisibility(has ? View.VISIBLE : View.GONE);
    }

    private View discoverTile(StremioClient.Item it) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setClipChildren(false);
        box.setClipToPadding(false);

        AspectFrame card = new AspectFrame(this);
        card.setAspect(3f / 2f);   // 2:3 poster
        card.setId(View.generateViewId());
        card.setFocusable(true);
        card.setClickable(true);
        card.setContentDescription(it.name);
        card.setClipToOutline(true);
        card.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(10));
            }
        });
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1C1C1E);
        card.setBackground(bg);

        Bitmap poster = posterBitmap(it.poster, it.id);
        if (poster != null) {
            ImageView img = new ImageView(this);
            img.setImageBitmap(poster);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            card.addView(img, new FrameLayout.LayoutParams(-1, -1));
        } else {
            TextView initial = text(26, "sans-serif-medium", 0x66FFFFFF);
            initial.setText(it.name.isEmpty() ? "?" : it.name.substring(0, 1).toUpperCase(Locale.getDefault()));
            initial.setGravity(Gravity.CENTER);
            card.addView(initial, new FrameLayout.LayoutParams(-1, -1));
        }

        GradientDrawable ring = new GradientDrawable();
        ring.setCornerRadius(dp(10));
        ring.setStroke(dp(2), 0xE6FFFFFF);
        View shine = new View(this);
        shine.setBackground(ring);
        shine.setAlpha(0f);
        card.addView(shine, new FrameLayout.LayoutParams(-1, -1));

        box.addView(card, new LinearLayout.LayoutParams(-1, -2));

        TextView label = text(11, "sans-serif-medium", Color.WHITE);
        label.setText(it.name);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        label.setMarqueeRepeatLimit(-1);
        label.setGravity(Gravity.CENTER);
        box.addView(label, llp(-1, -2, 0, dp(8), 0, 0));
        if (it.sub != null && !it.sub.isEmpty()) {
            TextView sub = text(10, "sans-serif", 0xB3FFFFFF);
            sub.setText(it.sub);
            sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            sub.setGravity(Gravity.CENTER);
            box.addView(sub, llp(-1, -2, 0, dp(1), 0, 0));
        }

        card.setOnClickListener(v -> openDiscover(it));
        card.setOnFocusChangeListener((v, has) -> {
            float sc = has ? 1.1f : 1f;
            v.animate().scaleX(sc).scaleY(sc).translationZ(has ? dp(14) : 0)
                    .setInterpolator(has ? new OvershootInterpolator(1.8f) : new DecelerateInterpolator())
                    .setDuration(has ? 320 : 200).start();
            shine.animate().alpha(has ? 1f : 0f).setDuration(160).start();
            label.setSelected(has);
            if (!has) return;
            lastFocusedId = v.getId();
            fadeGlow(0.35f);
            title.animate().alpha(0f).setDuration(200).start();
            scrollToRow(box);
        });

        discoverCards.add(card);
        return box;
    }

    /** Deep link into Stremio; if no app claims it, open the app itself. */
    private void openDiscover(StremioClient.Item it) {
        Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(StremioClient.detailUri(it)))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (launch(view)) return;
        if (isInstalled("com.stremio.one")) openPackage("com.stremio.one");
        else toast("Stremio não está instalado");
    }

    // ---------------------------------------------------------------- ask AI

    /** ✦ pill: voice question, then an OpenAI-compatible endpoint. Text input as a fallback. */
    private void askAi() {
        AiClient.Config cfg = AiClient.load(this);
        if (!cfg.usable()) { showAiSetup(); return; }
        if (android.speech.SpeechRecognizer.isRecognitionAvailable(this)) startVoiceQuestion(cfg);
        else showTextQuestion(cfg, null);
    }

    private void showAiSetup() {
        new android.app.AlertDialog.Builder(this)
                .setTitle("Pergunte à IA")
                .setMessage("Falta configurar. Crie este arquivo na TV:\n\n"
                        + "/sdcard/Android/data/com.mihir.tvhome/files/ai.json\n\n"
                        + "{\"endpoint\":\"https://api.deepseek.com/v1/chat/completions\",\n"
                        + " \"model\":\"deepseek-chat\",\n \"key\":\"sk-...\"}\n\n"
                        + "E envie com: adb push ai.json /sdcard/Android/data/com.mihir.tvhome/files/\n\n"
                        + "Serve qualquer provedor compatível com OpenAI. A chave fica só na TV, "
                        + "nunca no repositório.")
                .setPositiveButton("OK", null)
                .show();
    }

    private void startVoiceQuestion(AiClient.Config cfg) {
        stopVoice();
        askDialog = new android.app.AlertDialog.Builder(this)
                .setTitle("Ouvindo…")
                .setMessage("Fale a sua pergunta. (pt-BR)")
                .setNegativeButton("Cancelar", (d, w) -> stopVoice())
                .create();
        askDialog.setOnDismissListener(d -> stopVoice());
        askDialog.show();

        recognizer = android.speech.SpeechRecognizer.createSpeechRecognizer(this);
        recognizer.setRecognitionListener(new android.speech.RecognitionListener() {
            @Override public void onReadyForSpeech(android.os.Bundle p) { }
            @Override public void onBeginningOfSpeech() { }
            @Override public void onRmsChanged(float rms) { }
            @Override public void onBufferReceived(byte[] buf) { }
            @Override public void onEndOfSpeech() { }
            @Override public void onEvent(int type, android.os.Bundle p) { }
            @Override public void onPartialResults(android.os.Bundle p) { }
            @Override public void onError(int error) {
                dismissAsk();
                showTextQuestion(cfg, "Não consegui ouvir (erro " + error + "). Digite a pergunta:");
            }
            @Override public void onResults(android.os.Bundle results) {
                java.util.ArrayList<String> list = results == null ? null
                        : results.getStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION);
                dismissAsk();
                if (list == null || list.isEmpty() || list.get(0).trim().isEmpty()) {
                    showTextQuestion(cfg, "Não entendi. Digite a pergunta:");
                } else {
                    runQuestion(cfg, list.get(0).trim());
                }
            }
        });
        Intent i = new Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
                .putExtra(android.speech.RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        recognizer.startListening(i);
    }

    private void dismissAsk() {
        if (askDialog != null) { askDialog.dismiss(); askDialog = null; }
    }

    private void stopVoice() {
        if (recognizer != null) {
            try { recognizer.cancel(); recognizer.destroy(); } catch (RuntimeException ignored) { }
            recognizer = null;
        }
    }

    private void showTextQuestion(AiClient.Config cfg, String hint) {
        android.widget.EditText input = new android.widget.EditText(this);
        input.setSingleLine(true);
        input.setHint(hint == null ? "Sua pergunta" : hint);
        input.setTextColor(0xFFFFFFFF);
        input.setHintTextColor(0x8AFFFFFF);
        new android.app.AlertDialog.Builder(this)
                .setTitle("Pergunte à IA")
                .setView(input)
                .setPositiveButton("Perguntar", (d, w) -> {
                    String q = input.getText().toString().trim();
                    if (!q.isEmpty()) runQuestion(cfg, q);
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void runQuestion(AiClient.Config cfg, String question) {
        android.app.AlertDialog thinking = new android.app.AlertDialog.Builder(this)
                .setTitle("IA")
                .setMessage("Pensando…")
                .setCancelable(true)
                .create();
        thinking.show();
        io.execute(() -> {
            final String answer = AiClient.ask(cfg, question);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                thinking.dismiss();
                showAnswer(question, answer);
            });
        });
    }

    private void showAnswer(String question, String answer) {
        boolean error = answer.startsWith("error:");
        String body = error ? answer.substring(6).trim() : answer;
        TextView tv = text(error ? 14 : 17, "sans-serif", error ? 0xFFFF8A80 : 0xFFFFFFFF);
        tv.setText(body);
        tv.setLineSpacing(dp(5), 1f);
        tv.setPadding(dp(24), dp(6), dp(24), dp(6));
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(tv);
        new android.app.AlertDialog.Builder(this)
                .setTitle(error ? "Não deu para perguntar" : (question.length() > 70
                        ? question.substring(0, 70) + "…" : question))
                .setView(sv)
                .setPositiveButton("Fechar", null)
                .show();
        if (!error) speak(answer);
    }

    /** Reads the answer aloud; the engine is built on first use and never blocks the dialog. */
    private void speak(String answer) {
        if (tts == null) {
            pendingSpeech = answer;
            tts = new android.speech.tts.TextToSpeech(this, status -> {
                if (status != android.speech.tts.TextToSpeech.SUCCESS || tts == null) return;
                tts.setLanguage(new Locale("pt", "BR"));
                if (pendingSpeech != null) {
                    tts.speak(pendingSpeech, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "ai");
                    pendingSpeech = null;
                }
            });
            return;
        }
        tts.speak(answer, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "ai");
    }

    // ---------------------------------------------------------------- screensaver

    /** Full-screen clock over the current photo; any key wakes it up. */
    private View buildScreensaver() {
        FrameLayout box = new FrameLayout(this);
        box.setBackgroundColor(Color.BLACK);
        box.setVisibility(View.GONE);
        box.setClickable(true);
        box.setFocusable(true);

        saverPhoto = new ImageView(this);
        saverPhoto.setScaleType(ImageView.ScaleType.CENTER_CROP);
        saverPhoto.setAlpha(0.5f);
        box.addView(saverPhoto, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER);
        saverClock = text(64, "sans-serif-light", 0xF2FFFFFF);
        saverClock.setGravity(Gravity.CENTER);
        saverClock.setShadowLayer(dp(18), 0, dp(2), 0xB3000000);
        col.addView(saverClock);
        saverDate = text(13, "sans-serif-medium", 0xB3FFFFFF);
        saverDate.setGravity(Gravity.CENTER);
        saverDate.setLetterSpacing(0.18f);
        LinearLayout.LayoutParams dp2 = llp(-2, -2, 0, dp(10), 0, 0);
        col.addView(saverDate, dp2);
        box.addView(col, new FrameLayout.LayoutParams(-1, -1));

        screenSaver = box;
        screenSaver.setOnClickListener(v -> hideScreensaver());
        return box;
    }

    private final Runnable saverTick = new Runnable() {
        @Override public void run() {
            if (screenSaver == null || screenSaver.getVisibility() != View.VISIBLE) return;
            java.util.Calendar c = java.util.Calendar.getInstance();
            saverClock.setText(new SimpleDateFormat("HH:mm", Locale.getDefault()).format(c.getTime()));
            saverDate.setText(new SimpleDateFormat("EEEE, d MMMM", Locale.getDefault())
                    .format(c.getTime()).toUpperCase(Locale.getDefault()));
            // Nudge the text a little every minute so a static panel does not burn in.
            int dx = (c.get(Calendar.MINUTE) % 2 == 0) ? 1 : -1;
            saverClock.animate().translationX(dp(dx * 6)).setDuration(800).start();
            handler.postDelayed(this, 30000);
        }
    };

    private final Runnable idleCheck = new Runnable() {
        @Override public void run() {
            if (saverMinutes <= 0 || isFinishing()) return;
            boolean busy = inputsPopup != null || askDialog != null || !hasWindowFocus();
            if (!busy && screenSaver != null && screenSaver.getVisibility() != View.VISIBLE
                    && SystemClock.elapsedRealtime() - lastInteraction >= saverMinutes * 60000L) {
                showScreensaver();
            }
            handler.postDelayed(this, 30000);
        }
    };

    private void showScreensaver() {
        if (screenSaver == null) return;
        if (wallFront.getDrawable() != null) saverPhoto.setImageDrawable(wallFront.getDrawable());
        screenSaver.setAlpha(0f);
        screenSaver.setVisibility(View.VISIBLE);
        screenSaver.animate().alpha(1f).setDuration(900).start();
        handler.removeCallbacks(saverTick);
        handler.post(saverTick);
    }

    private void hideScreensaver() {
        handler.removeCallbacks(saverTick);
        if (screenSaver == null || screenSaver.getVisibility() != View.VISIBLE) return;
        screenSaver.animate().alpha(0f).setDuration(300).withEndAction(() -> {
            screenSaver.setVisibility(View.GONE);
            // Drop the reference: otherwise the screensaver pins the photo it last showed while
            // the wallpaper rotation has already moved on.
            saverPhoto.setImageDrawable(null);
        }).start();
    }

    private boolean screensaverVisible() {
        return screenSaver != null && screenSaver.getVisibility() == View.VISIBLE;
    }

    @Override
    public void onUserInteraction() {
        lastInteraction = SystemClock.elapsedRealtime();
        if (screensaverVisible()) hideScreensaver();
        super.onUserInteraction();
    }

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
                if (inputsPill != null) { showInputs(inputsPill); return true; }
                return false;
            case "assist":
                launchVoice();
                return true;
            case "settings":
                return launch(new Intent(Settings.ACTION_SETTINGS));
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
        lastInteraction = SystemClock.elapsedRealtime();
        if (screensaverVisible()) {
            // The press that wakes the screen is swallowed: it must not also open an app.
            if (e.getAction() == KeyEvent.ACTION_DOWN) hideScreensaver();
            return true;
        }
        if (e.getAction() == KeyEvent.ACTION_UP && performKeyAction(keyMap.get(e.getKeyCode()))) {
            return true;
        }
        // Menu key on the remote opens the Inputs dropdown.
        if (e.getKeyCode() == KeyEvent.KEYCODE_MENU && e.getAction() == KeyEvent.ACTION_UP) {
            if (inputsPill != null) showInputs(inputsPill);
            return true;
        }
        // The tuner key no longer has a handler (globalkeyhandler is disabled): use it for Inputs.
        if ((e.getKeyCode() == KeyEvent.KEYCODE_GUIDE || e.getKeyCode() == KeyEvent.KEYCODE_TV)
                && e.getAction() == KeyEvent.ACTION_UP) {
            if (inputsPill != null) showInputs(inputsPill);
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
        private float heightRatio = 9f / 16f;   // width * ratio = height
        AspectFrame(Context c) { super(c); }
        void setAspect(float heightPerWidth) { heightRatio = heightPerWidth; requestLayout(); }
        @Override protected void onMeasure(int w, int h) {
            int width = MeasureSpec.getSize(w);
            super.onMeasure(w, MeasureSpec.makeMeasureSpec((int) (width * heightRatio), MeasureSpec.EXACTLY));
        }
    }

    /** Folder tile: up to four member icons on a rounded plate, drawn inside the dock tile. */
    static final class FolderIconDrawable extends Drawable {
        private final List<App> apps;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        FolderIconDrawable(List<App> apps) { this.apps = apps; }

        @Override public void draw(Canvas c) {
            android.graphics.Rect b = getBounds();
            if (b.isEmpty()) return;
            paint.setColor(0xFF232326);
            c.drawRoundRect(b.left, b.top, b.right, b.bottom, 28, 28, paint);
            int n = Math.min(4, apps.size());
            if (n == 0) return;
            // One or two members read better as a single centred row; three or four as a 2x2 grid.
            int cols = n <= 2 ? n : 2;
            int rows = n <= 2 ? 1 : 2;
            int pad = Math.round(b.width() * 0.14f);
            int gap = Math.max(6, Math.round(b.width() * 0.07f));
            int cw = (b.width() - pad * 2 - gap * (cols - 1)) / cols;
            int ch = (b.height() - pad * 2 - gap * (rows - 1)) / rows;
            int usedW = cw * cols + gap * (cols - 1);
            int usedH = ch * rows + gap * (rows - 1);
            int originX = b.left + (b.width() - usedW) / 2;
            int originY = b.top + (b.height() - usedH) / 2;
            for (int i = 0; i < n; i++) {
                Drawable d = apps.get(i).art;
                if (d == null) continue;
                int qx = originX + (i % cols) * (cw + gap);
                int qy = originY + (i / cols) * (ch + gap);
                // Keep each child's aspect inside its quadrant: a 16:9 banner must not be squashed.
                int w = cw, h = ch;
                int iw = d.getIntrinsicWidth(), ih = d.getIntrinsicHeight();
                if (iw > 0 && ih > 0) {
                    float sc = Math.min(cw / (float) iw, ch / (float) ih);
                    w = Math.max(1, Math.round(iw * sc));
                    h = Math.max(1, Math.round(ih * sc));
                }
                int x = qx + (cw - w) / 2, y = qy + (ch - h) / 2;
                d.setBounds(x, y, x + w, y + h);
                d.draw(c);
            }
        }

        @Override public void setAlpha(int alpha) { }
        @Override public void setColorFilter(android.graphics.ColorFilter cf) { }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    /** ScrollView that never auto-scrolls to the focused child; the activity scrolls it by row. */
    static final class HomeScrollView extends android.widget.ScrollView {
        HomeScrollView(Context c) { super(c); }
        @Override protected int computeScrollDeltaToGetChildRectOnScreen(android.graphics.Rect r) { return 0; }
    }
}
