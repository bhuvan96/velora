package com.bhuvan.velora;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.Drawable;

/**
 * A tile for an app that ships no TV banner, made from its icon instead of showing the small icon on a blank card:
 * a logo on a flat colour fills the tile in that colour with the logo in the middle; any other icon sits beside the
 * app's name on white (dark when the logo is light), the way TV banners look. Adapted from GlassLauncher's tile
 * builder (GlassLauncher, MIT).
 */
final class Tiles {
    private static final Typeface NAME = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    private Tiles() { }

    static Bitmap make(Drawable icon, String label, int w, int h) {
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
        Canvas c = new Canvas(out);
        if (icon instanceof AdaptiveIconDrawable) {
            AdaptiveIconDrawable a = (AdaptiveIconDrawable) icon;
            Integer flat = a.getBackground() == null ? null : uniform(a.getBackground());
            if (flat != null && a.getForeground() != null) {
                // The foreground is drawn whole; its logo sits in the middle two thirds.
                c.drawColor(flat);
                draw(c, a.getForeground(), w, h, Math.round(h * 1.12f));
            } else {
                wordmark(c, icon, probe(icon), label, w, h);
            }
        } else {
            Probe p = probe(icon);
            if (p.edgeOpaque) {
                // A full icon (logo on colour): the tile carries on its colour and the icon grows just enough to hide its
                // margins and rounded corners.
                c.drawColor(p.edgeColor);
                draw(c, icon, w, h, Math.round(h * 1.05f));
            } else {
                wordmark(c, icon, p, label, w, h);
            }
        }
        return out;
    }

    /** Built-in Live TV guide tile: midnight surface, crimson top-left glow, live dot and crisp label. */
    static Bitmap liveTv(String label, int w, int h) {
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
        Canvas c = new Canvas(out);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        p.setShader(new LinearGradient(0, 0, w, h, 0xFF1E202B, 0xFF0E1016, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        p.setShader(new RadialGradient(w * 0.22f, h * 0.25f, w * 0.68f,
                new int[]{0x42FF3B30, 0x00FF3B30}, null, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        p.setShader(null);

        p.setTypeface(NAME);
        p.setColor(0xFFF5F5F7);
        p.setTextSize(h * 0.23f);
        String title = (label == null || label.isEmpty()) ? "Live TV" : label;
        while (p.measureText(title) > w * 0.68f && p.getTextSize() > 12f) p.setTextSize(p.getTextSize() * 0.94f);
        float textW = p.measureText(title);
        float dotR = h * 0.048f, dotGap = h * 0.065f;
        float rowW = dotR * 2f + dotGap + textW;

        Paint sub = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        sub.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        sub.setColor(0x99F5F5F7);
        sub.setTextSize(h * 0.095f);
        sub.setLetterSpacing(0.10f);
        String tag = "CHANNELS & GUIDE";

        Paint.FontMetrics fmT = p.getFontMetrics(), fmS = sub.getFontMetrics();
        float titleH = fmT.descent - fmT.ascent;
        float subH = fmS.descent - fmS.ascent;
        float lineGap = h * 0.065f;
        float blockTop = (h - (titleH + lineGap + subH)) / 2f;
        float titleBaseline = blockTop - fmT.ascent;
        float left = (w - rowW) / 2f;

        Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        dot.setColor(0xFFFF453A);
        c.drawCircle(left + dotR, blockTop + titleH * 0.52f, dotR, dot);
        c.drawText(title, left + dotR * 2f + dotGap, titleBaseline, p);
        c.drawText(tag, (w - sub.measureText(tag)) / 2f, blockTop + titleH + lineGap - fmS.ascent, sub);
        return out;
    }

    /** A brand colour deepened enough for white text on it (Fire TV's orange, Apple TV's silver). */
    private static int darker(int color) {
        float[] hsv = new float[3];
        Color.colorToHSV(color, hsv);
        hsv[2] = Math.min(hsv[2], 0.62f);
        return Color.HSVToColor(hsv);
    }

    private static void draw(Canvas c, Drawable d, int w, int h, int size) {
        int left = (w - size) / 2, top = (h - size) / 2;
        d.setBounds(left, top, left + size, top + size);
        d.draw(c);
    }

    /** Logo on the left and the custom name on the right, using the icon's background colour when it has one. */
    static Bitmap named(Drawable icon, String label, int w, int h) {
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
        Canvas c = new Canvas(out);
        Probe probed = null;
        if (icon instanceof AdaptiveIconDrawable) {
            AdaptiveIconDrawable a = (AdaptiveIconDrawable) icon;
            Integer flat = a.getBackground() == null ? null : uniform(a.getBackground());
            if (flat != null && a.getForeground() != null) {
                c.drawColor(darker(flat));
                wordmarkOn(c, a.getForeground(), label, w, h, Color.WHITE, 1.35f);
                return out;
            }
        } else {
            probed = probe(icon);
            if (probed.edgeOpaque) {
                c.drawColor(darker(probed.edgeColor));
                wordmarkOn(c, icon, label, w, h, Color.WHITE, 1f);
                return out;
            }
        }
        wordmark(c, icon, probed != null ? probed : probe(icon), label, w, h);
        return out;
    }

    /** Logo on the left and the name on the right, on white, or on near-black when the logo itself is light. */
    private static void wordmark(Canvas c, Drawable icon, Probe p, String label, int w, int h) {
        boolean dark = p.logoLuminance > 0.8f;
        c.drawColor(dark ? 0xFF1C1C1E : Color.WHITE);
        wordmarkOn(c, icon, label, w, h, dark ? Color.WHITE : 0xFF5F6368, 1f);
    }

    private static void wordmarkOn(Canvas c, Drawable icon, String label, int w, int h, int textColor, float iconScale) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        p.setTypeface(NAME);
        p.setColor(textColor);
        p.setTextSize(h * 0.22f);
        float iconSize = h * 0.46f, gap = h * 0.1f;
        while (iconSize + gap + p.measureText(label) > w * 0.86f && p.getTextSize() > 12f) p.setTextSize(p.getTextSize() * 0.94f);
        float left = (w - (iconSize + gap + p.measureText(label))) / 2f, top = (h - iconSize) / 2f;
        float drawSize = iconSize * iconScale;
        float offset = (drawSize - iconSize) / 2f;
        icon.setBounds(Math.round(left - offset), Math.round(top - offset), Math.round(left + iconSize + offset), Math.round(top + iconSize + offset));
        icon.draw(c);
        Paint.FontMetrics fm = p.getFontMetrics();
        c.drawText(label, left + iconSize + gap, h / 2f - (fm.ascent + fm.descent) / 2f, p);
    }

    /** The layer's colour when it's one flat colour, else null. */
    private static Integer uniform(Drawable d) {
        int n = 24;
        int[] px = pixels(d, n);
        int ref = px[n * n / 2 + n / 2], close = 0;
        for (int p : px) {
            if (Color.alpha(p) > 230 && Math.abs(Color.red(p) - Color.red(ref)) < 14
                    && Math.abs(Color.green(p) - Color.green(ref)) < 14 && Math.abs(Color.blue(p) - Color.blue(ref)) < 14) close++;
        }
        return close > px.length * 0.92f ? ref : null;
    }

    private static final class Probe {
        boolean edgeOpaque;
        int edgeColor = Color.WHITE;
        float logoLuminance;
    }

    /** Is the icon's edge solid, in what colour, and is the logo light? */
    private static Probe probe(Drawable d) {
        int n = 96;
        int[] px = pixels(d, n);
        // A ring 14 % in from the edge: inside rounded corners and the usual margins.
        int inset = Math.round(n * 0.14f), opaque = 0, total = 0;
        long r = 0, g = 0, b = 0;
        for (int i = inset; i < n - inset; i++) {
            int p0 = px[inset * n + i], p1 = px[(n - 1 - inset) * n + i],
                    p2 = px[i * n + inset], p3 = px[i * n + n - 1 - inset];
            total += 4;
            if (Color.alpha(p0) > 230) { opaque++; r += Color.red(p0); g += Color.green(p0); b += Color.blue(p0); }
            if (Color.alpha(p1) > 230) { opaque++; r += Color.red(p1); g += Color.green(p1); b += Color.blue(p1); }
            if (Color.alpha(p2) > 230) { opaque++; r += Color.red(p2); g += Color.green(p2); b += Color.blue(p2); }
            if (Color.alpha(p3) > 230) { opaque++; r += Color.red(p3); g += Color.green(p3); b += Color.blue(p3); }
        }
        float lum = 0;
        int count = 0;
        for (int p : px) {
            if (Color.alpha(p) > 200) {
                lum += (0.2126f * Color.red(p) + 0.7152f * Color.green(p) + 0.0722f * Color.blue(p)) / 255f;
                count++;
            }
        }
        Probe out = new Probe();
        out.edgeOpaque = opaque > total * 0.6f;
        if (opaque > 0) out.edgeColor = Color.rgb((int) (r / opaque), (int) (g / opaque), (int) (b / opaque));
        out.logoLuminance = count > 0 ? lum / count : 0;
        return out;
    }

    private static int[] pixels(Drawable d, int n) {
        Bitmap bmp = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888);
        d.setBounds(0, 0, n, n);
        d.draw(new Canvas(bmp));
        int[] px = new int[n * n];
        bmp.getPixels(px, 0, n, 0, 0, n, n);
        bmp.recycle();
        return px;
    }
}
