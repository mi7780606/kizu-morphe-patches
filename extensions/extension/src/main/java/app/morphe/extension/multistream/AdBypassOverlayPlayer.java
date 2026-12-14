package app.morphe.extension.multistream;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.Locale;

import app.morphe.extension.KizuRuntime;
import app.morphe.extension.Utils;
import app.morphe.extension.ads.BlockAdsPatch;
import app.morphe.extension.player.BackgroundAudioPlayer;
import app.morphe.extension.player.PipControlsBridge;
import app.morphe.extension.settings.Settings;
import app.morphe.extension.settings.TwitchUi;

/**
 * Full-player-fitted ad-bypass overlay player for normal (non-multi-mode) Twitch playback.
 *
 * <p>When a stitched ad starts on Twitch's native player, this controller attaches a lightweight
 * Amazon IVS {@link MultiStreamPlayer} directly inside {@code player_view_delegate} above
 * {@code AdBlockOverlay} and below {@code DanmakuView} and Twitch's player controls. It probes
 * clean backup {@code playerType} streams via {@link MultiStreamHlsProxy}, reveals video and
 * unmutes only once clean live video reaches {@code PLAYING}, falls back silently to
 * {@code AdBlockOverlay}'s dark screen if all backups also contain ads, and tears itself down
 * immediately when {@code LIVE_CONTENT} resumes.</p>
 */
public final class AdBypassOverlayPlayer {
    private static final String TAG = "KizuAdBypassPlayer";
    private static final String VIEW_TAG = "kizu_ad_bypass_player";
    private static final long[] RETRY_DELAYS_MS = {4000L, 8000L, 14000L, 22000L};

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static ActiveOverlay active;

    private AdBypassOverlayPlayer() {}

    /**
     * Starts (or keeps running) an ad-bypass overlay player for the current stitched ad break.
     * Must be called on the main thread.
     */
    public static void start(ViewGroup playerContainer, View adBlockView,
                             Object nativePlayer, String rawChannelLogin) {
        start(playerContainer, adBlockView, nativePlayer, rawChannelLogin,
                BlockAdsPatch.isPlayerMuted(nativePlayer));
    }

    public static void start(ViewGroup playerContainer, View adBlockView,
                             Object nativePlayer, String rawChannelLogin, boolean initiallyMuted) {
        if (playerContainer == null || rawChannelLogin == null) return;
        if (!Settings.BLOCK_ADS.get() || !Settings.ADS_BYPASS_OVERLAY_PLAYER.get()) return;
        if (MultiStreamManager.isMultiModeActive()
                || BackgroundAudioPlayer.isActive()
                || BlockAdsPatch.isNativePlaybackSuppressed()) {
            return;
        }

        String login = rawChannelLogin.trim().toLowerCase(Locale.ROOT);
        if (login.isEmpty()) return;

        // Already running for the same player & channel (e.g. ad 2/3 in the same pod): keep seamlessly.
        if (active != null && active.matches(playerContainer, nativePlayer, login)) {
            active.syncAdBlockView(adBlockView);
            return;
        }
        stopAll();

        Activity activity = Utils.findActivity(playerContainer.getContext());
        if (activity != null && (activity.isFinishing() || activity.isDestroyed())) return;

        ActiveOverlay next = new ActiveOverlay(
                playerContainer, adBlockView, nativePlayer, activity, login, initiallyMuted);
        active = next;
        next.attachAndStart();
    }

    /** Stops the overlay player associated with {@code nativePlayer} (if any). */
    public static void stop(Object nativePlayer) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(() -> stop(nativePlayer));
            return;
        }
        ActiveOverlay cur = active;
        if (cur == null) return;
        if (nativePlayer == null || cur.belongsToNativePlayer(nativePlayer)) {
            active = null;
            cur.release(false);
        }
    }

    /**
     * Stops the overlay player during a {@code dispatchDetachedFromWindow} pass without mutating
     * any detaching parent {@link ViewGroup}'s child array synchronously.
     */
    public static void stopFromDetach(Object nativePlayer) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(() -> stopFromDetach(nativePlayer));
            return;
        }
        ActiveOverlay cur = active;
        if (cur == null) return;
        if (nativePlayer == null || cur.belongsToNativePlayer(nativePlayer)) {
            active = null;
            cur.release(true);
        }
    }

    /** Stops any active overlay only if it is playing a different channel than {@code newChannelLogin}. */
    public static void stopIfChannelDiffers(String newChannelLogin) {
        if (newChannelLogin == null || newChannelLogin.trim().isEmpty()) return;
        String normalized = newChannelLogin.trim().toLowerCase(Locale.ROOT);
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(() -> stopIfChannelDiffers(normalized));
            return;
        }
        ActiveOverlay cur = active;
        if (cur != null && !cur.channelLogin.equals(normalized)) {
            active = null;
            cur.release(false);
        }
    }

    /** Immediately stops and releases any active ad-bypass overlay player. */
    public static void stopAll() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(AdBypassOverlayPlayer::stopAll);
            return;
        }
        ActiveOverlay cur = active;
        active = null;
        if (cur != null) {
            cur.release(false);
        }
    }

    /** Returns true while an ad-bypass overlay player is currently active. */
    public static boolean isActive() {
        ActiveOverlay cur = active;
        return cur != null && !cur.released;
    }

    /** Returns true if the user explicitly paused the ad-bypass player from PiP controls. */
    public static boolean isUserPaused() {
        ActiveOverlay cur = active;
        return cur != null && !cur.released && cur.userPausedInPip;
    }

    /** Returns the active ad-bypass channel login (lowercase), or null if inactive. */
    public static String getActiveChannelLogin() {
        ActiveOverlay cur = active;
        return (cur != null && !cur.released) ? cur.channelLogin : null;
    }

    /** Toggles Play/Pause on the active ad-bypass player from the Android PiP action button. */
    public static void togglePlayPauseFromPip() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(AdBypassOverlayPlayer::togglePlayPauseFromPip);
            return;
        }
        ActiveOverlay cur = active;
        if (cur != null && !cur.released) {
            cur.toggleUserPauseInPip();
        }
    }

    static void onActivityStarted(Activity activity) {
        ActiveOverlay cur = active;
        if (cur != null && cur.belongsToActivity(activity)) {
            cur.resumeByLifecycle();
        }
    }

    static void onActivityPaused(Activity activity) {
        // Android PiP keeps the Activity visible in STARTED + PAUSED state (official Android PiP
        // lifecycle: pause playback in onStop, never in onPause). Refresh PiP controls on entry.
        if (activity != null && android.os.Build.VERSION.SDK_INT >= 26) {
            try {
                if (activity.isInPictureInPictureMode()) {
                    PipControlsBridge.onEnteredPip(activity);
                }
            } catch (Throwable ignored) {}
        }
    }

    static void onActivityStopped(Activity activity) {
        ActiveOverlay cur = active;
        if (cur != null && cur.belongsToActivity(activity)) {
            cur.pauseByLifecycle();
        }
    }

    static void onActivityResumed(Activity activity) {
        ActiveOverlay cur = active;
        if (cur != null && cur.belongsToActivity(activity)) {
            cur.resumeByLifecycle();
        }
    }

    static void onActivityDestroyed(Activity activity) {
        ActiveOverlay cur = active;
        if (cur != null && cur.belongsToActivity(activity)) {
            active = null;
            cur.release(true);
        }
    }

    private static final class ActiveOverlay {
        private final WeakReference<ViewGroup> containerRef;
        private WeakReference<View> adBlockViewRef;
        private final WeakReference<Object> nativePlayerRef;
        private final WeakReference<Activity> activityRef;
        private final String channelLogin;
        private final int miniPlayerLayoutId;

        private final FrameLayout rootView;
        private final FrameLayout videoBox;
        private final TextureView textureView;
        private final LinearLayout statusChip;
        private final TextView emojiBadge;
        private final MultiStreamPlayer player;
        private final View.OnLayoutChangeListener containerLayoutListener;
        private final Runnable retryRunnable = this::loadBackupStream;

        private String proxySessionId;
        private int loadGeneration;
        private boolean streamRevealed;
        private boolean adCovered;
        private boolean userMuted;
        private boolean userPausedInPip;
        private int retryCount;
        private boolean pausedByLifecycle;
        private boolean released;

        ActiveOverlay(ViewGroup container, View adBlockView, Object nativePlayer,
                      Activity activity, String channelLogin, boolean initiallyMuted) {
            this.containerRef = new WeakReference<>(container);
            this.adBlockViewRef = new WeakReference<>(adBlockView);
            this.nativePlayerRef = new WeakReference<>(nativePlayer);
            this.activityRef = new WeakReference<>(activity);
            this.channelLogin = channelLogin;
            this.userMuted = initiallyMuted;

            Context c = container.getContext();
            this.miniPlayerLayoutId = Utils.getResourceId(c, "draggable_layout", "id");

            rootView = new FrameLayout(c);
            rootView.setTag(VIEW_TAG);
            rootView.setBackgroundColor(Color.BLACK);
            rootView.setClickable(false);
            rootView.setFocusable(false);
            // MUST remain View.VISIBLE so TextureView immediately allocates its SurfaceTexture.
            // While loading, rootView sits directly underneath opaque AdBlockOverlay.view; once
            // clean playback starts, AdBlockOverlay.view is hidden to reveal rootView smoothly.
            rootView.setVisibility(View.VISIBLE);

            videoBox = new FrameLayout(c);
            videoBox.setBackgroundColor(Color.BLACK);
            videoBox.setClickable(false);
            videoBox.setFocusable(false);

            textureView = new TextureView(c);
            textureView.setClickable(false);
            textureView.setFocusable(false);
            videoBox.addView(textureView, new FrameLayout.LayoutParams(-1, -1));
            rootView.addView(videoBox, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

            // Emoji-only indicator + mute toggle (hidden until streamRevealed & hidden in mini-player/PiP).
            statusChip = new LinearLayout(c);
            statusChip.setOrientation(LinearLayout.HORIZONTAL);
            statusChip.setGravity(Gravity.CENTER);
            statusChip.setMinimumHeight(TwitchUi.dp(c, 30f));
            statusChip.setPadding(TwitchUi.dp(c, 9f), TwitchUi.dp(c, 4.5f),
                    TwitchUi.dp(c, 9f), TwitchUi.dp(c, 4.5f));
            statusChip.setBackground(TwitchUi.roundedRect(0xBB18181B, TwitchUi.dp(c, 14f),
                    Math.max(1, TwitchUi.dp(c, 0.75f)), 0x669147FF));
            statusChip.setClickable(false);
            statusChip.setFocusable(false);
            statusChip.setVisibility(View.GONE);
            statusChip.setOnClickListener(v -> toggleUserMute());

            emojiBadge = new TextView(c);
            emojiBadge.setText(userMuted ? "🛡 🔇" : "🛡 🔊");
            emojiBadge.setTextColor(Color.WHITE);
            emojiBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            emojiBadge.setTypeface(Typeface.DEFAULT_BOLD);
            emojiBadge.setGravity(Gravity.CENTER);
            statusChip.addView(emojiBadge);

            FrameLayout.LayoutParams chipLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
            chipLp.setMargins(TwitchUi.dp(c, 10f), TwitchUi.dp(c, 10f), 0, 0);
            rootView.addView(statusChip, chipLp);

            rootView.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) {}
                @Override
                public void onViewDetachedFromWindow(View v) {
                    if (active == ActiveOverlay.this) {
                        active = null;
                    }
                    release(true);
                }
            });

            containerLayoutListener = (v, l, t, r, b, ol, ot, or, ob) -> {
                if (!released) {
                    fitVideoAspect16x9(r - l, b - t);
                }
            };

            player = new MultiStreamPlayer(c, new MultiStreamPlayer.Listener() {
                @Override
                public void onStateChanged(boolean loading, String errorMessage) {
                    if (released) return;
                    if (!loading && errorMessage == null) {
                        onPlaybackReady();
                    } else if (errorMessage != null) {
                        onPlaybackFailed(errorMessage);
                    }
                }

                @Override
                public void onQualityChanged(String qualityLabel) {}
            });
            player.setMuted(true);
            player.attachTextureView(textureView);
        }

        boolean matches(ViewGroup container, Object nativePlayer, String login) {
            if (released) return false;
            return containerRef.get() == container
                    && belongsToNativePlayer(nativePlayer)
                    && channelLogin.equals(login)
                    && rootView.getParent() == container;
        }

        boolean belongsToNativePlayer(Object nativePlayer) {
            Object cur = nativePlayerRef.get();
            return cur != null && cur == nativePlayer;
        }

        boolean belongsToActivity(Activity activity) {
            return activity != null && activityRef.get() == activity;
        }

        void syncAdBlockView(View adBlockView) {
            if (adBlockView != null) {
                adBlockViewRef = new WeakReference<>(adBlockView);
                adBlockView.setVisibility(streamRevealed && !adCovered ? View.INVISIBLE : View.VISIBLE);
            }
        }

        void attachAndStart() {
            ViewGroup container = containerRef.get();
            if (container == null || released) return;

            View stale = container.findViewWithTag(VIEW_TAG);
            if (stale != null) {
                try { container.removeView(stale); } catch (Throwable ignored) {}
            }

            // Insert directly UNDER AdBlockOverlay's dark cover (so TextureView is VISIBLE and
            // creates its SurfaceTexture immediately while AdBlockOverlay hides the loading state).
            View adView = adBlockViewRef.get();
            int adIdx = adView != null ? container.indexOfChild(adView) : -1;
            int insertIdx = adIdx >= 0
                    ? adIdx
                    : Math.min(1, container.getChildCount());

            container.addView(rootView, insertIdx, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            container.addOnLayoutChangeListener(containerLayoutListener);
            fitVideoAspect16x9(container.getWidth(), container.getHeight());

            Activity act = activityRef.get();
            if (act != null) {
                MAIN.post(() -> PipControlsBridge.refreshPipActions(act));
            }
            loadBackupStream();
        }

        private void loadBackupStream() {
            if (released) return;
            ViewGroup container = containerRef.get();
            if (container == null) return;
            Context appCtx = container.getContext().getApplicationContext();

            final int gen = ++loadGeneration;
            releaseProxySession();
            KizuRuntime.ioExecutor().execute(() -> {
                MultiStreamHlsProxy.SessionHandle handle =
                        MultiStreamHlsProxy.getInstance().registerBackupFirstSession(appCtx, channelLogin);
                MAIN.post(() -> {
                    if (released || gen != loadGeneration || active != this) {
                        if (handle != null) {
                            MultiStreamHlsProxy.getInstance().unregisterSession(handle.sessionId);
                        }
                        return;
                    }
                    if (handle == null || handle.initialPlayUri == null) {
                        Log.i(TAG, "No clean backup stream currently available for " + channelLogin);
                        hideVideoOverlay();
                        scheduleOneRetry();
                        return;
                    }
                    proxySessionId = handle.sessionId;
                    MultiStreamHlsProxy.getInstance().setAdStateListener(proxySessionId,
                            new MultiStreamHlsProxy.AdStateListener() {
                                @Override
                                public void onAdStateChanged(MultiStreamHlsProxy.AdState state, float remainingSeconds) {
                                    if (gen == loadGeneration) {
                                        onProxyAdState(state, remainingSeconds);
                                    }
                                }

                                @Override
                                public void onSwapStreamUri(android.net.Uri nextPlayUri) {
                                    if (!released && gen == loadGeneration && nextPlayUri != null) {
                                        player.load(nextPlayUri, null, 0);
                                    }
                                }
                            });
                    adCovered = false;
                    // Direct HTTPS usher backup URI: never blocked by Android cleartext policy.
                    player.load(handle.initialPlayUri, null, 0);
                });
            });
        }

        private void onPlaybackReady() {
            if (released || adCovered) return;
            retryCount = 0;
            streamRevealed = true;
            if (!pausedByLifecycle && !userPausedInPip) {
                player.setAdMuted(false);
                player.setMuted(userMuted);
            } else if (userPausedInPip) {
                player.setMuted(true);
                player.pause();
            }
            setAdBlockCoverVisible(false);
            updateMuteChip();
            syncChipVisibility();
        }

        private void onPlaybackFailed(String reason) {
            Log.i(TAG, "Ad-bypass overlay playback failed for " + channelLogin + ": " + reason);
            hideVideoOverlay();
            scheduleOneRetry();
        }

        private void onProxyAdState(MultiStreamHlsProxy.AdState state, float remainingSeconds) {
            if (released) return;
            if (state == MultiStreamHlsProxy.AdState.AD_BLOCKED_COVER) {
                adCovered = true;
                player.setAdMuted(true);
                hideVideoOverlay();
            } else {
                adCovered = false;
                player.setAdMuted(false);
                if (streamRevealed) {
                    if (!pausedByLifecycle && !userPausedInPip) {
                        player.setMuted(userMuted);
                    }
                    setAdBlockCoverVisible(false);
                    syncChipVisibility();
                }
            }
        }

        private void hideVideoOverlay() {
            streamRevealed = false;
            player.setMuted(true);
            setAdBlockCoverVisible(true);
            syncChipVisibility();
        }

        private void setAdBlockCoverVisible(boolean visible) {
            View adView = adBlockViewRef.get();
            if (adView != null) {
                int target = visible ? View.VISIBLE : View.INVISIBLE;
                if (adView.getVisibility() != target) {
                    adView.setVisibility(target);
                }
            }
        }

        private void scheduleOneRetry() {
            if (released || retryCount >= RETRY_DELAYS_MS.length) return;
            long delay = RETRY_DELAYS_MS[retryCount++];
            MAIN.removeCallbacks(retryRunnable);
            MAIN.postDelayed(retryRunnable, delay);
        }

        private void toggleUserMute() {
            if (released) return;
            userMuted = !userMuted;
            if (streamRevealed && !adCovered && !pausedByLifecycle && !userPausedInPip) {
                player.setMuted(userMuted);
            }
            updateMuteChip();
        }

        private void updateMuteChip() {
            emojiBadge.setText(userMuted ? "🛡 🔇" : "🛡 🔊");
        }

        private boolean isMiniPlayerOrPip(ViewGroup container, int containerW, int containerH) {
            Activity act = activityRef.get();
            if (act != null && act.isInPictureInPictureMode()) {
                return true;
            }
            if (container != null && miniPlayerLayoutId != 0) {
                for (ViewParent p = container.getParent(); p instanceof View v; p = v.getParent()) {
                    if (v.getId() == miniPlayerLayoutId) {
                        ViewGroup.LayoutParams mlp = v.getLayoutParams();
                        if (mlp != null && mlp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                            return true;
                        }
                        break;
                    }
                }
            }
            Context c = rootView.getContext();
            return containerW < TwitchUi.dp(c, 260f) || containerH < TwitchUi.dp(c, 130f);
        }

        private void fitVideoAspect16x9(int containerW, int containerH) {
            if (containerW <= 0 || containerH <= 0) return;
            int fitW = containerW;
            int fitH = Math.round(containerW * 9f / 16f);
            if (fitH > containerH) {
                fitH = containerH;
                fitW = Math.round(containerH * 16f / 9f);
            }
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) videoBox.getLayoutParams();
            if (lp.width != fitW || lp.height != fitH) {
                lp.width = Math.max(1, fitW);
                lp.height = Math.max(1, fitH);
                lp.gravity = Gravity.CENTER;
                videoBox.setLayoutParams(lp);
            }
            syncChipVisibility(containerW, containerH);
        }

        private void syncChipVisibility() {
            ViewGroup container = containerRef.get();
            int w = container != null ? container.getWidth() : rootView.getWidth();
            int h = container != null ? container.getHeight() : rootView.getHeight();
            syncChipVisibility(w, h);
        }

        private void syncChipVisibility(int containerW, int containerH) {
            boolean showChip = streamRevealed
                    && !adCovered
                    && !isMiniPlayerOrPip(containerRef.get(), containerW, containerH);
            statusChip.setVisibility(showChip ? View.VISIBLE : View.GONE);
            statusChip.setClickable(showChip);
        }

        void toggleUserPauseInPip() {
            if (released) return;
            userPausedInPip = !userPausedInPip;
            if (userPausedInPip) {
                player.setMuted(true);
                player.pause();
            } else if (!pausedByLifecycle) {
                if (streamRevealed && !adCovered) {
                    player.setMuted(userMuted);
                }
                player.resume();
            }
        }

        void pauseByLifecycle() {
            if (released) return;
            pausedByLifecycle = true;
            player.setMuted(true);
            player.pause();
        }

        void resumeByLifecycle() {
            if (released) return;
            pausedByLifecycle = false;
            // Clear PiP-only manual pause once the user returns to full-screen app UI.
            Activity act = activityRef.get();
            if (act != null && android.os.Build.VERSION.SDK_INT >= 26) {
                try {
                    if (!act.isInPictureInPictureMode()) {
                        userPausedInPip = false;
                    }
                } catch (Throwable ignored) {}
            }
            if (userPausedInPip) return;
            if (streamRevealed && !adCovered) {
                player.setMuted(userMuted);
            }
            player.resume();
        }

        private void releaseProxySession() {
            if (proxySessionId != null) {
                MultiStreamHlsProxy.getInstance().unregisterSession(proxySessionId);
                proxySessionId = null;
            }
        }

        void release(boolean fromDetach) {
            if (released) return;
            released = true;
            MAIN.removeCallbacks(retryRunnable);
            releaseProxySession();
            player.setMuted(true);
            player.release();
            ViewGroup container = containerRef.get();
            if (container != null) {
                try { container.removeOnLayoutChangeListener(containerLayoutListener); } catch (Throwable ignored) {}
            }
            if (!fromDetach) {
                ViewParent parent = rootView.getParent();
                if (parent instanceof ViewGroup group) {
                    try { group.removeView(rootView); } catch (Throwable ignored) {}
                }
                setAdBlockCoverVisible(true);
            } else {
                // Never mutate parent's children synchronously during ViewGroup.dispatchDetachedFromWindow().
                MAIN.post(() -> {
                    ViewParent parent = rootView.getParent();
                    if (parent instanceof ViewGroup group && group.isAttachedToWindow()) {
                        try { group.removeView(rootView); } catch (Throwable ignored) {}
                    }
                });
            }
            Activity act = activityRef.get();
            if (act != null) {
                MAIN.post(() -> PipControlsBridge.refreshPipActions(act));
            }
        }
    }
}
