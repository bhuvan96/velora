package com.bhuvan.velora;

import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.tv.TvContract;
import android.net.Uri;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Android TV's "Watch Next" list: what apps like Netflix and Prime Video say you're in the middle of, with a link
 * that opens the right title or episode. Readable with the TV listings permissions on this TV. Only "continue" and
 * "next episode" entries are used; "new season" and watchlist entries are promotions, not things you watched.
 * Blocking (database + artwork downloads): call it off the main thread.
 * Episodes you haven't started (the "next episode" entries) don't show the app's still from them, which can give the
 * story away (Velora settings → Hide spoilers): the app's poster when it's landscape, else the still blurred, with
 * a portrait poster on the small cards. An idea from harrydbarnes (discussion #14).
 */
final class WatchNext {
    private static final String TAG = "GlassWatchNext";
    /** Enough per app to fill several waves of 3 without one app starving others. */
    private static final int PER_APP_MAX = 12;
    /** Past this far in, a title is done: apps don't always take it off their list. */
    private static final float FINISHED = 0.97f;
    /** Cards taken from one app's "Continue Watching" row. */
    private static final int MAX_ROW = 8;

    private WatchNext() { }

    static Set<String> managedApps(Context c) {
        return c.getSharedPreferences("home", Context.MODE_PRIVATE)
                .getStringSet("watchnext_pkgs", java.util.Collections.emptySet());
    }

    static List<Trending.Pick> load(Context c) {
        List<Trending.Pick> out = new ArrayList<>();
        File dir = new File(c.getExternalFilesDir(null), "recent/watchnext");
        boolean hideSpoilers = hideSpoilers(c);
        Set<String> keep = new HashSet<>();
        Set<String> managed = new HashSet<>(managedApps(c));
        Map<String, Integer> perApp = new HashMap<>();
        Map<String, Boolean> hasApp = new HashMap<>();
        PackageManager pm = c.getPackageManager();
        String[] cols = {
                TvContract.WatchNextPrograms.COLUMN_PACKAGE_NAME, TvContract.WatchNextPrograms.COLUMN_TITLE,
                TvContract.WatchNextPrograms.COLUMN_EPISODE_TITLE, TvContract.WatchNextPrograms.COLUMN_SEASON_DISPLAY_NUMBER,
                TvContract.WatchNextPrograms.COLUMN_EPISODE_DISPLAY_NUMBER, TvContract.WatchNextPrograms.COLUMN_WATCH_NEXT_TYPE,
                TvContract.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS,
                TvContract.WatchNextPrograms.COLUMN_LAST_PLAYBACK_POSITION_MILLIS,
                TvContract.WatchNextPrograms.COLUMN_THUMBNAIL_URI, TvContract.WatchNextPrograms.COLUMN_POSTER_ART_URI,
                TvContract.WatchNextPrograms.COLUMN_INTENT_URI, TvContract.WatchNextPrograms.COLUMN_BROWSABLE,
                TvContract.WatchNextPrograms.COLUMN_DURATION_MILLIS,
        };
        try (Cursor cur = c.getContentResolver().query(TvContract.WatchNextPrograms.CONTENT_URI, cols, null, null,
                TvContract.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS + " DESC")) {
            if (cur != null) {
                Log.i(TAG, cur.getCount() + " rows");
                List<String> thumbUrls = new ArrayList<>();
                List<String> posterUrls = new ArrayList<>();
                while (cur.moveToNext()) {
                    String pkg = cur.getString(0);
                    int type = cur.isNull(5) ? -1 : cur.getInt(5);
                    boolean browsable = cur.isNull(11) || cur.getInt(11) != 0;
                    if (type != TvContract.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE
                            && type != TvContract.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT) continue;
                    if (!browsable || pkg == null) continue;
                    String t = str(cur, 8), post = str(cur, 9);
                    if (t.startsWith("http://") || t.startsWith("https://")) thumbUrls.add(t);
                    if (post.startsWith("http://") || post.startsWith("https://")) posterUrls.add(post);
                }
                prefetchArtwork(c, dir, thumbUrls, 1280);
                prefetchArtwork(c, dir, posterUrls, 640);
                cur.moveToPosition(-1);
                while (cur.moveToNext()) {
                    String pkg = cur.getString(0);
                    int type = cur.isNull(5) ? -1 : cur.getInt(5);
                    boolean browsable = cur.isNull(11) || cur.getInt(11) != 0;
                    if (type != TvContract.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE
                            && type != TvContract.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT) continue;
                    if (!browsable || pkg == null) continue;
                    Boolean launchable = hasApp.get(pkg);
                    if (launchable == null) {
                        launchable = pm.getLeanbackLaunchIntentForPackage(pkg) != null;
                        hasApp.put(pkg, launchable);
                    }
                    if (!launchable) continue;
                    managed.add(pkg);
                    long position = cur.isNull(7) ? 0 : cur.getLong(7), duration = cur.isNull(12) ? 0 : cur.getLong(12);
                    if (duration >= 15_000 && duration < WatchService.MIN_DURATION_MS) continue;
                    if (duration > 0 && position >= duration * FINISHED) continue;
                    int count = perApp.getOrDefault(pkg, 0);
                    if (count >= PER_APP_MAX) continue;
                    perApp.put(pkg, count + 1);

                    String title = str(cur, 1), episode = str(cur, 2), season = str(cur, 3), number = str(cur, 4);
                    // The line under the card: "Season 2 · Episode 1 · Prime Video" (or the episode's name).
                    StringBuilder m = new StringBuilder();
                    if (!season.isEmpty()) m.append("Season ").append(season);
                    if (!number.isEmpty()) m.append(m.length() > 0 ? " · " : "").append("Episode ").append(number);
                    if (m.length() == 0 && !episode.isEmpty() && !episode.equals(title)) m.append(episode);
                    String t = title;

                    Trending.Pick p = new Trending.Pick();
                    p.id = (pkg + "\n" + t + "\n" + m).hashCode();
                    p.kind = "watchnext";
                    p.tab = RecentStore.TAB;
                    p.pkg = pkg;
                    p.title = t;
                    p.service = label(c, pkg);
                    p.meta = (m.length() > 0 ? m + " · " : "") + p.service;
                    if (position > 0 && duration > 0) p.progress = Math.min(1f, position / (float) duration);
                    p.posMs = position;
                    p.durMs = duration;
                    p.meta = RecentStore.withTimeLeft(p.meta, position, duration);
                    p.at = cur.isNull(6) ? 0 : cur.getLong(6);
                    p.intentUri = str(cur, 10).isEmpty() ? null : str(cur, 10);
                    resolveArtwork(c, dir, keep, p, str(cur, 8), str(cur, 9), hideSpoilers, type);
                    out.add(p);
                }
            }
        } catch (SecurityException e) {
            Log.w(TAG, "No permission to read Watch Next: " + e.getMessage());
        } catch (Exception e) {
            Log.w(TAG, "Could not read Watch Next: " + e);
        }
        addContinueRows(c, out, dir, keep, managed);
        if (!managed.equals(managedApps(c))) {
            c.getSharedPreferences("home", Context.MODE_PRIVATE).edit().putStringSet("watchnext_pkgs", managed).apply();
        }
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) if (!keep.contains(f.getName())) f.delete();
        Log.i(TAG, out.size() + " to show");
        return out;
    }

    /**
     * Adds the cards apps mark "continue watching" on their rows that aren't on Watch Next, which Netflix can leave
     * unchanged. These rarely say when you watched, so the time is when the first one last changed (title or episode);
     * until it first does, new cards sit at the end of Continue, since a first look says nothing about when.
     */
    private static void addContinueRows(Context c, List<Trending.Pick> out, File dir, Set<String> keep, Set<String> managed) {
        android.content.SharedPreferences seen = c.getSharedPreferences("continue_rows", Context.MODE_PRIVATE);
        android.content.SharedPreferences homePrefs = c.getSharedPreferences("home", Context.MODE_PRIVATE);
        java.util.Map<String, Trending.Pick> known = new java.util.HashMap<>();
        for (Trending.Pick p : out) known.put(p.pkg + "\n" + p.title, p);
        for (Channels.Channel ch : Channels.continueRows(c, dir, keep, 1280)) {
            if (ch.items.isEmpty()) continue;
            managed.add(ch.pkg);
            String top = ch.items.get(0).title.trim(), before = seen.getString(ch.key, null);
            if (before != null) before = before.split("\n")[0].trim();
            long changed = seen.getLong(ch.key + "@", 0);
            long lastPlayed = Math.max(homePrefs.getLong("played_" + ch.pkg, 0L), RecentStore.lastPlayed(c, ch.pkg));
            // Cap any synthetic preview-row timestamp by when the app was actually played/used so background channel
            // refreshes or app updates never jump Stremio/Nuvio ahead of more recently watched apps like TizenTube.
            if (lastPlayed > 0 && changed > lastPlayed) {
                changed = lastPlayed;
                seen.edit().putString(ch.key, top).putLong(ch.key + "@", changed).putLong(ch.key + "\n" + top, changed).apply();
            } else if (!top.equals(before)) {
                changed = before == null ? lastPlayed : (lastPlayed > 0 ? lastPlayed : System.currentTimeMillis());
                seen.edit().putString(ch.key, top).putLong(ch.key + "@", changed).putLong(ch.key + "\n" + top, changed).apply();
            } else if (changed > 0 && !seen.contains(ch.key + "\n" + top)) {
                seen.edit().putLong(ch.key + "\n" + top, changed).apply();
            }
            Log.i(TAG, "row " + ch.key + ": " + ch.items.size() + " items, changed " + changed);
            String service = label(c, ch.pkg);
            int added = 0;
            for (int i = 0; i < ch.items.size() && added < MAX_ROW; i++) {
                Trending.Pick p = ch.items.get(i);
                if (p.progress >= FINISHED) continue;
                long savedAt = seen.getLong(ch.key + "\n" + p.title.trim(), 0L);
                long at = p.at > 0 ? p.at : savedAt > 0 ? savedAt : (i == 0 && changed > 0 ? changed : 0);
                Trending.Pick same = known.get(ch.pkg + "\n" + p.title);
                if (same != null) {   // Watch Next's card already has its real engagement timestamp; only update if the row gave a real newer p.at
                    if (i == 0 && p.at > same.at) same.at = p.at;
                    continue;
                }
                p.kind = "watchnext";
                p.tab = RecentStore.TAB;
                p.service = service;
                p.at = at;
                p.id = (ch.pkg + "\n" + p.title + "\n" + p.meta).hashCode();
                String about = p.meta.replaceFirst("(?i)^continue watching\\s*", "");
                p.meta = RecentStore.withTimeLeft((about.isEmpty() ? "" : about + " · ") + service, p.posMs, p.durMs);
                if (p.poster == null && p.image != null && !landscape(p.image)) {
                    p.poster = p.image;
                    p.image = blurred(p.image);
                    if (p.image != null) keep.add(p.image.getName());
                }
                out.add(p);
                added++;
            }
        }
    }

    /** Velora settings → Hide spoilers (off unless you turn it on: the app's own stills are what people expect). */
    static boolean hideSpoilers(Context c) {
        return c.getSharedPreferences("home", Context.MODE_PRIVATE).getBoolean("hide_spoilers", false);
    }

    private static final android.util.LruCache<String, Boolean> landscapeCache = new android.util.LruCache<>(256);

    static boolean landscape(File f) {
        if (f == null || !f.isFile()) return false;
        String key = f.getPath() + "@" + f.length();
        Boolean hit = landscapeCache.get(key);
        if (hit != null) return hit;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getPath(), o);
        boolean res = o.outWidth > 0 && o.outWidth > o.outHeight;
        if (o.outWidth > 0) landscapeCache.put(key, res);
        return res;
    }

    /**
     * Resolves and caches both landscape backdrop (for the large 440dp hero card) and portrait poster
     * (for the small 134dp cards in the row), matching the dual-thumbnail behavior of New Releases.
     */
    static void resolveArtwork(Context c, File dir, Set<String> keep, Trending.Pick p,
                               String thumb, String posterArt, boolean hideSpoilers, int type) {
        resolveArtwork(c, dir, keep, p, thumb, posterArt, hideSpoilers, type, 1280, 640);
    }

    static void resolveArtwork(Context c, File dir, Set<String> keep, Trending.Pick p,
                               String thumb, String posterArt, boolean hideSpoilers, int type, int thumbW, int posterW) {
        String t = thumb == null ? "" : thumb.trim();
        String post = posterArt == null ? "" : posterArt.trim();
        File fThumb = !t.isEmpty() ? cached(c, dir, t, thumbW) : null;
        File fPoster = (!post.isEmpty() && !post.equals(t)) ? cached(c, dir, post, posterW) : null;

        if (hideSpoilers && type == TvContract.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT) {
            if (fPoster != null && landscape(fPoster)) {
                p.image = fPoster;
            } else {
                File still = fThumb != null ? fThumb : fPoster;
                p.image = still == null ? null : blurred(still);
                if (still != null) keep.add(still.getName());
                if (fPoster != null) p.poster = fPoster;
            }
        } else if (fThumb != null && fPoster != null) {
            boolean thumbL = landscape(fThumb);
            boolean posterL = landscape(fPoster);
            if (thumbL && !posterL) {
                p.image = fThumb;
                p.poster = fPoster;
            } else if (!thumbL && posterL) {
                p.image = fPoster;
                p.poster = fThumb;
            } else if (thumbL && posterL) {
                p.image = fThumb;
                p.poster = null;
            } else {
                File postFile = fPoster != null ? fPoster : fThumb;
                p.poster = postFile;
                p.image = blurred(postFile);
                if (p.image != null) keep.add(p.image.getName());
            }
        } else {
            File single = fThumb != null ? fThumb : fPoster;
            if (single != null) {
                if (landscape(single)) {
                    p.image = single;
                    p.poster = null;
                } else {
                    p.poster = single;
                    p.image = blurred(single);
                    if (p.image != null) keep.add(p.image.getName());
                }
            }
        }
        if (fThumb != null) keep.add(fThumb.getName());
        if (fPoster != null) keep.add(fPoster.getName());
        if (p.image != null) keep.add(p.image.getName());
        if (p.poster != null) keep.add(p.poster.getName());
    }

    /** A soft blur of the picture (shrunk to 32 px wide and grown back in steps), saved next to it once. */
    static File blurred(File src) {
        if (src == null || !src.isFile()) return null;
        File out = new File(src.getParentFile(), src.getName().replaceAll("\\.(jpg|png)$", "") + "_blur.jpg");
        if (out.isFile()) return out;
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = 8;
            o.inPreferredConfig = Bitmap.Config.RGB_565;
            Bitmap b = BitmapFactory.decodeFile(src.getPath(), o);
            if (b == null) return null;
            int w = 32, h = 18;
            Bitmap big = Bitmap.createScaledBitmap(b, w, h, true);
            if (big != b) b.recycle();
            for (int k = 2; w * k <= 640; k *= 2) {
                Bitmap next = Bitmap.createScaledBitmap(big, w * k, h * k, true);  // doubling: no blocks
                if (next != big) big.recycle();
                big = next;
            }
            File tmp = new File(out.getPath() + ".part");
            try (OutputStream os = new FileOutputStream(tmp)) {
                big.compress(Bitmap.CompressFormat.JPEG, 85, os);
            } finally {
                big.recycle();
            }
            if (tmp.renameTo(out)) return out;
            out.delete();
            if (tmp.renameTo(out)) return out;
            tmp.delete();
            return null;
        } catch (Exception | OutOfMemoryError e) {
            Log.w(TAG, "Blur failed: " + e.getClass().getSimpleName());
            return null;
        }
    }

    private static String str(Cursor c, int i) {
        String s = c.isNull(i) ? null : c.getString(i);
        return s == null ? "" : s.trim();
    }

    private static String label(Context c, String pkg) {
        return Channels.label(c, pkg);
    }

    /** Up to 1280 px: these fill the large card (about 1040 px on screen). */
    private static File cached(Context c, File dir, String uri) { return cached(c, dir, uri, 1280); }

    private static final java.util.Map<String, Long> failedArt = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<String, String> IDENTITY_HEADERS =
            java.util.Collections.singletonMap("Accept-Encoding", "identity");
    private static final long FAILED_ART_TTL_MS = 900_000L;
    private static final int ART_MAX_BYTES = 10 * 1024 * 1024;

    private static String hash16(String s) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            char[] out = new char[16];
            final char[] hex = "0123456789abcdef".toCharArray();
            for (int i = 0; i < 8; i++) {
                int v = d[i] & 0xFF;
                out[i * 2] = hex[v >>> 4];
                out[i * 2 + 1] = hex[v & 0x0F];
            }
            return new String(out);
        } catch (java.security.NoSuchAlgorithmException e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    private static void pruneFailedArt(long now) {
        if (failedArt.size() <= 128) return;
        java.util.Iterator<java.util.Map.Entry<String, Long>> it = failedArt.entrySet().iterator();
        while (it.hasNext()) {
            Long at = it.next().getValue();
            if (at == null || now - at >= FAILED_ART_TTL_MS) it.remove();
        }
    }

    static void prefetchArtwork(Context c, File dir, List<String> uris, int width) {
        if (uris == null || uris.size() <= 1) return;
        long now = System.currentTimeMillis();
        pruneFailedArt(now);
        Set<String> seen = new HashSet<>();
        List<String> todo = new ArrayList<>();
        for (String raw : uris) {
            if (raw == null) continue;
            String u = raw.trim();
            if (!(u.startsWith("http://") || u.startsWith("https://")) || !seen.add(u)) continue;
            String base = hash16(u) + "_" + width;
            if (new File(dir, base + ".jpg").isFile() || new File(dir, base + ".png").isFile()) continue;
            Long failedAt = failedArt.get(u);
            if (failedAt != null && now - failedAt < FAILED_ART_TTL_MS) continue;
            todo.add(u);
        }
        if (todo.size() <= 1) return;
        int workers = Math.min(3, todo.size());
        java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(workers);
        for (int w = 0; w < workers; w++) {
            Work.io().execute(() -> {
                try {
                    for (int i; (i = next.getAndIncrement()) < todo.size(); ) {
                        cached(c, dir, todo.get(i), width);
                    }
                } finally {
                    latch.countDown();
                }
            });
        }
        try {
            latch.await(25, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * The artwork as a small JPEG on disk (at most `width` px wide), downloaded once per address; a PNG instead when it
     * has transparency (team logos), which JPEG would fill with black. Also used for channels and match cards.
     */
    static File cached(Context c, File dir, String uri, int width) {
        String base = hash16(uri) + "_" + width;
        File f = new File(dir, base + ".jpg"), png = new File(dir, base + ".png");
        if (f.isFile()) return f;
        if (png.isFile()) return png;
        long now = System.currentTimeMillis();
        pruneFailedArt(now);
        Long failedAt = failedArt.get(uri);
        if (failedAt != null && now - failedAt < FAILED_ART_TTL_MS) return null;
        if (!dir.isDirectory() && !dir.mkdirs()) return null;
        File dl = new File(dir, base + "." + Thread.currentThread().getId() + "." + System.nanoTime() + ".dl");
        try {
            if (uri.startsWith("http://") || uri.startsWith("https://")) {
                Http.downloadToFile(uri, dl, 15_000, 20_000, IDENTITY_HEADERS, ART_MAX_BYTES);
            } else {
                try (InputStream in = c.getContentResolver().openInputStream(Uri.parse(uri))) {
                    if (in == null) return null;
                    try (OutputStream dlOut = new FileOutputStream(dl)) {
                        byte[] buf = new byte[16384];
                        int total = 0;
                        for (int n; (n = in.read(buf)) != -1; ) {
                            total += n;
                            if (total > ART_MAX_BYTES) return null;
                            dlOut.write(buf, 0, n);
                        }
                    }
                }
            }
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(dl.getPath(), o);
            o.inSampleSize = 1;
            while (o.outWidth / (o.inSampleSize * 2) >= width) o.inSampleSize *= 2;
            o.inJustDecodeBounds = false;
            if (width >= 400) o.inPreferredConfig = Bitmap.Config.RGB_565;
            Bitmap b = BitmapFactory.decodeFile(dl.getPath(), o);
            if (b == null) return null;
            if (b.getWidth() > width) {
                Bitmap scaled = Bitmap.createScaledBitmap(b, width, Math.max(1, b.getHeight() * width / b.getWidth()), true);
                if (scaled != b) b.recycle();
                b = scaled;
            }
            boolean alpha = b.hasAlpha();
            File done = alpha ? png : f;
            File tmp = new File(dir, done.getName() + "." + Thread.currentThread().getId() + "." + System.nanoTime() + ".part");
            try (OutputStream out = new FileOutputStream(tmp)) {
                b.compress(alpha ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG, 85, out);
            } finally {
                b.recycle();
            }
            if (tmp.renameTo(done)) return done;
            done.delete();
            if (tmp.renameTo(done)) return done;
            tmp.delete();
            return null;
        } catch (Exception e) {
            failedArt.put(uri, System.currentTimeMillis());
            Log.w(TAG, "Artwork failed: " + e.getClass().getSimpleName());
            return null;
        } finally {
            dl.delete();
        }
    }
}
