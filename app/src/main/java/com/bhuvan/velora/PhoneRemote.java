package com.bhuvan.velora;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.media.session.MediaController;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * On-demand LAN phone remote &amp; TV keyboard powered by {@link PhonePage} ({@link PhonePage.Mode#REMOTE}).
 *
 * <p>Consumes zero RAM, sockets, or wake locks when stopped, and shuts itself down after 2 hours of inactivity.
 * No ADB or background daemon is required.
 */
final class PhoneRemote {
    private static final String TAG = "GlassRemote";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final long APPS_CACHE_MS = 60_000L;
    private static volatile List<String> cachedApps;
    private static volatile long cachedAppsAt;
    private static volatile PhoneRemote active;

    private final Context app;
    private final PhonePage page;

    private PhoneRemote(Context app, InetAddress lan) throws java.io.IOException {
        this.app = app;
        this.page = new PhonePage(lan, PhonePage.Mode.REMOTE, new PhonePage.Listener() {
            @Override public void checking() { }

            @Override public byte[] remoteState() {
                return buildStateJsonObj(app).toString().getBytes(StandardCharsets.UTF_8);
            }

            @Override public byte[] remoteCmd(String body) {
                return handleCommand(app, body).getBytes(StandardCharsets.UTF_8);
            }

            @Override public void closed(boolean expired) {
                synchronized (PhoneRemote.class) {
                    if (active != null && active.page == page) active = null;
                }
                Log.i(TAG, expired ? "Phone remote expired after inactivity" : "Phone remote stopped");
            }
        });
    }

    /** Starts (or reuses) the LAN remote server and returns its local URL, or {@code null} offline. */
    static synchronized String start(Context c) {
        if (active != null && !active.page.isClosed()) return active.page.url;
        InetAddress lan = PhonePage.lanAddress(c);
        if (lan == null) return null;
        try {
            active = new PhoneRemote(c.getApplicationContext(), lan);
            Log.i(TAG, "Phone remote started: " + active.page);
            return active.page.url;
        } catch (Exception e) {
            Log.w(TAG, "Failed to start phone remote: " + e.getMessage());
            active = null;
            return null;
        }
    }

    static synchronized void stop() {
        PhoneRemote cur = active;
        active = null;
        if (cur != null) cur.page.close();
    }

    static boolean isActive() {
        PhoneRemote cur = active;
        return cur != null && !cur.page.isClosed();
    }

    static String currentUrl() {
        PhoneRemote cur = active;
        return cur != null && !cur.page.isClosed() ? cur.page.url : null;
    }

    private static List<String> videoAppsCached(Context c) {
        long now = System.currentTimeMillis();
        List<String> apps = cachedApps;
        if (apps != null && now - cachedAppsAt < APPS_CACHE_MS) return apps;
        List<String> fresh = WatchlistStore.installedVideoApps(c);
        cachedApps = fresh;
        cachedAppsAt = now;
        return fresh;
    }

    private static JSONObject buildStateJsonObj(Context c) {
        JSONObject out = new JSONObject();
        try {
            android.app.Activity act = TvUi.active();
            out.put("onHome", act != null);
            out.put("screen", TvUi.screenLabel(act));
            out.put("accessibility", SleepService.isRunning());
            out.put("watchlistCount", WatchlistStore.count(c));

            MediaController mc = NowPlaying.current(c);
            JSONObject media = new JSONObject();
            media.put("active", mc != null);
            if (mc != null) {
                media.put("playing", NowPlaying.playing(mc));
                media.put("title", NowPlaying.title(mc));
                media.put("artist", NowPlaying.artist(mc));
            }
            out.put("media", media);

            JSONArray apps = new JSONArray();
            List<String> videoPkgs = videoAppsCached(c);
            for (int i = 0; i < Math.min(videoPkgs.size(), 10); i++) {
                String pkg = videoPkgs.get(i);
                JSONObject item = new JSONObject();
                item.put("pkg", pkg);
                item.put("label", Channels.label(c, pkg));
                apps.put(item);
            }
            out.put("apps", apps);
        } catch (Exception e) {
            Log.w(TAG, "state build failed: " + e.getMessage());
        }
        return out;
    }

    private static String withState(Context c, JSONObject res) {
        try {
            res.put("state", buildStateJsonObj(c));
        } catch (Exception ignored) { }
        return res.toString();
    }

    private static String handleCommand(Context c, String body) {
        JSONObject res = new JSONObject();
        try {
            JSONObject req = new JSONObject(body == null || body.isEmpty() ? "{}" : body);
            String cmd = req.optString("cmd", "");
            switch (cmd) {
                case "up":
                    return navKey(c, res, KeyEvent.KEYCODE_DPAD_UP);
                case "down":
                    return navKey(c, res, KeyEvent.KEYCODE_DPAD_DOWN);
                case "left":
                    return navKey(c, res, KeyEvent.KEYCODE_DPAD_LEFT);
                case "right":
                    return navKey(c, res, KeyEvent.KEYCODE_DPAD_RIGHT);
                case "ok":
                    return navKey(c, res, KeyEvent.KEYCODE_DPAD_CENTER);
                case "menu":
                    return navKey(c, res, KeyEvent.KEYCODE_MENU);
                case "back": {
                    if (runOnActive(a -> TvUi.dispatchKey(a, KeyEvent.KEYCODE_BACK))) {
                        res.put("ok", true);
                    } else if (SleepService.performGlobal(AccessibilityService.GLOBAL_ACTION_BACK)) {
                        res.put("ok", true);
                    } else {
                        res.put("ok", false);
                        res.put("note", "Enable Velora Accessibility for Back inside other apps.");
                    }
                    return withState(c, res);
                }
                case "home": {
                    boolean done = SleepService.performGlobal(AccessibilityService.GLOBAL_ACTION_HOME);
                    if (!done) {
                        Intent hi = new Intent(c, HomeActivity.class)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                        c.startActivity(hi);
                    }
                    res.put("ok", true);
                    return withState(c, res);
                }
                case "play_pause":
                    dispatchMediaKey(c, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
                    res.put("ok", true);
                    return withState(c, res);
                case "media_next":
                    dispatchMediaKey(c, KeyEvent.KEYCODE_MEDIA_NEXT);
                    res.put("ok", true);
                    return withState(c, res);
                case "media_prev":
                    dispatchMediaKey(c, KeyEvent.KEYCODE_MEDIA_PREVIOUS);
                    res.put("ok", true);
                    return withState(c, res);
                case "vol_up":
                    adjustVolume(c, AudioManager.ADJUST_RAISE);
                    res.put("ok", true);
                    return withState(c, res);
                case "vol_down":
                    adjustVolume(c, AudioManager.ADJUST_LOWER);
                    res.put("ok", true);
                    return withState(c, res);
                case "mute":
                    adjustVolume(c, AudioManager.ADJUST_TOGGLE_MUTE);
                    res.put("ok", true);
                    return withState(c, res);
                case "type": {
                    String text = req.optString("text", "").trim();
                    if (text.isEmpty()) {
                        res.put("ok", false);
                        res.put("error", "Type some text first.");
                        return withState(c, res);
                    }
                    boolean typed = SearchActivity.typeIfActive(text)
                            || runOnHome(a -> a.typeIntoFocus(text)) || SleepService.inputText(text);
                    res.put("ok", typed);
                    res.put("note", typed ? "Sent \"" + text + "\" to TV."
                            : "No focused text box found on screen. Try Search YouTube instead.");
                    return withState(c, res);
                }
                case "search_yt": {
                    String query = req.optString("text", "").trim();
                    if (query.isEmpty()) {
                        res.put("ok", false);
                        res.put("error", "Enter a search query first.");
                        return withState(c, res);
                    }
                    Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(WatchlistStore.youtubeSearchUri(query)))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    String ytPkg = WatchlistStore.preferredYouTubePackage(c);
                    if (ytPkg != null) view.setPackage(ytPkg);
                    c.startActivity(view);
                    res.put("ok", true);
                    res.put("note", "Searching YouTube for \"" + query + "\"");
                    return withState(c, res);
                }
                case "launch": {
                    String pkg = req.optString("pkg", "").trim();
                    PackageManager pm = c.getPackageManager();
                    Intent appIntent = pkg.isEmpty() ? null : pm.getLeanbackLaunchIntentForPackage(pkg);
                    if (appIntent == null && !pkg.isEmpty()) appIntent = pm.getLaunchIntentForPackage(pkg);
                    if (appIntent == null) {
                        res.put("ok", false);
                        res.put("error", "App not installed.");
                        return withState(c, res);
                    }
                    appIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    c.startActivity(appIntent);
                    res.put("ok", true);
                    res.put("note", "Opening " + Channels.label(c, pkg));
                    return withState(c, res);
                }
                case "watchlist_add": {
                    String title = req.optString("title", "").trim();
                    String url = req.optString("url", "").trim();
                    Trending.Pick added = WatchlistStore.addFromPhone(c, title, url);
                    if (added == null) {
                        res.put("ok", false);
                        res.put("error", "Enter a title or URL.");
                        return withState(c, res);
                    }
                    HomeActivity.notifyWatchlistChanged();
                    MAIN.post(() -> Toast.makeText(c, "Added \"" + added.title + "\" to Watchlist", Toast.LENGTH_SHORT).show());
                    res.put("ok", true);
                    res.put("note", "Saved \"" + added.title + "\" to TV Watchlist.");
                    return withState(c, res);
                }
                case "stop": {
                    Work.io().execute(() -> {
                        try { Thread.sleep(80); } catch (InterruptedException ignored) { }
                        stop();
                    });
                    res.put("ok", true);
                    res.put("note", "Stopping remote.");
                    return res.toString();
                }
                default:
                    res.put("ok", false);
                    res.put("error", "Unknown command: " + cmd);
                    return withState(c, res);
            }
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("error", e.getMessage() == null ? "Command failed" : e.getMessage());
            } catch (Exception ignored) { }
            return withState(c, res);
        }
    }

    private interface ActivityAction {
        boolean run(android.app.Activity a);
    }

    private interface HomeAction {
        boolean run(HomeActivity a);
    }

    private static boolean runOnActive(ActivityAction action) {
        android.app.Activity a = TvUi.active();
        if (a == null) return false;
        final boolean[] ok = {false};
        CountDownLatch latch = new CountDownLatch(1);
        MAIN.post(() -> {
            try {
                android.app.Activity cur = TvUi.active();
                if (cur != null) ok[0] = action.run(cur);
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(1500, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
        return ok[0];
    }

    private static boolean runOnHome(HomeAction action) {
        HomeActivity a = HomeActivity.active();
        if (a == null || !a.inFront) return false;
        final boolean[] ok = {false};
        CountDownLatch latch = new CountDownLatch(1);
        MAIN.post(() -> {
            try {
                HomeActivity cur = HomeActivity.active();
                if (cur != null && cur.inFront) ok[0] = action.run(cur);
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(1500, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
        return ok[0];
    }

    private static String navKey(Context c, JSONObject res, int keyCode) throws Exception {
        if (runOnActive(a -> TvUi.dispatchKey(a, keyCode))) {
            res.put("ok", true);
        } else {
            res.put("ok", false);
            res.put("note", "D-pad works inside Velora. Tap Home to return, or use Media, Volume & Apps.");
        }
        return withState(c, res);
    }

    private static void dispatchMediaKey(Context c, int keyCode) {
        AudioManager am = c.getSystemService(AudioManager.class);
        if (am == null) return;
        am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, keyCode));
        am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, keyCode));
    }

    private static void adjustVolume(Context c, int dir) {
        AudioManager am = c.getSystemService(AudioManager.class);
        if (am != null) am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI);
    }
}
