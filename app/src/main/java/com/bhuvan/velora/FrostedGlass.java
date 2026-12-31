package com.bhuvan.velora;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.util.DisplayMetrics;
import android.view.View;

import java.util.WeakHashMap;

/**
 * Static frosted-glass surface backed by a single 192x108 blurred snapshot of the current backdrop or wallpaper.
 * Unlike a per-frame UI-thread blur loop, the blur runs off-thread only when the underlying image changes, so
 * steady-state rendering uses one GPU BitmapShader pass with 0% idle CPU.
 */
final class FrostedGlass {
    static final int W = 192, H = 108;
    private static final int BLUR_RADIUS = 3;
    static final String[] DOCK_LABELS = {"Clear · 0%", "Subtle · 25%", "Balanced · 50%", "Deep · 75%", "Dark · 100%"};
    static final String[] MENU_LABELS = {"Airy · 45%", "Balanced · 72%", "Deep · 88%", "Solid · 100%"};
    private static final Paint SCALE_PAINT = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private static final ColorMatrixColorFilter DOCK_GLASS_FILTER = createDockGlassFilter();

    private static ColorMatrixColorFilter createDockGlassFilter() {
        ColorMatrix sat = new ColorMatrix();
        sat.setSaturation(1.22f);
        ColorMatrix lift = new ColorMatrix(new float[]{
                1.22f, 0f,    0f,    0f, 5f,
                0f,    1.22f, 0f,    0f, 5f,
                0f,    0f,    1.22f, 0f, 5f,
                0f,    0f,    0f,    1f, 0f
        });
        sat.postConcat(lift);
        return new ColorMatrixColorFilter(sat);
    }

    private Bitmap blurred;
    private int blurGen;
    private int dockLevel = 2; // Balanced · 50%
    private int menuLevel = 1; // Balanced · 72%
    private final WeakHashMap<View, Boolean> hosts = new WeakHashMap<>();

    boolean isReady() {
        return blurred != null && !blurred.isRecycled();
    }

    void invalidateHosts() {
        for (View v : hosts.keySet()) {
            if (v != null && v.isAttachedToWindow()) v.invalidate();
        }
    }

    /** Updates glass presets and repaints all attached surfaces (menu + dock behind it) in place. */
    void setLevels(int dock, int menu) {
        dockLevel = clamp(dock, 0, DOCK_LABELS.length - 1);
        menuLevel = clamp(menu, 0, MENU_LABELS.length - 1);
        invalidateHosts();
    }

    /** Swaps the current 192x108 blurred backdrop and invalidates all attached frosted surfaces. */
    void setBlurred(Bitmap bmp) {
        blurred = bmp;
        blurGen++;
        invalidateHosts();
    }

    /**
     * Scales {@code src} into 192x108 ARGB_8888 and applies a 3-pass separable sliding-window box blur.
     * Call off the main thread only; never pass a {@link Bitmap.Config#HARDWARE} bitmap.
     */
    static Bitmap blurFromSource(Bitmap src) {
        if (src == null || src.isRecycled() || src.getConfig() == Bitmap.Config.HARDWARE) return null;
        Bitmap out = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        new Canvas(out).drawBitmap(src, null, new Rect(0, 0, W, H), SCALE_PAINT);
        int n = W * H;
        int[] srcPx = new int[n];
        int[] tmpPx = new int[n];
        out.getPixels(srcPx, 0, W, 0, 0, W, H);
        for (int pass = 0; pass < 3; pass++) {
            boxBlurH(srcPx, tmpPx, W, H, BLUR_RADIUS);
            boxBlurV(tmpPx, srcPx, W, H, BLUR_RADIUS);
        }
        out.setPixels(srcPx, 0, W, 0, 0, W, H);
        return out;
    }

    private static void boxBlurH(int[] src, int[] dst, int w, int h, int r) {
        int div = r * 2 + 1;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            int rs = 0, gs = 0, bs = 0;
            for (int i = -r; i <= r; i++) {
                int c = src[row + clamp(i, 0, w - 1)];
                rs += (c >>> 16) & 0xFF;
                gs += (c >>> 8) & 0xFF;
                bs += c & 0xFF;
            }
            for (int x = 0; x < w; x++) {
                dst[row + x] = 0xFF000000 | ((rs / div) << 16) | ((gs / div) << 8) | (bs / div);
                int cOut = src[row + Math.max(0, x - r)];
                int cIn = src[row + Math.min(w - 1, x + r + 1)];
                rs += ((cIn >>> 16) & 0xFF) - ((cOut >>> 16) & 0xFF);
                gs += ((cIn >>> 8) & 0xFF) - ((cOut >>> 8) & 0xFF);
                bs += (cIn & 0xFF) - (cOut & 0xFF);
            }
        }
    }

    private static void boxBlurV(int[] src, int[] dst, int w, int h, int r) {
        int div = r * 2 + 1;
        for (int x = 0; x < w; x++) {
            int rs = 0, gs = 0, bs = 0;
            for (int i = -r; i <= r; i++) {
                int c = src[clamp(i, 0, h - 1) * w + x];
                rs += (c >>> 16) & 0xFF;
                gs += (c >>> 8) & 0xFF;
                bs += c & 0xFF;
            }
            for (int y = 0; y < h; y++) {
                dst[y * w + x] = 0xFF000000 | ((rs / div) << 16) | ((gs / div) << 8) | (bs / div);
                int cOut = src[Math.max(0, y - r) * w + x];
                int cIn = src[Math.min(h - 1, y + r + 1) * w + x];
                rs += ((cIn >>> 16) & 0xFF) - ((cOut >>> 16) & 0xFF);
                gs += ((cIn >>> 8) & 0xFF) - ((cOut >>> 8) & 0xFF);
                bs += (cIn & 0xFF) - (cOut & 0xFF);
            }
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : Math.min(v, hi);
    }

    /** Creates a frosted glass Drawable bound to {@code host}'s window position. */
    Drawable surface(View host, float radiusPx, float[] radiiPx, boolean isMenu, boolean day, float dp) {
        hosts.put(host, Boolean.TRUE);
        return new SurfaceDrawable(host, radiusPx, radiiPx, isMenu, day, dp);
    }

    private final class SurfaceDrawable extends Drawable {
        private final View host;
        private final float radiusPx;
        private final float[] radiiPx;
        private final boolean isMenu, day;
        private final float dp;

        private final Paint glassPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
        private final Paint adaptiveVeilPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint sheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
        private final Paint outerHairlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final RectF outerRect = new RectF();
        private final RectF strokeRect = new RectF();
        private final Path clipPath = new Path();
        private final Matrix localMatrix = new Matrix();
        private final int[] loc = new int[2];
        private float cachedW = -1f, cachedH = -1f, cachedTop = Float.NaN, cachedLuma = 0.25f;
        private int sampledGen = -1, cachedLocX = Integer.MIN_VALUE, cachedLocY = Integer.MIN_VALUE;
        private BitmapShader localShader;
        private int shaderGen = -1;
        private int drawableAlpha = 255;
        private ColorFilter externalFilter;

        SurfaceDrawable(View host, float radiusPx, float[] radiiPx, boolean isMenu, boolean day, float dp) {
            this.host = host;
            this.radiusPx = radiusPx;
            this.radiiPx = radiiPx;
            this.isMenu = isMenu;
            this.day = day;
            this.dp = dp;
            rimPaint.setStyle(Paint.Style.STROKE);
            rimPaint.setStrokeWidth(Math.max(1f, dp));
            outerHairlinePaint.setStyle(Paint.Style.STROKE);
            outerHairlinePaint.setStrokeWidth(Math.max(1f, dp));
            outerHairlinePaint.setColor(day ? 0x1A000000 : 0x30000000);
        }

        private int menuTint(boolean hasShader, float luma) {
            if (!day && hasShader && menuLevel != 3) {
                int baseAlpha = menuLevel == 0 ? 0x73 : (menuLevel == 2 ? 0xE0 : 0xB8);
                int a = baseAlpha;
                if (luma < 0.24f) {
                    a = Math.max(0x5A, baseAlpha - Math.round((0.24f - luma) / 0.24f * 18f));
                } else if (luma > 0.34f) {
                    a = Math.min(0xEA, baseAlpha + Math.round(Math.min(1f, (luma - 0.34f) / 0.50f) * 42f));
                }
                return (a << 24) | 0x14161B;
            }
            switch (menuLevel) {
                case 0:  return day ? (hasShader ? 0xADF6F7FA : 0xE6FFFFFF) : (hasShader ? 0x7314161B : 0xCC18191D);
                case 2:  return day ? (hasShader ? 0xEBF6F7FA : 0xFAFFFFFF) : (hasShader ? 0xE014161B : 0xF818191D);
                case 3:  return day ? 0xFFF8F9FB : 0xFF1A1B1F;
                default: return day ? (hasShader ? 0xD6F6F7FA : 0xF5FFFFFF) : (hasShader ? 0xB814161B : 0xF218191D);
            }
        }

        private int dockTint(boolean hasShader, float luma) {
            if (!day && hasShader && (dockLevel == 3 || dockLevel == 4)) {
                int base = dockLevel == 3 ? 0x48 : 0x8C;
                int a = luma > 0.40f
                        ? Math.min(0xC4, base + Math.round(Math.min(1f, (luma - 0.40f) / 0.45f) * 36f))
                        : base;
                return (a << 24) | 0x12141A;
            }
            switch (dockLevel) {
                case 0:  return day ? 0x52FFFFFF : 0x14FFFFFF;
                case 1:  return day ? (hasShader ? 0x60FFFFFF : 0x78FFFFFF) : (hasShader ? 0x16FFFFFF : 0x14FFFFFF);
                case 3:  return day ? (hasShader ? 0xA8F6F7FA : 0xC4FFFFFF) : (hasShader ? 0x4812141A : 0x5812141A);
                case 4:  return day ? (hasShader ? 0xCCF6F7FA : 0xE6FFFFFF) : (hasShader ? 0x8C12141A : 0x9C12141A);
                default: return day ? (hasShader ? 0x78FFFFFF : 0x94FFFFFF) : (hasShader ? 0x1AFFFFFF : 0x16FFFFFF);
            }
        }

        private static float sampleBackdropLuma(Bitmap bmp, int locX, int locY, float w, float h, DisplayMetrics dm) {
            if (bmp == null || bmp.isRecycled() || dm.widthPixels <= 0 || dm.heightPixels <= 0) return 0.25f;
            try {
                float sx = W / (float) dm.widthPixels;
                float sy = H / (float) dm.heightPixels;
                float sum = 0f;
                int count = 0;
                for (int i = 0; i < 8; i++) {
                    int x = clamp(Math.round((locX + w * ((i + 0.5f) / 8f)) * sx), 0, W - 1);
                    for (int j = 0; j < 4; j++) {
                        int y = clamp(Math.round((locY + h * ((j + 0.5f) / 4f)) * sy), 0, H - 1);
                        int c = bmp.getPixel(x, y);
                        sum += (0.299f * ((c >>> 16) & 0xFF)
                                + 0.587f * ((c >>> 8) & 0xFF)
                                + 0.114f * (c & 0xFF)) / 255f;
                        count++;
                    }
                }
                return count > 0 ? sum / count : 0.25f;
            } catch (Throwable ignored) {
                return 0.25f;
            }
        }

        private static int scaleAlpha(int argb, int alpha255) {
            if (alpha255 >= 255) return argb;
            int a = (((argb >>> 24) * alpha255) + 127) / 255;
            return (a << 24) | (argb & 0x00FFFFFF);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            if (b.isEmpty()) return;
            rect.set(b);
            Bitmap bmp = FrostedGlass.this.blurred;
            boolean hasSh = bmp != null && !bmp.isRecycled();
            boolean useBlur = isMenu ? (hasSh && menuLevel != 3) : (hasSh && dockLevel != 0);
            if (!hasSh && localShader != null) {
                localShader = null;
                shaderGen = -1;
                glassPaint.setShader(null);
            }

            float w = rect.width(), h = rect.height();
            boolean geomChanged = Math.abs(w - cachedW) > 0.5f || Math.abs(h - cachedH) > 0.5f || rect.top != cachedTop;
            if (geomChanged) {
                cachedW = w;
                cachedH = h;
                cachedTop = rect.top;
                float sheenFrac = day ? 0.36f : (isMenu ? 0.28f : 0.42f);
                int sheenTop = day ? 0x42FFFFFF : (isMenu ? 0x16FFFFFF : 0x22FFFFFF);
                sheenPaint.setShader(new LinearGradient(
                        0, rect.top, 0, rect.top + h * sheenFrac,
                        sheenTop, 0x00FFFFFF, Shader.TileMode.CLAMP));

                int[] rimColors;
                float[] rimStops;
                if (day) {
                    rimColors = isMenu ? new int[]{0x30000000, 0x18000000} : new int[]{0xF2FFFFFF, 0x66FFFFFF};
                    rimStops = null;
                } else if (isMenu) {
                    rimColors = new int[]{0x5EFFFFFF, 0x24FFFFFF, 0x14FFFFFF, 0x30FFFFFF};
                    rimStops = new float[]{0f, 0.28f, 0.65f, 1f};
                } else {
                    rimColors = new int[]{0x68FFFFFF, 0x26FFFFFF, 0x12FFFFFF, 0x22FFFFFF, 0x42FFFFFF};
                    rimStops = new float[]{0f, 0.22f, 0.52f, 0.80f, 1f};
                }
                rimPaint.setShader(new LinearGradient(
                        rect.left, rect.top, day ? rect.left : rect.right, rect.bottom,
                        rimColors, rimStops, Shader.TileMode.CLAMP));
            }

            if (useBlur) {
                boolean shaderRecreated = localShader == null || shaderGen != blurGen;
                if (shaderRecreated) {
                    localShader = new BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                    shaderGen = blurGen;
                }
                host.getLocationInWindow(loc);
                DisplayMetrics dm = host.getResources().getDisplayMetrics();
                boolean locChanged = loc[0] != cachedLocX || loc[1] != cachedLocY;
                if (shaderRecreated || geomChanged || sampledGen != blurGen || locChanged) {
                    cachedLocX = loc[0];
                    cachedLocY = loc[1];
                    if (loc[1] + h > 0 && loc[1] < dm.heightPixels) {
                        sampledGen = blurGen;
                        cachedLuma = sampleBackdropLuma(bmp, loc[0], loc[1], w, h, dm);
                    }
                    localMatrix.setScale(dm.widthPixels / (float) W, dm.heightPixels / (float) H);
                    localMatrix.postTranslate(-loc[0], -loc[1]);
                    localShader.setLocalMatrix(localMatrix);
                }
                glassPaint.setShader(localShader);
            }

            int blurAlpha = !isMenu && dockLevel == 1 ? 145 : 255;
            int tintColor = isMenu ? menuTint(hasSh, cachedLuma) : dockTint(hasSh, cachedLuma);
            ColorFilter glassFilter = (!isMenu && !day && (dockLevel == 1 || dockLevel == 2)) ? DOCK_GLASS_FILTER : null;
            int extraVeilAlpha = (!isMenu && !day && useBlur && (dockLevel == 1 || dockLevel == 2) && cachedLuma > 0.36f)
                    ? Math.round(Math.min(1f, (cachedLuma - 0.36f) / 0.48f) * 0.42f * 255f) : 0;

            glassPaint.setAlpha((blurAlpha * drawableAlpha) / 255);
            glassPaint.setColorFilter(externalFilter != null ? externalFilter : glassFilter);
            if (extraVeilAlpha > 0) adaptiveVeilPaint.setColor(scaleAlpha((extraVeilAlpha << 24) | 0x101218, drawableAlpha));
            tintPaint.setColor(scaleAlpha(tintColor, drawableAlpha));

            float outerInset = 0.5f * dp;
            float rimInset = 1.25f * dp;
            outerRect.set(rect.left + outerInset, rect.top + outerInset, rect.right - outerInset, rect.bottom - outerInset);
            strokeRect.set(rect.left + rimInset, rect.top + rimInset, rect.right - rimInset, rect.bottom - rimInset);

            if (radiiPx != null) {
                clipPath.reset();
                clipPath.addRoundRect(rect, radiiPx, Path.Direction.CW);
                int save = canvas.save();
                canvas.clipPath(clipPath);
                if (useBlur) canvas.drawRect(rect, glassPaint);
                if (extraVeilAlpha > 0) canvas.drawRect(rect, adaptiveVeilPaint);
                canvas.drawRect(rect, tintPaint);
                canvas.drawRect(rect, sheenPaint);
                canvas.restoreToCount(save);
                clipPath.reset();
                clipPath.addRoundRect(outerRect, radiiPx, Path.Direction.CW);
                canvas.drawPath(clipPath, outerHairlinePaint);
                clipPath.reset();
                clipPath.addRoundRect(strokeRect, radiiPx, Path.Direction.CW);
                canvas.drawPath(clipPath, rimPaint);
                return;
            }

            if (useBlur) canvas.drawRoundRect(rect, radiusPx, radiusPx, glassPaint);
            if (extraVeilAlpha > 0) canvas.drawRoundRect(rect, radiusPx, radiusPx, adaptiveVeilPaint);
            canvas.drawRoundRect(rect, radiusPx, radiusPx, tintPaint);
            canvas.drawRoundRect(rect, radiusPx, radiusPx, sheenPaint);
            float or = Math.max(0f, radiusPx - outerInset);
            float sr = Math.max(0f, radiusPx - rimInset);
            canvas.drawRoundRect(outerRect, or, or, outerHairlinePaint);
            canvas.drawRoundRect(strokeRect, sr, sr, rimPaint);
        }

        @Override public void setAlpha(int alpha) {
            drawableAlpha = Math.max(0, Math.min(255, alpha));
            sheenPaint.setAlpha(drawableAlpha);
            rimPaint.setAlpha(drawableAlpha);
            outerHairlinePaint.setAlpha(((day ? 0x1A : 0x30) * drawableAlpha + 127) / 255);
            invalidateSelf();
        }

        @Override public void setColorFilter(ColorFilter colorFilter) {
            externalFilter = colorFilter;
            tintPaint.setColorFilter(colorFilter);
            outerHairlinePaint.setColorFilter(colorFilter);
            invalidateSelf();
        }

        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
