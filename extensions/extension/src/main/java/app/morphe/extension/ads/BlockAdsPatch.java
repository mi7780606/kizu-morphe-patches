package app.morphe.extension.ads;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;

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

    public static final int SUPPRESS_AUDIO_ONLY = 1;
    public static final int SUPPRESS_MULTI_VIEW = 1 << 1;

    private static final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static volatile WeakReference<Object> lastEventPlayer = new WeakReference<>(null);
    private static volatile WeakReference<Object> lastIvsMediaPlayer = new WeakReference<>(null);
    private static volatile WeakReference<Object> portalPlayerManager = new WeakReference<>(null);
    private static final Set<Object> suppressedPortalHolders =
            Collections.newSetFromMap(new WeakHashMap<>());

    private static final AtomicInteger suppressionMask = new AtomicInteger();
    private static volatile boolean mutedBySuppression;
    private static final AtomicInteger resumeGeneration = new AtomicInteger();
    private static volatile String lastLiveChannelLogin;
    private static volatile String lastVodChannelLogin;
    private static volatile boolean lastStreamIsLive = true;

    private BlockAdsPatch() {
    }

    public static boolean isNativePlaybackSuppressed() {
        return suppressionMask.get() != 0;
    }

    public static boolean isPlayerMuted(Object player) {
        if (player == null) return false;
        if (readBooleanField(player, "k", false)) return true;
        return invokeFloatGetter(player, "getVolume", 1f) <= 0.01f;
    }

    public static boolean isCurrentStreamVod() {
        return !lastStreamIsLive;
    }

    /** Clears an owner's suppression bit synchronously on any thread before UI/player callbacks run. */
    public static void clearSuppressionBitImmediate(int owner) {
        suppressionMask.getAndUpdate(m -> m & ~owner);
    }

    /**
     * Acquires owner-tagged suppression (mute + pause) over Twitch's native stream players
     * ({@code Lska} Classic/Mini-player AND {@code Lqzq}/{@code Lxqt} Vertical/Portal player).
     */
    public static void acquireNativeSuppression(int owner) {
        suppressionMask.getAndUpdate(m -> m | owner);
        resumeGeneration.incrementAndGet();
        runOnMain(BlockAdsPatch::enforceNativeSuppressionNow);
    }

    /** Re-enforces pause + mute immediately if any mode currently owns native suppression. */
    public static void enforceNativeSuppressionNow() {
        if (suppressionMask.get() == 0) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(BlockAdsPatch::enforceNativeSuppressionNow);
            return;
        }
        try { AdBypassOverlayPlayer.stopAll(); } catch (Throwable ignored) {}
        try { AdBlockOverlay.endAll(); } catch (Throwable ignored) {}

        Object eventPlayer = lastEventPlayer.get();
        Object ivsPlayer = lastIvsMediaPlayer.get();
        if (eventPlayer != null) {
            boolean alreadyUserMuted = readBooleanField(eventPlayer, "k", false);
            if (!alreadyUserMuted) {
                mutedBySuppression = true;
            }
            try { PlayerEvents.setMuted(eventPlayer, true); } catch (Throwable ignored) {}
            invokeNoArg(eventPlayer, "pause");
        }
        if (ivsPlayer != null) {
            if (!mutedBySuppression) {
                float curVol = invokeFloatGetter(ivsPlayer, "getVolume", 1f);
                if (curVol > 0.01f) mutedBySuppression = true;
            }
            invokeFloatArg(ivsPlayer, "setVolume", 0f);
            invokeNoArg(ivsPlayer, "pause");
        }
        suppressPortalPlayers();
    }

    /**
     * Releases an owner's suppression bit. Only unmutes/resumes once ALL owners have released.
     * Always restores unmuted state if Kizu muted the player, preventing stuck-muted streams.
     */
    public static void releaseNativeSuppression(int owner, boolean resumePlayback) {
        int remaining = suppressionMask.updateAndGet(m -> m & ~owner);
        if (remaining != 0) {
            return;
        }
        final int gen = resumeGeneration.incrementAndGet();
        final boolean fromAudioOnly = (owner & SUPPRESS_AUDIO_ONLY) != 0;
        runOnMain(() -> {
            if (suppressionMask.get() != 0 || gen != resumeGeneration.get()) return;
            restoreNativeMuteState();
            if (!resumePlayback) return;
            if (!fromAudioOnly && !hasVisibleNativePlayerView()) return;

            boolean preferLiveReload = fromAudioOnly && lastStreamIsLive;
            triggerNativeResumeOnce(preferLiveReload);
            resumePortalPlayers();

            mainHandler.postDelayed(() -> {
                if (suppressionMask.get() != 0 || gen != resumeGeneration.get() || BackgroundAudioPlayer.isActive()) return;
                String state = DanmakuPatch.getLastPlayerStateName();
                if (!"PLAYING".equals(state)) {
                    boolean reloadNow = lastStreamIsLive && ("STOPPED".equals(state) || "IDLE".equals(state));
                    triggerNativeResumeOnce(reloadNow);
                    resumePortalPlayers();
                    clickPlayControlsFallback();
                }
            }, 420L);

            mainHandler.postDelayed(() -> {
                if (suppressionMask.get() != 0 || gen != resumeGeneration.get() || BackgroundAudioPlayer.isActive()) return;
                String state = DanmakuPatch.getLastPlayerStateName();
                if ("PAUSED".equals(state) || "STOPPED".equals(state)) {
                    triggerNativeResumeOnce(false);
                    clickPlayControlsFallback();
                }
            }, 900L);
        });
    }

    /** Legacy wrapper mapped to {@link #SUPPRESS_MULTI_VIEW}. */
    public static void setNativePlaybackSuppressed(boolean suppressed) {
        if (suppressed) {
            acquireNativeSuppression(SUPPRESS_MULTI_VIEW);
        } else {
            releaseNativeSuppression(SUPPRESS_MULTI_VIEW, false);
        }
    }

    /** Resumes Twitch's native player at the live edge after exiting Audio-Only background playback. */
    public static void resumeNativePlayback() {
        releaseNativeSuppression(SUPPRESS_AUDIO_ONLY, true);
    }

    private static void restoreNativeMuteState() {
        Object eventPlayer = lastEventPlayer.get();
        Object ivsPlayer = lastIvsMediaPlayer.get();
        if (mutedBySuppression) {
            mutedBySuppression = false;
            if (eventPlayer != null) {
                try { PlayerEvents.setMuted(eventPlayer, false); } catch (Throwable ignored) {}
            }
            if (ivsPlayer != null) {
                invokeFloatArg(ivsPlayer, "setVolume", 1f);
            }
        }
        restorePortalPlayersMute();
    }

    private static void triggerNativeResumeOnce(boolean preferLiveReload) {
        Object eventPlayer = lastEventPlayer.get();
        Object ivsPlayer = lastIvsMediaPlayer.get();
        boolean reloaded = false;
        if (eventPlayer != null) {
            if (mutedBySuppression) {
                mutedBySuppression = false;
                try { PlayerEvents.setMuted(eventPlayer, false); } catch (Throwable ignored) {}
            }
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
        if (ivsPlayer != null && !reloaded) {
            if (!readBooleanField(eventPlayer, "k", false)) {
                invokeFloatArg(ivsPlayer, "setVolume", 1f);
            }
            invokeNoArg(ivsPlayer, "play");
        }
    }

    private static boolean hasVisibleNativePlayerView() {
        try {
            android.app.Activity act = Utils.getCurrentActivity();
            if (act == null || act.isFinishing() || act.isDestroyed() || act.getWindow() == null) {
                return false;
            }
            View decor = act.getWindow().getDecorView();
            if (decor == null) return false;
            int delegateId = Utils.getResourceId(act, "player_view_delegate", "id");
            if (delegateId != 0) {
                View pv = decor.findViewById(delegateId);
                if (pv != null && pv.isAttachedToWindow() && pv.isShown()) return true;
            }
            int overlayId = Utils.getResourceId(act, "player_overlay_container", "id");
            if (overlayId != 0) {
                View ov = decor.findViewById(overlayId);
                if (ov != null && ov.isAttachedToWindow() && ov.isShown()) return true;
            }
            return hasActivePortalHolder();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void clickPlayControlsFallback() {
        try {
            android.app.Activity act = Utils.getCurrentActivity();
            if (act == null || act.getWindow() == null) return;
            View decor = act.getWindow().getDecorView();
            if (decor == null) return;
            // Verified Twitch 31.3.1 IDs: play_pause_button (0x7f0b0ef4), button_play_pause_toggle (0x7f0b0357).
            String[] playIds = {
                    "twitchpatches_reload_button",
                    "play_pause_button",
                    "button_play_pause_toggle",
                    "exo_play_pause"
            };
            for (String name : playIds) {
                int id = Utils.getResourceId(act, name, "id");
                if (id == 0) continue;
                View btn = decor.findViewById(id);
                if (btn != null && btn.isAttachedToWindow() && btn.isEnabled() && btn.isShown()) {
                    if ("twitchpatches_reload_button".equals(name)) {
                        if ("STOPPED".equals(DanmakuPatch.getLastPlayerStateName()) && btn.performClick()) return;
                    } else if ("PAUSED".equals(DanmakuPatch.getLastPlayerStateName())) {
                        if (btn.performClick()) return;
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    // ---- Vertical / Portal Native Video Manager (Lqzq / Lyqt / Lxqt) Coordination ----

    public static void registerPortalPlayerManager(Object qzq) {
        if (qzq != null) {
            portalPlayerManager = new WeakReference<>(qzq);
            if (suppressionMask.get() != 0) {
                runOnMain(BlockAdsPatch::suppressPortalPlayers);
            }
        }
    }

    public static void onPortalPlayerStateChanged(Object nzqListener, Object ivsState) {
        if (suppressionMask.get() == 0 || nzqListener == null || ivsState == null) return;
        String st = ivsState.toString();
        if ("PLAYING".equals(st) || "READY".equals(st)) {
            runOnMain(BlockAdsPatch::suppressPortalPlayers);
        }
    }

    private static boolean hasActivePortalHolder() {
        Object qzq = portalPlayerManager.get();
        if (qzq == null) return false;
        Object yqt = readObjectField(qzq, "a");
        if (yqt == null) return false;
        Map<?, ?> map = invokeMapGetter(yqt, "b");
        return map != null && !map.isEmpty();
    }

    private static void suppressPortalPlayers() {
        Object qzq = portalPlayerManager.get();
        if (qzq == null) return;
        Object yqt = readObjectField(qzq, "a");
        if (yqt == null) return;
        Map<?, ?> map = invokeMapGetter(yqt, "b");
        if (map == null || map.isEmpty()) return;
        for (Object holder : map.values()) {
            if (holder == null) continue;
            Object mp = readObjectField(holder, "b");
            if (mp == null) continue;
            boolean holderMuted = readBooleanField(holder, "f", true);
            float vol = invokeFloatGetter(mp, "getVolume", 0f);
            if (!holderMuted || vol > 0.01f) {
                synchronized (suppressedPortalHolders) {
                    suppressedPortalHolders.add(holder);
                }
                if (vol > 0.01f) {
                    writeFloatField(holder, "h", vol);
                }
            }
            invokeFloatArg(mp, "setVolume", 0f);
            invokeNoArg(mp, "pause");
        }
    }

    private static void restorePortalPlayersMute() {
        Object[] holders;
        synchronized (suppressedPortalHolders) {
            if (suppressedPortalHolders.isEmpty()) return;
            holders = suppressedPortalHolders.toArray();
            suppressedPortalHolders.clear();
        }
        for (Object holder : holders) {
            if (holder == null) continue;
            Object mp = readObjectField(holder, "b");
            if (mp == null) continue;
            float saved = readFloatField(holder, "h", 1f);
            if (saved <= 0.01f) saved = 1f;
            writeBooleanField(holder, "f", false);
            invokeFloatArg(mp, "setVolume", saved);
        }
    }

    private static void resumePortalPlayers() {
        Object qzq = portalPlayerManager.get();
        if (qzq == null) return;
        Object activeIdObj = readObjectField(qzq, "n");
        Object yqt = readObjectField(qzq, "a");
        if (yqt == null) return;
        Map<?, ?> map = invokeMapGetter(yqt, "b");
        if (map == null || map.isEmpty()) return;
        Object targetHolder = activeIdObj != null ? map.get(activeIdObj) : null;
        if (targetHolder == null && map.size() == 1) {
            targetHolder = map.values().iterator().next();
        }
        if (targetHolder != null) {
            Object mp = readObjectField(targetHolder, "b");
            if (mp != null) {
                invokeNoArg(mp, "play");
            }
        }
    }

    private static void runOnMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            mainHandler.post(r);
        }
    }

    private static Object readObjectField(Object target, String fieldName) {
        if (target == null) return null;
        try {
            Field f = target.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            return f.get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean readBooleanField(Object target, String fieldName, boolean fallback) {
        if (target == null) return fallback;
        try {
            Field f = target.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            return f.getBoolean(target);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static void writeBooleanField(Object target, String fieldName, boolean value) {
        if (target == null) return;
        try {
            Field f = target.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            f.setBoolean(target, value);
        } catch (Throwable ignored) {}
    }

    private static float readFloatField(Object target, String fieldName, float fallback) {
        if (target == null) return fallback;
        try {
            Field f = target.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            return f.getFloat(target);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static void writeFloatField(Object target, String fieldName, float value) {
        if (target == null) return;
        try {
            Field f = target.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            f.setFloat(target, value);
        } catch (Throwable ignored) {}
    }

    private static float invokeFloatGetter(Object target, String methodName, float fallback) {
        if (target == null) return fallback;
        try {
            Method m = target.getClass().getMethod(methodName);
            Object v = m.invoke(target);
            return v instanceof Number n ? n.floatValue() : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static Map<?, ?> invokeMapGetter(Object target, String methodName) {
        if (target == null) return null;
        try {
            Method m = target.getClass().getDeclaredMethod(methodName);
            m.setAccessible(true);
            Object v = m.invoke(target);
            return v instanceof Map<?, ?> map ? map : null;
        } catch (Throwable ignored) {
            return null;
        }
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
                if (suppressionMask.get() != 0) {
                    boolean alreadyUserMuted = readBooleanField(player, "k", false);
                    if (!alreadyUserMuted) mutedBySuppression = true;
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

    /**
     * Direct verified callback from {@code Lska;->c0(Lvgs;Lsvt;)V} with Twitch 31.3.1's
     * authoritative {@code Lsvt} playable metadata ({@code e() -> ContentMode}, {@code d() -> channel}).
     */
    public static void onSkaMetadataLoaded(Object skaWrapper, Object ivsMediaPlayer, Object svtMetadata) {
        if (skaWrapper != null) {
            lastEventPlayer = new WeakReference<>(skaWrapper);
        }
        if (ivsMediaPlayer != null) {
            lastIvsMediaPlayer = new WeakReference<>(ivsMediaPlayer);
        }
        if (svtMetadata != null) {
            try {
                Method modeMethod = svtMetadata.getClass().getMethod("e");
                Object contentMode = modeMethod.invoke(svtMetadata);
                String modeStr = contentMode == null ? "" : contentMode.toString().toUpperCase(Locale.ROOT);
                Method chanMethod = svtMetadata.getClass().getMethod("d");
                Object chanObj = chanMethod.invoke(svtMetadata);
                String parsedChan = (chanObj instanceof String s && !s.trim().isEmpty())
                        ? s.trim().toLowerCase(Locale.ROOT)
                        : null;
                if ("VOD".equals(modeStr) || "CLIP".equals(modeStr) || "STORIES_VIDEO".equals(modeStr)) {
                    lastStreamIsLive = false;
                    lastLiveChannelLogin = null;
                    lastVodChannelLogin = parsedChan != null ? parsedChan : ChannelPoints.currentChannelLogin();
                    try { BackgroundAudioPlayer.onNativeStreamChanged(null); } catch (Throwable ignored) {}
                    try { AdBypassOverlayPlayer.stopAll(); } catch (Throwable ignored) {}
                    if (suppressionMask.get() != 0) {
                        runOnMain(BlockAdsPatch::enforceNativeSuppressionNow);
                    }
                    return;
                }
                if ("LIVE".equals(modeStr) || "VODCAST".equals(modeStr)) {
                    lastStreamIsLive = true;
                    lastVodChannelLogin = null;
                }
                if (parsedChan != null) {
                    String prev = lastLiveChannelLogin;
                    if ((prev != null && !prev.equals(parsedChan)) || BackgroundAudioPlayer.isActive()) {
                        try { BackgroundAudioPlayer.onNativeStreamChanged(parsedChan); } catch (Throwable ignored) {}
                    }
                    lastLiveChannelLogin = parsedChan;
                }
            } catch (Throwable ignored) {}
        }
        if (suppressionMask.get() != 0) {
            runOnMain(BlockAdsPatch::enforceNativeSuppressionNow);
        }
    }

    /** Synchronizes the active live channel login when Twitch's chat/theatre switches channels. */
    public static void onActiveChannelChanged(String login) {
        if (login == null) return;
        String clean = login.trim().toLowerCase(Locale.ROOT);
        if (clean.isEmpty()) return;
        if (BackgroundAudioPlayer.isActive()) {
            try { BackgroundAudioPlayer.onNativeStreamChanged(clean); } catch (Throwable ignored) {}
        }
        if (!lastStreamIsLive && lastVodChannelLogin != null && !lastVodChannelLogin.equals(clean)) {
            // Switched away from the VOD channel to a different channel (e.g. RN live stream).
            lastVodChannelLogin = null;
            lastStreamIsLive = true;
        }
        if (lastStreamIsLive) {
            lastLiveChannelLogin = clean;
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
        String chatLogin = ChannelPoints.currentChannelLogin();
        String recorded = lastLiveChannelLogin;
        if (recorded != null && !recorded.isEmpty()) return recorded;
        return chatLogin;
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
                lastVodChannelLogin = ChannelPoints.currentChannelLogin();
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
                lastStreamIsLive = true;
                lastVodChannelLogin = null;
                if ((prev != null && !prev.equals(extracted)) || BackgroundAudioPlayer.isActive()) {
                    try { BackgroundAudioPlayer.onNativeStreamChanged(extracted); } catch (Throwable ignored) {}
                    if (fromPreload && prev != null && !prev.equals(extracted)) {
                        try { AdBypassOverlayPlayer.stopAll(); } catch (Throwable ignored) {}
                    }
                }
                lastLiveChannelLogin = extracted;
            }
        } catch (Throwable ignored) {}
    }
}
