package com.spotifyhifi.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.Map;

/**
 * Foreground media-playback service.
 *
 * Why this exists: the WebView/YouTube-iframe engine pauses as soon as the
 * app is backgrounded or the screen turns off. Real background playback on
 * Android requires a foreground service (type mediaPlayback) owning a
 * MediaPlayer + MediaSession, with a notification, audio focus and a
 * partial wake lock while playing.
 *
 * Queue logic stays in JS (app.js). This service asks JS for next/prev via
 * {@link CommandListener} (AndroidBridge forwards it with
 * evaluateJavascript). When the service is already running, the bridge
 * calls the static instance directly instead of startForegroundService(),
 * which Android 12+ forbids from the background.
 */
public class PlaybackService extends Service {
    private static final String TAG = "RefractPlayback";
    private static final String CHANNEL_ID = "refract_playback";
    private static final int NOTIFICATION_ID = 1001;

    public static final String ACTION_PLAY = "com.spotifyhifi.app.action.PLAY";
    public static final String ACTION_TOGGLE = "com.spotifyhifi.app.action.TOGGLE";
    public static final String ACTION_NEXT = "com.spotifyhifi.app.action.NEXT";
    public static final String ACTION_PREV = "com.spotifyhifi.app.action.PREV";
    public static final String ACTION_STOP = "com.spotifyhifi.app.action.STOP";

    public static final String EXTRA_URL = "url";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_ARTIST = "artist";
    public static final String EXTRA_ARTWORK = "artwork";

    /** Commands forwarded to JS: "next", "prev", "error", "state". */
    public interface CommandListener {
        void onCommand(String command);
    }

    private static volatile PlaybackService instance;
    private static volatile CommandListener commandListener;

    public static PlaybackService getInstance() {
        return instance;
    }

    public static boolean isRunning() {
        return instance != null;
    }

    public static void setCommandListener(CommandListener listener) {
        commandListener = listener;
    }

    private MediaPlayer player;
    private MediaSession session;
    private AudioManager audioManager;
    private PowerManager.WakeLock wakeLock;
    private NotificationManager notificationManager;

    private String currentUrl = "";
    private String currentTitle = "Refract";
    private String currentArtist = "";
    private String currentArtwork = "";
    private Bitmap artworkBitmap;
    private boolean prepared = false;
    private boolean playWhenReady = false;
    private boolean resumeAfterFocusGain = false;
    private float volume = 1.0f;
    private int trackToken = 0;

    private final AudioManager.OnAudioFocusChangeListener focusListener =
            new AudioManager.OnAudioFocusChangeListener() {
                @Override
                public void onAudioFocusChange(int focusChange) {
                    if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
                        resumeAfterFocusGain = false;
                        pauseInternal();
                    } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                        resumeAfterFocusGain = isPlaying();
                        pauseInternal();
                    } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                        if (player != null) {
                            try { player.setVolume(0.2f, 0.2f); } catch (Exception ignored) {}
                        }
                    } else if (focusChange == AudioManager.AUDIOFOCUS_GAIN) {
                        if (player != null) {
                            try { player.setVolume(volume, volume); } catch (Exception ignored) {}
                        }
                        if (resumeAfterFocusGain) {
                            resumeAfterFocusGain = false;
                            resumeInternal();
                        }
                    }
                }
            };

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        createChannel();

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Refract:playback");
            wakeLock.setReferenceCounted(false);
        }

        session = new MediaSession(this, "RefractSession");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { resumeInternal(); }
            @Override public void onPause() { pauseInternal(); }
            @Override public void onSkipToNext() { sendCommand("next"); }
            @Override public void onSkipToPrevious() { sendCommand("prev"); }
            @Override public void onSeekTo(long pos) { seekToInternal((int) pos); }
            @Override public void onStop() { stopPlayback(); }
        });
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setActive(true);

        // Must call startForeground() promptly after startForegroundService().
        startForegroundWithType(buildNotification());
        updatePlaybackState();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            String action = intent.getAction();
            if (ACTION_PLAY.equals(action)) {
                playTrack(intent.getStringExtra(EXTRA_URL),
                        intent.getStringExtra(EXTRA_TITLE),
                        intent.getStringExtra(EXTRA_ARTIST),
                        intent.getStringExtra(EXTRA_ARTWORK));
            } else if (ACTION_TOGGLE.equals(action)) {
                toggleInternal();
            } else if (ACTION_NEXT.equals(action)) {
                sendCommand("next");
            } else if (ACTION_PREV.equals(action)) {
                sendCommand("prev");
            } else if (ACTION_STOP.equals(action)) {
                stopPlayback();
            }
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        releasePlayer();
        if (session != null) {
            session.setActive(false);
            session.release();
            session = null;
        }
        releaseWakeLock();
        if (audioManager != null) {
            audioManager.abandonAudioFocus(focusListener);
        }
        if (instance == this) instance = null;
        super.onDestroy();
    }

    // ------------------------------------------------------------------ API

    /** Called by AndroidBridge (directly when running, or via intent). */
    public synchronized void playTrack(String url, String title, String artist, String artwork) {
        if (url == null || url.isEmpty()) {
            Log.w(TAG, "playTrack with empty url");
            sendCommand("error");
            return;
        }
        currentUrl = url;
        currentTitle = (title == null || title.isEmpty()) ? "Refract" : title;
        currentArtist = artist == null ? "" : artist;
        currentArtwork = artwork == null ? "" : artwork;
        artworkBitmap = null;
        prepared = false;
        playWhenReady = true;
        final int token = ++trackToken;

        requestAudioFocus();
        acquireWakeLock();
        releasePlayer();

        player = new MediaPlayer();
        player.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build());
        player.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
        player.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override
            public void onPrepared(MediaPlayer mp) {
                if (token != trackToken) return;
                prepared = true;
                try { mp.setVolume(volume, volume); } catch (Exception ignored) {}
                if (playWhenReady) {
                    mp.start();
                    acquireWakeLock();
                }
                refreshNotificationAndState();
                sendCommand("state");
            }
        });
        player.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override
            public void onCompletion(MediaPlayer mp) {
                if (token != trackToken) return;
                Log.d(TAG, "Track completed, asking JS for next");
                sendCommand("next");
            }
        });
        player.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override
            public boolean onError(MediaPlayer mp, int what, int extra) {
                Log.w(TAG, "MediaPlayer error what=" + what + " extra=" + extra);
                if (token == trackToken) {
                    prepared = false;
                    refreshNotificationAndState();
                    sendCommand("error");
                }
                return true;
            }
        });

        try {
            if (Build.VERSION.SDK_INT >= 26) {
                Map<String, String> headers = new HashMap<>();
                headers.put("User-Agent",
                        "com.google.ios.youtube/19.45.4 (iPhone16,2; U; CPU iOS 18_1_0 like Mac OS X)");
                player.setDataSource(this, Uri.parse(url), headers);
            } else {
                player.setDataSource(url);
            }
            player.prepareAsync();
        } catch (Exception e) {
            Log.w(TAG, "setDataSource failed: " + e.getMessage());
            sendCommand("error");
            return;
        }

        updateMetadata();
        refreshNotificationAndState();
        fetchArtwork(token);
    }

    public synchronized void toggleInternal() {
        if (isPlaying()) pauseInternal(); else resumeInternal();
    }

    public synchronized void pauseInternal() {
        playWhenReady = false;
        if (player != null && prepared) {
            try {
                if (player.isPlaying()) player.pause();
            } catch (Exception ignored) {}
        }
        releaseWakeLock();
        refreshNotificationAndState();
        sendCommand("state");
    }

    public synchronized void resumeInternal() {
        if (player == null) {
            sendCommand("state");
            return;
        }
        requestAudioFocus();
        playWhenReady = true;
        if (prepared) {
            try {
                player.start();
                acquireWakeLock();
            } catch (Exception e) {
                Log.w(TAG, "resume failed: " + e.getMessage());
                sendCommand("error");
            }
        }
        refreshNotificationAndState();
        sendCommand("state");
    }

    public synchronized void seekToInternal(int positionMs) {
        if (player != null && prepared) {
            try { player.seekTo(Math.max(0, positionMs)); } catch (Exception ignored) {}
        }
        refreshNotificationAndState();
    }

    public synchronized void setVolumeInternal(float v) {
        volume = Math.max(0f, Math.min(1f, v));
        if (player != null) {
            try { player.setVolume(volume, volume); } catch (Exception ignored) {}
        }
    }

    public synchronized void stopPlayback() {
        playWhenReady = false;
        releasePlayer();
        releaseWakeLock();
        if (audioManager != null) audioManager.abandonAudioFocus(focusListener);
        stopForeground(true);
        stopSelf();
        sendCommand("state");
    }

    public synchronized boolean isPlaying() {
        try {
            return player != null && prepared && player.isPlaying();
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized int getPositionMs() {
        try {
            return (player != null && prepared) ? player.getCurrentPosition() : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    public synchronized int getDurationMs() {
        try {
            return (player != null && prepared) ? Math.max(0, player.getDuration()) : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    public String getCurrentTitle() {
        return currentTitle;
    }

    // -------------------------------------------------------------- internals

    private void sendCommand(String command) {
        CommandListener listener = commandListener;
        if (listener != null) {
            try {
                listener.onCommand(command);
            } catch (Exception e) {
                Log.w(TAG, "command listener failed: " + e.getMessage());
            }
        } else if ("next".equals(command)) {
            // Nobody to advance the queue (app process UI gone): stop cleanly
            // instead of holding a foreground service forever.
            stopPlayback();
        }
    }

    private void requestAudioFocus() {
        if (audioManager != null) {
            // Deprecated overload, but dependency-free and works on API 24-34.
            audioManager.requestAudioFocus(focusListener,
                    AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        }
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock != null && !wakeLock.isHeld()) {
                // Safety cap: re-acquired on each track/resume.
                wakeLock.acquire(4 * 60 * 60 * 1000L);
            }
        } catch (Exception ignored) {}
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {}
    }

    private void releasePlayer() {
        if (player != null) {
            try { player.stop(); } catch (Exception ignored) {}
            try { player.release(); } catch (Exception ignored) {}
            player = null;
        }
        prepared = false;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26 && notificationManager != null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Playback", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Music playback controls");
            channel.setShowBadge(false);
            notificationManager.createNotificationChannel(channel);
        }
    }

    private void startForegroundWithType(Notification notification) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private PendingIntent serviceIntent(String action, int requestCode) {
        Intent intent = new Intent(this, PlaybackService.class);
        intent.setAction(action);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getService(this, requestCode, intent, flags);
    }

    private Notification buildNotification() {
        boolean playing = isPlaying() || playWhenReady;
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) piFlags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, openIntent, piFlags);

        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= 26) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }
        builder.setContentTitle(currentTitle)
                .setContentText(currentArtist)
                .setSmallIcon(getApplicationInfo().icon)
                .setContentIntent(contentIntent)
                .setDeleteIntent(serviceIntent(ACTION_STOP, 4))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(playing)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_previous, "Previous",
                        serviceIntent(ACTION_PREV, 1)).build())
                .addAction(new Notification.Action.Builder(
                        playing ? android.R.drawable.ic_media_pause
                                : android.R.drawable.ic_media_play,
                        playing ? "Pause" : "Play",
                        serviceIntent(ACTION_TOGGLE, 2)).build())
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_next, "Next",
                        serviceIntent(ACTION_NEXT, 3)).build());
        if (artworkBitmap != null) {
            builder.setLargeIcon(artworkBitmap);
        }
        if (session != null) {
            builder.setStyle(new Notification.MediaStyle()
                    .setMediaSession(session.getSessionToken())
                    .setShowActionsInCompactView(0, 1, 2));
        }
        return builder.build();
    }

    private void refreshNotificationAndState() {
        Notification notification = buildNotification();
        // Re-assert foreground status so Android 14 keeps the mediaPlayback
        // type attached, and the notification reflects play/pause state.
        try {
            startForegroundWithType(notification);
        } catch (Exception e) {
            if (notificationManager != null) {
                notificationManager.notify(NOTIFICATION_ID, notification);
            }
        }
        updatePlaybackState();
    }

    private void updateMetadata() {
        if (session == null) return;
        MediaMetadata.Builder builder = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, currentTitle)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, currentArtist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, "Refract")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, getDurationMs());
        if (artworkBitmap != null) {
            builder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, artworkBitmap);
        }
        session.setMetadata(builder.build());
    }

    private void updatePlaybackState() {
        if (session == null) return;
        long actions = PlaybackState.ACTION_PLAY
                | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT
                | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | PlaybackState.ACTION_SEEK_TO
                | PlaybackState.ACTION_STOP;
        int state = isPlaying()
                ? PlaybackState.STATE_PLAYING
                : (playWhenReady ? PlaybackState.STATE_BUFFERING : PlaybackState.STATE_PAUSED);
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(actions)
                .setState(state, getPositionMs(), isPlaying() ? 1.0f : 0f)
                .build());
        updateMetadata();
    }

    private void fetchArtwork(final int token) {
        final String artwork = currentArtwork;
        if (artwork == null || artwork.isEmpty()) return;
        new Thread(new Runnable() {
            @Override
            public void run() {
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection) new URL(artwork).openConnection();
                    conn.setConnectTimeout(6000);
                    conn.setReadTimeout(6000);
                    InputStream in = conn.getInputStream();
                    Bitmap bitmap = BitmapFactory.decodeStream(in);
                    in.close();
                    if (bitmap != null && token == trackToken) {
                        artworkBitmap = bitmap;
                        refreshNotificationAndState();
                    }
                } catch (Exception e) {
                    Log.w(TAG, "artwork fetch failed: " + e.getMessage());
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
        }).start();
    }
}
