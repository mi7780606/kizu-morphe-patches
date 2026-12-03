package app.morphe.extension.player;

import android.app.Activity;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.NetworkRequest;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import app.morphe.extension.Utils;
import app.morphe.extension.reload.NativeReloadOwner;
import app.morphe.extension.settings.Settings;
import app.morphe.extension.settings.TwitchUi;

/**
 * Automatically detects Wi-Fi vs mobile data (including underneath VPNs and live Wi-Fi <-> cellular
 * handovers) and applies the user's preferred stream quality preset to both Twitch 31.3.1's native
 * player wrapper ({@code com.amazonaws.ivs.player.MediaPlayer} + wrapper quality state) and Kizu's
 * multi-stream {@code MultiStreamPlayer} instances.
 */
public final class NetworkQualityManager {
    private static final String TAG = "KizuNetQuality";
    private static final String IVS_PKG = "com.amazonaws.ivs.player.";
    private static final long NETWORK_DEBOUNCE_MS = 400L;
    private static final long MANUAL_RELOAD_WINDOW_MS = 2500L;
    private static final long RN_STARTUP_GUARD_MS = 800L;

    public static final String[] PRESET_VALUES = {
            "auto",
            "source",
            "1080p",
            "720p",
            "480p",
            "360p",
            "160p",
            "audio_only"
    };

    public static final String[] PRESET_LABELS = {
            "自動 (Auto)",
            "最高画質 (ソース)",
            "1080p",
            "720p",
            "480p",
            "360p",
            "160p",
            "音声のみ"
    };

    public enum NetworkType {
        WIFI,
        MOBILE
    }

    public interface Listener {
        void onNetworkQualityChanged(NetworkType type, String preset);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final CopyOnWriteArrayList<Runnable> AUDIO_ONLY_LISTENERS = new CopyOnWriteArrayList<>();
    private static final ConcurrentHashMap<Class<?>, Field> IVS_FIELD_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Class<?>, Method> WRAPPER_QUALITY_METHOD_CACHE = new ConcurrentHashMap<>();
    private static final ThreadLocal<Boolean> INTERNAL_QUALITY_APPLY = new ThreadLocal<>();

    private static volatile boolean initialized;
    private static volatile NetworkType lastDispatchedNetwork;
    private static volatile WeakReference<Object> lastNativeController = new WeakReference<>(null);
    private static volatile WeakReference<Object> lastNativeWrapper = new WeakReference<>(null);
    private static volatile WeakReference<Object> lastNativeIvsPlayer = new WeakReference<>(null);
    private static volatile WeakReference<Object> lastRnPlayerView = new WeakReference<>(null);
    private static volatile WeakReference<Object> lastPortalIvsPlayer = new WeakReference<>(null);
    private static volatile String lastLoadedStreamKey;
    private static volatile String lastRnLoadedUrl;
    private static volatile boolean pendingStreamStartApply;
    private static volatile boolean pendingRnStreamStartApply;
    private static volatile long lastRnAutoAppliedAtMs;
    private static volatile boolean rnStartupGuardConsumed;
    private static volatile String lastPortalAppliedKey;
    private static volatile boolean manualOverrideActive;
    private static volatile long lastManualSelectAtMs;
    private static volatile boolean manualAudioOnly;
    private static volatile boolean cachedAudioOnlyActive;
    private static volatile String savedQualityBeforeAudioOnly;

    private static final Runnable CHECK_NET_DEBOUNCED = () -> evaluateAndDispatchNetworkChange(true);

    private NetworkQualityManager() {}

    public static void init(Context context) {
        if (context == null) return;
        Context appCtx = context.getApplicationContext();
        synchronized (NetworkQualityManager.class) {
            if (initialized) return;
            initialized = true;
            lastDispatchedNetwork = detectNetworkType(appCtx);
            registerCallbacks(appCtx);
        }
    }

    public static void onActivityResumed() {
        ensureInitialized();
        if (!isEnabled()) return;
        MAIN.postDelayed(() -> evaluateAndDispatchNetworkChange(true), 250L);
    }

    public static void addListener(Listener listener) {
        if (listener == null) return;
        ensureInitialized();
        LISTENERS.addIfAbsent(listener);
    }

    public static void removeListener(Listener listener) {
        if (listener == null) return;
        LISTENERS.remove(listener);
    }

    public static void addAudioOnlyListener(Runnable listener) {
        if (listener == null) return;
        AUDIO_ONLY_LISTENERS.addIfAbsent(listener);
    }

    public static void removeAudioOnlyListener(Runnable listener) {
        if (listener == null) return;
        AUDIO_ONLY_LISTENERS.remove(listener);
    }

    public static boolean isNativeAudioOnlyActive() {
        return manualAudioOnly || cachedAudioOnlyActive;
    }

    /** Queries the live IVS MediaPlayer rendition to see whether Audio-Only is currently active. */
    public static boolean checkNativeAudioOnlyLive() {
        Object ivs = resolveActiveNativeIvs();
        if (ivs == null) return manualAudioOnly || cachedAudioOnlyActive;
        Object cur = readCurrentQuality(ivs);
        if (cur == null) return manualAudioOnly || cachedAudioOnlyActive;
        boolean audio = isAudioOnlyQualityObject(cur);
        updateCachedAudioOnly(audio);
        return audio;
    }

    public static void setManualAudioOnly(boolean active) {
        manualAudioOnly = active;
        updateCachedAudioOnly(active);
    }

    /**
     * Directly switches Twitch's native player wrapper + IVS MediaPlayer between Audio-Only
     * and video playback, showing a brief confirmation snackbar.
     */
    public static boolean toggleNativeAudioOnlyDirect(Activity activity) {
        ensureInitialized();
        Object wrapper = lastNativeWrapper.get();
        Object ivs = resolveActiveNativeIvs();
        if (ivs == null && wrapper == null) {
            if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                TwitchUi.showSnackbar(activity, "プレイヤーの準備ができていません", null, 1800L);
            }
            return false;
        }

        boolean currentlyAudio = checkNativeAudioOnlyLive();
        if (!currentlyAudio) {
            if (ivs != null) {
                Boolean autoMode = isAutoQualityEnabled(ivs);
                if (Boolean.TRUE.equals(autoMode)) {
                    savedQualityBeforeAudioOnly = "auto";
                } else {
                    Object cur = readCurrentQuality(ivs);
                    String curName = cur == null ? null : invokeString(cur, "getName");
                    int curH = cur == null ? 0 : invokeInt(cur, "getHeight");
                    savedQualityBeforeAudioOnly = normalizeSavedQuality(curName, curH);
                }
            }
            manualAudioOnly = true;
            String applied = ivs != null
                    ? applyQualityToNativeAndIvs(wrapper, ivs, "audio_only")
                    : (invokeWrapperQualitySetter(wrapper, "audio_only") ? "audio_only" : null);
            boolean ok = applied != null || invokeWrapperQualitySetter(wrapper, "audio_only");
            if (ok) {
                updateCachedAudioOnly(true);
                Log.i(TAG, "Switched native player to Audio-Only (background playback)");
                if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                    TwitchUi.showSnackbar(activity, "バックグラウンド再生（音声のみ）に切り替えました", null, 2200L);
                }
            } else {
                manualAudioOnly = false;
                if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                    TwitchUi.showSnackbar(activity, "音声のみへの切り替えに失敗しました", null, 2000L);
                }
            }
            return ok;
        } else {
            manualAudioOnly = false;
            String target = savedQualityBeforeAudioOnly;
            if (target == null || target.isEmpty() || "audio_only".equals(target)) {
                String autoPreset = isEnabled() ? currentPreset() : "auto";
                target = "audio_only".equals(autoPreset) ? "auto" : autoPreset;
            }
            String applied = ivs != null
                    ? applyQualityToNativeAndIvs(wrapper, ivs, target)
                    : (invokeWrapperQualitySetter(wrapper, target) ? target : null);
            boolean ok = applied != null || invokeWrapperQualitySetter(wrapper, target);
            if (ok) {
                updateCachedAudioOnly(false);
                Log.i(TAG, "Restored native player video playback (target=" + target + ")");
                if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                    TwitchUi.showSnackbar(activity, "映像再生に戻しました", null, 2000L);
                }
            }
            return ok;
        }
    }

    private static String normalizeSavedQuality(String curName, int curHeight) {
        if (curName != null) {
            String lower = curName.toLowerCase(Locale.ROOT);
            if (lower.contains("audio")) return "auto";
            if (lower.contains("1080")) return "1080p";
            if (lower.contains("720")) return "720p";
            if (lower.contains("480")) return "480p";
            if (lower.contains("360")) return "360p";
            if (lower.contains("160")) return "160p";
        }
        if (curHeight >= 1000) return "1080p";
        if (curHeight >= 700) return "720p";
        if (curHeight >= 450) return "480p";
        if (curHeight >= 300) return "360p";
        if (curHeight > 0) return "160p";
        return "auto";
    }

    private static Object resolveActiveNativeIvs() {
        Object ivs = lastNativeIvsPlayer.get();
        Object wrapper = lastNativeWrapper.get();
        if (wrapper != null) {
            ResolvedNative refreshed = resolveNativeIvs(wrapper);
            if (refreshed != null && refreshed.ivsPlayer != null) {
                ivs = refreshed.ivsPlayer;
                lastNativeIvsPlayer = new WeakReference<>(ivs);
            }
        }
        return ivs;
    }

    private static boolean isAudioOnlyQualityObject(Object qualityObj) {
        if (qualityObj == null) return false;
        String name = invokeString(qualityObj, "getName");
        if (name != null && name.toLowerCase(Locale.ROOT).contains("audio")) return true;
        int height = invokeInt(qualityObj, "getHeight");
        return height <= 0;
    }

    private static void updateCachedAudioOnly(boolean active) {
        if (cachedAudioOnlyActive == active) return;
        cachedAudioOnlyActive = active;
        MAIN.post(() -> {
            for (Runnable r : AUDIO_ONLY_LISTENERS) {
                try { r.run(); } catch (Throwable ignored) {}
            }
        });
    }

    public static boolean isEnabled() {
        return Settings.AUTO_NETWORK_QUALITY.get();
    }

    public static NetworkType currentNetworkType() {
        ensureInitialized();
        Context ctx = Utils.getContext();
        return ctx != null ? detectNetworkType(ctx) : (lastDispatchedNetwork != null ? lastDispatchedNetwork : NetworkType.WIFI);
    }

    public static String currentPreset() {
        return presetFor(currentNetworkType());
    }

    public static String presetFor(NetworkType type) {
        String raw = (type == NetworkType.MOBILE ? Settings.MOBILE_QUALITY : Settings.WIFI_QUALITY).get();
        return normalizePreset(raw);
    }

    public static String labelForPreset(String preset) {
        return PRESET_LABELS[indexForPreset(preset)];
    }

    public static int indexForPreset(String preset) {
        String norm = normalizePreset(preset);
        for (int i = 0; i < PRESET_VALUES.length; i++) {
            if (PRESET_VALUES[i].equals(norm)) return i;
        }
        return 0;
    }

    public static String normalizePreset(String raw) {
        if (raw == null) return "auto";
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        for (String v : PRESET_VALUES) {
            if (v.equals(lower)) return v;
        }
        return "auto";
    }

    /** Called when user updates auto-network quality toggle or Wi-Fi/Mobile presets in settings. */
    public static void onSettingsChanged() {
        ensureInitialized();
        if (!isEnabled()) return;
        MAIN.post(() -> {
            manualOverrideActive = false;
            NetworkType type = currentNetworkType();
            lastDispatchedNetwork = type;
            applyToAllActivePlayers(type, presetFor(type), false);
        });
    }

    /** Registers Twitch's native player controller ({@code Lsl2;}) so its quality label ({@code Lsl2.v}) stays synced. */
    public static void registerNativeController(Object lsl2Controller) {
        if (lsl2Controller != null) {
            lastNativeController = new WeakReference<>(lsl2Controller);
        }
    }

    /**
     * Hooked from Twitch 31.3.1's manual quality pickers ({@code Liuz;->R}, {@code Lp090;->X0},
     * {@code Lmq70;->j2}). Preserves the user's manual selection until the next stream load or
     * Mobile <-> Wi-Fi network switch.
     */
    public static void onUserManualQualitySelected(String qualityName) {
        if (Boolean.TRUE.equals(INTERNAL_QUALITY_APPLY.get())) return;
        if (NativeAudioModeController.isInternalModeSwitch()) return;
        manualOverrideActive = true;
        pendingStreamStartApply = false;
        lastManualSelectAtMs = SystemClock.uptimeMillis();
        if (qualityName != null) {
            String lower = qualityName.trim().toLowerCase(Locale.ROOT);
            boolean isAudio = lower.contains("audio");
            manualAudioOnly = isAudio;
            updateCachedAudioOnly(isAudio);
            syncTwitchQualityLabel(qualityName);
        }
        Log.i(TAG, "User manually selected quality=" + qualityName + "; preserving until next stream or network switch");
    }

    /**
     * Trigger 1 (pre-playback): direct verified hook from {@code Lska;->c0(Lvgs;Lsvt;)V}.
     * Arms a single auto-quality apply before playback starts for genuinely new streams, while
     * preserving manual quality selections when Twitch reloads the same stream for a manual switch.
     */
    public static void onSkaStreamLoad(Object skaWrapper, Object ivsMediaPlayer, Object svtMetadata) {
        ensureInitialized();
        if (skaWrapper != null) {
            lastNativeWrapper = new WeakReference<>(skaWrapper);
            try { BackgroundAudioPlayer.registerNativeSka(skaWrapper); } catch (Throwable ignored) {}
        }
        if (ivsMediaPlayer != null) {
            lastNativeIvsPlayer = new WeakReference<>(ivsMediaPlayer);
        }
        try { app.morphe.extension.ads.BlockAdsPatch.onSkaMetadataLoaded(skaWrapper, ivsMediaPlayer, svtMetadata); } catch (Throwable ignored) {}

        String streamKey = buildStreamKey(svtMetadata);
        boolean sameStream = streamKey != null && streamKey.equals(lastLoadedStreamKey);
        boolean isManualReload = manualOverrideActive
                && (sameStream || (SystemClock.uptimeMillis() - lastManualSelectAtMs) < MANUAL_RELOAD_WINDOW_MS);
        if (isManualReload) {
            // Preserve the user's manual quality selection across Twitch's same-stream reload.
            pendingStreamStartApply = false;
            return;
        }

        lastLoadedStreamKey = streamKey;
        manualOverrideActive = false;
        manualAudioOnly = false;
        updateCachedAudioOnly(false);
        pendingStreamStartApply = true;
        lastDispatchedNetwork = currentNetworkType();
    }

    /** Backwards-compatible overload. */
    public static void onSkaStreamLoad(Object skaWrapper, Object ivsMediaPlayer) {
        onSkaStreamLoad(skaWrapper, ivsMediaPlayer, null);
    }

    /**
     * Trigger 1 execution: direct verified hook from {@code Ltv/twitch/android/shared/player/core/a;->onStateChanged}
     * on IVS {@code READY} right after Twitch parses qualities and right before {@code Player.play()}.
     */
    public static void onSkaReady(Object skaWrapper, Object ivsMediaPlayer) {
        ensureInitialized();
        if (skaWrapper != null) {
            lastNativeWrapper = new WeakReference<>(skaWrapper);
            try { BackgroundAudioPlayer.registerNativeSka(skaWrapper); } catch (Throwable ignored) {}
        }
        if (ivsMediaPlayer != null) {
            lastNativeIvsPlayer = new WeakReference<>(ivsMediaPlayer);
        }
        if (app.morphe.extension.ads.BlockAdsPatch.isNativePlaybackSuppressed()) {
            MAIN.post(app.morphe.extension.ads.BlockAdsPatch::enforceNativeSuppressionNow);
            return;
        }
        if (!isEnabled() || manualOverrideActive || manualAudioOnly
                || NativeAudioModeController.isNativeAudioOnlyActive()
                || !pendingStreamStartApply) return;
        applyEventDrivenQuality(skaWrapper, ivsMediaPlayer, "READY");
    }

    /**
     * Intercepts Vertical / Compose Theatre's automatic quality restoration calls in
     * {@code Lmq70;-><init>} and {@code Lcq70;->emit(Lurt)}. Without this interception,
     * {@code Lcq70} runs asynchronously right after {@code onSkaReady} and overwrites the
     * mobile/Wi-Fi quality preset with Twitch's saved {@code Lv280} preference (e.g. "auto"/1080p).
     */
    public static void interceptLmq70AutoQuality(Object skaWrapper, String twitchSavedQuality, boolean force) {
        ensureInitialized();
        Object ivs = null;
        if (skaWrapper != null) {
            lastNativeWrapper = new WeakReference<>(skaWrapper);
            try { BackgroundAudioPlayer.registerNativeSka(skaWrapper); } catch (Throwable ignored) {}
            ResolvedNative resolved = resolveNativeIvs(skaWrapper);
            if (resolved != null && resolved.ivsPlayer != null) {
                ivs = resolved.ivsPlayer;
                lastNativeIvsPlayer = new WeakReference<>(ivs);
            }
        }
        if (!isEnabled() || manualOverrideActive || manualAudioOnly) {
            invokeWrapperQualitySetter(skaWrapper, twitchSavedQuality, force);
            return;
        }
        clearSkaPendingQuality(skaWrapper);
        if (ivs != null) {
            NetworkType net = currentNetworkType();
            lastDispatchedNetwork = net;
            String preset = presetFor(net);
            String applied = applyQualityToNativeAndIvs(skaWrapper, ivs, preset);
            if (applied != null) {
                pendingStreamStartApply = false;
                Log.i(TAG, "Blocked Lmq70/Lcq70 saved-quality overwrite (" + twitchSavedQuality
                        + "); kept " + applied + " (preset=" + preset + ", network=" + net + ")");
                return;
            }
        }
        pendingStreamStartApply = true;
    }

    private static void clearSkaPendingQuality(Object skaWrapper) {
        if (skaWrapper == null) return;
        try {
            Field f = skaWrapper.getClass().getDeclaredField("E");
            if (f.getType() == String.class) {
                f.setAccessible(true);
                f.set(skaWrapper, null);
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Trigger 1 (pre-playback) for React Native Theatre ({@code TwitchIVSPlayerView.maybeLoad}).
     */
    public static void onRnPlayerLoad(Object rnPlayerView, String url) {
        ensureInitialized();
        if (rnPlayerView != null) {
            lastRnPlayerView = new WeakReference<>(rnPlayerView);
        }
        boolean sameUrl = url != null && !url.isEmpty() && url.equals(lastRnLoadedUrl);
        boolean isManualReload = manualOverrideActive
                && (sameUrl || (SystemClock.uptimeMillis() - lastManualSelectAtMs) < MANUAL_RELOAD_WINDOW_MS);
        if (isManualReload) {
            pendingRnStreamStartApply = false;
            return;
        }
        lastRnLoadedUrl = url;
        manualOverrideActive = false;
        manualAudioOnly = false;
        updateCachedAudioOnly(false);
        pendingRnStreamStartApply = true;
        rnStartupGuardConsumed = false;
        lastDispatchedNetwork = currentNetworkType();
    }

    /**
     * Trigger 1 execution for React Native Theatre ({@code TwitchIVSPlayerView.handleStateChanged(READY)}),
     * invoked right before {@code playbackIntent.onReady(player)} and {@code playerController.emitQualities()}.
     */
    public static void onRnPlayerReady(Object rnPlayerView, Object ivsPlayer) {
        ensureInitialized();
        if (rnPlayerView != null) {
            lastRnPlayerView = new WeakReference<>(rnPlayerView);
        }
        if (!isEnabled() || manualOverrideActive || manualAudioOnly || !pendingRnStreamStartApply) return;
        NetworkType net = currentNetworkType();
        lastDispatchedNetwork = net;
        String preset = presetFor(net);
        String applied = applyQualityToRnPlayerView(rnPlayerView, ivsPlayer, preset);
        if (applied != null) {
            pendingRnStreamStartApply = false;
            lastRnAutoAppliedAtMs = SystemClock.uptimeMillis();
            rnStartupGuardConsumed = false;
            Log.i(TAG, "Applied RN stream quality (READY): " + applied
                    + " (preset=" + preset + ", network=" + net + ")");
        }
    }

    /**
     * Intercepts {@code TwitchIVSPlayerView.setQuality} and {@code setAutoQuality}.
     * Allows our own internal apply, suppresses a single automatic RN JS startup restore within
     * {@link #RN_STARTUP_GUARD_MS} of {@code onRnPlayerReady}, and preserves genuine user manual
     * selections until the next stream load or Mobile <-> Wi-Fi switch.
     */
    public static boolean shouldAllowRnQualityCommand(Object rnPlayerView, String qualityName) {
        if (Boolean.TRUE.equals(INTERNAL_QUALITY_APPLY.get())) return true;
        if (rnPlayerView != null) {
            lastRnPlayerView = new WeakReference<>(rnPlayerView);
        }
        if (isEnabled() && !manualOverrideActive && !rnStartupGuardConsumed
                && (SystemClock.uptimeMillis() - lastRnAutoAppliedAtMs) < RN_STARTUP_GUARD_MS) {
            rnStartupGuardConsumed = true;
            Log.i(TAG, "Suppressed RN JS startup quality restore (" + qualityName + ")");
            return false;
        }
        onUserManualQualitySelected(qualityName);
        return true;
    }

    /**
     * Trigger 1 (pre-playback) for Portal / Discovery Feed IVS players ({@code Lnzq.onStateChanged}).
     * Applies the current network preset once per stream URL on READY/PLAYING.
     */
    public static void onPortalPlayerStateChanged(Object nzqListener, Object playerState) {
        if (nzqListener == null || playerState == null) return;
        String stateName = playerState.toString();
        if (!"READY".equals(stateName) && !"PLAYING".equals(stateName)) return;
        ensureInitialized();
        try {
            Field idField = nzqListener.getClass().getDeclaredField("a");
            Field vmField = nzqListener.getClass().getDeclaredField("b");
            idField.setAccessible(true);
            vmField.setAccessible(true);
            String playerId = (String) idField.get(nzqListener);
            Object qzq = vmField.get(nzqListener);
            if (playerId == null || qzq == null) return;
            Field storeField = qzq.getClass().getDeclaredField("a");
            storeField.setAccessible(true);
            Object yqt = storeField.get(qzq);
            if (yqt == null) return;
            Method getEntry = yqt.getClass().getMethod("c", String.class);
            Object xqt = getEntry.invoke(yqt, playerId);
            if (xqt == null) return;
            Field mpField = xqt.getClass().getDeclaredField("b");
            Field urlField = xqt.getClass().getDeclaredField("e");
            mpField.setAccessible(true);
            urlField.setAccessible(true);
            Object ivs = mpField.get(xqt);
            Object urlObj = urlField.get(xqt);
            if (ivs == null) return;
            lastPortalIvsPlayer = new WeakReference<>(ivs);
            if (!isEnabled() || manualAudioOnly) return;
            String key = System.identityHashCode(ivs) + "|" + (urlObj == null ? playerId : urlObj.toString());
            if (key.equals(lastPortalAppliedKey)) return;
            NetworkType net = currentNetworkType();
            lastDispatchedNetwork = net;
            String preset = presetFor(net);
            String applied = applyQualityInternal(null, ivs, preset, 0);
            if (applied != null) {
                lastPortalAppliedKey = key;
                Log.i(TAG, "Applied Portal stream quality (" + stateName + "): " + applied
                        + " (preset=" + preset + ", network=" + net + ")");
            }
        } catch (Throwable ignored) {}
    }

    private static String applyQualityToRnPlayerView(Object rnPlayerView, Object ivsPlayer, String preset) {
        Object ivs = ivsPlayer;
        if (ivs == null && rnPlayerView != null) {
            try {
                Method getPlayer = rnPlayerView.getClass().getMethod("getPlayer");
                ivs = getPlayer.invoke(rnPlayerView);
            } catch (Throwable ignored) {}
        }
        if (ivs == null) return null;
        String applied;
        INTERNAL_QUALITY_APPLY.set(Boolean.TRUE);
        try {
            applied = applyQualityInternal(null, ivs, preset, 0);
            if (applied != null && rnPlayerView != null) {
                try {
                    Field ctrlField = rnPlayerView.getClass().getDeclaredField("playerController");
                    ctrlField.setAccessible(true);
                    Object ctrl = ctrlField.get(rnPlayerView);
                    if (ctrl != null) {
                        Method emit = ctrl.getClass().getMethod("emitQualities");
                        emit.invoke(ctrl);
                        try {
                            Method emitStats = ctrl.getClass().getMethod("emitStats");
                            emitStats.invoke(ctrl);
                        } catch (Throwable ignored) {}
                    }
                } catch (Throwable ignored) {}
            }
        } finally {
            INTERNAL_QUALITY_APPLY.remove();
        }
        if (applied != null) {
            boolean isAudio = "audio_only".equals(normalizePreset(preset))
                    || applied.toLowerCase(Locale.ROOT).contains("audio")
                    || applied.contains("音声のみ");
            updateCachedAudioOnly(isAudio);
        }
        return applied;
    }

    /**
     * Direct verified hook from {@code Lska;->p(Lmnt;)V} on wrapper state transitions.
     */
    public static void onSkaStateChanged(Object skaWrapper, Object mntState) {
        if (skaWrapper != null) {
            lastNativeWrapper = new WeakReference<>(skaWrapper);
            try { BackgroundAudioPlayer.registerNativeSka(skaWrapper); } catch (Throwable ignored) {}
        }
        String stateName = mntState == null ? "" : mntState.toString();
        if ("STOPPED".equals(stateName)) {
            // Stream closed completely; reopening the same channel later counts as a fresh playback start.
            lastLoadedStreamKey = null;
            return;
        }
        if ("PLAYING".equals(stateName)) {
            if (app.morphe.extension.ads.BlockAdsPatch.isNativePlaybackSuppressed()) {
                app.morphe.extension.ads.BlockAdsPatch.enforceNativeSuppressionNow();
                return;
            }
            try { BackgroundAudioPlayer.onNativeSkaPlaying(); } catch (Throwable ignored) {}
            ensureInitialized();
            // Fallback only if qualities were not yet populated at READY.
            if (isEnabled() && !manualOverrideActive && !manualAudioOnly
                    && !NativeAudioModeController.isNativeAudioOnlyActive()
                    && pendingStreamStartApply) {
                Object ivs = resolveActiveNativeIvs();
                applyEventDrivenQuality(skaWrapper, ivs, "PLAYING");
            }
        }
    }

    private static void applyEventDrivenQuality(Object wrapper, Object ivs, String triggerState) {
        if (ivs == null) return;
        NetworkType net = currentNetworkType();
        lastDispatchedNetwork = net;
        String preset = presetFor(net);
        String applied = applyQualityToNativeAndIvs(wrapper, ivs, preset);
        if (applied != null) {
            pendingStreamStartApply = false;
            Log.i(TAG, "Applied native stream quality (" + triggerState + "): " + applied
                    + " (preset=" + preset + ", network=" + net + ")");
        }
    }

    private static String buildStreamKey(Object svtMetadata) {
        if (svtMetadata == null) return null;
        try {
            Object mode = svtMetadata.getClass().getMethod("e").invoke(svtMetadata);
            Object chan = svtMetadata.getClass().getMethod("d").invoke(svtMetadata);
            Object id = svtMetadata.getClass().getMethod("b").invoke(svtMetadata);
            String m = mode == null ? "" : mode.toString();
            String c = chan == null ? "" : chan.toString().trim().toLowerCase(Locale.ROOT);
            String i = id == null ? "" : id.toString();
            if (m.isEmpty() && c.isEmpty() && i.isEmpty()) return null;
            return m + "|" + c + "|" + i;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Legacy hook kept for ABI compatibility (no longer starts polling loops). */
    public static void onNewNativeStreamUri() {
        ensureInitialized();
    }

    /** Legacy hook kept for ABI compatibility (event-driven {@code onSkaReady}/{@code onSkaStateChanged} handles startup). */
    public static void onNativePlayerPlaying() {
        ensureInitialized();
    }

    /**
     * Called from {@code BlockAdsPatch.onPlayerEvent(player, ...)} to keep handles bound without
     * ever triggering quality overrides during playback.
     */
    public static void onNativePlayerEvent(Object playerWrapper) {
        if (playerWrapper == null) return;
        ensureInitialized();
        bindNativeCandidateInternal(playerWrapper);
    }

    /** Called from {@code NativeReloadViews.install} and {@code NativeReloadAction.bind}. */
    public static void bindNativeReloadCandidate(Object candidate) {
        if (candidate == null) return;
        ensureInitialized();
        Object unwrapped = candidate;
        try {
            if (candidate instanceof NativeReloadOwner owner) {
                Object inner = owner.reloadControlsOwner();
                if (inner != null) unwrapped = inner;
            }
        } catch (Throwable ignored) {}
        bindNativeCandidateInternal(unwrapped);
    }

    /** Legacy hook if {@code MediaPlayer.preload} is ever invoked directly. */
    public static void onNativePlayerLoad(Object ivsMediaPlayer) {
        if (ivsMediaPlayer == null) return;
        ensureInitialized();
        bindNativeCandidateInternal(ivsMediaPlayer);
    }

    private static void bindNativeCandidateInternal(Object candidate) {
        ResolvedNative resolved = resolveNativeIvs(candidate);
        if (resolved == null || resolved.ivsPlayer == null) return;
        if (resolved.wrapper != null) {
            lastNativeWrapper = new WeakReference<>(resolved.wrapper);
        }
        lastNativeIvsPlayer = new WeakReference<>(resolved.ivsPlayer);
    }

    /**
     * Applies a quality preset to any Amazon IVS Player/MediaPlayer instance.
     */
    public static String applyQualityToIvsPlayer(Object ivsPlayer, String preset, int capMaxHeight) {
        return applyQualityInternal(null, ivsPlayer, preset, capMaxHeight);
    }

    private static String applyQualityToNativeAndIvs(Object wrapper, Object ivsPlayer, String preset) {
        String applied = applyQualityInternal(wrapper, ivsPlayer, preset, 0);
        if (applied != null) {
            boolean isAuto = "auto".equals(normalizePreset(preset)) || "Auto".equalsIgnoreCase(applied);
            syncTwitchQualityLabel(isAuto ? "auto" : applied);
            boolean isAudio = "audio_only".equals(normalizePreset(preset))
                    || applied.toLowerCase(Locale.ROOT).contains("audio")
                    || applied.contains("音声のみ");
            updateCachedAudioOnly(isAudio);
        }
        return applied;
    }

    /**
     * Synchronizes Twitch's own controller quality label field ({@code Lsl2.v:Ljava/lang/String;})
     * so Twitch's VideoStats {@code Quality} display and options gear menu match the applied quality.
     */
    private static void syncTwitchQualityLabel(String qualityName) {
        if (qualityName == null || qualityName.isEmpty()) return;
        Object controller = lastNativeController.get();
        if (controller == null) return;
        try {
            for (Class<?> c = controller.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    Field f = c.getDeclaredField("v");
                    if (f.getType() == String.class) {
                        f.setAccessible(true);
                        f.set(controller, qualityName);
                        return;
                    }
                } catch (NoSuchFieldException ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    private static String applyQualityInternal(Object wrapper, Object ivsPlayer, String preset, int capMaxHeight) {
        if (ivsPlayer == null) return null;
        String norm = normalizePreset(preset);
        try {
            Class<?> cls = ivsPlayer.getClass();
            Method getQualities = findMethod(cls, "getQualities");
            if (getQualities == null) return null;
            Object raw = getQualities.invoke(ivsPlayer);
            if (!(raw instanceof Collection<?> col) || col.isEmpty()) return null;

            List<IvsQuality> all = new ArrayList<>(col.size());
            List<IvsQuality> videoOnly = new ArrayList<>(col.size());
            IvsQuality audioOnly = null;

            for (Object q : col) {
                if (q == null) continue;
                String name = invokeString(q, "getName");
                int height = invokeInt(q, "getHeight");
                int bitrate = invokeInt(q, "getBitrate");
                String safeName = name == null ? "" : name;
                String label = !safeName.isEmpty()
                        ? safeName
                        : (height > 0 ? height + "p" : "音声のみ");
                IvsQuality item = new IvsQuality(q, safeName, label, height, bitrate);
                all.add(item);

                String lowerName = safeName.toLowerCase(Locale.ROOT);
                if (lowerName.contains("audio") || height <= 0) {
                    if (audioOnly == null || item.bitrate < audioOnly.bitrate) {
                        audioOnly = item;
                    }
                } else {
                    videoOnly.add(item);
                }
            }

            videoOnly.sort((a, b) -> {
                if (b.height != a.height) return Integer.compare(b.height, a.height);
                return Integer.compare(b.bitrate, a.bitrate);
            });

            Method setAutoQuality = findMethod(cls, "setAutoQualityMode", boolean.class);
            Method setQuality = findSingleArgMethod(cls, "setQuality");
            if (setQuality == null) return null;

            if ("auto".equals(norm)) {
                if (capMaxHeight > 0 && !videoOnly.isEmpty()) {
                    IvsQuality capped = pickMaxHeight(videoOnly, capMaxHeight);
                    return commitQuality(wrapper, ivsPlayer, setAutoQuality, setQuality, capped);
                }
                if (Boolean.TRUE.equals(isAutoQualityEnabled(ivsPlayer))) {
                    return "Auto";
                }
                boolean wrapperHandled = invokeWrapperQualitySetter(wrapper, "auto");
                if (wrapperHandled && Boolean.TRUE.equals(isAutoQualityEnabled(ivsPlayer))) {
                    return "Auto";
                }
                if (setAutoQuality != null) {
                    setAutoQuality.invoke(ivsPlayer, Boolean.TRUE);
                    return "Auto";
                }
                return wrapperHandled ? "Auto" : null;
            }

            if ("audio_only".equals(norm)) {
                IvsQuality chosen = audioOnly != null
                        ? audioOnly
                        : (!videoOnly.isEmpty() ? videoOnly.get(videoOnly.size() - 1) : all.get(0));
                return commitQuality(wrapper, ivsPlayer, setAutoQuality, setQuality, chosen);
            }

            if (videoOnly.isEmpty()) {
                return commitQuality(wrapper, ivsPlayer, setAutoQuality, setQuality, all.get(0));
            }

            if ("source".equals(norm)) {
                IvsQuality chosen = capMaxHeight > 0
                        ? pickMaxHeight(videoOnly, capMaxHeight)
                        : videoOnly.get(0);
                return commitQuality(wrapper, ivsPlayer, setAutoQuality, setQuality, chosen);
            }

            int targetH = parseHeightPreset(norm);
            if (targetH <= 0) {
                if (Boolean.TRUE.equals(isAutoQualityEnabled(ivsPlayer))) {
                    return "Auto";
                }
                boolean wrapperHandled = invokeWrapperQualitySetter(wrapper, "auto");
                if (wrapperHandled && Boolean.TRUE.equals(isAutoQualityEnabled(ivsPlayer))) {
                    return "Auto";
                }
                if (setAutoQuality != null) {
                    setAutoQuality.invoke(ivsPlayer, Boolean.TRUE);
                    return "Auto";
                }
                return wrapperHandled ? "Auto" : null;
            }
            int effectiveMax = capMaxHeight > 0 ? Math.min(targetH, capMaxHeight) : targetH;
            IvsQuality chosen = pickMaxHeight(videoOnly, effectiveMax);
            return commitQuality(wrapper, ivsPlayer, setAutoQuality, setQuality, chosen);
        } catch (Throwable t) {
            Log.w(TAG, "applyQualityInternal failed: " + t.getMessage());
            return null;
        }
    }

    private static IvsQuality pickMaxHeight(List<IvsQuality> sortedDescVideo, int maxHeight) {
        for (IvsQuality q : sortedDescVideo) {
            if (q.height > 0 && q.height <= maxHeight) {
                return q;
            }
        }
        return sortedDescVideo.get(sortedDescVideo.size() - 1);
    }

    private static String commitQuality(Object wrapper, Object ivsPlayer,
                                        Method setAutoQuality, Method setQuality,
                                        IvsQuality chosen) throws Exception {
        if (chosen == null) return null;
        // Skip completely if IVS is already locked onto the exact target quality (prevents double load / rebuffer).
        if (isAlreadyAtTargetQuality(ivsPlayer, chosen)) {
            return chosen.label;
        }
        if (!chosen.name.isEmpty()) {
            boolean wrapperUpdated = invokeWrapperQualitySetter(wrapper, chosen.name);
            if (wrapperUpdated && isAlreadyAtTargetQuality(ivsPlayer, chosen)) {
                return chosen.label;
            }
        }
        if (setAutoQuality != null) {
            try { setAutoQuality.invoke(ivsPlayer, Boolean.FALSE); } catch (Throwable ignored) {}
        }
        setQuality.invoke(ivsPlayer, chosen.raw);
        return chosen.label;
    }

    private static boolean isAlreadyAtTargetQuality(Object ivsPlayer, IvsQuality chosen) {
        if (ivsPlayer == null || chosen == null) return false;
        Boolean autoMode = isAutoQualityEnabled(ivsPlayer);
        if (Boolean.TRUE.equals(autoMode)) return false;
        Object current = readCurrentQuality(ivsPlayer);
        return matchesQuality(current, chosen);
    }

    private static Boolean isAutoQualityEnabled(Object ivsPlayer) {
        try {
            Method m = findMethod(ivsPlayer.getClass(), "isAutoQualityMode");
            if (m == null) return null;
            Object v = m.invoke(ivsPlayer);
            return v instanceof Boolean b ? b : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object readCurrentQuality(Object ivsPlayer) {
        try {
            Method m = findMethod(ivsPlayer.getClass(), "getQuality");
            return m == null ? null : m.invoke(ivsPlayer);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean matchesQuality(Object currentRaw, IvsQuality target) {
        if (currentRaw == null || target == null) return false;
        if (currentRaw == target.raw || currentRaw.equals(target.raw)) return true;
        String curName = invokeString(currentRaw, "getName");
        if (curName != null && !curName.isEmpty() && curName.equalsIgnoreCase(target.name)) {
            return true;
        }
        int curHeight = invokeInt(currentRaw, "getHeight");
        int curBitrate = invokeInt(currentRaw, "getBitrate");
        return curHeight > 0 && curHeight == target.height && (target.bitrate <= 0 || curBitrate == target.bitrate);
    }

    /**
     * Updates Twitch's own wrapper quality state via its unique {@code (String, boolean)V} method
     * so Twitch's UI gear menu and presenter state stay synchronized and never revert IVS quality.
     */
    private static boolean invokeWrapperQualitySetter(Object wrapper, String qualityName) {
        return invokeWrapperQualitySetter(wrapper, qualityName, false);
    }

    private static boolean invokeWrapperQualitySetter(Object wrapper, String qualityName, boolean force) {
        if (wrapper == null || qualityName == null || qualityName.isEmpty()) return false;
        try {
            Class<?> cls = wrapper.getClass();
            Method setter = WRAPPER_QUALITY_METHOD_CACHE.get(cls);
            if (setter == null && !WRAPPER_QUALITY_METHOD_CACHE.containsKey(cls)) {
                Method found = findUniqueWrapperQualityMethod(cls);
                if (found != null) {
                    WRAPPER_QUALITY_METHOD_CACHE.put(cls, found);
                    setter = found;
                }
            }
            if (setter != null) {
                INTERNAL_QUALITY_APPLY.set(Boolean.TRUE);
                try {
                    setter.invoke(wrapper, qualityName, Boolean.valueOf(force));
                } finally {
                    INTERNAL_QUALITY_APPLY.remove();
                }
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static Method findUniqueWrapperQualityMethod(Class<?> startClass) {
        List<Method> matches = new ArrayList<>(2);
        for (Class<?> c = startClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers())) continue;
                if (m.getReturnType() != void.class) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 2 && p[0] == String.class && p[1] == boolean.class) {
                    m.setAccessible(true);
                    matches.add(m);
                }
            }
            if (!matches.isEmpty()) break;
        }
        return matches.size() == 1 ? matches.get(0) : null;
    }

    private static ResolvedNative resolveNativeIvs(Object candidate) {
        if (candidate == null) return null;
        if (candidate.getClass().getName().startsWith(IVS_PKG)) {
            return new ResolvedNative(null, candidate);
        }
        // Depth 1: candidate is Twitch's IVS wrapper holding a MediaPlayer field directly.
        Object directIvs = readIvsField(candidate);
        if (directIvs != null) {
            return new ResolvedNative(candidate, directIvs);
        }
        // Depth 2–3: candidate is VerticalTheatre VM / controller -> player -> wrapper -> MediaPlayer.
        try {
            for (Class<?> c = candidate.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    String tn = f.getType().getName();
                    if (tn.startsWith("java.") || tn.startsWith("android.") || f.getType().isPrimitive()) continue;
                    f.setAccessible(true);
                    Object child = f.get(candidate);
                    if (child == null) continue;
                    Object ivs1 = readIvsField(child);
                    if (ivs1 != null) return new ResolvedNative(child, ivs1);
                    for (Field f2 : child.getClass().getDeclaredFields()) {
                        if (Modifier.isStatic(f2.getModifiers())) continue;
                        String tn2 = f2.getType().getName();
                        if (tn2.startsWith("java.") || tn2.startsWith("android.") || f2.getType().isPrimitive()) continue;
                        f2.setAccessible(true);
                        Object grandChild = f2.get(child);
                        if (grandChild == null) continue;
                        Object ivs2 = readIvsField(grandChild);
                        if (ivs2 != null) return new ResolvedNative(grandChild, ivs2);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static Object readIvsField(Object owner) {
        if (owner == null) return null;
        try {
            Class<?> cls = owner.getClass();
            Field cached = IVS_FIELD_CACHE.get(cls);
            if (cached != null) {
                return cached.get(owner);
            }
            for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    if (f.getType().getName().startsWith(IVS_PKG)) {
                        f.setAccessible(true);
                        IVS_FIELD_CACHE.put(cls, f);
                        return f.get(owner);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static int parseHeightPreset(String preset) {
        switch (preset) {
            case "1080p": return 1080;
            case "720p": return 720;
            case "480p": return 480;
            case "360p": return 360;
            case "160p": return 160;
            default: return 0;
        }
    }

    private static void ensureInitialized() {
        if (initialized) return;
        Context ctx = Utils.getContext();
        if (ctx != null) init(ctx);
    }

    private static void registerCallbacks(Context appCtx) {
        try {
            ConnectivityManager cm = (ConnectivityManager) appCtx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;

            ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    scheduleStaggeredNetworkChecks();
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    scheduleStaggeredNetworkChecks();
                }

                @Override
                public void onLost(Network network) {
                    scheduleStaggeredNetworkChecks();
                }
            };

            cm.registerDefaultNetworkCallback(cb);

            // Also watch physical internet-capable interfaces directly so Wi-Fi <-> Cellular
            // switches are detected even while a VPN TUN interface stays active as the default network.
            NetworkRequest physicalReq = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            cm.registerNetworkCallback(physicalReq, new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    scheduleStaggeredNetworkChecks();
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    scheduleStaggeredNetworkChecks();
                }

                @Override
                public void onLost(Network network) {
                    scheduleStaggeredNetworkChecks();
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "Failed to register network callbacks: " + t.getMessage());
        }
    }

    private static void scheduleStaggeredNetworkChecks() {
        MAIN.removeCallbacks(CHECK_NET_DEBOUNCED);
        MAIN.postDelayed(CHECK_NET_DEBOUNCED, NETWORK_DEBOUNCE_MS);
    }

    /**
     * Trigger 2: fires ONLY when an actual Mobile <-> Wi-Fi transition occurred.
     * Clears any previous manual quality override so the new network's preset takes effect.
     */
    private static void evaluateAndDispatchNetworkChange(boolean showSnackbar) {
        Context ctx = Utils.getContext();
        if (ctx == null) return;
        NetworkType detected = detectNetworkType(ctx);
        if (detected == lastDispatchedNetwork) return;
        lastDispatchedNetwork = detected;
        if (!isEnabled()) return;

        manualOverrideActive = false;
        String preset = presetFor(detected);
        applyToAllActivePlayers(detected, preset, showSnackbar);
    }

    private static void applyToAllActivePlayers(NetworkType type, String preset, boolean showSnackbar) {
        boolean appliedAny = false;

        Object wrapper = lastNativeWrapper.get();
        Object ivs = lastNativeIvsPlayer.get();
        if (wrapper != null) {
            ResolvedNative refreshed = resolveNativeIvs(wrapper);
            if (refreshed != null && refreshed.ivsPlayer != null) {
                ivs = refreshed.ivsPlayer;
                lastNativeIvsPlayer = new WeakReference<>(ivs);
            }
        }
        if (ivs != null && !manualAudioOnly && !NativeAudioModeController.isNativeAudioOnlyActive()) {
            String state = readIvsState(ivs);
            if ("PLAYING".equals(state) || "READY".equals(state) || "BUFFERING".equals(state)) {
                String res = applyQualityToNativeAndIvs(wrapper, ivs, preset);
                if (res != null) {
                    appliedAny = true;
                    Log.i(TAG, "Switched native stream quality: " + res
                            + " (" + type + " -> " + preset + ")");
                }
            }
        }

        Object rnView = lastRnPlayerView.get();
        if (rnView != null && !manualAudioOnly && !NativeAudioModeController.isNativeAudioOnlyActive()) {
            try {
                Method getPlayer = rnView.getClass().getMethod("getPlayer");
                Object rnIvs = getPlayer.invoke(rnView);
                if (rnIvs != null && rnIvs != ivs) {
                    String state = readIvsState(rnIvs);
                    if ("PLAYING".equals(state) || "READY".equals(state) || "BUFFERING".equals(state)) {
                        String res = applyQualityToRnPlayerView(rnView, rnIvs, preset);
                        if (res != null) {
                            appliedAny = true;
                            Log.i(TAG, "Switched RN stream quality: " + res
                                    + " (" + type + " -> " + preset + ")");
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        Object portalIvs = lastPortalIvsPlayer.get();
        if (portalIvs != null && portalIvs != ivs && !manualAudioOnly) {
            String state = readIvsState(portalIvs);
            if ("PLAYING".equals(state) || "READY".equals(state) || "BUFFERING".equals(state)) {
                String res = applyQualityInternal(null, portalIvs, preset, 0);
                if (res != null) {
                    appliedAny = true;
                    Log.i(TAG, "Switched Portal stream quality: " + res
                            + " (" + type + " -> " + preset + ")");
                }
            }
        }

        for (Listener listener : LISTENERS) {
            try {
                listener.onNetworkQualityChanged(type, preset);
                appliedAny = true;
            } catch (Throwable ignored) {}
        }

        if (showSnackbar && appliedAny && Utils.isAppInForeground()) {
            Activity act = Utils.getCurrentActivity();
            if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                String netName = type == NetworkType.WIFI ? "Wi-Fi" : "モバイル回線";
                TwitchUi.showSnackbar(act,
                        netName + "を検知：画質を「" + labelForPreset(preset) + "」に切り替えました",
                        null, 2400L);
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static NetworkType detectNetworkType(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return lastDispatchedNetwork != null ? lastDispatchedNetwork : NetworkType.MOBILE;
            }

            Network active = cm.getActiveNetwork();
            if (active != null) {
                NetworkCapabilities activeCaps = cm.getNetworkCapabilities(active);
                if (activeCaps != null) {
                    boolean hasWifi = activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                            || activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
                    boolean hasCell = activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR);
                    if (hasCell && !hasWifi) return NetworkType.MOBILE;
                    if (hasWifi && !hasCell) return NetworkType.WIFI;

                    // Ambiguous active transport (e.g. VPN without inherited transport flags):
                    // inspect VALIDATED non-VPN physical networks only (never trust unvalidated/dormant Wi-Fi).
                    boolean validatedWifi = false;
                    boolean validatedCell = false;
                    Network[] all = cm.getAllNetworks();
                    if (all != null) {
                        for (Network net : all) {
                            if (net == null) continue;
                            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                            if (caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
                            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue;
                            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) continue;
                            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                                validatedWifi = true;
                            } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                                validatedCell = true;
                            }
                        }
                    }
                    if (validatedCell && !validatedWifi) return NetworkType.MOBILE;
                    if (validatedWifi && !validatedCell) return NetworkType.WIFI;

                    // Final authoritative tie-breaker: Android's metered flag.
                    boolean notMetered = activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
                    return (!notMetered || cm.isActiveNetworkMetered()) ? NetworkType.MOBILE : NetworkType.WIFI;
                }
            }

            // Active network momentarily unavailable (e.g. cellular tower handover):
            // check activeNetworkInfo / metered flag, or preserve last known network instead of
            // blindly falling back to WIFI.
            NetworkInfo info = cm.getActiveNetworkInfo();
            if (info != null && info.isConnected()) {
                int t = info.getType();
                if (t == ConnectivityManager.TYPE_MOBILE) return NetworkType.MOBILE;
                if (t == ConnectivityManager.TYPE_WIFI || t == ConnectivityManager.TYPE_ETHERNET) {
                    return NetworkType.WIFI;
                }
            }
            if (cm.isActiveNetworkMetered()) return NetworkType.MOBILE;
            return lastDispatchedNetwork != null ? lastDispatchedNetwork : NetworkType.MOBILE;
        } catch (Throwable ignored) {
            return lastDispatchedNetwork != null ? lastDispatchedNetwork : NetworkType.MOBILE;
        }
    }

    private static String readIvsState(Object ivsPlayer) {
        try {
            Method m = findMethod(ivsPlayer.getClass(), "getState");
            if (m == null) return "";
            Object st = m.invoke(ivsPlayer);
            return st == null ? "" : st.toString().toUpperCase(Locale.ROOT);
        } catch (Throwable ignored) {
            return "";
        }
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

    private static Method findSingleArgMethod(Class<?> cls, String name) {
        for (Method m : cls.getMethods()) {
            if (m.getName().equals(name) && m.getParameterTypes().length == 1) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private static String invokeString(Object obj, String name) {
        try {
            Method m = obj.getClass().getMethod(name);
            Object v = m.invoke(obj);
            return v instanceof String s ? s : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int invokeInt(Object obj, String name) {
        try {
            Method m = obj.getClass().getMethod(name);
            Object v = m.invoke(obj);
            return v instanceof Number n ? n.intValue() : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static final class ResolvedNative {
        final Object wrapper;
        final Object ivsPlayer;

        ResolvedNative(Object wrapper, Object ivsPlayer) {
            this.wrapper = wrapper;
            this.ivsPlayer = ivsPlayer;
        }
    }

    private static final class IvsQuality {
        final Object raw;
        final String name;
        final String label;
        final int height;
        final int bitrate;

        IvsQuality(Object raw, String name, String label, int height, int bitrate) {
            this.raw = raw;
            this.name = name;
            this.label = label;
            this.height = height;
            this.bitrate = bitrate;
        }
    }
}
