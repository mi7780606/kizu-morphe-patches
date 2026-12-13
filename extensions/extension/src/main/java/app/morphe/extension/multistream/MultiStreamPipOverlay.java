package app.morphe.extension.multistream;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.TextureView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import app.morphe.extension.KizuRuntime;
import app.morphe.extension.settings.SettingsUi;
import app.morphe.extension.settings.TwitchUi;
import io.github.bakwudo.uyu.extension.danmaku.DanmakuView;

/**
 * Mode A: Draggable and pinch-resizable (up to 100% screen width) 16:9 floating sub-stream PiP
 * overlay docked over Twitch's normal playback/chat screen, with proportional {@link DanmakuView}.
 */
final class MultiStreamPipOverlay {
    private static final String TAG_VIEW = "kizu_multi_pip_overlay";
    private static final float[] WIDTH_RATIOS = {0.38f, 0.56f, 0.78f, 1.00f};
    private static final String[] SIZE_LABELS = {"小", "中", "大", "最大"};
    private static final long HUD_AUTO_HIDE_MS = 3500L;

    private final WeakReference<Activity> activityRef;
    private final FrameLayout decor;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final int touchSlop;

    private final FrameLayout card;
    private final TextureView textureView;
    private final MultiStreamAdCoverView adCoverView;
    private final DanmakuView danmakuView;
    private final ProgressBar loadingBar;
    private final TextView errorLabel;
    private final FrameLayout hudOverlay;
    private final TextView titleBadge;
    private final TextView muteBtn;
    private final TextView danmakuBtn;
    private final TextView sizeBtn;

    private final MultiStreamPlayer player;
    private final MultiStreamIrcClient ircClient;
    private final View.OnLayoutChangeListener decorLayoutListener;
    private final Runnable hideHudRunnable = this::hideHud;
    private final Runnable clearAdCoverRunnable = this::clearAdCoverNow;
    private final Runnable pipSyncRunnable = this::syncSystemPipVisibility;

    private String channelLogin;
    private String displayName;
    private String proxySessionId;
    private int loadGeneration;
    private Dialog activePickerDialog;
    private Dialog activeQualityDialog;
    private boolean adSwappedToBackup;
    private int sizeIndex = 1; // Medium (56%) default
    private float currentWidthRatio = WIDTH_RATIOS[1];
    private boolean danmakuEnabled = true;
    private volatile boolean dismissed;
    private boolean lifecyclePaused;
    private boolean hiddenForSystemPip;
    private boolean hasSavedPrePipLayout;
    private int savedPrePipLeft;
    private int savedPrePipTop;
    private float savedPrePipWidthRatio;
    private float centerXRatio = 1.0f;
    private float centerYRatio = 0.42f;
    private boolean positionInitialized;
    private boolean lastFullWidthVisual;
    private boolean lastUnmutedVisual;
    private ScaleGestureDetector scaleDetector;
    private final float[] touchDownRaw = new float[2];
    private final int[] touchStartMargin = new int[2];
    private boolean touchDragging;
    private boolean touchPinched;

    MultiStreamPipOverlay(Activity activity, String login, String displayName) {
        this.activityRef = new WeakReference<>(activity);
        this.decor = (FrameLayout) activity.getWindow().getDecorView();
        this.channelLogin = login;
        this.displayName = displayName != null && !displayName.isEmpty() ? displayName : login;
        this.touchSlop = Math.max(4, ViewConfiguration.get(activity).getScaledTouchSlop());

        View stale = decor.findViewWithTag(TAG_VIEW);
        if (stale != null) {
            try { decor.removeView(stale); } catch (Throwable ignored) {}
        }

        card = new FrameLayout(activity) {
            @Override
            protected void onConfigurationChanged(Configuration newConfig) {
                super.onConfigurationChanged(newConfig);
                syncSystemPipVisibility();
            }

            @Override
            public boolean onInterceptTouchEvent(MotionEvent ev) {
                return handleInterceptTouch(ev);
            }

            @Override
            public boolean onTouchEvent(MotionEvent ev) {
                return handleCardTouch(ev);
            }
        };
        card.setTag(TAG_VIEW);
        card.setOnApplyWindowInsetsListener((v, insets) -> {
            if (!dismissed && !hiddenForSystemPip && positionInitialized) {
                v.post(() -> {
                    if (!dismissed && !hiddenForSystemPip) applySizeAndClamp(false);
                });
            }
            return insets;
        });
        applyCardChrome(false);
        card.setClipToOutline(true);
        card.setElevation(TwitchUi.dp(activity, 14f));
        card.setClickable(true);

        textureView = new TextureView(activity);
        card.addView(textureView, new FrameLayout.LayoutParams(-1, -1));

        adCoverView = new MultiStreamAdCoverView(activity);
        card.addView(adCoverView, new FrameLayout.LayoutParams(-1, -1));

        // Proportional DanmakuView: lineHeight = getHeight() / style.rows (exact normal PiP ratio).
        danmakuView = new DanmakuView(activity);
        danmakuView.setClickable(false);
        danmakuView.setFocusable(false);
        card.addView(danmakuView, new FrameLayout.LayoutParams(-1, -1));

        loadingBar = new ProgressBar(activity);
        int spinnerSize = TwitchUi.dp(activity, 26f);
        card.addView(loadingBar, new FrameLayout.LayoutParams(spinnerSize, spinnerSize, Gravity.CENTER));

        errorLabel = new TextView(activity);
        errorLabel.setTextColor(Color.WHITE);
        errorLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        errorLabel.setGravity(Gravity.CENTER);
        errorLabel.setPadding(TwitchUi.dp(activity, 8f), TwitchUi.dp(activity, 4f),
                TwitchUi.dp(activity, 8f), TwitchUi.dp(activity, 4f));
        errorLabel.setBackground(TwitchUi.roundedRect(0xCC0E0E10, TwitchUi.dp(activity, 6f), 0, 0));
        errorLabel.setVisibility(View.GONE);
        errorLabel.setOnClickListener(v -> reloadStream());
        card.addView(errorLabel, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

        hudOverlay = new FrameLayout(activity);
        hudOverlay.setBackgroundColor(0x55000000);
        hudOverlay.setVisibility(View.VISIBLE);

        LinearLayout topRow = new LinearLayout(activity);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        topRow.setPadding(TwitchUi.dp(activity, 6f), TwitchUi.dp(activity, 4f),
                TwitchUi.dp(activity, 4f), TwitchUi.dp(activity, 4f));

        titleBadge = new TextView(activity);
        titleBadge.setTextColor(Color.WHITE);
        titleBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        titleBadge.setTypeface(Typeface.DEFAULT_BOLD);
        titleBadge.setSingleLine(true);
        titleBadge.setEllipsize(TextUtils.TruncateAt.END);
        topRow.addView(titleBadge, new LinearLayout.LayoutParams(0, -2, 1f));

        muteBtn = miniChip(activity, "🔇", v -> toggleMute());
        topRow.addView(muteBtn);

        danmakuBtn = miniChip(activity, "弾", v -> {
            danmakuEnabled = !danmakuEnabled;
            applyDanmakuState();
            updateButtons();
            scheduleHudHide();
        });
        topRow.addView(danmakuBtn);

        TextView closeBtn = miniChip(activity, "✕", v -> MultiStreamManager.closePip());
        if (closeBtn.getLayoutParams() instanceof LinearLayout.LayoutParams clp) {
            clp.leftMargin = TwitchUi.dp(activity, 9f);
        }
        topRow.addView(closeBtn);
        hudOverlay.addView(topRow, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        LinearLayout bottomRow = new LinearLayout(activity);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        bottomRow.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        bottomRow.setPadding(TwitchUi.dp(activity, 4f), TwitchUi.dp(activity, 4f),
                TwitchUi.dp(activity, 4f), TwitchUi.dp(activity, 4f));

        sizeBtn = miniChip(activity, SIZE_LABELS[sizeIndex], v -> {
            hasSavedPrePipLayout = false;
            sizeIndex = (sizeIndex + 1) % WIDTH_RATIOS.length;
            currentWidthRatio = WIDTH_RATIOS[sizeIndex];
            applySizeAndClamp(true);
            updateButtons();
            scheduleHudHide();
        });
        bottomRow.addView(sizeBtn);

        TextView qualityBtn = miniChip(activity, "⚙", v -> {
            showQualityPicker();
            scheduleHudHide();
        });
        bottomRow.addView(qualityBtn);

        TextView switchBtn = miniChip(activity, "切替", v -> {
            Activity act = activityRef.get();
            if (act == null || act.isFinishing() || act.isDestroyed() || dismissed) return;
            if (activePickerDialog != null && activePickerDialog.isShowing()) {
                try { activePickerDialog.dismiss(); } catch (Throwable ignored) {}
            }
            Set<String> activeLogins = new HashSet<>();
            activeLogins.add(channelLogin);
            String mainLogin = MultiStreamManager.resolveCurrentMainChannel();
            if (mainLogin != null && !mainLogin.isEmpty()) activeLogins.add(mainLogin);
            activePickerDialog = ChannelPickerSheet.show(act, "サブ小窓の配信を変更",
                    activeLogins,
                    (newLogin, newDisplay) -> switchChannel(newLogin, newDisplay));
        });
        bottomRow.addView(switchBtn);

        TextView expandBtn = miniChip(activity, "⊞ 拡大", v -> {
            Activity act = activityRef.get();
            if (act != null) {
                MultiStreamManager.expandPipToMultiView(act, channelLogin, displayName);
            }
        });
        expandBtn.setBackground(TwitchUi.roundedRect(0xCC9147FF, TwitchUi.dp(activity, 4f), 0, 0));
        bottomRow.addView(expandBtn);

        hudOverlay.addView(bottomRow, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        card.addView(hudOverlay, new FrameLayout.LayoutParams(-1, -1));

        setupScaleDetector(activity);

        player = new MultiStreamPlayer(activity, new MultiStreamPlayer.Listener() {
            @Override
            public void onStateChanged(boolean loading, String errorMessage) {
                if (dismissed) return;
                loadingBar.setVisibility(loading ? View.VISIBLE : View.GONE);
                if (!loading && errorMessage == null) {
                    textureView.setAlpha(1f);
                }
                if (errorMessage != null) {
                    errorLabel.setText(errorMessage + "\nタップで再読込");
                    errorLabel.setVisibility(View.VISIBLE);
                } else {
                    errorLabel.setVisibility(View.GONE);
                }
            }

            @Override
            public void onQualityChanged(String qualityLabel) {
                if (!dismissed) updateTitleBadge();
            }

            @Override
            public void onStreamReloadRequested() {
                if (!dismissed) reloadStream();
            }
        });
        player.setMuted(true);
        player.attachTextureView(textureView);

        ircClient = new MultiStreamIrcClient(activity, (channel, comment) -> {
            if (!dismissed && !hiddenForSystemPip && danmakuEnabled
                    && channel != null && channel.equalsIgnoreCase(channelLogin)) {
                danmakuView.addComment(comment);
            }
        });

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(0, 0, Gravity.TOP | Gravity.LEFT);
        decor.addView(card, lp);
        applySizeAndClamp(false);
        updateTitleBadge();
        updateButtons();
        applyDanmakuState();

        decorLayoutListener = (v, l, t, r, b, ol, ot, or, ob) -> {
            if (dismissed) return;
            syncSystemPipVisibility();
            if (hiddenForSystemPip) return;
            if (hasSavedPrePipLayout) {
                restorePrePipLayoutIfReady();
                return;
            }
            int newW = r - l;
            int newH = b - t;
            int oldW = or - ol;
            int oldH = ob - ot;
            if (newW != oldW || newH != oldH) {
                applySizeUsingRelativeRatio(newW, newH);
            }
        };
        decor.addOnLayoutChangeListener(decorLayoutListener);
        syncSystemPipVisibility();

        reloadStream();
        ircClient.joinChannel(channelLogin);
        scheduleHudHide();
    }

    String getChannelLogin() {
        return channelLogin;
    }

    String getDisplayName() {
        return displayName;
    }

    boolean isShowing() {
        return !dismissed && card.getParent() == decor;
    }

    boolean belongsTo(Activity activity) {
        return activity != null && activityRef.get() == activity;
    }

    void switchChannel(String newLogin, String newDisplay) {
        if (dismissed || newLogin == null || newLogin.isEmpty()) return;
        this.channelLogin = newLogin;
        this.displayName = newDisplay != null && !newDisplay.isEmpty() ? newDisplay : newLogin;
        textureView.setAlpha(0f);
        danmakuView.clear();
        updateTitleBadge();
        reloadStream();
        ircClient.joinChannel(channelLogin);
        showHud();
    }

    void onHostActivityPaused() {
        if (dismissed) return;
        syncSystemPipVisibility();
        main.removeCallbacks(pipSyncRunnable);
        main.post(pipSyncRunnable);
        main.postDelayed(pipSyncRunnable, 120L);
    }

    void pause() {
        if (dismissed) return;
        lifecyclePaused = true;
        player.pause();
        danmakuView.setPaused(true);
        syncSystemPipVisibility();
        main.removeCallbacks(pipSyncRunnable);
        main.post(pipSyncRunnable);
        main.postDelayed(pipSyncRunnable, 120L);
    }

    void resume() {
        if (dismissed) return;
        lifecyclePaused = false;
        syncSystemPipVisibility();
        main.removeCallbacks(pipSyncRunnable);
        main.post(pipSyncRunnable);
        if (!hiddenForSystemPip) {
            player.resume();
            danmakuView.setPaused(!danmakuEnabled);
        }
    }

    void dismiss() {
        if (dismissed) return;
        dismissed = true;
        main.removeCallbacks(hideHudRunnable);
        main.removeCallbacks(clearAdCoverRunnable);
        main.removeCallbacks(pipSyncRunnable);
        if (activePickerDialog != null) {
            try { if (activePickerDialog.isShowing()) activePickerDialog.dismiss(); } catch (Throwable ignored) {}
            activePickerDialog = null;
        }
        if (activeQualityDialog != null) {
            try { if (activeQualityDialog.isShowing()) activeQualityDialog.dismiss(); } catch (Throwable ignored) {}
            activeQualityDialog = null;
        }
        releaseProxySession();
        try { decor.removeOnLayoutChangeListener(decorLayoutListener); } catch (Throwable ignored) {}
        player.release();
        ircClient.disconnect();
        danmakuView.clear();
        try { decor.removeView(card); } catch (Throwable ignored) {}
    }

    private boolean isActivityInSystemPip() {
        Activity act = activityRef.get();
        return act != null && !act.isDestroyed() && act.isInPictureInPictureMode();
    }

    private void syncSystemPipVisibility() {
        if (dismissed) return;
        boolean inSystemPip = isActivityInSystemPip();
        if (inSystemPip && !hiddenForSystemPip) {
            enterSystemPipHidden();
        } else if (!inSystemPip && hiddenForSystemPip) {
            exitSystemPipHidden();
        }
    }

    private void enterSystemPipHidden() {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
        if (lp != null && positionInitialized && !hasSavedPrePipLayout) {
            savedPrePipLeft = lp.leftMargin;
            savedPrePipTop = lp.topMargin;
            savedPrePipWidthRatio = currentWidthRatio;
            hasSavedPrePipLayout = true;
        }
        hiddenForSystemPip = true;
        card.setVisibility(View.GONE);
        player.pause();
        danmakuView.setPaused(true);
    }

    private void exitSystemPipHidden() {
        hiddenForSystemPip = false;
        card.setVisibility(View.VISIBLE);
        restorePrePipLayoutIfReady();
        if (!lifecyclePaused) {
            player.resume();
            danmakuView.setPaused(!danmakuEnabled);
        }
    }

    private void restorePrePipLayoutIfReady() {
        if (!hasSavedPrePipLayout) {
            applySizeAndClamp(false);
            return;
        }
        int dw = decor.getWidth();
        int dh = decor.getHeight();
        int minAppDim = TwitchUi.dp(decor.getContext(), 280f);
        boolean fullSizeRestored = dw >= minAppDim && dh >= minAppDim;

        currentWidthRatio = savedPrePipWidthRatio;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
        if (lp != null) {
            lp.leftMargin = savedPrePipLeft;
            lp.topMargin = savedPrePipTop;
        }
        applySizeAndClamp(false);
        updateButtons();
        if (fullSizeRestored) {
            hasSavedPrePipLayout = false;
        }
    }

    private void reloadStream() {
        if (dismissed) return;
        Activity act = activityRef.get();
        if (act == null) return;
        final int gen = ++loadGeneration;
        releaseProxySession();
        loadingBar.setVisibility(View.VISIBLE);
        errorLabel.setVisibility(View.GONE);
        String targetLogin = channelLogin;
        Context appCtx = act.getApplicationContext();
        KizuRuntime.ioExecutor().execute(() -> {
            MultiStreamApi.StreamLoadResult res = MultiStreamApi.fetchStreamUri(appCtx, targetLogin);
            if (dismissed) {
                MultiStreamHlsProxy.getInstance().unregisterSession(res.proxySessionId);
                return;
            }
            boolean posted = main.post(() -> {
                if (dismissed || gen != loadGeneration || !targetLogin.equals(channelLogin)) {
                    MultiStreamHlsProxy.getInstance().unregisterSession(res.proxySessionId);
                    return;
                }
                if (res.playUri == null) {
                    MultiStreamHlsProxy.getInstance().unregisterSession(res.proxySessionId);
                    loadingBar.setVisibility(View.GONE);
                    errorLabel.setText((res.error != null ? res.error : "読み込み失敗") + "\nタップで再読込");
                    errorLabel.setVisibility(View.VISIBLE);
                    return;
                }
                proxySessionId = res.proxySessionId;
                if (proxySessionId != null) {
                    MultiStreamHlsProxy.getInstance().setAdStateListener(proxySessionId,
                            new MultiStreamHlsProxy.AdStateListener() {
                                @Override
                                public void onAdStateChanged(MultiStreamHlsProxy.AdState state, float remainingSeconds) {
                                    if (gen == loadGeneration) {
                                        MultiStreamPipOverlay.this.onAdStateChanged(state, remainingSeconds);
                                    }
                                }

                                @Override
                                public void onSwapStreamUri(android.net.Uri nextPlayUri) {
                                    if (!dismissed && gen == loadGeneration && nextPlayUri != null) {
                                        player.load(nextPlayUri, res.directUsherUri, 480);
                                    }
                                }
                            });
                }
                player.load(res.playUri, res.directUsherUri, 480);
            });
            if (!posted) {
                MultiStreamHlsProxy.getInstance().unregisterSession(res.proxySessionId);
            }
        });
    }

    private void releaseProxySession() {
        main.removeCallbacks(clearAdCoverRunnable);
        if (proxySessionId != null) {
            MultiStreamHlsProxy.getInstance().unregisterSession(proxySessionId);
            proxySessionId = null;
        }
        adSwappedToBackup = false;
        adCoverView.hideAdCover();
        if (player != null) {
            player.setAdMuted(false);
        }
    }

    private void onAdStateChanged(MultiStreamHlsProxy.AdState state, float remainingSeconds) {
        if (dismissed) return;
        if (state == MultiStreamHlsProxy.AdState.AD_BLOCKED_COVER) {
            main.removeCallbacks(clearAdCoverRunnable);
            adSwappedToBackup = false;
            player.setAdMuted(true);
            adCoverView.showAdCover(remainingSeconds);
            updateTitleBadge();
        } else if (state == MultiStreamHlsProxy.AdState.SWAPPED_TO_BACKUP) {
            main.removeCallbacks(clearAdCoverRunnable);
            adSwappedToBackup = true;
            player.setAdMuted(false);
            adCoverView.hideAdCover();
            updateTitleBadge();
        } else {
            adSwappedToBackup = false;
            updateTitleBadge();
            if (adCoverView.getVisibility() == View.VISIBLE) {
                main.removeCallbacks(clearAdCoverRunnable);
                main.postDelayed(clearAdCoverRunnable, 1200L);
            } else {
                player.setAdMuted(false);
            }
        }
    }

    private void clearAdCoverNow() {
        adCoverView.hideAdCover();
        if (player != null) {
            player.setAdMuted(false);
        }
    }

    private void toggleMute() {
        if (dismissed || player == null) return;
        player.setMuted(!player.isMuted());
        updateButtons();
        scheduleHudHide();
    }

    private void showQualityPicker() {
        Activity act = activityRef.get();
        if (act == null || act.isFinishing() || act.isDestroyed() || dismissed) return;
        List<String> labels = player.getQualityLabels();
        if (labels.isEmpty()) return;
        String[] items = labels.toArray(new String[0]);
        if (activeQualityDialog != null && activeQualityDialog.isShowing()) {
            try { activeQualityDialog.dismiss(); } catch (Throwable ignored) {}
        }
        Dialog dlg = SettingsUi.dialog(act)
                .setTitle("サブ小窓の画質 (" + displayName + ")")
                .setItems(items, (dialog, which) -> player.selectQuality(which))
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        activeQualityDialog = dlg;
        try {
            dlg.show();
        } catch (WindowManager.BadTokenException ignored) {
            activeQualityDialog = null;
        }
    }

    private void applyDanmakuState() {
        danmakuView.setVisibility(danmakuEnabled ? View.VISIBLE : View.INVISIBLE);
        danmakuView.setPaused(!danmakuEnabled);
        if (!danmakuEnabled) danmakuView.clear();
    }

    private void updateTitleBadge() {
        String suffix = adSwappedToBackup ? " · 🛡" : "";
        titleBadge.setText("● " + displayName + " · " + player.getCurrentQualityLabel() + suffix);
    }

    private void updateButtons() {
        boolean muted = player == null || player.isMuted();
        muteBtn.setText(muted ? "🔇" : "🔊");
        muteBtn.setBackground(TwitchUi.roundedRect(
                muted ? 0xAA18181B : 0xCC9147FF,
                TwitchUi.dp(decor.getContext(), 5f), 0, 0));
        danmakuBtn.setTextColor(danmakuEnabled ? 0xFFBF94FF : 0xAAFFFFFF);
        sizeBtn.setText(labelForRatio(currentWidthRatio));
        applyCardChrome(lastFullWidthVisual);
    }

    private static String labelForRatio(float ratio) {
        if (ratio >= 0.94f) return SIZE_LABELS[3];
        if (ratio >= 0.68f) return SIZE_LABELS[2];
        if (ratio >= 0.48f) return SIZE_LABELS[1];
        return SIZE_LABELS[0];
    }

    private void applyCardChrome(boolean fullWidth) {
        boolean unmuted = player != null && !player.isMuted();
        if (positionInitialized && lastFullWidthVisual == fullWidth && lastUnmutedVisual == unmuted) return;
        lastFullWidthVisual = fullWidth;
        lastUnmutedVisual = unmuted;
        Context c = decor.getContext();
        float radius = fullWidth ? 0f : TwitchUi.dp(c, 10f);
        int stroke = fullWidth
                ? Math.max(1, TwitchUi.dp(c, 1f))
                : Math.max(1, TwitchUi.dp(c, unmuted ? 2f : 1.25f));
        int borderColor = unmuted ? 0xFFA970FF : 0xFF3E3E48;
        card.setBackground(TwitchUi.roundedRect(0xFF0E0E10, radius, stroke, borderColor));
    }

    private void showHud() {
        hudOverlay.setVisibility(View.VISIBLE);
        scheduleHudHide();
    }

    private void hideHud() {
        if (!dismissed) hudOverlay.setVisibility(View.GONE);
    }

    private void scheduleHudHide() {
        main.removeCallbacks(hideHudRunnable);
        main.postDelayed(hideHudRunnable, HUD_AUTO_HIDE_MS);
    }

    private int parentWidth() {
        int w = decor.getWidth();
        return w > 0 ? w : decor.getResources().getDisplayMetrics().widthPixels;
    }

    private int parentHeight() {
        int h = decor.getHeight();
        return h > 0 ? h : decor.getResources().getDisplayMetrics().heightPixels;
    }

    @SuppressWarnings("deprecation")
    private int[] resolveSafeInsets(boolean fullWidth) {
        Context ctx = decor.getContext();
        int minPad = fullWidth ? 0 : TwitchUi.dp(ctx, 6f);
        int left = minPad;
        int right = minPad;
        int top = TwitchUi.dp(ctx, 28f);
        int bottom = TwitchUi.dp(ctx, 24f);
        WindowInsets wi = decor.getRootWindowInsets();
        if (wi != null) {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets sys = wi.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                left = Math.max(left, sys.left + minPad);
                right = Math.max(right, sys.right + minPad);
                top = Math.max(top, sys.top + TwitchUi.dp(ctx, 4f));
                bottom = Math.max(bottom, sys.bottom + TwitchUi.dp(ctx, 4f));
            } else {
                left = Math.max(left, wi.getSystemWindowInsetLeft() + minPad);
                right = Math.max(right, wi.getSystemWindowInsetRight() + minPad);
                top = Math.max(top, wi.getSystemWindowInsetTop() + TwitchUi.dp(ctx, 4f));
                bottom = Math.max(bottom, wi.getSystemWindowInsetBottom() + TwitchUi.dp(ctx, 4f));
                if (Build.VERSION.SDK_INT >= 28) {
                    DisplayCutout cutout = wi.getDisplayCutout();
                    if (cutout != null) {
                        left = Math.max(left, cutout.getSafeInsetLeft() + minPad);
                        right = Math.max(right, cutout.getSafeInsetRight() + minPad);
                        top = Math.max(top, cutout.getSafeInsetTop() + TwitchUi.dp(ctx, 4f));
                        bottom = Math.max(bottom, cutout.getSafeInsetBottom() + TwitchUi.dp(ctx, 4f));
                    }
                }
            }
        }
        return new int[]{left, top, right, bottom};
    }

    private void applySizeAndClamp(boolean preserveCenter) {
        int parentW = parentWidth();
        int parentH = parentHeight();
        Context ctx = decor.getContext();
        int minW = TwitchUi.dp(ctx, 128f);
        int[] prelim = resolveSafeInsets(false);
        int availFullW = Math.max(minW, parentW - (prelim[0] - TwitchUi.dp(ctx, 6f)) - (prelim[2] - TwitchUi.dp(ctx, 6f)));

        int w = Math.max(minW, Math.min(availFullW, Math.round(availFullW * currentWidthRatio)));
        boolean fullWidth = w >= availFullW - TwitchUi.dp(ctx, 8f);
        int[] safe = resolveSafeInsets(fullWidth);
        int leftSafe = safe[0], topSafe = safe[1], rightSafe = safe[2], bottomSafe = safe[3];
        int maxW = Math.max(minW, parentW - leftSafe - rightSafe);
        int maxH = Math.max(TwitchUi.dp(ctx, 72f), parentH - topSafe - bottomSafe);

        if (fullWidth) {
            w = maxW;
        } else {
            w = Math.min(w, maxW);
        }
        int h = Math.round(w * 9f / 16f);
        if (h > maxH) {
            h = maxH;
            w = Math.max(minW, Math.min(maxW, Math.round(h * 16f / 9f)));
        }

        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
        int oldCx = lp.leftMargin + lp.width / 2;
        int oldCy = lp.topMargin + lp.height / 2;

        lp.width = w;
        lp.height = h;
        if (!positionInitialized) {
            positionInitialized = true;
            lp.leftMargin = Math.max(leftSafe, parentW - rightSafe - w);
            lp.topMargin = Math.max(topSafe, Math.round(parentH * 0.34f));
        } else if (preserveCenter) {
            lp.leftMargin = oldCx - w / 2;
            lp.topMargin = oldCy - h / 2;
        }
        lp.leftMargin = Math.max(leftSafe, Math.min(Math.max(leftSafe, parentW - rightSafe - w), lp.leftMargin));
        lp.topMargin = Math.max(topSafe, Math.min(Math.max(topSafe, parentH - bottomSafe - h), lp.topMargin));
        rememberRelativeRatios(parentW, parentH, lp);
        applyCardChrome(fullWidth);
        card.setLayoutParams(lp);
    }

    private void applySizeUsingRelativeRatio(int parentW, int parentH) {
        if (parentW <= 0 || parentH <= 0) return;
        Context ctx = decor.getContext();
        int minW = TwitchUi.dp(ctx, 128f);
        int[] prelim = resolveSafeInsets(false);
        int availFullW = Math.max(minW, parentW - (prelim[0] - TwitchUi.dp(ctx, 6f)) - (prelim[2] - TwitchUi.dp(ctx, 6f)));

        int w = Math.max(minW, Math.min(availFullW, Math.round(availFullW * currentWidthRatio)));
        boolean fullWidth = w >= availFullW - TwitchUi.dp(ctx, 8f);
        int[] safe = resolveSafeInsets(fullWidth);
        int leftSafe = safe[0], topSafe = safe[1], rightSafe = safe[2], bottomSafe = safe[3];
        int maxW = Math.max(minW, parentW - leftSafe - rightSafe);
        int maxH = Math.max(TwitchUi.dp(ctx, 72f), parentH - topSafe - bottomSafe);

        w = fullWidth ? maxW : Math.min(w, maxW);
        int h = Math.round(w * 9f / 16f);
        if (h > maxH) {
            h = maxH;
            w = Math.max(minW, Math.min(maxW, Math.round(h * 16f / 9f)));
        }

        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
        lp.width = w;
        lp.height = h;
        int targetCx = Math.round(parentW * centerXRatio);
        int targetCy = Math.round(parentH * centerYRatio);
        lp.leftMargin = Math.max(leftSafe, Math.min(Math.max(leftSafe, parentW - rightSafe - w), targetCx - w / 2));
        lp.topMargin = Math.max(topSafe, Math.min(Math.max(topSafe, parentH - bottomSafe - h), targetCy - h / 2));
        applyCardChrome(fullWidth);
        card.setLayoutParams(lp);
    }

    private void rememberRelativeRatios(int parentW, int parentH, FrameLayout.LayoutParams lp) {
        if (parentW > 0 && parentH > 0 && lp != null && lp.width > 0 && lp.height > 0) {
            centerXRatio = Math.max(0f, Math.min(1f, (lp.leftMargin + lp.width * 0.5f) / parentW));
            centerYRatio = Math.max(0f, Math.min(1f, (lp.topMargin + lp.height * 0.5f) / parentH));
        }
    }

    private void setupScaleDetector(Context ctx) {
        scaleDetector = new ScaleGestureDetector(
                ctx,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScaleBegin(ScaleGestureDetector detector) {
                        hasSavedPrePipLayout = false;
                        touchPinched = true;
                        touchDragging = false;
                        return true;
                    }

                    @Override
                    public boolean onScale(ScaleGestureDetector detector) {
                        float factor = detector.getScaleFactor();
                        if (Float.isNaN(factor) || Float.isInfinite(factor) || factor <= 0f) return false;
                        int parentW = parentWidth();
                        int parentH = parentHeight();
                        int minW = TwitchUi.dp(ctx, 128f);
                        int[] prelim = resolveSafeInsets(false);
                        int availFullW = Math.max(minW,
                                parentW - (prelim[0] - TwitchUi.dp(ctx, 6f)) - (prelim[2] - TwitchUi.dp(ctx, 6f)));

                        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
                        int cx = lp.leftMargin + lp.width / 2;
                        int cy = lp.topMargin + lp.height / 2;

                        int nextW = Math.max(minW, Math.min(availFullW, Math.round(lp.width * factor)));
                        boolean fullWidth = nextW >= availFullW - TwitchUi.dp(ctx, 8f);
                        int[] safe = resolveSafeInsets(fullWidth);
                        int leftSafe = safe[0], topSafe = safe[1], rightSafe = safe[2], bottomSafe = safe[3];
                        int maxW = Math.max(minW, parentW - leftSafe - rightSafe);
                        int maxH = Math.max(TwitchUi.dp(ctx, 72f), parentH - topSafe - bottomSafe);

                        nextW = fullWidth ? maxW : Math.min(nextW, maxW);
                        int nextH = Math.round(nextW * 9f / 16f);
                        if (nextH > maxH) {
                            nextH = maxH;
                            nextW = Math.max(minW, Math.min(maxW, Math.round(nextH * 16f / 9f)));
                        }

                        lp.width = nextW;
                        lp.height = nextH;
                        lp.leftMargin = Math.max(leftSafe, Math.min(
                                Math.max(leftSafe, parentW - rightSafe - nextW),
                                cx - nextW / 2));
                        lp.topMargin = Math.max(topSafe, Math.min(
                                Math.max(topSafe, parentH - bottomSafe - nextH),
                                cy - nextH / 2));
                        currentWidthRatio = Math.max(0.25f, Math.min(1f, nextW / (float) Math.max(1, availFullW)));
                        rememberRelativeRatios(parentW, parentH, lp);
                        applyCardChrome(fullWidth);
                        card.setLayoutParams(lp);
                        sizeBtn.setText(labelForRatio(currentWidthRatio));
                        return true;
                    }
                });
    }

    private boolean handleInterceptTouch(MotionEvent event) {
        if (scaleDetector != null && event.getPointerCount() > 1) {
            scaleDetector.onTouchEvent(event);
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touchDownRaw[0] = event.getRawX();
                touchDownRaw[1] = event.getRawY();
                if (lp != null) {
                    touchStartMargin[0] = lp.leftMargin;
                    touchStartMargin[1] = lp.topMargin;
                }
                touchDragging = false;
                touchPinched = false;
                return false;
            case MotionEvent.ACTION_POINTER_DOWN:
                hasSavedPrePipLayout = false;
                touchPinched = true;
                touchDragging = false;
                return true;
            case MotionEvent.ACTION_MOVE:
                if (touchPinched || touchDragging || event.getPointerCount() > 1) {
                    return true;
                }
                float dx = event.getRawX() - touchDownRaw[0];
                float dy = event.getRawY() - touchDownRaw[1];
                if (Math.hypot(dx, dy) > touchSlop) {
                    hasSavedPrePipLayout = false;
                    touchDragging = true;
                    return true;
                }
                return false;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                touchDragging = false;
                touchPinched = false;
                return false;
            default:
                return false;
        }
    }

    private boolean handleCardTouch(MotionEvent event) {
        if (scaleDetector != null) {
            scaleDetector.onTouchEvent(event);
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
        if (lp == null) return false;
        Context ctx = decor.getContext();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touchDownRaw[0] = event.getRawX();
                touchDownRaw[1] = event.getRawY();
                touchStartMargin[0] = lp.leftMargin;
                touchStartMargin[1] = lp.topMargin;
                touchDragging = false;
                touchPinched = false;
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                touchPinched = true;
                touchDragging = false;
                return true;
            case MotionEvent.ACTION_MOVE:
                if ((scaleDetector != null && scaleDetector.isInProgress()) || event.getPointerCount() > 1) {
                    touchPinched = true;
                    return true;
                }
                if (touchPinched) return true;
                float dx = event.getRawX() - touchDownRaw[0];
                float dy = event.getRawY() - touchDownRaw[1];
                if (!touchDragging && Math.hypot(dx, dy) > touchSlop) {
                    hasSavedPrePipLayout = false;
                    touchDragging = true;
                }
                if (touchDragging) {
                    int parentW = parentWidth();
                    int parentH = parentHeight();
                    int[] safe = resolveSafeInsets(lastFullWidthVisual);
                    int leftSafe = safe[0], topSafe = safe[1], rightSafe = safe[2], bottomSafe = safe[3];
                    lp.leftMargin = Math.max(leftSafe, Math.min(
                            Math.max(leftSafe, parentW - rightSafe - lp.width),
                            Math.round(touchStartMargin[0] + dx)));
                    lp.topMargin = Math.max(topSafe, Math.min(
                            Math.max(topSafe, parentH - bottomSafe - lp.height),
                            Math.round(touchStartMargin[1] + dy)));
                    rememberRelativeRatios(parentW, parentH, lp);
                    card.setLayoutParams(lp);
                }
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                if (event.getPointerCount() == 2) {
                    int keepIdx = event.getActionIndex() == 0 ? 1 : 0;
                    touchDownRaw[0] = event.getX(keepIdx) + card.getLeft();
                    touchDownRaw[1] = event.getY(keepIdx) + card.getTop();
                    touchStartMargin[0] = lp.leftMargin;
                    touchStartMargin[1] = lp.topMargin;
                }
                return true;
            case MotionEvent.ACTION_UP:
                if (!touchDragging && !touchPinched) {
                    if (hudOverlay.getVisibility() == View.VISIBLE) {
                        hideHud();
                    } else {
                        showHud();
                    }
                }
                touchDragging = false;
                touchPinched = false;
                return true;
            case MotionEvent.ACTION_CANCEL:
                touchDragging = false;
                touchPinched = false;
                return true;
            default:
                return false;
        }
    }

    private static TextView miniChip(Context c, String label, View.OnClickListener onClick) {
        TextView tv = new TextView(c);
        tv.setText(label);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setMinimumWidth(TwitchUi.dp(c, 30f));
        tv.setMinimumHeight(TwitchUi.dp(c, 28f));
        tv.setPadding(TwitchUi.dp(c, 7f), TwitchUi.dp(c, 4.5f), TwitchUi.dp(c, 7f), TwitchUi.dp(c, 4.5f));
        tv.setBackground(TwitchUi.roundedRect(0xAA18181B, TwitchUi.dp(c, 5f), 0, 0));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.leftMargin = TwitchUi.dp(c, 4f);
        tv.setLayoutParams(lp);
        tv.setClickable(true);
        tv.setFocusable(true);
        tv.setOnClickListener(onClick);
        return tv;
    }
}
