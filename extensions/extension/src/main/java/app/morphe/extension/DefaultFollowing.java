package app.morphe.extension;

import app.morphe.extension.settings.Settings;

/**
 * Resolves the user's configured default Home tab directly for Twitch 31.3.1's native
 * {@code Ltgk;->b()Ltv/twitch/android/models/feed/DiscoveryFeedPage;} hook
 * ({@code DefaultHomeTabPatch}), eliminating startup polling and simulated tab clicks.
 */
public final class DefaultFollowing {
    public static final int MODE_FOLLOWING = 0;
    public static final int MODE_LIVE = 1;
    public static final int MODE_CLIPS = 2;

    private DefaultFollowing() {}

    /**
     * Called directly from {@code Ltgk;->b()} via {@code DefaultHomeTabPatch}:
     * <ul>
     *   <li>{@code 0} ({@link #MODE_FOLLOWING}) -> {@code DiscoveryFeedPage$FollowingPage.INSTANCE}</li>
     *   <li>{@code 1} ({@link #MODE_LIVE}) -> {@code DiscoveryFeedPage$FeedLocationPage(FeedLocation$Live.INSTANCE)}</li>
     *   <li>{@code 2} ({@link #MODE_CLIPS}) -> {@code DiscoveryFeedPage$FeedLocationPage(FeedLocation$Clips.INSTANCE)}</li>
     * </ul>
     */
    public static int defaultHomeTabMode() {
        try {
            String value = Settings.DEFAULT_HOME_TAB.get();
            if ("live".equalsIgnoreCase(value)) return MODE_LIVE;
            if ("clips".equalsIgnoreCase(value)) return MODE_CLIPS;
        } catch (Throwable ignored) {}
        return MODE_FOLLOWING;
    }

    public static boolean useNativeFollowing() {
        return defaultHomeTabMode() == MODE_FOLLOWING;
    }
}
