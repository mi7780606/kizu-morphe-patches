package io.github.bakwudo.uyu.extension.danmaku;

import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

import java.lang.ref.WeakReference;
import java.util.List;

import app.morphe.extension.twitch.chat.ChatFlow;
import app.morphe.extension.twitch.chat.ChatHistory;
import app.morphe.extension.watchlog.WatchTimeTracker;
import io.github.bakwudo.uyu.extension.Utils;
import io.github.bakwudo.uyu.extension.settings.Settings;

@SuppressWarnings("unused")
public final class DanmakuPatch {
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static volatile WeakReference<DanmakuOverlay> currentOverlay = new WeakReference<>(null);
    private static volatile String lastPlayerStateName = "";

    private DanmakuPatch() {}

    /** Opens DanmakuQuickSettings on the active player overlay (called from player options gear menu). */
    public static boolean openQuickSettings() {
        DanmakuOverlay overlay = currentOverlay.get();
        if (overlay == null) return false;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            overlay.openQuickSettings();
        } else {
            mainHandler.post(() -> {
                DanmakuOverlay active = currentOverlay.get();
                if (active != null) active.openQuickSettings();
            });
        }
        return true;
    }

    /** Creates the sliders icon used for the "弾幕の設定" entry in the player options menu. */
    public static Drawable createQuickSettingsIcon(int sizePx) {
        return new DanmakuQuickSettings.Icon(sizePx);
    }

    public static void onTheatreCreated(Object theatreViewDelegate) {
        try {
            View root = ViewDelegates.rootView(theatreViewDelegate);
            if (root == null) {
                Utils.logInfo("Danmaku: theatre root view not found");
                return;
            }
            DanmakuOverlay overlay = DanmakuOverlay.attach(root);
            if (overlay != null) currentOverlay = new WeakReference<>(overlay);
            try { app.morphe.extension.player.BackgroundAudioPlayer.onTheatreViewCreated(root); } catch (Throwable ignored) {}
        } catch (Exception ex) {
            Utils.logError("Danmaku: failed to add the overlay", ex);
        }
    }

    public static String getLastPlayerStateName() {
        return lastPlayerStateName;
    }

    public static void onPlayerStateChanged(Object playerViewDelegate, Enum<?> state) {
        WatchTimeTracker.onPlayerState(state);
        try {
            if (state == null) return;
            String name = state.name();
            lastPlayerStateName = name;
            boolean paused;
            if (name.equals("PLAYING")) {
                paused = false;
                try { app.morphe.extension.player.NetworkQualityManager.onNativePlayerPlaying(); } catch (Throwable ignored) {}
            } else if (name.equals("PAUSED")) {
                paused = true;
            } else if (name.equals("STOPPED")) {
                paused = true;
                try { app.morphe.extension.ads.BlockAdsPatch.onNativePlayerStopped(); } catch (Throwable ignored) {}
            } else {
                return;
            }

            View playerRoot = ViewDelegates.rootView(playerViewDelegate);
            mainHandler.post(() -> {
                DanmakuOverlay overlay = currentOverlay.get();
                if (overlay != null && overlay.isInPlayer(playerRoot)) overlay.setPaused(paused);
            });
        } catch (Exception ex) {
            Utils.logError("Danmaku: failed to handle the player state", ex);
        }
    }

    public static void onMessagesReceived(String channelId, List<?> messages, boolean fromHistory) {
        try {
            messages = NgWordFilter.filter(messages);
        } catch (Throwable ignored) {}
        if (messages == null || messages.isEmpty()) return;
        try {
            if (!fromHistory) ChatFlow.record(messages.size());
        } catch (Throwable ignored) {}
        try {
            ChatHistory.onMessages(channelId, messages, fromHistory);
        } catch (Throwable ignored) {}
        try {
            if (fromHistory) return;
            DanmakuOverlay overlay0 = currentOverlay.get();
            if (overlay0 == null || !Settings.DANMAKU_ENABLED.get() || !overlay0.isCurrentlyActive()) {
                return;
            }

            List<?> fresh = DanmakuMessages.filterNew(messages);
            if (fresh.isEmpty()) return;
            int level = ChatFlow.level();
            List<?> picked = DanmakuMessages.thin(fresh, level);
            if (picked.isEmpty()) return;
            List<DanmakuComment> comments = DanmakuMessages.toComments(picked);
            if (comments.isEmpty()) return;

            mainHandler.post(() -> {
                DanmakuOverlay overlay = currentOverlay.get();
                if (overlay != null) overlay.addComments(comments);
            });
        } catch (Throwable ex) {
            Utils.logError("Danmaku: failed to handle chat messages", ex);
        }
    }
}
