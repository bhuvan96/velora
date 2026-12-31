package com.bhuvan.velora;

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
import java.util.Collections;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Shared zero-dependency HTTP helper for Velora's JSON pollers.
 * Provides consistent timeouts, User-Agent, transparent gzip decompression, bounded reads,
 * HTTP keep-alive connection pooling (no disconnect on 2xx/304 success), JSON POST support,
 * and optional atomic disk caching with ETag / If-Modified-Since revalidation (304 Not Modified).
 */
final class Http {
    static final String USER_AGENT = "Velora/1.0 (Android TV launcher)";
    static final int CONNECT_MS = 10_000;
    static final int READ_MS = 15_000;
    static final int MAX_BYTES = 4 * 1024 * 1024;

    private static final Map<String, String> JSON_HEADERS = Collections.singletonMap("Accept", "application/json");

    private Http() { }

    static final class CachedResult {
        final String body;
        final boolean fromCache;
        final int status;

        CachedResult(String body, boolean fromCache, int status) {
            this.body = body;
            this.fromCache = fromCache;
            this.status = status;
        }
    }

    static HttpURLConnection open(String url, int connectMs, int readMs, Map<String, String> headers) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(connectMs);
        c.setReadTimeout(readMs);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", USER_AGENT);
        c.setRequestProperty("Accept-Encoding", "gzip");
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    c.setRequestProperty(e.getKey(), e.getValue());
                }
            }
        }
        return c;
    }

    static InputStream stream(HttpURLConnection c) throws IOException {
        InputStream in = c.getInputStream();
        String enc = c.getContentEncoding();
        return enc != null && enc.equalsIgnoreCase("gzip") ? new GZIPInputStream(in) : in;
    }

    static byte[] readBytes(HttpURLConnection c, int maxBytes) throws IOException {
        int limit = maxBytes > 0 ? maxBytes : MAX_BYTES;
        try (InputStream in = stream(c)) {
            int hint = c.getContentLength();
            ByteArrayOutputStream out = new ByteArrayOutputStream(hint > 0 && hint <= limit ? hint : 8192);
            byte[] buf = new byte[8192];
            int total = 0;
            for (int n; (n = in.read(buf)) != -1; ) {
                total += n;
                if (total > limit) throw new IOException("Response exceeds " + limit + " bytes");
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    static String readString(HttpURLConnection c, int maxBytes) throws IOException {
        return new String(readBytes(c, maxBytes), StandardCharsets.UTF_8);
    }

    static String get(String url) throws IOException {
        return get(url, CONNECT_MS, READ_MS, null, MAX_BYTES);
    }

    static String getJson(String url, int connectMs, int readMs) throws IOException {
        return get(url, connectMs, readMs, JSON_HEADERS, MAX_BYTES);
    }

    static String get(String url, int connectMs, int readMs, Map<String, String> headers) throws IOException {
        return get(url, connectMs, readMs, headers, MAX_BYTES);
    }

    static String get(String url, int connectMs, int readMs, Map<String, String> headers, int maxBytes) throws IOException {
        return new String(getBytes(url, connectMs, readMs, headers, maxBytes), StandardCharsets.UTF_8);
    }

    static byte[] getBytes(String url, int connectMs, int readMs, Map<String, String> headers, int maxBytes) throws IOException {
        HttpURLConnection c = open(url, connectMs, readMs, headers);
        try {
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                c.disconnect();
                throw new IOException("HTTP " + code + " from " + new URL(url).getHost());
            }
            // Do not call disconnect() on success: closing the drained InputStream returns the socket to the keep-alive pool.
            return readBytes(c, maxBytes);
        } catch (IOException e) {
            c.disconnect();
            throw e;
        }
    }

    /**
     * Streams {@code url} atomically into {@code dest} via a unique temp file while preserving keep-alive on 2xx.
     */
    static void downloadToFile(String url, File dest, int connectMs, int readMs,
                               Map<String, String> headers, int maxBytes) throws IOException {
        int limit = maxBytes > 0 ? maxBytes : MAX_BYTES;
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Cannot create directory " + parent);
        }
        File tmp = uniqueTmpFile(dest);
        HttpURLConnection c = open(url, connectMs, readMs, headers);
        try {
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                c.disconnect();
                throw new IOException("HTTP " + code + " from " + new URL(url).getHost());
            }
            try (InputStream in = stream(c); FileOutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[8192];
                int total = 0;
                for (int n; (n = in.read(buf)) != -1; ) {
                    total += n;
                    if (total > limit) throw new IOException("Response exceeds " + limit + " bytes");
                    out.write(buf, 0, n);
                }
            }
            if (!tmp.renameTo(dest)) {
                dest.delete();
                if (!tmp.renameTo(dest)) {
                    throw new IOException("Could not move download to " + dest);
                }
            }
        } catch (IOException e) {
            tmp.delete();
            c.disconnect();
            throw e;
        }
    }

    static String postJson(String url, String jsonBody, int connectMs, int readMs,
                           Map<String, String> headers, int maxBytes) throws IOException {
        byte[] payload = jsonBody.getBytes(StandardCharsets.UTF_8);
        HttpURLConnection c = open(url, connectMs, readMs, headers);
        try {
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(payload.length);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Accept", "application/json");
            try (OutputStream os = c.getOutputStream()) {
                os.write(payload);
            }
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                c.disconnect();
                throw new IOException("HTTP " + code + " from " + new URL(url).getHost());
            }
            return readString(c, maxBytes);
        } catch (IOException e) {
            c.disconnect();
            throw e;
        }
    }

    /**
     * Fetches {@code url} with ETag / Last-Modified conditional revalidation backed by {@code cacheDir}.
     * On HTTP 304, returns the cached payload immediately with {@code fromCache == true}.
     */
    static CachedResult getCached(File cacheDir, String cacheKey, String url,
                                  int connectMs, int readMs, Map<String, String> headers) throws IOException {
        return getCached(cacheDir, cacheKey, url, connectMs, readMs, headers, MAX_BYTES);
    }

    static CachedResult getCached(File cacheDir, String cacheKey, String url,
                                  int connectMs, int readMs, Map<String, String> headers, int maxBytes) throws IOException {
        int limit = maxBytes > 0 ? maxBytes : MAX_BYTES;
        if (cacheDir == null || (!cacheDir.isDirectory() && !cacheDir.mkdirs())) {
            String body = get(url, connectMs, readMs, headers, limit);
            return new CachedResult(body, false, 200);
        }
        String safeKey = sanitizeKey(cacheKey);
        File bodyFile = new File(cacheDir, safeKey + ".body");
        File metaFile = new File(cacheDir, safeKey + ".meta");
        boolean hasCache = bodyFile.isFile() && metaFile.isFile();
        String[] meta = hasCache ? readMeta(metaFile) : new String[]{"", ""};

        HttpURLConnection c = open(url, connectMs, readMs, headers);
        try {
            if (hasCache) {
                if (!meta[0].isEmpty()) c.setRequestProperty("If-None-Match", meta[0]);
                if (!meta[1].isEmpty()) c.setRequestProperty("If-Modified-Since", meta[1]);
            }
            int code = c.getResponseCode();
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED && hasCache) {
                try (InputStream ignored = c.getInputStream()) {
                } catch (IOException ignored) {
                }
                String cachedBody = readFileQuiet(bodyFile, limit);
                if (cachedBody != null) {
                    return new CachedResult(cachedBody, true, code);
                }
                // Cached file vanished concurrently; fall back to an unconditional fetch.
                return new CachedResult(get(url, connectMs, readMs, headers, limit), false, 200);
            }
            if (code < 200 || code >= 300) {
                c.disconnect();
                throw new IOException("HTTP " + code + " from " + new URL(url).getHost());
            }
            String body = readString(c, limit);
            String etag = nonNull(c.getHeaderField("ETag"));
            String lastMod = nonNull(c.getHeaderField("Last-Modified"));
            writeAtomic(bodyFile, body);
            if (!etag.isEmpty() || !lastMod.isEmpty()) {
                writeAtomic(metaFile, etag + "\n" + lastMod);
            } else if (metaFile.isFile()) {
                metaFile.delete();
            }
            return new CachedResult(body, false, code);
        } catch (IOException e) {
            c.disconnect();
            throw e;
        }
    }

    private static String sanitizeKey(String key) {
        return key.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private static String nonNull(String s) {
        return s == null ? "" : s.trim();
    }

    private static String[] readMeta(File metaFile) {
        String raw = readFileQuiet(metaFile, 4096);
        if (raw == null || raw.isEmpty()) return new String[]{"", ""};
        int nl = raw.indexOf('\n');
        if (nl < 0) return new String[]{raw.trim(), ""};
        return new String[]{raw.substring(0, nl).trim(), raw.substring(nl + 1).trim()};
    }

    private static String readFileQuiet(File f, int maxBytes) {
        int limit = maxBytes > 0 ? maxBytes : MAX_BYTES;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(Math.max(f.length(), 0L), limit));
            byte[] buf = new byte[8192];
            int total = 0;
            for (int n; (n = in.read(buf)) != -1; ) {
                total += n;
                if (total > limit) return null;
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            return null;
        }
    }

    private static File uniqueTmpFile(File target) {
        return new File(target.getParentFile(),
                target.getName() + "." + Thread.currentThread().getId() + "." + System.nanoTime() + ".tmp");
    }

    private static void writeAtomic(File target, String content) {
        File tmp = uniqueTmpFile(target);
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(target)) {
            target.delete();
            if (!tmp.renameTo(target)) tmp.delete();
        }
    }
}
