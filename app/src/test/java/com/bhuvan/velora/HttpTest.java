package com.bhuvan.velora;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class HttpTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static byte[] gzip(String s) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(s.getBytes(StandardCharsets.UTF_8));
        }
        return out.toByteArray();
    }

    private static void serveOnce(ServerSocket ss, int code, String status, String headers, byte[] body,
                                  AtomicReference<String> seenIfNoneMatch) {
        Thread t = new Thread(() -> {
            try (Socket s = ss.accept()) {
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                String line;
                while ((line = in.readLine()) != null && !line.isEmpty()) {
                    if (line.toLowerCase().startsWith("if-none-match:") && seenIfNoneMatch != null) {
                        seenIfNoneMatch.set(line.substring("if-none-match:".length()).trim());
                    }
                }
                OutputStream out = s.getOutputStream();
                String resp = "HTTP/1.1 " + code + " " + status + "\r\n"
                        + headers
                        + "Content-Length: " + body.length + "\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(resp.getBytes(StandardCharsets.UTF_8));
                if (body.length > 0) out.write(body);
                out.flush();
            } catch (IOException ignored) { }
        });
        t.setDaemon(true);
        t.start();
    }

    @Test
    public void plainAndGzipGet() throws Exception {
        try (ServerSocket ss = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            String url = "http://127.0.0.1:" + ss.getLocalPort() + "/test";
            serveOnce(ss, 200, "OK", "Content-Type: text/plain\r\n",
                    "hello velora".getBytes(StandardCharsets.UTF_8), null);
            assertEquals("hello velora", Http.get(url));

            serveOnce(ss, 200, "OK", "Content-Encoding: gzip\r\n",
                    gzip("compressed payload"), null);
            assertEquals("compressed payload", Http.get(url));
        }
    }

    @Test
    public void etagReturnsCachedBodyOn304() throws Exception {
        File cacheDir = tmp.newFolder("http-cache");
        AtomicReference<String> inm = new AtomicReference<>("");
        try (ServerSocket ss = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            String url = "http://127.0.0.1:" + ss.getLocalPort() + "/data.json";
            serveOnce(ss, 200, "OK", "ETag: \"v1\"\r\nContent-Type: application/json\r\n",
                    "{\"ok\":true}".getBytes(StandardCharsets.UTF_8), null);
            Http.CachedResult first = Http.getCached(cacheDir, "data", url, 2000, 2000, null);
            assertFalse(first.fromCache);
            assertEquals(200, first.status);
            assertEquals("{\"ok\":true}", first.body);

            serveOnce(ss, 304, "Not Modified", "", new byte[0], inm);
            Http.CachedResult second = Http.getCached(cacheDir, "data", url, 2000, 2000, null);
            assertTrue(second.fromCache);
            assertEquals(304, second.status);
            assertEquals("{\"ok\":true}", second.body);
            assertEquals("\"v1\"", inm.get());
        }
    }

    @Test
    public void non2xxThrowsIOException() throws Exception {
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            String url = "http://127.0.0.1:" + ss.getLocalPort() + "/missing";
            serveOnce(ss, 404, "Not Found", "", "nope".getBytes(StandardCharsets.UTF_8), null);
            try {
                Http.get(url);
                fail("Expected IOException on HTTP 404");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("404"));
            }
        }
    }

    @Test
    public void lastModifiedReturnsCachedBodyOn304() throws Exception {
        File cacheDir = tmp.newFolder("http-lm-cache");
        AtomicReference<String> ims = new AtomicReference<>("");
        String lastMod = "Wed, 21 Oct 2026 07:28:00 GMT";
        try (ServerSocket ss = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            String url = "http://127.0.0.1:" + ss.getLocalPort() + "/lm.json";
            serveOnce(ss, 200, "OK", "Last-Modified: " + lastMod + "\r\n",
                    "{\"lm\":1}".getBytes(StandardCharsets.UTF_8), null);
            Http.CachedResult first = Http.getCached(cacheDir, "lm", url, 2000, 2000, null);
            assertFalse(first.fromCache);
            assertEquals("{\"lm\":1}", first.body);

            Thread t = new Thread(() -> {
                try (Socket s = ss.accept()) {
                    BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                    String line;
                    while ((line = in.readLine()) != null && !line.isEmpty()) {
                        if (line.toLowerCase().startsWith("if-modified-since:")) {
                            ims.set(line.substring("if-modified-since:".length()).trim());
                        }
                    }
                    OutputStream out = s.getOutputStream();
                    out.write("HTTP/1.1 304 Not Modified\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            .getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (IOException ignored) { }
            });
            t.setDaemon(true);
            t.start();

            Http.CachedResult second = Http.getCached(cacheDir, "lm", url, 2000, 2000, null);
            assertTrue(second.fromCache);
            assertEquals(304, second.status);
            assertEquals("{\"lm\":1}", second.body);
            assertEquals(lastMod, ims.get());
        }
    }

    @Test
    public void postJsonSendsBodyAndDecodesGzip() throws Exception {
        AtomicReference<String> seenMethod = new AtomicReference<>("");
        AtomicReference<String> seenBody = new AtomicReference<>("");
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            String url = "http://127.0.0.1:" + ss.getLocalPort() + "/graphql";
            byte[] gz = gzip("{\"data\":\"ok\"}");
            Thread t = new Thread(() -> {
                try (Socket s = ss.accept()) {
                    BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                    String reqLine = in.readLine();
                    if (reqLine != null) seenMethod.set(reqLine.split(" ")[0]);
                    int len = 0;
                    String line;
                    while ((line = in.readLine()) != null && !line.isEmpty()) {
                        if (line.toLowerCase().startsWith("content-length:")) {
                            len = Integer.parseInt(line.substring("content-length:".length()).trim());
                        }
                    }
                    char[] buf = new char[len];
                    int read = 0;
                    while (read < len) {
                        int n = in.read(buf, read, len - read);
                        if (n < 0) break;
                        read += n;
                    }
                    seenBody.set(new String(buf, 0, read));
                    OutputStream out = s.getOutputStream();
                    String resp = "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: " + gz.length
                            + "\r\nConnection: close\r\n\r\n";
                    out.write(resp.getBytes(StandardCharsets.UTF_8));
                    out.write(gz);
                    out.flush();
                } catch (IOException ignored) { }
            });
            t.setDaemon(true);
            t.start();

            String reply = Http.postJson(url, "{\"q\":\"test\"}", 2000, 2000, null, 4096);
            assertEquals("POST", seenMethod.get());
            assertEquals("{\"q\":\"test\"}", seenBody.get());
            assertEquals("{\"data\":\"ok\"}", reply);
        }
    }

    @Test
    public void getRespectsMaxBytes() throws Exception {
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            String url = "http://127.0.0.1:" + ss.getLocalPort() + "/big";
            serveOnce(ss, 200, "OK", "", "0123456789abcdef".getBytes(StandardCharsets.UTF_8), null);
            try {
                Http.get(url, 2000, 2000, null, 8);
                fail("Expected IOException when response exceeds maxBytes");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("exceeds"));
            }
        }
    }

    @Test
    public void downloadToFileWritesAtomicallyAndEnforcesCap() throws Exception {
        File outDir = tmp.newFolder("dl");
        File dest = new File(outDir, "asset.bin");
        byte[] payload = "velora-binary-payload".getBytes(StandardCharsets.UTF_8);
        try (ServerSocket ss = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            String url = "http://127.0.0.1:" + ss.getLocalPort() + "/asset";
            serveOnce(ss, 200, "OK", "", payload, null);
            Http.downloadToFile(url, dest, 2000, 2000,
                    java.util.Collections.singletonMap("Accept-Encoding", "identity"), 1024);
            assertTrue(dest.isFile());
            assertEquals(payload.length, dest.length());

            File tooBig = new File(outDir, "big.bin");
            serveOnce(ss, 200, "OK", "", "0123456789abcdef".getBytes(StandardCharsets.UTF_8), null);
            try {
                Http.downloadToFile(url, tooBig, 2000, 2000, null, 4);
                fail("Expected IOException on oversized download");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("exceeds"));
            }
            assertFalse(tooBig.exists());
        }
    }

    @Test
    public void getCachedFallsBackIfBodyDeletedBefore304AndHandlesConcurrency() throws Exception {
        File cacheDir = tmp.newFolder("http-race");
        try (ServerSocket ss = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
            String url = "http://127.0.0.1:" + ss.getLocalPort() + "/race.json";
            serveOnce(ss, 200, "OK", "ETag: \"r1\"\r\n",
                    "{\"v\":1}".getBytes(StandardCharsets.UTF_8), null);
            assertEquals("{\"v\":1}", Http.getCached(cacheDir, "race", url, 2000, 2000, null).body);

            // Simulate concurrent cache eviction removing only body file before 304 check.
            File bodyFile = new File(cacheDir, "race.body");
            assertTrue(bodyFile.delete());
            serveOnce(ss, 200, "OK", "ETag: \"r2\"\r\n",
                    "{\"v\":2}".getBytes(StandardCharsets.UTF_8), null);
            Http.CachedResult refreshed = Http.getCached(cacheDir, "race", url, 2000, 2000, null);
            assertFalse(refreshed.fromCache);
            assertEquals("{\"v\":2}", refreshed.body);

            // Concurrent writes to the same cache key must not corrupt or collide on temp files.
            int threads = 4;
            java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(threads);
            java.util.concurrent.atomic.AtomicReference<Throwable> err = new java.util.concurrent.atomic.AtomicReference<>();
            Thread server = new Thread(() -> {
                for (int i = 0; i < threads; i++) {
                    try (Socket s = ss.accept()) {
                        BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                        String line;
                        while ((line = in.readLine()) != null && !line.isEmpty()) { }
                        byte[] b = ("{\"n\":" + i + "}").getBytes(StandardCharsets.UTF_8);
                        OutputStream out = s.getOutputStream();
                        out.write(("HTTP/1.1 200 OK\r\nETag: \"c" + i + "\"\r\nContent-Length: " + b.length
                                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                        out.write(b);
                        out.flush();
                    } catch (IOException ignored) { }
                }
            });
            server.setDaemon(true);
            server.start();
            for (int i = 0; i < threads; i++) {
                new Thread(() -> {
                    try {
                        Http.CachedResult r = Http.getCached(cacheDir, "concurrent", url, 2000, 2000, null);
                        assertTrue(r.body.startsWith("{\"n\":"));
                    } catch (Throwable t) {
                        err.compareAndSet(null, t);
                    } finally {
                        done.countDown();
                    }
                }).start();
            }
            assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS));
            if (err.get() != null) throw new AssertionError(err.get());
        }
    }
}
