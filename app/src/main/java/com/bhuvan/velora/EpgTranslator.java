package com.bhuvan.velora;

import android.content.Context;
import android.icu.text.Transliterator;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.LruCache;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Translates non-Latin Live TV EPG titles and descriptions to English on demand using
 * batched background translation with an instant offline ICU transliteration fallback
 * and a persistent bounded disk cache inside app cache storage.
 */
final class EpgTranslator {
    private static final String TAG = "GlassEpgTrans";
    private static final int MAX_DISK_ENTRIES = 3000;
    private static final int MAX_TRANSLIT_ENTRIES = 512;
    private static final int BATCH_MAX_ITEMS = 12;
    private static final int BATCH_MAX_QUERY_BYTES = 1800;
    private static final long BACKOFF_MS = 30_000L;

    private final File cacheFile;
    private final Runnable onUpdated;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Work.single("EpgTrans");

    // Confined to the main thread so grid draws never contend with background I/O.
    private final LinkedHashMap<String, String> enCache =
            new LinkedHashMap<String, String>(256, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, String> e) {
                    return size() > MAX_DISK_ENTRIES;
                }
            };
    private final LruCache<String, String> translitCache = new LruCache<>(MAX_TRANSLIT_ENTRIES);
    private final Set<String> queued = new LinkedHashSet<>();
    private final Set<String> inFlight = new HashSet<>();
    private final Set<String> failed = new HashSet<>();

    private boolean closed;
    private boolean batchRunning;
    private boolean cacheDirty;
    private long backoffUntilMs;

    private final Runnable flushTask = this::flushQueue;
    private final Runnable saveTask = this::flushCacheAsync;

    EpgTranslator(Context ctx, Runnable onUpdated) {
        File dir = new File(ctx.getCacheDir(), "livetv");
        if (!dir.isDirectory()) dir.mkdirs();
        this.cacheFile = new File(dir, "en_cache.json");
        this.onUpdated = onUpdated;
        loadCacheAsync();
    }

    /** Fast non-allocating check for scripts outside Basic Latin + Latin Extended. */
    static boolean hasNonLatin(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0, n = s.length(); i < n; i++) {
            char ch = s.charAt(i);
            if (ch > 0x024F && !(ch >= 0x1E00 && ch <= 0x1EFF) && Character.isLetter(ch)) {
                return true;
            }
        }
        return false;
    }

    String getCached(String raw) {
        return raw == null ? null : enCache.get(raw);
    }

    void request(String raw) {
        if (closed || raw == null || raw.isEmpty() || !hasNonLatin(raw)) return;
        if (enCache.containsKey(raw) || inFlight.contains(raw) || failed.contains(raw)) return;
        if (queued.add(raw) && !batchRunning) {
            long delay = Math.max(120L, backoffUntilMs - System.currentTimeMillis());
            main.removeCallbacks(flushTask);
            main.postDelayed(flushTask, delay);
        }
    }

    String translate(String raw) {
        if (raw == null) return "";
        if (!hasNonLatin(raw)) return raw;
        String hit = enCache.get(raw);
        if (hit != null) return hit;
        request(raw);
        return transliterateCached(raw);
    }

    void flushCacheAsync() {
        if (closed || !cacheDirty || io.isShutdown()) return;
        main.removeCallbacks(saveTask);
        cacheDirty = false;
        final String json = new JSONObject(enCache).toString();
        io.execute(() -> writeFile(cacheFile, json));
    }

    void close() {
        if (closed) return;
        closed = true;
        main.removeCallbacks(flushTask);
        main.removeCallbacks(saveTask);
        if (cacheDirty && !io.isShutdown()) {
            cacheDirty = false;
            final String json = new JSONObject(enCache).toString();
            try {
                io.submit(() -> writeFile(cacheFile, json)).get(400, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) { }
        }
        io.shutdownNow();
        enCache.clear();
        translitCache.evictAll();
        queued.clear();
        inFlight.clear();
        failed.clear();
    }

    // ------------------------------------------------------------------ disk cache

    private void loadCacheAsync() {
        io.execute(() -> {
            if (!cacheFile.isFile()) return;
            try {
                String raw = readFile(cacheFile);
                if (raw.isEmpty()) return;
                JSONObject obj = new JSONObject(raw);
                final Map<String, String> loaded = new LinkedHashMap<>();
                for (Iterator<String> it = obj.keys(); it.hasNext(); ) {
                    String k = it.next();
                    String v = obj.optString(k, null);
                    if (k != null && !k.isEmpty() && v != null && !v.isEmpty() && !hasNonLatin(v)) {
                        loaded.put(k, v);
                    }
                }
                if (loaded.isEmpty()) return;
                main.post(() -> {
                    if (closed) return;
                    boolean added = false;
                    for (Map.Entry<String, String> e : loaded.entrySet()) {
                        if (!enCache.containsKey(e.getKey())) {
                            enCache.put(e.getKey(), e.getValue());
                            queued.remove(e.getKey());
                            added = true;
                        }
                    }
                    if (added && onUpdated != null) onUpdated.run();
                });
            } catch (Exception e) {
                Log.w(TAG, "cache load failed: " + e.getMessage());
            }
        });
    }

    // ------------------------------------------------------------------ batched translation

    private void flushQueue() {
        if (closed || batchRunning || queued.isEmpty()) return;
        long wait = backoffUntilMs - System.currentTimeMillis();
        if (wait > 0) {
            main.removeCallbacks(flushTask);
            main.postDelayed(flushTask, wait);
            return;
        }

        Iterator<String> it = queued.iterator();
        if (!it.hasNext()) return;
        String first = it.next();
        String targetScript = scriptKey(first);
        final String sl = scriptToSl(targetScript);
        final List<String> batch = new ArrayList<>(BATCH_MAX_ITEMS);
        batch.add(first);
        it.remove();
        inFlight.add(first);
        int queryBytes = encodedBytes(sanitize(first));

        while (it.hasNext() && batch.size() < BATCH_MAX_ITEMS) {
            String s = it.next();
            if (!targetScript.equals(scriptKey(s))) continue;
            int cost = 3 + encodedBytes(sanitize(s));
            if (queryBytes + cost > BATCH_MAX_QUERY_BYTES) continue;
            queryBytes += cost;
            batch.add(s);
            it.remove();
            inFlight.add(s);
        }

        batchRunning = true;
        io.execute(() -> runBatch(sl, batch));
    }

    private void runBatch(String sl, List<String> batch) {
        Map<String, String> ok = new HashMap<>();
        Set<String> bad = new HashSet<>();
        boolean networkError = false;
        try {
            List<String> cleaned = new ArrayList<>(batch.size());
            StringBuilder joined = new StringBuilder();
            for (int i = 0; i < batch.size(); i++) {
                String c = sanitize(batch.get(i));
                if (c.isEmpty()) c = batch.get(i);
                cleaned.add(c);
                if (i > 0) joined.append('\n');
                joined.append(c);
            }

            String translated = fetchTranslate(sl, joined.toString());
            String[] parts = translated.split("\n", -1);
            if (parts.length == batch.size()) {
                for (int i = 0; i < batch.size(); i++) {
                    acceptResult(batch.get(i), parts[i], ok, bad);
                }
            } else if (batch.size() == 1) {
                acceptResult(batch.get(0), translated, ok, bad);
            } else {
                // Rare server re-segmentation: fall back per item so rows never cross-contaminate.
                for (int i = 0; i < batch.size(); i++) {
                    String orig = batch.get(i);
                    String q = cleaned.get(i);
                    if (q.length() > 600) q = q.substring(0, 600);
                    try {
                        String single = fetchTranslate(sl, q);
                        acceptResult(orig, single, ok, bad);
                    } catch (Exception itemErr) {
                        bad.add(orig);
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "batch translate failed (" + sl + ", n=" + batch.size() + "): " + e.getMessage());
            networkError = true;
        }

        final boolean err = networkError;
        main.post(() -> {
            inFlight.removeAll(batch);
            batchRunning = false;
            if (closed) return;

            if (err) {
                backoffUntilMs = System.currentTimeMillis() + BACKOFF_MS;
                for (String s : batch) {
                    if (!enCache.containsKey(s) && !failed.contains(s)) queued.add(s);
                }
                main.removeCallbacks(flushTask);
                main.postDelayed(flushTask, BACKOFF_MS);
                return;
            }

            failed.addAll(bad);
            boolean anyAdded = false;
            for (Map.Entry<String, String> e : ok.entrySet()) {
                enCache.put(e.getKey(), e.getValue());
                anyAdded = true;
            }
            if (anyAdded) {
                cacheDirty = true;
                main.removeCallbacks(saveTask);
                main.postDelayed(saveTask, 2500L);
                if (onUpdated != null) onUpdated.run();
            }
            if (!queued.isEmpty()) {
                main.removeCallbacks(flushTask);
                main.postDelayed(flushTask, 150L);
            }
        });
    }

    private static void acceptResult(String orig, String rawOut,
                                     Map<String, String> ok, Set<String> bad) {
        String out = cleanOutput(rawOut);
        if (!out.isEmpty() && !hasNonLatin(out)) ok.put(orig, out);
        else bad.add(orig);
    }

    private static String fetchTranslate(String sl, String text) throws Exception {
        String url = "https://translate.googleapis.com/translate_a/single?client=gtx"
                + "&sl=" + sl + "&tl=en&dt=t&q=" + URLEncoder.encode(text, "UTF-8");
        String body = Http.get(url, 5000, 7000,
                java.util.Collections.singletonMap("User-Agent", "Mozilla/5.0"), 256 * 1024);
        JSONArray root = new JSONArray(body);
        JSONArray segs = root.getJSONArray(0);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < segs.length(); i++) {
            JSONArray seg = segs.optJSONArray(i);
            if (seg != null) {
                String piece = seg.optString(0, "");
                if (!piece.isEmpty()) sb.append(piece);
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ script & ICU helpers

    private String transliterateCached(String raw) {
        String hit = translitCache.get(raw);
        if (hit != null) return hit;
        String out = cleanOutput(Build.VERSION.SDK_INT >= 29 ? Icu.transliterate(raw) : raw);
        if (out.isEmpty()) out = raw;
        translitCache.put(raw, out);
        return out;
    }

    /** Isolated inner class so Android 8.x (minSdk 26) never verifies API 29 ICU classes. */
    private static final class Icu {
        private static volatile Object tx;
        private static volatile boolean tried;

        static String transliterate(String s) {
            if (!tried) {
                synchronized (Icu.class) {
                    if (!tried) {
                        tried = true;
                        try {
                            tx = Transliterator.getInstance("Any-Latin; Latin-ASCII");
                        } catch (Throwable t) {
                            try {
                                tx = Transliterator.getInstance("Any-Latin");
                            } catch (Throwable ignored) { }
                        }
                    }
                }
            }
            Object t = tx;
            if (t == null) return s;
            try {
                return ((Transliterator) t).transliterate(s);
            } catch (Throwable ignored) {
                return s;
            }
        }
    }

    private static String scriptKey(String s) {
        for (int i = 0, n = s.length(); i < n; i++) {
            char ch = s.charAt(i);
            if (ch >= 0x0C00 && ch <= 0x0C7F) return "te";
            if (ch >= 0x0B80 && ch <= 0x0BFF) return "ta";
            if (ch >= 0x0C80 && ch <= 0x0CFF) return "kn";
            if (ch >= 0x0D00 && ch <= 0x0D7F) return "ml";
            if (ch >= 0x0900 && ch <= 0x097F) return "deva";
            if (ch >= 0x0980 && ch <= 0x09FF) return "bn";
            if (ch >= 0x0A80 && ch <= 0x0AFF) return "gu";
            if (ch >= 0x0A00 && ch <= 0x0A7F) return "pa";
            if (ch >= 0x0B00 && ch <= 0x0B7F) return "or";
        }
        return "other";
    }

    private static String scriptToSl(String key) {
        switch (key) {
            case "te":
            case "ta":
            case "kn":
            case "ml":
            case "gu":
            case "pa":
            case "or":
                return key;
            default:
                return "auto";
        }
    }

    private static String sanitize(String s) {
        return cleanOutput(s.replace('\r', ' ').replace('\n', ' '));
    }

    private static String cleanOutput(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        boolean prevSpace = false;
        for (int i = 0, n = s.length(); i < n; i++) {
            char ch = s.charAt(i);
            if (ch == '\u200B' || ch == '\u200C' || ch == '\u200D' || ch == '\uFEFF') continue;
            if (ch == '\r' || ch == '\n') continue;
            if (Character.isWhitespace(ch)) {
                if (sb.length() > 0 && !prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.append(ch);
                prevSpace = false;
            }
        }
        int end = sb.length();
        if (end > 0 && sb.charAt(end - 1) == ' ') sb.setLength(end - 1);
        if (sb.length() > 0) {
            char c0 = sb.charAt(0);
            if (c0 >= 'a' && c0 <= 'z') sb.setCharAt(0, (char) (c0 - ('a' - 'A')));
        }
        return sb.toString();
    }

    private static int encodedBytes(String s) {
        int n = 0;
        for (int i = 0, len = s.length(); i < len; i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == ' ' || c == '-' || c == '_' || c == '.' || c == '*') {
                n += 1;
            } else if (c < 0x80) {
                n += 3;
            } else if (c < 0x800) {
                n += 6;
            } else if (Character.isHighSurrogate(c)) {
                n += 12;
                i++;
            } else {
                n += 9;
            }
        }
        return n;
    }

    // ------------------------------------------------------------------ file I/O

    private static String readStream(InputStream in, int maxBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n, total = 0;
        try {
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) break;
                out.write(buf, 0, n);
            }
        } finally {
            try { in.close(); } catch (Exception ignored) { }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String readFile(File f) throws Exception {
        try (InputStream in = new FileInputStream(f)) {
            return readStream(in, 4 * 1024 * 1024);
        }
    }

    private static void writeFile(File f, String s) {
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try {
            try (FileOutputStream o = new FileOutputStream(tmp)) {
                o.write(s.getBytes(StandardCharsets.UTF_8));
                o.flush();
            }
            if (!tmp.renameTo(f)) {
                f.delete();
                if (!tmp.renameTo(f)) tmp.delete();
            }
        } catch (Exception e) {
            tmp.delete();
        }
    }
}
