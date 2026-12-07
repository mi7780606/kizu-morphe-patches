package app.morphe.extension.player;

import android.app.Activity;
import android.app.PictureInPictureParams;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import app.morphe.extension.Utils;
import app.morphe.extension.ads.BlockAdsPatch;
import app.morphe.extension.multistream.AdBypassOverlayPlayer;
import app.morphe.extension.multistream.MultiStreamManager;
import app.morphe.extension.settings.TwitchUi;

/**
 * Unifies both the in-player Audio-Only button and the Android PiP Audio-Only action button onto
 * Twitch 31.3.1's own native Audio-Only mode ({@code Lxst.AUDIO_AND_CHAT} + {@code TwitchPlaybackService}),
 * while ensuring:
 * <ol>
 *   <li>Switching to Audio-Only from PiP closes the PiP window without interrupting Twitch's
 *       native background audio (even if Twitch's background audio pref is not set to Always).</li>
 *   <li>Reopening the Twitch app returns directly to the expanded stream page the user was
 *       listening to.</li>
 * </ol>
 */
public final class NativeAudioModeController {
    private static final String TAG = "KizuNativeAudio";
    private static final String VIEWER_LANDING_ACTIVITY_CLASS =
            "tv.twitch.android.feature.viewer.landing.ViewerLandingActivity";
    private static final long BG_AUDIO_HANDOFF_GRACE_MS = 8_000L;
    private static final long PIP_MOVE_BACK_DELAY_MS = 180L;
    private static final long VERTICAL_HANDOFF_POLL_MS = 40L;
    private static final long VERTICAL_HANDOFF_MAX_WAIT_MS = 640L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<Runnable> STATE_LISTENERS = new CopyOnWriteArrayList<>();
    private static final ThreadLocal<Boolean> INTERNAL_MODE_SWITCH = new ThreadLocal<>();
    private static final AtomicInteger PIP_HANDOFF_GEN = new AtomicInteger();

    private static volatile WeakReference<Object> lastModeControllerRef = new WeakReference<>(null);
    private static volatile WeakReference<Object> lastTheatrePresenterRef = new WeakReference<>(null);
    private static volatile WeakReference<Object> lastLegacyPresenterRef = new WeakReference<>(null);
    private static volatile WeakReference<Object> lastVerticalFragmentRef = new WeakReference<>(null);

    private static volatile String lastKnownModeName = "";
    private static volatile boolean lastActiveWasVertical;
    private static volatile boolean lastSwitchNavigatedFromVertical;
    private static volatile long forceNativeBgAudioUntilMs;
    private static volatile long pipToAudioHandoffUntilMs;
    private static volatile boolean pendingReopenListeningStream;
    private static volatile Object savedListeningPlayable;
    private static volatile String savedListeningChannelLogin;

    private NativeAudioModeController() {}

    // ---- Bytecode Registration Hooks (verified Twitch 31.3.1 symbols) ----

    /** Hooked at exit of {@code Lbtt;-><init>(...)V}. */
    public static void registerModeController(Object lbtt) {
        if (lbtt == null) return;
        lastActiveWasVertical = false;
        lastModeControllerRef = new WeakReference<>(lbtt);
        syncCachedModeName(lbtt);
    }

    /** Hooked at exit of {@code Lqs30;-><init>(...)V} (Classic TheatreModeFragment presenter). */
    public static void registerTheatrePresenter(Object lqs30) {
        if (lqs30 == null) return;
        lastActiveWasVertical = false;
        lastTheatrePresenterRef = new WeakReference<>(lqs30);
        Object modeCtrl = readField(lqs30, "B");
        if (modeCtrl != null) {
            lastModeControllerRef = new WeakReference<>(modeCtrl);
            syncCachedModeName(modeCtrl);
        }
    }

    /** Hooked at entry of {@code Lqs30;->onDestroy()V} so stale presenters are never reused. */
    public static void unregisterTheatrePresenter(Object lqs30) {
        if (lqs30 != null && lastTheatrePresenterRef.get() == lqs30) {
            Object modeCtrl = readField(lqs30, "B");
            lastTheatrePresenterRef = new WeakReference<>(null);
            if (modeCtrl == null || lastModeControllerRef.get() == modeCtrl) {
                lastModeControllerRef = new WeakReference<>(null);
                lastKnownModeName = "";
            }
            NetworkQualityManager.onPlayerClosed();
        }
    }

    /** Hooked at exit of {@code Lypt;-><init>(...)V} (VOD Lu090 / Clip Lg38 presenter). */
    public static void registerLegacyPresenter(Object lypt) {
        if (lypt == null) return;
        lastActiveWasVertical = false;
        lastLegacyPresenterRef = new WeakReference<>(lypt);
        Object modeCtrl = readField(lypt, "R");
        if (modeCtrl != null) {
            lastModeControllerRef = new WeakReference<>(modeCtrl);
            syncCachedModeName(modeCtrl);
        }
    }

    /** Hooked at exit of {@code VerticalTheatreFragment;->onViewCreated(View, Bundle)V}. */
    public static void registerVerticalFragment(Object verticalFrag) {
        if (verticalFrag == null) return;
        lastActiveWasVertical = true;
        lastVerticalFragmentRef = new WeakReference<>(verticalFrag);
    }

    /** Hooked at entry of {@code Lbtt;->e(Lxst;)V} so UI buttons stay synced with Twitch's own gear menu. */
    public static void onModeChanged(Object lbtt, Object xstMode) {
        if (lbtt != null) {
            lastModeControllerRef = new WeakReference<>(lbtt);
        }
        if (xstMode != null) {
            String prevMode = lastKnownModeName;
            String modeName = xstMode.toString();
            lastKnownModeName = modeName;
            boolean wasAudio = "AUDIO_AND_CHAT".equals(prevMode)
                    || "MINIMIZED_AUDIO_ONLY".equals(prevMode);
            if (wasAudio && "VIDEO_AND_CHAT".equals(modeName)) {
                try { NetworkQualityManager.onNativeAudioOnlyExited(); } catch (Throwable ignored) {}
            }
            if ("VIDEO_AND_CHAT".equals(modeName)) {
                boolean allowClear = isInternalModeSwitch()
                        || (SystemClock.uptimeMillis() >= pipToAudioHandoffUntilMs
                                && Utils.isAppInForeground()
                                && !isCurrentActivityInPip());
                if (allowClear) {
                    forceNativeBgAudioUntilMs = 0L;
                    pipToAudioHandoffUntilMs = 0L;
                    pendingReopenListeningStream = false;
                    savedListeningPlayable = null;
                    savedListeningChannelLogin = null;
                }
            }
            notifyStateListeners();
        }
    }

    /**
     * Hooked at entry of {@code Lrpx;->c1(Z)V} ({@code RxNativePipPresenter.onPictureInPictureModeChanged}):
     * when exiting PiP ({@code isInPictureInPictureMode == false}), Twitch unconditionally emits
     * {@code Lxst.VIDEO_AND_CHAT} to {@code Lbtt}, which otherwise overwrites {@code AUDIO_AND_CHAT}
     * during our PiP -> Audio-Only handoff and clears our reopen guard right before
     * {@code ViewerLandingActivity.onPictureInPictureModeChanged} finishes (leaving {@code Q2 = true}
     * so the next {@code onStart()} immediately removes {@code TheatreModeFragment}).
     */
    public static boolean shouldSuppressPipExitVideoModeReset(boolean isInPictureInPictureMode) {
        return !isInPictureInPictureMode && shouldKeepStreamOnReopen();
    }

    /**
     * Hooked at entry of {@code Ll7o;->x()Z}: allows Twitch's native {@code TwitchPlaybackService}
     * to keep playing in the background while in native Audio-Only mode or during a PiP -> Audio-Only
     * transition, even without headphones plugged in.
     */
    public static boolean shouldForceNativeBackgroundAudio() {
        if (SystemClock.uptimeMillis() < forceNativeBgAudioUntilMs) {
            return true;
        }
        return isNativeAudioOnlyActive();
    }

    /**
     * Hooked at exit of {@code ViewerLandingActivity;->onPictureInPictureModeChanged(Z, Configuration)V}.
     * When PiP closes via {@code moveTaskToBack(true)} after switching to native Audio-Only, Android
     * runs {@code onStop()} ({@code P2 = true}) before {@code onPictureInPictureModeChanged(false)},
     * causing Twitch to set {@code Q2 = true} ("PiP dismissed by user -> remove TheatreModeFragment
     * on next onStart()"). Clear {@code Q2} immediately so the listening stream stays open on reopen.
     */
    public static void onLandingPipModeChanged(Activity activity, boolean isInPictureInPictureMode) {
        if (activity == null || isInPictureInPictureMode) return;
        if (shouldKeepStreamOnReopen()) {
            clearLandingPipDismissFlags(activity);
        }
    }

    /**
     * Hooked at entry of {@code ViewerLandingActivity;->onStart()V} and immediately before Twitch reads
     * {@code ViewerLandingActivity.Q2} and calls {@code Lcal.b(cal, this, theatreFragment, 60)}
     * to remove {@code TheatreModeFragment}.
     */
    public static void onLandingActivityStart(Activity activity) {
        if (activity == null) return;
        if (shouldKeepStreamOnReopen()) {
            clearLandingPipDismissFlags(activity);
        }
    }

    private static boolean shouldKeepStreamOnReopen() {
        long now = SystemClock.uptimeMillis();
        return pendingReopenListeningStream
                || isNativeAudioOnlyActive()
                || now < forceNativeBgAudioUntilMs
                || now < pipToAudioHandoffUntilMs;
    }

    private static boolean isCurrentActivityInPip() {
        if (Build.VERSION.SDK_INT < 26) return false;
        Activity act = Utils.getCurrentActivity();
        if (act == null) return false;
        try {
            return act.isInPictureInPictureMode();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isViewerLandingActivity(Activity activity) {
        if (activity == null) return false;
        Class<?> cls = activity.getClass();
        if (VIEWER_LANDING_ACTIVITY_CLASS.equals(cls.getName())) {
            return true;
        }
        return hasField(cls, "Q2") && hasField(cls, "P2");
    }

    private static boolean hasField(Class<?> cls, String fieldName) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                c.getDeclaredField(fieldName);
                return true;
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable t) {
                return false;
            }
        }
        return false;
    }

    private static void clearLandingPipDismissFlags(Activity activity) {
        if (activity == null) return;
        writeBooleanField(activity, "Q2", false);
        writeBooleanField(activity, "P2", false);
    }

    public static boolean isInternalModeSwitch() {
        return Boolean.TRUE.equals(INTERNAL_MODE_SWITCH.get());
    }

    public static void addStateListener(Runnable listener) {
        if (listener != null) STATE_LISTENERS.addIfAbsent(listener);
    }

    public static void removeStateListener(Runnable listener) {
        if (listener != null) STATE_LISTENERS.remove(listener);
    }

    private static void notifyStateListeners() {
        MAIN.post(() -> {
            for (Runnable r : STATE_LISTENERS) {
                try { r.run(); } catch (Throwable ignored) {}
            }
        });
    }

    // ---- State Inspection ----

    /** Returns true while Twitch's native player is in {@code AUDIO_AND_CHAT} or {@code MINIMIZED_AUDIO_ONLY}. */
    public static boolean isNativeAudioOnlyActive() {
        Object modeCtrl = resolveActiveModeController();
        if (modeCtrl != null) {
            String mode = readCurrentModeName(modeCtrl);
            if (mode != null && !mode.isEmpty()) {
                lastKnownModeName = mode;
                return "AUDIO_AND_CHAT".equals(mode) || "MINIMIZED_AUDIO_ONLY".equals(mode);
            }
        }
        return "AUDIO_AND_CHAT".equals(lastKnownModeName)
                || "MINIMIZED_AUDIO_ONLY".equals(lastKnownModeName);
    }

    /** Returns true when a Classic or Vertical stream/VOD is available to switch into native Audio-Only. */
    public static boolean canSwitchToNativeAudioOnly() {
        if (resolveActiveModeController() != null) return true;
        if (resolveActiveVerticalFragment() != null) return true;
        String live = BlockAdsPatch.getCurrentLiveChannelLogin();
        if (live != null && !live.trim().isEmpty()) return true;
        String bypass = AdBypassOverlayPlayer.getActiveChannelLogin();
        return bypass != null && !bypass.trim().isEmpty();
    }

    // ---- Unified User Actions ----

    /**
     * In-player Audio-Only button handler: toggles Twitch's native {@code AUDIO_AND_CHAT} /
     * {@code VIDEO_AND_CHAT} mode seamlessly.
     */
    public static void toggleInPlayer(View anchorView) {
        Activity activity = anchorView != null
                ? Utils.findActivity(anchorView.getContext())
                : Utils.getCurrentActivity();
        if (activity == null) activity = Utils.getCurrentActivity();

        // Stop any legacy custom BackgroundAudioPlayer session first if one was somehow active.
        if (BackgroundAudioPlayer.isActive()) {
            BackgroundAudioPlayer.stop(true);
            return;
        }

        if (isNativeAudioOnlyActive()) {
            boolean ok = switchToNativeVideoMode(activity);
            if (ok && activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                TwitchUi.showSnackbar(activity, "映像再生に戻しました", null, 2000L);
            }
        } else {
            // Close any active Sub-PiP / Multi-View and Ad-Bypass before entering native Audio-Only.
            try { MultiStreamManager.closeAllForAudioOnly(); } catch (Throwable ignored) {}
            try { AdBypassOverlayPlayer.stopAll(); } catch (Throwable ignored) {}

            captureListeningStream();
            boolean ok = switchToNativeAudioOnlyMode(activity, false);
            if (ok && activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                TwitchUi.showSnackbar(activity, "音声のみモードに切り替えました", null, 2200L);
            } else if (!ok && activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                TwitchUi.showSnackbar(activity, "音声のみモードへの切り替えに失敗しました", null, 2000L);
            }
        }
    }

    /** Exits Twitch's native Audio-Only mode back to video (used when opening Multi-View / Sub-PiP). */
    public static void exitNativeAudioOnly(Activity activity) {
        PIP_HANDOFF_GEN.incrementAndGet();
        forceNativeBgAudioUntilMs = 0L;
        pipToAudioHandoffUntilMs = 0L;
        pendingReopenListeningStream = false;
        savedListeningPlayable = null;
        savedListeningChannelLogin = null;
        if (isNativeAudioOnlyActive()) {
            switchToNativeVideoMode(activity);
        }
    }

    /**
     * Android PiP "音声のみ" {@code RemoteAction} handler:
     * <ol>
     *   <li>Switches Twitch's active player into native {@code AUDIO_AND_CHAT} mode.</li>
     *   <li>Saves the listening stream so reopening Twitch restores that exact stream page.</li>
     *   <li>Disables auto-PiP and moves the task to the back after a short handoff delay so the
     *       PiP window closes while Twitch's native {@code TwitchPlaybackService} keeps playing.</li>
     * </ol>
     */
    public static void enterNativeAudioOnlyFromPip(Activity pipActivity) {
        Activity act = pipActivity != null ? pipActivity : Utils.getCurrentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;

        try { MultiStreamManager.closeAllForAudioOnly(); } catch (Throwable ignored) {}
        try { AdBypassOverlayPlayer.stopAll(); } catch (Throwable ignored) {}

        captureListeningStream();
        final int handoffGen = PIP_HANDOFF_GEN.incrementAndGet();
        final Object prevQs30 = resolveActiveTheatrePresenter();
        long handoffUntil = SystemClock.uptimeMillis() + BG_AUDIO_HANDOFF_GRACE_MS;
        forceNativeBgAudioUntilMs = handoffUntil;
        pipToAudioHandoffUntilMs = handoffUntil;
        pendingReopenListeningStream = true;

        disableAutoPipImmediately(act);

        boolean switched = switchToNativeAudioOnlyMode(act, true);
        boolean navigatedFromVertical = switched && lastSwitchNavigatedFromVertical;
        if (!switched) {
            // Fallback: switch IVS quality directly to audio_only so audio still continues.
            switched = NetworkQualityManager.toggleNativeAudioOnlyDirect(act);
        }

        if (!switched) {
            PIP_HANDOFF_GEN.incrementAndGet();
            forceNativeBgAudioUntilMs = 0L;
            pipToAudioHandoffUntilMs = 0L;
            pendingReopenListeningStream = false;
            savedListeningPlayable = null;
            savedListeningChannelLogin = null;
            try {
                Toast.makeText(act.getApplicationContext(),
                        "音声のみモードに切り替えできませんでした", Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {}
            return;
        }

        try {
            Toast.makeText(act.getApplicationContext(),
                    "音声のみモードに切り替えました", Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {}

        // Give Twitch's mode controller / Vertical->Classic navigation time to commit
        // AUDIO_AND_CHAT while the Activity is still visible in PiP, then close PiP by moving
        // the task to the back (Activity stays alive on the stream page for seamless reopen).
        if (navigatedFromVertical) {
            long deadlineMs = SystemClock.uptimeMillis() + VERTICAL_HANDOFF_MAX_WAIT_MS;
            schedulePipMoveTaskToBack(act, handoffGen, prevQs30, true, deadlineMs, VERTICAL_HANDOFF_POLL_MS);
        } else {
            schedulePipMoveTaskToBack(act, handoffGen, prevQs30, false, 0L, PIP_MOVE_BACK_DELAY_MS);
        }
    }

    private static void schedulePipMoveTaskToBack(
            Activity targetAct,
            int handoffGen,
            Object prevQs30,
            boolean waitForNewTheatrePresenter,
            long deadlineMs,
            long delayMs) {
        MAIN.postDelayed(() -> {
            if (PIP_HANDOFF_GEN.get() != handoffGen) return;
            if (targetAct.isFinishing() || targetAct.isDestroyed()) return;
            if (waitForNewTheatrePresenter && SystemClock.uptimeMillis() < deadlineMs) {
                Object curQs30 = resolveActiveTheatrePresenter();
                if (curQs30 == null || curQs30 == prevQs30) {
                    schedulePipMoveTaskToBack(
                            targetAct, handoffGen, prevQs30, true, deadlineMs, VERTICAL_HANDOFF_POLL_MS);
                    return;
                }
            }
            disableAutoPipImmediately(targetAct);
            prepareTheatrePresenterForBgAudioHandoff();
            try {
                targetAct.moveTaskToBack(true);
            } catch (Throwable t) {
                Log.w(TAG, "moveTaskToBack failed after PiP->NativeAudio transition: " + t.getMessage());
            }
        }, delayMs);
    }

    /**
     * Ensures {@code Lqs30.H0()} ({@code onStop}) will invoke {@code Lkp30.A0()} to hand off to
     * {@code TwitchPlaybackService} even if Android delivers {@code onStop} before Rx processes
     * {@code Lrdt.accept(inPip=false)} (which clears {@code Lqs30.M}).
     */
    private static void prepareTheatrePresenterForBgAudioHandoff() {
        Object qs30 = resolveActiveTheatrePresenter();
        if (qs30 == null) return;
        writeBooleanField(qs30, "M", false);
        writeBooleanField(qs30, "N", true);
    }

    /**
     * Called from {@link Utils} {@code onActivityResumed}: when the user reopens Twitch after
     * switching to native Audio-Only from PiP, ensures the exact stream page they were listening
     * to is open and expanded (never collapsed into a mini-player or lost on Home).
     */
    public static void onActivityResumed(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        // Ignore transient launcher (LandingActivity, noHistory=true) or secondary activities so
        // they never prematurely clear Q2/reopen guards before ViewerLandingActivity starts/resumes.
        if (!isViewerLandingActivity(activity)) return;
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                if (activity.isInPictureInPictureMode()) return;
            } catch (Throwable ignored) {}
        }
        // Cancel any in-flight delayed moveTaskToBack(true) runnable now that ViewerLandingActivity
        // is actively resumed in full-screen foreground.
        PIP_HANDOFF_GEN.incrementAndGet();
        pipToAudioHandoffUntilMs = 0L;
        if (shouldKeepStreamOnReopen()) {
            clearLandingPipDismissFlags(activity);
        }
        if (!pendingReopenListeningStream) return;
        pendingReopenListeningStream = false;

        final Object savedPlayable = savedListeningPlayable;
        final String savedLogin = savedListeningChannelLogin;
        savedListeningPlayable = null;
        savedListeningChannelLogin = null;

        MAIN.postDelayed(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            clearLandingPipDismissFlags(activity);
            Object qs30 = resolveActiveTheatrePresenter();
            if (qs30 != null) {
                Object modeCtrl = readField(qs30, "B");
                String curMode = modeCtrl != null ? readCurrentModeName(modeCtrl) : null;
                // Ensure the reopened stream stays in expanded native AUDIO_AND_CHAT
                // (never collapsed into a mini-player or reset back to VIDEO_AND_CHAT).
                if (modeCtrl != null && !"AUDIO_AND_CHAT".equals(curMode)) {
                    INTERNAL_MODE_SWITCH.set(Boolean.TRUE);
                    try {
                        invokeLbttSetMode(modeCtrl, "AUDIO_AND_CHAT");
                        Object legacyYpt = resolveMatchingLegacyPresenter(modeCtrl);
                        if (legacyYpt != null) {
                            invokeLegacyModeSwitch(legacyYpt, "AUDIO_AND_CHAT", "audio_only");
                        }
                    } finally {
                        INTERNAL_MODE_SWITCH.remove();
                    }
                    invokeNoArg(qs30, "E2"); // expandPlayer()
                } else {
                    // Ensure expanded layout is visible even if drag state was minimized.
                    invokeNoArg(qs30, "E2");
                }
                return;
            }

            // Safety net: if TheatreModeFragment was closed/destroyed while backgrounded,
            // reopen the exact listening stream page via Twitch's navigator (Lo8r) or deep link.
            if (savedPlayable != null && navigateToPlayableViaActivity(activity, savedPlayable)) {
                return;
            }
            if (savedLogin != null && !savedLogin.isEmpty()) {
                try {
                    Intent reopen = new Intent(Intent.ACTION_VIEW,
                            Uri.parse("twitch://stream/" + savedLogin));
                    reopen.setPackage(activity.getPackageName());
                    reopen.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                    activity.startActivity(reopen);
                } catch (Throwable t) {
                    Log.w(TAG, "Fallback stream reopen failed: " + t.getMessage());
                }
            }
        }, 120L);
    }

    // ---- Native Twitch 31.3.1 Switching Internals ----

    private static boolean switchToNativeAudioOnlyMode(Activity activity, boolean fromPip) {
        INTERNAL_MODE_SWITCH.set(Boolean.TRUE);
        lastSwitchNavigatedFromVertical = false;
        try {
            // If Vertical / Compose Theatre was most recently active and is currently attached,
            // prefer Twitch's native Vertical -> Classic AUDIO_AND_CHAT transition first.
            if (lastActiveWasVertical) {
                Object verticalFrag = resolveActiveVerticalFragment();
                if (verticalFrag != null && switchVerticalTheatreToNativeAudioOnly(verticalFrag, activity)) {
                    lastSwitchNavigatedFromVertical = true;
                    lastKnownModeName = "AUDIO_AND_CHAT";
                    notifyStateListeners();
                    return true;
                }
            }

            // 1. Classic Theatre (Live Lltx / VOD Lu090 / TheatreModeFragment Lqs30)
            Object modeCtrl = resolveActiveModeController();
            Object legacyYpt = resolveMatchingLegacyPresenter(modeCtrl);
            if (modeCtrl != null) {
                boolean ok = invokeLbttSetMode(modeCtrl, "AUDIO_AND_CHAT");
                if (legacyYpt != null) {
                    invokeLegacyModeSwitch(legacyYpt, "AUDIO_AND_CHAT", "audio_only");
                    ok = true;
                }
                if (ok) {
                    lastKnownModeName = "AUDIO_AND_CHAT";
                    notifyStateListeners();
                    return true;
                }
            }

            // 2. Vertical / Compose Theatre fallback
            Object verticalFrag = resolveActiveVerticalFragment();
            if (verticalFrag != null && switchVerticalTheatreToNativeAudioOnly(verticalFrag, activity)) {
                lastSwitchNavigatedFromVertical = true;
                lastKnownModeName = "AUDIO_AND_CHAT";
                notifyStateListeners();
                return true;
            }

            return false;
        } finally {
            INTERNAL_MODE_SWITCH.remove();
        }
    }

    private static boolean switchToNativeVideoMode(Activity activity) {
        INTERNAL_MODE_SWITCH.set(Boolean.TRUE);
        try {
            PIP_HANDOFF_GEN.incrementAndGet();
            forceNativeBgAudioUntilMs = 0L;
            pipToAudioHandoffUntilMs = 0L;
            pendingReopenListeningStream = false;
            savedListeningPlayable = null;
            savedListeningChannelLogin = null;

            Object modeCtrl = resolveActiveModeController();
            Object legacyYpt = resolveMatchingLegacyPresenter(modeCtrl);
            if (modeCtrl != null) {
                boolean ok = invokeLbttSetMode(modeCtrl, "VIDEO_AND_CHAT");
                if (legacyYpt != null) {
                    String targetQ = NetworkQualityManager.isEnabled()
                            ? NetworkQualityManager.currentPreset()
                            : "auto";
                    if ("audio_only".equals(targetQ) || "source".equals(targetQ)) targetQ = "auto";
                    invokeLegacyModeSwitch(legacyYpt, "VIDEO_AND_CHAT", targetQ);
                    ok = true;
                }
                if (ok) {
                    lastKnownModeName = "VIDEO_AND_CHAT";
                    notifyStateListeners();
                    return true;
                }
            }
            return false;
        } finally {
            INTERNAL_MODE_SWITCH.remove();
        }
    }

    /**
     * Mirrors Twitch 31.3.1's own {@code Lnp70;->invoke()} for VerticalTheatreFragment:
     * persists {@code AUDIO_AND_CHAT} to {@code video_mode_pref} via {@code Lmq70.m} and navigates
     * via {@code VerticalTheatreFragment.O} ({@code Lo8r.d}) to {@code Ls6r(playable, ...)},
     * opening Classic Theatre on the exact stream in native Audio-Only mode.
     */
    private static boolean switchVerticalTheatreToNativeAudioOnly(Object verticalFrag, Activity fallbackAct) {
        try {
            Object mq70 = invokeNoArg(verticalFrag, "d");
            if (mq70 == null) return false;
            Object playable = readField(mq70, "t");
            if (playable == null) return false;

            Object xstAudio = resolveXstEnum("AUDIO_AND_CHAT");
            if (xstAudio == null) return false;

            // Write video_mode_pref = AUDIO_AND_CHAT.ordinal() (same as Lnp70;->invoke 0x0029..0x0049)
            try {
                Object pr70 = readField(mq70, "m");
                Object s680 = readField(mq70, "i");
                if (pr70 != null && s680 != null) {
                    Object v280 = invokeNoArg(pr70, "b");
                    Object suffixObj = invokeNoArg(s680, "getSuffix");
                    if (v280 != null && suffixObj instanceof String suffix) {
                        int ordinal = ((Enum<?>) xstAudio).ordinal();
                        Method putInt = findMethodInHierarchy(v280.getClass(), "l", int.class, String.class);
                        if (putInt != null) {
                            putInt.invoke(v280, ordinal, "video_mode_pref" + suffix);
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "VerticalTheatre video_mode_pref save skipped: " + t.getMessage());
            }

            // Navigate via VerticalTheatreFragment.O (Lo8r) -> Lo8r.d(activity, Ls6r(playable, ...))
            Object lo8r = readField(verticalFrag, "O");
            if (lo8r == null && fallbackAct != null) {
                lo8r = readField(fallbackAct, "S");
            }
            if (lo8r == null) return false;

            Object navAct = readField(lo8r, "a");
            if (navAct == null) navAct = fallbackAct;
            if (navAct == null) return false;

            return invokeLo8rNavigateToPlayable(lo8r, navAct, playable);
        } catch (Throwable t) {
            Log.w(TAG, "switchVerticalTheatreToNativeAudioOnly failed: " + t.getMessage());
            return false;
        }
    }

    private static boolean navigateToPlayableViaActivity(Activity activity, Object playable) {
        if (activity == null || playable == null) return false;
        try {
            Object lo8r = readField(activity, "S");
            if (lo8r == null) return false;
            return invokeLo8rNavigateToPlayable(lo8r, activity, playable);
        } catch (Throwable t) {
            Log.w(TAG, "navigateToPlayableViaActivity failed: " + t.getMessage());
            return false;
        }
    }

    private static boolean invokeLo8rNavigateToPlayable(Object lo8r, Object fragmentActivity, Object playable) {
        try {
            ClassLoader cl = lo8r.getClass().getClassLoader();
            Class<?> s6rCls = Class.forName("s6r", false, cl);
            Constructor<?> targetCtor = null;
            for (Constructor<?> ctor : s6rCls.getDeclaredConstructors()) {
                Class<?>[] p = ctor.getParameterTypes();
                if (p.length == 9 && p[4] == boolean.class && p[8] == int.class) {
                    ctor.setAccessible(true);
                    targetCtor = ctor;
                    break;
                }
            }
            if (targetCtor == null) return false;

            Object navTag = null;
            try {
                Class<?> z1rCls = Class.forName("z1r", false, cl);
                Field bField = z1rCls.getDeclaredField("b");
                bField.setAccessible(true);
                navTag = bField.get(null);
            } catch (Throwable ignored) {}

            Object route = targetCtor.newInstance(
                    playable,
                    null,
                    null,
                    navTag,
                    Boolean.FALSE,
                    null,
                    null,
                    null,
                    Integer.valueOf(4018));

            Method navMethod = null;
            for (Method m : lo8r.getClass().getMethods()) {
                if ("d".equals(m.getName()) && m.getParameterTypes().length == 2) {
                    m.setAccessible(true);
                    navMethod = m;
                    break;
                }
            }
            if (navMethod == null) return false;
            navMethod.invoke(lo8r, fragmentActivity, route);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "invokeLo8rNavigateToPlayable failed: " + t.getMessage());
            return false;
        }
    }

    private static boolean invokeLbttSetMode(Object modeCtrl, String xstName) {
        if (modeCtrl == null) return false;
        try {
            Object xst = resolveXstEnum(xstName);
            if (xst == null) return false;
            Method setMode = findMethodInHierarchy(modeCtrl.getClass(), "e", xst.getClass());
            if (setMode == null) {
                setMode = findMethodInHierarchy(modeCtrl.getClass(), "b", Object.class);
            }
            if (setMode == null) return false;
            setMode.invoke(modeCtrl, xst);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "invokeLbttSetMode(" + xstName + ") failed: " + t.getMessage());
            return false;
        }
    }

    private static void invokeLegacyModeSwitch(Object lypt, String xstName, String quality) {
        if (lypt == null) return;
        try {
            Object xst = resolveXstEnum(xstName);
            if (xst == null) return;
            Class<?> yptBase = findSuperclassNamed(lypt.getClass(), "ypt");
            if (yptBase != null) {
                try {
                    Method d2 = yptBase.getDeclaredMethod("D2", yptBase, xst.getClass());
                    d2.setAccessible(true);
                    d2.invoke(null, lypt, xst);
                } catch (Throwable ignored) {}
                try {
                    Method w2 = yptBase.getDeclaredMethod("w2", xst.getClass(), String.class);
                    w2.setAccessible(true);
                    w2.invoke(lypt, xst, quality);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            Log.w(TAG, "invokeLegacyModeSwitch failed: " + t.getMessage());
        }
    }

    private static void captureListeningStream() {
        Object playable = null;
        Object qs30 = resolveActiveTheatrePresenter();
        if (qs30 != null) {
            playable = readField(qs30, "p");
        }
        if (playable == null) {
            Object vFrag = resolveActiveVerticalFragment();
            if (vFrag != null) {
                Object mq70 = invokeNoArg(vFrag, "d");
                if (mq70 != null) {
                    playable = readField(mq70, "t");
                }
            }
        }
        savedListeningPlayable = playable;

        String login = BlockAdsPatch.getCurrentLiveChannelLogin();
        if (login == null || login.trim().isEmpty()) {
            login = AdBypassOverlayPlayer.getActiveChannelLogin();
        }
        savedListeningChannelLogin = login != null ? login.trim().toLowerCase(Locale.ROOT) : null;
    }

    private static void disableAutoPipImmediately(Activity activity) {
        if (activity == null || Build.VERSION.SDK_INT < 31) return;
        try {
            BackgroundAudioPlayer.forceDisableAutoPip(activity);
        } catch (Throwable ignored) {}
    }

    // ---- Active Handle Resolution ----

    private static Object resolveActiveTheatrePresenter() {
        Object qs30 = lastTheatrePresenterRef.get();
        if (qs30 == null) return null;
        // K: Lws30 view delegate is non-null while TheatreModeFragment's view is attached.
        Object viewDelegate = readField(qs30, "K");
        return viewDelegate != null ? qs30 : null;
    }

    private static Object resolveActiveModeController() {
        Object qs30 = resolveActiveTheatrePresenter();
        if (qs30 != null) {
            Object b = readField(qs30, "B");
            if (b != null) return b;
        }
        return lastModeControllerRef.get();
    }

    private static Object resolveMatchingLegacyPresenter(Object modeCtrl) {
        Object ypt = lastLegacyPresenterRef.get();
        if (ypt == null) return null;
        if (modeCtrl != null && readField(ypt, "R") == modeCtrl) {
            return ypt;
        }
        return null;
    }

    private static Object resolveActiveVerticalFragment() {
        Object frag = lastVerticalFragmentRef.get();
        if (frag == null) return null;
        try {
            Object added = invokeNoArg(frag, "isAdded");
            if (Boolean.TRUE.equals(added)) return frag;
        } catch (Throwable ignored) {}
        return null;
    }

    private static void syncCachedModeName(Object modeCtrl) {
        String mode = readCurrentModeName(modeCtrl);
        if (mode != null && !mode.isEmpty()) {
            lastKnownModeName = mode;
        }
    }

    private static String readCurrentModeName(Object modeCtrl) {
        if (modeCtrl == null) return null;
        try {
            Object val = invokeNoArg(modeCtrl, "c");
            return val != null ? val.toString() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object resolveXstEnum(String name) {
        try {
            ClassLoader cl = Utils.getContext() != null
                    ? Utils.getContext().getClassLoader()
                    : NativeAudioModeController.class.getClassLoader();
            Class<?> xstCls = Class.forName("xst", false, cl);
            Field f = xstCls.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(null);
        } catch (Throwable t) {
            Log.w(TAG, "resolveXstEnum(" + name + ") failed: " + t.getMessage());
            return null;
        }
    }

    private static Object readField(Object obj, String fieldName) {
        if (obj == null) return null;
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static void writeBooleanField(Object obj, String fieldName, boolean value) {
        if (obj == null) return;
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                f.setBoolean(obj, value);
                return;
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable t) {
                return;
            }
        }
    }

    private static Object invokeNoArg(Object obj, String methodName) {
        if (obj == null) return null;
        Method m = findMethodInHierarchy(obj.getClass(), methodName);
        if (m == null) return null;
        try {
            return m.invoke(obj);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findMethodInHierarchy(Class<?> cls, String name, Class<?>... params) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {}
        }
        try {
            Method m = cls.getMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Class<?> findSuperclassNamed(Class<?> cls, String simpleName) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            if (simpleName.equals(c.getName()) || simpleName.equals(c.getSimpleName())) {
                return c;
            }
        }
        return null;
    }
}
