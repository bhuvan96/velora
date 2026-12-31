package com.bhuvan.velora;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.media.tv.TvContract;
import android.media.tv.TvInputInfo;
import android.media.tv.TvInputManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.format.DateFormat;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;

/**
 * Velora. One screen: "For You" with tabs (Continue, Trending, New in India) and a row of picks, round icon
 * buttons and a small time · date · weather line at the top right, a dock of seven apps in one band, and every other
 * app below the fold. Light by day, dark at night. The remote is handled entirely here, so navigation is exact.
 */
public class HomeActivity extends Activity {
    private static final String TAG = "GlassHome";

    // Where focus is.
    static final int Z_TOP = 0, Z_TABS = 1, Z_PICKS = 2, Z_DOCK = 3, Z_GRID = 4, Z_MENU = 5, Z_CHAN = 6, Z_ALL = 7;
    static final int P_SEARCH = 0, P_CONTROL = 1, P_BELL = 2;
    /** The live-match pill left of Control Center (not in icons[]: -1 keeps the icons' indexes as they are). */
    static final int P_SCORE = -1;
    /** Where the live-match pill and the cricket cards go to watch, when it's installed. */
    static final String SPORTZX = "com.sportzx.live";
    static final String PREF_DOCK_GLASS = "dock_glass", PREF_MENU_GLASS = "menu_glass", PREF_DOCK_WIDTH = "dock_width", PREF_WALLPAPER_DIM = "wallpaper_dim";
    static final String[] DOCK_WIDTH_LABELS = {"Compact", "Aligned", "Wide"};
    static final String[] WALLPAPER_DIM_LABELS = {"Vivid", "Balanced", "Cinema"};
    private static final int DOCK_BOTTOM_DP = 518;
    private static final String[] TAB_IDS = {RecentStore.TAB, Trending.INDIA, Trending.TRENDING, WatchlistStore.TAB};
    static final int TAB_CONTINUE = 0, TAB_INDIA = 1, TAB_TRENDING = 2, TAB_WATCHLIST = 3;
    private static volatile java.lang.ref.WeakReference<HomeActivity> activeRef;

    static HomeActivity active() {
        java.lang.ref.WeakReference<HomeActivity> r = activeRef;
        HomeActivity a = r == null ? null : r.get();
        return a != null && !a.isFinishing() && !a.isDestroyed() ? a : null;
    }

    static void notifyWatchlistChanged() {
        HomeActivity a = active();
        if (a != null) a.runOnUiThread(a::refreshWatchlist);
    }

    boolean dispatchRemoteKey(int keyCode) {
        if (!inFront || isFinishing() || isDestroyed()) return false;
        android.view.KeyEvent down = new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, keyCode);
        android.view.KeyEvent up = new android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, keyCode);
        dispatchKeyEvent(down);
        dispatchKeyEvent(up);
        return true;
    }

    boolean typeIntoFocus(String text) {
        if (text == null || text.isEmpty() || !inFront) return false;
        View v = getWindow() == null ? null : getWindow().getCurrentFocus();
        if (v instanceof android.widget.EditText) {
            android.widget.EditText et = (android.widget.EditText) v;
            et.setText(text);
            et.setSelection(text.length());
            return true;
        }
        return false;
    }
    private static final int MAX_CONTINUE = 24;
    private static final long FRESH_CONTINUE_MS = 30L * 24 * 3600_000L;
    private static final int GRID_COLS = 6;
    /** How many apps the dock holds (Velora settings → Dock size); the tiles shrink or grow to fit. */
    private static final int[] DOCK_SIZES = {5, 6, 7, 8, 9, 10};
    // Geometry (dp, on a 960 × 540 dp screen).
    private static final int DOCK_MAX_W = 146, DOCK_GAP = 12, ALL_BUTTON = 44, GRID_TILE_W = 133, GRID_TILE_H = 75, GRID_GAP_X = 16,
            GRID_GAP_Y = 18;
    // Channel rows, below the dock: header, a row of cards, the focused card's title and description.
    static final int CHAN_TOP = 548, CHAN_ROW_H = 212, CH_W = 200, CH_H = 112, CH_GAP = 18, CRICKET_W = 280;
    static final int MENU_PLAIN = 0, MENU_CHANNELS = 1;

    private float dp;
    SharedPreferences prefs;
    PackageManager pm;

    View root;
    Backdrop backdrop;
    /** Lite effects (Velora settings → Effects): no glow, and focus and scrolling jump instead of gliding. */
    boolean lite;
    /** Velora settings' At power-on row, to come back to once you've chosen. */
    View powerOnRow;
    private FrameLayout page, dockBand;
    LinearLayout dock, grid, menu, channelsBox;
    android.widget.ScrollView menuScroll;
    private TextView title, info, credit, allAppsLabel;
    TextView moveHint;
    TextView[] tabs;
    ImageView[] icons;
    PicksRow picksRow;
    private HighlightView ring;

    // Apps: the dock's seven first, then the rest in your order.
    final List<AppEntry> apps = new ArrayList<>();
    int dockCount;
    /** The tile after the dock: OK goes to All apps, rather than down past every channel row. */
    private View allTile;
    final List<View> dockTiles = new ArrayList<>(), gridTiles = new ArrayList<>();

    // Channel rows.
    List<Channels.Channel> chanRows = new ArrayList<>();
    final List<android.widget.HorizontalScrollView> chanScrolls = new ArrayList<>();
    final List<List<View>> chanCards = new ArrayList<>();
    int[] chanCol = new int[0];
    int chanIdx;
    final List<Spring> chanSprings = new ArrayList<>();
    /** When a remote key last moved focus. */
    long lastKeyAt;
    /** The icon Velora settings drops down from (Control Center, or the gear when you held OK on it). */
    int settingsAt = P_CONTROL;
    // The Channels editor (Control Center → Channels).
    int menuMode = MENU_PLAIN;
    List<Channels.Channel> editList, beforeEdit;
    boolean menuMoving, channelsEdited;
    /** The arrow being handled is a repeat from holding it down: menus then stop at their ends instead of wrapping. */
    private boolean heldKey;

    // Picks for the three tabs, and what the row shows now.
    Trending trending;
    Weather weather;
    Cricket cricket;
    Football football;
    List<Cricket.Match> matches = new ArrayList<>(), footballMatches = new ArrayList<>();
    List<Channels.Channel> appChannels = new ArrayList<>();  // the shown app channels, without Cricket
    TextView score;
    /** The match the live pill shows (null: hidden). */
    Cricket.Match scoreMatch;
    /** The Continue card showing the "hold OK" hint, and its own line to put back. */
    private TextView hintMeta;
    private String hintMetaText;
    String weatherLine;
    List<Trending.Pick> watchNextPicks = new ArrayList<>(), recentPicks = new ArrayList<>(),
            trendPicks = new ArrayList<>(), indiaPicks = new ArrayList<>(),
            watchlistPicks = new ArrayList<>(), rowPicks = new ArrayList<>();
    int tabIdx = TAB_CONTINUE;
    private long pickHour = -1;
    static final ExecutorService background = Work.single("HomeBg");

    // Focus.
    int zone = Z_DOCK, iconIdx = P_CONTROL, dockIdx = 0, gridIdx = 0;  // Up starts on Control Center, then the icon used last
    int menuIdx, menuAnchor = P_CONTROL;
    View menuTile;          // a menu opened on an app or card sits by it (else under its top-bar icon)
    Runnable menuClosed;    // and closing it puts focus back there
    // Back in a menu opened from another menu's row (Control Center → Velora settings → Dock apps) goes up one
    // level: what reopens each menu above, with the row you came from.
    private Runnable menuOpener;
    private final java.util.ArrayDeque<Object[]> menuParents = new java.util.ArrayDeque<>();
    private boolean fromMenuRow;
    int menuGen;
    final List<View> menuItems = new ArrayList<>();
    final List<Runnable> menuActions = new ArrayList<>();
    final List<Boolean> menuKeepsOpen = new ArrayList<>();
    private View focusedView;

    // The ring and the page scroll.
    // Motion, all springs stepped on one frame callback (see doMotion): the page, the channel rows and each card's
    // scale. The ring is fixed to the focused card (it grows with it); a ring gliding on its own spring lagged behind
    // the cards when a row or the page moved. Springs keep their speed when a press changes the target.
    private final RectF ringNow = new RectF(), tmp = new RectF();
    private final int[] rectLocA = new int[2], rectLocB = new int[2];
    private final Spring pageSpring = new Spring(0.34f, 1f, 0, 0.25f);
    private float ringRadius;
    private final Map<View, Spring> scaleSprings = new WeakHashMap<>();
    private boolean motionPosted;
    private long motionNanos, followUntil;

    // Theme & extracted controllers.
    Theme theme;
    Bing bing;
    final WallpaperController wallpaper = new WallpaperController(this);
    final ChannelsController channelsUi = new ChannelsController(this);
    final SettingsMenus settings = new SettingsMenus(this);
    final SystemMenus systemMenus = new SystemMenus(this);
    final FrostedGlass frostedGlass = new FrostedGlass();
    private int ambientBlurGen;
    private ValueAnimator accentAnim;
    private boolean cleanView;
    private int cleanWakeKey;

    // Cached UI state to avoid re-allocating drawables, restarting unchanged animations, or formatting identical clock text.
    private boolean themeStyled, pageWasMoving;
    private final boolean[] iconFocusState = new boolean[3];
    private final Drawable[] iconGlass = new Drawable[3];
    private Drawable scoreGlass;
    private boolean allFocusState, scoreFocusState;
    private int[] tabState = new int[0];
    private int lastWeatherIconRes = -1, lastWeatherIconSize, lastWeatherIconTint;
    private String lastTimeText = "", lastAmPmText = "", lastDateText = "", lastWeatherText;
    private boolean lastClock24h, clockStyled;
    // The accessibility service should be running and isn't (ServiceRepair.stopped): a note at the top says so.
    private TextView serviceNote;
    boolean serviceStopped;
    private boolean rebindTried;
    // For You (title, tabs, picks) can be hidden in Control Center; a large clock, date and weather take its place.
    boolean forYou;
    /** Online at the last network change; null before the first. */
    private Boolean wasOnline;
    private View forYouHead, bigClock;
    private TextView picksHint;
    private TextView bigTime, bigAmPm, bigDate, bigWeather;
    private View bigRule;
    boolean inFront;

    // Rearranging: hold OK on an app, arrows move it, OK places it, Back cancels.
    private static final long HOLD_MS = 550;
    boolean moving, holdFired;
    private String movingPkg;
    private List<AppEntry> beforeMove;
    private final Runnable holdTimer = this::onHold;

    private ConnectivityManager.NetworkCallback netCallback;
    private boolean packageReceiverRegistered, appsDirty;
    private final BroadcastReceiver timeReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { onMinute(); }
    };
    private final BroadcastReceiver packageReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (i == null) return;
            if (Intent.ACTION_PACKAGE_REMOVED.equals(i.getAction())
                    && i.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return;
            String pkg = i.getData() != null ? i.getData().getSchemeSpecificPart() : null;
            AppEntry.evict(pkg);
            if (inFront) reloadApps();
            else appsDirty = true;
        }
    };

    // ---------------------------------------------------------------- setup

    /**
     * The layout is drawn for a screen 960 × 540 dp, which is what 1080p and 4K TVs report at their usual density.
     * Some TVs and boxes report another density (1080p at 240 dpi is 1280 dp wide), which would leave the layout
     * small in a corner or too big. So the density is set from the screen's width: it's always 960 dp across.
     */
    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(TvUi.attachBaseContext(base));
    }

    private boolean isTrustedCliIntent() {
        android.net.Uri ref = getReferrer();
        boolean callerOk = ref == null
                || getPackageName().equals(ref.getHost())
                || "com.android.shell".equals(ref.getHost());
        if (!callerOk) {
            Log.w(TAG, "Ignoring CLI intent from untrusted referrer: " + ref);
            return false;
        }
        if (!AdbClient.isAdbEnabled(this)) {
            Log.w(TAG, "Ignoring CLI intent while ADB debugging is disabled");
            return false;
        }
        return true;
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (getIntent() == null || !getIntent().hasCategory(Intent.CATEGORY_HOME)) {
            Intent home = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .setClassName(this, HomeActivity.class.getName())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            if (getIntent() != null && getIntent().getExtras() != null) {
                home.putExtras(getIntent().getExtras());
                if (!isTrustedCliIntent()) {
                    home.removeExtra("velora_backup");
                    home.removeExtra("velora_restore");
                    home.removeExtra("velora_drop_recent");
                    home.removeExtra("velora_drop_pkg");
                }
            }
            startActivity(home);
            finish();
            return;
        }
        // restore-settings.sh pushed a backup: apply it before anything reads the settings.
        if (Backup.restoreIfPresent(this)) Toast.makeText(this, "Settings restored from the backup", Toast.LENGTH_LONG).show();
        else if (getIntent().getBooleanExtra("velora_backup", false) && isTrustedCliIntent()) Backup.save(this);  // asked before Velora was running
        setContentView(R.layout.activity_home);
        weigh(this::findViewById, R.id.title, 600, R.id.info, 400, R.id.score, 500, R.id.big_weather, 500, R.id.big_time, 400,
                R.id.big_ampm, 500, R.id.big_date, 500, R.id.all_apps_label, 600, R.id.move_hint, 450);
        dp = getResources().getDisplayMetrics().density;
        prefs = getSharedPreferences("home", MODE_PRIVATE);
        frostedGlass.setLevels(dockGlassLevel(), menuGlassLevel());
        pm = getPackageManager();

        root = findViewById(R.id.root);
        backdrop = findViewById(R.id.backdrop);
        lite = liteEffects();
        backdrop.setLite(lite);
        backdrop.setOnAmbientComposed(small -> {
            if (lite || wallpaper.hasConfiguredWallpaper()) { small.recycle(); return; }
            final int gen = ++ambientBlurGen;
            background.execute(() -> {
                Bitmap blurred = FrostedGlass.blurFromSource(small);
                small.recycle();
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed() && gen == ambientBlurGen && !wallpaper.hasConfiguredWallpaper() && !lite) {
                        frostedGlass.setBlurred(blurred);
                    }
                });
            });
        });
        forYouHead = findViewById(R.id.for_you_head);
        bigClock = findViewById(R.id.big_clock);
        bigTime = findViewById(R.id.big_time);
        bigDate = findViewById(R.id.big_date);
        bigAmPm = findViewById(R.id.big_ampm);
        bigRule = findViewById(R.id.big_rule);
        bigWeather = findViewById(R.id.big_weather);
        forYou = prefs.getBoolean("for_you", true);
        getWindow().setBackgroundDrawable(null);   // the backdrop covers the screen: don't paint it black first
        page = findViewById(R.id.page);
        dockBand = findViewById(R.id.dock_band);
        // Rows rebuilt or a new size: what's cut off may have changed without the page moving.
        findViewById(R.id.page).addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if ((b - t) != (ob - ot)) fadeCutOff();
        });
        dock = findViewById(R.id.dock);
        grid = findViewById(R.id.grid);
        menu = findViewById(R.id.menu);
        menuScroll = findViewById(R.id.menu_scroll);
        channelsBox = findViewById(R.id.channels);
        title = findViewById(R.id.title);
        info = findViewById(R.id.info);
        credit = findViewById(R.id.credit);
        allAppsLabel = findViewById(R.id.all_apps_label);
        moveHint = findViewById(R.id.move_hint);
        picksRow = findViewById(R.id.picks);
        picksHint = findViewById(R.id.picks_hint);
        ring = findViewById(R.id.ring);
        for (View v : new View[]{page, forYouHead, picksRow, dockBand, dock, channelsBox, grid, menu, menuScroll}) {
            if (v != null) v.forceHasOverlappingRendering(false);
        }
        tabs = new TextView[]{findViewById(R.id.tab_recent), findViewById(R.id.tab_india), findViewById(R.id.tab_trending), findViewById(R.id.tab_watchlist)};
        activeRef = new java.lang.ref.WeakReference<>(this);
        icons = new ImageView[]{findViewById(R.id.icon_search), findViewById(R.id.icon_cc), findViewById(R.id.icon_bell)};
        Updates.setListener(systemMenus::onUpdates);
        systemMenus.onUpdates();
        Work.io().execute(() -> SelfUpdate.cleanup(this));
        picksRow.setOnFrame(this::snapRing);

        // Banners are prepared at the size of the largest focused tile: an All apps tile at 110%, or the dock's
        // largest (five apps) at 114%.
        AppEntry.setBannerSize(px(Math.max(GRID_TILE_W * 1.10f, DOCK_MAX_W * 1.14f)), px(Math.max(GRID_TILE_H * 1.10f, DOCK_MAX_W * 9 / 16f * 1.14f)));
        AppEntry.customDir = new File(getExternalFilesDir(null), "tiles");
        trending = new Trending(this);
        weather = new Weather(this);
        bing = new Bing(this, background);
        cricket = new Cricket(this);
        football = new Football(this);
        score = findViewById(R.id.score);
        weatherLine = weather.cached();
        theme = Theme.dark();

        IntentFilter pkgFilter = new IntentFilter(Intent.ACTION_PACKAGE_ADDED);
        pkgFilter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        pkgFilter.addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED);
        pkgFilter.addAction(Intent.ACTION_PACKAGE_CHANGED);
        pkgFilter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        pkgFilter.addDataScheme("package");
        register(packageReceiver, pkgFilter);
        packageReceiverRegistered = true;

        loadApps();
        loadPicks();
        buildAppViews();
        buildPicksRow(0);
        applyTheme();
        applyForYou();
        dockIdx = Math.min(prefs.getInt("last_dock_col", 0), Math.max(0, dockCount - 1));
        root.post(() -> {
            focusDock(dockIdx);
            String open = getIntent().getStringExtra(RemoteKeys.EXTRA_OPEN);
            if (RemoteKeys.RECENTS.equals(open)) settings.openRecents();
        });
    }

    int px(float v) { return Math.round(v * dp); }

    // ---------------------------------------------------------------- theme

    /** Colours for the dark 10-foot TV look. */
    static final class Theme {
        int bgTop, bgBottom, text, text2, text2Wall, iconBg, iconStroke, iconFocusBg, iconFocusFg, band, bandStroke,
                scrimTop, scrimMid, scrimBottom, menuBg, menuStroke, menuFocusBg, menuFocusText, tileBg;
        float ambientAlpha;

        static Theme dark() {
            Theme t = new Theme();
            t.bgTop = 0xFF121419; t.bgBottom = 0xFF08090C; t.text = 0xFFF5F5F7; t.text2 = 0xFFA1A1A6;
            t.text2Wall = 0xCCF5F5F7;
            t.iconBg = 0x1AFFFFFF; t.iconStroke = 0x1FFFFFFF; t.iconFocusBg = 0xFFF5F5F7; t.iconFocusFg = 0xFF111113;
            t.band = 0x12FFFFFF; t.bandStroke = 0x1FFFFFFF;
            t.scrimTop = 0x4508090C; t.scrimMid = 0x1008090C; t.scrimBottom = 0x9E08090C;
            t.menuBg = 0xFF1C1C1F; t.menuStroke = 0x2EFFFFFF; t.menuFocusBg = 0xFFF5F5F7; t.menuFocusText = 0xFF111113;
            t.tileBg = 0xFF232326; t.ambientAlpha = 0.30f;
            return t;
        }
    }

    void applyTheme() {
        theme = Theme.dark();
        themeStyled = false;
        Arrays.fill(iconGlass, null);
        scoreGlass = null;
        backdrop.setTheme(theme.bgTop, theme.bgBottom, theme.scrimTop, theme.scrimMid, theme.scrimBottom, theme.ambientAlpha);
        backdrop.setScrimStops(wallpaper.scrim(wallpaperDim()), WallpaperController.SCRIM_POS);
        title.setTextColor(theme.text);
        bigTime.setTextColor(theme.text);
        bigTime.setShadowLayer(px(8), 0, px(2), 0xB8000000);
        bigAmPm.setTextColor(theme.text);
        bigAmPm.setShadowLayer(px(6), 0, px(1.5f), 0xB8000000);
        bigDate.setTextColor(theme.text);
        bigDate.setShadowLayer(px(6), 0, px(1.5f), 0xB8000000);
        bigWeather.setTextColor(theme.text2Wall);
        bigWeather.setShadowLayer(px(5), 0, px(1), 0xB8000000);
        bigWeather.setCompoundDrawableTintList(ColorStateList.valueOf(theme.text2Wall));
        bigRule.setBackgroundColor(0x55FFFFFF);
        allAppsLabel.setTextColor(theme.text);
        allAppsLabel.setShadowLayer(px(6), 0, px(1.5f), 0xB8000000);
        picksHint.setTextColor(theme.text2Wall);
        picksHint.setShadowLayer(px(5), 0, px(1), 0xB8000000);
        credit.setTextColor(0x99F5F5F7);
        credit.setShadowLayer(px(4), 0, px(1), 0x99000000);
        dockBand.setBackground(glassSurface(dockBand, dockRadiusDp(), false));
        moveHint.setTextColor(theme.text);
        moveHint.setBackground(glassSurface(moveHint, 14, true));
        ring.setDay(false);
        rowViews.clear();  // cards of the tabs not showing were drawn in the old look: build them again when visited
        for (int i = 0; i < picksRow.getChildCount(); i++) stylePickText(picksRow.getChildAt(i));
        channelsUi.style();
        // Card backgrounds and match cards are drawn in the theme's colours: redraw the rows.
        if (cricket != null && zone != Z_CHAN && !chanRows.isEmpty()) {
            channelsUi.signature = "";
            channelsUi.show(appChannels);
        }
        for (View t : dockTiles) t.setBackground(rounded(theme.tileBg, 0, 11));
        for (View t : gridTiles) t.setBackground(rounded(theme.tileBg, 0, 11));
        styleTop();
        updateInfo();
    }

    int wallpaperDim() {
        return Math.max(0, Math.min(WALLPAPER_DIM_LABELS.length - 1, prefs.getInt(PREF_WALLPAPER_DIM, 1)));
    }

    int dockGlassLevel() {
        return Math.max(0, Math.min(FrostedGlass.DOCK_LABELS.length - 1, prefs.getInt(PREF_DOCK_GLASS, 2)));
    }

    int menuGlassLevel() {
        return Math.max(0, Math.min(FrostedGlass.MENU_LABELS.length - 1, prefs.getInt(PREF_MENU_GLASS, 1)));
    }

    int dockWidthPreset() {
        return Math.max(0, Math.min(DOCK_WIDTH_LABELS.length - 1, prefs.getInt(PREF_DOCK_WIDTH, 1)));
    }

    float dockRadiusDp() {
        return dockWidthPreset() == 0 ? 24f : 25f;
    }

    Drawable glassSurface(View host, float radiusDp, boolean isMenu) {
        if (lite) return rounded(isMenu ? theme.menuBg : theme.band, isMenu ? theme.menuStroke : theme.bandStroke, radiusDp);
        return frostedGlass.surface(host, px(radiusDp), null, isMenu, false, dp);
    }

    Drawable glassSurface(View host, float[] radiiPx, boolean isMenu) {
        if (lite) {
            GradientDrawable g = rounded(isMenu ? theme.menuBg : theme.band, isMenu ? theme.menuStroke : theme.bandStroke, 0);
            g.setCornerRadii(radiiPx);
            return g;
        }
        return frostedGlass.surface(host, 0, radiiPx, isMenu, false, dp);
    }

    GradientDrawable rounded(int fill, int stroke, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(px(radiusDp));
        g.setColor(fill);
        if (stroke != 0) g.setStroke(px(1), stroke);
        return g;
    }

    /** Icon buttons and tabs: their look depends on the theme and on whether they have focus. */
    private void styleTop() {
        boolean themeDirty = !themeStyled;
        if (tabState.length != tabs.length) {
            tabState = new int[tabs.length];
            Arrays.fill(tabState, -1);
        }
        for (int i = 0; i < icons.length; i++) {
            boolean f = zone == Z_TOP && iconIdx == i;
            if (!themeDirty && iconFocusState[i] == f && icons[i].getBackground() != null) continue;
            if (f) {
                GradientDrawable c = icons[i].getBackground() instanceof GradientDrawable
                        ? (GradientDrawable) icons[i].getBackground() : new GradientDrawable();
                c.setShape(GradientDrawable.OVAL);
                c.setColor(theme.iconFocusBg);
                c.setStroke(0, 0);
                if (icons[i].getBackground() != c) icons[i].setBackground(c);
            } else {
                if (iconGlass[i] == null) iconGlass[i] = glassSurface(icons[i], 19f, true); // matches Menu glass
                if (icons[i].getBackground() != iconGlass[i]) icons[i].setBackground(iconGlass[i]);
            }
            icons[i].setImageTintList(ColorStateList.valueOf(f ? theme.iconFocusFg : theme.text));
            float target = f ? 1.08f : 1f;
            if (themeDirty && !f) {
                icons[i].setScaleX(1f);
                icons[i].setScaleY(1f);
            } else {
                icons[i].animate().scaleX(target).scaleY(target).setDuration(lite ? 0 : 150).start();
            }
            iconFocusState[i] = f;
        }
        if (allTile != null) {
            boolean f = zone == Z_ALL;
            if (themeDirty || allFocusState != f || allTile.getBackground() == null) {
                GradientDrawable c = allTile.getBackground() instanceof GradientDrawable
                        ? (GradientDrawable) allTile.getBackground() : new GradientDrawable();
                c.setShape(GradientDrawable.OVAL);
                c.setColor(f ? theme.iconFocusBg : theme.iconBg);
                c.setStroke(f ? 0 : px(1), f ? 0 : theme.iconStroke);
                if (allTile.getBackground() != c) allTile.setBackground(c);
                ((ImageView) allTile).setImageTintList(ColorStateList.valueOf(f ? theme.iconFocusFg : theme.text));
                float target = f ? 1.12f : 1f;
                if (themeDirty && !f) {
                    allTile.setScaleX(1f);
                    allTile.setScaleY(1f);
                } else {
                    allTile.animate().scaleX(target).scaleY(target).setDuration(lite ? 0 : 150).start();
                }
                allFocusState = f;
            }
        }
        for (int i = 0; i < tabs.length; i++) {
            boolean selected = i == tabIdx, f = zone == Z_TABS && selected;
            int vis = picksFor(i).isEmpty() ? View.GONE : View.VISIBLE;
            int state = (vis == View.VISIBLE ? 4 : 0) | (selected ? 2 : 0) | (f ? 1 : 0);
            if (!themeDirty && tabState[i] == state) continue;
            tabState[i] = state;
            if (tabs[i].getVisibility() != vis) tabs[i].setVisibility(vis);
            tabs[i].setTextColor(f ? theme.iconFocusFg : selected ? theme.text : theme.text2Wall);
            tabs[i].setShadowLayer(f ? 0 : px(6), 0, f ? 0 : px(1.5f), f ? 0 : 0xB8000000);
            Typeface tf = outfit(selected ? 600 : 400);
            if (tabs[i].getTypeface() != tf) tabs[i].setTypeface(tf);
            tabs[i].setBackground(f ? rounded(theme.iconFocusBg, 0, 15) : null);
        }
        int creditVis = !forYou || tabIdx == TAB_CONTINUE || tabIdx == TAB_WATCHLIST || rowPicks.isEmpty() ? View.GONE : View.VISIBLE;
        if (credit.getVisibility() != creditVis) credit.setVisibility(creditVis);
        styleScore();
        themeStyled = true;
        updateZoneEmphasis();
        if (zone != Z_PICKS && zone != Z_MENU) { root.removeCallbacks(continueHint); clearContinueHint(); }
    }

    /** The live pill: a rounded pill like the icons beside it, filled in when focused. */
    private void styleScore() {
        if (score == null) return;
        boolean themeDirty = !themeStyled;
        boolean f = zone == Z_TOP && iconIdx == P_SCORE;
        if (!themeDirty && scoreFocusState == f && score.getBackground() != null) return;
        if (f) {
            if (score.getBackground() instanceof GradientDrawable) {
                GradientDrawable c = (GradientDrawable) score.getBackground();
                c.setCornerRadius(px(18));
                c.setColor(theme.iconFocusBg);
                c.setStroke(0, 0);
            } else {
                score.setBackground(rounded(theme.iconFocusBg, 0, 18));
            }
        } else {
            if (scoreGlass == null) scoreGlass = glassSurface(score, 18f, true); // matches Menu glass
            if (score.getBackground() != scoreGlass) score.setBackground(scoreGlass);
        }
        score.setTextColor(f ? theme.iconFocusFg : theme.text);
        score.setShadowLayer(f ? 0 : px(4), 0, f ? 0 : px(1), f ? 0 : 0x99000000);
        float target = f ? 1.05f : 1f;
        if (themeDirty && !f) {
            score.setScaleX(1f);
            score.setScaleY(1f);
        } else {
            score.animate().scaleX(target).scaleY(target).setDuration(lite ? 0 : 150).start();
        }
        scoreFocusState = f;
    }

    /**
     * Which band has focus, at a glance: the picks dim a little while focus is on the dock (and the dock while it's
     * on the picks), so the large card never competes with the focused app.
     */
    private void updateZoneEmphasis() {
        if (picksRow == null || dockBand == null) return;
        float picks = zone == Z_DOCK || zone == Z_ALL ? 0.80f : 1f;
        float dockA = zone == Z_PICKS || zone == Z_TABS ? 0.86f : 1f;
        long d = lite ? 0 : 200;
        if (Math.abs(picksRow.getAlpha() - picks) > 0.01f) picksRow.animate().alpha(picks).setDuration(d).start();
        if (Math.abs(dockBand.getAlpha() - dockA) > 0.01f) dockBand.animate().alpha(dockA).setDuration(d).start();
    }

    /**
     * The weather, time and date always sit top left (the small line under the icons isn't used). For You shown: its
     * tabs and picks follow below them; hidden: just the clock, 1.6 times the size, with the dock below.
     */
    void applyForYou() {
        forYouHead.setVisibility(forYou ? View.VISIBLE : View.GONE);
        info.setVisibility(View.GONE);
        float k = forYou ? 1f : 1.6f;
        bigWeather.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12 * k);
        weatherIcon();
        bigTime.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 42 * k);
        bigAmPm.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15 * k);
        bigDate.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14 * k);
        ViewGroup.MarginLayoutParams am = (ViewGroup.MarginLayoutParams) bigAmPm.getLayoutParams();
        am.bottomMargin = px(5 * k);
        ViewGroup.MarginLayoutParams rule = (ViewGroup.MarginLayoutParams) bigRule.getLayoutParams();
        rule.height = px(28 * k);
        rule.setMarginStart(px(16 * k));
        rule.setMarginEnd(px(16 * k));
        ((ViewGroup.MarginLayoutParams) bigClock.getLayoutParams()).topMargin = px(forYou ? 26 : 34);
        bigClock.requestLayout();
        styleTop();
    }

    /** The weather line's icon, sized to its capitals and drawn in its colour (the text's tint). */
    private void weatherIcon() {
        int res = Weather.icon(weatherLine, weather.isDay());  // the sun's, not the look's
        int size = Math.round(bigWeather.getTextSize() * 1.15f);
        int tint = bigWeather.getCurrentTextColor();
        if (res == lastWeatherIconRes && size == lastWeatherIconSize && tint == lastWeatherIconTint) return;
        lastWeatherIconRes = res;
        lastWeatherIconSize = size;
        lastWeatherIconTint = tint;
        android.graphics.drawable.Drawable d = res == 0 ? null : getDrawable(res);
        if (d != null) d.setBounds(0, 0, size, size);
        bigWeather.setCompoundDrawablesRelative(d, null, null, null);
        bigWeather.setCompoundDrawablePadding(Math.round(bigWeather.getTextSize() * 0.45f));
        bigWeather.setCompoundDrawableTintList(ColorStateList.valueOf(tint));
    }

    /** "1:05 PM · Wed 21 Oct · 27° Showers", the time a little stronger. */
    void updateInfo() {
        Calendar now = Calendar.getInstance();
        boolean h24 = DateFormat.is24HourFormat(this);
        if (info.getVisibility() == View.VISIBLE) {
            String time = DateFormat.format(h24 ? "HH:mm" : "h:mm a", now).toString();
            SpannableStringBuilder b = new SpannableStringBuilder(time);
            b.setSpan(new ForegroundColorSpan(theme.text), 0, time.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            b.setSpan(new StyleSpan(Typeface.BOLD), 0, time.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            b.append("  ·  ").append(DateFormat.format("EEE d MMM", now));
            if (weatherLine != null) b.append("  ·  ").append(weatherLine);
            info.setTextColor(theme.text2);
            info.setText(b);
        }
        String tStr = DateFormat.format(h24 ? "HH:mm" : "h:mm", now).toString();
        if (!tStr.equals(lastTimeText)) {
            lastTimeText = tStr;
            bigTime.setText(tStr);
        }
        if (lastClock24h != h24 || !clockStyled) {
            lastClock24h = h24;
            clockStyled = true;
            bigAmPm.setVisibility(h24 ? View.GONE : View.VISIBLE);
        }
        String amStr = h24 ? "" : DateFormat.format("a", now).toString();
        if (!amStr.equals(lastAmPmText)) {
            lastAmPmText = amStr;
            bigAmPm.setText(amStr);
        }
        String dStr = DateFormat.format("EEEE  d MMMM", now).toString();
        if (!dStr.equals(lastDateText)) {
            lastDateText = dStr;
            bigDate.setText(dStr);
        }
        String wStr = weatherLine == null ? "" : weatherLine;
        if (!wStr.equals(lastWeatherText)) {
            lastWeatherText = wStr;
            bigWeather.setText(wStr);
        }
        int wVis = weatherLine == null ? View.GONE : View.VISIBLE;
        if (bigWeather.getVisibility() != wVis) bigWeather.setVisibility(wVis);
        weatherIcon();
        updateScore();
        refreshHeroMeta();
    }

    /**
     * "● LIVE  IND 245/4 (42.3) v AUS" or "● LIVE  67'  ·  ARS 2–1 CHE", or today's next match, or today's result;
     * hidden when there's none. A live match wins, cricket before football.
     */
    void updateScore() {
        List<Cricket.Match> c = settings.cricketShown(), f = settings.footballShown();
        Cricket.Match m = !c.isEmpty() && c.get(0).live ? c.get(0) : !f.isEmpty() && f.get(0).live ? f.get(0)
                : !c.isEmpty() ? c.get(0) : !f.isEmpty() ? f.get(0) : null;
        if (m == null) {
            scoreMatch = null;
            score.setVisibility(View.GONE);
            if (zone == Z_TOP && iconIdx == P_SCORE) focusTop(P_CONTROL);
            return;
        }
        scoreMatch = m;
        SpannableStringBuilder b = new SpannableStringBuilder();
        if (m.football) {
            // League first, like cricket's match type: "● LIVE  Serie A · 52' · SAS 2–4 LAZ".
            String result = m.short1 + " " + m.s1 + "–" + m.s2 + " " + m.short2;
            if (m.live) {
                b.append("● LIVE  ");
                b.setSpan(new ForegroundColorSpan(0xFFFF453A), 0, 6, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                b.append(m.league).append("  ·  ").append(m.status).append("  ·  ").append(result);
            } else if (!m.ended) {
                b.append(m.league).append("  ·  ").append(m.short1).append(" v ").append(m.short2)
                        .append(m.start == null ? "" : "  ·  " + m.start);
            } else {
                b.append(m.league).append("  ·  ").append(result).append("  ·  ").append(m.status);
            }
        } else if (m.paused) {
            // "Test · AUS 329 v RSA · Day 1: Stumps": the scores, and why nobody's playing (before the " - " detail).
            String why = m.status.contains(" - ") ? m.status.substring(0, m.status.indexOf(" - ")) : m.status;
            if (!m.kind.isEmpty()) b.append(m.kind).append("  ·  ");
            b.append(m.t1).append(m.s1.isEmpty() ? "" : " " + m.s1).append("  v  ").append(m.t2).append(m.s2.isEmpty() ? "" : " " + m.s2)
                    .append("  ·  ").append(why);
        } else if (m.live) {
            b.append("● LIVE  ");
            b.setSpan(new ForegroundColorSpan(0xFFFF453A), 0, 6, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (!m.kind.isEmpty()) b.append(m.kind).append("  ·  ");
            b.append(m.t1).append(m.s1.isEmpty() ? "" : " " + m.s1).append("  v  ").append(m.t2).append(m.s2.isEmpty() ? "" : " " + m.s2);
        } else if (!m.ended) {
            b.append(m.t1).append(" v ").append(m.t2).append(m.start == null ? "" : "  ·  " + m.start).append(m.kind.isEmpty() ? "" : "  ·  " + m.kind);
        } else {
            b.append(m.t1).append(" v ").append(m.t2).append("  ·  ").append(m.status);
        }
        score.setText(b);
        score.setVisibility(View.VISIBLE);
        score.setContentDescription(m.name + ". " + m.status + ". OK to watch");
        styleScore();
    }

    /**
     * The live pill (and a cricket card): watch the match. SportzX when it's installed (opening its task brings back
     * the stream if it's still playing there, else its Events page with the live matches on top); otherwise the
     * match card's own link or app, as before.
     */
    void openScorecard(Cricket.Match m) {
        if (m != null) ScorecardActivity.open(this, m);
    }

    private void openMatch(Cricket.Match m) {
        if (m == null) return;
        if (m.ended || (m.football && m.watchUri == null)) {
            openScorecard(m);
            return;
        }
        if (!m.football) {
            Intent szx = pm.getLeanbackLaunchIntentForPackage(SPORTZX);
            if (szx == null) szx = pm.getLaunchIntentForPackage(SPORTZX);
            if (szx != null) {
                startFromTile(szx);
                return;
            }
        }
        Trending.Pick p = new Trending.Pick();
        p.kind = m.football ? "football" : "cricket";
        p.extra = m;
        p.title = m.name;
        p.pkg = m.watchPkg;
        p.intentUri = m.watchUri;
        openPick(p);
    }

    private void onMatches(List<Cricket.Match> list) {
        matches = list;
        SportsAlerts.onExternalMatches(list);
        updateScore();
        channelsUi.show(appChannels);  // while you're moving through the rows it waits for the remote to go still
    }

    void onFootball(List<Cricket.Match> list) {
        footballMatches = list;
        SportsAlerts.onExternalMatches(list);
        updateScore();
        channelsUi.show(appChannels);  // while you're moving through the rows it waits for the remote to go still
    }

    private void onMinute() {
        updateInfo();
        refreshOnline();
        // New picks on the hour, but never while you're looking through them.
        if (Trending.localHour() != pickHour && zone != Z_PICKS && zone != Z_TABS && tabIdx == TAB_TRENDING) buildPicksRow(0);
    }

    /**
     * Effects: "auto" (the default) is Lite on a TV with under 1.6 GB of memory, where the glow and gliding motion
     * cost frames, and Full elsewhere. An idea from Aerial (aerial-tv, MIT), which does the same on low-memory TVs.
     */
    private boolean liteEffects() {
        String e = prefs.getString("effects", "auto");
        if (!e.equals("auto")) return e.equals("lite");
        ActivityManager am = getSystemService(ActivityManager.class);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        return am.isLowRamDevice() || mi.totalMem < 1600L * 1024 * 1024;
    }

    /** How All apps is arranged (Velora settings → All apps order). The dock always keeps your order. */
    static final String[] APPS_ORDER = {"Your order", "Recently opened", "A to Z"};
    static final int ORDER_YOURS = 0, ORDER_RECENT = 1, ORDER_AZ = 2;
    /** RecentApps as of the last loadApps, so coming home re-sorts only when something new was opened. */
    private String recentSig = "";

    private void onWeather(String line) {
        weatherLine = line;
        updateInfo();
    }

    // ---------------------------------------------------------------- apps

    private void loadApps() {
        Intent q = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
        List<AppEntry> all = new ArrayList<>();
        Set<String> seen = new HashSet<>(), hidden = hiddenApps();
        List<ResolveInfo> leanback = pm.queryIntentActivities(q, 0);
        // Most packages only expose one Leanback activity: only resolve the canonical one via IPC when ambiguous.
        Map<String, Integer> leanbackCounts = new java.util.HashMap<>(leanback.size() * 2);
        for (ResolveInfo ri : leanback) {
            String p = ri.activityInfo.packageName;
            leanbackCounts.put(p, leanbackCounts.getOrDefault(p, 0) + 1);
        }
        String selfPkg = getPackageName();
        SharedPreferences.Editor labelEd = null;
        for (ResolveInfo ri : leanback) {
            String p = ri.activityInfo.packageName;
            if (p.equals(selfPkg) || hidden.contains(p)) continue;
            if (leanbackCounts.getOrDefault(p, 0) > 1) {
                Intent main = pm.getLeanbackLaunchIntentForPackage(p);
                if (main != null && main.getComponent() != null
                        && !main.getComponent().getClassName().equals(ri.activityInfo.name)) continue;
            }
            if (!seen.add(p)) continue;
            String custom = settings.customName(p);
            all.add(new AppEntry(ri.activityInfo, custom != null ? custom : cachedLabel(ri, labelEd == null ? (labelEd = prefs.edit()) : labelEd), true, custom != null));
        }
        // Phone apps with no TV entry (Chrome, MacroDroid, Speedtest… sideloaded): their tile is made from the icon.
        // Velora settings → Phone apps hides them, for TVs that list system screens this way. Idea from @dossantosee.
        if (prefs.getBoolean("phone_apps", true)) {
            Intent phone = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            for (ResolveInfo ri : pm.queryIntentActivities(phone, 0)) {
                String p = ri.activityInfo.packageName;
                if (p.equals(selfPkg) || hidden.contains(p) || !seen.add(p)) continue;
                String custom = settings.customName(p);
                all.add(new AppEntry(ri.activityInfo, custom != null ? custom : cachedLabel(ri, labelEd == null ? (labelEd = prefs.edit()) : labelEd), false, custom != null));
            }
        }
        if (!hidden.contains(AppEntry.LIVE_TV)) {
            all.add(AppEntry.liveTv(this, settings.customName(AppEntry.LIVE_TV)));
        }
        if (labelEd != null) labelEd.apply();
        // Your arrangement (hold OK on an app to move it), else dock.xml; the dock fills up to its size.
        int dockSize = dockSize();
        List<String> dockPkgs = new ArrayList<>();
        String savedDock = prefs.getString("order_dock", null);
        if (savedDock != null) Collections.addAll(dockPkgs, savedDock.split(","));
        Set<String> dockPkgSet = new HashSet<>(dockPkgs);
        for (String d : getResources().getStringArray(R.array.dock_packages)) if (dockPkgSet.add(d)) dockPkgs.add(d);
        Map<String, AppEntry> byPkg = new java.util.HashMap<>(all.size() * 2);
        for (AppEntry a : all) byPkg.put(a.pkg, a);
        List<AppEntry> docked = new ArrayList<>(dockSize);
        Set<String> dockedSet = new HashSet<>(dockSize * 2);
        for (String p : dockPkgs) {
            if (docked.size() >= dockSize) break;
            AppEntry a = byPkg.get(p);
            if (a != null && dockedSet.add(p)) docked.add(a);
        }
        if (!dockedSet.isEmpty()) {
            all.removeIf(a -> dockedSet.contains(a.pkg));
        }
        String savedAppsRaw = prefs.getString("order_apps", "");
        if (!savedAppsRaw.isEmpty()) {
            String[] savedArr = savedAppsRaw.split(",");
            Map<String, Integer> savedRank = new java.util.HashMap<>(savedArr.length * 2);
            for (int i = 0; i < savedArr.length; i++) savedRank.putIfAbsent(savedArr[i], i);
            all.sort((a, b) -> {
                // Apps placed by you keep their spot; new ones go to the end, A–Z.
                Integer ia = savedRank.get(a.pkg), ib = savedRank.get(b.pkg);
                int ra = ia != null ? ia : Integer.MAX_VALUE, rb = ib != null ? ib : Integer.MAX_VALUE;
                return ra != rb ? Integer.compare(ra, rb) : a.label.compareToIgnoreCase(b.label);
            });
        } else {
            all.sort((a, b) -> a.label.compareToIgnoreCase(b.label));
        }
        while (docked.size() < dockSize && !all.isEmpty()) docked.add(all.remove(0));
        int order = appsOrder();
        List<String> recent = RecentApps.all(this);
        recentSig = String.join(",", recent);
        if (order == ORDER_RECENT && !recent.isEmpty()) {
            // Apps you opened through Velora, newest first; the ones you haven't opened yet follow, A–Z.
            Map<String, Integer> recentRank = new java.util.HashMap<>(recent.size() * 2);
            for (int i = 0; i < recent.size(); i++) recentRank.putIfAbsent(recent.get(i), i);
            all.sort((a, b) -> {
                Integer ia = recentRank.get(a.pkg), ib = recentRank.get(b.pkg);
                int ra = ia != null ? ia : Integer.MAX_VALUE, rb = ib != null ? ib : Integer.MAX_VALUE;
                return ra != rb ? Integer.compare(ra, rb) : a.label.compareToIgnoreCase(b.label);
            });
        } else if (order == ORDER_AZ || (order == ORDER_RECENT && recent.isEmpty())) {
            all.sort((a, b) -> a.label.compareToIgnoreCase(b.label));
        }
        apps.clear();
        apps.addAll(docked);
        apps.addAll(all);
        dockCount = docked.size();
        Log.i(TAG, "apps=" + apps.size() + " dock=" + dockCount);
    }

    private String cachedLabel(ResolveInfo ri, SharedPreferences.Editor batch) {
        String p = ri.activityInfo.packageName;
        long stamp = ri.activityInfo.applicationInfo != null && ri.activityInfo.applicationInfo.sourceDir != null
                ? new File(ri.activityInfo.applicationInfo.sourceDir).lastModified() : 0;
        String key = "lbl_" + p + "_" + stamp;
        String saved = prefs.getString(key, null);
        if (saved != null) {
            if (prefs.getString("lbl_" + p, null) == null) batch.putString("lbl_" + p, saved);
            return saved;
        }
        String loaded = String.valueOf(ri.loadLabel(pm)).trim();
        batch.putString(key, loaded).putString("lbl_" + p, loaded);
        return loaded;
    }

    int appsOrder() {
        int n = prefs.getInt("apps_order", ORDER_YOURS);
        return n < 0 || n >= APPS_ORDER.length ? ORDER_YOURS : n;
    }

    private int dockSize() {
        int n = prefs.getInt("dock_size", 7);
        return n < DOCK_SIZES[0] || n > DOCK_SIZES[DOCK_SIZES.length - 1] ? 7 : n;
    }

    void reloadApps() {
        endMove(false);
        loadApps();
        buildAppViews();
        if (zone == Z_DOCK) {
            if (dockCount > 0) focusDock(Math.min(dockIdx, dockCount - 1));
        } else if (zone == Z_ALL) {
            if (allTile != null) focusAllTile();
            else if (dockCount > 0) focusDock(dockCount - 1);
        } else if (zone == Z_GRID) {
            if (gridTiles.isEmpty()) {
                if (dockCount > 0) focusDock(Math.min(dockIdx, dockCount - 1));
            } else {
                focusGrid(Math.min(gridIdx, gridTiles.size() - 1));
            }
        }
    }

    /** One app tile: its banner (or icon) on a rounded card. */
    private View appTile(AppEntry app, float wDp, float hDp, boolean loadNow) {
        FrameLayout card = new FrameLayout(this);
        card.setBackground(rounded(theme.tileBg, 0, 11));
        final float r = px(11);
        card.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), r); }
        });
        card.setClipToOutline(true);
        ImageView img = new ImageView(this);
        img.setTag("appImg");
        card.addView(img, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        card.setTag(app);
        if (loadNow) bindAppTile(card, app, hDp);
        card.setContentDescription(app.label);
        card.setLayoutParams(new LinearLayout.LayoutParams(px(wDp), px(hDp)));
        return card;
    }

    private void bindAppTile(View card, AppEntry app, float hDp) {
        ImageView img = card.findViewWithTag("appImg");
        if (img == null || img.getDrawable() != null) return;
        Drawable banner = app.banner(pm);
        if (banner != null) {
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            img.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            img.setImageDrawable(banner);
        } else {
            img.setScaleType(ImageView.ScaleType.FIT_CENTER);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(px(hDp * 0.6f), px(hDp * 0.6f));
            lp.gravity = android.view.Gravity.CENTER;
            img.setLayoutParams(lp);
            img.setImageDrawable(app.icon(pm));
        }
    }

    private void ensureGridBannersLoaded() {
        for (int i = 0; i < gridTiles.size(); i++) {
            View t = gridTiles.get(i);
            Object tag = t.getTag();
            if (tag instanceof AppEntry) bindAppTile(t, (AppEntry) tag, GRID_TILE_H);
        }
    }

    /** After the dock: a round button like the icons at the top, a little larger. Its look is set in styleTop. */
    private View allAppsButton() {
        ImageView b = new ImageView(this);
        b.setImageResource(R.drawable.ic_apps);
        b.setScaleType(ImageView.ScaleType.CENTER);
        b.setContentDescription("All apps");
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(px(ALL_BUTTON), px(ALL_BUTTON));
        lp.gravity = android.view.Gravity.CENTER_VERTICAL;
        b.setLayoutParams(lp);
        return b;
    }

    void buildAppViews() {
        dock.removeAllViews();
        dockTiles.clear();
        // Size tiles & dock capsule concentrically for Compact (88dp), Aligned (40dp), or Wide (20dp) margins.
        boolean more = apps.size() > dockCount;
        int n = dockSize();
        int preset = dockWidthPreset();
        int marginDp = preset == 0 ? 88 : preset == 2 ? 20 : 40;
        int padHDp = preset == 0 ? 14 : 16;
        int padVDp = preset == 0 ? 13 : 14;
        int gapDp = preset == 0 ? 12 : 14;
        float radiusDp = dockRadiusDp();
        float screenDp = getResources().getDisplayMetrics().widthPixels / dp;
        float inner = screenDp - marginDp * 2f - padHDp * 2f;
        float w = Math.min(DOCK_MAX_W, (inner - (more ? n * gapDp + ALL_BUTTON : (n - 1) * gapDp)) / n);
        float h = w * 9f / 16f;
        int bandHDp = Math.round(Math.max(h, ALL_BUTTON) + padVDp * 2f);
        int topMarginDp = DOCK_BOTTOM_DP - bandHDp;
        FrameLayout.LayoutParams dlp = (FrameLayout.LayoutParams) dockBand.getLayoutParams();
        dlp.leftMargin = px(marginDp);
        dlp.rightMargin = px(marginDp);
        dlp.height = px(bandHDp);
        dlp.topMargin = px(topMarginDp);
        dockBand.setLayoutParams(dlp);
        if (theme != null) dockBand.setBackground(glassSurface(dockBand, radiusDp, false));
        for (int i = 0; i < dockCount; i++) {
            View t = appTile(apps.get(i), w, h, true);
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) t.getLayoutParams();
            if (i > 0) lp.leftMargin = px(gapDp);
            dock.addView(t, lp);
            dockTiles.add(t);
        }
        allTile = more ? allAppsButton() : null;
        if (allTile != null) {
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) allTile.getLayoutParams();
            lp.leftMargin = px(gapDp);
            dock.addView(allTile, lp);
        }
        grid.removeAllViews();
        gridTiles.clear();
        boolean loadGridNow = zone == Z_GRID || moving;
        LinearLayout row = null;
        for (int i = dockCount; i < apps.size(); i++) {
            int g = i - dockCount;
            if (g % GRID_COLS == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setClipChildren(false);
                row.forceHasOverlappingRendering(false);
                LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (g > 0) rl.topMargin = px(GRID_GAP_Y);
                grid.addView(row, rl);
            }
            View t = appTile(apps.get(i), GRID_TILE_W, GRID_TILE_H, loadGridNow);
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) t.getLayoutParams();
            if (g % GRID_COLS > 0) lp.leftMargin = px(GRID_GAP_X);
            row.addView(t, lp);
            gridTiles.add(t);
        }
        allAppsLabel.setVisibility(gridTiles.isEmpty() ? View.GONE : View.VISIBLE);
        layoutPage();
        if (theme != null) styleTop();
        focusedView = null;
    }

    /** Where All apps starts: after the channel rows. */
    private int gridTopDp() { return CHAN_TOP + chanRows.size() * CHAN_ROW_H + 18 + 40; }

    /**
     * Places All apps under the channel rows and gives the page its full height (it is taller than the screen;
     * without this the parent caps it at the screen and everything below is clipped away).
     */
    void layoutPage() {
        int gridTop = gridTopDp();
        ((ViewGroup.MarginLayoutParams) allAppsLabel.getLayoutParams()).topMargin = px(gridTop - 40);
        ((ViewGroup.MarginLayoutParams) grid.getLayoutParams()).topMargin = px(gridTop);
        int rows = (gridTiles.size() + GRID_COLS - 1) / GRID_COLS;
        ViewGroup.LayoutParams plp = page.getLayoutParams();
        plp.height = px(gridTop + rows * (GRID_TILE_H + GRID_GAP_Y) + 120);
        page.setLayoutParams(plp);
        allAppsLabel.requestLayout();
        grid.requestLayout();
    }

    // ---------------------------------------------------------------- picks

    private void loadPicks() {
        recentPicks = continuePicks(RecentStore.load(this), watchNextPicks);
        trendPicks = trending.cached(Trending.TRENDING);
        indiaPicks = trending.cached(Trending.INDIA);
        watchlistPicks = WatchlistStore.load(this);
        watchlistVersion = WatchlistStore.version();
    }

    private List<Trending.Pick> picksFor(int t) {
        if (t == TAB_CONTINUE) return recentPicks;
        if (t == TAB_INDIA) return indiaPicks;
        if (t == TAB_TRENDING) return trendPicks;
        return t == TAB_WATCHLIST ? watchlistPicks : Collections.emptyList();
    }

    void refreshWatchlist() {
        watchlistPicks = WatchlistStore.load(this);
        watchlistVersion = WatchlistStore.version();
        rowSigs.remove(TAB_WATCHLIST);
        rowViews.remove(TAB_WATCHLIST);
        if (tabIdx == TAB_WATCHLIST) {
            if (watchlistPicks.isEmpty()) {
                tabIdx = defaultTab();
                buildPicksRow(0);
                if (zone == Z_PICKS || zone == Z_TABS) focusDock(dockIdx);
            } else {
                int anchor = Math.min(picksRow.anchor(), watchlistPicks.size() - 1);
                buildPicksRow(anchor);
                if (zone == Z_PICKS) focusPicks(Math.min(anchor, rowPicks.size() - 1));
            }
        } else {
            styleTop();
        }
    }

    /**
     * Continue: pure chronological order (exact order you watched each item, newest first across all apps)
     * up to MAX_CONTINUE.
     */
    List<Trending.Pick> continuePicks(List<Trending.Pick> sessions, List<Trending.Pick> watchNext) {
        // Titles you removed (hold OK → Remove from Continue) stay out until the app reports a new episode.
        Set<String> hidden = prefs.getStringSet("hidden_continue", java.util.Collections.emptySet());
        List<Trending.Pick> wnShown = new ArrayList<>();
        for (Trending.Pick p : watchNext) if (!hidden.contains(SettingsMenus.continueKey(p))) wnShown.add(p);
        watchNext = wnShown;

        Set<String> managed = new HashSet<>(WatchNext.managedApps(this));
        for (Trending.Pick p : watchNext) managed.add(p.pkg);

        // If a preview-channel card doesn't report its own engagement timestamp or progress/duration, borrow
        // the values recorded by WatchService in RecentStore when available (preferring newer sessions).
        if (!watchNext.isEmpty() && !sessions.isEmpty()) {
            String[] sessClean = new String[sessions.size()];
            for (int j = 0; j < sessions.size(); j++) sessClean[j] = cleanTitle(sessions.get(j).title);
            for (Trending.Pick wp : watchNext) {
                String cleanW = cleanTitle(wp.title);
                if (cleanW.isEmpty()) continue;
                for (int j = 0; j < sessions.size(); j++) {
                    Trending.Pick sp = sessions.get(j);
                    if (sp.pkg.equals(wp.pkg) && matchClean(cleanW, sessClean[j])) {
                        boolean newer = sp.at > wp.at;
                        if (newer) wp.at = sp.at;
                        if ((wp.posMs <= 0 || wp.durMs <= 0 || newer) && sp.posMs > 0 && sp.durMs > 0) {
                            wp.posMs = sp.posMs;
                            wp.durMs = sp.durMs;
                            wp.progress = sp.progress;
                            wp.meta = RecentStore.withTimeLeft(wp.meta, wp.posMs, wp.durMs);
                        }
                        break;
                    }
                }
            }
        }

        // Apps that publish their own Watch Next / Continue Watching list (Nuvio, Stremio, aha, Netflix…) are trusted:
        // when you finish a movie and the app removes it from its Continue list, RecentStore won't put it back.
        // RecentStore is only used for apps that never publish a Continue list of their own (JioHotstar, YouTube…).
        List<Trending.Pick> all = new ArrayList<>(watchNext);
        for (Trending.Pick p : sessions) {
            if (!managed.contains(p.pkg)) all.add(p);
        }

        // Pure chronological order across all apps (newest watched first; undated preview items stay at the tail).
        all.sort((a, b) -> Long.compare(b.at, a.at));

        List<Trending.Pick> out = all.size() > MAX_CONTINUE ? new ArrayList<>(all.subList(0, MAX_CONTINUE)) : all;
        enrichPosters(out);
        return out;
    }

    /** If a Continue card is missing a portrait poster or backdrop, borrows it from TMDB's cached titles if matched. */
    private void enrichPosters(List<Trending.Pick> list) {
        if (list.isEmpty() || (trendPicks.isEmpty() && indiaPicks.isEmpty())) return;
        int catSize = trendPicks.size() + indiaPicks.size();
        List<Trending.Pick> catalog = new ArrayList<>(catSize);
        catalog.addAll(trendPicks);
        catalog.addAll(indiaPicks);
        String[] catClean = new String[catSize];
        for (int j = 0; j < catSize; j++) catClean[j] = cleanTitle(catalog.get(j).title);
        for (Trending.Pick p : list) {
            boolean hasRealPoster = p.poster != null && p.poster.isFile() && (p.image == null || !p.poster.equals(p.image));
            boolean hasRealBackdrop = p.image != null && p.image.isFile() && WatchNext.landscape(p.image)
                    && !p.image.getName().contains("_blur") && (p.poster == null || !p.image.equals(p.poster));
            if (hasRealPoster && hasRealBackdrop) continue;
            String cleanP = cleanTitle(p.title);
            if (cleanP.isEmpty()) continue;
            for (int j = 0; j < catSize; j++) {
                if (matchClean(cleanP, catClean[j])) {
                    Trending.Pick m = catalog.get(j);
                    if (!hasRealPoster && m.poster != null && m.poster.isFile()) p.poster = m.poster;
                    if (!hasRealBackdrop && m.image != null && m.image.isFile()) p.image = m.image;
                    break;
                }
            }
        }
    }

    private static String cleanTitle(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 'A' && c <= 'Z') sb.append((char) (c + 32));
            else if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) sb.append(c);
        }
        return sb.toString();
    }

    private static boolean matchClean(String cleanA, String cleanB) {
        return !cleanA.isEmpty() && !cleanB.isEmpty()
                && (cleanA.equals(cleanB) || cleanA.startsWith(cleanB) || cleanB.startsWith(cleanA));
    }

    private static boolean matchTitle(String a, String b) {
        if (a == null || b == null) return false;
        return matchClean(cleanTitle(a), cleanTitle(b));
    }

    /**
     * The TMDB tabs start somewhere new each hour, so the large card changes through the day: 24 picks moving on by
     * 4 an hour come round every 6 hours (when the list is refreshed anyway). The row shows 12 of them, which keeps
     * the posters in memory the same as before.
     */
    private static List<Trending.Pick> rotated(List<Trending.Pick> all) {
        if (all.isEmpty()) return all;
        int start = (int) ((Trending.localHour() * Trending.SHOWN) % all.size());
        List<Trending.Pick> out = new ArrayList<>();
        for (int i = 0; i < Math.min(ROW_PICKS, all.size()); i++) out.add(all.get((start + i) % all.size()));
        return out;
    }

    private static final int ROW_PICKS = 12;

    /** Each tab's card views, kept between visits, with what they were built from (see buildPicksRow). */
    private final Map<Integer, List<View>> rowViews = new java.util.HashMap<>();
    private final Map<Integer, String> rowSigs = new java.util.HashMap<>();

    Typeface outfit(int wght) {
        return TvUi.outfit(this, wght);
    }

    private static String rowSignature(List<Trending.Pick> list) {
        StringBuilder b = new StringBuilder();
        for (Trending.Pick p : list) {
            b.append(p.key()).append('|').append(p.image == null ? "" : p.image.getName()).append('|')
                    .append(p.poster == null ? "" : p.poster.getName()).append('|').append(p.meta).append('|')
                    .append(p.title).append('|').append(Math.round(p.progress * 100)).append(';');
        }
        return b.toString();
    }

    void buildPicksRow(int anchor) {
        pickHour = Trending.localHour();
        if (!forYou) {
            // Hidden: no cards (so focus skips the section), no pick behind the background.
            rowPicks = new ArrayList<>();
            picksRow.setItems(new ArrayList<>(), 0);
            picksRow.setVisibility(View.GONE);
            showPicksHint();
            styleTop();
            updateAmbient();
            return;
        }
        if (picksFor(tabIdx).isEmpty()) {
            tabIdx = defaultTab();
        }
        rowPicks = tabIdx == TAB_TRENDING ? rotated(picksFor(TAB_TRENDING)) : picksFor(tabIdx);
        StringBuilder from = new StringBuilder();
        if (tabIdx == 0) for (Trending.Pick p : rowPicks) from.append(' ').append(p.pkg.substring(p.pkg.lastIndexOf('.') + 1));
        Log.i(TAG, "row " + TAB_IDS[tabIdx] + ": " + rowPicks.size() + " cards" + from);
        String sig = rowSignature(rowPicks);
        List<View> views = rowViews.get(tabIdx);
        if (views == null || !sig.equals(rowSigs.get(tabIdx))) {
            // Built once per tab and kept: building two dozen cards (fonts, shadows, outlines) cost 120–240 ms of
            // the main thread, which is what a switch between tabs felt like.
            views = new ArrayList<>();
            for (Trending.Pick p : rowPicks) views.add(pickView(p));
            rowViews.put(tabIdx, views);
            rowSigs.put(tabIdx, sig);
        }
        picksRow.setItems(views, anchor);
        refreshHeroMeta();
        updatePickImages(picksRow.anchor());
        scheduleHeroAccent();
        picksRow.setVisibility(rowPicks.isEmpty() ? View.INVISIBLE : View.VISIBLE);
        showPicksHint();
        styleTop();
        updateAmbient();
    }

    /** Nothing to show yet: say why, rather than leave a gap. Without a TMDB key only Continue ever fills. */
    private void showPicksHint() {
        boolean show = forYou && rowPicks.isEmpty();
        picksHint.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        boolean radar = Trending.RADAR.equals(trending.source());
        picksHint.setText(trending.source() == null
                ? "Trending and new picks need a free TMDB key: Control Center → Velora settings → Keys and location"
                : trending.matchedApps() == 0
                ? "Trending shows what's on your streaming apps, and none Velora knows is installed."
                        + (radar ? "" : " With YouTube installed, it shows trailers instead.")
                : !trending.languages().isEmpty()
                ? "Nothing in " + settings.languagesLabel() + " on your apps here right now. More languages: Velora settings → Picks languages."
                : "Picks appear here once Velora is online. Shows you watch show up under Continue.");
    }

    /** A pick: the image card (with a progress bar when the app shares one), its title, and a description line. */
    private View pickView(Trending.Pick p) {
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.VERTICAL);
        item.setClipChildren(false);
        FrameLayout card = new FrameLayout(this);
        card.setBackground(rounded(theme.tileBg, 0, 14));
        final float r = px(14);
        card.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), r); }
        });
        card.setClipToOutline(true);
        // Two layers: the landscape picture (large card) and the poster on top (small cards); see updatePickImages.
        ImageView back = new ImageView(this);
        back.setTag("backdrop");
        back.setScaleType(ImageView.ScaleType.CENTER_CROP);
        if (p.image == null || !p.image.isFile()) showAppLogo(card, back, p.pkg);
        card.addView(back, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ImageView poster = new ImageView(this);
        poster.setTag("poster");
        poster.setScaleType(ImageView.ScaleType.CENTER_CROP);
        poster.setAlpha(0f);
        card.addView(poster, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (p.progress >= 0) {
            // A soft shade along the bottom, so the progress bar shows on white pictures too.
            View shade = new View(this);
            GradientDrawable gd = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0x00000000, 0x8C000000});
            gd.setDither(true);
            shade.setBackground(gd);
            FrameLayout.LayoutParams sl = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(44));
            sl.gravity = android.view.Gravity.BOTTOM;
            card.addView(shade, sl);
        }
        View progressFill = null;
        if (p.progress >= 0) {
            FrameLayout track = new FrameLayout(this);
            track.setBackground(rounded(0x4DFFFFFF, 0, 2));
            View fill = new View(this);
            fill.setBackground(rounded(0xCCFFFFFF, 0, 2));
            progressFill = fill;
            track.addView(fill, new FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT));
            track.addOnLayoutChangeListener((v, l, t, rr, b, ol, ot, orr, ob) -> {
                int tw = rr - l, th = b - t;
                int w = Math.round(tw * Math.max(0.02f, p.progress));
                if (w > 0 && (fill.getRight() != w || fill.getBottom() != th)) {
                    fill.getLayoutParams().width = w;
                    fill.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(th, View.MeasureSpec.EXACTLY));
                    fill.layout(0, 0, w, th);
                }
            });
            FrameLayout.LayoutParams tl = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(4));
            tl.gravity = android.view.Gravity.BOTTOM;
            tl.setMargins(px(14), 0, px(14), px(12));
            card.addView(track, tl);
        }
        item.addView(card, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(PicksRow.CARD_H)));
        TextView name = new TextView(this);
        name.setTag("name");
        name.setText(p.title);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setTextSize(16);
        name.setTypeface(outfit(600));
        LinearLayout.LayoutParams nl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nl.topMargin = px(9);
        nl.leftMargin = px(2);
        item.addView(name, nl);
        TextView meta = new TextView(this);
        meta.setTag("meta");
        meta.setText(pickMetaText(p));
        meta.setSingleLine(true);
        meta.setEllipsize(android.text.TextUtils.TruncateAt.END);
        meta.setTextSize(12.5f);
        meta.setTypeface(outfit(400));
        meta.setAlpha(0f);
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ml.topMargin = px(2);
        ml.leftMargin = px(2);
        item.addView(meta, ml);
        item.setTag(R.id.pick_views, new PickViews(back, poster, name, meta, progressFill));
        stylePickText(item);
        return item;
    }

    private static final class PickViews {
        final ImageView back, poster;
        final TextView name, meta;
        final View progressFill;
        int progressColor = 0xCCFFFFFF;
        PickViews(ImageView back, ImageView poster, TextView name, TextView meta, View progressFill) {
            this.back = back; this.poster = poster; this.name = name; this.meta = meta;
            this.progressFill = progressFill;
        }
    }

    private void updatePickCard(int i, int anchor) {
        View item = picksRow.getChildAt(i);
        Trending.Pick p = rowPicks.get(i);
        PickViews pv = (PickViews) item.getTag(R.id.pick_views);
        ImageView back = pv != null ? pv.back : item.findViewWithTag("backdrop");
        ImageView poster = pv != null ? pv.poster : item.findViewWithTag("poster");
        if (back == null || poster == null) return;
        boolean large = i == anchor, usePoster = !large && p.poster != null && p.poster.isFile();
        if (usePoster) loadInto(poster, p.poster, 0, null);
        boolean hasImage = p.image != null && p.image.isFile();
        // Becoming the large card: the poster stays until the landscape picture is decoded (it was let go while
        // covered), else the card shows blank for a moment on slower TVs.
        if (large && hasImage) {
            loadInto(back, p.image, 1, () -> animatePosterAlpha(poster, 0f));
        } else {
            animatePosterAlpha(poster, usePoster ? 1f : 0f);
        }
        if (!hasImage || large) return;
        if (!usePoster) loadInto(back, p.image, 2, null);
        else {
            // Covered by the poster: let it go once the fade is done.
            back.postDelayed(() -> {
                if (picksRow != null && picksRow.getChildAt(picksRow.anchor()) != item && poster.getAlpha() > 0.99f) {
                    back.setImageDrawable(null);
                    back.setTag(R.id.img_state, null);
                    back.setTag(R.id.img_pending, null);
                }
            }, 400);
        }
    }

    private void animatePosterAlpha(ImageView poster, float target) {
        Float curTarget = (Float) poster.getTag(R.id.img_alpha);
        if (curTarget != null && Math.abs(curTarget - target) < 0.01f) return;
        poster.setTag(R.id.img_alpha, target);
        if (Math.abs(poster.getAlpha() - target) < 0.01f) return;
        if (lite) poster.setAlpha(target);
        else poster.animate().alpha(target).setDuration(250).start();
    }

    /**
     * Loads each pick card's picture for its size: the large card gets the full landscape picture (TMDB's 1280 px
     * backdrop); small cards show the portrait poster, or a half-size landscape picture when there is no poster.
     * Pictures a card no longer needs are released, so only one full-size picture is ever in memory.
     */
    private void updatePickImages(int anchor) {
        // The large card first, then outwards: what you see first is decoded first.
        int n = Math.min(picksRow.getChildCount(), rowPicks.size());
        int maxDist = Math.max(anchor, n - 1 - anchor);
        for (int d = 0; d <= maxDist; d++) {
            int r = anchor + d;
            if (r >= 0 && r < n) updatePickCard(r, anchor);
            if (d > 0) {
                int l = anchor - d;
                if (l >= 0 && l < n) updatePickCard(l, anchor);
            }
        }
    }

    /**
     * A card with no picture (JioHotstar shares none while playing): the app's colour, with its logo at its own sharp
     * size in the middle, instead of the small banner stretched across the card.
     */
    void showAppLogo(View card, ImageView v, String pkg) {
        if (pkg == null) {
            GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    new int[]{0xFF282A36, 0xFF14151A});
            g.setCornerRadius(px(14));
            card.setBackground(g);
            return;
        }
        AppEntry a = appFor(pkg);
        Drawable logo = a != null ? a.banner(pm) : null;
        if (logo == null) {
            try { logo = pm.getApplicationBanner(pkg); } catch (PackageManager.NameNotFoundException e) { return; }
        }
        int c = a != null ? a.glowColor(pm) : 0xFF3A3A3C;
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{blend(c, 0xFF000000, 0.45f), blend(c, 0xFF000000, 0.8f)});
        g.setCornerRadius(px(14));
        card.setBackground(g);
        v.setScaleType(ImageView.ScaleType.FIT_CENTER);
        v.setImageDrawable(logo);
        // The logo takes about half the card's width, whatever the card's size.
        v.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, or, ob) -> {
            if ((r - l) == (or - ol) && (b - t) == (ob - ot)) return;
            int padX = Math.round((r - l) * 0.24f), padY = Math.round((b - t) * 0.22f);
            if (view.getPaddingLeft() != padX || view.getPaddingTop() != padY) view.post(() -> view.setPadding(padX, padY, padX, padY));
        });
    }

    private static int blend(int a, int b, float t) {
        return Color.rgb(Math.round(Color.red(a) + (Color.red(b) - Color.red(a)) * t),
                Math.round(Color.green(a) + (Color.green(b) - Color.green(a)) * t),
                Math.round(Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t));
    }

    /**
     * Decodes `file` at 1/`sample` size in the background and shows it, unless it's already showing; then runs `shown`
     * (if any), also when it was already there or couldn't be decoded.
     */
    void loadInto(ImageView v, File file, int sample, Runnable shown) {
        ImageStore.loadInto(this, v, file, sample, shown, () -> inFront, this::scheduleHeroAccent);
    }

    private final Runnable applyAccent = this::applyHeroAccentNow;

    private void scheduleHeroAccent() {
        if (root == null) return;
        root.removeCallbacks(applyAccent);
        root.postDelayed(applyAccent, 220);
    }

    /** Tints the active Continue hero card's progress bar from its decoded backdrop or app brand colour. */
    private void applyHeroAccentNow() {
        if (picksRow == null || !forYou || rowPicks.isEmpty()) return;
        int anchor = picksRow.anchor();
        int n = picksRow.getChildCount();
        for (int i = 0; i < n; i++) {
            if (i == anchor) continue;
            PickViews pv = (PickViews) picksRow.getChildAt(i).getTag(R.id.pick_views);
            if (pv != null && pv.progressFill != null && pv.progressColor != 0xCCFFFFFF) {
                pv.progressColor = 0xCCFFFFFF;
                if (pv.progressFill.getBackground() instanceof GradientDrawable) {
                    ((GradientDrawable) pv.progressFill.getBackground()).setColor(0xCCFFFFFF);
                }
            }
        }
        if (anchor < 0 || anchor >= n || anchor >= rowPicks.size()) return;
        PickViews pv = (PickViews) picksRow.getChildAt(anchor).getTag(R.id.pick_views);
        if (pv == null || pv.progressFill == null || !(pv.progressFill.getBackground() instanceof GradientDrawable)) return;

        Trending.Pick p = rowPicks.get(anchor);
        int target = 0;
        if (p.image != null) {
            Integer cached = ImageStore.accentFor(p.image.getName());
            if (cached != null) target = cached;
        }
        if (target == 0) {
            AppEntry app = appFor(p.pkg);
            target = app != null ? AppEntry.asBrightAccent(app.glowColor(pm)) : 0xFFFFFFFF;
        }
        if (pv.progressColor == target) return;
        final GradientDrawable fillBg = (GradientDrawable) pv.progressFill.getBackground();
        if (accentAnim != null) accentAnim.cancel();
        if (lite) {
            pv.progressColor = target;
            fillBg.setColor(target);
            return;
        }
        final int from = pv.progressColor != 0 ? pv.progressColor : 0xCCFFFFFF;
        final int to = target;
        accentAnim = ValueAnimator.ofArgb(from, to);
        accentAnim.setDuration(260);
        accentAnim.addUpdateListener(anim -> {
            int c = (int) anim.getAnimatedValue();
            pv.progressColor = c;
            fillBg.setColor(c);
        });
        accentAnim.start();
    }

    private void stylePickText(View item) {
        PickViews pv = (PickViews) item.getTag(R.id.pick_views);
        TextView name = pv != null ? pv.name : item.findViewWithTag("name");
        TextView meta = pv != null ? pv.meta : item.findViewWithTag("meta");
        // A soft shadow keeps the words readable over bright parts of a wallpaper.
        if (name != null) { name.setTextColor(theme.text); name.setShadowLayer(px(6), 0, px(1.5f), 0xCC000000); }
        if (meta != null) { meta.setTextColor(theme.text2Wall); meta.setShadowLayer(px(5), 0, px(1), 0xCC000000); }
    }

    /** Display meta line for {@code p}, appending wall-clock finish time ("ends 10:42 PM") when duration is known. */
    private String pickMetaText(Trending.Pick p) {
        if (p == null) return "";
        String base = p.meta != null ? p.meta : "";
        if (p.durMs >= 120_000 && p.posMs < p.durMs) {
            long remMs = p.durMs - Math.max(0L, p.posMs);
            String ends = RecentStore.finishTime(this, remMs);
            if (ends != null) {
                if (p.posMs <= 0) {
                    String dur = RecentStore.formatDuration(remMs);
                    if (dur != null) base = base.isEmpty() ? dur : base + " · " + dur;
                }
                base = base.isEmpty() ? "ends " + ends : base + " · ends " + ends;
            }
        }
        return base;
    }

    /** Keeps the active Continue hero card's finish clock fresh across focus changes, row builds, and minute ticks. */
    private void refreshHeroMeta() {
        if (!forYou || tabIdx != TAB_CONTINUE || rowPicks.isEmpty() || picksRow == null) return;
        int anchor = picksRow.anchor();
        if (anchor < 0 || anchor >= rowPicks.size() || anchor >= picksRow.getChildCount()) return;
        View item = picksRow.getChildAt(anchor);
        PickViews pv = (PickViews) item.getTag(R.id.pick_views);
        TextView meta = pv != null ? pv.meta : item.findViewWithTag("meta");
        if (meta == null) return;
        String text = pickMetaText(rowPicks.get(anchor));
        if (meta == hintMeta) {
            hintMetaText = text;
            meta.setText((text.isEmpty() ? "" : text + "  ·  ") + "≡ or hold OK for options");
        } else if (!text.equals(String.valueOf(meta.getText()))) {
            meta.setText(text);
        }
    }

    private static final long AMBIENT_DEBOUNCE_MS = 160;
    private final Runnable applyAmbient = this::updateAmbientNow;

    /**
     * The background glows in the colour of the focused item's app: the dock or All apps tile, the pick's app, or the
     * channel row's app (Netflix red, Prime Video blue…). It keeps the last colour on the icons and in menus, and for
     * picks from apps that aren't installed. Your own wallpaper replaces it.
     */
    void updateAmbient() {
        if (root != null) root.removeCallbacks(applyAmbient);
        updateAmbientNow();
    }

    private void scheduleAmbient() {
        if (wallpaper.hasWallpaper || lite || root == null) return;
        root.removeCallbacks(applyAmbient);
        root.postDelayed(applyAmbient, AMBIENT_DEBOUNCE_MS);
    }

    private void updateAmbientNow() {
        if (wallpaper.hasWallpaper || lite) return;
        AppEntry a = null;
        if (zone == Z_DOCK && dockIdx < apps.size()) a = apps.get(dockIdx);
        else if (zone == Z_GRID && dockCount + gridIdx < apps.size()) a = apps.get(dockCount + gridIdx);
        else if ((zone == Z_PICKS || zone == Z_TABS) && !rowPicks.isEmpty())
            a = appFor(rowPicks.get(Math.min(picksRow.anchor(), rowPicks.size() - 1)).pkg);
        else if (zone == Z_CHAN && chanIdx < chanRows.size()) {
            List<Trending.Pick> items = chanRows.get(chanIdx).items;
            if (!items.isEmpty()) a = appFor(items.get(Math.min(chanCol[chanIdx], items.size() - 1)).pkg);
        }
        if (a != null) backdrop.setGlow(a.glowColor(pm));
    }

    AppEntry appFor(String pkg) {
        if (pkg != null) for (AppEntry a : apps) if (a.pkg.equals(pkg)) return a;
        return null;
    }

    void refreshWatchNext() {
        background.execute(() -> {
            if (!inFront) return;
            // Fast pass (~2 ms): immediately merge RecentStore with cached watchNextPicks so YouTube/TizenTube
            // and recent playback updates show up on the first frame without waiting for TV provider SQLite queries.
            if (!watchNextPicks.isEmpty()) {
                List<Trending.Pick> fastMerged = continuePicks(RecentStore.load(this), new ArrayList<>(watchNextPicks));
                runOnUiThread(() -> {
                    if (inFront) applyContinueUpdate(fastMerged);
                });
            }
            if (!inFront) return;
            List<Trending.Pick> list = WatchNext.load(this);
            watchNextPicks = list;
            List<Trending.Pick> merged = continuePicks(RecentStore.load(this), list);
            // Update Continue immediately before querying below-the-fold channel rows.
            runOnUiThread(() -> {
                if (!inFront) {
                    recentPicks = merged;
                    return;
                }
                applyContinueUpdate(merged);
                backToTrending();
            });
            if (!inFront) return;
            List<Channels.Channel> loadedChannels = Channels.loadShown(this, merged);
            runOnUiThread(() -> {
                appChannels = loadedChannels;
                if (inFront) channelsUi.show(loadedChannels);
            });
        });
    }

    int defaultTab() {
        if (!picksFor(TAB_CONTINUE).isEmpty()) return TAB_CONTINUE;
        if (!picksFor(TAB_INDIA).isEmpty()) return TAB_INDIA;
        return TAB_TRENDING;
    }

    private void applyContinueUpdate(List<Trending.Pick> merged) {
        if (sameContinue(recentPicks, merged)) return;
        boolean wasEmpty = recentPicks.isEmpty();
        recentPicks = merged;
        if (wasEmpty && !merged.isEmpty() && zone != Z_PICKS && zone != Z_TABS) {
            tabIdx = TAB_CONTINUE;
        }
        if (tabIdx == TAB_CONTINUE || rowPicks.isEmpty()) {
            if (zone == Z_PICKS && tabIdx == TAB_CONTINUE) {
                int a = Math.max(0, Math.min(picksRow.anchor(), recentPicks.size() - 1));
                buildPicksRow(a);
                if (!rowPicks.isEmpty()) focusPicks(Math.min(a, rowPicks.size() - 1)); else focusDock(dockIdx);
            } else {
                buildPicksRow(0);
            }
        } else {
            styleTop();
        }
    }

    private static boolean sameContinue(List<Trending.Pick> a, List<Trending.Pick> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            Trending.Pick pa = a.get(i), pb = b.get(i);
            if (!pa.key().equals(pb.key())) return false;
            if (!java.util.Objects.equals(pa.meta, pb.meta)) return false;
            if (!java.util.Objects.equals(pa.intentUri, pb.intentUri)) return false;
            if (!java.util.Objects.equals(pa.image, pb.image)) return false;
            if ((pa.image != null ? pa.image.length() : 0) != (pb.image != null ? pb.image.length() : 0)) return false;
            if (!java.util.Objects.equals(pa.poster, pb.poster)) return false;
            if ((pa.poster != null ? pa.poster.length() : 0) != (pb.poster != null ? pb.poster.length() : 0)) return false;
            if (Math.round(pa.progress * 100) != Math.round(pb.progress * 100)) return false;
        }
        return true;
    }

    private void onPicks(List<Trending.Pick> all) {
        trendPicks = trending.cached(Trending.TRENDING);
        indiaPicks = trending.cached(Trending.INDIA);
        if (zone != Z_PICKS && zone != Z_TABS) { tabIdx = defaultTab(); buildPicksRow(0); } else styleTop();
    }

    /** The section opens on Continue (falling back to Trending when Continue is empty); switch back once items exist. */
    private void backToTrending() {
        int def = defaultTab();
        if (tabIdx != def && !picksFor(def).isEmpty() && zone != Z_PICKS && zone != Z_TABS) {
            tabIdx = def;
            buildPicksRow(0);
        } else styleTop();
    }

    // ---------------------------------------------------------------- focus

    /** Grows the focused card or tile (and shrinks the previous one); the ring sits on it. */
    void setFocus(View v, float scale, float radiusDp) {
        View old = focusedView;
        if (old != null && old != v) {
            scaleTo(old, 1f);
            old.animate().translationZ(0).setDuration(lite ? 0 : 150).start();
        }
        // Lifted on a soft shadow (no ring, like Plume): it shows on white and bright tiles too.
        if (v != null && v != old) v.animate().translationZ(px(14)).setDuration(lite ? 0 : 150).start();
        focusedView = v;
        ringRadius = px(radiusDp);
        ring.animate().alpha(v == null ? 0f : 1f).setDuration(150).start();
        if (v == null) return;
        scaleTo(v, scale);
        snapRing();
    }

    private void scaleTo(View v, float scale) {
        Spring sp = scaleSprings.get(v);
        if (sp == null) scaleSprings.put(v, sp = new Spring(0.34f, 0.74f, v.getScaleX()));
        sp.target = scale;
        startMotion();
    }

    private RectF rectOf(View v) {
        v.getLocationInWindow(rectLocA);
        ring.getLocationInWindow(rectLocB);
        float l = rectLocA[0] - rectLocB[0], t = rectLocA[1] - rectLocB[1];
        tmp.set(l, t, l + v.getWidth() * v.getScaleX(), t + v.getHeight() * v.getScaleY());
        return tmp;
    }

    /** Puts the ring on the focused card, at its current scale. Also called on PicksRow's frames. */
    private void snapRing() {
        if (focusedView == null) return;
        ringNow.set(rectOf(focusedView));
        ring.setRing(ringNow, ringRadius * focusedView.getScaleX());
    }

    /** Keeps the ring on its card for a while (PicksRow and the captions move on their own). */
    private void followRing(long ms) {
        followUntil = Math.max(followUntil, System.nanoTime() + ms * 1_000_000L);
        startMotion();
    }

    private void startMotion() {
        if (motionPosted) return;
        motionPosted = true;
        motionNanos = 0;
        android.view.Choreographer.getInstance().postFrameCallback(this::doMotion);
    }

    /** One frame: steps every spring and applies them. Stops posting itself once all have settled. */
    private void doMotion(long now) {
        float dt = motionNanos == 0 ? 1 / 60f : Math.min(0.05f, (now - motionNanos) / 1e9f);
        motionNanos = now;
        if (lite) {
            // Straight to where each is going: one frame instead of a dozen.
            pageSpring.snap(pageSpring.target);
            for (Spring sp : chanSprings) sp.snap(sp.target);
            for (Spring sp : scaleSprings.values()) sp.snap(sp.target);
        }
        float prevY = page.getTranslationY();
        boolean pageMoving = pageSpring.step(dt);
        float newY = -pageSpring.value;
        page.setTranslationY(newY);
        if (Math.abs(newY - prevY) > 0.25f && dockBand != null && dockBand.getAlpha() > 0.01f) {
            dockBand.invalidate();
        }
        if ((pageWasMoving || Math.abs(newY - prevY) > 0.25f) && !pageMoving) frostedGlass.invalidateHosts();
        pageWasMoving = pageMoving;
        boolean moving = pageMoving;
        for (int i = 0; i < chanSprings.size() && i < chanScrolls.size(); i++) {
            Spring sp = chanSprings.get(i);
            if (!sp.step(dt) && chanScrolls.get(i).getScrollX() == Math.round(sp.value)) continue;
            moving = true;
            chanScrolls.get(i).scrollTo(Math.round(sp.value), 0);
        }
        for (java.util.Iterator<Map.Entry<View, Spring>> it = scaleSprings.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<View, Spring> e = it.next();
            Spring sp = e.getValue();
            boolean m = sp.step(dt);
            e.getKey().setScaleX(sp.value);
            e.getKey().setScaleY(sp.value);
            if (m) moving = true;
            else if (sp.target == 1f) it.remove();
        }
        snapRing();
        if (moving || now < followUntil) android.view.Choreographer.getInstance().postFrameCallback(this::doMotion);
        else motionPosted = false;
    }

    /** Scrolls the page: the grid rows come up from below the fold; everything else sits at the top. */
    private void scrollPage(float y) {
        if (y + (root != null ? root.getHeight() : 1080) >= px(gridTopDp() - 120)) {
            ensureGridBannersLoaded();
        }
        if (Math.abs(y - pageSpring.target) < 1) return;
        pageSpring.target = y;
        fadeCutOff();
        startMotion();
    }

    /**
     * Fades what the screen would cut off: the row above peeking in at the top, the next one at the bottom. Rows that fit
     * stay, and so does the row you're on, whatever fits. An idea from dossantosee (discussion #17).
     */
    private void fadeCutOff() {
        if (root.getHeight() == 0) return;
        float top = pageSpring.target, bottom = top + root.getHeight();
        View on = zone == Z_DOCK || zone == Z_ALL ? dockBand : zone == Z_PICKS || zone == Z_TABS ? picksRow
                : zone == Z_CHAN ? channelsBox.getChildAt(chanIdx) : zone == Z_GRID ? grid.getChildAt(gridIdx / GRID_COLS) : null;
        // At the top of the page everything up there stays, even on a TV where the dock only just fits.
        for (View v : new View[]{forYouHead, picksRow, dockBand}) fade(v, top <= 0 || v == on, top, bottom);
        fade(allAppsLabel, false, top, bottom);
        for (int i = 0; i < channelsBox.getChildCount(); i++) fade(channelsBox.getChildAt(i), channelsBox.getChildAt(i) == on, top, bottom);
        for (int i = 0; i < grid.getChildCount(); i++) fade(grid.getChildAt(i), grid.getChildAt(i) == on, top, bottom);
    }

    private final Map<View, Float> fadeTargets = new WeakHashMap<>();

    private void fade(View v, boolean keep, float top, float bottom) {
        if (v == null) return;
        float y = 0;
        for (View p = v; p != null && p != page; p = p.getParent() instanceof View ? (View) p.getParent() : null) y += p.getTop();
        boolean whole = y >= top - 1 && y + v.getHeight() <= bottom + 1;
        float target = keep || whole ? 1f : 0f;
        boolean canHide = v != forYouHead && v != picksRow && v != dockBand;
        Float prev = fadeTargets.get(v);
        if (prev != null && Math.abs(prev - target) < 0.01f && Math.abs(v.getAlpha() - target) < 0.01f) {
            if (canHide && target == 0f && v.getVisibility() == View.VISIBLE) v.setVisibility(View.INVISIBLE);
            else if (target > 0f && v.getVisibility() == View.INVISIBLE) v.setVisibility(View.VISIBLE);
            return;
        }
        if (prev != null && Math.abs(prev - target) < 0.01f) return;
        fadeTargets.put(v, target);
        v.animate().cancel();
        boolean completelyOffscreen = y >= bottom + 2 || y + v.getHeight() <= top - 2;
        if (lite || !inFront || completelyOffscreen || Math.abs(pageSpring.value - pageSpring.target) < 1f) {
            v.setAlpha(target);
            if (canHide && target == 0f) v.setVisibility(View.INVISIBLE);
            else if (target > 0f && v.getVisibility() == View.INVISIBLE) v.setVisibility(View.VISIBLE);
        } else {
            if (target > 0f && v.getVisibility() == View.INVISIBLE) v.setVisibility(View.VISIBLE);
            v.animate().alpha(target).setDuration(180).withEndAction(() -> {
                if (canHide && target == 0f) v.setVisibility(View.INVISIBLE);
            }).start();
        }
    }

    void focusTop(int i) {
        if (i == P_SCORE && score.getVisibility() != View.VISIBLE) i = P_CONTROL;
        if (i >= 0 && (i >= icons.length || icons[i].getVisibility() != View.VISIBLE)) i = P_CONTROL;
        zone = Z_TOP;
        iconIdx = i;
        scrollPage(0);
        setFocus(null, 1f, 0);
        styleTop();
    }

    private void focusTabs(int t) {
        zone = Z_TABS;
        scrollPage(0);
        if (t != tabIdx) {
            tabIdx = t;
            buildPicksRow(0);
        }
        setFocus(null, 1f, 0);
        styleTop();
    }

    private void prefetchPickHero(int idx) {
        if (!inFront || idx < 0 || idx >= rowPicks.size()) return;
        Trending.Pick p = rowPicks.get(idx);
        if (p != null) ImageStore.prefetchHero(p.image, () -> inFront);
    }

    void focusPicks(int i) {
        if (rowPicks.isEmpty()) return;
        zone = Z_PICKS;
        scrollPage(0);
        boolean moved = i != picksRow.anchor();
        picksRow.setAnchor(i, moved);
        root.removeCallbacks(continueHint);
        clearContinueHint();
        refreshHeroMeta();
        updatePickImages(i);
        prefetchPickHero(i + 1);
        prefetchPickHero(i + 2);
        prefetchPickHero(i - 1);
        scheduleHeroAccent();
        scheduleAmbient();
        setFocus(picksRow.anchorCard(), 1.04f, 14);
        styleTop();
        followRing(moved ? 360 : 220);
        root.postDelayed(continueHint, 1500);
    }

    void focusDock(int i) {
        if (dockTiles.isEmpty()) return;
        zone = Z_DOCK;
        dockIdx = Math.max(0, Math.min(i, dockTiles.size() - 1));
        if (prefs.getInt("last_dock_col", -1) != dockIdx) {
            prefs.edit().putInt("last_dock_col", dockIdx).apply();
        }
        scrollPage(0);
        setFocus(dockTiles.get(dockIdx), moving ? 1.20f : 1.12f, 11);
        scheduleAmbient();
        styleTop();
        followRing(260);
    }

    private void focusAllTile() {
        zone = Z_ALL;
        scrollPage(0);
        setFocus(null, 1f, 0);  // no ring: the button fills in, like the icons at the top (styleTop)
        scheduleAmbient();
        styleTop();
    }

    void focusGrid(int i) {
        if (gridTiles.isEmpty()) return;
        ensureGridBannersLoaded();
        zone = Z_GRID;
        gridIdx = Math.max(0, Math.min(i, gridTiles.size() - 1));
        int row = gridIdx / GRID_COLS;
        int gridTop = gridTopDp();
        float rowTop = gridTop + row * (GRID_TILE_H + GRID_GAP_Y);
        scrollPage(px(Math.max(gridTop - 96, rowTop - 190)));
        setFocus(gridTiles.get(gridIdx), moving ? 1.18f : 1.10f, 11);
        scheduleAmbient();
        styleTop();
        followRing(420);
    }

    void focusChan(int r, int c) {
        if (chanRows.isEmpty()) return;
        zone = Z_CHAN;
        chanIdx = Math.max(0, Math.min(r, chanRows.size() - 1));
        List<Trending.Pick> items = chanRows.get(chanIdx).items;
        int col = Math.max(0, Math.min(c, items.size() - 1));
        chanCol[chanIdx] = col;
        channelsUi.updateRowImages(chanIdx, col);
        scrollPage(px(CHAN_TOP + chanIdx * CHAN_ROW_H - 64));
        // Slide the row so the focused card sits at the left, like Projectivy.
        if (chanIdx < chanSprings.size()) chanSprings.get(chanIdx).target = px(col * (ChannelsController.cardW(chanRows.get(chanIdx)) + CH_GAP));
        startMotion();
        for (int i = 0; i < channelsBox.getChildCount(); i++) {
            View caption = channelsBox.getChildAt(i).findViewWithTag("caption");
            if (caption == null) continue;
            if (i == chanIdx) {
                Trending.Pick p = items.get(col);
                ((TextView) caption.findViewWithTag("name")).setText(p.title);
                ((TextView) caption.findViewWithTag("meta")).setText(pickMetaText(p));
            }
            caption.animate().alpha(i == chanIdx ? 1f : 0f).setDuration(160).start();
        }
        setFocus(chanCards.get(chanIdx).get(col), 1.06f, 10);
        scheduleAmbient();
        styleTop();
        followRing(440);
    }

    /** Dock column (0–6) → grid column (0–5) and back, by position across the screen. */
    private int dockToGridCol(int c) { return Math.round(c * (GRID_COLS - 1) / (float) Math.max(1, dockCount - 1)); }

    private int gridToDockCol(int c) { return Math.round(c * Math.max(0, dockCount - 1) / (float) (GRID_COLS - 1)); }

    // ---------------------------------------------------------------- keys

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int kc = e.getKeyCode();
        if (cleanView) {
            if (kc == KeyEvent.KEYCODE_VOLUME_UP || kc == KeyEvent.KEYCODE_VOLUME_DOWN || kc == KeyEvent.KEYCODE_VOLUME_MUTE) {
                return super.dispatchKeyEvent(e);
            }
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
                cleanWakeKey = kc;
                exitCleanView();
            }
            return true;
        }
        if (cleanWakeKey != 0) {
            if (kc == cleanWakeKey && e.getAction() == KeyEvent.ACTION_UP) {
                cleanWakeKey = 0;
                return true;
            }
            if (e.getAction() == KeyEvent.ACTION_DOWN) cleanWakeKey = 0;
        }
        if (page != null && (page.getScaleX() != 1.0f || page.getAlpha() != 1.0f)) {
            page.animate().cancel();
            page.setScaleX(1.0f);
            page.setScaleY(1.0f);
            page.setAlpha(1.0f);
            snapRing();
            if (ring != null) ring.setAlpha(1f);
        }
        int k = e.getKeyCode();
        boolean select = k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER
                || k == KeyEvent.KEYCODE_NUMPAD_ENTER || k == KeyEvent.KEYCODE_BUTTON_A;
        boolean nav = k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_DPAD_DOWN
                || k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT;
        boolean back = k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_ESCAPE;
        // Play/Pause resumes Continue in one press: the focused Continue card, else the first one.
        // Menu (≡) opens the focused card's or app's options, like holding OK.
        boolean play = k == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || k == KeyEvent.KEYCODE_MEDIA_PLAY;
        boolean menuKey = k == KeyEvent.KEYCODE_MENU;
        boolean searchKey = k == KeyEvent.KEYCODE_SEARCH;
        if ((play || menuKey || searchKey) && zone != Z_MENU && !moving && !menuMoving) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) pressedHere = k;
            if (e.getAction() == KeyEvent.ACTION_UP) {
                boolean ours = pressedHere == k;
                pressedHere = 0;
                if (!ours) return true;
                lastKeyAt = android.os.SystemClock.uptimeMillis();
                if (play) resumeContinue();
                else if (searchKey) openSearch();
                else onMenuKey();
            }
            return true;
        }
        if (!select && !nav && !back) return super.dispatchKeyEvent(e);
        lastKeyAt = android.os.SystemClock.uptimeMillis();
        // OK and Back act when let go, so a release whose press went to another app must do nothing here: an app
        // that closes as OK goes down (Netflix → Exit) would otherwise have its OK's release open the focused tile,
        // the same app, again.
        if ((select || back) && e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) pressedHere = k;
        if ((select || back) && e.getAction() == KeyEvent.ACTION_UP) {
            boolean ours = pressedHere == k;
            pressedHere = 0;
            if (!ours) return true;
        }
        boolean onApp = zone == Z_DOCK || zone == Z_GRID || (zone == Z_MENU && menuMode == MENU_CHANNELS)
                || settings.focusedPickCard() != null || settings.matchCard() != null;
        // Holding OK on an app opens its menu, on a Continue card the card's menu, and in the Channels editor
        // picks the row up (a timer, or the remote's long-press signal, whichever comes first).
        if (select && e.getAction() == KeyEvent.ACTION_DOWN) {
            if (e.getRepeatCount() == 0) {
                holdFired = false;
                if (!moving && !menuMoving && onApp) root.postDelayed(holdTimer, HOLD_MS);
            } else if (!holdFired && !moving && !menuMoving && onApp) {
                root.removeCallbacks(holdTimer);
                onHold();
            }
        }
        if (select && e.getAction() == KeyEvent.ACTION_UP) {
            root.removeCallbacks(holdTimer);
            if (holdFired) { holdFired = false; return true; }  // this release just ends the hold
        }
        if (nav && e.getAction() == KeyEvent.ACTION_DOWN) {
            heldKey = e.getRepeatCount() > 0;
            String before = focusSignature();
            if (moving) moveApp(k); else if (menuMoving) settings.moveMenuRow(k); else move(k);
            if (!before.equals(focusSignature())) navigationSound(k);
        }
        if ((select || back) && e.getAction() == KeyEvent.ACTION_UP && !e.isCanceled()) {
            if (moving) endMove(select);
            else if (menuMoving) settings.endMenuMove(select);
            else if (select) select();
            else back();
        }
        return true;
    }

    private int nextTab(int t, int step) {
        for (int i = t + step; i >= 0 && i < TAB_IDS.length; i += step) if (!picksFor(i).isEmpty()) return i;
        return -1;
    }

    private int nextVisibleIcon(int from, int step) {
        for (int i = from + step; i >= 0 && i < icons.length; i += step) {
            if (icons[i].getVisibility() == View.VISIBLE) return i;
        }
        return -1;
    }

    private void move(int k) {
        boolean left = k == KeyEvent.KEYCODE_DPAD_LEFT, right = k == KeyEvent.KEYCODE_DPAD_RIGHT,
                up = k == KeyEvent.KEYCODE_DPAD_UP, down = k == KeyEvent.KEYCODE_DPAD_DOWN;
        boolean hasPicks = !rowPicks.isEmpty();
        switch (zone) {
            case Z_MENU:
                // The ends wrap around on a fresh press: Up from the first row reaches the last one (About, Updates…)
                // at once. Holding the key stops at the end instead of racing round again.
                if (up && menuIdx > 0) focusMenu(menuIdx - 1);
                else if (up && !heldKey && menuItems.size() > 1) focusMenu(menuItems.size() - 1);
                else if (down && menuIdx < menuItems.size() - 1) focusMenu(menuIdx + 1);
                else if (down && !heldKey && menuItems.size() > 1) focusMenu(0);
                else if (left || right) closeMenu();
                break;
            case Z_TOP: {
                int prevIcon = iconIdx > 0 ? nextVisibleIcon(iconIdx, -1) : -1;
                int nextIcon = iconIdx >= 0 ? nextVisibleIcon(iconIdx, 1) : -1;
                if (left && prevIcon >= 0) focusTop(prevIcon);
                else if (left && iconIdx == P_SEARCH && score.getVisibility() == View.VISIBLE) focusTop(P_SCORE);
                else if (right && iconIdx == P_SCORE) focusTop(P_SEARCH);
                else if (right && nextIcon >= 0) focusTop(nextIcon);
                else if (down) { if (hasPicks) focusTabs(tabIdx); else focusDock(dockIdx); }
                break;  // Up, and the ends of the row, go nowhere.
            }
            case Z_TABS:
                if (left && nextTab(tabIdx, -1) >= 0) focusTabs(nextTab(tabIdx, -1));
                else if (right && nextTab(tabIdx, 1) >= 0) focusTabs(nextTab(tabIdx, 1));
                else if (up) focusTop(iconIdx);
                else if (down) focusPicks(picksRow.anchor());
                break;
            case Z_PICKS:
                if (left && picksRow.anchor() > 0) focusPicks(picksRow.anchor() - 1);
                else if (right && picksRow.anchor() < rowPicks.size() - 1) focusPicks(picksRow.anchor() + 1);
                else if (up) focusTabs(tabIdx);
                else if (down) focusDock(dockIdx);
                break;
            case Z_DOCK:
                if (left && dockIdx > 0) focusDock(dockIdx - 1);
                else if (right && dockIdx < dockTiles.size() - 1) focusDock(dockIdx + 1);
                else if (right && allTile != null) focusAllTile();
                else if (up) { if (hasPicks) focusPicks(picksRow.anchor()); else focusTop(iconIdx); }
                else if (down && !chanRows.isEmpty()) focusChan(0, chanCol[0]);
                else if (down && !gridTiles.isEmpty()) focusGrid(Math.min(dockToGridCol(dockIdx), gridTiles.size() - 1));
                break;
            case Z_ALL:
                if (left) focusDock(dockTiles.size() - 1);
                else if (up) { if (hasPicks) focusPicks(picksRow.anchor()); else focusTop(iconIdx); }
                else if (down && !chanRows.isEmpty()) focusChan(0, chanCol[0]);
                else if (down) focusGrid(GRID_COLS - 1);
                break;
            case Z_CHAN: {
                int n = chanRows.get(chanIdx).items.size(), c = chanCol[chanIdx];
                if (left && c > 0) focusChan(chanIdx, c - 1);
                else if (right && c < n - 1) focusChan(chanIdx, c + 1);
                else if (up && chanIdx == 0) focusDock(dockIdx);
                else if (up) focusChan(chanIdx - 1, chanCol[chanIdx - 1]);
                else if (down && chanIdx < chanRows.size() - 1) focusChan(chanIdx + 1, chanCol[chanIdx + 1]);
                else if (down && !gridTiles.isEmpty()) focusGrid(0);
                break;
            }
            case Z_GRID: {
                int row = gridIdx / GRID_COLS, col = gridIdx % GRID_COLS;
                if (left && col > 0) focusGrid(gridIdx - 1);
                else if (right && col < GRID_COLS - 1 && gridIdx + 1 < gridTiles.size()) focusGrid(gridIdx + 1);
                else if (up && row == 0 && !chanRows.isEmpty()) focusChan(chanRows.size() - 1, chanCol[chanRows.size() - 1]);
                else if (up && row == 0) focusDock(gridToDockCol(col));
                else if (up) focusGrid(gridIdx - GRID_COLS);
                else if (down && (row + 1) * GRID_COLS < gridTiles.size()) focusGrid(Math.min(gridIdx + GRID_COLS, gridTiles.size() - 1));
                break;
            }
        }
    }

    /**
     * What starts the screensaver now: Google TV Settings' "start screensaver" voice action (what the Assistant uses;
     * also on devices without SystemUI's shortcut, like the Google TV Streamer), else SystemUI's Somnambulator.
     * Null where neither exists: Control Center leaves the row out. The voice action idea is from tvOS Launcher.
     */
    private Intent screensaverIntent() {
        // In a task of its own: it's part of the TV's Settings app, and in Settings' own task a settings page left open
        // in the background would be what waking the TV shows, instead of Velora.
        Intent voice = new Intent("com.google.android.pano.action.SLEEP")
                .addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        ResolveInfo r = pm.resolveActivity(voice, 0);
        if (r != null && r.activityInfo != null && !r.activityInfo.name.contains("EmptyStub")) return voice;
        Intent dream = new Intent(Intent.ACTION_MAIN).setClassName("com.android.systemui", "com.android.systemui.Somnambulator");
        return pm.resolveActivity(dream, 0) != null ? dream : null;
    }

    /** Where focus is: changes whenever a move took it somewhere, so a press at an end makes no sound. */
    private String focusSignature() {
        return zone + "," + iconIdx + "," + tabIdx + "," + picksRow.anchor() + "," + dockIdx + "," + gridIdx + "," + chanIdx
                + "," + (chanIdx < chanCol.length ? chanCol[chanIdx] : 0) + "," + menuIdx + "," + appIndex();
    }

    /**
     * Android's own navigation and click sounds. Velora takes the remote's presses itself, so Android doesn't play
     * them; they follow the TV's System sounds switch (off: silent), as everywhere else on the TV.
     */
    private void navigationSound(int k) {
        root.playSoundEffect(k == KeyEvent.KEYCODE_DPAD_UP ? android.view.SoundEffectConstants.NAVIGATION_UP
                : k == KeyEvent.KEYCODE_DPAD_DOWN ? android.view.SoundEffectConstants.NAVIGATION_DOWN
                : k == KeyEvent.KEYCODE_DPAD_LEFT ? android.view.SoundEffectConstants.NAVIGATION_LEFT
                : android.view.SoundEffectConstants.NAVIGATION_RIGHT);
    }

    private void select() {
        root.playSoundEffect(android.view.SoundEffectConstants.CLICK);
        switch (zone) {
            case Z_MENU:
                if (menuIdx < menuActions.size()) {
                    Runnable a = menuActions.get(menuIdx);
                    boolean keep = menuKeepsOpen.get(menuIdx);
                    Object[] parent = {menuOpener, menuIdx};
                    if (!keep) closeMenu();
                    int before = menuGen;
                    fromMenuRow = true;
                    try { a.run(); } finally { fromMenuRow = false; }
                    // A row that opened another menu: Back comes here. (A row that kept its menu open and rebuilt
                    // it is the same level.)
                    if (!keep && menuGen != before && zone == Z_MENU && parent[0] != null) {
                        menuParents.push(parent);
                        menuOpener = a;
                    }
                }
                break;
            case Z_TOP:
                if (iconIdx == P_SCORE) openMatch(scoreMatch);
                else if (iconIdx == P_SEARCH) openSearch();
                else if (iconIdx == P_BELL) systemMenus.openUpdates();
                else { settings.openControlCenter(); menuOpener = settings::openControlCenter; }
                break;
            case Z_TABS:
                focusPicks(picksRow.anchor());
                break;
            case Z_PICKS:
                openPick(rowPicks.get(picksRow.anchor()));
                break;
            case Z_CHAN: {
                Trending.Pick cp = chanRows.get(chanIdx).items.get(chanCol[chanIdx]);
                if (cp.extra instanceof Cricket.Match) openMatch((Cricket.Match) cp.extra);
                else openPick(cp);
                break;
            }
            case Z_DOCK:
                startFromTile(apps.get(dockIdx).launchIntent());
                break;
            case Z_GRID:
                startFromTile(apps.get(dockCount + gridIdx).launchIntent());
                break;
            case Z_ALL:
                focusGrid(0);
                break;
        }
    }

    /**
     * A card's link, kept inside the app the card belongs to. Any installed app can publish a row, and Velora opens
     * what it holds, so a link can't aim at another app or at Velora' own private screens. Refused, the card opens its app.
     */
    static Intent cardLink(String uri, String pkg) throws java.net.URISyntaxException {
        Intent i = Intent.parseUri(uri, Intent.URI_INTENT_SCHEME);
        String scheme = i.getScheme() == null ? "" : i.getScheme().toLowerCase(java.util.Locale.ROOT);
        if (scheme.equals("file") || scheme.equals("javascript") || scheme.equals("data")) throw new SecurityException(scheme + " link");
        android.content.ComponentName to = i.getComponent();
        if (pkg == null || (to != null && !pkg.equals(to.getPackageName())) || (i.getPackage() != null && !pkg.equals(i.getPackage())))
            throw new SecurityException("link to another app");
        i.setSelector(null);
        i.setClipData(null);
        return i.setPackage(pkg);
    }

    /** Opens a pick or channel card: through the app's own link to that title when it gave one, else the app. */
    void openPick(Trending.Pick p) {
        if ("recent".equals(p.kind) && RecentStore.isYouTube(p.pkg)) {
            String fresh = RecentStore.freshYouTubeIntent(this, p.pkg, p.title);
            if (fresh != null) p.intentUri = fresh;
        }
        if (p.intentUri != null && p.pkg == null && "note".equals(p.kind)) {
            Uri u = Uri.parse(p.intentUri);
            String sc = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            if ("https".equals(sc) || "http".equals(sc)) {
                Intent view = new Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                String ytPkg = WatchlistStore.preferredYouTubePackage(this);
                if (ytPkg != null && (p.intentUri.contains("youtube.com") || p.intentUri.contains("youtu.be"))) view.setPackage(ytPkg);
                startFromTile(view);
                return;
            }
        }
        if (p.intentUri != null) {
            try {
                // Clear existing task state for non-YouTube apps (e.g. Nuvio) so stale PlayerViewModel state isn't
                // restored, while reusing single-top on YouTube/Cobalt so it doesn't destroy/rebind back to home.
                int flags = Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | (RecentStore.isYouTube(p.pkg) ? Intent.FLAG_ACTIVITY_SINGLE_TOP : Intent.FLAG_ACTIVITY_CLEAR_TASK);
                Intent link = cardLink(p.intentUri, p.pkg).addFlags(flags);
                startActivity(link, fromTile());
                if (p.pkg != null) {
                    final String launchedPkg = p.pkg;
                    freeBackgroundMemoryForApp(launchedPkg);
                    background.execute(() -> {
                        RecentApps.note(this, launchedPkg);
                        prefs.edit().putLong("played_" + launchedPkg, System.currentTimeMillis()).apply();
                    });
                }
                return;
            } catch (Exception ex) {
                Log.w(TAG, "Link failed, opening " + p.pkg + ": " + ex.getClass().getSimpleName() + " " + (ex instanceof SecurityException ? ex.getMessage() : ""));
            }
        }
        // A match JioHotstar has no card for: open its search page and have SleepService type both teams in
        // (its search links ignore the text). With the service off, the empty search page still opens.
        if (p.extra instanceof Cricket.Match && Cricket.HOTSTAR.equals(p.pkg) && ((Cricket.Match) p.extra).search != null) {
            String text = ((Cricket.Match) p.extra).search;
            if (!SleepService.searchHotstar(text)) Log.i(TAG, "Accessibility off: opening JioHotstar search without " + text);
            start(new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.hotstar.com/in/explore")).setPackage(Cricket.HOTSTAR));
            return;
        }
        if (RecentStore.isYouTube(p.pkg) && p.title != null && !p.title.isEmpty()) {
            openYouTubeRecent(p);
            return;
        }
        Intent i = p.pkg == null ? null : pm.getLeanbackLaunchIntentForPackage(p.pkg);
        if (i != null) startFromTile(i);
        else if (p.extra instanceof Cricket.Match) openScorecard((Cricket.Match) p.extra);
        else if (p.title != null && !p.title.isEmpty()) settings.openWatchNoteChooser(p);
    }

    private boolean openingYouTube;

    /** Resolves a YouTube recent entry's videoId on demand (if background lookup hasn't finished yet) and plays it. */
    private void openYouTubeRecent(Trending.Pick p) {
        if (openingYouTube) return;
        openingYouTube = true;
        final String channel = p.extra instanceof String ? (String) p.extra : "";
        final Bundle anim = fromTile();
        Work.io().execute(() -> {
            String intentUri = null;
            try {
                YouTubeArt.Match m = YouTubeArt.findMatch(p.title, channel, false);
                if (m != null && m.videoId != null && !m.videoId.isEmpty()) {
                    RecentStore.saveVideoId(this, p.pkg, p.title, m.videoId);
                    intentUri = RecentStore.freshYouTubeIntent(this, p.pkg, p.title);
                    if (intentUri == null) intentUri = RecentStore.youtubeIntentUri(p.pkg, m.videoId);
                }
            } catch (Exception e) {
                Log.w(TAG, "YouTube on-click lookup failed: " + e);
            }
            final String resolved = intentUri;
            runOnUiThread(() -> {
                openingYouTube = false;
                if (resolved != null) {
                    p.intentUri = resolved;
                    try {
                        startActivity(Intent.parseUri(resolved, Intent.URI_INTENT_SCHEME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), anim);
                        RecentApps.note(this, p.pkg);
                        return;
                    } catch (Exception ex) {
                        Log.w(TAG, "YouTube video link failed: " + ex);
                    }
                }
                try {
                    String q = Uri.encode(p.title + (channel.isEmpty() ? "" : " " + channel));
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=" + q))
                            .setPackage(p.pkg)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP), anim);
                    RecentApps.note(this, p.pkg);
                    return;
                } catch (Exception ignored) { }
                Intent app = pm.getLeanbackLaunchIntentForPackage(p.pkg);
                if (app != null) startFromTile(app);
            });
        });
    }

    private void back() {
        if (zone == Z_MENU && !menuParents.isEmpty()) {
            Object[] parent = menuParents.pop();
            Runnable opener = (Runnable) parent[0];
            closeMenu();
            fromMenuRow = true;
            try { opener.run(); } finally { fromMenuRow = false; }
            menuOpener = opener;
            if (zone == Z_MENU) focusMenu(Math.min((Integer) parent[1], menuItems.size() - 1));
        } else if (zone == Z_MENU) closeMenu();
        // Deep in the row: Back first snaps to its first card, then (again) down to the dock.
        else if (zone == Z_PICKS && picksRow.anchor() > 0) focusPicks(0);
        else if (zone != Z_DOCK) focusDock(dockIdx);
        else enterCleanView();
    }

    /** Hides all chrome smoothly so the wallpaper or artwork fills the screen; any non-volume key restores it. */
    void enterCleanView() {
        if (cleanView || moving || menuMoving || zone == Z_MENU) return;
        cleanView = true;
        cleanWakeKey = 0;
        root.removeCallbacks(continueHint);
        clearContinueHint();
        long dur = lite ? 0 : 260;
        page.animate().cancel();
        page.animate().alpha(0f).setDuration(dur).setInterpolator(new DecelerateInterpolator()).start();
        ring.animate().cancel();
        ring.animate().alpha(0f).setDuration(dur).start();
        if (serviceNote != null && serviceNote.getVisibility() == View.VISIBLE) {
            serviceNote.animate().alpha(0f).setDuration(dur).start();
        }
    }

    private void exitCleanView() {
        if (!cleanView) return;
        cleanView = false;
        long dur = lite ? 0 : 200;
        page.animate().cancel();
        page.animate().alpha(1f).setDuration(dur).setInterpolator(new DecelerateInterpolator()).start();
        ring.animate().cancel();
        ring.animate().alpha(1f).setDuration(dur).start();
        if (serviceNote != null && serviceNote.getVisibility() == View.VISIBLE) {
            serviceNote.animate().alpha(1f).setDuration(dur).start();
        }
    }

    private void exitCleanViewImmediate() {
        if (!cleanView && cleanWakeKey == 0) return;
        cleanView = false;
        cleanWakeKey = 0;
        if (page != null) { page.animate().cancel(); page.setAlpha(1f); }
        if (ring != null) { ring.animate().cancel(); ring.setAlpha(1f); }
        if (serviceNote != null) { serviceNote.animate().cancel(); serviceNote.setAlpha(1f); }
    }

    /**
     * The TV's settings. Some firmware hides the standard entry (some projectors); Android TV's own settings app is
     * usually still there. An idea from CleanYourTV (MIT).
     */
    private void openTvSettings() {
        Intent i = new Intent(Settings.ACTION_SETTINGS);
        if (pm.resolveActivity(i, 0) == null) {
            Intent tv = new Intent(Intent.ACTION_MAIN).setClassName("com.android.tv.settings", "com.android.tv.settings.MainSettings");
            if (pm.resolveActivity(tv, 0) != null) i = tv;
            else Toast.makeText(this, "This TV has no settings app Velora can open", Toast.LENGTH_SHORT).show();
        }
        start(i);
    }

    /**
     * The app grows out of the focused tile or card, from the ring's rectangle. It's the window animation Android
     * draws anyway, only starting from the tile instead of the middle, so it costs nothing extra. Velora settings
     * → Apps open from their tile turns it off. An idea from Plume (MIT).
     */
    private Bundle fromTile() {
        if (!prefs.getBoolean("open_animation", true) || focusedView == null || ring.rect.isEmpty()) return null;
        RectF r = ring.rect;
        return android.app.ActivityOptions.makeScaleUpAnimation(ring, Math.round(r.left), Math.round(r.top),
                Math.round(r.width()), Math.round(r.height())).toBundle();
    }

    private static final String[] BACKGROUND_HOGS = {
        "com.stremio.one", "com.nuvio.tv", "com.netflix.ninja", "in.startv.hotstar",
        "com.amazon.firebat", "com.amazon.avod", "com.amazon.firetv.youtube",
        "com.google.android.youtube.tv", "io.gh.reisxd.tizentube.cobalt",
        "com.liskovsoft.smarttubetv", "com.liskovsoft.smarttubetv.beta",
        "com.graymatrix.did", "com.sonyliv", "com.apple.atve.androidtv.appletv",
        "com.sportzx.live", "com.tcl.browser"
    };
    private static final ExecutorService reclaimer = Work.single("Reclaim");

    private Set<String> collectReclaimTargets() {
        Set<String> targets = new HashSet<>(Arrays.asList(BACKGROUND_HOGS));
        for (AppEntry a : apps) {
            if (a.pkg != null && !a.isVirtual()) targets.add(a.pkg);
        }
        return targets;
    }

    void openSearch() {
        SearchActivity.open(this, null, SearchActivity.FILTER_ALL);
    }

    void openLiveTv() {
        start(new Intent(this, LiveTvActivity.class));
    }

    private static boolean isProtectedProcess(String pkg, String excludePkg, String selfPkg) {
        if (pkg == null || pkg.equals(selfPkg) || pkg.equals(excludePkg)) return true;
        return pkg.contains("vpn") || pkg.contains("surfshark") || pkg.contains("wireguard");
    }

    private void freeBackgroundMemoryForApp(String launchedPkg) {
        if (launchedPkg == null || launchedPkg.equals(getPackageName())) return;
        final Set<String> targets = collectReclaimTargets();
        final String selfPkg = getPackageName();
        reclaimer.execute(() -> {
            try {
                ActivityManager am = getSystemService(ActivityManager.class);
                if (am == null) return;
                for (String pkg : targets) {
                    if (isProtectedProcess(pkg, launchedPkg, selfPkg)) continue;
                    try { am.killBackgroundProcesses(pkg); } catch (Throwable ignored) { }
                }
            } catch (Throwable ignored) { }
        });
    }

    /** Zero-ADB quick boost: closes background app processes and reports freed RAM delta on the UI thread. */
    void reclaimBackgroundMemory(java.util.function.BiConsumer<Long, Integer> onDone) {
        final Set<String> targets = collectReclaimTargets();
        final String selfPkg = getPackageName();
        reclaimer.execute(() -> {
            long freed = 0L;
            int killed = 0;
            try {
                ActivityManager am = getSystemService(ActivityManager.class);
                if (am != null) {
                    ActivityManager.MemoryInfo before = new ActivityManager.MemoryInfo();
                    am.getMemoryInfo(before);
                    for (String pkg : targets) {
                        if (isProtectedProcess(pkg, null, selfPkg)) continue;
                        try {
                            am.killBackgroundProcesses(pkg);
                            killed++;
                        } catch (Throwable ignored) { }
                    }
                    try { Thread.sleep(350); } catch (InterruptedException ignored) { }
                    ActivityManager.MemoryInfo after = new ActivityManager.MemoryInfo();
                    am.getMemoryInfo(after);
                    freed = Math.max(0L, after.availMem - before.availMem);
                }
            } catch (Throwable ignored) { }
            final long finalFreed = freed;
            final int finalKilled = killed;
            if (onDone != null) {
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) onDone.accept(finalFreed, finalKilled);
                });
            }
        });
    }

    void startFromTile(Intent i) {
        try {
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), fromTile());
            String pkg = i.getPackage() != null ? i.getPackage() : i.getComponent() != null ? i.getComponent().getPackageName() : null;
            if (pkg != null && !pkg.equals(getPackageName())) {
                final String launchedPkg = pkg;
                freeBackgroundMemoryForApp(launchedPkg);
                background.execute(() -> {
                    RecentApps.note(this, launchedPkg);
                    prefs.edit().putLong("played_" + launchedPkg, System.currentTimeMillis()).apply();
                });
            }
        } catch (ActivityNotFoundException | SecurityException ex) {
            Log.w(TAG, "Cannot start " + i, ex);
        }
    }

    void start(Intent i) {
        try {
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (ActivityNotFoundException | SecurityException ex) {
            Log.w(TAG, "Cannot start " + i, ex);
        }
    }

    // ---------------------------------------------------------------- rearranging

    int appIndex() {
        if (zone == Z_DOCK) return dockIdx;
        if (zone == Z_GRID) return dockCount + gridIdx;
        return -1;
    }

    void startMove() {
        if (zone == Z_MENU) { settings.startMenuMove(); return; }
        int ai = appIndex();
        if (ai < 0 || ai >= apps.size()) return;
        ensureGridBannersLoaded();
        holdFired = true;
        moving = true;
        movingPkg = apps.get(ai).pkg;
        beforeMove = new ArrayList<>(apps);
        ring.setMoving(true);
        refocusMoving();
        moveHint.setText("Moving " + apps.get(ai).label + "  ·  OK to place  ·  Back to cancel");
        moveHint.setAlpha(0f);
        moveHint.setVisibility(View.VISIBLE);
        moveHint.animate().alpha(1f).setDuration(150).start();
        showServiceNote();
    }

    /** Moves the picked-up app one step. In a row it swaps with its neighbour; between the dock and the grid it
     *  trades places with the app there (the dock keeps seven); within the grid the others shift along. */
    private void moveApp(int k) {
        int ai = -1;
        for (int i = 0; i < apps.size(); i++) if (apps.get(i).pkg.equals(movingPkg)) ai = i;
        if (ai < 0) return;
        int gridSize = apps.size() - dockCount, target = -1;
        boolean swap = true;
        if (ai < dockCount) {
            if (k == KeyEvent.KEYCODE_DPAD_LEFT && ai > 0) target = ai - 1;
            else if (k == KeyEvent.KEYCODE_DPAD_RIGHT && ai < dockCount - 1) target = ai + 1;
            else if (k == KeyEvent.KEYCODE_DPAD_DOWN && gridSize > 0) target = dockCount + Math.min(dockToGridCol(ai), gridSize - 1);
        } else {
            int g = ai - dockCount, row = g / GRID_COLS, col = g % GRID_COLS;
            if (k == KeyEvent.KEYCODE_DPAD_LEFT && col > 0) target = ai - 1;
            else if (k == KeyEvent.KEYCODE_DPAD_RIGHT && col < GRID_COLS - 1 && ai + 1 < apps.size()) target = ai + 1;
            else if (k == KeyEvent.KEYCODE_DPAD_UP && row == 0) target = Math.min(gridToDockCol(col), dockCount - 1);
            else if (k == KeyEvent.KEYCODE_DPAD_UP) { target = ai - GRID_COLS; swap = false; }
            else if (k == KeyEvent.KEYCODE_DPAD_DOWN && (row + 1) * GRID_COLS < gridSize) {
                target = Math.min(ai + GRID_COLS, apps.size() - 1);
                swap = false;
            }
        }
        if (target < 0) return;
        if (swap) Collections.swap(apps, ai, target);
        else apps.add(target, apps.remove(ai));
        buildAppViews();
        refocusMoving();
    }

    /** Focus (and the lifted look) follows the app being moved to wherever it now is. */
    private void refocusMoving() {
        for (int i = 0; i < apps.size(); i++) {
            if (!apps.get(i).pkg.equals(movingPkg)) continue;
            final int at = i;
            root.post(() -> { if (at < dockCount) focusDock(at); else focusGrid(at - dockCount); });
            return;
        }
    }

    private void endMove(boolean keep) {
        if (!moving) return;
        moving = false;
        ring.setMoving(false);
        if (keep) saveOrder();
        else {
            apps.clear();
            apps.addAll(beforeMove);
            buildAppViews();
        }
        int at = 0;
        for (int i = 0; i < apps.size(); i++) if (apps.get(i).pkg.equals(movingPkg)) at = i;
        final int pos = at;
        root.post(() -> { if (pos < dockCount) focusDock(pos); else focusGrid(pos - dockCount); });
        moveHint.animate().alpha(0f).setDuration(120).withEndAction(() -> { moveHint.setVisibility(View.GONE); showServiceNote(); }).start();
    }

    private void saveOrder() {
        StringBuilder d = new StringBuilder(), rest = new StringBuilder();
        for (int i = 0; i < apps.size(); i++) {
            StringBuilder b = i < dockCount ? d : rest;
            if (b.length() > 0) b.append(',');
            b.append(apps.get(i).pkg);
        }
        if (appsOrder() != ORDER_YOURS) {
            // All apps is sorted for you: only the dock's arrangement is yours to keep.
            prefs.edit().putString("order_dock", d.toString()).apply();
            loadApps();
            buildAppViews();
            return;
        }
        prefs.edit().putString("order_dock", d.toString()).putString("order_apps", rest.toString()).apply();
    }

    // ---------------------------------------------------------------- menus (Inputs, Control Center)

    void beginMenu(int anchor, String heading) {
        menuGen++;
        if (!fromMenuRow) {  // a menu of its own, not one level down
            menuParents.clear();
            menuOpener = null;
        }
        menuAnchor = anchor;
        menuTile = null;
        menuClosed = null;
        menuItems.clear();
        menuActions.clear();
        menuKeepsOpen.clear();
        menuMode = MENU_PLAIN;
        menuScroll.animate().cancel();
        menu.removeAllViews();
        menu.setPadding(px(8), px(8), px(8), px(8));  // What's new widens it
        menuScroll.setBackground(glassSurface(menuScroll, 20, true));
        menuScroll.scrollTo(0, 0);
        if (heading != null) {
            TextView h = new TextView(this);
            h.setText(heading);
            h.setTextSize(13);
            h.setTextColor(theme.text2);
            h.setTypeface(outfit(500));
            h.setPadding(px(14), px(8), px(14), px(6));
            menu.addView(h);
        }
    }

    /**
     * Outfit's weights for the layouts' text, as (view id, weight) pairs. Cached per weight so native Typeface
     * instances are never recreated on the UI thread.
     */
    private void weigh(java.util.function.IntFunction<View> find, int... idWeight) {
        for (int i = 0; i < idWeight.length; i += 2)
            ((TextView) find.apply(idWeight[i])).setTypeface(outfit(idWeight[i + 1]));
    }

    /** A row with a label, an optional status on the right, and what OK does. */
    View addRow(String label, String status, Runnable action, boolean keepOpen) {
        View row = LayoutInflater.from(this).inflate(R.layout.item_input, menu, false);
        weigh(row::findViewById, R.id.input_label, 450, R.id.input_status, 400);
        ((TextView) row.findViewById(R.id.input_label)).setText(label);
        row.findViewById(R.id.input_dot).setVisibility(View.GONE);
        setStatus(row, status);
        menu.addView(row);
        menuItems.add(row);
        menuActions.add(action);
        menuKeepsOpen.add(keepOpen);
        return row;
    }

    static void setStatus(View row, String status) {
        TextView t = row.findViewById(R.id.input_status);
        t.setText(status);
        t.setVisibility(status == null ? View.GONE : View.VISIBLE);
    }

    void showMenu(int widthDp) {
        RectF a = new RectF(rectOf(menuTile != null ? menuTile : icons[menuAnchor]));
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) menuScroll.getLayoutParams();
        lp.width = px(widthDp);
        int screenW = getResources().getDisplayMetrics().widthPixels, screenH = getResources().getDisplayMetrics().heightPixels;
        menu.measure(View.MeasureSpec.makeMeasureSpec(px(widthDp), View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED);
        int h = menu.getMeasuredHeight();
        if (menuTile != null) {
            // By the app or card: left-aligned to it, below it if there's room, else above it.
            lp.leftMargin = Math.max(px(24), Math.min(Math.round(a.left), screenW - px(widthDp + 24)));
            lp.topMargin = a.bottom + px(10) + h <= screenH - px(16) ? Math.round(a.bottom) + px(10)
                    : Math.max(px(16), Math.round(a.top) - px(10) - h);
        } else {
            // Under its icon, right-aligned to it, kept on screen.
            int left = Math.round(a.right) - px(widthDp);
            lp.leftMargin = Math.max(px(24), Math.min(left, screenW - px(widthDp + 24)));
            lp.topMargin = Math.round(a.bottom) + px(10);
        }
        // Long menus (Channels) scroll instead of running off the screen.
        int room = screenH - lp.topMargin - px(24);
        lp.height = h > room ? room : ViewGroup.LayoutParams.WRAP_CONTENT;
        menuScroll.setLayoutParams(lp);
        menuScroll.setVisibility(View.VISIBLE);
        menuScroll.setAlpha(0f);
        menuScroll.setTranslationY(-px(6));
        menuScroll.animate().alpha(1f).translationY(0).setDuration(150).start();
        zone = Z_MENU;
        focusMenu(0);
    }

    void focusMenu(int i) {
        menuIdx = i;
        for (int r = 0; r < menuItems.size(); r++) {
            View row = menuItems.get(r);
            boolean f = r == i;
            if ("note".equals(row.getTag())) {
                // A paragraph (What's new): the focused one reads bright, the rest dimmed, like Plume's.
                row.setBackground(null);
                ((TextView) row.findViewById(R.id.input_label)).setTextColor(f ? theme.text : theme.text2);
                continue;
            }
            row.setBackground(f ? rounded(theme.menuFocusBg, 0, 12) : null);
            ((TextView) row.findViewById(R.id.input_label)).setTextColor(f ? theme.menuFocusText : theme.text);
            ((TextView) row.findViewById(R.id.input_status)).setTextColor(f ? (theme.menuFocusText & 0x00FFFFFF) | 0x99000000 : theme.text2);
        }
        View row = menuItems.get(i);
        menuScroll.post(() -> {
            int top = row.getTop(), bottom = row.getBottom(), y = menuScroll.getScrollY(), h = menuScroll.getHeight();
            if (top - px(8) < y) menuScroll.smoothScrollTo(0, Math.max(0, top - px(52)));
            else if (bottom + px(8) > y + h) menuScroll.smoothScrollTo(0, bottom + px(52) - h);
        });
    }

    void closeMenu() {
        menuScroll.animate().alpha(0f).setDuration(110).withEndAction(() -> menuScroll.setVisibility(View.GONE)).start();
        if (menuMode == MENU_CHANNELS && channelsEdited) channelsUi.refresh();
        menuMode = MENU_PLAIN;
        Runnable back = menuClosed;
        menuClosed = null;
        menuTile = null;
        if (back != null) back.run(); else focusTop(menuAnchor);
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        super.onRequestPermissionsResult(req, perms, results);
        systemMenus.onRequestPermissionsResult(req);
        if (req == WallpaperController.REQ_PICTURES) wallpaper.onPicturesPermissionResult();
    }

    // ---------------------------------------------------------------- hold OK: app and Continue menus

    /** What holding OK does where focus is. The release that follows only ends the hold (holdFired). */
    private void onHold() {
        if (zone == Z_MENU) { startMove(); return; }  // the Channels editor: pick the row up
        holdFired = true;
        if (zone == Z_DOCK || zone == Z_GRID) settings.openAppMenu();
        else if (settings.matchCard() != null) settings.openMatchMenu();
        else if (settings.focusedPickCard() != null) settings.openPickMenu();
    }

    // ---------------------------------------------------------------- dock and hidden apps

    int indexOf(String pkg) {
        for (int i = 0; i < apps.size(); i++) if (apps.get(i).pkg.equals(pkg)) return i;
        return -1;
    }

    /** From All apps into the dock's last spot; the app that was there goes to the front of All apps. */
    void addToDock(String pkg) { addToDock(pkg, true); }

    void addToDock(String pkg, boolean focus) {
        int ai = indexOf(pkg);
        if (ai < dockCount || dockCount == 0) return;
        AppEntry app = apps.remove(ai), last = apps.remove(dockCount - 1);
        apps.add(dockCount - 1, app);
        apps.add(dockCount, last);
        saveOrder();
        buildAppViews();
        if (focus) root.post(() -> focusDock(dockCount - 1));
        Toast.makeText(this, app.label + " is in the dock; " + last.label + " moved to All apps", Toast.LENGTH_SHORT).show();
    }

    /** Out of the dock to the front of All apps; the first app in All apps takes its spot. */
    void removeFromDock(String pkg) { removeFromDock(pkg, true); }

    void removeFromDock(String pkg, boolean focus) {
        int ai = indexOf(pkg);
        if (ai < 0 || ai >= dockCount || apps.size() <= dockCount) return;
        AppEntry app = apps.remove(ai), next = apps.remove(dockCount - 1);
        apps.add(ai, next);
        apps.add(dockCount, app);
        saveOrder();
        buildAppViews();
        if (focus) root.post(() -> focusDock(ai));
        Toast.makeText(this, app.label + " moved to All apps; " + next.label + " is in the dock", Toast.LENGTH_SHORT).show();
    }

    /** Apps you hid (Hide in an app's hold-OK menu): left out of the dock and All apps, still installed. */
    Set<String> hiddenApps() {
        String s = prefs.getString("hidden_apps", "");
        return s.isEmpty() ? new HashSet<>() : new HashSet<>(Arrays.asList(s.split(",")));
    }

    void setHidden(String pkg, boolean hide) {
        Set<String> h = hiddenApps();
        if (hide) h.add(pkg); else h.remove(pkg);
        prefs.edit().putString("hidden_apps", String.join(",", h)).apply();
    }

    /** Hides the app; in the dock, the first app in All apps takes its spot. */
    void hideApp(String pkg) {
        int ai = indexOf(pkg);
        if (ai < 0) return;
        AppEntry app = apps.remove(ai);
        if (ai < dockCount && apps.size() >= dockCount) apps.add(ai, apps.remove(dockCount - 1));
        saveOrder();
        setHidden(pkg, true);
        reloadApps();
        Toast.makeText(this, app.label + " hidden. Velora settings → Hidden apps brings it back", Toast.LENGTH_LONG).show();
    }

    /** Play/Pause on Home: the focused Continue card, else the first in Continue. */
    private void resumeContinue() {
        Trending.Pick p = settings.continueCard();
        if (p == null && !recentPicks.isEmpty()) p = recentPicks.get(0);
        if (p == null) return;
        root.playSoundEffect(android.view.SoundEffectConstants.CLICK);
        openPick(p);
    }

    /** Menu (≡): the same options holding OK gives, wherever it gives some. */
    private void onMenuKey() {
        boolean onApp = zone == Z_DOCK || zone == Z_GRID || settings.matchCard() != null || settings.focusedPickCard() != null;
        if (onApp) onHold();
        holdFired = false;
    }

    /** After resting 1.5 s on a pick card: a quiet hint that it has options. */
    private final Runnable continueHint = () -> {
        Trending.Pick p = settings.focusedPickCard();
        if (p == null || zone != Z_PICKS) return;
        View item = picksRow.getChildAt(picksRow.anchor());
        TextView meta = item == null ? null : item.findViewWithTag("meta");
        if (meta == null) return;
        clearContinueHint();
        hintMeta = meta;
        hintMetaText = String.valueOf(meta.getText());
        meta.setText((hintMetaText.isEmpty() ? "" : hintMetaText + "  ·  ") + "≡ or hold OK for options");
    };

    private void clearContinueHint() {
        if (hintMeta != null && hintMetaText != null) hintMeta.setText(hintMetaText);
        hintMeta = null;
        hintMetaText = null;
    }

    // ---------------------------------------------------------------- network


    private void updateNetwork(NetworkCapabilities caps) {
        boolean online = caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
        if (online) AdbClient.ensureDaemonAsync(this, Boolean.FALSE.equals(wasOnline), null);
        // Back online after being offline: whatever failed meanwhile is fetched now, not at its next retry.
        if (online && Boolean.FALSE.equals(wasOnline)) {
            weather.networkBack();
            trending.networkBack();
            cricket.networkBack();
            football.networkBack();
            bing.networkBack();
            refreshOnline();
        }
        wasOnline = online;
    }

    // ---------------------------------------------------------------- lifecycle

    private void register(BroadcastReceiver r, IntentFilter f) {
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, RECEIVER_EXPORTED);
        else registerReceiver(r, f);
    }

    private long lastEntranceAnimAt;

    private void animateHomeEntrance() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastEntranceAnimAt < 400) return;
        lastEntranceAnimAt = now;
        if (page != null) {
            page.animate().cancel();
            page.setScaleX(1.0f);
            page.setScaleY(1.0f);
            page.setAlpha(1.0f);
        }
        snapRing();
        if (ring != null) {
            ring.animate().cancel();
            ring.setAlpha(1f);
        }
    }

    @Override
    protected void onRestart() {
        super.onRestart();
        if (prefs != null && prefs.getBoolean("open_animation", true)) {
            overridePendingTransition(R.anim.home_enter, R.anim.home_exit);
            animateHomeEntrance();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        ServiceRepair.restore(this);  // a force stop switched the accessibility service off: put it back
        AdbClient.ensureDaemonAsync(this);
        IntentFilter t = new IntentFilter(Intent.ACTION_TIME_TICK);
        t.addAction(Intent.ACTION_TIME_CHANGED);
        t.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        register(timeReceiver, t);
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        netCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) { runOnUiThread(() -> updateNetwork(c)); }
            @Override public void onLost(Network n) { runOnUiThread(() -> updateNetwork(null)); }
        };
        cm.registerDefaultNetworkCallback(netCallback);
        if (wasOnline == null) {
            Network active = cm.getActiveNetwork();
            updateNetwork(active == null ? null : cm.getNetworkCapabilities(active));
        }

        systemMenus.askPermissionsOnce();
        weatherLine = weather.cached();
        updateInfo();
        if (appsDirty) {
            appsDirty = false;
            reloadApps();
        }
        // Restore visible card bitmaps immediately; defer offscreen channel rows until after the entrance animation.
        if (zone == Z_GRID || pageSpring.target + (root != null ? root.getHeight() : 1080) >= px(gridTopDp() - 120)) {
            ensureGridBannersLoaded();
        }
        if (forYou && !rowPicks.isEmpty()) updatePickImages(picksRow.anchor());
        if (!chanCards.isEmpty()) {
            channelsUi.updateRowImages(0, chanCol.length > 0 ? chanCol[0] : 0);
        }
        root.removeCallbacks(restoreOffscreenChanImages);
        if (chanCards.size() > 1) {
            root.postDelayed(restoreOffscreenChanImages, 320);
        }
        // Defer TvProvider SQLite queries and network checks by 320 ms when returning from an app so the 150 ms
        // entrance animation renders at a locked 60 fps and the exiting video player has time to pause and write its position.
        boolean warmResume = !recentPicks.isEmpty() || !watchNextPicks.isEmpty();
        root.removeCallbacks(rereadWatchNext);
        if (warmResume) {
            root.postDelayed(rereadWatchNext, 320);
        } else {
            refreshWatchNext();
        }
        wallpaper.load();
        final boolean needSaved = matches.isEmpty() || footballMatches.isEmpty() || trendPicks.isEmpty() || indiaPicks.isEmpty();
        if (needSaved) {
            background.execute(() -> {
                List<Cricket.Match> saved = matches.isEmpty() ? cricket.cached() : Collections.emptyList();
                List<Cricket.Match> savedFootball = footballMatches.isEmpty() ? football.cached() : Collections.emptyList();
                final boolean needTrend = trendPicks.isEmpty() || indiaPicks.isEmpty();
                final List<Trending.Pick> savedTrend = needTrend ? trending.cached(Trending.TRENDING) : null;
                final List<Trending.Pick> savedIndia = needTrend ? trending.cached(Trending.INDIA) : null;
                runOnUiThread(() -> {
                    if (matches.isEmpty() && !saved.isEmpty()) onMatches(saved);
                    if (footballMatches.isEmpty() && !savedFootball.isEmpty()) onFootball(savedFootball);
                    if (needTrend && savedTrend != null && savedIndia != null) {
                        trendPicks = savedTrend;
                        indiaPicks = savedIndia;
                        backToTrending();
                    }
                    if (!warmResume) refreshOnline();
                });
            });
        }
        RecentStore.setOnChange(onRecentChanged);
        if (watchlistVersion != WatchlistStore.version()) refreshWatchlist();
        WatchlistStore.setOnChange(onWatchlistChanged);
        getContentResolver().registerContentObserver(TvContract.WatchNextPrograms.CONTENT_URI, true, watchNextChanged);
        getContentResolver().registerContentObserver(TvContract.PreviewPrograms.CONTENT_URI, true, rowsChanged);
    }

    private final Runnable restoreOffscreenChanImages = () -> {
        for (int r = 1; r < chanCards.size(); r++) {
            channelsUi.updateRowImages(r, r < chanCol.length ? chanCol[r] : 0);
        }
    };

    private final Runnable rereadRecent = () -> {
        background.execute(() -> {
            List<Trending.Pick> wn = new ArrayList<>(watchNextPicks);
            List<Trending.Pick> merged = continuePicks(RecentStore.load(this), wn);
            runOnUiThread(() -> applyContinueUpdate(merged));
        });
    };
    private int watchlistVersion = -1;
    private final Runnable onWatchlistChanged = () -> runOnUiThread(() -> { if (inFront) refreshWatchlist(); });
    private final Runnable onRecentChanged = () -> {
        root.removeCallbacks(rereadRecent);
        root.postDelayed(rereadRecent, 80);
    };

    /** Apps update Watch Next right after you leave them: reread once their exit write settles. */
    private final android.database.ContentObserver watchNextChanged = new android.database.ContentObserver(new android.os.Handler(android.os.Looper.getMainLooper())) {
        @Override public void onChange(boolean selfChange) {
            root.removeCallbacks(rereadWatchNext);
            root.postDelayed(rereadWatchNext, 400);
        }
    };
    private final Runnable rereadWatchNext = this::refreshWatchNext;

    /** At most this often for apps' rows: they change far more often than Watch Next, in bursts, card by card. */
    private static final long ROWS_MIN_GAP_MS = 60_000, ROWS_SETTLE_MS = 5_000;
    private long rowsReadAt;
    private boolean rowsReadWaiting;

    /** An app changed its row (Netflix marks what you're watching on it): reread once it settles. */
    private final android.database.ContentObserver rowsChanged = new android.database.ContentObserver(new android.os.Handler(android.os.Looper.getMainLooper())) {
        @Override public void onChange(boolean selfChange) {
            if (rowsReadWaiting) return;
            rowsReadWaiting = true;
            root.postDelayed(rereadRows, Math.max(ROWS_SETTLE_MS, rowsReadAt + ROWS_MIN_GAP_MS - android.os.SystemClock.elapsedRealtime()));
        }
    };
    private final Runnable rereadRows = () -> {
        rowsReadWaiting = false;
        rowsReadAt = android.os.SystemClock.elapsedRealtime();
        Log.i(TAG, "Apps' rows changed: rereading");
        refreshWatchNext();
    };

    @Override
    protected void onStop() {
        super.onStop();
        RecentStore.setOnChange(null);
        WatchlistStore.setOnChange(null);
        root.removeCallbacks(rereadRecent);
        root.removeCallbacks(applyAmbient);
        root.removeCallbacks(applyAccent);
        if (accentAnim != null) accentAnim.cancel();
        root.removeCallbacks(restoreOffscreenChanImages);
        root.removeCallbacks(deferredReloadApps);
        getContentResolver().unregisterContentObserver(watchNextChanged);
        getContentResolver().unregisterContentObserver(rowsChanged);
        root.removeCallbacks(rereadWatchNext);
        root.removeCallbacks(rereadRows);
        root.removeCallbacks(deferredRefreshOnline);
        rowsReadWaiting = false;
        unregisterReceiver(timeReceiver);
        getSystemService(ConnectivityManager.class).unregisterNetworkCallback(netCallback);
        releaseBackgroundMemory();
    }

    /**
     * Because SleepService is bound as an AccessibilityService in this same process, Android keeps com.bhuvan.velora
     * at perceptible priority (oom_adj=100) and never sends TRIM_MEMORY_COMPLETE when another app opens. Free our
     * offscreen decoded card cache, unload offscreen All apps banners, detach offscreen card ImageViews, and release
     * the OpenGL window surfaces and Skia scratch caches (TRIM_MEMORY_UI_HIDDEN) so 4K Dolby Vision players
     * (Nuvio, Stremio) have maximum physical RAM without zram swap thrashing.
     */
    private void releaseBackgroundMemory() {
        ImageStore.trimToSize(768 * 1024);
        // Unload offscreen All apps grid banners and keep only the dock apps in AppEntry's memory cache.
        for (View t : gridTiles) {
            ImageView img = t.findViewWithTag("appImg");
            if (img != null && img.getDrawable() != null) img.setImageDrawable(null);
        }
        Set<String> keepPkgs = new HashSet<>();
        for (int i = 0; i < Math.min(dockCount, apps.size()); i++) keepPkgs.add(apps.get(i).pkg);
        for (int i = dockCount; i < apps.size(); i++) apps.get(i).unload();
        AppEntry.trimCacheExcept(keepPkgs);
        // Drop cached card views for inactive tabs.
        for (java.util.Iterator<Map.Entry<Integer, List<View>>> it = rowViews.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Integer, List<View>> e = it.next();
            if (e.getKey() != tabIdx) {
                rowSigs.remove(e.getKey());
                it.remove();
            }
        }
        int pickAnchor = picksRow.anchor();
        for (int i = 0; i < picksRow.getChildCount(); i++) {
            if (Math.abs(i - pickAnchor) <= 3) continue;
            View item = picksRow.getChildAt(i);
            ImageView back = item.findViewWithTag("backdrop"), poster = item.findViewWithTag("poster");
            if (back != null && back.getTag(R.id.img_state) != null) {
                back.setImageDrawable(null);
                back.setTag(R.id.img_state, null);
            }
            if (poster != null && poster.getTag(R.id.img_state) != null) {
                poster.setImageDrawable(null);
                poster.setTag(R.id.img_state, null);
            }
        }
        for (int r = 0; r < chanCards.size(); r++) {
            List<View> row = chanCards.get(r);
            for (int c = 0; c < row.size(); c++) {
                View card = row.get(c);
                if (!(card.getTag() instanceof File)) continue;
                ImageView img = card.findViewWithTag("chanArt");
                if (img != null && img.getDrawable() != null) {
                    img.setImageDrawable(null);
                    img.setTag(R.id.img_state, null);
                }
            }
        }
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            Object inst = wmg.getMethod("getInstance").invoke(null);
            wmg.getMethod("trimMemory", int.class).invoke(inst, android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN);
        } catch (Throwable ignored) { }
    }

    private final Runnable deferredRefreshOnline = this::refreshOnline;
    private final Runnable deferredReloadApps = () -> {
        if (!inFront || moving) return;
        if (appsOrder() == ORDER_RECENT && !recentSig.equals(String.join(",", RecentApps.all(this)))) {
            String focused = zone == Z_GRID && dockCount + gridIdx < apps.size() ? apps.get(dockCount + gridIdx).pkg : null;
            reloadApps();
            int at = focused == null ? -1 : indexOf(focused);
            if (at >= dockCount) focusGrid(at - dockCount);
            return;
        }
        final Set<String> currentPkgs = new HashSet<>();
        for (AppEntry a : apps) if (!a.isVirtual()) currentPkgs.add(a.pkg);
        final Set<String> hidden = hiddenApps();
        final boolean includePhone = prefs.getBoolean("phone_apps", true);
        final String selfPkg = getPackageName();
        background.execute(() -> {
            Set<String> installed = new HashSet<>();
            for (ResolveInfo ri : pm.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER), 0)) {
                String p = ri.activityInfo.packageName;
                if (!p.equals(selfPkg) && !hidden.contains(p)) installed.add(p);
            }
            if (includePhone) {
                for (ResolveInfo ri : pm.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)) {
                    String p = ri.activityInfo.packageName;
                    if (!p.equals(selfPkg) && !hidden.contains(p)) installed.add(p);
                }
            }
            if (installed.equals(currentPkgs)) return;
            runOnUiThread(() -> {
                if (!inFront || moving) return;
                for (String p : currentPkgs) if (!installed.contains(p)) AppEntry.evict(p);
                String focused = zone == Z_GRID && dockCount + gridIdx < apps.size() ? apps.get(dockCount + gridIdx).pkg : null;
                reloadApps();
                int at = focused == null ? -1 : indexOf(focused);
                if (at >= dockCount) focusGrid(at - dockCount);
            });
        });
    };

    @Override
    protected void onResume() {
        super.onResume();
        TvUi.onResume(this);
        if (!WatchService.isConnected()) {
            background.execute(() -> {
                if (systemMenus.notificationAccess()) {
                    try {
                        android.service.notification.NotificationListenerService.requestRebind(
                                new android.content.ComponentName(this, WatchService.class));
                    } catch (Exception ignored) { }
                }
            });
        }
        if (!"New Releases".contentEquals(tabs[TAB_INDIA].getText())) {
            tabs[TAB_INDIA].setText("New Releases");
        }
        inFront = true;
        resumed = true;
        ScoreCard.homeShowing(true);
        root.post(this::snapRing);
        // Give Android time to bind the service after Velora (re)starts before calling it stopped.
        root.removeCallbacks(checkService);
        root.postDelayed(checkService, 6000);
        root.removeCallbacks(deferredRefreshOnline);
        root.postDelayed(deferredRefreshOnline, 350);
        root.removeCallbacks(deferredReloadApps);
        if (zone == Z_GRID) {
            deferredReloadApps.run();
        } else {
            root.postDelayed(deferredReloadApps, 500);
        }
    }

    /** Is the accessibility service down when it should be up? Switch it off and on if we may; else say so. */
    private final Runnable checkService = () -> {
        boolean stopped = ServiceRepair.stopped(this, SleepService.class);
        if (stopped && !rebindTried && ServiceRepair.canRepair(this)) {
            rebindTried = true;
            ServiceRepair.rebind(this, SleepService.class);
            root.postDelayed(this.checkService, 5000);
            return;
        }
        if (!stopped) rebindTried = false;
        serviceStopped = stopped;
        showServiceNote();
    };

    void showServiceNote() {
        boolean show = serviceStopped && moveHint.getVisibility() != View.VISIBLE;
        if (serviceNote == null) {
            if (!show) return;
            serviceNote = new TextView(this);
            serviceNote.setText("Home, Turn off and Remote keys stopped working  ·  Control Center → Fix");
            serviceNote.setTextSize(13);
            serviceNote.setTypeface(outfit(400));
            serviceNote.setGravity(android.view.Gravity.CENTER);
            serviceNote.setPadding(px(16), 0, px(16), 0);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(28),
                    android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL);
            lp.topMargin = px(6);
            ViewGroup parent = (ViewGroup) moveHint.getParent();
            parent.addView(serviceNote, parent.indexOfChild(moveHint), lp);
        }
        serviceNote.setTextColor(theme.text);
        serviceNote.setBackground(glassSurface(serviceNote, 14, true));
        serviceNote.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    /** True from onResume to onPause: lets SleepService skip a second "open Velora" when it's already in front. */
    static volatile boolean resumed;

    /** The OK or Back button that went down while Velora was in front (0: none), so only its release counts. */
    private int pressedHere;

    @Override
    protected void onPause() {
        TvUi.onPause(this);
        super.onPause();
        exitCleanViewImmediate();
        pressedHere = 0;
        SleepService.learn(null);
        inFront = false;
        resumed = false;
        ScoreCard.homeShowing(false);
    }

    private long lastOnlineCheckAt;

    /**
     * Network refreshes (cricket, weather, picks) run only while the home screen is the app in front and the TV's
     * display is on: never behind another app, under the screensaver, or in standby. Each also has its own interval.
     */
    void refreshOnline() {
        android.os.PowerManager power = getSystemService(android.os.PowerManager.class);
        if (!inFront || !hasWindowFocus() || power == null || !power.isInteractive()) {
            Log.i(TAG, "Refresh skipped: " + (!inFront ? "another app in front" : !hasWindowFocus() ? "screensaver or dialog on top" : "display off"));
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastOnlineCheckAt < 2_000) return;
        lastOnlineCheckAt = now;
        if (!settings.scores().equals("off") && !settings.scores().equals("football")) cricket.refreshIfStale(this::onMatches);
        if (settings.scores().equals("both") || settings.scores().equals("football")) football.refreshIfStale(this::onFootball);
        weather.refreshIfStale(this::onWeather);
        if (prefs.getBoolean("bing_wallpaper", false)) bing.refreshIfStale(wallpaper::load);
        wallpaper.nextFromFolder(null);  // no network needed, but the same moments: a new day's picture while you can see it
        if (forYou) trending.refreshIfStale(this::onPicks);
        // Just updated: what's new, once (showNewsCard checks again when it's time).
        if (zone != Z_MENU && WhatsNew.due(this, prefs)) root.postDelayed(systemMenus::showNewsCard, 1500);
        // Once a day: is there a newer Velora? Said once per version.
        background.execute(() -> {
            boolean news = SelfUpdate.checkIfStale(this);
            runOnUiThread(() -> {
                systemMenus.onUpdates();
                if (news) Toast.makeText(this, "Velora " + SelfUpdate.available(this) + " is out: the bell, top right, installs it",
                        Toast.LENGTH_LONG).show();
            });
        });
        RecentStore.upgradeArtwork(this, prefs.getBoolean("youtube_art", false), () -> {
            // Resolved YouTube video IDs (and sharp thumbnails if enabled): update Continue and live cards in place.
            background.execute(() -> {
                List<Trending.Pick> wn = new ArrayList<>(watchNextPicks);
                List<Trending.Pick> fresh = RecentStore.load(this);
                List<Trending.Pick> merged = continuePicks(fresh, wn);
                runOnUiThread(() -> {
                    for (Trending.Pick f : fresh) {
                        if (f.intentUri == null) continue;
                        for (Trending.Pick rp : rowPicks) {
                            if (rp.id == f.id && "recent".equals(rp.kind)) rp.intentUri = f.intentUri;
                        }
                        for (Channels.Channel ch : chanRows) {
                            for (Trending.Pick cp : ch.items) {
                                if (cp.id == f.id && "recent".equals(cp.kind)) cp.intentUri = f.intentUri;
                            }
                        }
                    }
                    recentPicks = merged;
                    if (tabIdx == 0 && zone != Z_PICKS) buildPicksRow(0);
                    channelsUi.refresh();
                });
            });
        });
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // The screensaver or a system dialog took the screen, or gave it back.
        if (hasFocus) {
            root.removeCallbacks(deferredRefreshOnline);
            root.postDelayed(deferredRefreshOnline, 350);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if ((!inFront || !resumed) && prefs != null && prefs.getBoolean("open_animation", true)) {
            overridePendingTransition(R.anim.home_enter, R.anim.home_exit);
            animateHomeEntrance();
        }
        // backup-settings.sh: write files/velora-backup.json for it to pull. restore-settings.sh: start again, so
        // onCreate applies the file it pushed.
        if (intent.getBooleanExtra("velora_backup", false) && isTrustedCliIntent()) {
            Toast.makeText(this, Backup.save(this) ? "Settings backed up" : "Couldn't back up the settings", Toast.LENGTH_SHORT).show();
            return;
        }
        if (intent.getBooleanExtra("velora_restore", false) && isTrustedCliIntent()) {
            recreate();
            return;
        }
        String dropRecent = intent.getStringExtra("velora_drop_recent");
        if (dropRecent != null && !dropRecent.isEmpty() && isTrustedCliIntent()) {
            RecentStore.removeTitleContaining(this, intent.getStringExtra("velora_drop_pkg"), dropRecent);
            return;
        }
        SleepService.learn(null);  // Home while "Waiting for a button…": stop listening
        exitCleanViewImmediate();
        // Home: back to the dock at the top, on the Continue tab.
        if (menuMoving) settings.endMenuMove(false);
        if (zone == Z_MENU) {
            menuScroll.setVisibility(View.GONE);
            if (menuMode == MENU_CHANNELS && channelsEdited) channelsUi.refresh();
            menuMode = MENU_PLAIN;
            zone = Z_TOP;
        }
        endMove(false);
        int def = defaultTab();
        if (tabIdx != def && !picksFor(def).isEmpty()) {
            tabIdx = def;
            buildPicksRow(0);
        }
        if (zone != Z_DOCK || focusedView != (dockIdx < dockTiles.size() ? dockTiles.get(dockIdx) : null)) {
            focusDock(dockIdx);
        }
        String open = intent.getStringExtra(RemoteKeys.EXTRA_OPEN);
        if (RemoteKeys.RECENTS.equals(open)) root.post(settings::openRecents);
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_BACKGROUND || level == TRIM_MEMORY_RUNNING_CRITICAL) {
            ImageStore.evictAll();
            if (backdrop != null) backdrop.trimTransient();
        }
    }

    @Override
    protected void onDestroy() {
        Updates.setListener(null);
        java.lang.ref.WeakReference<HomeActivity> ref = activeRef;
        if (ref != null && ref.get() == this) activeRef = null;
        if (packageReceiverRegistered) {
            packageReceiverRegistered = false;
            try { unregisterReceiver(packageReceiver); } catch (IllegalArgumentException ignored) { }
        }
        super.onDestroy();
    }
}
