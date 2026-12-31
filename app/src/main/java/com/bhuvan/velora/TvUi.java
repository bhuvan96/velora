package com.bhuvan.velora;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.KeyEvent;

import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared TV UI utilities: 960x540 dp density normalization, Outfit variable font caching,
 * API 33+ safe BroadcastReceiver registration, and active-activity tracking for PhoneRemote.
 */
final class TvUi {
    private static final Map<Integer, Typeface> FONTS = new ConcurrentHashMap<>();
    private static volatile WeakReference<Activity> activeRef;

    private TvUi() { }

    /**
     * Normalizes display density so the layout is always 960 dp wide regardless of TV/box DPI quirks.
     */
    static Context attachBaseContext(Context base) {
        DisplayMetrics dm = base.getResources().getDisplayMetrics();
        Configuration c = new Configuration(base.getResources().getConfiguration());
        int wide = Math.max(dm.widthPixels, dm.heightPixels);
        int narrow = Math.min(dm.widthPixels, dm.heightPixels);
        int dpi = Math.round(wide * 160f / 960f);
        if (wide > 0 && Math.abs(dpi - c.densityDpi) > 2) {
            c.densityDpi = dpi;
            c.screenWidthDp = 960;
            c.screenHeightDp = Math.round(narrow * 160f / dpi);
            base = base.createConfigurationContext(c);
        }
        return base;
    }

    /** Returns a cached Outfit Typeface instance for the given variable weight (e.g. 400, 600). */
    static Typeface outfit(Context c, int weight) {
        Typeface hit = FONTS.get(weight);
        if (hit != null) return hit;
        Paint p = new Paint();
        p.setTypeface(c.getResources().getFont(R.font.outfit));
        p.setFontVariationSettings("'wght' " + weight);
        Typeface created = p.getTypeface();
        FONTS.put(weight, created);
        return created;
    }

    /** Registers a BroadcastReceiver with explicit API 33+ exported flag to avoid Android 14+ SecurityException. */
    static void registerReceiver(Context c, BroadcastReceiver r, IntentFilter f, boolean exported) {
        if (Build.VERSION.SDK_INT >= 33) {
            c.registerReceiver(r, f, exported ? Context.RECEIVER_EXPORTED : Context.RECEIVER_NOT_EXPORTED);
        } else {
            c.registerReceiver(r, f);
        }
    }

    static void onResume(Activity a) {
        if (a != null) activeRef = new WeakReference<>(a);
    }

    static void onPause(Activity a) {
        WeakReference<Activity> ref = activeRef;
        if (ref != null && ref.get() == a) activeRef = null;
    }

    /** Returns the currently resumed Velora Activity, or null if Velora is in the background. */
    static Activity active() {
        WeakReference<Activity> ref = activeRef;
        Activity a = ref == null ? null : ref.get();
        return a != null && !a.isFinishing() && !a.isDestroyed() ? a : null;
    }

    static String screenLabel(Activity a) {
        if (a instanceof LiveTvActivity) return "Live TV";
        if (a instanceof SearchActivity) return "Velora Search";
        if (a instanceof ScorecardActivity) return "Scorecard";
        if (a instanceof HomeActivity) return "Velora Home";
        return "Connected";
    }

    /** Dispatches a synthetic ACTION_DOWN + ACTION_UP key press to a live Activity. Call on the main thread. */
    static boolean dispatchKey(Activity a, int keyCode) {
        if (a == null || a.isFinishing() || a.isDestroyed()) return false;
        KeyEvent down = new KeyEvent(KeyEvent.ACTION_DOWN, keyCode);
        KeyEvent up = new KeyEvent(KeyEvent.ACTION_UP, keyCode);
        a.dispatchKeyEvent(down);
        a.dispatchKeyEvent(up);
        return true;
    }
}
