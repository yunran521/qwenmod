package me.rerere.rikkahub.service

import androidx.core.app.NotificationManagerCompat
import me.rerere.rikkahub.overlayTestStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import javax.xml.parsers.DocumentBuilderFactory

class ForegroundNotificationTest {
    private val sources = File("src/main/java/me/rerere/rikkahub")

    @Test
    fun startupDoesNotTrustRestoredPreferencesForSystemChannels() {
        val app = sources.resolve("RikkaHubApp.kt").readText()
        assertFalse("notification_channels_version" in app)
        assertTrue("createNotificationChannelsCompat(" in app)
        assertTrue("ForegroundChannel.entries.map" in app)
    }

    @Test
    fun serviceChannelsKeepStableIdsNamesAndNotificationSettings() {
        val strings = overlayTestStrings("values")
        val channels = ForegroundChannel.entries.map { it.channel(strings) }
        assertEquals(
            listOf("chat_live_update_v2", "web_server", "media_creation", "memory_dream"),
            channels.map { it.id },
        )
        for (channel in channels) {
            assertFalse(channel.name.isNullOrBlank())
            assertFalse(channel.shouldVibrate())
            assertEquals(channel.id == "media_creation", channel.canShowBadge())
            val expected = if (channel.id in setOf("chat_live_update_v2", "media_creation")) {
                NotificationManagerCompat.IMPORTANCE_DEFAULT
            } else {
                NotificationManagerCompat.IMPORTANCE_LOW
            }
            assertEquals(expected, channel.importance)
        }
        // ColorOS 16 流体云需要默认重要度，渠道必须静音避免提示音。
        assertEquals(null, channels.first().sound)
    }

    @Test
    fun legacyLowImportanceLiveUpdateChannelIsRemoved() {
        val app = sources.resolve("RikkaHubApp.kt").readText()
        assertTrue("LEGACY_CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID" in app)
        assertTrue("deleteNotificationChannel(" in app)
    }

    @Test
    fun sharedServicesUseTheRegisteringBuilderIncludingWebUpdates() {
        // The plain JVM android.jar cannot dispatch NotificationManager binder calls.
        val services = mapOf(
            "ChatGenerationForegroundService" to "ChatLiveUpdate",
            "FloatingBallRecordingForegroundService" to "ChatLiveUpdate",
            "BackgroundShellForegroundService" to "ChatLiveUpdate",
            "MediaCreationForegroundService" to "MediaCreation",
            "MemoryDreamForegroundService" to "MemoryDream",
            "WebServerService" to "WebServer",
        )
        for ((service, channel) in services) {
            val source = sources.resolve("service/$service.kt").readText()
            assertTrue(service, "ForegroundChannel.$channel.notificationBuilder(this)" in source)
            assertFalse(service, "NotificationCompat.Builder(" in source)
        }
        val builder = sources.resolve(
            "service/ForegroundChannel.kt"
        ).readText().substringAfter("fun notificationBuilder")
        val register = builder.indexOf(".createNotificationChannel(")
        assertTrue(register >= 0 && register < builder.indexOf("NotificationCompat.Builder(context, id)"))
        assertTrue(".setSmallIcon(R.drawable.ic_stat_rikkahub)" in builder)
    }

    @Test
    fun standaloneChannelsAreRegisteredBeforePromotion() {
        val danmaku = sources.resolve("companion/CompanionDanmakuService.kt").readText()
        val share = sources.resolve("assistant/AssistantScreenShareController.kt").readText()
        val oauth = File("../oauth/src/main/java/me/rerere/oauth/OAuthCallbackForegroundService.kt").readText()
        val enter = danmaku.substringAfter("fun enterForeground(").substringBefore("ServiceCompat.startForeground(")
        assertTrue("ensureChannel()" in enter)
        assertTrue("createNotificationChannel()" in oauth.substringBefore("ServiceCompat.startForeground("))
        assertTrue(".setSmallIcon(R.drawable.ic_stat_rikkahub)" in danmaku)
        assertTrue(".setSmallIcon(R.drawable.ic_stat_rikkahub)" in share)
        assertTrue(".setSmallIcon(R.drawable.oauth_ic_notification)" in oauth)
    }

    @Test
    fun notificationIconsAreStatusDrawablesNotAdaptiveLaunchers() {
        val icons = File("src/main/res").walkTopDown().filter { it.nameWithoutExtension == "ic_stat_rikkahub" }.toList()
        assertTrue(icons.isNotEmpty())
        for (icon in icons) {
            assertTrue(icon.path, icon.parentFile.name.startsWith("drawable") && ImageIO.read(icon) != null)
        }
        val oauth = File("../oauth/src/main/res/drawable/oauth_ic_notification.xml")
        val drawable = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(oauth).documentElement
        assertEquals("vector", drawable.tagName)
    }
}
