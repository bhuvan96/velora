package com.bhuvan.velora;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.LruCache;
import android.util.SparseArray;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Isolated TiviMate-style Live TV guide and HLS player. Holds 0 bytes of Home RAM when closed,
 * releases all logos/streams in onStop/onDestroy, and shares Velora' 960x540 dp layout scale.
 */
public final class LiveTvActivity extends Activity {
    private static final String TAG = "GlassLiveTV";
    private static final String RAW = "https://raw.githubusercontent.com/jyotiprakash101/nuvio-livetv/data/";
    private static final String PREF_FILE = "livetv";
    private static final String P_CC = "country", P_CAT = "cat_", P_LANG = "lang_",
            P_SRC = "src", P_FAV = "favs", P_LAST = "last_ch", P_EN = "english_guide";
    static final String EXTRA_COUNTRY = "country", EXTRA_CHANNEL = "channel", EXTRA_AUTOPLAY = "autoplay";
    private static final long STALE_CACHE_MS = 14L * 24 * 60 * 60 * 1000;

    static void openChannel(Context ctx, String cc, String channelKey, boolean autoPlay) {
        Intent i = new Intent(ctx, LiveTvActivity.class);
        if (cc != null) i.putExtra(EXTRA_COUNTRY, cc);
        if (channelKey != null) i.putExtra(EXTRA_CHANNEL, channelKey);
        i.putExtra(EXTRA_AUTOPLAY, autoPlay);
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (!(ctx instanceof Activity)) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(i);
    }

    static File logoCacheFile(Context c, String url) {
        if (c == null || url == null || url.isEmpty()) return null;
        try {
            File dir = new File(c.getCacheDir(), "livetv/logos");
            return new File(dir, sha1(url) + ".img");
        } catch (Exception e) {
            return null;
        }
    }
    private static final long TOUCH_INTERVAL_MS = 24L * 60 * 60 * 1000;

    private static final int ACCENT = 0xFFF5A623;
    private static final int INK = 0xFF111216;
    private static final int TEXT = 0xFFF5F5F7;
    private static final int TEXT2 = 0xFFA1A1A6;
    private static final int GRID = 0, PLAYER = 1, OVERLAY = 2;

    private static final Map<String, String> SOURCES = new LinkedHashMap<>();
    private static final Map<String, String> LANGS = new LinkedHashMap<>();
    private static final Pattern TAG_STRIP = Pattern.compile(
            "\\s*(\\((\\d{3,4}p|geo-?blocked|not 24/7)[^)]*\\)|\\[(geo-?blocked|not 24/7)[^\\]]*\\])",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RES_PAT = Pattern.compile("RESOLUTION=(\\d+)x(\\d+)");
    private static final Pattern BW_PAT = Pattern.compile("[^-]BANDWIDTH=(\\d+)");

    static {
        String[] s = {
                "samsung", "Samsung TV Plus", "pluto", "Pluto TV", "roku", "Roku Channel",
                "freetv", "Free-TV", "validated", "Validated list", "online", "Health-checked", "iptv", "iptv-org"
        };
        for (int i = 0; i < s.length; i += 2) SOURCES.put(s[i], s[i + 1]);

        String[] l = {
                "hin", "Hindi", "eng", "English", "tel", "Telugu", "tam", "Tamil", "kan", "Kannada",
                "mal", "Malayalam", "ben", "Bengali", "mar", "Marathi", "guj", "Gujarati", "pan", "Punjabi",
                "urd", "Urdu", "ori", "Odia", "asm", "Assamese", "bho", "Bhojpuri", "nep", "Nepali",
                "spa", "Spanish", "fra", "French", "ara", "Arabic", "deu", "German", "por", "Portuguese"
        };
        for (int i = 0; i < l.length; i += 2) LANGS.put(l[i], l[i + 1]);
    }

    static final class Prog {
        long s, e;
        String t, desc, sub, cat;
    }

    static final class Ch {
        String cc, id, name, logo;
        String[] cats = new String[0], langs = new String[0], srcs = new String[0];
        boolean works, guide, full;
        JSONArray streams;
        int num;
        List<Prog> progs = new ArrayList<>();

        String key() { return cc + ":" + id; }
    }

    private float dp;
    private final ExecutorService io = Work.pool(2, "LiveTv");
    private final ExecutorService tuneExec = Work.single("LiveTvTune");
    private java.util.concurrent.Future<?> tuneFuture;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LruCache<String, Bitmap> logos = new LruCache<String, Bitmap>(2 * 1024 * 1024) {
        @Override protected int sizeOf(String k, Bitmap b) { return b.getByteCount(); }
    };
    private final Map<String, List<Consumer<Bitmap>>> activeLogoLoads = new HashMap<>();

    private SharedPreferences prefs;
    private final List<Ch> all = new ArrayList<>();
    private final List<Ch> rows = new ArrayList<>();
    private final Map<String, String> catNames = new HashMap<>();
    private final Map<String, String[]> countries = new LinkedHashMap<>();
    private Set<String> favs = new HashSet<>();
    private String country = "in", cat = "all", lang = "all", srcF = "working";
    private boolean englishGuide = true;
    private volatile boolean cachePruned;
    private EpgTranslator translator;
    private int loadToken, playToken;

    private int mode = GRID;
    private FrameLayout root, videoBox;
    private VideoView video;
    private LinearLayout panel, chipBar, middle, info, menu, banner;
    private ScrollView dropScroll;
    private LinearLayout drop;
    private View previewHole, iBar, iBarFill, bFill;
    private EpgGrid grid;
    private TextView chipCc, chipCat, chipLang, chipSrc, chipCount, clock, status;
    private TextView iChan, iTitle, iMeta, iDesc, iNext;
    private TextView bChan, bTitle, bTime, bNext, bHint;
    private ImageView iLogo, bLogo;
    private TextView openChip;

    private Ch playing;
    private int streamIdx;
    private String playingQuality;
    private String pendingCh;
    private boolean autoWatchPending, keepModeOnRestart;
    private boolean okDown;

    private final Runnable previewTask = this::previewFocused;
    private final Runnable infoTask = this::loadFullForFocus;
    private final Runnable hideBanner = () -> banner.animate().alpha(0f).setDuration(250).start();
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            clock.setText(fmtTime(System.currentTimeMillis() / 1000));
            grid.invalidate();
            updateInfo();
            main.postDelayed(this, 30_000);
        }
    };

    /** Normalizes layout density to Velora's fixed 960 x 540 dp coordinate system. */
    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(TvUi.attachBaseContext(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        dp = getResources().getDisplayMetrics().density;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setBackgroundDrawable(null);

        prefs = getSharedPreferences(PREF_FILE, MODE_PRIVATE);
        favs = new HashSet<>(prefs.getStringSet(P_FAV, Collections.emptySet()));
        country = prefs.getString(P_CC, "in");
        srcF = prefs.getString(P_SRC, "working");
        englishGuide = prefs.getBoolean(P_EN, true);
        translator = new EpgTranslator(this, this::onTranslationsUpdated);
        loadCountryFilters();
        applyLaunchIntent(getIntent());

        buildUi();
        loadData();
    }

    private boolean applyLaunchIntent(Intent i) {
        if (i == null) return false;
        String ch = i.getStringExtra(EXTRA_CHANNEL);
        String cc = i.getStringExtra(EXTRA_COUNTRY);
        boolean auto = i.getBooleanExtra(EXTRA_AUTOPLAY, false);
        boolean countryChanged = false;
        if (cc != null && !cc.isEmpty() && !cc.equals(country)) {
            country = cc;
            prefs.edit().putString(P_CC, country).apply();
            loadCountryFilters();
            countryChanged = true;
        }
        if (ch != null && !ch.isEmpty()) {
            pendingCh = ch;
            autoWatchPending = auto;
            if (auto) keepModeOnRestart = true;
        }
        return countryChanged;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        boolean ccChanged = applyLaunchIntent(intent);
        if (ccChanged) {
            all.clear();
            rows.clear();
            grid.setRows(rows);
            updateChips();
            loadData();
        } else if (pendingCh != null) {
            if (!all.isEmpty()) focusPending(true);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        TvUi.onResume(this);
        if (prefs != null) {
            Set<String> diskFavs = new HashSet<>(prefs.getStringSet(P_FAV, Collections.emptySet()));
            if (!diskFavs.equals(favs)) {
                favs = diskFavs;
                if ("fav".equals(cat)) applyGroup();
                else grid.invalidate();
                updateInfo();
            }
        }
        main.removeCallbacks(tick);
        main.post(tick);
    }

    @Override protected void onPause() {
        TvUi.onPause(this);
        super.onPause();
        main.removeCallbacks(tick);
    }

    @Override
    protected void onStop() {
        super.onStop();
        main.removeCallbacks(previewTask);
        main.removeCallbacks(infoTask);
        main.removeCallbacks(hideBanner);
        stopVideo();
        if (playing != null) prefs.edit().putString(P_LAST, playing.key()).apply();
        if (translator != null) translator.flushCacheAsync();
    }

    @Override
    protected void onRestart() {
        super.onRestart();
        if (keepModeOnRestart) {
            keepModeOnRestart = false;
            return;
        }
        if (mode != GRID) setMode(GRID);
        schedulePreview(600);
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_BACKGROUND || level == TRIM_MEMORY_RUNNING_CRITICAL) {
            logos.evictAll();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (tuneFuture != null) {
            tuneFuture.cancel(true);
            tuneFuture = null;
        }
        tuneExec.shutdownNow();
        if (translator != null) translator.close();
        activeLogoLoads.clear();
        logos.evictAll();
        io.shutdownNow();
    }

    private int px(float v) { return Math.round(v * dp); }
    private float pxf(float v) { return v * dp; }

    private Typeface outfit(int weight) {
        return TvUi.outfit(this, weight);
    }

    private TextView label(String txt, float sp, int weight, int color) {
        TextView t = new TextView(this);
        t.setText(txt);
        t.setTextSize(sp);
        t.setTypeface(outfit(weight));
        t.setTextColor(color);
        return t;
    }

    private static GradientDrawable rounded(int fill, int stroke, float rPx, float strokePx) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(rPx);
        g.setColor(fill);
        if (stroke != 0) g.setStroke(Math.max(1, Math.round(strokePx)), stroke);
        return g;
    }

    private static LinearLayout.LayoutParams lp(int wPx, int hPx, int lPx, int tPx, int rPx, int bPx) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(wPx, hPx);
        p.setMargins(lPx, tPx, rPx, bPx);
        return p;
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF07080B);
        root.setFocusable(true);
        setContentView(root);

        videoBox = new FrameLayout(this);
        videoBox.setBackgroundColor(0xFF000000);
        video = new VideoView(this);
        video.setFocusable(false);
        video.setFocusableInTouchMode(false);
        videoBox.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        status = label("", 13, 500, 0xCCFFFFFF);
        status.setGravity(Gravity.CENTER);
        status.setPadding(px(16), 0, px(16), 0);
        videoBox.addView(status, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        root.addView(videoBox, new FrameLayout.LayoutParams(1, 1));

        video.setOnPreparedListener(mp -> {
            status.setText("");
            mp.setLooping(false);
        });
        video.setOnErrorListener((mp, what, extra) -> {
            nextStream();
            return true;
        });
        video.setOnCompletionListener(mp -> {
            if (playing != null) play(playing, streamIdx);
        });
        video.setOnInfoListener((mp, what, extra) -> {
            if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) status.setText("Buffering…");
            else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END
                    || what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) status.setText("");
            return false;
        });

        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        root.addView(panel, new FrameLayout.LayoutParams(-1, -1));

        int edge = px(32);
        chipBar = new LinearLayout(this);
        chipBar.setGravity(Gravity.CENTER_VERTICAL);
        chipBar.setPadding(edge, px(16), edge, px(10));

        TextView badge = label("●  LIVE TV", 10.5f, 600, 0xFFFF5A5A);
        badge.setLetterSpacing(0.10f);
        chipBar.addView(badge);

        chipCc = filterChip();
        chipBar.addView(chipCc, lp(-2, -2, px(14), 0, 0, 0));
        chipCat = filterChip();
        chipBar.addView(chipCat, lp(-2, -2, px(8), 0, 0, 0));
        chipLang = filterChip();
        chipBar.addView(chipLang, lp(-2, -2, px(8), 0, 0, 0));
        chipSrc = filterChip();
        chipBar.addView(chipSrc, lp(-2, -2, px(8), 0, 0, 0));

        TextView chipSearch = label("🔍 Search", 11.5f, 600, TEXT);
        chipSearch.setPadding(px(12), px(6), px(12), px(6));
        chipSearch.setFocusable(true);
        chipSearch.setBackground(rounded(0x1EFFFFFF, 0x26FFFFFF, pxf(16), pxf(1)));
        chipSearch.setOnFocusChangeListener((v, has) -> {
            chipSearch.setBackground(rounded(has ? TEXT : 0x1EFFFFFF, has ? 0 : 0x26FFFFFF, pxf(16), pxf(1)));
            chipSearch.setTextColor(has ? INK : TEXT);
        });
        chipSearch.setOnClickListener(v -> SearchActivity.open(this, null, SearchActivity.FILTER_LIVETV));
        chipBar.addView(chipSearch, lp(-2, -2, px(8), 0, 0, 0));

        chipCount = label("", 11, 500, 0x80FFFFFF);
        chipBar.addView(chipCount, lp(-2, -2, px(12), 0, 0, 0));
        chipBar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));

        clock = label("", 14, 600, TEXT);
        chipBar.addView(clock);
        panel.addView(chipBar, new LinearLayout.LayoutParams(-1, -2));

        middle = new LinearLayout(this);
        middle.setOrientation(LinearLayout.HORIZONTAL);
        middle.setPadding(edge, 0, edge, px(6));
        panel.addView(middle, new LinearLayout.LayoutParams(-1, -2));

        info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        info.setPadding(0, 0, px(18), 0);
        middle.addView(info, new LinearLayout.LayoutParams(0, -1, 1f));

        LinearLayout chRow = new LinearLayout(this);
        chRow.setGravity(Gravity.CENTER_VERTICAL);
        iLogo = new ImageView(this);
        iLogo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        chRow.addView(iLogo, new LinearLayout.LayoutParams(px(38), px(22)));
        iChan = label("", 11.5f, 600, 0xB8FFFFFF);
        chRow.addView(iChan, lp(-2, -2, px(8), 0, 0, 0));
        info.addView(chRow, lp(-1, -2, 0, px(4), 0, 0));

        iTitle = label("Loading channels…", 20, 700, TEXT);
        iTitle.setMaxLines(2);
        iTitle.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(iTitle, lp(-1, -2, 0, px(8), 0, 0));

        iMeta = label("", 11.5f, 500, 0xB8FFFFFF);
        info.addView(iMeta, lp(-1, -2, 0, px(6), 0, 0));

        FrameLayout bar = new FrameLayout(this);
        iBar = bar;
        bar.setBackground(rounded(0x28FFFFFF, 0, pxf(2), 0));
        iBarFill = new View(this);
        iBarFill.setBackground(rounded(ACCENT, 0, pxf(2), 0));
        bar.addView(iBarFill, new FrameLayout.LayoutParams(0, -1));
        bar.setVisibility(View.INVISIBLE);
        info.addView(bar, lp(px(180), px(3.5f), 0, px(8), 0, 0));

        iDesc = label("", 11.5f, 400, TEXT2);
        iDesc.setMaxLines(3);
        iDesc.setEllipsize(TextUtils.TruncateAt.END);
        iDesc.setLineSpacing(pxf(2), 1f);
        info.addView(iDesc, lp(-1, -2, 0, px(8), 0, 0));

        iNext = label("", 11, 500, 0x80FFFFFF);
        iNext.setSingleLine(true);
        iNext.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(iNext, lp(-1, -2, 0, px(7), 0, 0));

        previewHole = new View(this);
        previewHole.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> {
            if (mode == GRID && (r - l) > 0 && (b - t) > 0) placePreview();
        });
        middle.addView(previewHole, new LinearLayout.LayoutParams(px(368), px(207)));

        grid = new EpgGrid(this);
        panel.addView(grid, new LinearLayout.LayoutParams(-1, 0, 1f));

        // Player full-screen info banner
        banner = new LinearLayout(this);
        banner.setOrientation(LinearLayout.HORIZONTAL);
        banner.setGravity(Gravity.CENTER_VERTICAL);
        banner.setPadding(px(22), px(16), px(22), px(16));
        banner.setBackground(rounded(0xE60B0D12, 0x36FFFFFF, pxf(18), pxf(1)));
        bLogo = new ImageView(this);
        bLogo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        banner.addView(bLogo, new LinearLayout.LayoutParams(px(64), px(40)));
        LinearLayout bt = new LinearLayout(this);
        bt.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams btlp = lp(0, -2, px(16), 0, 0, 0);
        btlp.weight = 1f;
        banner.addView(bt, btlp);
        bChan = label("", 11.5f, 600, 0xB8FFFFFF);
        bt.addView(bChan);
        bTitle = label("", 19, 700, TEXT);
        bTitle.setSingleLine(true);
        bTitle.setEllipsize(TextUtils.TruncateAt.END);
        bt.addView(bTitle, lp(-1, -2, 0, px(3), 0, 0));
        FrameLayout bb = new FrameLayout(this);
        bb.setBackground(rounded(0x33FFFFFF, 0, pxf(2), 0));
        bFill = new View(this);
        bFill.setBackground(rounded(ACCENT, 0, pxf(2), 0));
        bb.addView(bFill, new FrameLayout.LayoutParams(0, -1));
        bt.addView(bb, lp(px(250), px(3), 0, px(7), 0, 0));
        LinearLayout nextRow = new LinearLayout(this);
        nextRow.setOrientation(LinearLayout.HORIZONTAL);
        bNext = label("", 11, 500, 0x99FFFFFF);
        bNext.setSingleLine(true);
        bNext.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(0, -2, 1f);
        nextRow.addView(bNext, nlp);
        bHint = label("▲▼ Zap  ·  OK Guide  ·  Hold OK Options", 10.5f, 400, 0x73FFFFFF);
        nextRow.addView(bHint, lp(-2, -2, px(12), 0, 0, 0));
        bt.addView(nextRow, lp(-1, -2, 0, px(6), 0, 0));
        bTime = label("", 12, 600, 0xCCFFFFFF);
        banner.addView(bTime, lp(-2, -2, px(16), 0, 0, 0));
        banner.setAlpha(0f);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        blp.setMargins(px(32), 0, px(32), px(22));
        root.addView(banner, blp);

        // Filter dropdown popover
        drop = new LinearLayout(this);
        drop.setOrientation(LinearLayout.VERTICAL);
        drop.setPadding(px(8), px(8), px(8), px(8));
        dropScroll = new ScrollView(this);
        dropScroll.setVerticalScrollBarEnabled(false);
        dropScroll.setBackground(rounded(0xF014161D, 0x38FFFFFF, pxf(16), pxf(1)));
        dropScroll.addView(drop);
        dropScroll.setVisibility(View.GONE);
        root.addView(dropScroll, new FrameLayout.LayoutParams(px(270), -2));

        // Channel options menu
        menu = new LinearLayout(this);
        menu.setOrientation(LinearLayout.VERTICAL);
        menu.setPadding(px(10), px(10), px(10), px(10));
        menu.setBackground(rounded(0xF014161D, 0x38FFFFFF, pxf(16), pxf(1)));
        menu.setVisibility(View.GONE);
        root.addView(menu, new FrameLayout.LayoutParams(px(310), -2, Gravity.CENTER));

        setMode(GRID);
        updateChips();
    }

    private TextView filterChip() {
        TextView t = label("", 11.5f, 600, TEXT);
        t.setPadding(px(12), px(6), px(12), px(6));
        t.setFocusable(true);
        t.setBackground(rounded(0x1EFFFFFF, 0x26FFFFFF, pxf(16), pxf(1)));
        t.setOnFocusChangeListener((v, has) -> {
            t.setBackground(rounded(has ? TEXT : 0x1EFFFFFF, has ? 0 : 0x26FFFFFF, pxf(16), pxf(1)));
            t.setTextColor(has ? INK : TEXT);
        });
        t.setOnClickListener(v -> openDrop(t));
        return t;
    }

    private void setMode(int m) {
        mode = m;
        boolean g = m == GRID;
        if (chipBar != null) chipBar.setVisibility(g ? View.VISIBLE : View.GONE);
        if (middle != null) middle.setVisibility(g ? View.VISIBLE : View.GONE);
        if (m == GRID) {
            panel.setVisibility(View.VISIBLE);
            panel.setBackground(null);
            root.setBackgroundColor(0xFF07080B);
            banner.animate().cancel();
            banner.setAlpha(0f);
            panel.post(this::placePreview);
        } else if (m == PLAYER) {
            panel.setVisibility(View.GONE);
            videoBox.setClipToOutline(false);
            videoBox.setLayoutParams(new FrameLayout.LayoutParams(-1, -1));
            showBanner();
        } else {
            panel.setVisibility(View.VISIBLE);
            panel.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                    new int[]{0xF207080B, 0xDF07080B, 0x7A07080B}));
            videoBox.setClipToOutline(false);
            videoBox.setLayoutParams(new FrameLayout.LayoutParams(-1, -1));
            banner.animate().cancel();
            banner.setAlpha(0f);
            if (playing != null) grid.focus(playing);
        }
        grid.invalidate();
    }

    private void placePreview() {
        if (mode != GRID || previewHole.getWidth() <= 0 || previewHole.getHeight() <= 0) return;
        int[] at = new int[2], rt = new int[2];
        previewHole.getLocationInWindow(at);
        root.getLocationInWindow(rt);
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(previewHole.getWidth(), previewHole.getHeight());
        p.leftMargin = at[0] - rt[0];
        p.topMargin = at[1] - rt[1];
        videoBox.setLayoutParams(p);
        final float rad = pxf(12);
        videoBox.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), rad); }
        });
        videoBox.setClipToOutline(true);
    }

    // ------------------------------------------------------------------ data & cache

    private File cacheFile(String name) {
        File dir = new File(getCacheDir(), "livetv");
        if (!dir.isDirectory()) dir.mkdirs();
        return new File(dir, name + ".json");
    }

    private void loadCountryFilters() {
        cat = prefs.getString(P_CAT + country, "all");
        lang = prefs.getString(P_LANG + country, "all");
    }

    private void loadData() {
        final String cc = country;
        final int token = ++loadToken;
        if (isDestroyed() || io.isShutdown()) return;
        io.execute(() -> {
            File fc = cacheFile("c_" + cc), fn = cacheFile("now_" + cc);
            File httpCache = new File(new File(getCacheDir(), "livetv"), "http");
            boolean appliedDisk = false;
            try {
                if (fc.isFile()) {
                    String c1 = readFile(fc);
                    String n1 = fn.isFile() ? readFile(fn) : null;
                    appliedDisk = true;
                    main.post(() -> { if (token == loadToken && !isFinishing()) applyData(cc, c1, n1); });
                }
            } catch (Exception ignored) { }

            try {
                Http.CachedResult rc = Http.getCached(httpCache, "c_" + cc, RAW + "c/" + cc + ".json",
                        7000, 10_000, null, 8 * 1024 * 1024);
                Http.CachedResult rn = Http.getCached(httpCache, "now_" + cc, RAW + "now/" + cc + ".json",
                        7000, 10_000, null, 8 * 1024 * 1024);
                if (!appliedDisk || !rc.fromCache || !rn.fromCache) {
                    writeFile(fc, rc.body);
                    writeFile(fn, rn.body);
                    main.post(() -> { if (token == loadToken && !isFinishing()) applyData(cc, rc.body, rn.body); });
                }
            } catch (Exception e) {
                Log.w(TAG, "feed load failed: " + e.getMessage());
                main.post(() -> {
                    if (token == loadToken && all.isEmpty() && !isFinishing()) {
                        iTitle.setText("Couldn't load channels");
                        iMeta.setText("Check internet connection or switch country above");
                    }
                });
            }

            if (countries.isEmpty()) {
                try {
                    File fCo = cacheFile("countries");
                    Http.CachedResult rCo = Http.getCached(httpCache, "countries", RAW + "countries.json",
                            7000, 10_000, null, 512 * 1024);
                    if (!rCo.fromCache || !fCo.isFile()) writeFile(fCo, rCo.body);
                    parseCountries(rCo.body);
                } catch (Exception e) {
                    File fCo = cacheFile("countries");
                    if (fCo.isFile()) try { parseCountries(readFile(fCo)); } catch (Exception ignored) { }
                }
            }
            if (catNames.isEmpty()) {
                try {
                    File fCa = cacheFile("categories");
                    Http.CachedResult rCa = Http.getCached(httpCache, "categories", RAW + "categories.json",
                            7000, 10_000, null, 512 * 1024);
                    if (!rCa.fromCache || !fCa.isFile()) writeFile(fCa, rCa.body);
                    parseCategories(rCa.body);
                } catch (Exception e) {
                    File fCa = cacheFile("categories");
                    if (fCa.isFile()) try { parseCategories(readFile(fCa)); } catch (Exception ignored) { }
                }
            }
            if (!cachePruned) {
                cachePruned = true;
                pruneStaleCache(cc);
            }
        });
    }

    private void pruneStaleCache(String activeCc) {
        File dir = new File(getCacheDir(), "livetv");
        if (!dir.isDirectory()) return;
        long cutoff = System.currentTimeMillis() - STALE_CACHE_MS;
        String keepC = "c_" + activeCc + ".json", keepNow = "now_" + activeCc + ".json";
        int pruned = 0;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                String n = f.getName();
                long lm = f.lastModified();
                if (lm <= 0 || lm >= cutoff) continue;
                boolean countryJson = (n.startsWith("c_") || n.startsWith("now_")) && n.endsWith(".json")
                        && !n.equals(keepC) && !n.equals(keepNow);
                if ((countryJson || n.endsWith(".tmp")) && f.delete()) pruned++;
            }
        }
        pruned += pruneLogoDir(new File(dir, "logos"));
        if (pruned > 0) Log.i(TAG, "Pruned " + pruned + " stale Live TV cache files");
    }

    private void parseCountries(String json) throws Exception {
        JSONObject o = new JSONObject(json);
        Map<String, String[]> m = new LinkedHashMap<>();
        List<String> keys = new ArrayList<>();
        for (Iterator<String> it = o.keys(); it.hasNext(); ) keys.add(it.next());
        Collections.sort(keys, (x, y) -> Integer.compare(
                o.optJSONObject(y).optInt("channels"), o.optJSONObject(x).optInt("channels")));
        for (String k : keys) {
            JSONObject c = o.optJSONObject(k);
            m.put(k, new String[]{
                    c.optString("flag"), c.optString("name"),
                    String.valueOf(c.optInt("channels")), String.valueOf(c.optInt("guide"))
            });
        }
        main.post(() -> {
            if (!isFinishing()) {
                countries.putAll(m);
                updateChips();
            }
        });
    }

    private void parseCategories(String json) throws Exception {
        JSONObject cats = new JSONObject(json);
        Map<String, String> m = new HashMap<>();
        for (Iterator<String> it = cats.keys(); it.hasNext(); ) {
            String k = it.next();
            m.put(k, cats.optString(k));
        }
        main.post(() -> {
            if (!isFinishing()) {
                catNames.putAll(m);
                updateChips();
            }
        });
    }

    private void applyData(String cc, String chJson, String nowJson) {
        try {
            if (!cc.equals(country)) return;
            Ch keepFocus = grid.sel();
            Map<String, Ch> old = new HashMap<>();
            for (Ch c : all) old.put(c.key(), c);

            JSONArray a = new JSONArray(chJson);
            JSONObject now = nowJson != null ? new JSONObject(nowJson).optJSONObject("p") : null;
            if (now == null) now = new JSONObject();

            List<Ch> list = new ArrayList<>(a.length());
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                if (o.optInt("x") == 1) continue;
                Ch c = new Ch();
                c.cc = cc;
                c.id = o.optString("id");
                c.name = TAG_STRIP.matcher(o.optString("n")).replaceAll("").trim();
                c.logo = o.optString("l", null);
                JSONArray cs = o.optJSONArray("c");
                if (cs != null) {
                    c.cats = new String[cs.length()];
                    for (int k = 0; k < cs.length(); k++) c.cats[k] = cs.optString(k);
                }
                JSONArray la = o.optJSONArray("la");
                if (la != null) {
                    c.langs = new String[la.length()];
                    for (int k = 0; k < la.length(); k++) c.langs[k] = la.optString(k);
                }
                c.streams = o.optJSONArray("s");
                JSONArray so = o.optJSONArray("o");
                if (so != null && so.length() > 0) {
                    c.srcs = new String[so.length()];
                    for (int k = 0; k < so.length(); k++) c.srcs[k] = so.optString(k);
                } else {
                    c.srcs = new String[]{"iptv"};
                }
                c.works = o.optInt("v") == 1;
                c.guide = o.optInt("g") == 1;
                Ch prev = old.get(c.key());
                if (prev != null && prev.full) {
                    c.progs = prev.progs;
                    c.full = true;
                } else {
                    c.progs = parseProgs(now.optJSONArray(c.id));
                }
                list.add(c);
            }

            Collections.sort(list, (x, y) -> x.works != y.works ? (x.works ? -1 : 1)
                    : x.guide != y.guide ? (x.guide ? -1 : 1)
                    : x.name.compareToIgnoreCase(y.name));
            for (int i = 0; i < list.size(); i++) list.get(i).num = i + 1;

            all.clear();
            all.addAll(list);
            boolean restoredLast = false;
            if (pendingCh == null && keepFocus != null) pendingCh = keepFocus.key();
            if (pendingCh == null) {
                String last = prefs.getString(P_LAST, null);
                if (last != null && last.startsWith(country + ":")) {
                    pendingCh = last;
                    restoredLast = true;
                }
            }
            srcF = prefs.getString(P_SRC, "working");
            loadCountryFilters();
            applyGroup();
            focusPending(!restoredLast);
        } catch (Exception e) {
            Log.w(TAG, "applyData failed: " + e.getMessage());
        }
    }

    private static List<Prog> parseProgs(JSONArray a) {
        List<Prog> l = new ArrayList<>();
        if (a == null) return l;
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) continue;
            Prog p = new Prog();
            p.s = o.optLong("s");
            p.e = o.optLong("e");
            p.t = o.optString("t");
            p.desc = o.optString("d", null);
            p.sub = o.optString("st", null);
            JSONArray c = o.optJSONArray("c");
            if (c != null && c.length() > 0) p.cat = c.optString(0);
            l.add(p);
        }
        return l;
    }

    private void focusPending(boolean forceFilters) {
        boolean matched = false;
        if (pendingCh != null) {
            String target = pendingCh;
            for (Ch c : rows) {
                if (c.key().equals(target)) { grid.focus(c); break; }
            }
            if ((grid.sel() == null || !grid.sel().key().equals(target)) && forceFilters) {
                for (Ch c : all) {
                    if (c.key().equals(target)) {
                        cat = "all";
                        lang = "all";
                        srcF = "all";
                        applyGroup();
                        grid.focus(c);
                        break;
                    }
                }
            }
            matched = grid.sel() != null && grid.sel().key().equals(target);
            pendingCh = null;
        }
        onFocusChanged();
        if (autoWatchPending) {
            autoWatchPending = false;
            keepModeOnRestart = false;
            if (matched) {
                Ch sel = grid.sel();
                if (sel != null) watch(sel);
            }
        }
    }

    // ------------------------------------------------------------------ filters

    private boolean matchCat(Ch c, String k) {
        if ("all".equals(k)) return true;
        if ("fav".equals(k)) return favs.contains(c.key());
        for (String x : c.cats) if (x.equals(k)) return true;
        return false;
    }

    private boolean matchSrc(Ch c, String k) {
        if ("all".equals(k)) return true;
        if ("working".equals(k)) return c.works;
        for (String x : c.srcs) if (x.equals(k)) return true;
        return false;
    }

    private boolean matchLang(Ch c, String k) {
        if ("all".equals(k)) return true;
        for (String x : c.langs) if (x.equals(k)) return true;
        return false;
    }

    private void applyGroup() {
        rows.clear();
        for (Ch c : all) if (matchCat(c, cat) && matchLang(c, lang) && matchSrc(c, srcF)) rows.add(c);
        if (rows.isEmpty() && !all.isEmpty() && !"fav".equals(cat)) {
            if (!"all".equals(srcF)) { srcF = "all"; applyGroup(); return; }
            if (!"all".equals(lang)) { lang = "all"; applyGroup(); return; }
            if (!"all".equals(cat)) { cat = "all"; applyGroup(); return; }
        }
        updateChips();
        int g = 0;
        for (Ch c : rows) if (c.guide) g++;
        chipCount.setText(rows.isEmpty() ? "" : rows.size() + " ch · " + g + " guide");
        grid.setRows(rows);
        if (rows.isEmpty() && !all.isEmpty()) {
            iTitle.setText("No channels for this choice");
            iMeta.setText("Select another category or language above");
            iDesc.setText("");
            iNext.setText("");
            iChan.setText("");
            iLogo.setImageDrawable(null);
            iBar.setVisibility(View.INVISIBLE);
        }
    }

    private void updateChips() {
        String[] c = countries.get(country);
        chipCc.setText((c != null ? c[0] + " " + c[1] : country.toUpperCase(Locale.ROOT)) + " ▾");
        chipCat.setText(catName(cat) + " ▾");
        chipLang.setText(langName(lang) + " ▾");
        chipSrc.setText(srcName(srcF) + " ▾");
    }

    private String srcName(String k) {
        if ("all".equals(k)) return "All sources";
        if ("working".equals(k)) return "✓ Working";
        String n = SOURCES.get(k);
        return n != null ? n : k;
    }

    private String catName(String k) {
        if ("all".equals(k)) return "All categories";
        if ("fav".equals(k)) return "★ Favourites";
        String n = catNames.get(k);
        if (n != null) return n;
        return k.isEmpty() ? "All" : Character.toUpperCase(k.charAt(0)) + k.substring(1);
    }

    private String langName(String k) {
        if ("all".equals(k)) return "All languages";
        String n = LANGS.get(k);
        return n != null ? n : k.toUpperCase(Locale.ROOT);
    }

    private void openDrop(final TextView chip) {
        if (chip == chipCc) { openCountries(); return; }
        if (chip == chipSrc) { openSources(); return; }
        final boolean isCat = chip == chipCat;
        drop.removeAllViews();

        LinkedHashMap<String, Integer> opts = new LinkedHashMap<>();
        Map<String, Integer> cnt = new HashMap<>();
        int total = 0, fav = 0;
        for (Ch c : all) {
            if (!matchSrc(c, srcF) || (isCat ? !matchLang(c, lang) : !matchCat(c, cat))) continue;
            total++;
            if (favs.contains(c.key())) fav++;
            for (String k : isCat ? c.cats : c.langs) cnt.put(k, cnt.getOrDefault(k, 0) + 1);
        }
        if (isCat) {
            opts.put("fav", fav);
            opts.put("all", total);
        } else {
            opts.put("all", total);
        }
        List<Map.Entry<String, Integer>> l = new ArrayList<>(cnt.entrySet());
        l.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        for (Map.Entry<String, Integer> e : l) opts.put(e.getKey(), e.getValue());

        final String cur = isCat ? cat : lang;
        View focusMe = null;
        for (Map.Entry<String, Integer> e : opts.entrySet()) {
            boolean on = e.getKey().equals(cur);
            View r = dropRow((on ? "✓  " : "") + (isCat ? catName(e.getKey()) : langName(e.getKey())),
                    String.valueOf(e.getValue()), on, () -> {
                        if (isCat) {
                            cat = e.getKey();
                            prefs.edit().putString(P_CAT + country, cat).apply();
                        } else {
                            lang = e.getKey();
                            prefs.edit().putString(P_LANG + country, lang).apply();
                        }
                        Ch keep = grid.sel();
                        applyGroup();
                        if (keep != null) grid.focus(keep);
                        closeDrop();
                        onFocusChanged();
                    });
            if (on) focusMe = r;
        }
        showDrop(chip, opts.size(), focusMe);
    }

    private void openSources() {
        drop.removeAllViews();
        LinkedHashMap<String, Integer> opts = new LinkedHashMap<>();
        int total = 0, ok = 0;
        Map<String, Integer> cnt = new HashMap<>();
        for (Ch c : all) {
            if (!matchCat(c, cat) || !matchLang(c, lang)) continue;
            total++;
            if (c.works) ok++;
            for (String x : c.srcs) cnt.put(x, cnt.getOrDefault(x, 0) + 1);
        }
        opts.put("working", ok);
        opts.put("all", total);
        for (String k : SOURCES.keySet()) if (cnt.containsKey(k)) opts.put(k, cnt.get(k));

        View focusMe = null;
        for (Map.Entry<String, Integer> e : opts.entrySet()) {
            boolean on = e.getKey().equals(srcF);
            View r = dropRow((on ? "✓  " : "") + srcName(e.getKey()).replace("✓ ", ""),
                    String.valueOf(e.getValue()), on, () -> {
                        srcF = e.getKey();
                        prefs.edit().putString(P_SRC, srcF).apply();
                        Ch keep = grid.sel();
                        applyGroup();
                        if (keep != null) grid.focus(keep);
                        closeDrop();
                        onFocusChanged();
                    });
            if (on) focusMe = r;
        }
        showDrop(chipSrc, opts.size(), focusMe);
    }

    private void openCountries() {
        if (countries.isEmpty()) return;
        drop.removeAllViews();
        View focusMe = null;
        for (Map.Entry<String, String[]> e : countries.entrySet()) {
            String[] c = e.getValue();
            boolean on = e.getKey().equals(country);
            String right = c[2] + (Integer.parseInt(c[3]) > 0 ? " · " + c[3] + " guide" : "");
            View r = dropRow((on ? "✓  " : "") + c[0] + "  " + c[1], right, on, () -> {
                closeDrop();
                if (e.getKey().equals(country)) return;
                country = e.getKey();
                prefs.edit().putString(P_CC, country).apply();
                loadCountryFilters();
                all.clear();
                rows.clear();
                grid.setRows(rows);
                iTitle.setText("Loading " + c[1] + "…");
                iMeta.setText("");
                iDesc.setText("");
                iNext.setText("");
                iChan.setText("");
                updateChips();
                loadData();
            });
            if (on) focusMe = r;
        }
        showDrop(chipCc, countries.size(), focusMe);
    }

    private View dropRow(String left, String right, boolean active, Runnable click) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(px(12), px(8), px(12), px(8));
        r.setFocusable(true);
        TextView n = label(left, 12.5f, active ? 600 : 500, active ? ACCENT : TEXT);
        n.setSingleLine(true);
        n.setEllipsize(TextUtils.TruncateAt.END);
        r.addView(n, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView c = label(right, 11, 400, TEXT2);
        r.addView(c, lp(-2, -2, px(8), 0, 0, 0));
        r.setOnFocusChangeListener((v, has) -> {
            v.setBackground(has ? rounded(TEXT, 0, pxf(10), 0) : null);
            n.setTextColor(has ? INK : (active ? ACCENT : TEXT));
            c.setTextColor(has ? (INK & 0x00FFFFFF) | 0xA0000000 : TEXT2);
        });
        r.setOnClickListener(v -> click.run());
        drop.addView(r, new LinearLayout.LayoutParams(-1, -2));
        return r;
    }

    private void showDrop(TextView chip, int count, View focusMe) {
        int[] at = new int[2], rt = new int[2];
        chip.getLocationInWindow(at);
        root.getLocationInWindow(rt);
        int widthPx = px(270);
        int screenW = getResources().getDisplayMetrics().widthPixels;
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(
                widthPx, Math.min(px(34) * count + px(16), px(340)));
        p.leftMargin = Math.max(px(16), Math.min(at[0] - rt[0], screenW - widthPx - px(16)));
        p.topMargin = at[1] - rt[1] + chip.getHeight() + px(6);
        dropScroll.setLayoutParams(p);
        dropScroll.setVisibility(View.VISIBLE);
        dropScroll.bringToFront();
        dropScroll.scrollTo(0, 0);
        openChip = chip;
        View target = focusMe != null ? focusMe : drop.getChildAt(0);
        if (target != null) target.requestFocus();
    }

    private void closeDrop() {
        dropScroll.setVisibility(View.GONE);
        if (openChip != null) openChip.requestFocus();
    }

    private boolean dropOpen() { return dropScroll.getVisibility() == View.VISIBLE; }
    private void focusChips() { if (mode != GRID) setMode(GRID); chipCc.requestFocus(); }
    private void focusGrid() { root.requestFocus(); }

    // ------------------------------------------------------------------ menu

    private void openMenu(final Ch c) {
        if (c == null) return;
        menu.removeAllViews();
        TextView head = label(chName(c), 13.5f, 600, TEXT2);
        head.setPadding(px(12), px(6), px(12), px(8));
        menu.addView(head);
        boolean fav = favs.contains(c.key());
        menuItem(fav ? "★  Remove from favourites" : "☆  Add to favourites", () -> {
            if (fav) favs.remove(c.key());
            else favs.add(c.key());
            prefs.edit().putStringSet(P_FAV, new HashSet<>(favs)).apply();
            if ("fav".equals(cat)) applyGroup();
            grid.invalidate();
            updateInfo();
        });
        if (mode != PLAYER) menuItem("▶  Watch full screen", () -> watch(c));
        menuItem("🔍  Search channels", () -> SearchActivity.open(this, null, SearchActivity.FILTER_LIVETV));
        if (c.streams != null && c.streams.length() > 1) {
            menuItem("⇄  Try another stream (" + c.streams.length() + ")", () -> {
                if (playing == c) nextStream();
                else play(c, 1);
            });
        }
        if (hasPackage("com.nuvio.tv")) {
            menuItem("◆  Open in Nuvio", () -> openInNuvio(c));
        }
        menuItem("Aa  English guide: " + (englishGuide ? "On" : "Off"), () -> {
            englishGuide = !englishGuide;
            prefs.edit().putBoolean(P_EN, englishGuide).apply();
            onTranslationsUpdated();
        });
        menuItem("🌐  Country", () -> { focusChips(); openDrop(chipCc); });
        menuItem("☰  Category", () -> { focusChips(); chipCat.requestFocus(); openDrop(chipCat); });
        menuItem("文  Language", () -> { focusChips(); chipLang.requestFocus(); openDrop(chipLang); });
        menu.setVisibility(View.VISIBLE);
        menu.bringToFront();
        if (menu.getChildCount() > 1) menu.getChildAt(1).requestFocus();
    }

    private void menuItem(String label, final Runnable r) {
        TextView t = label(label, 13, 500, TEXT);
        t.setPadding(px(12), px(9), px(12), px(9));
        t.setFocusable(true);
        t.setOnFocusChangeListener((v, has) -> {
            v.setBackground(has ? rounded(TEXT, 0, pxf(10), 0) : null);
            t.setTextColor(has ? INK : TEXT);
        });
        t.setOnClickListener(v -> {
            closeMenu();
            focusGrid();
            r.run();
        });
        menu.addView(t, new LinearLayout.LayoutParams(-1, -2));
    }

    private void closeMenu() { menu.setVisibility(View.GONE); }
    private boolean menuOpen() { return menu.getVisibility() == View.VISIBLE; }

    private boolean hasPackage(String pkg) {
        return getPackageManager().getLeanbackLaunchIntentForPackage(pkg) != null;
    }

    private void openInNuvio(Ch c) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW,
                    Uri.parse("nuvio://meta?type=tv&id=" + Uri.encode("nltv:" + c.cc + ":" + c.id, ":.")));
            i.setPackage("com.nuvio.tv");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            stopVideo();
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, "Nuvio isn't installed", Toast.LENGTH_SHORT).show();
        }
    }

    // ------------------------------------------------------------------ playback

    private void watch(Ch c) {
        if (playing != c || !video.isPlaying()) play(c, 0);
        setMode(PLAYER);
    }

    private void play(Ch c, int idx) {
        if (c.streams == null || idx >= c.streams.length()) {
            status.setText(c.streams == null || c.streams.length() == 0
                    ? "No stream available" : "Stream offline right now");
            video.stopPlayback();
            return;
        }
        playing = c;
        streamIdx = idx;
        JSONObject s = c.streams.optJSONObject(idx);
        if (s == null) { nextStream(); return; }
        final Map<String, String> headers = new HashMap<>();
        if (s.has("a")) headers.put("User-Agent", s.optString("a"));
        if (s.has("r")) headers.put("Referer", s.optString("r"));
        final String url = s.optString("u");
        final int token = ++playToken;
        status.setText("Tuning " + c.name + "…");
        try { video.stopPlayback(); } catch (Exception ignored) { }

        if (tuneFuture != null) tuneFuture.cancel(true);
        if (isDestroyed() || tuneExec.isShutdown()) return;
        tuneFuture = tuneExec.submit(() -> {
            String[] best = bestVariant(url, headers);
            if (Thread.currentThread().isInterrupted()) return;
            main.post(() -> {
                if (token != playToken || isFinishing()) return;
                playingQuality = best[1];
                try {
                    video.setVideoURI(Uri.parse(best[0]), headers);
                    video.start();
                } catch (Exception e) {
                    nextStream();
                }
                if (mode == PLAYER) showBanner();
            });
        });
        if (mode == PLAYER) showBanner();
    }

    /** Picks sharpest <=1080p HLS variant so VideoView doesn't stay stuck on lowest bitrate. */
    private static String[] bestVariant(String url, Map<String, String> headers) {
        HttpURLConnection conn = null;
        try {
            Map<String, String> reqHeaders = new HashMap<>(headers);
            if (!reqHeaders.containsKey("User-Agent")) {
                reqHeaders.put("User-Agent",
                        "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 Chrome/120 Safari/537.36");
            }
            conn = Http.open(url, 5000, 5000, reqHeaders);
            if (conn.getResponseCode() >= 400) {
                conn.disconnect();
                return new String[]{url, null};
            }
            String finalUrl = conn.getURL().toString();
            String text = Http.readString(conn, 131_072);
            conn = null;
            if (!text.startsWith("#EXTM3U") || !text.contains("#EXT-X-STREAM-INF")) return new String[]{finalUrl, null};
            if (text.contains("TYPE=AUDIO") && text.contains("URI=")) return new String[]{finalUrl, null};

            String[] lines = text.split("\r?\n");
            String bestUri = null;
            int bestH = -1;
            long bestBw = -1;
            for (int i = 0; i < lines.length; i++) {
                String l = lines[i];
                if (!l.startsWith("#EXT-X-STREAM-INF")) continue;
                int hgt = 0;
                long bw = 0;
                Matcher m = RES_PAT.matcher(l);
                if (m.find()) hgt = Integer.parseInt(m.group(2));
                Matcher mb = BW_PAT.matcher(l);
                if (mb.find()) bw = Long.parseLong(mb.group(1));
                String uri = null;
                for (int j = i + 1; j < lines.length; j++) {
                    String u = lines[j].trim();
                    if (!u.isEmpty() && !u.startsWith("#")) { uri = u; break; }
                }
                if (uri == null) continue;
                int capH = hgt > 1088 ? 0 : hgt;
                if (capH > bestH || (capH == bestH && bw > bestBw)) {
                    bestH = capH;
                    bestBw = bw;
                    bestUri = uri;
                }
            }
            if (bestUri == null) return new String[]{finalUrl, null};
            String abs = new URL(new URL(finalUrl), bestUri).toString();
            return new String[]{abs, bestH > 0 ? bestH + "p" : null};
        } catch (Exception e) {
            if (conn != null) conn.disconnect();
            return new String[]{url, null};
        }
    }

    private void nextStream() { if (playing != null) play(playing, streamIdx + 1); }

    private void stopVideo() {
        main.removeCallbacks(previewTask);
        playToken++;
        if (tuneFuture != null) {
            tuneFuture.cancel(true);
            tuneFuture = null;
        }
        try { video.stopPlayback(); } catch (Exception ignored) { }
    }

    private void zap(int dir) {
        if (rows.isEmpty()) return;
        int i = rows.indexOf(playing);
        i = ((i < 0 ? 0 : i + dir) % rows.size() + rows.size()) % rows.size();
        Ch c = rows.get(i);
        grid.focus(c);
        play(c, 0);
        showBanner();
    }

    private void showBanner() {
        Ch c = playing;
        if (c == null) return;
        updateBannerText();
        bLogo.setImageDrawable(null);
        if (c.logo != null) loadLogo(c.logo, b -> { if (b != null && playing == c) bLogo.setImageBitmap(b); });
        banner.animate().cancel();
        banner.setAlpha(1f);
        banner.bringToFront();
        main.removeCallbacks(hideBanner);
        main.postDelayed(hideBanner, 5000);
    }

    private void updateBannerText() {
        Ch c = playing;
        if (c == null) return;
        long t = System.currentTimeMillis() / 1000;
        Prog[] cn = curNext(c, t);
        String chLabel = chName(c);
        bChan.setText(c.num + "  ·  " + chLabel);
        bTitle.setText(cn[0] != null ? en(cn[0].t) : chLabel);
        bTime.setText((playingQuality != null ? playingQuality + "  ·  " : "")
                + (cn[0] != null ? fmtTime(cn[0].s) + " – " + fmtTime(cn[0].e) : fmtTime(t)));
        bNext.setText(cn[1] != null ? "Next · " + fmtTime(cn[1].s) + "  " + en(cn[1].t) : "");
        setFill(bFill, px(250), cn[0]);
    }

    private void schedulePreview(long ms) {
        main.removeCallbacks(previewTask);
        main.postDelayed(previewTask, ms);
    }

    private void previewFocused() {
        if (mode != GRID || isFinishing()) return;
        Ch c = grid.sel();
        if (c != null && (c != playing || !video.isPlaying())) play(c, 0);
    }

    // ------------------------------------------------------------------ info & EPG fetch

    private void onFocusChanged() {
        updateInfo();
        main.removeCallbacks(infoTask);
        main.postDelayed(infoTask, 350);
        if (mode == GRID) schedulePreview(1200);
    }

    private void loadFullForFocus() {
        final Ch c = grid.sel();
        if (c == null || c.full || !c.guide || isDestroyed() || io.isShutdown()) return;
        final String url = RAW + "g/" + c.cc + "/" + enc(c.id) + ".json";
        final String key = "g_" + c.cc + "_" + c.id;
        final File httpCache = new File(new File(getCacheDir(), "livetv"), "http");
        io.execute(() -> {
            try {
                String body = Http.getCached(httpCache, key, url, 7000, 10_000, null, 2 * 1024 * 1024).body;
                List<Prog> l = parseProgs(new JSONArray(body));
                main.post(() -> {
                    if (!isFinishing()) {
                        if (!l.isEmpty()) c.progs = l;
                        c.full = true;
                        grid.invalidate();
                        if (grid.sel() == c) updateInfo();
                    }
                });
            } catch (Exception e) {
                main.post(() -> c.full = true);
            }
        });
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8").replace("+", "%20"); }
        catch (Exception e) { return s; }
    }

    private String en(String s) {
        if (!englishGuide || s == null || s.isEmpty() || translator == null) return s != null ? s : "";
        return translator.translate(s);
    }

    private String chName(Ch c) {
        return c == null ? "" : en(c.name);
    }

    private String enDesc(Prog p) {
        if (p == null) return "";
        if (!englishGuide) return p.desc != null ? p.desc : (p.sub != null ? p.sub : "");
        if (p.desc != null && !p.desc.isEmpty()) {
            if (!EpgTranslator.hasNonLatin(p.desc)) return p.desc;
            String hit = translator != null ? translator.getCached(p.desc) : null;
            if (hit != null) return hit;
            if (p.sub != null && !p.sub.isEmpty() && !EpgTranslator.hasNonLatin(p.sub)) {
                String sub = p.sub.trim();
                if (sub.length() < 115) return sub;
                if (translator != null) translator.request(p.desc);
                return sub + "…";
            }
            return en(p.desc);
        }
        if (p.sub != null && !p.sub.isEmpty()) return en(p.sub);
        return "";
    }

    private static boolean isDigits(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0, n = s.length(); i < n; i++) {
            char ch = s.charAt(i);
            if (ch < '0' || ch > '9') return false;
        }
        return true;
    }

    private void onTranslationsUpdated() {
        if (isFinishing() || isDestroyed()) return;
        grid.invalidate();
        updateInfo();
        if (mode == PLAYER && banner.getAlpha() > 0.05f) updateBannerText();
    }

    private void updateInfo() {
        Ch c = grid.sel();
        if (c == null) return;
        Prog p = grid.selProg();
        long t = System.currentTimeMillis() / 1000;
        String chLabel = chName(c);
        iChan.setText(c.num + "  ·  " + chLabel + (favs.contains(c.key()) ? "  ★" : ""));
        if (p == null) {
            iTitle.setText(chLabel);
            iMeta.setText(c.guide ? "No listing for this time" : "No TV guide for this channel");
            iDesc.setText("");
            iNext.setText("");
            iBar.setVisibility(View.INVISIBLE);
        } else {
            iTitle.setText(en(p.t));
            String when = p.s <= t && p.e > t ? "On now · " + Math.max(1, (p.e - t) / 60) + "m left"
                    : (p.s > t ? (sameDay(p.s, t) ? "Today" : fmtDay(p.s)) + " · " + fmtTime(p.s) : "Ended");
            String catLabel = p.cat != null && !p.cat.isEmpty() && !isDigits(p.cat) ? " · " + en(p.cat) : "";
            iMeta.setText(when + " · " + fmtTime(p.s) + " – " + fmtTime(p.e) + catLabel);
            iDesc.setText(enDesc(p));
            Prog n = after(c, p);
            iNext.setText(n != null ? "Next · " + fmtTime(n.s) + "  " + en(n.t) : "");
            boolean live = p.s <= t && p.e > t;
            iBar.setVisibility(live ? View.VISIBLE : View.INVISIBLE);
            if (live) setFill(iBarFill, px(180), p);
        }
        iLogo.setImageDrawable(null);
        if (c.logo != null) loadLogo(c.logo, b -> { if (b != null && grid.sel() == c) iLogo.setImageBitmap(b); });
    }

    private void setFill(View fill, int widthPx, Prog p) {
        long t = System.currentTimeMillis() / 1000;
        float f = p == null || p.e <= p.s ? 0 : Math.max(0f, Math.min(1f, (t - p.s) / (float) (p.e - p.s)));
        ViewGroup.LayoutParams lp = fill.getLayoutParams();
        lp.width = Math.round(widthPx * f);
        fill.setLayoutParams(lp);
    }

    private String fmtTime(long sec) {
        return DateFormat.format(DateFormat.is24HourFormat(this) ? "HH:mm" : "h:mm a", sec * 1000L).toString();
    }

    private String fmtDay(long sec) {
        return DateFormat.format("EEE d MMM", sec * 1000L).toString();
    }

    private boolean sameDay(long a, long b) { return fmtDay(a).equals(fmtDay(b)); }

    private static Prog[] curNext(Ch c, long t) {
        Prog cur = null, next = null;
        for (Prog p : c.progs) {
            if (p.s <= t && p.e > t) cur = p;
            else if (p.s > t && next == null) next = p;
        }
        return new Prog[]{cur, next};
    }

    private static Prog after(Ch c, Prog p) {
        int i = c.progs.indexOf(p);
        return i >= 0 && i + 1 < c.progs.size() ? c.progs.get(i + 1) : null;
    }

    // ------------------------------------------------------------------ keys

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (dropOpen()) {
            if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_DPAD_LEFT
                    || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                closeDrop();
                return true;
            }
            return super.onKeyDown(code, e);
        }
        if (menuOpen()) {
            if (code == KeyEvent.KEYCODE_BACK) {
                closeMenu();
                focusGrid();
                return true;
            }
            return super.onKeyDown(code, e);
        }
        if (code == KeyEvent.KEYCODE_SEARCH) {
            SearchActivity.open(this, null, SearchActivity.FILTER_LIVETV);
            return true;
        }
        if (chipBar.hasFocus()) {
            if (code == KeyEvent.KEYCODE_DPAD_DOWN || code == KeyEvent.KEYCODE_BACK) {
                focusGrid();
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_UP) return true;
            return super.onKeyDown(code, e);
        }

        boolean center = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_NUMPAD_ENTER || code == KeyEvent.KEYCODE_BUTTON_A;

        if (mode == PLAYER) {
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_UP:
                case KeyEvent.KEYCODE_CHANNEL_UP:
                    zap(-1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                case KeyEvent.KEYCODE_CHANNEL_DOWN:
                    zap(1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    setMode(OVERLAY);
                    onFocusChanged();
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                case KeyEvent.KEYCODE_INFO:
                    showBanner();
                    return true;
                case KeyEvent.KEYCODE_MENU:
                    openMenu(playing);
                    return true;
                case KeyEvent.KEYCODE_BACK:
                    setMode(GRID);
                    return true;
            }
            if (center) {
                if (e.getRepeatCount() == 0) {
                    e.startTracking();
                    okDown = true;
                }
                return true;
            }
            return super.onKeyDown(code, e);
        }

        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP:
                if (mode == GRID && grid.atTop()) {
                    focusChips();
                    return true;
                }
                grid.move(-1);
                onFocusChanged();
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                grid.move(1);
                onFocusChanged();
                return true;
            case KeyEvent.KEYCODE_CHANNEL_UP:
            case KeyEvent.KEYCODE_PAGE_UP:
                grid.move(-grid.visibleRows());
                onFocusChanged();
                return true;
            case KeyEvent.KEYCODE_CHANNEL_DOWN:
            case KeyEvent.KEYCODE_PAGE_DOWN:
                grid.move(grid.visibleRows());
                onFocusChanged();
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (!grid.step(-1)) {
                    if (mode == GRID) focusChips();
                } else onFocusChanged();
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                grid.step(1);
                onFocusChanged();
                return true;
            case KeyEvent.KEYCODE_MENU:
                openMenu(grid.sel());
                return true;
            case KeyEvent.KEYCODE_BACK:
                if (mode == OVERLAY) { setMode(PLAYER); return true; }
                if (grid.offNow()) { grid.toNow(); onFocusChanged(); return true; }
                finish();
                return true;
        }
        if (center) {
            if (e.getRepeatCount() == 0) {
                e.startTracking();
                okDown = true;
            }
            return true;
        }
        return super.onKeyDown(code, e);
    }

    @Override
    public boolean onKeyLongPress(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_NUMPAD_ENTER || code == KeyEvent.KEYCODE_BUTTON_A) {
            okDown = false;
            openMenu(mode == PLAYER ? playing : grid.sel());
            return true;
        }
        return super.onKeyLongPress(code, e);
    }

    @Override
    public boolean onKeyUp(int code, KeyEvent e) {
        boolean center = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_NUMPAD_ENTER || code == KeyEvent.KEYCODE_BUTTON_A;
        if (center && okDown && !dropOpen() && !menuOpen() && !chipBar.hasFocus()) {
            okDown = false;
            if (e.isCanceled()) return true;
            if (mode == PLAYER) {
                setMode(OVERLAY);
                onFocusChanged();
            } else if (rows.isEmpty()) {
                focusChips();
            } else {
                Ch c = grid.sel();
                if (c != null) watch(c);
            }
            return true;
        }
        return super.onKeyUp(code, e);
    }

    // ------------------------------------------------------------------ EPG Canvas Grid

    private final class EpgGrid extends View {
        private List<Ch> list = new ArrayList<>();
        private int sel = 0, top = 0;
        private long cursor, t0;
        private final float rowH = pxf(43), headH = pxf(26), chanW = pxf(196), pxMin = pxf(4.0f), padX = pxf(32);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint txt = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint small = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint num = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final Set<String> gridLoading = new HashSet<>();

        EpgGrid(Context c) {
            super(c);
            txt.setTypeface(outfit(600));
            txt.setTextSize(pxf(12.5f));
            small.setTypeface(outfit(400));
            small.setTextSize(pxf(10.5f));
            num.setTypeface(outfit(600));
            num.setTextSize(pxf(10.5f));
            toNowEdge();
        }

        void setRows(List<Ch> l) {
            Ch keep = sel();
            list = new ArrayList<>(l);
            sel = 0;
            top = 0;
            if (keep != null) {
                int i = list.indexOf(keep);
                if (i >= 0) sel = i;
            }
            ensureVisible();
            invalidate();
        }

        boolean atTop() { return sel <= 0; }
        Ch sel() { return sel >= 0 && sel < list.size() ? list.get(sel) : null; }

        void focus(Ch c) {
            int i = list.indexOf(c);
            if (i >= 0) {
                sel = i;
                cursor = Math.max(cursor, now());
                ensureVisible();
                invalidate();
            }
        }

        int visibleRows() { return Math.max(1, (int) ((getHeight() - headH) / rowH)); }
        private long now() { return System.currentTimeMillis() / 1000; }
        private long leftEdge() { long n = now(); return n - (n % 1800); }
        private void toNowEdge() { t0 = leftEdge(); cursor = now(); }
        boolean offNow() { return cursor > now() + 60 || t0 > leftEdge(); }
        void toNow() { toNowEdge(); invalidate(); }

        Prog selProg() {
            Ch c = sel();
            if (c == null) return null;
            if (cursor < now()) cursor = now();
            for (Prog p : c.progs) if (p.s <= cursor && p.e > cursor) return p;
            return null;
        }

        void move(int d) {
            if (list.isEmpty()) return;
            sel = Math.max(0, Math.min(list.size() - 1, sel + d));
            ensureVisible();
            invalidate();
        }

        boolean step(int d) {
            Ch c = sel();
            if (c == null) return d > 0;
            long n = now(), le = leftEdge();
            Prog p = selProg();
            if (d < 0) {
                if (p != null) {
                    if (p.s <= le) return false;
                    Prog prev = null;
                    for (Prog q : c.progs) if (q.e <= p.s) prev = q;
                    cursor = prev != null ? Math.max(prev.s, le) : Math.max(le, p.s - 1800);
                    if (cursor <= n && (prev == null || prev.e > n)) cursor = Math.max(cursor, n);
                } else {
                    if (cursor - 1800 < le) {
                        if (cursor <= n + 60) return false;
                        cursor = n;
                    } else cursor -= 1800;
                }
            } else {
                if (p != null) {
                    Prog nx = null;
                    for (Prog q : c.progs) if (q.s >= p.e) { nx = q; break; }
                    cursor = nx != null ? nx.s : p.e;
                } else cursor += 1800;
                cursor = Math.min(cursor, n + 3 * 86_400);
            }
            keepCursorVisible();
            invalidate();
            return true;
        }

        private void keepCursorVisible() {
            float w = getWidth() - padX * 2 - chanW;
            long span = (long) (w / pxMin * 60);
            if (cursor < t0) t0 = cursor - (cursor % 1800);
            if (cursor > t0 + span - 1800) t0 = cursor - (cursor % 1800) - 1800;
            t0 = Math.max(t0, leftEdge());
        }

        private void ensureVisible() {
            int vis = visibleRows();
            if (sel < top + 1) top = Math.max(0, sel - 1);
            if (sel > top + vis - 2) top = Math.max(0, sel - vis + 2);
            top = Math.max(0, Math.min(top, Math.max(0, list.size() - vis)));
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) { ensureVisible(); }

        @Override
        protected void onDraw(Canvas cv) {
            float W = getWidth(), H = getHeight();
            if (W <= 0 || H <= 0) return;
            t0 = Math.max(t0, leftEdge());
            float gx = padX + chanW;
            long n = now();
            boolean overlay = mode == OVERLAY;

            small.setColor(0x99FFFFFF);
            for (long t = t0; ; t += 1800) {
                float x = gx + (t - t0) / 60f * pxMin;
                if (x > W - padX) break;
                cv.drawText(fmtTime(t), x + pxf(6), headH - pxf(9), small);
                fill.setColor(0x22FFFFFF);
                cv.drawRect(x, headH - pxf(5), x + pxf(1), headH, fill);
            }
            if (sel() != null && !sameDay(t0, n)) cv.drawText(fmtDay(t0), padX, headH - pxf(9), small);

            int vis = (int) Math.ceil((H - headH) / rowH);
            for (int i = 0; i < vis && top + i < list.size(); i++) {
                Ch c = list.get(top + i);
                float y = headH + i * rowH;
                boolean isSel = top + i == sel;

                r.set(padX, y + pxf(2), padX + chanW - pxf(6), y + rowH - pxf(2));
                fill.setColor(isSel ? 0x2EFFFFFF : (overlay ? 0x16FFFFFF : 0x0EFFFFFF));
                cv.drawRoundRect(r, pxf(8), pxf(8), fill);

                num.setColor(c == playing ? ACCENT : 0x80FFFFFF);
                cv.drawText(String.valueOf(c.num), padX + pxf(8), y + rowH / 2 + pxf(4), num);

                float lx = padX + pxf(34);
                if (c.logo != null) {
                    Bitmap b = logos.get(c.logo);
                    if (b != null && !b.isRecycled()) {
                        float bh = rowH - pxf(16);
                        float bw = Math.min(pxf(40), bh * b.getWidth() / Math.max(1f, b.getHeight()));
                        r.set(lx, y + (rowH - bh) / 2, lx + bw, y + (rowH + bh) / 2);
                        cv.drawBitmap(b, null, r, null);
                    } else if (!gridLoading.contains(c.logo)) {
                        final String u = c.logo;
                        gridLoading.add(u);
                        loadLogo(u, bm -> {
                            gridLoading.remove(u);
                            if (bm != null) invalidate();
                        });
                    }
                }

                txt.setColor(isSel ? TEXT : 0xD9FFFFFF);
                String chLabel = chName(c);
                String nm = (favs.contains(c.key()) ? "★ " : "") + chLabel;
                cv.drawText(TextUtils.ellipsize(nm, txt, chanW - pxf(94), TextUtils.TruncateAt.END).toString(),
                        lx + pxf(46), y + rowH / 2 + pxf(4.5f), txt);

                cv.save();
                cv.clipRect(gx, y, W - padX, y + rowH);
                boolean any = false;
                for (Prog p : c.progs) {
                    float x1 = gx + (p.s - t0) / 60f * pxMin;
                    float x2 = gx + (p.e - t0) / 60f * pxMin;
                    if (x2 < gx || x1 > W - padX) continue;
                    any = true;
                    boolean focused = isSel && p.s <= cursor && p.e > cursor;
                    boolean live = p.s <= n && p.e > n;
                    r.set(Math.max(x1, gx - pxf(8)) + pxf(2), y + pxf(2), x2 - pxf(2), y + rowH - pxf(2));
                    fill.setColor(focused ? ACCENT : live ? (overlay ? 0x2BFFFFFF : 0x21FFFFFF) : (overlay ? 0x16FFFFFF : 0x0EFFFFFF));
                    cv.drawRoundRect(r, pxf(8), pxf(8), fill);

                    float tx = Math.max(x1, gx) + pxf(10);
                    float avail = x2 - pxf(10) - tx;
                    if (avail > pxf(14)) {
                        txt.setColor(focused ? INK : (p.e <= n ? 0x73FFFFFF : 0xEBFFFFFF));
                        cv.drawText(TextUtils.ellipsize(en(p.t), txt, avail, TextUtils.TruncateAt.END).toString(),
                                tx, y + rowH / 2 - pxf(1.5f), txt);
                        small.setColor(focused ? 0xB3000000 : 0x80FFFFFF);
                        cv.drawText(TextUtils.ellipsize(fmtTime(p.s) + " – " + fmtTime(p.e), small, avail,
                                TextUtils.TruncateAt.END).toString(), tx, y + rowH / 2 + pxf(12.5f), small);
                    }
                }
                if (!any) {
                    r.set(gx + pxf(2), y + pxf(2), W - padX - pxf(2), y + rowH - pxf(2));
                    fill.setColor(isSel ? ACCENT : (overlay ? 0x16FFFFFF : 0x0EFFFFFF));
                    cv.drawRoundRect(r, pxf(8), pxf(8), fill);
                    txt.setColor(isSel ? INK : 0x99FFFFFF);
                    cv.drawText(c.guide ? chLabel : chLabel + " · no TV guide", gx + pxf(12), y + rowH / 2 + pxf(4.5f), txt);
                }
                cv.restore();
            }

            float nx = gx + (n - t0) / 60f * pxMin;
            if (nx >= gx && nx <= W - padX) {
                fill.setColor(0xFFFF5A5A);
                cv.drawRect(nx - pxf(1), headH - pxf(4), nx + pxf(1), H, fill);
                cv.drawCircle(nx, headH - pxf(4), pxf(3.2f), fill);
            }

            if (!overlay) {
                fill.setShader(new LinearGradient(0, H - pxf(12), 0, H, 0x0007080B, 0xFF07080B, Shader.TileMode.CLAMP));
                cv.drawRect(0, H - pxf(12), W, H, fill);
                fill.setShader(null);
            }
        }
    }

    // ------------------------------------------------------------------ network & images

    private void loadLogo(String url, Consumer<Bitmap> cb) {
        if (url == null || url.isEmpty()) { cb.accept(null); return; }
        Bitmap hit = logos.get(url);
        if (hit != null && !hit.isRecycled()) { cb.accept(hit); return; }
        List<Consumer<Bitmap>> waiters = activeLogoLoads.get(url);
        if (waiters != null) {
            if (cb != null) waiters.add(cb);
            return;
        }
        waiters = new ArrayList<>(2);
        if (cb != null) waiters.add(cb);
        activeLogoLoads.put(url, waiters);
        io.execute(() -> {
            Bitmap b = null;
            try {
                File f = logoCacheFile(this, url);
                if (f != null && f.getParentFile() != null && !f.getParentFile().isDirectory()) f.getParentFile().mkdirs();
                File dir = f != null ? f.getParentFile() : new File(getCacheDir(), "livetv/logos");
                if (f != null && !f.isFile()) {
                    byte[] raw = httpBytes(url, 128 * 1024);
                    if (raw != null && raw.length > 0) {
                        try (FileOutputStream o = new FileOutputStream(f)) { o.write(raw); }
                        pruneLogoDir(dir);
                    }
                }
                if (f != null && f.isFile()) {
                    long now = System.currentTimeMillis();
                    if (now - f.lastModified() > TOUCH_INTERVAL_MS) f.setLastModified(now);
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inJustDecodeBounds = true;
                    BitmapFactory.decodeFile(f.getPath(), opts);
                    if (opts.outWidth > 0) {
                        int s = 1;
                        while (opts.outWidth / (s * 2) >= 96) s *= 2;
                        opts.inJustDecodeBounds = false;
                        opts.inSampleSize = s;
                        b = BitmapFactory.decodeFile(f.getPath(), opts);
                    }
                }
            } catch (Throwable ignored) { }
            final Bitmap finalBmp = b;
            main.post(() -> {
                List<Consumer<Bitmap>> done = activeLogoLoads.remove(url);
                if (isFinishing() || isDestroyed()) return;
                if (finalBmp != null) logos.put(url, finalBmp);
                if (done != null) {
                    for (Consumer<Bitmap> w : done) w.accept(finalBmp);
                }
            });
        });
    }

    private static int pruneLogoDir(File dir) {
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) return 0;
        long cutoff = System.currentTimeMillis() - STALE_CACHE_MS;
        int pruned = 0;
        List<File> kept = new ArrayList<>(files.length);
        for (File f : files) {
            long lm = f.lastModified();
            if (lm > 0 && lm < cutoff) {
                if (f.delete()) pruned++;
            } else {
                kept.add(f);
            }
        }
        if (kept.size() > 200) {
            kept.sort((a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (int i = 0; i < kept.size() - 160; i++) {
                if (kept.get(i).delete()) pruned++;
            }
        }
        return pruned;
    }

    private static String sha1(String s) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8));
        StringBuilder b = new StringBuilder(d.length * 2);
        for (byte x : d) b.append(String.format(Locale.ROOT, "%02x", x));
        return b.toString();
    }

    private static String httpGet(String url) throws Exception {
        return Http.get(url, 7000, 10_000, null, 8 * 1024 * 1024);
    }

    private static byte[] httpBytes(String url, int maxBytes) throws Exception {
        try {
            return Http.getBytes(url, 5000, 7000, null, maxBytes);
        } catch (java.io.IOException e) {
            return null;
        }
    }

    private static String readStream(InputStream in, int maxBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n, total = 0;
        try {
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) break;
                out.write(buf, 0, n);
            }
        } finally {
            try { in.close(); } catch (Exception ignored) { }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String readFile(File f) throws Exception {
        try (InputStream in = new FileInputStream(f)) {
            return readStream(in, 8 * 1024 * 1024);
        }
    }

    private static void writeFile(File f, String s) {
        File tmp = new File(f.getParentFile(),
                f.getName() + "." + Thread.currentThread().getId() + "." + System.nanoTime() + ".tmp");
        try {
            try (FileOutputStream o = new FileOutputStream(tmp)) {
                o.write(s.getBytes(StandardCharsets.UTF_8));
                o.flush();
            }
            if (!tmp.renameTo(f)) {
                f.delete();
                if (!tmp.renameTo(f)) tmp.delete();
            }
        } catch (Exception e) {
            tmp.delete();
        }
    }
}
