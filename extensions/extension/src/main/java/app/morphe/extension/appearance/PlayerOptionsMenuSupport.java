package app.morphe.extension.appearance;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.view.WindowInsets;
import android.view.accessibility.AccessibilityEvent;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.constraintlayout.widget.ConstraintLayout;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;

import app.morphe.extension.Utils;
import app.morphe.extension.settings.SettingsUi;
import app.morphe.extension.settings.TwitchUi;
import io.github.bakwudo.uyu.extension.danmaku.DanmakuPatch;

/**
 * Injects Kizu's "チャット設定" and "弾幕の設定" entries into Twitch's player options (gear)
 * menu across all Twitch 31.3.1 menu surfaces:
 * <ul>
 *   <li>Material {@code BottomSheetDialog} / {@code BottomSheetDialogFragment}</li>
 *   <li>Jetpack Compose {@code ModalBottomSheet} ({@code DialogWrapper} / {@code ComponentDialog})</li>
 *   <li>Inline visible XML overlays inside Theatre ({@code settings_menu*} / {@code video_debug_info_button})</li>
 * </ul>
 */
public final class PlayerOptionsMenuSupport {
    private static final String TAG = "KizuPlayerOptions";
    private static final String TAG_KIZU_SECTION = "kizu_player_options_section";
    private static final long GEAR_CLICK_WINDOW_MS = 2500L;
    private static final int MAX_TRACKED_DIALOGS = 8;

    private static final String[] GEAR_BUTTON_IDS = {
            "settings_button",
            "player_settings_button"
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
    private static final Set<View> HOOKED_GEAR_BUTTONS = Collections.newSetFromMap(new WeakHashMap<>());
    private static final List<WeakReference<Dialog>> RECENT_DIALOGS = new ArrayList<>();

    private static volatile int videoDebugInfoId = -1;
    private static volatile int designBottomSheetId = -1;
    private static volatile int touchOutsideId = -1;
    private static volatile long lastGearClickMs;
    private static volatile WeakReference<View> theatreRootRef = new WeakReference<>(null);

    private PlayerOptionsMenuSupport() {}

    /**
     * Bytecode hook called from {@code PlayerMenuAndAudioPatch} at the end of every direct
     * {@code android.app.Dialog} subclass constructor (catches Material BottomSheetDialog,
     * AppCompatDialog, and Jetpack Compose ModalBottomSheet DialogWrapper on Android 17).
     */
    public static void onDialogCreated(Dialog dialog) {
        if (dialog == null) return;
        try {
            synchronized (RECENT_DIALOGS) {
                Iterator<WeakReference<Dialog>> it = RECENT_DIALOGS.iterator();
                boolean exists = false;
                while (it.hasNext()) {
                    Dialog existing = it.next().get();
                    if (existing == null) {
                        it.remove();
                    } else if (existing == dialog) {
                        exists = true;
                    }
                }
                if (!exists) {
                    while (RECENT_DIALOGS.size() >= MAX_TRACKED_DIALOGS) {
                        RECENT_DIALOGS.remove(0);
                    }
                    RECENT_DIALOGS.add(new WeakReference<>(dialog));
                }
            }

            boolean gearRecent = isWithinGearClickWindow();
            View tr = theatreRootRef.get();
            boolean inTheatre = tr != null && tr.isAttachedToWindow();
            if (gearRecent || inTheatre) {
                WeakReference<Dialog> ref = new WeakReference<>(dialog);
                Runnable tryNow = () -> {
                    Dialog d = ref.get();
                    if (d == null || !d.isShowing()) return;
                    if (isWithinGearClickWindow() || looksLikePlayerOptionsDialog(d)) {
                        tryInjectIntoDialog(d);
                    }
                };
                MAIN.postDelayed(tryNow, 60L);
                MAIN.postDelayed(tryNow, 200L);
                MAIN.postDelayed(tryNow, 450L);
            }
        } catch (Throwable ignored) {}
    }

    /** Called from {@code HidePromotionsPatch.onViewCreated(View)} on every Twitch BaseViewDelegate. */
    public static void onViewCreated(View root) {
        if (root == null) return;
        try {
            Context ctx = root.getContext();
            if (isMainSettingsActivity(ctx)) return;
            ensureIds(ctx);

            if (looksLikePlayerOptionsRoot(root, 0)) {
                WeakReference<View> ref = new WeakReference<>(root);
                MAIN.postDelayed(() -> {
                    View r = ref.get();
                    if (r != null && r.isAttachedToWindow() && r.isShown()) {
                        tryInjectIntoInlineMenu(r);
                    }
                }, 80L);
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
            ensureIds(theatreRoot.getContext());
            hookGearButtonsIn(controls);
            WeakReference<View> controlsRef = new WeakReference<>(controls);
            theatreRoot.postDelayed(() -> hookGearButtonsIn(controlsRef.get()), 220L);
        } catch (Throwable ignored) {}
    }

    /** Called from {@code DanmakuOverlay.updateButton} whenever Twitch's live gear button is resolved. */
    public static void ensureGearHooked(View gearButton) {
        if (gearButton == null) return;
        synchronized (HOOKED_GEAR_BUTTONS) {
            if (!HOOKED_GEAR_BUTTONS.add(gearButton)) return;
        }
        View.AccessibilityDelegate existing = null;
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                existing = gearButton.getAccessibilityDelegate();
            } catch (Throwable ignored) {}
        }
        if (existing instanceof GearClickDelegate) return;
        gearButton.setAccessibilityDelegate(new GearClickDelegate(existing));
    }

    private static void hookGearButtonsIn(View controls) {
        if (controls == null) return;
        Context ctx = controls.getContext();
        for (String name : GEAR_BUTTON_IDS) {
            int id = Utils.getResourceId(ctx, name, "id");
            if (id == 0) continue;
            View gear = controls.findViewById(id);
            if (gear != null) ensureGearHooked(gear);
        }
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
        lastGearClickMs = SystemClock.uptimeMillis();
        WeakReference<View> ref = new WeakReference<>(gearButton);
        Runnable scan = () -> {
            View g = ref.get();
            if (g != null) scanAfterGearClick(g);
        };
        MAIN.postDelayed(scan, 60L);
        MAIN.postDelayed(scan, 180L);
        MAIN.postDelayed(scan, 400L);
        MAIN.postDelayed(scan, 750L);
    }

    private static boolean isWithinGearClickWindow() {
        return lastGearClickMs > 0L && (SystemClock.uptimeMillis() - lastGearClickMs) <= GEAR_CLICK_WINDOW_MS;
    }

    private static void scanAfterGearClick(View gearButton) {
        try {
            Context ctx = gearButton.getContext();
            if (isMainSettingsActivity(ctx)) return;
            ensureIds(ctx);

            // 1. Check recently created/showing Dialogs (Material BottomSheetDialog & Compose ModalBottomSheet).
            List<Dialog> snapshot;
            synchronized (RECENT_DIALOGS) {
                snapshot = new ArrayList<>(RECENT_DIALOGS.size());
                Iterator<WeakReference<Dialog>> it = RECENT_DIALOGS.iterator();
                while (it.hasNext()) {
                    Dialog d = it.next().get();
                    if (d == null) {
                        it.remove();
                    } else if (d.isShowing()) {
                        snapshot.add(d);
                    }
                }
            }
            for (int i = snapshot.size() - 1; i >= 0; i--) {
                if (tryInjectIntoDialog(snapshot.get(i))) {
                    return;
                }
            }

            // 2. Fallback: check ONLY actually visible inline menus inside the Activity window.
            View root = gearButton.getRootView();
            if (root != null && scanVisibleInlineMenu(root)) return;
            View tr = theatreRootRef.get();
            if (tr != null && tr != root) {
                scanVisibleInlineMenu(tr);
            }
        } catch (Throwable t) {
            Log.w(TAG, "scanAfterGearClick failed: " + t.getMessage());
        }
    }

    private static boolean tryInjectIntoDialog(Dialog dialog) {
        if (dialog == null || !dialog.isShowing()) return false;
        Window window = dialog.getWindow();
        if (window == null) return false;
        View decor = window.getDecorView();
        if (decor == null || !decor.isShown()) return false;

        // Never touch Kizu's own bottom sheets / dialogs.
        if (decor.findViewWithTag(TwitchUi.TAG_KIZU_OWN_DIALOG) != null) return false;
        if (decor.findViewWithTag(TAG_KIZU_SECTION) != null) return true;

        Context ctx = decor.getContext();
        ensureIds(ctx);

        // Case A: Material BottomSheetDialog (design_bottom_sheet FrameLayout).
        if (designBottomSheetId != 0) {
            View sheet = decor.findViewById(designBottomSheetId);
            if (sheet instanceof FrameLayout fl && fl.isShown()) {
                View statsBtn = videoDebugInfoId != 0 ? fl.findViewById(videoDebugInfoId) : null;
                if (statsBtn != null && statsBtn.isShown() && injectFromVisibleAnchor(fl, statsBtn, dialog)) {
                    return true;
                }
                LinearLayout verticalList = findBestVisibleVerticalList(fl, 0);
                if (verticalList != null) {
                    injectIntoVerticalLinearLayout(verticalList, null, fl, dialog);
                    return true;
                }
                injectDockedIntoBottomSheet(fl, decor, dialog);
                return true;
            }
        }

        // Case B: Jetpack Compose ModalBottomSheet or custom Dialog (android.R.id.content FrameLayout).
        View content = decor.findViewById(android.R.id.content);
        if (content instanceof FrameLayout fl && fl.isShown()) {
            View statsBtn = videoDebugInfoId != 0 ? fl.findViewById(videoDebugInfoId) : null;
            if (statsBtn != null && statsBtn.isShown() && injectFromVisibleAnchor(fl, statsBtn, dialog)) {
                return true;
            }
            LinearLayout verticalList = findBestVisibleVerticalList(fl, 0);
            if (verticalList != null) {
                injectIntoVerticalLinearLayout(verticalList, null, fl, dialog);
                return true;
            }
            injectFloatingBarIntoDialogContent(fl, dialog);
            return true;
        }
        return false;
    }

    private static boolean scanVisibleInlineMenu(View root) {
        if (root == null || !root.isShown()) return false;
        if (videoDebugInfoId != 0) {
            View statsBtn = root.findViewById(videoDebugInfoId);
            if (statsBtn != null && statsBtn.isShown() && statsBtn.getWidth() > 0 && statsBtn.getHeight() > 0) {
                if (injectFromVisibleAnchor(root, statsBtn, null)) return true;
            }
        }
        View settingsMenuView = findVisibleSettingsMenuView(root, 0);
        if (settingsMenuView != null) {
            return tryInjectIntoInlineMenu(settingsMenuView);
        }
        if (designBottomSheetId != 0) {
            View sheet = root.findViewById(designBottomSheetId);
            if (sheet instanceof FrameLayout fl && fl.isShown() && fl.getHeight() > 0
                    && fl.findViewWithTag(TwitchUi.TAG_KIZU_OWN_DIALOG) == null) {
                if (fl.findViewWithTag(TAG_KIZU_SECTION) == null) {
                    injectDockedIntoBottomSheet(fl, fl, null);
                }
                return true;
            }
        }
        return false;
    }

    private static boolean injectFromVisibleAnchor(View searchRoot, View statsBtn, Dialog dialog) {
        if (statsBtn == null) return false;
        View childInList = statsBtn;
        ViewParent parent = statsBtn.getParent();
        for (int depth = 0; depth < 5 && parent instanceof ViewGroup group; depth++) {
            if (isForbiddenHost(group)) break;
            if (group.findViewWithTag(TAG_KIZU_SECTION) != null) return true;
            if (group instanceof LinearLayout ll && ll.getOrientation() == LinearLayout.VERTICAL
                    && ll.getChildCount() >= 2) {
                injectIntoVerticalLinearLayout(ll, childInList, findMenuRootForDismiss(ll, searchRoot), dialog);
                return true;
            }
            childInList = group;
            parent = group.getParent();
        }

        childInList = statsBtn;
        parent = statsBtn.getParent();
        for (int depth = 0; depth < 4 && parent instanceof ViewGroup group; depth++) {
            if (isForbiddenHost(group)) break;
            if (group.findViewWithTag(TAG_KIZU_SECTION) != null) return true;
            if (group instanceof ConstraintLayout cl && cl.getChildCount() >= 2) {
                injectIntoConstraintLayout(cl, childInList, findMenuRootForDismiss(cl, searchRoot), dialog);
                return true;
            }
            childInList = group;
            parent = group.getParent();
        }
        return false;
    }

    private static boolean tryInjectIntoInlineMenu(View menuRoot) {
        if (menuRoot == null || isForbiddenHost(menuRoot) || !menuRoot.isShown()) return false;
        if (menuRoot.findViewWithTag(TAG_KIZU_SECTION) != null) return true;

        LinearLayout verticalList = findBestVisibleVerticalList(menuRoot, 0);
        if (verticalList != null) {
            injectIntoVerticalLinearLayout(verticalList, null, menuRoot, null);
            return true;
        }
        if (menuRoot instanceof ConstraintLayout cl) {
            injectIntoConstraintLayout(cl, null, menuRoot, null);
            return true;
        }
        if (menuRoot instanceof LinearLayout ll && ll.getOrientation() == LinearLayout.VERTICAL) {
            injectIntoVerticalLinearLayout(ll, null, menuRoot, null);
            return true;
        }
        if (menuRoot instanceof FrameLayout fl) {
            injectDockedIntoBottomSheet(fl, menuRoot, null);
            return true;
        }
        return false;
    }

    private static void injectIntoVerticalLinearLayout(LinearLayout list, View afterChild,
                                                       View menuRoot, Dialog dialog) {
        if (list == null || list.findViewWithTag(TAG_KIZU_SECTION) != null) return;
        Context ctx = list.getContext();
        RowStyle style = sampleRowStyle(list, afterChild);
        LinearLayout section = buildKizuStackedSection(ctx, style, menuRoot, dialog, false);

        int insertIndex = list.getChildCount();
        if (afterChild != null) {
            int idx = list.indexOfChild(afterChild);
            if (idx >= 0) insertIndex = idx + 1;
        }
        list.addView(section, insertIndex, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private static void injectIntoConstraintLayout(ConstraintLayout cl, View anchorChild,
                                                   View menuRoot, Dialog dialog) {
        if (cl == null || cl.findViewWithTag(TAG_KIZU_SECTION) != null) return;
        Context ctx = cl.getContext();
        RowStyle style = sampleRowStyle(cl, anchorChild);

        ViewParent p = cl.getParent();
        boolean scrollableContent = p instanceof ScrollView
                || (p != null && p.getClass().getName().toLowerCase(Locale.ROOT).contains("scrollview"))
                || (cl.getLayoutParams() != null && cl.getLayoutParams().height == ViewGroup.LayoutParams.WRAP_CONTENT);

        LinearLayout section = buildKizuStackedSection(ctx, style, menuRoot, dialog, !scrollableContent);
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

    /**
     * Docks Kizu's 2-row section at the bottom of a Material BottomSheet ({@code design_bottom_sheet})
     * and adds bottom margin to the existing child (zero reparenting, zero overlap even with ComposeView).
     */
    private static void injectDockedIntoBottomSheet(FrameLayout sheet, View menuRoot, Dialog dialog) {
        if (sheet == null || sheet.findViewWithTag(TAG_KIZU_SECTION) != null) return;
        Context ctx = sheet.getContext();
        RowStyle style = sampleRowStyle(sheet, null);
        LinearLayout section = buildKizuStackedSection(ctx, style, menuRoot, dialog, true);
        int barHeight = TwitchUi.dp(ctx, 108f);

        for (int i = 0; i < sheet.getChildCount(); i++) {
            View child = sheet.getChildAt(i);
            if (TAG_KIZU_SECTION.equals(child.getTag())) continue;
            ViewGroup.LayoutParams clp = child.getLayoutParams();
            if (clp instanceof ViewGroup.MarginLayoutParams mlp && mlp.bottomMargin < barHeight) {
                mlp.bottomMargin = barHeight;
                child.setLayoutParams(mlp);
            }
        }

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        section.setElevation(TwitchUi.dp(ctx, 6f));
        section.setTranslationZ(TwitchUi.dp(ctx, 6f));
        sheet.addView(section, lp);
    }

    /**
     * Docks a sleek Twitch-native 2-button pill card at the bottom of a full-screen Jetpack Compose
     * {@code ModalBottomSheet} dialog window ({@code android.R.id.content}), cleanly respecting
     * navigation bar insets.
     */
    private static void injectFloatingBarIntoDialogContent(FrameLayout content, Dialog dialog) {
        if (content == null || content.findViewWithTag(TAG_KIZU_SECTION) != null) return;
        Context ctx = content.getContext();

        LinearLayout bar = new LinearLayout(ctx);
        bar.setTag(TAG_KIZU_SECTION);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        int hPad = TwitchUi.dp(ctx, 8f);
        int vPad = TwitchUi.dp(ctx, 6f);
        bar.setPadding(hPad, vPad, hPad, vPad);
        bar.setBackground(TwitchUi.roundedRect(
                SettingsUi.surfaceColor(ctx),
                TwitchUi.dp(ctx, 14f),
                Math.max(1, TwitchUi.dp(ctx, 1f)),
                SettingsUi.borderColor(ctx)));
        bar.setElevation(TwitchUi.dp(ctx, 16f));
        bar.setTranslationZ(TwitchUi.dp(ctx, 32f));
        bar.setClickable(true);

        int textColor = SettingsUi.primaryTextColor(ctx);
        int iconSize = TwitchUi.dp(ctx, 20f);

        View chatBtn = buildCompactActionButton(ctx, "チャット設定", loadChatIcon(ctx), iconSize, textColor, v -> {
            dismissMenuAndRun(v, content, dialog, () -> {
                try { KizuHooks.openChatSettings(); } catch (Throwable ignored) {}
            });
        });
        View danmakuBtn = buildCompactActionButton(ctx, "弾幕の設定", loadDanmakuIcon(iconSize), iconSize, textColor, v -> {
            dismissMenuAndRun(v, content, dialog, () -> {
                try { DanmakuPatch.openQuickSettings(); } catch (Throwable ignored) {}
            });
        });

        bar.addView(chatBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        View vDiv = new View(ctx);
        vDiv.setBackgroundColor(SettingsUi.dividerColor(ctx));
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                Math.max(1, TwitchUi.dp(ctx, 0.75f)), TwitchUi.dp(ctx, 24f));
        divLp.leftMargin = TwitchUi.dp(ctx, 4f);
        divLp.rightMargin = TwitchUi.dp(ctx, 4f);
        bar.addView(vDiv, divLp);

        bar.addView(danmakuBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        int bottomInset = resolveBottomNavInset(content);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        lp.leftMargin = TwitchUi.dp(ctx, 12f);
        lp.rightMargin = TwitchUi.dp(ctx, 12f);
        lp.bottomMargin = bottomInset + TwitchUi.dp(ctx, 10f);
        content.addView(bar, lp);
    }

    private static View buildCompactActionButton(Context ctx, String title, Drawable iconDrawable,
                                                 int iconSize, int textColor, View.OnClickListener onClick) {
        LinearLayout btn = new LinearLayout(ctx);
        btn.setOrientation(LinearLayout.HORIZONTAL);
        btn.setGravity(Gravity.CENTER);
        btn.setMinimumHeight(TwitchUi.dp(ctx, 42f));
        btn.setPadding(TwitchUi.dp(ctx, 10f), TwitchUi.dp(ctx, 8f), TwitchUi.dp(ctx, 10f), TwitchUi.dp(ctx, 8f));
        btn.setBackground(TwitchUi.ripple(ctx, null, TwitchUi.dp(ctx, 10f)));
        btn.setClickable(true);
        btn.setFocusable(true);
        btn.setContentDescription(title);
        btn.setOnClickListener(onClick);

        if (iconDrawable != null) {
            ImageView iv = new ImageView(ctx);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iv.setImageDrawable(iconDrawable);
            iv.setImageTintList(ColorStateList.valueOf(textColor));
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(iconSize, iconSize);
            ilp.rightMargin = TwitchUi.dp(ctx, 8f);
            btn.addView(iv, ilp);
        }

        TextView tv = new TextView(ctx);
        tv.setText(title);
        tv.setTextColor(textColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setSingleLine(true);
        btn.addView(tv);
        return btn;
    }

    private static LinearLayout buildKizuStackedSection(Context ctx, RowStyle style, View menuRoot,
                                                        Dialog dialog, boolean opaqueBackground) {
        LinearLayout section = new LinearLayout(ctx);
        section.setTag(TAG_KIZU_SECTION);
        section.setOrientation(LinearLayout.VERTICAL);
        section.setClickable(true);
        if (opaqueBackground) {
            section.setBackgroundColor(SettingsUi.surfaceColor(ctx));
        }

        View divider = new View(ctx);
        int divColor = Color.argb(38, Color.red(style.textColor), Color.green(style.textColor), Color.blue(style.textColor));
        divider.setBackgroundColor(divColor);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, TwitchUi.dp(ctx, 0.75f)));
        divLp.topMargin = TwitchUi.dp(ctx, 4f);
        divLp.bottomMargin = TwitchUi.dp(ctx, 4f);
        section.addView(divider, divLp);

        int iconSize = TwitchUi.dp(ctx, 22f);

        View chatRow = buildMenuRow(ctx, "チャット設定", loadChatIcon(ctx), iconSize, style, v -> {
            dismissMenuAndRun(v, menuRoot, dialog, () -> {
                try { KizuHooks.openChatSettings(); } catch (Throwable ignored) {}
            });
        });
        section.addView(chatRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View danmakuRow = buildMenuRow(ctx, "弾幕の設定", loadDanmakuIcon(iconSize), iconSize, style, v -> {
            dismissMenuAndRun(v, menuRoot, dialog, () -> {
                try { DanmakuPatch.openQuickSettings(); } catch (Throwable ignored) {}
            });
        });
        section.addView(danmakuRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return section;
    }

    private static Drawable loadChatIcon(Context ctx) {
        int res = Utils.getResourceId(ctx, "ic_chat_settings", "drawable");
        if (res == 0) return null;
        try {
            Drawable raw = ctx.getDrawable(res);
            return raw == null ? null : raw.mutate();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Drawable loadDanmakuIcon(int iconSize) {
        try {
            return DanmakuPatch.createQuickSettingsIcon(iconSize);
        } catch (Throwable ignored) {
            return null;
        }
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

    private static void dismissMenuAndRun(View clickedRow, View menuRoot, Dialog dialog, Runnable action) {
        try {
            if (dialog != null && dialog.isShowing()) {
                dialog.dismiss();
            } else {
                boolean dismissed = false;
                Context ctx = clickedRow.getContext();
                ensureIds(ctx);

                View windowRoot = clickedRow.getRootView();
                if (windowRoot != null && touchOutsideId != 0) {
                    View touchOutside = windowRoot.findViewById(touchOutsideId);
                    if (touchOutside != null && touchOutside.isShown() && touchOutside.isClickable()) {
                        dismissed = touchOutside.performClick();
                    }
                }
                if (!dismissed && menuRoot != null) {
                    dismissed = clickFirstCloseControl(menuRoot);
                    if (!dismissed && menuRoot.getParent() instanceof View parentView) {
                        clickFirstCloseControl(parentView);
                    }
                }
            }
        } catch (Throwable ignored) {}

        MAIN.postDelayed(action, 80L);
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

    @SuppressWarnings("deprecation")
    private static int resolveBottomNavInset(View view) {
        try {
            WindowInsets insets = view.getRootWindowInsets();
            if (insets != null) {
                if (Build.VERSION.SDK_INT >= 30) {
                    return insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
                }
                return insets.getSystemWindowInsetBottom();
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    private static boolean looksLikePlayerOptionsDialog(Dialog dialog) {
        if (dialog == null || !dialog.isShowing() || dialog.getWindow() == null) return false;
        View decor = dialog.getWindow().getDecorView();
        if (decor == null || decor.findViewWithTag(TwitchUi.TAG_KIZU_OWN_DIALOG) != null) return false;
        if (isMainSettingsActivity(decor.getContext())) return false;
        ensureIds(decor.getContext());
        if (videoDebugInfoId != 0) {
            View stats = decor.findViewById(videoDebugInfoId);
            if (stats != null && stats.isShown()) return true;
        }
        return containsPlayerOptionsCue(decor, 0);
    }

    private static boolean containsPlayerOptionsCue(View view, int depth) {
        if (view == null || !view.isShown() || depth > 8) return false;
        String idName = resourceEntryName(view);
        if (idName.startsWith("settings_menu")
                || idName.startsWith("player_settings")
                || idName.startsWith("video_settings")
                || idName.startsWith("playback_options")
                || idName.contains("sleep_timer")
                || idName.contains("video_debug_info")
                || idName.contains("low_latency")) {
            return true;
        }
        if (view instanceof TextView tv) {
            CharSequence cs = tv.getText();
            if (cs != null && cs.length() > 0 && cs.length() <= 32) {
                String s = cs.toString().trim().toLowerCase(Locale.ROOT);
                if (s.equals("画質") || s.equals("quality")
                        || s.contains("動画統計") || s.equals("video stats")
                        || s.contains("スリープタイマー") || s.equals("sleep timer")
                        || s.contains("低遅延") || s.equals("low latency")
                        || s.equals("再生速度") || s.equals("playback speed")
                        || s.equals("自動再生") || s.equals("autoplay")) {
                    return true;
                }
            }
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (containsPlayerOptionsCue(vg.getChildAt(i), depth + 1)) return true;
            }
        }
        return false;
    }

    private static boolean looksLikePlayerOptionsRoot(View view, int depth) {
        if (view == null || depth > 3) return false;
        String name = resourceEntryName(view);
        if (name.startsWith("settings_menu")
                || name.startsWith("player_settings")
                || name.startsWith("video_settings")
                || name.startsWith("playback_options")) {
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

    private static View findVisibleSettingsMenuView(View view, int depth) {
        if (view == null || !view.isShown() || depth > 7) return null;
        String name = resourceEntryName(view);
        if ((name.startsWith("settings_menu") || name.startsWith("player_settings"))
                && view.getWidth() > 0 && view.getHeight() > 0) {
            return view;
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                View found = findVisibleSettingsMenuView(vg.getChildAt(i), depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static LinearLayout findBestVisibleVerticalList(View view, int depth) {
        if (view == null || !view.isShown() || depth > 6) return null;
        if (view instanceof LinearLayout ll && ll.getOrientation() == LinearLayout.VERTICAL
                && ll.getChildCount() >= 2 && !isForbiddenHost(ll)) {
            int visibleChildren = 0;
            for (int i = 0; i < ll.getChildCount(); i++) {
                if (ll.getChildAt(i).getVisibility() == View.VISIBLE) visibleChildren++;
            }
            if (visibleChildren >= 2) return ll;
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                LinearLayout found = findBestVisibleVerticalList(vg.getChildAt(i), depth + 1);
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
        int textColor = SettingsUi.primaryTextColor(ctx);
        float textSizePx = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, 15f, ctx.getResources().getDisplayMetrics());
        int padLeft = TwitchUi.dp(ctx, 16f);
        int padRight = TwitchUi.dp(ctx, 16f);
        int minHeight = TwitchUi.dp(ctx, 48f);

        View probe = sampleRow;
        if (probe == null) {
            for (int i = 0; i < container.getChildCount(); i++) {
                View c = container.getChildAt(i);
                if (c.getVisibility() == View.VISIBLE && !TAG_KIZU_SECTION.equals(c.getTag())) {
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
                || name.equals("fragment_container")
                || name.equals("design_bottom_sheet");
    }

    private static boolean isMainSettingsActivity(Context ctx) {
        Activity act = Utils.findActivity(ctx);
        if (act == null) return false;
        return act.getClass().getName().contains("SettingsActivity");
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
