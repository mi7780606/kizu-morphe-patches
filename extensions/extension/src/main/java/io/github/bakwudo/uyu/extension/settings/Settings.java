package io.github.bakwudo.uyu.extension.settings;

/**
 * Compatibility facade delegating every setting to {@link app.morphe.extension.settings.Settings}
 * so defaults and in-memory caches stay strictly unified across both packages.
 */
public final class Settings {
    private static BooleanSetting wrap(app.morphe.extension.settings.BooleanSetting s) {
        return new BooleanSetting(s);
    }

    private static IntSetting wrap(app.morphe.extension.settings.IntSetting s) {
        return new IntSetting(s);
    }

    private static StringSetting wrap(app.morphe.extension.settings.StringSetting s) {
        return new StringSetting(s);
    }

    // Original uyu compatibility settings.
    public static final BooleanSetting AUTO_CLAIM_CHANNEL_POINTS =
            wrap(app.morphe.extension.settings.Settings.AUTO_CLAIM_CHANNEL_POINTS);

    public static final BooleanSetting HIDE_SUBSCRIBE_BUTTONS =
            wrap(app.morphe.extension.settings.Settings.HIDE_SUBSCRIBE_BUTTONS);
    /** Selected for this bundle and exposed under Chat. */
    public static final BooleanSetting HIDE_CHAT_BITS_BUTTON =
            wrap(app.morphe.extension.settings.Settings.HIDE_CHAT_BITS_BUTTON);
    public static final BooleanSetting HIDE_GIFT_LEADERBOARD =
            wrap(app.morphe.extension.settings.Settings.HIDE_GIFT_LEADERBOARD);
    public static final BooleanSetting HIDE_SUBSCRIPTION_PROMOTIONS =
            wrap(app.morphe.extension.settings.Settings.HIDE_SUBSCRIPTION_PROMOTIONS);
    public static final BooleanSetting HIDE_TURBO_UPSELL =
            wrap(app.morphe.extension.settings.Settings.HIDE_TURBO_UPSELL);

    public static final BooleanSetting DANMAKU_ENABLED =
            wrap(app.morphe.extension.settings.Settings.DANMAKU_ENABLED);
    public static final BooleanSetting DANMAKU_PORTRAIT =
            wrap(app.morphe.extension.settings.Settings.DANMAKU_PORTRAIT);
    public static final BooleanSetting DANMAKU_MINI_PLAYER =
            wrap(app.morphe.extension.settings.Settings.DANMAKU_MINI_PLAYER);
    public static final BooleanSetting DANMAKU_PICTURE_IN_PICTURE =
            wrap(app.morphe.extension.settings.Settings.DANMAKU_PICTURE_IN_PICTURE);
    public static final BooleanSetting DANMAKU_HIDE_LANDSCAPE_CHAT =
            wrap(app.morphe.extension.settings.Settings.DANMAKU_HIDE_LANDSCAPE_CHAT);
    public static final IntSetting DANMAKU_ROWS =
            wrap(app.morphe.extension.settings.Settings.DANMAKU_ROWS);
    public static final IntSetting DANMAKU_AREA =
            wrap(app.morphe.extension.settings.Settings.DANMAKU_AREA);
    public static final IntSetting DANMAKU_DURATION =
            wrap(app.morphe.extension.settings.Settings.DANMAKU_DURATION);
    public static final IntSetting DANMAKU_MAX_COMMENTS =
            wrap(app.morphe.extension.settings.Settings.DANMAKU_MAX_COMMENTS);
    public static final StringSetting DANMAKU_FONT =
            wrap(app.morphe.extension.settings.Settings.DANMAKU_FONT);
    public static final IntSetting DANMAKU_FONT_WEIGHT =
            wrap(app.morphe.extension.settings.Settings.DANMAKU_FONT_WEIGHT);
    public static final IntSetting DANMAKU_TEXT_COLOR =
            wrap(app.morphe.extension.settings.Settings.DANMAKU_TEXT_COLOR);
    public static final IntSetting DANMAKU_OUTLINE_COLOR =
            wrap(app.morphe.extension.settings.Settings.DANMAKU_OUTLINE_COLOR);
    public static final IntSetting DANMAKU_OUTLINE_WIDTH =
            wrap(app.morphe.extension.settings.Settings.DANMAKU_OUTLINE_WIDTH);
    public static final IntSetting DANMAKU_OPACITY =
            wrap(app.morphe.extension.settings.Settings.DANMAKU_OPACITY);

    // Ads.
    public static final BooleanSetting BLOCK_ADS =
            wrap(app.morphe.extension.settings.Settings.BLOCK_ADS);
    /** Empty means device-side blocking only. {channel} is replaced by the channel name. */
    public static final StringSetting ADS_PROXY_URL =
            wrap(app.morphe.extension.settings.Settings.ADS_PROXY_URL);

    // Emotes.
    /** Master switch for all third-party emote providers (7TV, BTTV and FFZ). */
    public static final BooleanSetting EMOTES_THIRD_PARTY =
            wrap(app.morphe.extension.settings.Settings.EMOTES_THIRD_PARTY);
    public static final BooleanSetting EMOTES_7TV =
            wrap(app.morphe.extension.settings.Settings.EMOTES_7TV);
    public static final BooleanSetting EMOTES_BTTV =
            wrap(app.morphe.extension.settings.Settings.EMOTES_BTTV);
    public static final BooleanSetting EMOTES_FFZ =
            wrap(app.morphe.extension.settings.Settings.EMOTES_FFZ);
    public static final BooleanSetting EMOTES_ANIMATED =
            wrap(app.morphe.extension.settings.Settings.EMOTES_ANIMATED);
    public static final BooleanSetting EMOTES_PICKER =
            wrap(app.morphe.extension.settings.Settings.EMOTES_PICKER);
    public static final BooleanSetting EMOTES_AUTOCOMPLETE =
            wrap(app.morphe.extension.settings.Settings.EMOTES_AUTOCOMPLETE);
    public static final BooleanSetting EMOTES_TAP_PREVIEW =
            wrap(app.morphe.extension.settings.Settings.EMOTES_TAP_PREVIEW);
    public static final BooleanSetting EMOTES_ZERO_WIDTH =
            wrap(app.morphe.extension.settings.Settings.EMOTES_ZERO_WIDTH);

    // Chat.
    public static final BooleanSetting CHAT_DELETED_MESSAGES =
            wrap(app.morphe.extension.settings.Settings.CHAT_DELETED_MESSAGES);
    public static final StringSetting CHAT_DELETED_MESSAGES_STYLE =
            wrap(app.morphe.extension.settings.Settings.CHAT_DELETED_MESSAGES_STYLE);
    public static final BooleanSetting CHAT_TIMESTAMPS =
            wrap(app.morphe.extension.settings.Settings.CHAT_TIMESTAMPS);
    public static final BooleanSetting CHAT_MENTION_HIGHLIGHT =
            wrap(app.morphe.extension.settings.Settings.CHAT_MENTION_HIGHLIGHT);
    public static final IntSetting CHAT_MENTION_HIGHLIGHT_COLOR =
            wrap(app.morphe.extension.settings.Settings.CHAT_MENTION_HIGHLIGHT_COLOR);
    public static final BooleanSetting CHAT_MENTION_SOUND =
            wrap(app.morphe.extension.settings.Settings.CHAT_MENTION_SOUND);
    public static final IntSetting CHAT_MENTION_SOUND_COOLDOWN_MS =
            wrap(app.morphe.extension.settings.Settings.CHAT_MENTION_SOUND_COOLDOWN_MS);
    public static final StringSetting CHAT_TIMESTAMP_FORMAT =
            wrap(app.morphe.extension.settings.Settings.CHAT_TIMESTAMP_FORMAT);
    public static final BooleanSetting LANDSCAPE_CHAT_SIZE_ENABLED =
            wrap(app.morphe.extension.settings.Settings.LANDSCAPE_CHAT_SIZE_ENABLED);
    public static final IntSetting LANDSCAPE_CHAT_SIZE =
            wrap(app.morphe.extension.settings.Settings.LANDSCAPE_CHAT_SIZE);
    public static final BooleanSetting LANDSCAPE_CHAT_OPACITY_ENABLED =
            wrap(app.morphe.extension.settings.Settings.LANDSCAPE_CHAT_OPACITY_ENABLED);
    public static final IntSetting LANDSCAPE_CHAT_OPACITY =
            wrap(app.morphe.extension.settings.Settings.LANDSCAPE_CHAT_OPACITY);
    public static final BooleanSetting HIDE_LANDSCAPE_CHAT_INPUT =
            wrap(app.morphe.extension.settings.Settings.HIDE_LANDSCAPE_CHAT_INPUT);

    // Player.
    public static final BooleanSetting SHOW_REFRESH_BUTTON =
            wrap(app.morphe.extension.settings.Settings.SHOW_REFRESH_BUTTON);
    /** Controls the custom live Video Stats button beside Reload Stream. */
    public static final BooleanSetting SHOW_VIDEO_STATS_BUTTON =
            wrap(app.morphe.extension.settings.Settings.SHOW_VIDEO_STATS_BUTTON);
    public static final BooleanSetting VOLUME_GESTURE =
            wrap(app.morphe.extension.settings.Settings.VOLUME_GESTURE);
    public static final BooleanSetting BRIGHTNESS_GESTURE =
            wrap(app.morphe.extension.settings.Settings.BRIGHTNESS_GESTURE);
    public static final BooleanSetting GESTURE_OSD =
            wrap(app.morphe.extension.settings.Settings.GESTURE_OSD);
    public static final BooleanSetting CUSTOM_FORWARD_SEEK =
            wrap(app.morphe.extension.settings.Settings.CUSTOM_FORWARD_SEEK);
    public static final IntSetting FORWARD_SEEK_SECONDS =
            wrap(app.morphe.extension.settings.Settings.FORWARD_SEEK_SECONDS);
    public static final BooleanSetting CUSTOM_REWIND_SEEK =
            wrap(app.morphe.extension.settings.Settings.CUSTOM_REWIND_SEEK);
    public static final IntSetting REWIND_SEEK_SECONDS =
            wrap(app.morphe.extension.settings.Settings.REWIND_SEEK_SECONDS);
    /** Controls whether the sleep-timer entry/button is exposed. */
    public static final BooleanSetting SHOW_SLEEP_TIMER =
            wrap(app.morphe.extension.settings.Settings.SHOW_SLEEP_TIMER);

    // Interface / Feed.
    public static final BooleanSetting HIDE_STORIES =
            wrap(app.morphe.extension.settings.Settings.HIDE_STORIES);
    public static final BooleanSetting HIDE_RECOMMENDATIONS =
            wrap(app.morphe.extension.settings.Settings.HIDE_RECOMMENDATIONS);
    public static final BooleanSetting HIDE_FEATURED_CLIPS =
            wrap(app.morphe.extension.settings.Settings.HIDE_FEATURED_CLIPS);
    public static final BooleanSetting FORCE_SEARCH_BUTTON =
            wrap(app.morphe.extension.settings.Settings.FORCE_SEARCH_BUTTON);
    public static final BooleanSetting HIDE_RESUME_WATCHING =
            wrap(app.morphe.extension.settings.Settings.HIDE_RESUME_WATCHING);
    public static final BooleanSetting HIDE_OFFLINE_CHANNELS =
            wrap(app.morphe.extension.settings.Settings.HIDE_OFFLINE_CHANNELS);
    public static final BooleanSetting HIDE_UPCOMING_STREAMS =
            wrap(app.morphe.extension.settings.Settings.HIDE_UPCOMING_STREAMS);
    public static final BooleanSetting HIDE_GAME_SECTION =
            wrap(app.morphe.extension.settings.Settings.HIDE_GAME_SECTION);
    public static final BooleanSetting HIDE_HOME_LEADERBOARDS =
            wrap(app.morphe.extension.settings.Settings.HIDE_HOME_LEADERBOARDS);
    public static final BooleanSetting FULL_FOLLOWED_CARDS =
            wrap(app.morphe.extension.settings.Settings.FULL_FOLLOWED_CARDS);
    public static final BooleanSetting HIDE_CREATE_BUTTON =
            wrap(app.morphe.extension.settings.Settings.HIDE_CREATE_BUTTON);
    public static final BooleanSetting HIDE_PLAYER_CREATE_CLIP_BUTTON =
            wrap(app.morphe.extension.settings.Settings.HIDE_PLAYER_CREATE_CLIP_BUTTON);
    public static final BooleanSetting HIDE_PLAYER_LIVE_SHARE_BUTTON =
            wrap(app.morphe.extension.settings.Settings.HIDE_PLAYER_LIVE_SHARE_BUTTON);
    public static final BooleanSetting HIDE_CAST_BUTTON =
            wrap(app.morphe.extension.settings.Settings.HIDE_CAST_BUTTON);
    public static final BooleanSetting DISABLE_LINK_DISCLAIMER =
            wrap(app.morphe.extension.settings.Settings.DISABLE_LINK_DISCLAIMER);

    // Privacy.
    public static final BooleanSetting DISABLE_COMSCORE =
            wrap(app.morphe.extension.settings.Settings.DISABLE_COMSCORE);
    public static final BooleanSetting DISABLE_BUGSNAG =
            wrap(app.morphe.extension.settings.Settings.DISABLE_BUGSNAG);

    private Settings() {
    }
}
