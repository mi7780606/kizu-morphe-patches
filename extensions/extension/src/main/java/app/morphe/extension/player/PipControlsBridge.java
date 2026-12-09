package app.morphe.extension.player;

import android.app.Activity;
import android.app.PendingIntent;
import android.app.PictureInPictureParams;
import android.app.RemoteAction;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

import app.morphe.extension.Utils;
import app.morphe.extension.ads.BlockAdsPatch;
import app.morphe.extension.multistream.AdBypassOverlayPlayer;

/**
 * Adds a standard Android PiP {@link RemoteAction} button to switch directly into Kizu's
 * PiP-free Background Audio-Only mode, and bridges PiP Play/Pause controls to
 * {@link AdBypassOverlayPlayer} while an ad-bypass overlay stream is playing in PiP.
 */
public final class PipControlsBridge {
    private static final String TAG = "KizuPipControls";

    public static final String ACTION_PIP_TO_AUDIO_ONLY = "app.morphe.kizu.action.PIP_TO_AUDIO_ONLY";
    public static final String ACTION_PIP_BYPASS_TOGGLE_PLAY = "app.morphe.kizu.action.PIP_BYPASS_TOGGLE_PLAY";
    private static final String TWITCH_ACTION_PAUSE = "tv.twitch.android.media.action.pause_playback";

    private static final int REQ_CODE_AUDIO_ONLY = 48101;
    private static final int REQ_CODE_BYPASS_PLAY_PAUSE = 48102;
    private static final int REQ_CODE_TWITCH_PAUSE = 10001;

    private static final String TITLE_AUDIO_ONLY = "音声のみ";
    private static final String TITLE_BYPASS_PAUSE = "一時停止";
    private static final String TITLE_BYPASS_PLAY = "再生";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile boolean receiverRegistered;
    private static volatile long lastAugmentedActionsAtMs;
    private static volatile WeakReference<Activity> lastPipActivityRef = new WeakReference<>(null);
    private static volatile PictureInPictureParams lastPipParams;
    private static volatile Icon cachedHeadphonesIcon;
    private static volatile Icon cachedPlayIcon;
    private static volatile Icon cachedPauseIcon;

    private static final BroadcastReceiver RECEIVER = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (ACTION_PIP_TO_AUDIO_ONLY.equals(action)) {
                MAIN.post(() -> {
                    Activity act = resolvePipActivity();
                    NativeAudioModeController.enterNativeAudioOnlyFromPip(act);
                });
            } else if (ACTION_PIP_BYPASS_TOGGLE_PLAY.equals(action)) {
                MAIN.post(() -> {
                    AdBypassOverlayPlayer.togglePlayPauseFromPip();
                    refreshPipActions(resolvePipActivity());
                });
            }
        }
    };

    private PipControlsBridge() {}

    public static void rememberActivity(Activity activity) {
        if (activity != null) {
            lastPipActivityRef = new WeakReference<>(activity);
            ensureReceiverRegistered(activity);
        }
    }

    public static void rememberParams(PictureInPictureParams params) {
        if (params != null) {
            lastPipParams = params;
        }
    }

    public static PictureInPictureParams getLastParams() {
        return lastPipParams;
    }

    /**
     * Bytecode hook inside Twitch's {@code Ldyq;->e(ZZ)V} right before
     * {@code PictureInPictureParams.Builder.setActions(List)}.
     */
    public static void augmentClassicPipActions(Activity activity, ArrayList<RemoteAction> actions) {
        if (Build.VERSION.SDK_INT < 26 || actions == null) return;
        Activity host = activity != null ? activity : resolvePipActivity();
        if (host != null) {
            rememberActivity(host);
        }
        Context ctx = host != null ? host : Utils.getContext();
        if (ctx == null) return;
        ensureReceiverRegistered(ctx);

        if (AdBypassOverlayPlayer.isActive()) {
            // During ad-bypass playback, replace Twitch's empty (ad) action list with a working
            // bypass Play/Pause control + Audio-Only switch button.
            actions.clear();
            actions.add(buildBypassPlayPauseAction(ctx, AdBypassOverlayPlayer.isUserPaused()));
            if (hasLiveChannelForAudioOnly()) {
                actions.add(buildAudioOnlyAction(ctx));
            }
            lastAugmentedActionsAtMs = SystemClock.uptimeMillis();
            return;
        }

        if (hasLiveChannelForAudioOnly() && !containsAudioOnlyAction(actions)) {
            actions.add(buildAudioOnlyAction(ctx));
        }
        lastAugmentedActionsAtMs = SystemClock.uptimeMillis();
    }

    /**
     * Bytecode hook inside React Native video PiP action builder {@code Ls4k;->N(...)ArrayList}.
     */
    public static void augmentRnPipActions(ArrayList<RemoteAction> actions) {
        if (Build.VERSION.SDK_INT < 26 || actions == null) return;
        Activity host = resolvePipActivity();
        Context ctx = host != null ? host : Utils.getContext();
        if (ctx == null) return;
        ensureReceiverRegistered(ctx);

        if (AdBypassOverlayPlayer.isActive()) {
            actions.clear();
            actions.add(buildBypassPlayPauseAction(ctx, AdBypassOverlayPlayer.isUserPaused()));
            if (hasLiveChannelForAudioOnly()) {
                actions.add(buildAudioOnlyAction(ctx));
            }
            lastAugmentedActionsAtMs = SystemClock.uptimeMillis();
            return;
        }

        if (hasLiveChannelForAudioOnly() && !containsAudioOnlyAction(actions)) {
            actions.add(buildAudioOnlyAction(ctx));
        }
        lastAugmentedActionsAtMs = SystemClock.uptimeMillis();
    }

    /**
     * Fallback hook called from {@link BackgroundAudioPlayer#enterPictureInPictureMode} so RN
     * Theatre paths ({@code TwitchPictureInPictureModule.enter} / {@code ActivityPipHost}) that
     * do not call {@code Ldyq;->e(ZZ)V} still receive the Audio-Only (and Ad-Bypass) actions.
     */
    public static PictureInPictureParams augmentEnterParams(Activity activity, PictureInPictureParams params) {
        if (Build.VERSION.SDK_INT < 26 || activity == null) return params;
        rememberActivity(activity);
        rememberParams(params);
        if (BackgroundAudioPlayer.shouldSuppressSystemPip()) return params;

        boolean bypass = AdBypassOverlayPlayer.isActive();
        boolean live = hasLiveChannelForAudioOnly();
        if (!bypass && !live) return params;

        if (Build.VERSION.SDK_INT >= 33 && params != null) {
            try {
                List<RemoteAction> existing = params.getActions();
                if (existing != null && !existing.isEmpty()) {
                    ArrayList<RemoteAction> merged = new ArrayList<>(existing);
                    if (bypass) {
                        merged.clear();
                        merged.add(buildBypassPlayPauseAction(activity, AdBypassOverlayPlayer.isUserPaused()));
                        if (live) merged.add(buildAudioOnlyAction(activity));
                    } else if (!containsAudioOnlyAction(merged)) {
                        merged.add(buildAudioOnlyAction(activity));
                    }
                    PictureInPictureParams updated = new PictureInPictureParams.Builder(params)
                            .setActions(merged)
                            .build();
                    rememberParams(updated);
                    return updated;
                }
            } catch (Throwable ignored) {}
        }
        return params;
    }

    /**
     * Schedules an immediate PiP actions push right after entering PiP when needed (e.g. RN
     * Theatre or when Ad-Bypass started before entering PiP).
     */
    public static void onEnteredPip(Activity activity) {
        if (Build.VERSION.SDK_INT < 26 || activity == null) return;
        rememberActivity(activity);
        if (BackgroundAudioPlayer.shouldSuppressSystemPip()) return;
        MAIN.postDelayed(() -> {
            if (!activity.isFinishing() && !activity.isDestroyed() && activity.isInPictureInPictureMode()) {
                if (AdBypassOverlayPlayer.isActive()) {
                    refreshPipActions(activity);
                } else if (hasLiveChannelForAudioOnly()
                        && (SystemClock.uptimeMillis() - lastAugmentedActionsAtMs) > 2500L) {
                    ensureAudioOnlyActionWhenMissing(activity);
                }
            }
        }, 120L);
    }

    /**
     * Pushes updated PiP {@link RemoteAction}s onto the active PiP Activity (e.g. when
     * {@link AdBypassOverlayPlayer} starts, stops, or toggles Play/Pause while in PiP).
     */
    public static void refreshPipActions(Activity activity) {
        if (Build.VERSION.SDK_INT < 26) return;
        Activity host = activity != null ? activity : resolvePipActivity();
        if (host == null || host.isFinishing() || host.isDestroyed()) return;
        if (BackgroundAudioPlayer.shouldSuppressSystemPip()) return;
        rememberActivity(host);

        boolean inPip;
        try {
            inPip = host.isInPictureInPictureMode();
        } catch (Throwable ignored) {
            return;
        }
        if (!inPip) return;

        ArrayList<RemoteAction> actions = new ArrayList<>(2);
        if (AdBypassOverlayPlayer.isActive()) {
            actions.add(buildBypassPlayPauseAction(host, AdBypassOverlayPlayer.isUserPaused()));
            if (hasLiveChannelForAudioOnly()) {
                actions.add(buildAudioOnlyAction(host));
            }
        } else {
            actions.add(buildTwitchPauseAction(host));
            if (hasLiveChannelForAudioOnly()) {
                actions.add(buildAudioOnlyAction(host));
            }
        }
        applyPipActions(host, actions);
    }

    private static void ensureAudioOnlyActionWhenMissing(Activity activity) {
        if (Build.VERSION.SDK_INT < 26 || activity == null) return;
        // On API 33+ if Ldyq;->e already populated actions, avoid duplicating; otherwise push
        // Twitch Pause + Audio-Only so RN Theatre PiP also has full controls.
        ArrayList<RemoteAction> actions = new ArrayList<>(2);
        actions.add(buildTwitchPauseAction(activity));
        actions.add(buildAudioOnlyAction(activity));
        applyPipActions(activity, actions);
    }

    private static void applyPipActions(Activity activity, List<RemoteAction> actions) {
        if (Build.VERSION.SDK_INT < 26 || activity == null) return;
        try {
            PictureInPictureParams base = lastPipParams;
            PictureInPictureParams.Builder builder = (Build.VERSION.SDK_INT >= 33 && base != null)
                    ? new PictureInPictureParams.Builder(base)
                    : new PictureInPictureParams.Builder();
            PictureInPictureParams params = builder.setActions(actions).build();
            lastPipParams = params;
            BackgroundAudioPlayer.applyDirectPipParams(activity, params);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to update PiP actions: " + t.getMessage());
        }
    }

    private static boolean hasLiveChannelForAudioOnly() {
        if (NativeAudioModeController.canSwitchToNativeAudioOnly()) return true;
        String live = BlockAdsPatch.getCurrentLiveChannelLogin();
        if (live != null && !live.trim().isEmpty()) return true;
        String bypass = AdBypassOverlayPlayer.getActiveChannelLogin();
        return bypass != null && !bypass.trim().isEmpty();
    }

    private static boolean containsAudioOnlyAction(List<RemoteAction> actions) {
        for (RemoteAction action : actions) {
            if (action != null && TITLE_AUDIO_ONLY.contentEquals(action.getTitle())) {
                return true;
            }
        }
        return false;
    }

    private static RemoteAction buildAudioOnlyAction(Context context) {
        Intent intent = new Intent(ACTION_PIP_TO_AUDIO_ONLY);
        intent.setPackage(context.getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(
                context.getApplicationContext(), REQ_CODE_AUDIO_ONLY, intent, flags);
        return new RemoteAction(getHeadphonesIcon(context), TITLE_AUDIO_ONLY, "音声のみモードへ切り替え", pi);
    }

    private static RemoteAction buildBypassPlayPauseAction(Context context, boolean paused) {
        Intent intent = new Intent(ACTION_PIP_BYPASS_TOGGLE_PLAY);
        intent.setPackage(context.getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(
                context.getApplicationContext(), REQ_CODE_BYPASS_PLAY_PAUSE, intent, flags);
        String label = paused ? TITLE_BYPASS_PLAY : TITLE_BYPASS_PAUSE;
        Icon icon = paused ? getPlayIcon(context) : getPauseIcon(context);
        return new RemoteAction(icon, label, label, pi);
    }

    private static RemoteAction buildTwitchPauseAction(Context context) {
        Intent intent = new Intent(TWITCH_ACTION_PAUSE);
        intent.setPackage(context.getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(
                context.getApplicationContext(), REQ_CODE_TWITCH_PAUSE, intent, flags);
        return new RemoteAction(getPauseIcon(context), TITLE_BYPASS_PAUSE, TITLE_BYPASS_PAUSE, pi);
    }

    private static Activity resolvePipActivity() {
        Activity a = lastPipActivityRef.get();
        if (a != null && !a.isFinishing() && !a.isDestroyed()) {
            return a;
        }
        Activity cur = Utils.getCurrentActivity();
        if (cur != null && !cur.isFinishing() && !cur.isDestroyed()) {
            return cur;
        }
        return null;
    }

    private static void ensureReceiverRegistered(Context context) {
        if (receiverRegistered || context == null) return;
        synchronized (PipControlsBridge.class) {
            if (receiverRegistered) return;
            try {
                Context appCtx = context.getApplicationContext();
                IntentFilter filter = new IntentFilter();
                filter.addAction(ACTION_PIP_TO_AUDIO_ONLY);
                filter.addAction(ACTION_PIP_BYPASS_TOGGLE_PLAY);
                if (Build.VERSION.SDK_INT >= 33) {
                    appCtx.registerReceiver(RECEIVER, filter, Context.RECEIVER_NOT_EXPORTED);
                } else {
                    appCtx.registerReceiver(RECEIVER, filter);
                }
                receiverRegistered = true;
            } catch (Throwable t) {
                Log.w(TAG, "Failed to register PiP action receiver: " + t.getMessage());
            }
        }
    }

    // ---- Crisp procedural white icons (zero APK resource ID fragility) ----

    private static int iconPx(Context ctx) {
        float d = ctx != null && ctx.getResources() != null
                ? ctx.getResources().getDisplayMetrics().density
                : 3f;
        return Math.max(48, Math.round(24f * d));
    }

    private static Icon getHeadphonesIcon(Context ctx) {
        Icon cached = cachedHeadphonesIcon;
        if (cached != null) return cached;
        int sz = iconPx(ctx);
        Bitmap bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        float s = sz / 24f;

        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setColor(Color.WHITE);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(2.3f * s);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        // Headband arch
        RectF arch = new RectF(4.2f * s, 4.2f * s, 19.8f * s, 19.8f * s);
        c.drawArc(arch, 180f, 180f, false, stroke);

        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(Color.WHITE);
        fill.setStyle(Paint.Style.FILL);
        // Left & right ear cups
        c.drawRoundRect(new RectF(3.0f * s, 12.0f * s, 7.2f * s, 19.5f * s), 2.1f * s, 2.1f * s, fill);
        c.drawRoundRect(new RectF(16.8f * s, 12.0f * s, 21.0f * s, 19.5f * s), 2.1f * s, 2.1f * s, fill);

        Icon created = Icon.createWithBitmap(bmp);
        cachedHeadphonesIcon = created;
        return created;
    }

    private static Icon getPauseIcon(Context ctx) {
        Icon cached = cachedPauseIcon;
        if (cached != null) return cached;
        int sz = iconPx(ctx);
        Bitmap bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        float s = sz / 24f;

        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(Color.WHITE);
        fill.setStyle(Paint.Style.FILL);
        c.drawRoundRect(new RectF(6.0f * s, 5.0f * s, 10.0f * s, 19.0f * s), 1.4f * s, 1.4f * s, fill);
        c.drawRoundRect(new RectF(14.0f * s, 5.0f * s, 18.0f * s, 19.0f * s), 1.4f * s, 1.4f * s, fill);

        Icon created = Icon.createWithBitmap(bmp);
        cachedPauseIcon = created;
        return created;
    }

    private static Icon getPlayIcon(Context ctx) {
        Icon cached = cachedPlayIcon;
        if (cached != null) return cached;
        int sz = iconPx(ctx);
        Bitmap bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        float s = sz / 24f;

        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(Color.WHITE);
        fill.setStyle(Paint.Style.FILL);
        Path tri = new Path();
        tri.moveTo(7.5f * s, 5.0f * s);
        tri.lineTo(19.0f * s, 12.0f * s);
        tri.lineTo(7.5f * s, 19.0f * s);
        tri.close();
        c.drawPath(tri, fill);

        Icon created = Icon.createWithBitmap(bmp);
        cachedPlayIcon = created;
        return created;
    }
}
