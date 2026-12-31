package com.bhuvan.velora;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.Drawable;

/**
 * One launchable TV app. Drawables and the glow colour are loaded lazily and cached.
 */
final class AppEntry {
    final String pkg;
    final String label;
    final ComponentName component;
    private final ActivityInfo info;
    /** False for a phone app with no TV entry (Chrome, MacroDroid…): opened as a phone launcher would. */
    final boolean tv;
    final boolean renamed;
    static final String LIVE_TV = "velora:livetv";

    private boolean loaded;
    private Drawable banner;
    private Drawable icon;
    private int glow = 0;
    private String cachedCacheKey;
    private static final java.util.concurrent.ExecutorService diskWriter = Work.single("AppDisk");
    private static final java.util.regex.Pattern SAFE_NAME = java.util.regex.Pattern.compile("[^A-Za-z0-9._-]");
    private static final android.graphics.Paint FIT_PAINT =
            new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG | android.graphics.Paint.ANTI_ALIAS_FLAG);

    AppEntry(ActivityInfo info, String label) { this(info, label, true, false); }

    AppEntry(ActivityInfo info, String label, boolean tv) { this(info, label, tv, false); }

    AppEntry(ActivityInfo info, String label, boolean tv, boolean renamed) {
        this.info = info;
        this.pkg = info.packageName;
        this.label = label;
        this.component = new ComponentName(info.packageName, info.name);
        this.tv = tv;
        this.renamed = renamed;
    }

    private AppEntry(String pkg, ComponentName component, String label, boolean renamed) {
        info = null;
        this.pkg = pkg;
        this.label = label;
        this.component = component;
        tv = true;
        this.renamed = renamed;
    }

    /** Built-in virtual tile for Velora's TiviMate-style Live TV guide & player. */
    static AppEntry liveTv(android.content.Context c, String customLabel) {
        boolean customized = customLabel != null && !customLabel.isEmpty();
        return new AppEntry(LIVE_TV, new ComponentName(c.getPackageName(), LiveTvActivity.class.getName()),
                customized ? customLabel : "Live TV", customized);
    }

    boolean isVirtual() { return LIVE_TV.equals(pkg); }

    Intent launchIntent() {
        if (LIVE_TV.equals(pkg)) {
            return new Intent().setComponent(component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        return new Intent(Intent.ACTION_MAIN)
                .addCategory(tv ? Intent.CATEGORY_LEANBACK_LAUNCHER : Intent.CATEGORY_LAUNCHER)
                .setComponent(component)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
    }

    private static int bannerW = 320, bannerH = 180;
    private static final java.util.Map<String, Drawable> cachedBanners = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<String, Drawable> cachedIcons = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<String, Integer> cachedGlows = new java.util.concurrent.ConcurrentHashMap<>();
    /** Pictures you gave apps (hold OK → Change image), as files/tiles/<package>.jpg; set by HomeActivity. */
    static java.io.File customDir;

    static void clearCache() {
        cachedBanners.clear();
        cachedIcons.clear();
        cachedGlows.clear();
    }

    /** Evicts in-memory and on-disk cached artwork for a single package (or all caches when {@code pkg} is null). */
    static void evict(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            clearCache();
            return;
        }
        String prefix = pkg + "|";
        cachedBanners.keySet().removeIf(k -> k.startsWith(prefix));
        cachedIcons.keySet().removeIf(k -> k.startsWith(prefix));
        cachedGlows.keySet().removeIf(k -> k.startsWith(prefix));
        if (customDir != null) {
            final String filePrefix = SAFE_NAME.matcher(pkg).replaceAll("_") + "_v2_";
            final java.io.File cacheDir = new java.io.File(customDir, "cache");
            diskWriter.execute(() -> {
                java.io.File[] files = cacheDir.listFiles();
                if (files == null) return;
                for (java.io.File f : files) {
                    String n = f.getName();
                    if (n.startsWith(filePrefix) && n.endsWith(".png")) f.delete();
                }
            });
        }
    }

    void unload() {
        loaded = false;
        cachedCacheKey = null;
        banner = null;
        icon = null;
    }

    static void trimCacheExcept(java.util.Set<String> keepPkgs) {
        for (java.util.Iterator<String> it = cachedBanners.keySet().iterator(); it.hasNext(); ) {
            String k = it.next();
            int bar = k.indexOf('|');
            if (bar > 0 && !keepPkgs.contains(k.substring(0, bar))) it.remove();
        }
        for (java.util.Iterator<String> it = cachedIcons.keySet().iterator(); it.hasNext(); ) {
            String k = it.next();
            int bar = k.indexOf('|');
            if (bar > 0 && !keepPkgs.contains(k.substring(0, bar))) it.remove();
        }
    }

    private static Bitmap toRgb565(Bitmap b) {
        if (b == null || b.getConfig() == Bitmap.Config.RGB_565) return b;
        int w = b.getWidth(), h = b.getHeight();
        Bitmap rgb = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
        rgb.setDensity(b.getDensity());
        Canvas c = new Canvas(rgb);
        c.drawColor(0xFF232326);
        // Use explicit pixel bounds so Canvas never applies density-ratio scaling when b has a different density.
        c.drawBitmap(b, null, new android.graphics.Rect(0, 0, w, h), FIT_PAINT);
        b.recycle();
        return rgb;
    }

    static java.io.File customImage(String pkg) {
        // An input's ID has slashes ("com.vendor.tvinput/.HdmiService/HW5").
        return customDir == null ? null : new java.io.File(customDir, SAFE_NAME.matcher(pkg).replaceAll("_") + ".jpg");
    }

    /** The pixel size banners are prepared at: the largest a tile is ever drawn. */
    static void setBannerSize(int w, int h) {
        if (bannerW != w || bannerH != h) {
            bannerW = w;
            bannerH = h;
            clearCache();
        }
    }

    private String cacheKey() {
        if (cachedCacheKey != null) return cachedCacheKey;
        java.io.File f = customImage(pkg);
        long customStamp = f != null && f.isFile() ? f.lastModified() : 0;
        long apkStamp = info != null && info.applicationInfo != null && info.applicationInfo.sourceDir != null
                ? new java.io.File(info.applicationInfo.sourceDir).lastModified() : 0;
        cachedCacheKey = pkg + "|" + label + "|" + bannerW + "x" + bannerH + "|" + customStamp + "|" + apkStamp + "|v2";
        return cachedCacheKey;
    }

    private java.io.File diskCacheFile(String key) {
        if (customDir == null) return null;
        java.io.File dir = new java.io.File(customDir, "cache");
        String safePkg = SAFE_NAME.matcher(pkg).replaceAll("_");
        return new java.io.File(dir, safePkg + "_v2_" + Integer.toHexString(key.hashCode()) + ".png");
    }

    private static final long STALE_CACHE_MS = 14L * 24 * 60 * 60 * 1000;
    private static final long TOUCH_INTERVAL_MS = 24L * 60 * 60 * 1000;
    private static volatile boolean staleCacheCleaned;

    private static void cleanStaleCacheAsync(java.io.File cacheDir) {
        if (staleCacheCleaned || cacheDir == null) return;
        staleCacheCleaned = true;
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> diskWriter.execute(() -> {
            long cutoff = System.currentTimeMillis() - STALE_CACHE_MS;
            java.io.File[] files = cacheDir.listFiles();
            if (files == null) return;
            int pruned = 0;
            for (java.io.File f : files) {
                String n = f.getName();
                if (n.startsWith("chan_")) continue;
                boolean legacyPng = n.endsWith(".png") && !n.contains("_v2_");
                long lm = f.lastModified();
                boolean expired = (n.endsWith(".png") || n.endsWith(".tmp")) && lm > 0 && lm < cutoff;
                if ((legacyPng || expired) && f.delete()) pruned++;
            }
            if (pruned > 0) android.util.Log.i("GlassApps", "Pruned " + pruned + " stale banner cache files");
        }), 5_000L);
    }

    private void load(PackageManager pm) {
        if (loaded) return;
        loaded = true;
        String key = cacheKey();
        Drawable cb = cachedBanners.get(key);
        Drawable ci = cachedIcons.get(key);
        if (cb != null || ci != null) {
            banner = cb;
            icon = ci;
            return;
        }
        java.io.File disk = diskCacheFile(key);
        if (disk != null) cleanStaleCacheAsync(disk.getParentFile());
        if (disk != null && disk.isFile()) {
            try {
                android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
                opts.inPreferredConfig = Bitmap.Config.RGB_565;
                opts.inScaled = false;
                Bitmap b = android.graphics.BitmapFactory.decodeFile(disk.getPath(), opts);
                if (b != null) {
                    if (b.getConfig() != Bitmap.Config.RGB_565) b = toRgb565(b);
                    b.setDensity(android.util.DisplayMetrics.DENSITY_DEFAULT);
                    banner = new android.graphics.drawable.BitmapDrawable((android.content.res.Resources) null, b);
                    cachedBanners.put(key, banner);
                    long now = System.currentTimeMillis();
                    if (now - disk.lastModified() > TOUCH_INTERVAL_MS) {
                        final java.io.File toTouch = disk;
                        diskWriter.execute(() -> toTouch.setLastModified(now));
                    }
                    return;
                }
            } catch (Throwable ignored) { }
        }
        banner = customBanner();
        if (banner == null && LIVE_TV.equals(pkg)) {
            Bitmap tile = Tiles.liveTv(label, bannerW, bannerH);
            tile.setDensity(android.util.DisplayMetrics.DENSITY_DEFAULT);
            banner = new android.graphics.drawable.BitmapDrawable((android.content.res.Resources) null, tile);
            cachedBanners.put(key, banner);
            return;
        }
        // Skip system icon/banner resolution if the APK is gone so uninstalled packages never cache fallback Android icons.
        if (info == null || info.applicationInfo == null || info.applicationInfo.sourceDir == null
                || !new java.io.File(info.applicationInfo.sourceDir).isFile()) {
            return;
        }
        if (banner == null) banner = sharpBanner(pm);
        if (banner == null) banner = detachBanner(info.loadBanner(pm));
        if (banner == null) banner = detachBanner(info.applicationInfo.loadBanner(pm));
        if (banner == null) {
            // No banner: a tile made from the icon (Tiles); the plain icon only if that fails.
            Drawable rawIcon = info.loadIcon(pm);
            try {
                Bitmap tile = Tiles.make(rawIcon, label, bannerW, bannerH);
                tile.setDensity(android.util.DisplayMetrics.DENSITY_DEFAULT);
                banner = new android.graphics.drawable.BitmapDrawable((android.content.res.Resources) null, tile);
            } catch (RuntimeException e) {
                icon = detachIcon(rawIcon);
                banner = null;
            }
        }
        if (banner instanceof android.graphics.drawable.BitmapDrawable) {
            Bitmap bmp = ((android.graphics.drawable.BitmapDrawable) banner).getBitmap();
            if (bmp != null) {
                if (bmp.getConfig() != Bitmap.Config.RGB_565) {
                    bmp = toRgb565(bmp);
                    bmp.setDensity(android.util.DisplayMetrics.DENSITY_DEFAULT);
                    banner = new android.graphics.drawable.BitmapDrawable((android.content.res.Resources) null, bmp);
                }
                if (disk != null) {
                    final Bitmap toSave = bmp;
                    final String samePkgPrefix = SAFE_NAME.matcher(pkg).replaceAll("_") + "_v2_";
                    final String keepName = disk.getName();
                    diskWriter.execute(() -> {
                        try {
                            java.io.File dir = disk.getParentFile();
                            if (dir != null && (dir.isDirectory() || dir.mkdirs())) {
                                try (java.io.FileOutputStream out = new java.io.FileOutputStream(disk)) {
                                    toSave.compress(Bitmap.CompressFormat.PNG, 100, out);
                                }
                                java.io.File[] existing = dir.listFiles();
                                if (existing != null) {
                                    for (java.io.File f : existing) {
                                        String on = f.getName();
                                        if (on.startsWith(samePkgPrefix) && on.endsWith(".png") && !on.equals(keepName)) {
                                            f.delete();
                                        }
                                    }
                                }
                            }
                        } catch (Throwable ignored) { }
                    });
                }
            }
        }
        if (banner != null) cachedBanners.put(key, banner);
        if (icon != null) cachedIcons.put(key, icon);
    }

    /** Detaches an external APK's banner Drawable into a standalone BitmapDrawable with null Resources. */
    private static Drawable detachBanner(Drawable d) {
        if (d == null) return null;
        try {
            Bitmap src;
            boolean tempSrc = false;
            if (d instanceof android.graphics.drawable.BitmapDrawable) {
                src = ((android.graphics.drawable.BitmapDrawable) d).getBitmap();
            } else {
                src = Bitmap.createBitmap(bannerW, bannerH, Bitmap.Config.ARGB_8888);
                d.setBounds(0, 0, bannerW, bannerH);
                d.draw(new Canvas(src));
                tempSrc = true;
            }
            if (src == null) return null;
            Bitmap out = fit(src, bannerW, bannerH);
            if (tempSrc && src != out) src.recycle();
            out.setDensity(android.util.DisplayMetrics.DENSITY_DEFAULT);
            return new android.graphics.drawable.BitmapDrawable((android.content.res.Resources) null, out);
        } catch (Throwable e) {
            return null;
        }
    }

    private static Drawable detachIcon(Drawable d) {
        if (d == null) return null;
        try {
            int s = Math.max(1, bannerH);
            Bitmap out = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
            d.setBounds(0, 0, s, s);
            d.draw(new Canvas(out));
            out.setDensity(android.util.DisplayMetrics.DENSITY_DEFAULT);
            return new android.graphics.drawable.BitmapDrawable((android.content.res.Resources) null, out);
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * The app's banner at its best: the highest-density version it ships (Android otherwise picks the one for this
     * TV's density, e.g. Netflix's 320 px instead of its 480 px), scaled once with good filtering to exactly the tile's
     * pixel size. Vector banners are drawn at that size.
     */
    private Drawable sharpBanner(PackageManager pm) {
        try {
            int id = info.banner != 0 ? info.banner : info.applicationInfo.banner;
            if (id == 0) return null;
            android.content.res.Resources res = pm.getResourcesForApplication(info.applicationInfo);
            Drawable d = res.getDrawableForDensity(id, android.util.DisplayMetrics.DENSITY_XXXHIGH, null);
            if (d == null) return null;
            Bitmap src;
            boolean tempSrc = false;
            if (d instanceof android.graphics.drawable.BitmapDrawable) {
                src = ((android.graphics.drawable.BitmapDrawable) d).getBitmap();
            } else {
                // Vector or layered banner: draw it straight at the target size.
                src = Bitmap.createBitmap(bannerW, bannerH, Bitmap.Config.ARGB_8888);
                d.setBounds(0, 0, bannerW, bannerH);
                d.draw(new Canvas(src));
                tempSrc = true;
            }
            Bitmap out = fit(src, bannerW, bannerH);
            if (tempSrc && src != out) src.recycle();
            res.flushLayoutCache();
            out.setDensity(android.util.DisplayMetrics.DENSITY_DEFAULT);
            return new android.graphics.drawable.BitmapDrawable((android.content.res.Resources) null, out);
        } catch (Exception e) {
            return null;
        }
    }

    /** Your picture for this app, if you chose one. */
    private Drawable customBanner() {
        java.io.File f = customImage(pkg);
        if (f == null || !f.isFile()) return null;
        try {
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeFile(f.getPath(), o);
            int s = 1;
            while (o.outWidth / (s * 2) >= bannerW && o.outHeight / (s * 2) >= bannerH) s *= 2;
            o.inJustDecodeBounds = false;
            o.inSampleSize = s;
            o.inPreferredConfig = Bitmap.Config.RGB_565;
            o.inScaled = false;
            Bitmap src = android.graphics.BitmapFactory.decodeFile(f.getPath(), o);
            if (src == null) return null;
            Bitmap out = fit(src, bannerW, bannerH);
            if (src != out) src.recycle();
            out.setDensity(android.util.DisplayMetrics.DENSITY_DEFAULT);
            return new android.graphics.drawable.BitmapDrawable(null, out);
        } catch (RuntimeException | OutOfMemoryError e) {
            return null;
        }
    }

    /** Center-crops to w×h, halving first while the source is over twice as big (cleaner than one big jump). */
    private static Bitmap fit(Bitmap src, int w, int h) {
        float scale = Math.max(w / (float) src.getWidth(), h / (float) src.getHeight());
        Bitmap b = src;
        while (scale < 0.5f) {
            Bitmap next = Bitmap.createScaledBitmap(b, Math.max(1, b.getWidth() / 2), Math.max(1, b.getHeight() / 2), true);
            if (b != src && b != next) b.recycle();
            b = next;
            scale *= 2;
        }
        int sw = Math.round(w / scale), sh = Math.round(h / scale);
        int sx = Math.max(0, (b.getWidth() - sw) / 2), sy = Math.max(0, (b.getHeight() - sh) / 2);
        sw = Math.min(sw, b.getWidth() - sx);
        sh = Math.min(sh, b.getHeight() - sy);
        Bitmap out = Bitmap.createBitmap(w, h, src.getConfig() == Bitmap.Config.RGB_565 ? Bitmap.Config.RGB_565 : Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        c.drawBitmap(b, new android.graphics.Rect(sx, sy, sx + sw, sy + sh), new android.graphics.Rect(0, 0, w, h), FIT_PAINT);
        if (b != src && b != out) b.recycle();
        return out;
    }

    Drawable banner(PackageManager pm) { load(pm); return banner; }

    Drawable icon(PackageManager pm) { load(pm); return icon; }

    /** Dominant hue-bucketed accent colour from the banner (grey if neutral), for the ambient glow. */
    int glowColor(PackageManager pm) {
        if (glow != 0) return glow;
        String key = cacheKey();
        Integer cg = cachedGlows.get(key);
        if (cg != null) {
            glow = cg;
            return glow;
        }
        load(pm);
        Drawable d = banner != null ? banner : icon;
        int avg = 0xFF8E8E93;
        float[] hsv = new float[3];
        if (d != null) {
            final int w = 16, h = 9;
            Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Drawable.ConstantState cs = d.getConstantState();
            Drawable copy = cs != null ? cs.newDrawable().mutate() : d;
            android.graphics.Rect oldBounds = copy == d ? new android.graphics.Rect(d.getBounds()) : null;
            copy.setBounds(0, 0, w, h);
            copy.draw(new Canvas(b));
            if (oldBounds != null) d.setBounds(oldBounds);
            int[] px = new int[w * h];
            b.getPixels(px, 0, w, 0, 0, w, h);
            b.recycle();

            // 24-bin hue histogram weighted by sat^2 * val so opposite vibrant colours don't muddy toward grey.
            float[] binW = new float[24], binR = new float[24], binG = new float[24], binB = new float[24];
            for (int c : px) accumulateHueBin(c, hsv, 0.30f, binW, binR, binG, binB);
            int rgb = winningHueRgb(binW, binR, binG, binB);
            if (rgb != 0) avg = rgb;
        }
        Color.colorToHSV(avg, hsv);
        if (avg != 0xFF8E8E93) {
            hsv[1] = Math.min(1f, Math.max(hsv[1], 0.8f));
            hsv[2] = Math.max(hsv[2], 0.9f);
        }
        glow = Color.HSVToColor(hsv);
        cachedGlows.put(key, glow);
        return glow;
    }

    /** Extracts a bright dominant accent colour from {@code bmp} without allocating extra bitmaps. */
    static int extractAccent(Bitmap bmp, int fallback) {
        if (bmp == null || bmp.isRecycled() || bmp.getConfig() == Bitmap.Config.HARDWARE) return fallback;
        int w = bmp.getWidth(), h = bmp.getHeight();
        if (w <= 0 || h <= 0) return fallback;
        int x0 = Math.round(w * 0.08f), x1 = Math.max(x0 + 1, Math.round(w * 0.92f));
        int y0 = Math.round(h * 0.10f), y1 = Math.max(y0 + 1, Math.round(h * 0.90f));
        int stepX = Math.max(1, (x1 - x0) / 16), stepY = Math.max(1, (y1 - y0) / 9);
        float[] hsv = new float[3], binW = new float[24], binR = new float[24], binG = new float[24], binB = new float[24];
        for (int y = y0; y < y1; y += stepY) {
            for (int x = x0; x < x1; x += stepX) {
                accumulateHueBin(bmp.getPixel(x, y), hsv, 0.28f, binW, binR, binG, binB);
            }
        }
        int rgb = winningHueRgb(binW, binR, binG, binB);
        return rgb == 0 ? fallback : asBrightAccent(rgb);
    }

    /** Clamps saturation and brightness so an accent stays clean and legible on dark progress tracks. */
    static int asBrightAccent(int color) {
        float[] hsv = new float[3];
        Color.colorToHSV(color, hsv);
        hsv[1] = Math.max(0.48f, Math.min(0.82f, hsv[1]));
        hsv[2] = Math.max(0.94f, hsv[2]);
        return Color.HSVToColor(hsv);
    }

    private static void accumulateHueBin(int c, float[] hsv, float minSat,
                                         float[] binW, float[] binR, float[] binG, float[] binB) {
        if (Color.alpha(c) < 128) return;
        Color.colorToHSV(c, hsv);
        if (hsv[1] < minSat || hsv[2] < 0.22f) return;
        int bin = ((int) (hsv[0] / 15f)) % 24;
        if (bin < 0) bin += 24;
        float weight = hsv[1] * hsv[1] * hsv[2];
        binW[bin] += weight;
        binR[bin] += Color.red(c) * weight;
        binG[bin] += Color.green(c) * weight;
        binB[bin] += Color.blue(c) * weight;
    }

    private static int winningHueRgb(float[] binW, float[] binR, float[] binG, float[] binB) {
        int best = -1;
        float bestScore = 0f;
        for (int i = 0; i < 24; i++) {
            float score = binW[i] + 0.25f * (binW[(i + 23) % 24] + binW[(i + 1) % 24]);
            if (score > bestScore) {
                bestScore = score;
                best = i;
            }
        }
        if (best < 0 || binW[best] <= 0f) return 0;
        return Color.rgb(
                Math.round(binR[best] / binW[best]),
                Math.round(binG[best] / binW[best]),
                Math.round(binB[best] / binW[best]));
    }
}
