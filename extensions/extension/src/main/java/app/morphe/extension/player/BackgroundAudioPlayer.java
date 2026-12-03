package app.morphe.extension.player;

import android.app.Activity;
import android.app.PictureInPictureParams;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Rational;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

import app.morphe.extension.KizuRuntime;
import app.morphe.extension.Utils;
import app.morphe.extension.ads.BlockAdsPatch;
import app.morphe.extension.multistream.AdBypassOverlayPlayer;
import app.morphe.extension.multistream.MultiStreamApi;
import app.morphe.extension.multistream.MultiStreamManager;
import app.morphe.extension.settings.SettingsUi;
import app.morphe.extension.settings.TwitchUi;

/**
 * True PiP-free Background Audio-Only playback mode:
 * <ol>
 *   <li>Completely stops & mutes Twitch's native video player (zero video decode, zero PiP trigger).</li>
 *   <li>Blocks {@code Activity.enterPictureInPictureMode} and {@code setAutoEnterEnabled(true)} so
 *       leaving the app never shrinks Twitch into a frozen PiP window.</li>
 *   <li>Plays the live stream's {@code audio_only} HLS playlist directly via a headless IVS player
 *       (with {@link android.media.MediaPlayer} fallback) inside {@link BackgroundAudioService}.</li>
 * </ol>
 */
public final class BackgroundAudioPlayer {
    private static final String TAG = "KizuBgAudio";
    private static final String OVERLAY_TAG = "kizu_bg_audio_curtain";
    private static final long POLL_FAST_MS = 300L;
    private static final long POLL_SLOW_MS = 2500L;
    private static final int MAX_AUTO_RETRIES = 4;
    private static final long[] RETRY_BACKOFF_MS = {1200L, 2500L, 4500L, 7000L};

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<Runnable> STATE_LISTENERS = new CopyOnWriteArrayList<>();
    private static final ThreadLocal<Boolean> IN_PIP_CALL = new ThreadLocal<>();

    private static volatile boolean active;
    private static volatile boolean paused;
    private static volatile boolean ducked;
    private static volatile String activeChannel;
    private static volatile int sessionGen;

    // Headless audio-only IVS player handles (no Surface attached).
    private static Object ivsPlayer;
    private static Method ivsLoadUri;
    private static Method ivsLoadString;
    private static Method ivsPlay;
    private static Method ivsPause;
    private static Method ivsRelease;
    private static Method ivsSetVolume;
    private static Method ivsGetState;
    private static boolean audioQualityLocked;
    private static boolean hasStartedPlaying;
    private static int retryCount;
    private static long loadStartedAtMs;

    // Fallback Android MediaPlayer.
    private static MediaPlayer fallbackPlayer;

    // Dark curtain view covering the stopped native video frame inside player_view_delegate.
    private static WeakReference<View> curtainViewRef = new WeakReference<>(null);
    private static WeakReference<TextView> curtainStatusRef = new WeakReference<>(null);
    private static WeakReference<TextView> curtainPauseBtnRef = new WeakReference<>(null);
    private static WeakReference<Activity> hostActivityRef = new WeakReference<>(null);
    private static WeakReference<Object> nativeSkaRef = new WeakReference<>(null);
    private static volatile PictureInPictureParams lastAutoEnterPipParams;
    private static volatile boolean hadDisabledPip;
    private static volatile boolean restorePipOnPlaying;

    private static final Runnable POLL_RUNNABLE = BackgroundAudioPlayer::pollIvsState;

    private BackgroundAudioPlayer() {}

    public static boolean isActive() {
        return active;
    }

    public static boolean isPaused() {
        return paused;
    }

    public static String getActiveChannel() {
        return activeChannel;
    }

    /**
     * Bytecode guard for {@code Lcs1;->a()V}: prevents Twitch's suppressed native players from
     * stealing AudioFocus away from {@link BackgroundAudioService} or Mode B Multi-View.
     */
    public static boolean shouldSuppressNativeAudioFocus() {
        return active || BlockAdsPatch.isNativePlaybackSuppressed();
    }

    /**
     * Bytecode guard for {@code TheatrePipController} and {@code Activity} PiP calls: suppresses
     * Android PiP entry while Audio-Only mode or dedicated Mode B Multi-View is open.
     */
    public static boolean shouldSuppressSystemPip() {
        return active || MultiStreamManager.isMultiViewActive();
    }

    public static void syncSystemPipForMultiView(Activity activity, boolean multiViewOpen) {
        if (activity == null) return;
        hostActivityRef = new WeakReference<>(activity);
        if (multiViewOpen) {
            disableAutoPipOnActivity(activity);
        } else if (!active && hadDisabledPip) {
            MAIN.postDelayed(() -> {
                if (!shouldSuppressSystemPip()
                        && "PLAYING".equals(io.github.bakwudo.uyu.extension.danmaku.DanmakuPatch.getLastPlayerStateName())) {
                    restoreAutoPipOnActivity();
                }
            }, 250L);
        }
    }

    public static void addStateListener(Runnable listener) {
        if (listener != null) STATE_LISTENERS.addIfAbsent(listener);
    }

    public static void removeStateListener(Runnable listener) {
        if (listener != null) STATE_LISTENERS.remove(listener);
    }

    // ---- Bytecode PiP Interceptors (called from PlayerMenuAndAudioPatch) ----

    public static boolean enterPictureInPictureMode(Activity activity, PictureInPictureParams params) {
        if (activity == null) return false;
        hostActivityRef = new WeakReference<>(activity);
        if (shouldSuppressSystemPip()) {
            Log.i(TAG, "Suppressed PiP entry (Audio-Only / Multi-View active)");
            disableAutoPipOnActivity(activity);
            return false;
        }
        if (Boolean.TRUE.equals(IN_PIP_CALL.get())) return false;
        PictureInPictureParams effective = PipControlsBridge.augmentEnterParams(activity, params);
        IN_PIP_CALL.set(Boolean.TRUE);
        boolean entered = false;
        try {
            entered = activity.enterPictureInPictureMode(effective);
            return entered;
        } finally {
            IN_PIP_CALL.remove();
            if (entered) {
                PipControlsBridge.onEnteredPip(activity);
            }
        }
    }

    @SuppressWarnings("deprecation")
    public static void enterPictureInPictureMode(Activity activity) {
        if (activity == null) return;
        hostActivityRef = new WeakReference<>(activity);
        if (shouldSuppressSystemPip()) {
            Log.i(TAG, "Suppressed legacy PiP entry (Audio-Only / Multi-View active)");
            disableAutoPipOnActivity(activity);
            return;
        }
        if (Boolean.TRUE.equals(IN_PIP_CALL.get())) return;
        IN_PIP_CALL.set(Boolean.TRUE);
        try {
            activity.enterPictureInPictureMode();
        } finally {
            IN_PIP_CALL.remove();
            PipControlsBridge.onEnteredPip(activity);
        }
    }

    public static void setPictureInPictureParams(Activity activity, PictureInPictureParams params) {
        if (activity == null) return;
        hostActivityRef = new WeakReference<>(activity);
        PipControlsBridge.rememberActivity(activity);
        boolean suppress = shouldSuppressSystemPip();
        if (!suppress && params != null && Build.VERSION.SDK_INT >= 31) {
            try {
                if (params.isAutoEnterEnabled()) {
                    lastAutoEnterPipParams = params;
                }
            } catch (Throwable ignored) {}
        }
        if (Boolean.TRUE.equals(IN_PIP_CALL.get())) return;
        IN_PIP_CALL.set(Boolean.TRUE);
        try {
            if (suppress && Build.VERSION.SDK_INT >= 31) {
                PictureInPictureParams disabled = new PictureInPictureParams.Builder()
                        .setAutoEnterEnabled(false)
                        .build();
                activity.setPictureInPictureParams(disabled);
            } else {
                activity.setPictureInPictureParams(params);
            }
        } catch (Throwable ignored) {
        } finally {
            IN_PIP_CALL.remove();
        }
    }

    /**
     * Applies PiP params directly from {@link PipControlsBridge} bypassing our suppression guard
     * only when PiP is genuinely allowed.
     */
    static void applyDirectPipParams(Activity activity, PictureInPictureParams params) {
        if (activity == null || params == null || shouldSuppressSystemPip()) return;
        if (Boolean.TRUE.equals(IN_PIP_CALL.get())) return;
        IN_PIP_CALL.set(Boolean.TRUE);
        try {
            activity.setPictureInPictureParams(params);
        } catch (Throwable ignored) {
        } finally {
            IN_PIP_CALL.remove();
        }
    }

    private static void disableAutoPipOnActivity(Activity activity) {
        if (activity == null || Build.VERSION.SDK_INT < 31) return;
        if (Boolean.TRUE.equals(IN_PIP_CALL.get())) return;
        IN_PIP_CALL.set(Boolean.TRUE);
        try {
            hadDisabledPip = true;
            activity.setPictureInPictureParams(new PictureInPictureParams.Builder()
                    .setAutoEnterEnabled(false)
                    .build());
        } catch (Throwable ignored) {
        } finally {
            IN_PIP_CALL.remove();
        }
    }

    public static void onActivityResumed(Activity activity) {
        if (activity == null) return;
        hostActivityRef = new WeakReference<>(activity);
        if (active) {
            disableAutoPipOnActivity(activity);
            ensureCurtainAttached(activity, null);
        } else if (MultiStreamManager.isMultiViewActive()) {
            disableAutoPipOnActivity(activity);
        } else if (hadDisabledPip) {
            MAIN.postDelayed(() -> {
                if (!shouldSuppressSystemPip()
                        && "PLAYING".equals(io.github.bakwudo.uyu.extension.danmaku.DanmakuPatch.getLastPlayerStateName())) {
                    restoreAutoPipOnActivity();
                }
            }, 300L);
        }
    }

    /** Re-attaches the Audio-Only curtain automatically when Twitch recreates Theatre on rotation. */
    public static void onTheatreViewCreated(View theatreRoot) {
        if (!active || theatreRoot == null) return;
        MAIN.post(() -> {
            if (!active) return;
            Activity act = Utils.findActivity(theatreRoot.getContext());
            if (act == null) act = hostActivityRef.get();
            ensureCurtainAttached(act, theatreRoot);
            BlockAdsPatch.enforceNativeSuppressionNow();
        });
    }

    private static void restoreAutoPipOnActivity() {
        if (shouldSuppressSystemPip() || Build.VERSION.SDK_INT < 31) return;
        Activity activity = hostActivityRef.get();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            activity = Utils.getCurrentActivity();
        }
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (Boolean.TRUE.equals(IN_PIP_CALL.get())) return;
        IN_PIP_CALL.set(Boolean.TRUE);
        try {
            PictureInPictureParams saved = lastAutoEnterPipParams;
            PictureInPictureParams toApply = saved != null
                    ? saved
                    : new PictureInPictureParams.Builder()
                            .setAspectRatio(new Rational(16, 9))
                            .setAutoEnterEnabled(true)
                            .build();
            activity.setPictureInPictureParams(toApply);
            hadDisabledPip = false;
        } catch (Throwable ignored) {
        } finally {
            IN_PIP_CALL.remove();
        }
    }

    // ---- Public Playback Lifecycle ----

    public static void toggle(View anchorView) {
        Activity activity = anchorView != null
                ? Utils.findActivity(anchorView.getContext())
                : Utils.getCurrentActivity();
        if (activity == null) activity = Utils.getCurrentActivity();
        if (active) {
            stop(true);
            if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                TwitchUi.showSnackbar(activity, "映像再生に戻しました", null, 2000L);
            }
            return;
        }
        start(activity, anchorView);
    }

    public static void start(Activity activity, View anchorView) {
        startInternal(activity, anchorView, false);
    }

    /**
     * Switches directly from an active Android PiP window into PiP-free Background Audio-Only
     * mode: starts the foreground audio service while the PiP window is still visible (satisfying
     * Android 12–16 FGS rules), then moves the Twitch task to the back so the PiP window closes
     * cleanly while the user remains on their current app / home screen.
     */
    public static void startFromPip(Activity pipActivity) {
        Activity act = pipActivity != null ? pipActivity : hostActivityRef.get();
        if (act == null) act = Utils.getCurrentActivity();
        if (startInternal(act, null, true) && act != null && !act.isFinishing() && !act.isDestroyed()) {
            try {
                act.moveTaskToBack(true);
            } catch (Throwable t) {
                Log.w(TAG, "moveTaskToBack failed after PiP->Audio transition: " + t.getMessage());
            }
        }
    }

    private static boolean startInternal(Activity activity, View anchorView, boolean fromPip) {
        String channel = BlockAdsPatch.getCurrentLiveChannelLogin();
        if (channel == null || channel.trim().isEmpty()) {
            channel = AdBypassOverlayPlayer.getActiveChannelLogin();
        }
        if (channel == null || channel.trim().isEmpty()) {
            if (fromPip) {
                Context ctx = activity != null ? activity.getApplicationContext() : Utils.getContext();
                if (ctx != null) {
                    Toast.makeText(ctx, "ライブ配信中のみ音声のみモードを利用できます", Toast.LENGTH_SHORT).show();
                }
            } else if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                TwitchUi.showSnackbar(activity, "ライブ配信中のみ音声バックグラウンド再生を利用できます", null, 2400L);
            }
            return false;
        }
        final String cleanChannel = channel.trim().toLowerCase(Locale.ROOT);
        Context baseCtx = activity != null ? activity : (anchorView != null ? anchorView.getContext() : Utils.getContext());
        if (baseCtx == null) return false;
        final Context appCtx = baseCtx.getApplicationContext();

        final int gen = ++sessionGen;
        // Close any active Multi-Stream Sub-PiP / Multi-View first so audio & UI never collide.
        try { MultiStreamManager.closeAllForAudioOnly(); } catch (Throwable ignored) {}

        active = true;
        paused = false;
        ducked = false;
        activeChannel = cleanChannel;
        retryCount = 0;
        hasStartedPlaying = false;
        hostActivityRef = new WeakReference<>(activity);

        // 1. Suppress native video player (owner-tagged) and disable auto-PiP so leaving the app never enters PiP.
        disableAutoPipOnActivity(activity);
        try { AdBypassOverlayPlayer.stopAll(); } catch (Throwable ignored) {}
        try { BlockAdsPatch.acquireNativeSuppression(BlockAdsPatch.SUPPRESS_AUDIO_ONLY); } catch (Throwable ignored) {}

        // 2. Show sleek dark audio-only curtain over the stopped native video frame.
        attachCurtain(activity, anchorView, cleanChannel);
        notifyStateListeners();

        // 3. Start Foreground Service (mediaPlayback) so Android 14-17 never freezes background audio.
        BackgroundAudioService.startOrUpdate(appCtx, cleanChannel);

        if (fromPip) {
            try {
                Toast.makeText(appCtx, "音声のみモードに切り替えました", Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {}
        } else if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
            TwitchUi.showSnackbar(activity, "音声のみモード（PiPなしバックグラウンド再生）に切り替えました", null, 2500L);
        }

        // 4. Resolve audio_only HLS playlist and start headless playback.
        loadAudioStream(appCtx, cleanChannel, gen);
        return true;
    }

    public static void togglePause() {
        if (!active) return;
        setPaused(!paused);
    }

    public static void setPaused(boolean shouldPause) {
        if (!active || paused == shouldPause) return;
        paused = shouldPause;
        MAIN.post(() -> {
            try {
                if (ivsPlayer != null) {
                    if (shouldPause) {
                        if (ivsPause != null) ivsPause.invoke(ivsPlayer);
                    } else {
                        if (ivsPlay != null) ivsPlay.invoke(ivsPlayer);
                        schedulePoll(POLL_FAST_MS);
                    }
                } else if (fallbackPlayer != null) {
                    if (shouldPause) {
                        if (fallbackPlayer.isPlaying()) fallbackPlayer.pause();
                    } else {
                        fallbackPlayer.start();
                    }
                }
            } catch (Throwable ignored) {}
            updateCurtainUi();
            BackgroundAudioService.refreshNotification(Utils.getContext());
            notifyStateListeners();
        });
    }

    static void setDucked(boolean shouldDuck) {
        ducked = shouldDuck;
        MAIN.post(BackgroundAudioPlayer::applyVolume);
    }

    /** Called by BlockAdsPatch when the user switches to a different channel or VOD. */
    public static void onNativeStreamChanged(String nextLiveChannel) {
        if (!active) return;
        if (nextLiveChannel == null || !nextLiveChannel.equalsIgnoreCase(activeChannel)) {
            stop(false);
        }
    }

    public static void registerNativeSka(Object skaWrapper) {
        if (skaWrapper != null) {
            nativeSkaRef = new WeakReference<>(skaWrapper);
        }
    }

    /** Called directly from verified {@code Lska;->p(PLAYING)} when native video resumes. */
    public static void onNativeSkaPlaying() {
        if (active) return;
        if (restorePipOnPlaying || hadDisabledPip) {
            restorePipOnPlaying = false;
            MAIN.post(BackgroundAudioPlayer::restoreAutoPipOnActivity);
        }
    }

    /** Called from Notification "停止" or MediaSession onStop. */
    public static void stopFromExternalControl() {
        boolean resumeVideo = Utils.isAppInForeground() && !MultiStreamManager.isMultiViewActive();
        stop(resumeVideo);
    }

    public static void stop(boolean resumeNative) {
        // Clear state & suppression bit synchronously BEFORE posting UI/player work so in-flight
        // channel switches (onNativeStreamChanged) never see stale suppression.
        boolean wasActive = active || ivsPlayer != null || fallbackPlayer != null;
        sessionGen++;
        active = false;
        paused = false;
        ducked = false;
        activeChannel = null;
        BlockAdsPatch.clearSuppressionBitImmediate(BlockAdsPatch.SUPPRESS_AUDIO_ONLY);

        if (!wasActive) {
            if (resumeNative) {
                try { BlockAdsPatch.releaseNativeSuppression(BlockAdsPatch.SUPPRESS_AUDIO_ONLY, true); } catch (Throwable ignored) {}
            }
            return;
        }

        Runnable finishStop = () -> {
            releaseAudioPlayers();
            removeCurtain();
            // Synchronously release AudioFocus & foreground service BEFORE resuming native player!
            BackgroundAudioService.stopNow(Utils.getContext());
            if (resumeNative) {
                restorePipOnPlaying = true;
                try { BlockAdsPatch.releaseNativeSuppression(BlockAdsPatch.SUPPRESS_AUDIO_ONLY, true); } catch (Throwable ignored) {}
                restoreAutoPipOnActivity();
                MAIN.postDelayed(BackgroundAudioPlayer::restoreAutoPipOnActivity, 400L);
            } else {
                try { BlockAdsPatch.releaseNativeSuppression(BlockAdsPatch.SUPPRESS_AUDIO_ONLY, false); } catch (Throwable ignored) {}
            }
            notifyStateListeners();
        };

        if (Looper.myLooper() == Looper.getMainLooper()) {
            finishStop.run();
        } else {
            MAIN.post(finishStop);
        }
    }

    // ---- Internal Headless Audio Engine ----

    private static void loadAudioStream(Context appCtx, String channelLogin, int gen) {
        KizuRuntime.ioExecutor().execute(() -> {
            Uri audioUri = null;
            try {
                audioUri = MultiStreamApi.fetchAudioOnlyPlaylistUri(appCtx, channelLogin);
            } catch (Throwable t) {
                Log.w(TAG, "fetchAudioOnlyPlaylistUri failed: " + t.getMessage());
            }
            final Uri resolved = audioUri;
            MAIN.post(() -> {
                if (!active || gen != sessionGen) return;
                if (resolved == null) {
                    updateCurtainStatus("音声ストリームを取得できませんでした");
                    return;
                }
                startHeadlessPlayback(appCtx, resolved, gen);
            });
        });
    }

    private static void startHeadlessPlayback(Context appCtx, Uri playUri, int gen) {
        releaseAudioPlayers();
        if (!active || gen != sessionGen) return;

        audioQualityLocked = false;
        hasStartedPlaying = false;
        loadStartedAtMs = SystemClock.uptimeMillis();
        updateCurtainStatus("音声に接続中...");

        if (initHeadlessIvs(appCtx)) {
            try {
                applyVolume();
                if (ivsLoadUri != null) {
                    ivsLoadUri.invoke(ivsPlayer, playUri);
                } else if (ivsLoadString != null) {
                    ivsLoadString.invoke(ivsPlayer, playUri.toString());
                }
                if (!paused && ivsPlay != null) {
                    ivsPlay.invoke(ivsPlayer);
                }
                schedulePoll(POLL_FAST_MS);
                return;
            } catch (Throwable t) {
                Log.w(TAG, "Headless IVS start failed, falling back to Android MediaPlayer: " + t.getMessage());
                releaseAudioPlayers();
            }
        }

        startAndroidMediaPlayer(appCtx, playUri, gen);
    }

    private static boolean initHeadlessIvs(Context appCtx) {
        try {
            Object created = null;
            try {
                Class<?> factory = Class.forName("com.amazonaws.ivs.player.Player$Factory");
                Method create = factory.getMethod("create", Context.class);
                created = create.invoke(null, appCtx);
            } catch (Throwable ignored) {}
            if (created == null) {
                try {
                    Class<?> mpCls = Class.forName("com.amazonaws.ivs.player.MediaPlayer");
                    Constructor<?> ctor = mpCls.getConstructor(Context.class);
                    created = ctor.newInstance(appCtx);
                } catch (Throwable ignored) {}
            }
            if (created == null) return false;

            Class<?> cls = created.getClass();
            ivsLoadUri = findMethod(cls, "load", Uri.class);
            ivsLoadString = findMethod(cls, "load", String.class);
            ivsPlay = findMethod(cls, "play");
            ivsPause = findMethod(cls, "pause");
            ivsRelease = findMethod(cls, "release");
            ivsSetVolume = findMethod(cls, "setVolume", float.class);
            ivsGetState = findMethod(cls, "getState");
            if ((ivsLoadUri == null && ivsLoadString == null) || ivsPlay == null) {
                try { if (ivsRelease != null) ivsRelease.invoke(created); } catch (Throwable ignored) {}
                return false;
            }
            Method rebufferToLive = findMethod(cls, "setRebufferToLive", boolean.class);
            if (rebufferToLive != null) {
                try { rebufferToLive.invoke(created, Boolean.TRUE); } catch (Throwable ignored) {}
            }
            ivsPlayer = created;
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "initHeadlessIvs failed: " + t.getMessage());
            return false;
        }
    }

    private static void startAndroidMediaPlayer(Context appCtx, Uri uri, int gen) {
        try {
            MediaPlayer mp = new MediaPlayer();
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build());
            mp.setDataSource(appCtx, uri);
            mp.setOnPreparedListener(player -> {
                if (!active || gen != sessionGen) {
                    try { player.release(); } catch (Throwable ignored) {}
                    return;
                }
                hasStartedPlaying = true;
                applyVolume();
                if (!paused) player.start();
                updateCurtainUi();
                BackgroundAudioService.refreshNotification(appCtx);
            });
            mp.setOnErrorListener((player, what, extra) -> {
                if (!active || gen != sessionGen) return true;
                maybeRetryStream(appCtx, gen);
                return true;
            });
            mp.prepareAsync();
            fallbackPlayer = mp;
        } catch (Throwable t) {
            Log.w(TAG, "Android MediaPlayer audio-only failed: " + t.getMessage());
            updateCurtainStatus("音声再生エラー");
        }
    }

    private static void pollIvsState() {
        if (!active || ivsPlayer == null || paused) return;
        try {
            Object stObj = ivsGetState == null ? null : ivsGetState.invoke(ivsPlayer);
            String state = stObj == null ? "" : stObj.toString().toUpperCase(Locale.ROOT);
            if ("READY".equals(state)) {
                if (!audioQualityLocked) {
                    String applied = NetworkQualityManager.applyQualityToIvsPlayer(ivsPlayer, "audio_only", 0);
                    if (applied != null) audioQualityLocked = true;
                }
                applyVolume();
                if (!paused && ivsPlay != null) ivsPlay.invoke(ivsPlayer);
                schedulePoll(POLL_FAST_MS);
            } else if ("PLAYING".equals(state)) {
                hasStartedPlaying = true;
                retryCount = 0;
                if (!audioQualityLocked) {
                    String applied = NetworkQualityManager.applyQualityToIvsPlayer(ivsPlayer, "audio_only", 0);
                    if (applied != null) audioQualityLocked = true;
                }
                applyVolume();
                updateCurtainUi();
                schedulePoll(POLL_SLOW_MS);
            } else if ("BUFFERING".equals(state)) {
                if (!hasStartedPlaying && SystemClock.uptimeMillis() - loadStartedAtMs > 15_000L) {
                    Context ctx = Utils.getContext();
                    if (ctx != null) maybeRetryStream(ctx.getApplicationContext(), sessionGen);
                    return;
                }
                schedulePoll(POLL_FAST_MS);
            } else if ("ENDED".equals(state)) {
                Context ctx = Utils.getContext();
                if (ctx != null && retryCount < MAX_AUTO_RETRIES) {
                    maybeRetryStream(ctx.getApplicationContext(), sessionGen);
                } else {
                    updateCurtainStatus("配信が終了したか切断されました（タップで再接続）");
                }
            } else {
                if (!hasStartedPlaying && SystemClock.uptimeMillis() - loadStartedAtMs > 15_000L) {
                    Context ctx = Utils.getContext();
                    if (ctx != null) maybeRetryStream(ctx.getApplicationContext(), sessionGen);
                    return;
                }
                schedulePoll(POLL_FAST_MS);
            }
        } catch (Throwable ignored) {
            schedulePoll(POLL_SLOW_MS);
        }
    }

    private static void maybeRetryStream(Context appCtx, int gen) {
        if (!active || gen != sessionGen || activeChannel == null) return;
        if (retryCount >= MAX_AUTO_RETRIES) {
            updateCurtainStatus("接続が不安定です（タップで再接続）");
            return;
        }
        long delay = RETRY_BACKOFF_MS[Math.min(retryCount, RETRY_BACKOFF_MS.length - 1)];
        retryCount++;
        String ch = activeChannel;
        updateCurtainStatus("再接続中... (" + retryCount + "/" + MAX_AUTO_RETRIES + ")");
        MAIN.postDelayed(() -> {
            if (active && gen == sessionGen) {
                loadAudioStream(appCtx, ch, gen);
            }
        }, delay);
    }

    private static void schedulePoll(long delayMs) {
        MAIN.removeCallbacks(POLL_RUNNABLE);
        if (active && !paused && ivsPlayer != null) {
            MAIN.postDelayed(POLL_RUNNABLE, delayMs);
        }
    }

    private static void applyVolume() {
        float vol = ducked ? 0.25f : 1.0f;
        try {
            if (ivsPlayer != null && ivsSetVolume != null) {
                ivsSetVolume.invoke(ivsPlayer, vol);
            }
        } catch (Throwable ignored) {}
        try {
            if (fallbackPlayer != null) {
                fallbackPlayer.setVolume(vol, vol);
            }
        } catch (Throwable ignored) {}
    }

    private static void releaseAudioPlayers() {
        MAIN.removeCallbacks(POLL_RUNNABLE);
        Object p = ivsPlayer;
        Method rel = ivsRelease;
        ivsPlayer = null;
        ivsLoadUri = null;
        ivsLoadString = null;
        ivsPlay = null;
        ivsPause = null;
        ivsRelease = null;
        ivsSetVolume = null;
        ivsGetState = null;
        if (p != null && rel != null) {
            try { rel.invoke(p); } catch (Throwable ignored) {}
        }
        MediaPlayer mp = fallbackPlayer;
        fallbackPlayer = null;
        if (mp != null) {
            try { mp.stop(); } catch (Throwable ignored) {}
            try { mp.release(); } catch (Throwable ignored) {}
        }
    }

    // ---- Sleek Dark Audio-Only Curtain Over Stopped Player ----

    private static void ensureCurtainAttached(Activity activity, View anchorView) {
        if (!active || activeChannel == null) return;
        ViewGroup host = findPlayerHost(activity, anchorView);
        if (host == null) return;
        View existing = curtainViewRef.get();
        if (existing != null && existing.getParent() == host && existing.isAttachedToWindow()) {
            updateCurtainUi();
            return;
        }
        attachCurtain(activity, anchorView, activeChannel);
        updateCurtainUi();
    }

    private static void attachCurtain(Activity activity, View anchorView, String channelLogin) {
        removeCurtain();
        ViewGroup host = findPlayerHost(activity, anchorView);
        if (host == null) return;
        Context ctx = host.getContext();

        // Remove any stale curtain left in this host container.
        View stale = host.findViewWithTag(OVERLAY_TAG);
        if (stale != null) {
            try { host.removeView(stale); } catch (Throwable ignored) {}
        }

        // Non-clickable backdrop inserted right above playback_view_container so tapping outside
        // the center card still toggles Twitch's native player_overlay_container controls!
        FrameLayout curtain = new FrameLayout(ctx);
        curtain.setTag(OVERLAY_TAG);
        curtain.setBackgroundColor(0xFF0E0E10);
        curtain.setClickable(false);
        curtain.setFocusable(false);

        LinearLayout content = new LinearLayout(ctx);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER);
        int padH = TwitchUi.dp(ctx, 20f);
        int padV = TwitchUi.dp(ctx, 14f);
        content.setPadding(padH, padV, padH, padV);
        content.setBackground(TwitchUi.roundedRect(
                0xE618181B, TwitchUi.dp(ctx, 14f), Math.max(1, TwitchUi.dp(ctx, 1f)), 0x44A970FF));
        content.setClickable(true);
        content.setFocusable(false);

        int iconSize = TwitchUi.dp(ctx, 40f);
        ImageView icon = new ImageView(ctx);
        icon.setImageDrawable(new CurtainHeadphonesDrawable(iconSize, 0xFFA970FF));
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(iconSize, iconSize);
        iconLp.bottomMargin = TwitchUi.dp(ctx, 6f);
        content.addView(icon, iconLp);

        TextView title = new TextView(ctx);
        title.setText(channelLogin + " • 音声のみ");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        content.addView(title);

        TextView status = new TextView(ctx);
        status.setText("バックグラウンド再生中（PiPなし）");
        status.setTextColor(0xFFB3B3BC);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        status.setGravity(Gravity.CENTER);
        status.setOnClickListener(v -> {
            if (!active || activeChannel == null) return;
            Context c = Utils.getContext();
            if (c != null) {
                retryCount = 0;
                updateCurtainStatus("再接続中...");
                loadAudioStream(c.getApplicationContext(), activeChannel, sessionGen);
            }
        });
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = TwitchUi.dp(ctx, 4f);
        stLp.bottomMargin = TwitchUi.dp(ctx, 12f);
        content.addView(status, stLp);

        LinearLayout buttons = new LinearLayout(ctx);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.CENTER);

        TextView pauseBtn = TwitchUi.createSecondaryButton(ctx, "一時停止");
        pauseBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        pauseBtn.setPadding(TwitchUi.dp(ctx, 14f), TwitchUi.dp(ctx, 8f), TwitchUi.dp(ctx, 14f), TwitchUi.dp(ctx, 8f));
        pauseBtn.setOnClickListener(v -> togglePause());
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pLp.rightMargin = TwitchUi.dp(ctx, 10f);
        buttons.addView(pauseBtn, pLp);

        TextView returnBtn = TwitchUi.createPrimaryButton(ctx, "映像に戻す");
        returnBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        returnBtn.setPadding(TwitchUi.dp(ctx, 16f), TwitchUi.dp(ctx, 8f), TwitchUi.dp(ctx, 16f), TwitchUi.dp(ctx, 8f));
        returnBtn.setOnClickListener(v -> {
            stop(true);
            Activity a = hostActivityRef.get();
            if (a != null && !a.isFinishing() && !a.isDestroyed()) {
                TwitchUi.showSnackbar(a, "映像再生に戻しました", null, 2000L);
            }
        });
        buttons.addView(returnBtn);

        content.addView(buttons);
        curtain.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        int insertIndex = resolveCurtainInsertIndex(host);
        host.addView(curtain, insertIndex, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        curtainViewRef = new WeakReference<>(curtain);
        curtainStatusRef = new WeakReference<>(status);
        curtainPauseBtnRef = new WeakReference<>(pauseBtn);
    }

    private static int resolveCurtainInsertIndex(ViewGroup host) {
        int videoId = Utils.getResourceId(host.getContext(), "playback_view_container", "id");
        if (videoId != 0) {
            for (int i = 0, n = host.getChildCount(); i < n; i++) {
                if (host.getChildAt(i).getId() == videoId) {
                    return i + 1;
                }
            }
        }
        int overlayId = Utils.getResourceId(host.getContext(), "player_overlay_container", "id");
        if (overlayId != 0) {
            for (int i = 0, n = host.getChildCount(); i < n; i++) {
                if (host.getChildAt(i).getId() == overlayId) {
                    return i;
                }
            }
        }
        return host.getChildCount();
    }

    private static void updateCurtainUi() {
        TextView st = curtainStatusRef.get();
        if (st != null) {
            st.setText(paused
                    ? "一時停止中（PiPなし）"
                    : (hasStartedPlaying ? "バックグラウンド再生中（PiPなし）" : "音声に接続中..."));
        }
        TextView pb = curtainPauseBtnRef.get();
        if (pb != null) {
            pb.setText(paused ? "再開" : "一時停止");
        }
    }

    private static void updateCurtainStatus(String message) {
        TextView st = curtainStatusRef.get();
        if (st != null && message != null) {
            st.setText(message);
        }
    }

    private static void removeCurtain() {
        View v = curtainViewRef.get();
        curtainViewRef = new WeakReference<>(null);
        curtainStatusRef = new WeakReference<>(null);
        curtainPauseBtnRef = new WeakReference<>(null);
        if (v != null && v.getParent() instanceof ViewGroup parent) {
            try { parent.removeView(v); } catch (Throwable ignored) {}
        }
    }

    private static ViewGroup findPlayerHost(Activity activity, View anchorView) {
        View root = anchorView != null ? anchorView.getRootView() : null;
        if (root == null && activity != null && activity.getWindow() != null) {
            root = activity.getWindow().getDecorView();
        }
        if (root == null) return null;
        Context ctx = root.getContext();
        int playerId = Utils.getResourceId(ctx, "player_view_delegate", "id");
        if (playerId != 0) {
            View pv = root.findViewById(playerId);
            if (pv instanceof ViewGroup vg) return vg;
        }
        int overlayId = Utils.getResourceId(ctx, "player_overlay_container", "id");
        if (overlayId != 0) {
            View ov = root.findViewById(overlayId);
            if (ov instanceof ViewGroup vg) return vg;
        }
        return null;
    }

    private static void notifyStateListeners() {
        MAIN.post(() -> {
            for (Runnable r : STATE_LISTENERS) {
                try { r.run(); } catch (Throwable ignored) {}
            }
        });
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        try {
            Method m = cls.getMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final class CurtainHeadphonesDrawable extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arcRect = new RectF();
        private final RectF cupRect = new RectF();
        private final int size;

        CurtainHeadphonesDrawable(int size, int color) {
            this.size = size;
            paint.setColor(color);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            float s = Math.min(b.width(), b.height());
            if (s <= 0f) return;
            float cx = b.exactCenterX();
            float cy = b.exactCenterY();
            float stroke = Math.max(2f, s * 0.085f);
            float bandRadius = s * 0.34f;
            float bandCenterY = cy + s * 0.04f;
            arcRect.set(cx - bandRadius, bandCenterY - bandRadius, cx + bandRadius, bandCenterY + bandRadius);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(stroke);
            canvas.drawArc(arcRect, 180f, 180f, false, paint);

            float cupW = s * 0.17f;
            float cupH = s * 0.30f;
            float cupTop = bandCenterY - s * 0.02f;
            float cupRadius = s * 0.07f;
            paint.setStyle(Paint.Style.FILL_AND_STROKE);
            paint.setStrokeWidth(stroke * 0.8f);
            cupRect.set(cx - bandRadius - cupW * 0.15f, cupTop, cx - bandRadius + cupW * 0.85f, cupTop + cupH);
            canvas.drawRoundRect(cupRect, cupRadius, cupRadius, paint);
            cupRect.set(cx + bandRadius - cupW * 0.85f, cupTop, cx + bandRadius + cupW * 0.15f, cupTop + cupH);
            canvas.drawRoundRect(cupRect, cupRadius, cupRadius, paint);
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); invalidateSelf(); }
        @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); invalidateSelf(); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        @Override public int getIntrinsicWidth() { return size; }
        @Override public int getIntrinsicHeight() { return size; }
    }
}
