package com.bhuvan.velora;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** The "Recently watched" list: newest first, one entry per title, kept in files/recent/. */
final class RecentStore {
    static final String TAB = "recent";
    static final String ACTION_CHANGED = "com.bhuvan.velora.RECENT_CHANGED";
    private static final String TAG = "GlassRecent";
    private static final int MAX = 30, MAX_PER_APP = 9;

    private RecentStore() { }

    private static volatile Runnable onChange;
    private static boolean holdingLock;
    private static volatile android.os.Handler mainHandler;

    private static android.os.Handler mainHandler() {
        android.os.Handler h = mainHandler;
        if (h == null) {
            synchronized (RecentStore.class) {
                h = mainHandler;
                if (h == null) mainHandler = h = new android.os.Handler(android.os.Looper.getMainLooper());
            }
        }
        return h;
    }
    private static final java.util.regex.Pattern TIME_LEFT_SUFFIX =
            java.util.regex.Pattern.compile(" · (\\d+h)?\\s?(\\d+m)? left$");
    private static String cachedRecentRaw;
    private static long cachedRecentStamp = -1;
    private static String cachedPlayedRaw;
    private static long cachedPlayedStamp = -1;

    private interface Locked<T> { T run() throws Exception; }

    static void setOnChange(Runnable r) { onChange = r; }

    private static void notifyChanged(Context c) {
        Runnable r = onChange;
        if (r != null) mainHandler().post(r);
    }

    private static File dir(Context c) { return new File(c.getExternalFilesDir(null), "recent"); }

    private static <T> T withLock(Context c, T fallback, Locked<T> fn) {
        synchronized (RecentStore.class) {
            if (holdingLock) {
                try { return fn.run(); } catch (Exception e) { Log.w(TAG, "Nested IO failed: " + e); return fallback; }
            }
            File d = dir(c);
            if (!d.isDirectory() && !d.mkdirs()) return fallback;
            holdingLock = true;
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(new File(d, "recent.lock"), "rw");
                 java.nio.channels.FileLock ignored = raf.getChannel().lock()) {
                return fn.run();
            } catch (Exception e) {
                Log.w(TAG, "Lock/IO failed: " + e);
                return fallback;
            } finally {
                holdingLock = false;
            }
        }
    }

    static boolean isYouTube(String pkg) {
        return "com.google.android.youtube.tv".equals(pkg)
                || "com.amazon.firetv.youtube".equals(pkg)
                || "com.google.android.youtube".equals(pkg)
                || "io.gh.reisxd.tizentube.cobalt".equals(pkg)
                || "com.liskovsoft.smarttubetv".equals(pkg)
                || "com.liskovsoft.smarttubetv.beta".equals(pkg);
    }

    static String youtubeIntentUri(String pkg, String videoId) {
        return youtubeIntentUri(pkg, videoId, 0);
    }

    static String youtubeIntentUri(String pkg, String videoId, long posMs) {
        long sec = posMs >= 5_000 ? posMs / 1000 : 0;
        boolean cobalt = "com.amazon.firetv.youtube".equals(pkg)
                || "io.gh.reisxd.tizentube.cobalt".equals(pkg)
                || "com.google.android.youtube.tv".equals(pkg);
        // Cobalt YouTube TV's PrimaryVideoWatchUrl strips &t= unless &launch=promo routes through PrimaryPromoUrl.
        String url = "https://www.youtube.com/watch?v=" + videoId
                + (sec > 0 ? "&t=" + sec + (cobalt ? "&launch=promo" : "") : "");
        return new android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                .setPackage(pkg)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP | android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .toUri(android.content.Intent.URI_INTENT_SCHEME);
    }

    static String freshYouTubeIntent(Context c, String pkg, String title) {
        if (!isYouTube(pkg) || title == null) return null;
        synchronized (RecentStore.class) {
            try {
                String id = Integer.toHexString((pkg + "\n" + title).hashCode());
                JSONArray a = readFast(c);
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.getJSONObject(i);
                    if (o.getString("id").equals(id)) {
                        String vid = o.optString("videoId", "");
                        if (!vid.isEmpty()) return youtubeIntentUri(pkg, vid, o.optLong("pos", 0));
                        return null;
                    }
                }
                return null;
            } catch (Exception e) {
                return null;
            }
        }
    }

    static boolean has(Context c, String pkg, String title) {
        synchronized (RecentStore.class) {
            try {
                String id = Integer.toHexString((pkg + "\n" + title).hashCode());
                JSONArray a = readFast(c);
                for (int i = 0; i < a.length(); i++) if (a.getJSONObject(i).getString("id").equals(id)) return true;
                return false;
            } catch (Exception e) {
                return false;
            }
        }
    }

    static void notePlayed(Context c, String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        withLock(c, false, () -> {
            File f = new File(dir(c), "played.json");
            JSONObject o = readObject(f);
            o.put(pkg, System.currentTimeMillis());
            writeObject(c, f, o);
            return true;
        });
    }

    static long lastPlayed(Context c, String pkg) {
        if (pkg == null || pkg.isEmpty()) return 0L;
        synchronized (RecentStore.class) {
            return readObjectFast(c).optLong(pkg, 0L);
        }
    }

    static void record(Context c, String pkg, String title, String subtitle, Bitmap art) {
        record(c, pkg, title, subtitle, art, null, -1, -1);
    }

    static void record(Context c, String pkg, String title, String subtitle, Bitmap art, String videoId, long posMs, long durMs) {
        if (WatchService.isTooShort(durMs)) {
            remove(c, pkg, title);
            return;
        }
        final boolean[] flags = new boolean[2]; // [0] = saved, [1] = resolveYt
        withLock(c, false, () -> {
            File dir = dir(c);
            if (!dir.isDirectory() && !dir.mkdirs()) return false;
            JSONArray old = read(c);
            JSONArray out = new JSONArray();
            String id = Integer.toHexString((pkg + "\n" + title).hashCode());
            String image = "";
            JSONObject before = null;
            for (int i = 0; i < old.length(); i++) if (old.getJSONObject(i).getString("id").equals(id)) before = old.getJSONObject(i);
            boolean hd = before != null && before.optBoolean("hd") && new File(dir, id + ".jpg").isFile();
            if (hd) {
                image = id + ".jpg";  // already has the sharp thumbnail: keep it
            } else if (art != null) {
                // Up to 1280 px: it can fill the large card (about 1040 px on screen).
                Bitmap small = art.getWidth() > 1280
                        ? Bitmap.createScaledBitmap(art, 1280, Math.max(1, art.getHeight() * 1280 / art.getWidth()), true) : art;
                image = id + ".jpg";
                try (OutputStream o = new FileOutputStream(new File(dir, image))) { small.compress(Bitmap.CompressFormat.JPEG, 85, o); }
                if (small != art) small.recycle();
            }
            String vid = videoId != null && !videoId.isEmpty() ? videoId
                    : (before != null ? before.optString("videoId", "") : "");
            long savedPos = posMs >= 5_000 ? posMs : (before != null ? before.optLong("pos", 0) : 0);
            long savedDur = durMs > 0 ? durMs : (before != null ? before.optLong("dur", 0) : 0);
            JSONObject entry = new JSONObject().put("id", id).put("pkg", pkg).put("title", title).put("subtitle", subtitle)
                    .put("at", System.currentTimeMillis()).put("image", image);
            if (hd) entry.put("hd", true);
            if (!vid.isEmpty()) entry.put("videoId", vid);
            if (savedPos > 0) entry.put("pos", savedPos);
            if (savedDur > 0) entry.put("dur", savedDur);
            out.put(entry);
            java.util.Map<String, Integer> perApp = new java.util.HashMap<>();
            perApp.put(pkg, 1);
            for (int i = 0; i < old.length() && out.length() < MAX; i++) {
                JSONObject prev = old.getJSONObject(i);
                if (prev.getString("id").equals(id)) continue;
                String prevPkg = prev.optString("pkg");
                int n = perApp.getOrDefault(prevPkg, 0);
                if (n >= MAX_PER_APP) continue;
                perApp.put(prevPkg, n + 1);
                out.put(prev);
            }
            write(c, out);
            Set<String> keep = new HashSet<>();
            for (int i = 0; i < out.length(); i++) keep.add(out.getJSONObject(i).optString("image"));
            File[] files = dir.listFiles();
            if (files != null) for (File f : files) if (f.getName().endsWith(".jpg") && !keep.contains(f.getName())) f.delete();
            Log.i(TAG, "Saved " + pkg + " (" + (art != null ? "with" : "no") + " artwork"
                    + (!vid.isEmpty() ? ", videoId=" + vid : "")
                    + (savedPos > 0 ? ", pos=" + (savedPos / 1000) + "s" : "")
                    + (savedDur > 0 ? ", dur=" + (savedDur / 1000) + "s" : "") + "), " + out.length() + " in list");
            flags[0] = true;
            flags[1] = isYouTube(pkg) && (vid.isEmpty() || image.isEmpty());
            return true;
        });
        if (flags[0]) notifyChanged(c);
        if (flags[1]) {
            boolean wantArt = c.getSharedPreferences("home", Context.MODE_PRIVATE).getBoolean("youtube_art", false);
            upgradeArtwork(c, wantArt, null);
        }
    }

    static void updatePosition(Context c, String pkg, String title, long posMs, long durMs) {
        if (posMs < 5_000) return;
        boolean changed = withLock(c, false, () -> {
            String id = Integer.toHexString((pkg + "\n" + title).hashCode());
            JSONArray a = read(c);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                if (!o.getString("id").equals(id)) continue;
                long oldPos = o.optLong("pos", 0);
                if (Math.abs(posMs - oldPos) < 2_000) return false;
                o.put("pos", posMs);
                if (durMs > 0) o.put("dur", durMs);
                long nowMs = System.currentTimeMillis();
                o.put("at", nowMs);
                write(c, a);
                File pf = new File(dir(c), "played.json");
                JSONObject po = readObject(pf);
                po.put(pkg, nowMs);
                writeObject(c, pf, po);
                Log.i(TAG, "Updated position for \"" + title + "\": " + (posMs / 1000) + "s");
                return true;
            }
            return false;
        });
        if (changed) notifyChanged(c);
    }

    static void saveVideoId(Context c, String pkg, String title, String videoId) {
        if (videoId == null || videoId.isEmpty()) return;
        withLock(c, false, () -> {
            String id = Integer.toHexString((pkg + "\n" + title).hashCode());
            JSONArray a = read(c);
            boolean changed = false;
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                if (o.getString("id").equals(id)) {
                    o.put("videoId", videoId);
                    changed = true;
                }
            }
            if (changed) write(c, a);
            return changed;
        });
    }

    /** Continue → Play from beginning: forgets the saved position so the next link has no &t=. */
    static void resetPosition(Context c, String pkg, String title) {
        withLock(c, false, () -> {
            String id = Integer.toHexString((pkg + "\n" + title).hashCode());
            JSONArray a = read(c);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                if (o.getString("id").equals(id)) {
                    o.remove("pos");
                    write(c, a);
                    return true;
                }
            }
            return false;
        });
    }

    /** "3m left", "1h 12m left"; null when the length is unknown or under 2 minutes. */
    static String timeLeft(long posMs, long durMs) {
        if (durMs < 120_000 || posMs <= 0 || durMs <= posMs) return null;
        long min = Math.max(1, Math.round((durMs - posMs) / 60_000f));
        if (min >= 60) return (min / 60) + "h" + (min % 60 > 0 ? " " + (min % 60) + "m" : "") + " left";
        return min + "m left";
    }

    /** "45m", "1h 12m"; null when under 1 minute. */
    static String formatDuration(long ms) {
        if (ms < 60_000) return null;
        long min = Math.max(1, Math.round(ms / 60_000f));
        if (min >= 60) return (min / 60) + "h" + (min % 60 > 0 ? " " + (min % 60) + "m" : "");
        return min + "m";
    }

    /** "10:42 PM" or "22:42" for now + remMs; null when under 1 min or over 12 hours. */
    static String finishTime(Context c, long remMs) {
        if (remMs < 60_000 || remMs > 12L * 3600_000) return null;
        boolean h24 = android.text.format.DateFormat.is24HourFormat(c);
        return android.text.format.DateFormat.format(h24 ? "HH:mm" : "h:mm a",
                System.currentTimeMillis() + remMs).toString();
    }

    /** Strips any trailing " · Xh Ym left" suffix from a card's meta line. */
    static String stripTimeLeft(String meta) {
        if (meta == null) return "";
        return meta.endsWith(" left") ? TIME_LEFT_SUFFIX.matcher(meta).replaceFirst("") : meta;
    }

    /** Replaces or appends a trailing " · Xh Ym left" suffix on {@code meta} when posMs/durMs are known. */
    static String withTimeLeft(String meta, long posMs, long durMs) {
        String base = stripTimeLeft(meta);
        String left = timeLeft(posMs, durMs);
        if (left == null) return base;
        return base.isEmpty() ? left : base + " · " + left;
    }

    private static boolean upgrading;

    /**
     * Resolves YouTube entries' video IDs for direct video playback and, when {@code wantArt} is true, swaps soft
     * 640 px pictures for 1280 px thumbnails (YouTubeArt). Runs on its own thread; {@code done} runs on the main
     * thread if anything changed.
     */
    static void upgradeArtwork(Context c, boolean wantArt, Runnable done) {
        synchronized (RecentStore.class) {
            if (upgrading) return;
            upgrading = true;
        }
        Context app = c.getApplicationContext();
        Work.io().execute(() -> {
            boolean changed = false;
            try {
                JSONArray a = withLock(app, new JSONArray(), () -> read(app));
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.getJSONObject(i);
                    String yPkg = o.optString("pkg");
                    if (!isYouTube(yPkg)) continue;
                    String existingVid = o.optString("videoId", "");
                    String existingImg = o.optString("image", "");
                    boolean missingImg = existingImg.isEmpty() || !new File(dir(app), existingImg).isFile();
                    boolean needVid = existingVid.isEmpty();
                    boolean needArt = (wantArt && !o.optBoolean("hd")) || missingImg;
                    if (!needVid && !needArt) continue;
                    long nowMs = System.currentTimeMillis();
                    long artRetryMs = missingImg ? 60_000L : 3 * 24 * 3600_000L;
                    if (needVid && nowMs - o.optLong("vidTried", 0) < 3600_000L && (!needArt || nowMs - o.optLong("hdTried", 0) < artRetryMs)) {
                        continue;
                    }
                    if (!needVid && needArt && nowMs - o.optLong("hdTried", 0) < artRetryMs) {
                        continue;
                    }
                    String title = o.optString("title");
                    String sub = o.optString("subtitle", "").trim();
                    String resolvedVid = existingVid;
                    Bitmap b = null;
                    if (needVid) {
                        YouTubeArt.Match m;
                        try {
                            m = YouTubeArt.findMatch(title, sub, needArt);
                        } catch (java.io.IOException e) {
                            Log.w(TAG, "YouTube unreachable, will retry: " + e);
                            continue;
                        }
                        if (m != null) {
                            if (m.videoId != null && !m.videoId.isEmpty()) resolvedVid = m.videoId;
                            b = m.art;
                        }
                    } else if (needArt) {
                        b = YouTubeArt.fetchArt(existingVid, title);
                    }
                    final String id = o.getString("id"), image = id + ".jpg", finalVid = resolvedVid;
                    final Bitmap finalArt = b;
                    final boolean gotVid = needVid && !resolvedVid.isEmpty();
                    withLock(app, false, () -> {
                        if (finalArt != null) {
                            Bitmap s = finalArt.getWidth() > 1280
                                    ? Bitmap.createScaledBitmap(finalArt, 1280, Math.max(1, finalArt.getHeight() * 1280 / finalArt.getWidth()), true) : finalArt;
                            try (OutputStream out = new FileOutputStream(new File(dir(app), image))) {
                                s.compress(Bitmap.CompressFormat.JPEG, 88, out);
                            }
                            if (s != finalArt) s.recycle();
                            finalArt.recycle();
                        }
                        // Mark it in the current file (it may have changed meanwhile).
                        JSONArray now = read(app);
                        for (int j = 0; j < now.length(); j++) {
                            JSONObject e = now.getJSONObject(j);
                            if (!e.getString("id").equals(id)) continue;
                            if (gotVid) e.put("videoId", finalVid);
                            else if (needVid) e.put("vidTried", System.currentTimeMillis());
                            if (needArt) {
                                if (finalArt != null) {
                                    e.put("image", image);
                                    if (wantArt) e.put("hd", true);
                                } else {
                                    e.put("hdTried", System.currentTimeMillis());
                                }
                            }
                        }
                        write(app, now);
                        return true;
                    });
                    changed |= (gotVid || b != null);
                }
            } catch (Exception e) {
                Log.w(TAG, "Artwork/videoId upgrade failed: " + e);
            } finally {
                synchronized (RecentStore.class) { upgrading = false; }
            }
            if (changed) {
                notifyChanged(app);
                if (done != null) mainHandler().post(done);
            }
        });
    }

    private static void write(Context c, JSONArray a) throws Exception {
        String raw = a.toString();
        File target = new File(dir(c), "recent.json");
        File tmp = new File(dir(c), "recent.json.tmp." + android.os.Process.myPid());
        try (OutputStream o = new FileOutputStream(tmp)) { o.write(raw.getBytes(StandardCharsets.UTF_8)); }
        if (!tmp.renameTo(target)) {
            tmp.delete();
            throw new java.io.IOException("Cannot save");
        }
        cachedRecentRaw = raw;
        cachedRecentStamp = target.lastModified() ^ target.length();
    }

    /** Forgets one entry (hold OK → Remove from Continue). */
    static void remove(Context c, String pkg, String title) {
        boolean removed = withLock(c, false, () -> {
            String id = Integer.toHexString((pkg + "\n" + title).hashCode());
            JSONArray a = read(c), out = new JSONArray();
            boolean hit = false;
            for (int i = 0; i < a.length(); i++) {
                if (a.getJSONObject(i).getString("id").equals(id)) hit = true;
                else out.put(a.getJSONObject(i));
            }
            if (hit) {
                write(c, out);
                File img = new File(dir(c), id + ".jpg");
                if (img.isFile() && !img.delete()) Log.w(TAG, "Couldn't delete " + img.getName());
            }
            return hit;
        });
        if (removed) notifyChanged(c);
    }

    static int removeTitleContaining(Context c, String needle) {
        return removeTitleContaining(c, null, needle);
    }

    static int removeTitleContaining(Context c, String pkg, String needle) {
        if (needle == null || needle.trim().isEmpty()) return 0;
        final String lower = needle.trim().toLowerCase(java.util.Locale.ROOT);
        final String filterPkg = pkg != null && !pkg.trim().isEmpty() ? pkg.trim() : null;
        int count = withLock(c, 0, () -> {
            JSONArray a = read(c), out = new JSONArray();
            int n = 0;
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                boolean pkgMatch = filterPkg == null || filterPkg.equals(o.optString("pkg"));
                if (pkgMatch && o.optString("title", "").toLowerCase(java.util.Locale.ROOT).contains(lower)) {
                    n++;
                    File img = new File(dir(c), o.getString("id") + ".jpg");
                    if (img.isFile()) img.delete();
                } else {
                    out.put(o);
                }
            }
            if (n > 0) write(c, out);
            return n;
        });
        if (count > 0) notifyChanged(c);
        return count;
    }

    /** Entries whose app is still installed, as picks for the launcher's row. */
    static List<Trending.Pick> load(Context c) {
        return withLock(c, new ArrayList<>(), () -> {
            List<Trending.Pick> out = new ArrayList<>();
            JSONArray a = read(c), kept = new JSONArray();
            boolean pruned = false;
            java.util.Map<String, Boolean> hasApp = new java.util.HashMap<>();
            android.content.pm.PackageManager pm = c.getPackageManager();
            File d = dir(c);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                long pos = o.optLong("pos", 0), dur = o.optLong("dur", 0);
                if (WatchService.isTooShort(dur) || WatchService.isFinished(dur, pos)) {
                    pruned = true;
                    File img = new File(d, o.getString("id") + ".jpg");
                    if (img.isFile()) img.delete();
                    continue;
                }
                kept.put(o);
                String pkg = o.getString("pkg");
                Boolean ok = hasApp.get(pkg);
                if (ok == null) {
                    ok = pm.getLeanbackLaunchIntentForPackage(pkg) != null;
                    hasApp.put(pkg, ok);
                }
                if (!ok) continue;
                Trending.Pick p = new Trending.Pick();
                p.id = (int) Long.parseLong(o.getString("id"), 16);
                p.kind = "recent";
                p.tab = TAB;
                p.pkg = pkg;
                p.title = o.getString("title");
                p.service = appName(c, pkg);
                p.at = o.optLong("at", 0);
                String sub = o.optString("subtitle", "").trim();
                p.extra = sub;
                p.meta = (sub.isEmpty() ? "" : sub + " · ") + p.service;
                if (pos >= 5_000 && dur > 0) p.progress = Math.min(1f, pos / (float) dur);
                p.posMs = pos;
                p.durMs = dur;
                p.meta = withTimeLeft(p.meta, pos, dur);
                String videoId = o.optString("videoId", "");
                if (isYouTube(pkg) && !videoId.isEmpty()) {
                    p.intentUri = youtubeIntentUri(pkg, videoId, pos);
                }
                String image = o.optString("image");
                p.image = image.isEmpty() ? null : new File(d, image);
                out.add(p);
            }
            if (pruned) write(c, kept);
            return out;
        });
    }

    private static String appName(Context c, String pkg) {
        return Channels.label(c, pkg);
    }

    static void clear(Context c) {
        withLock(c, false, () -> {
            File[] files = dir(c).listFiles();
            if (files != null) for (File f : files) if (!"recent.lock".equals(f.getName())) f.delete();
            cachedRecentRaw = "[]";
            cachedRecentStamp = 0;
            cachedPlayedRaw = "{}";
            cachedPlayedStamp = 0;
            return true;
        });
        notifyChanged(c);
    }

    private static JSONArray readFast(Context c) throws Exception {
        File f = new File(dir(c), "recent.json");
        if (!f.isFile()) {
            cachedRecentRaw = "[]";
            cachedRecentStamp = 0;
            return new JSONArray();
        }
        long stamp = f.lastModified() ^ f.length();
        if (stamp == cachedRecentStamp && cachedRecentRaw != null) {
            return new JSONArray(cachedRecentRaw);
        }
        return withLock(c, new JSONArray(), () -> read(c));
    }

    private static JSONArray read(Context c) throws Exception {
        File f = new File(dir(c), "recent.json");
        if (!f.isFile()) {
            cachedRecentRaw = "[]";
            cachedRecentStamp = 0;
            return new JSONArray();
        }
        long stamp = f.lastModified() ^ f.length();
        if (stamp == cachedRecentStamp && cachedRecentRaw != null) {
            return new JSONArray(cachedRecentRaw);
        }
        try (InputStream in = new FileInputStream(f)) {
            int init = (int) Math.min(Math.max(f.length(), 256), 1048576);
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream(init);
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) != -1; ) b.write(buf, 0, n);
            String raw = new String(b.toByteArray(), StandardCharsets.UTF_8);
            cachedRecentRaw = raw;
            cachedRecentStamp = stamp;
            return new JSONArray(raw);
        }
    }

    private static JSONObject readObjectFast(Context c) {
        File f = new File(dir(c), "played.json");
        if (!f.isFile()) {
            cachedPlayedRaw = "{}";
            cachedPlayedStamp = 0;
            return new JSONObject();
        }
        long stamp = f.lastModified() ^ f.length();
        if (stamp == cachedPlayedStamp && cachedPlayedRaw != null) {
            try { return new JSONObject(cachedPlayedRaw); } catch (Exception ignored) { }
        }
        return withLock(c, new JSONObject(), () -> readObject(f));
    }

    private static JSONObject readObject(File f) {
        if (!f.isFile()) {
            cachedPlayedRaw = "{}";
            cachedPlayedStamp = 0;
            return new JSONObject();
        }
        long stamp = f.lastModified() ^ f.length();
        if (stamp == cachedPlayedStamp && cachedPlayedRaw != null) {
            try { return new JSONObject(cachedPlayedRaw); } catch (Exception ignored) { }
        }
        try (InputStream in = new FileInputStream(f)) {
            int init = (int) Math.min(Math.max(f.length(), 128), 262144);
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream(init);
            byte[] buf = new byte[4096];
            for (int n; (n = in.read(buf)) != -1; ) b.write(buf, 0, n);
            String raw = new String(b.toByteArray(), StandardCharsets.UTF_8);
            cachedPlayedRaw = raw;
            cachedPlayedStamp = stamp;
            return new JSONObject(raw);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static void writeObject(Context c, File target, JSONObject o) throws Exception {
        String raw = o.toString();
        File tmp = new File(dir(c), target.getName() + ".tmp." + android.os.Process.myPid());
        try (OutputStream out = new FileOutputStream(tmp)) { out.write(raw.getBytes(StandardCharsets.UTF_8)); }
        if (!tmp.renameTo(target)) {
            tmp.delete();
            throw new java.io.IOException("Cannot save " + target.getName());
        }
        cachedPlayedRaw = raw;
        cachedPlayedStamp = target.lastModified() ^ target.length();
    }
}
