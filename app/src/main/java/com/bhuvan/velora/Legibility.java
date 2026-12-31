package com.bhuvan.velora;

import android.graphics.Bitmap;

/**
 * Measures the luminance of a wallpaper strictly behind floating white typography (top clock/tabs header and
 * picks caption band) using WCAG 10-foot large-text 3:1 contrast against {@code #F5F5F7}. The center scenic band
 * behind opaque cards is left untouched so bright skies and landscapes stay vivid.
 */
final class Legibility {
    private static final int W = 48, H = 27;
    private static final float WHITE_MAX = 0.272f;  // 3.0:1 large-text contrast against #F5F5F7
    private static final float[] LINEAR = new float[256];
    static {
        for (int i = 0; i < 256; i++) {
            double c = i / 255.0;
            LINEAR[i] = (float) (c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4));
        }
    }

    /** Veil alpha (0–0.60) needed over the top header/tabs strip (0–24%) and picks caption strip (61–72%). */
    final float topNeed, captionNeed;

    private Legibility(float topNeed, float captionNeed) {
        this.topNeed = topNeed;
        this.captionNeed = captionNeed;
    }

    static Legibility of(Bitmap photo, int scrimRgb) {
        Bitmap small = Bitmap.createScaledBitmap(photo, W, H, true);
        int[] px = new int[W * H];
        small.getPixels(px, 0, W, 0, 0, W, H);
        if (small != photo) small.recycle();
        int topEnd = Math.max(1, Math.round(H * 0.24f));
        int capStart = Math.max(topEnd, Math.round(H * 0.61f));
        int capEnd = Math.min(H, Math.max(capStart + 1, Math.round(H * 0.72f)));
        return new Legibility(veil(px, 0, topEnd, scrimRgb), veil(px, capStart, capEnd, scrimRgb));
    }

    /** The least veil (in 2% steps, up to 60%) that keeps 75% of pixels in [y0, y1) readable. */
    private static float veil(int[] px, int y0, int y1, int scrimRgb) {
        int n = (y1 - y0) * W;
        if (n <= 0) return 0f;
        float[] lum = new float[n];
        int sr = (scrimRgb >> 16) & 0xFF, sg = (scrimRgb >> 8) & 0xFF, sb = scrimRgb & 0xFF;
        int p75 = Math.min(n - 1, (int) (n * 0.75f));
        for (int step = 0; step <= 30; step++) {
            float a = step * 0.02f;
            float inv = 1f - a;
            int k = 0;
            for (int y = y0; y < y1; y++) {
                for (int x = 0; x < W; x++) {
                    int c = px[y * W + x];
                    int r = Math.round(((c >> 16) & 0xFF) * inv + sr * a);
                    int g = Math.round(((c >> 8) & 0xFF) * inv + sg * a);
                    int b = Math.round((c & 0xFF) * inv + sb * a);
                    lum[k++] = 0.2126f * LINEAR[r] + 0.7152f * LINEAR[g] + 0.0722f * LINEAR[b];
                }
            }
            java.util.Arrays.sort(lum);
            if (lum[p75] <= WHITE_MAX) return a;
        }
        return 0.60f;
    }
}
