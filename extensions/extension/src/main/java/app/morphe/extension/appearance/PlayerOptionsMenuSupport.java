package app.morphe.extension.appearance;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.accessibility.AccessibilityEvent;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.constraintlayout.widget.ConstraintLayout;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;

import app.morphe.extension.Utils;
import app.morphe.extension.player.NetworkQualityManager;
import app.morphe.extension.settings.SettingsUi;
import app.morphe.extension.settings.TwitchUi;
import io.github.bakwudo.uyu.extension.danmaku.DanmakuPatch;

/**
 * Injects Kizu's "チャット設定" and "弾幕の設定" entries into Twitch's player options (gear)
 * menu and bridges the player's Audio-Only (background playback) button to Twitch's native
 * Audio-Only control with an IVS / wrapper quality fallback.
 */
public final class PlayerOptionsMenuSupport {
    private static final String TAG = "KizuPlayerOptions";
    private static final String TAG_KIZU_SECTION = "kizu_player_options_section";
    private static final Set<View> HOOKED_GEAR_BUTTONS = Collections.newSetFromMap(new WeakHashMap<>());

    private static final String[] NATIVE_AUDIO_ONLY_IDS = {
            "audio_only_button",
            "audio_only_option",
            "audio_only_toggle",
            "audio_only_switch",
            "player_settings_audio_only",
            "settings_menu_audio_only",
            "audio_only_mode_button",
            "audio_only"
    };

    private static final String[] MENU_CLOSE_IDS = {
            "settings_menu_close",
            "settings_close_button",
            "close_button",
            "dismiss_button",
            "close",
            "settings_menu_scrim",
            "settings_menu_background",
            "overlay_background"
    };

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static volatile int videoDebugInfoId = -1;
    private static volatile int designBottomSheetId = -1;
    private static volatile int touchOutsideId = -1;
    private static volatile int settingsButtonId = -1;

    private static volatile WeakReference<View> theatreRootRef = new WeakReference<>(null);
    private static volatile WeakReference<View> nativeAudioOnlyRef = new WeakReference<>(null);

    private PlayerOptionsMenuSupport() {}

    /** Called from {@code HidePromotionsPatch.onViewCreated(View)} on every Twitch BaseViewDelegate. */
    public static void onViewCreated(View root) {
        if (root == null) return;
        try {
            Context ctx = root.getContext();
            if (isMainSettingsActivity(ctx)) return;
            ensureIds(ctx);

            View statsBtn = videoDebugInfoId != 0 ? root.findViewById(videoDebugInfoId) : null;
            if (statsBtn != null) {
                tryInjectFromAnchor(root, statsBtn);
                return;
            }

            if (looksLikePlayerOptionsRoot(root, 0)) {
                tryInjectIntoMenuRoot(root);
                WeakReference<View> ref = new WeakReference<>(root);
                root.postDelayed(() -> {
                    View r = ref.get();
                    if (r != null && r.isAttachedToWindow()) {
                        View delayedStats = videoDebugInfoId != 0 ? r.findViewById(videoDebugInfoId) : null;
                        if (delayedStats != null) {
                            tryInjectFromAnchor(r, delayedStats);
                        } else {
                            tryInjectIntoMenuRoot(r);
                        }
                    }
                }, 140L);
            }
        } catch (Throwable t) {
            Log.w(TAG, "onViewCreated failed: " + t.getMessage());
        }
    }

    /** Called when Theatre / DanmakuOverlay attaches to the player. */
    public static void onTheatreAttached(View theatreRoot, View controls) {
        if (theatreRoot == null) return;
        theatreRootRef = new WeakReference<>(theatreRoot);
        try {
            Context ctx = theatreRoot.getContext();
            ensureIds(ctx);
            hookGearButton(controls);

            View statsBtn = videoDebugInfoId != 0 ? theatreRoot.findViewById(videoDebugInfoId) : null;
            if (statsBtn != null) {
                tryInjectFromAnchor(theatreRoot, statsBtn);
            }
            WeakReference<View> rootRef = new WeakReference<>(theatreRoot);
            WeakReference<View> controlsRef = new WeakReference<>(controls);
            theatreRoot.postDelayed(() -> {
                View tr = rootRef.get();
                if (tr == null || !tr.isAttachedToWindow()) return;
                hookGearButton(controlsRef.get());
                View delayedStats = videoDebugInfoId != 0 ? tr.findViewById(videoDebugInfoId) : null;
                if (delayedStats != null) {
                    tryInjectFromAnchor(tr, delayedStats);
                }
            }, 220L);
        } catch (Throwable t) {
            Log.w(TAG, "onTheatreAttached failed: " + t.getMessage());
        }
    }

    /**
     * Toggles background audio (Audio-Only) mode from the player overlay button.
     * Prefers Twitch's native Audio-Only control so Twitch's Audio-Only UI & background service
     * engage natively, falling back to {@link NetworkQualityManager#toggleNativeAudioOnlyDirect}
     * if no native control is attached or unresponsive.
     */
    public static void toggleBackgroundAudio(View anchorView) {
        Activity activity = anchorView != null
                ? Utils.findActivity(anchorView.getContext())
                : Utils.getCurrentActivity();
        if (activity == null) activity = Utils.getCurrentActivity();
        final Activity finalActivity = activity;

        try {
            View nativeBtn = findNativeAudioOnlyView(anchorView);
            if (nativeBtn != null && nativeBtn.isAttachedToWindow()) {
                final boolean wasAudio = NetworkQualityManager.checkNativeAudioOnlyLive();
                boolean clicked = false;
                try {
                    clicked = nativeBtn.performClick();
                } catch (Throwable ignored) {}
                if (clicked) {
                    MAIN.postDelayed(() -> {
                        try {
                            boolean nowAudio = NetworkQualityManager.checkNativeAudioOnlyLive();
                            if (nowAudio != wasAudio) {
                                NetworkQualityManager.setManualAudioOnly(nowAudio);
                                if (finalActivity != null && !finalActivity.isFinishing() && !finalActivity.isDestroyed()) {
                                    TwitchUi.showSnackbar(
                                            finalActivity,
                                            nowAudio ? "バックグラウンド再生（音声のみ）に切り替えました"
                                                    : "映像再生に戻しました",
                                            null,
                                            2200L);
                                }
                            } else {
                                NetworkQualityManager.toggleNativeAudioOnlyDirect(finalActivity);
                            }
                        } catch (Throwable ignored) {}
                    }, 360L);
                    return;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Native audio-only trigger failed, using direct fallback: " + t.getMessage());
        }

        NetworkQualityManager.toggleNativeAudioOnlyDirect(finalActivity);
    }

    private static void hookGearButton(View controls) {
        if (controls == null || settingsButtonId == 0) return;
        View gear = controls.findViewById(settingsButtonId);
        if (gear == null) return;
        synchronized (HOOKED_GEAR_BUTTONS) {
            if (!HOOKED_GEAR_BUTTONS.add(gear)) return;
        }

        View.AccessibilityDelegate existing = null;
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                existing = gear.getAccessibilityDelegate();
            } catch (Throwable ignored) {}
        }
        if (existing instanceof GearClickDelegate) return;

        gear.setAccessibilityDelegate(new GearClickDelegate(existing));
    }

    private static final class GearClickDelegate extends View.AccessibilityDelegate {
        private final View.AccessibilityDelegate wrapped;

        GearClickDelegate(View.AccessibilityDelegate wrapped) {
            this.wrapped = wrapped;
        }

        @Override
        public void sendAccessibilityEvent(View host, int eventType) {
            if (wrapped != null) {
                wrapped.sendAccessibilityEvent(host, eventType);
            } else {
                super.sendAccessibilityEvent(host, eventType);
            }
            if (eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
                onGearButtonClicked(host);
            }
        }
    }

    private static void onGearButtonClicked(View gearButton) {
        if (gearButton == null) return;
        WeakReference<View> ref = new WeakReference<>(gearButton);
        Runnable scan = () -> {
            View g = ref.get();
            if (g == null) return;
            scanActiveMenusAfterGearClick(g);
        };
        MAIN.postDelayed(scan, 90L);
        MAIN.postDelayed(scan, 280L);
    }

    private static void scanActiveMenusAfterGearClick(View gearButton) {
        try {
            Context ctx = gearButton.getContext();
            if (isMainSettingsActivity(ctx)) return;
            ensureIds(ctx);

            View root = gearButton.getRootView();
            if (root != null) {
                if (scanTreeForPlayerOptions(root)) return;
            }
            View tr = theatreRootRef.get();
            if (tr != null && tr != root) {
                if (scanTreeForPlayerOptions(tr)) return;
            }

            // Best-effort check for standalone BottomSheetDialog windows if Twitch did not use BaseViewDelegate.
            scanTopDialogWindows(ctx);
        } catch (Throwable ignored) {}
    }

    private static boolean scanTreeForPlayerOptions(View root) {
        if (root == null) return false;
        if (videoDebugInfoId != 0) {
            View statsBtn = root.findViewById(videoDebugInfoId);
            if (statsBtn != null) {
                tryInjectFromAnchor(root, statsBtn);
                return true;
            }
        }
        View settingsMenuView = findSettingsMenuView(root, 0);
        if (settingsMenuView != null && settingsMenuView.isShown()) {
            tryInjectIntoMenuRoot(settingsMenuView);
            return true;
        }
        if (designBottomSheetId != 0) {
            View sheet = root.findViewById(designBottomSheetId);
            if (sheet != null && sheet.isShown()) {
                tryInjectIntoMenuRoot(sheet);
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static void scanTopDialogWindows(Context ctx) {
        try {
            Class<?> wmgClass = Class.forName("android.view.WindowManagerGlobal");
            Method getInstance = wmgClass.getMethod("getInstance");
            Object wmg = getInstance.invoke(null);
            if (wmg == null) return;
            Field viewsField = wmgClass.getDeclaredField("mViews");
            viewsField.setAccessible(true);
            Object raw = viewsField.get(wmg);
            if (!(raw instanceof List<?> list) || list.isEmpty()) return;
            Activity act = Utils.findActivity(ctx);
            View actDecor = (act != null && act.getWindow() != null) ? act.getWindow().getDecorView() : null;
            for (int i = list.size() - 1; i >= 0; i--) {
                Object item = list.get(i);
                if (!(item instanceof View decor) || decor == actDecor || !decor.isShown()) continue;
                if (scanTreeForPlayerOptions(decor)) return;
            }
        } catch (Throwable ignored) {
            // Silently ignored if restricted by Android hidden API policy.
        }
    }

    private static void tryInjectFromAnchor(View searchRoot, View statsBtn) {
        if (statsBtn == null) return;
        Context ctx = statsBtn.getContext();
        if (isMainSettingsActivity(ctx)) return;

        // 1. Walk up to find a vertical LinearLayout holding the menu items.
        View childInList = statsBtn;
        ViewParent parent = statsBtn.getParent();
        for (int depth = 0; depth < 5 && parent instanceof ViewGroup group; depth++) {
            if (isForbiddenHost(group)) break;
            if (group.findViewWithTag(TAG_KIZU_SECTION) != null) {
                cacheAudioOnlyInside(group);
                return;
            }
            if (group instanceof LinearLayout ll && ll.getOrientation() == LinearLayout.VERTICAL
                    && ll.getChildCount() >= 2) {
                cacheAudioOnlyInside(ll);
                injectIntoVerticalLinearLayout(ll, childInList, findMenuRootForDismiss(ll, searchRoot));
                return;
            }
            childInList = group;
            parent = group.getParent();
        }

        // 2. Fallback: direct ConstraintLayout parent containing video_debug_info_button.
        childInList = statsBtn;
        parent = statsBtn.getParent();
        for (int depth = 0; depth < 4 && parent instanceof ViewGroup group; depth++) {
            if (isForbiddenHost(group)) break;
            if (group.findViewWithTag(TAG_KIZU_SECTION) != null) {
                cacheAudioOnlyInside(group);
                return;
            }
            if (group instanceof ConstraintLayout cl && cl.getChildCount() >= 2) {
                cacheAudioOnlyInside(cl);
                injectIntoConstraintLayout(cl, childInList, findMenuRootForDismiss(cl, searchRoot));
                return;
            }
            childInList = group;
            parent = group.getParent();
        }

        // 3. Fallback: try injecting into the nearest menu root container.
        View menuRoot = findMenuRootForDismiss(statsBtn, searchRoot);
        if (menuRoot != null) {
            tryInjectIntoMenuRoot(menuRoot);
        }
    }

    private static void tryInjectIntoMenuRoot(View menuRoot) {
        if (menuRoot == null || isForbiddenHost(menuRoot)) return;
        if (menuRoot.findViewWithTag(TAG_KIZU_SECTION) != null) {
            cacheAudioOnlyInside(menuRoot);
            return;
        }
        cacheAudioOnlyInside(menuRoot);

        // Prefer a vertical LinearLayout menu list inside menuRoot if one exists.
        LinearLayout verticalList = findBestVerticalList(menuRoot, 0);
        if (verticalList != null && !isForbiddenHost(verticalList)) {
            if (verticalList.findViewWithTag(TAG_KIZU_SECTION) == null) {
                injectIntoVerticalLinearLayout(verticalList, null, menuRoot);
            }
            return;
        }

        // Next prefer a ConstraintLayout holding menu rows (without wrapping/reparenting).
        if (menuRoot instanceof ConstraintLayout cl) {
            injectIntoConstraintLayout(cl, null, menuRoot);
            return;
        }

        // Next handle a vertical LinearLayout root directly.
        if (menuRoot instanceof LinearLayout ll && ll.getOrientation() == LinearLayout.VERTICAL) {
            injectIntoVerticalLinearLayout(ll, null, menuRoot);
            return;
        }

        // Next handle FrameLayout (e.g. design_bottom_sheet around RecyclerView / ComposeView).
        if (menuRoot instanceof FrameLayout fl) {
            injectDockedIntoFrameLayout(fl, menuRoot);
            return;
        }

        if (menuRoot instanceof ViewGroup vg && designBottomSheetId != 0) {
            View sheet = vg.findViewById(designBottomSheetId);
            if (sheet instanceof FrameLayout fl && fl.findViewWithTag(TAG_KIZU_SECTION) == null) {
                injectDockedIntoFrameLayout(fl, menuRoot);
            }
        }
    }

    private static void injectIntoVerticalLinearLayout(LinearLayout list, View afterChild, View menuRoot) {
        if (list == null || list.findViewWithTag(TAG_KIZU_SECTION) != null) return;
        Context ctx = list.getContext();
        RowStyle style = sampleRowStyle(list, afterChild);
        LinearLayout section = buildKizuSection(ctx, style, menuRoot, false);

        int insertIndex = list.getChildCount();
        if (afterChild != null) {
            int idx = list.indexOfChild(afterChild);
            if (idx >= 0) insertIndex = idx + 1;
        }
        list.addView(section, insertIndex, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private static void injectIntoConstraintLayout(ConstraintLayout cl, View anchorChild, View menuRoot) {
        if (cl == null || cl.findViewWithTag(TAG_KIZU_SECTION) != null) return;
        Context ctx = cl.getContext();
        RowStyle style = sampleRowStyle(cl, anchorChild);

        ViewParent p = cl.getParent();
        boolean scrollableContent = p instanceof ScrollView
                || (p != null && p.getClass().getName().toLowerCase(Locale.ROOT).contains("scrollview"))
                || (cl.getLayoutParams() != null && cl.getLayoutParams().height == ViewGroup.LayoutParams.WRAP_CONTENT);

        LinearLayout section = buildKizuSection(ctx, style, menuRoot, !scrollableContent);
        section.setId(View.generateViewId());

        ConstraintLayout.LayoutParams lp = new ConstraintLayout.LayoutParams(
                ConstraintLayout.LayoutParams.MATCH_PARENT,
                ConstraintLayout.LayoutParams.WRAP_CONTENT);
        lp.startToStart = ConstraintLayout.LayoutParams.PARENT_ID;
        lp.endToEnd = ConstraintLayout.LayoutParams.PARENT_ID;

        if (scrollableContent) {
            View bottomMost = findBottomMostChildWithId(cl, anchorChild);
            if (bottomMost != null && bottomMost.getId() != View.NO_ID) {
                ViewGroup.LayoutParams blp = bottomMost.getLayoutParams();
                if (blp instanceof ConstraintLayout.LayoutParams clp
                        && clp.bottomToBottom == ConstraintLayout.LayoutParams.PARENT_ID) {
                    clp.bottomToBottom = ConstraintLayout.LayoutParams.UNSET;
                    bottomMost.setLayoutParams(clp);
                }
                lp.topToBottom = bottomMost.getId();
                lp.bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID;
            } else {
                lp.bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID;
            }
        } else {
            lp.bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID;
        }
        cl.addView(section, lp);
    }

    private static void injectDockedIntoFrameLayout(FrameLayout fl, View menuRoot) {
        if (fl == null || fl.findViewWithTag(TAG_KIZU_SECTION) != null) return;
        Context ctx = fl.getContext();
        RowStyle style = sampleRowStyle(fl, null);
        LinearLayout section = buildKizuSection(ctx, style, menuRoot, true);

        // Give any RecyclerView / ScrollView inside the sheet room at the bottom so no Twitch row is covered.
        View scrollChild = findScrollableChild(fl);
        if (scrollChild instanceof ViewGroup vg) {
            int extraBottom = TwitchUi.dp(ctx, 108f);
            if (vg.getPaddingBottom() < extraBottom) {
                vg.setClipToPadding(false);
                vg.setPadding(vg.getPaddingLeft(), vg.getPaddingTop(), vg.getPaddingRight(), extraBottom);
            }
        }

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        section.setElevation(TwitchUi.dp(ctx, 4f));
        fl.addView(section, lp);
    }

    private static LinearLayout buildKizuSection(Context ctx, RowStyle style, View menuRoot, boolean opaqueBackground) {
        LinearLayout section = new LinearLayout(ctx);
        section.setTag(TAG_KIZU_SECTION);
        section.setOrientation(LinearLayout.VERTICAL);
        section.setClickable(true);
        if (opaqueBackground) {
            section.setBackgroundColor(SettingsUi.surfaceColor(ctx));
        }

        // Subtle divider separating Twitch's options from Kizu's options.
        View divider = new View(ctx);
        int divColor = Color.argb(38, Color.red(style.textColor), Color.green(style.textColor), Color.blue(style.textColor));
        divider.setBackgroundColor(divColor);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, TwitchUi.dp(ctx, 0.75f)));
        divLp.topMargin = TwitchUi.dp(ctx, 4f);
        divLp.bottomMargin = TwitchUi.dp(ctx, 4f);
        section.addView(divider, divLp);

        int iconSize = TwitchUi.dp(ctx, 22f);

        // Row 1: チャット設定
        Drawable chatDrawable = null;
        int chatIconRes = Utils.getResourceId(ctx, "ic_chat_settings", "drawable");
        if (chatIconRes != 0) {
            try {
                Drawable raw = ctx.getDrawable(chatIconRes);
                if (raw != null) chatDrawable = raw.mutate();
            } catch (Throwable ignored) {}
        }
        View chatRow = buildMenuRow(ctx, "チャット設定", chatDrawable, iconSize, style, v -> {
            dismissMenuAndRun(v, menuRoot, () -> {
                try {
                    KizuHooks.openChatSettings();
                } catch (Throwable t) {
                    Log.w(TAG, "openChatSettings failed: " + t.getMessage());
                }
            });
        });
        section.addView(chatRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Row 2: 弾幕の設定
        Drawable danmakuIcon = null;
        try {
            danmakuIcon = DanmakuPatch.createQuickSettingsIcon(iconSize);
        } catch (Throwable ignored) {}
        View danmakuRow = buildMenuRow(ctx, "弾幕の設定", danmakuIcon, iconSize, style, v -> {
            dismissMenuAndRun(v, menuRoot, () -> {
                try {
                    DanmakuPatch.openQuickSettings();
                } catch (Throwable t) {
                    Log.w(TAG, "openQuickSettings failed: " + t.getMessage());
                }
            });
        });
        section.addView(danmakuRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return section;
    }

    private static View buildMenuRow(Context ctx, String title, Drawable iconDrawable, int iconSize,
                                     RowStyle style, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(style.minHeight);
        row.setPadding(style.padLeft, TwitchUi.dp(ctx, 10f), style.padRight, TwitchUi.dp(ctx, 10f));
        row.setBackground(TwitchUi.selectableBackground(ctx));
        row.setClickable(true);
        row.setFocusable(true);
        row.setContentDescription(title);
        row.setOnClickListener(onClick);

        if (iconDrawable != null) {
            ImageView iv = new ImageView(ctx);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iv.setImageDrawable(iconDrawable);
            iv.setImageTintList(ColorStateList.valueOf(style.textColor));
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(iconSize, iconSize);
            ilp.rightMargin = TwitchUi.dp(ctx, 16f);
            row.addView(iv, ilp);
        }

        TextView label = new TextView(ctx);
        label.setText(title);
        label.setTextColor(style.textColor);
        label.setTextSize(TypedValue.COMPLEX_UNIT_PX, style.textSizePx);
        label.setTypeface(Typeface.DEFAULT);
        label.setSingleLine(true);
        row.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageView chevron = TwitchUi.createChevronView(ctx);
        chevron.setImageTintList(ColorStateList.valueOf(
                Color.argb(150, Color.red(style.textColor), Color.green(style.textColor), Color.blue(style.textColor))));
        row.addView(chevron);

        return row;
    }

    private static void dismissMenuAndRun(View clickedRow, View menuRoot, Runnable action) {
        try {
            boolean dismissed = false;
            Context ctx = clickedRow.getContext();
            ensureIds(ctx);

            // 1. If inside a Material BottomSheetDialog, tap touch_outside for clean native dismissal.
            View windowRoot = clickedRow.getRootView();
            if (windowRoot != null && touchOutsideId != 0) {
                View touchOutside = windowRoot.findViewById(touchOutsideId);
                if (touchOutside != null && touchOutside.isShown() && touchOutside.isClickable()) {
                    dismissed = touchOutside.performClick();
                }
            }

            // 2. Otherwise try known close/scrim controls inside or directly around menuRoot.
            if (!dismissed && menuRoot != null) {
                dismissed = clickFirstCloseControl(menuRoot);
                if (!dismissed && menuRoot.getParent() instanceof View parentView) {
                    dismissed = clickFirstCloseControl(parentView);
                }
            }
        } catch (Throwable ignored) {}

        MAIN.postDelayed(action, 70L);
    }

    private static boolean clickFirstCloseControl(View container) {
        if (container == null) return false;
        Context ctx = container.getContext();
        for (String name : MENU_CLOSE_IDS) {
            int id = Utils.getResourceId(ctx, name, "id");
            if (id == 0) continue;
            View v = container.findViewById(id);
            if (v != null && v.isShown() && v.isClickable()) {
                try {
                    if (v.performClick()) return true;
                } catch (Throwable ignored) {}
            }
        }
        return false;
    }

    private static View findNativeAudioOnlyView(View anchorView) {
        View cached = nativeAudioOnlyRef.get();
        if (cached != null && cached.isAttachedToWindow()) {
            return cached;
        }

        View[] roots = new View[]{
                anchorView != null ? anchorView.getRootView() : null,
                theatreRootRef.get()
        };
        for (View root : roots) {
            if (root == null) continue;
            Context ctx = root.getContext();
            for (String idName : NATIVE_AUDIO_ONLY_IDS) {
                int id = Utils.getResourceId(ctx, idName, "id");
                if (id == 0) continue;
                View found = root.findViewById(id);
                if (found != null && found.isAttachedToWindow()) {
                    nativeAudioOnlyRef = new WeakReference<>(found);
                    return found;
                }
            }
            if (videoDebugInfoId != 0) {
                View statsBtn = root.findViewById(videoDebugInfoId);
                if (statsBtn != null) {
                    View menuContainer = findMenuRootForDismiss(statsBtn, root);
                    View byLabel = findAudioOnlyByLabel(menuContainer, 0);
                    if (byLabel != null && byLabel.isAttachedToWindow()) {
                        nativeAudioOnlyRef = new WeakReference<>(byLabel);
                        return byLabel;
                    }
                }
            }
        }
        return null;
    }

    private static void cacheAudioOnlyInside(View menuContainer) {
        if (menuContainer == null) return;
        Context ctx = menuContainer.getContext();
        for (String idName : NATIVE_AUDIO_ONLY_IDS) {
            int id = Utils.getResourceId(ctx, idName, "id");
            if (id == 0) continue;
            View found = menuContainer.findViewById(id);
            if (found != null) {
                nativeAudioOnlyRef = new WeakReference<>(found);
                return;
            }
        }
        View byLabel = findAudioOnlyByLabel(menuContainer, 0);
        if (byLabel != null) {
            nativeAudioOnlyRef = new WeakReference<>(byLabel);
        }
    }

    private static View findAudioOnlyByLabel(View view, int depth) {
        if (view == null || depth > 8) return null;
        if (TAG_KIZU_SECTION.equals(view.getTag())) return null;
        String idName = resourceEntryName(view);
        if (idName.contains("audio_and_subtitles")) return null;
        if (idName.contains("audio_only")) return view;

        CharSequence desc = view.getContentDescription();
        if (matchesAudioOnlyLabel(desc) && view.isClickable()) return view;

        if (view instanceof TextView tv) {
            CharSequence txt = tv.getText();
            if (matchesAudioOnlyLabel(txt)) {
                return findClickableAncestorOrSelf(tv);
            }
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                View match = findAudioOnlyByLabel(vg.getChildAt(i), depth + 1);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static boolean matchesAudioOnlyLabel(CharSequence raw) {
        if (raw == null || raw.length() == 0) return false;
        String s = raw.toString().trim().toLowerCase(Locale.ROOT);
        if (s.contains("字幕") || s.contains("subtitle") || s.contains("track") || s.contains("トラック")) {
            return false;
        }
        return s.equals("音声のみ")
                || s.equals("音声のみ再生")
                || s.equals("audio only")
                || s.equals("audio-only")
                || s.startsWith("音声のみ")
                || s.startsWith("audio only");
    }

    private static View findClickableAncestorOrSelf(View v) {
        View cur = v;
        for (int i = 0; i < 4 && cur != null; i++) {
            if (cur.isClickable()) return cur;
            ViewParent p = cur.getParent();
            cur = p instanceof View pv ? pv : null;
        }
        return v;
    }

    private static boolean looksLikePlayerOptionsRoot(View view, int depth) {
        if (view == null || depth > 3) return false;
        String name = resourceEntryName(view);
        if (name.startsWith("settings_menu")
                || name.startsWith("player_settings")
                || name.startsWith("video_settings")
                || name.startsWith("playback_options")
                || name.equals("video_debug_info_button")) {
            return true;
        }
        if (view instanceof ViewGroup vg) {
            int limit = Math.min(vg.getChildCount(), 12);
            for (int i = 0; i < limit; i++) {
                if (looksLikePlayerOptionsRoot(vg.getChildAt(i), depth + 1)) return true;
            }
        }
        return false;
    }

    private static View findSettingsMenuView(View view, int depth) {
        if (view == null || depth > 7) return null;
        String name = resourceEntryName(view);
        if (name.startsWith("settings_menu") || name.startsWith("player_settings")) {
            return view;
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                View found = findSettingsMenuView(vg.getChildAt(i), depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static LinearLayout findBestVerticalList(View view, int depth) {
        if (view == null || depth > 5) return null;
        if (view instanceof LinearLayout ll && ll.getOrientation() == LinearLayout.VERTICAL
                && ll.getChildCount() >= 2 && !isForbiddenHost(ll)) {
            return ll;
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                LinearLayout found = findBestVerticalList(vg.getChildAt(i), depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static View findScrollableChild(ViewGroup parent) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            View child = parent.getChildAt(i);
            if (TAG_KIZU_SECTION.equals(child.getTag())) continue;
            String cn = child.getClass().getName().toLowerCase(Locale.ROOT);
            if (cn.contains("recyclerview") || cn.contains("scrollview") || cn.contains("listview")) {
                return child;
            }
            if (child instanceof ViewGroup nested) {
                View found = findScrollableChild(nested);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static View findBottomMostChildWithId(ConstraintLayout cl, View preferred) {
        View best = null;
        int maxBottom = Integer.MIN_VALUE;
        for (int i = 0; i < cl.getChildCount(); i++) {
            View child = cl.getChildAt(i);
            if (child.getVisibility() == View.GONE || child.getId() == View.NO_ID) continue;
            if (TAG_KIZU_SECTION.equals(child.getTag())) continue;
            int bottom = child.getBottom();
            if (bottom > maxBottom) {
                maxBottom = bottom;
                best = child;
            }
        }
        if (best != null && maxBottom > 0) return best;
        if (preferred != null && preferred.getParent() == cl && preferred.getId() != View.NO_ID) {
            return preferred;
        }
        for (int i = cl.getChildCount() - 1; i >= 0; i--) {
            View child = cl.getChildAt(i);
            if (child.getId() != View.NO_ID && !TAG_KIZU_SECTION.equals(child.getTag())) {
                return child;
            }
        }
        return null;
    }

    private static View findMenuRootForDismiss(View start, View boundary) {
        View cur = start;
        View best = start;
        for (int depth = 0; depth < 6 && cur != null && cur != boundary; depth++) {
            String name = resourceEntryName(cur);
            if (name.startsWith("settings_menu")
                    || name.startsWith("player_settings")
                    || name.equals("design_bottom_sheet")) {
                best = cur;
            }
            ViewParent p = cur.getParent();
            if (!(p instanceof View pv) || isForbiddenHost(pv)) break;
            cur = pv;
        }
        return best;
    }

    private static RowStyle sampleRowStyle(ViewGroup container, View sampleRow) {
        Context ctx = container.getContext();
        int defaultTextColor = SettingsUi.primaryTextColor(ctx);
        int textColor = defaultTextColor;
        float textSizePx = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, 15f, ctx.getResources().getDisplayMetrics());
        int padLeft = TwitchUi.dp(ctx, 16f);
        int padRight = TwitchUi.dp(ctx, 16f);
        int minHeight = TwitchUi.dp(ctx, 48f);

        View probe = sampleRow;
        if (probe == null) {
            for (int i = 0; i < container.getChildCount(); i++) {
                View c = container.getChildAt(i);
                if (c.getVisibility() != View.GONE && !TAG_KIZU_SECTION.equals(c.getTag())) {
                    probe = c;
                    break;
                }
            }
        }

        if (probe != null) {
            if (probe.getPaddingLeft() >= TwitchUi.dp(ctx, 8f)) padLeft = probe.getPaddingLeft();
            if (probe.getPaddingRight() >= TwitchUi.dp(ctx, 8f)) padRight = probe.getPaddingRight();
            int h = probe.getMinimumHeight();
            if (h >= TwitchUi.dp(ctx, 40f) && h <= TwitchUi.dp(ctx, 64f)) minHeight = h;

            TextView tv = findFirstTextView(probe, 0);
            if (tv != null) {
                int sampled = tv.getCurrentTextColor();
                if (Color.alpha(sampled) > 128) textColor = sampled;
                float ts = tv.getTextSize();
                if (ts >= TwitchUi.dp(ctx, 12f) && ts <= TwitchUi.dp(ctx, 18f)) textSizePx = ts;
            }
        }
        return new RowStyle(textColor, textSizePx, padLeft, padRight, minHeight);
    }

    private static TextView findFirstTextView(View view, int depth) {
        if (view == null || depth > 5) return null;
        if (view instanceof TextView tv && tv.getText() != null && tv.getText().length() > 0) {
            return tv;
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                TextView found = findFirstTextView(vg.getChildAt(i), depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static boolean isForbiddenHost(View view) {
        if (view == null) return true;
        int id = view.getId();
        if (id == android.R.id.content) return true;
        String name = resourceEntryName(view);
        return name.equals("theatre_root_container")
                || name.equals("player_overlay_container")
                || name.equals("player_view_delegate")
                || name.equals("draggable_layout")
                || name.equals("fragment_container");
    }

    private static boolean isMainSettingsActivity(Context ctx) {
        Activity act = Utils.findActivity(ctx);
        if (act == null) return false;
        String name = act.getClass().getName();
        return name.contains("SettingsActivity");
    }

    private static String resourceEntryName(View view) {
        if (view == null) return "";
        int id = view.getId();
        if (id == View.NO_ID || id == 0) return "";
        try {
            return view.getResources().getResourceEntryName(id).toLowerCase(Locale.ROOT);
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static void ensureIds(Context ctx) {
        if (videoDebugInfoId == -1) {
            videoDebugInfoId = Utils.getResourceId(ctx, "video_debug_info_button", "id");
        }
        if (designBottomSheetId == -1) {
            designBottomSheetId = Utils.getResourceId(ctx, "design_bottom_sheet", "id");
        }
        if (touchOutsideId == -1) {
            touchOutsideId = Utils.getResourceId(ctx, "touch_outside", "id");
        }
        if (settingsButtonId == -1) {
            settingsButtonId = Utils.getResourceId(ctx, "settings_button", "id");
        }
    }

    private static final class RowStyle {
        final int textColor;
        final float textSizePx;
        final int padLeft;
        final int padRight;
        final int minHeight;

        RowStyle(int textColor, float textSizePx, int padLeft, int padRight, int minHeight) {
            this.textColor = textColor;
            this.textSizePx = textSizePx;
            this.padLeft = padLeft;
            this.padRight = padRight;
            this.minHeight = minHeight;
        }
    }
}
