package app.morphe.extension.appearance;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

import app.morphe.extension.Utils;
import app.morphe.extension.settings.Settings;

/**
 * Hides Twitch 31.3.1's bottom-bar "+" (Create / Go Live) button cleanly without masks or polling.
 *
 * <p>Verified against Twitch 31.3.1 {@code res/layout/viewer_landing.xml} and {@code Luq5;->emit}:
 * <ul>
 *   <li>{@code @id/custom_create_bottom_nav_button} (0x7f0b0651): floating center ImageButton</li>
 *   <li>{@code @id/following_nav_rail_create_button} (0x7f0b0938): tablet NavigationRail button</li>
 *   <li>{@code @id/viewer_landing_bottom_navigation} / {@code @id/creator_landing_bottom_navigation}
 *       / {@code @id/viewer_landing_navigation_rail}: host placeholder menu items
 *       {@code @id/viewer_bottom_nav_create_placeholder} (0x7f0b171b) and
 *       {@code @id/creator_bottom_nav_create_placeholder} (0x7f0b05fd)</li>
 * </ul>
 * Hiding the placeholder {@link MenuItem} causes Material {@code BottomNavigationView} to
 * automatically re-space the remaining 4 tabs evenly across the full width, and restores cleanly
 * when {@link Settings#HIDE_CREATE_BUTTON} is turned off.
 */
public final class BottomCreateButtonHider {
    private static final String[] CREATE_BUTTON_VIEW_IDS = {
            "custom_create_bottom_nav_button",
            "following_nav_rail_create_button",
    };

    private static final String[] NAV_VIEW_IDS = {
            "viewer_landing_bottom_navigation",
            "creator_landing_bottom_navigation",
            "viewer_landing_navigation_rail",
    };

    private static final String[] PLACEHOLDER_MENU_ITEM_IDS = {
            "viewer_bottom_nav_create_placeholder",
            "creator_bottom_nav_create_placeholder",
    };

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Set<Activity> TRACKED_ACTIVITIES =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static volatile boolean prefListenerRegistered;

    private static final SharedPreferences.OnSharedPreferenceChangeListener PREF_LISTENER =
            (prefs, key) -> {
                if (key == null || Settings.HIDE_CREATE_BUTTON.key.equals(key)) {
                    MAIN.post(BottomCreateButtonHider::syncAllTrackedActivities);
                }
            };

    private BottomCreateButtonHider() {}

    public static void onActivityStarted(Activity activity) {
        bindActivity(activity);
    }

    public static void onActivityResumed(Activity activity) {
        bindActivity(activity);
    }

    /** Lightweight bind called from {@code HidePromotionsPatch.onViewCreated}. */
    public static void bindInTree(View root) {
        if (root == null) return;
        try {
            ensurePrefListener();
            Context ctx = root.getContext();
            bindCreateViews(root, ctx);
            syncNavPlaceholderItems(root, ctx);
        } catch (Throwable ignored) {}
    }

    private static void bindActivity(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        ensurePrefListener();
        synchronized (TRACKED_ACTIVITIES) {
            TRACKED_ACTIVITIES.add(activity);
        }
        try {
            View decor = activity.getWindow() == null ? null : activity.getWindow().getDecorView();
            if (decor == null) return;
            bindCreateViews(decor, activity);
            syncNavPlaceholderItems(decor, activity);
            // Re-sync once on next frame in case ViewerLandingActivity populates menu state after start.
            WeakReference<Activity> ref = new WeakReference<>(activity);
            decor.post(() -> {
                Activity a = ref.get();
                if (a == null || a.isFinishing() || a.isDestroyed()) return;
                View d = a.getWindow() == null ? null : a.getWindow().getDecorView();
                if (d != null) {
                    bindCreateViews(d, a);
                    syncNavPlaceholderItems(d, a);
                }
            });
        } catch (Throwable ignored) {}
    }

    private static void bindCreateViews(View root, Context ctx) {
        for (String name : CREATE_BUTTON_VIEW_IDS) {
            int id = Utils.getResourceId(ctx, name, "id");
            if (id == 0) continue;
            View v = root.findViewById(id);
            if (v != null) {
                HiddenView.attach(v, ignored -> Settings.HIDE_CREATE_BUTTON.get(), true);
            }
        }
    }

    private static void syncNavPlaceholderItems(View root, Context ctx) {
        boolean visible = !Settings.HIDE_CREATE_BUTTON.get();
        for (String navName : NAV_VIEW_IDS) {
            int navId = Utils.getResourceId(ctx, navName, "id");
            if (navId == 0) continue;
            View navView = root.findViewById(navId);
            if (navView == null) continue;
            Menu menu = extractMenu(navView);
            if (menu == null) continue;
            for (String itemName : PLACEHOLDER_MENU_ITEM_IDS) {
                int itemId = Utils.getResourceId(ctx, itemName, "id");
                if (itemId == 0) continue;
                MenuItem item = menu.findItem(itemId);
                if (item != null && item.isVisible() != visible) {
                    item.setVisible(visible);
                }
            }
        }
    }

    private static Menu extractMenu(View navView) {
        try {
            Method getMenu = navView.getClass().getMethod("getMenu");
            Object result = getMenu.invoke(navView);
            return result instanceof Menu m ? m : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void syncAllTrackedActivities() {
        HiddenView.recheckAll();
        synchronized (TRACKED_ACTIVITIES) {
            for (Activity activity : TRACKED_ACTIVITIES) {
                if (activity == null || activity.isFinishing() || activity.isDestroyed()) continue;
                try {
                    View decor = activity.getWindow() == null ? null : activity.getWindow().getDecorView();
                    if (decor != null) {
                        bindCreateViews(decor, activity);
                        syncNavPlaceholderItems(decor, activity);
                    }
                } catch (Throwable ignored) {}
            }
        }
    }

    private static void ensurePrefListener() {
        if (prefListenerRegistered) return;
        try {
            SharedPreferences prefs = Utils.getPreferences();
            if (prefs != null) {
                prefs.registerOnSharedPreferenceChangeListener(PREF_LISTENER);
                prefListenerRegistered = true;
            }
        } catch (Throwable ignored) {}
    }
}
