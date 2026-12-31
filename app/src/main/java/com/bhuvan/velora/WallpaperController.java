package com.bhuvan.velora;

import android.Manifest;
import android.app.AlertDialog;
import android.content.ContentUris;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Owns wallpaper decoding/pre-baking, legibility veil computation, daily folder rotation, and
 * phone/TV picture pickers for both the home wallpaper and custom app tile images.
 */
final class WallpaperController {
    private static final String TAG = "GlassHome";
    static final int REQ_PICTURES = 9;
    private static final int MAX_PICTURES = 60;
    private static final int MAX_FOLDERS = 6;
    private static final int SCRIM_RGB = 0x08090C;
    /** Non-uniform vertical stops matching header/tabs, middle hero artwork, pick captions, and dock bands. */
    static final float[] SCRIM_POS = {0.00f, 0.15f, 0.26f, 0.45f, 0.64f, 0.80f, 1.00f};
    /** Base stop alphas per preset: Vivid (0), Balanced (1), Cinema (2). */
    private static final float[][] BASE_ALPHAS = {
            {0.14f, 0.08f, 0.00f, 0.00f, 0.12f, 0.34f, 0.46f}, // Vivid
            {0.26f, 0.16f, 0.04f, 0.02f, 0.22f, 0.46f, 0.60f}, // Balanced (default)
            {0.44f, 0.34f, 0.22f, 0.18f, 0.38f, 0.60f, 0.74f}  // Cinema
    };

    private final HomeActivity a;
    private final AtomicInteger loadGen = new AtomicInteger();

    volatile long stamp = -1;
    volatile int bakedDim = -1;
    boolean hasWallpaper;
    Legibility wallFit;  // how much veil the wallpaper needs behind text (null: no wallpaper)
    private boolean folderBusy;
    /** The app whose image the picture pickers set (hold OK → Change image), or null for the wallpaper. */
    private String pictureFor;

    WallpaperController(HomeActivity activity) {
        this.a = activity;
    }

    boolean ownWallpaper() {
        File dir = a.getExternalFilesDir(null);
        if (dir == null) return false;
        for (String n : new String[]{"wallpaper.jpg", "wallpaper.png", "wallpaper.webp"}) {
            if (new File(dir, n).isFile()) return true;
        }
        return false;
    }

    boolean hasConfiguredWallpaper() {
        return hasWallpaper || ownWallpaper() || a.prefs.getBoolean("bing_wallpaper", false);
    }

    String label() {
        String folder = a.prefs.getString("wall_folder_name", null);
        if (ownWallpaper()) return folder != null ? "A picture a day from " + folder : "Your picture";
        return a.prefs.getBoolean("bing_wallpaper", false) ? "Picture of the day" : "Off";
    }

    /** Seven-stop edge veil over a wallpaper for the active look preset ({@code Vivid} / {@code Balanced} / {@code Cinema}). */
    int[] scrim(int dimPreset) {
        return wallFit == null ? null : computeScrim(wallFit, dimPreset);
    }

    private static int[] computeScrim(Legibility fit, int dimPreset) {
        int idx = Math.max(0, Math.min(BASE_ALPHAS.length - 1, dimPreset));
        float[] a = BASE_ALPHAS[idx].clone();
        float topNeed = fit != null ? fit.topNeed : 0f;
        float capNeed = fit != null ? fit.captionNeed : 0f;
        if (idx == 0) {
            a[0] = Math.min(0.24f, Math.max(a[0], topNeed * 0.65f));
            a[1] = Math.min(0.16f, Math.max(a[1], topNeed * 0.45f));
            a[4] = Math.min(0.24f, Math.max(a[4], capNeed * 0.65f));
        } else if (idx == 1) {
            a[0] = Math.min(0.40f, Math.max(a[0], topNeed));
            a[1] = Math.min(0.28f, Math.max(a[1], topNeed * 0.72f));
            a[4] = Math.min(0.36f, Math.max(a[4], capNeed * 0.90f));
        } else {
            a[0] = Math.min(0.60f, Math.max(a[0], topNeed + 0.16f));
            a[1] = Math.min(0.48f, Math.max(a[1], topNeed + 0.06f));
            a[4] = Math.min(0.52f, Math.max(a[4], capNeed + 0.12f));
        }
        int[] out = new int[a.length];
        for (int i = 0; i < a.length; i++) {
            out[i] = (Math.round(a[i] * 255f) << 24) | SCRIM_RGB;
        }
        return out;
    }

    /** Velora settings → Wallpaper: a picture of your own (from your phone or this TV), Bing's, or none. */
    void openMenu() {
        a.beginMenu(a.settingsAt, "Wallpaper  ·  now: " + label());
        a.addRow("From your phone", "scan a QR code", () -> { pictureFor = null; openPhonePicker(); }, false);
        a.addRow("From this TV", "Pictures, Downloads, USB drives", () -> { pictureFor = null; openTvPictures(); }, false);
        final View[] bingRow = new View[1];
        bingRow[0] = a.addRow("Picture of the day", a.prefs.getBoolean("bing_wallpaper", false) ? "On" : "Off", () -> {
            boolean on = !a.prefs.getBoolean("bing_wallpaper", false);
            a.prefs.edit().putBoolean("bing_wallpaper", on).apply();
            if (on) a.bing.refreshIfStale(this::load); else { a.bing.clear(); load(); }
            HomeActivity.setStatus(bingRow[0], on ? (ownWallpaper() ? "On · after your picture" : "On") : "Off");
        }, true);
        if (ownWallpaper()) a.addRow("Remove your picture", a.prefs.getBoolean("bing_wallpaper", false) ? "back to Bing's" : null, () -> {
            stopFolder();
            removeOwnWallpaper();
            load();
            Toast.makeText(a, "Your picture is removed", Toast.LENGTH_SHORT).show();
        }, false);
        a.showMenu(420);
    }

    /** Hold OK on an app → Change image: a picture of your own for its tile, from your phone or this TV. */
    void openTileImage(String pkg) {
        a.beginMenu(HomeActivity.P_CONTROL, a.settings.labelOf(pkg) + "  ·  image");
        a.settings.anchorToApp(pkg);
        a.addRow("From your phone", "scan a QR code", () -> { pictureFor = pkg; openPhonePicker(); }, false);
        a.addRow("From this TV", "Pictures, Downloads, USB drives", () -> { pictureFor = pkg; openTvPictures(); }, false);
        File own = AppEntry.customImage(pkg);
        if (own != null && own.isFile()) a.addRow("Original image", null, () -> {
            own.delete();
            a.reloadApps();
            Toast.makeText(a, a.settings.labelOf(pkg) + " has its own image again", Toast.LENGTH_SHORT).show();
        }, false);
        a.showMenu(380);
    }

    /** Your own wallpaper (files/wallpaper.jpg|png|webp) replaces the soft backdrop. Decoded off the main thread. */
    void load() {
        final boolean useBing = a.prefs.getBoolean("bing_wallpaper", false);
        final DisplayMetrics dm = a.getResources().getDisplayMetrics();
        final int sw = a.backdrop.getWidth() > 0 ? a.backdrop.getWidth() : dm.widthPixels;
        final int sh = a.backdrop.getHeight() > 0 ? a.backdrop.getHeight() : dm.heightPixels;
        final int wantDim = a.wallpaperDim();
        final int gen = loadGen.incrementAndGet();
        HomeActivity.background.execute(() -> {
            if (gen != loadGen.get()) return;
            File dir = a.getExternalFilesDir(null);
            File f = null;
            if (dir != null) {
                for (String name : new String[]{"wallpaper.jpg", "wallpaper.png", "wallpaper.webp"}) {
                    File c = new File(dir, name);
                    if (c.isFile()) { f = c; break; }
                }
                // No picture of your own: Bing's, when that's on.
                File b = new File(dir, Bing.FILE);
                if (f == null && useBing && b.isFile()) f = b;
            }
            final long newStamp = f == null ? 0 : f.lastModified() ^ f.length();
            if (newStamp == stamp && (f == null || bakedDim == wantDim)) return;
            if (f == null) {
                a.runOnUiThread(() -> {
                    if (gen != loadGen.get()) return;
                    stamp = 0;
                    bakedDim = -1;
                    hasWallpaper = false;
                    wallFit = null;
                    a.backdrop.setScrimStops(null, null);
                    a.backdrop.setWallpaper(null);
                    a.updateAmbient();
                });
                return;
            }
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getPath(), o);
            // Full size and full colour: at half size, or in 16-bit colour, a photo looks soft and skies band.
            o.inSampleSize = 1;
            while (o.outWidth / (o.inSampleSize * 2) >= sw) o.inSampleSize *= 2;
            o.inJustDecodeBounds = false;
            o.inPreferredConfig = Bitmap.Config.RGB_565;
            Bitmap bmp = BitmapFactory.decodeFile(f.getPath(), o);
            if (bmp != null) {
                if (gen != loadGen.get()) {
                    bmp.recycle();
                    return;
                }
                final Legibility fit = Legibility.of(bmp, SCRIM_RGB);
                final int[] veil = computeScrim(fit, wantDim);
                // Pre-crop and pre-veil to exact screen size once in memory so Backdrop.onDraw() runs a single 1:1 GPU blit.
                Bitmap out = bmp;
                if (sw > 0 && sh > 0) {
                    Bitmap baked = Bitmap.createBitmap(sw, sh, Bitmap.Config.RGB_565);
                    Canvas c = new Canvas(baked);
                    float s = Math.max((float) sw / bmp.getWidth(), (float) sh / bmp.getHeight());
                    float iw = bmp.getWidth() * s, ih = bmp.getHeight() * s;
                    RectF dst = new RectF((sw - iw) / 2f, (sh - ih) / 2f, (sw + iw) / 2f, (sh + ih) / 2f);
                    Paint p = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
                    c.drawBitmap(bmp, null, dst, p);
                    bmp.recycle();
                    if (veil != null) {
                        Paint vp = new Paint(Paint.DITHER_FLAG);
                        vp.setShader(new LinearGradient(0, 0, 0, sh, veil, SCRIM_POS, Shader.TileMode.CLAMP));
                        c.drawRect(0, 0, sw, sh, vp);
                    }
                    out = baked;
                }
                // Blur AFTER baking the scrim so the Dock refracts the exact luminance of the backdrop behind it.
                final Bitmap glassBmp = a.lite ? null : FrostedGlass.blurFromSource(out);
                Bitmap gpu = out.copy(Bitmap.Config.HARDWARE, false);
                if (gpu != null) { out.recycle(); out = gpu; }
                final Bitmap finalBmp = out;
                final boolean prebaked = finalBmp.getWidth() == sw && finalBmp.getHeight() == sh;
                Log.i(TAG, String.format(Locale.US,
                        "Wallpaper baked: look=%s topNeed=%.2f capNeed=%.2f stops=[%.2f,%.2f,%.2f,%.2f,%.2f,%.2f,%.2f]",
                        HomeActivity.WALLPAPER_DIM_LABELS[wantDim], fit.topNeed, fit.captionNeed,
                        (veil[0] >>> 24) / 255f, (veil[1] >>> 24) / 255f, (veil[2] >>> 24) / 255f,
                        (veil[3] >>> 24) / 255f, (veil[4] >>> 24) / 255f, (veil[5] >>> 24) / 255f,
                        (veil[6] >>> 24) / 255f));
                a.runOnUiThread(() -> {
                    if (gen != loadGen.get()) {
                        finalBmp.recycle();
                        if (glassBmp != null) glassBmp.recycle();
                        return;
                    }
                    stamp = newStamp;
                    bakedDim = wantDim;
                    hasWallpaper = true;
                    wallFit = fit;
                    a.backdrop.setScrimStops(veil, SCRIM_POS);
                    if (prebaked) a.backdrop.setWallpaperBaked(finalBmp);
                    else a.backdrop.setWallpaper(finalBmp);
                    a.frostedGlass.setBlurred(glassBmp);
                });
            }
        });
    }

    /**
     * Once a day, the next picture from the wallpaper folder (in name order, round again after the last), saved like
     * one you picked. A folder that's gone (a USB drive unplugged) leaves the last picture up.
     */
    void nextFromFolder(Runnable then) {
        String folder = a.prefs.getString("wall_folder", null);
        Calendar now = Calendar.getInstance();
        int today = now.get(Calendar.YEAR) * 1000 + now.get(Calendar.DAY_OF_YEAR);
        if (folder == null || folderBusy || a.prefs.getInt("wall_folder_day", 0) == today) return;
        folderBusy = true;
        String last = a.prefs.getString("wall_folder_last", null);
        HomeActivity.background.execute(() -> {
            String next = null;
            try {
                int cut = folder.lastIndexOf('/');
                Uri base = MediaStore.Images.Media.getContentUri(folder.substring(0, cut));
                List<String> uris = new ArrayList<>();
                try (Cursor c = a.getContentResolver().query(base, new String[]{MediaStore.Images.Media._ID},
                        MediaStore.Images.Media.BUCKET_ID + "=?", new String[]{folder.substring(cut + 1)},
                        MediaStore.Images.Media.DISPLAY_NAME + " ASC")) {
                    while (c != null && c.moveToNext()) uris.add(ContentUris.withAppendedId(base, c.getLong(0)).toString());
                }
                if (!uris.isEmpty()) next = uris.get((uris.indexOf(last) + 1) % uris.size());
            } catch (RuntimeException e) {
                Log.w(TAG, "Couldn't read the wallpaper folder: " + e);
            }
            final String pick = next;
            boolean ok = pick != null && savePicture(() -> {
                try { return a.getContentResolver().openInputStream(Uri.parse(pick)); }
                catch (FileNotFoundException e) { throw new RuntimeException(e); }
            }, null);
            a.runOnUiThread(() -> {
                folderBusy = false;
                // Tried today either way: a folder that's gone is tried again tomorrow, not every minute.
                if (a.prefs.getString("wall_folder", "").equals(folder)) {
                    SharedPreferences.Editor e = a.prefs.edit().putInt("wall_folder_day", today);
                    if (ok) e.putString("wall_folder_last", pick);
                    e.apply();
                }
                if (ok) load();
                if (then != null) then.run();
            });
        });
    }

    void onPicturesPermissionResult() {
        if (a.checkSelfPermission(picturesPermission()) == PackageManager.PERMISSION_GRANTED) openTvPictures();
    }

    private void pictureSaved(String pkg, boolean ok) {
        if (pkg == null) {
            if (ok) stopFolder();
            Toast.makeText(a, ok ? "Your picture is the wallpaper now" : "Couldn't use that picture", Toast.LENGTH_SHORT).show();
            if (ok) load();
            return;
        }
        Toast.makeText(a, ok ? "Your picture is on " + a.settings.labelOf(pkg) + " now" : "Couldn't use that picture", Toast.LENGTH_SHORT).show();
        if (ok) a.reloadApps();
    }

    private void stopFolder() {
        a.prefs.edit().remove("wall_folder").remove("wall_folder_name").remove("wall_folder_last").remove("wall_folder_day").apply();
    }

    private void removeOwnWallpaper() {
        File dir = a.getExternalFilesDir(null);
        if (dir == null) return;
        for (String n : new String[]{"wallpaper.jpg", "wallpaper.png", "wallpaper.webp"}) new File(dir, n).delete();
    }

    private boolean savePicture(Supplier<InputStream> open, String pkg) {
        final int w = pkg == null ? 1920 : 640, h = pkg == null ? 1080 : 360;
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            try (InputStream in = open.get()) { BitmapFactory.decodeStream(in, null, o); }
            if (o.outWidth <= 0 || o.outHeight <= 0) return false;
            o.inSampleSize = 1;
            while (o.outWidth / (o.inSampleSize * 2) >= w && o.outHeight / (o.inSampleSize * 2) >= h) o.inSampleSize *= 2;
            o.inJustDecodeBounds = false;
            Bitmap src;
            try (InputStream in = open.get()) { src = BitmapFactory.decodeStream(in, null, o); }
            if (src == null) return false;
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
            float k = Math.max(w / (float) src.getWidth(), h / (float) src.getHeight());
            float sw = src.getWidth() * k, sh = src.getHeight() * k;
            new Canvas(out).drawBitmap(src, null,
                    new RectF((w - sw) / 2, (h - sh) / 2, (w + sw) / 2, (h + sh) / 2), new Paint(Paint.FILTER_BITMAP_FLAG));
            src.recycle();
            File dir = pkg == null ? a.getExternalFilesDir(null) : AppEntry.customDir;
            if (dir == null || (!dir.isDirectory() && !dir.mkdirs())) return false;
            File tmp = new File(dir, pkg == null ? "wallpaper.tmp" : pkg + ".tmp");
            try (FileOutputStream f = new FileOutputStream(tmp)) {
                out.compress(Bitmap.CompressFormat.JPEG, 90, f);
            }
            out.recycle();
            if (pkg != null) return tmp.renameTo(AppEntry.customImage(pkg));
            removeOwnWallpaper();
            return tmp.renameTo(new File(dir, "wallpaper.jpg"));
        } catch (Exception | OutOfMemoryError e) {
            Log.w(TAG, "Couldn't save the wallpaper: " + e);
            return false;
        }
    }

    /** Wallpaper → From your phone: the phone page's photo picker, behind a QR code. */
    private void openPhonePicker() {
        InetAddress lan = PhonePage.lanAddress(a);
        if (lan == null) {
            Toast.makeText(a, "The TV isn't on a home Wi-Fi or Ethernet network, so the phone can't reach it", Toast.LENGTH_LONG).show();
            return;
        }
        final String target = pictureFor;
        TextView status = new TextView(a);
        AlertDialog[] dialog = new AlertDialog[1];
        PhonePage page;
        try {
            page = new PhonePage(lan, PhonePage.Mode.WALLPAPER, target == null ? "the TV screen" : a.settings.labelOf(target) + "'s tile", new PhonePage.Listener() {
                @Override public void checking() {
                    a.runOnUiThread(() -> status.setText("Saving your picture…"));
                }

                @Override public List<String> acceptWallpaper(byte[] jpeg) {
                    boolean ok = savePicture(() -> new ByteArrayInputStream(jpeg), target);
                    a.runOnUiThread(() -> {
                        if (dialog[0] != null) dialog[0].dismiss();
                        pictureSaved(target, ok);
                    });
                    return Collections.singletonList(ok ? "Done: it's on your TV now." : "The TV couldn't use that picture. Try another one.");
                }

                @Override public void closed(boolean expired) {
                    if (expired) a.runOnUiThread(() -> status.setText("This code has expired. Close it and open From your phone again."));
                }
            });
        } catch (IOException e) {
            Toast.makeText(a, "Couldn't open the page for your phone", Toast.LENGTH_SHORT).show();
            return;
        }
        dialog[0] = a.systemMenus.showQrDialog(
                target == null ? "Wallpaper from your phone" : "A picture for " + a.settings.labelOf(target),
                "Scan this with your phone's camera (on the same Wi-Fi as the TV), then choose a photo.",
                page, status, "Waiting for your phone… The page works once, for 5 minutes.");
    }

    private String picturesPermission() {
        return Build.VERSION.SDK_INT >= 33 ? "android.permission.READ_MEDIA_IMAGES" : Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    /**
     * Wallpaper → From this TV: the newest pictures Android knows of, on the TV and any USB drive, each with a small
     * preview; OK makes one the wallpaper. Asks for the permission first.
     */
    private void openTvPictures() {
        if (a.checkSelfPermission(picturesPermission()) != PackageManager.PERMISSION_GRANTED) {
            a.requestPermissions(new String[]{picturesPermission()}, REQ_PICTURES);
            return;
        }
        HomeActivity.background.execute(() -> {
            List<String[]> found = new ArrayList<>();  // uri, name, folder, volume, folder id
            Set<String> volumes = Build.VERSION.SDK_INT >= 29
                    ? MediaStore.getExternalVolumeNames(a) : Collections.singleton("external");
            List<long[]> order = new ArrayList<>();
            for (String vol : volumes) {
                Uri base = MediaStore.Images.Media.getContentUri(vol);
                String[] cols = {MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME,
                        MediaStore.Images.Media.BUCKET_DISPLAY_NAME, MediaStore.Images.Media.DATE_MODIFIED,
                        MediaStore.Images.Media.BUCKET_ID};
                try (Cursor c = a.getContentResolver().query(base, cols, null, null,
                        MediaStore.Images.Media.DATE_MODIFIED + " DESC")) {
                    while (c != null && c.moveToNext() && found.size() < MAX_PICTURES * 4) {
                        found.add(new String[]{ContentUris.withAppendedId(base, c.getLong(0)).toString(),
                                c.getString(1), c.getString(2) == null ? "" : c.getString(2), vol, c.getString(4)});
                        order.add(new long[]{c.getLong(3), found.size() - 1});
                    }
                } catch (RuntimeException e) {
                    Log.w(TAG, "Couldn't list pictures on " + vol + ": " + e);
                }
            }
            order.sort((x, y) -> Long.compare(y[0], x[0]));  // newest first across the TV and USB drives
            List<String[]> pics = new ArrayList<>();
            for (long[] o : order) if (pics.size() < MAX_PICTURES) pics.add(found.get((int) o[1]));
            a.runOnUiThread(() -> showTvPictures(pics));
        });
    }

    private void showTvPictures(List<String[]> pics) {
        final String target = pictureFor;
        a.beginMenu(a.settingsAt, pics.isEmpty() ? "No pictures on this TV"
                : target == null ? "Wallpaper  ·  OK on a folder or a picture" : a.settings.labelOf(target) + "  ·  OK on a picture to use it");
        if (target != null) a.settings.anchorToApp(target);
        if (pics.isEmpty()) {
            a.addRow("Copy pictures to Pictures or Downloads, or plug in a USB drive", null, () -> { }, true);
            a.showMenu(460);
            return;
        }
        // The wallpaper can also come from a folder: a new picture from it each day. Each folder shows its newest.
        Set<String> folders = new HashSet<>();
        if (target == null) for (String[] pic : pics) {
            if (pic[4] == null || folders.size() >= MAX_FOLDERS || !folders.add(pic[3] + "/" + pic[4])) continue;
            String name = pic[2].isEmpty() ? "Pictures" : pic[2];
            addThumb(a.addRow(name, "a new picture each day", () -> useFolder(pic[3], pic[4], name), false), Uri.parse(pic[0]));
        }
        for (String[] pic : pics) {
            Uri uri = Uri.parse(pic[0]);
            View row = a.addRow(pic[1], pic[2], () -> {
                if (target == null) Toast.makeText(a, "Setting the wallpaper…", Toast.LENGTH_SHORT).show();
                HomeActivity.background.execute(() -> {
                    boolean ok = savePicture(() -> {
                        try { return a.getContentResolver().openInputStream(uri); }
                        catch (FileNotFoundException e) { throw new RuntimeException(e); }
                    }, target);
                    a.runOnUiThread(() -> pictureSaved(target, ok));
                });
            }, false);
            addThumb(row, uri);
        }
        a.showMenu(520);
    }

    private void addThumb(View row, Uri uri) {
        ImageView thumb = new ImageView(a);
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumb.setBackground(a.rounded(a.theme.tileBg, 0, 4));
        thumb.setClipToOutline(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(a.px(64), a.px(36));
        lp.setMarginEnd(a.px(12));
        lp.gravity = Gravity.CENTER_VERTICAL;
        ((LinearLayout) row).addView(thumb, 0, lp);
        final int gen = a.menuGen;
        Work.io().execute(() -> {
            if (a.menuGen != gen) return;
            Bitmap t = thumbnail(uri);
            if (t != null) a.runOnUiThread(() -> {
                if (a.menuGen == gen) thumb.setImageBitmap(t);
            });
        });
    }

    private void useFolder(String volume, String id, String name) {
        a.prefs.edit().putString("wall_folder", volume + "/" + id).putString("wall_folder_name", name)
                .remove("wall_folder_last").remove("wall_folder_day").apply();
        Toast.makeText(a, "Setting the wallpaper…", Toast.LENGTH_SHORT).show();
        nextFromFolder(() -> Toast.makeText(a, ownWallpaper() ? "A new picture from " + name + " each day"
                : "Couldn't use a picture from " + name, Toast.LENGTH_SHORT).show());
    }

    private Bitmap thumbnail(Uri uri) {
        try {
            if (Build.VERSION.SDK_INT >= 29) return a.getContentResolver().loadThumbnail(uri, new Size(a.px(128), a.px(72)), null);
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            try (InputStream in = a.getContentResolver().openInputStream(uri)) { BitmapFactory.decodeStream(in, null, o); }
            o.inSampleSize = 1;
            while (o.outWidth / (o.inSampleSize * 2) >= a.px(128)) o.inSampleSize *= 2;
            o.inJustDecodeBounds = false;
            try (InputStream in = a.getContentResolver().openInputStream(uri)) { return BitmapFactory.decodeStream(in, null, o); }
        } catch (Exception | OutOfMemoryError e) {
            return null;
        }
    }
}
