package app.morphe.extension.player;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import app.morphe.extension.Utils;

/**
 * Foreground {@code mediaPlayback} service that keeps Kizu's Audio-Only stream alive in the
 * background on Android 14-17 without Picture-in-Picture, providing MediaSession lock-screen
 * and notification playback controls.
 */
public final class BackgroundAudioService extends Service {
    private static final String TAG = "KizuBgAudioSvc";
    private static final String CHANNEL_ID = "kizu_background_audio";
    private static final int NOTIF_ID = 0x4B495A55;

    static final String ACTION_START = "app.morphe.extension.player.BG_AUDIO_START";
    static final String ACTION_TOGGLE_PAUSE = "app.morphe.extension.player.BG_AUDIO_TOGGLE_PAUSE";
    static final String ACTION_STOP = "app.morphe.extension.player.BG_AUDIO_STOP";
    static final String ACTION_REFRESH = "app.morphe.extension.player.BG_AUDIO_REFRESH";
    static final String EXTRA_CHANNEL = "channel";

    private static volatile BackgroundAudioService activeInstance;

    private MediaSession mediaSession;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean pausedByFocusLoss;
    private boolean foregroundStarted;

    private final AudioManager.OnAudioFocusChangeListener focusListener = focusChange -> {
        if (!BackgroundAudioPlayer.isActive()) return;
        switch (focusChange) {
            case AudioManager.AUDIOFOCUS_LOSS:
                // Pause cleanly when another media app starts playing so the Audio-Only curtain
                // and notification remain intact instead of abruptly destroying the session.
                pausedByFocusLoss = false;
                BackgroundAudioPlayer.setPaused(true);
                updateMediaSessionAndNotification();
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                if (!BackgroundAudioPlayer.isPaused()) {
                    pausedByFocusLoss = true;
                    BackgroundAudioPlayer.setPaused(true);
                    updateMediaSessionAndNotification();
                }
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                BackgroundAudioPlayer.setDucked(true);
                break;
            case AudioManager.AUDIOFOCUS_GAIN:
                BackgroundAudioPlayer.setDucked(false);
                if (pausedByFocusLoss) {
                    pausedByFocusLoss = false;
                    BackgroundAudioPlayer.setPaused(false);
                    updateMediaSessionAndNotification();
                }
                break;
            default:
                break;
        }
    };

    static void startOrUpdate(Context context, String channelLogin) {
        if (context == null) return;
        Context appCtx = context.getApplicationContext();
        Intent intent = new Intent(appCtx, BackgroundAudioService.class);
        intent.setAction(ACTION_START);
        intent.putExtra(EXTRA_CHANNEL, channelLogin == null ? "" : channelLogin);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                appCtx.startForegroundService(intent);
            } else {
                appCtx.startService(intent);
            }
        } catch (Throwable t) {
            Log.w(TAG, "startForegroundService failed, trying startService: " + t.getMessage());
            try {
                appCtx.startService(intent);
            } catch (Throwable ignored) {}
        }
    }

    static void refreshNotification(Context context) {
        if (context == null || !BackgroundAudioPlayer.isActive()) return;
        Context appCtx = context.getApplicationContext();
        Intent intent = new Intent(appCtx, BackgroundAudioService.class);
        intent.setAction(ACTION_REFRESH);
        try {
            appCtx.startService(intent);
        } catch (Throwable ignored) {}
    }

    /**
     * Synchronously abandons AudioFocus, releases MediaSession, and stops foreground notification
     * BEFORE Twitch's native player resumes, preventing async {@code onDestroy()} focus races.
     */
    static void stopNow(Context context) {
        BackgroundAudioService inst = activeInstance;
        activeInstance = null;
        if (inst != null) {
            try { inst.abandonAudioFocus(); } catch (Throwable ignored) {}
            try { inst.releaseMediaSession(); } catch (Throwable ignored) {}
            try { inst.stopSelfCleanly(); } catch (Throwable ignored) {}
        }
        stopService(context);
    }

    static void stopService(Context context) {
        if (context == null) return;
        try {
            Context appCtx = context.getApplicationContext();
            appCtx.stopService(new Intent(appCtx, BackgroundAudioService.class));
        } catch (Throwable ignored) {}
    }

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstance = this;
        ensureNotificationChannel();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        initMediaSession();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        activeInstance = this;
        String action = intent == null ? ACTION_START : intent.getAction();
        boolean launchedAsForeground = intent == null || ACTION_START.equals(action);
        if (ACTION_STOP.equals(action)) {
            if (launchedAsForeground && !foregroundStarted) {
                ensureMinimalForeground();
            }
            BackgroundAudioPlayer.stopFromExternalControl();
            stopSelfCleanly();
            return START_NOT_STICKY;
        }
        if (ACTION_TOGGLE_PAUSE.equals(action)) {
            if (BackgroundAudioPlayer.isActive()) {
                boolean wasPaused = BackgroundAudioPlayer.isPaused();
                BackgroundAudioPlayer.togglePause();
                if (wasPaused && !BackgroundAudioPlayer.isPaused()) {
                    requestAudioFocus();
                }
                updateMediaSessionAndNotification();
            } else {
                stopSelfCleanly();
            }
            return START_NOT_STICKY;
        }
        if (!BackgroundAudioPlayer.isActive()) {
            if (launchedAsForeground && !foregroundStarted) {
                ensureMinimalForeground();
            }
            abandonAudioFocus();
            stopSelfCleanly();
            return START_NOT_STICKY;
        }

        if (ACTION_START.equals(action) && !BackgroundAudioPlayer.isPaused()) {
            requestAudioFocus();
        }
        updateMediaSessionAndNotification();
        return START_NOT_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        BackgroundAudioPlayer.stop(false);
        stopSelfCleanly();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        if (activeInstance == this) {
            activeInstance = null;
        }
        abandonAudioFocus();
        releaseMediaSession();
        foregroundStarted = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void stopSelfCleanly() {
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {}
        foregroundStarted = false;
        stopSelf();
    }

    private void initMediaSession() {
        try {
            mediaSession = new MediaSession(this, "KizuBackgroundAudio");
            mediaSession.setCallback(new MediaSession.Callback() {
                @Override
                public void onPlay() {
                    if (requestAudioFocus()) {
                        BackgroundAudioPlayer.setPaused(false);
                    }
                    updateMediaSessionAndNotification();
                }

                @Override
                public void onPause() {
                    BackgroundAudioPlayer.setPaused(true);
                    updateMediaSessionAndNotification();
                }

                @Override
                public void onStop() {
                    BackgroundAudioPlayer.stopFromExternalControl();
                    stopSelfCleanly();
                }
            });
            mediaSession.setActive(true);
        } catch (Throwable t) {
            Log.w(TAG, "MediaSession init failed: " + t.getMessage());
        }
    }

    private void releaseMediaSession() {
        if (mediaSession != null) {
            try {
                mediaSession.setActive(false);
                mediaSession.release();
            } catch (Throwable ignored) {}
            mediaSession = null;
        }
    }

    private boolean requestAudioFocus() {
        if (audioManager == null) return true;
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                if (focusRequest == null) {
                    AudioAttributes attrs = new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build();
                    focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                            .setAudioAttributes(attrs)
                            .setAcceptsDelayedFocusGain(true)
                            .setOnAudioFocusChangeListener(focusListener)
                            .build();
                }
                int result = audioManager.requestAudioFocus(focusRequest);
                if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    pausedByFocusLoss = false;
                    return true;
                } else if (result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) {
                    pausedByFocusLoss = true;
                    BackgroundAudioPlayer.setPaused(true);
                    return false;
                } else {
                    pausedByFocusLoss = false;
                    Log.w(TAG, "AudioFocus request denied: result=" + result);
                    BackgroundAudioPlayer.setPaused(true);
                    return false;
                }
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void abandonAudioFocus() {
        if (audioManager == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 26 && focusRequest != null) {
                audioManager.abandonAudioFocusRequest(focusRequest);
            }
        } catch (Throwable ignored) {}
    }

    private void ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "バックグラウンド音声再生",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("PiPなしでTwitchの音声のみをバックグラウンド再生します");
            ch.setShowBadge(false);
            ch.setSound(null, null);
            ch.enableVibration(false);
            nm.createNotificationChannel(ch);
        } catch (Throwable ignored) {}
    }

    private void ensureMinimalForeground() {
        Notification notif = buildNotification("Twitch", true);
        startForegroundCompat(notif);
    }

    private void startForegroundCompat(Notification notif) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, notif);
            }
            foregroundStarted = true;
        } catch (Throwable t) {
            Log.w(TAG, "startForeground(mediaPlayback) failed, falling back: " + t.getMessage());
            try {
                startForeground(NOTIF_ID, notif);
                foregroundStarted = true;
            } catch (Throwable t2) {
                Log.w(TAG, "startForeground fallback failed: " + t2.getMessage());
            }
        }
    }

    private void updateMediaSessionAndNotification() {
        String channel = BackgroundAudioPlayer.getActiveChannel();
        if (channel == null || channel.isEmpty()) channel = "Twitch";
        boolean paused = BackgroundAudioPlayer.isPaused();

        if (mediaSession != null) {
            try {
                mediaSession.setMetadata(new MediaMetadata.Builder()
                        .putString(MediaMetadata.METADATA_KEY_TITLE, channel)
                        .putString(MediaMetadata.METADATA_KEY_ARTIST, "音声のみバックグラウンド再生")
                        .build());
                long actions = PlaybackState.ACTION_PLAY
                        | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_STOP;
                mediaSession.setPlaybackState(new PlaybackState.Builder()
                        .setActions(actions)
                        .setState(paused ? PlaybackState.STATE_PAUSED : PlaybackState.STATE_PLAYING,
                                PlaybackState.PLAYBACK_POSITION_UNKNOWN, paused ? 0f : 1f)
                        .build());
            } catch (Throwable ignored) {}
        }

        Notification notif = buildNotification(channel, paused);
        if (!foregroundStarted) {
            startForegroundCompat(notif);
        } else {
            try {
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.notify(NOTIF_ID, notif);
            } catch (Throwable ignored) {}
        }
    }

    @SuppressWarnings("deprecation")
    private Notification buildNotification(String channel, boolean paused) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);

        Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            b.setContentIntent(PendingIntent.getActivity(this, 1, launch, piFlags));
        }

        Intent toggleIntent = new Intent(this, BackgroundAudioService.class).setAction(ACTION_TOGGLE_PAUSE);
        PendingIntent togglePi = PendingIntent.getService(this, 2, toggleIntent, piFlags);

        Intent stopIntent = new Intent(this, BackgroundAudioService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 3, stopIntent, piFlags);

        int playPauseIcon = paused ? android.R.drawable.ic_media_play : android.R.drawable.ic_media_pause;
        String playPauseLabel = paused ? "再開" : "一時停止";

        b.setSmallIcon(resolveSmallIcon())
                .setContentTitle(channel)
                .setContentText(paused ? "一時停止中（音声のみ）" : "音声のみバックグラウンド再生中")
                .setOngoing(!paused)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(new Notification.Action.Builder(playPauseIcon, playPauseLabel, togglePi).build())
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "停止", stopPi).build());

        if (mediaSession != null) {
            b.setStyle(new Notification.MediaStyle()
                    .setMediaSession(mediaSession.getSessionToken())
                    .setShowActionsInCompactView(0, 1));
        }
        return b.build();
    }

    private int resolveSmallIcon() {
        String[] candidates = {"ic_notification", "ic_twitch_glitch", "ic_stat_notify"};
        for (String name : candidates) {
            int id = Utils.getResourceId(this, name, "drawable");
            if (id != 0) return id;
        }
        return android.R.drawable.ic_lock_silent_mode_off;
    }
}
