package com.bhuvan.velora;

import android.app.SearchManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Unified search backend for {@link SearchActivity}:
 * <ol>
 *   <li>Instant phonetic local index over Live TV channels &amp; EPG (with auto-English cache),
 *       installed TV apps, Sports matches, Watchlist, Continue Watching, and Picks.</li>
 *   <li>Online search via JustWatch GraphQL (no API key required, with TMDB fallback when
 *       available) and YouTube search, plus in-app search launch helpers.</li>
 * </ol>
 */
final class SearchEngine {
    private static final String TAG = "GlassSearch";

    static final int KIND_LIVETV = 0;
    static final int KIND_APP = 1;
    static final int KIND_LIBRARY = 2;
    static final int KIND_SPORTS = 3;
    static final int KIND_MEDIA = 4;
    static final int KIND_YOUTUBE = 5;
    static final int KIND_IN_APP = 6;
    static final int KIND_RECENT = 7;

    private static final String LIVETV_RAW = "https://raw.githubusercontent.com/jyotiprakash101/nuvio-livetv/data/";
    private static final String JUSTWATCH_API = "https://apis.justwatch.com/graphql";
    private static final String JUSTWATCH_IMG = "https://images.justwatch.com";
    private static final long LIVETV_STALE_MS = 2 * 3600_000L;

    private static final Pattern TAG_STRIP = Pattern.compile(
            "\\s*(\\((\\d{3,4}p|geo-?blocked|not 24/7)[^)]*\\)|\\[(geo-?blocked|not 24/7)[^\\]]*\\])",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern YT_INITIAL_DATA = Pattern.compile("var ytInitialData = (\\{.*?\\});</script>", Pattern.DOTALL);
    private static final Pattern YT_ID_PAT = Pattern.compile("[A-Za-z0-9_-]{11}");

    private static final Map<String, String> LANGS = new HashMap<>();

    static {
        String[] l = {
                "hin", "Hindi", "eng", "English", "tel", "Telugu", "tam", "Tamil", "kan", "Kannada",
                "mal", "Malayalam", "ben", "Bengali", "mar", "Marathi", "guj", "Gujarati", "pan", "Punjabi",
                "urd", "Urdu", "ori", "Odia", "asm", "Assamese", "bho", "Bhojpuri", "nep", "Nepali",
                "spa", "Spanish", "fra", "French", "ara", "Arabic", "deu", "German", "por", "Portuguese"
        };
        for (int i = 0; i < l.length; i += 2) LANGS.put(l[i], l[i + 1]);
    }

    private SearchEngine() {}

    static final class Hit {
        final int kind;
        final String title, subtitle;
        String badge;
        final String plain;
        final String[] words, sounds;
        String secPlain;
        String[] secWords, secSounds;
        int score;

        String thumbUrl;
        File localArtFile;
        String pkg, intentUri;

        // Live TV
        String channelCc, channelId, channelNameRaw;
        boolean channelWorks, channelFav;
        int channelNum;

        // Online Movie / Series
        String tmdbId, imdbId, mediaType, overview, trailerId, backdropUrl;
        int year;
        double rating;
        final LinkedHashMap<String, String> offers = new LinkedHashMap<>();
        final LinkedHashMap<String, String> offerNames = new LinkedHashMap<>();

        // YouTube / Sports / Library refs
        String videoId;
        Cricket.Match match;
        Trending.Pick pick;

        Hit(int kind, String title, String subtitle, String badge) {
            this.kind = kind;
            this.title = title != null ? title : "";
            this.subtitle = subtitle != null ? subtitle : "";
            this.badge = badge != null ? badge : "";
            this.plain = SearchMatch.plain(this.title);
            this.words = SearchMatch.words(this.plain);
            this.sounds = SearchMatch.sounds(this.words);
        }

        void setSecondary(String s) {
            secPlain = SearchMatch.plain(s);
            secWords = SearchMatch.words(secPlain);
            secSounds = SearchMatch.sounds(secWords);
        }

        String channelKey() {
            return (channelCc == null ? "" : channelCc) + ":" + (channelId == null ? "" : channelId);
        }
    }

    // ---------------------------------------------------------------- local index

    /**
     * Builds the unified local index on the caller's background thread: emits cached apps,
     * sports, library, and cached Live TV channels immediately, then refreshes stale (>2h) Live TV
     * channel/now files in the background if needed.
     */
    static void loadLocalIndex(Context ctx, Consumer<List<Hit>> onUpdate) {
        Context app = ctx.getApplicationContext();
        List<Hit> nonLive = new ArrayList<>();
        collectApps(app, nonLive);
        collectLibrary(app, nonLive);

        SharedPreferences tvPrefs = app.getSharedPreferences("livetv", Context.MODE_PRIVATE);
        String cc = tvPrefs.getString("country", "in");
        File dir = new File(app.getCacheDir(), "livetv");
        File fc = new File(dir, "c_" + cc + ".json");
        File fn = new File(dir, "now_" + cc + ".json");

        // Pass 1: fast local files + apps + Live TV cache (<100 ms), before TvContract IPC in collectSports().
        List<Hit> live1 = collectLiveTv(app, dir, cc, tvPrefs);
        onUpdate.accept(combineHits(nonLive, live1));

        // Pass 2: add cached Sports matches (reads TvContract watch-link providers).
        List<Hit> sports = new ArrayList<>();
        collectSports(app, sports);
        if (!sports.isEmpty()) {
            nonLive.addAll(sports);
            onUpdate.accept(combineHits(nonLive, live1));
        }

        boolean stale = !fc.isFile() || !fn.isFile()
                || (System.currentTimeMillis() - fc.lastModified() > LIVETV_STALE_MS);
        if (!stale) return;

        try {
            if (!dir.isDirectory()) dir.mkdirs();
            File httpCache = new File(dir, "http");
            String cJson = Http.getCached(httpCache, "c_" + cc, LIVETV_RAW + "c/" + cc + ".json",
                    8000, 10_000, null, 8 * 1024 * 1024).body;
            String nJson = Http.getCached(httpCache, "now_" + cc, LIVETV_RAW + "now/" + cc + ".json",
                    8000, 10_000, null, 8 * 1024 * 1024).body;
            writeAtomicFile(fc, cJson);
            writeAtomicFile(fn, nJson);
            File fCat = new File(dir, "categories.json");
            if (!fCat.isFile()) {
                try {
                    String catJson = Http.getCached(httpCache, "categories", LIVETV_RAW + "categories.json",
                            6000, 8000, null, 512 * 1024).body;
                    writeAtomicFile(fCat, catJson);
                } catch (Exception ignored) {}
            }
            List<Hit> live2 = collectLiveTv(app, dir, cc, tvPrefs);
            if (!live2.isEmpty()) {
                onUpdate.accept(combineHits(nonLive, live2));
            }
        } catch (Exception e) {
            Log.d(TAG, "Live TV index refresh skipped: " + e.getMessage());
        }
    }

    private static List<Hit> combineHits(List<Hit> a, List<Hit> b) {
        List<Hit> combined = new ArrayList<>(a.size() + b.size());
        combined.addAll(a);
        combined.addAll(b);
        return combined;
    }

    private static void collectApps(Context ctx, List<Hit> out) {
        try {
            PackageManager pm = ctx.getPackageManager();
            SharedPreferences home = ctx.getSharedPreferences("home", Context.MODE_PRIVATE);
            String hiddenRaw = home.getString("hidden_apps", "");
            Set<String> hidden = hiddenRaw.isEmpty() ? Collections.emptySet()
                    : new HashSet<>(Arrays.asList(hiddenRaw.split(",")));
            String selfPkg = ctx.getPackageName();
            Set<String> seen = new HashSet<>();

            if (!hidden.contains(AppEntry.LIVE_TV)) {
                seen.add(AppEntry.LIVE_TV);
                String custom = home.getString("name_" + AppEntry.LIVE_TV, null);
                String label = custom != null && !custom.trim().isEmpty() ? custom.trim() : "Live TV";
                Hit h = new Hit(KIND_APP, label, "App · Built-in Live TV guide", "APP");
                h.pkg = AppEntry.LIVE_TV;
                h.setSecondary("live tv channels guide epg");
                out.add(h);
            }

            List<String> cats = new ArrayList<>();
            cats.add(Intent.CATEGORY_LEANBACK_LAUNCHER);
            if (home.getBoolean("phone_apps", true)) cats.add(Intent.CATEGORY_LAUNCHER);
            for (String cat : cats) {
                Intent q = new Intent(Intent.ACTION_MAIN).addCategory(cat);
                for (ResolveInfo ri : pm.queryIntentActivities(q, 0)) {
                    String pkg = ri.activityInfo.packageName;
                    if (pkg.equals(selfPkg) || hidden.contains(pkg) || !seen.add(pkg)) continue;
                    String custom = home.getString("name_" + pkg, null);
                    String label = custom != null && !custom.trim().isEmpty()
                            ? custom.trim()
                            : String.valueOf(ri.loadLabel(pm)).trim();
                    if (label.isEmpty()) continue;
                    Hit h = new Hit(KIND_APP, label, "App", "APP");
                    h.pkg = pkg;
                    out.add(h);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "collectApps failed: " + e.getMessage());
        }
    }

    private static void collectSports(Context ctx, List<Hit> out) {
        List<Cricket.Match> all = new ArrayList<>();
        try {
            all.addAll(new Cricket(ctx).cached());
        } catch (Exception e) {
            Log.d(TAG, "cricket cache skipped: " + e.getMessage());
        }
        try {
            Football f = new Football(ctx);
            Set<String> on = Football.sportsOn(ctx);
            f.setSports(on.contains("football"), on.contains("nfl"), on.contains("nba"));
            all.addAll(f.cached());
        } catch (Exception e) {
            Log.d(TAG, "football cache skipped: " + e.getMessage());
        }
        Set<String> seen = new HashSet<>();
        for (Cricket.Match m : all) {
            if (m == null || m.t1 == null || m.t2 == null) continue;
            String key = (m.eventId != null ? m.eventId : m.id) + ":" + m.t1 + ":" + m.t2;
            if (!seen.add(key)) continue;
            String title = m.t1 + " " + (m.vs != null ? m.vs : "v") + " " + m.t2;
            StringBuilder sub = new StringBuilder();
            if (m.live) sub.append("Live");
            else if (m.paused) sub.append("Paused");
            else if (m.ended) sub.append("Final");
            else if (m.start != null && !m.start.isEmpty()) sub.append(m.start);
            String scoreTxt = m.s1 == null ? "" : m.s1.trim();
            if (!scoreTxt.isEmpty()) {
                if (sub.length() > 0) sub.append(" · ");
                sub.append(scoreTxt);
                if (m.s2 != null && !m.s2.trim().isEmpty()) sub.append(" v ").append(m.s2.trim());
            }
            if (m.status != null && !m.status.isEmpty()) {
                if (sub.length() > 0) sub.append(" · ");
                sub.append(m.status);
            } else if (m.series != null && !m.series.isEmpty()) {
                if (sub.length() > 0) sub.append(" · ");
                sub.append(m.series);
            }
            String badge = m.live ? "LIVE" : "SPORTS";
            Hit h = new Hit(KIND_SPORTS, title, sub.toString(), badge);
            h.thumbUrl = m.img1;
            h.match = m;
            StringBuilder sec = new StringBuilder();
            if (m.full1 != null) sec.append(m.full1).append(' ');
            if (m.full2 != null) sec.append(m.full2).append(' ');
            if (m.series != null) sec.append(m.series).append(' ');
            if (m.kind != null) sec.append(m.kind).append(' ');
            sec.append(m.football ? "football soccer nba nfl sports match" : "cricket sports match scorecard");
            h.setSecondary(sec.toString());
            out.add(h);
        }
    }

    private static void collectLibrary(Context ctx, List<Hit> out) {
        Set<String> seenTitles = new HashSet<>();
        try {
            for (Trending.Pick p : WatchlistStore.load(ctx)) {
                addPickHit(p, "Watchlist", "SAVED", seenTitles, out);
            }
        } catch (Exception ignored) {}
        try {
            for (Trending.Pick p : RecentStore.load(ctx)) {
                addPickHit(p, "Continue", "RESUME", seenTitles, out);
            }
        } catch (Exception ignored) {}
        try {
            for (Trending.Pick p : new Trending(ctx).cached()) {
                addPickHit(p, "Picks", "PICK", seenTitles, out);
            }
        } catch (Exception ignored) {}
    }

    private static void addPickHit(Trending.Pick p, String prefix, String badge,
                                   Set<String> seenTitles, List<Hit> out) {
        if (p == null || p.title == null || p.title.trim().isEmpty()) return;
        String plain = SearchMatch.plain(p.title);
        if (plain.isEmpty() || !seenTitles.add(plain)) return;
        String meta = RecentStore.stripTimeLeft(p.meta);
        String sub = prefix + (meta != null && !meta.isEmpty() ? " · " + meta : "");
        Hit h = new Hit(KIND_LIBRARY, p.title.trim(), sub, badge);
        h.localArtFile = p.poster != null && p.poster.isFile() ? p.poster
                : (p.image != null && p.image.isFile() ? p.image : null);
        h.pkg = p.pkg;
        h.intentUri = p.intentUri;
        h.pick = p;
        if (meta != null) h.setSecondary(meta + " " + prefix);
        out.add(h);
    }

    private static final class RawCh {
        String id, name, logo;
        String[] cats = new String[0], langs = new String[0];
        boolean works, guide;
    }

    private static List<Hit> collectLiveTv(Context ctx, File dir, String cc, SharedPreferences tvPrefs) {
        List<Hit> out = new ArrayList<>();
        File fc = new File(dir, "c_" + cc + ".json");
        if (!fc.isFile()) return out;
        try {
            String chRaw = readFile(fc, 8 * 1024 * 1024);
            File fn = new File(dir, "now_" + cc + ".json");
            String nowRaw = fn.isFile() ? readFile(fn, 8 * 1024 * 1024) : null;

            Set<String> favs = tvPrefs.getStringSet("favs", Collections.emptySet());
            boolean enGuide = tvPrefs.getBoolean("english_guide", true);
            Map<String, String> enMap = readJsonStringMap(new File(dir, "en_cache.json"), 1024 * 1024);
            Map<String, String> catNames = readJsonStringMap(new File(dir, "categories.json"), 256 * 1024);

            JSONArray arr = new JSONArray(chRaw);
            JSONObject nowP = nowRaw != null ? new JSONObject(nowRaw).optJSONObject("p") : null;
            if (nowP == null) nowP = new JSONObject();

            List<RawCh> parsed = new ArrayList<>(arr.length());
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null || o.optInt("x") == 1) continue;
                RawCh c = new RawCh();
                c.id = o.optString("id");
                c.name = TAG_STRIP.matcher(o.optString("n")).replaceAll("").trim();
                if (c.name.isEmpty()) continue;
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
                c.works = o.optInt("v") == 1;
                c.guide = o.optInt("g") == 1;
                parsed.add(c);
            }

            // Match LiveTvActivity sorting exactly so channel numbers align with the EPG grid.
            Collections.sort(parsed, (x, y) -> x.works != y.works ? (x.works ? -1 : 1)
                    : x.guide != y.guide ? (x.guide ? -1 : 1)
                    : x.name.compareToIgnoreCase(y.name));

            long nowSec = System.currentTimeMillis() / 1000L;
            for (int i = 0; i < parsed.size(); i++) {
                RawCh c = parsed.get(i);
                int num = i + 1;
                String displayName = translateIfCached(c.name, enGuide, enMap);
                String curProgRaw = findCurrentProgTitle(nowP.optJSONArray(c.id), nowSec);
                String curProgTitle = translateIfCached(curProgRaw, enGuide, enMap);

                StringBuilder langNames = new StringBuilder();
                for (String code : c.langs) {
                    String ln = LANGS.get(code);
                    if (ln != null && !ln.isEmpty()) {
                        if (langNames.length() > 0) langNames.append(", ");
                        langNames.append(ln);
                    }
                }
                StringBuilder catLabel = new StringBuilder();
                for (String code : c.cats) {
                    String cn = catNames.get(code);
                    String resolved = cn != null && !cn.isEmpty() ? cn
                            : (code.isEmpty() ? "" : Character.toUpperCase(code.charAt(0)) + code.substring(1));
                    if (!resolved.isEmpty()) {
                        if (catLabel.length() > 0) catLabel.append(", ");
                        catLabel.append(resolved);
                    }
                }

                String sub;
                if (!curProgTitle.isEmpty()) {
                    sub = "Live TV · On now: " + curProgTitle;
                } else {
                    StringBuilder sb = new StringBuilder("Live TV");
                    if (langNames.length() > 0) sb.append(" · ").append(langNames);
                    if (catLabel.length() > 0) sb.append(" · ").append(catLabel);
                    sub = sb.toString();
                }

                boolean isFav = favs.contains(cc + ":" + c.id);
                String badge = isFav ? "★ LIVE" : (c.works ? "LIVE" : "TV");
                Hit h = new Hit(KIND_LIVETV, displayName, sub, badge);
                h.channelCc = cc;
                h.channelId = c.id;
                h.channelNameRaw = c.name;
                h.channelWorks = c.works;
                h.channelFav = isFav;
                h.channelNum = num;
                h.thumbUrl = c.logo;

                StringBuilder sec = new StringBuilder();
                if (!c.name.equals(displayName)) sec.append(c.name).append(' ');
                if (!curProgRaw.isEmpty()) sec.append(curProgRaw).append(' ');
                if (!curProgTitle.equals(curProgRaw)) sec.append(curProgTitle).append(' ');
                if (langNames.length() > 0) sec.append(langNames).append(' ');
                if (catLabel.length() > 0) sec.append(catLabel).append(' ');
                sec.append("ch ").append(num).append(" live tv");
                h.setSecondary(sec.toString());
                out.add(h);
            }
        } catch (Exception e) {
            Log.w(TAG, "collectLiveTv failed: " + e.getMessage());
        }
        return out;
    }

    private static String translateIfCached(String raw, boolean enGuide, Map<String, String> enMap) {
        if (raw == null || raw.isEmpty()) return "";
        if (!enGuide || !EpgTranslator.hasNonLatin(raw)) return raw;
        String hit = enMap.get(raw);
        return hit != null && !hit.isEmpty() ? hit : raw;
    }

    private static String findCurrentProgTitle(JSONArray progs, long nowSec) {
        if (progs == null) return "";
        for (int i = 0; i < progs.length(); i++) {
            JSONObject o = progs.optJSONObject(i);
            if (o == null) continue;
            long s = o.optLong("s"), e = o.optLong("e");
            if (s <= nowSec && e > nowSec) return o.optString("t", "").trim();
        }
        return "";
    }

    private static Map<String, String> readJsonStringMap(File f, int maxBytes) {
        Map<String, String> map = new HashMap<>();
        if (!f.isFile()) return map;
        try {
            JSONObject o = new JSONObject(readFile(f, maxBytes));
            for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                String k = it.next();
                String v = o.optString(k, "");
                if (!v.isEmpty()) map.put(k, v);
            }
        } catch (Exception ignored) {}
        return map;
    }

    // ---------------------------------------------------------------- online search: JustWatch / TMDB / YouTube

    private static final String JW_QUERY =
            "query($c: Country!, $l: Language!, $f: TitleFilter, $n: Int!) {"
            + " popularTitles(country: $c, filter: $f, first: $n, sortBy: POPULAR) {"
            + "  edges { node {"
            + "   id objectType"
            + "   content(country: $c, language: $l) {"
            + "    title originalReleaseYear posterUrl shortDescription"
            + "    backdrops { backdropUrl }"
            + "    externalIds { tmdbId imdbId }"
            + "    clips { externalId provider }"
            + "    scoring { imdbScore }"
            + "   }"
            + "   offers(country: $c, platform: WEB) {"
            + "    monetizationType standardWebURL package { shortName clearName }"
            + "   }"
            + "  } }"
            + " }"
            + "}";

    /** Searches movies & series via JustWatch GraphQL (zero key) with TMDB fallback if a key exists. */
    static List<Hit> searchMedia(Context ctx, String query) {
        List<Hit> out = new ArrayList<>();
        if (query == null || query.trim().length() < 2 || Thread.currentThread().isInterrupted()) return out;
        String country = Region.country(ctx);
        try {
            out = searchJustWatch(query.trim(), country);
        } catch (Exception e) {
            Log.d(TAG, "JustWatch search failed: " + e.getMessage());
        }
        if (out.isEmpty() && !Thread.currentThread().isInterrupted()) {
            String key = Keys.read(ctx, Keys.TMDB);
            if (key != null && !key.isEmpty()) {
                try {
                    out = searchTmdb(query.trim(), key);
                } catch (Exception e) {
                    Log.d(TAG, "TMDB fallback search failed: " + e.getMessage());
                }
            }
        }
        return out;
    }

    private static List<Hit> searchJustWatch(String query, String country) throws Exception {
        JSONObject vars = new JSONObject()
                .put("c", country)
                .put("l", "en")
                .put("f", new JSONObject().put("searchQuery", query))
                .put("n", 10);
        String payload = new JSONObject().put("query", JW_QUERY).put("variables", vars).toString();
        String raw = Http.postJson(JUSTWATCH_API, payload, 6000, 9000, null, 2 * 1024 * 1024);

        JSONObject root = new JSONObject(raw);
        JSONArray edges = root.optJSONObject("data") != null
                && root.optJSONObject("data").optJSONObject("popularTitles") != null
                ? root.optJSONObject("data").optJSONObject("popularTitles").optJSONArray("edges") : null;
        List<Hit> out = new ArrayList<>();
        if (edges == null) return out;

        String qPlain = SearchMatch.plain(query);
        String[] qWords = SearchMatch.words(qPlain), qSounds = SearchMatch.sounds(qWords);

        for (int i = 0; i < edges.length(); i++) {
            JSONObject edge = edges.optJSONObject(i);
            JSONObject node = edge != null ? edge.optJSONObject("node") : null;
            JSONObject c = node != null ? node.optJSONObject("content") : null;
            if (c == null) continue;
            String title = c.optString("title", "").trim();
            if (title.isEmpty()) continue;

            boolean isSeries = "SHOW".equalsIgnoreCase(node.optString("objectType"));
            int year = c.optInt("originalReleaseYear", 0);
            JSONObject scoring = c.optJSONObject("scoring");
            double imdbScore = scoring != null ? scoring.optDouble("imdbScore", 0) : 0;

            JSONObject ext = c.optJSONObject("externalIds");
            String tmdbId = ext != null ? ext.optString("tmdbId", "") : "";
            String imdbId = ext != null ? ext.optString("imdbId", "") : "";

            String posterPath = c.optString("posterUrl", "");
            String thumbUrl = !posterPath.isEmpty() && posterPath.contains("{profile}")
                    ? JUSTWATCH_IMG + posterPath.replace("{profile}", "s166").replace("{format}", "jpg")
                    : null;

            String backdropUrl = null;
            JSONArray bds = c.optJSONArray("backdrops");
            if (bds != null && bds.length() > 0) {
                String bp = bds.getJSONObject(0).optString("backdropUrl", "");
                if (bp.contains("{profile}")) {
                    backdropUrl = JUSTWATCH_IMG + bp.replace("{profile}", "s640").replace("{format}", "jpg");
                }
            }

            String trailerId = null;
            JSONArray clips = c.optJSONArray("clips");
            for (int k = 0; clips != null && k < clips.length() && trailerId == null; k++) {
                JSONObject cl = clips.optJSONObject(k);
                String extId = cl != null ? cl.optString("externalId", "") : "";
                if (cl != null && "youtube".equalsIgnoreCase(cl.optString("provider"))
                        && YT_ID_PAT.matcher(extId).matches()) {
                    trailerId = extId;
                }
            }

            LinkedHashMap<String, String> offers = new LinkedHashMap<>();
            LinkedHashMap<String, String> offerNames = new LinkedHashMap<>();
            List<String> topNames = new ArrayList<>();
            JSONArray offArr = node.optJSONArray("offers");
            for (int k = 0; offArr != null && k < offArr.length(); k++) {
                JSONObject off = offArr.optJSONObject(k);
                if (off == null) continue;
                String mon = off.optString("monetizationType", "");
                if (!("FLATRATE".equals(mon) || "FREE".equals(mon) || "ADS".equals(mon))) continue;
                String url = off.optString("standardWebURL", "");
                JSONObject pk = off.optJSONObject("package");
                if (pk == null || !url.startsWith("https://")) continue;
                String sn = pk.optString("shortName", "").toLowerCase(Locale.ROOT);
                String cn = pk.optString("clearName", sn);
                if (sn.isEmpty()) continue;
                if (!offers.containsKey(sn)) {
                    offers.put(sn, url);
                    offerNames.put(sn, cn);
                    if (topNames.size() < 2 && !topNames.contains(cn)) topNames.add(cn);
                }
            }

            StringBuilder sub = new StringBuilder(isSeries ? "Series" : "Movie");
            if (year > 0) sub.append(" · ").append(year);
            if (!topNames.isEmpty()) sub.append(" · ").append(String.join(", ", topNames));
            String badge = imdbScore > 0 ? String.format(Locale.US, "★ %.1f", imdbScore)
                    : (year > 0 ? String.valueOf(year) : "");

            Hit h = new Hit(KIND_MEDIA, title, sub.toString(), badge);
            h.mediaType = isSeries ? "tv" : "movie";
            h.year = year;
            h.rating = imdbScore;
            String desc = c.optString("shortDescription", "");
            h.overview = "null".equals(desc) ? "" : desc;
            h.tmdbId = tmdbId.matches("[1-9]\\d{0,8}") ? tmdbId : null;
            h.imdbId = imdbId.matches("tt\\d{5,10}") ? imdbId : null;
            h.thumbUrl = thumbUrl;
            h.backdropUrl = backdropUrl;
            h.trailerId = trailerId;
            h.offers.putAll(offers);
            h.offerNames.putAll(offerNames);

            int matchSc = SearchMatch.score(qPlain, qWords, qSounds, h.plain, h.words, h.sounds);
            h.score = matchSc != SearchMatch.NONE ? matchSc : (120 + i * 12);
            out.add(h);
        }
        return out;
    }

    private static List<Hit> searchTmdb(String query, String key) throws Exception {
        boolean bearer = key.length() > 40;
        String url = "https://api.themoviedb.org/3/search/multi?query=" + Uri.encode(query)
                + "&include_adult=false" + (bearer ? "" : "&api_key=" + Uri.encode(key));
        Map<String, String> headers = new HashMap<>();
        headers.put("Accept", "application/json");
        if (bearer) headers.put("Authorization", "Bearer " + key);
        String raw = Http.get(url, 6000, 8000, headers, 1024 * 1024);
        JSONArray res = new JSONObject(raw).optJSONArray("results");
        List<Hit> out = new ArrayList<>();
        if (res == null) return out;
        for (int i = 0; i < res.length() && out.size() < 10; i++) {
            JSONObject o = res.optJSONObject(i);
            if (o == null) continue;
            String mt = o.optString("media_type");
            if (!"movie".equals(mt) && !"tv".equals(mt)) continue;
            String title = o.optString("tv".equals(mt) ? "name" : "title", "").trim();
            if (title.isEmpty()) continue;
            String date = o.optString("tv".equals(mt) ? "first_air_date" : "release_date", "");
            int year = date.length() >= 4 && Character.isDigit(date.charAt(0))
                    ? Integer.parseInt(date.substring(0, 4)) : 0;
            double avg = o.optDouble("vote_average", 0);
            String sub = ("tv".equals(mt) ? "Series" : "Movie") + (year > 0 ? " · " + year : "");
            String badge = avg > 0 ? String.format(Locale.US, "★ %.1f", avg)
                    : (year > 0 ? String.valueOf(year) : "");
            Hit h = new Hit(KIND_MEDIA, title, sub, badge);
            h.mediaType = mt;
            h.year = year;
            h.rating = avg;
            h.overview = o.optString("overview", "");
            h.tmdbId = String.valueOf(o.optInt("id", 0));
            if ("0".equals(h.tmdbId)) h.tmdbId = null;
            String poster = o.optString("poster_path", "");
            if (!poster.isEmpty() && !"null".equals(poster)) h.thumbUrl = "https://image.tmdb.org/t/p/w185" + poster;
            String bd = o.optString("backdrop_path", "");
            if (!bd.isEmpty() && !"null".equals(bd)) h.backdropUrl = "https://image.tmdb.org/t/p/w780" + bd;
            h.score = 100 + i * 10;
            out.add(h);
        }
        return out;
    }

    /** Searches YouTube desktop results and returns up to 6 non-Shorts video hits. */
    static List<Hit> searchYouTube(String query) {
        List<Hit> out = new ArrayList<>();
        if (query == null || query.trim().length() < 2 || Thread.currentThread().isInterrupted()) return out;
        try {
            String url = "https://www.youtube.com/results?search_query=" + Uri.encode(query.trim());
            Map<String, String> headers = new HashMap<>();
            headers.put("User-Agent", "Mozilla/5.0");
            headers.put("Accept-Language", "en-US,en;q=0.9");
            String html = Http.get(url, 6000, 9000, headers, 4 * 1024 * 1024);

            Matcher m = YT_INITIAL_DATA.matcher(html);
            if (!m.find()) return out;
            JSONObject root = new JSONObject(m.group(1));
            JSONArray sections = root.getJSONObject("contents")
                    .getJSONObject("twoColumnSearchResultsRenderer")
                    .getJSONObject("primaryContents")
                    .getJSONObject("sectionListRenderer")
                    .getJSONArray("contents");

            Set<String> seenIds = new HashSet<>();
            for (int s = 0; s < sections.length() && out.size() < 6; s++) {
                JSONObject isr = sections.optJSONObject(s) != null
                        ? sections.optJSONObject(s).optJSONObject("itemSectionRenderer") : null;
                JSONArray items = isr != null ? isr.optJSONArray("contents") : null;
                if (items == null) continue;
                for (int i = 0; i < items.length() && out.size() < 6; i++) {
                    JSONObject vr = items.optJSONObject(i) != null
                            ? items.optJSONObject(i).optJSONObject("videoRenderer") : null;
                    if (vr == null) continue;
                    String vid = vr.optString("videoId", "");
                    if (!YT_ID_PAT.matcher(vid).matches() || !seenIds.add(vid)) continue;
                    JSONObject nav = vr.optJSONObject("navigationEndpoint");
                    if (nav != null && nav.toString().contains("/shorts/")) continue;

                    String title = runsText(vr.optJSONObject("title")).trim();
                    if (title.isEmpty()) continue;
                    String channel = runsText(vr.optJSONObject("ownerText")).trim();
                    if (channel.isEmpty()) channel = runsText(vr.optJSONObject("longBylineText")).trim();
                    JSONObject lenObj = vr.optJSONObject("lengthText");
                    String dur = lenObj != null ? lenObj.optString("simpleText", "").trim() : "";
                    if ("SHORTS".equalsIgnoreCase(dur)) continue;

                    StringBuilder sub = new StringBuilder("YouTube");
                    if (!channel.isEmpty()) sub.append(" · ").append(channel);
                    if (!dur.isEmpty()) sub.append(" · ").append(dur);
                    Hit h = new Hit(KIND_YOUTUBE, title, sub.toString(), "YT");
                    h.videoId = vid;
                    h.thumbUrl = "https://i.ytimg.com/vi/" + vid + "/hqdefault.jpg";
                    h.score = 100 + out.size() * 10;
                    out.add(h);
                }
            }
        } catch (Exception e) {
            Log.d(TAG, "YouTube search failed: " + e.getMessage());
        }
        return out;
    }

    private static String runsText(JSONObject o) {
        if (o == null) return "";
        JSONArray runs = o.optJSONArray("runs");
        if (runs == null) return o.optString("simpleText", "");
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < runs.length(); i++) {
            JSONObject r = runs.optJSONObject(i);
            if (r != null) b.append(r.optString("text", ""));
        }
        return b.toString();
    }

    // ---------------------------------------------------------------- searchable apps & launch helpers

    static List<String[]> searchableApps(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        LinkedHashMap<String, String> out = new LinkedHashMap<>();

        String yt = WatchlistStore.preferredYouTubePackage(ctx);
        String[] priority = {
                yt,
                "com.netflix.ninja",
                "com.amazon.firebat",
                "com.amazon.amazonvideo.livingroom",
                "in.startv.hotstar",
                "com.stremio.one",
                "com.nuvio.tv",
                "com.zee5.amazon",
                "com.graymatrix.did",
                "com.onemainstream.sonyliv.android",
                "com.sonyliv",
                "ahaflix.tv",
                "com.disney.disneyplus",
                "com.apple.atve.androidtv.appletv",
                "com.peacock.peacockfiretv"
        };
        for (String pkg : priority) {
            if (pkg != null && isInstalled(pm, pkg) && !out.containsKey(pkg)) {
                out.put(pkg, Channels.label(ctx, pkg));
            }
        }

        Set<String> searchPkgs = new HashSet<>();
        for (String action : new String[]{Intent.ACTION_SEARCH, "android.search.action.GLOBAL_SEARCH"}) {
            try {
                for (ResolveInfo r : pm.queryIntentActivities(new Intent(action), 0)) {
                    if (r.activityInfo != null) searchPkgs.add(r.activityInfo.packageName);
                }
            } catch (RuntimeException ignored) {}
        }
        String self = ctx.getPackageName();
        try {
            Intent lb = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
            for (ResolveInfo r : pm.queryIntentActivities(lb, 0)) {
                if (r.activityInfo == null) continue;
                String pkg = r.activityInfo.packageName;
                if (pkg.equals(self) || "com.android.tv.settings".equals(pkg)
                        || "com.android.vending".equals(pkg) || out.containsKey(pkg)) continue;
                if (searchPkgs.contains(pkg)) out.put(pkg, Channels.label(ctx, pkg));
            }
        } catch (RuntimeException ignored) {}

        List<String[]> list = new ArrayList<>(out.size());
        for (Map.Entry<String, String> e : out.entrySet()) {
            list.add(new String[]{e.getKey(), e.getValue()});
        }
        return list;
    }

    static String offerPackage(Context ctx, String shortName) {
        if (shortName == null || shortName.isEmpty()) return null;
        PackageManager pm = ctx.getPackageManager();
        String[] candidates;
        switch (shortName.toLowerCase(Locale.ROOT)) {
            case "nfx":
                candidates = new String[]{"com.netflix.ninja"};
                break;
            case "prv":
            case "amp":
                candidates = new String[]{"com.amazon.amazonvideo.livingroom", "com.amazon.firebat"};
                break;
            case "jhs":
            case "dnp":
            case "hsa":
            case "hot":
                candidates = new String[]{"in.startv.hotstar", "com.disney.disneyplus"};
                break;
            case "zee":
                candidates = new String[]{"com.zee5.amazon", "com.graymatrix.did"};
                break;
            case "slv":
                candidates = new String[]{"com.onemainstream.sonyliv.android", "com.sonyliv"};
                break;
            case "atp":
                candidates = new String[]{"com.apple.atve.androidtv.appletv"};
                break;
            case "aha":
                candidates = new String[]{"ahaflix.tv"};
                break;
            case "mbi":
                candidates = new String[]{"com.mubi"};
                break;
            case "crk":
            case "cru":
                candidates = new String[]{"com.crunchyroll.crunchyroid"};
                break;
            case "pct":
                candidates = new String[]{"com.peacock.peacockfiretv", "com.peacocktv.peacockandroid"};
                break;
            case "mxp":
                candidates = new String[]{"com.mxtech.videoplayer.television"};
                break;
            default:
                return null;
        }
        for (String pkg : candidates) {
            if (isInstalled(pm, pkg)) return pkg;
        }
        return null;
    }

    static boolean isInstalled(PackageManager pm, String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            return pm.getApplicationInfo(pkg, 0).enabled;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    static boolean openInNuvio(Context ctx, Hit h) {
        if (h == null || !isInstalled(ctx.getPackageManager(), StreamRadar.NUVIO_PKG)) return false;
        String cid = h.imdbId != null ? h.imdbId : (h.tmdbId != null ? "tmdb:" + h.tmdbId : null);
        if (cid == null) return false;
        try {
            Intent i = new Intent()
                    .setClassName(StreamRadar.NUVIO_PKG, "com.nuvio.tv.MainActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    .putExtra("contentId", cid)
                    .putExtra("contentType", "tv".equals(h.mediaType) ? "series" : "movie")
                    .putExtra("name", h.title);
            if (h.thumbUrl != null) i.putExtra("poster", h.thumbUrl);
            if (h.backdropUrl != null) i.putExtra("backdrop", h.backdropUrl);
            ctx.startActivity(i);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static boolean openInStremio(Context ctx, Hit h) {
        if (h == null || h.imdbId == null || !isInstalled(ctx.getPackageManager(), "com.stremio.one")) return false;
        try {
            String type = "tv".equals(h.mediaType) ? "series" : "movie";
            Intent i = new Intent(Intent.ACTION_VIEW,
                    Uri.parse("stremio:///detail/" + type + "/" + h.imdbId))
                    .setPackage("com.stremio.one")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            ctx.startActivity(i);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static boolean openOffer(Context ctx, String pkg, String url) {
        if (pkg == null) return false;
        PackageManager pm = ctx.getPackageManager();
        if (url != null && !url.isEmpty()) {
            try {
                Intent v = new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                        .setPackage(pkg)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                if (v.resolveActivity(pm) != null) {
                    ctx.startActivity(v);
                    return true;
                }
            } catch (Exception ignored) {}
        }
        return launchApp(ctx, pkg);
    }

    static boolean launchApp(Context ctx, String pkg) {
        if (pkg == null) return false;
        if (AppEntry.LIVE_TV.equals(pkg)) {
            Intent i = new Intent(ctx, LiveTvActivity.class);
            if (!(ctx instanceof android.app.Activity)) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return true;
        }
        PackageManager pm = ctx.getPackageManager();
        Intent i = pm.getLeanbackLaunchIntentForPackage(pkg);
        if (i == null) i = pm.getLaunchIntentForPackage(pkg);
        if (i == null) return false;
        try {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            ctx.startActivity(i);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static boolean launchAppSearch(Context ctx, String pkg, String query) {
        if (pkg == null || query == null) return false;
        PackageManager pm = ctx.getPackageManager();
        String w = Uri.encode(query.trim());
        List<Intent> ways = new ArrayList<>();
        if (RecentStore.isYouTube(pkg)) {
            ways.add(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://www.youtube.com/results?search_query=" + w)).setPackage(pkg));
        } else if (pkg.contains("netflix")) {
            ways.add(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("nflx://www.netflix.com/search?q=" + w)).setPackage(pkg));
            ways.add(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://www.netflix.com/search?q=" + w)).setPackage(pkg));
        } else if ("com.stremio.one".equals(pkg)) {
            ways.add(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("stremio:///search?search=" + w)).setPackage(pkg));
        } else if (Cricket.HOTSTAR.equals(pkg)) {
            SleepService.searchHotstar(query.trim());
            ways.add(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://www.hotstar.com/in/explore")).setPackage(pkg));
        } else if (pkg.contains("amazon")) {
            ways.add(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://app.primevideo.com/search?phrase=" + w)).setPackage(pkg));
        }
        ways.add(new Intent(Intent.ACTION_SEARCH).setPackage(pkg).putExtra(SearchManager.QUERY, query.trim()));
        ways.add(new Intent("android.search.action.GLOBAL_SEARCH").setPackage(pkg).putExtra(SearchManager.QUERY, query.trim()));

        for (Intent i : ways) {
            if (i.resolveActivity(pm) == null) continue;
            try {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                return true;
            } catch (RuntimeException ignored) {}
        }
        return launchApp(ctx, pkg);
    }

    static boolean openYouTubeVideo(Context ctx, String videoId) {
        if (videoId == null || videoId.isEmpty()) return false;
        Intent i = new Intent(Intent.ACTION_VIEW,
                Uri.parse("https://www.youtube.com/watch?v=" + videoId))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        String yt = WatchlistStore.preferredYouTubePackage(ctx);
        if (yt != null) i.setPackage(yt);
        try {
            ctx.startActivity(i);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static boolean openLibraryPick(Context ctx, Trending.Pick p) {
        if (p == null) return false;
        if (p.extra instanceof Cricket.Match) {
            ScorecardActivity.open(ctx, (Cricket.Match) p.extra);
            return true;
        }
        if (p.intentUri != null) {
            try {
                if (p.pkg != null) {
                    int flags = Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                            | (RecentStore.isYouTube(p.pkg)
                            ? Intent.FLAG_ACTIVITY_SINGLE_TOP : Intent.FLAG_ACTIVITY_CLEAR_TASK);
                    Intent link = HomeActivity.cardLink(p.intentUri, p.pkg).addFlags(flags);
                    ctx.startActivity(link);
                    return true;
                } else {
                    Uri u = Uri.parse(p.intentUri);
                    String sc = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
                    if ("https".equals(sc) || "http".equals(sc)) {
                        Intent v = new Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        String yt = WatchlistStore.preferredYouTubePackage(ctx);
                        if (yt != null && (p.intentUri.contains("youtube.com") || p.intentUri.contains("youtu.be"))) {
                            v.setPackage(yt);
                        }
                        ctx.startActivity(v);
                        return true;
                    }
                }
            } catch (Exception e) {
                Log.d(TAG, "Library cardLink failed: " + e.getMessage());
            }
        }
        if (p.pkg != null && launchApp(ctx, p.pkg)) return true;
        if (p.title != null && !p.title.isEmpty()) {
            Intent yt = new Intent(Intent.ACTION_VIEW, Uri.parse(WatchlistStore.youtubeSearchUri(p.title)))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            String ytPkg = WatchlistStore.preferredYouTubePackage(ctx);
            if (ytPkg != null) yt.setPackage(ytPkg);
            try {
                ctx.startActivity(yt);
                return true;
            } catch (Exception ignored) {}
        }
        return false;
    }

    static void saveMediaToWatchlistAsync(Context ctx, Hit h, Runnable onDone) {
        if (h == null) return;
        Context app = ctx.getApplicationContext();
        Handler main = new Handler(Looper.getMainLooper());
        HomeActivity.background.execute(() -> {
            File tmpPoster = null;
            File tmpBackdrop = null;
            try {
                Trending.Pick p = new Trending.Pick();
                p.tab = WatchlistStore.TAB;
                p.title = h.title;
                p.at = System.currentTimeMillis();
                p.meta = h.subtitle;

                if (h.kind == KIND_YOUTUBE && h.videoId != null) {
                    p.kind = "youtube";
                    p.pkg = WatchlistStore.preferredYouTubePackage(app);
                    p.service = "YouTube";
                    p.intentUri = "https://www.youtube.com/watch?v=" + h.videoId;
                } else {
                    p.kind = "tv".equals(h.mediaType) ? "tv" : "movie";
                    p.id = h.tmdbId != null && h.tmdbId.matches("\\d+")
                            ? Integer.parseInt(h.tmdbId)
                            : (h.title + "\n" + p.kind).hashCode() & 0x7fffffff;
                    PackageManager pm = app.getPackageManager();
                    String cid = h.imdbId != null ? h.imdbId : (h.tmdbId != null ? "tmdb:" + h.tmdbId : null);
                    if (isInstalled(pm, StreamRadar.NUVIO_PKG) && cid != null) {
                        p.pkg = StreamRadar.NUVIO_PKG;
                        p.service = "Nuvio";
                        Intent nuvio = new Intent()
                                .setClassName(StreamRadar.NUVIO_PKG, "com.nuvio.tv.MainActivity")
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                                .putExtra("contentId", cid)
                                .putExtra("contentType", "tv".equals(h.mediaType) ? "series" : "movie")
                                .putExtra("name", h.title);
                        if (h.backdropUrl != null) nuvio.putExtra("backdrop", h.backdropUrl);
                        if (h.thumbUrl != null) nuvio.putExtra("poster", h.thumbUrl);
                        p.intentUri = nuvio.toUri(Intent.URI_INTENT_SCHEME);
                    } else if (isInstalled(pm, "com.stremio.one") && h.imdbId != null) {
                        p.pkg = "com.stremio.one";
                        p.service = "Stremio";
                        String type = "tv".equals(h.mediaType) ? "series" : "movie";
                        p.intentUri = new Intent(Intent.ACTION_VIEW,
                                Uri.parse("stremio:///detail/" + type + "/" + h.imdbId))
                                .setPackage("com.stremio.one")
                                .toUri(Intent.URI_INTENT_SCHEME);
                    } else {
                        String linkedPkg = null, linkedUrl = null, linkedName = null;
                        for (Map.Entry<String, String> e : h.offers.entrySet()) {
                            String pkg = offerPackage(app, e.getKey());
                            if (pkg != null) {
                                linkedPkg = pkg;
                                linkedUrl = e.getValue();
                                linkedName = h.offerNames.get(e.getKey());
                                break;
                            }
                        }
                        if (linkedPkg != null) {
                            p.pkg = linkedPkg;
                            p.service = linkedName != null ? linkedName : Channels.label(app, linkedPkg);
                            p.intentUri = new Intent(Intent.ACTION_VIEW, Uri.parse(linkedUrl))
                                    .setPackage(linkedPkg)
                                    .toUri(Intent.URI_INTENT_SCHEME);
                        } else {
                            p.kind = "note";
                        }
                    }
                }

                long ts = System.currentTimeMillis();
                if (h.thumbUrl != null) {
                    byte[] raw = httpBytes(h.thumbUrl, 4000, 6000, 1024 * 1024);
                    if (raw != null && raw.length > 0) {
                        File f = new File(app.getCacheDir(), "wl_tmp_p_" + ts + ".jpg");
                        try (FileOutputStream os = new FileOutputStream(f)) { os.write(raw); }
                        if (h.kind == KIND_YOUTUBE) {
                            tmpBackdrop = f;
                            p.image = f;
                        } else {
                            tmpPoster = f;
                            p.poster = f;
                        }
                    }
                }
                if (h.backdropUrl != null) {
                    byte[] raw = httpBytes(h.backdropUrl, 4000, 6000, 1536 * 1024);
                    if (raw != null && raw.length > 0) {
                        File f = new File(app.getCacheDir(), "wl_tmp_w_" + ts + ".jpg");
                        try (FileOutputStream os = new FileOutputStream(f)) { os.write(raw); }
                        tmpBackdrop = f;
                        p.image = f;
                    }
                }
                WatchlistStore.add(app, p);
                HomeActivity.notifyWatchlistChanged();
            } catch (Exception e) {
                Log.w(TAG, "saveMediaToWatchlist failed: " + e.getMessage());
            } finally {
                // Delete temp files strictly after WatchlistStore.copyAsync() finishes on HomeActivity.background.
                final File d1 = tmpPoster, d2 = tmpBackdrop;
                if (d1 != null || d2 != null) {
                    HomeActivity.background.execute(() -> {
                        if (d1 != null) d1.delete();
                        if (d2 != null) d2.delete();
                    });
                }
                if (onDone != null) main.post(onDone);
            }
        });
    }

    // ---------------------------------------------------------------- I/O helpers

    private static final Map<String, String> MOZILLA_UA =
            Collections.singletonMap("User-Agent", "Mozilla/5.0");

    static byte[] httpBytes(String url, int connectMs, int readMs, int maxBytes) throws Exception {
        try {
            return Http.getBytes(url, connectMs, readMs, MOZILLA_UA, maxBytes);
        } catch (IOException e) {
            return null;
        }
    }

    private static String httpGet(String url, int connectMs, int readMs, int maxBytes) throws Exception {
        return Http.get(url, connectMs, readMs, null, maxBytes);
    }

    private static String readStream(InputStream in, int maxBytes) throws IOException {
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
            try { in.close(); } catch (Exception ignored) {}
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String readFile(File f, int maxBytes) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return readStream(in, maxBytes);
        }
    }

    private static void writeAtomicFile(File target, String content) {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        File tmp = new File(parent,
                target.getName() + "." + Thread.currentThread().getId() + "." + System.nanoTime() + ".tmp");
        try {
            try (FileOutputStream o = new FileOutputStream(tmp)) {
                o.write(content.getBytes(StandardCharsets.UTF_8));
                o.flush();
            }
            if (!tmp.renameTo(target)) {
                target.delete();
                if (!tmp.renameTo(target)) tmp.delete();
            }
        } catch (Exception e) {
            tmp.delete();
        }
    }
}
