package com.bhuvan.velora;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

/**
 * The whole background in one layer: the theme's gradient, the current pick's image (tiny, so stretching it blurs it
 * for free) or your wallpaper, and the scrim, composed once into a small bitmap and drawn stretched to the screen.
 * Drawing them as separate full-screen views painted every pixel four times a frame, which this TV's GPU couldn't
 * keep up with while scrolling. A new image crossfades (two layers for 450 ms).
 */
public class Backdrop extends View {
    private static final int W = 192, H = 108;      // ambient: enough for smooth gradients once filtered
    private static final long FADE_MS = 450;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final Paint composePaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final RectF full = new RectF();
    private final RectF cropRect = new RectF();
    private int bgTop, bgBottom, scrimTop, scrimMid, scrimBottom;
    private Bitmap image, cur, prev, bufA, bufB;
    private Canvas canvasA, canvasB;
    private LinearGradient cachedBgGrad, cachedScrimGrad;
    private int cachedBgTop, cachedBgBottom, cachedScrimTop, cachedScrimMid, cachedScrimBottom;
    private int[] cachedScrimStops;
    private float[] cachedScrimPositions;
    private RadialGradient cachedGlowOuter, cachedGlowInner;
    private int cachedGlowColor;
    private boolean wallpaper;
    private boolean wallpaperPrebaked;
    private float imageAlpha;
    private int[] scrimStops;         // with a wallpaper: the veil Legibility worked out, top to bottom (null: the theme's)
    private float[] scrimPositions;   // non-uniform stop positions corresponding to scrimStops (or null for even spacing)
    private int glow;                 // with For You hidden: a soft glow in the focused app's colour (0: none)
    private long fadeStart;
    private Paint veil;         // with a wallpaper: the veil's gradient, made again when the veil or the height changes
    private int veilHeight;
    private boolean lite;       // Lite effects: no glow, and a new background shows at once
    private java.util.function.Consumer<Bitmap> onAmbientComposed;

    public Backdrop(Context c, AttributeSet a) {
        super(c, a);
        setWillNotDraw(false);
    }

    void setOnAmbientComposed(java.util.function.Consumer<Bitmap> cb) {
        onAmbientComposed = cb;
    }

    void setTheme(int bgTop, int bgBottom, int scrimTop, int scrimMid, int scrimBottom, float ambientAlpha) {
        this.bgTop = bgTop;
        this.bgBottom = bgBottom;
        this.scrimTop = scrimTop;
        this.scrimMid = scrimMid;
        this.scrimBottom = scrimBottom;
        if (!wallpaper) imageAlpha = ambientAlpha;
        compose(false);
    }

    /** Lite effects: the theme's gradient alone, changed without a crossfade. */
    void setLite(boolean on) {
        lite = on;
        if (on) glow = 0;
        compose(false);
    }

    /** The current pick's image (or null), crossfaded in. Ignored while a wallpaper is set. */
    void setAmbient(Bitmap small, float alpha) {
        if (wallpaper) return;
        if (glow == 0 && image == small && Math.abs(imageAlpha - alpha) < 0.001f) return;
        glow = 0;
        image = small;
        imageAlpha = alpha;
        compose(true);
    }

    /** A glow in {@code color} (the focused app's), crossfaded in, in place of a pick's image; 0 for none. */
    void setGlow(int color) {
        if (lite) color = 0;
        if (wallpaper || (image == null && color == glow)) return;
        image = null;
        glow = color;
        compose(true);
    }

    /** The veil over a wallpaper as stop colours and optional positions, top to bottom; null for the theme's own three. */
    void setScrimStops(int[] colors, float[] positions) {
        scrimStops = colors;
        scrimPositions = positions;
        compose(false);
    }

    /** Your own wallpaper, or null to go back to the picks' images. */
    void setWallpaper(Bitmap bmp) {
        wallpaper = bmp != null;
        wallpaperPrebaked = false;
        image = bmp;
        imageAlpha = 1f;
        compose(false);
    }

    /** Pre-cropped and pre-veiled screen-sized wallpaper: draws in one 1:1 GPU blit with zero shader overdraw. */
    void setWallpaperBaked(Bitmap bmp) {
        wallpaper = bmp != null;
        wallpaperPrebaked = bmp != null;
        image = bmp;
        imageAlpha = 1f;
        compose(false);
    }

    private void compose(boolean fade) {
        if (wallpaper) {
            // Drawn as it is, veil on top (onDraw): a full-size copy blended in advance would double its memory.
            cur = prev = null;
            veil = null;
            invalidate();
            return;
        }
        int w = W, h = H;
        if (bufA == null) {
            bufA = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            canvasA = new Canvas(bufA);
        }
        if (bufB == null) {
            bufB = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            canvasB = new Canvas(bufB);
        }
        boolean useB = (cur == bufA);
        Bitmap out = useB ? bufB : bufA;
        Canvas c = useB ? canvasB : canvasA;
        Paint p = composePaint;
        if (cachedBgGrad == null || cachedBgTop != bgTop || cachedBgBottom != bgBottom) {
            cachedBgTop = bgTop;
            cachedBgBottom = bgBottom;
            cachedBgGrad = new LinearGradient(0, 0, w, h, bgTop, bgBottom, Shader.TileMode.CLAMP);
        }
        p.setShader(cachedBgGrad);
        c.drawRect(0, 0, w, h, p);
        p.setShader(null);
        if (image != null) {
            // Centre crop.
            float s = Math.max((float) w / image.getWidth(), (float) h / image.getHeight());
            float iw = image.getWidth() * s, ih = image.getHeight() * s;
            p.setAlpha(Math.round(255 * imageAlpha));
            cropRect.set((w - iw) / 2, (h - ih) / 2, (w + iw) / 2, (h + ih) / 2);
            c.drawBitmap(image, null, cropRect, p);
            p.setAlpha(255);
        }
        if (glow != 0 && image == null) {
            // Strongest left of centre, fading out well before the edges.
            if (cachedGlowOuter == null || cachedGlowColor != glow) {
                cachedGlowColor = glow;
                int a = 0xF0, rgb = glow & 0x00FFFFFF;
                cachedGlowOuter = new RadialGradient(w * 0.36f, h * 0.5f, w * 0.62f,
                        new int[]{(a << 24) | rgb, ((a * 2 / 5) << 24) | rgb, rgb},
                        new float[]{0f, 0.4f, 1f}, Shader.TileMode.CLAMP);
                cachedGlowInner = new RadialGradient(w * 0.36f, h * 0.5f, w * 0.3f,
                        new int[]{0x66000000 | rgb, rgb}, null, Shader.TileMode.CLAMP);
            }
            p.setShader(cachedGlowOuter);
            c.drawRect(0, 0, w, h, p);
            if (cachedGlowInner != null) {
                // Deepen the glow's centre colour so it reads as a lit backdrop, not a flat tint.
                p.setShader(cachedGlowInner);
                c.drawRect(0, 0, w, h, p);
            }
        }
        int[] customScrim = wallpaper && scrimStops != null ? scrimStops : null;
        if (customScrim != null) {
            if (cachedScrimGrad == null || cachedScrimStops != customScrim || cachedScrimPositions != scrimPositions) {
                cachedScrimStops = customScrim;
                cachedScrimPositions = scrimPositions;
                cachedScrimGrad = new LinearGradient(0, 0, 0, h, customScrim, scrimPositions, Shader.TileMode.CLAMP);
            }
        } else if (cachedScrimGrad == null || cachedScrimStops != null
                || cachedScrimTop != scrimTop || cachedScrimMid != scrimMid || cachedScrimBottom != scrimBottom) {
            cachedScrimStops = null;
            cachedScrimPositions = null;
            cachedScrimTop = scrimTop;
            cachedScrimMid = scrimMid;
            cachedScrimBottom = scrimBottom;
            cachedScrimGrad = new LinearGradient(0, 0, 0, h, new int[]{scrimTop, scrimMid, scrimBottom}, null, Shader.TileMode.CLAMP);
        }
        p.setShader(cachedScrimGrad);
        c.drawRect(0, 0, w, h, p);
        p.setShader(null);
        prev = fade && !lite && cur != null ? cur : null;
        cur = out;
        fadeStart = SystemClock.uptimeMillis();
        invalidate();
        if (onAmbientComposed != null && !lite && out != null) {
            onAmbientComposed.accept(out.copy(Bitmap.Config.ARGB_8888, false));
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        if (wallpaper && image != null) {
            if (wallpaperPrebaked && image.getWidth() == getWidth() && image.getHeight() == getHeight()) {
                canvas.drawBitmap(image, 0, 0, null);
                return;
            }
            full.set(0, 0, getWidth(), getHeight());
            // Centre crop at the screen's size, so the photo stays sharp, then the veil that keeps text readable.
            float s = Math.max(full.width() / image.getWidth(), full.height() / image.getHeight());
            float iw = image.getWidth() * s, ih = image.getHeight() * s;
            paint.setAlpha(255);
            cropRect.set((full.width() - iw) / 2, (full.height() - ih) / 2,
                    (full.width() + iw) / 2, (full.height() + ih) / 2);
            canvas.drawBitmap(image, null, cropRect, paint);
            if (veil == null || veilHeight != getHeight()) {
                int[] scrim = scrimStops != null ? scrimStops : new int[]{scrimTop, scrimMid, scrimBottom};
                float[] pos = scrimStops != null ? scrimPositions : null;
                veil = new Paint(Paint.DITHER_FLAG);
                veil.setShader(new LinearGradient(0, 0, 0, getHeight(), scrim, pos, Shader.TileMode.CLAMP));
                veilHeight = getHeight();
            }
            canvas.drawRect(full, veil);
            return;
        }
        full.set(0, 0, getWidth(), getHeight());
        if (cur == null) return;
        float f = prev == null ? 1f : Math.min(1f, (SystemClock.uptimeMillis() - fadeStart) / (float) FADE_MS);
        if (f < 1f) {
            paint.setAlpha(255);
            canvas.drawBitmap(prev, null, full, paint);
            float e = 1 - (1 - f) * (1 - f);   // ease out
            paint.setAlpha(Math.round(255 * e));
            canvas.drawBitmap(cur, null, full, paint);
            postInvalidateOnAnimation();
        } else {
            prev = null;
            paint.setAlpha(255);
            canvas.drawBitmap(cur, null, full, paint);
        }
    }

    /** Releases offscreen crossfade and ambient buffers under memory pressure without recycling drawn bitmaps. */
    void trimTransient() {
        prev = null;
        if (wallpaper) {
            cur = null;
            canvasA = null;
            canvasB = null;
            bufA = null;
            bufB = null;
            cachedBgGrad = null;
            cachedScrimGrad = null;
            cachedGlowOuter = null;
            cachedGlowInner = null;
        }
    }

    @Override public boolean hasOverlappingRendering() { return false; }
}
