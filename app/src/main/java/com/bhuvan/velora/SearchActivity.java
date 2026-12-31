package com.bhuvan.velora;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.util.DisplayMetrics;
import android.util.LruCache;
import android.util.SparseArray;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.ref.WeakReference;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

/**
 * Isolated Unified Search &amp; Remote Keyboard activity ({@code 960 x 540 dp}).
 * Searches Live TV channels &amp; EPG, installed TV apps, Continue/Watchlist/Picks,
 * live Sports scorecards, Movies/Series (JustWatch + TMDB fallback), YouTube videos,
 * and launches in-app search directly, with optional QR phone typing and zero Home RAM
 * when closed.
 */
public final class SearchActivity extends Activity {
    static final String EXTRA_QUERY = "query", EXTRA_FILTER = "filter";
    static final int FILTER_ALL = 0, FILTER_LIVETV = 1, FILTER_MEDIA = 2, FILTER_YOUTUBE = 3, FILTER_APPS = 4;

    private static final String[] FILTERS = {"All", "Live TV", "Movies/TV", "YouTube", "Apps"};
    private static final String[] LETTER_ROWS = {"qwertyuiop", "asdfghjkl'", "zxcvbnm,."};
    private static final String[] SYMBOL_ROWS = {"!@#$%^&*()", "_-+=[]{};\"", "/?|<>~:@\\"};
    private static final int COLS = 10, ROWS = 7;
    private static final int K_SPACE = 0x10000, K_DELETE = 0x10001, K_CLEAR = 0x10002,
            K_SHIFT = 0x10003, K_SYMBOLS = 0x10004, K_RESULTS = 0x10005, K_PHONE = 0x10006;

    private static final int BG = 0xFF090B10;
    private static final int PANEL = 0xFF12151E;
    private static final int PANEL_STROKE = 0x22FFFFFF;
    private static final int TEXT = 0xFFF5F5F7;
    private static final int TEXT2 = 0xFFA1A1A6;
    private static final int INK = 0xFF111216;
    private static final int ACCENT = 0xFFF5A623;
    private static final int LIVE_GREEN = 0xFF30D158;
    private static final int TEAL = 0xFF6EE7D2;
    private static final int CORAL = 0xFFFF8A80;
    private static final int AMBER = 0xFFFFC266;

    private static final int MAX_RECENT = 6;
    private static final long ONLINE_DEBOUNCE_MS = 350L;

    private static volatile WeakReference<SearchActivity> activeRef;

    static void open(Context ctx, String initialQuery, int initialFilter) {
        Intent i = new Intent(ctx, SearchActivity.class);
        if (initialQuery != null && !initialQuery.isEmpty()) i.putExtra(EXTRA_QUERY, initialQuery);
        i.putExtra(EXTRA_FILTER, Math.max(FILTER_ALL, Math.min(FILTER_APPS, initialFilter)));
        if (!(ctx instanceof Activity)) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(i);
    }

    /** Called by {@link PhoneRemote} to inject typed text directly into an open Search screen. */
    static boolean typeIfActive(String text) {
        WeakReference<SearchActivity> ref = activeRef;
        SearchActivity act = ref == null ? null : ref.get();
        if (act == null || act.isFinishing() || act.isDestroyed() || !act.inFront) return false;
        act.main.post(() -> {
            if (act.isFinishing() || act.isDestroyed()) return;
            act.applyExternalText(text, false);
        });
        return true;
    }

    private float dp;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService idxExec = Work.single("SearchIdx");
    private final ExecutorService netExec = Work.pool(4, "SearchNet");
    private final ExecutorService imgExec = Work.pool(2, "SearchImg");
    private Future<?> mediaFuture, ytFuture;
    private final LruCache<String, Bitmap> thumbs = new LruCache<String, Bitmap>(3 * 1024 * 1024) {
        @Override protected int sizeOf(String key, Bitmap value) { return value.getByteCount(); }
    };
    private final Map<String, List<Runnable>> activeThumbLoads = new HashMap<>();

    private SearchCanvasView canvas;
    private FrameLayout sheetScrim;
    private LinearLayout sheetCard;
    private boolean sheetOpen;
    private volatile boolean inFront;

    private volatile List<SearchEngine.Hit> localIndex;
    private List<SearchEngine.Hit> localHits = Collections.emptyList();
    private List<SearchEngine.Hit> mediaHits = Collections.emptyList();
    private List<SearchEngine.Hit> ytHits = Collections.emptyList();
    private List<SearchEngine.Hit> allHits = Collections.emptyList();
    private List<SearchEngine.Hit> hits = Collections.emptyList();
    private List<String[]> searchableApps;

    private final StringBuilder query = new StringBuilder();
    private final Set<Character> liveNext = new HashSet<>();
    private final int[][] grid = new int[ROWS][COLS];
    private int row = 1, col = 0, list = -1, listFrom = 0, caret = 0, filter = FILTER_ALL;
    private int generation = 0;
    private boolean shift, symbols, inBox, inFilter, okDown, okHeld, searchingOnline;
    private String clockText = "";

    private PhonePage phonePage;
    private Bitmap phoneQr;
    private String phoneUrl;

    private final Runnable onlineTask = this::runOnlineSearch;
    private final Runnable clockTick = new Runnable() {
        @Override public void run() {
            clockText = DateFormat.format(DateFormat.is24HourFormat(SearchActivity.this)
                    ? "HH:mm" : "h:mm a", System.currentTimeMillis()).toString();
            if (canvas != null) canvas.invalidate();
            main.postDelayed(this, 30_000L);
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
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        getWindow().setBackgroundDrawable(null);
        activeRef = new WeakReference<>(this);

        initGrid();
        buildUi();
        applyIntent(getIntent());

        idxExec.execute(() -> SearchEngine.loadLocalIndex(this, built -> main.post(() -> {
            if (isFinishing() || isDestroyed()) return;
            localIndex = built;
            onQueryChanged();
        })));
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        closeActionSheet();
        applyIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        TvUi.onResume(this);
        inFront = true;
        activeRef = new WeakReference<>(this);
        syncLiveTvFavs();
        main.removeCallbacks(clockTick);
        main.post(clockTick);
        if (!sheetOpen && canvas != null) canvas.requestFocus();
    }

    @Override
    protected void onPause() {
        TvUi.onPause(this);
        inFront = false;
        main.removeCallbacks(clockTick);
        super.onPause();
    }

    @Override
    protected void onStop() {
        super.onStop();
        inFront = false;
        main.removeCallbacks(onlineTask);
        main.removeCallbacks(clockTick);
        hidePhone();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_BACKGROUND || level == TRIM_MEMORY_RUNNING_CRITICAL) {
            thumbs.evictAll();
        }
    }

    @Override
    protected void onDestroy() {
        WeakReference<SearchActivity> ref = activeRef;
        if (ref != null && ref.get() == this) activeRef = null;
        hidePhone();
        cancelOnlineSearch();
        main.removeCallbacksAndMessages(null);
        activeThumbLoads.clear();
        thumbs.evictAll();
        idxExec.shutdownNow();
        netExec.shutdownNow();
        imgExec.shutdownNow();
        super.onDestroy();
    }

    private int px(float v) { return Math.round(v * dp); }
    private float pxf(float v) { return v * dp; }

    private Typeface outfit(int weight) {
        return TvUi.outfit(this, weight);
    }

    private void initGrid() {
        for (int c = 0; c < COLS; c++) {
            grid[0][c] = c < 3 ? K_DELETE : c < 7 ? K_SPACE : K_CLEAR;
            grid[4][c] = "1234567890".charAt(c);
            grid[5][c] = c < 2 ? K_SHIFT : c < 6 ? K_SPACE : K_RESULTS;
            grid[6][c] = K_PHONE;
        }
        fillLetters();
    }

    private void fillLetters() {
        String[] rowsSrc = symbols ? SYMBOL_ROWS : LETTER_ROWS;
        for (int r = 0; r < rowsSrc.length; r++) {
            String line = rowsSrc[r];
            for (int c = 0; c < COLS && c < line.length(); c++) {
                grid[r + 1][c] = line.charAt(c);
            }
        }
        grid[3][COLS - 1] = K_SYMBOLS;
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BG);

        canvas = new SearchCanvasView(this);
        root.addView(canvas, new FrameLayout.LayoutParams(-1, -1));

        // Modal Action Sheet Overlay (hidden by default)
        sheetScrim = new FrameLayout(this);
        sheetScrim.setBackgroundColor(0xB805070B);
        sheetScrim.setVisibility(View.GONE);

        sheetCard = new LinearLayout(this);
        sheetCard.setOrientation(LinearLayout.VERTICAL);
        sheetCard.setPadding(px(22), px(20), px(22), px(20));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(0xFF151924);
        cardBg.setCornerRadius(pxf(18));
        cardBg.setStroke(px(1), 0x2AFFFFFF);
        sheetCard.setBackground(cardBg);

        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(px(460), -2, Gravity.CENTER);
        sheetScrim.addView(sheetCard, slp);
        root.addView(sheetScrim, new FrameLayout.LayoutParams(-1, -1));

        setContentView(root);
        canvas.requestFocus();
    }

    private void applyIntent(Intent i) {
        if (i == null) {
            merge();
            return;
        }
        filter = Math.max(FILTER_ALL, Math.min(FILTER_APPS, i.getIntExtra(EXTRA_FILTER, FILTER_ALL)));
        String q = i.getStringExtra(EXTRA_QUERY);
        if (q != null) {
            query.setLength(0);
            query.append(q);
            caret = query.length();
        }
        onQueryChanged();
    }

    private void syncLiveTvFavs() {
        List<SearchEngine.Hit> idx = localIndex;
        if (idx == null || idx.isEmpty()) return;
        Set<String> favs = getSharedPreferences("livetv", MODE_PRIVATE).getStringSet("favs", Collections.emptySet());
        boolean changed = false;
        for (SearchEngine.Hit h : idx) {
            if (h.kind != SearchEngine.KIND_LIVETV) continue;
            boolean fav = favs.contains(h.channelKey());
            if (h.channelFav != fav) {
                h.channelFav = fav;
                h.badge = fav ? "★ LIVE" : (h.channelWorks ? "LIVE" : "TV");
                changed = true;
            }
        }
        if (changed) onQueryChanged();
    }

    private void applyExternalText(String text, boolean submit) {
        String clean = text == null ? "" : text;
        if (clean.length() > 100) clean = clean.substring(0, 100);
        query.setLength(0);
        query.append(clean);
        caret = query.length();
        if (submit) hidePhone();
        onQueryChanged();
        if (submit && !hits.isEmpty()) {
            list = 0;
            listFrom = 0;
            inFilter = false;
            inBox = false;
            canvas.invalidate();
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (sheetOpen) {
            if (e.getKeyCode() == KeyEvent.KEYCODE_BACK && e.getAction() == KeyEvent.ACTION_UP) {
                closeActionSheet();
                return true;
            }
            return super.dispatchKeyEvent(e);
        }
        return super.dispatchKeyEvent(e);
    }

    // ---------------------------------------------------------------- search & merging

    private void onQueryChanged() {
        final int gen = ++generation;
        final String typed = query.toString();
        final String qPlain = SearchMatch.plain(typed);
        final List<SearchEngine.Hit> from = localIndex;
        final boolean atEnd = caret == typed.length();

        main.removeCallbacks(onlineTask);
        cancelOnlineSearch();
        mediaHits = Collections.emptyList();
        ytHits = Collections.emptyList();
        searchingOnline = qPlain.length() >= 2;

        if (typed.trim().isEmpty() || from == null) {
            localHits = Collections.emptyList();
            liveNext.clear();
            merge();
            if (qPlain.length() >= 2) main.postDelayed(onlineTask, ONLINE_DEBOUNCE_MS);
            return;
        }

        merge();
        idxExec.execute(() -> {
            List<SearchEngine.Hit> matched = matchLocal(from, typed);
            Set<Character> next = atEnd ? nextLetters(matched, typed) : Collections.emptySet();
            main.post(() -> {
                if (gen != generation || isFinishing()) return;
                localHits = matched;
                liveNext.clear();
                liveNext.addAll(next);
                merge();
            });
        });

        if (qPlain.length() >= 2) main.postDelayed(onlineTask, ONLINE_DEBOUNCE_MS);
    }

    private static List<SearchEngine.Hit> matchLocal(List<SearchEngine.Hit> from, String typed) {
        String q = SearchMatch.plain(typed);
        String[] w = SearchMatch.words(q), s = SearchMatch.sounds(w);
        if (w.length == 0) return Collections.emptyList();

        List<SearchEngine.Hit> out = new ArrayList<>();
        for (SearchEngine.Hit h : from) {
            int pScore = SearchMatch.score(q, w, s, h.plain, h.words, h.sounds);
            int sScore = SearchMatch.NONE;
            if (h.secWords != null && h.secWords.length > 0) {
                sScore = SearchMatch.scoreSecondary(q, w, s, h.secPlain, h.secWords, h.secSounds);
            }
            int best = Math.min(pScore, sScore);
            if (best == SearchMatch.NONE) continue;
            if (h.kind == SearchEngine.KIND_LIVETV) {
                if (h.channelFav) best -= 15;
                if (!h.channelWorks) best += 40;
            }
            h.score = best;
            out.add(h);
        }
        Collections.sort(out, (a, b) -> {
            if (a.score != b.score) return Integer.compare(a.score, b.score);
            if (a.kind != b.kind) return Integer.compare(a.kind, b.kind);
            return Integer.compare(a.title.length(), b.title.length());
        });
        return out.size() > 60 ? new ArrayList<>(out.subList(0, 60)) : out;
    }

    private static Set<Character> nextLetters(List<SearchEngine.Hit> matched, String typed) {
        Set<Character> next = new HashSet<>();
        if (typed.endsWith(" ")) return next;
        String[] w = SearchMatch.words(SearchMatch.plain(typed));
        if (w.length == 0) return next;
        String last = w[w.length - 1];
        for (SearchEngine.Hit h : matched) {
            for (String word : h.words) {
                if (word.startsWith(last) && word.length() > last.length()) {
                    next.add(word.charAt(last.length()));
                }
            }
        }
        return next;
    }

    private void cancelOnlineSearch() {
        if (mediaFuture != null) {
            mediaFuture.cancel(true);
            mediaFuture = null;
        }
        if (ytFuture != null) {
            ytFuture.cancel(true);
            ytFuture = null;
        }
    }

    private void runOnlineSearch() {
        cancelOnlineSearch();
        final int gen = generation;
        final String typed = query.toString().trim();
        if (SearchMatch.plain(typed).length() < 2) {
            searchingOnline = false;
            canvas.invalidate();
            return;
        }
        final Context app = getApplicationContext();
        final boolean[] done = {false, false};
        mediaFuture = netExec.submit(() -> {
            if (Thread.currentThread().isInterrupted()) return;
            List<SearchEngine.Hit> media = SearchEngine.searchMedia(app, typed);
            if (Thread.currentThread().isInterrupted()) return;
            main.post(() -> {
                if (gen != generation || isFinishing()) return;
                mediaHits = media;
                done[0] = true;
                searchingOnline = !(done[0] && done[1]);
                merge();
            });
        });
        ytFuture = netExec.submit(() -> {
            if (Thread.currentThread().isInterrupted()) return;
            List<SearchEngine.Hit> yt = SearchEngine.searchYouTube(typed);
            if (Thread.currentThread().isInterrupted()) return;
            main.post(() -> {
                if (gen != generation || isFinishing()) return;
                ytHits = yt;
                done[1] = true;
                searchingOnline = !(done[0] && done[1]);
                merge();
            });
        });
    }

    private void merge() {
        String qTrim = query.toString().trim();
        List<SearchEngine.Hit> all = new ArrayList<>();

        if (qTrim.isEmpty()) {
            all = buildEmptyHits();
        } else {
            List<SearchEngine.Hit> appsAndSports = new ArrayList<>();
            List<SearchEngine.Hit> liveTv = new ArrayList<>();
            List<SearchEngine.Hit> library = new ArrayList<>();

            for (SearchEngine.Hit h : localHits) {
                if (h.kind == SearchEngine.KIND_APP || h.kind == SearchEngine.KIND_SPORTS) appsAndSports.add(h);
                else if (h.kind == SearchEngine.KIND_LIVETV) liveTv.add(h);
                else if (h.kind == SearchEngine.KIND_LIBRARY) library.add(h);
            }

            Set<String> addedTitles = new HashSet<>();
            // 1. Exact/top Apps & Sports
            int usedAppSports = 0;
            for (int i = 0; i < appsAndSports.size() && usedAppSports < 3; i++) {
                SearchEngine.Hit h = appsAndSports.get(i);
                if (h.score <= 0 || liveTv.isEmpty()) {
                    all.add(h);
                    addedTitles.add(h.plain);
                    usedAppSports++;
                }
            }
            // 2. Top Live TV channels
            int liveHead = Math.min(4, liveTv.size());
            for (int i = 0; i < liveHead; i++) {
                all.add(liveTv.get(i));
            }
            // 3. Top Library matches
            int libHead = Math.min(3, library.size());
            for (int i = 0; i < libHead; i++) {
                SearchEngine.Hit h = library.get(i);
                all.add(h);
                addedTitles.add(h.plain);
            }
            // 4. Online JustWatch / TMDB Movies & Series (up to 8)
            int mediaAdded = 0;
            for (SearchEngine.Hit h : mediaHits) {
                if (mediaAdded >= 8) break;
                if (!addedTitles.contains(h.plain)) {
                    all.add(h);
                    addedTitles.add(h.plain);
                    mediaAdded++;
                }
            }
            // 5. Remaining local matches (Live TV up to 30 total, Apps, Sports, Library)
            for (int i = liveHead; i < liveTv.size() && i < 30; i++) {
                all.add(liveTv.get(i));
            }
            for (int i = usedAppSports; i < appsAndSports.size(); i++) {
                all.add(appsAndSports.get(i));
            }
            for (int i = libHead; i < library.size(); i++) {
                all.add(library.get(i));
            }
            // 6. YouTube video hits (up to 6)
            for (int i = 0; i < ytHits.size() && i < 6; i++) {
                all.add(ytHits.get(i));
            }
            // 7. Search-in-App fallback rows (up to 6)
            if (qTrim.length() >= 2) {
                if (searchableApps == null) searchableApps = SearchEngine.searchableApps(this);
                for (int i = 0; i < searchableApps.size() && i < 6; i++) {
                    String[] pair = searchableApps.get(i);
                    SearchEngine.Hit inApp = new SearchEngine.Hit(
                            SearchEngine.KIND_IN_APP,
                            "Search in " + pair[1],
                            "\u201C" + qTrim + "\u201D in " + pair[1],
                            "APP");
                    inApp.pkg = pair[0];
                    all.add(inApp);
                }
            }
        }

        allHits = all;
        hits = filter == FILTER_ALL ? allHits : filterList(allHits, filter);
        if (list >= hits.size()) list = hits.isEmpty() ? -1 : hits.size() - 1;
        keepInView();
        if (canvas != null) canvas.invalidate();
    }

    private List<SearchEngine.Hit> buildEmptyHits() {
        List<SearchEngine.Hit> out = new ArrayList<>();
        if (filter == FILTER_LIVETV) {
            if (localIndex != null) {
                List<SearchEngine.Hit> favCh = new ArrayList<>();
                List<SearchEngine.Hit> epgCh = new ArrayList<>();
                for (SearchEngine.Hit h : localIndex) {
                    if (h.kind != SearchEngine.KIND_LIVETV) continue;
                    if (h.channelFav) favCh.add(h);
                    else if (h.channelWorks && h.subtitle.contains("On now:")) epgCh.add(h);
                }
                out.addAll(favCh);
                for (int i = 0; i < epgCh.size() && out.size() < 24; i++) out.add(epgCh.get(i));
                if (out.isEmpty()) {
                    for (SearchEngine.Hit h : localIndex) {
                        if (h.kind == SearchEngine.KIND_LIVETV && out.size() < 24) out.add(h);
                    }
                }
            }
            return out;
        }

        for (String w : getRecentQueries()) {
            out.add(new SearchEngine.Hit(SearchEngine.KIND_RECENT, w, "Recent search", "RECENT"));
        }
        if (localIndex != null) {
            for (SearchEngine.Hit h : localIndex) {
                if (h.kind == SearchEngine.KIND_LIVETV && h.channelFav) out.add(h);
            }
        }
        return out;
    }

    private static List<SearchEngine.Hit> filterList(List<SearchEngine.Hit> src, int filterIdx) {
        if (filterIdx == FILTER_ALL) return src;
        List<SearchEngine.Hit> out = new ArrayList<>();
        for (SearchEngine.Hit h : src) {
            if (matchesFilter(h, filterIdx)) out.add(h);
        }
        return out;
    }

    private static boolean matchesFilter(SearchEngine.Hit h, int filterIdx) {
        switch (filterIdx) {
            case FILTER_LIVETV:
                return h.kind == SearchEngine.KIND_LIVETV;
            case FILTER_MEDIA:
                return h.kind == SearchEngine.KIND_MEDIA
                        || h.kind == SearchEngine.KIND_LIBRARY
                        || h.kind == SearchEngine.KIND_SPORTS;
            case FILTER_YOUTUBE:
                return h.kind == SearchEngine.KIND_YOUTUBE;
            case FILTER_APPS:
                return h.kind == SearchEngine.KIND_APP || h.kind == SearchEngine.KIND_IN_APP;
            default:
                return true;
        }
    }

    private void chooseFilter(int nextFilter) {
        filter = Math.max(FILTER_ALL, Math.min(FILTER_APPS, nextFilter));
        if (query.toString().trim().isEmpty()) {
            allHits = buildEmptyHits();
        }
        hits = filter == FILTER_ALL ? allHits : filterList(allHits, filter);
        list = -1;
        listFrom = 0;
        if (canvas != null) canvas.invalidate();
    }

    private void keepInView() {
        if (list < 0) {
            listFrom = 0;
            return;
        }
        if (list < listFrom) listFrom = list;
        if (list >= listFrom + 6) listFrom = list - 5;
    }

    // ---------------------------------------------------------------- recent searches

    private SharedPreferences recentPrefs() {
        return getSharedPreferences("velora_search", MODE_PRIVATE);
    }

    private List<String> getRecentQueries() {
        List<String> out = new ArrayList<>();
        for (String line : recentPrefs().getString("recent", "").split("\n")) {
            String t = line.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    private void rememberQuery(String raw) {
        String typed = raw == null ? "" : raw.trim();
        if (typed.length() < 2) return;
        StringBuilder b = new StringBuilder(typed);
        int count = 1;
        for (String prev : getRecentQueries()) {
            if (count < MAX_RECENT && !prev.equalsIgnoreCase(typed)) {
                b.append('\n').append(prev);
                count++;
            }
        }
        recentPrefs().edit().putString("recent", b.toString()).apply();
    }

    private void removeRecentQuery(String target) {
        StringBuilder b = new StringBuilder();
        for (String prev : getRecentQueries()) {
            if (!prev.equalsIgnoreCase(target)) {
                if (b.length() > 0) b.append('\n');
                b.append(prev);
            }
        }
        recentPrefs().edit().putString("recent", b.toString()).apply();
        merge();
    }

    // ---------------------------------------------------------------- actions & modal sheet

    private void pickHit(SearchEngine.Hit h) {
        if (h == null) return;
        if (h.kind == SearchEngine.KIND_RECENT) {
            query.setLength(0);
            query.append(h.title);
            caret = query.length();
            list = -1;
            inFilter = false;
            onQueryChanged();
            return;
        }
        rememberQuery(query.toString());

        switch (h.kind) {
            case SearchEngine.KIND_LIVETV:
                LiveTvActivity.openChannel(this, h.channelCc, h.channelKey(), true);
                break;
            case SearchEngine.KIND_APP:
                if (!SearchEngine.launchApp(this, h.pkg)) {
                    Toast.makeText(this, "Couldn't open " + h.title, Toast.LENGTH_SHORT).show();
                }
                break;
            case SearchEngine.KIND_SPORTS:
                if (h.match != null) ScorecardActivity.open(this, h.match);
                break;
            case SearchEngine.KIND_LIBRARY:
                if (!SearchEngine.openLibraryPick(this, h.pick)) {
                    Toast.makeText(this, "Couldn't open " + h.title, Toast.LENGTH_SHORT).show();
                }
                break;
            case SearchEngine.KIND_YOUTUBE:
                if (!SearchEngine.openYouTubeVideo(this, h.videoId)) {
                    Toast.makeText(this, "No YouTube app installed", Toast.LENGTH_SHORT).show();
                }
                break;
            case SearchEngine.KIND_IN_APP:
                if (!SearchEngine.launchAppSearch(this, h.pkg, query.toString())) {
                    Toast.makeText(this, "Couldn't open app", Toast.LENGTH_SHORT).show();
                }
                break;
            case SearchEngine.KIND_MEDIA:
                openMediaSheet(h);
                break;
        }
    }

    private void openContextForResult(SearchEngine.Hit h) {
        if (h == null) return;
        if (h.kind == SearchEngine.KIND_MEDIA) {
            openMediaSheet(h);
            return;
        }
        if (h.kind == SearchEngine.KIND_LIVETV) {
            openLiveTvSheet(h);
            return;
        }
        if (h.kind == SearchEngine.KIND_YOUTUBE) {
            openYouTubeSheet(h);
            return;
        }
        if (h.kind == SearchEngine.KIND_RECENT) {
            openRecentSheet(h);
            return;
        }
        pickHit(h);
    }

    private void beginSheet() {
        sheetCard.removeAllViews();
        sheetOpen = true;
        if (canvas != null) {
            canvas.setFocusable(false);
            canvas.setFocusableInTouchMode(false);
        }
        sheetScrim.setVisibility(View.VISIBLE);
        sheetScrim.bringToFront();
    }

    private void showSheet() {
        sheetCard.post(() -> {
            if (!sheetOpen) return;
            View firstBtn = findFirstFocusable(sheetCard);
            if (firstBtn != null) firstBtn.requestFocus();
        });
    }

    private void closeActionSheet() {
        if (!sheetOpen) return;
        sheetOpen = false;
        sheetScrim.setVisibility(View.GONE);
        sheetCard.removeAllViews();
        if (canvas != null) {
            canvas.setFocusable(true);
            canvas.setFocusableInTouchMode(true);
            canvas.requestFocus();
        }
    }

    private static View findFirstFocusable(ViewGroup g) {
        for (int i = 0; i < g.getChildCount(); i++) {
            View v = g.getChildAt(i);
            if (v.isFocusable()) return v;
            if (v instanceof ViewGroup) {
                View nested = findFirstFocusable((ViewGroup) v);
                if (nested != null) return nested;
            }
        }
        return null;
    }

    private TextView sheetLabel(String text, float sp, int weight, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sp);
        t.setTypeface(outfit(weight));
        t.setTextColor(color);
        return t;
    }

    private View addSheetButton(LinearLayout parent, String title, String rightNote, Runnable action) {
        LinearLayout rowBox = new LinearLayout(this);
        rowBox.setOrientation(LinearLayout.HORIZONTAL);
        rowBox.setGravity(Gravity.CENTER_VERTICAL);
        rowBox.setPadding(px(14), px(10), px(14), px(10));
        rowBox.setFocusable(true);
        rowBox.setFocusableInTouchMode(false);

        GradientDrawable idle = new GradientDrawable();
        idle.setColor(0x1EFFFFFF);
        idle.setCornerRadius(pxf(12));
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(TEXT);
        focused.setCornerRadius(pxf(12));
        rowBox.setBackground(idle);

        TextView left = sheetLabel(title, 13.5f, 600, TEXT);
        left.setSingleLine(true);
        left.setEllipsize(TextUtils.TruncateAt.END);
        rowBox.addView(left, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView right = rightNote != null && !rightNote.isEmpty()
                ? sheetLabel(rightNote, 11.5f, 500, TEXT2) : null;
        if (right != null) {
            right.setSingleLine(true);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-2, -2);
            rlp.leftMargin = px(10);
            rowBox.addView(right, rlp);
        }

        rowBox.setOnFocusChangeListener((v, has) -> {
            v.setBackground(has ? focused : idle);
            left.setTextColor(has ? INK : TEXT);
            if (right != null) right.setTextColor(has ? 0x99111216 : TEXT2);
        });
        rowBox.setOnClickListener(v -> {
            closeActionSheet();
            action.run();
        });

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = px(7);
        parent.addView(rowBox, lp);
        return rowBox;
    }

    private void openMediaSheet(SearchEngine.Hit h) {
        beginSheet();

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.TOP);

        ImageView posterView = new ImageView(this);
        posterView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        GradientDrawable pBg = new GradientDrawable();
        pBg.setColor(0xFF1D2230);
        pBg.setCornerRadius(pxf(10));
        posterView.setBackground(pBg);
        posterView.setClipToOutline(true);
        Bitmap cached = getThumb(h, () -> {
            Bitmap fresh = thumbs.get(thumbKey(h));
            if (fresh != null && sheetOpen) posterView.setImageBitmap(fresh);
        });
        if (cached != null) posterView.setImageBitmap(cached);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(px(64), px(92));
        plp.rightMargin = px(14);
        header.addView(posterView, plp);

        LinearLayout infoCol = new LinearLayout(this);
        infoCol.setOrientation(LinearLayout.VERTICAL);
        TextView t = sheetLabel(h.title, 17, 700, TEXT);
        t.setMaxLines(2);
        t.setEllipsize(TextUtils.TruncateAt.END);
        infoCol.addView(t);

        String metaLine = h.subtitle + (h.rating > 0 ? String.format(Locale.US, " · ★ %.1f", h.rating) : "");
        TextView m = sheetLabel(metaLine, 11.5f, 500, ACCENT);
        m.setSingleLine(true);
        m.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(-1, -2);
        mlp.topMargin = px(3);
        infoCol.addView(m, mlp);

        if (h.overview != null && !h.overview.isEmpty()) {
            TextView ov = sheetLabel(h.overview, 11, 400, TEXT2);
            ov.setMaxLines(3);
            ov.setEllipsize(TextUtils.TruncateAt.END);
            ov.setLineSpacing(pxf(2), 1f);
            LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(-1, -2);
            olp.topMargin = px(5);
            infoCol.addView(ov, olp);
        }
        header.addView(infoCol, new LinearLayout.LayoutParams(0, -2, 1f));
        sheetCard.addView(header);

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.VERTICAL);

        int directOptions = 0;
        Set<String> offeredPkgs = new HashSet<>();
        for (Map.Entry<String, String> entry : h.offers.entrySet()) {
            String pkg = SearchEngine.offerPackage(this, entry.getKey());
            if (pkg == null || !offeredPkgs.add(pkg)) continue;
            String clearName = h.offerNames.get(entry.getKey());
            String label = clearName != null && !clearName.isEmpty() ? clearName : Channels.label(this, pkg);
            String url = entry.getValue();
            addSheetButton(actions, "▶  Watch on " + label, "Installed", () -> SearchEngine.openOffer(this, pkg, url));
            directOptions++;
        }

        PackageManager pm = getPackageManager();
        if (SearchEngine.isInstalled(pm, StreamRadar.NUVIO_PKG) && (h.imdbId != null || h.tmdbId != null)) {
            addSheetButton(actions, "◆  Open in Nuvio", "Add-ons", () -> SearchEngine.openInNuvio(this, h));
            directOptions++;
        }
        if (SearchEngine.isInstalled(pm, "com.stremio.one") && h.imdbId != null) {
            addSheetButton(actions, "◈  Open in Stremio", "Add-ons", () -> SearchEngine.openInStremio(this, h));
            directOptions++;
        }

        if (h.trailerId != null) {
            addSheetButton(actions, "▶  Watch trailer on YouTube", "Trailer",
                    () -> SearchEngine.openYouTubeVideo(this, h.trailerId));
        } else {
            String ytPkg = WatchlistStore.preferredYouTubePackage(this);
            if (ytPkg != null) {
                addSheetButton(actions, "▶  Search trailer on YouTube", "Trailer",
                        () -> SearchEngine.launchAppSearch(this, ytPkg, h.title + " official trailer"));
            }
        }

        addSheetButton(actions, "☆  Save to Watchlist", null, () ->
                SearchEngine.saveMediaToWatchlistAsync(this, h, () ->
                        Toast.makeText(this, "Saved \"" + h.title + "\" to Watchlist", Toast.LENGTH_SHORT).show()));

        if (directOptions == 0) {
            if (searchableApps == null) searchableApps = SearchEngine.searchableApps(this);
            for (int i = 0; i < searchableApps.size() && i < 4; i++) {
                String[] pair = searchableApps.get(i);
                addSheetButton(actions, "🔍  Search in " + pair[1], null,
                        () -> SearchEngine.launchAppSearch(this, pair[0], h.title));
            }
        }

        scroll.addView(actions);
        LinearLayout.LayoutParams sclp = new LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT);
        sclp.topMargin = px(10);
        sheetCard.addView(scroll, sclp);
        sheetCard.post(() -> {
            if (scroll.getHeight() > px(265)) {
                scroll.getLayoutParams().height = px(265);
                scroll.requestLayout();
            }
        });
        showSheet();
    }

    private void openLiveTvSheet(SearchEngine.Hit h) {
        beginSheet();
        TextView t = sheetLabel(h.title, 16, 700, TEXT);
        sheetCard.addView(t);
        TextView sub = sheetLabel(h.subtitle, 12, 400, TEXT2);
        sub.setPadding(0, px(2), 0, px(8));
        sheetCard.addView(sub);

        addSheetButton(sheetCard, "▶  Watch full screen", "Ch " + h.channelNum,
                () -> LiveTvActivity.openChannel(this, h.channelCc, h.channelKey(), true));
        addSheetButton(sheetCard, "☰  Open in Live TV guide", null,
                () -> LiveTvActivity.openChannel(this, h.channelCc, h.channelKey(), false));
        addSheetButton(sheetCard, h.channelFav ? "★  Remove from favourites" : "☆  Add to favourites",
                null, () -> toggleLiveTvFav(h));
        showSheet();
    }

    private void toggleLiveTvFav(SearchEngine.Hit h) {
        SharedPreferences p = getSharedPreferences("livetv", MODE_PRIVATE);
        Set<String> favs = new HashSet<>(p.getStringSet("favs", Collections.emptySet()));
        String key = h.channelKey();
        boolean nextFav = !favs.contains(key);
        if (nextFav) favs.add(key);
        else favs.remove(key);
        p.edit().putStringSet("favs", favs).apply();

        h.channelFav = nextFav;
        h.badge = nextFav ? "★ LIVE" : (h.channelWorks ? "LIVE" : "TV");
        Toast.makeText(this, (nextFav ? "Added " : "Removed ") + h.title
                + (nextFav ? " to Live TV favourites" : " from favourites"), Toast.LENGTH_SHORT).show();
        if (query.toString().trim().isEmpty()) merge();
        else canvas.invalidate();
    }

    private void openYouTubeSheet(SearchEngine.Hit h) {
        beginSheet();
        TextView t = sheetLabel(h.title, 15.5f, 700, TEXT);
        t.setMaxLines(2);
        sheetCard.addView(t);
        TextView sub = sheetLabel(h.subtitle, 11.5f, 400, TEXT2);
        sub.setPadding(0, px(2), 0, px(8));
        sheetCard.addView(sub);

        addSheetButton(sheetCard, "▶  Play on YouTube", null,
                () -> SearchEngine.openYouTubeVideo(this, h.videoId));
        addSheetButton(sheetCard, "☆  Save to Watchlist", null, () ->
                SearchEngine.saveMediaToWatchlistAsync(this, h, () ->
                        Toast.makeText(this, "Saved to Watchlist", Toast.LENGTH_SHORT).show()));
        showSheet();
    }

    private void openRecentSheet(SearchEngine.Hit h) {
        beginSheet();
        sheetCard.addView(sheetLabel("\u201C" + h.title + "\u201D", 16, 700, TEXT));
        addSheetButton(sheetCard, "Search again", null, () -> pickHit(h));
        addSheetButton(sheetCard, "Remove from recent", null, () -> removeRecentQuery(h.title));
        addSheetButton(sheetCard, "Clear all recent searches", null, () -> {
            recentPrefs().edit().remove("recent").apply();
            merge();
        });
        showSheet();
    }

    // ---------------------------------------------------------------- phone QR

    private boolean startPhone() {
        if (phonePage != null && !phonePage.isClosed()) return true;
        InetAddress lan = PhonePage.lanAddress(this);
        if (lan == null) return false;
        try {
            phonePage = new PhonePage(lan, PhonePage.Mode.KEYBOARD, new PhonePage.Listener() {
                @Override public void checking() {}

                @Override public void onKeyboardType(String text, boolean submit) {
                    main.post(() -> {
                        if (!isFinishing() && !isDestroyed()) applyExternalText(text, submit);
                    });
                }

                @Override public void closed(boolean expired) {
                    main.post(() -> {
                        phoneQr = null;
                        phoneUrl = null;
                        if (canvas != null) canvas.invalidate();
                    });
                }
            });
            phoneUrl = phonePage.url;
            phoneQr = encodeQrBitmap(phoneUrl, px(176));
            if (canvas != null) canvas.invalidate();
            return true;
        } catch (Exception e) {
            hidePhone();
            return false;
        }
    }

    private void showPhone() {
        if (!startPhone() || phoneQr == null) {
            Toast.makeText(this, "Connect TV to Wi-Fi to type from your phone", Toast.LENGTH_SHORT).show();
            return;
        }
        if (canvas != null) canvas.invalidate();
    }

    private void hidePhone() {
        PhonePage p = phonePage;
        phonePage = null;
        phoneQr = null;
        phoneUrl = null;
        if (p != null) p.close();
        if (canvas != null) canvas.invalidate();
    }

    private static Bitmap encodeQrBitmap(String text, int targetPx) {
        boolean[][] modules = Qr.encode(text);
        int n = modules.length;
        int scale = Math.max(2, targetPx / n);
        int size = n * scale;
        int[] pixels = new int[size * size];
        Arrays.fill(pixels, Color.WHITE);
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                if (!modules[y][x]) continue;
                for (int dy = 0; dy < scale; dy++) {
                    int rowOff = (y * scale + dy) * size + x * scale;
                    for (int dx = 0; dx < scale; dx++) {
                        pixels[rowOff + dx] = 0xFF000000;
                    }
                }
            }
        }
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888);
    }

    // ---------------------------------------------------------------- thumbnails

    private static String thumbKey(SearchEngine.Hit h) {
        if (h.kind == SearchEngine.KIND_APP || h.kind == SearchEngine.KIND_IN_APP) return "app:" + h.pkg;
        if (h.localArtFile != null) return "file:" + h.localArtFile.getAbsolutePath();
        return h.thumbUrl != null ? "url:" + h.thumbUrl : null;
    }

    private Bitmap getThumb(SearchEngine.Hit h, Runnable onLoaded) {
        String key = thumbKey(h);
        if (key == null) return null;
        Bitmap cached = thumbs.get(key);
        if (cached != null) return cached;

        List<Runnable> waiters = activeThumbLoads.get(key);
        if (waiters != null) {
            if (onLoaded != null) waiters.add(onLoaded);
            return null;
        }
        waiters = new ArrayList<>(2);
        if (onLoaded != null) waiters.add(onLoaded);
        activeThumbLoads.put(key, waiters);

        final int kind = h.kind;
        final String pkg = h.pkg;
        final String thumbUrl = h.thumbUrl;
        final File localFile = h.localArtFile;
        final String keyFinal = key;

        imgExec.execute(() -> {
            Bitmap bmp = null;
            try {
                if (kind == SearchEngine.KIND_APP || kind == SearchEngine.KIND_IN_APP) {
                    bmp = loadAppThumb(pkg);
                } else if (localFile != null && localFile.isFile()) {
                    bmp = decodeFileSampled(localFile, 144, true);
                } else if (thumbUrl != null && !thumbUrl.isEmpty()) {
                    if (kind == SearchEngine.KIND_LIVETV) {
                        File cache = LiveTvActivity.logoCacheFile(this, thumbUrl);
                        if (cache != null && !cache.isFile()) {
                            byte[] raw = SearchEngine.httpBytes(thumbUrl, 4000, 6000, 128 * 1024);
                            if (raw != null && raw.length > 0) {
                                File dir = cache.getParentFile();
                                if (dir != null && !dir.isDirectory()) dir.mkdirs();
                                File tmp = new File(dir, cache.getName() + ".tmp");
                                try (FileOutputStream os = new FileOutputStream(tmp)) { os.write(raw); }
                                if (!tmp.renameTo(cache)) tmp.delete();
                            }
                        }
                        if (cache != null && cache.isFile()) {
                            bmp = decodeFileSampled(cache, 96, false);
                        }
                    } else {
                        byte[] raw = SearchEngine.httpBytes(thumbUrl, 4000, 6000, 512 * 1024);
                        if (raw != null && raw.length > 0) {
                            bmp = decodeBytesSampled(raw, 144, kind != SearchEngine.KIND_SPORTS);
                        }
                    }
                }
            } catch (Throwable ignored) {}

            final Bitmap result = bmp;
            main.post(() -> {
                List<Runnable> done = activeThumbLoads.remove(keyFinal);
                if (isFinishing() || isDestroyed()) return;
                if (result != null) thumbs.put(keyFinal, result);
                if (done != null) {
                    for (Runnable r : done) r.run();
                }
            });
        });
        return null;
    }

    private Bitmap loadAppThumb(String pkg) {
        if (pkg == null) return null;
        if (AppEntry.LIVE_TV.equals(pkg)) return Tiles.liveTv("Live TV", 128, 72);
        try {
            PackageManager pm = getPackageManager();
            Drawable d = pm.getApplicationBanner(pkg);
            if (d == null) d = pm.getApplicationIcon(pkg);
            if (d == null) return null;
            int iw = Math.max(1, d.getIntrinsicWidth()), ih = Math.max(1, d.getIntrinsicHeight());
            float sc = Math.min(1f, 144f / Math.max(iw, ih));
            int w = Math.max(1, Math.round(iw * sc)), h = Math.max(1, Math.round(ih * sc));
            Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            d.setBounds(0, 0, w, h);
            d.draw(new Canvas(b));
            return b;
        } catch (Throwable e) {
            return null;
        }
    }

    private static Bitmap decodeFileSampled(File f, int targetMax, boolean rgb565) {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getPath(), opts);
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null;
        int s = 1;
        int maxDim = Math.max(opts.outWidth, opts.outHeight);
        while (maxDim / (s * 2) >= targetMax) s *= 2;
        opts.inJustDecodeBounds = false;
        opts.inSampleSize = s;
        opts.inPreferredConfig = rgb565 ? Bitmap.Config.RGB_565 : Bitmap.Config.ARGB_8888;
        return BitmapFactory.decodeFile(f.getPath(), opts);
    }

    private static Bitmap decodeBytesSampled(byte[] raw, int targetMax, boolean rgb565) {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null;
        int s = 1;
        int maxDim = Math.max(opts.outWidth, opts.outHeight);
        while (maxDim / (s * 2) >= targetMax) s *= 2;
        opts.inJustDecodeBounds = false;
        opts.inSampleSize = s;
        opts.inPreferredConfig = rgb565 ? Bitmap.Config.RGB_565 : Bitmap.Config.ARGB_8888;
        return BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
    }

    // ---------------------------------------------------------------- Canvas View & D-pad Engine

    private final class SearchCanvasView extends View {
        // 960 x 540 dp layout coordinates
        private static final float PANEL_L = 32f, PANEL_R = 468f, PANEL_T = 60f, PANEL_B = 518f;
        private static final float INNER_L = 46f, INNER_R = 454f, BOX_T = 74f, BOX_H = 44f;
        private static final float KEY_TOP = 130f, KEY_W = 41.2f, KEY_PITCH_Y = 53f, KEY_DRAW_H = 48f, GAP = 4f;
        private static final float RES_PANEL_L = 484f, RES_PANEL_R = 928f;
        private static final float LIST_L = 498f, LIST_R = 914f, FILTER_T = 74f, FILTER_H = 30f;
        private static final float LIST_T = 116f, ROW_PITCH = 64f, ROW_DRAW_H = 58f;

        private final Paint panelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tilePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint vectorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint qrPaint = new Paint();

        private final TextPaint hPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint subPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint fieldPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint keyPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint specialPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint pillPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint rowTitlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint rowSubPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint badgePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint hintPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);

        private final RectF r = new RectF(), slotR = new RectF(), qrBox = new RectF();
        private final Rect srcR = new Rect();
        private final Path clipPath = new Path();
        private final int[] filterCounts = new int[FILTERS.length];

        SearchCanvasView(Context ctx) {
            super(ctx);
            setFocusable(true);
            setFocusableInTouchMode(true);

            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeWidth(pxf(1f));
            qrPaint.setFilterBitmap(false);

            hPaint.setTypeface(outfit(700));
            hPaint.setTextSize(pxf(22f));
            hPaint.setColor(TEXT);

            subPaint.setTypeface(outfit(500));
            subPaint.setTextSize(pxf(11.5f));
            subPaint.setColor(TEXT2);

            fieldPaint.setTypeface(outfit(500));
            fieldPaint.setTextSize(pxf(15f));
            fieldPaint.setColor(TEXT);

            keyPaint.setTypeface(outfit(500));
            keyPaint.setTextSize(pxf(15.5f));
            keyPaint.setTextAlign(Paint.Align.CENTER);

            specialPaint.setTypeface(outfit(600));
            specialPaint.setTextSize(pxf(12f));
            specialPaint.setTextAlign(Paint.Align.CENTER);

            pillPaint.setTypeface(outfit(600));
            pillPaint.setTextSize(pxf(11f));

            rowTitlePaint.setTypeface(outfit(600));
            rowTitlePaint.setTextSize(pxf(13.5f));

            rowSubPaint.setTypeface(outfit(400));
            rowSubPaint.setTextSize(pxf(11f));

            badgePaint.setTypeface(outfit(700));
            badgePaint.setTextSize(pxf(9.5f));

            hintPaint.setTypeface(outfit(400));
            hintPaint.setTextSize(pxf(10.5f));
            hintPaint.setColor(0x80F5F5F7);
        }

        @Override
        public void onWindowFocusChanged(boolean hasWindowFocus) {
            super.onWindowFocusChanged(hasWindowFocus);
            if (hasWindowFocus && !sheetOpen && !isFinishing()) requestFocus();
        }

        @Override
        protected void onDraw(Canvas c) {
            drawHeader(c);

            // Left panel (keyboard)
            r.set(pxf(PANEL_L), pxf(PANEL_T), pxf(PANEL_R), pxf(PANEL_B));
            panelPaint.setColor(PANEL);
            c.drawRoundRect(r, pxf(18f), pxf(18f), panelPaint);
            strokePaint.setColor(PANEL_STROKE);
            strokePaint.setStrokeWidth(pxf(1f));
            c.drawRoundRect(r, pxf(18f), pxf(18f), strokePaint);

            // Right panel (results / phone QR)
            r.set(pxf(RES_PANEL_L), pxf(PANEL_T), pxf(RES_PANEL_R), pxf(PANEL_B));
            c.drawRoundRect(r, pxf(18f), pxf(18f), panelPaint);
            c.drawRoundRect(r, pxf(18f), pxf(18f), strokePaint);

            drawField(c);
            drawKeys(c);

            if (phoneQr != null) {
                drawPhoneQr(c);
            } else {
                drawFilters(c);
                drawResults(c);
            }
        }

        private void drawHeader(Canvas c) {
            c.drawText("Search", pxf(34f), pxf(38f), hPaint);
            String titleW = "Search";
            float statusX = pxf(34f) + hPaint.measureText(titleW) + pxf(14f);

            String typed = query.toString().trim();
            String status;
            if (phoneQr != null) status = "Type on your phone over Wi-Fi";
            else if (typed.isEmpty()) status = localIndex == null ? "Indexing TV…"
                    : (filter == FILTER_LIVETV ? "Popular on Live TV" : "Ready");
            else if (searchingOnline) status = hits.size() + " found · Searching online…";
            else status = hits.size() + (hits.size() == 1 ? " result" : " results");

            subPaint.setColor(searchingOnline ? ACCENT : TEXT2);
            c.drawText(status, statusX, pxf(37f), subPaint);

            // Clock + remote tip on top right
            hPaint.setTextSize(pxf(14f));
            hPaint.setTextAlign(Paint.Align.RIGHT);
            hPaint.setColor(TEXT);
            float clockW = hPaint.measureText(clockText);
            c.drawText(clockText, pxf(926f), pxf(36f), hPaint);
            hPaint.setTextAlign(Paint.Align.LEFT);
            hPaint.setTextSize(pxf(22f));

            hintPaint.setTextAlign(Paint.Align.RIGHT);
            c.drawText("Hold OK = Space  ·  Play/Pause = Space  ·  ≡ Options",
                    pxf(926f) - clockW - pxf(16f), pxf(35f), hintPaint);
            hintPaint.setTextAlign(Paint.Align.LEFT);
        }

        private void drawField(Canvas c) {
            r.set(pxf(INNER_L), pxf(BOX_T), pxf(INNER_R), pxf(BOX_T + BOX_H));
            tilePaint.setShader(null);
            tilePaint.setColor(inBox ? 0x26FFFFFF : 0xFF0B0D13);
            c.drawRoundRect(r, pxf(22f), pxf(22f), tilePaint);
            strokePaint.setColor(inBox ? ACCENT : 0x33FFFFFF);
            strokePaint.setStrokeWidth(pxf(inBox ? 1.8f : 1f));
            c.drawRoundRect(r, pxf(22f), pxf(22f), strokePaint);
            strokePaint.setStrokeWidth(pxf(1f));

            // Magnifier icon
            float iconCx = r.left + pxf(22f), iconCy = r.centerY();
            drawSearchGlyph(c, iconCx, iconCy, pxf(6f), TEXT2);

            float tx = r.left + pxf(40f);
            float room = r.right - pxf(16f) - tx;
            Paint.FontMetrics fm = fieldPaint.getFontMetrics();
            float base = r.centerY() - (fm.ascent + fm.descent) / 2f;

            if (query.length() == 0) {
                fieldPaint.setColor(0x66F5F5F7);
                String hint = filter == FILTER_LIVETV
                        ? "Channel, show, language…"
                        : "Live TV, movie, show, app…";
                c.drawText(hint, tx, base, fieldPaint);
                tilePaint.setColor(ACCENT);
                c.drawRect(tx, r.centerY() - pxf(10f), tx + pxf(1.8f), r.centerY() + pxf(10f), tilePaint);
                return;
            }

            fieldPaint.setColor(TEXT);
            String full = query.toString();
            int safeCaret = Math.max(0, Math.min(full.length(), caret));
            float upTo = fieldPaint.measureText(full, 0, safeCaret);
            float scrollX = Math.max(0f, upTo - room + pxf(4f));

            c.save();
            c.clipRect(tx, r.top, tx + room + pxf(4f), r.bottom);
            c.drawText(full, tx - scrollX, base, fieldPaint);
            float cx = tx - scrollX + upTo + pxf(1.5f);
            tilePaint.setColor(ACCENT);
            c.drawRect(cx, r.centerY() - pxf(10f), cx + pxf(1.8f), r.centerY() + pxf(10f), tilePaint);
            c.restore();
        }

        private void drawKeys(Canvas c) {
            boolean dimming = !liveNext.isEmpty();
            for (int y = 0; y < ROWS; y++) {
                int x = 0;
                while (x < COLS) {
                    int key = grid[y][x], end = x;
                    while (end + 1 < COLS && grid[y][end + 1] == key) end++;

                    float kt = KEY_TOP + y * KEY_PITCH_Y;
                    r.set(pxf(INNER_L + x * KEY_W), pxf(kt),
                            pxf(INNER_L + (end + 1) * KEY_W - GAP), pxf(kt + KEY_DRAW_H));

                    boolean on = list < 0 && !inBox && !inFilter && y == row && x <= col && col <= end;

                    tilePaint.setShader(null);
                    if (key == K_RESULTS) {
                        tilePaint.setColor(on ? TEXT : ACCENT);
                        c.drawRoundRect(r, pxf(10f), pxf(10f), tilePaint);
                    } else if (on) {
                        tilePaint.setColor(TEXT);
                        c.drawRoundRect(r, pxf(10f), pxf(10f), tilePaint);
                    } else if (key == K_PHONE) {
                        tilePaint.setShader(new LinearGradient(r.left, r.top, r.right, r.top,
                                0x306EE7D2, 0x166EE7D2, Shader.TileMode.CLAMP));
                        tilePaint.setColor(Color.WHITE);
                        c.drawRoundRect(r, pxf(10f), pxf(10f), tilePaint);
                        tilePaint.setShader(null);
                        strokePaint.setColor(0x446EE7D2);
                        c.drawRoundRect(r, pxf(10f), pxf(10f), strokePaint);
                    } else if (key == K_SYMBOLS) {
                        tilePaint.setColor(0x2E7CC8FF);
                        c.drawRoundRect(r, pxf(10f), pxf(10f), tilePaint);
                    } else if (key == K_SHIFT && shift) {
                        tilePaint.setColor(0x55FFFFFF);
                        c.drawRoundRect(r, pxf(10f), pxf(10f), tilePaint);
                    } else {
                        tilePaint.setColor(0x1EFFFFFF);
                        c.drawRoundRect(r, pxf(10f), pxf(10f), tilePaint);
                    }

                    if (key < K_SPACE) {
                        boolean bright = on || !dimming || liveNext.contains((char) key);
                        keyPaint.setColor(on ? INK : (bright ? TEXT : 0x55F5F5F7));
                        String ch = String.valueOf(capitalNext() ? Character.toUpperCase((char) key) : (char) key);
                        Paint.FontMetrics fm = keyPaint.getFontMetrics();
                        float ty = r.centerY() - (fm.ascent + fm.descent) / 2f;
                        c.drawText(ch, r.centerX(), ty, keyPaint);
                    } else {
                        drawSpecialKey(c, key, r, on);
                    }
                    x = end + 1;
                }
            }
        }

        private void drawSpecialKey(Canvas c, int key, RectF box, boolean on) {
            Paint.FontMetrics fm = specialPaint.getFontMetrics();
            float ty = box.centerY() - (fm.ascent + fm.descent) / 2f;

            switch (key) {
                case K_DELETE: {
                    int colInk = on ? INK : CORAL;
                    specialPaint.setColor(on ? INK : TEXT);
                    float wText = specialPaint.measureText("Del");
                    float gx = box.centerX() - (pxf(14f) + wText) / 2f;
                    drawBackspaceGlyph(c, gx + pxf(6f), box.centerY(), colInk);
                    specialPaint.setTextAlign(Paint.Align.LEFT);
                    c.drawText("Del", gx + pxf(16f), ty, specialPaint);
                    specialPaint.setTextAlign(Paint.Align.CENTER);
                    break;
                }
                case K_CLEAR: {
                    int colInk = on ? INK : AMBER;
                    specialPaint.setColor(on ? INK : TEXT);
                    float wText = specialPaint.measureText("Clear");
                    float gx = box.centerX() - (pxf(13f) + wText) / 2f;
                    drawClearGlyph(c, gx + pxf(4.5f), box.centerY(), colInk);
                    specialPaint.setTextAlign(Paint.Align.LEFT);
                    c.drawText("Clear", gx + pxf(14f), ty, specialPaint);
                    specialPaint.setTextAlign(Paint.Align.CENTER);
                    break;
                }
                case K_SPACE: {
                    specialPaint.setColor(on ? INK : TEXT);
                    c.drawText("Space", box.centerX(), ty - pxf(2f), specialPaint);
                    tilePaint.setColor(on ? 0x88111216 : 0x88F5F5F7);
                    c.drawRect(box.centerX() - pxf(18f), box.centerY() + pxf(8f),
                            box.centerX() + pxf(18f), box.centerY() + pxf(9.8f), tilePaint);
                    break;
                }
                case K_SHIFT:
                    specialPaint.setColor(on ? INK : TEXT);
                    c.drawText(shift ? "AA" : "Aa", box.centerX(), ty, specialPaint);
                    break;
                case K_SYMBOLS:
                    specialPaint.setColor(on ? INK : 0xFFA8DCFF);
                    c.drawText(symbols ? "abc" : "#+=", box.centerX(), ty, specialPaint);
                    break;
                case K_RESULTS: {
                    specialPaint.setColor(INK);
                    String lbl = hits.isEmpty() ? "Filter →" : "Results (" + hits.size() + ") →";
                    c.drawText(lbl, box.centerX(), ty, specialPaint);
                    break;
                }
                case K_PHONE: {
                    int colInk = on ? INK : TEAL;
                    String lbl = phoneQr != null ? "Hide phone keyboard" : "Type on your phone";
                    specialPaint.setColor(on ? INK : TEXT);
                    float tw = specialPaint.measureText(lbl);
                    float gx = box.centerX() - (pxf(14f) + tw) / 2f;
                    drawPhoneGlyph(c, gx + pxf(5f), box.centerY(), colInk);
                    specialPaint.setTextAlign(Paint.Align.LEFT);
                    c.drawText(lbl, gx + pxf(15f), ty, specialPaint);
                    specialPaint.setTextAlign(Paint.Align.CENTER);
                    break;
                }
            }
        }

        private void drawFilters(Canvas c) {
            boolean emptyQ = query.toString().trim().isEmpty();
            if (emptyQ && allHits.isEmpty()) return;

            for (int i = 0; i < FILTERS.length; i++) {
                if (i == 0) filterCounts[i] = allHits.size();
                else {
                    int cnt = 0;
                    for (SearchEngine.Hit h : allHits) if (matchesFilter(h, i)) cnt++;
                    filterCounts[i] = cnt;
                }
            }

            float avail = LIST_R - LIST_L;
            float gap = 6f;
            float sp = 11f;
            for (; sp >= 8.5f; sp -= 0.5f) {
                pillPaint.setTextSize(pxf(sp));
                float total = 0f;
                for (int i = 0; i < FILTERS.length; i++) {
                    String txt = FILTERS[i] + " " + filterCounts[i];
                    total += (pillPaint.measureText(txt) / dp) + 18f + gap;
                }
                if (total - gap <= avail) break;
            }

            float x = LIST_L;
            Paint.FontMetrics fm = pillPaint.getFontMetrics();
            for (int i = 0; i < FILTERS.length; i++) {
                String lbl = FILTERS[i];
                String cnt = String.valueOf(filterCounts[i]);
                String full = lbl + " " + cnt;
                float w = (pillPaint.measureText(full) / dp) + 18f;
                r.set(pxf(x), pxf(FILTER_T), pxf(x + w), pxf(FILTER_T + FILTER_H));

                boolean chosen = i == filter;
                boolean focused = inFilter && chosen;
                tilePaint.setShader(null);
                if (chosen) {
                    tilePaint.setColor(TEXT);
                    c.drawRoundRect(r, r.height() / 2f, r.height() / 2f, tilePaint);
                    if (focused) {
                        strokePaint.setColor(ACCENT);
                        strokePaint.setStrokeWidth(pxf(2.2f));
                        c.drawRoundRect(r.left - pxf(2.5f), r.top - pxf(2.5f),
                                r.right + pxf(2.5f), r.bottom + pxf(2.5f),
                                r.height() / 2f + pxf(2.5f), r.height() / 2f + pxf(2.5f), strokePaint);
                        strokePaint.setStrokeWidth(pxf(1f));
                    }
                } else {
                    tilePaint.setColor(0x16FFFFFF);
                    c.drawRoundRect(r, r.height() / 2f, r.height() / 2f, tilePaint);
                }

                float ty = r.centerY() - (fm.ascent + fm.descent) / 2f;
                float tx = r.left + pxf(8.5f);
                pillPaint.setColor(chosen ? INK : (filterCounts[i] == 0 ? 0x55F5F5F7 : TEXT));
                c.drawText(lbl, tx, ty, pillPaint);

                float lw = pillPaint.measureText(lbl + " ");
                pillPaint.setColor(chosen ? 0x99111216 : (filterCounts[i] == 0 ? 0x40F5F5F7 : 0x80F5F5F7));
                c.drawText(cnt, tx + lw, ty, pillPaint);
                x += w + gap;
            }
        }

        private void drawResults(Canvas c) {
            boolean filterVisible = !query.toString().trim().isEmpty() || !allHits.isEmpty();
            float startT = filterVisible ? LIST_T : (FILTER_T + 8f);

            if (hits.isEmpty()) {
                subPaint.setColor(TEXT2);
                String typed = query.toString().trim();
                String msg;
                if (typed.isEmpty()) {
                    msg = "Search Live TV channels, movies, shows, apps & YouTube";
                } else if (filter != FILTER_ALL && !allHits.isEmpty()) {
                    msg = "No " + FILTERS[filter] + " matches for \u201C" + typed + "\u201D";
                } else if (searchingOnline) {
                    msg = "Searching streaming catalogs & YouTube…";
                } else {
                    msg = "Nothing found for \u201C" + typed + "\u201D";
                }
                c.drawText(String.valueOf(TextUtils.ellipsize(msg, subPaint, pxf(LIST_R - LIST_L - 16f), TextUtils.TruncateAt.END)),
                        pxf(LIST_L + 8f), pxf(startT + 36f), subPaint);
                return;
            }

            for (int i = 0; i < 6 && listFrom + i < hits.size(); i++) {
                SearchEngine.Hit h = hits.get(listFrom + i);
                boolean on = !inFilter && (listFrom + i == list);
                float rt = startT + i * ROW_PITCH;
                r.set(pxf(LIST_L), pxf(rt), pxf(LIST_R), pxf(rt + ROW_DRAW_H));

                tilePaint.setShader(null);
                tilePaint.setColor(on ? TEXT : 0x12FFFFFF);
                c.drawRoundRect(r, pxf(12f), pxf(12f), tilePaint);

                float slotSz = ROW_DRAW_H - 12f;
                float sx = r.left + pxf(7f), sy = r.centerY() - pxf(slotSz / 2f);
                slotR.set(sx, sy, sx + pxf(slotSz), sy + pxf(slotSz));
                drawHitThumb(c, h, slotR, on);

                // Badge pill on right
                float textEnd = r.right - pxf(12f);
                if (h.badge != null && !h.badge.isEmpty()) {
                    float bw = badgePaint.measureText(h.badge) + pxf(14f);
                    float bh = pxf(20f);
                    RectF br = new RectF(r.right - pxf(10f) - bw, r.centerY() - bh / 2f, r.right - pxf(10f), r.centerY() + bh / 2f);
                    boolean isLive = h.badge.contains("LIVE");
                    boolean isYt = "YT".equals(h.badge);
                    int bgCol = on ? (isLive ? 0xFF1A7F37 : 0x18111216)
                            : (isLive ? 0x3330D158 : (isYt ? 0x33FF453A : 0x1FFFFFFF));
                    int fgCol = on ? (isLive ? Color.WHITE : INK)
                            : (isLive ? LIVE_GREEN : (isYt ? 0xFFFF7A70 : TEXT));
                    tilePaint.setColor(bgCol);
                    c.drawRoundRect(br, bh / 2f, bh / 2f, tilePaint);
                    Paint.FontMetrics bfm = badgePaint.getFontMetrics();
                    badgePaint.setColor(fgCol);
                    c.drawText(h.badge, br.left + pxf(7f), br.centerY() - (bfm.ascent + bfm.descent) / 2f, badgePaint);
                    textEnd = br.left - pxf(10f);
                }

                float tx = slotR.right + pxf(12f);
                float room = Math.max(pxf(40f), textEnd - tx);

                rowTitlePaint.setColor(on ? INK : TEXT);
                rowSubPaint.setColor(on ? 0xAA111216 : TEXT2);
                c.drawText(String.valueOf(TextUtils.ellipsize(h.title, rowTitlePaint, room, TextUtils.TruncateAt.END)),
                        tx, r.centerY() - pxf(4f), rowTitlePaint);
                c.drawText(String.valueOf(TextUtils.ellipsize(h.subtitle, rowSubPaint, room, TextUtils.TruncateAt.END)),
                        tx, r.centerY() + pxf(14f), rowSubPaint);
            }

            if (hits.size() > 6) {
                hintPaint.setTextAlign(Paint.Align.RIGHT);
                int cur = list >= 0 ? list + 1 : 1;
                c.drawText(cur + " of " + hits.size(), pxf(LIST_R - 4f), pxf(PANEL_B - 8f), hintPaint);
                hintPaint.setTextAlign(Paint.Align.LEFT);
            }
        }

        private void drawHitThumb(Canvas c, SearchEngine.Hit h, RectF box, boolean onRow) {
            boolean isLogoSlot = h.kind == SearchEngine.KIND_LIVETV || h.kind == SearchEngine.KIND_SPORTS;
            tilePaint.setColor(isLogoSlot ? (onRow ? 0x16000000 : 0x26FFFFFF)
                    : (onRow ? 0x14000000 : 0x22FFFFFF));
            c.drawRoundRect(box, pxf(9f), pxf(9f), tilePaint);

            Bitmap bmp = getThumb(h, this::invalidate);
            if (bmp != null && !bmp.isRecycled()) {
                int bw = bmp.getWidth(), bh = bmp.getHeight();
                RectF dst = new RectF();
                if (h.kind == SearchEngine.KIND_YOUTUBE || h.kind == SearchEngine.KIND_LIBRARY && bw >= bh) {
                    // Landscape thumbnail cropped neatly inside square
                    int side = Math.min(bw, bh);
                    srcR.set((bw - side) / 2, (bh - side) / 2, (bw + side) / 2, (bh + side) / 2);
                    dst.set(box);
                } else {
                    float pad = isLogoSlot ? pxf(4f) : pxf(1f);
                    float aw = box.width() - pad * 2f, ah = box.height() - pad * 2f;
                    float sc = Math.min(aw / bw, ah / bh);
                    float dw = bw * sc, dh = bh * sc;
                    srcR.set(0, 0, bw, bh);
                    dst.set(box.centerX() - dw / 2f, box.centerY() - dh / 2f,
                            box.centerX() + dw / 2f, box.centerY() + dh / 2f);
                }
                c.save();
                clipPath.reset();
                clipPath.addRoundRect(box, pxf(9f), pxf(9f), Path.Direction.CW);
                c.clipPath(clipPath);
                c.drawBitmap(bmp, srcR, dst, bmpPaint);
                c.restore();
                return;
            }

            // Crisp fallback glyph
            int colInk = onRow ? INK : TEXT;
            switch (h.kind) {
                case SearchEngine.KIND_LIVETV:
                    drawTvGlyph(c, box.centerX(), box.centerY(), onRow ? INK : LIVE_GREEN);
                    break;
                case SearchEngine.KIND_RECENT:
                case SearchEngine.KIND_IN_APP:
                    drawSearchGlyph(c, box.centerX() - pxf(1f), box.centerY() - pxf(1f), pxf(5.5f), colInk);
                    break;
                case SearchEngine.KIND_YOUTUBE:
                    drawPlayGlyph(c, box.centerX(), box.centerY(), onRow ? INK : 0xFFFF6961);
                    break;
                default: {
                    badgePaint.setTextAlign(Paint.Align.CENTER);
                    badgePaint.setColor(colInk);
                    badgePaint.setTextSize(pxf(15f));
                    String ch = h.title.isEmpty() ? "?" : h.title.substring(0, 1).toUpperCase(Locale.ROOT);
                    Paint.FontMetrics fm = badgePaint.getFontMetrics();
                    c.drawText(ch, box.centerX(), box.centerY() - (fm.ascent + fm.descent) / 2f, badgePaint);
                    badgePaint.setTextAlign(Paint.Align.LEFT);
                    badgePaint.setTextSize(pxf(9.5f));
                    break;
                }
            }
        }

        private void drawPhoneQr(Canvas c) {
            float cx = pxf((RES_PANEL_L + RES_PANEL_R) / 2f);
            float qrDraw = pxf(176f);
            float pad = pxf(12f);
            float topY = pxf(PANEL_T + 58f);

            qrBox.set(cx - qrDraw / 2f - pad, topY - pad, cx + qrDraw / 2f + pad, topY + qrDraw + pad);
            tilePaint.setShader(null);
            tilePaint.setColor(Color.WHITE);
            c.drawRoundRect(qrBox, pxf(14f), pxf(14f), tilePaint);

            RectF imgDst = new RectF(cx - qrDraw / 2f, topY, cx + qrDraw / 2f, topY + qrDraw);
            c.drawBitmap(phoneQr, null, imgDst, qrPaint);

            subPaint.setTextAlign(Paint.Align.CENTER);
            subPaint.setColor(TEXT);
            subPaint.setTextSize(pxf(14f));
            c.drawText("Scan with your phone on Wi-Fi", cx, qrBox.bottom + pxf(34f), subPaint);

            subPaint.setColor(TEAL);
            subPaint.setTextSize(pxf(11.5f));
            if (phoneUrl != null) {
                c.drawText(String.valueOf(TextUtils.ellipsize(phoneUrl, subPaint, pxf(390f), TextUtils.TruncateAt.MIDDLE)),
                        cx, qrBox.bottom + pxf(58f), subPaint);
            }

            subPaint.setColor(TEXT2);
            subPaint.setTextSize(pxf(11.5f));
            c.drawText("Results update live on TV as you type", cx, qrBox.bottom + pxf(82f), subPaint);
            c.drawText("Press Back or OK on \"Type on your phone\" to hide", cx, qrBox.bottom + pxf(104f), subPaint);
            subPaint.setTextAlign(Paint.Align.LEFT);
        }

        // ---- Crisp vector glyphs drawn natively ----

        private void drawSearchGlyph(Canvas c, float cx, float cy, float radius, int color) {
            vectorPaint.setStyle(Paint.Style.STROKE);
            vectorPaint.setStrokeWidth(pxf(1.8f));
            vectorPaint.setStrokeCap(Paint.Cap.ROUND);
            vectorPaint.setColor(color);
            c.drawCircle(cx, cy, radius, vectorPaint);
            float d = radius * 0.72f;
            c.drawLine(cx + d, cy + d, cx + radius * 1.45f, cy + radius * 1.45f, vectorPaint);
        }

        private void drawBackspaceGlyph(Canvas c, float cx, float cy, int color) {
            vectorPaint.setStyle(Paint.Style.STROKE);
            vectorPaint.setStrokeWidth(pxf(1.6f));
            vectorPaint.setStrokeCap(Paint.Cap.ROUND);
            vectorPaint.setStrokeJoin(Paint.Join.ROUND);
            vectorPaint.setColor(color);
            Path p = new Path();
            p.moveTo(cx - pxf(6f), cy);
            p.lineTo(cx - pxf(1.5f), cy - pxf(4.5f));
            p.lineTo(cx + pxf(6f), cy - pxf(4.5f));
            p.lineTo(cx + pxf(6f), cy + pxf(4.5f));
            p.lineTo(cx - pxf(1.5f), cy + pxf(4.5f));
            p.close();
            c.drawPath(p, vectorPaint);
            c.drawLine(cx + pxf(0.5f), cy - pxf(2f), cx + pxf(3.8f), cy + pxf(2f), vectorPaint);
            c.drawLine(cx + pxf(3.8f), cy - pxf(2f), cx + pxf(0.5f), cy + pxf(2f), vectorPaint);
        }

        private void drawClearGlyph(Canvas c, float cx, float cy, int color) {
            vectorPaint.setStyle(Paint.Style.STROKE);
            vectorPaint.setStrokeWidth(pxf(1.8f));
            vectorPaint.setStrokeCap(Paint.Cap.ROUND);
            vectorPaint.setColor(color);
            float d = pxf(4f);
            c.drawLine(cx - d, cy - d, cx + d, cy + d, vectorPaint);
            c.drawLine(cx + d, cy - d, cx - d, cy + d, vectorPaint);
        }

        private void drawPhoneGlyph(Canvas c, float cx, float cy, int color) {
            vectorPaint.setStyle(Paint.Style.STROKE);
            vectorPaint.setStrokeWidth(pxf(1.6f));
            vectorPaint.setColor(color);
            RectF pr = new RectF(cx - pxf(4.2f), cy - pxf(6.5f), cx + pxf(4.2f), cy + pxf(6.5f));
            c.drawRoundRect(pr, pxf(1.8f), pxf(1.8f), vectorPaint);
            vectorPaint.setStyle(Paint.Style.FILL);
            c.drawCircle(cx, cy + pxf(3.6f), pxf(0.9f), vectorPaint);
        }

        private void drawTvGlyph(Canvas c, float cx, float cy, int color) {
            vectorPaint.setStyle(Paint.Style.STROKE);
            vectorPaint.setStrokeWidth(pxf(1.8f));
            vectorPaint.setColor(color);
            RectF tr = new RectF(cx - pxf(9f), cy - pxf(6f), cx + pxf(9f), cy + pxf(6f));
            c.drawRoundRect(tr, pxf(2.5f), pxf(2.5f), vectorPaint);
            c.drawLine(cx - pxf(4f), cy + pxf(9f), cx + pxf(4f), cy + pxf(9f), vectorPaint);
        }

        private void drawPlayGlyph(Canvas c, float cx, float cy, int color) {
            vectorPaint.setStyle(Paint.Style.FILL);
            vectorPaint.setColor(color);
            Path p = new Path();
            p.moveTo(cx - pxf(4f), cy - pxf(6f));
            p.lineTo(cx + pxf(7f), cy);
            p.lineTo(cx - pxf(4f), cy + pxf(6f));
            p.close();
            c.drawPath(p, vectorPaint);
        }

        // ---- D-pad + Remote + Hardware Keyboard input ----

        @Override
        public boolean onKeyDown(int code, KeyEvent e) {
            boolean first = e.getRepeatCount() == 0;
            switch (code) {
                case KeyEvent.KEYCODE_BACK:
                case KeyEvent.KEYCODE_ESCAPE:
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP:
                    move(0, -1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    move(0, 1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    move(-1, 0);
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    move(1, 0);
                    return true;
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_NUMPAD_ENTER:
                case KeyEvent.KEYCODE_BUTTON_A:
                    if (first) {
                        okDown = true;
                        okHeld = false;
                        if (list >= 0) e.startTracking();
                        else if (!inBox && !inFilter && grid[row][col] == K_DELETE) press(K_DELETE);
                    } else if (list < 0 && !inBox && !inFilter) {
                        int key = grid[row][col];
                        if (key == K_DELETE) press(K_DELETE);
                        else if (key < K_SPACE && !okHeld) {
                            okHeld = true;
                            press(K_SPACE);
                        }
                    }
                    return true;
                case KeyEvent.KEYCODE_MENU:
                    if (first && list >= 0 && list < hits.size()) {
                        openContextForResult(hits.get(list));
                    }
                    return true;
                case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                case KeyEvent.KEYCODE_MEDIA_PLAY:
                case KeyEvent.KEYCODE_MEDIA_PAUSE:
                    if (first) press(K_SPACE);
                    return true;
                case KeyEvent.KEYCODE_DEL:
                    press(K_DELETE);
                    return true;
                default: {
                    int u = e.getUnicodeChar();
                    if (u == ' ') {
                        press(K_SPACE);
                        return true;
                    }
                    if (u > ' ' && u < K_SPACE) {
                        insertRaw((char) u);
                        return true;
                    }
                    return super.onKeyDown(code, e);
                }
            }
        }

        @Override
        public boolean onKeyLongPress(int code, KeyEvent e) {
            if ((code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
                    || code == KeyEvent.KEYCODE_NUMPAD_ENTER || code == KeyEvent.KEYCODE_BUTTON_A)
                    && list >= 0 && list < hits.size()) {
                okDown = false;
                openContextForResult(hits.get(list));
                return true;
            }
            return super.onKeyLongPress(code, e);
        }

        @Override
        public boolean onKeyUp(int code, KeyEvent e) {
            if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) {
                if (phoneQr != null) hidePhone();
                else if (list >= 0 || inFilter || inBox) {
                    list = -1;
                    inFilter = false;
                    inBox = false;
                    invalidate();
                } else {
                    finish();
                }
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
                    || code == KeyEvent.KEYCODE_NUMPAD_ENTER || code == KeyEvent.KEYCODE_BUTTON_A) {
                if (!okDown) return true;
                okDown = false;
                if (e.isCanceled()) return true;
                if (inFilter) {
                    if (!hits.isEmpty()) {
                        inFilter = false;
                        list = listFrom = 0;
                        invalidate();
                    }
                } else if (list >= 0) {
                    if (list < hits.size()) pickHit(hits.get(list));
                } else if (inBox) {
                    inBox = false;
                    invalidate();
                } else if (!okHeld && grid[row][col] != K_DELETE) {
                    press(grid[row][col]);
                }
                return true;
            }
            return super.onKeyUp(code, e);
        }

        private void move(int dx, int dy) {
            if (inBox) {
                if (dy > 0) {
                    inBox = false;
                    invalidate();
                    return;
                }
                if (dx != 0) {
                    caret = Math.max(0, Math.min(query.length(), caret + dx));
                    liveNext.clear();
                    invalidate();
                }
                return;
            }
            if (inFilter) {
                if (dx != 0) {
                    int next = filter + dx;
                    if (next < 0) {
                        inFilter = false;
                        invalidate();
                    } else if (next < FILTERS.length) {
                        chooseFilter(next);
                    }
                } else if (dy > 0 && !hits.isEmpty()) {
                    inFilter = false;
                    list = listFrom = 0;
                    keepInView();
                    invalidate();
                }
                return;
            }
            if (list >= 0) {
                if (dx < 0) {
                    list = -1;
                } else if (dy < 0 && list == 0 && filterVisibleNow()) {
                    list = -1;
                    inFilter = true;
                } else if (dy != 0) {
                    list = Math.max(0, Math.min(hits.size() - 1, list + dy));
                }
                keepInView();
                invalidate();
                return;
            }
            if (dx > 0 && lastCol() && phoneQr == null) {
                if (!hits.isEmpty()) {
                    list = listFrom = 0;
                    keepInView();
                    invalidate();
                } else if (filterVisibleNow()) {
                    inFilter = true;
                    invalidate();
                }
                return;
            }
            int key = grid[row][col], c = col, y = row;
            if (dx != 0) {
                c += dx;
                while (c >= 0 && c < COLS && grid[y][c] == key) c += dx;
                if (c < 0 || c >= COLS) return;
            } else {
                y += dy;
                if (y < 0) {
                    inBox = true;
                    liveNext.clear();
                    invalidate();
                    return;
                }
                if (y >= ROWS) return;
            }
            row = y;
            col = c;
            invalidate();
        }

        private boolean filterVisibleNow() {
            return phoneQr == null && (!query.toString().trim().isEmpty() || !allHits.isEmpty());
        }

        private boolean lastCol() {
            for (int c = col + 1; c < COLS; c++) {
                if (grid[row][c] != grid[row][col]) return false;
            }
            return true;
        }

        private void press(int key) {
            switch (key) {
                case K_SPACE:
                    if (caret > 0 && query.charAt(caret - 1) != ' ') {
                        query.insert(caret, ' ');
                        caret++;
                        onQueryChanged();
                    }
                    break;
                case K_DELETE:
                    if (caret > 0) {
                        query.deleteCharAt(caret - 1);
                        caret--;
                        onQueryChanged();
                    }
                    break;
                case K_CLEAR:
                    if (query.length() > 0) {
                        query.setLength(0);
                        caret = 0;
                        onQueryChanged();
                    }
                    break;
                case K_SYMBOLS:
                    symbols = !symbols;
                    fillLetters();
                    invalidate();
                    break;
                case K_SHIFT:
                    shift = !shift;
                    invalidate();
                    break;
                case K_PHONE:
                    if (phoneQr != null) hidePhone();
                    else showPhone();
                    break;
                case K_RESULTS:
                    if (phoneQr != null) hidePhone();
                    if (!hits.isEmpty()) {
                        list = listFrom = 0;
                        inFilter = false;
                        inBox = false;
                        invalidate();
                    } else if (filterVisibleNow()) {
                        inFilter = true;
                        inBox = false;
                        invalidate();
                    }
                    break;
                default:
                    insert((char) key);
                    break;
            }
        }

        private void insert(char ch) {
            if (query.length() >= 100) return;
            query.insert(caret, capitalNext() ? Character.toUpperCase(ch) : ch);
            caret++;
            onQueryChanged();
        }

        private void insertRaw(char ch) {
            if (query.length() >= 100) return;
            query.insert(caret, ch);
            caret++;
            onQueryChanged();
        }

        private boolean capitalNext() {
            return shift;
        }
    }
}
