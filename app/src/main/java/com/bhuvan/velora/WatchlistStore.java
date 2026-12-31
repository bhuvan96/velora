package com.bhuvan.velora;

import android.content.Context;
import android.content.pm.PackageManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Local "Watchlist" store: saves movies, series, channel items, and phone-sent links in
 * files/watchlist/list.json with copies of their artwork so rotating Trending/WatchNext caches
 * never leave blank cards. Exported and restored alongside settings in Backup.java.
 */
final class WatchlistStore {
    private static final String TAG = "GlassWatchlist";
    static final String TAB = "watchlist";
    private static final int MAX_ITEMS = 60;
    private static final String[] YOUTUBE_PKGS = {
            "io.gh.reisxd.tizentube.cobalt",
            "com.google.android.youtube.tv",
            "com.amazon.firetv.youtube",
            "com.liskovsoft.smarttubetv",
            "com.liskovsoft.smarttubetv.beta",
            "com.google.android.youtube"
    };
    private static final Pattern YT_ID = Pattern.compile(
            "(?:youtube\\.com/(?:watch\\?(?:.*&)?v=|shorts/|embed/|live/)|youtu\\.be/)([A-Za-z0-9_-]{11})");

    private static List<Item> cached;
    private static volatile Runnable onChange;
    private static volatile int changeVersion;

    private WatchlistStore() {}

    static void setOnChange(Runnable r) { onChange = r; }
    static int version() { return changeVersion; }

    private static void notifyChanged() {
        changeVersion++;
        Runnable cb = onChange;
        if (cb != null) cb.run();
    }

    private static final class Item {
        String key;
        int id;
        String kind = "";
        String title = "";
        String pkg;
        String service = "";
        String meta = "";
        String intentUri;
        String extraStr;
        String imageFile;
        String posterFile;
        long addedAt;
    }

    private static File dir(Context c) {
        File d = new File(c.getFilesDir(), "watchlist");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static File jsonFile(Context c) {
        return new File(dir(c), "list.json");
    }

    /** Stable deduplication key across Trending, Continue Watching, Channels, and phone links. */
    static String keyOf(Trending.Pick p) {
        if (p == null) return "";
        if (p.id > 0 && p.kind != null && !p.kind.isEmpty()) {
            return p.kind + ":" + p.id;
        }
        String pkg = p.pkg == null ? "" : p.pkg;
        String t = clean(p.title);
        return pkg + ":" + t;
    }

    private static String clean(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= 'A' && ch <= 'Z') b.append((char) (ch + 32));
            else if ((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')) b.append(ch);
        }
        return b.toString();
    }

    private static String safeName(String key) {
        StringBuilder b = new StringBuilder(key.length());
        for (int i = 0; i < key.length(); i++) {
            char ch = key.charAt(i);
            b.append((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9') || ch == '-' ? ch : '_');
        }
        if (b.length() > 80) b.setLength(80);
        return b.toString();
    }

    static synchronized boolean contains(Context c, Trending.Pick p) {
        if (p == null) return false;
        String k = keyOf(p);
        for (Item it : ensureLoaded(c)) {
            if (k.equals(it.key)) return true;
        }
        return false;
    }

    static synchronized int count(Context c) {
        return ensureLoaded(c).size();
    }

    static synchronized List<Trending.Pick> load(Context c) {
        List<Item> list = ensureLoaded(c);
        File d = dir(c);
        List<Trending.Pick> out = new ArrayList<>(list.size());
        for (Item it : list) {
            Trending.Pick p = new Trending.Pick();
            p.id = it.id;
            p.kind = it.kind;
            p.title = it.title;
            p.pkg = it.pkg;
            p.service = it.service;
            p.tab = TAB;
            p.meta = it.meta != null ? it.meta : "";
            p.intentUri = it.intentUri;
            p.at = it.addedAt;
            p.extra = it.extraStr;
            if (it.imageFile != null) {
                File f = new File(d, it.imageFile);
                if (f.isFile()) p.image = f;
            }
            if (it.posterFile != null) {
                File f = new File(d, it.posterFile);
                if (f.isFile()) p.poster = f;
            }
            out.add(p);
        }
        return out;
    }

    static synchronized boolean add(Context c, Trending.Pick p) {
        if (p == null || p.title == null || p.title.trim().isEmpty()) return false;
        Context app = c.getApplicationContext();
        List<Item> list = ensureLoaded(app);
        String k = keyOf(p);
        for (Iterator<Item> it = list.iterator(); it.hasNext(); ) {
            Item existing = it.next();
            if (k.equals(existing.key)) {
                it.remove();
            }
        }
        Item item = new Item();
        item.key = k;
        item.id = p.id;
        item.kind = p.kind != null ? p.kind : "";
        item.title = p.title.trim();
        item.pkg = p.pkg;
        item.service = p.service != null ? p.service : "";
        String cleanMeta = RecentStore.stripTimeLeft(p.meta);
        item.meta = cleanMeta != null && !cleanMeta.isEmpty() ? cleanMeta
                : (!item.service.isEmpty() ? item.service : Channels.label(app, p.pkg));
        item.intentUri = p.intentUri;
        item.extraStr = p.extra instanceof String ? (String) p.extra : null;
        item.addedAt = System.currentTimeMillis();
        String base = safeName(k);
        File d = dir(app);
        if (p.image != null && p.image.isFile()) {
            String fname = base + "_w.jpg";
            item.imageFile = fname;
            copyAsync(p.image, new File(d, fname));
        }
        if (p.poster != null && p.poster.isFile()) {
            String fname = base + "_p.jpg";
            item.posterFile = fname;
            copyAsync(p.poster, new File(d, fname));
        }
        list.add(0, item);
        while (list.size() > MAX_ITEMS) {
            Item dropped = list.remove(list.size() - 1);
            deleteArt(app, dropped);
        }
        persist(app, list);
        notifyChanged();
        return true;
    }

    /** Saves a title or YouTube URL sent from the phone browser to Watchlist. */
    static synchronized Trending.Pick addFromPhone(Context c, String title, String linkOrEmpty) {
        Context app = c.getApplicationContext();
        String t = title == null ? "" : title.trim();
        String link = linkOrEmpty == null ? "" : linkOrEmpty.trim();
        String ytId = extractYoutubeId(link);
        if (t.isEmpty() && ytId != null) t = "YouTube Video (" + ytId + ")";
        if (t.isEmpty() && !link.isEmpty()) t = link;
        if (t.isEmpty()) return null;

        Trending.Pick p = new Trending.Pick();
        p.tab = TAB;
        p.title = t;
        p.at = System.currentTimeMillis();
        if (ytId != null) {
            p.kind = "youtube";
            p.pkg = firstInstalledYouTube(app);
            p.intentUri = "https://www.youtube.com/watch?v=" + ytId;
            p.service = "YouTube";
            p.meta = "Saved from phone · YouTube";
        } else if (!link.isEmpty()) {
            p.kind = "link";
            p.intentUri = link;
            p.meta = "Saved from phone";
        } else {
            p.kind = "note";
            p.meta = "Watchlist · OK to search or open in an app";
        }
        add(app, p);
        if (ytId != null) {
            String key = keyOf(p);
            String fname = safeName(key) + "_w.jpg";
            File dest = new File(dir(app), fname);
            downloadYoutubeThumbAsync(app, ytId, key, dest, fname);
        }
        return p;
    }

    static synchronized boolean remove(Context c, Trending.Pick p) {
        if (p == null) return false;
        Context app = c.getApplicationContext();
        List<Item> list = ensureLoaded(app);
        String k = keyOf(p);
        boolean removed = false;
        for (Iterator<Item> it = list.iterator(); it.hasNext(); ) {
            Item existing = it.next();
            if (k.equals(existing.key)) {
                deleteArt(app, existing);
                it.remove();
                removed = true;
            }
        }
        if (removed) {
            persist(app, list);
            notifyChanged();
        }
        return removed;
    }

    /** Removes a finished movie or YouTube video (93%+ watched) from Watchlist automatically. */
    static synchronized boolean removeCompleted(Context c, String pkg, String title, String videoId) {
        String cleanTitle = clean(title);
        String vid = videoId != null && !videoId.isEmpty() ? videoId : null;
        if (cleanTitle.length() < 3 && vid == null) return false;
        Context app = c.getApplicationContext();
        List<Item> list = ensureLoaded(app);
        boolean removed = false;
        for (Iterator<Item> it = list.iterator(); it.hasNext(); ) {
            Item existing = it.next();
            String itemVid = extractYoutubeId(existing.intentUri);
            boolean vidMatch = vid != null && vid.equals(itemVid);
            boolean series = "tv".equalsIgnoreCase(existing.kind) || "series".equalsIgnoreCase(existing.kind);
            boolean titleMatch = !series && cleanTitle.length() >= 3 && cleanTitle.equals(clean(existing.title));
            if (vidMatch || titleMatch) {
                Log.i(TAG, "Auto-completed from Watchlist (93%+): " + existing.title);
                deleteArt(app, existing);
                it.remove();
                removed = true;
            }
        }
        if (removed) {
            persist(app, list);
            notifyChanged();
        }
        return removed;
    }

    static synchronized String exportJson(Context c) {
        List<Item> list = ensureLoaded(c);
        return toJsonArray(list).toString();
    }

    static synchronized void importJson(Context c, String json) {
        if (json == null || json.trim().isEmpty()) return;
        try {
            JSONArray arr = new JSONArray(json);
            List<Item> next = fromJsonArray(arr);
            cached = next;
            persist(c.getApplicationContext(), next);
            notifyChanged();
        } catch (Exception e) {
            Log.w(TAG, "importJson failed: " + e.getMessage());
        }
    }

    private static List<Item> ensureLoaded(Context c) {
        if (cached != null) return cached;
        File f = jsonFile(c);
        if (!f.isFile()) {
            cached = new ArrayList<>();
            return cached;
        }
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 1 << 20)];
            int n = 0;
            while (n < buf.length) {
                int r = fis.read(buf, n, buf.length - n);
                if (r < 0) break;
                n += r;
            }
            cached = fromJsonArray(new JSONArray(new String(buf, 0, n, StandardCharsets.UTF_8)));
        } catch (Exception e) {
            Log.w(TAG, "load failed: " + e.getMessage());
            cached = new ArrayList<>();
        }
        return cached;
    }

    private static List<Item> fromJsonArray(JSONArray arr) {
        List<Item> list = new ArrayList<>(arr.length());
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < arr.length() && list.size() < MAX_ITEMS; i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String key = o.optString("key", "");
            String title = o.optString("title", "");
            if (key.isEmpty() || title.isEmpty() || !seen.add(key)) continue;
            Item it = new Item();
            it.key = key;
            it.id = o.optInt("id", 0);
            it.kind = o.optString("kind", "");
            it.title = title;
            it.pkg = o.has("pkg") && !o.isNull("pkg") ? o.optString("pkg", null) : null;
            it.service = o.optString("service", "");
            it.meta = o.optString("meta", "");
            it.intentUri = o.has("intentUri") && !o.isNull("intentUri") ? o.optString("intentUri", null) : null;
            it.extraStr = o.has("extraStr") && !o.isNull("extraStr") ? o.optString("extraStr", null) : null;
            it.imageFile = o.has("imageFile") && !o.isNull("imageFile") ? o.optString("imageFile", null) : null;
            it.posterFile = o.has("posterFile") && !o.isNull("posterFile") ? o.optString("posterFile", null) : null;
            it.addedAt = o.optLong("addedAt", 0);
            list.add(it);
        }
        return list;
    }

    private static JSONArray toJsonArray(List<Item> list) {
        JSONArray arr = new JSONArray();
        for (Item it : list) {
            try {
                JSONObject o = new JSONObject();
                o.put("key", it.key);
                o.put("id", it.id);
                o.put("kind", it.kind);
                o.put("title", it.title);
                if (it.pkg != null) o.put("pkg", it.pkg);
                if (it.service != null && !it.service.isEmpty()) o.put("service", it.service);
                if (it.meta != null && !it.meta.isEmpty()) o.put("meta", it.meta);
                if (it.intentUri != null) o.put("intentUri", it.intentUri);
                if (it.extraStr != null) o.put("extraStr", it.extraStr);
                if (it.imageFile != null) o.put("imageFile", it.imageFile);
                if (it.posterFile != null) o.put("posterFile", it.posterFile);
                o.put("addedAt", it.addedAt);
                arr.put(o);
            } catch (Exception ignored) { }
        }
        return arr;
    }

    private static void persist(Context c, List<Item> list) {
        File target = jsonFile(c);
        File tmp = new File(target.getParentFile(),
                target.getName() + "." + Thread.currentThread().getId() + "." + System.nanoTime() + ".tmp");
        try {
            byte[] bytes = toJsonArray(list).toString(1).getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(bytes);
                fos.getFD().sync();
            }
            if (!tmp.renameTo(target)) {
                target.delete();
                if (!tmp.renameTo(target)) tmp.delete();
            }
        } catch (Exception e) {
            tmp.delete();
            Log.w(TAG, "persist failed: " + e.getMessage());
        }
    }

    private static void deleteArt(Context c, Item it) {
        File d = dir(c);
        if (it.imageFile != null) new File(d, it.imageFile).delete();
        if (it.posterFile != null) new File(d, it.posterFile).delete();
    }

    private static void copyAsync(File src, File dst) {
        HomeActivity.background.execute(() -> {
            if (!src.isFile()) return;
            File tmp = new File(dst.getParentFile(),
                    dst.getName() + "." + Thread.currentThread().getId() + "." + System.nanoTime() + ".tmp");
            try {
                try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[8192];
                    int r;
                    while ((r = in.read(buf)) != -1) out.write(buf, 0, r);
                    out.flush();
                }
                if (!tmp.renameTo(dst)) {
                    dst.delete();
                    if (!tmp.renameTo(dst)) tmp.delete();
                }
            } catch (Exception ignored) {
                tmp.delete();
            }
        });
    }

    private static void downloadYoutubeThumbAsync(Context c, String videoId, String itemKey, File dst, String fname) {
        HomeActivity.background.execute(() -> {
            String[] urls = {
                    "https://i.ytimg.com/vi/" + videoId + "/hq720.jpg",
                    "https://i.ytimg.com/vi/" + videoId + "/hqdefault.jpg"
            };
            java.util.Map<String, String> headers = Collections.singletonMap("Accept-Encoding", "identity");
            for (String u : urls) {
                try {
                    Http.downloadToFile(u, dst, 4000, 6000, headers, 2 * 1024 * 1024);
                    synchronized (WatchlistStore.class) {
                        for (Item it : ensureLoaded(c)) {
                            if (itemKey.equals(it.key)) {
                                it.imageFile = fname;
                                persist(c, ensureLoaded(c));
                                break;
                            }
                        }
                    }
                    HomeActivity.notifyWatchlistChanged();
                    return;
                } catch (Exception ignored) { }
            }
        });
    }

    private static String extractYoutubeId(String url) {
        if (url == null || url.isEmpty()) return null;
        Matcher m = YT_ID.matcher(url);
        return m.find() ? m.group(1) : null;
    }

    static String preferredYouTubePackage(Context c) { return firstInstalledYouTube(c); }

    private static String firstInstalledYouTube(Context c) {
        PackageManager pm = c.getPackageManager();
        for (String pkg : YOUTUBE_PKGS) {
            if (pm.getLeanbackLaunchIntentForPackage(pkg) != null || pm.getLaunchIntentForPackage(pkg) != null) {
                return pkg;
            }
        }
        return null;
    }

    static List<String> installedVideoApps(Context c) {
        PackageManager pm = c.getPackageManager();
        String[] known = {
                "com.netflix.ninja", "com.amazon.amazonvideo.livingroom", "in.startv.hotstar",
                "com.stremio.one", "com.nuvio.tv", "io.gh.reisxd.tizentube.cobalt",
                "com.google.android.youtube.tv", "com.amazon.firetv.youtube",
                "com.graymatrix.did", "com.sonyliv", "com.apple.atve.androidtv.appletv"
        };
        List<String> out = new ArrayList<>();
        for (String p : known) {
            if (pm.getLeanbackLaunchIntentForPackage(p) != null || pm.getLaunchIntentForPackage(p) != null) {
                out.add(p);
            }
        }
        return out;
    }

    static String youtubeSearchUri(String title) {
        return "https://www.youtube.com/results?search_query="
                + android.net.Uri.encode(title == null ? "" : title);
    }
}
