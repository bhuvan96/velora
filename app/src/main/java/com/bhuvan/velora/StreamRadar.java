package com.bhuvan.velora;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * StreamRadar India (streamradar.bricksgenius.com), a Stremio add-on with open lists: each Indian app's Top 10 films
 * and series, and what's just come out. Trending uses it in India when there's no TMDB key, so picks work right after
 * install. An idea from Swakshan (Discussion #19). Its "streams" are links to the title's page in the app, not videos.
 */
final class StreamRadar {
    private static final String API = "https://streamradar.bricksgenius.com";
    private static final String TELUGU_API = "https://telugu-catalog-bhuvan-d4c6.vercel.app";
    static final String NUVIO_PKG = "com.nuvio.tv";

    /** StreamRadar's name for the app in its list ids, a word of the name in its links, the TV app, and our name. */
    static final String[][] APPS = {
        {"jiohotstar", "hotstar", "in.startv.hotstar", "JioHotstar"},
        {"netflix", "netflix", "com.netflix.ninja", "Netflix"},
        {"prime", "prime", "com.amazon.amazonvideo.livingroom", "Prime Video"},
        {"prime", "prime", "com.amazon.firebat", "Prime Video"},
        {"zee5", "zee5", "com.graymatrix.did", "ZEE5"},
        {"zee5", "zee5", "com.zee5.amazon", "ZEE5"},
        {"sony-liv", "sony", "com.sonyliv", "SonyLIV"},
        {"sony-liv", "sony", "com.onemainstream.sonyliv.android", "SonyLIV"},
        {"apple-tv-plus", "apple", "com.apple.atve.androidtv.appletv", "Apple TV"},
    };

    private StreamRadar() { }

    /** One app's Top 10 films ("movie") or series ("series"); a few more than ten, in StreamRadar's order. */
    static JSONArray top(String app, String type) throws Exception {
        return get("/catalog/" + type + "/streamradar-" + app + "-top10-" + (type.equals("movie") ? "movies" : "shows") + ".json")
                .getJSONArray("metas");
    }

    /** What's just come out on any of the apps, newest first. */
    static JSONArray justIn(String type) throws Exception {
        return get("/catalog/" + type + "/streamradar-justin-" + (type.equals("movie") ? "movies" : "shows") + ".json")
                .getJSONArray("metas");
    }

    /** Indian Latest OTT Movies ("movie") or Series ("series") from the custom Telugu Catalog addon. */
    static JSONArray teluguLatest(String type) throws Exception {
        String id = type.equals("movie") ? "telugu-movies-latest-indian" : "telugu-series-latest-indian";
        return getUrl(TELUGU_API + "/catalog/" + type + "/" + id + ".json").getJSONArray("metas");
    }

    /** The title's links, as {app row of APPS, its page}; null when no app here has it. */
    static String[] where(String type, String id, java.util.function.Predicate<String> installed) throws Exception {
        JSONArray s = get("/stream/" + type + "/" + id + ".json").optJSONArray("streams");
        if (s == null) return null;
        for (int i = 0; i < s.length(); i++) {
            String name = s.getJSONObject(i).optString("name").toLowerCase(Locale.ROOT);
            String url = s.getJSONObject(i).optString("externalUrl");
            for (String[] a : APPS) if (name.contains(a[1]) && installed.test(a[2])) return new String[]{a[0], url};
        }
        return null;
    }

    static String[] app(String id, java.util.function.Predicate<String> installed) {
        for (String[] a : APPS) if (a[0].equals(id) && installed.test(a[2])) return a;
        for (String[] a : APPS) if (a[0].equals(id)) return a;
        return null;
    }

    private static JSONObject get(String path) throws Exception {
        return getUrl(API + path);
    }

    private static JSONObject getUrl(String fullUrl) throws Exception {
        return new JSONObject(Http.getJson(fullUrl, 15_000, 20_000));
    }
}
