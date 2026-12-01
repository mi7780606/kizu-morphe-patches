package io.github.bakwudo.uyu.patches.twitch.navigation

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.bytecodePatch
import io.github.bakwudo.uyu.patches.twitch.shared.Constants.COMPATIBILITY_TWITCH

private const val FEED_LOCATION_PAGE_TYPE =
    "Ltv/twitch/android/models/feed/DiscoveryFeedPage\$FeedLocationPage;"
private const val FEED_LOCATION_TYPE =
    "Ltv/twitch/android/models/feed/FeedLocation;"
private const val FEED_LOCATION_LIVE_TYPE =
    "Ltv/twitch/android/models/feed/FeedLocation\$Live;"
private const val FEED_LOCATION_CLIPS_TYPE =
    "Ltv/twitch/android/models/feed/FeedLocation\$Clips;"

internal val defaultHomeTabPatch = bytecodePatch {
    compatibleWith(COMPATIBILITY_TWITCH)

    execute {
        // Verified on Twitch 31.3.1 Ltgk;->b()Ltv/twitch/android/models/feed/DiscoveryFeedPage;
        // (.registers 3, ins=1, outs=3 -> v0 and v1 are free local registers).
        DefaultHomePageFingerprint.method.addInstructions(
            0,
            """
                invoke-static {}, Lapp/morphe/extension/DefaultFollowing;->defaultHomeTabMode()I
                move-result v0
                if-nez v0, :kizu_home_check_live
                sget-object v0, $FOLLOWING_PAGE_TYPE->INSTANCE:$FOLLOWING_PAGE_TYPE
                return-object v0
                :kizu_home_check_live
                const/4 v1, 0x1
                if-ne v0, v1, :kizu_home_check_clips
                new-instance v0, $FEED_LOCATION_PAGE_TYPE
                sget-object v1, $FEED_LOCATION_LIVE_TYPE->INSTANCE:$FEED_LOCATION_LIVE_TYPE
                invoke-direct { v0, v1 }, $FEED_LOCATION_PAGE_TYPE-><init>($FEED_LOCATION_TYPE)V
                return-object v0
                :kizu_home_check_clips
                const/4 v1, 0x2
                if-ne v0, v1, :kizu_default_home_original
                new-instance v0, $FEED_LOCATION_PAGE_TYPE
                sget-object v1, $FEED_LOCATION_CLIPS_TYPE->INSTANCE:$FEED_LOCATION_CLIPS_TYPE
                invoke-direct { v0, v1 }, $FEED_LOCATION_PAGE_TYPE-><init>($FEED_LOCATION_TYPE)V
                return-object v0
                :kizu_default_home_original
                nop
            """.trimIndent(),
        )
    }
}
