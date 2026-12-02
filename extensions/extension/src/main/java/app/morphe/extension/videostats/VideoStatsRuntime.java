package app.morphe.extension.videostats;

import android.util.Log;
import android.view.View;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

import app.morphe.extension.player.NetworkQualityManager;
import app.morphe.extension.settings.Settings;

/**
 * Reads Twitch's own {@code VideoStats} model via the build-time-verified synthetic bridge
 * {@code kizuCreateVideoStats(View)} injected onto {@code Lsl2;} by {@code VideoStatsPatch}.
 */
public final class VideoStatsRuntime {
    private static final String TAG = "KizuVideoStats";
    private static volatile WeakReference<Object> playerContext = new WeakReference<>(null);
    private static volatile Object latestStats;
    private static volatile boolean loggedFailure;
    private static volatile Method cachedBridgeMethod;
    private static final ConcurrentHashMap<String, Method> METHOD_CACHE = new ConcurrentHashMap<>();

    private VideoStatsRuntime() {}

    public static void bindPlayerContext(Object candidate) {
        if (candidate == null) return;
        Object previous = playerContext.get();
        if (previous != candidate) {
            latestStats = null;
            loggedFailure = false;
            cachedBridgeMethod = null;
        }
        playerContext = new WeakReference<>(candidate);
        try { NetworkQualityManager.registerNativeController(candidate); } catch (Throwable ignored) {}
    }

    /**
     * Resolves the live IVS rendition label for Twitch's VideoStats {@code Quality} field so it
     * always matches the actual downloaded stream quality rather than a stale {@code Lsl2.v} cache.
     */
    public static String resolveQualityLabel(Object skaWrapper, String fallbackLabel) {
        if (skaWrapper != null) {
            try {
                Method getQuality = skaWrapper.getClass().getMethod("c");
                Object quality = getQuality.invoke(skaWrapper);
                if (quality != null) {
                    Method getName = quality.getClass().getMethod("getName");
                    Object nameObj = getName.invoke(quality);
                    String liveName = nameObj instanceof String s ? s.trim() : "";
                    if (!liveName.isEmpty()) {
                        boolean autoMode = false;
                        try {
                            Field ivsField = skaWrapper.getClass().getDeclaredField("t");
                            ivsField.setAccessible(true);
                            Object ivs = ivsField.get(skaWrapper);
                            if (ivs != null) {
                                Method isAuto = ivs.getClass().getMethod("isAutoQualityMode");
                                Object autoObj = isAuto.invoke(ivs);
                                autoMode = Boolean.TRUE.equals(autoObj);
                            }
                        } catch (Throwable ignored) {}
                        if (autoMode && !"auto".equalsIgnoreCase(liveName)) {
                            return liveName + " (Auto)";
                        }
                        return liveName;
                    }
                }
            } catch (Throwable ignored) {}
        }
        return fallbackLabel != null ? fallbackLabel : "";
    }

    public static boolean enabled() {
        try {
            return Settings.SHOW_VIDEO_STATS_BUTTON.get();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean refreshFromPlayer(View displayView) {
        Object controller = playerContext.get();
        if (controller == null || displayView == null) return latestStats != null;
        try {
            Method bridge = cachedBridgeMethod;
            if (bridge == null) {
                bridge = controller.getClass().getMethod("kizuCreateVideoStats", View.class);
                cachedBridgeMethod = bridge;
            }
            Object fresh = bridge.invoke(controller, displayView);
            if (fresh != null) {
                latestStats = fresh;
                loggedFailure = false;
                return true;
            }
        } catch (Throwable error) {
            if (!loggedFailure) {
                loggedFailure = true;
                Log.w(TAG, "Twitch's VideoStats bridge is not ready yet.", error);
            }
        }
        return latestStats != null;
    }

    private static Object read(Object stats, String getter) {
        if (stats == null) return null;
        try {
            Class<?> type = stats.getClass();
            String key = type.getName() + "#" + getter;
            Method method = METHOD_CACHE.get(key);
            if (method == null) {
                method = type.getMethod(getter);
                method.setAccessible(true);
                METHOD_CACHE.putIfAbsent(key, method);
            }
            return method.invoke(stats);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String text(Object stats, String getter) {
        Object value = read(stats, getter);
        if (value == null) return "Unknown";
        String result = String.valueOf(value).trim();
        return result.isEmpty() ? "Unknown" : result;
    }

    private static long number(Object stats, String getter) {
        Object value = read(stats, getter);
        return value instanceof Number ? ((Number) value).longValue() : -1L;
    }

    public static String snapshot() {
        Object stats = latestStats;
        if (stats == null) {
            return "Waiting for playback statistics…\n\nStart a stream and reopen this panel.";
        }

        long bitrate = number(stats, "getBitrateEstimate");
        String bitrateText = bitrate < 0 ? "Unknown"
                : String.format(Locale.US, "%.2f Mbps", bitrate / 1_000_000.0d);
        long buffer = number(stats, "getBufferSize");
        String bufferText = buffer < 0 ? "Unknown" : buffer + " sec";
        long latency = number(stats, "getBroadcasterToViewerLatency");
        String latencyText = latency < 0 ? "Unknown" : Long.toString(latency);
        long dropped = number(stats, "getDroppedFrames");

        return "Quality: " + text(stats, "getSelectedQuality")
                + "\nResolution: " + text(stats, "getVideoResolution")
                + "\nDisplay Resolution: " + text(stats, "getDisplayResolution")
                + "\nBitrate: " + bitrateText
                + "\nBuffer: " + bufferText
                + "\nLatency: " + latencyText
                + "\nDropped Frames: " + (dropped < 0 ? "Unknown" : Long.toString(dropped))
                + "\nCodecs: " + text(stats, "getCodecs")
                + "\nProtocol: " + text(stats, "getProtocol");
    }
}
