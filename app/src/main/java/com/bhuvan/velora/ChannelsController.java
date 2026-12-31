package com.bhuvan.velora;

import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Builds and updates the channel rows (Cricket, Football, and app preview channels), manages their
 * differential rebuild signature, and handles lazy viewport-windowed card bitmap loading.
 */
final class ChannelsController {
    private static final String TAG = "GlassHome";
    private static final long CHAN_IDLE_MS = 4000;
    private static final Map<String, Bitmap> chanIcons = new ConcurrentHashMap<>();

    private final HomeActivity a;
    String signature = "";
    boolean refocusNext;
    private boolean pendingRebuild;

    ChannelsController(HomeActivity activity) {
        this.a = activity;
    }

    /** Reloads the shown channels (and their artwork) in the background, then rebuilds the rows if anything changed. */
    void refresh() {
        HomeActivity.background.execute(() -> {
            List<Trending.Pick> watchNext = new ArrayList<>(a.watchNextPicks);
            // The Watch Next row shows the same list as Continue: Watch Next plus anything played more recently.
            List<Channels.Channel> loaded = Channels.loadShown(a, a.continuePicks(RecentStore.load(a), watchNext));
            a.runOnUiThread(() -> {
                a.appChannels = loaded;
                show(loaded);
            });
        });
    }

    /** The channel rows: Cricket and Football first while there are matches (Live scores), then your app channels. */
    void show(List<Channels.Channel> apps) {
        List<Channels.Channel> list = new ArrayList<>();
        List<Cricket.Match> cricketRow = a.settings.cricketShown();
        List<Cricket.Match> footballRow = a.settings.footballShown();
        // The row with a match being played goes first: Football above Cricket while only football is live.
        boolean footballFirst = !footballRow.isEmpty() && footballRow.get(0).live
                && (cricketRow.isEmpty() || !cricketRow.get(0).live);
        if (footballFirst) list.add(scoresRow("football", "Football", footballRow));
        if (!cricketRow.isEmpty()) list.add(scoresRow("cricket", "Cricket", cricketRow));
        if (!footballRow.isEmpty() && !footballFirst) list.add(scoresRow("football", "Football", footballRow));
        list.addAll(apps);

        StringBuilder sig = new StringBuilder();
        for (Channels.Channel ch : list) {
            sig.append(ch.key).append(':').append(ch.title).append(':');
            for (Trending.Pick p : ch.items) sig.append(p.id).append(',');
        }
        if (sig.toString().equals(signature)) return;
        boolean inRows = a.zone == HomeActivity.Z_CHAN;
        if (inRows && !refocusNext && SystemClock.uptimeMillis() - a.lastKeyAt < CHAN_IDLE_MS) {
            // You're moving through the rows: don't shift them under you. Try again once the remote is still.
            if (!pendingRebuild) {
                pendingRebuild = true;
                a.root.postDelayed(() -> {
                    pendingRebuild = false;
                    show(a.appChannels);
                }, CHAN_IDLE_MS);
            }
            return;
        }
        // Focus is in the rows (resting there, or a Watch Next card was just removed): stay on the same row
        // and card after the rebuild, found by what they are, since a score update can reorder them.
        String atRow = inRows && a.chanIdx < a.chanRows.size() ? a.chanRows.get(a.chanIdx).key : null;
        String atCard = null;
        if (atRow != null) {
            List<Trending.Pick> items = a.chanRows.get(a.chanIdx).items;
            if (a.chanCol[a.chanIdx] < items.size()) atCard = cardKey(items.get(a.chanCol[a.chanIdx]));
        }
        signature = sig.toString();
        buildRows(list);
        if (inRows && !a.chanRows.isEmpty()) {
            int r = Math.min(a.chanIdx, a.chanRows.size() - 1);
            for (int i = 0; i < a.chanRows.size(); i++) if (a.chanRows.get(i).key.equals(atRow)) r = i;
            List<Trending.Pick> items = a.chanRows.get(r).items;
            int c = Math.min(a.chanCol[r], items.size() - 1);
            for (int j = 0; j < items.size(); j++) if (cardKey(items.get(j)).equals(atCard)) c = j;
            a.focusChan(r, c);
        }
        refocusNext = false;
    }

    /** What a card shows, unchanged by a new score: the match, or the pick itself. */
    private static String cardKey(Trending.Pick p) {
        return p.extra instanceof Cricket.Match ? ((Cricket.Match) p.extra).id : String.valueOf(p.id);
    }

    private static Channels.Channel scoresRow(String key, String title, List<Cricket.Match> list) {
        Channels.Channel c = new Channels.Channel();
        c.key = key;
        c.name = title;
        c.title = title;
        for (Cricket.Match m : list) {
            Trending.Pick p = new Trending.Pick();
            p.kind = key;
            p.extra = m;
            p.id = (m.id + m.s1 + m.s2 + m.status).hashCode();
            p.title = m.name;
            // A football match that hasn't started has no status yet: say when it starts instead.
            String st = m.status.isEmpty() && m.start != null ? "starts " + m.start : m.status;
            p.meta = m.kind.isEmpty() ? st : st.isEmpty() ? m.kind : m.kind + " · " + st;
            p.pkg = m.watchPkg;
            p.intentUri = m.watchUri;
            c.items.add(p);
        }
        return c;
    }

    private static boolean isScores(Channels.Channel ch) {
        return "cricket".equals(ch.key) || "football".equals(ch.key);
    }

    /** Cricket cards are wider: a Test's scores ("425/9d & 84/1 (25)") need the room. */
    static int cardW(Channels.Channel ch) {
        return isScores(ch) ? HomeActivity.CRICKET_W : HomeActivity.CH_W;
    }

    private void buildRows(List<Channels.Channel> list) {
        a.chanRows = list;
        for (int i = 0; i < list.size(); i++) Log.i(TAG, "buildChannelRows [" + i + "] " + list.get(i).key + " " + list.get(i).title);
        a.channelsBox.removeAllViews();
        a.chanScrolls.clear();
        a.chanSprings.clear();
        a.chanCards.clear();
        int[] old = a.chanCol;
        a.chanCol = new int[list.size()];
        for (int r = 0; r < list.size(); r++) {
            Channels.Channel ch = list.get(r);
            if (r < old.length) a.chanCol[r] = Math.min(old[r], ch.items.size() - 1);
            LinearLayout row = new LinearLayout(a);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setClipChildren(false);
            row.setClipToPadding(false);
            row.forceHasOverlappingRendering(false);

            LinearLayout header = new LinearLayout(a);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setPadding(a.px(40), 0, a.px(40), 0);
            header.forceHasOverlappingRendering(false);
            if (isScores(ch)) {
                TextView dot = new TextView(a);
                dot.setText("●");
                dot.setTextColor(0xFFFF453A);
                dot.setTextSize(12);
                LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                dl.rightMargin = a.px(8);
                if (!ch.items.isEmpty() && ((Cricket.Match) ch.items.get(0).extra).live) header.addView(dot, dl);
            } else if (ch.pkg != null) {
                ImageView icon = new ImageView(a);
                final String pkg = ch.pkg;
                final int iconSize = a.px(20);
                Bitmap b = chanIcons.get(pkg);
                if (b != null) {
                    icon.setImageBitmap(b);
                } else {
                    icon.setTag(R.id.img_state, pkg);
                    Work.io().execute(() -> {
                        Bitmap loaded = chanIcons.get(pkg);
                        if (loaded == null) {
                            File iconCache = AppEntry.customDir == null ? null
                                    : new File(new File(AppEntry.customDir, "cache"),
                                            "chan_" + pkg.replaceAll("[^A-Za-z0-9._-]", "_") + "_" + iconSize + ".png");
                            if (iconCache != null && iconCache.isFile()) {
                                try { loaded = BitmapFactory.decodeFile(iconCache.getPath()); } catch (Throwable ignored) { }
                            }
                            if (loaded == null) {
                                try {
                                    // App icons can be 512 px; keep a 20 dp copy cached per package on disk and in memory.
                                    Drawable d = a.pm.getApplicationIcon(pkg);
                                    loaded = Bitmap.createBitmap(iconSize, iconSize, Bitmap.Config.ARGB_8888);
                                    d.setBounds(0, 0, iconSize, iconSize);
                                    d.draw(new Canvas(loaded));
                                    if (iconCache != null && (iconCache.getParentFile().isDirectory() || iconCache.getParentFile().mkdirs())) {
                                        File tmp = new File(iconCache.getParentFile(),
                                                iconCache.getName() + "." + Thread.currentThread().getId() + "." + System.nanoTime() + ".tmp");
                                        try {
                                            try (FileOutputStream out = new FileOutputStream(tmp)) {
                                                loaded.compress(Bitmap.CompressFormat.PNG, 100, out);
                                            }
                                            if (!tmp.renameTo(iconCache)) {
                                                iconCache.delete();
                                                if (!tmp.renameTo(iconCache)) tmp.delete();
                                            }
                                        } catch (Throwable ignored) {
                                            tmp.delete();
                                        }
                                    }
                                } catch (PackageManager.NameNotFoundException ignored) { }
                            }
                            if (loaded != null) {
                                loaded.prepareToDraw();
                                chanIcons.put(pkg, loaded);
                            }
                        }
                        if (loaded != null) {
                            final Bitmap finalIcon = loaded;
                            a.runOnUiThread(() -> {
                                if (pkg.equals(icon.getTag(R.id.img_state))) icon.setImageBitmap(finalIcon);
                            });
                        }
                    });
                }
                LinearLayout.LayoutParams il = new LinearLayout.LayoutParams(iconSize, iconSize);
                il.rightMargin = a.px(10);
                header.addView(icon, il);
            }
            TextView title = new TextView(a);
            title.setTag("chanTitle");
            title.setText(ch.title);
            title.setTextSize(16);
            title.setTypeface(a.outfit(550));
            header.addView(title);
            row.addView(header, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, a.px(28)));

            HorizontalScrollView hsv = new HorizontalScrollView(a);
            hsv.setHorizontalScrollBarEnabled(false);
            hsv.setOverScrollMode(View.OVER_SCROLL_NEVER);
            hsv.setFocusable(false);
            hsv.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
            hsv.setClipChildren(false);
            hsv.setClipToPadding(false);
            hsv.forceHasOverlappingRendering(false);
            hsv.setPadding(0, a.px(8), 0, a.px(8));
            LinearLayout track = new LinearLayout(a);
            track.setOrientation(LinearLayout.HORIZONTAL);
            track.setClipChildren(false);
            // Its padding mustn't clip either: the first card grows past it when focused (else a gap in the ring).
            track.setClipToPadding(false);
            track.forceHasOverlappingRendering(false);
            track.setPadding(a.px(40), 0, a.px(960), 0);
            List<View> cards = new ArrayList<>();
            int w = cardW(ch);
            int curCol = a.chanCol[r];
            for (int i = 0; i < ch.items.size(); i++) {
                View card = channelCard(ch.items.get(i), Math.abs(i - curCol) <= 5);
                LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(a.px(w), a.px(HomeActivity.CH_H));
                if (i > 0) cl.leftMargin = a.px(HomeActivity.CH_GAP);
                track.addView(card, cl);
                cards.add(card);
            }
            hsv.addView(track);
            row.addView(hsv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, a.px(HomeActivity.CH_H + 16)));

            LinearLayout caption = new LinearLayout(a);
            caption.setTag("caption");
            caption.setOrientation(LinearLayout.VERTICAL);
            caption.setPadding(a.px(42), a.px(6), a.px(40), 0);
            caption.forceHasOverlappingRendering(false);
            caption.setAlpha(0f);
            TextView name = new TextView(a);
            name.setTag("name");
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            name.setTextSize(15);
            name.setTypeface(a.outfit(600));
            caption.addView(name);
            TextView meta = new TextView(a);
            meta.setTag("meta");
            meta.setSingleLine(true);
            meta.setEllipsize(TextUtils.TruncateAt.END);
            meta.setTextSize(12.5f);
            meta.setTypeface(a.outfit(400));
            caption.addView(meta);
            row.addView(caption, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, a.px(52)));

            a.channelsBox.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, a.px(HomeActivity.CHAN_ROW_H)));
            a.chanScrolls.add(hsv);
            a.chanCards.add(cards);
            final int rr = r;
            Spring sp = new Spring(0.34f, 1f, a.px(a.chanCol[rr] * (w + HomeActivity.CH_GAP)), 0.25f);
            a.chanSprings.add(sp);
            hsv.post(() -> hsv.scrollTo(Math.round(sp.value), 0));
        }
        style();
        a.layoutPage();
    }

    /** A card in a channel row: its artwork (loaded lazily when near the visible viewport), or the app's banner and the title. */
    private View channelCard(Trending.Pick p, boolean loadNow) {
        if (p.extra instanceof Cricket.Match) return cricketCard((Cricket.Match) p.extra);
        FrameLayout card = new FrameLayout(a);
        card.setBackground(a.rounded(a.theme.tileBg, 0, 10));
        final float r = a.px(10);
        card.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), r); }
        });
        card.setClipToOutline(true);
        ImageView img = new ImageView(a);
        img.setTag("chanArt");
        img.setScaleType(ImageView.ScaleType.CENTER_CROP);
        card.addView(img, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        File art = p.image != null && p.image.isFile() ? p.image : (p.poster != null && p.poster.isFile() ? p.poster : null);
        if (art != null) {
            card.setTag(art);
            if (loadNow) a.loadInto(img, art, 0, null);
        } else if (p.pkg != null) {
            a.showAppLogo(card, img, p.pkg);
        }
        if (p.progress >= 0) {
            View fill = new View(a);
            fill.setBackground(a.rounded(0xFFFFFFFF, 0, 2));
            FrameLayout track = new FrameLayout(a);
            track.setBackground(a.rounded(0x4DFFFFFF, 0, 2));
            track.addView(fill, new FrameLayout.LayoutParams(Math.round(a.px(HomeActivity.CH_W - 24) * Math.max(0.02f, p.progress)), ViewGroup.LayoutParams.MATCH_PARENT));
            FrameLayout.LayoutParams tl = new FrameLayout.LayoutParams(a.px(HomeActivity.CH_W - 24), a.px(3));
            tl.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            tl.bottomMargin = a.px(8);
            card.addView(track, tl);
        }
        card.setContentDescription(p.title);
        return card;
    }

    /** Ensures channel card bitmaps near `centerCol` are decoded, and releases bitmaps far offscreen (>8 cols away). */
    void updateRowImages(int r, int centerCol) {
        if (r < 0 || r >= a.chanCards.size()) return;
        List<View> cards = a.chanCards.get(r);
        for (int i = 0; i < cards.size(); i++) {
            View card = cards.get(i);
            Object tag = card.getTag();
            if (!(tag instanceof File)) continue;
            ImageView img = card.findViewWithTag("chanArt");
            if (img == null) continue;
            int dist = Math.abs(i - centerCol);
            if (dist <= 5) {
                a.loadInto(img, (File) tag, 0, null);
            } else if (dist > 8 && img.getDrawable() != null) {
                img.setImageDrawable(null);
                img.setTag(R.id.img_state, null);
            }
        }
    }

    /** A match card: each team's flag, short name and score, then the status ("India need 38 off 24"). */
    private View cricketCard(Cricket.Match m) {
        FrameLayout card = new FrameLayout(a);
        card.setBackground(a.rounded(a.theme.tileBg, 0, 10));
        LinearLayout col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(a.px(14), a.px(12), a.px(14), a.px(10));
        col.addView(teamLine(m.t1, m.s1, m.img1));
        col.addView(teamLine(m.t2, m.s2, m.img2));
        TextView st = new TextView(a);
        st.setTag("cricketText");
        String kind = m.kind.isEmpty() ? "" : m.kind + "  ·  ";
        String status = m.live ? "LIVE  ·  " + kind + m.status : !m.ended && m.start != null ? kind + "starts " + m.start : kind + m.status;
        SpannableStringBuilder sb = new SpannableStringBuilder(status);
        if (m.live) sb.setSpan(new ForegroundColorSpan(0xFFFF453A), 0, 4, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        st.setText(sb);
        st.setSingleLine(true);
        st.setEllipsize(TextUtils.TruncateAt.END);
        st.setTextSize(12);
        st.setTypeface(a.outfit(400));
        st.setTextColor(a.theme.text2);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1);
        st.setGravity(Gravity.BOTTOM);
        col.addView(st, sl);
        card.addView(col, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        card.setContentDescription(m.name + ". " + m.status);
        return card;
    }

    private View teamLine(String team, String runs, String flagUrl) {
        LinearLayout line = new LinearLayout(a);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        ImageView flag = new ImageView(a);
        flag.setScaleType(ImageView.ScaleType.CENTER_CROP);
        if (flagUrl != null && !flagUrl.isEmpty()) {
            String key = "flag:" + flagUrl;
            Bitmap hit = ImageStore.bitmaps.get(key);
            if (hit != null) {
                flag.setImageBitmap(hit);
            } else {
                flag.setTag(R.id.img_state, key);
                Work.io().execute(() -> {
                    if (!a.inFront) return;
                    File f = WatchNext.cached(a, new File(a.getExternalFilesDir(null), "cricket/flags"), flagUrl, 64);
                    Bitmap b = f == null ? null : BitmapFactory.decodeFile(f.getPath());
                    if (b != null) {
                        b.prepareToDraw();
                        ImageStore.bitmaps.put(key, b);
                        a.runOnUiThread(() -> {
                            if (key.equals(flag.getTag(R.id.img_state))) flag.setImageBitmap(b);
                        });
                    }
                });
            }
        }
        LinearLayout.LayoutParams fl = new LinearLayout.LayoutParams(a.px(20), a.px(20));
        fl.rightMargin = a.px(8);
        line.addView(flag, fl);
        TextView name = new TextView(a);
        name.setTag("cricketText");
        name.setText(team);
        name.setTextSize(15);
        name.setTypeface(a.outfit(600));
        name.setTextColor(a.theme.text);
        line.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView sc = new TextView(a);
        sc.setTag("cricketText");
        sc.setText(runs);
        sc.setSingleLine(true);
        sc.setTextSize(14);
        sc.setTypeface(a.outfit(500));
        sc.setTextColor(a.theme.text);
        line.addView(sc);
        line.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, a.px(26)));
        return line;
    }

    void style() {
        for (int i = 0; i < a.channelsBox.getChildCount(); i++) {
            View row = a.channelsBox.getChildAt(i);
            TextView t = row.findViewWithTag("chanTitle"), n = row.findViewWithTag("name"), m = row.findViewWithTag("meta");
            if (t != null) {
                t.setTextColor(a.theme.text);
                t.setShadowLayer(a.px(6), 0, a.px(1.5f), 0xB8000000);
            }
            if (n != null) {
                n.setTextColor(a.theme.text);
                n.setShadowLayer(a.px(6), 0, a.px(1.5f), 0xCC000000);
            }
            if (m != null) {
                m.setTextColor(a.theme.text2Wall);
                m.setShadowLayer(a.px(5), 0, a.px(1), 0xCC000000);
            }
        }
    }
}
