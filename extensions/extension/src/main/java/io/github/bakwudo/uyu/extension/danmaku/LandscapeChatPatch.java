package io.github.bakwudo.uyu.extension.danmaku;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.view.View;
import android.view.ViewGroup;

import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

import app.morphe.extension.appearance.HiddenView;
import app.morphe.extension.appearance.LandscapeChatInputHider;
import io.github.bakwudo.uyu.extension.Utils;
import io.github.bakwudo.uyu.extension.settings.Settings;

/**
 * Keeps Twitch's landscape chat off and adjusts custom landscape chat width/opacity.
 * Directly binds Twitch 31.3.1's verified {@code @id/chat_wrapper} (0x7f0b04ad) and
 * {@code @id/one_chat_overlay_container} (0x7f0b0df0) from {@code theatre_coordinator.xml},
 * applying immediately on layout/orientation changes without startup polling timers.
 */
@SuppressWarnings("unused")
public final class LandscapeChatPatch {
    private static final String LANDSCAPE_CHAT_MODE_KEY = "pref_landscape_chat_mode";
    private static final String CHAT_HIDDEN = "Hidden";
    private static final String ONE_CHAT_INTRODUCED_KEY = "pref_onechat_education_dialog_shown";

    private static final Object STATE_LOCK = new Object();
    private static final WeakHashMap<View, Integer> ORIGINAL_WIDTHS = new WeakHashMap<>();
    private static final WeakHashMap<View, Float> ORIGINAL_ALPHAS = new WeakHashMap<>();
    private static final Set<View> BOUND_PANELS = Collections.newSetFromMap(new WeakHashMap<>());
    private static final String[] CHAT_PANEL_IDS = {"chat_wrapper", "one_chat_overlay_container"};

    private LandscapeChatPatch() {}

    /**
     * Direct verified bind called from {@code HidePromotionsPatch.onViewCreated} whenever
     * {@code theatre_coordinator.xml} ({@code Ld040}) creates {@code @id/chat_wrapper} or
     * {@code @id/one_chat_overlay_container}.
     */
    public static void bindTheatreChatContainer(View chatPanel) {
        if (chatPanel == null) return;
        synchronized (BOUND_PANELS) {
            if (!BOUND_PANELS.add(chatPanel)) {
                syncPanel(chatPanel);
                return;
            }
        }
        final WeakReference<View> ref = new WeakReference<>(chatPanel);
        final boolean[] posted = {false};
        Runnable syncTask = () -> {
            posted[0] = false;
            View v = ref.get();
            if (v != null && v.isAttachedToWindow()) {
                syncPanel(v);
            }
        };
        chatPanel.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (!posted[0]) {
                posted[0] = true;
                v.post(syncTask);
            }
        });
        chatPanel.post(syncTask);
    }

    /** Instant check on activity start (no delayed retry polling). */
    public static void onActivityStarted(Activity activity) {
        if (activity == null) return;
        HiddenView.recheckAll();
        View root = activity.getWindow() == null ? null : activity.getWindow().getDecorView();
        if (root == null) return;
        boolean landscape = root.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        if (!landscape) {
            restoreLandscapeControls();
            return;
        }
        for (String name : CHAT_PANEL_IDS) {
            int id = Utils.getResourceId(root.getContext(), name, "id");
            if (id == 0) continue;
            View panel = root.findViewById(id);
            if (panel != null) bindTheatreChatContainer(panel);
        }
    }

    private static void syncPanel(View chat) {
        if (chat == null) return;
        try {
            boolean landscape = chat.getResources().getConfiguration().orientation
                    == Configuration.ORIENTATION_LANDSCAPE;
            boolean sizeOn = Settings.LANDSCAPE_CHAT_SIZE_ENABLED.get();
            boolean opacityOn = Settings.LANDSCAPE_CHAT_OPACITY_ENABLED.get();
            boolean hideInput = Settings.HIDE_LANDSCAPE_CHAT_INPUT.get();
            if (!landscape) {
                restoreLandscapeControls();
                HiddenView.recheckAll();
                return;
            }
            if (!sizeOn && !opacityOn) {
                restoreLandscapeControls();
            } else {
                View root = chat.getRootView();
                if (root != null && isLandscapeSidePanel(root, chat)) {
                    applyToChatView(root, chat, sizeOn, opacityOn);
                }
            }
            if (hideInput) {
                LandscapeChatInputHider.bindInChatPanel(chat);
                HiddenView.recheckAll();
            }
        } catch (Throwable ex) {
            Utils.logError("Landscape chat sync failed", ex);
        }
    }

    private static boolean isLandscapeSidePanel(View root, View chat) {
        if (chat == null || !chat.isShown() || root.getWidth() <= 0 || root.getHeight() <= 0) return false;
        Rect rect = new Rect();
        if (!chat.getGlobalVisibleRect(rect)) return false;
        int rootWidth = root.getWidth();
        int rootHeight = root.getHeight();
        return rect.width() >= rootWidth * 0.12f
                && rect.width() <= rootWidth * 0.80f
                && rect.height() >= rootHeight * 0.35f
                && rect.right >= rootWidth * 0.80f;
    }

    private static void applyToChatView(View root, View chat, boolean sizeOn, boolean opacityOn) {
        synchronized (STATE_LOCK) {
            if (!ORIGINAL_WIDTHS.containsKey(chat)) {
                ViewGroup.LayoutParams lp = chat.getLayoutParams();
                if (lp != null) ORIGINAL_WIDTHS.put(chat, lp.width);
                ORIGINAL_ALPHAS.put(chat, chat.getAlpha());
            }
        }
        if (sizeOn) {
            ViewGroup.LayoutParams lp = chat.getLayoutParams();
            if (lp != null && root.getWidth() > 0) {
                int targetWidth = Math.max(1, Math.round(root.getWidth()
                        * Settings.LANDSCAPE_CHAT_SIZE.get() / 100f));
                if (lp.width != targetWidth) {
                    lp.width = targetWidth;
                    if (lp instanceof android.widget.LinearLayout.LayoutParams llp) {
                        llp.weight = 0f;
                    }
                    chat.setLayoutParams(lp);
                }
            }
        }
        if (opacityOn) {
            float alpha = Math.max(0f, Math.min(1f, Settings.LANDSCAPE_CHAT_OPACITY.get() / 100f));
            if (chat.getAlpha() != alpha) chat.setAlpha(alpha);
        }
    }

    private static void restoreLandscapeControls() {
        synchronized (STATE_LOCK) {
            if (ORIGINAL_WIDTHS.isEmpty()) return;
            for (View chat : ORIGINAL_WIDTHS.keySet()) {
                try {
                    Integer width = ORIGINAL_WIDTHS.get(chat);
                    ViewGroup.LayoutParams lp = chat.getLayoutParams();
                    if (width != null && lp != null) {
                        lp.width = width;
                        chat.setLayoutParams(lp);
                    }
                    Float alpha = ORIGINAL_ALPHAS.get(chat);
                    if (alpha != null) chat.setAlpha(alpha);
                } catch (Throwable ignored) {}
            }
            ORIGINAL_WIDTHS.clear();
            ORIGINAL_ALPHAS.clear();
        }
    }

    public static String overridePreference(String key) {
        if (!LANDSCAPE_CHAT_MODE_KEY.equals(key)) return null;
        return Settings.DANMAKU_HIDE_LANDSCAPE_CHAT.get() ? CHAT_HIDDEN : null;
    }

    public static boolean overrideBooleanPreference(String key, boolean value) {
        if (ONE_CHAT_INTRODUCED_KEY.equals(key) && Settings.DANMAKU_HIDE_LANDSCAPE_CHAT.get()) return true;
        return value;
    }

    public static boolean isLandscapeChatHidden() {
        return Settings.DANMAKU_HIDE_LANDSCAPE_CHAT.get();
    }

    public static void onBottomControlsRendered(Object bottomControlsViewDelegate) {
        try {
            View root = ViewDelegates.rootView(bottomControlsViewDelegate);
            if (root == null) return;
            boolean landscape = root.getResources().getConfiguration().orientation
                    == Configuration.ORIENTATION_LANDSCAPE;
            if (!landscape) {
                restoreLandscapeControls();
                HiddenView.recheckAll();
                return;
            }
            if (Settings.DANMAKU_HIDE_LANDSCAPE_CHAT.get()) {
                View button = root.findViewById(Utils.getResourceId(root.getContext(), "chat_mode_button", "id"));
                if (button != null) button.setVisibility(View.GONE);
            }
            boolean sizeOn = Settings.LANDSCAPE_CHAT_SIZE_ENABLED.get();
            boolean opacityOn = Settings.LANDSCAPE_CHAT_OPACITY_ENABLED.get();
            boolean hideInput = Settings.HIDE_LANDSCAPE_CHAT_INPUT.get();
            HiddenView.recheckAll();
            if (sizeOn || opacityOn || hideInput) {
                View decor = root.getRootView();
                if (decor != null) {
                    for (String name : CHAT_PANEL_IDS) {
                        int id = Utils.getResourceId(decor.getContext(), name, "id");
                        if (id == 0) continue;
                        View chat = decor.findViewById(id);
                        if (chat != null) bindTheatreChatContainer(chat);
                    }
                }
            }
        } catch (Exception ex) {
            Utils.logError("Failed to handle landscape bottom controls", ex);
        }
    }
}
