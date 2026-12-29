package com.ytmrs.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Keeps the app running while music plays with the screen off or another app in front
 * (Android stops background apps otherwise), and shows the playback notification. The
 * MediaSession behind it gives the lock-screen and headset controls; their presses go to
 * the Rust side as souvlaki events (see vendor/souvlaki/src/platform/android).
 */
public class MediaService extends Service {
    static final String CHANNEL = "playback";
    static final int NOTIFICATION = 1;
    static final String ACTION = "com.ytmrs.app.MEDIA";

    // Event codes, as souvlaki's Android platform reads them.
    static final int PLAY = 0, PAUSE = 1, TOGGLE = 2, NEXT = 3, PREVIOUS = 4, STOP = 5, SEEK = 6,
            SHUFFLE = 8, REPEAT = 9, LIKE = 10;

    static native void nativeMediaEvent(int code, long arg);

    private static MediaSession session;
    private static Context app;
    private static String title = "", artist = "", album = "", coverUrl = "";
    private static Bitmap cover;
    private static long length = -1;
    private static int state; // 0 stopped, 1 paused, 2 playing
    private static long position, positionAt; // where the song was, and when (elapsedRealtime)
    private static boolean shuffle;
    private static int repeat; // 0 off, 1 all, 2 one
    private static int liked = -1; // 0 no, 1 yes, -1 no song
    private static boolean running;
    private static boolean dismissed; // the notification swiped away: none until the next play
    private static PowerManager.WakeLock wake;
    private static Bitmap smallCover;
    private static AudioManager audio;
    private static AudioFocusRequest focus;
    private static boolean hasFocus, resumeOnGain;

    // For the widget (PlayerWidget).
    static synchronized boolean alive() { return session != null; }
    static synchronized String title() { return title; }
    static synchronized String artist() { return artist; }
    static synchronized Bitmap smallCover() { return smallCover; }
    static synchronized boolean playing() { return state == 2; }

    /** Called once from MainActivity.onCreate. */
    static synchronized void init(Context context) {
        if (session != null) return;
        app = context.getApplicationContext();
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(CHANNEL, app.getString(R.string.playback), NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);

        session = new MediaSession(app, "ytm-rs");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { nativeMediaEvent(PLAY, 0); }
            @Override public void onPause() { nativeMediaEvent(PAUSE, 0); }
            @Override public void onSkipToNext() { nativeMediaEvent(NEXT, 0); }
            @Override public void onSkipToPrevious() { nativeMediaEvent(PREVIOUS, 0); }
            @Override public void onStop() { nativeMediaEvent(STOP, 0); }
            @Override public void onSeekTo(long pos) { nativeMediaEvent(SEEK, pos); }
            @Override public void onCustomAction(String name, android.os.Bundle extras) {
                switch (name) {
                    case "like": press(LIKE); break;
                    case "shuffle": press(SHUFFLE); break;
                    case "repeat": press(REPEAT); break;
                }
            }
        });
        Intent open = new Intent(app, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        session.setSessionActivity(PendingIntent.getActivity(app, 0, open, PendingIntent.FLAG_IMMUTABLE));
        session.setActive(true);

        // The CPU must not sleep under the music (audio is decoded in the app).
        PowerManager pm = app.getSystemService(PowerManager.class);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ytm-rs:playback");
        wake.setReferenceCounted(false);

        // Another app's sound, or a call: pause for it, and on again after a short one.
        audio = app.getSystemService(AudioManager.class);
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                // A notification's sound just turns it down a moment (the system does that).
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(change -> {
                    // Decided under the lock, sent to the Rust side outside it: that side may be
                    // waiting on this lock itself, to report the song's state.
                    int send = -1;
                    synchronized (MediaService.class) {
                        if (change == AudioManager.AUDIOFOCUS_GAIN) {
                            hasFocus = true;
                            if (resumeOnGain) { resumeOnGain = false; send = PLAY; }
                        } else if (change == AudioManager.AUDIOFOCUS_LOSS) {
                            hasFocus = false;
                            resumeOnGain = false;
                            if (state == 2) send = PAUSE;
                        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                            if (state == 2) { resumeOnGain = true; send = PAUSE; }
                        }
                    }
                    if (send >= 0) nativeMediaEvent(send, 0);
                })
                .build();

        // Headphones pulled out or Bluetooth gone: pause, rather than play out loud.
        BroadcastReceiver noisy = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                if (state == 2) nativeMediaEvent(PAUSE, 0);
            }
        };
        IntentFilter f = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(noisy, f, Context.RECEIVER_NOT_EXPORTED);
        else app.registerReceiver(noisy, f);
    }

    /** The app is closing: no music, no notification, and the widget back to opening the app. */
    static void shutdown() {
        synchronized (MediaService.class) {
            if (app == null) return;
            state = 0;
            if (hasFocus) { audio.abandonAudioFocusRequest(focus); hasFocus = false; }
            if (wake != null) wake.release();
            if (session != null) { session.setActive(false); session.release(); session = null; }
            running = false;
        }
        app.stopService(new Intent(app, MediaService.class));
        app.getSystemService(NotificationManager.class).cancel(NOTIFICATION);
        PlayerWidget.update(app);
    }

    static synchronized void setMetadata(String t, String a, String al, String c, long len) {
        if (session == null) return;
        title = t; artist = a; album = al; length = len;
        if (!c.equals(coverUrl)) {
            coverUrl = c;
            cover = null;
            smallCover = null;
            if (!c.isEmpty()) loadCover(c);
        }
        publishMetadata();
        refresh();
    }

    static synchronized void setPlayback(int s, long pos) {
        if (session == null) return;
        if (s == 2 && state != 2) dismissed = false;
        state = s;
        position = pos;
        positionAt = SystemClock.elapsedRealtime();
        publishState();
        if (s == 2) wake.acquire(); else wake.release();
        if (s == 2 && !hasFocus) {
            hasFocus = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            resumeOnGain = false;
        } else if (s == 0 && hasFocus) {
            audio.abandonAudioFocusRequest(focus);
            hasFocus = false;
        }
        refresh();
    }

    /** Shuffle, repeat and the song's like changed: their buttons show it. */
    static synchronized void setModes(boolean s, int r, int l) {
        if (session == null) return;
        shuffle = s; repeat = r; liked = l;
        publishState();
        refresh();
    }

    /** A button, with what it asks for now: a mode's next step, or just the press. */
    private static void press(int code) {
        long arg;
        synchronized (MediaService.class) {
            arg = code == SHUFFLE ? (shuffle ? 0 : 1) : code == REPEAT ? (repeat + 1) % 3 : code == LIKE ? (liked == 1 ? 0 : 1) : 0;
        }
        nativeMediaEvent(code, arg);
    }

    private static int likeIcon() { return liked == 1 ? R.drawable.ic_liked : R.drawable.ic_like; }
    private static int shuffleIcon() { return shuffle ? R.drawable.ic_shuffle_on : R.drawable.ic_shuffle; }
    private static int repeatIcon() { return repeat == 2 ? R.drawable.ic_repeat_one : repeat == 1 ? R.drawable.ic_repeat_on : R.drawable.ic_repeat; }

    /**
     * What the system's player shows: play or pause, the position, and its buttons. Android 13
     * on takes them from here, the first two of our own beside the usual three (like and
     * repeat; shuffle where there is room for more).
     */
    private static void publishState() {
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | PlaybackState.ACTION_SEEK_TO | PlaybackState.ACTION_STOP;
        int ps = state == 2 ? PlaybackState.STATE_PLAYING : state == 1 ? PlaybackState.STATE_PAUSED : PlaybackState.STATE_STOPPED;
        PlaybackState.Builder b = new PlaybackState.Builder()
                .setActions(actions)
                .setState(ps, position < 0 ? PlaybackState.PLAYBACK_POSITION_UNKNOWN : position, state == 2 ? 1f : 0f, positionAt);
        if (liked >= 0) b.addCustomAction("like", app.getString(liked == 1 ? R.string.unlike : R.string.like), likeIcon());
        b.addCustomAction("repeat", app.getString(R.string.repeat), repeatIcon());
        b.addCustomAction("shuffle", app.getString(R.string.shuffle), shuffleIcon());
        session.setPlaybackState(b.build());
    }

    private static void publishMetadata() {
        MediaMetadata.Builder b = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, album);
        if (length > 0) b.putLong(MediaMetadata.METADATA_KEY_DURATION, length);
        if (cover != null) b.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, cover);
        session.setMetadata(b.build());
    }

    private static void loadCover(final String url) {
        new Thread(() -> {
            Bitmap bmp = null;
            try {
                if (url.startsWith("http")) {
                    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(10000);
                    c.setReadTimeout(10000);
                    try (InputStream in = c.getInputStream()) { bmp = BitmapFactory.decodeStream(in); }
                } else {
                    bmp = BitmapFactory.decodeFile(url.startsWith("file://") ? Uri_decode(url.substring(7)) : url);
                }
            } catch (Exception e) {
                // No picture, then.
            }
            synchronized (MediaService.class) {
                if (!url.equals(coverUrl)) return;
                cover = bmp;
                smallCover = bmp == null ? null : Bitmap.createScaledBitmap(bmp, 192, 192 * bmp.getHeight() / Math.max(1, bmp.getWidth()), true);
                publishMetadata();
                refresh();
            }
        }, "cover").start();
    }

    private static String Uri_decode(String s) {
        return android.net.Uri.decode(s);
    }

    /** Starts the service on first play; afterwards just redraws the notification. */
    private static void refresh() {
        if (app == null) return;
        PlayerWidget.update(app);
        if (dismissed || state == 0 && !running) return;
        if (!running) {
            if (state != 2) return;
            try {
                app.startForegroundService(new Intent(app, MediaService.class));
                running = true;
            } catch (IllegalStateException e) {
                // Not allowed from the background just now (Android 12 on): the music plays
                // without its notification, tried again as the song or its state changes.
                android.util.Log.w("ytm-rs", "couldn't start the playback service", e);
            }
            return;
        }
        app.getSystemService(NotificationManager.class).notify(NOTIFICATION, build(app));
    }

    private static PendingIntent action(Context c, int code) {
        Intent i = new Intent(c, MediaService.class).setAction(ACTION).putExtra("code", code);
        return PendingIntent.getService(c, 10 + code, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    static Notification build(Context c) {
        boolean playing = state == 2;
        Notification.Builder b = new Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title.isEmpty() ? "Encore" : title)
                .setContentText(artist)
                .setLargeIcon(cover)
                .setOngoing(playing)
                .setShowWhen(false)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(session.getController().getSessionActivity())
                .setDeleteIntent(action(c, STOP))
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_media_previous, c.getString(R.string.previous), action(c, PREVIOUS)).build())
                .addAction(new Notification.Action.Builder(playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                        c.getString(playing ? R.string.pause : R.string.play), action(c, TOGGLE)).build())
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_media_next, c.getString(R.string.next), action(c, NEXT)).build())
                .setStyle(new Notification.MediaStyle().setMediaSession(session.getSessionToken()).setShowActionsInCompactView(0, 1, 2));
        return b.build();
    }

    /** The notification swiped away: the music stops, and it stays gone until the next play. */
    private void dismiss(int startId) {
        synchronized (MediaService.class) {
            dismissed = true;
            running = false;
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        app.getSystemService(NotificationManager.class).cancel(NOTIFICATION);
        stopSelf(startId); // not a play that has come since
        nativeMediaEvent(STOP, 0);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Before the notification below, which would bring it straight back.
        if (intent != null && ACTION.equals(intent.getAction()) && intent.getIntExtra("code", -1) == STOP) {
            dismiss(startId);
            return START_NOT_STICKY;
        }
        Notification n = build(this);
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIFICATION, n);
        }
        if (intent != null && ACTION.equals(intent.getAction())) {
            press(intent.getIntExtra("code", -1));
        }
        return START_NOT_STICKY;
    }

    /** Swiping the app away from recent apps stops the music with it. */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        nativeMediaEvent(STOP, 0);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        running = false;
    }

    @Override
    public void onDestroy() {
        running = false;
        if (wake != null) wake.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
