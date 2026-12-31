package com.bhuvan.velora;

import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Control Center, Velora Settings hub/submenus, live Weather/NowPlaying/Match/Continue/App menus,
 * Shortcuts picker, Dock Apps manager, Hidden Apps, Recent Apps, and Channels editor.
 */
final class SettingsMenus {
    private static final String TAG = "GlassHome";

    /** Control Center rows whose screen you can choose (Velora settings → Control Center shortcuts): key → row name. */
    private static final String[][] SHORTCUTS = {{"network", "Wi-Fi"}, {"bluetooth", "Bluetooth"},
            {"sound", "Sound output"}, {"storage", "Storage"}};
    /** Words that make a settings screen a likely match for each row, shown first in the list. */
    private static final String[][] SHORTCUT_WORDS = {{"wifi", "network", "internet", "ethernet"},
            {"bluetooth", "accessor", "remote"}, {"sound", "audio", "speaker", "display"}, {"storage", "memory"}};

    private final HomeActivity a;

    SettingsMenus(HomeActivity activity) {
        this.a = activity;
    }

    // ---------------------------------------------------------------- control center & settings hub

    void openControlCenter() {
        a.beginMenu(HomeActivity.P_CONTROL, "Control Center");
        if (a.serviceStopped) a.addRow("Fix Home and Turn off", "switch Velora off and on", () -> {
            Toast.makeText(a, "Velora → off, then on again", Toast.LENGTH_LONG).show();
            a.start(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        }, false);
        a.addRow("Velora settings", null, () -> openVeloraSettings(HomeActivity.P_CONTROL), false);
        a.addRow("System settings", null, a.systemMenus::openTvSettings, false);
        a.addRow("Wi-Fi", a.systemMenus.networkName(), () -> {
            if (!openShortcut("network")) a.start(new Intent(Settings.ACTION_WIFI_SETTINGS));
        }, false);
        final View[] bt = new View[1];
        bt[0] = a.addRow("Bluetooth", null, () -> {
            if (!openShortcut("bluetooth")) a.systemMenus.openBluetooth();
        }, false);
        a.systemMenus.bluetoothStatus(st -> { if (bt[0].isAttachedToWindow()) HomeActivity.setStatus(bt[0], st); });
        if (ScoreCard.pinnedId(a) != null) a.addRow("Unpin score", ScoreCard.pinnedName(a), () -> ScoreCard.unpin(a), false);
        int armed = SportsAlerts.isEnabled(a) ? SportsAlerts.watchedMatchCount(a) : 0;
        if (armed > 0) a.addRow("Sports alerts", armed + (armed == 1 ? " match armed" : " matches armed"),
                () -> openSmartAlertsMenu(HomeActivity.P_CONTROL), false);
        MediaController playing = NowPlaying.current(a);
        if (playing != null) a.addRow("Now playing", NowPlaying.title(playing), () -> openNowPlaying(playing), false);
        a.addRow("Search", "Live TV, movies, apps & YouTube", a::openSearch, false);
        a.addRow("Live TV", "Channels & guide", a::openLiveTv, false);
        a.addRow("Phone remote", PhoneRemote.isActive() ? "Active  ·  open QR or stop" : "Wi-Fi D-pad & keyboard",
                () -> a.systemMenus.openPhoneRemote(), false);
        if (a.weatherLine != null) a.addRow("Weather", a.weatherLine, () -> openWeather(false), false);
        a.addRow("Memory & boost", a.systemMenus.ramFreeLabel(), () -> a.systemMenus.openMemorySheet(HomeActivity.P_CONTROL), false);
        a.addRow("Clean view", "Back on dock", () -> a.root.post(a::enterCleanView), false);
        if (Sleep.SUPPORTED) {
            final View[] timer = new View[1];
            timer[0] = a.addRow("Sleep timer", a.systemMenus.sleepStatus(), () -> {
                if (!Sleep.available()) { a.systemMenus.needsTurnOffSetup(); return; }
                Sleep.cycle(a);
                HomeActivity.setStatus(timer[0], a.systemMenus.sleepStatus());
            }, true);
        }
        // The TV's own power menu, so it still asks before restarting.
        a.addRow("Restart…", null, () -> { if (!SleepService.powerMenu()) a.systemMenus.needsTurnOffSetup(); }, false);
        a.showMenu(390);
    }

    /** Velora settings: clean 5-category settings hub. */
    void openVeloraSettings(int anchor) {
        a.settingsAt = anchor;
        a.beginMenu(anchor, "Velora settings");
        int missing = a.systemMenus.setupMissing();
        if (missing > 0) a.addRow("Finish setup", missing + (missing == 1 ? " step left" : " steps left"), a.systemMenus::openFinishSetup, false);
        a.addRow("Appearance & Home", null, this::openAppearanceSettings, false);
        a.addRow("Sports & Content", scoresLabel(), this::openContentSettings, false);
        a.addRow("Remotes & Power", a.systemMenus.remoteKeysLabel(), this::openRemotePowerSettings, false);
        a.addRow("System & Tools", null, this::openSystemToolsSettings, false);
        a.systemMenus.addUpdatesRow();
        a.addRow("About", null, a.systemMenus::openAbout, false);
        a.showMenu(360);
    }

    private void openAppearanceSettings() {
        a.beginMenu(a.settingsAt, "Appearance & Home");
        a.addRow("Wallpaper", a.wallpaper.label(), a.wallpaper::openMenu, false);
        final View[] look = new View[1];
        look[0] = a.addRow("Wallpaper look", HomeActivity.WALLPAPER_DIM_LABELS[a.wallpaperDim()], () -> {
            int next = (a.wallpaperDim() + 1) % HomeActivity.WALLPAPER_DIM_LABELS.length;
            a.prefs.edit().putInt(HomeActivity.PREF_WALLPAPER_DIM, next).apply();
            HomeActivity.setStatus(look[0], HomeActivity.WALLPAPER_DIM_LABELS[next]);
            a.wallpaper.load();
        }, true);
        if (!a.lite) {
            final View[] dg = new View[1];
            dg[0] = a.addRow("Dock glass", FrostedGlass.DOCK_LABELS[a.dockGlassLevel()], () -> {
                int next = (a.dockGlassLevel() + 1) % FrostedGlass.DOCK_LABELS.length;
                a.prefs.edit().putInt(HomeActivity.PREF_DOCK_GLASS, next).apply();
                a.frostedGlass.setLevels(next, a.menuGlassLevel());
                HomeActivity.setStatus(dg[0], FrostedGlass.DOCK_LABELS[next]);
            }, true);
            final View[] mg = new View[1];
            mg[0] = a.addRow("Menu glass", FrostedGlass.MENU_LABELS[a.menuGlassLevel()], () -> {
                int next = (a.menuGlassLevel() + 1) % FrostedGlass.MENU_LABELS.length;
                a.prefs.edit().putInt(HomeActivity.PREF_MENU_GLASS, next).apply();
                a.frostedGlass.setLevels(a.dockGlassLevel(), next);
                HomeActivity.setStatus(mg[0], FrostedGlass.MENU_LABELS[next]);
            }, true);
        }
        final View[] dw = new View[1];
        dw[0] = a.addRow("Dock width", HomeActivity.DOCK_WIDTH_LABELS[a.dockWidthPreset()], () -> {
            int next = (a.dockWidthPreset() + 1) % HomeActivity.DOCK_WIDTH_LABELS.length;
            a.prefs.edit().putInt(HomeActivity.PREF_DOCK_WIDTH, next).apply();
            a.buildAppViews();
            HomeActivity.setStatus(dw[0], HomeActivity.DOCK_WIDTH_LABELS[next]);
        }, true);
        a.addRow("Dock apps", a.dockCount + " in the dock", this::openDockApps, false);
        final View[] ao = new View[1];
        ao[0] = a.addRow("All apps order", HomeActivity.APPS_ORDER[a.appsOrder()], () -> {
            int n = (a.appsOrder() + 1) % HomeActivity.APPS_ORDER.length;
            a.prefs.edit().putInt("apps_order", n).apply();
            HomeActivity.setStatus(ao[0], HomeActivity.APPS_ORDER[n]);
            a.reloadApps();
        }, true);
        final View[] fy = new View[1];
        fy[0] = a.addRow("For You", a.forYou ? "Shown" : "Hidden", () -> {
            a.forYou = !a.forYou;
            a.prefs.edit().putBoolean("for_you", a.forYou).apply();
            HomeActivity.setStatus(fy[0], a.forYou ? "Shown" : "Hidden");
            a.applyForYou();
            a.tabIdx = a.defaultTab();
            a.buildPicksRow(0);
            if (a.forYou) a.refreshOnline();
        }, true);
        int hiddenCount = a.hiddenApps().size();
        if (hiddenCount > 0) a.addRow("Hidden apps", String.valueOf(hiddenCount), this::openHiddenApps, false);
        a.showMenu(380);
    }

    private void openContentSettings() {
        a.beginMenu(a.settingsAt, "Sports & Content");
        final View[] sc = new View[1];
        sc[0] = a.addRow("Live scores", scoresLabel(), () -> {
            String[] order = {"both", "cricket", "football", "off"};
            String next = order[(Arrays.asList(order).indexOf(scores()) + 1) % order.length];
            a.prefs.edit().putString("scores", next).apply();
            HomeActivity.setStatus(sc[0], scoresLabel());
            a.updateScore();
            a.channelsUi.signature = "";
            a.channelsUi.show(a.appChannels);
            a.refreshOnline();
        }, true);
        if (!scores().equals("off") && !scores().equals("cricket")) a.addRow("Football leagues", a.football.leagues().size() + " on",
                () -> openFootballLeagues(0), false);
        a.addRow("Smart sports alerts", alertsSummary(), () -> openSmartAlertsMenu(a.settingsAt), false);
        if (a.forYou && !Trending.RADAR.equals(a.trending.source())) a.addRow("Picks languages", languagesLabel(), this::openPicksLanguages, false);
        a.addRow("Channels", null, this::openChannelsEditor, false);
        a.addRow("Keys and location", null, () -> a.systemMenus.openKeysAndLocation(0), false);
        a.showMenu(380);
    }

    void openRemotePowerSettings() {
        a.beginMenu(a.settingsAt, "Remotes & Power");
        a.addRow("Remote keys", a.systemMenus.remoteKeysLabel(), a.systemMenus::openRemoteKeys, false);
        a.powerOnRow = a.addRow("At power-on", wakeLabel(), () -> {
            if (!SleepService.isRunning()) { a.systemMenus.needsTurnOffSetup(); return; }
            openPowerOn();
        }, false);
        ResolveInfo other = a.systemMenus.otherHome();
        if (other != null) {
            String name = String.valueOf(other.loadLabel(a.pm));
            a.addRow("Home app", name, () -> {
                Toast.makeText(a, "Uninstall or disable " + name + " here, then press Home: Velora takes over",
                        Toast.LENGTH_LONG).show();
                a.start(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + other.activityInfo.packageName)));
            }, false);
        } else if (a.systemMenus.isGoogleTvLauncher()) {
            a.addRow("Home app", SleepService.isRunning() ? "Velora" : a.systemMenus.currentHomeName(), () -> {
                Toast.makeText(a, "To use another home screen, turn off Velora here. Turn it back on to come back to Velora",
                        Toast.LENGTH_LONG).show();
                Intent i = new Intent().setClassName("com.android.tv.settings", "com.android.tv.settings.oemlink.AccessibilitySettingsActivity");
                if (a.pm.resolveActivity(i, 0) == null) i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
                a.start(i);
            }, false);
        } else {
            a.addRow("Home app", a.systemMenus.currentHomeName(), () -> a.start(new Intent(Settings.ACTION_HOME_SETTINGS)), false);
        }
        a.showMenu(380);
    }

    private void openSystemToolsSettings() {
        a.beginMenu(a.settingsAt, "System & Tools");
        a.addRow("Debloat TV", Debloat.status(a), a.systemMenus::openDebloatMenu, false);
        a.addRow("Backup & restore", "Export or restore settings via QR", a.systemMenus::openBackupPage, true);
        a.addRow("Storage & memory", a.systemMenus.memoryLine(), () -> a.systemMenus.openMemorySheet(a.settingsAt), false);
        final View[] adb = new View[1];
        adb[0] = a.addRow("Network debugging", "Checking…", a.systemMenus::openNetworkDebugging, false);
        a.systemMenus.checkNetworkDebugging(st -> { if (adb[0].isAttachedToWindow()) HomeActivity.setStatus(adb[0], st); });
        a.showMenu(390);
    }

    // ---------------------------------------------------------------- weather, now playing, scores & languages

    /** The next hours, or the next days; OK on any row switches. */
    private void openWeather(boolean days) {
        List<String[]> rows = a.weather.forecast(days);
        a.beginMenu(HomeActivity.P_CONTROL, rows.isEmpty() ? "Weather  ·  the forecast arrives with the next update"
                : (days ? "Next days" : "Next hours") + "  ·  OK shows the " + (days ? "hours" : "days"));
        for (String[] r : rows) a.addRow(r[0], r[1], () -> openWeather(!days), false);
        a.showMenu(340);
    }

    /** The song (or show), its artwork and app, then Play or Pause, Next, Previous and Open. Follows the player live. */
    private void openNowPlaying(MediaController s) {
        a.beginMenu(HomeActivity.P_CONTROL, "Now playing  ·  " + appLabel(s.getPackageName()));
        LinearLayout head = new LinearLayout(a);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(a.px(14), a.px(4), a.px(14), a.px(10));
        ImageView art = new ImageView(a);
        art.setScaleType(ImageView.ScaleType.CENTER_CROP);
        art.setClipToOutline(true);
        art.setBackground(a.rounded(a.theme.menuStroke, 0, 10));
        head.addView(art, new LinearLayout.LayoutParams(a.px(64), a.px(64)));
        LinearLayout words = new LinearLayout(a);
        words.setOrientation(LinearLayout.VERTICAL);
        words.setPadding(a.px(14), 0, 0, 0);
        TextView title = menuText(17, a.theme.text, 600), artist = menuText(14, a.theme.text2, 400);
        words.addView(title);
        words.addView(artist);
        head.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        a.menu.addView(head);

        MediaController.TransportControls go = s.getTransportControls();
        View play = a.addRow("", null, () -> { if (NowPlaying.playing(s)) go.pause(); else go.play(); }, true);
        if (NowPlaying.can(s, PlaybackState.ACTION_SKIP_TO_NEXT)) a.addRow("Next", null, go::skipToNext, true);
        if (NowPlaying.can(s, PlaybackState.ACTION_SKIP_TO_PREVIOUS)) a.addRow("Previous", null, go::skipToPrevious, true);
        a.addRow("Open " + appLabel(s.getPackageName()), null, () -> {
            PendingIntent player = s.getSessionActivity();
            try {
                if (player != null) { player.send(); return; }
            } catch (PendingIntent.CanceledException ignored) { }
            Intent app = a.pm.getLeanbackLaunchIntentForPackage(s.getPackageName());
            if (app != null) a.start(app);
        }, false);

        Runnable fill = () -> {
            title.setText(NowPlaying.title(s));
            String artistName = NowPlaying.artist(s);
            artist.setText(artistName);
            artist.setVisibility(artistName.isEmpty() ? View.GONE : View.VISIBLE);
            art.setImageBitmap(NowPlaying.art(s));
            ((TextView) play.findViewById(R.id.input_label)).setText(NowPlaying.playing(s) ? "Pause" : "Play");
        };
        fill.run();
        MediaController.Callback follow = new MediaController.Callback() {
            @Override public void onMetadataChanged(MediaMetadata m) { update(); }
            @Override public void onPlaybackStateChanged(PlaybackState p) { update(); }
            @Override public void onSessionDestroyed() { if (head.isAttachedToWindow() && a.zone == HomeActivity.Z_MENU) a.closeMenu(); }
            private void update() {
                if (head.isAttachedToWindow()) fill.run(); else s.unregisterCallback(this);  // the menu moved on
            }
        };
        s.registerCallback(follow, new Handler(Looper.getMainLooper()));
        a.menuClosed = () -> { s.unregisterCallback(follow); a.focusTop(HomeActivity.P_CONTROL); };
        a.showMenu(380);
    }

    private TextView menuText(int sp, int color, int weight) {
        TextView t = new TextView(a);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setTypeface(a.outfit(weight));
        return t;
    }

    String appLabel(String pkg) {
        String custom = customName(pkg);
        if (custom != null) return custom;
        if (AppEntry.LIVE_TV.equals(pkg)) return "Live TV";
        try { return String.valueOf(a.pm.getApplicationLabel(a.pm.getApplicationInfo(pkg, 0))); }
        catch (PackageManager.NameNotFoundException e) { return pkg; }
    }

    /** Control Center → Live scores: "both" (the default), "cricket", "football" or "off". */
    String scores() { return a.prefs.getString("scores", "both"); }
    List<Cricket.Match> cricketShown() { return scores().equals("both") || scores().equals("cricket") ? a.matches : new ArrayList<>(); }
    List<Cricket.Match> footballShown() { return scores().equals("both") || scores().equals("football") ? a.footballMatches : new ArrayList<>(); }

    private String scoresLabel() {
        switch (scores()) {
            case "cricket": return "Cricket";
            case "football": return "Football";
            case "off": return "Off";
            default: return "Cricket and football";
        }
    }

    /** One row per league, On when it's shown; OK turns it on or off. Leaving the menu fetches the new set. */
    private void openFootballLeagues(int focus) {
        a.beginMenu(a.settingsAt, a.football.customLeagues() ? "Football leagues"
                : "Football leagues  ·  defaults for " + Region.name(Region.country(a)));
        List<String> on = a.football.leagues();
        for (String[] l : Football.LEAGUES) {
            final View[] row = new View[1];
            row[0] = a.addRow(l[1], on.contains(l[0]) ? "On" : null, () -> {
                a.football.toggle(l[0]);
                HomeActivity.setStatus(row[0], a.football.leagues().contains(l[0]) ? "On" : null);
                View heading = a.menu.getChildAt(0);
                if (heading instanceof TextView && !a.menuItems.contains(heading)) ((TextView) heading).setText("Football leagues");
            }, true);
        }
        if (a.football.customLeagues()) a.addRow("Back to the defaults", null, () -> {
            a.football.useDefaults();
            openFootballLeagues(0);
        }, true);
        a.menuClosed = () -> {
            HomeActivity.background.execute(() -> {
                List<Cricket.Match> saved = a.football.cached();
                a.runOnUiThread(() -> { a.onFootball(saved); a.refreshOnline(); });
            });
            a.focusTop(a.settingsAt);
        };
        a.showMenu(360);
        a.focusMenu(focus);
    }

    private String alertsSummary() {
        if (!SportsAlerts.isEnabled(a)) return "Off";
        int teams = SportsAlerts.favoriteTeams(a).size();
        int matches = SportsAlerts.watchedMatchCount(a);
        if (teams == 0 && matches == 0) return "Idle · 0 RAM";
        if (teams > 0 && matches > 0) return teams + " teams · " + matches + " armed";
        return teams > 0 ? teams + (teams == 1 ? " team auto-watched" : " teams auto-watched")
                : matches + (matches == 1 ? " match armed" : " matches armed");
    }

    /** Configures Smart Moments Sports Alerts (0 RAM when off/idle). */
    void openSmartAlertsMenu(int fromAnchor) {
        a.beginMenu(fromAnchor, "Smart sports alerts  ·  Silent corner pill");
        final View[] en = new View[1];
        en[0] = a.addRow("Smart alerts", SportsAlerts.isEnabled(a) ? "On" : "Off", () -> {
            boolean next = !SportsAlerts.isEnabled(a);
            SportsAlerts.setEnabled(a, next);
            HomeActivity.setStatus(en[0], next ? "On" : "Off");
        }, true);
        int teamCount = SportsAlerts.favoriteTeams(a).size();
        a.addRow("Favorite teams", teamCount == 0 ? "None · tap to pick" : teamCount + (teamCount == 1 ? " team" : " teams"),
                () -> openFavoriteTeamsMenu(fromAnchor, 0), false);
        int armed = SportsAlerts.watchedMatchCount(a);
        if (armed > 0) {
            a.addRow("Clear armed matches", armed + (armed == 1 ? " match" : " matches"), () -> {
                SportsAlerts.clearWatchedMatches(a);
                Toast.makeText(a, "Cleared armed match alerts", Toast.LENGTH_SHORT).show();
                openSmartAlertsMenu(fromAnchor);
            }, false);
        }
        a.addRow("Test sample alert", "Preview 8s corner pill", () -> {
            if (!SportsAlerts.showSampleAlert()) {
                Toast.makeText(a, "Needs Velora' Accessibility switch: Velora settings → Finish setup", Toast.LENGTH_LONG).show();
            }
        }, true);
        a.showMenu(390);
    }

    /** Multi-select list of favorite teams for automatic Smart Alerts whenever they play live. */
    private void openFavoriteTeamsMenu(int fromAnchor, int focus) {
        List<String> teams = SportsAlerts.teamChoices(a, a.matches, a.footballMatches);
        a.beginMenu(fromAnchor, "Favorite teams  ·  Auto-watch when playing");
        for (int i = 0; i < teams.size(); i++) {
            final String team = teams.get(i);
            final View[] row = new View[1];
            row[0] = a.addRow(team, SportsAlerts.isFavoriteTeam(a, team) ? "On" : null, () -> {
                boolean added = SportsAlerts.toggleFavoriteTeam(a, team);
                HomeActivity.setStatus(row[0], added ? "On" : null);
            }, true);
        }
        a.menuClosed = () -> openSmartAlertsMenu(fromAnchor);
        a.showMenu(380);
        if (focus > 0) a.focusMenu(focus);
    }

    String languagesLabel() {
        Set<String> chosen = a.trending.languages();
        if (chosen.isEmpty()) return "All";
        List<String> names = new ArrayList<>();
        for (String c : chosen) names.add(Trending.languageName(c));
        return String.join(", ", names);
    }

    private void openPicksLanguages() {
        List<String> codes = new ArrayList<>(a.trending.seenLanguages());
        for (String c : a.trending.languages()) if (!codes.contains(c)) codes.add(c);
        a.beginMenu(a.settingsAt, codes.isEmpty() ? "Picks languages  ·  they show after the picks first load"
                : "Picks languages  ·  OK on one to show only the ones you choose");
        List<View> rows = new ArrayList<>();
        Runnable mark = () -> {
            Set<String> chosen = a.trending.languages();
            HomeActivity.setStatus(rows.get(0), chosen.isEmpty() ? "On" : null);
            for (int i = 0; i < codes.size(); i++) HomeActivity.setStatus(rows.get(i + 1), chosen.contains(codes.get(i)) ? "On" : null);
        };
        rows.add(a.addRow("All languages", null, () -> {
            a.trending.setLanguages(new LinkedHashSet<>());
            mark.run();
            a.refreshOnline();
        }, true));
        for (String code : codes) rows.add(a.addRow(Trending.languageName(code), null, () -> {
            Set<String> chosen = a.trending.languages();
            if (!chosen.remove(code)) chosen.add(code);
            a.trending.setLanguages(chosen);
            mark.run();
            a.refreshOnline();
        }, true));
        mark.run();
        a.showMenu(380);
    }

    // ---------------------------------------------------------------- context menus, dock, hidden, recents

    /** Move, Uninstall (apps you installed only), App info. */
    void openAppMenu() {
        int ai = a.appIndex();
        if (ai < 0 || ai >= a.apps.size()) return;
        AppEntry app = a.apps.get(ai);
        final int z = a.zone, di = a.dockIdx, gi = a.gridIdx;
        View tile = z == HomeActivity.Z_DOCK ? a.dockTiles.get(di) : a.gridTiles.get(gi);
        a.beginMenu(HomeActivity.P_CONTROL, app.label);
        a.menuTile = tile;
        a.menuClosed = () -> { if (z == HomeActivity.Z_DOCK) a.focusDock(di); else a.focusGrid(gi); };
        boolean inDock = ai < a.dockCount, anyOutside = a.apps.size() > a.dockCount;
        if (!inDock) a.addRow("Add to dock", null, () -> a.addToDock(app.pkg), false);
        else if (anyOutside) a.addRow("Remove from dock", null, () -> a.removeFromDock(app.pkg), false);
        // A sorted All apps would put a moved app straight back, so there only the dock's apps move.
        if (inDock || a.appsOrder() == HomeActivity.ORDER_YOURS) a.addRow("Move", null, a::startMove, false);
        File own = AppEntry.customImage(app.pkg);
        a.addRow("Change image", own != null && own.isFile() ? "your picture" : null, () -> a.wallpaper.openTileImage(app.pkg), false);
        a.addRow("Rename", customName(app.pkg), () -> openRenameApp(app.pkg), false);
        a.addRow("Hide", null, () -> a.hideApp(app.pkg), false);
        if (!app.isVirtual()) {
            if (canUninstall(app.pkg)) {
                a.addRow("Uninstall", null, () -> a.start(new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + app.pkg))), false);
            }
            a.addRow("App info", null, () -> a.start(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + app.pkg))), false);
        }
        a.showMenu(240);
    }

    /** The focused Continue card (Continue tab or the Watch Next row), or null. */
    Trending.Pick continueCard() {
        Trending.Pick p = focusedPickCard();
        if (p == null) return null;
        if (a.zone == HomeActivity.Z_PICKS && a.tabIdx == 0) return p;
        if (a.zone == HomeActivity.Z_CHAN && a.chanIdx < a.chanRows.size()
                && Channels.WATCH_NEXT.equals(a.chanRows.get(a.chanIdx).key)) return p;
        return null;
    }

    /** Any focused pick or non-match channel card eligible for Hold OK / Menu actions. */
    Trending.Pick focusedPickCard() {
        if (a.zone == HomeActivity.Z_PICKS && !a.rowPicks.isEmpty()) {
            return a.rowPicks.get(Math.min(a.picksRow.anchor(), a.rowPicks.size() - 1));
        }
        if (a.zone == HomeActivity.Z_CHAN && a.chanIdx < a.chanRows.size()) {
            List<Trending.Pick> items = a.chanRows.get(a.chanIdx).items;
            if (!items.isEmpty()) {
                Trending.Pick p = items.get(Math.min(a.chanCol[a.chanIdx], items.size() - 1));
                return p.extra instanceof Cricket.Match ? null : p;
            }
        }
        return null;
    }

    /** The match card focus is on, in a score row or on the top-bar live-score pill. */
    Cricket.Match matchCard() {
        if (a.zone == HomeActivity.Z_TOP && a.iconIdx == HomeActivity.P_SCORE) return a.scoreMatch;
        if (a.zone != HomeActivity.Z_CHAN || a.chanIdx >= a.chanRows.size()) return null;
        List<Trending.Pick> items = a.chanRows.get(a.chanIdx).items;
        if (items.isEmpty()) return null;
        Object extra = items.get(Math.min(a.chanCol[a.chanIdx], items.size() - 1)).extra;
        return extra instanceof Cricket.Match ? (Cricket.Match) extra : null;
    }

    /** Pin a match over whatever is playing (ScoreCard), arm Smart alerts, and pick which corner it sits in. */
    void openMatchMenu() {
        Cricket.Match m = matchCard();
        if (m == null) return;
        final boolean onTopPill = a.zone == HomeActivity.Z_TOP;
        final int r = a.chanIdx, c = onTopPill ? 0 : Math.min(a.chanCol[r], a.chanCards.get(r).size() - 1);
        a.beginMenu(HomeActivity.P_CONTROL, m.t1 + " " + m.vs + " " + m.t2);
        a.menuTile = onTopPill ? a.score : a.chanCards.get(r).get(c);
        a.menuClosed = () -> { if (onTopPill) a.focusTop(HomeActivity.P_SCORE); else a.focusChan(r, c); };
        a.addRow("Full scorecard", m.football ? "Stats & summary" : "Batting, bowling & innings", () -> a.openScorecard(m), false);
        if (m.id.equals(ScoreCard.pinnedId(a))) {
            a.addRow("Unpin from TV", null, () -> ScoreCard.unpin(a), false);
        } else if (!m.ended) {
            a.addRow("Pin over TV", null, () -> {
                boolean on = ScoreCard.pin(a, m);
                Toast.makeText(a, on ? "It shows over your apps while you watch. Control Center unpins it"
                        : "This needs Velora' Accessibility switch: Velora settings → Finish setup", Toast.LENGTH_LONG).show();
            }, false);
        }
        if (!m.ended) {
            boolean armed = SportsAlerts.isMatchWatched(a, m);
            final View[] sa = new View[1];
            sa[0] = a.addRow("Smart alerts", armed ? "On" : "Off", () -> {
                if (!SleepService.isRunning()) {
                    Toast.makeText(a, "Needs Velora' Accessibility switch: Velora settings → Finish setup", Toast.LENGTH_LONG).show();
                    return;
                }
                boolean now = SportsAlerts.toggleMatch(a, m);
                HomeActivity.setStatus(sa[0], now ? "On" : "Off");
                Toast.makeText(a, now ? "Smart alerts armed for " + m.t1 + " " + m.vs + " " + m.t2
                        : "Smart alerts turned off for this match", Toast.LENGTH_SHORT).show();
            }, true);
        }
        final View[] corner = new View[1];
        corner[0] = a.addRow("Corner", ScoreCard.cornerName(a), () -> {
            ScoreCard.nextCorner(a);
            HomeActivity.setStatus(corner[0], ScoreCard.cornerName(a));
        }, true);
        a.showMenu(340);
    }

    /** Resume/Play, Save to or Remove from Watchlist, Continue controls, or Surprise me. */
    void openPickMenu() {
        Trending.Pick p = focusedPickCard();
        if (p == null) return;
        final int z = a.zone, anchor = a.picksRow.anchor(), r = a.chanIdx;
        final int c = z == HomeActivity.Z_CHAN ? Math.min(a.chanCol[r], a.chanCards.get(r).size() - 1) : 0;
        boolean inContinue = continueCard() != null;
        boolean inWatchlist = z == HomeActivity.Z_PICKS && a.tabIdx == HomeActivity.TAB_WATCHLIST;
        boolean saved = WatchlistStore.contains(a, p);
        a.beginMenu(HomeActivity.P_CONTROL, p.title);
        a.menuTile = z == HomeActivity.Z_PICKS ? a.picksRow.anchorCard() : a.chanCards.get(r).get(c);
        a.menuClosed = () -> { if (z == HomeActivity.Z_PICKS) a.focusPicks(anchor); else a.focusChan(r, c); };
        if (inContinue) a.addRow("Remove from Continue", null, () -> removeFromContinue(p), false);
        a.addRow(saved ? "Remove from Watchlist" : "Save to Watchlist",
                saved ? "Saved on this TV" : "Save for Watchlist tab", () -> {
            if (saved) {
                WatchlistStore.remove(a, p);
                Toast.makeText(a, "Removed from Watchlist", Toast.LENGTH_SHORT).show();
            } else {
                WatchlistStore.add(a, p);
                Toast.makeText(a, "Saved to Watchlist", Toast.LENGTH_SHORT).show();
            }
            a.refreshWatchlist();
        }, false);
        boolean resumable = inContinue && p.posMs >= 5_000;
        if ("note".equals(p.kind) && p.pkg == null && p.intentUri == null) {
            a.addRow("Find on TV", "Search YouTube or open an app", () -> openWatchNoteChooser(p), false);
        } else {
            a.addRow(resumable ? "Resume" : "Play", resumable ? "from " + clock(p.posMs) : null, () -> a.openPick(p), false);
        }
        // From the start: YouTube apps take a link without a position; elsewhere only the app knows where you were.
        if (resumable && "recent".equals(p.kind) && RecentStore.isYouTube(p.pkg)) {
            a.addRow("Play from beginning", null, () -> {
                RecentStore.resetPosition(a, p.pkg, p.title);
                p.posMs = 0;
                a.openPick(p);
            }, false);
        }
        if (inWatchlist && a.watchlistPicks.size() > 1) {
            a.addRow("Surprise me", "Pick a random saved title", () -> {
                Trending.Pick rnd = a.watchlistPicks.get(new java.util.Random().nextInt(a.watchlistPicks.size()));
                Toast.makeText(a, "Tonight: " + rnd.title, Toast.LENGTH_SHORT).show();
                a.openPick(rnd);
            }, false);
        }
        Intent app = p.pkg == null ? null : a.pm.getLeanbackLaunchIntentForPackage(p.pkg);
        if (app != null) a.addRow("Open " + Channels.label(a, p.pkg), null, () -> a.start(app), false);
        a.showMenu(360);
    }

    /** Chooser for title-only Watchlist entries sent from a phone or saved without a direct app link. */
    void openWatchNoteChooser(Trending.Pick p) {
        if (p == null || p.title == null) return;
        final int anchor = a.picksRow.anchor();
        final boolean onWatchlist = a.tabIdx == HomeActivity.TAB_WATCHLIST && a.zone == HomeActivity.Z_PICKS;
        a.beginMenu(HomeActivity.P_CONTROL, p.title);
        if (onWatchlist) {
            a.menuTile = a.picksRow.anchorCard();
            a.menuClosed = () -> { if (!a.rowPicks.isEmpty()) a.focusPicks(Math.min(anchor, a.rowPicks.size() - 1)); };
        }
        a.addRow("Search on YouTube", p.title, () -> {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(WatchlistStore.youtubeSearchUri(p.title)))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            String ytPkg = WatchlistStore.preferredYouTubePackage(a);
            if (ytPkg != null) i.setPackage(ytPkg);
            a.startFromTile(i);
        }, false);
        for (String pkg : WatchlistStore.installedVideoApps(a)) {
            Intent app = a.pm.getLeanbackLaunchIntentForPackage(pkg);
            if (app != null) a.addRow("Open " + Channels.label(a, pkg), "Open app",
                    () -> a.startFromTile(app), false);
        }
        a.addRow("Remove from Watchlist", null, () -> {
            WatchlistStore.remove(a, p);
            a.refreshWatchlist();
        }, false);
        a.showMenu(420);
    }

    private static String clock(long ms) {
        long s = ms / 1000, h = s / 3600, m = (s % 3600) / 60, sec = s % 60;
        return h > 0 ? String.format(Locale.US, "%d:%02d:%02d", h, m, sec) : String.format(Locale.US, "%d:%02d", m, sec);
    }

    static String continueKey(Trending.Pick p) {
        // Without the "· 12m left" part, which changes as you watch.
        return p.pkg + "\n" + p.title + "\n" + RecentStore.stripTimeLeft(p.meta);
    }

    private void removeFromContinue(Trending.Pick p) {
        if ("recent".equals(p.kind)) {
            RecentStore.remove(a, p.pkg, p.title);
        } else {
            Set<String> hidden = new HashSet<>(a.prefs.getStringSet("hidden_continue", Collections.emptySet()));
            hidden.add(continueKey(p));
            a.prefs.edit().putStringSet("hidden_continue", hidden).apply();
        }
        Log.i(TAG, "Removed from Continue: " + p.title);
        a.recentPicks = a.continuePicks(RecentStore.load(a), a.watchNextPicks);
        if (a.zone == HomeActivity.Z_PICKS && a.tabIdx == 0) {
            int anchor = Math.max(0, Math.min(a.picksRow.anchor(), a.recentPicks.size() - 1));
            a.buildPicksRow(anchor);
            if (!a.rowPicks.isEmpty()) a.focusPicks(Math.min(anchor, a.rowPicks.size() - 1)); else a.focusDock(a.dockIdx);
        } else if (a.tabIdx == 0) {
            a.buildPicksRow(0);
        }
        a.channelsUi.refocusNext = a.zone == HomeActivity.Z_CHAN;
        a.channelsUi.refresh();
    }

    String customName(String pkg) {
        if (pkg == null || a.prefs == null) return null;
        String n = a.prefs.getString("name_" + pkg, null);
        return n != null && !n.trim().isEmpty() ? n.trim() : null;
    }

    private String originalLabel(String pkg) {
        try {
            return String.valueOf(a.pm.getApplicationLabel(a.pm.getApplicationInfo(pkg, 0))).trim();
        } catch (PackageManager.NameNotFoundException e) {
            return pkg;
        }
    }

    private void openRenameApp(String pkg) {
        String custom = customName(pkg);
        String orig = originalLabel(pkg);
        a.systemMenus.askText("Rename " + orig, "Type a new name for this app on Home.",
                custom != null ? custom : orig, false, custom != null, text -> {
            String name = text.trim();
            if (name.isEmpty() || name.equals(orig)) {
                a.prefs.edit().remove("name_" + pkg).apply();
                Toast.makeText(a, orig + " has its original name again", Toast.LENGTH_SHORT).show();
            } else {
                a.prefs.edit().putString("name_" + pkg, name).apply();
                Toast.makeText(a, "Renamed to " + name, Toast.LENGTH_SHORT).show();
            }
            a.reloadApps();
            a.refreshWatchNext();
        });
    }

    String labelOf(String pkg) {
        AppEntry app = a.appFor(pkg);
        return app != null ? app.label : pkg;
    }

    private View tileOf(String pkg) {
        int i = a.indexOf(pkg);
        if (i < 0) return null;
        if (i < a.dockCount) return i < a.dockTiles.size() ? a.dockTiles.get(i) : null;
        return i - a.dockCount < a.gridTiles.size() ? a.gridTiles.get(i - a.dockCount) : null;
    }

    void anchorToApp(String pkg) {
        a.menuTile = tileOf(pkg);
        a.menuClosed = () -> {
            int i = a.indexOf(pkg);
            if (i >= 0 && i < a.dockCount) a.focusDock(i);
            else if (i >= a.dockCount) a.focusGrid(i - a.dockCount);
            else a.focusDock(a.dockIdx);
        };
    }

    private void openHiddenApps() {
        a.beginMenu(a.settingsAt, "Hidden apps  ·  OK shows it again");
        List<String> pkgs = new ArrayList<>(a.hiddenApps());
        List<String[]> rows = new ArrayList<>();
        for (String p : pkgs) {
            if (AppEntry.LIVE_TV.equals(p)) {
                rows.add(new String[]{p, appLabel(p)});
                continue;
            }
            try {
                a.pm.getApplicationInfo(p, 0);
                rows.add(new String[]{p, appLabel(p)});
            } catch (PackageManager.NameNotFoundException e) {
                a.setHidden(p, false);  // uninstalled since: forget it
            }
        }
        rows.sort((x, y) -> x[1].compareToIgnoreCase(y[1]));
        for (String[] r : rows) {
            final View[] row = new View[1];
            row[0] = a.addRow(r[1], "Hidden", () -> {
                boolean nowHidden = !a.hiddenApps().contains(r[0]);
                a.setHidden(r[0], nowHidden);
                HomeActivity.setStatus(row[0], nowHidden ? "Hidden" : "Shown");
                a.reloadApps();
            }, true);
        }
        if (rows.isEmpty()) a.addRow("No hidden apps", null, () -> { }, true);
        a.showMenu(360);
    }

    private boolean canUninstall(String pkg) {
        if (pkg.equals(a.getPackageName())) return false;
        try {
            int f = a.pm.getApplicationInfo(pkg, 0).flags;
            return (f & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) == 0;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    /** Control Center → Recent apps (or a remote button set to it). */
    void openRecents() {
        if (a.menuScroll.getVisibility() == View.VISIBLE) a.closeMenu();
        List<String> recent = RecentApps.list(a);
        a.beginMenu(HomeActivity.P_CONTROL, recent.isEmpty() ? "Recent apps" : "Recent apps  ·  newest first");
        int shown = 0;
        for (String pkg : recent) {
            Intent launch = a.pm.getLeanbackLaunchIntentForPackage(pkg);
            if (launch == null) launch = a.pm.getLaunchIntentForPackage(pkg);
            if (launch == null) continue;  // uninstalled since
            final Intent open = launch;
            AppEntry app = a.appFor(pkg);
            String label = app != null ? app.label : Channels.label(a, pkg);
            LinearLayout row = (LinearLayout) a.addRow(label, shown == 0 ? "last used" : null, () -> a.startFromTile(open), false);
            ImageView thumb = new ImageView(a);
            Drawable d = app != null ? app.banner(a.pm) : null;
            if (d == null) {
                try { d = a.pm.getApplicationBanner(pkg); } catch (PackageManager.NameNotFoundException ignored) { }
            }
            if (d != null) {
                thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
                thumb.setImageDrawable(d);
            } else {
                thumb.setScaleType(ImageView.ScaleType.FIT_CENTER);
                try { thumb.setImageDrawable(a.pm.getApplicationIcon(pkg)); } catch (PackageManager.NameNotFoundException ignored) { }
            }
            thumb.setBackground(a.rounded(a.theme.tileBg, 0, 4));
            thumb.setClipToOutline(true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(a.px(64), a.px(36));
            lp.setMarginEnd(a.px(12));
            lp.gravity = Gravity.CENTER_VERTICAL;
            row.addView(thumb, 0, lp);
            shown++;
        }
        if (shown == 0) a.addRow("Apps you open show up here", null, () -> { }, true);
        a.showMenu(460);
    }

    // ---------------------------------------------------------------- shortcuts, dock apps, channels editor, power-on

    boolean openShortcut(String key) {
        String c = a.prefs.getString("shortcut_" + key, null);
        if (c == null) return false;
        ComponentName cn = ComponentName.unflattenFromString(c);
        try {
            if (cn == null) throw new ActivityNotFoundException();
            a.startActivity(new Intent().setComponent(cn).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            a.prefs.edit().remove("shortcut_" + key).apply();
            Toast.makeText(a, "The screen you chose isn't there any more, so the TV's own opens", Toast.LENGTH_LONG).show();
            return false;
        }
    }

    void openShortcuts() {
        a.beginMenu(a.settingsAt, "Control Center shortcuts  ·  what each row opens");
        for (int i = 0; i < SHORTCUTS.length; i++) {
            final int k = i;
            a.addRow(SHORTCUTS[i][1], shortcutLabel(SHORTCUTS[i][0]), () -> openShortcutPicker(k, false), false);
        }
        a.showMenu(460);
    }

    private String shortcutLabel(String key) {
        String c = a.prefs.getString("shortcut_" + key, null);
        ComponentName cn = c == null ? null : ComponentName.unflattenFromString(c);
        if (cn == null) return "TV default";
        try {
            return screenName(a.pm.getActivityInfo(cn, 0));
        } catch (PackageManager.NameNotFoundException e) {
            return "TV default";
        }
    }

    private String screenName(ActivityInfo ai) {
        String label = String.valueOf(ai.loadLabel(a.pm)).trim();
        String app = String.valueOf(ai.applicationInfo.loadLabel(a.pm)).trim();
        if (!label.isEmpty() && !label.equals(app)) return label;
        String cls = ai.name.substring(ai.name.lastIndexOf('.') + 1).replace("Activity", "");
        return cls.replaceAll("([a-z])([A-Z])", "$1 $2");
    }

    private void openShortcutPicker(int k, boolean all) {
        String key = SHORTCUTS[k][0];
        HomeActivity.background.execute(() -> {
            List<ActivityInfo> found = new ArrayList<>();
            for (PackageInfo p : a.pm.getInstalledPackages(PackageManager.GET_ACTIVITIES)) {
                if (p.activities == null || p.applicationInfo == null || (p.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) == 0) continue;
                if (!p.packageName.toLowerCase(Locale.ROOT).contains("settings")) continue;
                for (ActivityInfo ai : p.activities) {
                    if (ai.exported && ai.enabled && ai.permission == null) found.add(ai);
                }
            }
            List<ActivityInfo> likely = new ArrayList<>(), rest = new ArrayList<>();
            for (ActivityInfo ai : found) {
                String n = ai.name.toLowerCase(Locale.ROOT);
                boolean match = false;
                for (String w : SHORTCUT_WORDS[k]) if (n.contains(w)) { match = true; break; }
                (match ? likely : rest).add(ai);
            }
            List<String[]> rows = new ArrayList<>();
            for (ActivityInfo ai : likely) rows.add(new String[]{screenName(ai), ai.packageName + "/" + ai.name});
            if (all) for (ActivityInfo ai : rest) rows.add(new String[]{screenName(ai), ai.packageName + "/" + ai.name});
            final int more = all ? 0 : rest.size();
            a.runOnUiThread(() -> {
                a.beginMenu(a.settingsAt, SHORTCUTS[k][1] + " opens…");
                a.addRow("TV default", null, () -> {
                    a.prefs.edit().remove("shortcut_" + key).apply();
                    openShortcuts();
                }, false);
                for (String[] r : rows) a.addRow(r[0], r[1].substring(0, r[1].indexOf('/')), () -> {
                    a.prefs.edit().putString("shortcut_" + key, r[1]).apply();
                    Toast.makeText(a, SHORTCUTS[k][1] + " opens " + r[0] + ". Try it from Control Center", Toast.LENGTH_LONG).show();
                    openShortcuts();
                }, false);
                if (more > 0) a.addRow("Show every screen", String.valueOf(more), () -> openShortcutPicker(k, true), false);
                a.showMenu(520);
            });
        });
    }

    private void openDockApps() {
        a.beginMenu(a.settingsAt, "Dock apps  ·  OK: in or out of the dock");
        final List<String> pkgs = new ArrayList<>();
        for (AppEntry app : a.apps) pkgs.add(app.pkg);
        for (AppEntry app : new ArrayList<>(a.apps)) {
            a.addRow(app.label, null, () -> {
                int at = a.menuIdx;
                if (a.indexOf(app.pkg) < a.dockCount) a.removeFromDock(app.pkg, false); else a.addToDock(app.pkg, false);
                dockAppStatuses(pkgs);
                a.focusMenu(at);
            }, true);
        }
        dockAppStatuses(pkgs);
        a.showMenu(440);
    }

    private void dockAppStatuses(List<String> pkgs) {
        for (int i = 0; i < pkgs.size() && i < a.menuItems.size(); i++) {
            int ai = a.indexOf(pkgs.get(i));
            HomeActivity.setStatus(a.menuItems.get(i), ai >= 0 && ai < a.dockCount ? "In dock · " + (ai + 1) : null);
        }
    }

    private void openChannelsEditor() {
        a.editList = Channels.list(a, a.watchNextPicks.size());
        a.channelsEdited = false;
        fillChannelsMenu();
        a.showMenu(440);
    }

    private void fillChannelsMenu() {
        a.beginMenu(a.settingsAt, "Channels  ·  OK: show or hide  ·  hold OK: move");
        a.menuMode = HomeActivity.MENU_CHANNELS;
        for (Channels.Channel ch : a.editList) {
            final Channels.Channel c = ch;
            a.addRow(ch.title, null, () -> {
                c.shown = !c.shown;
                a.channelsEdited = true;
                Channels.save(a, a.editList);
                channelStatuses();
            }, true);
        }
        channelStatuses();
    }

    private void channelStatuses() {
        boolean first = true;
        for (int i = 0; i < a.editList.size() && i < a.menuItems.size(); i++) {
            Channels.Channel ch = a.editList.get(i);
            String status = ch.shown ? (first ? "Shown · first" : "Shown") : "Hidden";
            if (ch.shown) first = false;
            if (a.menuMoving && i == a.menuIdx) status = "Moving…";
            HomeActivity.setStatus(a.menuItems.get(i), status);
        }
    }

    void startMenuMove() {
        if (a.menuMode != HomeActivity.MENU_CHANNELS || a.menuIdx >= a.editList.size()) return;
        a.holdFired = true;
        a.menuMoving = true;
        a.beforeEdit = new ArrayList<>(a.editList);
        channelStatuses();
        a.moveHint.setText("Moving " + a.editList.get(a.menuIdx).title + "  ·  OK to place  ·  Back to cancel");
        a.moveHint.setAlpha(0f);
        a.moveHint.setVisibility(View.VISIBLE);
        a.moveHint.animate().alpha(1f).setDuration(150).start();
        a.showServiceNote();
    }

    void moveMenuRow(int k) {
        int to = k == KeyEvent.KEYCODE_DPAD_UP ? a.menuIdx - 1 : k == KeyEvent.KEYCODE_DPAD_DOWN ? a.menuIdx + 1 : -1;
        if (to < 0 || to >= a.editList.size()) return;
        View rowA = a.menuItems.get(a.menuIdx), rowB = a.menuItems.get(to);
        int ia = a.menu.indexOfChild(rowA), ib = a.menu.indexOfChild(rowB);
        a.menu.removeView(rowA);
        a.menu.addView(rowA, ib);
        if (ia != ib) {
            a.menu.removeView(rowB);
            a.menu.addView(rowB, ia);
        }
        Collections.swap(a.menuItems, a.menuIdx, to);
        Collections.swap(a.menuActions, a.menuIdx, to);
        Collections.swap(a.menuKeepsOpen, a.menuIdx, to);
        Collections.swap(a.editList, a.menuIdx, to);
        a.focusMenu(to);
        channelStatuses();
    }

    void endMenuMove(boolean keep) {
        if (!a.menuMoving) return;
        a.menuMoving = false;
        if (keep) {
            a.channelsEdited = true;
            Channels.save(a, a.editList);
            channelStatuses();
        } else {
            a.editList = a.beforeEdit;
            int at = a.menuIdx;
            fillChannelsMenu();
            a.focusMenu(Math.min(at, a.menuItems.size() - 1));
        }
        a.moveHint.animate().alpha(0f).setDuration(120).withEndAction(() -> {
            a.moveHint.setVisibility(View.GONE);
            a.showServiceNote();
        }).start();
    }

    private String wakeLabel() {
        if (SleepService.openAtPowerOn(a) != null) return a.prefs.getString("power_on_label", "An app");
        return SleepService.homeOnWake(a) ? "Velora, every time" : "Velora, after a restart";
    }

    private void openPowerOn() {
        a.beginMenu(a.settingsAt, "At power-on  ·  now: " + wakeLabel());
        a.addRow("Velora, after a restart", "the TV's last app after standby", () -> setPowerOn("boot", null, null), false);
        a.addRow("Velora, every time", null, () -> setPowerOn("always", null, null), false);
        a.addRow("Open an app", null, this::openPowerOnApps, false);
        a.showMenu(460);
    }

    private void openPowerOnApps() {
        a.beginMenu(a.settingsAt, "Open which app at power-on?");
        for (AppEntry app : a.apps) if (!app.isVirtual()) a.addRow(app.label, null, () -> setPowerOn("open", app.pkg, app.label), false);
        a.showMenu(360);
    }

    private void setPowerOn(String mode, String open, String label) {
        a.prefs.edit().putString("home_at_power_on", mode).putString("power_on_open", open).putString("power_on_label", label).apply();
        Toast.makeText(a, "At power-on: " + wakeLabel(), Toast.LENGTH_SHORT).show();
        openRemotePowerSettings();
        int at = a.menuItems.indexOf(a.powerOnRow);
        if (at >= 0) a.focusMenu(at);
    }
}
