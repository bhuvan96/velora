package com.bhuvan.velora;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;
import android.os.StatFs;
import android.util.Log;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Curated safe debloater & RAM optimizer for Fire TV (OS 7/8) and Android TV.
 * Disables telemetry, ACR, ad IDs, and preloaded promo bloatware, throttles & stops
 * heavy background daemons, trims system caches, and allows 1-click full restore.
 */
public final class Debloat {
    private static final String TAG = "GlassDebloat";
    private static final String PREF_NAME = "velora_debloat";
    private static final String KEY_DISABLED_PACKAGES = "disabled_packages";
    private static final String KEY_THROTTLED_PACKAGES = "throttled_packages";
    private static final String KEY_SUMMARY = "last_summary";
    private static final String KEY_DEEP_SUMMARY = "last_deep_summary";
    private static final String KEY_LAST_BOOT_COUNT = "last_boot_count";
    private static volatile boolean bootReapplyDone;

    // Curated safe list of bloatware, tracking, ACR, ad IDs, telemetry, and preloaded stubs.
    // Strictly excludes Prime Video, Netflix, YouTube, Settings, Accessibility, media engines, and user apps.
    public static final String[] SAFE_PACKAGES = {
        // Amazon telemetry, ACR, ad IDs, analytics & metrics
        "com.amazon.aca",
        "com.amazon.tahoe",
        "com.amazon.ssm",
        "com.amazon.ssmsys",
        "com.amazon.dp.logger",
        "com.amazon.wirelessmetrics.service",
        "com.amazon.client.metrics.api",
        "com.amazon.perfc",
        "com.amazon.perfcollection",
        "com.amazon.device.telemetry.emitter",
        "com.amazon.device.metrics",
        "com.amazon.cloud9",
        "com.amazon.connectivitydiag",
        "com.amazon.d3",
        "com.amazon.spiderpork",
        "com.amazon.platform.fdra",
        "com.amazon.tigris",
        "com.amazon.device_remote_config_sync_service",
        "com.amazon.fireos.cirruscloud",
        "com.amazon.tv.acr",
        "com.amazon.hybridadidservice",
        "com.amazon.privacypassservice",
        "com.amazon.neo.minerva",
        "com.amazon.neo.minerva.logcat",
        "com.amazon.livedeviceservice",
        "com.android.traceur",
        "com.android.protips",
        "com.android.printservice.recommendation",

        // Ads, shopping & promo bloatware
        "com.amazon.aria",
        "com.amazon.shoptv.client",
        "com.amazon.shoptv.firetv.client",
        "com.amazon.ceviche",
        "com.amazon.sneakpeek",
        "com.amazon.storm.lightning.tutorial",
        "com.amazon.tmm.tutorial",
        "com.amazon.tv.legalresources",
        "com.amazon.tv.releasenotes",
        "com.amazon.tv.support",
        "com.amazon.kso.blackbird",
        "com.amazon.media.recommendations",
        "com.amazon.tv.earlyaccess",
        "com.amazon.uxnotification",
        "com.amazon.systemnotices",

        // Preloaded non-mainstream apps & dummy stubs
        "com.amazon.bueller.music",
        "com.amazon.bueller.photos",
        "com.amazon.gamehub",
        "com.amazon.minitv.android.app",
        "com.amazon.audiohome",
        "com.amazon.dummy.music",
        "com.amazon.dummy.contacts",
        "com.amazon.dummy.calendar",
        "com.amazon.dummy.gallery",
        "com.amazon.dummy.alarmclock",
        "com.amazon.dummy.settings",
        "com.amazon.dummy.soundpicker",

        // Launcher compatibility enforcer & ambient promo bloat
        "com.amazon.application.compatibility.enforcer",
        "com.amazon.application.compatibility.enforcer.sdk.library",
        "com.amazon.tv.ftvambient",
        "com.amazon.smarthomemapviewapp",
        "com.amazon.whasettings",
        "com.amazon.whad"
    };

    // Protected telemetry/ad/log daemons: restrict background execution + force-stop
    public static final String[] BACKGROUND_RESTRICTED = {
        "com.amazon.device.crashmanager",
        "com.amazon.device.logmanager",
        "com.amazon.adep",
        "com.amazon.ftvads.deeplinking",
        "com.amazon.logan",
        "com.amazon.hedwig",
        "com.amazon.imp",
        "com.amazon.prism.android.service"
    };

    // Heavy optional services throttled only in Deep RAM Cleaner (never disabled; apps open normally when launched)
    public static final String[] DEEP_RAM_PACKAGES = {
        "com.amazon.venezia",
        "com.amazon.diode",
        "com.amazon.whisperlink.core.android",
        "com.amazon.tcomm",
        "com.amazon.device.messaging"
    };

    private static final String STOCK_LAUNCHER_PKG = "com.amazon.tv.launcher";
    private static final Set<String> ALLOWED_DAEMON_PACKAGES = buildAllowedTargets();

    private static Set<String> buildAllowedTargets() {
        Set<String> set = new HashSet<>();
        set.addAll(Arrays.asList(SAFE_PACKAGES));
        set.addAll(Arrays.asList(BACKGROUND_RESTRICTED));
        set.addAll(Arrays.asList(DEEP_RAM_PACKAGES));
        set.add(STOCK_LAUNCHER_PKG);
        return java.util.Collections.unmodifiableSet(set);
    }

    /** Pure-Java package allowlist shared with DebloatDaemon (runs under app_process without Android Context). */
    static boolean isAllowedTarget(String pkg) {
        return pkg != null && ALLOWED_DAEMON_PACKAGES.contains(pkg);
    }

    public static class Result {
        public final boolean success;
        public final long freedStorageBytes;
        public final long freedRamBytes;
        public final int disabledCount;
        public final int throttledCount;
        public final String summary;
        public final String errorMessage;

        public Result(boolean success, long freedStorage, long freedRam, int disabledCount,
                      int throttledCount, String summary, String error) {
            this.success = success;
            this.freedStorageBytes = freedStorage;
            this.freedRamBytes = freedRam;
            this.disabledCount = disabledCount;
            this.throttledCount = throttledCount;
            this.summary = summary;
            this.errorMessage = error;
        }
    }

    private Debloat() {}

    public static boolean isDebloated(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        Set<String> disabled = prefs.getStringSet(KEY_DISABLED_PACKAGES, null);
        Set<String> throttled = prefs.getStringSet(KEY_THROTTLED_PACKAGES, null);
        return (disabled != null && !disabled.isEmpty())
                || (throttled != null && !throttled.isEmpty())
                || prefs.getString(KEY_SUMMARY, null) != null
                || prefs.getString(KEY_DEEP_SUMMARY, null) != null;
    }

    public static String status(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String summary = prefs.getString(KEY_SUMMARY, null);
        return summary != null ? summary : "Telemetry, ads, RAM & cache";
    }

    public static String safeStatus(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String summary = prefs.getString(KEY_SUMMARY, null);
        return summary != null ? summary : "Disable bloatware, ACR & trim cache";
    }

    public static String deepRamStatus(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String summary = prefs.getString(KEY_DEEP_SUMMARY, null);
        return summary != null ? summary : "Sleep heavy Amazon daemons & trim cache";
    }

    public static String restoreSubtitle(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        Set<String> d = prefs.getStringSet(KEY_DISABLED_PACKAGES, null);
        Set<String> t = prefs.getStringSet(KEY_THROTTLED_PACKAGES, null);
        int dc = d != null ? d.size() : 0;
        int tc = t != null ? t.size() : 0;
        if (dc > 0 && tc > 0) return dc + " disabled · " + tc + " throttled";
        if (dc > 0) return dc + " disabled · OK to restore";
        if (tc > 0) return tc + " throttled · OK to restore";
        return "OK to restore original state";
    }

    public static Result runDebloat(Context context) {
        if (!AdbClient.isAdbRunning()) {
            return new Result(false, 0, 0, 0, 0, null, AdbClient.diagnoseUnavailable(context));
        }

        long storageBefore = getAvailableStorage();
        long ramBefore = getAvailableRam(context);

        try {
            Set<String> enabled = parsePackageLines(AdbClient.exec(context, "pm list packages -e"));

            List<String> toDisable = new ArrayList<>();
            for (String pkg : SAFE_PACKAGES) {
                if (enabled.contains(pkg)) toDisable.add(pkg);
            }

            // Disable safe packages and stop their processes immediately
            if (!toDisable.isEmpty()) {
                StringBuilder disableCmd = new StringBuilder();
                for (String pkg : toDisable) {
                    disableCmd.append("pm disable-user --user 0 ").append(pkg)
                              .append("; am force-stop ").append(pkg).append("; ");
                }
                Log.i(TAG, "Disabling " + toDisable.size() + " bloat packages...");
                AdbClient.exec(context, disableCmd.toString());
            }

            // Verify which actually moved to disabled state; any Fire OS-protected package falls back to throttle
            Set<String> safeSet = new HashSet<>(Arrays.asList(SAFE_PACKAGES));
            Set<String> disabledNow = parsePackageLines(AdbClient.exec(context, "pm list packages -d"));
            Set<String> stillEnabled = parsePackageLines(AdbClient.exec(context, "pm list packages -e"));

            Set<String> newlyDisabled = new HashSet<>();
            for (String p : disabledNow) {
                if (safeSet.contains(p)) newlyDisabled.add(p);
            }

            Set<String> toThrottle = new LinkedHashSet<>();
            for (String pkg : toDisable) {
                if (stillEnabled.contains(pkg)) toThrottle.add(pkg); // Protected by Fire OS: throttle instead
            }
            for (String pkg : BACKGROUND_RESTRICTED) {
                if (stillEnabled.contains(pkg)) toThrottle.add(pkg);
            }

            StringBuilder restrictCmd = new StringBuilder();
            for (String pkg : toThrottle) {
                appendRestrictCommands(restrictCmd, pkg);
            }
            restrictCmd.append("pm trim-caches 4G; ");
            AdbClient.exec(context, restrictCmd.toString());

            SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            Set<String> savedThrottled = new HashSet<>(prefs.getStringSet(KEY_THROTTLED_PACKAGES, new HashSet<>()));
            savedThrottled.addAll(toThrottle);

            long storageFreed = Math.max(0, getAvailableStorage() - storageBefore);
            long ramFreed = Math.max(0, getAvailableRam(context) - ramBefore);
            String summary = formatActionSummary(newlyDisabled.size(), toThrottle.size(), storageFreed, ramFreed, "services cleaned");

            prefs.edit()
                .putStringSet(KEY_DISABLED_PACKAGES, newlyDisabled)
                .putStringSet(KEY_THROTTLED_PACKAGES, savedThrottled)
                .putString(KEY_SUMMARY, summary)
                .putInt(KEY_LAST_BOOT_COUNT, currentBootCount(context))
                .apply();
            bootReapplyDone = true;

            Log.i(TAG, "Debloat complete: " + summary);
            return new Result(true, storageFreed, ramFreed, newlyDisabled.size(), toThrottle.size(), summary, null);
        } catch (Exception e) {
            Log.e(TAG, "Debloat failed: " + e, e);
            return new Result(false, 0, 0, 0, 0, null, e.getMessage());
        }
    }

    /**
     * Non-destructive Deep RAM Cleaner: puts heavy optional Amazon background daemons
     * into rare standby, blocks background wakeups, force-stops idle processes, and trims caches.
     */
    public static Result runDeepRamClean(Context context) {
        if (!AdbClient.isAdbRunning()) {
            return new Result(false, 0, 0, 0, 0, null, AdbClient.diagnoseUnavailable(context));
        }

        long storageBefore = getAvailableStorage();
        long ramBefore = getAvailableRam(context);

        try {
            Set<String> enabled = parsePackageLines(AdbClient.exec(context, "pm list packages -e"));
            Set<String> targets = new LinkedHashSet<>();
            for (String pkg : BACKGROUND_RESTRICTED) {
                if (enabled.contains(pkg)) targets.add(pkg);
            }
            for (String pkg : DEEP_RAM_PACKAGES) {
                if (enabled.contains(pkg)) targets.add(pkg);
            }
            if (SleepService.isRunning() && enabled.contains(STOCK_LAUNCHER_PKG)) {
                targets.add(STOCK_LAUNCHER_PKG);
            }

            StringBuilder cmd = new StringBuilder();
            for (String pkg : targets) {
                appendRestrictCommands(cmd, pkg);
            }
            cmd.append("pm trim-caches 4G; ");

            Log.i(TAG, "Deep RAM clean on " + targets.size() + " background services...");
            AdbClient.exec(context, cmd.toString());

            SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            Set<String> savedThrottled = new HashSet<>(prefs.getStringSet(KEY_THROTTLED_PACKAGES, new HashSet<>()));
            savedThrottled.addAll(targets);

            long storageFreed = Math.max(0, getAvailableStorage() - storageBefore);
            long ramFreed = Math.max(0, getAvailableRam(context) - ramBefore);
            String summary = formatActionSummary(0, targets.size(), storageFreed, ramFreed, "daemons throttled");

            prefs.edit()
                .putStringSet(KEY_THROTTLED_PACKAGES, savedThrottled)
                .putString(KEY_DEEP_SUMMARY, summary)
                .putInt(KEY_LAST_BOOT_COUNT, currentBootCount(context))
                .apply();
            bootReapplyDone = true;

            Log.i(TAG, "Deep RAM clean complete: " + summary);
            return new Result(true, storageFreed, ramFreed, 0, targets.size(), summary, null);
        } catch (Exception e) {
            Log.e(TAG, "Deep RAM clean failed: " + e, e);
            return new Result(false, 0, 0, 0, 0, null, e.getMessage());
        }
    }

    /** Scans live device processes & enabled bloat list to report current bloat RAM footprint. */
    public static String scanLiveStatus(Context context) {
        if (!AdbClient.isAdbRunning()) {
            return AdbClient.diagnoseUnavailable(context);
        }
        try {
            String pkgPart = AdbClient.exec(context, "pm list packages -e");
            String memPart = AdbClient.exec(context, "dumpsys meminfo");

            Set<String> enabled = parsePackageLines(pkgPart);
            int enabledBloat = 0;
            for (String pkg : SAFE_PACKAGES) {
                if (enabled.contains(pkg)) enabledBloat++;
            }

            Set<String> watched = new HashSet<>();
            watched.addAll(Arrays.asList(SAFE_PACKAGES));
            watched.addAll(Arrays.asList(BACKGROUND_RESTRICTED));
            watched.addAll(Arrays.asList(DEEP_RAM_PACKAGES));
            if (SleepService.isRunning()) watched.add(STOCK_LAUNCHER_PKG);

            long totalKb = 0;
            int runningCount = 0;
            boolean inProcessSection = false;
            int len = memPart.length(), pos = 0;
            while (pos < len) {
                int nl = memPart.indexOf('\n', pos);
                int end = nl < 0 ? len : nl;
                int s = pos;
                while (s < end && memPart.charAt(s) <= ' ') s++;
                int e = end;
                while (e > s && memPart.charAt(e - 1) <= ' ') e--;
                pos = nl < 0 ? len : nl + 1;
                if (s == e) continue;
                String line = memPart.substring(s, e);
                if (line.startsWith("Total PSS by process:")) { inProcessSection = true; continue; }
                if (!inProcessSection) continue;
                if (line.startsWith("Total PSS by ")) break;
                int kIdx = line.indexOf("K:");
                if (kIdx <= 0) continue;
                long kb = 0;
                boolean okNum = false;
                for (int j = 0; j < kIdx; j++) {
                    char ch = line.charAt(j);
                    if (ch >= '0' && ch <= '9') { kb = kb * 10 + (ch - '0'); okNum = true; }
                }
                if (!okNum) continue;
                int pStart = kIdx + 2;
                int pidIdx = line.indexOf(" (pid", pStart);
                String proc = (pidIdx > pStart ? line.substring(pStart, pidIdx) : line.substring(pStart)).trim();
                int colon = proc.indexOf(':');
                String pkg = colon > 0 ? proc.substring(0, colon) : proc;
                if (watched.contains(pkg)) {
                    totalKb += kb;
                    runningCount++;
                }
            }

            long mb = Math.round(totalKb / 1024.0);
            if (runningCount == 0 && enabledBloat == 0) return "Clean · 0 MB bloat running";
            if (runningCount > 0 && enabledBloat > 0) {
                return enabledBloat + " bloat enabled · " + runningCount + " active (~" + mb + " MB)";
            }
            if (runningCount > 0) return runningCount + " daemons active (~" + mb + " MB)";
            return enabledBloat + " bloat packages enabled";
        } catch (Exception e) {
            return "Scan failed: " + e.getMessage();
        }
    }

    /**
     * Re-applies non-persistent runtime throttling (force-stop & standby bucket) once per reboot
     * after DebloatDaemon comes back up; package disables (pm disable-user) already persist in OS state.
     */
    public static void reapplyAfterBootIfNeeded(Context context) {
        if (bootReapplyDone) return;
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        Set<String> throttled = prefs.getStringSet(KEY_THROTTLED_PACKAGES, null);
        if (throttled == null || throttled.isEmpty()) {
            bootReapplyDone = true;
            return;
        }
        int bootCount = currentBootCount(context);
        int lastBoot = prefs.getInt(KEY_LAST_BOOT_COUNT, -1);
        if (bootCount >= 0 && bootCount == lastBoot) {
            bootReapplyDone = true;
            return;
        }
        bootReapplyDone = true;
        try {
            StringBuilder cmd = new StringBuilder();
            for (String pkg : throttled) appendRestrictCommands(cmd, pkg);
            AdbClient.exec(context, cmd.toString());
            if (bootCount >= 0) prefs.edit().putInt(KEY_LAST_BOOT_COUNT, bootCount).apply();
            Log.i(TAG, "Re-applied standby/force-stop throttle after reboot for " + throttled.size() + " daemons");
        } catch (Exception e) {
            bootReapplyDone = false;
            Log.d(TAG, "Post-boot debloat reapply deferred: " + e.getMessage());
        }
    }

    private static int currentBootCount(Context context) {
        try {
            return android.provider.Settings.Global.getInt(
                    context.getContentResolver(), android.provider.Settings.Global.BOOT_COUNT, -1);
        } catch (Exception ignored) {
            return -1;
        }
    }

    /** Restores all previously disabled packages and re-enables background operations & standby buckets. */
    public static Result restore(Context context) {
        if (!AdbClient.isAdbRunning()) {
            return new Result(false, 0, 0, 0, 0, null, AdbClient.diagnoseUnavailable(context));
        }

        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        Set<String> disabledSet = new HashSet<>(prefs.getStringSet(KEY_DISABLED_PACKAGES, new HashSet<>()));
        Set<String> throttledSet = new HashSet<>(prefs.getStringSet(KEY_THROTTLED_PACKAGES, new HashSet<>()));
        if (disabledSet.isEmpty() && throttledSet.isEmpty()) {
            disabledSet.addAll(Arrays.asList(SAFE_PACKAGES));
            throttledSet.addAll(Arrays.asList(BACKGROUND_RESTRICTED));
        }

        try {
            StringBuilder batch = new StringBuilder();
            for (String pkg : disabledSet) {
                batch.append("pm enable ").append(pkg).append("; ");
            }
            for (String pkg : throttledSet) {
                batch.append("cmd appops set ").append(pkg).append(" RUN_IN_BACKGROUND allow; ")
                     .append("cmd appops set ").append(pkg).append(" RUN_ANY_IN_BACKGROUND allow; ")
                     .append("am set-standby-bucket ").append(pkg).append(" active; ");
            }

            Log.i(TAG, "Restoring " + disabledSet.size() + " disabled + " + throttledSet.size() + " throttled...");
            AdbClient.exec(context, batch.toString());

            prefs.edit()
                .remove(KEY_DISABLED_PACKAGES)
                .remove(KEY_THROTTLED_PACKAGES)
                .remove(KEY_SUMMARY)
                .remove(KEY_DEEP_SUMMARY)
                .apply();

            int count = disabledSet.size() + throttledSet.size();
            return new Result(true, 0, 0, disabledSet.size(), throttledSet.size(), "Restored " + count + " items", null);
        } catch (Exception e) {
            Log.e(TAG, "Restore failed: " + e, e);
            return new Result(false, 0, 0, 0, 0, null, e.getMessage());
        }
    }

    private static void appendRestrictCommands(StringBuilder cmd, String pkg) {
        cmd.append("cmd appops set ").append(pkg).append(" RUN_IN_BACKGROUND ignore; ")
           .append("cmd appops set ").append(pkg).append(" RUN_ANY_IN_BACKGROUND ignore; ")
           .append("am set-standby-bucket ").append(pkg).append(" rare; ")
           .append("am force-stop ").append(pkg).append("; ");
    }

    static Set<String> parsePackageLines(String out) {
        Set<String> pkgs = new HashSet<>();
        if (out == null) return pkgs;
        for (String line : out.split("\n")) {
            line = line.trim();
            if (line.startsWith("package:")) {
                pkgs.add(line.substring(8).trim());
            }
        }
        return pkgs;
    }

    static String formatActionSummary(int disabled, int throttled, long storageFreed,
                                      long ramFreed, String fallbackLabel) {
        List<String> parts = new ArrayList<>();
        if (disabled > 0) parts.add(disabled + " off");
        if (throttled > 0) parts.add(throttled + " slept");
        if (ramFreed >= 1024 * 1024) parts.add("+" + formatBytes(ramFreed) + " RAM");
        if (storageFreed >= 1024 * 1024) parts.add("+" + formatBytes(storageFreed) + " disk");
        if (!parts.isEmpty()) return String.join(" · ", parts);
        return (disabled + throttled) + " " + fallbackLabel;
    }

    private static long getAvailableStorage() {
        try {
            StatFs stat = new StatFs(Environment.getDataDirectory().getPath());
            return stat.getAvailableBytes();
        } catch (Exception e) {
            return 0;
        }
    }

    private static long getAvailableRam(Context context) {
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                return mi.availMem;
            }
        } catch (Exception ignored) {}
        return 0;
    }

    public static String formatBytes(long bytes) {
        if (bytes <= 0) return "0 MB";
        if (bytes < 1024 * 1024) return (bytes / 1024) + " KB";
        if (bytes < 1024L * 1024 * 1024) {
            return String.format(Locale.US, "%.0f MB", bytes / (1024.0 * 1024.0));
        }
        return String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }
}
