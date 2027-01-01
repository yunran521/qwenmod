package me.rerere.rikkahub.service

import android.content.Intent
import me.rerere.rikkahub.data.ai.tools.local.AlarmEntry
import me.rerere.rikkahub.data.ai.tools.local.ReminderPreset
import me.rerere.rikkahub.data.ai.tools.local.ReminderRepeat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BootReceiverTest {
    private val tasks = listOf("accessibility", "quickEntry", "diary", "reminders", "companion")

    private fun runTasks(action: String?, disabled: String? = null, failing: String? = null): List<String> {
        val calls = mutableListOf<String>()
        fun runTask(name: String) {
            if (name == disabled) return
            calls += name
            if (name == failing) error("unavailable: $name")
        }
        restoreAfterBoot(
            action = action,
            restoreAccessibility = { runTask("accessibility") },
            restoreQuickEntry = { runTask("quickEntry") },
            syncDiary = { runTask("diary") },
            restoreReminders = { runTask("reminders") },
            syncCompanion = { runTask("companion") },
        )
        return calls
    }

    @Test
    fun bootAndUpdateRestoreIndependentTasksEvenWhenOneIsDisabledOrFails() {
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            assertEquals(tasks, runTasks(action))
            for (task in tasks) {
                assertEquals(tasks - task, runTasks(action, disabled = task))
                assertEquals(tasks, runTasks(action, failing = task))
            }
        }
    }

    @Test
    fun clockChangesNeverRescheduleRegularReminders() {
        for (action in listOf(Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED, null, "other")) {
            assertTrue(runTasks(action).isEmpty())
        }
    }

    @Test
    fun morningBriefKeepsItsConversationAndIdWhileExpiredOneShotsAreDropped() {
        val morning = AlarmEntry(
            id = 42,
            triggerAt = 8 * 3_600_000L,
            label = "morning",
            kind = "reminder",
            conversationId = "daily",
            aiMessage = true,
            repeat = ReminderRepeat.DAILY,
            preset = ReminderPreset.MORNING_BRIEF,
        )
        val now = morning.triggerAt + 1
        assertEquals(morning.copy(triggerAt = morning.triggerAt + 86_400_000L), morning.afterBoot(now))
        val once = morning.copy(kind = "alarm", repeat = null, preset = null)
        assertNull(once.afterBoot(now))
        assertEquals(once, once.afterBoot(once.triggerAt - 1))
    }
}
