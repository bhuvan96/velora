package com.bhuvan.velora;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.media.tv.TvContract;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;

/**
 * Cricket scores from ESPN's public score panel (site.web.api.espn.com, no key; like Football, it isn't a documented
 * API and may change without notice): international matches (men's and women's) and the domestic competitions of the
 * TV's country (Region), live or on today; the home nation's matches come first. Asks every minute while a match is
 * on (at least 30 s apart, so every minute tick of the home screen gets one; ESPN updates ball by ball) and every 30
 * minutes otherwise, only while the home screen is showing.
 * Watching: the apps' own TV channels are searched for a card naming both teams (that card's link opens the stream).
 * Otherwise, in India, the app that holds the rights there opens; elsewhere rights vary too much to guess, so the
 * card opens nothing and says so.
 */
final class Cricket {
    private static final String TAG = "GlassCricket";
    private static final String API = "https://site.web.api.espn.com/apis/site/v2/sports/cricket/scorepanel?dates=";
    private static final long LIVE_MS = 30_000L, IDLE_MS = 30 * 60_000L, RETRY_MS = 5 * 60_000L;
    /** Statuses of a match that's on but not being played right now ("Stumps", "Lunch", "Rain delay"). */
    private static final java.util.regex.Pattern PAUSED = java.util.regex.Pattern.compile(
            "\\b(stumps|lunch|tea|dinner|rain|wet outfield|bad light|delay|delayed|play stopped|no play|suspended)\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE);
    /** "131/5 (21.2/50 ov, target 130)" → "131/5 (21.2)": the status line already says what's needed. */
    private static final java.util.regex.Pattern OVERS = java.util.regex.Pattern.compile("\\(([\\d.]+)(?:/\\d+)? ov[^)]*\\)");
    private static final java.util.regex.Pattern TRAILING_PARENS = java.util.regex.Pattern.compile("\\s*\\(.*\\)$");
    private static final ThreadLocal<SimpleDateFormat> FMT_UTC_COMPACT = ThreadLocal.withInitial(() -> {
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f;
    });
    private static final ThreadLocal<SimpleDateFormat> FMT_LOCAL_DAY = ThreadLocal.withInitial(() -> new SimpleDateFormat("yyyy-MM-dd", Locale.US));
    private static final ThreadLocal<SimpleDateFormat> FMT_UTC_DAY = ThreadLocal.withInitial(() -> {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f;
    });
    private static final ThreadLocal<SimpleDateFormat> FMT_TIME = ThreadLocal.withInitial(() -> new SimpleDateFormat("h:mm a", Locale.US));
    private static final ThreadLocal<SimpleDateFormat> FMT_PARSE_MIN = ThreadLocal.withInitial(() -> {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f;
    });
    private static final ThreadLocal<SimpleDateFormat> FMT_PARSE_SEC = ThreadLocal.withInitial(() -> {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f;
    });

    /**
     * ICC Full Members (12 nations) in exact priority order:
     * 0: India
     * 1: Australia
     * 2: England
     * 3: New Zealand
     * 4: South Africa
     * 5: West Indies
     * 6: Afghanistan
     * 7: Pakistan
     * 8: Sri Lanka
     * 9: Bangladesh
     * 10: Ireland
     * 11: Zimbabwe
     */
    private static final String[] ICC_FULL_MEMBERS = {
            "india", "australia", "england", "new zealand",
            "south africa", "west indies", "afghanistan",
            "pakistan", "sri lanka", "bangladesh", "ireland", "zimbabwe"
    };

    private static final java.util.regex.Pattern WPL_PAT = java.util.regex.Pattern.compile("\\bwpl\\b", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern IPL_PAT = java.util.regex.Pattern.compile("\\bipl\\b", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern WBBL_PAT = java.util.regex.Pattern.compile("\\bwbbl\\b", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern BBL_PAT = java.util.regex.Pattern.compile("\\bbbl\\b", java.util.regex.Pattern.CASE_INSENSITIVE);

    /** Returns priority index (0..11) if team is an ICC Full Member, or -1 if associate / youth / development. */
    static int teamPriority(String name) {
        if (name == null || name.isEmpty()) return -1;
        String low = name.toLowerCase(Locale.ROOT).trim();
        // Exclude youth / second-string / development / XI sides
        if (low.endsWith(" a") || low.contains(" a ") || low.contains(" lions")
                || low.contains("under-19") || low.contains("u-19") || low.contains(" u19")
                || low.contains(" xi") || low.contains("academy")) {
            return -1;
        }
        for (int i = 0; i < ICC_FULL_MEMBERS.length; i++) {
            String m = ICC_FULL_MEMBERS[i];
            if (low.equals(m) || low.startsWith(m + " ") || low.startsWith(m + "-")) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Priority for approved franchise / domestic leagues:
     * Tier 0: IPL, WPL
     * Tier 1: BBL, WBBL
     * -1 for all other domestic competitions (Ranji, Sheffield Shield, Quaid-e-Azam, etc.)
     */
    static int leaguePriority(String series) {
        if (series == null || series.isEmpty()) return -1;
        String low = series.toLowerCase(Locale.ROOT);
        // Tier 0: IPL / WPL (India tier)
        if (low.contains("women's premier league") || WPL_PAT.matcher(low).find()) return 0;
        if (low.contains("indian premier league") || IPL_PAT.matcher(low).find()) return 0;
        // Tier 1: BBL / WBBL (Australia tier)
        if (low.contains("women's big bash") || WBBL_PAT.matcher(low).find()) return 1;
        if (low.contains("big bash") || BBL_PAT.matcher(low).find()) return 1;
        return -1;
    }

    static boolean isWomenMatch(int cls, String card, String series, String full1, String full2, String t1, String t2) {
        if (cls >= 8 && cls <= 10) return true;
        String c = card != null ? card.toLowerCase(Locale.ROOT) : "";
        if (c.contains("women")) return true;
        String s = series != null ? series.toLowerCase(Locale.ROOT) : "";
        if (s.contains("women") || WPL_PAT.matcher(s).find() || WBBL_PAT.matcher(s).find()) return true;
        String f1 = full1 != null ? full1.toLowerCase(Locale.ROOT) : "";
        String f2 = full2 != null ? full2.toLowerCase(Locale.ROOT) : "";
        if (f1.contains("women") || f2.contains("women")) return true;
        String a1 = t1 != null ? t1.toUpperCase(Locale.ROOT) : "";
        String a2 = t2 != null ? t2.toUpperCase(Locale.ROOT) : "";
        return a1.endsWith("-W") || a2.endsWith("-W");
    }

    /** India's cricket streamers: their TV channels may carry a live match card, and one has the rights. */
    static final String HOTSTAR = "in.startv.hotstar", FANCODE = "com.fancode.tv", SONYLIV = "com.sonyliv",
            PRIME = "com.amazon.amazonvideo.livingroom", XSTREAM = "tv.airtel.xstream.tvapp";
    private static final String[] STREAMERS = {HOTSTAR, FANCODE, SONYLIV, PRIME, XSTREAM};

    static final class Match {
        String id, eventId, feed, series, name, status, start;          // start: "h:mm am" local, for upcoming
        boolean live, ended, home, domestic, intl, test, women;
        boolean paused;                           // on, but not playing now: stumps, lunch, tea, rain… (not "live")
        String kind;                              // "Test", "ODI", "T20I"; domestic "First-class", "One-day", "T20"
        String t1, t2, s1 = "", s2 = "";         // short names and score text ("245/4 (42.3)")
        String full1, full2;                      // full team names ("India", "New Zealand")
        String img1, img2;
        String watchPkg, watchUri;
        String search;                            // no match card found: typed into the app's search ("India vs New Zealand")
        int rank;                                 // lower shows first
        boolean football;                         // a Football match (same card): kind is the league, status the clock
        String short1, short2;                    // football: three-letter names for the score line ("ARS")
        String league;                            // football: the league's short name for the score line ("EPL")
        String vs = "v";                          // between the teams: "at" for the NBA and NFL, away team first
    }

    interface Listener { void onMatches(List<Match> matches); }

    private final Context ctx;
    private final File dir;
    private final SharedPreferences prefs;
    private static final ExecutorService worker = Work.single("Cricket");
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean running;

    Cricket(Context c) {
        ctx = c.getApplicationContext();
        dir = new File(c.getExternalFilesDir(null), "cricket");
        prefs = c.getSharedPreferences("cricket", Context.MODE_PRIVATE);
        // Refresh cache when switching to prioritized filtering.
        if (!"espn_v4".equals(prefs.getString("source", ""))) {
            prefs.edit().clear().putString("source", "espn_v4").apply();
            new File(dir, "matches.json").delete();
            new File(dir, "innings.json").delete();
        }
    }

    /** The last matches fetched (still live, or today's), with watch links looked up again. Blocking (reads channels). */
    List<Match> cached() {
        List<Match> out = new ArrayList<>();
        try (InputStream in = new FileInputStream(new File(dir, "matches.json"))) {
            out = parse(new JSONArray(new String(readAll(in, -1), StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return out;
        }
        List<StreamRow> streams = out.isEmpty() ? java.util.Collections.emptyList() : scanStreams();
        for (Match m : out) findStream(m, streams);
        return out;
    }

    /** The network is back: a fetch that failed while it was down may run again now, without waiting out the retry. */
    void networkBack() {
        if (prefs.getLong("try_at", 0) > prefs.getLong("ok_at", 0)) prefs.edit().remove("try_at").apply();
    }

    void refreshIfStale(Listener l) {
        if (running) return;
        long now = System.currentTimeMillis();
        long every = prefs.getBoolean("any_live", false) ? LIVE_MS : IDLE_MS;
        // A new day: today's fixtures, now.
        String today = FMT_LOCAL_DAY.get().format(new Date());
        if (!today.equals(prefs.getString("day", ""))) prefs.edit().putString("day", today).remove("ok_at").apply();
        if (now - prefs.getLong("ok_at", 0) < every || now - prefs.getLong("try_at", 0) < Math.min(every, RETRY_MS)) return;
        prefs.edit().putLong("try_at", now).apply();
        running = true;
        worker.execute(() -> {
            try {
                JSONArray events = fetch(new File(ctx.getCacheDir(), "http"));
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create " + dir);
                File target = new File(dir, "matches.json");
                File tmp = new File(dir, "matches.json.tmp");
                try {
                    try (OutputStream out = new FileOutputStream(tmp)) {
                        out.write(events.toString().getBytes(StandardCharsets.UTF_8));
                    }
                    if (!tmp.renameTo(target)) {
                        target.delete();
                        if (!tmp.renameTo(target)) throw new IOException("Cannot save");
                    }
                } catch (IOException e) {
                    tmp.delete();
                    throw e;
                }
                List<Match> list = parse(events);
                boolean anyLive = false;
                for (Match m : list) anyLive |= m.live || m.paused;  // a paused match is checked as often: play resumes
                prefs.edit().putLong("ok_at", System.currentTimeMillis()).putBoolean("any_live", anyLive).apply();
                List<StreamRow> streams = list.isEmpty() ? java.util.Collections.emptyList() : scanStreams();
                for (Match m : list) {
                    findStream(m, streams);
                    Log.i(TAG, m.t1 + " v " + m.t2 + (m.live ? " (live)" : "") + " → " + m.watchPkg + (m.watchUri != null ? " (match link)" : " (app)"));
                }
                Log.i(TAG, list.size() + " matches (" + (anyLive ? "live" : "none live") + ") of " + events.length());
                main.post(() -> l.onMatches(list));
            } catch (Exception e) {
                Log.w(TAG, "Refresh failed: " + e.getClass().getSimpleName() + " " + e.getMessage());
            } finally {
                main.post(() -> running = false);
            }
        });
    }

    /**
     * Every match ESPN lists for the days (in UTC, ESPN's day) that today's local hours fall on, as small records.
     * A match that's still on (a Test on day 3) is listed on each of its days.
     */
    private static JSONArray fetch(File cacheDir) throws Exception {
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        SimpleDateFormat utc = FMT_UTC_COMPACT.get();
        Set<String> days = new LinkedHashSet<>();
        days.add(utc.format(c.getTime()));
        days.add(utc.format(new Date(c.getTimeInMillis() + 24 * 3600_000L - 60_000L)));
        JSONArray out = new JSONArray();
        Set<String> seen = new HashSet<>();
        int dayIdx = 0;
        for (String day : days) {
            String key = "cricket_panel_" + (dayIdx++);
            JSONArray scores = getCached(cacheDir, key, API + day).optJSONArray("scores");
            for (int i = 0; scores != null && i < scores.length(); i++) {
                JSONObject s = scores.getJSONObject(i);
                JSONArray leagues = s.optJSONArray("leagues"), events = s.optJSONArray("events");
                String series = leagues != null && leagues.length() > 0 ? leagues.getJSONObject(0).optString("name") : "";
                String leagueId = leagues != null && leagues.length() > 0 ? leagues.getJSONObject(0).optString("id") : "";
                for (int j = 0; events != null && j < events.length(); j++) {
                    JSONObject o = record(events.getJSONObject(j), series, leagueId);
                    // The later day's copy is the newer one.
                    if (o == null) continue;
                    if (!seen.add(o.getString("id"))) {
                        for (int k = 0; k < out.length(); k++) if (out.getJSONObject(k).getString("id").equals(o.getString("id"))) out.put(k, o);
                    } else out.put(o);
                }
            }
        }
        return out;
    }

    /** One ESPN event as the small record saved, or null if it's unusable. */
    private static JSONObject record(JSONObject e, String series, String feed) throws Exception {
        JSONObject c = e.getJSONArray("competitions").getJSONObject(0);
        JSONArray teams = c.getJSONArray("competitors");
        if (teams.length() != 2) return null;
        JSONObject a = teams.getJSONObject(0), b = teams.getJSONObject(1);
        JSONObject st = e.getJSONObject("status"), type = st.getJSONObject("type"), cls = c.optJSONObject("class");
        JSONObject o = new JSONObject();
        o.put("id", e.getString("id"));
        o.put("series", series);
        o.put("feed", feed);
        o.put("date", e.optString("date"));
        o.put("state", type.optString("state"));          // pre, in, post
        o.put("what", type.optString("description"));     // "Live", "Stumps", "Result", "Abandoned"
        o.put("summary", st.optString("summary").replace("&amp;", "&"));   // "Afghanistan require 16 runs", "won by an inns & 81 runs"
        o.put("session", st.optString("session"));        // "Day 2"
        o.put("cls", cls == null ? 0 : cls.optInt("internationalClassId"));
        o.put("card", cls == null ? "" : cls.optString("generalClassCard"));
        for (int i = 0; i < 2; i++) {
            JSONObject t = teams.getJSONObject(i), team = t.getJSONObject("team");
            String n = String.valueOf(i + 1);
            o.put("full" + n, TRAILING_PARENS.matcher(team.optString("displayName")).replaceFirst("").trim());
            o.put("t" + n, team.optString("abbreviation"));
            o.put("img" + n, team.optString("logo"));
            o.put("s" + n, OVERS.matcher(t.optString("score")).replaceAll("($1)").trim());
        }
        return o;
    }

    static String stripOvers(String s) {
        return s == null ? "" : OVERS.matcher(s).replaceAll("($1)").trim();
    }

    /** Looks up a Cricket event's ESPN league id when opened from a pre-update cached match lacking feed. */
    static String resolveFeed(String eventId) {
        if (eventId == null || eventId.isEmpty()) return "";
        try {
            SimpleDateFormat utc = FMT_UTC_COMPACT.get();
            long now = System.currentTimeMillis();
            for (long delta : new long[]{0L, 24 * 3600_000L, -24 * 3600_000L}) {
                JSONArray scores = get(API + utc.format(new Date(now + delta))).optJSONArray("scores");
                for (int i = 0; scores != null && i < scores.length(); i++) {
                    JSONObject s = scores.getJSONObject(i);
                    JSONArray leagues = s.optJSONArray("leagues"), events = s.optJSONArray("events");
                    String lid = leagues != null && leagues.length() > 0 ? leagues.getJSONObject(0).optString("id") : "";
                    for (int j = 0; events != null && j < events.length(); j++) {
                        if (eventId.equals(events.getJSONObject(j).optString("id"))) return lid;
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "resolveFeed failed: " + e.getMessage());
        }
        return "";
    }

    private static final java.util.Map<String, String> JSON_HEADERS =
            java.util.Collections.singletonMap("Accept", "application/json");

    private static JSONObject get(String url) throws Exception {
        return new JSONObject(Http.getJson(url, 15_000, 20_000));
    }

    private static JSONObject getCached(File cacheDir, String key, String url) throws Exception {
        return new JSONObject(Http.getCached(cacheDir, key, url, 15_000, 20_000, JSON_HEADERS, 2 * 1024 * 1024).body);
    }

    // ---------------------------------------------------------------- which matches

    private static List<Match> parse(JSONArray data) throws Exception {
        List<Match> out = new ArrayList<>();
        SimpleDateFormat fLocal = FMT_LOCAL_DAY.get();
        SimpleDateFormat fUtc = FMT_UTC_DAY.get();
        Date now = new Date();
        String todayLocal = fLocal.format(now);
        String todayUtc = fUtc.format(now);

        for (int i = 0; i < data.length(); i++) {
            JSONObject o = data.getJSONObject(i);
            String full1 = o.optString("full1"), full2 = o.optString("full2");
            if (full1.isEmpty() || full2.isEmpty()) continue;
            String series = o.optString("series");
            // ESPN's international classes: Test, ODI, T20I (1–3) and the women's (8–10); not A sides or under-19s.
            int cls = o.optInt("cls");
            boolean intl = (cls >= 1 && cls <= 3) || (cls >= 8 && cls <= 10);

            // Filter for ICC Full Members (12 nations) and approved leagues (IPL, BBL, WPL, WBBL) only.
            int matchPriority = -1;
            if (intl) {
                int p1 = teamPriority(full1);
                int p2 = teamPriority(full2);
                if (p1 >= 0 && p2 >= 0) matchPriority = Math.min(p1, p2);
                else if (p1 >= 0) matchPriority = p1;
                else if (p2 >= 0) matchPriority = p2;
            } else {
                matchPriority = leaguePriority(series);
            }
            if (matchPriority < 0) continue; // Skip associate-only internationals & unapproved domestic matches

            String state = o.optString("state"), what = o.optString("what"), summary = o.optString("summary");
            if (summary.startsWith("Starts at")) summary = "";   // the venue's local time: the card says ours
            Match m = new Match();
            m.id = o.optString("id");
            m.eventId = m.id;
            m.feed = o.optString("feed");
            m.series = series;
            m.full1 = full1;
            m.full2 = full2;
            m.name = full1 + " vs " + full2 + ", " + series;
            m.live = "in".equals(state);
            // A Test is "in" for all five days; at stumps, a meal break or a rain delay nobody is playing, so it isn't
            // live (a live football match wins the score line), only paused: "Day 2: Stumps - Queensland trail by 105".
            if (m.live && PAUSED.matcher(what + " " + summary).find()) {
                m.live = false;
                m.paused = true;
            }
            m.ended = "post".equals(state);
            m.status = m.paused ? (o.optString("session").isEmpty() ? "" : o.optString("session") + ": ") + what
                    + (summary.isEmpty() ? "" : " - " + summary)
                    : summary.isEmpty() && !"pre".equals(state) ? what : summary;
            m.domestic = !intl;
            m.home = (matchPriority == 0); // India or IPL/WPL

            Date at = parseUtc(o.optString("date"));
            // Live, or starting or finished today (either in local time or UTC). A Test that began days ago is still on.
            if (!m.live && !m.paused) {
                if (at == null) continue;
                String dLocal = fLocal.format(at);
                String dUtc = fUtc.format(at);
                if (!todayLocal.equals(dLocal) && !todayUtc.equals(dUtc)) continue;
            }

            m.start = m.live || m.paused || m.ended || at == null ? null
                    : FMT_TIME.get().format(at).toLowerCase(Locale.ROOT);
            m.t1 = o.optString("t1");
            m.t2 = o.optString("t2");
            m.s1 = o.optString("s1");
            m.s2 = o.optString("s2");
            m.img1 = o.optString("img1", null);
            m.img2 = o.optString("img2", null);
            m.intl = intl;
            String card = o.optString("card").toLowerCase(Locale.ROOT);
            m.test = cls == 1 || cls == 8 || card.equals("first-class");
            m.kind = intl ? (m.test ? "Test" : cls == 2 || cls == 9 ? "ODI" : "T20I")
                    : m.test ? "First-class" : card.contains("t20") || card.contains("twenty20") ? "T20"
                    : card.contains("list a") || card.contains("od") ? "One-day" : "T20";

            boolean women = isWomenMatch(cls, card, series, full1, full2, o.optString("t1"), o.optString("t2"));
            m.women = women;

            // Ranking hierarchy:
            // 1. Live matches always lead so they appear first and in the score pill:
            //    Men's live: 0..11, Women's live: 50..61.
            // 2. Non-live matches: Men's matches first (100..214), Women's matches take least priority (500..614).
            //    Within each tier: paused (0) > upcoming (2) > ended (4).
            if (m.live) {
                m.rank = (women ? 50 : 0) + matchPriority;
            } else {
                int subStatus = m.paused ? 0 : !m.ended ? 2 : 4;
                int base = women ? 500 : 100;
                m.rank = base + (matchPriority * 10) + subStatus;
            }
            out.add(m);
        }
        out.sort((x, y) -> Integer.compare(x.rank, y.rank));
        return out;
    }

    private static Date parseUtc(String s) {
        if (s == null || s.isEmpty()) return null;
        try {
            return (s.length() == 20 ? FMT_PARSE_SEC : FMT_PARSE_MIN).get().parse(s);
        } catch (Exception ignored) {
            try {
                return (s.length() == 20 ? FMT_PARSE_MIN : FMT_PARSE_SEC).get().parse(s);
            } catch (Exception ignored2) {
                return null;
            }
        }
    }

    // ---------------------------------------------------------------- where to watch

    private static final class StreamRow {
        final String pkg, text, uri;
        StreamRow(String pkg, String text, String uri) { this.pkg = pkg; this.text = text; this.uri = uri; }
    }

    private List<StreamRow> scanStreams() {
        List<StreamRow> out = new ArrayList<>();
        boolean india = "IN".equals(Region.country(ctx));
        try (Cursor ch = ctx.getContentResolver().query(TvContract.Channels.CONTENT_URI,
                new String[]{TvContract.Channels._ID, TvContract.Channels.COLUMN_PACKAGE_NAME, TvContract.Channels.COLUMN_TYPE},
                null, null, null)) {
            while (ch != null && ch.moveToNext()) {
                String pkg = ch.getString(1);
                // In India, only the cricket streamers' rows (news apps name teams too); elsewhere any app's.
                if (india && !Arrays.asList(STREAMERS).contains(pkg)) continue;
                if (!TvContract.Channels.TYPE_PREVIEW.equals(ch.getString(2))) continue;
                try (Cursor p = ctx.getContentResolver().query(TvContract.buildPreviewProgramsUriForChannel(ch.getLong(0)),
                        new String[]{TvContract.PreviewPrograms.COLUMN_TITLE, TvContract.PreviewPrograms.COLUMN_SHORT_DESCRIPTION,
                                TvContract.PreviewPrograms.COLUMN_INTENT_URI}, null, null, null)) {
                    while (p != null && p.moveToNext()) {
                        String uri = p.getString(2);
                        if (uri == null) continue;
                        String text = (p.getString(0) + " " + p.getString(1)).toLowerCase(Locale.ROOT);
                        out.add(new StreamRow(pkg, text, uri));
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Couldn't search channels: " + e);
        }
        return out;
    }

    /**
     * Looks through the streaming apps' TV channels for a card that names both teams (e.g. JioHotstar's
     * "IND vs AUS, 2nd ODI – LIVE"): its link opens the stream itself. Otherwise picks the app with the rights in India,
     * and for JioHotstar its search, with both teams typed in (see SleepService.searchHotstar).
     */
    private void findStream(Match m, List<StreamRow> streams) {
        String[] names1 = {m.t1.toLowerCase(Locale.ROOT).replace("-w", ""), m.full1.toLowerCase(Locale.ROOT)},
                names2 = {m.t2.toLowerCase(Locale.ROOT).replace("-w", ""), m.full2.toLowerCase(Locale.ROOT)};
        for (int i = 0, n = streams.size(); i < n; i++) {
            StreamRow row = streams.get(i);
            if (mentions(row.text, names1) && mentions(row.text, names2)) {
                m.watchPkg = row.pkg;
                m.watchUri = row.uri;
                return;
            }
        }
        boolean india = "IN".equals(Region.country(ctx));
        // No card found: in India the rights holder opens (JioHotstar with its search typed in); elsewhere nothing.
        m.watchPkg = india ? rightsHolder(m) : null;
        m.search = india ? m.full1 + " vs " + m.full2 : null;
    }

    private static boolean mentions(String text, String[] names) {
        for (String n : names) {
            if (n.isEmpty()) continue;
            if (n.length() <= 4 ? containsWord(text, n) : text.contains(n)) return true;
        }
        return false;
    }

    private static boolean containsWord(String text, String word) {
        int wLen = word.length(), tLen = text.length();
        for (int from = 0; ; from++) {
            int idx = text.indexOf(word, from);
            if (idx < 0) return false;
            boolean leftOk = idx == 0 || !isWordChar(text.charAt(idx - 1));
            int end = idx + wLen;
            boolean rightOk = end >= tLen || !isWordChar(text.charAt(end));
            if (leftOk && rightOk) return true;
            from = idx;
        }
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    /** Who streams it in India (2026): JioHotstar has BCCI (home internationals, domestic, IPL) and ICC events. */
    private static String rightsHolder(Match m) {
        String n = m.name.toLowerCase(Locale.ROOT);
        if (n.contains("lanka premier league")) return FANCODE;
        if (n.contains("asia cup")) return SONYLIV;
        return HOTSTAR;
    }

    private static byte[] readAll(InputStream in) throws IOException { return readAll(in, -1); }

    private static byte[] readAll(InputStream in, int len) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(len > 0 ? len : 8192);
        byte[] b = new byte[8192];
        for (int n; (n = in.read(b)) != -1; ) out.write(b, 0, n);
        return out.toByteArray();
    }
}
