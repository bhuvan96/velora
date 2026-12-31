package com.bhuvan.velora;

import android.Manifest;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.tv.TvInputInfo;
import android.media.tv.TvInputManager;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * System & Setup menus, Debloat UI, Bluetooth audio, Remote Keys, Keys & Location phone QR flow,
 * Updates, What's New, About, Support/Report dialogs, and device diagnostics.
 */
final class SystemMenus {
    private static final String TAG = "GlassHome";
    static final int REQ_BLUETOOTH = 7;
    static final int REQ_SETUP = 8;

    private static final String[] SETUP_PERMISSIONS = {
            Manifest.permission.ACCESS_FINE_LOCATION,
            "android.permission.READ_TV_LISTINGS"
    };
    private static final String NOTIFICATION_COMMAND =
            "adb shell cmd notification allow_listener com.bhuvan.velora/com.bhuvan.velora.WatchService";
    private static final String REPORT_URL = "https://github.com/bhuvan96/velora/issues/new?template=bug_report.yml";

    private final HomeActivity a;
    private boolean debloating;

    SystemMenus(HomeActivity activity) {
        this.a = activity;
    }

    // ---------------------------------------------------------------- keys and location

    void openKeysAndLocation(int focus) {
        a.beginMenu(a.settingsAt, "Keys and location");
        String tmdb = Keys.read(a, Keys.TMDB), area = Keys.read(a, Keys.LOCATION);
        String paste = "\n\nTip: Send from your phone (above) is easier, or the Google TV app's keyboard on your phone can paste it.";
        a.addRow("Send from your phone", "QR code", this::openPhonePage, true);
        a.addRow("TMDB key", tmdb == null ? "Not set" : Keys.masked(tmdb), () -> askText("TMDB key",
                "For the Trending and New picks. Free at themoviedb.org → Settings → API: the API Key or the API Read "
                        + "Access Token." + paste, null, true, tmdb != null, text -> saveKey(Keys.TMDB, "TMDB", text, 1)), true);
        String where = area == null ? "Not set" : area.matches("[-+0-9.,\\s]+") ? "Coordinates"
                : area.length() > 22 ? area.substring(0, 21) + "…" : area;
        a.addRow("Weather location", where,
                () -> askText("Weather location", "A town or area, like \"Camden, London\", or latitude,longitude, like "
                        + "\"51.54,-0.14\".", area, false, area != null, this::saveLocation), true);
        String regionOverride = a.prefs.getString("region", "IN");
        String currentCc = Region.country(a);
        a.addRow("Country", currentCc + (regionOverride != null && !regionOverride.isEmpty() ? "" : " (TV)"),
                () -> askText("Country", "Two-letter country code for picks, cricket and °C/°F (e.g. IN or US). "
                        + "Remove to follow the TV's time zone.", regionOverride != null && !regionOverride.isEmpty() ? regionOverride : currentCc,
                        false, regionOverride != null && !regionOverride.isEmpty(), this::saveRegion), true);
        a.showMenu(420);
        a.focusMenu(focus);
    }

    void askText(String title, String help, String current, boolean code, boolean canRemove, Consumer<String> onSave) {
        EditText field = new EditText(a);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | (code ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD : 0));
        if (current != null) {
            field.setText(current);
            field.setSelection(current.length());
        }
        FrameLayout box = new FrameLayout(a);
        box.setPadding(a.px(20), a.px(4), a.px(20), 0);
        box.addView(field);
        AlertDialog.Builder b = new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title).setMessage(help).setView(box)
                .setPositiveButton("Save", (d, w) -> onSave.accept(field.getText().toString().trim()))
                .setNegativeButton("Cancel", null);
        if (canRemove) b.setNeutralButton("Remove", (d, w) -> onSave.accept(""));
        AlertDialog dialog = b.create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        }
        dialog.show();
        field.requestFocus();
    }

    private void saveKey(String file, String service, String text, int row) {
        if (text.isEmpty()) {
            Keys.write(a, file, null);
            Toast.makeText(a, service + " key removed", Toast.LENGTH_SHORT).show();
            if (a.zone == HomeActivity.Z_MENU) openKeysAndLocation(row);
            return;
        }
        String key = text.replaceAll("\\s", "");
        Toast.makeText(a, "Checking the key with " + service + "…", Toast.LENGTH_SHORT).show();
        Work.io().execute(() -> {
            int result = Trending.check(key);
            a.runOnUiThread(() -> {
                if (result == Keys.REJECTED) {
                    Toast.makeText(a, service + " didn't accept that key, so it wasn't saved", Toast.LENGTH_LONG).show();
                    return;
                }
                if (!Keys.write(a, file, key)) {
                    Toast.makeText(a, "Couldn't save the key", Toast.LENGTH_SHORT).show();
                    return;
                }
                Toast.makeText(a, result == Keys.OK
                        ? "The key works. Picks arrive in a minute"
                        : "Couldn't reach " + service + " to check it. Saved; Velora will try it later", Toast.LENGTH_LONG).show();
                if (a.zone == HomeActivity.Z_MENU) openKeysAndLocation(row);
                a.refreshOnline();
            });
        });
    }

    private void saveLocation(String text) {
        if (!Keys.write(a, Keys.LOCATION, text)) {
            Toast.makeText(a, "Couldn't save the location", Toast.LENGTH_SHORT).show();
            return;
        }
        if (text.isEmpty()) {
            a.weatherLine = null;
            a.updateInfo();
        }
        Toast.makeText(a, text.isEmpty() ? "Weather location removed" : "Saved. The weather appears in a moment",
                Toast.LENGTH_SHORT).show();
        if (a.zone == HomeActivity.Z_MENU) openKeysAndLocation(2);
        a.refreshOnline();
    }

    private void saveRegion(String text) {
        String cc = text.trim().toUpperCase(Locale.ROOT);
        if (!cc.isEmpty() && !cc.matches("[A-Z]{2}")) {
            Toast.makeText(a, "Enter a two-letter country code like IN or US", Toast.LENGTH_SHORT).show();
            return;
        }
        a.prefs.edit().putString("region", cc).apply();
        if (!"New Releases".contentEquals(a.tabs[HomeActivity.TAB_INDIA].getText())) {
            a.tabs[HomeActivity.TAB_INDIA].setText("New Releases");
        }
        Toast.makeText(a, cc.isEmpty() ? "Following the TV's time zone" : "Country set to " + cc, Toast.LENGTH_SHORT).show();
        if (a.zone == HomeActivity.Z_MENU) openKeysAndLocation(3);
        a.refreshOnline();
    }

    AlertDialog showQrDialog(String title, String message, PhonePage page, TextView status, String initialStatus) {
        ImageView code = qrCode(page.url);
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(a.px(24), a.px(8), a.px(24), 0);
        box.addView(code, new LinearLayout.LayoutParams(a.px(180), a.px(180)));
        TextView where = new TextView(a);
        where.setText(page.url);
        where.setTextSize(12);
        where.setPadding(0, a.px(8), 0, 0);
        box.addView(where);
        status.setText(initialStatus);
        status.setPadding(0, a.px(6), 0, 0);
        box.addView(status);
        AlertDialog d = new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title)
                .setMessage(message)
                .setView(box)
                .setNegativeButton("Close", null)
                .setOnDismissListener(ignored -> page.close())
                .create();
        d.show();
        return d;
    }

    private void openPhonePage() {
        InetAddress lan = PhonePage.lanAddress(a);
        if (lan == null) {
            Toast.makeText(a, "The TV isn't on a home Wi-Fi or Ethernet network, so the phone can't reach it", Toast.LENGTH_LONG).show();
            return;
        }
        TextView status = new TextView(a);
        AlertDialog[] dialog = new AlertDialog[1];
        PhonePage page;
        try {
            page = new PhonePage(lan, PhonePage.Mode.KEYS, new PhonePage.Listener() {
                @Override public void checking() {
                    a.runOnUiThread(() -> status.setText("Checking with TMDB…"));
                }

                @Override public List<String> accept(Map<String, String> fields) {
                    List<String> lines = new ArrayList<>();
                    if (fields.containsKey("tmdb")) lines.add(acceptKey(Keys.TMDB, "TMDB", fields.get("tmdb")));
                    if (fields.containsKey("location")) lines.add(Keys.write(a, Keys.LOCATION, fields.get("location"))
                            ? "Weather location saved." : "Couldn't save the weather location.");
                    a.runOnUiThread(() -> {
                        if (dialog[0] != null) dialog[0].dismiss();
                        Toast.makeText(a, String.join("\n", lines), Toast.LENGTH_LONG).show();
                        if (a.zone == HomeActivity.Z_MENU) openKeysAndLocation(0);
                        a.refreshOnline();
                    });
                    return lines;
                }

                @Override public void closed(boolean expired) {
                    if (expired) a.runOnUiThread(() -> status.setText("This code has expired. Close it and open Send from your phone again."));
                }
            });
        } catch (java.io.IOException e) {
            Toast.makeText(a, "Couldn't open the page for your phone", Toast.LENGTH_SHORT).show();
            return;
        }
        dialog[0] = showQrDialog(
                "Send from your phone",
                "Scan this with your phone's camera (on the same Wi-Fi as the TV), then paste your TMDB key and weather area there.",
                page, status, "Waiting for your phone… The page works once, for 5 minutes.");
    }

    /** Opens a QR / LAN browser page to download or upload Velora settings backups. */
    void openBackupPage() {
        InetAddress lan = PhonePage.lanAddress(a);
        if (lan == null) {
            Toast.makeText(a, "The TV isn't on a home Wi-Fi or Ethernet network, so another device can't reach it", Toast.LENGTH_LONG).show();
            return;
        }
        TextView status = new TextView(a);
        AlertDialog[] dialog = new AlertDialog[1];
        PhonePage page;
        try {
            page = new PhonePage(lan, PhonePage.Mode.BACKUP, new PhonePage.Listener() {
                @Override public void checking() {
                    a.runOnUiThread(() -> status.setText("Restoring your backup…"));
                }

                @Override public byte[] exportBackup() {
                    try {
                        return Backup.exportJson(a).getBytes(StandardCharsets.UTF_8);
                    } catch (Exception e) {
                        Log.w(TAG, "backup export", e);
                        return null;
                    }
                }

                @Override public void onBackupDownloaded() {
                    a.runOnUiThread(() -> status.setText("Backup downloaded. You can still upload one here, or close this dialog."));
                }

                @Override public List<String> acceptBackup(String json) {
                    int n;
                    try {
                        n = Backup.importJson(a, json);
                    } catch (Exception e) {
                        a.runOnUiThread(() -> status.setText("That file wasn't a valid Velora backup."));
                        return Collections.singletonList("That wasn't a valid Velora backup JSON file.");
                    }
                    String msg = "Restored " + n + " setting" + (n == 1 ? "" : "s") + ".";
                    a.runOnUiThread(() -> {
                        if (dialog[0] != null) dialog[0].dismiss();
                        AppEntry.clearCache();
                        Toast.makeText(a, "Backup restored (" + n + " keys)", Toast.LENGTH_LONG).show();
                        a.recreate();
                    });
                    return Collections.singletonList(msg + " Reloading Velora now.");
                }

                @Override public void closed(boolean expired) {
                    if (expired) a.runOnUiThread(() -> status.setText("This code has expired. Close it and open Backup & restore again."));
                }
            });
        } catch (java.io.IOException e) {
            Toast.makeText(a, "Couldn't open the backup page", Toast.LENGTH_SHORT).show();
            return;
        }
        dialog[0] = showQrDialog(
                "Backup & restore",
                "Scan with your phone or open the link below on a computer on the same Wi-Fi to download or restore velora-backup.json.",
                page, status, "Waiting for your browser… Open for 5 minutes.");
    }

    /** Opens (or shows QR for) the on-demand Phone Web Remote &amp; Keyboard server. */
    void openPhoneRemote() {
        String url = PhoneRemote.start(a);
        if (url == null) {
            Toast.makeText(a, "The TV isn't on a home Wi-Fi or Ethernet network, so another device can't reach it", Toast.LENGTH_LONG).show();
            return;
        }
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(a.px(24), a.px(8), a.px(24), 0);
        box.addView(qrCode(url), new LinearLayout.LayoutParams(a.px(180), a.px(180)));
        TextView where = new TextView(a);
        where.setText(url);
        where.setTextSize(12);
        where.setPadding(0, a.px(8), 0, 0);
        box.addView(where);
        TextView hint = new TextView(a);
        hint.setText("D-pad navigates Velora. Home, Back, Media, Volume, Keyboard, Apps & Watchlist work anytime.");
        hint.setPadding(0, a.px(6), 0, 0);
        box.addView(hint);
        new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Phone remote active")
                .setMessage("Scan with your phone on the same Wi-Fi to use D-pad, keyboard, media controls, and Watchlist.")
                .setView(box)
                .setPositiveButton("Hide QR (keep active)", null)
                .setNegativeButton("Stop remote", (d, w) -> {
                    PhoneRemote.stop();
                    Toast.makeText(a, "Phone remote stopped", Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    ImageView qrCode(String text) {
        boolean[][] modules = Qr.encode(text);
        int quiet = 4, n = modules.length + 2 * quiet, scale = 8;
        int[] pixels = new int[n * n];
        Arrays.fill(pixels, 0xFFFFFFFF);
        for (int y = 0; y < modules.length; y++)
            for (int x = 0; x < modules.length; x++) if (modules[y][x]) pixels[(y + quiet) * n + x + quiet] = 0xFF000000;
        ImageView code = new ImageView(a);
        code.setImageBitmap(Bitmap.createScaledBitmap(Bitmap.createBitmap(pixels, n, n, Bitmap.Config.ARGB_8888), n * scale, n * scale, false));
        return code;
    }

    private String acceptKey(String file, String service, String text) {
        String key = text.replaceAll("\\s", "");
        int result = Trending.check(key);
        if (result == Keys.REJECTED) return service + " didn't accept that key, so it wasn't saved.";
        if (!Keys.write(a, file, key)) return "Couldn't save the " + service + " key.";
        return result == Keys.OK ? service + " key saved, and it works." : service + " key saved. The TV couldn't reach "
                + service + " to check it, so it'll try later.";
    }

    // ---------------------------------------------------------------- remote keys & bluetooth

    String remoteKeysLabel() {
        int n = RemoteKeys.all(a).size();
        return !SleepService.watchButtons(a) ? "Off" : n == 0 ? "On" : "On · " + n + " set";
    }

    void openRemoteKeys() {
        boolean on = SleepService.watchButtons(a);
        a.beginMenu(a.settingsAt, on ? "Remote keys  ·  On: Home goes straight to Velora. Some TVs then change volume one step per press"
                : "Remote keys  ·  Off: holding Volume works on every TV. Home shows Google TV for a moment first");
        a.addRow("Remote keys", on ? "On" : "Off", () -> {
            a.prefs.edit().putBoolean("remote_keys_on", !on).apply();
            SleepService.applyButtonWatching();
            openRemoteKeys();
        }, false);
        for (Map.Entry<Integer, String> e : RemoteKeys.all(a).entrySet()) {
            int code = e.getKey();
            String hold = RemoteKeys.holdAction(a, code);
            a.addRow(RemoteKeys.keyName(code), RemoteKeys.describe(a, e.getValue())
                    + (hold == null ? "" : "  ·  hold: " + RemoteKeys.describe(a, hold)), () -> openKeyActions(code), false);
        }
        a.addRow("Add a key", null, this::learnKey, false);
        a.showMenu(540);
    }

    private void learnKey() {
        if (!SleepService.isRunning()) { needsTurnOffSetup(); return; }
        if (!SleepService.watchButtons(a)) {
            a.prefs.edit().putBoolean("remote_keys_on", true).apply();
            SleepService.applyButtonWatching();
            Toast.makeText(a, "Remote keys are on. On some TVs, holding Volume then changes it one step per press",
                    Toast.LENGTH_LONG).show();
        }
        a.beginMenu(a.settingsAt, "Press the button on your remote");
        a.addRow("Waiting for a button…", "Back cancels", () -> { }, true);
        a.menuClosed = () -> { SleepService.learn(null); a.focusTop(a.settingsAt); };
        a.showMenu(360);
        SleepService.learn(code -> {
            if (a.zone == HomeActivity.Z_MENU) openKeyActions(code);
        });
    }

    private void openKeyActions(int code) {
        a.menuClosed = null;
        a.beginMenu(a.settingsAt, RemoteKeys.keyName(code) + "  ·  now: " + RemoteKeys.describe(a, RemoteKeys.action(a, code)));
        a.addRow("Open an app", null, () -> openKeyApps(code, false), false);
        a.addRow("Recent apps", null, () -> setKey(code, RemoteKeys.RECENTS), false);
        a.addRow("Velora", null, () -> setKey(code, RemoteKeys.HOME), false);
        a.addRow("Do nothing", null, () -> setKey(code, RemoteKeys.NONE), false);
        if (RemoteKeys.action(a, code) != null) {
            String hold = RemoteKeys.holdAction(a, code);
            a.addRow("When held", hold == null ? "same as a press" : RemoteKeys.describe(a, hold), () -> openHoldActions(code), false);
            a.addRow("Back to normal", null, () -> setKey(code, null), false);
        }
        a.showMenu(420);
    }

    private void openHoldActions(int code) {
        String hold = RemoteKeys.holdAction(a, code);
        a.beginMenu(a.settingsAt, "Hold " + RemoteKeys.keyName(code) + "  ·  now: " + (hold == null ? "same as a press" : RemoteKeys.describe(a, hold)));
        a.addRow("Open an app", null, () -> openKeyApps(code, true), false);
        a.addRow("Recent apps", null, () -> setHold(code, RemoteKeys.RECENTS), false);
        a.addRow("Velora", null, () -> setHold(code, RemoteKeys.HOME), false);
        if (hold != null) a.addRow("Same as a press", null, () -> setHold(code, null), false);
        a.showMenu(420);
    }

    private void openKeyApps(int code, boolean hold) {
        a.beginMenu(a.settingsAt, "Open which app?");
        for (AppEntry app : a.apps) if (!app.isVirtual()) a.addRow(app.label, null, () -> {
            if (hold) setHold(code, RemoteKeys.APP + app.pkg); else setKey(code, RemoteKeys.APP + app.pkg);
        }, false);
        a.showMenu(360);
    }

    private void setKey(int code, String action) {
        RemoteKeys.set(a, code, action);
        SleepService.applyButtonWatching();
        Toast.makeText(a, RemoteKeys.keyName(code) + ": " + RemoteKeys.describe(a, action), Toast.LENGTH_SHORT).show();
        openRemoteKeys();
    }

    private void setHold(int code, String action) {
        RemoteKeys.setHold(a, code, action);
        Toast.makeText(a, "Hold " + RemoteKeys.keyName(code) + ": " + (action == null ? "same as a press"
                : RemoteKeys.describe(a, action)), Toast.LENGTH_SHORT).show();
        openRemoteKeys();
    }

    void bluetoothStatus(Consumer<String> done) {
        if (!Bluetooth.allowed(a)) { done.accept(null); return; }
        if (!Bluetooth.on(a)) { done.accept("Off"); return; }
        List<BluetoothDevice> paired = Bluetooth.speakers(a);
        if (paired.isEmpty()) { done.accept("None paired"); return; }
        Bluetooth.audio(a, a2dp -> {
            for (BluetoothDevice d : paired) {
                if (Bluetooth.state(a2dp, d) == BluetoothProfile.STATE_CONNECTED) { done.accept(Bluetooth.name(d)); return; }
            }
            done.accept(paired.size() + " paired");
        });
    }

    void openBluetooth() {
        if (!Bluetooth.allowed(a)) {
            a.requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, REQ_BLUETOOTH);
            return;
        }
        if (Bluetooth.adapter(a) == null) {
            Toast.makeText(a, "This TV has no Bluetooth", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!Bluetooth.on(a)) {
            a.start(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
            return;
        }
        Bluetooth.audio(a, a2dp -> {
            List<BluetoothDevice> speakers = Bluetooth.speakers(a);
            a.beginMenu(HomeActivity.P_CONTROL, speakers.isEmpty() ? "Bluetooth  ·  no speakers or headphones paired"
                    : "Bluetooth  ·  OK connects or disconnects");
            for (BluetoothDevice d : speakers) {
                final View[] row = new View[1];
                row[0] = a.addRow(Bluetooth.name(d), btLabel(Bluetooth.state(a2dp, d)), () -> {
                    boolean connect = Bluetooth.state(a2dp, d) != BluetoothProfile.STATE_CONNECTED;
                    if (!Bluetooth.connect(a2dp, d, connect)) {
                        a.start(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
                        return;
                    }
                    HomeActivity.setStatus(row[0], connect ? "Connecting…" : "Disconnecting…");
                    watchBluetooth(row[0], a2dp, d, 0);
                }, true);
            }
            a.addRow("Pair a new device", null, () -> a.start(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)), false);
            a.showMenu(400);
        });
    }

    private void watchBluetooth(View row, BluetoothA2dp a2dp, BluetoothDevice d, int tries) {
        a.root.postDelayed(() -> {
            if (!row.isAttachedToWindow()) return;
            int st = Bluetooth.state(a2dp, d);
            boolean settling = st == BluetoothProfile.STATE_CONNECTING
                    || st == BluetoothProfile.STATE_DISCONNECTING;
            if (settling && tries < 10) { watchBluetooth(row, a2dp, d, tries + 1); return; }
            if (tries < 3 && !settling) {
                HomeActivity.setStatus(row, btLabel(st));
                watchBluetooth(row, a2dp, d, tries + 1);
                return;
            }
            HomeActivity.setStatus(row, btLabel(st));
        }, 1000);
    }

    private static String btLabel(int state) {
        switch (state) {
            case BluetoothProfile.STATE_CONNECTED: return "Connected";
            case BluetoothProfile.STATE_CONNECTING: return "Connecting…";
            case BluetoothProfile.STATE_DISCONNECTING: return "Disconnecting…";
            default: return "Not connected";
        }
    }

    void onRequestPermissionsResult(int req) {
        if (req == REQ_BLUETOOTH && Bluetooth.allowed(a)) openBluetooth();
        if (req == REQ_SETUP && !permissionsMissing()) a.recreate();
    }

    // ---------------------------------------------------------------- setup, network debugging, debloat

    private boolean permissionsMissing() {
        for (String p : SETUP_PERMISSIONS) if (a.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return true;
        return false;
    }

    boolean notificationAccess() {
        String on = Settings.Secure.getString(a.getContentResolver(), "enabled_notification_listeners");
        return on != null && on.contains(a.getPackageName() + "/");
    }

    private boolean notificationScreen() {
        return a.pm.resolveActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS), 0) != null;
    }

    private boolean notificationsDoable() { return notificationScreen() || ServiceRepair.canRepair(a); }

    private boolean allowNotifications() {
        if (!ServiceRepair.canRepair(a)) return false;
        String me = new ComponentName(a, WatchService.class).flattenToString();
        String on = Settings.Secure.getString(a.getContentResolver(), "enabled_notification_listeners");
        try {
            return Settings.Secure.putString(a.getContentResolver(), "enabled_notification_listeners",
                    on == null || on.isEmpty() ? me : on + ":" + me);
        } catch (SecurityException e) {
            return false;
        }
    }

    private void showNotificationCommand() {
        TextView cmd = new TextView(a);
        cmd.setText(NOTIFICATION_COMMAND);
        cmd.setTextSize(13);
        cmd.setTypeface(Typeface.MONOSPACE);
        cmd.setTextIsSelectable(true);
        cmd.setPadding(a.px(24), a.px(8), a.px(24), 0);
        new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Notification access")
                .setMessage("This TV's settings have no Notification access screen, so it can't be switched on here. "
                        + "It's optional: only Continue watching, Now playing and the update bell need it. From a computer "
                        + "connected with adb, this one command switches it on:")
                .setView(cmd)
                .setNegativeButton("Close", null)
                .show();
    }

    int setupMissing() {
        return (SleepService.isRunning() ? 0 : 1) + (notificationAccess() || !notificationsDoable() ? 0 : 1)
                + (permissionsMissing() ? 1 : 0);
    }

    void askPermissionsOnce() {
        if (!permissionsMissing() || a.prefs.getBoolean("setup_asked", false)) return;
        a.prefs.edit().putBoolean("setup_asked", true).apply();
        a.requestPermissions(SETUP_PERMISSIONS, REQ_SETUP);
    }

    void openFinishSetup() {
        a.beginMenu(a.settingsAt, "Finish setup");
        if (!SleepService.isRunning()) a.addRow("Home button", "Accessibility → Velora", () -> {
            Toast.makeText(a, "Switch on Velora here: it keeps the Home button on Velora", Toast.LENGTH_LONG).show();
            Intent i = new Intent().setClassName("com.android.tv.settings", "com.android.tv.settings.oemlink.AccessibilitySettingsActivity");
            if (a.pm.resolveActivity(i, 0) == null) i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            a.start(i);
        }, false);
        if (Build.VERSION.SDK_INT >= 33 && (!SleepService.isRunning() || !notificationAccess()))
            a.addRow("Switch greyed out?", "App info → Allow restricted settings", () -> {
                Toast.makeText(a, "Look for Allow restricted settings here. Not there? The README's Questions and fixes "
                        + "has the one command that allows it", Toast.LENGTH_LONG).show();
                a.start(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + a.getPackageName())));
            }, false);
        if (!notificationAccess() && notificationScreen()) a.addRow("Notification access", "Continue, Now playing, the bell", () -> {
            Toast.makeText(a, "Switch on Velora here", Toast.LENGTH_LONG).show();
            a.start(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
        }, false);
        else if (!notificationAccess() && ServiceRepair.canRepair(a)) a.addRow("Notification access", "OK switches it on", () ->
            Toast.makeText(a, allowNotifications() ? "Notification access is on: Continue fills in a moment"
                    : "Couldn't switch it on", Toast.LENGTH_LONG).show(), false);
        else if (!notificationAccess()) a.addRow("Notification access", "Optional · no switch on this TV", this::showNotificationCommand, true);
        if (permissionsMissing()) a.addRow("Wi-Fi name and Watch Next", "OK asks", () -> {
            a.closeMenu();
            a.requestPermissions(SETUP_PERMISSIONS, REQ_SETUP);
        }, false);
        if (a.menuItems.isEmpty()) a.addRow("All done", null, () -> { }, true);
        a.showMenu(420);
    }

    void checkNetworkDebugging(Consumer<String> done) {
        HomeActivity.background.execute(() -> {
            String st;
            if (Settings.Global.getInt(a.getContentResolver(), Settings.Global.ADB_ENABLED, 0) == 0) {
                st = "Off";
            } else {
                boolean listening;
                try (Socket sock = new Socket()) {
                    sock.connect(new InetSocketAddress("127.0.0.1", 5555), 400);
                    listening = true;
                } catch (Exception e) {
                    listening = false;
                }
                st = listening ? "On · port 5555" : "USB only";
            }
            final String r = st;
            a.runOnUiThread(() -> done.accept(r));
        });
    }

    void openNetworkDebugging() {
        a.beginMenu(a.settingsAt, "Network debugging lets a computer on your network control this TV");
        boolean on = Settings.Global.getInt(a.getContentResolver(), Settings.Global.ADB_ENABLED, 0) != 0;
        if (on && ServiceRepair.canRepair(a)) {
            a.addRow("Turn off", "computers lose access", () -> {
                try {
                    Settings.Global.putInt(a.getContentResolver(), Settings.Global.ADB_ENABLED, 0);
                    Toast.makeText(a, "Network debugging is off. Turn it on again in Developer options.", Toast.LENGTH_LONG).show();
                } catch (RuntimeException e) {
                    Log.w(TAG, "Couldn't turn off debugging: " + e);
                    a.start(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
                }
            }, false);
        }
        a.addRow("Developer options", null, () -> a.start(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)), false);
        a.showMenu(460);
    }

    private void runDebloatTask(View row, String busyText, Supplier<Debloat.Result> task, String toastPrefix) {
        if (debloating) return;
        debloating = true;
        HomeActivity.setStatus(row, busyText);
        Work.io().execute(() -> {
            Debloat.Result result = task.get();
            a.runOnUiThread(() -> {
                debloating = false;
                if (result.success) {
                    if (row.isAttachedToWindow()) HomeActivity.setStatus(row, result.summary);
                    Toast.makeText(a, toastPrefix + result.summary, Toast.LENGTH_LONG).show();
                    if (a.zone == HomeActivity.Z_MENU) {
                        int at = a.menuIdx;
                        openDebloatMenu();
                        a.focusMenu(Math.min(at, a.menuItems.size() - 1));
                    }
                } else {
                    String err = result.errorMessage != null ? result.errorMessage : "Failed";
                    if (row.isAttachedToWindow()) HomeActivity.setStatus(row, err);
                    Toast.makeText(a, err, Toast.LENGTH_LONG).show();
                }
            });
        });
    }

    private void scanBloatInto(View row) {
        HomeActivity.setStatus(row, "Scanning…");
        HomeActivity.background.execute(() -> {
            AdbClient.ensureDaemon(a);
            String summary = Debloat.scanLiveStatus(a);
            a.runOnUiThread(() -> { if (row.isAttachedToWindow()) HomeActivity.setStatus(row, summary); });
        });
    }

    private void refreshDaemonRow(View daemonRow, View scanRow) {
        HomeActivity.background.execute(() -> {
            boolean up = AdbClient.isDaemonRunning();
            if (up) {
                a.runOnUiThread(() -> { if (daemonRow.isAttachedToWindow()) HomeActivity.setStatus(daemonRow, "Active · localhost:5556"); });
                return;
            }
            a.runOnUiThread(() -> { if (daemonRow.isAttachedToWindow()) HomeActivity.setStatus(daemonRow, "Waking via ADB…"); });
            boolean revived = AdbClient.ensureDaemon(a);
            a.runOnUiThread(() -> {
                if (!daemonRow.isAttachedToWindow()) return;
                if (revived) {
                    HomeActivity.setStatus(daemonRow, "Active · localhost:5556");
                    scanBloatInto(scanRow);
                } else {
                    HomeActivity.setStatus(daemonRow, AdbClient.diagnoseUnavailable(a));
                }
            });
        });
    }

    void openDebloatMenu() {
        a.beginMenu(a.settingsAt, "Debloat & RAM optimizer");
        final View[] safeRow = new View[1];
        safeRow[0] = a.addRow("Safe debloat", Debloat.safeStatus(a),
                () -> runDebloatTask(safeRow[0], "Debloating TV…", () -> Debloat.runDebloat(a), "Debloated: "), true);
        final View[] deepRow = new View[1];
        deepRow[0] = a.addRow("Deep RAM cleaner", Debloat.deepRamStatus(a),
                () -> runDebloatTask(deepRow[0], "Reclaiming RAM & cache…", () -> Debloat.runDeepRamClean(a), "RAM cleaned: "), true);
        final View[] scanRow = new View[1];
        scanRow[0] = a.addRow("Live bloat status", "Scanning…", () -> scanBloatInto(scanRow[0]), true);
        final View[] daemonRow = new View[1];
        daemonRow[0] = a.addRow("Background daemon", "Checking…", () -> {
            HomeActivity.setStatus(daemonRow[0], "Waking via ADB…");
            AdbClient.ensureDaemonAsync(a, true, ok -> a.runOnUiThread(() -> {
                if (ok) {
                    if (daemonRow[0].isAttachedToWindow()) HomeActivity.setStatus(daemonRow[0], "Active · localhost:5556");
                    Debloat.reapplyAfterBootIfNeeded(a);
                    scanBloatInto(scanRow[0]);
                } else {
                    String diag = AdbClient.diagnoseUnavailable(a);
                    if (daemonRow[0].isAttachedToWindow()) HomeActivity.setStatus(daemonRow[0], diag);
                    if (AdbClient.isLocalAdbBlocked()) {
                        new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                .setTitle("Wake daemon after reboot")
                                .setMessage("Disabled apps and background restrictions stay active automatically across Fire TV reboots.\n\n"
                                        + "Fire OS 8 blocks apps on the TV from connecting to ADB (:5555) locally, so the RAM cleaner daemon cannot self-start on this model.\n\n"
                                        + "To wake it after a reboot, run ./wake-daemon.sh (or adb shell) from a Mac or PC once.")
                                .setPositiveButton("OK", null)
                                .show();
                    }
                }
            }));
        }, true);
        refreshDaemonRow(daemonRow[0], scanRow[0]);
        scanBloatInto(scanRow[0]);
        if (Debloat.isDebloated(a)) {
            final View[] restoreRow = new View[1];
            restoreRow[0] = a.addRow("Restore all", Debloat.restoreSubtitle(a),
                    () -> runDebloatTask(restoreRow[0], "Restoring apps…", () -> Debloat.restore(a), ""), true);
        }
        a.showMenu(560);
    }

    // ---------------------------------------------------------------- app updates, what's new, about & device helpers

    private String veloraUpdate() {
        return SelfUpdate.takesReleases(a) ? SelfUpdate.available(a) : null;
    }

    void onUpdates() {
        boolean any = !Updates.list().isEmpty() || veloraUpdate() != null;
        a.icons[HomeActivity.P_BELL].setVisibility(any ? View.VISIBLE : View.GONE);
        if (!any && a.zone == HomeActivity.Z_TOP && a.iconIdx == HomeActivity.P_BELL) a.focusTop(HomeActivity.P_CONTROL);
        if (!any && a.zone == HomeActivity.Z_MENU && a.menuAnchor == HomeActivity.P_BELL) a.closeMenu();
    }

    void addUpdatesRow() {
        final View[] up = new View[1];
        up[0] = a.addRow("Updates", SelfUpdate.summary(a), () -> SelfUpdate.checkAndInstall(a, st -> a.runOnUiThread(() -> {
            if (up[0].isAttachedToWindow()) HomeActivity.setStatus(up[0], st);
            onUpdates();
        })), true);
    }

    private String versionName() {
        try { return a.pm.getPackageInfo(a.getPackageName(), 0).versionName; }
        catch (PackageManager.NameNotFoundException e) { return ""; }
    }

    private View addNote(CharSequence text, float sizeSp) {
        View row = a.addRow("", null, () -> { }, true);
        row.setTag("note");
        TextView t = row.findViewById(R.id.input_label);
        t.setText(text);
        t.setSingleLine(false);
        t.setTextSize(sizeSp);
        t.setLineSpacing(0, 1.12f);
        row.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
        row.setPadding(row.getPaddingLeft(), a.px(6), row.getPaddingRight(), a.px(6));
        return row;
    }

    private void addMenuHeading(String text) {
        TextView h = new TextView(a);
        h.setText(text);
        h.setTextSize(14);
        h.setTextColor(a.theme.text);
        h.setTypeface(a.outfit(650));
        h.setPadding(a.px(14), a.px(14), a.px(14), a.px(2));
        a.menu.addView(h);
    }

    private TextView menuTitle(String text) {
        TextView t = new TextView(a);
        t.setText(text);
        t.setTextSize(21);
        t.setTextColor(a.theme.text);
        t.setTypeface(a.outfit(600));
        t.setPadding(a.px(14), a.px(10), a.px(14), a.px(8));
        a.menu.addView(t);
        return t;
    }

    private void openWhatsNew() {
        a.beginMenu(a.settingsAt, null);
        menuTitle("What's new in " + versionName());
        addUpdatesRow();
        List<WhatsNew.Section> all = WhatsNew.read(a);
        for (WhatsNew.Section sec : all) {
            addMenuHeading(sec.title);
            for (String it : sec.items) addNote(WhatsNew.styled(it), 14);
        }
        a.setFocus(null, 1f, 0);
        a.showMenu(400);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) a.menuScroll.getLayoutParams();
        lp.leftMargin = a.getResources().getDisplayMetrics().widthPixels - a.px(400);
        lp.topMargin = 0;
        lp.height = a.getResources().getDisplayMetrics().heightPixels;
        a.menuScroll.setLayoutParams(lp);
        float r = a.px(22);
        a.menuScroll.setBackground(a.glassSurface(a.menuScroll, new float[]{r, r, 0, 0, 0, 0, r, r}, true));
        a.menu.setPadding(a.px(18), a.px(22), a.px(18), a.px(22));
    }

    void showNewsCard() {
        if (!a.inFront || a.zone == HomeActivity.Z_MENU || a.moving || !WhatsNew.due(a, a.prefs)) return;
        List<String> items = WhatsNew.highlights(WhatsNew.read(a), 4);
        WhatsNew.markSeen(a, a.prefs);
        if (items.isEmpty()) return;
        a.beginMenu(HomeActivity.P_CONTROL, null);
        menuTitle("New in Velora " + versionName());
        for (String it : items) {
            TextView t = new TextView(a);
            t.setText(WhatsNew.styled("•  " + it));
            t.setTextSize(16);
            t.setTextColor(a.theme.text);
            t.setTypeface(a.outfit(400));
            t.setPadding(a.px(14), a.px(5), a.px(14), a.px(5));
            a.menu.addView(t);
        }
        View gap = new View(a);
        a.menu.addView(gap, new LinearLayout.LayoutParams(1, a.px(12)));
        a.addRow("Done", null, () -> { }, false);
        a.addRow("See all changes", null, () -> {
            openWhatsNew();
            a.menuClosed = () -> a.focusDock(a.dockIdx);
        }, false);
        a.setFocus(null, 1f, 0);
        a.menuClosed = () -> a.focusDock(a.dockIdx);
        a.menu.setPadding(a.px(16), a.px(16), a.px(16), a.px(12));
        a.showMenu(680);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) a.menuScroll.getLayoutParams();
        a.menu.measure(View.MeasureSpec.makeMeasureSpec(a.px(680), View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED);
        lp.leftMargin = (a.getResources().getDisplayMetrics().widthPixels - a.px(680)) / 2;
        lp.topMargin = Math.max(a.px(24), (a.getResources().getDisplayMetrics().heightPixels - a.menu.getMeasuredHeight()) / 2);
        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        a.menuScroll.setLayoutParams(lp);
    }

    void openUpdates() {
        List<Updates.Item> list = Updates.list();
        String mine = veloraUpdate();
        if (list.isEmpty() && mine == null) return;
        a.beginMenu(HomeActivity.P_BELL, "App updates");
        if (mine != null) {
            final View[] row = new View[1];
            row[0] = a.addRow("Velora " + mine, "OK installs", () -> SelfUpdate.checkAndInstall(a, st -> a.runOnUiThread(() -> {
                if (row[0].isAttachedToWindow()) HomeActivity.setStatus(row[0], st);
            })), true);
        }
        for (Updates.Item it : list) {
            String label = it.title.isEmpty() ? it.text : it.title;
            a.addRow(label, it.title.isEmpty() ? null : shorten(it.text, 34), () -> {
                try {
                    if (it.open != null) { it.open.send(); return; }
                } catch (Exception e) {
                    Log.w(TAG, "Couldn't open the update: " + e);
                }
                Intent store = a.pm.getLeanbackLaunchIntentForPackage("com.android.vending");
                if (store != null) a.start(store);
            }, false);
        }
        a.showMenu(480);
    }

    private static String shorten(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max - 1).trim() + "…";
    }

    void openAbout() {
        String version = "";
        try { version = " " + a.pm.getPackageInfo(a.getPackageName(), 0).versionName; } catch (PackageManager.NameNotFoundException ignored) { }
        a.beginMenu(a.settingsAt, "Velora" + version + "  ·  MIT License");
        String[][] credits = {
                {"Weather", "Open-Meteo.com (CC BY 4.0)"},
                {"Airport temperatures", "aviationweather.gov (NOAA)"},
                {"Cricket and football scores", "ESPN (public scoreboard)"},
                {"Code from", "tv-vibehack, CleanYourTV, Free My TV, Matinee, Luma, GlassLauncher"},
                {"Font", "Outfit (SIL OFL)"},
        };
        a.addRow("What's new", null, this::openWhatsNew, false);
        a.addRow("Made by", "bhuvan96", () -> { }, true);
        a.addRow("Source code", "github.com/bhuvan96/velora", () -> { }, true);
        a.addRow("Report a problem", "QR code", this::showReport, true);
        LinearLayout picks = (LinearLayout) a.addRow("Picks", null, () -> { }, true);
        ImageView logo = new ImageView(a);
        logo.setImageResource(R.drawable.tmdb_logo);
        logo.setContentDescription("TMDB");
        picks.addView(logo, picks.getChildCount() - 1, new LinearLayout.LayoutParams(a.px(123), a.px(16)));
        View notice = a.addRow("This application uses TMDB and the TMDB APIs but is not endorsed, certified, or otherwise "
                + "approved by TMDB.", null, () -> { }, true);
        TextView nt = notice.findViewById(R.id.input_label);
        nt.setSingleLine(false);
        nt.setMaxLines(3);
        nt.setTextSize(14);
        notice.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
        notice.setPadding(notice.getPaddingLeft(), a.px(8), notice.getPaddingRight(), a.px(8));
        for (String[] c : credits) a.addRow(c[0], c[1], () -> { }, true);
        String caption = a.bing.caption();
        if (a.prefs.getBoolean("bing_wallpaper", false) && caption != null) a.addRow("Wallpaper", "Bing: " + caption, () -> { }, true);
        a.showMenu(720);
    }

    private void showReport() {
        String version = "";
        try { version = a.pm.getPackageInfo(a.getPackageName(), 0).versionName; } catch (PackageManager.NameNotFoundException ignored) { }
        ActivityManager am = a.getSystemService(ActivityManager.class);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        String device = (Build.MODEL.toLowerCase(Locale.ROOT).startsWith(Build.MANUFACTURER.toLowerCase(Locale.ROOT)) ? ""
                : Build.MANUFACTURER + " ") + Build.MODEL;
        boolean tvDevice = hasInputs();
        String details = (tvDevice ? "TV" : "Box") + String.format(Locale.ROOT, ", %.1f GB RAM", mi.totalMem / 1073741824.0)
                + ", Accessibility " + (SleepService.isRunning() ? "On" : "Off")
                + ", Remote keys " + (SleepService.watchButtons(a) ? "On" : "Off") + (a.lite ? ", Lite effects" : "");
        String compact = (tvDevice ? "TV" : "Box") + String.format(Locale.ROOT, "_%.1fGB", mi.totalMem / 1073741824.0)
                + "_access-" + (SleepService.isRunning() ? "on" : "off") + "_keys-" + (SleepService.watchButtons(a) ? "on" : "off")
                + (a.lite ? "_lite" : "");
        String url = REPORT_URL + "&version=" + Uri.encode(version) + "&android=" + Uri.encode("Android " + Build.VERSION.RELEASE)
                + "&device=" + Uri.encode(device);
        if ((url + "&details=" + compact).length() <= 213) url += "&details=" + compact;
        if (url.length() > 213) url = REPORT_URL;
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(a.px(24), a.px(8), a.px(24), 0);
        box.addView(qrCode(url), new LinearLayout.LayoutParams(a.px(200), a.px(200)));
        TextView what = new TextView(a);
        what.setText(device + "  ·  Android " + Build.VERSION.RELEASE + "  ·  Velora " + version + "\n" + details);
        what.setTextSize(12);
        what.setGravity(Gravity.CENTER_HORIZONTAL);
        what.setPadding(0, a.px(8), 0, 0);
        box.addView(what);
        new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Report a problem")
                .setMessage("Scan this with your phone: it opens a bug report on GitHub with these details filled in. "
                        + "Say what happened, and add a photo of the screen if you can.")
                .setView(box)
                .setNegativeButton("Close", null)
                .show();
    }

    private boolean hasInputs() {
        TvInputManager tim = a.getSystemService(TvInputManager.class);
        if (tim == null) return false;
        for (TvInputInfo i : tim.getTvInputList()) {
            if (i.getParentId() != null) continue;
            switch (i.getType()) {
                case TvInputInfo.TYPE_HDMI:
                case TvInputInfo.TYPE_COMPOSITE:
                case TvInputInfo.TYPE_COMPONENT:
                case TvInputInfo.TYPE_SCART:
                case TvInputInfo.TYPE_SVIDEO:
                case TvInputInfo.TYPE_VGA:
                    return true;
            }
        }
        return false;
    }

    String networkName() {
        ConnectivityManager cm = a.getSystemService(ConnectivityManager.class);
        NetworkCapabilities caps = cm == null ? null : cm.getNetworkCapabilities(cm.getActiveNetwork());
        if (caps == null) return "Offline";
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "Ethernet";
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "Connected";
        WifiManager wm = a.getApplicationContext().getSystemService(WifiManager.class);
        String ssid = wm == null || wm.getConnectionInfo() == null ? null : wm.getConnectionInfo().getSSID();
        if (ssid == null || ssid.equals("<unknown ssid>")) return "Wi-Fi";
        return ssid.replaceAll("^\"|\"$", "");
    }

    void openTvSettings() {
        Intent i = new Intent(Settings.ACTION_SETTINGS);
        if (a.pm.resolveActivity(i, 0) == null) {
            Intent tv = new Intent(Intent.ACTION_MAIN).setClassName("com.android.tv.settings", "com.android.tv.settings.MainSettings");
            if (a.pm.resolveActivity(tv, 0) != null) i = tv;
            else Toast.makeText(a, "This TV has no settings app Velora can open", Toast.LENGTH_SHORT).show();
        }
        a.start(i);
    }

    String sleepStatus() {
        int left = Sleep.minutesLeft(a);
        return left > 0 ? left + " min left" : "Off";
    }

    void needsTurnOffSetup() {
        Toast.makeText(a, "To turn the TV off, switch on \"" + a.getString(R.string.sleep_service_label)
                + "\" in Accessibility", Toast.LENGTH_LONG).show();
        a.closeMenu();
        Intent i = new Intent().setClassName("com.android.tv.settings", "com.android.tv.settings.oemlink.AccessibilitySettingsActivity");
        if (a.pm.resolveActivity(i, 0) == null) i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
        a.start(i);
    }

    String memoryLine() {
        StringBuilder b = new StringBuilder();
        try {
            StatFs fs = new StatFs(Environment.getDataDirectory().getPath());
            long free = fs.getAvailableBytes();
            b.append(free < 1_000_000_000L ? "⚠ " : "")
                    .append(String.format(Locale.getDefault(), "%.1f GB free", free / 1e9));
        } catch (RuntimeException ignored) { }
        ActivityManager am = a.getSystemService(ActivityManager.class);
        if (am != null) {
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            b.append(b.length() > 0 ? "  ·  " : "").append("RAM ").append(mi.availMem / (1024 * 1024)).append(" MB free");
        }
        return b.length() == 0 ? null : b.toString();
    }

    String ramFreeLabel() {
        ActivityManager am = a.getSystemService(ActivityManager.class);
        if (am == null) return null;
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        return (mi.availMem / (1024L * 1024L)) + " MB free";
    }

    /** Interactive Memory & Quick Boost sheet (zero-ADB gauges + quick reclaim; optional per-app bars via daemon). */
    void openMemorySheet(int anchor) {
        a.beginMenu(anchor, "Memory & boost");
        final int gen = a.menuGen;

        LinearLayout panel = new LinearLayout(a);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(a.px(14), a.px(4), a.px(14), a.px(10));

        MeterViews ramMeter = addMeterBar(panel, "RAM", 6, 0);
        MeterViews storageMeter = addMeterBar(panel, "Storage", 6, 10);
        refreshRamMeter(ramMeter);
        refreshStorageMeter(storageMeter);

        LinearLayout topAppsBox = new LinearLayout(a);
        topAppsBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams topLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        topLp.topMargin = a.px(12);
        topAppsBox.setVisibility(View.GONE);
        panel.addView(topAppsBox, topLp);

        a.menu.addView(panel);

        final View[] boostRow = new View[1];
        final boolean[] busy = {false};
        boostRow[0] = a.addRow("Free RAM now", "Closes idle background apps", () -> {
            if (busy[0]) return;
            busy[0] = true;
            HomeActivity.setStatus(boostRow[0], "Freeing…");
            a.reclaimBackgroundMemory((freedBytes, killedCount) -> {
                busy[0] = false;
                if (a.menuGen != gen || !boostRow[0].isAttachedToWindow()) return;
                refreshRamMeter(ramMeter);
                HomeActivity.setStatus(boostRow[0], freedBytes >= 1024L * 1024L
                        ? "+" + Debloat.formatBytes(freedBytes) + " freed"
                        : "Already clean");
                loadTopMemConsumers(topAppsBox, gen);
            });
        }, true);
        a.addRow("Open TV storage settings", null, () -> {
            if (!a.settings.openShortcut("storage")) a.start(new Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS));
        }, false);

        a.showMenu(430);
        loadTopMemConsumers(topAppsBox, gen);
    }

    private static final class MeterViews {
        final TextView value;
        final View track, fill;
        MeterViews(TextView value, View track, View fill) {
            this.value = value; this.track = track; this.fill = fill;
        }
    }

    private MeterViews addMeterBar(LinearLayout parent, String label, int barHeightDp, int topMarginDp) {
        LinearLayout head = new LinearLayout(a);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (topMarginDp > 0) hlp.topMargin = a.px(topMarginDp);

        TextView left = new TextView(a);
        left.setText(label);
        left.setTextSize(13);
        left.setTypeface(a.outfit(500));
        left.setTextColor(a.theme.text);
        head.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView right = new TextView(a);
        right.setTextSize(12);
        right.setTypeface(a.outfit(400));
        right.setTextColor(a.theme.text2);
        head.addView(right);
        parent.addView(head, hlp);

        FrameLayout track = new FrameLayout(a);
        int r = Math.max(2, barHeightDp / 2);
        track.setBackground(a.rounded(0x24FFFFFF, 0, r));
        View fill = new View(a);
        fill.setBackground(a.rounded(0xFF34C759, 0, r));
        track.addView(fill, new FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT));
        track.addOnLayoutChangeListener((v, l, t, rr, b, ol, ot, orr, ob) -> {
            Object tag = track.getTag();
            float frac = tag instanceof Float ? (Float) tag : 0f;
            layoutBarFill(track, fill, frac);
        });
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, a.px(barHeightDp));
        tlp.topMargin = a.px(5);
        parent.addView(track, tlp);
        return new MeterViews(right, track, fill);
    }

    private void updateMeterBar(MeterViews m, String text, float usedFraction, int color) {
        float frac = Math.max(0.03f, Math.min(1f, usedFraction));
        m.value.setText(text);
        m.track.setTag(frac);
        if (m.fill.getBackground() instanceof GradientDrawable) {
            ((GradientDrawable) m.fill.getBackground()).setColor(color);
        }
        layoutBarFill(m.track, m.fill, frac);
    }

    private static void layoutBarFill(View track, View fill, float frac) {
        int tw = track.getWidth(), th = track.getHeight();
        if (tw <= 0 || th <= 0) return;
        int w = Math.max(1, Math.round(tw * Math.max(0.03f, Math.min(1f, frac))));
        if (fill.getRight() != w || fill.getBottom() != th) {
            fill.getLayoutParams().width = w;
            fill.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(th, View.MeasureSpec.EXACTLY));
            fill.layout(0, 0, w, th);
        }
    }

    private void refreshRamMeter(MeterViews m) {
        ActivityManager am = a.getSystemService(ActivityManager.class);
        if (am == null) { m.value.setText("Unavailable"); return; }
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        float totalGb = mi.totalMem / 1073741824.0f;
        long availMb = mi.availMem / (1024L * 1024L);
        float used = mi.totalMem > 0 ? Math.max(0f, (mi.totalMem - mi.availMem) / (float) mi.totalMem) : 0f;
        int color = used > 0.85f ? 0xFFFF453A : used >= 0.70f ? 0xFFFF9F0A : 0xFF34C759;
        updateMeterBar(m, availMb + " MB free of " + String.format(Locale.US, "%.1f GB", totalGb), used, color);
    }

    private void refreshStorageMeter(MeterViews m) {
        try {
            StatFs fs = new StatFs(Environment.getDataDirectory().getPath());
            long total = fs.getTotalBytes(), avail = fs.getAvailableBytes();
            float used = total > 0 ? Math.max(0f, (total - avail) / (float) total) : 0f;
            int color = used > 0.85f ? 0xFFFF453A : used >= 0.70f ? 0xFFFF9F0A : 0xFF0A84FF;
            updateMeterBar(m, String.format(Locale.US, "%.1f GB free of %.1f GB", avail / 1e9, total / 1e9), used, color);
        } catch (RuntimeException ignored) {
            m.value.setText("Unavailable");
        }
    }

    private static final Pattern PSS_LINE = Pattern.compile("^\\s*([\\d,]+)K:\\s+([^\\s(:]+)(?::[^\\s(]+)?");

    private static final class ProcMem {
        final String pkg, label;
        final boolean userApp;
        long kb;
        ProcMem(String pkg, String label, boolean userApp, long kb) {
            this.pkg = pkg; this.label = label; this.userApp = userApp; this.kb = kb;
        }
    }

    private void loadTopMemConsumers(LinearLayout topAppsBox, int gen) {
        final Map<String, String> knownApps = new HashMap<>();
        for (AppEntry e : a.apps) {
            if (e.pkg != null && !e.isVirtual()) knownApps.put(e.pkg, e.label);
        }
        knownApps.put(a.getPackageName(), "Velora");

        HomeActivity.background.execute(() -> {
            if (!AdbClient.isDaemonRunning()) return;
            try {
                String rawOut = AdbClient.exec(a, "dumpsys meminfo");
                if (rawOut == null || rawOut.isEmpty()) return;
                int start = rawOut.indexOf("Total PSS by process:");
                if (start < 0) return;
                int nl = rawOut.indexOf('\n', start);
                if (nl < 0) return;
                int end = rawOut.indexOf("Total PSS by OOM", nl);
                String out = end > nl ? rawOut.substring(nl + 1, end) : rawOut.substring(nl + 1);
                Map<String, ProcMem> merged = new HashMap<>();
                for (String line : out.split("\n")) {
                    Matcher m = PSS_LINE.matcher(line);
                    if (!m.find()) continue;
                    long kb = Long.parseLong(m.group(1).replace(",", ""));
                    String proc = m.group(2);
                    ProcMem existing = merged.get(proc);
                    if (existing != null) {
                        existing.kb += kb;
                    } else {
                        String knownLabel = knownApps.get(proc);
                        boolean userApp = knownLabel != null;
                        String label = knownLabel != null ? knownLabel : proc;
                        if (knownLabel == null && proc.contains(".")) {
                            try {
                                ApplicationInfo ai = a.pm.getApplicationInfo(proc, 0);
                                boolean sys = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                                boolean updSys = (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
                                userApp = !sys || updSys;
                                CharSequence cl = ai.loadLabel(a.pm);
                                if (cl != null && cl.length() > 0) label = cl.toString();
                            } catch (PackageManager.NameNotFoundException ignored) { }
                        }
                        merged.put(proc, new ProcMem(proc, label, userApp, kb));
                    }
                }
                List<ProcMem> list = new ArrayList<>();
                for (ProcMem pmItem : merged.values()) {
                    if (pmItem.kb >= 15L * 1024L) list.add(pmItem);
                }
                if (list.isEmpty()) return;
                list.sort((x, y) -> Long.compare(y.kb, x.kb));
                if (list.size() > 5) list = new ArrayList<>(list.subList(0, 5));
                final List<ProcMem> top = list;
                final long maxKb = Math.max(1L, top.get(0).kb);

                a.runOnUiThread(() -> {
                    if (a.menuGen != gen || !topAppsBox.isAttachedToWindow()) return;
                    topAppsBox.removeAllViews();

                    LinearLayout legend = new LinearLayout(a);
                    legend.setOrientation(LinearLayout.HORIZONTAL);
                    TextView lTitle = new TextView(a);
                    lTitle.setText("Top processes");
                    lTitle.setTextSize(11.5f);
                    lTitle.setTypeface(a.outfit(500));
                    lTitle.setTextColor(a.theme.text2);
                    legend.addView(lTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                    TextView lKey = new TextView(a);
                    lKey.setText("Blue = apps · grey = system");
                    lKey.setTextSize(10.5f);
                    lKey.setTypeface(a.outfit(400));
                    lKey.setTextColor(a.theme.text2);
                    legend.addView(lKey);
                    topAppsBox.addView(legend);

                    for (ProcMem item : top) {
                        MeterViews row = addMeterBar(topAppsBox, "", 4, 6);
                        LinearLayout headRow = (LinearLayout) topAppsBox.getChildAt(topAppsBox.getChildCount() - 2);
                        TextView nameView = (TextView) headRow.getChildAt(0);
                        nameView.setText(item.label);
                        nameView.setTextSize(11.5f);
                        nameView.setSingleLine(true);
                        nameView.setEllipsize(TextUtils.TruncateAt.END);
                        row.value.setTextSize(11f);
                        int mb = Math.round(item.kb / 1024f);
                        updateMeterBar(row, mb + " MB", item.kb / (float) maxKb, item.userApp ? 0xFF4DA3FF : 0xFF7A7F8A);
                    }
                    topAppsBox.setVisibility(View.VISIBLE);
                    int screenH = a.getResources().getDisplayMetrics().heightPixels;
                    FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) a.menuScroll.getLayoutParams();
                    a.menu.measure(View.MeasureSpec.makeMeasureSpec(a.px(430), View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED);
                    int h = a.menu.getMeasuredHeight();
                    int room = screenH - lp.topMargin - a.px(24);
                    lp.height = h > room ? Math.max(a.px(120), room) : ViewGroup.LayoutParams.WRAP_CONTENT;
                    a.menuScroll.setLayoutParams(lp);
                });
            } catch (Exception e) {
                Log.w(TAG, "dumpsys meminfo parse failed: " + e.getMessage());
            }
        });
    }

    boolean isGoogleTvLauncher() {
        try {
            a.pm.getApplicationInfo("com.google.android.apps.tv.launcherx", 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    ResolveInfo otherHome() {
        ResolveInfo ri = a.pm.resolveActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                PackageManager.MATCH_DEFAULT_ONLY);
        if (ri == null || ri.activityInfo == null) return null;
        String p = ri.activityInfo.packageName;
        boolean system = (ri.activityInfo.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        return p.equals(a.getPackageName()) || p.equals("android") || system ? null : ri;
    }

    String currentHomeName() {
        ResolveInfo ri = a.pm.resolveActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                PackageManager.MATCH_DEFAULT_ONLY);
        return ri == null ? null : String.valueOf(ri.loadLabel(a.pm));
    }
}
