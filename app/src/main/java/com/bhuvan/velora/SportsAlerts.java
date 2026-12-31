package com.bhuvan.velora;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight, zero-idle-cost Smart Moments Sports Alerts engine.
 *
 * <p>Consumes zero RAM, CPU, GPU surfaces, or network traffic unless at least one match is armed or
 * a favorite team is configured. Reuses {@link SleepService} for on-demand non-focusable corner
 * pills over any streaming app, polls adaptively only when the screen is active, and destroys its
 * pill view after 8 seconds so no GPU textures remain allocated during 4K playback.
 */
final class SportsAlerts {
    private static final String TAG = "GlassSportsAlerts";
    private static final String PREFS = "sports_alerts";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_WATCHED = "watched_ids";
    private static final String KEY_TEAMS = "fav_teams";

    private static final long TICK_LIVE_MS = 45_000L;
    private static final long TICK_UPCOMING_MS = 5 * 60_000L;
    private static final long TICK_IDLE_MS = 30 * 60_000L;
    private static final long PILL_DURATION_MS = 8_000L;

    // Matches ESPN formatted score snippets like "245/4 (42.3)" or "180 (19.4)".
    private static final Pattern SCORE_CRICKET = Pattern.compile("(\\d+)(?:/(\\d+))?(?:\\s*\\(([\\d.]+)\\))?");
    private static final Pattern CHASE_NEED = Pattern.compile("(?:need|require|trail\\s+by)\\s+(\\d+)\\s+runs?(?:\\s+(?:in|from|off)\\s+(\\d+)\\s+balls?)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern INT_PAT = Pattern.compile("(\\d+)");

    private static final String[] POPULAR_TEAMS = {
            "India", "Australia", "England", "New Zealand", "South Africa",
            "Pakistan", "Sri Lanka", "West Indies", "Afghanistan", "Bangladesh",
            "Mumbai Indians", "Chennai Super Kings", "Royal Challengers Bengaluru",
            "Kolkata Knight Riders", "Sunrisers Hyderabad", "Rajasthan Royals",
            "Arsenal", "Liverpool", "Manchester City", "Real Madrid", "Barcelona"
    };

    private static ExecutorService worker;

    private static synchronized ExecutorService worker() {
        if (worker == null) worker = Work.single("SportsAlerts");
        return worker;
    }

    private final SleepService service;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable tickRunnable = this::tick;
    private final Runnable hidePillRunnable = this::hidePill;
    private final Map<String, Snapshot> snapshots = new HashMap<>();

    private volatile Cricket cricket;
    private volatile Football football;
    private LinearLayout pill;
    private TextView badgeView, headlineView, sublineView;
    private int pillGen;
    private String lastAlertSig;
    private boolean dreaming;
    private boolean destroyed;

    private final android.content.BroadcastReceiver dreamReceiver = new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context c, android.content.Intent i) {
            dreaming = android.content.Intent.ACTION_DREAMING_STARTED.equals(i.getAction());
            if (dreaming) hidePillImmediate();
        }
    };
    private boolean receiverRegistered;

    private static final class Snapshot {
        boolean live, ended, crunchFired;
        int innings, runs1, wkts1, runs2, wkts2;
        double overs1, overs2;
        String lastKey = "";
    }

    static final class ParsedScore {
        final int innings, runs, wkts;
        final double overs;
        ParsedScore(int innings, int runs, int wkts, double overs) {
            this.innings = innings;
            this.runs = runs;
            this.wkts = wkts;
            this.overs = overs;
        }
    }

    SportsAlerts(SleepService s) {
        this.service = s;
        android.content.IntentFilter f = new android.content.IntentFilter(android.content.Intent.ACTION_DREAMING_STARTED);
        f.addAction(android.content.Intent.ACTION_DREAMING_STOPPED);
        try {
            TvUi.registerReceiver(s, dreamReceiver, f, true);
            receiverRegistered = true;
        } catch (RuntimeException ignored) { }
    }

    // ---------------------------------------------------------------- settings & state API

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean isEnabled(Context c) {
        return prefs(c).getBoolean(KEY_ENABLED, true);
    }

    static void setEnabled(Context c, boolean on) {
        prefs(c).edit().putBoolean(KEY_ENABLED, on).apply();
        SleepService.sportsAlertsChanged();
    }

    static String matchKey(Cricket.Match m) {
        if (m == null || m.id == null) return "";
        return (m.football ? "f:" : "c:") + m.id;
    }

    static Set<String> watchedIds(Context c) {
        return new HashSet<>(prefs(c).getStringSet(KEY_WATCHED, java.util.Collections.emptySet()));
    }

    static int watchedMatchCount(Context c) {
        return watchedIds(c).size();
    }

    static void clearWatchedMatches(Context c) {
        prefs(c).edit().remove(KEY_WATCHED).apply();
        SleepService.sportsAlertsChanged();
    }

    static boolean isMatchWatched(Context c, Cricket.Match m) {
        String key = matchKey(m);
        return !key.isEmpty() && watchedIds(c).contains(key);
    }

    static boolean toggleMatch(Context c, Cricket.Match m) {
        String key = matchKey(m);
        if (key.isEmpty()) return false;
        Set<String> next = watchedIds(c);
        boolean armed;
        if (next.contains(key)) {
            next.remove(key);
            armed = false;
        } else {
            next.add(key);
            armed = true;
        }
        prefs(c).edit().putStringSet(KEY_WATCHED, next).apply();
        SleepService.sportsAlertsChanged();
        return armed;
    }

    static Set<String> favoriteTeams(Context c) {
        return new LinkedHashSet<>(prefs(c).getStringSet(KEY_TEAMS, java.util.Collections.emptySet()));
    }

    static boolean isFavoriteTeam(Context c, String team) {
        if (team == null) return false;
        String needle = team.trim().toLowerCase(Locale.ROOT);
        for (String t : favoriteTeams(c)) {
            if (t.toLowerCase(Locale.ROOT).equals(needle)) return true;
        }
        return false;
    }

    static boolean toggleFavoriteTeam(Context c, String team) {
        if (team == null || team.trim().isEmpty()) return false;
        String clean = team.trim();
        Set<String> next = favoriteTeams(c);
        boolean added = true;
        for (java.util.Iterator<String> it = next.iterator(); it.hasNext(); ) {
            if (it.next().equalsIgnoreCase(clean)) {
                it.remove();
                added = false;
            }
        }
        if (added) next.add(clean);
        prefs(c).edit().putStringSet(KEY_TEAMS, next).apply();
        SleepService.sportsAlertsChanged();
        return added;
    }

    static boolean hasActiveTargets(Context c) {
        return isEnabled(c) && (!watchedIds(c).isEmpty() || !favoriteTeams(c).isEmpty());
    }

    /** Teams from today's fetched matches first, followed by saved favorites and popular defaults. */
    static List<String> teamChoices(Context c, List<Cricket.Match> cricketMatches, List<Cricket.Match> footballMatches) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        set.addAll(favoriteTeams(c));
        addTeamsFrom(set, cricketMatches);
        addTeamsFrom(set, footballMatches);
        for (String t : POPULAR_TEAMS) set.add(t);
        return new ArrayList<>(set);
    }

    private static void addTeamsFrom(LinkedHashSet<String> out, List<Cricket.Match> list) {
        if (list == null) return;
        for (Cricket.Match m : list) {
            if (m.full1 != null && !m.full1.isEmpty()) out.add(m.full1);
            if (m.full2 != null && !m.full2.isEmpty()) out.add(m.full2);
        }
    }

    /** Feeds freshly fetched Home matches without extra HTTP traffic. */
    static void onExternalMatches(List<Cricket.Match> list) {
        SleepService.sportsMatchesUpdate(list);
    }

    static boolean showSampleAlert() {
        return SleepService.testSportsAlert();
    }

    // ---------------------------------------------------------------- active service lifecycle

    void sync() {
        if (destroyed) return;
        main.removeCallbacks(tickRunnable);
        if (!hasActiveTargets(service)) {
            destroy();
            return;
        }
        tick();
    }

    void onScreenOn() {
        if (destroyed || !hasActiveTargets(service)) return;
        main.removeCallbacks(tickRunnable);
        main.postDelayed(tickRunnable, 1_500L);
    }

    void onHomeVisibilityChanged() {
        if (ScoreCard.isHomeShowing()) hidePillImmediate();
    }

    void destroy() {
        destroyed = true;
        main.removeCallbacks(tickRunnable);
        main.removeCallbacks(hidePillRunnable);
        hidePillImmediate();
        if (receiverRegistered) {
            try { service.unregisterReceiver(dreamReceiver); } catch (RuntimeException ignored) { }
            receiverRegistered = false;
        }
        snapshots.clear();
        cricket = null;
        football = null;
    }

    void showSample() {
        showPillInternal("WICKET!", 0xFFFF453A, "IND 148/4 (16.3) vs AUS", "Need 29 runs in 21 balls", true);
    }

    private void tick() {
        if (destroyed || !hasActiveTargets(service)) return;
        PowerManager pm = service.getSystemService(PowerManager.class);
        if (pm != null && !pm.isInteractive() || dreaming) {
            main.postDelayed(tickRunnable, TICK_UPCOMING_MS);
            return;
        }
        Set<String> watched = watchedIds(service);
        Set<String> favs = favoriteTeams(service);
        boolean checkCricket = false, checkFootball = false;
        for (String id : watched) {
            if (id.startsWith("c:")) checkCricket = true;
            else if (id.startsWith("f:")) checkFootball = true;
        }
        if (!favs.isEmpty()) {
            String sc = service.getSharedPreferences("home", Context.MODE_PRIVATE).getString("scores", "both");
            if (!"off".equals(sc) && !"football".equals(sc)) checkCricket = true;
            if (!"off".equals(sc) && !"cricket".equals(sc)) checkFootball = true;
        }
        final boolean needC = checkCricket;
        final boolean needF = checkFootball;

        if (needC) {
            if (cricket == null) cricket = new Cricket(service);
            cricket.refreshIfStale(list -> processMatches(list, watched, favs));
        }
        if (needF) {
            if (football == null) football = new Football(service);
            Set<String> on = Football.sportsOn(service);
            football.setSports(on.contains("football"), on.contains("nfl"), on.contains("nba"));
            football.refreshIfStale(list -> processMatches(list, watched, favs));
        }

        // Also inspect current cached lists to compute exact adaptive wake interval immediately.
        final Cricket cRef = cricket;
        final Football fRef = football;
        worker().execute(() -> {
            List<Cricket.Match> combined = new ArrayList<>();
            if (needC && cRef != null) combined.addAll(cRef.cached());
            if (needF && fRef != null) combined.addAll(fRef.cached());
            main.post(() -> {
                if (destroyed) return;
                long delay = computeDelay(combined, watched, favs);
                main.removeCallbacks(tickRunnable);
                main.postDelayed(tickRunnable, delay);
            });
        });
    }

    private long computeDelay(List<Cricket.Match> list, Set<String> watched, Set<String> favs) {
        boolean anyLive = false, anyUpcoming = false;
        for (Cricket.Match m : list) {
            if (!matchesTarget(m, watched, favs)) continue;
            if (m.live || m.paused) { anyLive = true; break; }
            if (!m.ended) anyUpcoming = true;
        }
        return anyLive ? TICK_LIVE_MS : anyUpcoming ? TICK_UPCOMING_MS : TICK_IDLE_MS;
    }

    void processMatches(List<Cricket.Match> list) {
        if (destroyed || list == null || list.isEmpty() || !hasActiveTargets(service)) return;
        processMatches(list, watchedIds(service), favoriteTeams(service));
    }

    private void processMatches(List<Cricket.Match> list, Set<String> watched, Set<String> favs) {
        if (destroyed || list == null || list.isEmpty()) return;
        Set<String> toDisarm = null;
        for (Cricket.Match m : list) {
            if (!matchesTarget(m, watched, favs)) continue;
            String key = matchKey(m);
            Snapshot prev = snapshots.get(key);
            if (prev == null) {
                snapshots.put(key, createSnapshot(m));
                continue; // Seed initial state silently so startup never replays old events.
            }
            evaluateTransition(m, prev);
            updateSnapshot(m, prev);
            if (m.ended && watched.contains(key)) {
                if (toDisarm == null) toDisarm = new HashSet<>();
                toDisarm.add(key);
            }
        }
        if (toDisarm != null) {
            Set<String> remaining = watchedIds(service);
            remaining.removeAll(toDisarm);
            prefs(service).edit().putStringSet(KEY_WATCHED, remaining).apply();
            if (!hasActiveTargets(service)) SleepService.sportsAlertsChanged();
        }
    }

    private static boolean matchesTarget(Cricket.Match m, Set<String> watched, Set<String> favs) {
        if (m == null) return false;
        if (watched.contains(matchKey(m))) return true;
        if (favs.isEmpty()) return false;
        for (String fav : favs) {
            if (teamEquals(fav, m.full1) || teamEquals(fav, m.full2)
                    || teamEquals(fav, m.t1) || teamEquals(fav, m.t2)) return true;
        }
        return false;
    }

    private static boolean teamEquals(String a, String b) {
        return a != null && b != null && a.trim().equalsIgnoreCase(b.trim());
    }

    private static Snapshot createSnapshot(Cricket.Match m) {
        Snapshot s = new Snapshot();
        updateSnapshot(m, s);
        return s;
    }

    private static void updateSnapshot(Cricket.Match m, Snapshot s) {
        s.live = m.live;
        s.ended = m.ended;
        ParsedScore p1 = parseScore(m.s1, m.football);
        ParsedScore p2 = parseScore(m.s2, m.football);
        s.innings = Math.max(p1.innings, p2.innings);
        s.runs1 = p1.runs;
        s.wkts1 = p1.wkts;
        s.overs1 = p1.overs;
        s.runs2 = p2.runs;
        s.wkts2 = p2.wkts;
        s.overs2 = p2.overs;
        s.lastKey = m.t1 + ":" + m.s1 + "|" + m.t2 + ":" + m.s2 + "|" + m.status;
    }

    private void evaluateTransition(Cricket.Match m, Snapshot prev) {
        String titleLine = teamShort(m.t1, m.short1) + " " + scoreOrBlank(m.s1)
                + "  " + m.vs + "  " + teamShort(m.t2, m.short2) + " " + scoreOrBlank(m.s2);
        titleLine = titleLine.replaceAll("\\s+", " ").trim();

        // 1. Match started / went live
        if (!prev.live && m.live && !m.ended) {
            showMoment("LIVE NOW", 0xFFFF453A, titleLine, m.kind != null && !m.kind.isEmpty() ? m.kind + " started" : "Play underway");
            return;
        }
        // 2. Match ended
        if (!prev.ended && m.ended) {
            showMoment("FINAL RESULT", 0xFF30D158, titleLine, m.status);
            return;
        }
        if (!m.live) return;

        ParsedScore p1 = parseScore(m.s1, m.football);
        ParsedScore p2 = parseScore(m.s2, m.football);
        int curInnings = Math.max(p1.innings, p2.innings);

        if (!m.football) {
            // 3. Cricket wicket fell
            boolean wkt1 = p1.innings >= prev.innings && p1.wkts > prev.wkts1 && (curInnings == prev.innings || p1.wkts > 0);
            boolean wkt2 = p2.innings >= prev.innings && p2.wkts > prev.wkts2 && (curInnings == prev.innings || p2.wkts > 0);
            if (wkt1 || wkt2) {
                String scoreFocus = wkt2
                        ? teamShort(m.t2, m.short2) + " " + m.s2 + " vs " + teamShort(m.t1, m.short1)
                        : teamShort(m.t1, m.short1) + " " + m.s1 + " vs " + teamShort(m.t2, m.short2);
                showMoment("WICKET!", 0xFFFF453A, scoreFocus.trim(), m.status);
                return;
            }
            // 4. Cricket chase crunch time (fires once)
            if (!prev.crunchFired && isCricketCrunch(m, p1, p2)) {
                prev.crunchFired = true;
                showMoment("CRUNCH TIME!", 0xFFFF9F0A, titleLine, m.status);
            }
        } else {
            boolean american = Football.NFL.equals(m.kind) || Football.NBA.equals(m.kind)
                    || "NFL".equals(m.league) || "NBA".equals(m.league);
            if (!american && (p1.runs > prev.runs1 || p2.runs > prev.runs2)) {
                showMoment("GOAL!", 0xFF30D158, titleLine, m.status);
            } else if (american && !prev.crunchFired && isAmericanClose(m, p1.runs, p2.runs)) {
                prev.crunchFired = true;
                showMoment("CLOSE FINISH!", 0xFFFF9F0A, titleLine, m.status);
            }
        }
    }

    static boolean isCricketCrunch(Cricket.Match m, ParsedScore p1, ParsedScore p2) {
        String st = m.status == null ? "" : m.status;
        String low = st.toLowerCase(Locale.ROOT);
        if (low.contains("super over") || low.contains("tie")) return true;
        Matcher need = CHASE_NEED.matcher(st);
        if (need.find()) {
            int runsNeeded = safeInt(need.group(1), -1);
            int ballsLeft = safeInt(need.group(2), -1);
            if (runsNeeded > 0) {
                if (ballsLeft > 0 && ballsLeft <= 24 && runsNeeded <= 48) return true;
                if (m.test && runsNeeded <= 50) return true;
                if (!m.test && runsNeeded <= 36) return true;
            }
        }
        // Late innings detection even if status says "2nd Inn" without "need": T20 >= 16.0 overs or ODI >= 45.0 overs when score is close
        if (!m.test && Math.max(p1.overs, p2.overs) >= 16.0 && (p1.runs > 0 && p2.runs > 0) && Math.abs(p1.runs - p2.runs) <= 36) {
            return true;
        }
        return false;
    }

    static boolean isAmericanClose(Cricket.Match m, int r1, int r2) {
        String st = m.status == null ? "" : m.status.toLowerCase(Locale.ROOT);
        boolean late = st.contains("4th") || st.contains("ot") || st.contains("final");
        if (!late) return false;
        int limit = "NBA".equals(m.league) ? 6 : 8;
        return Math.abs(r1 - r2) <= limit;
    }

    static ParsedScore parseScore(String raw, boolean isFootball) {
        if (raw == null || raw.trim().isEmpty()) return new ParsedScore(1, 0, 0, 0);
        if (isFootball) {
            Matcher m = INT_PAT.matcher(raw.trim());
            int pts = m.find() ? safeInt(m.group(1), 0) : 0;
            return new ParsedScore(1, pts, 0, 0);
        }
        String[] parts = raw.split("&");
        String cur = parts[parts.length - 1].trim();
        Matcher m = SCORE_CRICKET.matcher(cur);
        if (!m.find()) return new ParsedScore(parts.length, 0, 0, 0);
        int runs = safeInt(m.group(1), 0);
        // No slash (e.g., "180 (19.4)") means team was bowled out -> 10 wickets.
        int wkts = m.group(2) != null ? safeInt(m.group(2), 0) : (runs > 0 ? 10 : 0);
        double overs = 0;
        if (m.group(3) != null) {
            try { overs = Double.parseDouble(m.group(3)); } catch (NumberFormatException ignored) { }
        }
        return new ParsedScore(parts.length, runs, wkts, overs);
    }

    private static int safeInt(String s, int def) {
        if (s == null || s.isEmpty()) return def;
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { return def; }
    }

    private static String teamShort(String t, String shortName) {
        if (shortName != null && !shortName.isEmpty()) return shortName;
        return t == null ? "" : t;
    }

    private static String scoreOrBlank(String s) {
        return s == null ? "" : s;
    }

    // ---------------------------------------------------------------- on-demand corner pill

    private void showMoment(String tag, int accent, String headline, String subline) {
        if (ScoreCard.isHomeShowing() || dreaming) return;
        showPillInternal(tag, accent, headline, subline, false);
    }

    private void showPillInternal(String tag, int accent, String headline, String subline, boolean allowOnHome) {
        String sig = tag + "|" + headline + "|" + subline;
        if (!allowOnHome && sig.equals(lastAlertSig)) return;
        lastAlertSig = sig;
        main.post(() -> {
            if (destroyed || (!allowOnHome && (ScoreCard.isHomeShowing() || dreaming))) return;
            inflateAndShowPill(tag, accent, headline, subline);
        });
    }

    private void inflateAndShowPill(String tag, int accent, String headline, String subline) {
        float dp = service.getResources().getDisplayMetrics().density;
        WindowManager wm = service.getSystemService(WindowManager.class);
        if (wm == null) return;
        pillGen++;

        if (pill == null) {
            LinearLayout root = new LinearLayout(service);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding(Math.round(16 * dp), Math.round(11 * dp), Math.round(16 * dp), Math.round(11 * dp));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xEB1C1C1E);
            bg.setCornerRadius(16 * dp);
            bg.setStroke(Math.round(dp), 0x3DFFFFFF);
            root.setBackground(bg);

            badgeView = new TextView(service);
            badgeView.setTypeface(TvUi.outfit(service, 700));
            badgeView.setTextSize(11);
            badgeView.setLetterSpacing(0.06f);
            root.addView(badgeView);

            headlineView = new TextView(service);
            headlineView.setTypeface(TvUi.outfit(service, 600));
            headlineView.setFontFeatureSettings("tnum");
            headlineView.setTextSize(16);
            headlineView.setTextColor(0xFFF5F5F7);
            headlineView.setSingleLine(true);
            headlineView.setEllipsize(TextUtils.TruncateAt.END);
            headlineView.setMaxWidth(Math.round(320 * dp));
            root.addView(headlineView);

            sublineView = new TextView(service);
            sublineView.setTypeface(TvUi.outfit(service, 400));
            sublineView.setTextSize(12);
            sublineView.setTextColor(0xFFA1A1A6);
            sublineView.setSingleLine(true);
            sublineView.setEllipsize(TextUtils.TruncateAt.END);
            sublineView.setMaxWidth(Math.round(320 * dp));
            root.addView(sublineView);

            // Avoid overlapping a pinned ScoreCard in the same corner by placing alerts bottom-right if ScoreCard uses top-right.
            boolean scorePinned = ScoreCard.pinnedId(service) != null;
            int cornerIdx = scorePinned ? Gravity.BOTTOM | Gravity.END : Gravity.TOP | Gravity.END;
            if (scorePinned && "Bottom right".equals(ScoreCard.cornerName(service))) {
                cornerIdx = Gravity.TOP | Gravity.END;
            }
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = cornerIdx;
            lp.x = Math.round(32 * dp);
            lp.y = Math.round(28 * dp);

            root.setAlpha(0f);
            root.setTranslationY(-10 * dp);
            try {
                wm.addView(root, lp);
                pill = root;
                root.animate().alpha(1f).translationY(0f).setDuration(200)
                        .setInterpolator(new DecelerateInterpolator(1.3f)).start();
            } catch (RuntimeException e) {
                Log.w(TAG, "Failed adding alert pill: " + e.getMessage());
                return;
            }
        } else {
            pill.animate().cancel();
            pill.setAlpha(1f);
            pill.setTranslationY(0f);
        }

        badgeView.setText("●  " + tag);
        badgeView.setTextColor(accent);
        headlineView.setText(headline == null ? "" : headline);
        if (subline != null && !subline.trim().isEmpty()) {
            sublineView.setText(subline.trim());
            sublineView.setVisibility(View.VISIBLE);
        } else {
            sublineView.setVisibility(View.GONE);
        }

        main.removeCallbacks(hidePillRunnable);
        main.postDelayed(hidePillRunnable, PILL_DURATION_MS);
        Log.i(TAG, "Alert shown: " + tag + " | " + headline);
    }

    private void hidePill() {
        main.removeCallbacks(hidePillRunnable);
        final LinearLayout cur = pill;
        if (cur == null) return;
        final int gen = pillGen;
        cur.animate().alpha(0f).setDuration(180).withEndAction(() -> {
            if (pill == cur && pillGen == gen) removePillView(cur);
        }).start();
    }

    private void hidePillImmediate() {
        main.removeCallbacks(hidePillRunnable);
        if (pill != null) removePillView(pill);
    }

    private void removePillView(LinearLayout v) {
        try {
            WindowManager wm = service.getSystemService(WindowManager.class);
            if (wm != null) wm.removeView(v);
        } catch (RuntimeException ignored) { }
        if (pill == v) {
            pill = null;
            badgeView = null;
            headlineView = null;
            sublineView = null;
        }
    }
}
