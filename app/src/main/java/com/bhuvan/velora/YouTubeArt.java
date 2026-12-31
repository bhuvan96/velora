package com.bhuvan.velora;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A sharp thumbnail for a YouTube video we saw play. YouTube's TV app shares only the title, the channel and a
 * 640 × 360 picture (no video ID), which looks soft on the large card. So: search YouTube for "title channel", confirm
 * a result through YouTube's public oEmbed endpoint (same title and channel), then fetch its 1280 × 720 thumbnail.
 * No key or account; nothing is sent but the title and channel. Blocking: call off the main thread.
 */
final class YouTubeArt {
    private static final String TAG = "GlassRecent";
    private static final Pattern VIDEO_ID = Pattern.compile("\"videoId\":\"([A-Za-z0-9_-]{11})\"");
    private static final Pattern URI_VIDEO_ID = Pattern.compile("(?:[?&]v=|youtu\\.be/|/vi(?:_webp)?/|/embed/)([A-Za-z0-9_-]{11})(?:[^A-Za-z0-9_-]|$)");
    private static final Pattern BARE_VIDEO_ID = Pattern.compile("^[A-Za-z0-9_-]{11}$");

    static final class Match {
        final String videoId;
        final Bitmap art;
        Match(String videoId, Bitmap art) {
            this.videoId = videoId;
            this.art = art;
        }
    }

    private YouTubeArt() { }

    /** Pulls a YouTube 11-char video ID out of session metadata URIs/IDs when the app exposes one. */
    static String extractVideoId(android.media.MediaMetadata m) {
        if (m == null) return null;
        for (String k : new String[]{
                android.media.MediaMetadata.METADATA_KEY_MEDIA_URI,
                android.media.MediaMetadata.METADATA_KEY_ART_URI,
                android.media.MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
                android.media.MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI,
                android.media.MediaMetadata.METADATA_KEY_MEDIA_ID}) {
            CharSequence cs = m.getText(k);
            if (cs == null) continue;
            String s = cs.toString().trim();
            if (s.isEmpty()) continue;
            Matcher u = URI_VIDEO_ID.matcher(s);
            if (u.find()) return u.group(1);
            if (android.media.MediaMetadata.METADATA_KEY_MEDIA_ID.equals(k) && BARE_VIDEO_ID.matcher(s).matches()) return s;
        }
        return null;
    }

    /** The 1280 px thumbnail, or null when no result matches; IOException when YouTube couldn't be reached. */
    static Bitmap find(String title, String channel) throws IOException {
        Match m = findMatch(title, channel, true);
        return m == null ? null : m.art;
    }

    /**
     * Resolves the YouTube video ID (and optionally its 1280 px thumbnail) for a played title + channel.
     * Prefers an exact title+channel match, then a relaxed prefix/contains match (for truncated TV titles),
     * and falls back to the top search result ID when oEmbed is disabled on the video.
     */
    static Match findMatch(String title, String channel, boolean wantArt) throws IOException {
        if (title == null || title.trim().isEmpty()) return null;
        try {
            String cleanChannel = channel == null ? "" : channel.trim();
            String q = URLEncoder.encode(title + (cleanChannel.isEmpty() ? "" : " " + cleanChannel), "UTF-8");
            String page = new String(get("https://www.youtube.com/results?search_query=" + q, 3_000_000), "UTF-8");
            Set<String> ids = new LinkedHashSet<>();
            for (Matcher m = VIDEO_ID.matcher(page); m.find() && ids.size() < 8; ) ids.add(m.group(1));
            if (ids.isEmpty()) {
                Log.i(TAG, "No YouTube search results for \"" + title + "\"");
                return null;
            }
            String wantTitle = squash(title), wantAuthor = squash(cleanChannel);
            String relaxedId = null, titleOnlyId = null;
            for (String id : ids) {
                JSONObject o;
                try {
                    o = new JSONObject(new String(get("https://www.youtube.com/oembed?format=json&url="
                            + URLEncoder.encode("https://www.youtube.com/watch?v=" + id, "UTF-8"), 100_000), "UTF-8"));
                } catch (IOException e) {
                    continue;  // some videos can't be embedded, so oEmbed refuses them
                }
                String oTitle = squash(o.optString("title"));
                String oAuthor = squash(o.optString("author_name"));
                boolean sameAuthor = wantAuthor.isEmpty() || oAuthor.equals(wantAuthor);
                if (!wantTitle.isEmpty() && oTitle.equals(wantTitle) && sameAuthor) {
                    Log.i(TAG, "Exact YouTube match for \"" + title + "\": " + id);
                    return new Match(id, wantArt ? fetchArt(id, title) : null);
                }
                if (titleOnlyId == null && !wantTitle.isEmpty() && oTitle.equals(wantTitle)) {
                    titleOnlyId = id;
                }
                if (relaxedId == null && !wantTitle.isEmpty()) {
                    boolean titleClose = oTitle.contains(wantTitle) || wantTitle.contains(oTitle);
                    boolean authorClose = wantAuthor.isEmpty()
                            || oAuthor.equals(wantAuthor) || oAuthor.contains(wantAuthor) || wantAuthor.contains(oAuthor);
                    if (titleClose && authorClose) relaxedId = id;
                }
            }
            String confirmedId = relaxedId != null ? relaxedId : titleOnlyId;
            if (confirmedId != null) {
                Log.i(TAG, "Relaxed YouTube match for \"" + title + "\": " + confirmedId);
                return new Match(confirmedId, wantArt ? fetchArt(confirmedId, title) : null);
            }
            String firstId = ids.iterator().next();
            Log.i(TAG, "Fallback top YouTube ID for \"" + title + "\": " + firstId);
            return new Match(firstId, null);
        } catch (org.json.JSONException e) {
            Log.w(TAG, "YouTube lookup: unexpected reply: " + e);
        }
        return null;
    }

    static Bitmap fetchArt(String id, String title) {
        if (id == null || id.isEmpty()) return null;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inPreferredConfig = Bitmap.Config.RGB_565;
        for (String name : new String[]{"maxresdefault.jpg", "hq720.jpg"}) {
            try {
                byte[] img = get("https://i.ytimg.com/vi/" + id + "/" + name, 2_000_000);
                Bitmap b = BitmapFactory.decodeByteArray(img, 0, img.length, o);
                if (b != null) {
                    if (b.getWidth() >= 1000) {
                        Log.i(TAG, "Sharp thumbnail for \"" + title + "\": " + name + " " + b.getWidth() + "x" + b.getHeight());
                        return b;
                    }
                    b.recycle();
                }
            } catch (IOException ignored) {
                // Not every video has every size.
            }
        }
        return null;
    }

    /** Letters and digits only, lower case: titles compare equal despite emoji, spacing or punctuation. */
    private static String squash(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c)) out.append(Character.toLowerCase(c));
        }
        return out.toString();
    }

    private static byte[] get(String url, int max) throws IOException {
        java.util.Map<String, String> headers = new java.util.HashMap<>();
        headers.put("Accept-Language", "en");
        headers.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36");
        HttpURLConnection c = Http.open(url, 8000, 8000, headers);
        try {
            if (c.getResponseCode() / 100 != 2) {
                c.disconnect();
                throw new IOException("HTTP " + c.getResponseCode());
            }
            int len = c.getContentLength();
            int init = len > 0 && len < max ? len : 16384;
            try (InputStream in = Http.stream(c)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream(init);
                byte[] b = new byte[16384];
                for (int n; (n = in.read(b)) != -1 && out.size() < max; ) out.write(b, 0, n);
                return out.toByteArray();
            }
        } catch (IOException e) {
            c.disconnect();
            throw e;
        }
    }
}
