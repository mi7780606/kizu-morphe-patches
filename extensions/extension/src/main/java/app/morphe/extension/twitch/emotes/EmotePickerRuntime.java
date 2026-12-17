package app.morphe.extension.twitch.emotes;

import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import app.morphe.extension.settings.TwitchUi;

public final class EmotePickerRuntime {
    private static final String TAG = "KizuEmotePicker";
    private static final String PREFIX = "twitchpatches-picker:";
    private static final String[] PROVIDERS = {"BTTV", "7TV", "FrankerFaceZ"};
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static WeakReference<Object> presenter = new WeakReference<>(null);
    private static WeakReference<Object> delegate = new WeakReference<>(null);
    private static WeakReference<View> root = new WeakReference<>(null);
    private static WeakReference<GifTabHider> activeTabHider = new WeakReference<>(null);
    private static List<?> original = Collections.emptyList();
    private static final int[] positions = {-1, -1, -1};
    @SuppressWarnings("unchecked")
    private static final WeakReference<ImageView>[] buttons = new WeakReference[3];
    private static String channel;
    private static boolean channelVisible;
    private static boolean received;

    private EmotePickerRuntime() {}

    public static void begin(Object owner, String id) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(() -> begin(owner, id));
            return;
        }
        presenter = new WeakReference<>(owner);
        delegate.clear();
        root.clear();
        received = false;
        channel = EmoteProviders.channelId(id);
        original = Collections.emptyList();
        java.util.Arrays.fill(positions, -1);
        EmoteCatalog catalog = EmoteSupport.pickerCatalog();
        if (catalog != null && EmoteSupport.pickerEnabled()) EmoteSupport.ensurePickerCatalog(channel);
    }

    public static void close(Object owner) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(() -> close(owner));
            return;
        }
        if (presenter.get() != owner) return;
        presenter.clear();
        delegate.clear();
        root.clear();
        GifTabHider hider = activeTabHider.get();
        if (hider != null) hider.detach();
        activeTabHider.clear();
        original = Collections.emptyList();
        for (int index = 0; index < 3; index++) buttons[index] = null;
        EmotePickerImages.close();
    }

    public static List<?> augment(List<?> sections, boolean visible) {
        original = sections;
        received = true;
        channelVisible = visible;
        EmoteCatalog catalog = EmoteSupport.pickerCatalog();
        if (catalog == null || presenter.get() == null || !EmoteSupport.pickerEnabled()) {
            java.util.Arrays.fill(positions, -1);
            updateButtons();
            return sections;
        }
        int insertion = EmotePickerBridge.insertionIndex(sections, EmoteSupport.currentChannelName(channel));
        List<Object> result = new ArrayList<>(sections.subList(0, insertion));
        java.util.Arrays.fill(positions, -1);
        for (int provider = 0; provider < 3; provider++) {
            if (channel != null) append(result, catalog, provider, channel);
        }
        result.addAll(sections.subList(insertion, sections.size()));
        for (int provider = 0; provider < 3; provider++) append(result, catalog, provider, null);
        updateButtons();
        return result;
    }

    private static void append(List<Object> result, EmoteCatalog catalog, int provider, String scope) {
        if (!EmoteSupport.providerEnabled(provider)) return;
        Map<String, Emote> entries = catalog.providerSnapshot(scope, provider);
        if (entries.isEmpty()) return;
        List<Object> models = new ArrayList<>(entries.size());
        for (Emote emote : entries.values()) {
            String url = emote.url;
            if (emote.animated && url.startsWith("https://cdn.betterttv.net/")) url = url.replace(".webp", ".gif");
            models.add(EmotePickerBridge.emote(PREFIX + url, emote.name, emote.animated));
        }
        if (positions[provider] < 0) positions[provider] = EmotePickerBridge.itemCount(result);
        result.add(EmotePickerBridge.section(PROVIDERS[provider] + (scope == null ? " Global Emotes" : " Channel Emotes"), models));
    }

    public static String imageURL(String id) {
        if (id == null || !id.startsWith(PREFIX)) return null;
        String url = id.substring(PREFIX.length());
        return EmoteProviders.imageUrl(url) ? url : null;
    }

    public static void bind(Object owner, View view) {
        if (view != null) {
            attachGifTabHider(view);
        }
        ImageView anchor = view == null ? null : view.findViewById(EmotePickerBridge.footerId());
        if (anchor == null || !(anchor.getParent() instanceof LinearLayout bar)) return;
        delegate = new WeakReference<>(owner);
        root = new WeakReference<>(view);
        EmotePickerImages.open(view);
        for (int i = 0; i < buttons.length; i++) {
            WeakReference<ImageView> prevRef = buttons[i];
            ImageView previous = prevRef == null ? null : prevRef.get();
            if (previous != null && previous.getParent() instanceof LinearLayout parent) {
                parent.removeView(previous);
            }
            buttons[i] = null;
        }

        Drawable anchorBg = anchor.getBackground();
        Drawable.ConstantState anchorBgState = anchorBg != null ? anchorBg.getConstantState() : null;
        int size = Math.round(44 * view.getResources().getDisplayMetrics().density);
        int padding = Math.round(10 * view.getResources().getDisplayMetrics().density);
        int barHeight = bar.getLayoutParams() != null ? bar.getLayoutParams().height : LinearLayout.LayoutParams.MATCH_PARENT;

        for (int provider = 0; provider < 3; provider++) {
            final int index = provider;
            ImageView button = new ImageView(view.getContext());
            button.setLayoutParams(new LinearLayout.LayoutParams(size, barHeight));
            button.setPadding(padding, padding, padding, padding);
            button.setScaleType(ImageView.ScaleType.FIT_CENTER);
            button.setContentDescription(PROVIDERS[provider] + " emotes");
            button.setClickable(true);
            button.setFocusable(true);
            if (anchorBgState != null) {
                button.setBackground(anchorBgState.newDrawable(view.getResources()).mutate());
            } else {
                button.setBackground(TwitchUi.selectableBorderlessBackground(view.getContext()));
            }
            EmoteProviderIcons.bind(button, provider);
            button.setOnClickListener(clicked -> {
                Object target = delegate.get();
                View current = root.get();
                if (target != null && current != null && positions[index] >= 0) {
                    EmotePickerBridge.scroll(target, current, positions[index]);
                }
            });
            bar.addView(button);
            buttons[provider] = new WeakReference<>(button);
        }
        updateButtons();
    }

    static void refresh(String changedChannel) {
        MAIN.post(() -> {
            if (changedChannel != null && !changedChannel.equals(channel)) return;
            Object owner = presenter.get();
            View view = root.get();
            if (owner == null || !received || view == null || !view.isAttachedToWindow()) return;
            EmotePickerBridge.publish(owner, original, channelVisible);
        });
    }

    private static void updateButtons() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(EmotePickerRuntime::updateButtons);
            return;
        }
        for (int index = 0; index < 3; index++) {
            WeakReference<ImageView> ref = buttons[index];
            ImageView button = ref == null ? null : ref.get();
            if (button == null) continue;
            button.setVisibility(EmoteSupport.providerEnabled(index) ? View.VISIBLE : View.GONE);
            button.setEnabled(positions[index] >= 0);
            button.setAlpha(positions[index] >= 0 ? 1f : 0.4f);
        }
    }

    private static void attachGifTabHider(View pickerView) {
        GifTabHider prev = activeTabHider.get();
        if (prev != null) {
            if (prev.matches(pickerView)) {
                prev.triggerNow();
                return;
            }
            prev.detach();
        }
        GifTabHider next = new GifTabHider(pickerView);
        activeTabHider = new WeakReference<>(next);
        next.attach();
    }

    private static final class GifTabHider implements View.OnAttachStateChangeListener, ViewTreeObserver.OnPreDrawListener {
        private static final int MAX_ANCESTOR_DEPTH = 6;
        private static final int MAX_SEARCH_ATTEMPTS = 12;

        private final WeakReference<View> pickerRef;
        private final List<WeakReference<View>> hiddenViews = new ArrayList<>();
        private boolean preDrawAttached;
        private boolean heightExpanded;
        private boolean detached;
        private int searchAttempts;

        GifTabHider(View pickerView) {
            this.pickerRef = new WeakReference<>(pickerView);
        }

        boolean matches(View view) {
            return !detached && pickerRef.get() == view;
        }

        void attach() {
            View picker = pickerRef.get();
            if (picker == null) return;
            picker.addOnAttachStateChangeListener(this);
            if (picker.isAttachedToWindow()) {
                attachPreDraw(picker);
                triggerNow();
            }
        }

        void triggerNow() {
            View picker = pickerRef.get();
            if (picker == null || detached) return;
            tryHide(picker);
            picker.post(() -> {
                View p = pickerRef.get();
                if (p != null && !detached) tryHide(p);
            });
            picker.postDelayed(() -> {
                View p = pickerRef.get();
                if (p != null && !detached) tryHide(p);
            }, 120L);
        }

        void detach() {
            detached = true;
            View picker = pickerRef.get();
            if (picker != null) {
                picker.removeOnAttachStateChangeListener(this);
                detachPreDraw(picker);
            }
            hiddenViews.clear();
        }

        @Override
        public void onViewAttachedToWindow(View v) {
            if (detached) return;
            attachPreDraw(v);
            triggerNow();
        }

        @Override
        public void onViewDetachedFromWindow(View v) {
            detachPreDraw(v);
        }

        @Override
        public boolean onPreDraw() {
            View picker = pickerRef.get();
            if (picker == null || detached) return true;
            if (!hiddenViews.isEmpty()) {
                enforceHidden();
            } else if (searchAttempts < MAX_SEARCH_ATTEMPTS) {
                searchAttempts++;
                tryHide(picker);
            }
            return true;
        }

        private void attachPreDraw(View v) {
            if (preDrawAttached) return;
            ViewTreeObserver vto = v.getViewTreeObserver();
            if (vto != null && vto.isAlive()) {
                vto.addOnPreDrawListener(this);
                preDrawAttached = true;
            }
        }

        private void detachPreDraw(View v) {
            if (!preDrawAttached) return;
            preDrawAttached = false;
            ViewTreeObserver vto = v.getViewTreeObserver();
            if (vto != null && vto.isAlive()) {
                vto.removeOnPreDrawListener(this);
            }
        }

        private void enforceHidden() {
            boolean changed = false;
            for (WeakReference<View> ref : hiddenViews) {
                View v = ref.get();
                if (v != null && v.getVisibility() != View.GONE) {
                    v.setVisibility(View.GONE);
                    changed = true;
                }
            }
            if (changed) {
                View picker = pickerRef.get();
                if (picker != null) picker.requestLayout();
            }
        }

        private void tryHide(View picker) {
            if (!hiddenViews.isEmpty()) {
                enforceHidden();
                return;
            }
            Match match = findGifTabBar(picker);
            if (match == null) return;

            int freedHeight = measureTotalHeight(match.target, match.commonAncestor.getWidth());
            match.target.setVisibility(View.GONE);
            hiddenViews.add(new WeakReference<>(match.target));

            View child = match.target;
            ViewParent vp = child.getParent();
            while (vp instanceof ViewGroup parent
                    && parent != match.commonAncestor
                    && !isAncestor(parent, picker)) {
                if (!hasOtherVisibleContent(parent, child)) {
                    freedHeight += verticalChrome(parent);
                    parent.setVisibility(View.GONE);
                    hiddenViews.add(new WeakReference<>(parent));
                    child = parent;
                    vp = parent.getParent();
                } else {
                    break;
                }
            }

            expandPickerForFreedSpace(picker, match.commonAncestor, match.pickerBranch, freedHeight);
            disableViewPagerSwipe(picker, match.commonAncestor);
            match.commonAncestor.requestLayout();
            picker.requestLayout();
            Log.i(TAG, "Hidden Emote/GIF tab bar (freedHeight=" + freedHeight + "px)");
        }

        private void expandPickerForFreedSpace(View picker, ViewGroup commonAncestor, View pickerBranch, int freedHeight) {
            if (commonAncestor instanceof FrameLayout
                    && pickerBranch.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp) {
                int minMargin = Math.round(28f * picker.getResources().getDisplayMetrics().density);
                if (mlp.topMargin >= minMargin) {
                    mlp.topMargin = Math.max(0, mlp.topMargin - Math.max(freedHeight, mlp.topMargin));
                    pickerBranch.setLayoutParams(mlp);
                    heightExpanded = true;
                    return;
                }
            }
            if (heightExpanded || freedHeight <= 0) return;
            ViewGroup.LayoutParams branchLp = pickerBranch.getLayoutParams();
            if (branchLp != null && branchLp.height > 0) {
                branchLp.height += freedHeight;
                pickerBranch.setLayoutParams(branchLp);
                heightExpanded = true;
                return;
            }
            ViewGroup.LayoutParams pickerLp = picker.getLayoutParams();
            if (picker != pickerBranch && pickerLp != null && pickerLp.height > 0) {
                pickerLp.height += freedHeight;
                picker.setLayoutParams(pickerLp);
                heightExpanded = true;
            }
        }

        private static void disableViewPagerSwipe(View picker, ViewGroup stopAt) {
            ViewParent vp = picker.getParent();
            while (vp instanceof ViewGroup vg) {
                if ("androidx.viewpager2.widget.ViewPager2".equals(vg.getClass().getName())) {
                    try {
                        Method m = vg.getClass().getMethod("setUserInputEnabled", boolean.class);
                        m.invoke(vg, false);
                    } catch (Throwable ignored) {}
                }
                if (vg == stopAt) break;
                vp = vg.getParent();
            }
        }

        private static int measureTotalHeight(View target, int parentWidth) {
            int h = target.getHeight();
            if (h <= 0) {
                try {
                    int wSpec = parentWidth > 0
                            ? View.MeasureSpec.makeMeasureSpec(parentWidth, View.MeasureSpec.AT_MOST)
                            : View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
                    target.measure(wSpec, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
                    h = target.getMeasuredHeight();
                } catch (Throwable ignored) {}
            }
            if (target.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp) {
                h += Math.max(0, mlp.topMargin) + Math.max(0, mlp.bottomMargin);
            }
            return Math.max(0, h);
        }

        private static int verticalChrome(ViewGroup vg) {
            int extra = Math.max(0, vg.getPaddingTop()) + Math.max(0, vg.getPaddingBottom());
            if (vg.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp) {
                extra += Math.max(0, mlp.topMargin) + Math.max(0, mlp.bottomMargin);
            }
            return extra;
        }

        private static boolean hasOtherVisibleContent(ViewGroup parent, View excluded) {
            int hairlinePx = Math.max(2, Math.round(3f * parent.getResources().getDisplayMetrics().density));
            for (int i = 0; i < parent.getChildCount(); i++) {
                View c = parent.getChildAt(i);
                if (c == excluded || c.getVisibility() == View.GONE) continue;
                int h = c.getHeight();
                if (h <= 0 && c.getLayoutParams() != null && c.getLayoutParams().height > 0) {
                    h = c.getLayoutParams().height;
                }
                if (h > 0 && h <= hairlinePx && !(c instanceof ViewGroup)) {
                    continue;
                }
                return true;
            }
            return false;
        }

        private static boolean isAncestor(ViewGroup candidate, View descendant) {
            ViewParent vp = descendant.getParent();
            while (vp != null) {
                if (vp == candidate) return true;
                vp = vp.getParent();
            }
            return false;
        }

        private static Match findGifTabBar(View picker) {
            Match pass1 = scanAncestors(picker, true);
            if (pass1 != null) return pass1;
            return scanAncestors(picker, false);
        }

        private static Match scanAncestors(View picker, boolean textPass) {
            View branch = picker;
            ViewParent vp = picker.getParent();
            for (int depth = 0; depth < MAX_ANCESTOR_DEPTH && vp instanceof ViewGroup parent; depth++) {
                if (parent.getId() == android.R.id.content) break;
                for (int i = 0; i < parent.getChildCount(); i++) {
                    View sibling = parent.getChildAt(i);
                    if (sibling == branch || hasEditText(sibling)) continue;
                    View found = textPass
                            ? findByGifTextOrTabLayout(sibling)
                            : findByGifTabResourceId(sibling);
                    if (found != null) {
                        return new Match(parent, branch, found);
                    }
                }
                branch = parent;
                vp = parent.getParent();
            }
            return null;
        }

        private static View findByGifTextOrTabLayout(View node) {
            if (node instanceof ViewGroup vg) {
                for (int i = 0; i < vg.getChildCount(); i++) {
                    View deeper = findByGifTextOrTabLayout(vg.getChildAt(i));
                    if (deeper != null) return deeper;
                }
                String cls = vg.getClass().getName();
                if (cls.endsWith(".TabLayout") || cls.endsWith("$TabLayout")) {
                    return vg;
                }
                List<String> texts = new ArrayList<>(6);
                if (collectNonEmptyTexts(vg, texts, 6) && texts.size() >= 2 && texts.size() <= 4) {
                    for (String t : texts) {
                        if ("gif".equalsIgnoreCase(t) || "gifs".equalsIgnoreCase(t)) {
                            return vg;
                        }
                    }
                }
            }
            return null;
        }

        private static boolean collectNonEmptyTexts(View node, List<String> out, int limit) {
            if (node instanceof TextView tv) {
                CharSequence cs = tv.getText();
                if (cs != null) {
                    String s = cs.toString().trim();
                    if (!s.isEmpty()) {
                        out.add(s);
                        if (out.size() > limit) return false;
                    }
                }
                return true;
            }
            if (node instanceof ViewGroup vg) {
                for (int i = 0; i < vg.getChildCount(); i++) {
                    if (!collectNonEmptyTexts(vg.getChildAt(i), out, limit)) return false;
                }
            }
            return true;
        }

        private static View findByGifTabResourceId(View node) {
            if (node instanceof ViewGroup vg) {
                for (int i = 0; i < vg.getChildCount(); i++) {
                    View deeper = findByGifTabResourceId(vg.getChildAt(i));
                    if (deeper != null) return deeper;
                }
            }
            String name = resourceEntryName(node);
            if (name != null && isGifTabEntryName(name)) {
                return node;
            }
            return null;
        }

        private static boolean isGifTabEntryName(String lowerName) {
            if (lowerName.contains("input") || lowerName.contains("composer")
                    || lowerName.contains("message") || lowerName.contains("chat_bar")
                    || lowerName.contains("recycler") || lowerName.contains("pager")
                    || lowerName.contains("fragment") || lowerName.contains("content")
                    || lowerName.contains("root") || lowerName.contains("tray_container")
                    || lowerName.contains("picker_container")) {
                return false;
            }
            if (lowerName.contains("segmented")) return true;
            if (lowerName.contains("gif") && (lowerName.contains("tab") || lowerName.contains("toggle")
                    || lowerName.contains("switch") || lowerName.contains("selector")
                    || lowerName.contains("emote"))) {
                return true;
            }
            return (lowerName.contains("emote") || lowerName.contains("picker") || lowerName.contains("tray"))
                    && lowerName.contains("tab");
        }

        private static String resourceEntryName(View v) {
            int id = v.getId();
            if (id == View.NO_ID) return null;
            try {
                return v.getResources().getResourceEntryName(id).toLowerCase(Locale.ROOT);
            } catch (Throwable ignored) {
                return null;
            }
        }

        private static boolean hasEditText(View node) {
            if (node instanceof EditText) return true;
            if (node instanceof ViewGroup vg) {
                for (int i = 0; i < vg.getChildCount(); i++) {
                    if (hasEditText(vg.getChildAt(i))) return true;
                }
            }
            return false;
        }

        private static final class Match {
            final ViewGroup commonAncestor;
            final View pickerBranch;
            final View target;

            Match(ViewGroup commonAncestor, View pickerBranch, View target) {
                this.commonAncestor = commonAncestor;
                this.pickerBranch = pickerBranch;
                this.target = target;
            }
        }
    }
}
