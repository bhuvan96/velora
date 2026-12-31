package com.bhuvan.velora;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Velora settings → Keys and location → Send from your phone: the page a phone opens from the QR code, to paste the
 * TMDB key and the weather area instead of typing them with the remote. Its address is
 * http://(the TV's address on the home network):(a free port)/(a one-time random token). It takes one form (one
 * POST), has the TV check each key with its service, answers with the result and stops; after 5 minutes it stops
 * anyway. Plain HTTP, since a phone can't check a certificate for a LAN address; it listens only on that address, and
 * nothing sent is logged. Adapted from Free My TV's KeyPage (MIT).
 *
 * Its other job (Velora settings → Wallpaper → From your phone): a page to pick a photo, which the phone itself crops
 * to the TV's 16:9 and re-encodes as a 1920 × 1080 JPEG (so it arrives small, without the photo's location or other
 * details), then sends as the one POST.
 */
final class PhonePage {
    private static final String TAG = "GlassPhonePage";
    private static final ExecutorService HTTP_POOL = Work.pool(4, "PhoneHttp");

    enum Mode { KEYS, WALLPAPER, BACKUP, REMOTE, KEYBOARD }

    /** Called on the page's own threads, never the UI's. */
    interface Listener {
        /** A phone sent the form: the TV checks it now. */
        void checking();
        /** Checks and saves what was filled in ("tmdb", "location"; empty ones left out): a line for each. */
        default List<String> accept(Map<String, String> fields) { return new ArrayList<>(); }
        /** The page stopped: after the form, after 5 minutes (expired) or close(). Called once. */
        void closed(boolean expired);
        /** The wallpaper page's photo, a JPEG: saves it and says how it went. */
        default List<String> acceptWallpaper(byte[] jpeg) { return null; }
        /** Backup page: generates the current backup JSON payload for browser download. */
        default byte[] exportBackup() { return null; }
        /** Backup page: notifies UI that the backup file was downloaded. */
        default void onBackupDownloaded() { }
        /** Backup page: applies uploaded backup JSON, returning status lines. */
        default List<String> acceptBackup(String json) { return null; }
        /** Remote page: current TV state as UTF-8 JSON. */
        default byte[] remoteState() { return null; }
        /** Remote page: handles a command JSON payload and returns UTF-8 JSON response. */
        default byte[] remoteCmd(String json) { return null; }
        /** Keyboard page: live query update or submit from phone browser. */
        default void onKeyboardType(String text, boolean submit) { }
    }

    static final long OPEN_FOR = 5 * 60_000L;
    private static final long REMOTE_OPEN_FOR = 2 * 60 * 60_000L;
    private static final int MAX_HEAD = 8192, MAX_BODY = 4096, MAX_BACKUP = 1 << 20, MAX_IMAGE = 8 << 20,
            MAX_REQUESTS = 100, MAX_REMOTE_REQUESTS = 10_000, MAX_ANSWERING = 4;
    /** A whole request (head and body), not each read: a client trickling bytes can't keep a thread for long. */
    private static final long READ_FOR_NS = 15_000_000_000L;

    final String url;
    private final Mode mode;
    private final ServerSocket server;
    private final String path;
    private final Listener listener;
    /** What the photo is cropped for, on the photo page: "the TV screen", or an app's tile. */
    private final String fitFor;
    private final AtomicBoolean taken = new AtomicBoolean();
    private final AtomicInteger answering = new AtomicInteger();
    private final AtomicLong lastKeyboardSeq = new AtomicLong(-1);
    private volatile long untilNs;
    private volatile boolean closed;

    boolean isClosed() { return closed; }

    static boolean acceptSequence(AtomicLong last, long seq) {
        if (seq <= 0) return true;
        while (true) {
            long cur = last.get();
            if (seq <= cur) return false;
            if (last.compareAndSet(cur, seq)) return true;
        }
    }

    PhonePage(InetAddress lan, Listener listener) throws IOException { this(lan, Mode.KEYS, "the TV screen", listener); }

    PhonePage(InetAddress lan, Mode mode, Listener listener) throws IOException { this(lan, mode, "the TV screen", listener); }

    PhonePage(InetAddress lan, Mode mode, String fitFor, Listener listener) throws IOException {
        this.listener = listener;
        this.mode = mode;
        this.fitFor = fitFor != null ? fitFor : "the TV screen";
        byte[] random = new byte[12];
        new SecureRandom().nextBytes(random);
        path = "/" + Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        server = new ServerSocket(0, 4, lan);   // port 0: a free one the system picks
        url = "http://" + lan.getHostAddress() + ":" + server.getLocalPort() + path;
        Thread t = new Thread(this::serve, "PhonePage");
        t.setDaemon(true);
        t.start();
    }

    /** Stops listening (the dialog closed); a request under way still gets its answer. */
    void close() {
        closed = true;
        try {
            server.close();
        } catch (IOException ignored) {
        }
    }

    /**
     * The TV's private IPv4 address (10/8, 172.16/12, 192.168/16) on its Wi-Fi or Ethernet, the active network first;
     * never a VPN's (a phone on the Wi-Fi can't reach it) nor a public one (anyone could). Null: no page.
     */
    @SuppressWarnings("deprecation")   // getAllNetworks: still there
    static InetAddress lanAddress(Context c) {
        try {
            ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
            if (cm == null) return null;
            Network active = cm.getActiveNetwork();
            List<Network> networks = new ArrayList<>();
            if (active != null) networks.add(active);
            for (Network n : cm.getAllNetworks()) if (!n.equals(active)) networks.add(n);
            for (Network n : networks) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                if (caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                        || !(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) {
                    continue;
                }
                LinkProperties link = cm.getLinkProperties(n);
                if (link == null) continue;
                for (LinkAddress a : link.getLinkAddresses()) {
                    InetAddress ip = a.getAddress();
                    if (ip instanceof Inet4Address && ip.isSiteLocalAddress()) return ip;
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "No address: " + e);
        }
        return null;
    }

    private void serve() {
        long lifetimeMs = mode == Mode.REMOTE ? REMOTE_OPEN_FOR : OPEN_FOR;
        int maxReqs = mode == Mode.REMOTE ? MAX_REMOTE_REQUESTS : mode == Mode.KEYBOARD ? 2000 : MAX_REQUESTS;
        untilNs = System.nanoTime() + lifetimeMs * 1_000_000L;   // not the wall clock, which may move after a boot
        boolean expired = false;
        int requests = 0;
        try {
            while (!closed) {
                long left = (untilNs - System.nanoTime()) / 1_000_000L;
                if (left <= 0 || requests >= maxReqs) {   // a flood of requests ends it as time does
                    expired = true;
                    break;
                }
                server.setSoTimeout((int) Math.min(left, 30_000));
                Socket socket;
                try {
                    socket = server.accept();
                } catch (SocketTimeoutException e) {
                    continue;
                }
                requests++;
                // Each connection on its own thread, a few at most: a browser's idle preconnection doesn't hold up the page.
                if (answering.incrementAndGet() > MAX_ANSWERING) {
                    answering.decrementAndGet();
                    socket.close();
                    continue;
                }
                HTTP_POOL.execute(() -> answer(socket));
            }
        } catch (IOException e) {
            if (!closed) Log.w(TAG, e.getMessage() == null ? "Stopped" : e.getMessage());
        } finally {
            close();
            listener.closed(expired);
        }
    }

    private void answer(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(10_000);
            InputStream in = new java.io.BufferedInputStream(s.getInputStream(), 4096);
            if (handle(in, s.getOutputStream(), System.nanoTime() + READ_FOR_NS)) close();
        } catch (IOException | RuntimeException e) {
            // A phone that went away midway: the page stays open for the next request.
        } finally {
            answering.decrementAndGet();
        }
    }

    /** One request, read before deadline (System.nanoTime). True once the form came: the page has done its job. */
    private boolean handle(InputStream in, OutputStream out, long deadline) throws IOException {
        String head = readHead(in, deadline);
        if (head == null) return false;
        String[] line = head.substring(0, Math.max(0, head.indexOf("\r\n"))).split(" ");
        String method = line.length > 1 ? line[0] : "", target = line.length > 1 ? line[1] : "";
        int query = target.indexOf('?');
        if (query >= 0) target = target.substring(0, query);
        if (mode == Mode.BACKUP && target.equals(path + "/download") && (method.equals("GET") || method.equals("HEAD"))) {
            byte[] payload = listener.exportBackup();
            if (payload == null) {
                respond(out, "500 Internal Server Error", "text/plain; charset=utf-8", "Backup failed".getBytes(StandardCharsets.UTF_8));
                return false;
            }
            respond(out, "200 OK", "application/json; charset=utf-8",
                    "Content-Disposition: attachment; filename=\"velora-backup.json\"\r\n",
                    method.equals("HEAD") ? new byte[0] : payload);
            if (method.equals("GET")) listener.onBackupDownloaded();
            return false;
        }
        if (mode == Mode.REMOTE && target.equals(path + "/state") && (method.equals("GET") || method.equals("HEAD"))) {
            byte[] state = listener.remoteState();
            if (state == null) state = "{}".getBytes(StandardCharsets.UTF_8);
            respond(out, "200 OK", "application/json; charset=utf-8", method.equals("HEAD") ? new byte[0] : state);
            return false;
        }
        if (mode == Mode.REMOTE && target.equals(path + "/cmd") && method.equals("POST")) {
            int length = contentLength(head);
            if (length < 0 || length > MAX_BODY) {
                respond(out, "413 Payload Too Large", "text/plain; charset=utf-8", new byte[0]);
                return false;
            }
            byte[] body = new byte[length];
            for (int n = 0; n < length; ) {
                int got = in.read(body, n, length - n);
                if (got < 0 || System.nanoTime() > deadline) throw new IOException("cut short");
                n += got;
            }
            untilNs = System.nanoTime() + REMOTE_OPEN_FOR * 1_000_000L;
            byte[] res = listener.remoteCmd(new String(body, StandardCharsets.UTF_8));
            if (res == null) res = "{\"ok\":false}".getBytes(StandardCharsets.UTF_8);
            respond(out, "200 OK", "application/json; charset=utf-8", res);
            return false;
        }
        if (mode == Mode.KEYBOARD && target.equals(path + "/type") && method.equals("POST")) {
            int length = contentLength(head);
            if (length < 0 || length > MAX_BODY) {
                respond(out, "413 Payload Too Large", "text/plain; charset=utf-8", new byte[0]);
                return false;
            }
            byte[] body = new byte[length];
            for (int n = 0; n < length; ) {
                int got = in.read(body, n, length - n);
                if (got < 0 || System.nanoTime() > deadline) throw new IOException("cut short");
                n += got;
            }
            untilNs = System.nanoTime() + OPEN_FOR * 1_000_000L;
            try {
                org.json.JSONObject o = new org.json.JSONObject(new String(body, StandardCharsets.UTF_8));
                String text = o.optString("text", "");
                boolean submit = o.optBoolean("submit", false);
                if (acceptSequence(lastKeyboardSeq, o.optLong("seq", 0))) {
                    listener.onKeyboardType(text, submit);
                }
            } catch (Exception ignored) { }
            respond(out, "200 OK", "application/json; charset=utf-8", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
            return false;
        }
        if (!target.equals(path)) {
            respond(out, "404 Not Found", "text/plain; charset=utf-8", "Not found".getBytes(StandardCharsets.UTF_8));
            return false;
        }
        if (method.equals("GET") || method.equals("HEAD")) {
            byte[] pageBytes = method.equals("HEAD") ? new byte[0]
                    : mode == Mode.WALLPAPER ? photoForm()
                    : mode == Mode.BACKUP ? backupForm()
                    : mode == Mode.REMOTE ? remoteForm()
                    : mode == Mode.KEYBOARD ? keyboardForm()
                    : form();
            respond(out, "200 OK", "text/html; charset=utf-8", pageBytes);
            return false;
        }
        if (!method.equals("POST")) {
            respond(out, "405 Method Not Allowed", "text/plain; charset=utf-8", new byte[0]);
            return false;
        }
        int length = contentLength(head);
        int limit = mode == Mode.WALLPAPER ? MAX_IMAGE : mode == Mode.BACKUP ? MAX_BACKUP : MAX_BODY;
        if (length < 0 || length > limit) {
            respond(out, "413 Payload Too Large", "text/plain; charset=utf-8", new byte[0]);
            return false;
        }
        byte[] body = new byte[length];
        for (int n = 0; n < length; ) {
            int got = in.read(body, n, length - n);
            if (got < 0 || System.nanoTime() > deadline) throw new IOException("cut short");
            n += got;
        }
        // The wallpaper page sends what the phone's own browser made: a JPEG, or nothing worth keeping.
        if (mode == Mode.WALLPAPER && (length < 3 || (body[0] & 0xFF) != 0xFF || (body[1] & 0xFF) != 0xD8 || (body[2] & 0xFF) != 0xFF)) {
            respond(out, "415 Unsupported Media Type", "text/html; charset=utf-8",
                    result(java.util.Collections.singletonList("That didn't arrive as a picture."), false));
            return false;
        }
        String backupJson = mode == Mode.BACKUP ? new String(body, StandardCharsets.UTF_8) : null;
        if (mode == Mode.BACKUP && !looksLikeBackup(backupJson)) {
            respond(out, "400 Bad Request", "text/html; charset=utf-8",
                    result(java.util.Collections.singletonList("That file isn't a Velora backup (expected JSON with version 1)."), false));
            return false;
        }
        // Stopped meanwhile (the dialog closed, 5 minutes), or two at once: only the first, while it shows, counts.
        if (closed || !taken.compareAndSet(false, true)) {
            respond(out, "409 Conflict", "text/html; charset=utf-8", result(null));
            return false;
        }
        if (mode == Mode.WALLPAPER) {
            listener.checking();
            respond(out, "200 OK", "text/html; charset=utf-8", result(listener.acceptWallpaper(body)));
            return true;
        }
        if (mode == Mode.BACKUP) {
            listener.checking();
            respond(out, "200 OK", "text/html; charset=utf-8", result(listener.acceptBackup(backupJson)));
            return true;
        }
        String form = new String(body, StandardCharsets.US_ASCII);
        Map<String, String> fields = new LinkedHashMap<>();
        for (String name : new String[]{"tmdb", "location"}) {
            String v = field(form, name).trim();
            if (!v.isEmpty()) fields.put(name, v);
        }
        listener.checking();
        respond(out, "200 OK", "text/html; charset=utf-8", result(fields.isEmpty()
                ? java.util.Collections.singletonList("Nothing was filled in, so nothing changed.") : listener.accept(fields)));
        return true;
    }

    /** The request line and headers, up to the blank line; null if there are none, too many, or they come too slowly. */
    private static String readHead(InputStream in, long deadline) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0, b;
        while (matched < 4 && (b = in.read()) >= 0) {
            if (head.size() >= MAX_HEAD || System.nanoTime() > deadline) return null;
            head.write(b);
            matched = (b == '\r' && (matched == 0 || matched == 2)) || (b == '\n' && (matched == 1 || matched == 3)) ? matched + 1
                    : b == '\r' ? 1 : 0;
        }
        return matched == 4 ? head.toString(StandardCharsets.ISO_8859_1.name()) : null;
    }

    private static int contentLength(String head) {
        for (String h : head.split("\r\n")) {
            int colon = h.indexOf(':');
            if (colon > 0 && h.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
                try {
                    return Integer.parseInt(h.substring(colon + 1).trim());
                } catch (NumberFormatException e) {
                    return -1;
                }
            }
        }
        return -1;
    }

    /** One field of a form (application/x-www-form-urlencoded), or "". */
    private static String field(String form, String name) {
        for (String pair : form.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) {
                try {
                    return URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                } catch (IllegalArgumentException | java.io.UnsupportedEncodingException e) {
                    return "";
                }
            }
        }
        return "";
    }

    private static boolean looksLikeBackup(String json) {
        try {
            org.json.JSONObject o = new org.json.JSONObject(json);
            return o.optInt("version") == 1 && o.optJSONObject("prefs") != null;
        } catch (Exception e) {
            return false;
        }
    }

    private static void respond(OutputStream out, String status, String type, byte[] body) throws IOException {
        respond(out, status, type, "", body);
    }

    private static void respond(OutputStream out, String status, String type, String extraHeaders, byte[] body) throws IOException {
        String head = "HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\n"
                + (extraHeaders != null ? extraHeaders : "")
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    // ---------------------------------------------------------------- the pages

    /** Two fields, each optional: fill in what you have. */
    private byte[] form() {
        StringBuilder b = top();
        b.append("<p>Fill in what you have; an empty box leaves that setting as it is.</p>")
                .append("<form method=post action=\"").append(path).append("\">")
                .append(box("tmdb", "TMDB key", "For the Trending and New picks. Free at "
                        + "<a href=\"https://www.themoviedb.org/settings/api\" target=_blank rel=noreferrer>themoviedb.org → Settings → API</a>: "
                        + "the API Key or the API Read Access Token.", true))
                .append(box("location", "Weather location", "A town or area, like “Camden, London”, or latitude,longitude.", false))
                .append("<button>Send to the TV</button></form><p class=s>")
                .append("It all stays on your TV. This page works once, for 5 minutes.</p>");
        return bottom(b);
    }

    /** Export current settings as a JSON file, or upload a saved backup to restore onto the TV. */
    private byte[] backupForm() {
        StringBuilder b = top();
        b.append("<p>Back up your Velora setup to this device, or restore one from a saved file.</p>")
                .append("<h2>Export</h2>")
                .append("<a class=btn href=\"").append(path).append("/download\">Download velora-backup.json</a>")
                .append("<p class=s>Includes dock &amp; app order, hidden apps, channels, remote keys, football leagues, TMDB key &amp; weather area.</p>")
                .append("<h2>Restore</h2>")
                .append("<input type=file id=f accept=\".json,application/json\">")
                .append("<button id=b disabled>Restore backup to TV</button>")
                .append("<p class=s id=m>Nothing leaves your Wi-Fi. Restoring reloads Velora on your TV immediately. Valid once, for 5 minutes.</p>")
                .append("<script>const f=document.getElementById('f'),b=document.getElementById('b'),m=document.getElementById('m');let txt=null;")
                .append("f.onchange=async()=>{const file=f.files[0];txt=null;b.disabled=true;if(!file)return;")
                .append("try{const raw=await file.text();const obj=JSON.parse(raw);")
                .append("if(obj.version!==1||!obj.prefs){m.textContent='Not a Velora v1 backup file.';return;}")
                .append("txt=raw;const n=Object.keys(obj.prefs).length;")
                .append("m.textContent='Ready: '+file.name+' ('+n+' setting groups).';b.disabled=false;}")
                .append("catch(e){m.textContent='Could not read JSON from that file.';}};")
                .append("b.onclick=async()=>{if(!txt)return;b.disabled=true;m.textContent='Restoring…';try{")
                .append("const r=await fetch(location.pathname,{method:'POST',headers:{'Content-Type':'application/json'},body:txt});")
                .append("document.open();document.write(await r.text());document.close();}catch(e){")
                .append("m.textContent='Could not reach the TV. Check your Wi-Fi connection.';b.disabled=false;}};</script>");
        return bottom(b);
    }

    /** Phone web remote UI: dark 10-ft D-pad, media/volume, phone keyboard, Watchlist inbox, quick-launch apps. */
    private byte[] remoteForm() {
        String p = esc(path);
        String html = "<!doctype html><html lang=en><meta charset=utf-8>"
                + "<meta name=viewport content=\"width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no\">"
                + "<title>Velora Remote</title><style>"
                + "*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}"
                + "body{margin:0 auto;max-width:440px;padding:16px 16px 36px;font:15px/1.4 system-ui,-apple-system,sans-serif;"
                + "background:#111113;color:#f5f5f7}"
                + ".top{display:flex;align-items:center;justify-content:space-between;margin-bottom:12px}"
                + ".top h1{margin:0;font-size:20px;font-weight:700;letter-spacing:-.2px}"
                + ".pill{font-size:12px;padding:5px 10px;border-radius:999px;background:#1f1f24;color:#a1a1aa}"
                + ".pill.on{color:#86efac;background:#14261c}"
                + ".card{background:#1c1c20;border:1px solid #2b2b31;border-radius:18px;padding:14px;margin-bottom:12px}"
                + ".lbl{font-size:11px;font-weight:700;text-transform:uppercase;letter-spacing:.7px;color:#8e8e93;margin:0 0 8px}"
                + ".np-t{font-size:15px;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}"
                + ".np-s{font-size:13px;color:#98989d;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;margin-bottom:10px}"
                + ".row{display:flex;gap:8px}.row>*{flex:1}"
                + "button{border:0;border-radius:13px;padding:12px 10px;background:#2a2a30;color:#f5f5f7;"
                + "font:600 15px system-ui,-apple-system,sans-serif;cursor:pointer;touch-action:manipulation;user-select:none}"
                + "button:active{transform:scale(.96);background:#3a3a42}"
                + "button.pri{background:#f5f5f7;color:#111113}"
                + "button.pri:active{background:#d4d4d8}"
                + "button.dng{background:#2c181a;color:#fda4af}"
                + ".dpad{display:grid;grid-template-columns:repeat(3,1fr);gap:10px;max-width:270px;margin:4px auto 12px}"
                + ".dpad button{height:60px;font-size:20px;border-radius:16px}"
                + ".dpad .ok{border-radius:999px;background:#f5f5f7;color:#111113;font-size:16px;font-weight:700}"
                + "input{width:100%;padding:11px 12px;border-radius:12px;border:1px solid #303038;background:#121215;"
                + "color:#f5f5f7;font:15px system-ui,-apple-system,sans-serif;margin-bottom:8px}"
                + ".apps{display:grid;grid-template-columns:repeat(2,1fr);gap:8px}"
                + ".apps button{padding:11px 10px;font-size:13px;font-weight:600;text-align:left;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}"
                + ".msg{min-height:18px;font-size:13px;color:#9fd3ff;margin:4px 0 10px;text-align:center}"
                + ".note{font-size:12px;color:#8e8e93;margin-top:6px;line-height:1.35}"
                + "</style>"
                + "<div class=top><h1>Velora</h1><span id=st class=pill>Connecting…</span></div>"
                + "<div id=msg class=msg></div>"
                + "<div class=card>"
                + "<div class=lbl>D-Pad &amp; Navigation</div>"
                + "<div class=dpad>"
                + "<div></div><button data-c=up>&#9650;</button><div></div>"
                + "<button data-c=left>&#9664;</button><button class=ok data-c=ok>OK</button><button data-c=right>&#9654;</button>"
                + "<div></div><button data-c=down>&#9660;</button><div></div>"
                + "</div>"
                + "<div class=row><button data-c=back>Back</button><button data-c=home>Home</button><button data-c=menu>Menu</button></div>"
                + "<div class=note id=navNote>D-pad navigates inside Velora. Home, Back, Media, Volume &amp; Watchlist work anytime.</div>"
                + "</div>"
                + "<div class=card>"
                + "<div class=lbl>Media &amp; Volume</div>"
                + "<div id=npt class=np-t>Nothing playing</div><div id=nps class=np-s>&nbsp;</div>"
                + "<div class=row style=\"margin-bottom:8px\">"
                + "<button data-c=media_prev>Prev</button><button class=pri data-c=play_pause>Play / Pause</button><button data-c=media_next>Next</button>"
                + "</div>"
                + "<div class=row><button data-c=vol_down>Vol -</button><button data-c=mute>Mute</button><button data-c=vol_up>Vol +</button></div>"
                + "</div>"
                + "<div class=card>"
                + "<div class=lbl>Keyboard &amp; YouTube Search</div>"
                + "<input id=txt placeholder=\"Type text or search query…\" autocomplete=off>"
                + "<div class=row><button class=pri id=sendTxt>Type on TV</button><button id=ytSearch>Search YouTube</button></div>"
                + "</div>"
                + "<div class=card>"
                + "<div class=lbl>Save to Watchlist (<span id=wcnt>0</span>)</div>"
                + "<input id=wt placeholder=\"Movie, series, or video title…\" autocomplete=off>"
                + "<input id=wu placeholder=\"Optional YouTube or video URL…\" autocomplete=off autocapitalize=off>"
                + "<button class=pri style=\"width:100%\" id=addWl>Save to TV Watchlist</button>"
                + "</div>"
                + "<div class=card><div class=lbl>Quick-Launch Apps</div><div id=apps class=apps></div></div>"
                + "<button class=dng style=\"width:100%\" id=stopBtn>Stop Remote</button>"
                + "<script>"
                + "const B='" + p + "',st=document.getElementById('st'),msg=document.getElementById('msg'),"
                + "npt=document.getElementById('npt'),nps=document.getElementById('nps'),appsEl=document.getElementById('apps'),"
                + "wcnt=document.getElementById('wcnt'),navNote=document.getElementById('navNote');"
                + "let dead=false;"
                + "function say(t){msg.textContent=t||'';}"
                + "function applyState(s){"
                + "st.textContent=s.screen||(s.onHome?'Velora Home':'Connected');st.className='pill on';"
                + "navNote.textContent=s.onHome?('On '+(s.screen||'Velora')+' — all remote controls active.'):"
                + "'Another app is open — Home, Back, Media, Volume, Apps & Watchlist work.';"
                + "if(s.media&&s.media.active){npt.textContent=s.media.title||'Playing';"
                + "nps.textContent=(s.media.playing?'Playing':'Paused')+(s.media.artist?' · '+s.media.artist:'');}"
                + "else{npt.textContent='Nothing playing';nps.innerHTML='&nbsp;';}"
                + "wcnt.textContent=s.watchlistCount||0;"
                + "if(Array.isArray(s.apps)){const cur=appsEl.dataset.sig||'';const sig=s.apps.map(a=>a.pkg).join(',');"
                + "if(sig!==cur){appsEl.dataset.sig=sig;appsEl.innerHTML='';s.apps.forEach(a=>{"
                + "const b=document.createElement('button');b.textContent=a.label;"
                + "b.onclick=()=>cmd({cmd:'launch',pkg:a.pkg});appsEl.appendChild(b);});}}}"
                + "async function cmd(o){if(dead)return;try{const r=await fetch(B+'/cmd',{method:'POST',"
                + "headers:{'Content-Type':'application/json'},body:JSON.stringify(o)});"
                + "const j=await r.json();if(j.note)say(j.note);else if(j.error)say(j.error);else say('');"
                + "if(o.cmd==='stop'){dead=true;st.textContent='Stopped';st.className='pill';say('Remote stopped on TV.');return;}"
                + "if(j.state)applyState(j.state);else sync();}catch(e){st.textContent='Offline';st.className='pill';say('Lost connection to TV.');}}"
                + "async function sync(){if(dead||document.hidden)return;try{const r=await fetch(B+'/state');"
                + "if(!r.ok)throw 0;applyState(await r.json());"
                + "}catch(e){st.textContent='Offline';st.className='pill';}}"
                + "document.querySelectorAll('[data-c]').forEach(b=>b.onclick=()=>cmd({cmd:b.dataset.c}));"
                + "document.getElementById('sendTxt').onclick=()=>{const t=document.getElementById('txt').value.trim();if(t)cmd({cmd:'type',text:t});};"
                + "document.getElementById('ytSearch').onclick=()=>{const t=document.getElementById('txt').value.trim();if(t)cmd({cmd:'search_yt',text:t});};"
                + "document.getElementById('addWl').onclick=()=>{const wt=document.getElementById('wt'),wu=document.getElementById('wu');"
                + "const title=wt.value.trim(),url=wu.value.trim();if(!title&&!url){say('Enter a title or URL first.');return;}"
                + "cmd({cmd:'watchlist_add',title:title,url:url});wt.value='';wu.value='';};"
                + "document.getElementById('stopBtn').onclick=()=>cmd({cmd:'stop'});"
                + "document.addEventListener('visibilitychange',()=>{if(!document.hidden)sync();});"
                + "sync();setInterval(sync,4000);"
                + "</script></html>";
        return html.getBytes(StandardCharsets.UTF_8);
    }

    /** Phone keyboard page for Velora Search: live debounced typing directly into the TV search box. */
    private byte[] keyboardForm() {
        String p = esc(path);
        String html = "<!doctype html><html lang=en><meta charset=utf-8>"
                + "<meta name=viewport content=\"width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no\">"
                + "<title>Velora Search</title><style>"
                + "*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}"
                + "body{margin:0 auto;max-width:440px;padding:20px 16px 32px;font:15px/1.45 system-ui,-apple-system,sans-serif;"
                + "background:#111113;color:#f5f5f7}"
                + ".top{display:flex;align-items:center;justify-content:space-between;margin-bottom:14px}"
                + ".top h1{margin:0;font-size:21px;font-weight:700;letter-spacing:-.2px}"
                + ".pill{font-size:12px;padding:5px 10px;border-radius:999px;background:#14261c;color:#86efac}"
                + ".pill.err{background:#2c181a;color:#fda4af}"
                + ".card{background:#1c1c20;border:1px solid #2b2b31;border-radius:18px;padding:16px}"
                + "input{width:100%;padding:14px 14px;border-radius:13px;border:1px solid #383842;background:#121216;"
                + "color:#f5f5f7;font:17px system-ui,-apple-system,sans-serif;outline:none;margin-bottom:12px}"
                + "input:focus{border-color:#f5a623}"
                + ".row{display:flex;gap:10px}.row>*{flex:1}"
                + "button{border:0;border-radius:13px;padding:13px 12px;background:#2a2a30;color:#f5f5f7;"
                + "font:600 15px system-ui,-apple-system,sans-serif;cursor:pointer;touch-action:manipulation}"
                + "button.pri{background:#f5a623;color:#111113}"
                + "button:active{transform:scale(.97)}"
                + ".msg{min-height:20px;font-size:13px;color:#98989d;margin-top:12px;text-align:center}"
                + "</style>"
                + "<div class=top><h1>Velora Search</h1><span id=st class=pill>Ready</span></div>"
                + "<div class=card>"
                + "<input id=q placeholder=\"Type channel, movie, show, app…\" autocomplete=off autocorrect=off spellcheck=false autofocus>"
                + "<div class=row><button id=clr>Clear</button><button class=pri id=go>Search on TV</button></div>"
                + "<div id=msg class=msg>Results update live on your TV as you type.</div>"
                + "</div>"
                + "<script>"
                + "const B='" + p + "',q=document.getElementById('q'),st=document.getElementById('st'),msg=document.getElementById('msg');"
                + "let t=null,seq=0;"
                + "async function send(sub){try{const r=await fetch(B+'/type',{method:'POST',"
                + "headers:{'Content-Type':'application/json'},body:JSON.stringify({text:q.value,submit:!!sub,seq:++seq})});"
                + "if(!r.ok)throw 0;st.textContent=sub?'Sent':'Live';st.className='pill';"
                + "msg.textContent=q.value?(sub?'Showing results on TV':'Typed: '+q.value):'Results update live on your TV as you type.';}"
                + "catch(e){st.textContent='Closed';st.className='pill err';msg.textContent='Keyboard closed on TV.';}}"
                + "q.oninput=()=>{clearTimeout(t);t=setTimeout(()=>send(false),120);};"
                + "q.onkeydown=(e)=>{if(e.key==='Enter'){e.preventDefault();clearTimeout(t);send(true);}};"
                + "document.getElementById('go').onclick=()=>{clearTimeout(t);send(true);};"
                + "document.getElementById('clr').onclick=()=>{q.value='';clearTimeout(t);send(false);q.focus();};"
                + "setTimeout(()=>q.focus(),80);"
                + "</script></html>";
        return html.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Pick a photo; the phone crops it to fill a 16:9 screen, shows it, and sends a 1920 × 1080 JPEG. Needs the
     * browser's JavaScript, which every phone has.
     */
    private byte[] photoForm() {
        StringBuilder b = top();
        b.append("<p>Choose a photo. It's cropped to fit ").append(esc(fitFor)).append(" here on your phone, then sent to the TV.</p>")
                .append("<input type=file id=f accept=\"image/*\">")
                .append("<img id=p alt=\"\" style=\"display:none;width:100%;margin-top:16px;border-radius:10px\">")
                .append("<button id=b disabled>Send to the TV</button>")
                .append("<p class=s id=m>Only the cropped picture goes to your TV, without its location or other details. "
                        + "This page works once, for 5 minutes.</p>")
                .append("<script>const f=document.getElementById('f'),p=document.getElementById('p'),b=document.getElementById('b'),")
                .append("m=document.getElementById('m');let blob=null;")
                .append("f.onchange=()=>{const file=f.files[0];if(!file)return;m.textContent='Preparing…';b.disabled=true;")
                .append("const i=new Image();i.onload=()=>{const W=1920,H=1080,s=Math.max(W/i.width,H/i.height),")
                .append("c=document.createElement('canvas');c.width=W;c.height=H;const w=i.width*s,h=i.height*s;")
                .append("c.getContext('2d').drawImage(i,(W-w)/2,(H-h)/2,w,h);c.toBlob(x=>{blob=x;p.src=URL.createObjectURL(x);")
                .append("p.style.display='block';b.disabled=false;m.textContent='This is how it fits the TV.'},'image/jpeg',0.88)};")
                .append("i.onerror=()=>{m.textContent='Your phone couldn\\'t open that picture. Try another one.'};")
                .append("i.src=URL.createObjectURL(file)};")
                .append("b.onclick=async()=>{if(!blob)return;b.disabled=true;m.textContent='Sending…';try{")
                .append("const r=await fetch(location.pathname,{method:'POST',headers:{'Content-Type':'image/jpeg'},body:blob});")
                .append("document.open();document.write(await r.text());document.close()}catch(e){")
                .append("m.textContent='Couldn\\'t reach the TV. Is your phone on the same Wi-Fi?';b.disabled=false}};</script>");
        return bottom(b);
    }

    private static String box(String name, String label, String help, boolean code) {
        return "<label for=" + name + ">" + label + "</label><p class=s>" + help + "</p><input id=" + name + " name=" + name
                + " autocomplete=off autocapitalize=off autocorrect=off spellcheck=false"
                + (code ? " class=code" : "") + ">";
    }

    /** The TV's answer, a line per field; null: the page had already stopped. */
    private byte[] result(List<String> lines) { return result(lines, true); }

    /** done false: the page is still open for another try. */
    private byte[] result(List<String> lines, boolean done) {
        StringBuilder b = top();
        if (lines == null) {
            b.append("<p class=no>This code has expired. On the TV, open Send from your phone again.</p>");
        } else {
            for (String l : lines) b.append("<p>").append(esc(l)).append("</p>");
            b.append(done ? "<p class=s>You can close this page.</p>"
                    : "<p class=s>Go back, choose another " + (mode == Mode.BACKUP ? "file" : "photo") + " and send it again.</p>");
        }
        return bottom(b);
    }

    private static StringBuilder top() {
        return new StringBuilder(2048).append("<!doctype html><html lang=en><meta charset=utf-8>")
                .append("<meta name=viewport content=\"width=device-width,initial-scale=1\"><title>Velora</title><style>")
                .append("body{margin:0 auto;max-width:34em;padding:24px;font:17px/1.5 system-ui,-apple-system,sans-serif;")
                .append("background:#1c1c1e;color:#f5f5f7}h1{font-size:24px}a{color:#9fd3ff}label{display:block;margin-top:20px;font-weight:600}")
                .append("input{box-sizing:border-box;width:100%;font:16px system-ui,sans-serif;padding:12px;border-radius:10px;border:0}")
                .append("input.code{font-family:monospace}p.s{color:#98989d;font-size:15px;margin:2px 0 8px}")
                .append("button{display:block;box-sizing:border-box;width:100%;margin:24px 0 14px;padding:14px;border:0;")
                .append("border-radius:12px;background:#f5f5f7;color:#1c1c1e;font:600 17px system-ui,sans-serif;cursor:pointer}")
                .append("h2{font-size:18px;margin:26px 0 8px}a.btn{display:block;box-sizing:border-box;width:100%;margin:10px 0 12px;")
                .append("padding:14px;border-radius:12px;background:#f5f5f7;color:#1c1c1e;text-align:center;text-decoration:none;")
                .append("font:600 17px system-ui,sans-serif}")
                .append(".no{color:#ffc266;font-size:20px}button:disabled{opacity:.4}</style><h1>Velora</h1>");
    }

    private static byte[] bottom(StringBuilder b) {
        return b.append("</html>").toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String esc(String s) {
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '&': b.append("&amp;"); break;
                case '<': b.append("&lt;"); break;
                case '>': b.append("&gt;"); break;
                case '"': b.append("&quot;"); break;
                case '\'': b.append("&#39;"); break;
                default: b.append(ch);
            }
        }
        return b.toString();
    }

    @Override public String toString() {
        return "PhonePage(port " + server.getLocalPort() + ")";   // never the token
    }
}
