package com.bhuvan.velora;

import android.content.ComponentName;
import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.service.notification.NotificationListenerService;
import android.util.Log;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Records what video apps play, for the "Recently watched" tab: Android only hands media sessions to an app that holds
 * notification access, so this listener exists to hold that access. Of the notifications themselves it reads only the
 * Play Store's "updates available" ones, for the bell (Updates); everything else is ignored unread.
 * Any app is recorded if it reports a real title; apps that send none (Netflix) or only their own name (Prime Video
 * sends "PrimeVideo") are skipped by that rule, and music apps by the list below.
 * Event-driven (session callbacks), no polling. A title is saved after 8 seconds of cumulative playback (or 3 seconds
 * when resumed/seeked mid-way), while skipping <2-minute clips, ads, and autoplay previews.
 */
public class WatchService extends NotificationListenerService {
    /** Music and system sessions: not "watched". */
    static final String[] SKIP = {"com.spotify.tv.android", "com.google.android.youtube.tvmusic",
            "com.android.bluetooth", "com.google.android.katniss", "com.bhuvan.velora"};
    static final long MIN_PLAY_MS = 8_000;
    static final long MIN_DURATION_MS = 120_000;
    private static final long RESUME_SAVE_MS = 3_000;
    private static final long SEEK_THRESHOLD_MS = 15_000;
    private static final long TICK_MS = 10_000;
    private static final long CHECKPOINT_DELTA_MS = 30_000;
    private static final long EMPTY_TITLE_GRACE_MS = 1_500;
    private static final long TRANSITION_SETTLE_MS = 2_500;

    private static volatile boolean connected;
    private static final java.util.concurrent.ExecutorService io = Work.single("WatchIO");
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<MediaController, Watch> watching = new HashMap<>();
    private final Map<String, String> appLabels = new HashMap<>();
    private MediaSessionManager sessions;
    private final MediaSessionManager.OnActiveSessionsChangedListener onChange = this::onSessions;

    static boolean isConnected() { return connected; }

    /** One app's session: what it's playing, live playback position, and the pending save/checkpoint timers. */
    private final class Watch extends MediaController.Callback {
        final MediaController c;
        String title = "", knownTitle = "", lastSub = "", lastVideoId = null;
        Bitmap lastArt = null;
        long knownPos = -1, knownDur = -1, knownAt = 0, lastSavedPos = -1, titleChangedAt = 0;
        long playedMs = 0, playStartedAt = 0, saveDueAt = 0;
        boolean knownPlaying = false, emptyPending = false, recordedInSession = false, savedArt = false, tickScheduled = false;
        float knownSpeed = 1f;
        final Runnable save = this::save;
        final Runnable tick = this::tick;
        final Runnable clearEmpty = this::clearEmpty;

        Watch(MediaController c) { this.c = c; }

        @Override public void onMetadataChanged(MediaMetadata m) { update(); }
        @Override public void onPlaybackStateChanged(PlaybackState s) { update(); }
        @Override public void onSessionDestroyed() { stop(this); }

        long currentKnownPos() {
            if (knownPos < 0) return -1;
            long pos = knownPos;
            if (knownPlaying && knownAt > 0) {
                long dt = android.os.SystemClock.elapsedRealtime() - knownAt;
                if (dt > 0) pos += Math.round(dt * (knownSpeed > 0 ? knownSpeed : 1f));
            }
            return knownDur > 0 ? Math.min(pos, knownDur) : pos;
        }

        void syncPlayed(long nowRt, boolean nextPlaying) {
            if (knownPlaying && playStartedAt > 0 && nowRt > playStartedAt) {
                playedMs += nowRt - playStartedAt;
            }
            playStartedAt = nextPlaying ? nowRt : 0;
        }

        void resetTracking() {
            knownTitle = "";
            lastSub = "";
            lastVideoId = null;
            lastArt = null;
            knownPos = -1;
            knownDur = -1;
            knownAt = 0;
            lastSavedPos = -1;
            playedMs = 0;
            playStartedAt = 0;
            saveDueAt = 0;
            knownPlaying = false;
            recordedInSession = false;
            savedArt = false;
            tickScheduled = false;
        }

        void clearEmpty() {
            emptyPending = false;
            flush();
            main.removeCallbacks(save);
            main.removeCallbacks(tick);
            title = "";
            resetTracking();
        }

        void flush() {
            if (knownTitle.isEmpty()) return;
            String pkg = c.getPackageName();
            long pos = currentKnownPos();
            long nowRt = android.os.SystemClock.elapsedRealtime();
            syncPlayed(nowRt, false);
            knownPlaying = false;
            if (isTooShort(knownDur) || isFinished(knownDur, pos)) {
                final String fTitle = knownTitle, fVid = lastVideoId;
                Log.i("GlassRecent", (isTooShort(knownDur) ? "Skipping <2m \"" : "Finished \"")
                        + fTitle + "\" on flush (" + (pos / 1000) + "s / " + (knownDur / 1000) + "s); removing");
                onPlaybackFinished(pkg, fTitle, fVid, knownDur, pos);
            } else if (pos >= 5_000 && (recordedInSession || RecentStore.has(WatchService.this, pkg, knownTitle))) {
                final String fTitle = knownTitle;
                final long fDur = knownDur;
                io.execute(() -> RecentStore.updatePosition(WatchService.this, pkg, fTitle, pos, fDur));
                lastSavedPos = pos;
            } else if (!recordedInSession && knownDur >= MIN_DURATION_MS && pos >= 5_000
                    && ((pos >= SEEK_THRESHOLD_MS && (playedMs >= 1_000
                            || (titleChangedAt > 0 && nowRt - titleChangedAt >= TRANSITION_SETTLE_MS)))
                        || playedMs >= MIN_PLAY_MS)) {
                Log.i("GlassRecent", "Saving midway \"" + knownTitle + "\" on flush (" + (pos / 1000) + "s / " + (knownDur / 1000) + "s)");
                final String fTitle = knownTitle, fSub = lastSub, fVid = lastVideoId;
                final Bitmap fArt = lastArt;
                final long fDur = knownDur;
                recordedInSession = true;
                savedArt = lastArt != null;
                lastArt = null;
                lastSavedPos = pos;
                io.execute(() -> {
                    RecentStore.notePlayed(WatchService.this, pkg);
                    RecentStore.record(WatchService.this, pkg, fTitle, fSub, fArt, fVid, pos, fDur);
                });
            }
        }

        void update() {
            MediaMetadata m = c.getMetadata();
            PlaybackState s = c.getPlaybackState();
            String pkg = c.getPackageName();
            String now = text(m, MediaMetadata.METADATA_KEY_DISPLAY_TITLE, MediaMetadata.METADATA_KEY_TITLE);
            if (!now.isEmpty() && isAppName(pkg, now)) now = "";

            // Cobalt/TizenTube briefly sets an empty metadata object inside onArtworkLoaded() right before restoring
            // the real title; debounce empty metadata so it doesn't cancel the save timer or wipe knownPos.
            if (now.isEmpty()) {
                if (!title.isEmpty() || !knownTitle.isEmpty()) {
                    if (!emptyPending) {
                        emptyPending = true;
                        main.postDelayed(clearEmpty, EMPTY_TITLE_GRACE_MS);
                    }
                }
                return;
            }
            if (emptyPending) {
                emptyPending = false;
                main.removeCallbacks(clearEmpty);
            }

            long nowRt = android.os.SystemClock.elapsedRealtime();
            if (!knownTitle.isEmpty() && !now.equals(knownTitle)) {
                flush();
                main.removeCallbacks(save);
                main.removeCallbacks(tick);
                title = "";
                resetTracking();
                titleChangedAt = nowRt;
            } else if (knownTitle.isEmpty() && !now.equals(title)) {
                titleChangedAt = nowRt;
            }

            int state = s != null ? s.getState() : PlaybackState.STATE_NONE;
            boolean playing = state == PlaybackState.STATE_PLAYING;
            boolean buffering = state == PlaybackState.STATE_BUFFERING || state == PlaybackState.STATE_CONNECTING;
            // Always advance the elapsed stopwatch BEFORE flipping knownPlaying or inspecting a new PlaybackState,
            // so pausing/ending with a sub-5 s reset (pos=0..4999) never drops the final seconds of playback.
            long prevPos = currentKnownPos();
            if (prevPos >= 0) {
                knownPos = prevPos;
                knownAt = nowRt;
            }
            syncPlayed(nowRt, playing);

            long dur = m != null ? m.getLong(MediaMetadata.METADATA_KEY_DURATION) : -1;
            long pos = livePos(s);
            // In Cobalt/Chromium, mediaSessionMetadataChanged fires with the new title BEFORE mPosition updates,
            // temporarily pairing the new title with the previous video's duration & playback position.
            boolean settling = titleChangedAt > 0 && nowRt - titleChangedAt < TRANSITION_SETTLE_MS;
            boolean staleFromPrevVideo = settling && s != null && s.getLastPositionUpdateTime() > 0
                    && s.getLastPositionUpdateTime() < titleChangedAt - 500;
            boolean mismatchedPosDur = dur > 0 && pos > dur + 5_000;
            // Ignore short mid-roll / pre-roll ad metadata when we already know the real video's duration.
            boolean likelyAd = dur > 0 && dur < MIN_DURATION_MS && knownDur >= MIN_DURATION_MS;
            if (!likelyAd) {
                String sub = text(m, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, MediaMetadata.METADATA_KEY_ARTIST,
                        MediaMetadata.METADATA_KEY_ALBUM);
                if (!sub.isEmpty()) lastSub = sub;
                if (!savedArt && lastArt == null) {
                    Bitmap bm = art(m);
                    if (bm != null) lastArt = bm;
                }
                if (RecentStore.isYouTube(pkg)) {
                    String vid = YouTubeArt.extractVideoId(m);
                    if (vid != null && !vid.isEmpty()) lastVideoId = vid;
                }
            }
            if (!likelyAd && !staleFromPrevVideo && !mismatchedPosDur) {
                if (dur > 0) knownDur = dur;
                boolean acceptSub5s = knownPos < 5_000
                        || (playing && s != null && s.getLastPositionUpdateTime() >= titleChangedAt
                            && (knownDur <= 0 || knownPos < knownDur - 15_000));
                if (pos >= 5_000 || (pos >= 0 && acceptSub5s)) {
                    knownPos = pos;
                    knownAt = nowRt;
                }
                knownSpeed = (s != null && s.getPlaybackSpeed() > 0) ? s.getPlaybackSpeed() : 1f;
            }
            knownPlaying = playing;
            knownTitle = now;

            long curPos = currentKnownPos();
            if (!settling && (isTooShort(knownDur) || isFinished(knownDur, curPos))) {
                boolean completed = !isTooShort(knownDur) && isFinished(knownDur, curPos);
                if (completed || RecentStore.has(WatchService.this, pkg, now)) {
                    Log.i("GlassRecent", (isTooShort(knownDur) ? "Removing <2m \"" : "Finished \"")
                            + now + "\" (" + (curPos / 1000) + "s / " + (knownDur / 1000) + "s)");
                    onPlaybackFinished(pkg, now, lastVideoId, knownDur, curPos);
                }
                main.removeCallbacks(save);
                main.removeCallbacks(tick);
                saveDueAt = 0;
                tickScheduled = false;
                title = "";
                if (!isTooShort(knownDur)) resetTracking();
                return;
            }

            if (!now.equals(title)) {
                title = now;
            }

            if (!playing) {
                main.removeCallbacks(save);
                main.removeCallbacks(tick);
                saveDueAt = 0;
                tickScheduled = false;
                if (!buffering) {
                    if (curPos >= 5_000 && (recordedInSession || RecentStore.has(WatchService.this, pkg, now))) {
                        final String fNow = now;
                        final long fPos = curPos, fDur = knownDur;
                        lastSavedPos = curPos;
                        io.execute(() -> RecentStore.updatePosition(WatchService.this, pkg, fNow, fPos, fDur));
                    } else if (!recordedInSession && !settling && knownDur >= MIN_DURATION_MS && curPos >= 5_000
                            && ((curPos >= SEEK_THRESHOLD_MS && playedMs >= 1_000) || playedMs >= MIN_PLAY_MS)) {
                        Log.i("GlassRecent", "Saving midway \"" + now + "\" on pause (" + (curPos / 1000) + "s / " + (knownDur / 1000) + "s)");
                        final String fNow = now, fSub = lastSub, fVid = lastVideoId;
                        final Bitmap fArt = lastArt;
                        final long fPos = curPos, fDur = knownDur;
                        recordedInSession = true;
                        savedArt = lastArt != null;
                        lastArt = null;
                        lastSavedPos = curPos;
                        io.execute(() -> {
                            RecentStore.notePlayed(WatchService.this, pkg);
                            RecentStore.record(WatchService.this, pkg, fNow, fSub, fArt, fVid, fPos, fDur);
                        });
                    }
                }
                return;
            }

            if (recordedInSession) {
                if (!savedArt && lastArt != null) {
                    final String fNow = now, fSub = lastSub, fVid = lastVideoId;
                    final Bitmap fArt = lastArt;
                    final long fPos = curPos, fDur = knownDur;
                    savedArt = true;
                    lastArt = null;
                    lastSavedPos = curPos;
                    io.execute(() -> RecentStore.record(WatchService.this, pkg, fNow, fSub, fArt, fVid, fPos, fDur));
                }
                if (!tickScheduled) {
                    tickScheduled = true;
                    main.postDelayed(tick, TICK_MS);
                }
                return;
            }

            boolean existing = RecentStore.has(WatchService.this, pkg, now);
            boolean seekedMidway = curPos >= SEEK_THRESHOLD_MS
                    && (!settling || (s != null && s.getLastPositionUpdateTime() >= titleChangedAt));
            long targetMs = (existing || seekedMidway) ? RESUME_SAVE_MS : MIN_PLAY_MS;
            long needMs = Math.max(0L, targetMs - playedMs);
            if (settling) needMs = Math.max(needMs, TRANSITION_SETTLE_MS - (nowRt - titleChangedAt));
            long dueAt = nowRt + needMs;
            if (saveDueAt == 0 || dueAt < saveDueAt - 250) {
                Log.i("GlassRecent", pkg + " playing " + (existing ? "saved" : seekedMidway ? "midway" : "new")
                        + " title; saving in " + String.format(java.util.Locale.US, "%.1f", needMs / 1000f) + " s");
                saveDueAt = dueAt;
                main.removeCallbacks(save);
                main.postDelayed(save, needMs);
            }
        }

        void save() {
            saveDueAt = 0;
            MediaMetadata m = c.getMetadata();
            PlaybackState s = c.getPlaybackState();
            String pkg = c.getPackageName();
            String now = text(m, MediaMetadata.METADATA_KEY_DISPLAY_TITLE, MediaMetadata.METADATA_KEY_TITLE);
            String saveTitle = !title.isEmpty() ? title : knownTitle;
            if (saveTitle.isEmpty() || (!saveTitle.equals(now) && !emptyPending)) return;
            long nowRt = android.os.SystemClock.elapsedRealtime();
            boolean playing = s != null && s.getState() == PlaybackState.STATE_PLAYING;
            long prevPos = currentKnownPos();
            if (prevPos >= 0) {
                knownPos = prevPos;
                knownAt = nowRt;
            }
            syncPlayed(nowRt, playing);
            knownPlaying = playing;
            long dur = m != null ? m.getLong(MediaMetadata.METADATA_KEY_DURATION) : -1;
            long pos = livePos(s);
            if (!(dur > 0 && dur < MIN_DURATION_MS && knownDur >= MIN_DURATION_MS) && !(dur > 0 && pos > dur + 5_000)) {
                if (dur > 0) knownDur = dur;
                if (pos >= 5_000 || (pos >= 0 && knownPos < 5_000)) {
                    knownPos = pos;
                    knownAt = nowRt;
                }
            }
            long curPos = currentKnownPos();
            if (isTooShort(knownDur) || isFinished(knownDur, curPos)) {
                Log.i("GlassRecent", (isTooShort(knownDur) ? "Skipping <2m \"" : "Finished \"")
                        + saveTitle + "\" before save (" + (curPos / 1000) + "s / " + (knownDur / 1000) + "s)");
                main.removeCallbacks(tick);
                tickScheduled = false;
                String ytId = RecentStore.isYouTube(pkg) && m != null ? YouTubeArt.extractVideoId(m) : null;
                if ((ytId == null || ytId.isEmpty()) && lastVideoId != null) ytId = lastVideoId;
                onPlaybackFinished(pkg, saveTitle, ytId, knownDur, curPos);
                title = "";
                if (!isTooShort(knownDur)) resetTracking();
                return;
            }
            String sub = text(m, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, MediaMetadata.METADATA_KEY_ARTIST,
                    MediaMetadata.METADATA_KEY_ALBUM);
            if (sub.isEmpty()) sub = lastSub; else lastSub = sub;
            Bitmap art = !savedArt && m != null ? art(m) : null;
            if (art == null) art = lastArt;
            String videoId = RecentStore.isYouTube(pkg) && m != null ? YouTubeArt.extractVideoId(m) : null;
            if ((videoId == null || videoId.isEmpty()) && lastVideoId != null) videoId = lastVideoId;
            final String fSaveTitle = saveTitle, fSub = sub, fVid = videoId;
            final Bitmap fArt = art;
            final long fPos = curPos, fDur = knownDur;
            knownTitle = saveTitle;
            recordedInSession = true;
            savedArt = art != null;
            lastArt = null;
            lastSavedPos = curPos;
            io.execute(() -> {
                RecentStore.notePlayed(WatchService.this, pkg);
                RecentStore.record(WatchService.this, pkg, fSaveTitle, fSub, fArt, fVid, fPos, fDur);
            });
            main.removeCallbacks(tick);
            tickScheduled = true;
            main.postDelayed(tick, TICK_MS);
        }

        void tick() {
            main.removeCallbacks(tick);
            tickScheduled = false;
            MediaMetadata m = c.getMetadata();
            PlaybackState s = c.getPlaybackState();
            String pkg = c.getPackageName();
            String now = text(m, MediaMetadata.METADATA_KEY_DISPLAY_TITLE, MediaMetadata.METADATA_KEY_TITLE);
            if (s == null || s.getState() != PlaybackState.STATE_PLAYING) return;
            if (now.isEmpty()) {
                if (!knownTitle.isEmpty()) {
                    tickScheduled = true;
                    main.postDelayed(tick, TICK_MS);
                }
                return;
            }
            if (!now.equals(knownTitle)) return;
            long nowRt = android.os.SystemClock.elapsedRealtime();
            long prevPos = currentKnownPos();
            if (prevPos >= 0) {
                knownPos = prevPos;
                knownAt = nowRt;
            }
            syncPlayed(nowRt, true);
            long dur = m != null ? m.getLong(MediaMetadata.METADATA_KEY_DURATION) : -1;
            long pos = livePos(s);
            if (!(dur > 0 && dur < MIN_DURATION_MS && knownDur >= MIN_DURATION_MS) && !(dur > 0 && pos > dur + 5_000)) {
                if (dur > 0) knownDur = dur;
                if (pos >= 5_000 || (pos >= 0 && knownPos < 5_000)) {
                    knownPos = pos;
                    knownAt = nowRt;
                }
                knownSpeed = s.getPlaybackSpeed() > 0 ? s.getPlaybackSpeed() : 1f;
            }
            long curPos = currentKnownPos();
            if (isTooShort(knownDur) || isFinished(knownDur, curPos)) {
                final String fTitle = knownTitle, fVid = lastVideoId;
                Log.i("GlassRecent", (isTooShort(knownDur) ? "Skipping <2m \"" : "Finished \"")
                        + fTitle + "\" on tick (" + (curPos / 1000) + "s / " + (knownDur / 1000) + "s); removing");
                onPlaybackFinished(pkg, fTitle, fVid, knownDur, curPos);
                title = "";
                resetTracking();
                return;
            }
            if (curPos >= 5_000 && (lastSavedPos < 0 || Math.abs(curPos - lastSavedPos) >= CHECKPOINT_DELTA_MS)) {
                final String fTitle = knownTitle;
                final long fPos = curPos, fDur = knownDur;
                lastSavedPos = curPos;
                io.execute(() -> {
                    if (RecentStore.has(WatchService.this, pkg, fTitle)) {
                        RecentStore.updatePosition(WatchService.this, pkg, fTitle, fPos, fDur);
                    }
                });
            }
            tickScheduled = true;
            main.postDelayed(tick, TICK_MS);
        }
    }

    private static long livePos(PlaybackState s) {
        if (s == null) return -1;
        long pos = s.getPosition();
        if (pos < 0) return -1;
        if (s.getState() == PlaybackState.STATE_PLAYING && s.getLastPositionUpdateTime() > 0) {
            long dt = android.os.SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime();
            if (dt > 0) pos += Math.round(dt * (s.getPlaybackSpeed() > 0 ? s.getPlaybackSpeed() : 1f));
        }
        return pos;
    }

    static boolean isTooShort(long dur) {
        return dur > 0 && dur < MIN_DURATION_MS;
    }

    static boolean isFinished(long dur, long pos) {
        if (dur < 20_000 || pos <= 0 || pos > dur + 30_000) return false;
        return pos * 100L >= dur * 93L || (dur >= 30_000 && dur - pos <= 8_000);
    }

    private void onPlaybackFinished(String pkg, String fTitle, String fVid, long dur, long pos) {
        final boolean completed = !isTooShort(dur) && isFinished(dur, pos);
        io.execute(() -> {
            RecentStore.remove(WatchService.this, pkg, fTitle);
            if (completed) WatchlistStore.removeCompleted(WatchService.this, pkg, fTitle, fVid);
        });
    }

    @Override
    public void onListenerConnected() {
        connected = true;
        Log.i("GlassRecent", "Notification access on; watching video apps");
        attachSessions();
        scanUpdates();
    }

    /**
     * Starts following media sessions. Just after a reinstall Android can bind this listener before it has confirmed
     * its access, and refuse the sessions; it then tries again every 30 seconds until they're allowed (before this,
     * the refusal crashed the whole app, home screen included, on start).
     */
    private void attachSessions() {
        main.removeCallbacks(retryAttach);
        MediaSessionManager m = getSystemService(MediaSessionManager.class);
        ComponentName me = new ComponentName(this, WatchService.class);
        try {
            m.addOnActiveSessionsChangedListener(onChange, me, main);
            sessions = m;
            onSessions(m.getActiveSessions(me));
        } catch (SecurityException e) {
            Log.w("GlassRecent", "Media sessions not allowed yet, trying again in 30 s: " + e.getMessage());
            main.postDelayed(retryAttach, 30_000);
        }
    }

    private final Runnable retryAttach = this::attachSessions;

    @Override public void onNotificationPosted(android.service.notification.StatusBarNotification sbn) {
        if (sbn != null && !Updates.isRelevant(sbn.getPackageName())) return;
        scanUpdates();
    }

    @Override public void onNotificationRemoved(android.service.notification.StatusBarNotification sbn) {
        if (sbn != null && !Updates.isRelevant(sbn.getPackageName())) return;
        scanUpdates();
    }

    private void scanUpdates() {
        try { Updates.update(getActiveNotifications()); } catch (Exception e) { Log.w("GlassUpdates", "Couldn't read: " + e); }
    }

    @Override
    public void onListenerDisconnected() {
        connected = false;
        main.removeCallbacks(retryAttach);
        if (sessions != null) sessions.removeOnActiveSessionsChangedListener(onChange);
        for (Watch w : watching.values().toArray(new Watch[0])) stop(w);
    }

    private void onSessions(List<MediaController> list) {
        if (list == null) return;
        for (MediaController c : list) {
            if (!watched(c.getPackageName())) continue;
            boolean known = false;
            for (MediaController k : watching.keySet()) if (k.getSessionToken().equals(c.getSessionToken())) known = true;
            if (known) continue;
            Log.i("GlassRecent", "Listening to " + c.getPackageName());
            Watch w = new Watch(c);
            watching.put(c, w);
            c.registerCallback(w, main);
            w.update();
        }
    }

    private void stop(Watch w) {
        w.flush();
        main.removeCallbacks(w.save);
        main.removeCallbacks(w.tick);
        main.removeCallbacks(w.clearEmpty);
        w.c.unregisterCallback(w);
        watching.remove(w.c);
    }

    static boolean watched(String pkg) {
        for (String a : SKIP) if (a.equals(pkg)) return false;
        return true;
    }

    /** True when the "title" is just the app's name, e.g. Prime Video's "PrimeVideo". */
    private boolean isAppName(String pkg, String title) {
        try {
            String a = appLabels.get(pkg);
            if (a == null) {
                String app = Channels.label(this, pkg);
                a = squash(app);
                appLabels.put(pkg, a);
            }
            String t = squash(title);
            // Non-Latin titles (Hindi, Tamil…) squash to nothing: those are real titles, never the app's name.
            return !t.isEmpty() && (t.equals(a) || a.contains(t));
        } catch (Exception e) {
            return false;
        }
    }

    private static String squash(String s) { return s.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]", ""); }

    static String text(MediaMetadata m, String... keys) {
        if (m == null) return "";
        for (String k : keys) {
            CharSequence v = m.getText(k);
            if (v != null && v.toString().trim().length() > 0) return v.toString().trim();
        }
        return "";
    }

    static Bitmap art(MediaMetadata m) {
        for (String k : new String[]{MediaMetadata.METADATA_KEY_ART, MediaMetadata.METADATA_KEY_ALBUM_ART,
                MediaMetadata.METADATA_KEY_DISPLAY_ICON}) {
            Bitmap b = m.getBitmap(k);
            if (b != null) return b;
        }
        return null;
    }
}
