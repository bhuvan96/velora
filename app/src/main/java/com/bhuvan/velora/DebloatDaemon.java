package com.bhuvan.velora;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lightweight daemon running as UID 2000 (shell).
 * Listens on localhost:5556 to execute strictly allowlisted debloat, meminfo, permission,
 * and ART profile commands on Fire OS 8, where Amazon blocks loopback connections to adbd on port 5555.
 */
public final class DebloatDaemon {
    public static final int PORT = 5556;
    private static final String HOST = "127.0.0.1";
    private static final String VELORA_PKG = "com.bhuvan.velora";
    private static final int MAX_OUTPUT_BYTES = 8 * 1024 * 1024;
    private static final int WORKER_THREADS = 4;

    private static volatile Object activityTaskManager;

    /**
     * Calls IActivityTaskManager.resumeAppSwitches() (the shell holds STOP_APP_SWITCHES; an ordinary app can't).
     * After the Home button Fire OS stops app switches for up to 5 s, and Velora' startActivity() waits in the queue
     * until that time-out; resuming flushes the queue at once, so Velora comes up in tens of milliseconds.
     */
    private static String resumeAppSwitches() {
        try {
            Object atm = activityTaskManager;
            if (atm == null) {
                synchronized (DebloatDaemon.class) {
                    atm = activityTaskManager;
                    if (atm == null) {
                        Object binder = Class.forName("android.os.ServiceManager")
                                .getMethod("getService", String.class).invoke(null, "activity_task");
                        atm = Class.forName("android.app.IActivityTaskManager$Stub")
                                .getMethod("asInterface", android.os.IBinder.class).invoke(null, binder);
                        activityTaskManager = atm;
                    }
                }
            }
            atm.getClass().getMethod("resumeAppSwitches").invoke(atm);
            return "OK";
        } catch (Throwable t) {
            activityTaskManager = null;
            System.err.println("resumeAppSwitches failed: " + t);
            return "ERR " + t;
        }
    }

    /**
     * Pure-Java allowlist parser converting a single sub-command string into an exact argv array
     * with zero shell invocation. Returns {@code null} for any disallowed command, argument, or metacharacter.
     */
    static String[] parseAllowedCommand(String raw) {
        if (raw == null) return null;
        String cmd = raw.trim();
        if (cmd.isEmpty()) return null;
        for (int i = 0; i < cmd.length(); i++) {
            char ch = cmd.charAt(i);
            if (ch == '|' || ch == '&' || ch == '$' || ch == '`' || ch == '>' || ch == '<'
                    || ch == '\n' || ch == '\r' || ch == '\'' || ch == '"' || ch == '\\') {
                return null;
            }
        }
        String[] tok = cmd.split("\\s+");
        if (tok.length == 4 && "pm".equals(tok[0]) && "list".equals(tok[1]) && "packages".equals(tok[2])) {
            if ("-e".equals(tok[3]) || "-d".equals(tok[3])) {
                return new String[]{"pm", "list", "packages", tok[3]};
            }
            return null;
        }
        if (tok.length == 2 && "dumpsys".equals(tok[0]) && "meminfo".equals(tok[1])) {
            return new String[]{"dumpsys", "meminfo"};
        }
        if (tok.length == 3 && "pm".equals(tok[0]) && "trim-caches".equals(tok[1]) && "4G".equals(tok[2])) {
            return new String[]{"pm", "trim-caches", "4G"};
        }
        if (tok.length == 4 && "pm".equals(tok[0]) && "grant".equals(tok[1])
                && VELORA_PKG.equals(tok[2]) && "android.permission.READ_LOGS".equals(tok[3])) {
            return new String[]{"pm", "grant", VELORA_PKG, "android.permission.READ_LOGS"};
        }
        if (tok.length == 6 && "cmd".equals(tok[0]) && "package".equals(tok[1]) && "compile".equals(tok[2])
                && "-m".equals(tok[3]) && "speed-profile".equals(tok[4]) && VELORA_PKG.equals(tok[5])) {
            return new String[]{"cmd", "package", "compile", "-m", "speed-profile", VELORA_PKG};
        }
        if (tok.length == 5 && "pm".equals(tok[0]) && "disable-user".equals(tok[1])
                && "--user".equals(tok[2]) && "0".equals(tok[3]) && Debloat.isAllowedTarget(tok[4])) {
            return new String[]{"pm", "disable-user", "--user", "0", tok[4]};
        }
        if (tok.length == 3 && "pm".equals(tok[0]) && "enable".equals(tok[1]) && Debloat.isAllowedTarget(tok[2])) {
            return new String[]{"pm", "enable", tok[2]};
        }
        if (tok.length == 3 && "am".equals(tok[0]) && "force-stop".equals(tok[1]) && Debloat.isAllowedTarget(tok[2])) {
            return new String[]{"am", "force-stop", tok[2]};
        }
        if (tok.length == 6 && "cmd".equals(tok[0]) && "appops".equals(tok[1]) && "set".equals(tok[2])
                && Debloat.isAllowedTarget(tok[3])
                && ("RUN_IN_BACKGROUND".equals(tok[4]) || "RUN_ANY_IN_BACKGROUND".equals(tok[4]))
                && ("ignore".equals(tok[5]) || "allow".equals(tok[5]))) {
            return new String[]{"cmd", "appops", "set", tok[3], tok[4], tok[5]};
        }
        if (tok.length == 4 && "am".equals(tok[0]) && "set-standby-bucket".equals(tok[1])
                && Debloat.isAllowedTarget(tok[2])
                && ("rare".equals(tok[3]) || "active".equals(tok[3]))) {
            return new String[]{"am", "set-standby-bucket", tok[2], tok[3]};
        }
        return null;
    }

    static List<String[]> parseBatch(String batch) {
        if (batch == null) return null;
        String[] parts = batch.split(";");
        List<String[]> out = new ArrayList<>();
        for (String part : parts) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) continue;
            String[] argv = parseAllowedCommand(trimmed);
            if (argv == null) return null;
            out.add(argv);
        }
        return out.isEmpty() ? null : out;
    }

    private static void handleClient(Socket client) {
        try (Socket s = client) {
            s.setSoTimeout(45000);
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            OutputStream out = s.getOutputStream();
            String line = in.readLine();
            if (line == null) return;

            String trimmed = line.trim();
            if ("PING".equals(trimmed)) {
                out.write("PONG\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                return;
            }
            if ("RESUME".equals(trimmed)) {
                out.write((resumeAppSwitches() + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                return;
            }
            if (line.startsWith("EXEC:")) {
                List<String[]> commands = parseBatch(line.substring(5));
                if (commands == null) {
                    out.write("ERR disallowed command\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    return;
                }
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] b = new byte[4096];
                for (String[] argv : commands) {
                    Process p = new ProcessBuilder(argv).redirectErrorStream(true).start();
                    try (InputStream pin = p.getInputStream()) {
                        int r;
                        while ((r = pin.read(b)) != -1) {
                            if (buf.size() + r <= MAX_OUTPUT_BYTES) {
                                buf.write(b, 0, r);
                            } else if (buf.size() < MAX_OUTPUT_BYTES) {
                                buf.write(b, 0, MAX_OUTPUT_BYTES - buf.size());
                            }
                        }
                    }
                    p.waitFor();
                }
                out.write(buf.toByteArray());
                out.flush();
            }
        } catch (Exception e) {
            System.err.println("DebloatDaemon client error: " + e);
        }
    }

    public static void main(String[] args) {
        System.out.println("Starting Velora DebloatDaemon on " + HOST + ":" + PORT);
        ExecutorService workers = Executors.newFixedThreadPool(WORKER_THREADS, r -> {
            Thread t = new Thread(r, "DebloatDaemon-Worker");
            t.setDaemon(true);
            return t;
        });
        try (ServerSocket server = new ServerSocket()) {
            server.bind(new InetSocketAddress(HOST, PORT));
            System.out.println("DebloatDaemon active and listening!");
            while (true) {
                Socket client = server.accept();
                workers.execute(() -> handleClient(client));
            }
        } catch (Exception e) {
            e.printStackTrace();
        } finally {
            workers.shutdownNow();
        }
    }
}
