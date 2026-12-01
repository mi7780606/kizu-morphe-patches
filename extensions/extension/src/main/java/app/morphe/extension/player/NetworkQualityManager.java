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

    private static final long NATIVE_POLL_INTERVAL_MS = 200L;
    private static final int NATIVE_MAX_POLL_ATTEMPTS = 8;
    private static final long STALE_QUALITY_GUARD_MS = 260L;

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

    private static volatile boolean initialized;
    private static volatile NetworkType lastDispatchedNetwork;
    private static volatile WeakReference<Object> lastNativeWrapper = new WeakReference<>(null);
    private static volatile WeakReference<Object> lastNativeIvsPlayer = new WeakReference<>(null);
    private static volatile int streamLoadSeq = 1;
    private static volatile int lastAppliedStreamSeq = 0;
    private static volatile int activePollGeneration = 0;
    private static volatile long lastStreamUriAtMs = 0L;
    private static volatile boolean streamQualityPending = false;
    private static volatile boolean manualAudioOnly;
    private static volatile boolean cachedAudioOnlyActive;
    private static volatile String savedQualityBeforeAudioOnly;

    private static final Runnable CHECK_NET_250 = () -> evaluateAndDispatchNetworkChange(true);
    private static final Runnable CHECK_NET_900 = () -> evaluateAndDispatchNetworkChange(true);
    private static final Runnable CHECK_NET_1800 = () -> evaluateAndDispatchNetworkChange(true);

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
            NetworkType type = currentNetworkType();
            lastDispatchedNetwork = type;
            applyToAllActivePlayers(type, presetFor(type), false);
        });
    }

    /**
     * Direct verified hook from {@code Lska;->c0(Lvgs;Lsvt;)V} whenever Twitch's IVS wrapper loads
     * a new stream/VOD/clip. Immediately binds both handles and forwards authoritative {@code Lsvt}
     * playable metadata ({@code ContentMode} + channel login) to {@link app.morphe.extension.ads.BlockAdsPatch}.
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
        streamLoadSeq++;
        lastStreamUriAtMs = SystemClock.uptimeMillis();
        streamQualityPending = true;
        manualAudioOnly = false;
        updateCachedAudioOnly(false);
        activePollGeneration++;
    }

    /** Backwards-compatible overload. */
    public static void onSkaStreamLoad(Object skaWrapper, Object ivsMediaPlayer) {
        onSkaStreamLoad(skaWrapper, ivsMediaPlayer, null);
    }

    /**
     * Direct verified hook from {@code Ltv/twitch/android/shared/player/core/a;->onStateChanged}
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
        if (!isEnabled() || manualAudioOnly || !streamQualityPending) return;
        applyEventDrivenQuality(skaWrapper, ivsMediaPlayer, "READY");
    }

    /**
     * Direct verified hook from {@code Lska;->p(Lmnt;)V} on every wrapper state transition.
     */
    public static void onSkaStateChanged(Object skaWrapper, Object mntState) {
        if (skaWrapper != null) {
            lastNativeWrapper = new WeakReference<>(skaWrapper);
            try { BackgroundAudioPlayer.registerNativeSka(skaWrapper); } catch (Throwable ignored) {}
        }
        String stateName = mntState == null ? "" : mntState.toString();
        if ("PLAYING".equals(stateName)) {
            if (app.morphe.extension.ads.BlockAdsPatch.isNativePlaybackSuppressed()) {
                app.morphe.extension.ads.BlockAdsPatch.enforceNativeSuppressionNow();
                return;
            }
            try { BackgroundAudioPlayer.onNativeSkaPlaying(); } catch (Throwable ignored) {}
            ensureInitialized();
            if (isEnabled() && !manualAudioOnly && streamQualityPending) {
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
            lastAppliedStreamSeq = streamLoadSeq;
            streamQualityPending = false;
            Log.i(TAG, "Applied native stream quality (" + triggerState + "): " + applied
                    + " (preset=" + preset + ", network=" + net + ")");
            // Single lightweight verify pass in case Twitch's async Rx presenter writes a saved quality once.
            final int seq = streamLoadSeq;
            MAIN.postDelayed(() -> {
                if (seq != streamLoadSeq || !isEnabled() || manualAudioOnly) return;
                Object curIvs = resolveActiveNativeIvs();
                Object curWrapper = lastNativeWrapper.get();
                if (curIvs != null) {
                    applyQualityToNativeAndIvs(curWrapper, curIvs, presetFor(currentNetworkType()));
                }
            }, 750L);
        }
    }

    /** Called from {@code BlockAdsPatch.overrideStreamUri} whenever a new live stream URL is built. */
    public static void onNewNativeStreamUri() {
        ensureInitialized();
        streamLoadSeq++;
        lastStreamUriAtMs = SystemClock.uptimeMillis();
        streamQualityPending = true;
        manualAudioOnly = false;
        updateCachedAudioOnly(false);
        if (!isEnabled()) return;
        Object wrapper = lastNativeWrapper.get();
        Object ivs = lastNativeIvsPlayer.get();
        if (wrapper != null || ivs != null) {
            lastAppliedStreamSeq = streamLoadSeq;
            startNativeStartupPoll();
        }
    }

    /** Called from {@code DanmakuPatch.onPlayerStateChanged} when Twitch's player enters PLAYING. */
    public static void onNativePlayerPlaying() {
        ensureInitialized();
        if (!isEnabled() || manualAudioOnly || !streamQualityPending) return;
        Object wrapper = lastNativeWrapper.get();
        Object ivs = lastNativeIvsPlayer.get();
        if (wrapper != null || ivs != null) {
            lastAppliedStreamSeq = streamLoadSeq;
            startNativeStartupPoll();
        }
    }

    /**
     * Called from {@code BlockAdsPatch.onPlayerEvent(player, ...)} on every native player event.
     * {@code player} is Twitch's native IVS player wrapper holding the live {@code MediaPlayer}.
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

        Object prevIvs = lastNativeIvsPlayer.get();
        boolean newPlayerInstance = prevIvs != resolved.ivsPlayer;
        if (resolved.wrapper != null) {
            lastNativeWrapper = new WeakReference<>(resolved.wrapper);
        }
        lastNativeIvsPlayer = new WeakReference<>(resolved.ivsPlayer);

        if (!isEnabled()) return;
        if (newPlayerInstance || lastAppliedStreamSeq != streamLoadSeq) {
            lastAppliedStreamSeq = streamLoadSeq;
            streamQualityPending = true;
            startNativeStartupPoll();
        }
    }

    private static void startNativeStartupPoll() {
        final int gen = ++activePollGeneration;
        scheduleNativeStartupAttempt(gen, 0, 0);
    }

    private static void scheduleNativeStartupAttempt(int gen, int attempt, int verifyPass) {
        long delay;
        if (verifyPass == 1) {
            delay = 800L;
        } else if (verifyPass == 2) {
            delay = 1400L;
        } else {
            delay = attempt == 0 ? 150L : NATIVE_POLL_INTERVAL_MS;
        }
        MAIN.postDelayed(() -> {
            if (gen != activePollGeneration || !isEnabled() || manualAudioOnly) return;
            Object ivs = lastNativeIvsPlayer.get();
            Object wrapper = lastNativeWrapper.get();
            if (wrapper != null) {
                ResolvedNative refreshed = resolveNativeIvs(wrapper);
                if (refreshed != null && refreshed.ivsPlayer != null) {
                    ivs = refreshed.ivsPlayer;
                    lastNativeIvsPlayer = new WeakReference<>(ivs);
                }
            }
            if (ivs == null) {
                if (verifyPass == 0 && attempt + 1 < NATIVE_MAX_POLL_ATTEMPTS) {
                    scheduleNativeStartupAttempt(gen, attempt + 1, 0);
                }
                return;
            }

            String state = readIvsState(ivs);
            if ("ENDED".equals(state)) return;

            // Avoid matching stale cached qualities from a previously watched stream on the reused IVS player.
            long sinceUriMs = SystemClock.uptimeMillis() - lastStreamUriAtMs;
            boolean readyForQuality = "PLAYING".equals(state) || "READY".equals(state)
                    || ("BUFFERING".equals(state) && sinceUriMs >= STALE_QUALITY_GUARD_MS);
            if (!readyForQuality && verifyPass == 0) {
                if (attempt + 1 < NATIVE_MAX_POLL_ATTEMPTS) {
                    scheduleNativeStartupAttempt(gen, attempt + 1, 0);
                }
                return;
            }

            NetworkType net = currentNetworkType();
            lastDispatchedNetwork = net;
            String preset = presetFor(net);
            String applied = applyQualityToNativeAndIvs(wrapper, ivs, preset);
            if (applied != null) {
                if (verifyPass == 0) {
                    Log.i(TAG, "Applied native stream quality: " + applied
                            + " (preset=" + preset + ", network=" + net + ", state=" + state + ")");
                    scheduleNativeStartupAttempt(gen, attempt + 1, 1);
                } else if (verifyPass == 1) {
                    scheduleNativeStartupAttempt(gen, attempt + 1, 2);
                } else {
                    streamQualityPending = false;
                }
                return;
            }
            if (verifyPass == 0 && attempt + 1 < NATIVE_MAX_POLL_ATTEMPTS) {
                scheduleNativeStartupAttempt(gen, attempt + 1, 0);
            }
        }, delay);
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
            boolean isAudio = "audio_only".equals(normalizePreset(preset))
                    || applied.toLowerCase(Locale.ROOT).contains("audio")
                    || applied.contains("音声のみ");
            updateCachedAudioOnly(isAudio);
        }
        return applied;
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
                setter.invoke(wrapper, qualityName, Boolean.FALSE);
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
        MAIN.removeCallbacks(CHECK_NET_250);
        MAIN.removeCallbacks(CHECK_NET_900);
        MAIN.removeCallbacks(CHECK_NET_1800);
        MAIN.postDelayed(CHECK_NET_250, 250L);
        MAIN.postDelayed(CHECK_NET_900, 900L);
        MAIN.postDelayed(CHECK_NET_1800, 1800L);
    }

    private static void evaluateAndDispatchNetworkChange(boolean showSnackbar) {
        Context ctx = Utils.getContext();
        if (ctx == null) return;
        NetworkType detected = detectNetworkType(ctx);
        if (detected == lastDispatchedNetwork) return;
        lastDispatchedNetwork = detected;
        if (!isEnabled()) return;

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
        if (ivs != null && !manualAudioOnly) {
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
            if (cm == null) return NetworkType.WIFI;

            Network active = cm.getActiveNetwork();
            if (active != null) {
                NetworkCapabilities activeCaps = cm.getNetworkCapabilities(active);
                if (activeCaps != null) {
                    // On Android 10+, even VPN active networks inherit the underlying physical transport.
                    boolean hasWifi = activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                            || activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
                    boolean hasCell = activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR);
                    if (hasWifi && !hasCell) return NetworkType.WIFI;
                    if (hasCell && !hasWifi) return NetworkType.MOBILE;
                }
            }

            // Active network is a VPN without underlying transport flags or ambiguous:
            // inspect physical internet-capable networks, strongly preferring VALIDATED ones.
            boolean validatedWifi = false;
            boolean validatedCell = false;
            boolean anyWifi = false;
            boolean anyCell = false;
            Network[] all = cm.getAllNetworks();
            if (all != null) {
                for (Network net : all) {
                    if (net == null) continue;
                    NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                    if (caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
                    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue;
                    boolean validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                            || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                        anyWifi = true;
                        if (validated) validatedWifi = true;
                    } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                        anyCell = true;
                        if (validated) validatedCell = true;
                    }
                }
            }
            if (validatedWifi) return NetworkType.WIFI;
            if (validatedCell) return NetworkType.MOBILE;
            if (anyWifi && !anyCell) return NetworkType.WIFI;
            if (anyCell && !anyWifi) return NetworkType.MOBILE;
            if (anyWifi) return NetworkType.WIFI;

            NetworkInfo info = cm.getActiveNetworkInfo();
            if (info != null && info.isConnected()) {
                int t = info.getType();
                if (t == ConnectivityManager.TYPE_WIFI || t == ConnectivityManager.TYPE_ETHERNET) {
                    return NetworkType.WIFI;
                }
                if (t == ConnectivityManager.TYPE_MOBILE) {
                    return NetworkType.MOBILE;
                }
            }
            return cm.isActiveNetworkMetered() ? NetworkType.MOBILE : NetworkType.WIFI;
        } catch (Throwable ignored) {
            return NetworkType.WIFI;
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
