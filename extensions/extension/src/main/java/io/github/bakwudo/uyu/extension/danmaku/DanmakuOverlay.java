package io.github.bakwudo.uyu.extension.danmaku;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.ImageView;

import java.util.List;

import io.github.bakwudo.uyu.extension.Utils;
import io.github.bakwudo.uyu.extension.settings.KizuSettings;
import io.github.bakwudo.uyu.extension.settings.Setting;
import io.github.bakwudo.uyu.extension.settings.Settings;

final class DanmakuOverlay {
    static final String VIEW_TAG = "uyu_danmaku";
    private static final Object TAG_STYLED = new Object();

    private static final String[] TOP_BUTTONS = {
            "audio_and_subtitles", "settings_button", "share_button", "cast_button", "create_clip_text_button", "info",
    };

    private final ViewGroup player;
    private final View video;
    private final ViewGroup controls;
    private final int miniPlayerLayoutId;
    private final int backButtonId;
    private final int settingsButtonId;
    private final int shareButtonId;
    private final int castButtonId;
    private final int clipTextButtonId;
    private final int[] topButtonIds;
    private final DanmakuView danmaku;
    private final ImageView button;
    private final DanmakuToggleIcon icon;
    private final ImageView audioOnlyButton;
    private final AudioOnlyIcon audioOnlyIcon;
    private final ImageView betButton;
    private final ImageView multiButton;
    private final DanmakuQuickSettings quickSettings;
    private final ColorStateList audioOnlyActiveTint = ColorStateList.valueOf(0xFFA970FF);
    private ColorStateList defaultButtonTint = ColorStateList.valueOf(Color.WHITE);
    private final Rect rect = new Rect();
    private final Rect buttonRect = new Rect();
    private final ViewTreeObserver.OnPreDrawListener preDrawSync = this::onControlsPreDraw;
    private final View.OnLayoutChangeListener playerLayoutListener = (v, l, t, r, b, ol, ot, or, ob) -> update();
    private final View.OnLayoutChangeListener videoLayoutListener = (v, l, t, r, b, ol, ot, or, ob) -> update();
    private final View.OnLayoutChangeListener controlsLayoutListener = (v, l, t, r, b, ol, ot, or, ob) -> {
        try { updateButton(isAvailable()); } catch (Exception ex) { Utils.logError("Danmaku: failed to update the button", ex); }
    };
    private final Runnable audioOnlyListener = this::syncAudioOnlyState;
    private final View[] cachedTopButtons = new View[TOP_BUTTONS.length];
    private View cachedBackButton;
    private ViewTreeObserver controlsObserver;
    private boolean layoutListenersAttached;
    private volatile boolean active;
    private int lastValidOffset = -1;
    private int lastAnchorLeft = -1;
    private boolean lastControlsShown;
    private float lastControlsAlpha = -1f;
    private boolean lastAudioOnlyButtonEnabled;
    private boolean lastMultiButtonEnabled;
    private boolean lastAudioOnlyActive;

    private final SharedPreferences.OnSharedPreferenceChangeListener settingsListener = (preferences, key) -> {
        if (Settings.DANMAKU_ENABLED.key.equals(key)
                || Settings.DANMAKU_PORTRAIT.key.equals(key)
                || Settings.DANMAKU_MINI_PLAYER.key.equals(key)
                || Settings.DANMAKU_PICTURE_IN_PICTURE.key.equals(key)
                || KizuSettings.AUDIO_ONLY_BUTTON.key.equals(key)
                || KizuSettings.MULTI_STREAM_BUTTON.key.equals(key)
                || app.morphe.extension.settings.Settings.HIDE_PLAYER_LIVE_SHARE_BUTTON.key.equals(key)
                || app.morphe.extension.settings.Settings.HIDE_CAST_BUTTON.key.equals(key)
                || app.morphe.extension.settings.Settings.HIDE_PLAYER_CREATE_CLIP_BUTTON.key.equals(key)) {
            update();
        }
    };

    private DanmakuOverlay(ViewGroup player, View video, ViewGroup controls) {
        this.player = player;
        this.video = video;
        this.controls = controls;
        Context context = player.getContext();
        miniPlayerLayoutId = Utils.getResourceId(context, "draggable_layout", "id");
        backButtonId = Utils.getResourceId(context, "back_button", "id");
        settingsButtonId = Utils.getResourceId(context, "settings_button", "id");
        shareButtonId = Utils.getResourceId(context, "share_button", "id");
        castButtonId = Utils.getResourceId(context, "cast_button", "id");
        clipTextButtonId = Utils.getResourceId(context, "create_clip_text_button", "id");
        topButtonIds = new int[TOP_BUTTONS.length];
        for (int i = 0; i < TOP_BUTTONS.length; i++) {
            topButtonIds[i] = Utils.getResourceId(context, TOP_BUTTONS[i], "id");
        }

        danmaku = new DanmakuView(context);
        danmaku.setTag(VIEW_TAG);
        danmaku.setVisibility(View.INVISIBLE);
        player.addView(danmaku, 1, new FrameLayout.LayoutParams(0, 0, Gravity.TOP | Gravity.LEFT));

        quickSettings = new DanmakuQuickSettings(controls);

        int iconSize = Math.round(24 * context.getResources().getDisplayMetrics().density);
        icon = new DanmakuToggleIcon(iconSize);
        button = new ImageView(context);
        button.setImageDrawable(icon);
        button.setScaleType(ImageView.ScaleType.FIT_CENTER);
        button.setContentDescription("Danmaku comments");
        button.setVisibility(View.INVISIBLE);
        button.setOnClickListener(v -> {
            Settings.DANMAKU_ENABLED.save(!Settings.DANMAKU_ENABLED.get());
            update();
        });
        controls.addView(button, new FrameLayout.LayoutParams(0, 0, Gravity.TOP | Gravity.RIGHT));

        // Kizu: バックグラウンド再生（音声のみ）切替ボタン
        audioOnlyIcon = new AudioOnlyIcon(iconSize);
        audioOnlyButton = new ImageView(context);
        audioOnlyButton.setImageDrawable(audioOnlyIcon);
        audioOnlyButton.setScaleType(ImageView.ScaleType.FIT_CENTER);
        audioOnlyButton.setContentDescription("バックグラウンド再生（音声のみ）");
        audioOnlyButton.setVisibility(View.INVISIBLE);
        audioOnlyButton.setOnClickListener(v -> {
            try {
                app.morphe.extension.player.BackgroundAudioPlayer.toggle(v);
            } catch (Throwable t) {
                Utils.logError("Kizu: background audio toggle failed", t);
            }
        });
        controls.addView(audioOnlyButton, new FrameLayout.LayoutParams(0, 0, Gravity.TOP | Gravity.RIGHT));

        // Kizu: 予想に手動で賭ける画面を開くボタン
        betButton = new ImageView(context);
        int betIcon = Utils.getResourceId(context, "ic_prediction_event", "drawable");
        if (betIcon != 0) betButton.setImageResource(betIcon);
        betButton.setScaleType(ImageView.ScaleType.FIT_CENTER);
        betButton.setContentDescription("予想に賭ける");
        betButton.setVisibility(View.INVISIBLE);
        betButton.setOnClickListener(v -> {
            try {
                app.morphe.extension.channelpoints.TvBet.open(v.getContext());
            } catch (Throwable t) {
                Utils.logError("Kizu: bet failed", t);
            }
        });
        controls.addView(betButton, new FrameLayout.LayoutParams(0, 0, Gravity.TOP | Gravity.RIGHT));

        // Kizu: マルチ視聴（同時視聴）を開くボタン
        multiButton = new ImageView(context);
        multiButton.setImageDrawable(new MultiGridIcon(iconSize));
        multiButton.setScaleType(ImageView.ScaleType.FIT_CENTER);
        multiButton.setContentDescription("マルチ視聴");
        multiButton.setVisibility(View.INVISIBLE);
        multiButton.setOnClickListener(v -> {
            try {
                app.morphe.extension.multistream.MultiStreamManager.openLauncherSheet(v.getContext());
            } catch (Throwable t) {
                Utils.logError("Kizu: multi-stream failed", t);
            }
        });
        controls.addView(multiButton, new FrameLayout.LayoutParams(0, 0, Gravity.TOP | Gravity.RIGHT));

        danmaku.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) {
                Setting.addChangeListener(settingsListener);
                app.morphe.extension.player.BackgroundAudioPlayer.addStateListener(audioOnlyListener);
                app.morphe.extension.player.NativeAudioModeController.addStateListener(audioOnlyListener);
                attachLayoutListeners();
                attachControlsObserver();
                syncAudioOnlyState();
                update();
            }
            @Override public void onViewDetachedFromWindow(View view) {
                active = false;
                Setting.removeChangeListener(settingsListener);
                app.morphe.extension.player.BackgroundAudioPlayer.removeStateListener(audioOnlyListener);
                app.morphe.extension.player.NativeAudioModeController.removeStateListener(audioOnlyListener);
                detachLayoutListeners();
                detachControlsObserver();
                quickSettings.dismiss();
            }
        });
        if (danmaku.isAttachedToWindow()) {
            Setting.addChangeListener(settingsListener);
            app.morphe.extension.player.BackgroundAudioPlayer.addStateListener(audioOnlyListener);
            app.morphe.extension.player.NativeAudioModeController.addStateListener(audioOnlyListener);
            attachLayoutListeners();
            attachControlsObserver();
            syncAudioOnlyState();
            active = isShown();
        }
    }

    private void attachLayoutListeners() {
        if (layoutListenersAttached) return;
        layoutListenersAttached = true;
        player.addOnLayoutChangeListener(playerLayoutListener);
        video.addOnLayoutChangeListener(videoLayoutListener);
        controls.addOnLayoutChangeListener(controlsLayoutListener);
    }

    private void detachLayoutListeners() {
        if (!layoutListenersAttached) return;
        layoutListenersAttached = false;
        player.removeOnLayoutChangeListener(playerLayoutListener);
        video.removeOnLayoutChangeListener(videoLayoutListener);
        controls.removeOnLayoutChangeListener(controlsLayoutListener);
    }

    private void attachControlsObserver() {
        if (!danmaku.isAttachedToWindow() || !controls.isAttachedToWindow()) return;
        if (controlsObserver != null && controlsObserver.isAlive()) return;
        ViewTreeObserver vto = controls.getViewTreeObserver();
        if (vto != null && vto.isAlive()) {
            vto.addOnPreDrawListener(preDrawSync);
            controlsObserver = vto;
        }
    }

    private void detachControlsObserver() {
        if (controlsObserver != null) {
            if (controlsObserver.isAlive()) {
                controlsObserver.removeOnPreDrawListener(preDrawSync);
            } else {
                ViewTreeObserver current = controls.getViewTreeObserver();
                if (current != null && current.isAlive()) {
                    current.removeOnPreDrawListener(preDrawSync);
                }
            }
            controlsObserver = null;
        }
    }

    static DanmakuOverlay attach(View theatreRoot) {
        Context context = theatreRoot.getContext();
        View player = theatreRoot.findViewById(Utils.getResourceId(context, "player_view_delegate", "id"));
        View controls = theatreRoot.findViewById(Utils.getResourceId(context, "player_overlay_container", "id"));
        if (!(player instanceof FrameLayout playerLayout) || !(controls instanceof FrameLayout controlsLayout)) {
            Utils.logInfo("Danmaku: player views not found");
            return null;
        }
        View video = player.findViewById(Utils.getResourceId(context, "playback_view_container", "id"));
        if (video == null) {
            Utils.logInfo("Danmaku: video container not found");
            return null;
        }
        return new DanmakuOverlay(playerLayout, video, controlsLayout);
    }

    void openQuickSettings() {
        if (!danmaku.isAttachedToWindow() || isMiniPlayer()) return;
        quickSettings.show();
    }

    private void syncAudioOnlyState() {
        boolean audioOnly = app.morphe.extension.player.BackgroundAudioPlayer.isActive()
                || app.morphe.extension.player.NativeAudioModeController.isNativeAudioOnlyActive();
        lastAudioOnlyActive = audioOnly;
        audioOnlyIcon.setActive(audioOnly);
        audioOnlyButton.setImageTintList(audioOnly ? audioOnlyActiveTint : defaultButtonTint);
    }

    boolean isInPlayer(View playerRoot) {
        return playerRoot != null && playerRoot.findViewWithTag(VIEW_TAG) == danmaku;
    }

    void addComments(List<DanmakuComment> comments) {
        if (!isShown()) return;
        for (DanmakuComment comment : comments) danmaku.addComment(comment);
    }

    void clear() { danmaku.clear(); }

    void setPaused(boolean paused) { danmaku.setPaused(paused); }

    boolean isShown() { return Settings.DANMAKU_ENABLED.get() && isAvailable(); }

    boolean isCurrentlyActive() { return active; }

    private boolean isAvailable() {
        if (!danmaku.isAttachedToWindow()) return false;
        Context context = player.getContext();
        Activity activity = Utils.findActivity(context);
        if (activity != null && activity.isInPictureInPictureMode()) {
            return Settings.DANMAKU_PICTURE_IN_PICTURE.get();
        }
        if (isMiniPlayer()) return Settings.DANMAKU_MINI_PLAYER.get();
        if (context.getResources().getConfiguration().orientation != Configuration.ORIENTATION_LANDSCAPE) {
            return Settings.DANMAKU_PORTRAIT.get();
        }
        return true;
    }

    private boolean isMiniPlayer() {
        if (miniPlayerLayoutId == 0) return false;
        for (ViewParent parent = player.getParent(); parent instanceof View view; parent = view.getParent()) {
            if (view.getId() != miniPlayerLayoutId) continue;
            ViewGroup.LayoutParams params = view.getLayoutParams();
            return params != null && params.width != ViewGroup.LayoutParams.MATCH_PARENT;
        }
        return false;
    }

    private void update() {
        try { updateViews(); } catch (Exception ex) { Utils.logError("Danmaku: failed to update the overlay", ex); }
    }

    private void updateViews() {
        boolean available = isAvailable();
        boolean shown = Settings.DANMAKU_ENABLED.get() && available;
        active = shown;
        if (!shown) danmaku.clear();
        if (!available || isMiniPlayer()) quickSettings.dismiss();
        danmaku.setVisibility(shown ? View.VISIBLE : View.INVISIBLE);
        icon.setOn(Settings.DANMAKU_ENABLED.get());
        syncAudioOnlyState();

        rect.set(video.getLeft(), video.getTop(), video.getRight(), video.getBottom());
        if (!rect.intersect(0, 0, player.getWidth(), player.getHeight())) rect.setEmpty();
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) danmaku.getLayoutParams();
        if (params.leftMargin != rect.left || params.topMargin != rect.top
                || params.width != rect.width() || params.height != rect.height()) {
            params.leftMargin = rect.left;
            params.topMargin = rect.top;
            params.width = rect.width();
            params.height = rect.height();
            danmaku.post(() -> danmaku.setLayoutParams(params));
        }
        updateButton(available);
    }

    private View resolveBackButton() {
        View v = cachedBackButton;
        if (v != null && v.isAttachedToWindow()) return v;
        if (backButtonId == 0) return null;
        v = controls.findViewById(backButtonId);
        cachedBackButton = v;
        return v;
    }

    private View resolveTopButton(int index) {
        int id = topButtonIds[index];
        if (id == 0) return null;
        View v = cachedTopButtons[index];
        if (v != null && v.isAttachedToWindow()) return v;
        v = controls.findViewById(id);
        cachedTopButtons[index] = v;
        return v;
    }

    private boolean onControlsPreDraw() {
        try {
            View backButton = resolveBackButton();
            boolean controlsShown = backButton != null && backButton.isShown();
            float controlsAlpha = controlsShown ? resolveControlsAlpha(backButton) : 0f;
            boolean audioOnlyButtonEnabled = KizuSettings.AUDIO_ONLY_BUTTON.get();
            boolean multiButtonEnabled = KizuSettings.MULTI_STREAM_BUTTON.get();
            boolean audioOnlyActive = app.morphe.extension.player.BackgroundAudioPlayer.isActive()
                    || app.morphe.extension.player.NativeAudioModeController.isNativeAudioOnlyActive();
            int anchorLeft = controlsShown ? computeAnchorLeft() : lastAnchorLeft;
            if (controlsShown != lastControlsShown
                    || controlsAlpha != lastControlsAlpha
                    || anchorLeft != lastAnchorLeft
                    || audioOnlyButtonEnabled != lastAudioOnlyButtonEnabled
                    || multiButtonEnabled != lastMultiButtonEnabled
                    || audioOnlyActive != lastAudioOnlyActive) {
                if (updateButton(isAvailable())) {
                    return false;
                }
            }
        } catch (Exception ex) {
            Utils.logError("Danmaku: pre-draw button sync failed", ex);
        }
        return true;
    }

    private boolean isSkippedHiddenTopButton(int id) {
        if (id == shareButtonId && app.morphe.extension.settings.Settings.HIDE_PLAYER_LIVE_SHARE_BUTTON.get()) {
            return true;
        }
        if (id == castButtonId && app.morphe.extension.settings.Settings.HIDE_CAST_BUTTON.get()) {
            return true;
        }
        return id == clipTextButtonId
                && app.morphe.extension.settings.Settings.HIDE_PLAYER_CREATE_CLIP_BUTTON.get();
    }

    private int computeAnchorLeft() {
        int left = Integer.MAX_VALUE;
        for (int i = 0; i < topButtonIds.length; i++) {
            int id = topButtonIds[i];
            if (id == 0 || isSkippedHiddenTopButton(id)) continue;
            View view = resolveTopButton(i);
            if (view == null || !view.isShown() || view.getWidth() <= 0) continue;
            buttonRect.set(0, 0, view.getWidth(), view.getHeight());
            controls.offsetDescendantRectToMyCoords(view, buttonRect);
            left = Math.min(left, buttonRect.left);
        }
        return left;
    }

    private float resolveControlsAlpha(View backButton) {
        float alpha = backButton.getAlpha();
        for (ViewParent parent = backButton.getParent();
             parent instanceof View view && parent != controls;
             parent = view.getParent()) {
            alpha *= view.getAlpha();
        }
        return Math.max(0f, Math.min(1f, alpha));
    }

    private void applyControlsAlpha(float alpha) {
        if (button.getAlpha() != alpha) button.setAlpha(alpha);
        if (audioOnlyButton.getAlpha() != alpha) audioOnlyButton.setAlpha(alpha);
        if (betButton.getAlpha() != alpha) betButton.setAlpha(alpha);
        if (multiButton.getAlpha() != alpha) multiButton.setAlpha(alpha);
    }

    private boolean updateButton(boolean available) {
        attachControlsObserver();
        View backButton = resolveBackButton();
        boolean controlsShown = backButton != null && backButton.isShown();
        boolean audioOnlyButtonEnabled = KizuSettings.AUDIO_ONLY_BUTTON.get();
        boolean multiButtonEnabled = KizuSettings.MULTI_STREAM_BUTTON.get();
        float controlsAlpha = controlsShown ? resolveControlsAlpha(backButton) : 0f;

        lastControlsShown = controlsShown;
        lastControlsAlpha = controlsAlpha;
        lastAudioOnlyButtonEnabled = audioOnlyButtonEnabled;
        lastMultiButtonEnabled = multiButtonEnabled;
        syncAudioOnlyState();

        boolean visible = controlsShown && available;

        if (isMiniPlayer()) {
            quickSettings.dismiss();
            button.setVisibility(View.GONE);
            audioOnlyButton.setVisibility(View.GONE);
            betButton.setVisibility(View.GONE);
            multiButton.setVisibility(View.GONE);
            return false;
        }

        if (!controlsShown || controlsAlpha <= 0.05f) {
            button.setVisibility(View.INVISIBLE);
            audioOnlyButton.setVisibility(View.INVISIBLE);
            betButton.setVisibility(View.INVISIBLE);
            multiButton.setVisibility(View.INVISIBLE);
            return false;
        }

        View template = null;
        int left = Integer.MAX_VALUE;
        for (int i = 0; i < topButtonIds.length; i++) {
            int id = topButtonIds[i];
            if (id == 0) continue;
            View view = resolveTopButton(i);
            if (view == null) continue;
            if (id == settingsButtonId) {
                template = view;
            }
            if (isSkippedHiddenTopButton(id) || !view.isShown() || view.getWidth() <= 0) continue;
            buttonRect.set(0, 0, view.getWidth(), view.getHeight());
            controls.offsetDescendantRectToMyCoords(view, buttonRect);
            left = Math.min(left, buttonRect.left);
        }

        if (left != Integer.MAX_VALUE) {
            lastAnchorLeft = left;
            lastValidOffset = Math.max(0, controls.getWidth() - left);
        }
        if (lastValidOffset < 0) {
            button.setVisibility(View.INVISIBLE);
            audioOnlyButton.setVisibility(View.INVISIBLE);
            betButton.setVisibility(View.INVISIBLE);
            multiButton.setVisibility(View.INVISIBLE);
            return false;
        }

        int defaultSize = template != null && template.getLayoutParams().width > 0
                ? template.getLayoutParams().width
                : Math.round(48 * controls.getResources().getDisplayMetrics().density);
        int activeButtons = 1; // betButton is always shown
        if (visible) activeButtons++;
        if (audioOnlyButtonEnabled) activeButtons++;
        if (multiButtonEnabled) activeButtons++;

        int size = defaultSize;
        if (backButton != null && backButton.isShown() && backButton.getWidth() > 0 && controls.getWidth() > 0) {
            buttonRect.set(0, 0, backButton.getWidth(), backButton.getHeight());
            controls.offsetDescendantRectToMyCoords(backButton, buttonRect);
            int safeLeft = buttonRect.right + Math.round(4 * controls.getResources().getDisplayMetrics().density);
            int anchorX = controls.getWidth() - lastValidOffset;
            int availWidth = anchorX - safeLeft;
            if (availWidth > 0 && activeButtons * size > availWidth) {
                int minSize = Math.round(34 * controls.getResources().getDisplayMetrics().density);
                size = Math.max(minSize, availWidth / activeButtons);
            }
        }
        int offset = lastValidOffset;
        boolean layoutChanged = false;
        boolean deferredInitial = false;
        if (visible) {
            int r = layoutButton(button, template, size, offset);
            layoutChanged |= (r & 1) != 0;
            deferredInitial |= (r & 2) != 0;
            offset += size;
        }
        if (audioOnlyButtonEnabled) {
            int ar = layoutButton(audioOnlyButton, template, size, offset);
            layoutChanged |= (ar & 1) != 0;
            deferredInitial |= (ar & 2) != 0;
            offset += size;
        }
        int br = layoutButton(betButton, template, size, offset);
        layoutChanged |= (br & 1) != 0;
        deferredInitial |= (br & 2) != 0;
        offset += size;
        if (multiButtonEnabled) {
            int mr = layoutButton(multiButton, template, size, offset);
            layoutChanged |= (mr & 1) != 0;
            deferredInitial |= (mr & 2) != 0;
        }

        applyControlsAlpha(controlsAlpha);
        if (deferredInitial) {
            button.setVisibility(View.INVISIBLE);
            audioOnlyButton.setVisibility(View.INVISIBLE);
            betButton.setVisibility(View.INVISIBLE);
            multiButton.setVisibility(View.INVISIBLE);
        } else {
            button.setVisibility(visible ? View.VISIBLE : View.INVISIBLE);
            audioOnlyButton.setVisibility(audioOnlyButtonEnabled ? View.VISIBLE : View.INVISIBLE);
            betButton.setVisibility(View.VISIBLE);
            multiButton.setVisibility(multiButtonEnabled ? View.VISIBLE : View.INVISIBLE);
        }
        return layoutChanged;
    }

    /** Returns bit 1 if layout params were applied synchronously, bit 2 if initial placement was deferred via post. */
    private int layoutButton(ImageView target, View template, int size, int rightMargin) {
        int topMargin = template != null && template.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp
                ? mlp.topMargin : 0;
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) target.getLayoutParams();
        boolean wasUnmeasured = params.width == 0;
        boolean styledNow = false;
        if (target.getTag() != TAG_STYLED && template instanceof ImageView templateButton) {
            target.setTag(TAG_STYLED);
            target.setPadding(template.getPaddingLeft(), template.getPaddingTop(),
                    template.getPaddingRight(), template.getPaddingBottom());
            ColorStateList tplTint = templateButton.getImageTintList();
            if (tplTint != null) defaultButtonTint = tplTint;
            if (target == audioOnlyButton) {
                syncAudioOnlyState();
            } else {
                target.setImageTintList(tplTint);
            }
            Drawable background = template.getBackground();
            if (background != null && background.getConstantState() != null) {
                target.setBackground(background.getConstantState().newDrawable().mutate());
            }
            styledNow = true;
        }
        if (!styledNow && params.width == size && params.height == size
                && params.rightMargin == rightMargin && params.topMargin == topMargin) {
            return 0;
        }
        params.width = size;
        params.height = size;
        params.rightMargin = rightMargin;
        params.topMargin = topMargin;
        if (!controls.isInLayout()) {
            target.setLayoutParams(params);
            return 1;
        }
        target.post(() -> {
            target.setLayoutParams(params);
            if (wasUnmeasured) {
                try { updateButton(isAvailable()); } catch (Exception ignored) {}
            }
        });
        return wasUnmeasured ? 2 : 0;
    }

    /** Crisp 2x2 grid vector icon matching Twitch's white player overlay buttons. */
    private static final class MultiGridIcon extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF cell = new RectF();
        private final int size;

        MultiGridIcon(int size) {
            this.size = size;
            paint.setColor(Color.WHITE);
            paint.setStyle(Paint.Style.STROKE);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            float s = Math.min(b.width(), b.height());
            if (s <= 0f) return;
            float cx = b.exactCenterX();
            float cy = b.exactCenterY();
            float half = s * 0.38f;
            float gap = s * 0.08f;
            float stroke = Math.max(1.5f, s * 0.085f);
            float radius = s * 0.08f;
            paint.setStrokeWidth(stroke);

            float cellSize = half - gap * 0.5f;
            float l1 = cx - half;
            float l2 = cx + gap * 0.5f;
            float t1 = cy - half;
            float t2 = cy + gap * 0.5f;

            cell.set(l1, t1, l1 + cellSize, t1 + cellSize);
            canvas.drawRoundRect(cell, radius, radius, paint);
            cell.set(l2, t1, l2 + cellSize, t1 + cellSize);
            canvas.drawRoundRect(cell, radius, radius, paint);
            cell.set(l1, t2, l1 + cellSize, t2 + cellSize);
            canvas.drawRoundRect(cell, radius, radius, paint);
            cell.set(l2, t2, l2 + cellSize, t2 + cellSize);
            canvas.drawRoundRect(cell, radius, radius, paint);
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); invalidateSelf(); }
        @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); invalidateSelf(); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        @Override public int getIntrinsicWidth() { return size; }
        @Override public int getIntrinsicHeight() { return size; }
    }

    /** Crisp headphones vector icon for Background Playback (Audio-Only) matching Twitch's overlay style. */
    private static final class AudioOnlyIcon extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arcRect = new RectF();
        private final RectF cupRect = new RectF();
        private final int size;
        private ColorStateList tint = ColorStateList.valueOf(Color.WHITE);
        private int alpha = 255;
        private boolean active;

        AudioOnlyIcon(int size) {
            this.size = size;
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        void setActive(boolean active) {
            if (this.active == active) return;
            this.active = active;
            invalidateSelf();
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            float s = Math.min(b.width(), b.height());
            if (s <= 0f) return;
            float cx = b.exactCenterX();
            float cy = b.exactCenterY();
            float stroke = Math.max(1.6f, s * 0.09f);

            int color = tint.getColorForState(getState(), tint.getDefaultColor());
            paint.setColor(color);
            paint.setAlpha(Color.alpha(color) * alpha / 255);

            // Headband arc
            float bandRadius = s * 0.34f;
            float bandCenterY = cy + s * 0.04f;
            arcRect.set(cx - bandRadius, bandCenterY - bandRadius, cx + bandRadius, bandCenterY + bandRadius);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(stroke);
            canvas.drawArc(arcRect, 180f, 180f, false, paint);

            // Left & right earcups
            float cupW = s * 0.17f;
            float cupH = s * 0.30f;
            float cupTop = bandCenterY - s * 0.02f;
            float cupRadius = s * 0.07f;
            float leftCupX = cx - bandRadius - cupW * 0.15f;
            float rightCupX = cx + bandRadius - cupW * 0.85f;

            paint.setStyle(active ? Paint.Style.FILL_AND_STROKE : Paint.Style.STROKE);
            paint.setStrokeWidth(stroke * 0.9f);

            cupRect.set(leftCupX, cupTop, leftCupX + cupW, cupTop + cupH);
            canvas.drawRoundRect(cupRect, cupRadius, cupRadius, paint);

            cupRect.set(rightCupX, cupTop, rightCupX + cupW, cupTop + cupH);
            canvas.drawRoundRect(cupRect, cupRadius, cupRadius, paint);
        }

        @Override public void setTintList(ColorStateList tint) {
            this.tint = tint == null ? ColorStateList.valueOf(Color.WHITE) : tint;
            invalidateSelf();
        }
        @Override public boolean isStateful() { return tint.isStateful(); }
        @Override protected boolean onStateChange(int[] state) {
            invalidateSelf();
            return tint.isStateful();
        }
        @Override public void setAlpha(int alpha) { this.alpha = alpha; invalidateSelf(); }
        @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); invalidateSelf(); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        @Override public int getIntrinsicWidth() { return size; }
        @Override public int getIntrinsicHeight() { return size; }
    }
}