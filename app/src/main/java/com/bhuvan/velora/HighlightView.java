package com.bhuvan.velora;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

/**
 * Full-screen overlay that draws the focus keyline around the focused card or tile, and a thicker ring around the app
 * picked up for moving (hold OK → Move), placed by the activity. In the day theme a faint light edge keeps the
 * keyline visible on dark tiles.
 */
public class HighlightView extends View {
    final RectF rect = new RectF();
    private float radius;
    private boolean day, moving;
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG), edge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float dp;
    private final RectF tmp = new RectF();

    public HighlightView(Context c, AttributeSet a) {
        super(c, a);
        dp = c.getResources().getDisplayMetrics().density;
        ring.setStyle(Paint.Style.STROKE);
        ring.setColor(0xFFFFFFFF);
        edge.setStyle(Paint.Style.STROKE);
        edge.setColor(0x33000000);
        edge.setStrokeWidth(dp);
        setFocusable(false);
        setWillNotDraw(false);
    }

    void setRing(RectF r, float radiusPx) {
        if (rect.equals(r) && Math.abs(radius - radiusPx) < 0.25f) return;
        float pad = 4f * dp + 2f;
        if (!rect.isEmpty() || !r.isEmpty()) {
            float l = rect.isEmpty() ? r.left : (r.isEmpty() ? rect.left : Math.min(rect.left, r.left));
            float t = rect.isEmpty() ? r.top : (r.isEmpty() ? rect.top : Math.min(rect.top, r.top));
            float ri = rect.isEmpty() ? r.right : (r.isEmpty() ? rect.right : Math.max(rect.right, r.right));
            float b = rect.isEmpty() ? r.bottom : (r.isEmpty() ? rect.bottom : Math.max(rect.bottom, r.bottom));
            rect.set(r);
            radius = radiusPx;
            invalidate((int) Math.floor(l - pad), (int) Math.floor(t - pad),
                    (int) Math.ceil(ri + pad), (int) Math.ceil(b + pad));
        } else {
            rect.set(r);
            radius = radiusPx;
        }
    }

    @Override public boolean hasOverlappingRendering() { return false; }

    void setDay(boolean d) { day = d; invalidate(); }

    void setMoving(boolean m) { moving = m; invalidate(); }

    @Override
    protected void onDraw(Canvas canvas) {
        if (rect.isEmpty()) return;
        if (!moving) {
            // Focus keyline: a crisp 1.75 dp line just outside the card, with a faint contrasting edge beyond it so
            // it reads on dark tiles (YouTube, Stremio) and on white ones alike.
            float w = 1.75f * dp;
            ring.setStrokeWidth(w);
            ring.setColor(day ? 0xE01D1D1F : 0xEBFFFFFF);
            tmp.set(rect);
            tmp.inset(-w / 2 - dp, -w / 2 - dp);
            canvas.drawRoundRect(tmp, radius + w / 2 + dp, radius + w / 2 + dp, ring);
            edge.setColor(day ? 0x99FFFFFF : 0x59000000);
            tmp.inset(-w / 2 - dp / 2, -w / 2 - dp / 2);
            canvas.drawRoundRect(tmp, radius + w + 1.5f * dp, radius + w + 1.5f * dp, edge);
            return;
        }
        float w = 3 * dp;
        ring.setStrokeWidth(w);
        ring.setColor(0xFFFFFFFF);
        edge.setColor(0x33000000);
        tmp.set(rect);
        tmp.inset(-w / 2, -w / 2);
        canvas.drawRoundRect(tmp, radius + w / 2, radius + w / 2, ring);
        if (day) {
            tmp.inset(-w / 2 - dp / 2, -w / 2 - dp / 2);
            canvas.drawRoundRect(tmp, radius + w + dp / 2, radius + w + dp / 2, edge);
        }
    }
}
