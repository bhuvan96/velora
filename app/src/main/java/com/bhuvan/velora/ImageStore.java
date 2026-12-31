package com.bhuvan.velora;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.File;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.function.BooleanSupplier;

/**
 * Shared decoded-bitmap cache, auto-reaping decode pool, accent-color cache, and predictive
 * hero prefetcher for Home cards and channel rows.
 */
final class ImageStore {
    /** Pictures have their own two threads so other background jobs don't queue ahead of UI artwork. */
    static final ExecutorService images = Work.pool(2, "Img");
    /** Decoded card pictures, kept up to about 6 MB (RGB_565 subsampled). */
    static final LruCache<String, Bitmap> bitmaps = new LruCache<String, Bitmap>(6 * 1024 * 1024) {
        @Override protected int sizeOf(String k, Bitmap b) { return b.getByteCount(); }
    };
    private static final Set<String> prefetchInFlight = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final LruCache<String, Integer> artAccents = new LruCache<>(128);
    private static final Paint DECODE_SCALE_PAINT = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);

    private ImageStore() { }

    static Integer accentFor(String fileName) {
        return fileName == null ? null : artAccents.get(fileName);
    }

    private static void cacheAccent(String fileName, Bitmap b) {
        if (artAccents.get(fileName) == null) {
            artAccents.put(fileName, AppEntry.extractAccent(b, 0));
        }
    }

    static void trimToSize(int maxBytes) {
        bitmaps.trimToSize(maxBytes);
    }

    static void evictAll() {
        bitmaps.evictAll();
        artAccents.evictAll();
    }

    /** Photos don't need an alpha channel: RGB_565 halves their memory with no visible difference here. */
    static Bitmap decode(File f, int sample) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getPath(), o);
        if (o.outWidth <= 0) return null;
        int targetW = sample <= 0 ? 300 : sample == 1 ? 880 : 640;
        int inSample = 1;
        while (o.outWidth / (inSample * 2) >= targetW) inSample *= 2;
        o.inJustDecodeBounds = false;
        o.inSampleSize = inSample;
        o.inPreferredConfig = Bitmap.Config.RGB_565;
        Bitmap b = BitmapFactory.decodeFile(f.getPath(), o);
        if (b != null && b.getWidth() > targetW * 1.2f) {
            int nh = Math.max(1, Math.round(b.getHeight() * (targetW / (float) b.getWidth())));
            Bitmap.Config cfg = b.getConfig() == Bitmap.Config.ARGB_8888 && b.hasAlpha()
                    ? Bitmap.Config.ARGB_8888 : Bitmap.Config.RGB_565;
            Bitmap scaled = Bitmap.createBitmap(targetW, nh, cfg);
            new Canvas(scaled).drawBitmap(b, null, new Rect(0, 0, targetW, nh), DECODE_SCALE_PAINT);
            b.recycle();
            b = scaled;
        }
        return b;
    }

    /**
     * Decodes {@code file} at target bucket {@code sample} in the background and binds it to {@code v},
     * running {@code shown} once visible (or immediately when already cached).
     */
    static void loadInto(Activity host, ImageView v, File file, int sample, Runnable shown,
                         BooleanSupplier inFront, Runnable onHeroAccent) {
        if (!inFront.getAsBoolean()) return;
        String want = file.getName() + "@" + sample;
        if (want.equals(v.getTag(R.id.img_state))) {
            // Already decoded or decode in flight: attach callback cleanly without 16ms polling.
            if (shown != null) {
                if (v.getDrawable() != null) shown.run();
                else v.setTag(R.id.img_pending, shown);
            }
            return;
        }
        v.setTag(R.id.img_state, want);
        v.setTag(R.id.img_pending, shown);
        Bitmap hit = bitmaps.get(want);
        if (hit != null) {
            v.setImageBitmap(hit);
            v.setTag(R.id.img_pending, null);
            if (sample == 1) {
                cacheAccent(file.getName(), hit);
                if (onHeroAccent != null) onHeroAccent.run();
            }
            if (shown != null) shown.run();
            return;
        }
        images.execute(() -> {
            if (!inFront.getAsBoolean()) return;
            Bitmap b = decode(file, sample);
            if (b != null) {
                if (sample == 1) cacheAccent(file.getName(), b);
                b.prepareToDraw();
                bitmaps.put(want, b);
            }
            host.runOnUiThread(() -> {
                if (!inFront.getAsBoolean() || !want.equals(v.getTag(R.id.img_state))) return;
                if (b != null) v.setImageBitmap(b);
                if (sample == 1 && onHeroAccent != null) onHeroAccent.run();
                Runnable pending = (Runnable) v.getTag(R.id.img_pending);
                v.setTag(R.id.img_pending, null);
                if (pending != null) pending.run();
            });
        });
    }

    /** Deduplicated predictive decode for adjacent hero cards (sample=1) when navigating with D-pad. */
    static void prefetchHero(File file, BooleanSupplier inFront) {
        if (!inFront.getAsBoolean() || file == null || !file.isFile()) return;
        final String key = file.getName() + "@1";
        if (bitmaps.get(key) != null || !prefetchInFlight.add(key)) return;
        images.execute(() -> {
            try {
                if (!inFront.getAsBoolean() || bitmaps.get(key) != null) return;
                Bitmap b = decode(file, 1);
                if (b != null) {
                    cacheAccent(file.getName(), b);
                    b.prepareToDraw();
                    bitmaps.put(key, b);
                }
            } finally {
                prefetchInFlight.remove(key);
            }
        });
    }
}
