package app.morphe.extension.ads;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.Locale;

import app.morphe.extension.Utils;
import app.morphe.extension.channelpoints.ChannelPoints;
import app.morphe.extension.multistream.AdBypassOverlayPlayer;
import app.morphe.extension.player.BackgroundAudioPlayer;
import app.morphe.extension.player.NetworkQualityManager;
import app.morphe.extension.reload.NativeReloadHost;
import app.morphe.extension.settings.Settings;
import io.github.bakwudo.uyu.extension.danmaku.DanmakuPatch;

/**
 * Blocks ads on the device (docs/design.md chapter 6):
 * <ul>
 *     <li>Streams are requested as Twitch's embedded web player, which gets fewer ads.</li>
 *     <li>Ads the app would request and play itself are never requested.</li>
 *     <li>Ads that are part of the stream are covered with a black screen and muted.</li>
 *     <li>Display ads are not shown.</li>
 * </ul>
 * Optionally, live streams are loaded through a proxy ({@link StreamProxy}).
 */
@SuppressWarnings("unused")
public final class BlockAdsPatch {
    private static final String EMBED_PLAYER_TYPE = "embed";
    private static final String AD_SERVER_HOST = "edge.ads.twitch.tv";
    /** Nothing listens on port 1, so the connection is refused at once. */
    private static final String BLOCKED_URL = "https://127.0.0.1:1/";

    private static final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static volatile WeakReference<Object> lastEventPlayer = new WeakReference<>(null);
    private static volatile WeakReference<Object> lastIvsMediaPlayer = new WeakReference<>(null);
    private static volatile boolean nativePlaybackSuppressed;
    private static volatile String lastLiveChannelLogin;
    private static volatile boolean lastStreamIsLive = true;

    private BlockAdsPatch() {
    }

    /**
     * Suppresses (mutes and pauses) Twitch's underlying native stream player while dedicated
     * Multi-View is open so its audio never overlaps the multi-stream slots.
     */
    public static void setNativePlaybackSuppressed(boolean suppressed) {
        nativePlaybackSuppressed = suppressed;
        Object eventPlayer = lastEventPlayer.get();
        Object ivsPlayer = lastIvsMediaPlayer.get();
        if (suppressed) {
            try { AdBypassOverlayPlayer.stopAll(); } catch (Throwable ignored) {}
            if (eventPlayer != null) {
                try { PlayerEvents.setMuted(eventPlayer, true); } catch (Throwable ignored) {}
                invokeNoArg(eventPlayer, "pause");
            }
            if (ivsPlayer != null) {
                invokeFloatArg(ivsPlayer, "setVolume", 0f);
                invokeNoArg(ivsPlayer, "pause");
            }
        }
    }

    /** Resumes Twitch's native player at the live edge after exiting Audio-Only background playback. */
    public static void resumeNativePlayback() {
        nativePlaybackSuppressed = false;
        triggerNativeResumeOnce(true);

        // Follow-up checks in case Twitch's presenter was still transitioning from background/pause.
        mainHandler.postDelayed(() -> {
            if (nativePlaybackSuppressed || BackgroundAudioPlayer.isActive()) return;
            String state = DanmakuPatch.getLastPlayerStateName();
            if (!"PLAYING".equals(state)) {
                triggerNativeResumeOnce(true);
                clickPlayControlsFallback();
            }
        }, 250L);
        mainHandler.postDelayed(() -> {
            if (nativePlaybackSuppressed || BackgroundAudioPlayer.isActive()) return;
            String state = DanmakuPatch.getLastPlayerStateName();
            if ("PAUSED".equals(state) || "STOPPED".equals(state)) {
                triggerNativeResumeOnce(false);
                clickPlayControlsFallback();
            }
        }, 700L);
    }

    private static void triggerNativeResumeOnce(boolean preferLiveReload) {
        Object eventPlayer = lastEventPlayer.get();
        Object ivsPlayer = lastIvsMediaPlayer.get();
        boolean reloaded = false;
        if (eventPlayer != null) {
            try { PlayerEvents.setMuted(eventPlayer, false); } catch (Throwable ignored) {}
            if (preferLiveReload && eventPlayer instanceof NativeReloadHost reloadHost) {
                try {
                    if (reloadHost.reloadIdentity() != null) {
                        reloaded = reloadHost.reloadNativeStream();
                    }
                } catch (Throwable ignored) {}
            }
            if (!reloaded) {
                invokeNoArg(eventPlayer, "start");
                invokeNoArg(eventPlayer, "play");
            }
        }
        if (ivsPlayer != null) {
            invokeFloatArg(ivsPlayer, "setVolume", 1f);
            if (!reloaded) {
                invokeNoArg(ivsPlayer, "play");
            }
        }
    }

    private static void clickPlayControlsFallback() {
        try {
            android.app.Activity act = Utils.getCurrentActivity();
            if (act == null || act.getWindow() == null) return;
            View decor = act.getWindow().getDecorView();
            if (decor == null) return;
            String[] playIds = {"twitchpatches_reload_button", "play_pause_wrapper", "pause_play_button", "play_button"};
            for (String name : playIds) {
                int id = Utils.getResourceId(act, name, "id");
                if (id == 0) continue;
                View btn = decor.findViewById(id);
                if (btn != null && btn.isAttachedToWindow() && btn.isEnabled()) {
                    if ("twitchpatches_reload_button".equals(name)) {
                        if (btn.performClick()) return;
                    } else if ("PAUSED".equals(DanmakuPatch.getLastPlayerStateName())) {
                        if (btn.performClick()) return;
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void invokeNoArg(Object target, String name) {
        if (target == null) return;
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name);
                m.setAccessible(true);
                m.invoke(target);
                return;
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable ignored) {
                return;
            }
        }
    }

    private static void invokeFloatArg(Object target, String name, float value) {
        try {
            Method m = target.getClass().getMethod(name, float.class);
            m.invoke(target, value);
        } catch (Throwable ignored) {}
    }

    private static boolean isEnabled() {
        return Settings.BLOCK_ADS.get();
    }

    /**
     * Injection point: start of methods that return early (no ad, feature off) when ads are
     * blocked: the display ad parser, the picture by picture ad check, and the player of video
     * ads in the home feed.
     */
    public static boolean shouldBlockAds() {
        try {
            return isEnabled();
        } catch (Exception ex) {
            Utils.logError("Block ads: failed to read the setting", ex);
            return false;
        }
    }

    /**
     * Injection point: constructor of PlaybackAccessTokenParams, the parameters of the access
     * token request for live streams and VODs.
     *
     * @param playerType The player type Twitch sends ("mobile_player", "android_pip", ...).
     * @return The player type to send.
     */
    public static String overridePlayerType(String playerType) {
        try {
            if (!isEnabled() || !Settings.ADS_EMBED_PLAYER_TYPE.get()) return playerType;
            Utils.logInfo("Requesting the stream as the " + EMBED_PLAYER_TYPE + " player instead of " + playerType);
            return EMBED_PLAYER_TYPE;
        } catch (Exception ex) {
            Utils.logError("Block ads: failed to change the player type", ex);
            return playerType;
        }
    }

    /**
     * Injection point: start of the event dispatch of both players (Amazon IVS and ExoPlayer).
     *
     * @param player     The player sending the event.
     * @param renderView The view the player draws the video into, or null.
     * @param event      The player event.
     * @return true to drop the event.
     */
    public static boolean onPlayerEvent(Object player, View renderView, Object event) {
        try {
            if (player != null) {
                lastEventPlayer = new WeakReference<>(player);
                try { NetworkQualityManager.onNativePlayerEvent(player); } catch (Throwable ignored) {}
                if (nativePlaybackSuppressed) {
                    try { PlayerEvents.setMuted(player, true); } catch (Throwable ignored) {}
                    invokeNoArg(player, "pause");
                }
            }
            int type = PlayerEvents.type(event);
            if (type == PlayerEvents.OTHER) return false;

            if (type == PlayerEvents.LIVE_CONTENT) {
                // Also when blocking was switched off during an ad.
                if (AdBlockOverlay.hasActiveBreaks()) {
                    mainHandler.post(() -> AdBlockOverlay.end(player));
                }
                return false;
            }
            if (!isEnabled()) return false;

            switch (type) {
                case PlayerEvents.STITCHED_AD_STARTED:
                    float adSeconds = PlayerEvents.adDuration(event);
                    float adBreakSeconds = PlayerEvents.adBreakDuration(event);
                    mainHandler.post(() -> AdBlockOverlay.show(renderView, player, adSeconds, adBreakSeconds));
                    return true;
                case PlayerEvents.CLIENT_AD_REQUESTED:
                    Utils.logInfo("Blocked an ad requested by the stream");
                    return true;
                case PlayerEvents.PICTURE_BY_PICTURE_AD:
                    Utils.logInfo("Blocked a picture by picture ad");
                    return true;
                case PlayerEvents.STITCHED_AD_QUARTILE:
                    mainHandler.post(() -> AdBlockOverlay.onAdQuartile(renderView, player));
                    return true;
                default:
                    return true;
            }
        } catch (Exception ex) {
            Utils.logError("Block ads: failed to handle a player event", ex);
            return false;
        }
    }

    /**
     * Injection point: constructor of the presenter that requests the ads the app plays itself
     * (prerolls, midrolls, VOD midrolls).
     *
     * @param showAds false where Twitch never shows ads (clips, dashboard VODs).
     * @return false to make the presenter drop every ad request.
     */
    public static boolean overrideShowAds(boolean showAds) {
        if (!showAds || !shouldBlockAds()) return showAds;
        Utils.logInfo("Video ads the app plays itself are off for this player");
        return false;
    }

    /**
     * Injection point: start of the method that receives the result of the ad eligibility check
     * and requests the ad if it is true.
     *
     * @param shouldRequestAd A Boolean.
     * @return Boolean.FALSE to request no ad.
     */
    public static Object overrideShouldRequestAd(Object shouldRequestAd) {
        if (!Boolean.TRUE.equals(shouldRequestAd) || !shouldBlockAds()) return shouldRequestAd;
        Utils.logInfo("Blocked a video ad request");
        return Boolean.FALSE;
    }

    /**
     * Injection point: constructor of the state of the display ad at the top of browse pages.
     *
     * @param isTurbo true if the user has Turbo, which hides the ad.
     */
    public static boolean overrideIsTurbo(boolean isTurbo) {
        return isTurbo || shouldBlockAds();
    }

    /**
     * Injection point: start of React Native's network requests. The home feed's JavaScript
     * requests its ads (in the feed, at the top) from Twitch's ad server itself.
     *
     * @return The URL to request. Ad requests go to an address that refuses the connection, so
     * the feed gets an error and shows no ad.
     */
    public static String overrideReactNativeUrl(String url) {
        try {
            if (url == null || !url.contains(AD_SERVER_HOST) || !isEnabled()) return url;
            if (!AD_SERVER_HOST.equalsIgnoreCase(Uri.parse(url).getHost())) return url;
            Utils.logInfo("Blocked an ad request of the home feed");
            return BLOCKED_URL;
        } catch (Exception ex) {
            Utils.logError("Block ads: failed to check a request", ex);
            return url;
        }
    }

    /**
     * Injection point: return value of the method that builds the URL of a live stream's
     * playlist (usher.ttvnw.net/api/channel/hls/[channel].m3u8).
     *
     * @return The URL to load.
     */
    public static Uri overrideStreamUri(Uri uri) {
        try {
            recordStreamUri(uri, false);
            try { NetworkQualityManager.onNewNativeStreamUri(); } catch (Throwable ignored) {}
            return uri != null && isEnabled() ? StreamProxy.override(uri) : uri;
        } catch (Exception ex) {
            Utils.logError("Block ads: failed to use the proxy", ex);
            return uri;
        }
    }

    /**
     * Injection point: replaces the call of Amazon IVS's MediaPlayer.preload(Uri, Source.Listener)
     * that loads a live stream's playlist.
     */
    public static void preload(Object mediaPlayer, Uri uri, Object listener) {
        recordStreamUri(uri, true);
        if (mediaPlayer != null) {
            lastIvsMediaPlayer = new WeakReference<>(mediaPlayer);
            try { NetworkQualityManager.onNativePlayerLoad(mediaPlayer); } catch (Throwable ignored) {}
        }
        StreamProxy.preload(mediaPlayer, uri, listener);
    }

    /** Synchronizes the active live channel login when Twitch's chat/theatre switches channels. */
    public static void onActiveChannelChanged(String login) {
        if (login == null) return;
        String clean = login.trim().toLowerCase(Locale.ROOT);
        if (!clean.isEmpty()) {
            lastLiveChannelLogin = clean;
            lastStreamIsLive = true;
        }
    }

    /**
     * Immediately stops any active ad-block / ad-bypass overlays when Twitch's native player
     * transitions to {@code STOPPED} (e.g. closing the floating mini-player with the X button).
     */
    public static void onNativePlayerStopped() {
        mainHandler.post(() -> {
            try { AdBypassOverlayPlayer.stopAll(); } catch (Throwable ignored) {}
            try { AdBlockOverlay.endAll(); } catch (Throwable ignored) {}
        });
    }

    /** Returns the currently playing live channel login, or {@code null} for VODs / unknown streams. */
    public static String getCurrentLiveChannelLogin() {
        if (!lastStreamIsLive) return null;
        String recorded = lastLiveChannelLogin;
        if (recorded != null && !recorded.isEmpty()) return recorded;
        return ChannelPoints.currentChannelLogin();
    }

    private static void recordStreamUri(Uri uri, boolean fromPreload) {
        if (uri == null) return;
        try {
            String path = uri.getPath();
            if (path == null) return;
            String lowerPath = path.toLowerCase(Locale.ROOT);
            if (lowerPath.contains("/vod/")) {
                lastStreamIsLive = false;
                lastLiveChannelLogin = null;
                try { BackgroundAudioPlayer.onNativeStreamChanged(null); } catch (Throwable ignored) {}
                if (fromPreload) {
                    try { AdBypassOverlayPlayer.stopAll(); } catch (Throwable ignored) {}
                }
                return;
            }
            String segment = uri.getLastPathSegment();
            if (segment == null || segment.isEmpty()) return;
            String extracted = null;
            if (lowerPath.contains("/api/channel/hls/") && segment.toLowerCase(Locale.ROOT).endsWith(".m3u8")) {
                extracted = segment.substring(0, segment.length() - 5).trim().toLowerCase(Locale.ROOT);
            } else if (lowerPath.contains("/live/")) {
                String clean = segment.trim().toLowerCase(Locale.ROOT);
                if (clean.endsWith(".m3u8")) clean = clean.substring(0, clean.length() - 5);
                extracted = clean;
            }
            if (extracted != null && !extracted.isEmpty()) {
                String prev = lastLiveChannelLogin;
                lastLiveChannelLogin = extracted;
                lastStreamIsLive = true;
                if (prev != null && !prev.equals(extracted)) {
                    try { BackgroundAudioPlayer.onNativeStreamChanged(extracted); } catch (Throwable ignored) {}
                    if (fromPreload) {
                        try { AdBypassOverlayPlayer.stopAll(); } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (Throwable ignored) {}
    }
}
