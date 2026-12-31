package com.bhuvan.velora;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import javax.crypto.Cipher;

/**
 * Executes privileged shell commands on device.
 * Prioritizes localhost daemon on port 5556 (which bypasses Fire OS 8 ADB loopback block),
 * with standard ADB port 5555 fallback.
 */
public final class AdbClient {
    private static final String TAG = "GlassAdb";
    private static final String HOST = "127.0.0.1";
    private static final int DAEMON_PORT = DebloatDaemon.PORT;
    private static final int ADB_PORT = 5555;

    private static final int A_CNXN = 0x4e584e43;
    private static final int A_AUTH = 0x48545541;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_CLSE = 0x45534c43;
    private static final int A_WRTE = 0x45545257;
    private static final int A_VERSION = 0x01000000;
    private static final int MAX_PAYLOAD = 4096;

    private static final byte[] ASN1_SHA1 = {
        0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
    };

    private static KeyPair cachedKeys;
    private static volatile boolean awaitingAuth;
    private static volatile boolean localAdbBlocked;
    private static volatile long lastEnsureAttemptAt;
    private static final java.util.concurrent.ExecutorService DAEMON_POOL = Work.single("AdbDaemon");
    private static final long ENSURE_COOLDOWN_MS = 20_000;

    private AdbClient() {}

    /** Returns the device's first non-loopback IPv4 address (e.g. wlan0), or null if offline. */
    private static String getLocalIpv4() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> nis = java.net.NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                java.net.NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress addr = addrs.nextElement();
                    if (addr instanceof java.net.Inet4Address && !addr.isLoopbackAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static boolean canPingDaemon() {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(HOST, DAEMON_PORT), 250);
            s.setSoTimeout(500);
            s.getOutputStream().write("PING\n".getBytes(StandardCharsets.UTF_8));
            s.getOutputStream().flush();
            byte[] buf = new byte[16];
            int n = s.getInputStream().read(buf);
            return n > 0 && new String(buf, 0, n, StandardCharsets.UTF_8).contains("PONG");
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean canHandshakeAdb(String host) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, ADB_PORT), 250);
            s.setSoTimeout(500);
            writeMsg(s.getOutputStream(), A_CNXN, A_VERSION, MAX_PAYLOAD, "host::velora\0".getBytes());
            int[] h = readHeader(s.getInputStream());
            return h[0] == A_CNXN || h[0] == A_AUTH;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** Fast check to see if DebloatDaemon (localhost:5556) is alive. */
    public static boolean isDaemonRunning() {
        return canPingDaemon();
    }

    /** Fast check to see if Developer ADB debugging is enabled in Settings.Global. */
    public static boolean isAdbEnabled(Context context) {
        try {
            return android.provider.Settings.Global.getInt(
                    context.getContentResolver(), android.provider.Settings.Global.ADB_ENABLED, 0) != 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** Fast check to see if privileged execution is available via daemon (5556) or ADB (5555). */
    public static boolean isAdbRunning() {
        if (canPingDaemon()) return true;
        if (canHandshakeAdb(HOST)) return true;
        String lan = getLocalIpv4();
        return lan != null && canHandshakeAdb(lan);
    }

    /** True when local adbd:5555 accepted TCP but reset CNXN (Fire OS 8 self-ADB firewall/patch). */
    public static boolean isLocalAdbBlocked() {
        return localAdbBlocked;
    }

    /** Short diagnosis when neither DebloatDaemon (5556) nor ADB (5555) accepts commands. */
    public static String diagnoseUnavailable(Context context) {
        if (!isAdbEnabled(context)) return "Developer ADB debugging is off";
        if (awaitingAuth) return "Accept 'Always allow' ADB prompt on TV";
        if (localAdbBlocked) return "Fire OS blocks self-ADB · run ./wake-daemon.sh";
        if (getLocalIpv4() == null && !canHandshakeAdb(HOST)) return "Connect Wi-Fi to wake daemon";
        return "Daemon asleep · OK to wake";
    }

    private static String daemonStartCommand(Context context) {
        String pkg = context.getPackageName();
        return "(echo PING | toybox nc -w 1 " + HOST + " " + DAEMON_PORT + " 2>/dev/null | grep -q PONG) || "
                + "(CLASSPATH=$(pm path " + pkg + " | head -n1 | sed 's/^package://') "
                + "setsid nohup app_process / com.bhuvan.velora.DebloatDaemon </dev/null >/dev/null 2>&1 &)";
    }

    /**
     * Ensures DebloatDaemon (shell UID 2000 on 127.0.0.1:5556) is running, bootstrapping it over ADB TCP (5555)
     * when Fire OS has rebooted or killed the daemon. Safe to call off the main thread.
     */
    public static synchronized boolean ensureDaemon(Context context) {
        Context app = context.getApplicationContext();
        if (canPingDaemon()) {
            awaitingAuth = false;
            compileProfileIfNeeded(app);
            return true;
        }
        if (!isAdbEnabled(app)) return false;
        try {
            execOverAdbWithFallback(app, daemonStartCommand(app));
            for (int i = 0; i < 10; i++) {
                if (canPingDaemon()) {
                    resumeUnavailableUntil = 0;
                    awaitingAuth = false;
                    Log.i(TAG, "DebloatDaemon started on localhost:" + DAEMON_PORT);
                    Debloat.reapplyAfterBootIfNeeded(app);
                    compileProfileIfNeeded(app);
                    return true;
                }
                Thread.sleep(75);
            }
        } catch (Exception e) {
            Log.d(TAG, "ensureDaemon could not start daemon: " + e.getMessage());
        }
        return canPingDaemon();
    }

    /** Compiles the app with speed-profile once per versionCode when DebloatDaemon is running (helps sideloaded APKs). */
    private static void compileProfileIfNeeded(Context app) {
        try {
            int versionCode = app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionCode;
            android.content.SharedPreferences prefs = app.getSharedPreferences("adb_meta", Context.MODE_PRIVATE);
            if (prefs.getInt("compiled_vc", -1) == versionCode) return;
            prefs.edit().putInt("compiled_vc", versionCode).apply();
            Work.io().execute(() -> {
                try {
                    exec(app, "cmd package compile -m speed-profile " + app.getPackageName());
                    Log.i(TAG, "Triggered speed-profile compile for versionCode " + versionCode);
                } catch (Exception e) {
                    Log.d(TAG, "speed-profile compile skipped: " + e.getMessage());
                }
            });
        } catch (Exception e) {
            Log.d(TAG, "speed-profile compile skipped: " + e.getMessage());
        }
    }

    /** Fire-and-forget daemon wake check/bootstrap (debounced when called opportunistically). */
    public static void ensureDaemonAsync(Context context) {
        ensureDaemonAsync(context, false, null);
    }

    public static void ensureDaemonAsync(Context context, boolean force, java.util.function.Consumer<Boolean> onDone) {
        final Context app = context.getApplicationContext();
        long now = android.os.SystemClock.elapsedRealtime();
        if (!force && now - lastEnsureAttemptAt < ENSURE_COOLDOWN_MS) {
            if (onDone != null) DAEMON_POOL.execute(() -> onDone.accept(canPingDaemon()));
            return;
        }
        lastEnsureAttemptAt = now;
        DAEMON_POOL.execute(() -> {
            boolean ok = ensureDaemon(app);
            if (onDone != null) onDone.accept(ok);
        });
    }

    private static volatile long resumeUnavailableUntil;
    private static final java.util.concurrent.ExecutorService RESUME_POOL = Work.single("AdbResume");

    /**
     * Asks the shell daemon (if it's running) to resume app switches, so an activity Velora just started from the
     * background after Home isn't held in Fire OS's 5-second app-switch queue. Fire and forget; a missing daemon is
     * remembered for 30 s so Home isn't slowed by connection attempts.
     */
    public static void resumeAppSwitchesAsync() {
        if (android.os.SystemClock.elapsedRealtime() < resumeUnavailableUntil) return;
        RESUME_POOL.execute(() -> {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(HOST, DAEMON_PORT), 200);
                s.setSoTimeout(1000);
                s.getOutputStream().write("RESUME\n".getBytes(StandardCharsets.UTF_8));
                s.getOutputStream().flush();
                byte[] b = new byte[64];
                s.getInputStream().read(b);
            } catch (Exception e) {
                resumeUnavailableUntil = android.os.SystemClock.elapsedRealtime() + 30000;
            }
        });
    }

    /**
     * Executes a shell command and returns stdout/stderr.
     */
    public static String exec(Context context, String command) throws Exception {
        // Try local privileged daemon first (port 5556)
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(HOST, DAEMON_PORT), 1500);
            s.setSoTimeout(35000);
            OutputStream out = s.getOutputStream();
            out.write(("EXEC:" + command + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();

            ByteArrayOutputStream result = new ByteArrayOutputStream();
            InputStream in = s.getInputStream();
            byte[] buf = new byte[2048];
            int r;
            while ((r = in.read(buf)) != -1) {
                result.write(buf, 0, r);
            }
            return result.toString("UTF-8");
        } catch (Exception daemonEx) {
            Log.d(TAG, "Daemon on 5556 not active (" + daemonEx.getMessage() + "), trying direct ADB...");
        }

        // Direct ADB protocol on port 5555 (loopback first, then LAN IP fallback if loopback is firewalled)
        String result = execOverAdbWithFallback(context, command);
        // If we fell back to ADB TCP because DebloatDaemon wasn't up, revive it in the background too.
        ensureDaemonAsync(context, true, null);
        return result;
    }

    private static boolean isCnxnReset(Exception e) {
        String msg = e.getMessage();
        return msg != null && msg.contains("@ CNXN:")
                && (msg.contains("Broken pipe") || msg.contains("Connection reset") || msg.contains("EOF"));
    }

    private static String execOverAdbWithFallback(Context context, String command) throws Exception {
        try {
            String out = execOverAdb(context, HOST, command);
            localAdbBlocked = false;
            return out;
        } catch (Exception loEx) {
            if (isCnxnReset(loEx)) localAdbBlocked = true;
            Log.d(TAG, "ADB on " + HOST + " failed: " + loEx.getMessage());
            String lan = getLocalIpv4();
            if (lan == null) throw loEx;
            try {
                String out = execOverAdb(context, lan, command);
                localAdbBlocked = false;
                return out;
            } catch (Exception lanEx) {
                if (isCnxnReset(lanEx)) localAdbBlocked = true;
                Log.w(TAG, "ADB on " + lan + " failed: " + lanEx.getMessage());
                throw new IOException(diagnoseUnavailable(context) + " (" + lanEx.getMessage() + ")", lanEx);
            }
        }
    }

    private static String execOverAdb(Context context, String targetHost, String command) throws Exception {
        KeyPair kp = getKeyPair(context);
        RSAPrivateKey priv = (RSAPrivateKey) kp.getPrivate();
        RSAPublicKey pub = (RSAPublicKey) kp.getPublic();
        String stage = "connect";

        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(targetHost, ADB_PORT), 4000);
            s.setSoTimeout(30000);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();

            // 1. Send CNXN
            stage = "CNXN";
            writeMsg(out, A_CNXN, A_VERSION, MAX_PAYLOAD, "host::velora\0".getBytes());
            int[] h = readHeader(in);
            byte[] payload = readPayload(in, h[3]);

            // 2. Handle AUTH if prompted
            if (h[0] == A_AUTH) {
                stage = "AUTH_SIG";
                Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
                cipher.init(Cipher.ENCRYPT_MODE, priv);
                byte[] input = new byte[ASN1_SHA1.length + payload.length];
                System.arraycopy(ASN1_SHA1, 0, input, 0, ASN1_SHA1.length);
                System.arraycopy(payload, 0, input, ASN1_SHA1.length, payload.length);
                byte[] sig = cipher.doFinal(input);

                writeMsg(out, A_AUTH, 2, 0, sig);
                h = readHeader(in);
                payload = readPayload(in, h[3]);

                if (h[0] == A_AUTH) {
                    stage = "AUTH_PUBKEY";
                    awaitingAuth = true;
                    byte[] pubBytes = toAndroidPubKey(pub);
                    writeMsg(out, A_AUTH, 3, 0, pubBytes);
                    s.setSoTimeout(30000);
                    h = readHeader(in);
                    payload = readPayload(in, h[3]);
                    s.setSoTimeout(15000);
                }
            }
            awaitingAuth = false;

            if (h[0] != A_CNXN) {
                throw new IllegalStateException("ADB connection rejected at " + stage + ": 0x" + Integer.toHexString(h[0]));
            }

            // 3. Open shell stream
            stage = "OPEN";
            byte[] cmdBytes = ("shell:" + command + "\0").getBytes();
            writeMsg(out, A_OPEN, 1, 0, cmdBytes);
            h = readHeader(in);
            readPayload(in, h[3]);
            if (h[0] != A_OKAY) {
                throw new IllegalStateException("Failed to open shell stream: 0x" + Integer.toHexString(h[0]));
            }
            int remoteId = h[1];

            // 4. Read output stream until CLSE
            stage = "READ";
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            while (true) {
                h = readHeader(in);
                payload = readPayload(in, h[3]);
                if (h[0] == A_WRTE) {
                    result.write(payload);
                    writeMsg(out, A_OKAY, 1, remoteId, null);
                } else if (h[0] == A_CLSE) {
                    writeMsg(out, A_CLSE, 1, remoteId, null);
                    break;
                }
            }
            return result.toString("UTF-8");
        } catch (Exception e) {
            throw new IOException(targetHost + " @ " + stage + ": " + e.getMessage(), e);
        }
    }

    private static synchronized KeyPair getKeyPair(Context context) {
        if (cachedKeys != null) return cachedKeys;
        File keyFile = new File(context.getFilesDir(), "adb_key");
        try {
            if (keyFile.exists() && keyFile.length() > 0) {
                try (FileInputStream fis = new FileInputStream(keyFile)) {
                    byte[] b = new byte[(int) keyFile.length()];
                    int total = 0, read;
                    while (total < b.length && (read = fis.read(b, total, b.length - total)) != -1) {
                        total += read;
                    }
                    if (total == b.length) {
                        KeyFactory kf = KeyFactory.getInstance("RSA");
                        RSAPrivateKey priv = (RSAPrivateKey) kf.generatePrivate(new PKCS8EncodedKeySpec(b));
                        RSAPublicKey pub = (RSAPublicKey) kf.generatePublic(new RSAPublicKeySpec(priv.getModulus(), BigInteger.valueOf(65537)));
                        cachedKeys = new KeyPair(pub, priv);
                        return cachedKeys;
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to load ADB key, generating fresh pair: " + e);
        }
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048);
            cachedKeys = kpg.generateKeyPair();
            File tmp = new File(keyFile.getPath() + ".tmp");
            try {
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(cachedKeys.getPrivate().getEncoded());
                }
                if (!tmp.renameTo(keyFile)) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            } catch (IOException ioEx) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                Log.w(TAG, "Could not persist ADB key: " + ioEx.getMessage());
            }
            return cachedKeys;
        } catch (Exception ex) {
            throw new RuntimeException("Cannot create RSA keypair", ex);
        }
    }

    private static volatile byte[] cachedPubKeyBytes;

    private static byte[] toAndroidPubKey(RSAPublicKey pubKey) {
        byte[] hit = cachedPubKeyBytes;
        if (hit != null) return hit;
        BigInteger n = pubKey.getModulus();
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        long n0inv = r32.subtract(n.mod(r32).modInverse(r32)).longValue() & 0xffffffffL;
        BigInteger rr = BigInteger.ONE.shiftLeft(4096).mod(n);

        ByteBuffer buf = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(64);
        buf.putInt((int) n0inv);

        BigInteger temp = n;
        for (int i = 0; i < 64; i++) {
            buf.putInt(temp.intValue());
            temp = temp.shiftRight(32);
        }

        temp = rr;
        for (int i = 0; i < 64; i++) {
            buf.putInt(temp.intValue());
            temp = temp.shiftRight(32);
        }

        buf.putInt(pubKey.getPublicExponent().intValue());
        String b64 = Base64.encodeToString(buf.array(), Base64.NO_WRAP);
        byte[] out = (b64 + " velora@tv\0").getBytes();
        cachedPubKeyBytes = out;
        return out;
    }

    private static void writeMsg(OutputStream out, int cmd, int arg0, int arg1, byte[] data) throws IOException {
        int len = data == null ? 0 : data.length;
        int check = 0;
        if (data != null) {
            for (byte b : data) check += (b & 0xff);
        }
        ByteBuffer buf = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(cmd);
        buf.putInt(arg0);
        buf.putInt(arg1);
        buf.putInt(len);
        buf.putInt(check);
        buf.putInt(cmd ^ 0xffffffff);
        out.write(buf.array());
        if (data != null && len > 0) out.write(data);
        out.flush();
    }

    private static int[] readHeader(InputStream in) throws IOException {
        byte[] h = readBytes(in, 24);
        ByteBuffer buf = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        return new int[]{buf.getInt(), buf.getInt(), buf.getInt(), buf.getInt(), buf.getInt(), buf.getInt()};
    }

    private static byte[] readPayload(InputStream in, int length) throws IOException {
        if (length <= 0) return new byte[0];
        return readBytes(in, length);
    }

    private static byte[] readBytes(InputStream in, int length) throws IOException {
        byte[] b = new byte[length];
        int total = 0;
        while (total < length) {
            int count = in.read(b, total, length - total);
            if (count < 0) throw new EOFException("ADB stream closed early after " + total + "/" + length + " bytes");
            total += count;
        }
        return b;
    }
}
