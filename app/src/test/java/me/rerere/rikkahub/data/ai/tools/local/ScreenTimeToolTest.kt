package me.rerere.rikkahub.data.ai.tools.local

import android.app.usage.UsageEvents
import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenTimeToolTest {
    @Test
    fun foregroundSessionPausesForScreenOffResumesAfterUnlockAndStopsOnExit() {
        val packageName = "com.example.foreground"
        val result = computeForegroundTimeFromEvents(
            events = listOf(
                ScreenTimeUsageEvent(100L, packageName, UsageEvents.Event.MOVE_TO_FOREGROUND),
                ScreenTimeUsageEvent(200L, eventType = UsageEvents.Event.SCREEN_NON_INTERACTIVE),
                ScreenTimeUsageEvent(300L, eventType = UsageEvents.Event.SCREEN_INTERACTIVE),
                ScreenTimeUsageEvent(400L, packageName, UsageEvents.Event.MOVE_TO_BACKGROUND),
            ),
            startMs = 0L,
            endMs = 500L,
            excludedPackages = emptySet(),
        )

        // 100..200 and 300..400 are counted. The locked interval is excluded once and only once.
        assertEquals(mapOf(packageName to 200L), result)
    }

    @Test
    fun appLeavingDuringScreenOffDoesNotResumeWhenScreenTurnsOn() {
        val result = computeForegroundTimeFromEvents(
            events = listOf(
                ScreenTimeUsageEvent(50L, "reader", UsageEvents.Event.MOVE_TO_FOREGROUND),
                ScreenTimeUsageEvent(200L, eventType = UsageEvents.Event.SCREEN_NON_INTERACTIVE),
                ScreenTimeUsageEvent(250L, "reader", UsageEvents.Event.MOVE_TO_BACKGROUND),
                ScreenTimeUsageEvent(300L, eventType = UsageEvents.Event.SCREEN_INTERACTIVE),
                ScreenTimeUsageEvent(350L, "home", UsageEvents.Event.MOVE_TO_FOREGROUND),
            ),
            startMs = 100L,
            endMs = 500L,
            excludedPackages = setOf("home"),
        )

        assertEquals(mapOf("reader" to 100L), result)
    }

    @Test
    fun duplicateScreenTransitionsDoNotDoubleCountOrResumeAfterAppExit() {
        val packageName = "com.example.foreground"
        val result = computeForegroundTimeFromEvents(
            events = listOf(
                ScreenTimeUsageEvent(100L, packageName, UsageEvents.Event.MOVE_TO_FOREGROUND),
                ScreenTimeUsageEvent(200L, eventType = UsageEvents.Event.SCREEN_NON_INTERACTIVE),
                ScreenTimeUsageEvent(250L, eventType = UsageEvents.Event.SCREEN_NON_INTERACTIVE),
                ScreenTimeUsageEvent(300L, eventType = UsageEvents.Event.SCREEN_INTERACTIVE),
                ScreenTimeUsageEvent(350L, eventType = UsageEvents.Event.SCREEN_INTERACTIVE),
                ScreenTimeUsageEvent(400L, packageName, UsageEvents.Event.MOVE_TO_BACKGROUND),
            ),
            startMs = 0L,
            endMs = 500L,
            excludedPackages = emptySet(),
        )

        assertEquals(mapOf(packageName to 200L), result)
    }
}
