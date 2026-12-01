package app.morphe.extension.appearance;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

import app.morphe.extension.Utils;
import app.morphe.extension.settings.SettingsUi;
import app.morphe.extension.settings.TwitchUi;
import io.github.bakwudo.uyu.extension.danmaku.DanmakuPatch;

/**
 * Exact, RE-verified integration for injecting Kizu's "チャット設定" and "弾幕の設定"
 * into BOTH Twitch 31.3.1 player options menus:
 * <ol>
 *   <li>Classic Theatre XML StreamSettingsViewDelegate ({@code Lgt10;}, layout
 *       {@code stream_settings_fragment.xml}) hooked directly via {@code Las10;->v2}.</li>
 *   <li>Vertical / Skyline Theatre Compose Options ModalBottomSheet ({@code Lpp60;->j}),
 *       rendering native Twitch Compose section header &amp; ActionSheet rows.</li>
 * </ol>
 *
 * <p>Zero view-tree heuristics, zero Dialog constructor scanning, and {@code @id/quality_options}
 * ({@code Lgt10;->q}) is never mutated so manual quality selection can never crash.</p>
 */
public final class PlayerOptionsMenuSupport {
    private static final String TAG = "KizuPlayerOptions";
    private static final String TAG_KIZU_SECTION = "kizu_player_options_section";

    // Referenced directly from PlayerMenuAndAudioPatch smali for Compose rows.
    public static final String LABEL_SECTION_HEADER = "Kizu";
    public static final String LABEL_CHAT_SETTINGS = "チャット設定";
    public static final String LABEL_DANMAKU_SETTINGS = "弾幕の設定";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static volatile WeakReference<Object> composeDismissCallbackRef = new WeakReference<>(null);
    private static volatile Object cachedChatComposeFn;
    private static volatile Object cachedDanmakuComposeFn;

    private PlayerOptionsMenuSupport() {}

    /**
     * Called directly from verified bytecode hook in {@code Las10;->v2(BaseViewDelegate)V}
     * right after {@code this.M = (Lgt10) viewDelegate}.
     *
     * @param streamSettingsRoot {@code Lgt10.b} ({@code @id/stream_settings_container})
     * @param viewDelegateFactory {@code Las10.D} ({@code Lht10;}, extends {@code ViewDelegateFactory})
     */
    public static void onStreamSettingsAttached(View streamSettingsRoot, Object viewDelegateFactory) {
        if (streamSettingsRoot == null) return;
        try {
            Context ctx = streamSettingsRoot.getContext();
            int scrollId = Utils.getResourceId(ctx, "options_scrollview", "id");
            if (scrollId == 0) return;

            View scrollView = streamSettingsRoot.findViewById(scrollId);
            if (!(scrollView instanceof ViewGroup scrollVg) || scrollVg.getChildCount() == 0) return;

            View contentChild = scrollVg.getChildAt(0);
            if (!(contentChild instanceof LinearLayout optionsColumn)) return;
            if (optionsColumn.findViewWithTag(TAG_KIZU_SECTION) != null) return;

            int insertIdx = 0;
            int headerId = Utils.getResourceId(ctx, "profile_header", "id");
            if (headerId != 0) {
                View profileHeader = optionsColumn.findViewById(headerId);
                int headerIdx = profileHeader == null ? -1 : optionsColumn.indexOfChild(profileHeader);
                if (headerIdx >= 0) {
                    insertIdx = headerIdx + 1;
                }
            }

            LinearLayout section = buildClassicXmlSection(ctx, viewDelegateFactory);
            optionsColumn.addView(
                    section,
                    insertIdx,
                    new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT));
        } catch (Throwable t) {
            Log.w(TAG, "onStreamSettingsAttached failed: " + t.getMessage());
        }
    }

    /**
     * Called from {@code Lep70;->invoke} (live) and {@code Lrnn;->invoke} (VOD) with the
     * Compose {@code ModalBottomSheet} {@code onDismissRequest} callback ({@code Lsii;}).
     */
    public static void registerComposeDismissCallback(Object dismissCallback) {
        if (dismissCallback != null) {
            composeDismissCallbackRef = new WeakReference<>(dismissCallback);
        }
    }

    /** Returns a cached {@code Lsii} (Function0&lt;Unit&gt;) proxy that dismisses the sheet and opens Chat Settings. */
    public static Object composeChatSettingsCallback(Class<?> fn0Interface, Object unitInstance) {
        Object cached = cachedChatComposeFn;
        if (cached != null && fn0Interface.isInstance(cached)) return cached;
        Object created = createComposeActionProxy(fn0Interface, unitInstance, false);
        cachedChatComposeFn = created;
        return created;
    }

    /** Returns a cached {@code Lsii} (Function0&lt;Unit&gt;) proxy that dismisses the sheet and opens Danmaku Settings. */
    public static Object composeDanmakuSettingsCallback(Class<?> fn0Interface, Object unitInstance) {
        Object cached = cachedDanmakuComposeFn;
        if (cached != null && fn0Interface.isInstance(cached)) return cached;
        Object created = createComposeActionProxy(fn0Interface, unitInstance, true);
        cachedDanmakuComposeFn = created;
        return created;
    }

    private static Object createComposeActionProxy(Class<?> fn0Interface, Object unitInstance, boolean openDanmaku) {
        return Proxy.newProxyInstance(
                fn0Interface.getClassLoader(),
                new Class<?>[]{fn0Interface},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("invoke".equals(name)) {
                        dismissComposeSheetAndRun(openDanmaku);
                        return unitInstance;
                    }
                    if ("equals".equals(name)) {
                        return args != null && args.length == 1 && proxy == args[0];
                    }
                    if ("hashCode".equals(name)) {
                        return System.identityHashCode(proxy);
                    }
                    if ("toString".equals(name)) {
                        return openDanmaku ? "KizuComposeDanmakuAction" : "KizuComposeChatAction";
                    }
                    return null;
                });
    }

    private static void dismissComposeSheetAndRun(boolean openDanmaku) {
        try {
            Object cb = composeDismissCallbackRef.get();
            if (cb != null) {
                Method invoke = cb.getClass().getMethod("invoke");
                invoke.invoke(cb);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Compose options sheet dismiss failed: " + t.getMessage());
        }
        MAIN.postDelayed(() -> openTargetSettings(openDanmaku), 90L);
    }

    private static void dismissClassicSheetAndRun(Object viewDelegateFactory, boolean openDanmaku) {
        if (viewDelegateFactory != null) {
            try {
                // ViewDelegateFactory.b() dispatches DetachViewRequested (same call Twitch uses in Lgr10).
                Method detach = viewDelegateFactory.getClass().getMethod("b");
                detach.invoke(viewDelegateFactory);
            } catch (Throwable t) {
                Log.w(TAG, "Classic options sheet dismiss failed: " + t.getMessage());
            }
        }
        MAIN.postDelayed(() -> openTargetSettings(openDanmaku), 90L);
    }

    private static void openTargetSettings(boolean openDanmaku) {
        try {
            if (openDanmaku) {
                DanmakuPatch.openQuickSettings();
            } else {
                KizuHooks.openChatSettings();
            }
        } catch (Throwable t) {
            Log.w(TAG, "Opening target settings failed: " + t.getMessage());
        }
    }

    private static LinearLayout buildClassicXmlSection(Context ctx, Object viewDelegateFactory) {
        int hMargin = resolveDimenPx(ctx, "stream_settings_content_margin", TwitchUi.dp(ctx, 16f));
        int rowHeight = resolveDimenPx(ctx, "selectable_item_row_height", TwitchUi.dp(ctx, 48f));
        int textColor = resolveColor(ctx, "text_base", SettingsUi.primaryTextColor(ctx));
        int headerColor = resolveColor(ctx, "text_alt_2", SettingsUi.secondaryTextColor(ctx));
        int dividerColor = resolveColor(ctx, "list_divider_color", SettingsUi.dividerColor(ctx));
        float rowTextPx = resolveDimenPx(ctx, "font_large", TwitchUi.dp(ctx, 16f));

        LinearLayout section = new LinearLayout(ctx);
        section.setTag(TAG_KIZU_SECTION);
        section.setOrientation(LinearLayout.VERTICAL);

        TextView header = new TextView(ctx);
        header.setText(LABEL_SECTION_HEADER);
        header.setTextColor(headerColor);
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        header.setTypeface(Typeface.DEFAULT_BOLD);
        header.setPadding(hMargin, TwitchUi.dp(ctx, 12f), hMargin, TwitchUi.dp(ctx, 4f));
        section.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        int iconSize = TwitchUi.dp(ctx, 22f);
        section.addView(buildClassicRow(
                ctx,
                LABEL_CHAT_SETTINGS,
                loadChatIcon(ctx),
                iconSize,
                hMargin,
                rowHeight,
                textColor,
                rowTextPx,
                v -> dismissClassicSheetAndRun(viewDelegateFactory, false)));

        section.addView(buildClassicRow(
                ctx,
                LABEL_DANMAKU_SETTINGS,
                loadDanmakuIcon(iconSize),
                iconSize,
                hMargin,
                rowHeight,
                textColor,
                rowTextPx,
                v -> dismissClassicSheetAndRun(viewDelegateFactory, true)));

        View divider = new View(ctx);
        divider.setBackgroundColor(dividerColor);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, TwitchUi.dp(ctx, 1f)));
        divLp.topMargin = TwitchUi.dp(ctx, 6f);
        section.addView(divider, divLp);

        return section;
    }

    private static LinearLayout buildClassicRow(Context ctx, String title, Drawable icon,
                                                int iconSize, int hPadding, int minHeight,
                                                int textColor, float textPx,
                                                View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(minHeight);
        row.setPadding(hPadding, TwitchUi.dp(ctx, 10f), hPadding, TwitchUi.dp(ctx, 10f));
        row.setClickable(true);
        row.setFocusable(true);
        applySelectableBackground(row, ctx);

        if (icon != null) {
            ImageView iv = new ImageView(ctx);
            iv.setImageDrawable(icon);
            iv.setImageTintList(ColorStateList.valueOf(textColor));
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(iconSize, iconSize);
            ivLp.setMarginEnd(TwitchUi.dp(ctx, 14f));
            row.addView(iv, ivLp);
        }

        TextView tv = new TextView(ctx);
        tv.setText(title);
        tv.setTextColor(textColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, textPx);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(tv, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        row.setOnClickListener(onClick);
        return row;
    }

    private static void applySelectableBackground(View view, Context ctx) {
        try {
            TypedValue tv = new TypedValue();
            if (ctx.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                    && tv.resourceId != 0) {
                view.setBackgroundResource(tv.resourceId);
            }
        } catch (Throwable ignored) {}
    }

    private static int resolveDimenPx(Context ctx, String name, int fallbackPx) {
        try {
            int id = Utils.getResourceId(ctx, name, "dimen");
            if (id != 0) return ctx.getResources().getDimensionPixelSize(id);
        } catch (Throwable ignored) {}
        return fallbackPx;
    }

    private static int resolveColor(Context ctx, String name, int fallbackColor) {
        try {
            int id = Utils.getResourceId(ctx, name, "color");
            if (id != 0) return ctx.getColor(id);
        } catch (Throwable ignored) {}
        return fallbackColor;
    }

    private static Drawable loadChatIcon(Context ctx) {
        String[] candidates = {"ic_chat", "ic_chat_settings", "ic_settings", "ic_more_vert"};
        for (String name : candidates) {
            try {
                int id = Utils.getResourceId(ctx, name, "drawable");
                if (id != 0) {
                    Drawable d = ctx.getDrawable(id);
                    if (d != null) return d.mutate();
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static Drawable loadDanmakuIcon(int sizePx) {
        try {
            return DanmakuPatch.createQuickSettingsIcon(sizePx);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
