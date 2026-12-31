package com.bhuvan.velora;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.SparseArray;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;

/**
 * Isolated full live match scorecard activity for Cricket (all innings, batting, bowling,
 * dismissals, extras, DNB, partnerships, venue, toss, PoM, squads) and Football/NBA/NFL
 * (comparative team stats & key scoring events). Holds 0 bytes of Home RAM when closed.
 */
public final class ScorecardActivity extends Activity {
    private static final String TAG = "GlassScorecard";
    private static final String CRICKET_API = "https://site.web.api.espn.com/apis/site/v2/sports/cricket/";
    private static final String OTHER_API = "https://site.api.espn.com/apis/site/v2/sports/";

    private static final int BG = 0xFF090B10;
    private static final int SURFACE = 0xFF10131B;
    private static final int TEXT = 0xFFF5F5F7;
    private static final int TEXT2 = 0xFFA1A1A6;
    private static final int ACCENT = 0xFFF5A623;
    private static final int LIVE_RED = 0xFFFF453A;
    private static final int INK = 0xFF111216;
    private static final long REFRESH_MS = 30_000L;

    static void open(Context ctx, Cricket.Match m) {
        if (m == null) return;
        Intent i = new Intent(ctx, ScorecardActivity.class);
        i.putExtra("id", m.id);
        i.putExtra("eventId", m.eventId != null ? m.eventId : m.id);
        i.putExtra("feed", m.feed);
        i.putExtra("series", m.series);
        i.putExtra("kind", m.kind);
        i.putExtra("name", m.name);
        i.putExtra("t1", m.t1);
        i.putExtra("t2", m.t2);
        i.putExtra("full1", m.full1);
        i.putExtra("full2", m.full2);
        i.putExtra("s1", m.s1);
        i.putExtra("s2", m.s2);
        i.putExtra("img1", m.img1);
        i.putExtra("img2", m.img2);
        i.putExtra("status", m.status);
        i.putExtra("start", m.start);
        i.putExtra("vs", m.vs);
        i.putExtra("watchPkg", m.watchPkg);
        i.putExtra("watchUri", m.watchUri);
        i.putExtra("search", m.search);
        i.putExtra("live", m.live);
        i.putExtra("paused", m.paused);
        i.putExtra("ended", m.ended);
        i.putExtra("football", m.football);
        if (!(ctx instanceof Activity)) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(i);
    }

    private static Cricket.Match fromIntent(Intent i) {
        Cricket.Match m = new Cricket.Match();
        m.id = str(i.getStringExtra("id"));
        m.eventId = str(i.getStringExtra("eventId"));
        if (m.eventId.isEmpty()) m.eventId = m.id;
        m.feed = str(i.getStringExtra("feed"));
        m.series = str(i.getStringExtra("series"));
        m.kind = str(i.getStringExtra("kind"));
        m.name = str(i.getStringExtra("name"));
        m.t1 = str(i.getStringExtra("t1"));
        m.t2 = str(i.getStringExtra("t2"));
        m.full1 = str(i.getStringExtra("full1"));
        m.full2 = str(i.getStringExtra("full2"));
        m.s1 = str(i.getStringExtra("s1"));
        m.s2 = str(i.getStringExtra("s2"));
        m.img1 = i.getStringExtra("img1");
        m.img2 = i.getStringExtra("img2");
        m.status = str(i.getStringExtra("status"));
        m.start = i.getStringExtra("start");
        String vs = i.getStringExtra("vs");
        if (vs != null && !vs.isEmpty()) m.vs = vs;
        m.watchPkg = i.getStringExtra("watchPkg");
        m.watchUri = i.getStringExtra("watchUri");
        m.search = i.getStringExtra("search");
        m.live = i.getBooleanExtra("live", false);
        m.paused = i.getBooleanExtra("paused", false);
        m.ended = i.getBooleanExtra("ended", false);
        m.football = i.getBooleanExtra("football", false);
        return m;
    }

    private static String str(String s) { return s != null ? s : ""; }

    static final class BatRow {
        String name, how, runs, balls, fours, sixes, sr;
        boolean notOut;
    }

    static final class BowlRow {
        String name, overs, maidens, runs, wickets, econ;
    }

    static final class Innings {
        int number;
        String team = "", shortTitle = "", title = "", extras = "", bowlTitle = "", dnb = "";
        final List<BatRow> bat = new ArrayList<>();
        final List<BowlRow> bowl = new ArrayList<>();
        final List<String> partnerships = new ArrayList<>();
    }

    static final class StatRow {
        String label, left, right;
        double leftNum, rightNum;
    }

    static final class Summary {
        String venue = "", toss = "", pom = "", seriesNote = "", statusText = "";
        String s1, s2;
        boolean hasState, live, paused, ended;
        final List<Innings> innings = new ArrayList<>();
        final List<String[]> squads = new ArrayList<>();     // [teamName, "Player1, Player2..."]
        final List<StatRow> stats = new ArrayList<>();
        final List<String> events = new ArrayList<>();
    }

    private float dp;
    private final ExecutorService io = Work.single("ScorecardAct");
    private final Handler main = new Handler(Looper.getMainLooper());

    private Cricket.Match match;
    private Summary card;
    private boolean loading = true;
    private String errorMsg;
    private int selectedInnings = 0;
    private int loadToken;

    private LinearLayout root, actionBar, inningsStrip, bodyWrap, bodyCard;
    private HorizontalScrollView inningsScroll;
    private ScrollView bodyScroll;
    private TextView hCaption, hBadge, hClock, hTeam1, hScore1, hTeam2, hScore2, hStatus, hSub, bHint;
    private ImageView hLogo1, hLogo2;
    private TextView hFallback1, hFallback2;
    private String loadedLogo1, loadedLogo2;
    private TextView btnWatch, btnPin, btnAlerts, btnRefresh;
    private final List<TextView> inningsPills = new ArrayList<>();

    private final Runnable refreshTick = new Runnable() {
        @Override public void run() {
            hClock.setText(fmtClock());
            if (match != null && match.live && !isFinishing()) loadSummary(true);
            main.postDelayed(this, REFRESH_MS);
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
        getWindow().setBackgroundDrawable(null);

        match = fromIntent(getIntent());
        buildUi();
        bindHeader();
        rebuildActions();
        renderBody(true);
        loadSummary(false);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        match = fromIntent(intent);
        card = null;
        errorMsg = null;
        loading = true;
        selectedInnings = 0;
        loadedLogo1 = loadedLogo2 = null;
        applyAmbientWash();
        bindHeader();
        rebuildActions();
        rebuildInningsStrip();
        renderBody(true);
        loadSummary(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        TvUi.onResume(this);
        main.removeCallbacks(refreshTick);
        hClock.setText(fmtClock());
        main.postDelayed(refreshTick, REFRESH_MS);
        rebuildActions();
    }

    @Override
    protected void onPause() {
        TvUi.onPause(this);
        super.onPause();
        main.removeCallbacks(refreshTick);
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_BACKGROUND) {
            if (hLogo1 != null) hLogo1.setImageDrawable(null);
            if (hLogo2 != null) hLogo2.setImageDrawable(null);
            loadedLogo1 = null;
            loadedLogo2 = null;
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        main.removeCallbacksAndMessages(null);
        hLogo1.setImageDrawable(null);
        hLogo2.setImageDrawable(null);
        io.shutdownNow();
    }

    // ------------------------------------------------------------------ UI construction

    private int px(float v) { return Math.round(v * dp); }
    private float pxf(float v) { return v * dp; }

    private Typeface outfit(int weight) {
        return TvUi.outfit(this, weight);
    }

    private TextView tv(String s, float sp, int weight, int color) {
        TextView t = new TextView(this);
        t.setText(s);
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

    private static LinearLayout.LayoutParams lp(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMargins(l, t, r, b);
        return p;
    }

    private void buildUi() {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        applyAmbientWash();
        setContentView(root);

        int edge = px(32);

        // Top caption strip
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(edge, px(14), edge, px(4));
        hCaption = tv("", 11, 500, TEXT2);
        hCaption.setSingleLine(true);
        hCaption.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(hCaption, new LinearLayout.LayoutParams(0, -2, 1f));

        hBadge = tv("", 10, 700, TEXT);
        hBadge.setPadding(px(9), px(3), px(9), px(3));
        top.addView(hBadge, lp(-2, -2, px(12), 0, 0, 0));

        hClock = tv(fmtClock(), 12.5f, 600, TEXT2);
        top.addView(hClock, lp(-2, -2, px(12), 0, 0, 0));
        root.addView(top, new LinearLayout.LayoutParams(-1, -2));

        // 3-column scoreboard hero header
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.HORIZONTAL);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        hero.setPadding(edge, px(4), edge, px(8));

        // Left team
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.HORIZONTAL);
        left.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout logoBox1 = new FrameLayout(this);
        hFallback1 = fallbackCircle(match.t1, match.full1);
        hLogo1 = new ImageView(this);
        hLogo1.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logoBox1.addView(hFallback1, new FrameLayout.LayoutParams(-1, -1));
        logoBox1.addView(hLogo1, new FrameLayout.LayoutParams(-1, -1));
        left.addView(logoBox1, new LinearLayout.LayoutParams(px(40), px(36)));

        LinearLayout lt = new LinearLayout(this);
        lt.setOrientation(LinearLayout.VERTICAL);
        hTeam1 = tv("", 13.5f, 600, TEXT2);
        hTeam1.setSingleLine(true);
        hTeam1.setEllipsize(TextUtils.TruncateAt.END);
        hScore1 = tv("", 20, 700, TEXT);
        hScore1.setSingleLine(true);
        hScore1.setEllipsize(TextUtils.TruncateAt.END);
        lt.addView(hTeam1);
        lt.addView(hScore1, lp(-1, -2, 0, px(1), 0, 0));
        left.addView(lt, lp(0, -2, px(12), 0, 0, 0));
        ((LinearLayout.LayoutParams) lt.getLayoutParams()).weight = 1f;
        hero.addView(left, new LinearLayout.LayoutParams(0, -2, 1.15f));

        // Center match status + PoM/toss note
        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER_HORIZONTAL);
        center.setPadding(px(12), 0, px(12), 0);
        hStatus = tv("", 12, 600, TEXT);
        hStatus.setGravity(Gravity.CENTER);
        hStatus.setMaxLines(2);
        hStatus.setEllipsize(TextUtils.TruncateAt.END);
        hSub = tv("", 10, 400, TEXT2);
        hSub.setGravity(Gravity.CENTER);
        hSub.setMaxLines(2);
        hSub.setEllipsize(TextUtils.TruncateAt.END);
        center.addView(hStatus);
        center.addView(hSub, lp(-1, -2, 0, px(3), 0, 0));
        hero.addView(center, new LinearLayout.LayoutParams(0, -2, 0.95f));

        // Right team
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.HORIZONTAL);
        right.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        LinearLayout rt = new LinearLayout(this);
        rt.setOrientation(LinearLayout.VERTICAL);
        rt.setGravity(Gravity.END);
        hTeam2 = tv("", 13.5f, 600, TEXT2);
        hTeam2.setGravity(Gravity.END);
        hTeam2.setSingleLine(true);
        hTeam2.setEllipsize(TextUtils.TruncateAt.END);
        hScore2 = tv("", 20, 700, TEXT);
        hScore2.setGravity(Gravity.END);
        hScore2.setSingleLine(true);
        hScore2.setEllipsize(TextUtils.TruncateAt.END);
        rt.addView(hTeam2);
        rt.addView(hScore2, lp(-1, -2, 0, px(1), 0, 0));
        right.addView(rt, lp(0, -2, 0, 0, px(12), 0));
        ((LinearLayout.LayoutParams) rt.getLayoutParams()).weight = 1f;

        FrameLayout logoBox2 = new FrameLayout(this);
        hFallback2 = fallbackCircle(match.t2, match.full2);
        hLogo2 = new ImageView(this);
        hLogo2.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logoBox2.addView(hFallback2, new FrameLayout.LayoutParams(-1, -1));
        logoBox2.addView(hLogo2, new FrameLayout.LayoutParams(-1, -1));
        right.addView(logoBox2, new LinearLayout.LayoutParams(px(40), px(36)));
        hero.addView(right, new LinearLayout.LayoutParams(0, -2, 1.15f));
        root.addView(hero, new LinearLayout.LayoutParams(-1, -2));

        // Action pills strip
        actionBar = new LinearLayout(this);
        actionBar.setOrientation(LinearLayout.HORIZONTAL);
        actionBar.setGravity(Gravity.CENTER_VERTICAL);
        actionBar.setPadding(edge, px(2), edge, px(6));
        root.addView(actionBar, new LinearLayout.LayoutParams(-1, -2));

        // Innings switcher strip
        inningsScroll = new HorizontalScrollView(this);
        inningsScroll.setHorizontalScrollBarEnabled(false);
        inningsScroll.setFocusable(false);
        inningsStrip = new LinearLayout(this);
        inningsStrip.setOrientation(LinearLayout.HORIZONTAL);
        inningsStrip.setGravity(Gravity.CENTER_VERTICAL);
        inningsStrip.setPadding(edge, 0, edge, px(8));
        inningsScroll.addView(inningsStrip);
        inningsScroll.setVisibility(View.GONE);
        root.addView(inningsScroll, new LinearLayout.LayoutParams(-1, -2));

        // Scrollable scorecard body (single focus target with smooth D-pad scrolling + innings cycling)
        bodyScroll = new ScrollView(this) {
            @Override public boolean onKeyDown(int code, KeyEvent ev) {
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    smoothScrollBy(0, px(96));
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_UP) {
                    if (getScrollY() > 2) {
                        smoothScrollBy(0, -px(96));
                        return true;
                    }
                    focusUpFromBody();
                    return true;
                }
                if (code == KeyEvent.KEYCODE_PAGE_DOWN || code == KeyEvent.KEYCODE_CHANNEL_DOWN) {
                    smoothScrollBy(0, px(240));
                    return true;
                }
                if (code == KeyEvent.KEYCODE_PAGE_UP || code == KeyEvent.KEYCODE_CHANNEL_UP) {
                    smoothScrollBy(0, -px(240));
                    return true;
                }
                if ((code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT)
                        && card != null && card.innings.size() > 1) {
                    int step = code == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1;
                    int next = (selectedInnings + step + card.innings.size()) % card.innings.size();
                    selectInnings(next, false);
                    return true;
                }
                return super.onKeyDown(code, ev);
            }
        };
        bodyScroll.setFocusable(true);
        bodyScroll.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        bodyScroll.setVerticalScrollBarEnabled(false);
        bodyScroll.setPadding(edge, 0, edge, px(4));
        bodyScroll.setOnFocusChangeListener((v, has) -> updateBodyFocusStyle());

        bodyWrap = new LinearLayout(this);
        bodyWrap.setOrientation(LinearLayout.VERTICAL);
        bodyCard = new LinearLayout(this);
        bodyCard.setOrientation(LinearLayout.VERTICAL);
        bodyCard.setPadding(px(14), px(12), px(14), px(12));
        bodyWrap.addView(bodyCard, new LinearLayout.LayoutParams(-1, -2));
        bodyScroll.addView(bodyWrap, new ViewGroup.LayoutParams(-1, -2));
        root.addView(bodyScroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        bHint = tv("▲▼ Scroll  ·  ◄► Switch innings  ·  Back Close", 10, 500, 0x80FFFFFF);
        bHint.setGravity(Gravity.CENTER);
        bHint.setPadding(edge, px(4), edge, px(10));
        root.addView(bHint, new LinearLayout.LayoutParams(-1, -2));

        updateBodyFocusStyle();
    }

    private TextView fallbackCircle(String shortCode, String fullName) {
        String code = !shortCode.isEmpty() ? shortCode : (fullName.length() > 3 ? fullName.substring(0, 3) : fullName);
        if (code.length() > 4) code = code.substring(0, 3);
        TextView c = tv(code.toUpperCase(Locale.ROOT), 10.5f, 700, Color.WHITE);
        c.setGravity(Gravity.CENTER);
        c.setBackground(rounded(teamColor(shortCode, fullName), 0x33FFFFFF, pxf(18), pxf(1)));
        return c;
    }

    private void applyAmbientWash() {
        int col = teamColor(match.t1, match.full1);
        int topWash = (col & 0x00FFFFFF) | 0x36000000;
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{topWash, 0xFF0C0F16, BG});
        root.setBackground(bg);
    }

    private void updateBodyFocusStyle() {
        if (bodyCard == null) return;
        boolean has = bodyScroll != null && bodyScroll.hasFocus();
        bodyCard.setBackground(rounded(SURFACE, has ? 0x68FFFFFF : 0x22FFFFFF, pxf(14), has ? pxf(1.5f) : pxf(1)));
        if (bHint != null) {
            boolean multi = card != null && card.innings.size() > 1;
            bHint.setText(multi
                    ? "▲▼ Scroll scorecard  ·  ◄► Switch innings  ·  Back Close"
                    : "▲▼ Scroll scorecard  ·  Back Close");
            bHint.setTextColor(has ? 0xB8FFFFFF : 0x70FFFFFF);
        }
    }

    private void focusUpFromBody() {
        if (inningsScroll.getVisibility() == View.VISIBLE && !inningsPills.isEmpty()) {
            int idx = Math.max(0, Math.min(selectedInnings, inningsPills.size() - 1));
            inningsPills.get(idx).requestFocus();
            return;
        }
        if (actionBar.getChildCount() > 0) actionBar.getChildAt(0).requestFocus();
    }

    // ------------------------------------------------------------------ Header & Actions

    private void bindHeader() {
        StringBuilder cap = new StringBuilder();
        if (!match.series.isEmpty()) cap.append(match.series);
        if (!match.kind.isEmpty() && !match.kind.equals(match.series)) {
            if (cap.length() > 0) cap.append("  ·  ");
            cap.append(match.kind);
        }
        String venue = card != null && !card.venue.isEmpty() ? card.venue : "";
        if (!venue.isEmpty()) {
            if (cap.length() > 0) cap.append("  ·  ");
            cap.append(venue);
        }
        hCaption.setText(cap.toString());

        boolean live = card != null && card.hasState ? card.live : match.live;
        boolean paused = card != null && card.hasState ? card.paused : match.paused;
        boolean ended = card != null && card.hasState ? card.ended : match.ended;

        if (live) {
            hBadge.setText("● LIVE");
            hBadge.setTextColor(Color.WHITE);
            hBadge.setBackground(rounded(LIVE_RED, 0, pxf(10), 0));
        } else if (paused) {
            hBadge.setText("PAUSED");
            hBadge.setTextColor(INK);
            hBadge.setBackground(rounded(ACCENT, 0, pxf(10), 0));
        } else if (ended) {
            hBadge.setText("RESULT");
            hBadge.setTextColor(TEXT2);
            hBadge.setBackground(rounded(0x20FFFFFF, 0x30FFFFFF, pxf(10), pxf(1)));
        } else {
            hBadge.setText(match.start != null && !match.start.isEmpty() ? match.start : "TODAY");
            hBadge.setTextColor(TEXT2);
            hBadge.setBackground(rounded(0x20FFFFFF, 0x30FFFFFF, pxf(10), pxf(1)));
        }

        hTeam1.setText(!match.full1.isEmpty() ? match.full1 : match.t1);
        hTeam2.setText(!match.full2.isEmpty() ? match.full2 : match.t2);

        String sc1 = card != null && card.s1 != null && !card.s1.isEmpty() ? card.s1 : match.s1;
        String sc2 = card != null && card.s2 != null && !card.s2.isEmpty() ? card.s2 : match.s2;
        hScore1.setText(sc1 != null && !sc1.isEmpty() ? sc1 : "—");
        hScore2.setText(sc2 != null && !sc2.isEmpty() ? sc2 : "—");

        String st = card != null && !card.statusText.isEmpty() ? card.statusText : match.status;
        if (st.isEmpty()) st = ended ? "Match finished" : (match.start != null ? "Starts at " + match.start : "Scheduled");
        hStatus.setText(st);

        StringBuilder sub = new StringBuilder();
        if (card != null && !card.pom.isEmpty()) sub.append(card.pom);
        else if (card != null && !card.toss.isEmpty()) sub.append(card.toss);
        if (card != null && !card.seriesNote.isEmpty()) {
            if (sub.length() > 0 && sub.length() + card.seriesNote.length() < 90) {
                sub.append("  ·  ").append(card.seriesNote);
            } else if (sub.length() == 0) {
                sub.append(card.seriesNote);
            }
        }
        hSub.setText(sub.toString());
        hSub.setVisibility(sub.length() > 0 ? View.VISIBLE : View.GONE);

        if (match.img1 == null ? loadedLogo1 != null : !match.img1.equals(loadedLogo1)) {
            loadedLogo1 = match.img1;
            hFallback1.setVisibility(View.VISIBLE);
            hLogo1.setImageDrawable(null);
            loadTeamLogo(match.img1, hLogo1, hFallback1);
        }
        if (match.img2 == null ? loadedLogo2 != null : !match.img2.equals(loadedLogo2)) {
            loadedLogo2 = match.img2;
            hFallback2.setVisibility(View.VISIBLE);
            hLogo2.setImageDrawable(null);
            loadTeamLogo(match.img2, hLogo2, hFallback2);
        }
    }

    private void rebuildActions() {
        int focusIdx = -1;
        for (int i = 0; i < actionBar.getChildCount(); i++) {
            if (actionBar.getChildAt(i).hasFocus()) { focusIdx = i; break; }
        }
        actionBar.removeAllViews();
        btnWatch = btnPin = btnAlerts = btnRefresh = null;

        boolean ended = card != null && card.hasState ? card.ended : match.ended;
        if (!ended && canWatchLive()) {
            btnWatch = pill("▶  Watch live", false, this::launchWatch);
            addPill(actionBar, btnWatch, 0);
        }
        if (!ended) {
            boolean pinned = match.id.equals(ScoreCard.pinnedId(this));
            btnPin = pill(pinned ? "✓  Pinned over TV" : "Pin over TV", pinned, () -> {
                if (match.id.equals(ScoreCard.pinnedId(this))) {
                    ScoreCard.unpin(this);
                } else {
                    boolean ok = ScoreCard.pin(this, match);
                    Toast.makeText(this, ok ? "Showing over TV apps while you watch"
                            : "Enable Velora Accessibility in Finish setup first", Toast.LENGTH_LONG).show();
                }
                rebuildActions();
            });
            addPill(actionBar, btnPin, actionBar.getChildCount() > 0 ? px(8) : 0);

            boolean armed = SportsAlerts.isMatchWatched(this, match);
            btnAlerts = pill("Alerts: " + (armed ? "On" : "Off"), armed, () -> {
                if (!SleepService.isRunning()) {
                    Toast.makeText(this, "Enable Velora Accessibility in Finish setup first", Toast.LENGTH_LONG).show();
                    return;
                }
                SportsAlerts.toggleMatch(this, match);
                rebuildActions();
            });
            addPill(actionBar, btnAlerts, px(8));
        }

        btnRefresh = pill("↻  Refresh", false, () -> {
            Toast.makeText(this, "Updating scorecard…", Toast.LENGTH_SHORT).show();
            loadSummary(false);
        });
        addPill(actionBar, btnRefresh, actionBar.getChildCount() > 0 ? px(8) : 0);

        if (focusIdx >= 0 && focusIdx < actionBar.getChildCount()) {
            actionBar.getChildAt(focusIdx).requestFocus();
        } else if (focusIdx == -1 && !bodyScroll.hasFocus() && !inningsFocused() && actionBar.getChildCount() > 0) {
            // Leave initial focus on bodyScroll once content renders, else first pill
            bodyScroll.requestFocus();
        }
    }

    private boolean inningsFocused() {
        for (TextView p : inningsPills) if (p.hasFocus()) return true;
        return false;
    }

    private TextView pill(String text, boolean active, Runnable onClick) {
        TextView t = tv(text, 11, active ? 600 : 500, active ? ACCENT : TEXT);
        t.setPadding(px(14), px(6), px(14), px(6));
        t.setFocusable(true);
        t.setSingleLine(true);
        t.setTag(active);
        stylePill(t, false);
        t.setOnFocusChangeListener((v, has) -> stylePill(t, has));
        t.setOnClickListener(v -> onClick.run());
        return t;
    }

    private void stylePill(TextView t, boolean hasFocus) {
        boolean active = Boolean.TRUE.equals(t.getTag());
        if (hasFocus) {
            t.setBackground(rounded(TEXT, 0, pxf(16), 0));
            t.setTextColor(INK);
        } else {
            t.setBackground(rounded(active ? 0x24F5A623 : 0x16FFFFFF, active ? 0x55F5A623 : 0x26FFFFFF, pxf(16), pxf(1)));
            t.setTextColor(active ? ACCENT : TEXT);
        }
    }

    private static void addPill(LinearLayout bar, View child, int leftMarginPx) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, -2);
        p.leftMargin = leftMarginPx;
        bar.addView(child, p);
    }

    private void rebuildInningsStrip() {
        int focusedIdx = -1;
        for (int i = 0; i < inningsPills.size(); i++) {
            if (inningsPills.get(i).hasFocus()) { focusedIdx = i; break; }
        }
        inningsStrip.removeAllViews();
        inningsPills.clear();
        if (card == null || card.innings.isEmpty()) {
            inningsScroll.setVisibility(View.GONE);
            return;
        }
        inningsScroll.setVisibility(View.VISIBLE);
        for (int i = 0; i < card.innings.size(); i++) {
            final int idx = i;
            Innings in = card.innings.get(i);
            boolean active = i == selectedInnings;
            TextView p = tv(in.shortTitle, 11, active ? 700 : 500, active ? ACCENT : TEXT2);
            p.setPadding(px(13), px(6), px(13), px(6));
            p.setFocusable(true);
            p.setSingleLine(true);
            p.setTag(active);
            stylePill(p, false);
            p.setOnFocusChangeListener((v, has) -> {
                stylePill(p, has);
                if (has && selectedInnings != idx) selectInnings(idx, true);
            });
            p.setOnClickListener(v -> {
                selectInnings(idx, false);
                bodyScroll.requestFocus();
            });
            inningsPills.add(p);
            addPill(inningsStrip, p, i == 0 ? 0 : px(8));
        }
        if (focusedIdx >= 0 && focusedIdx < inningsPills.size()) {
            inningsPills.get(focusedIdx).requestFocus();
        }
    }

    private void selectInnings(int idx, boolean keepPillFocus) {
        if (card == null || idx < 0 || idx >= card.innings.size()) return;
        selectedInnings = idx;
        for (int i = 0; i < inningsPills.size(); i++) {
            TextView p = inningsPills.get(i);
            p.setTag(i == idx);
            stylePill(p, p.hasFocus());
        }
        if (!keepPillFocus && !bodyScroll.hasFocus()) {
            View pill = idx < inningsPills.size() ? inningsPills.get(idx) : null;
            if (pill != null) inningsScroll.smoothScrollTo(Math.max(0, pill.getLeft() - px(32)), 0);
        }
        renderBody(true);
    }

    // ------------------------------------------------------------------ Scorecard body rendering

    private void renderBody(boolean resetScroll) {
        bodyCard.removeAllViews();
        if (resetScroll) bodyScroll.scrollTo(0, 0);

        if (loading && card == null) {
            TextView msg = tv("Loading full scorecard…", 13, 500, TEXT2);
            msg.setPadding(px(4), px(22), px(4), px(22));
            msg.setGravity(Gravity.CENTER);
            bodyCard.addView(msg, new LinearLayout.LayoutParams(-1, -2));
            updateBodyFocusStyle();
            return;
        }
        if (card == null) {
            TextView msg = tv(errorMsg != null ? errorMsg : "Full scorecard not available for this match yet", 13, 500, TEXT2);
            msg.setPadding(px(4), px(22), px(4), px(22));
            msg.setGravity(Gravity.CENTER);
            bodyCard.addView(msg, new LinearLayout.LayoutParams(-1, -2));
            updateBodyFocusStyle();
            return;
        }

        if (match.football) {
            renderFootballBody();
        } else {
            renderCricketBody();
        }
        updateBodyFocusStyle();
    }

    private void renderCricketBody() {
        if (!card.innings.isEmpty()) {
            int idx = Math.max(0, Math.min(selectedInnings, card.innings.size() - 1));
            Innings in = card.innings.get(idx);

            // Innings headline bar
            LinearLayout head = new LinearLayout(this);
            head.setGravity(Gravity.CENTER_VERTICAL);
            head.setPadding(0, 0, 0, px(8));
            TextView title = tv(in.title, 13.5f, 700, TEXT);
            head.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));
            if (!in.extras.isEmpty()) {
                TextView ex = tv(in.extras, 10.5f, 500, TEXT2);
                head.addView(ex, lp(-2, -2, px(12), 0, 0, 0));
            }
            bodyCard.addView(head);

            if (!in.bat.isEmpty()) {
                LinearLayout hdr = tableHeader(
                        new String[]{"BATTER", "DISMISSAL", "R", "B", "4s", "6s", "SR"},
                        new float[]{1.45f, 1.35f, 0f, 0f, 0f, 0f, 0f},
                        new int[]{0, 0, px(38), px(38), px(30), px(30), px(46)});
                bodyCard.addView(hdr);

                for (int i = 0; i < in.bat.size(); i++) {
                    BatRow b = in.bat.get(i);
                    int rVal = parseIntSafe(b.runs);
                    boolean star = b.notOut || rVal >= 50;
                    String nm = b.notOut && !b.name.endsWith("*") ? b.name + " *" : b.name;
                    LinearLayout row = tableRow(i,
                            new String[]{nm, b.how, b.runs, b.balls, b.fours, b.sixes, b.sr},
                            new float[]{1.45f, 1.35f, 0f, 0f, 0f, 0f, 0f},
                            new int[]{0, 0, px(38), px(38), px(30), px(30), px(46)},
                            b.notOut ? ACCENT : TEXT,
                            b.notOut ? 0xD9F5A623 : TEXT2,
                            star ? ACCENT : TEXT,
                            b.notOut || rVal >= 100);
                    bodyCard.addView(row);
                }
            }

            if (!in.dnb.isEmpty()) {
                TextView dnb = tv(in.dnb, 10.5f, 400, TEXT2);
                dnb.setPadding(px(8), px(8), px(8), px(4));
                bodyCard.addView(dnb, new LinearLayout.LayoutParams(-1, -2));
            }

            if (!in.bowl.isEmpty()) {
                TextView bHead = tv(!in.bowlTitle.isEmpty() ? in.bowlTitle : "Bowling", 12.5f, 700, TEXT);
                bHead.setPadding(0, px(14), 0, px(6));
                bodyCard.addView(bHead);

                bodyCard.addView(tableHeader(
                        new String[]{"BOWLER", "", "O", "M", "R", "W", "ECON"},
                        new float[]{1.9f, 0.9f, 0f, 0f, 0f, 0f, 0f},
                        new int[]{0, 0, px(44), px(36), px(44), px(38), px(52)}));

                for (int i = 0; i < in.bowl.size(); i++) {
                    BowlRow w = in.bowl.get(i);
                    int wkts = parseIntSafe(w.wickets);
                    bodyCard.addView(tableRow(i,
                            new String[]{w.name, "", w.overs, w.maidens, w.runs, w.wickets, w.econ},
                            new float[]{1.9f, 0.9f, 0f, 0f, 0f, 0f, 0f},
                            new int[]{0, 0, px(44), px(36), px(44), px(38), px(52)},
                            TEXT, TEXT2, wkts >= 3 ? ACCENT : TEXT, wkts >= 3));
                }
            }

            if (!in.partnerships.isEmpty()) {
                TextView pHead = tv("Partnerships", 12, 700, TEXT);
                pHead.setPadding(0, px(14), 0, px(6));
                bodyCard.addView(pHead);
                for (int i = 0; i < in.partnerships.size(); i++) {
                    TextView pRow = tv(in.partnerships.get(i), 10.5f, 400, 0xD0FFFFFF);
                    pRow.setPadding(px(8), px(4), px(8), px(4));
                    if (i % 2 == 0) pRow.setBackground(rounded(0x08FFFFFF, 0, pxf(6), 0));
                    bodyCard.addView(pRow, new LinearLayout.LayoutParams(-1, -2));
                }
            }
            return;
        }

        // Pre-match Playing XI / Squads preview
        if (!card.squads.isEmpty()) {
            TextView title = tv("Squads", 13.5f, 700, TEXT);
            title.setPadding(0, 0, 0, px(8));
            bodyCard.addView(title);
            for (String[] sq : card.squads) {
                LinearLayout box = new LinearLayout(this);
                box.setOrientation(LinearLayout.VERTICAL);
                box.setPadding(px(10), px(8), px(10), px(8));
                box.setBackground(rounded(0x0AFFFFFF, 0x18FFFFFF, pxf(10), pxf(1)));
                box.addView(tv(sq[0], 11.5f, 700, TEXT));
                TextView list = tv(sq[1], 10.5f, 400, TEXT2);
                list.setLineSpacing(pxf(2), 1f);
                box.addView(list, lp(-1, -2, 0, px(4), 0, 0));
                bodyCard.addView(box, lp(-1, -2, 0, 0, 0, px(8)));
            }
            return;
        }

        TextView msg = tv(match.start != null && !match.start.isEmpty()
                ? "Match starts at " + match.start + " · Scorecard will appear once play begins"
                : "Detailed scorecard not yet available for this match", 12.5f, 500, TEXT2);
        msg.setPadding(px(4), px(20), px(4), px(20));
        msg.setGravity(Gravity.CENTER);
        bodyCard.addView(msg, new LinearLayout.LayoutParams(-1, -2));
    }

    private void renderFootballBody() {
        if (!card.events.isEmpty()) {
            TextView eHead = tv("Key events", 12.5f, 700, TEXT);
            eHead.setPadding(0, 0, 0, px(6));
            bodyCard.addView(eHead);
            for (int i = 0; i < card.events.size(); i++) {
                TextView row = tv(card.events.get(i), 11, 500, 0xE6FFFFFF);
                row.setPadding(px(8), px(5), px(8), px(5));
                if (i % 2 == 0) row.setBackground(rounded(0x08FFFFFF, 0, pxf(6), 0));
                bodyCard.addView(row, new LinearLayout.LayoutParams(-1, -2));
            }
        }

        if (!card.stats.isEmpty()) {
            TextView sHead = tv("Match stats", 12.5f, 700, TEXT);
            sHead.setPadding(0, card.events.isEmpty() ? 0 : px(12), 0, px(8));
            bodyCard.addView(sHead);
            int c1 = teamColor(match.t1, match.full1);
            int c2 = teamColor(match.t2, match.full2);
            if (c1 == c2) c2 = ACCENT;

            for (StatRow st : card.stats) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(px(8), px(6), px(8), px(6));

                LinearLayout line = new LinearLayout(this);
                line.setGravity(Gravity.CENTER_VERTICAL);
                TextView lVal = tv(st.left, 12, 700, TEXT);
                TextView mid = tv(st.label, 11, 500, TEXT2);
                mid.setGravity(Gravity.CENTER);
                TextView rVal = tv(st.right, 12, 700, TEXT);
                rVal.setGravity(Gravity.END);
                line.addView(lVal, new LinearLayout.LayoutParams(0, -2, 1f));
                line.addView(mid, new LinearLayout.LayoutParams(0, -2, 1.4f));
                line.addView(rVal, new LinearLayout.LayoutParams(0, -2, 1f));
                row.addView(line);

                double sum = st.leftNum + st.rightNum;
                if (sum > 0) {
                    LinearLayout bar = new LinearLayout(this);
                    bar.setOrientation(LinearLayout.HORIZONTAL);
                    float w1 = (float) Math.max(0.03, st.leftNum / sum);
                    float w2 = (float) Math.max(0.03, st.rightNum / sum);
                    View v1 = new View(this);
                    v1.setBackground(rounded(c1, 0, pxf(2), 0));
                    View v2 = new View(this);
                    v2.setBackground(rounded(c2, 0, pxf(2), 0));
                    bar.addView(v1, new LinearLayout.LayoutParams(0, px(4), w1));
                    bar.addView(v2, lp(0, px(4), px(4), 0, 0, 0));
                    ((LinearLayout.LayoutParams) v2.getLayoutParams()).weight = w2;
                    row.addView(bar, lp(-1, -2, 0, px(5), 0, 0));
                }
                bodyCard.addView(row);
            }
            return;
        }

        if (card.events.isEmpty()) {
            TextView msg = tv(match.start != null && !match.start.isEmpty()
                    ? "Match starts at " + match.start + " · Stats will appear once play begins"
                    : "Match stats not available yet", 12.5f, 500, TEXT2);
            msg.setPadding(px(4), px(20), px(4), px(20));
            msg.setGravity(Gravity.CENTER);
            bodyCard.addView(msg, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    private LinearLayout tableHeader(String[] cols, float[] weights, int[] widths) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(px(8), px(5), px(8), px(5));
        row.setBackground(rounded(0x14FFFFFF, 0, pxf(7), 0));
        for (int i = 0; i < cols.length; i++) {
            TextView t = tv(cols[i], 9.5f, 700, 0x8CFFFFFF);
            t.setSingleLine(true);
            if (i >= 2) t.setGravity(Gravity.END);
            LinearLayout.LayoutParams p = weights[i] > 0
                    ? new LinearLayout.LayoutParams(0, -2, weights[i])
                    : new LinearLayout.LayoutParams(widths[i], -2);
            row.addView(t, p);
        }
        return row;
    }

    private LinearLayout tableRow(int idx, String[] vals, float[] weights, int[] widths,
                                  int nameColor, int subColor, int highlightColor, boolean boldHighlight) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(px(8), px(6), px(8), px(6));
        if (idx % 2 == 1) row.setBackground(rounded(0x07FFFFFF, 0, pxf(6), 0));
        for (int i = 0; i < vals.length; i++) {
            boolean hi = (i == 2 || i == 5) && boldHighlight;
            int color = i == 0 ? nameColor : i == 1 ? subColor : (hi ? highlightColor : TEXT);
            int wt = i == 0 ? 600 : (hi ? 700 : 400);
            TextView t = tv(vals[i] != null ? vals[i] : "", i == 1 ? 10.5f : 11.5f, wt, color);
            t.setSingleLine(true);
            t.setEllipsize(TextUtils.TruncateAt.END);
            if (i >= 2) t.setGravity(Gravity.END);
            LinearLayout.LayoutParams p = weights[i] > 0
                    ? new LinearLayout.LayoutParams(0, -2, weights[i])
                    : new LinearLayout.LayoutParams(widths[i], -2);
            row.addView(t, p);
        }
        return row;
    }

    // ------------------------------------------------------------------ ESPN data loading

    private void loadSummary(boolean silent) {
        if (match == null) return;
        final Cricket.Match m = match;
        final int token = ++loadToken;
        if (!silent && card == null) {
            loading = true;
            errorMsg = null;
        }
        io.execute(() -> {
            Summary parsed = null;
            String err = null;
            try {
                if (!m.football) {
                    String feed = m.feed;
                    if (feed == null || feed.isEmpty()) {
                        feed = Cricket.resolveFeed(m.eventId);
                        if (!feed.isEmpty()) m.feed = feed;
                    }
                    if (!feed.isEmpty() && !m.eventId.isEmpty()) {
                        String json = httpGet(CRICKET_API + feed + "/summary?event=" + m.eventId);
                        parsed = parseCricketSummary(new JSONObject(json), m);
                    } else {
                        err = "Live scorecard is unavailable for this match";
                    }
                } else if (!m.feed.isEmpty() && !m.eventId.isEmpty()) {
                    String json = httpGet(OTHER_API + m.feed + "/summary?event=" + m.eventId);
                    parsed = parseFootballSummary(new JSONObject(json), m);
                } else {
                    err = "Match stats unavailable";
                }
            } catch (Exception e) {
                Log.w(TAG, "summary load failed: " + e.getMessage());
                err = "Couldn't load live scorecard";
            }
            final Summary out = parsed;
            final String fErr = err;
            main.post(() -> {
                if (token != loadToken || isFinishing() || isDestroyed()) return;
                loading = false;
                if (out != null) {
                    int prevInnNum = card != null && selectedInnings < card.innings.size()
                            ? card.innings.get(selectedInnings).number : -1;
                    card = out;
                    if (out.s1 != null && !out.s1.isEmpty()) m.s1 = out.s1;
                    if (out.s2 != null && !out.s2.isEmpty()) m.s2 = out.s2;
                    if (out.hasState) {
                        m.live = out.live;
                        m.paused = out.paused;
                        m.ended = out.ended;
                    }
                    if (!out.statusText.isEmpty()) m.status = out.statusText;
                    if (prevInnNum >= 0) {
                        for (int i = 0; i < out.innings.size(); i++) {
                            if (out.innings.get(i).number == prevInnNum) {
                                selectedInnings = i;
                                break;
                            }
                        }
                    }
                    if (selectedInnings >= out.innings.size()) selectedInnings = 0;
                    bindHeader();
                    rebuildActions();
                    rebuildInningsStrip();
                    renderBody(!silent && prevInnNum < 0);
                } else if (card == null) {
                    errorMsg = fErr;
                    renderBody(true);
                }
            });
        });
    }

    private static Summary parseCricketSummary(JSONObject j, Cricket.Match m) throws Exception {
        Summary sum = new Summary();
        JSONObject gi = j.optJSONObject("gameInfo");
        JSONObject giVenue = gi != null ? gi.optJSONObject("venue") : null;
        if (giVenue != null) sum.venue = giVenue.optString("fullName");

        JSONObject hdr = j.optJSONObject("header");
        JSONArray comps = hdr != null ? hdr.optJSONArray("competitions") : null;
        JSONObject comp = comps != null && comps.length() > 0 ? comps.optJSONObject(0) : null;
        if (comp != null) {
            if (sum.venue.isEmpty()) {
                JSONObject v = comp.optJSONObject("venue");
                if (v != null) sum.venue = v.optString("fullName");
            }
            JSONObject st = comp.optJSONObject("status");
            if (st != null) {
                JSONObject type = st.optJSONObject("type");
                String state = type != null ? type.optString("state") : "";
                String what = type != null ? type.optString("description") : "";
                String sTxt = st.optString("summary").replace("&amp;", "&");
                sum.statusText = sTxt.isEmpty() ? what : sTxt;
                sum.hasState = !state.isEmpty();
                sum.ended = "post".equals(state);
                boolean ps = "in".equals(state) && (what + " " + sTxt).toLowerCase(Locale.ROOT)
                        .matches(".*\\b(stumps|lunch|tea|dinner|rain|delay|delayed|suspended|bad light|wet)\\b.*");
                sum.live = "in".equals(state) && !ps;
                sum.paused = ps;

                JSONArray fa = st.optJSONArray("featuredAthletes");
                if (fa != null) {
                    for (int i = 0; i < fa.length(); i++) {
                        JSONObject a = fa.optJSONObject(i);
                        if (a != null && "playerOfTheMatch".equals(a.optString("name"))) {
                            JSONObject ath = a.optJSONObject("athlete");
                            String pn = ath != null ? ath.optString("displayName") : "";
                            if (!pn.isEmpty()) sum.pom = "Player of the Match: " + pn;
                            break;
                        }
                    }
                }
            }
            JSONArray sides = comp.optJSONArray("competitors");
            if (sides != null && sides.length() >= 2) {
                sum.s1 = Cricket.stripOvers(sides.optJSONObject(0).optString("score"));
                sum.s2 = Cricket.stripOvers(sides.optJSONObject(1).optString("score"));
            }
        }

        JSONArray notes = j.optJSONArray("notes");
        for (int i = 0; notes != null && i < notes.length(); i++) {
            JSONObject n = notes.optJSONObject(i);
            if (n == null) continue;
            String nt = n.optString("type"), txt = n.optString("text");
            if ("toss".equals(nt) && !txt.isEmpty()) sum.toss = "Toss: " + txt;
            else if ("seriesnote".equals(nt) && !txt.isEmpty()) sum.seriesNote = txt;
        }

        JSONArray cards = j.optJSONArray("matchcards");
        Map<String, String> wordsById = new HashMap<>();
        Map<String, String> wordsByName = new HashMap<>();
        Map<Integer, String> extrasText = new HashMap<>();
        Map<Integer, List<String>> partsByInn = new HashMap<>();
        for (int i = 0; cards != null && i < cards.length(); i++) {
            JSONObject c = cards.optJSONObject(i);
            if (c == null) continue;
            String hl = c.optString("headline");
            int ino = c.optInt("inningsNumber");
            if ("Batting".equals(hl)) {
                String t = c.optString("total");
                if (t.matches("\\((b|lb|w|nb|pen) \\d.*")) extrasText.put(ino, t);
                JSONArray pds = c.optJSONArray("playerDetails");
                for (int k = 0; pds != null && k < pds.length(); k++) {
                    JSONObject pl = pds.optJSONObject(k);
                    if (pl == null) continue;
                    String dis = pl.optString("dismissal");
                    String pid = pl.optString("playerID");
                    String pnm = pl.optString("playerName");
                    if (!pid.isEmpty()) wordsById.put(ino + ":" + pid, dis);
                    if (!pnm.isEmpty()) wordsByName.put(ino + "\u0001" + pnm, dis);
                }
            } else if ("Partnerships".equals(hl)) {
                List<String> ps = partsByInn.computeIfAbsent(ino, k -> new ArrayList<>());
                JSONArray pds = c.optJSONArray("playerDetails");
                for (int k = 0; pds != null && k < pds.length(); k++) {
                    JSONObject pl = pds.optJSONObject(k);
                    if (pl == null) continue;
                    String w = pl.optString("partnershipWicketName"), r = pl.optString("partnershipRuns"),
                            ov = pl.optString("partnershipOvers"), p1 = pl.optString("player1Name"),
                            r1 = pl.optString("player1Runs"), p2 = pl.optString("player2Name"), r2 = pl.optString("player2Runs");
                    if (!w.isEmpty() && !r.isEmpty()) {
                        ps.add(w + " wkt · " + r + " runs (" + ov + " ov) — "
                                + p1 + " " + r1 + ", " + p2 + " " + r2);
                    }
                }
            }
        }

        JSONArray sides = comp != null ? comp.optJSONArray("competitors") : null;
        JSONArray rosters = j.optJSONArray("rosters");
        if (sides != null && rosters != null) {
            for (int si = 0; si < sides.length(); si++) {
                JSONObject side = sides.optJSONObject(si);
                if (side == null) continue;
                JSONObject teamObj = side.optJSONObject("team");
                String teamName = teamObj != null ? teamObj.optString("displayName") : "";
                String teamAbbr = teamObj != null ? teamObj.optString("abbreviation") : "";
                String teamId = teamObj != null ? teamObj.optString("id") : "";
                if (teamAbbr.isEmpty()) teamAbbr = teamName;

                JSONArray lss = side.optJSONArray("linescores");
                for (int li = 0; lss != null && li < lss.length(); li++) {
                    JSONObject ls = lss.optJSONObject(li);
                    if (ls == null || !ls.optBoolean("isBatting")) continue;
                    int no = ls.optInt("period");
                    Map<String, String> tot = figures(ls);
                    Innings in = new Innings();
                    in.number = no;
                    in.team = teamName;
                    String score = ls.optString("score", ls.optInt("runs") + "/" + ls.optInt("wickets"));
                    String ov = tot.containsKey("overs") ? tot.get("overs") : String.valueOf(ls.optDouble("overs"));
                    String rr = tot.get("runRate");
                    String rate = rr == null || rr.isEmpty() ? "" : "RR " + rr;
                    in.title = teamName + "  " + score + (score.contains("ov")
                            ? (rate.isEmpty() ? "" : "  · " + rate)
                            : "  (" + ov + " ov" + (rate.isEmpty() ? "" : ", " + rate) + ")");
                    String shortScore = Cricket.stripOvers(score);
                    in.shortTitle = ordinal(no) + " Inn · " + teamAbbr + " " + shortScore;

                    String ex = tot.get("extras");
                    if (ex != null && !ex.isEmpty() && !"0".equals(ex)) {
                        String parts = extrasText.get(no);
                        if (parts == null) {
                            StringBuilder b = new StringBuilder();
                            String[][] kinds = {{"byes", "b"}, {"legbyes", "lb"}, {"wides", "w"}, {"noballs", "nb"}, {"penalties", "pen"}};
                            for (String[] kd : kinds) {
                                String v = tot.get(kd[0]);
                                if (v != null && !v.isEmpty() && !"0".equals(v)) b.append(b.length() == 0 ? "" : ", ").append(kd[1]).append(' ').append(v);
                            }
                            parts = b.length() == 0 ? "" : "(" + b + ")";
                        }
                        in.extras = "Extras " + ex + (parts.isEmpty() ? "" : "  " + parts);
                    }

                    List<Object[]> bats = new ArrayList<>(), bowls = new ArrayList<>();
                    List<String> dnb = new ArrayList<>();
                    for (int ri = 0; rosters != null && ri < rosters.length(); ri++) {
                        JSONObject r = rosters.optJSONObject(ri);
                        if (r == null) continue;
                        JSONObject rTeam = r.optJSONObject("team");
                        boolean mine = rTeam != null && teamId.equals(rTeam.optString("id"));
                        if (!mine && rTeam != null) in.bowlTitle = rTeam.optString("displayName") + " bowling";
                        JSONArray ros = r.optJSONArray("roster");
                        for (int pi = 0; ros != null && pi < ros.length(); pi++) {
                            JSONObject p = ros.optJSONObject(pi);
                            if (p == null) continue;
                            JSONObject ath = p.optJSONObject("athlete");
                            String pid = ath != null ? ath.optString("id") : "";
                            String who = ath != null ? ath.optString("displayName") : "";
                            JSONArray pls = p.optJSONArray("linescores");
                            for (int pki = 0; pls != null && pki < pls.length(); pki++) {
                                JSONObject per = pls.optJSONObject(pki);
                                if (per == null || per.optInt("period") != no) continue;
                                JSONArray ones = per.optJSONArray("linescores");
                                for (int oi = 0; ones != null && oi < ones.length(); oi++) {
                                    Map<String, String> f = figures(ones.optJSONObject(oi));
                                    if (mine) {
                                        if (!"1".equals(f.get("batted"))) {
                                            if (!who.isEmpty() && (f.containsKey("batted") || f.containsKey("ballsFaced"))) dnb.add(who);
                                            continue;
                                        }
                                        BatRow br = new BatRow();
                                        br.name = who;
                                        boolean notOut = "1".equals(f.get("notouts")) || "12".equals(f.get("dismissal"));
                                        String how = wordsById.get(no + ":" + pid);
                                        if (how == null || how.isEmpty()) how = wordsByName.get(no + "\u0001" + who);
                                        if (notOut) {
                                            how = "not out";
                                            br.notOut = true;
                                        } else if (how == null || how.isEmpty() || how.contains("not out")) {
                                            how = decodeHowOut(f.get("dismissalCard"), f.get("dismissal"));
                                        }
                                        br.how = how;
                                        br.runs = str(f.get("runs"));
                                        br.balls = str(f.get("ballsFaced"));
                                        br.fours = str(f.get("fours"));
                                        br.sixes = str(f.get("sixes"));
                                        br.sr = str(f.get("strikeRate"));
                                        bats.add(new Object[]{parseIntSafe(f.get("battingPosition")), br});
                                    } else if ("1".equals(f.get("bowled"))) {
                                        BowlRow bw = new BowlRow();
                                        bw.name = who;
                                        bw.overs = str(f.get("overs"));
                                        bw.maidens = str(f.get("maidens"));
                                        bw.runs = str(f.get("conceded"));
                                        bw.wickets = str(f.get("wickets"));
                                        bw.econ = str(f.get("economyRate"));
                                        bowls.add(new Object[]{parseIntSafe(f.get("bowlingPosition")), bw});
                                    }
                                }
                            }
                        }
                    }
                    Collections.sort(bats, (a, b) -> Integer.compare((int) a[0], (int) b[0]));
                    Collections.sort(bowls, (a, b) -> Integer.compare((int) a[0], (int) b[0]));
                    for (Object[] x : bats) in.bat.add((BatRow) x[1]);
                    for (Object[] x : bowls) in.bowl.add((BowlRow) x[1]);
                    if (!dnb.isEmpty() && !in.bat.isEmpty()) in.dnb = "Did not bat: " + String.join(", ", dnb);
                    List<String> ps = partsByInn.get(no);
                    if (ps != null) in.partnerships.addAll(ps);
                    if (!in.bat.isEmpty() || !in.bowl.isEmpty()) sum.innings.add(in);
                }
            }
            Collections.sort(sum.innings, (a, b) -> Integer.compare(b.number, a.number));

            if (sum.innings.isEmpty()) {
                for (int ri = 0; ri < rosters.length(); ri++) {
                    JSONObject r = rosters.optJSONObject(ri);
                    if (r == null) continue;
                    JSONObject rt = r.optJSONObject("team");
                    String tName = rt != null ? rt.optString("displayName") : "";
                    JSONArray ros = r.optJSONArray("roster");
                    List<String> players = new ArrayList<>();
                    for (int pi = 0; ros != null && pi < ros.length(); pi++) {
                        JSONObject p = ros.optJSONObject(pi);
                        JSONObject ath = p != null ? p.optJSONObject("athlete") : null;
                        String pn = ath != null ? ath.optString("displayName") : "";
                        if (!pn.isEmpty()) players.add(pn);
                    }
                    if (!tName.isEmpty() && !players.isEmpty()) {
                        sum.squads.add(new String[]{tName, String.join(", ", players)});
                    }
                }
            }
        }
        return sum;
    }

    private static Summary parseFootballSummary(JSONObject j, Cricket.Match m) throws Exception {
        Summary sum = new Summary();
        JSONObject gi = j.optJSONObject("gameInfo");
        JSONObject v = gi != null ? gi.optJSONObject("venue") : null;
        if (v != null) sum.venue = v.optString("fullName");

        JSONObject hdr = j.optJSONObject("header");
        JSONArray comps = hdr != null ? hdr.optJSONArray("competitions") : null;
        JSONObject comp = comps != null && comps.length() > 0 ? comps.optJSONObject(0) : null;
        if (comp != null) {
            JSONObject st = comp.optJSONObject("status");
            if (st != null) {
                JSONObject type = st.optJSONObject("type");
                String state = type != null ? type.optString("state") : "";
                String detail = type != null ? type.optString("shortDetail", type.optString("detail")) : "";
                if ("post".equals(state)) detail = detail.replace("FT", "Full time");
                sum.statusText = detail;
                sum.hasState = !state.isEmpty();
                sum.live = "in".equals(state);
                sum.ended = "post".equals(state);
            }
            JSONArray sides = comp.optJSONArray("competitors");
            if (sides != null && sides.length() >= 2) {
                JSONObject home = sides.optJSONObject(0), away = sides.optJSONObject(1);
                if (home != null && away != null) {
                    String hAbbr = home.optJSONObject("team") != null ? home.getJSONObject("team").optString("shortDisplayName") : "";
                    if (!m.t1.equals(hAbbr)) {
                        JSONObject tmp = home; home = away; away = tmp;
                    }
                    boolean pre = sum.hasState && !sum.live && !sum.ended;
                    sum.s1 = pre ? "" : home.optString("score");
                    sum.s2 = pre ? "" : away.optString("score");
                }
            }
            JSONArray details = comp.optJSONArray("details");
            for (int i = 0; details != null && i < details.length(); i++) {
                JSONObject d = details.optJSONObject(i);
                if (d == null) continue;
                String clk = d.optJSONObject("clock") != null ? d.getJSONObject("clock").optString("displayValue") : "";
                String typ = d.optJSONObject("type") != null ? d.getJSONObject("type").optString("text") : "";
                JSONArray pa = d.optJSONArray("participants");
                String who = pa != null && pa.length() > 0 && pa.optJSONObject(0).optJSONObject("athlete") != null
                        ? pa.optJSONObject(0).getJSONObject("athlete").optString("displayName") : "";
                String tm = d.optJSONObject("team") != null ? d.getJSONObject("team").optString("abbreviation") : "";
                if (!who.isEmpty() || !typ.isEmpty()) {
                    sum.events.add((clk.isEmpty() ? "" : clk + "  ") + who + (tm.isEmpty() ? "" : " (" + tm + ")")
                            + (typ.isEmpty() ? "" : " · " + typ));
                }
            }
        }

        JSONObject box = j.optJSONObject("boxscore");
        JSONArray teams = box != null ? box.optJSONArray("teams") : null;
        if (teams != null && teams.length() >= 2) {
            JSONObject a = teams.optJSONObject(0), b = teams.optJSONObject(1);
            if (b != null && b.optJSONObject("team") != null && (m.t1.equals(b.getJSONObject("team").optString("shortDisplayName"))
                    || (!m.short1.isEmpty() && m.short1.equals(b.getJSONObject("team").optString("abbreviation"))))) {
                JSONObject t = a; a = b; b = t;
            }
            JSONArray sa = a != null ? a.optJSONArray("statistics") : null;
            JSONArray sb = b != null ? b.optJSONArray("statistics") : null;
            String[] want = {"Possession", "SHOTS", "ON GOAL", "Shots on Target", "Corner Kicks", "Fouls", "Saves",
                    "Field Goal %", "Three Point %", "Rebounds", "Assists", "Turnovers"};
            Set<String> added = new HashSet<>();
            for (String w : want) {
                for (int i = 0; sa != null && sb != null && i < Math.min(sa.length(), sb.length()); i++) {
                    JSONObject x = sa.optJSONObject(i), y = sb.optJSONObject(i);
                    if (x == null || y == null) continue;
                    String label = x.optString("label");
                    if (!label.equalsIgnoreCase(w) || !added.add(label.toLowerCase(Locale.ROOT))) continue;
                    StatRow sr = new StatRow();
                    sr.label = label.equals("SHOTS") ? "Shots" : label.equals("ON GOAL") ? "Shots on target" : label;
                    sr.left = x.optString("displayValue");
                    sr.right = y.optString("displayValue");
                    sr.leftNum = parseDoubleSafe(sr.left);
                    sr.rightNum = parseDoubleSafe(sr.right);
                    sum.stats.add(sr);
                }
            }
        }
        return sum;
    }

    private static Map<String, String> figures(JSONObject ls) {
        Map<String, String> out = new HashMap<>();
        JSONObject st = ls == null ? null : ls.optJSONObject("statistics");
        JSONArray cats = st == null ? null : st.optJSONArray("categories");
        for (int i = 0; cats != null && i < cats.length(); i++) {
            JSONObject cat = cats.optJSONObject(i);
            JSONArray arr = cat != null ? cat.optJSONArray("stats") : null;
            for (int k = 0; arr != null && k < arr.length(); k++) {
                JSONObject x = arr.optJSONObject(k);
                if (x != null) out.put(x.optString("name"), x.optString("displayValue"));
            }
        }
        return out;
    }

    private static String decodeHowOut(String card, String numeric) {
        if (card != null && !card.isEmpty()) {
            switch (card) {
                case "c": return "caught";
                case "b": return "bowled";
                case "lbw": return "lbw";
                case "st": return "stumped";
                case "ro":
                case "run out": return "run out";
                case "hw": return "hit wicket";
                case "not out": return "not out";
                default: return card;
            }
        }
        if (numeric != null && !numeric.isEmpty()) {
            switch (numeric) {
                case "1": return "caught";
                case "2": return "bowled";
                case "3": return "lbw";
                case "4": return "run out";
                case "5": return "stumped";
                case "6": return "hit wicket";
                case "11": return "retired hurt";
                case "12": return "not out";
            }
        }
        return "out";
    }

    private static String ordinal(int n) {
        if (n <= 0) return "";
        if (n == 1) return "1st";
        if (n == 2) return "2nd";
        if (n == 3) return "3rd";
        return n + "th";
    }

    private static int parseIntSafe(String s) {
        if (s == null || s.isEmpty()) return 99;
        try { return Integer.parseInt(s.trim()); }
        catch (NumberFormatException e) { return 99; }
    }

    private static double parseDoubleSafe(String s) {
        if (s == null || s.isEmpty()) return 0;
        String cleaned = s.replace("%", "").trim();
        try { return Double.parseDouble(cleaned); }
        catch (NumberFormatException e) { return 0; }
    }

    // ------------------------------------------------------------------ Watch & logos

    private boolean canWatchLive() {
        PackageManager pm = getPackageManager();
        if (!match.football && pm.getLeanbackLaunchIntentForPackage(HomeActivity.SPORTZX) != null) return true;
        if (match.watchUri != null) return true;
        return match.watchPkg != null && (pm.getLeanbackLaunchIntentForPackage(match.watchPkg) != null
                || pm.getLaunchIntentForPackage(match.watchPkg) != null);
    }

    private void launchWatch() {
        PackageManager pm = getPackageManager();
        try {
            if (!match.football) {
                Intent szx = pm.getLeanbackLaunchIntentForPackage(HomeActivity.SPORTZX);
                if (szx == null) szx = pm.getLaunchIntentForPackage(HomeActivity.SPORTZX);
                if (szx != null) {
                    startActivity(szx.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    return;
                }
            }
            if (match.watchUri != null) {
                Intent i = Intent.parseUri(match.watchUri, Intent.URI_INTENT_SCHEME);
                if (match.watchPkg != null) i.setPackage(match.watchPkg);
                startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return;
            }
            if (match.watchPkg != null) {
                if (Cricket.HOTSTAR.equals(match.watchPkg) && match.search != null) {
                    SleepService.searchHotstar(match.search);
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.hotstar.com/in/explore"))
                            .setPackage(Cricket.HOTSTAR).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    return;
                }
                Intent app = pm.getLeanbackLaunchIntentForPackage(match.watchPkg);
                if (app == null) app = pm.getLaunchIntentForPackage(match.watchPkg);
                if (app != null) {
                    startActivity(app.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    return;
                }
            }
            Toast.makeText(this, "No matching stream app installed", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "Couldn't open stream app", Toast.LENGTH_SHORT).show();
        }
    }

    private void loadTeamLogo(String url, ImageView iv, TextView fallback) {
        if (url == null || url.isEmpty()) return;
        io.execute(() -> {
            Bitmap b = null;
            try {
                byte[] bytes = httpBytes(url, 128 * 1024);
                if (bytes != null && bytes.length > 0) {
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
                    if (opts.outWidth > 0) {
                        int s = 1;
                        while (opts.outWidth / (s * 2) >= 96) s *= 2;
                        opts.inJustDecodeBounds = false;
                        opts.inSampleSize = s;
                        b = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
                    }
                }
            } catch (Throwable ignored) { }
            final Bitmap finalBmp = b;
            main.post(() -> {
                if (finalBmp != null && !isFinishing() && !isDestroyed()) {
                    iv.setImageBitmap(finalBmp);
                    fallback.setVisibility(View.INVISIBLE);
                }
            });
        });
    }

    private String fmtClock() {
        return DateFormat.format(DateFormat.is24HourFormat(this) ? "HH:mm" : "h:mm a",
                System.currentTimeMillis()).toString();
    }

    private static int teamColor(String code, String full) {
        String key = code != null && !code.isEmpty() ? code.toUpperCase(Locale.ROOT) : "";
        switch (key) {
            case "IND": return 0xFF1565C0;
            case "AUS": return 0xFFD9A400;
            case "ENG": return 0xFFC62828;
            case "NZ": return 0xFF455A64;
            case "PAK": return 0xFF1B7A3D;
            case "SA": return 0xFF0B7A4B;
            case "SL": return 0xFF23398A;
            case "BAN": return 0xFF00796B;
            case "AFG": return 0xFF0D47A1;
            case "WI": return 0xFF7B1E3A;
            case "IRE": return 0xFF2E7D32;
            case "ZIM": return 0xFFD84315;
            default:
                int[] p = {0xFF5E35B1, 0xFF00838F, 0xFFAD1457, 0xFF2E7D32, 0xFFEF6C00, 0xFF3949AB};
                String h = full != null && !full.isEmpty() ? full : key;
                return p[Math.floorMod(h.hashCode(), p.length)];
        }
    }

    private static String httpGet(String url) throws Exception {
        return Http.getJson(url, 7000, 12_000);
    }

    private static byte[] httpBytes(String url, int maxBytes) throws Exception {
        return Http.getBytes(url, 7000, 12_000, null, maxBytes);
    }
}
