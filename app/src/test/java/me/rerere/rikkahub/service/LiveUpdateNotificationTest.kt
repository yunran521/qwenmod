package me.rerere.rikkahub.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LiveUpdateNotificationTest {
    private val appSources = File("src/main/java/me/rerere/rikkahub")
    private val manifest = File("src/main/AndroidManifest.xml").readText()

    @Test
    fun manifestRequestsPromotedNotificationPermission() {
        assertTrue("POST_PROMOTED_NOTIFICATIONS" in manifest)
    }

    @Test
    fun builderUsesAndroid16StandardLiveUpdateContract() {
        val util = appSources.resolve("utils/NotificationUtil.kt").readText()
        assertTrue("Build.VERSION_CODES.BAKLAVA" in util)
        assertTrue("setRequestPromotedOngoing(true)" in util)
        assertTrue("NotificationCompat.ProgressStyle()" in util)
        assertTrue("setShortCriticalText" in util)
        assertTrue("canPostPromotedNotifications" in util)
    }

    @Test
    fun foregroundServiceUpdatesKeepPromotionWhenLiveUpdateIsEnabled() {
        val service = appSources.resolve("service/ChatGenerationForegroundService.kt").readText()
        assertTrue("enableLiveUpdateNotification" in service)
        assertTrue("setRequestPromotedOngoing(true)" in service)
        assertTrue("NotificationCompat.ProgressStyle()" in service)
        assertTrue("setShortCriticalText" in service)
    }

    @Test
    fun liveUpdateUpdatesAreNotSuppressedInOverlayOrForeground() {
        val manager = appSources.resolve("service/ChatNotificationManager.kt").readText()
        val updateBody = manager
            .substringAfter("private fun handleGenerationUpdate")
            .substringBefore("private fun handleGenerationEnded")
        assertFalse("isHostedInAssistantOverlay" in updateBody)
        assertFalse("isForeground" in updateBody)
        assertTrue("enableLiveUpdateNotification" in updateBody)
    }

    @Test
    fun promotionSettingsPageOnlyPassesAppPackageExtraWithFallbacks() {
        val util = appSources.resolve("utils/NotificationUtil.kt").readText()
        val function = util
            .substringAfter("fun openLiveUpdateSettings")
            .substringBefore("fun notify")
        assertTrue("putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)" in function)
        assertFalse("data = Uri.parse" in function)
        assertTrue("ACTION_APP_NOTIFICATION_SETTINGS" in function)
        assertTrue("ACTION_APPLICATION_DETAILS_SETTINGS" in function)
    }

    @Test
    fun liveUpdateTapOpensFloatingPanelWhenAvailable() {
        val manager = appSources.resolve("service/ChatNotificationManager.kt").readText()
        assertTrue("preferFloatingPanel = true" in manager)
        assertTrue("preferFloatingPanel = false" in manager)
        val service = appSources.resolve("service/ChatGenerationForegroundService.kt").readText()
        assertTrue("conversationPendingIntent(" in service)
        assertTrue("FloatingPanelLaunchReceiver" in manifest)
        val receiver = appSources.resolve("service/FloatingPanelLaunchReceiver.kt").readText()
        assertTrue("tracker.wake(conversationId)" in receiver)
        assertTrue("Settings.canDrawOverlays(context)" in receiver)
    }

    @Test
    fun completedLiveUpdateStateIsHeldFiveSecondsThenCancelled() {
        val manager = appSources.resolve("service/ChatNotificationManager.kt").readText()
        assertTrue("LIVE_UPDATE_COMPLETED_HOLD_MS = 5000L" in manager)
        val completed = manager
            .substringAfter("private fun sendLiveUpdateCompletedNotification")
            .substringBefore("private fun sendLiveUpdateNotification")
        assertTrue("floating_chat_status_done" in completed)
        assertTrue("useBigTextStyle = true" in completed)
        assertTrue("useProgressStyle = false" in completed)
        assertTrue("requestPromotedOngoing = true" in completed)
        assertTrue("LIVE_UPDATE_EXTRA_COMPLETED" in completed)
        assertTrue("timeoutAfter = LIVE_UPDATE_COMPLETED_HOLD_MS" in completed)

        val ended = manager
            .substringAfter("private fun handleGenerationEnded")
            .substringBefore("private fun postCompletedNotification")
        assertTrue("postLiveUpdateFinal" in ended)
        assertTrue("completion.hold(event, observedRevision)" in ended)
        val hold = manager.substringAfter("fun hold(event:").substringBefore("fun postIfAllowed")
        assertTrue("delay(LIVE_UPDATE_COMPLETED_HOLD_MS)" in hold)
        assertTrue("isCompletedLiveUpdateShowing" in ended)

        val service = appSources.resolve("service/ChatGenerationForegroundService.kt").readText()
        assertTrue("STOP_FOREGROUND_DETACH" in service)
    }

    @Test
    fun floatingBubbleIsSuppressedOnlyWhenLiveUpdateCanBeShown() {
        val tracker = appSources.resolve("service/ChatFloatingTracker.kt").readText()
        assertTrue("suppressBubbleWhileGenerating" in tracker)
        assertTrue("isLiveUpdateActive" in tracker)
        assertTrue("canPostPromotedNotifications" in tracker)
        assertTrue("getNotificationChannel" in tracker)
        assertTrue("CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID" in tracker)
        assertTrue("liveUpdateConversationId == target" in tracker)
        assertTrue("getAwaitingApprovalConversations" in tracker)
        assertTrue("Action.LiveUpdateChanged" in tracker)
    }

    @Test
    fun generationStartPostsLiveUpdateImmediatelyAndApprovalShowsBubble() {
        val manager = appSources.resolve("service/ChatNotificationManager.kt").readText()
        assertTrue("is AppEvent.ChatGenerationStarted -> handleGenerationStarted(event)" in manager)
        assertTrue("sendLiveUpdateStartedNotification" in manager)
        assertTrue("liveUpdateStatus.markActive" in manager)

        val service = appSources.resolve("service/ChatService.kt").readText()
        assertTrue("AppEvent.ChatGenerationStarted(conversationId)" in service)
        assertTrue("getAwaitingApprovalConversations" in service)

        val sessions = appSources.resolve("service/ConversationSessionManager.kt").readText()
        assertTrue("fun getAwaitingApprovalConversations()" in sessions)
        assertTrue("conversation.isAwaitingToolApproval" in sessions)
    }

    @Test
    fun liveUpdateSettingDescriptionMentionsDynamicIsland() {
        val zh = File("src/main/res/values-zh/strings.xml").readText()
        assertTrue("灵动岛" in zh)
        val en = File("src/main/res/values/strings.xml").readText()
        assertTrue("Dynamic Island" in en)
    }
}
