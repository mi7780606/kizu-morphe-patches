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
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowInsets;
import android.view.accessibility.AccessibilityEvent;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;

import androidx.constraintlayout.widget.ConstraintLayout;

import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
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
 * Injects Kizu's "チャット設定" and "弾幕の設定" entries at the top of Twitch 31.3.1's player
 * options (gear) menu across every possible Twitch rendering path:
 * <ol>
 *   <li>Inline {@code RecyclerView} menus (e.g. {@code settings_menu_item} rows inside Theatre)</li>
 *   <li>Inline {@code ScrollView} / {@code LinearLayout} / {@code ConstraintLayout} {@code settings_menu*}</li>
 *   <li>Material {@code BottomSheetDialog} / {@code BottomSheetDialogFragment} (positioned at TOP so
 *       it is never hidden below collapsed peek height or landscape fold)</li>
 *   <li>Jetpack Compose {@code ModalBottomSheet} dialogs and inline {@code ComposeView} sheets</li>
 * </ol>
 */
public final class PlayerOptionsMenuSupport {
    private static final String TAG = "KizuPlayerOptions";
    private static final String TAG_KIZU_SECTION = "kizu_player_options_section";
    private static final String TAG_KIZU_FLOATING = "kizu_player_options_floating";
    private static final long GEAR_CLICK_WINDOW_MS = 1800L;
    private static final int MAX_TRACKED_DIALOGS = 8;
    private static final int MAX_TREE_DEPTH = 28;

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

    public interface WrappedWindowCallback extends Window.Callback {}

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Set<View> HOOKED_GEAR_BUTTONS = Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<View> WATCHED_MENU_ROOTS = Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<View> PRE_TAP_COMPOSE_VIEWS = Collections.newSetFromMap(new WeakHashMap<>());
    private static final List<WeakReference<Dialog>> RECENT_DIALOGS = new ArrayList<>();

    private static volatile int videoDebugInfoId = -1;
    private static volatile int designBottomSheetId = -1;
    private static volatile int touchOutsideId = -1;
    private static volatile int settingsMenuItemLayoutId = -1;
    private static volatile int menuItemTitleId = -1;
    private static volatile int menuItemIconId = -1;
    private static volatile int chatRecyclerId = -1;
    private static volatile int followingRecyclerId = -1;
    private static volatile int theatreRootId = -1;
    private static volatile int playerViewDelegateId = -1;
    private static volatile int playerOverlayId = -1;

    private static volatile long lastExplicitGearClickMs;
    private static volatile WeakReference<View> theatreRootRef = new WeakReference<>(null);
    private static volatile WeakReference<View> activeFloatingBarRef = new WeakReference<>(null);

    private PlayerOptionsMenuSupport() {}

    /** Wraps the Activity Window.Callback once so gear taps are detected reliably even without Accessibility. */
    public static void onActivityResumed(Activity activity) {
        if (activity == null || isMainSettingsActivity(activity)) return;
        Window window = activity.getWindow();
        if (window == null) return;
        try {
            ensureIds(activity);
            Window.Callback current = window.getCallback();
            if (current == null || current instanceof WrappedWindowCallback) return;
            final WeakReference<Activity> actRef = new WeakReference<>(activity);
            InvocationHandler handler = (proxy, method, args) -> {
                if ("dispatchTouchEvent".equals(method.getName())
                        && args != null && args.length == 1 && args[0] instanceof MotionEvent ev) {
                    try {
                        inspectWindowTouch(actRef.get(), ev);
                    } catch (Throwable ignored) {}
                }
                try {
                    return method.invoke(current, args);
                } catch (InvocationTargetException ite) {
                    throw ite.getTargetException();
                }
            };
            Window.Callback wrapped = (Window.Callback) Proxy.newProxyInstance(
                    WrappedWindowCallback.class.getClassLoader(),
                    new Class<?>[]{WrappedWindowCallback.class},
                    handler);
            window.setCallback(wrapped);
        } catch (Throwable t) {
            Log.w(TAG, "Window callback wrap failed: " + t.getMessage());
        }
    }

    /** Bytecode hook called from Compose VerticalTheatre player controls handler. */
    public static void onComposeControlsEvent() {
        Activity act = Utils.getCurrentActivity();
        if (act == null || isMainSettingsActivity(act)) return;
        triggerGearScan(act, false);
    }

    /** Bytecode hook called at the end of every direct {@code android.app.Dialog} subclass constructor. */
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

            if (isWithinExplicitGearWindow()) {
                WeakReference<Dialog> ref = new WeakReference<>(dialog);
                Runnable tryNow = () -> {
                    Dialog d = ref.get();
                    if (d == null || !d.isShowing()) return;
                    if (isWithinExplicitGearWindow()) {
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
                watchLazyMenuRoot(root);
            }
        } catch (Throwable ignored) {}
    }

    /** Called when Theatre / DanmakuOverlay attaches to the player. */
    public static void onTheatreAttached(View theatreRoot, View controls) {
        if (theatreRoot == null) return;
        theatreRootRef = new WeakReference<>(theatreRoot);
        try {
            Context ctx = theatreRoot.getContext();
            ensureIds(ctx);
            Activity act = Utils.findActivity(ctx);
            if (act != null) onActivityResumed(act);
            hookGearButtonsIn(controls);
            WeakReference<View> controlsRef = new WeakReference<>(controls);
            theatreRoot.postDelayed(() -> hookGearButtonsIn(controlsRef.get()), 220L);
        } catch (Throwable ignored) {}
    }

    /** Called from {@code DanmakuOverlay.updateButton} whenever Twitch's live gear button is resolved. */
    public static void ensureGearHooked(View gearButton) {
        if (gearButton == null) return;
        Activity act = Utils.findActivity(gearButton.getContext());
        if (act != null) onActivityResumed(act);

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

    private static void watchLazyMenuRoot(View menuRoot) {
        synchronized (WATCHED_MENU_ROOTS) {
            if (!WATCHED_MENU_ROOTS.add(menuRoot)) return;
        }
        menuRoot.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (isWithinExplicitGearWindow() && v.isShown() && (r - l) > 0 && (b - t) > 0) {
                MAIN.post(() -> {
                    if (isWithinExplicitGearWindow() && v.isShown()
                            && !containsPageRootDescendant(v) && !isVideoStatsTree(v, 0)) {
                        scanAndInjectActivityTree(v, false);
                    }
                });
            }
        });
    }

    private static void inspectWindowTouch(Activity activity, MotionEvent ev) {
        if (activity == null || activity.getWindow() == null || isMainSettingsActivity(activity)) return;
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            View decor = activity.getWindow().getDecorView();
            if (decor != null) {
                synchronized (PRE_TAP_COMPOSE_VIEWS) {
                    PRE_TAP_COMPOSE_VIEWS.clear();
                    collectVisibleComposePanels(decor, 0);
                }
            }
            return;
        }
        if (action != MotionEvent.ACTION_UP) return;

        View decor = activity.getWindow().getDecorView();
        if (decor == null) return;
        float rawX = ev.getRawX();
        float rawY = ev.getRawY();
        int slop = TwitchUi.dp(activity, 14f);

        if (hitAnyGearButton(decor, rawX, rawY, slop)) {
            triggerGearScan(activity, true);
        }
    }

    private static boolean hitAnyGearButton(View root, float rawX, float rawY, int slop) {
        Context ctx = root.getContext();
        int[] loc = new int[2];
        for (String name : GEAR_BUTTON_IDS) {
            int id = Utils.getResourceId(ctx, name, "id");
            if (id == 0) continue;
            if (hitMatchingIdRecursive(root, id, rawX, rawY, slop, loc, 0)) return true;
        }
        return false;
    }

    private static boolean hitMatchingIdRecursive(View v, int targetId, float rawX, float rawY,
                                                  int slop, int[] loc, int depth) {
        if (v == null || !v.isShown() || depth > MAX_TREE_DEPTH) return false;
        if (v.getId() == targetId && v.getWidth() > 0 && v.getHeight() > 0) {
            v.getLocationOnScreen(loc);
            if (rawX >= loc[0] - slop && rawX <= loc[0] + v.getWidth() + slop
                    && rawY >= loc[1] - slop && rawY <= loc[1] + v.getHeight() + slop) {
                return true;
            }
        }
        if (v instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (hitMatchingIdRecursive(vg.getChildAt(i), targetId, rawX, rawY, slop, loc, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hitPlayerRegion(View root, float rawX, float rawY) {
        Context ctx = root.getContext();
        String[] playerIds = {"player_overlay_container", "player_view_delegate"};
        int[] loc = new int[2];
        for (String name : playerIds) {
            int id = Utils.getResourceId(ctx, name, "id");
            if (id == 0) continue;
            View p = root.findViewById(id);
            if (p != null && p.isShown() && p.getWidth() > 0 && p.getHeight() > 0) {
                p.getLocationOnScreen(loc);
                if (rawX >= loc[0] && rawX <= loc[0] + p.getWidth()
                        && rawY >= loc[1] && rawY <= loc[1] + p.getHeight()) {
                    return true;
                }
            }
        }
        return false;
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
                Activity act = Utils.findActivity(host.getContext());
                triggerGearScan(act != null ? act : Utils.getCurrentActivity(), true);
            }
        }
    }

    private static void triggerGearScan(Activity activity, boolean explicitGearTap) {
        if (activity == null) return;
        if (explicitGearTap) {
            lastExplicitGearClickMs = SystemClock.uptimeMillis();
        }
        WeakReference<Activity> ref = new WeakReference<>(activity);
        Runnable scan = () -> {
            Activity a = ref.get();
            if (a != null && !a.isFinishing() && !a.isDestroyed()) {
                runFullOptionsScan(a, explicitGearTap || isWithinExplicitGearWindow());
            }
        };
        MAIN.postDelayed(scan, 60L);
        MAIN.postDelayed(scan, 170L);
        MAIN.postDelayed(scan, 350L);
        if (explicitGearTap) {
            MAIN.postDelayed(scan, 680L);
        }
    }

    private static boolean isWithinExplicitGearWindow() {
        return lastExplicitGearClickMs > 0L
                && (SystemClock.uptimeMillis() - lastExplicitGearClickMs) <= GEAR_CLICK_WINDOW_MS;
    }

    private static void runFullOptionsScan(Activity activity, boolean allowComposeFallback) {
        try {
            if (isMainSettingsActivity(activity)) return;
            ensureIds(activity);

            // 1. Showing Dialogs (Material BottomSheetDialog & Compose ModalBottomSheet).
            List<Dialog> dialogs;
            synchronized (RECENT_DIALOGS) {
                dialogs = new ArrayList<>(RECENT_DIALOGS.size());
                Iterator<WeakReference<Dialog>> it = RECENT_DIALOGS.iterator();
                while (it.hasNext()) {
                    Dialog d = it.next().get();
                    if (d == null) {
                        it.remove();
                    } else if (d.isShowing()) {
                        dialogs.add(d);
                    }
                }
            }
            for (int i = dialogs.size() - 1; i >= 0; i--) {
                Dialog d = dialogs.get(i);
                if ((allowComposeFallback || looksLikePlayerOptionsDialog(d)) && tryInjectIntoDialog(d)) {
                    return;
                }
            }

            // 2. Deep scan of the Activity window (up to depth 28!).
            Window w = activity.getWindow();
            View decor = w == null ? null : w.getDecorView();
            if (decor != null) {
                scanAndInjectActivityTree(decor, allowComposeFallback);
            }
        } catch (Throwable t) {
            Log.w(TAG, "runFullOptionsScan failed: " + t.getMessage());
        }
    }

    private static boolean tryInjectIntoDialog(Dialog dialog) {
        if (dialog == null || !dialog.isShowing()) return false;
        Window window = dialog.getWindow();
        if (window == null) return false;
        View decor = window.getDecorView();
        if (decor == null || !decor.isShown()) return false;
        if (decor.findViewWithTag(TwitchUi.TAG_KIZU_OWN_DIALOG) != null) return false;
        if (isQualityPickerTree(decor, 0) || isVideoStatsTree(decor, 0)) return false;
        if (decor.findViewWithTag(TAG_KIZU_SECTION) != null) {
            lastExplicitGearClickMs = 0L;
            return true;
        }

        ensureIds(decor.getContext());

        // Priority A: Material BottomSheetDialog (design_bottom_sheet FrameLayout).
        if (designBottomSheetId != 0) {
            View sheet = decor.findViewById(designBottomSheetId);
            if (sheet instanceof FrameLayout fl && fl.isShown()) {
                View rv = findOptionsRecyclerView(fl, 0, true);
                if (rv != null && injectAboveRecyclerView(rv, fl, dialog)) {
                    lastExplicitGearClickMs = 0L;
                    return true;
                }

                LinearLayout verticalList = findOptionsLinearLayout(fl, 0, true);
                if (verticalList != null) {
                    injectAtEndOfLinearLayout(verticalList, fl, dialog);
                    lastExplicitGearClickMs = 0L;
                    return true;
                }
                injectAtTopOfFrameSheet(fl, decor, dialog);
                lastExplicitGearClickMs = 0L;
                return true;
            }
        }

        // Priority B: Compose ModalBottomSheet or custom Dialog (android.R.id.content FrameLayout).
        View content = decor.findViewById(android.R.id.content);
        if (content instanceof FrameLayout fl && fl.isShown()) {
            View rv = findOptionsRecyclerView(fl, 0, true);
            if (rv != null && injectAboveRecyclerView(rv, fl, dialog)) {
                lastExplicitGearClickMs = 0L;
                return true;
            }

            LinearLayout verticalList = findOptionsLinearLayout(fl, 0, true);
            if (verticalList != null) {
                injectAtEndOfLinearLayout(verticalList, fl, dialog);
                lastExplicitGearClickMs = 0L;
                return true;
            }
            injectFloatingBarIntoDialogContent(fl, dialog);
            lastExplicitGearClickMs = 0L;
            return true;
        }
        return false;
    }

    private static boolean scanAndInjectActivityTree(View root, boolean allowComposeFallback) {
        if (root == null || !root.isShown()) return false;

        // 1. Visible RecyclerView holding player-options rows (never quality picker or video stats).
        View optionsRv = findOptionsRecyclerView(root, 0, false);
        if (optionsRv != null && !isQualityPickerTree(optionsRv, 0) && !isVideoStatsTree(optionsRv, 0)) {
            View menuRoot = findMenuRootForDismiss(optionsRv, root);
            if (injectAboveRecyclerView(optionsRv, menuRoot, null)) {
                lastExplicitGearClickMs = 0L;
                return true;
            }
            attachFloatingBarForTarget(root, optionsRv, menuRoot);
            lastExplicitGearClickMs = 0L;
            return true;
        }

        // 2. Visible video_debug_info_button inside an inline XML menu.
        if (videoDebugInfoId != 0) {
            View statsBtn = findVisibleByIdRecursive(root, videoDebugInfoId, 0);
            if (statsBtn != null) {
                if (injectFromVisibleAnchor(root, statsBtn, null)) {
                    lastExplicitGearClickMs = 0L;
                    return true;
                }
            }
        }

        // 3. Visible LinearLayout / ScrollView / settings_menu* container with player-options cues.
        LinearLayout optionsLl = findOptionsLinearLayout(root, 0, false);
        if (optionsLl != null) {
            View menuRoot = findMenuRootForDismiss(optionsLl, root);
            injectAtEndOfLinearLayout(optionsLl, menuRoot, null);
            lastExplicitGearClickMs = 0L;
            return true;
        }

        View settingsMenuView = findVisibleSettingsMenuContainer(root, 0);
        if (settingsMenuView != null && !isQualityPickerTree(settingsMenuView, 0)) {
            if (injectIntoGenericMenuContainer(settingsMenuView, null)) {
                lastExplicitGearClickMs = 0L;
                return true;
            }
        }

        // 4. Inline design_bottom_sheet inside Activity CoordinatorLayout.
        if (designBottomSheetId != 0) {
            View sheet = findVisibleByIdRecursive(root, designBottomSheetId, 0);
            if (sheet instanceof FrameLayout fl
                    && fl.findViewWithTag(TwitchUi.TAG_KIZU_OWN_DIALOG) == null
                    && !containsPageRootDescendant(fl)
                    && !isQualityPickerTree(fl, 0)
                    && !isVideoStatsTree(fl, 0)
                    && (allowComposeFallback || hasOptionsRowOrCue(fl))) {
                if (fl.findViewWithTag(TAG_KIZU_SECTION) == null) {
                    injectAtTopOfFrameSheet(fl, fl, null);
                }
                lastExplicitGearClickMs = 0L;
                return true;
            }
        }

        // 5. Newly-appeared inline ComposeView sheet right after an explicit gear button tap.
        if (allowComposeFallback) {
            View newComposeSheet = findNewlyShownComposePanel(root, 0);
            if (newComposeSheet != null && !isQualityPickerTree(newComposeSheet, 0)
                    && !isVideoStatsTree(newComposeSheet, 0)) {
                attachFloatingBarForTarget(root, newComposeSheet, newComposeSheet);
                lastExplicitGearClickMs = 0L;
                return true;
            }
        }
        return false;
    }

    private static boolean injectAboveRecyclerView(View rv, View menuRoot, Dialog dialog) {
        if (isQualityPickerTree(rv, 0)) return false;
        View child = rv;
        ViewParent p = rv.getParent();
        for (int depth = 0; depth < 4 && p instanceof ViewGroup vg; depth++) {
            if (isForbiddenActivityHost(vg)) break;
            if (dialog == null && containsPageRootDescendant(vg)) break;
            if (vg instanceof RadioGroup) break;
            if (vg.findViewWithTag(TAG_KIZU_SECTION) != null) return true;

            if (vg instanceof LinearLayout ll && ll.getOrientation() == LinearLayout.VERTICAL) {
                Context ctx = ll.getContext();
                RowStyle style = sampleRowStyle(rv instanceof ViewGroup rvg ? rvg : ll, null);
                LinearLayout section = buildKizuStackedSection(ctx, style, menuRoot, dialog, false, false);
                // Append at the end of the LinearLayout so Twitch's existing child indices never shift.
                ll.addView(section, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                return true;
            }
            if (vg instanceof FrameLayout fl) {
                injectAtTopOfFrameSheet(fl, menuRoot, dialog);
                return true;
            }
            // Do NOT mutate ConstraintLayout child constraints directly (breaks Twitch ConstraintSet transitions).
            child = vg;
            p = vg.getParent();
        }
        return false;
    }

    private static boolean injectFromVisibleAnchor(View searchRoot, View statsBtn, Dialog dialog) {
        ViewParent parent = statsBtn.getParent();
        for (int depth = 0; depth < 6 && parent instanceof ViewGroup group; depth++) {
            if (isForbiddenActivityHost(group)) break;
            if (dialog == null && containsPageRootDescendant(group)) break;
            if (group instanceof RadioGroup || isQualityPickerTree(group, 0)) break;
            if (group.findViewWithTag(TAG_KIZU_SECTION) != null) return true;
            if (group instanceof LinearLayout ll && ll.getOrientation() == LinearLayout.VERTICAL
                    && ll.getChildCount() >= 2) {
                injectAtEndOfLinearLayout(ll, findMenuRootForDismiss(ll, searchRoot), dialog);
                return true;
            }
            parent = group.getParent();
        }

        parent = statsBtn.getParent();
        for (int depth = 0; depth < 5 && parent instanceof ViewGroup group; depth++) {
            if (isForbiddenActivityHost(group)) break;
            if (dialog == null && containsPageRootDescendant(group)) break;
            if (group instanceof FrameLayout fl && !isQualityPickerTree(fl, 0)) {
                injectAtTopOfFrameSheet(fl, findMenuRootForDismiss(fl, searchRoot), dialog);
                return true;
            }
            parent = group.getParent();
        }
        return false;
    }

    private static boolean injectIntoGenericMenuContainer(View menuRoot, Dialog dialog) {
        if (menuRoot == null || isForbiddenActivityHost(menuRoot) || isQualityPickerTree(menuRoot, 0)) return false;
        if (menuRoot.findViewWithTag(TAG_KIZU_SECTION) != null) return true;

        View rv = findOptionsRecyclerView(menuRoot, 0, true);
        if (rv != null && injectAboveRecyclerView(rv, menuRoot, dialog)) return true;

        LinearLayout ll = findOptionsLinearLayout(menuRoot, 0, true);
        if (ll != null) {
            injectAtEndOfLinearLayout(ll, menuRoot, dialog);
            return true;
        }
        if (menuRoot instanceof LinearLayout rootLl && !(rootLl instanceof RadioGroup)
                && rootLl.getOrientation() == LinearLayout.VERTICAL) {
            injectAtEndOfLinearLayout(rootLl, menuRoot, dialog);
            return true;
        }
        if (menuRoot instanceof FrameLayout fl) {
            injectAtTopOfFrameSheet(fl, menuRoot, dialog);
            return true;
        }
        return false;
    }

    /**
     * Appends Kizu's 2-row section at the end of a non-RadioGroup vertical LinearLayout, preserving
     * indices 0..N-1 of all existing Twitch menu rows so click dispatch / transitions never break.
     */
    private static void injectAtEndOfLinearLayout(LinearLayout list, View menuRoot, Dialog dialog) {
        if (list == null || list instanceof RadioGroup || list.findViewWithTag(TAG_KIZU_SECTION) != null) return;
        if (isQualityPickerTree(list, 0) || isVideoStatsTree(list, 0)) return;
        if (dialog == null && (isForbiddenActivityHost(list) || containsPageRootDescendant(list))) return;
        Context ctx = list.getContext();
        RowStyle style = sampleRowStyle(list, null);
        LinearLayout section = buildKizuStackedSection(ctx, style, menuRoot, dialog, false, false);
        list.addView(section, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    /**
     * Places Kizu's 2-row section at {@code Gravity.TOP} of a {@code FrameLayout} bottom sheet and
     * shifts existing children down by {@code barHeight}, so it is immediately visible even when
     * {@code BottomSheetBehavior} opens in {@code STATE_COLLAPSED} peek mode or in landscape.
     */
    private static void injectAtTopOfFrameSheet(FrameLayout sheet, View menuRoot, Dialog dialog) {
        if (sheet == null || sheet.findViewWithTag(TAG_KIZU_SECTION) != null) return;
        if (isQualityPickerTree(sheet, 0) || isVideoStatsTree(sheet, 0)) return;
        if (dialog == null && containsPageRootDescendant(sheet)) return;
        Context ctx = sheet.getContext();
        RowStyle style = sampleRowStyle(sheet, null);
        LinearLayout section = buildKizuStackedSection(ctx, style, menuRoot, dialog, true, true);
        section.setPadding(0, TwitchUi.dp(ctx, 10f), 0, 0);
        int barHeight = TwitchUi.dp(ctx, 114f);

        for (int i = 0; i < sheet.getChildCount(); i++) {
            View child = sheet.getChildAt(i);
            if (TAG_KIZU_SECTION.equals(child.getTag())) continue;
            ViewGroup.LayoutParams clp = child.getLayoutParams();
            if (clp instanceof ViewGroup.MarginLayoutParams mlp && mlp.topMargin < barHeight) {
                mlp.topMargin = barHeight;
                child.setLayoutParams(mlp);
            }
        }

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP);
        section.setElevation(TwitchUi.dp(ctx, 6f));
        section.setTranslationZ(TwitchUi.dp(ctx, 6f));
        sheet.addView(section, lp);
    }

    private static void injectFloatingBarIntoDialogContent(FrameLayout content, Dialog dialog) {
        if (content == null || content.findViewWithTag(TAG_KIZU_SECTION) != null) return;
        Context ctx = content.getContext();
        LinearLayout bar = buildCompactPillCard(ctx, content, dialog);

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

    private static void attachFloatingBarForTarget(View windowRoot, View targetPanel, View menuRoot) {
        if (windowRoot == null || targetPanel == null) return;
        View contentView = windowRoot.findViewById(android.R.id.content);
        if (!(contentView instanceof FrameLayout content)) return;

        View existing = activeFloatingBarRef.get();
        if (existing != null && existing.getParent() == content) return;
        removeActiveFloatingBar();

        Context ctx = content.getContext();
        LinearLayout bar = buildCompactPillCard(ctx, menuRoot, null);
        bar.setTag(TAG_KIZU_FLOATING);

        int bottomInset = resolveBottomNavInset(content);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        lp.leftMargin = TwitchUi.dp(ctx, 12f);
        lp.rightMargin = TwitchUi.dp(ctx, 12f);
        lp.bottomMargin = bottomInset + TwitchUi.dp(ctx, 10f);
        content.addView(bar, lp);
        activeFloatingBarRef = new WeakReference<>(bar);

        final WeakReference<View> targetRef = new WeakReference<>(targetPanel);
        final ViewTreeObserver.OnPreDrawListener watcher = new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                View t = targetRef.get();
                if (t == null || !t.isAttachedToWindow() || !t.isShown()) {
                    ViewTreeObserver vto = bar.getViewTreeObserver();
                    if (vto != null && vto.isAlive()) vto.removeOnPreDrawListener(this);
                    MAIN.post(PlayerOptionsMenuSupport::removeActiveFloatingBar);
                }
                return true;
            }
        };
        ViewTreeObserver vto = bar.getViewTreeObserver();
        if (vto != null && vto.isAlive()) {
            vto.addOnPreDrawListener(watcher);
        }
    }

    private static void removeActiveFloatingBar() {
        View bar = activeFloatingBarRef.get();
        activeFloatingBarRef = new WeakReference<>(null);
        if (bar != null && bar.getParent() instanceof ViewGroup parent) {
            try { parent.removeView(bar); } catch (Throwable ignored) {}
        }
    }

    private static LinearLayout buildCompactPillCard(Context ctx, View menuRoot, Dialog dialog) {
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
        bar.setElevation(TwitchUi.dp(ctx, 18f));
        bar.setTranslationZ(TwitchUi.dp(ctx, 40f));
        bar.setClickable(true);

        int textColor = SettingsUi.primaryTextColor(ctx);
        int iconSize = TwitchUi.dp(ctx, 20f);

        View chatBtn = buildCompactActionButton(ctx, "チャット設定", loadChatIcon(ctx), iconSize, textColor, v -> {
            removeActiveFloatingBar();
            dismissMenuAndRun(v, menuRoot, dialog, () -> {
                try { KizuHooks.openChatSettings(); } catch (Throwable ignored) {}
            });
        });
        View danmakuBtn = buildCompactActionButton(ctx, "弾幕の設定", loadDanmakuIcon(iconSize), iconSize, textColor, v -> {
            removeActiveFloatingBar();
            dismissMenuAndRun(v, menuRoot, dialog, () -> {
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
        return bar;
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
                                                        Dialog dialog, boolean opaqueBackground,
                                                        boolean dividerAtBottom) {
        LinearLayout section = new LinearLayout(ctx);
        section.setTag(TAG_KIZU_SECTION);
        section.setOrientation(LinearLayout.VERTICAL);
        section.setClickable(true);
        if (opaqueBackground) {
            section.setBackgroundColor(SettingsUi.surfaceColor(ctx));
        }

        int divColor = Color.argb(38, Color.red(style.textColor), Color.green(style.textColor), Color.blue(style.textColor));
        if (!dividerAtBottom) {
            section.addView(makeDivider(ctx, divColor));
        }

        int iconSize = TwitchUi.dp(ctx, 22f);

        View chatRow = createMenuEntryRow(ctx, section, "チャット設定", loadChatIcon(ctx), iconSize, style, v -> {
            dismissMenuAndRun(v, menuRoot, dialog, () -> {
                try { KizuHooks.openChatSettings(); } catch (Throwable ignored) {}
            });
        });
        section.addView(chatRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View danmakuRow = createMenuEntryRow(ctx, section, "弾幕の設定", loadDanmakuIcon(iconSize), iconSize, style, v -> {
            dismissMenuAndRun(v, menuRoot, dialog, () -> {
                try { DanmakuPatch.openQuickSettings(); } catch (Throwable ignored) {}
            });
        });
        section.addView(danmakuRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (dividerAtBottom) {
            section.addView(makeDivider(ctx, divColor));
        }
        return section;
    }

    private static View makeDivider(Context ctx, int divColor) {
        View divider = new View(ctx);
        divider.setBackgroundColor(divColor);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, TwitchUi.dp(ctx, 0.75f)));
        divLp.topMargin = TwitchUi.dp(ctx, 4f);
        divLp.bottomMargin = TwitchUi.dp(ctx, 4f);
        divider.setLayoutParams(divLp);
        return divider;
    }

    /** Inflates Twitch's native {@code settings_menu_item} layout when available, falling back to custom row. */
    private static View createMenuEntryRow(Context ctx, ViewGroup parent, String title, Drawable iconDrawable,
                                           int iconSize, RowStyle style, View.OnClickListener onClick) {
        ensureIds(ctx);
        if (settingsMenuItemLayoutId != 0 && menuItemTitleId != 0) {
            try {
                View entry = LayoutInflater.from(ctx).inflate(settingsMenuItemLayoutId, parent, false);
                TextView titleView = entry.findViewById(menuItemTitleId);
                if (titleView != null) {
                    titleView.setText(title);
                    titleView.setTextColor(style.textColor);
                    ImageView iconView = menuItemIconId != 0 ? entry.findViewById(menuItemIconId) : null;
                    if (iconView != null && iconDrawable != null) {
                        iconView.setImageDrawable(iconDrawable);
                        iconView.setImageTintList(ColorStateList.valueOf(style.textColor));
                        iconView.setVisibility(View.VISIBLE);
                    }
                    entry.setContentDescription(title);
                    entry.setClickable(true);
                    entry.setFocusable(true);
                    entry.setOnClickListener(onClick);
                    return entry;
                }
            } catch (Throwable ignored) {}
        }
        return buildFallbackMenuRow(ctx, title, iconDrawable, iconSize, style, onClick);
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

    private static View buildFallbackMenuRow(Context ctx, String title, Drawable iconDrawable, int iconSize,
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
                        dismissed = clickFirstCloseControl(parentView);
                    }
                }
                if (!dismissed && menuRoot != null && menuRoot.isShown()) {
                    String name = resourceEntryName(menuRoot);
                    if (name.startsWith("settings_menu") || name.startsWith("player_settings")) {
                        menuRoot.setVisibility(View.GONE);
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

    // ---- Deep View-Tree Discovery (Depth up to 28) ----

    private static View findOptionsRecyclerView(View view, int depth, boolean insideConfirmedSheet) {
        if (view == null || !view.isShown() || depth > MAX_TREE_DEPTH) return null;
        int id = view.getId();
        if (id != View.NO_ID && (id == chatRecyclerId || id == followingRecyclerId)) return null;

        if (view instanceof ViewGroup vg) {
            String clsName = vg.getClass().getName().toLowerCase(Locale.ROOT);
            if (clsName.contains("recyclerview") && vg.getChildCount() >= 1
                    && vg.getWidth() >= TwitchUi.dp(vg.getContext(), 140f)
                    && vg.getHeight() >= TwitchUi.dp(vg.getContext(), 60f)) {
                if (insideConfirmedSheet || hasOptionsRowOrCue(vg)) {
                    return vg;
                }
            }
            for (int i = 0; i < vg.getChildCount(); i++) {
                View found = findOptionsRecyclerView(vg.getChildAt(i), depth + 1, insideConfirmedSheet);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static LinearLayout findOptionsLinearLayout(View view, int depth, boolean insideConfirmedSheet) {
        if (view == null || !view.isShown() || depth > MAX_TREE_DEPTH) return null;
        // Post-order: always prefer the innermost options list, never an outer page/screen LinearLayout.
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                LinearLayout found = findOptionsLinearLayout(vg.getChildAt(i), depth + 1, insideConfirmedSheet);
                if (found != null) return found;
            }
        }
        if (view instanceof LinearLayout ll && !(ll instanceof RadioGroup)
                && ll.getOrientation() == LinearLayout.VERTICAL
                && ll.getChildCount() >= 2 && !isForbiddenActivityHost(ll)
                && !isQualityPickerTree(ll, 0)
                && (insideConfirmedSheet || !containsPageRootDescendant(ll))) {
            int visibleRows = 0;
            for (int i = 0; i < ll.getChildCount(); i++) {
                View c = ll.getChildAt(i);
                if (c.getVisibility() == View.VISIBLE && c.getHeight() > 0) visibleRows++;
            }
            if (visibleRows >= 2 && (insideConfirmedSheet || hasOptionsRowOrCue(ll))) {
                return ll;
            }
        }
        return null;
    }

    private static boolean hasOptionsRowOrCue(ViewGroup list) {
        if (list == null || list instanceof RadioGroup || containsPageRootDescendant(list)
                || isQualityPickerTree(list, 0) || isVideoStatsTree(list, 0)) return false;
        if (videoDebugInfoId != 0) {
            View stats = list.findViewById(videoDebugInfoId);
            if (stats != null && stats.isShown() && stats.getWidth() > 0 && stats.getHeight() > 0) {
                return true;
            }
        }
        return countPlayerOptionsCues(list, 0, 5) >= 2
                || hasExplicitSettingsMenuChildId(list, 0, 4);
    }

    /** Excludes Twitch's Video Stats / debug info overlay panel so options rows never appear inside it. */
    private static boolean isVideoStatsTree(View view, int depth) {
        if (view == null || !view.isShown() || depth > 8) return false;
        String idName = resourceEntryName(view);
        if (idName.contains("debug_panel")
                || idName.contains("debug_list")
                || idName.contains("video_debug_panel")
                || idName.contains("video_debug_list")
                || idName.contains("video_stats")) {
            return true;
        }
        if (view instanceof TextView tv) {
            CharSequence cs = tv.getText();
            if (cs != null && cs.length() >= 3 && cs.length() <= 64) {
                String s = cs.toString().trim().toLowerCase(Locale.ROOT);
                if (s.contains("kbps") || s.contains("bitrate") || s.contains("dropped frames")
                        || s.contains("ビットレート") || s.contains("ドロップしたフレーム")
                        || s.contains("バッファサイズ") || s.contains("buffer size")
                        || s.contains("latency to broadcaster") || s.contains("配信者までの遅延")
                        || s.contains("playback rate") || s.contains("コーデック")) {
                    return true;
                }
            }
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (isVideoStatsTree(vg.getChildAt(i), depth + 1)) return true;
            }
        }
        return false;
    }

    private static boolean isQualityPickerTree(View view, int depth) {
        if (view == null || !view.isShown()) return false;
        return hasQualityPickerStructure(view, depth) || countResolutionLabels(view, depth, 8) >= 2;
    }

    private static boolean hasQualityPickerStructure(View view, int depth) {
        if (view == null || !view.isShown() || depth > 8) return false;
        if (view instanceof RadioGroup || view instanceof RadioButton) return true;
        String idName = resourceEntryName(view);
        if (idName.startsWith("quality_options")
                || idName.startsWith("simple_quality")
                || idName.startsWith("quality_config")
                || idName.startsWith("quality_selector")
                || idName.startsWith("video_quality")
                || idName.startsWith("stream_quality")) {
            return true;
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (hasQualityPickerStructure(vg.getChildAt(i), depth + 1)) return true;
            }
        }
        return false;
    }

    private static int countResolutionLabels(View view, int depth, int maxDepth) {
        if (view == null || !view.isShown() || depth > maxDepth) return 0;
        int count = 0;
        if (view instanceof TextView tv) {
            CharSequence cs = tv.getText();
            if (cs != null && cs.length() >= 4 && cs.length() <= 24) {
                String s = cs.toString().trim().toLowerCase(Locale.ROOT);
                if (s.startsWith("1080p") || s.startsWith("720p") || s.startsWith("480p")
                        || s.startsWith("360p") || s.startsWith("160p")) {
                    count = 1;
                }
            }
        }
        if (count >= 2) return count;
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                count += countResolutionLabels(vg.getChildAt(i), depth + 1, maxDepth);
                if (count >= 2) return count;
            }
        }
        return count;
    }

    private static boolean hasExplicitSettingsMenuChildId(View view, int depth, int maxDepth) {
        if (view == null || !view.isShown() || depth > maxDepth) return false;
        String idName = resourceEntryName(view);
        if (idName.startsWith("settings_menu")
                || idName.startsWith("player_settings")
                || idName.startsWith("video_settings")
                || idName.startsWith("playback_options")) {
            return true;
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (hasExplicitSettingsMenuChildId(vg.getChildAt(i), depth + 1, maxDepth)) return true;
            }
        }
        return false;
    }

    private static int countPlayerOptionsCues(View view, int depth, int maxDepth) {
        if (view == null || !view.isShown() || depth > maxDepth) return 0;
        int count = 0;
        if (view instanceof TextView tv) {
            CharSequence cs = tv.getText();
            if (cs != null && cs.length() > 0 && cs.length() <= 36) {
                String s = cs.toString().trim().toLowerCase(Locale.ROOT);
                if (s.equals("画質") || s.equals("quality") || s.startsWith("画質")
                        || s.contains("動画統計") || s.equals("video stats")
                        || s.contains("スリープタイマー") || s.equals("sleep timer")
                        || s.contains("低遅延") || s.equals("low latency")
                        || s.equals("再生速度") || s.equals("playback speed")
                        || s.equals("自動再生") || s.equals("autoplay")
                        || s.equals("音声のみ") || s.equals("audio only")
                        || s.equals("字幕") || s.equals("subtitles") || s.equals("closed captions")) {
                    count = 1;
                }
            }
        }
        if (count >= 2) return count;
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                count += countPlayerOptionsCues(vg.getChildAt(i), depth + 1, maxDepth);
                if (count >= 2) return count;
            }
        }
        return count;
    }

    private static boolean containsPageRootDescendant(View view) {
        if (view == null) return false;
        if (view.findViewById(android.R.id.content) != null) return true;
        if (theatreRootId != 0 && view.findViewById(theatreRootId) != null) return true;
        if (playerViewDelegateId != 0 && view.findViewById(playerViewDelegateId) != null) return true;
        if (playerOverlayId != 0 && view.findViewById(playerOverlayId) != null) return true;
        if (chatRecyclerId != 0 && view.findViewById(chatRecyclerId) != null) return true;
        if (followingRecyclerId != 0 && view.findViewById(followingRecyclerId) != null) return true;
        return false;
    }

    private static View findVisibleByIdRecursive(View view, int targetId, int depth) {
        if (view == null || !view.isShown() || depth > MAX_TREE_DEPTH) return null;
        if (view.getId() == targetId && view.getWidth() > 0 && view.getHeight() > 0) return view;
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                View found = findVisibleByIdRecursive(vg.getChildAt(i), targetId, depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static View findVisibleSettingsMenuContainer(View view, int depth) {
        if (view == null || !view.isShown() || depth > MAX_TREE_DEPTH) return null;
        String name = resourceEntryName(view);
        if ((name.startsWith("settings_menu") || name.startsWith("player_settings")
                || name.startsWith("video_settings") || name.startsWith("playback_options"))
                && view instanceof ViewGroup && view.getWidth() > 0 && view.getHeight() > 0) {
            return view;
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                View found = findVisibleSettingsMenuContainer(vg.getChildAt(i), depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void collectVisibleComposePanels(View view, int depth) {
        if (view == null || !view.isShown() || depth > MAX_TREE_DEPTH) return;
        if (isComposeSheetSize(view)) {
            PRE_TAP_COMPOSE_VIEWS.add(view);
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectVisibleComposePanels(vg.getChildAt(i), depth + 1);
            }
        }
    }

    private static View findNewlyShownComposePanel(View view, int depth) {
        if (view == null || !view.isShown() || depth > MAX_TREE_DEPTH) return null;
        if (isComposeSheetSize(view)) {
            boolean existedBefore;
            synchronized (PRE_TAP_COMPOSE_VIEWS) {
                existedBefore = PRE_TAP_COMPOSE_VIEWS.contains(view);
            }
            if (!existedBefore) return view;
        }
        if (view instanceof ViewGroup vg) {
            for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                View found = findNewlyShownComposePanel(vg.getChildAt(i), depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static boolean isComposeSheetSize(View view) {
        if (!view.getClass().getName().contains("ComposeView")) return false;
        Context ctx = view.getContext();
        return view.getWidth() >= TwitchUi.dp(ctx, 180f)
                && view.getHeight() >= TwitchUi.dp(ctx, 110f);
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
        if (view == null || !view.isShown() || depth > 14) return false;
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
            if (cs != null && cs.length() > 0 && cs.length() <= 36) {
                String s = cs.toString().trim().toLowerCase(Locale.ROOT);
                if (s.equals("画質") || s.equals("quality") || s.startsWith("画質")
                        || s.contains("動画統計") || s.equals("video stats")
                        || s.contains("スリープタイマー") || s.equals("sleep timer")
                        || s.contains("低遅延") || s.equals("low latency")
                        || s.equals("再生速度") || s.equals("playback speed")
                        || s.equals("自動再生") || s.equals("autoplay")
                        || s.equals("音声のみ") || s.equals("audio only")
                        || s.equals("字幕") || s.equals("subtitles") || s.equals("closed captions")) {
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
        if (view == null || depth > 4) return false;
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

    private static View findTopMostChildWithId(ConstraintLayout cl, View fallback) {
        View best = null;
        int minTop = Integer.MAX_VALUE;
        for (int i = 0; i < cl.getChildCount(); i++) {
            View child = cl.getChildAt(i);
            if (child.getVisibility() == View.GONE || child.getId() == View.NO_ID) continue;
            if (TAG_KIZU_SECTION.equals(child.getTag())) continue;
            int top = child.getTop();
            if (top < minTop) {
                minTop = top;
                best = child;
            }
        }
        if (best != null) return best;
        if (fallback != null && fallback.getParent() == cl && fallback.getId() != View.NO_ID) {
            return fallback;
        }
        return null;
    }

    private static View findMenuRootForDismiss(View start, View boundary) {
        View cur = start;
        View best = start;
        for (int depth = 0; depth < 8 && cur != null && cur != boundary; depth++) {
            String name = resourceEntryName(cur);
            if (name.startsWith("settings_menu")
                    || name.startsWith("player_settings")
                    || name.equals("design_bottom_sheet")) {
                best = cur;
            }
            ViewParent p = cur.getParent();
            if (!(p instanceof View pv) || isForbiddenActivityHost(pv)) break;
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

    private static boolean isForbiddenActivityHost(View view) {
        if (view == null) return true;
        int id = view.getId();
        if (id == android.R.id.content) return true;
        String name = resourceEntryName(view);
        return name.equals("theatre_root_container")
                || name.equals("player_overlay_container")
                || name.equals("player_view_delegate")
                || name.equals("draggable_layout")
                || name.equals("fragment_container")
                || name.equals("design_bottom_sheet")
                || name.equals("action_bar_root")
                || name.equals("decor_content_parent");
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
        if (settingsMenuItemLayoutId == -1) {
            settingsMenuItemLayoutId = Utils.getResourceId(ctx, "settings_menu_item", "layout");
        }
        if (menuItemTitleId == -1) {
            menuItemTitleId = Utils.getResourceId(ctx, "menu_item_title", "id");
        }
        if (menuItemIconId == -1) {
            menuItemIconId = Utils.getResourceId(ctx, "icon", "id");
        }
        if (chatRecyclerId == -1) {
            chatRecyclerId = Utils.getResourceId(ctx, "chat_message_recycler_view", "id");
        }
        if (followingRecyclerId == -1) {
            followingRecyclerId = Utils.getResourceId(ctx, "following_list_recycler_view", "id");
        }
        if (theatreRootId == -1) {
            theatreRootId = Utils.getResourceId(ctx, "theatre_root_container", "id");
        }
        if (playerViewDelegateId == -1) {
            playerViewDelegateId = Utils.getResourceId(ctx, "player_view_delegate", "id");
        }
        if (playerOverlayId == -1) {
            playerOverlayId = Utils.getResourceId(ctx, "player_overlay_container", "id");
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
