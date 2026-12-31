package com.bhuvan.velora;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.Executor;

/**
 * Velora settings → Wallpaper → Bing picture of the day: the photo on Bing's home page, saved as files/bing.jpg and
 * fetched at most once every few hours while the home screen is in front. Off by default: it means asking Bing once a
 * day. Your own wallpaper.jpg wins over it. Bing allows its pictures as wallpaper only; Velora skips a day whose
 * picture isn't. An idea from Plume (MIT).
 */
final class Bing {
    private static final String TAG = "GlassBing";
    static final String FILE = "bing.jpg";
    private static final long STALE_MS = 3 * 60 * 60_000L, RETRY_MS = 30 * 60_000L;
    private final Context c;
    private final SharedPreferences prefs;
    private final Executor background;
    private boolean busy;

    Bing(Context c, Executor background) {
        this.c = c.getApplicationContext();
        this.prefs = c.getSharedPreferences("bing", Context.MODE_PRIVATE);
        this.background = background;
    }

    static File file(Context c) {
        File dir = c.getExternalFilesDir(null);
        return dir == null ? null : new File(dir, FILE);
    }

    /** "Kunětická hora Castle, Bohemia, Czechia (© Marek Saroch/Alamy)", for About. */
    String caption() { return prefs.getString("caption", null); }

    /** Fetches today's picture if the last look was long enough ago; {@code changed} runs on the main thread. */
    /** The network is back: a check that failed while it was down may run again now. */
    void networkBack() {
        if (prefs.getBoolean("failed", false)) prefs.edit().remove("checked").apply();
    }

    void refreshIfStale(Runnable changed) {
        long now = System.currentTimeMillis();
        if (busy || now - prefs.getLong("checked", 0) < (prefs.getBoolean("failed", false) ? RETRY_MS : STALE_MS)) return;
        busy = true;
        background.execute(() -> {
            boolean ok = false, fresh = false;
            try {
                String mkt = Locale.getDefault().toLanguageTag();
                String apiUrl = "https://www.bing.com/HPImageArchive.aspx?format=js&idx=0&n=1&mkt=" + mkt;
                JSONObject img = new JSONObject(Http.getCached(
                        new File(c.getCacheDir(), "http"), "bing_today", apiUrl,
                        10_000, 20_000, null, 256 * 1024).body)
                        .getJSONArray("images").getJSONObject(0);
                String day = img.optString("startdate");
                File f = file(c);
                if (f != null && img.optBoolean("wp", true) && !(day.equals(prefs.getString("day", "")) && f.isFile())) {
                    Http.downloadToFile(
                            "https://www.bing.com" + img.getString("urlbase") + "_1920x1080.jpg",
                            f, 10_000, 20_000,
                            java.util.Collections.singletonMap("Accept-Encoding", "identity"),
                            4 * 1024 * 1024);
                    fresh = f.isFile();
                    if (fresh) prefs.edit().putString("day", day).putString("caption", img.optString("copyright", null)).apply();
                }
                ok = true;
            } catch (Exception e) {
                Log.w(TAG, "Couldn't get Bing's picture: " + e);
            }
            prefs.edit().putLong("checked", System.currentTimeMillis()).putBoolean("failed", !ok).apply();
            final boolean changedNow = fresh;
            MAIN.post(() -> {
                busy = false;
                if (changedNow) changed.run();
            });
        });
    }

    private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());

    /** Turning it off: drop the picture, so the next time on fetches today's. */
    void clear() {
        File f = file(c);
        if (f != null) f.delete();
        prefs.edit().clear().apply();
    }
}
