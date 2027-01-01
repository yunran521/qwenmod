package me.rerere.rikkahub.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import me.rerere.rikkahub.data.ai.tools.local.AlarmEntry
import me.rerere.rikkahub.data.ai.tools.local.AlarmRegistry
import me.rerere.rikkahub.data.ai.tools.local.ReminderRepeat
import me.rerere.rikkahub.data.ai.tools.local.cancelAlarmEntry
import me.rerere.rikkahub.data.ai.tools.local.nextDailyTrigger
import me.rerere.rikkahub.data.ai.tools.local.scheduleAlarmEntry

private const val TAG = "BootReceiver"

/**
 * MOD r11: 开机 / 应用更新后重排闹钟与提醒（AlarmManager 里的闹钟重启后会全部丢失）。
 * 每日重复的提醒错过一次也会顺延到下一天；一次性且已经过期的不再补响。
 *
 * MOD r12: 沿用原 id 重排。覆盖安装时 AlarmManager 不会清掉旧闹钟，之前分配新 id 会让新旧两条
 * 同时存在（通知和 AI 消息都重复）；同 id 的 PendingIntent 会直接覆盖旧排期。
 * 丢弃的条目要显式取消残留的旧 PendingIntent/旧闹钟。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        restoreAfterBoot(
            action = action,
            restoreAccessibility = { AccessibilityAutoRestore.maybeRestore(context, "boot_or_update") },
            restoreQuickEntry = {
                if (me.rerere.rikkahub.phoneuse.isPhoneUseCheckedInSystem(context)) {
                    ScreenPeekNotifier.showQuickEntry(context)
                }
            },
            syncDiary = { BehaviorDiaryScheduler.sync(context) },
            restoreReminders = { rescheduleReminders(context, action) },
            syncCompanion = { CompanionAlarmScheduler.sync(context) },
        )
    }

    private fun rescheduleReminders(context: Context, action: String?) {
        val entries = AlarmRegistry.load(context)
        if (entries.isEmpty()) return

        val now = System.currentTimeMillis()
        val rescheduled = mutableListOf<AlarmEntry>()
        for (entry in entries) {
            // 先清掉旧排期（覆盖安装时旧闹钟可能还在；同 id 重排前取消不会留下重复项）
            runCatching { cancelAlarmEntry(context, entry) }
            val updated = entry.afterBoot(now)
            if (updated == null) {
                Log.i(TAG, "drop missed one-shot alarm #${entry.id} (${entry.label})")
                continue
            }
            // 开机广播里没有精确闹钟的临时豁免，拿不到精确权限时退化为不精确闹钟
            if (scheduleAlarmEntry(context, updated, allowInexactFallback = true)) {
                rescheduled += updated
            } else {
                Log.w(TAG, "failed to reschedule alarm #${entry.id} after $action")
            }
        }
        AlarmRegistry.save(context, rescheduled)
        Log.i(TAG, "rescheduled ${rescheduled.size}/${entries.size} alarms after $action")
    }
}

internal fun AlarmEntry.afterBoot(now: Long): AlarmEntry? = when {
    triggerAt > now -> this
    repeat == ReminderRepeat.DAILY -> copy(triggerAt = nextDailyTrigger(triggerAt, now))
    else -> null
}

// Clock changes belong to BehaviorDiaryTimeReceiver. Each boot task can be disabled independently.
internal fun restoreAfterBoot(
    action: String?,
    restoreAccessibility: () -> Unit,
    restoreQuickEntry: () -> Unit,
    syncDiary: () -> Unit,
    restoreReminders: () -> Unit,
    syncCompanion: () -> Unit,
) {
    if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
    runCatching(restoreAccessibility).onFailure { Log.w(TAG, "restore accessibility entry failed", it) }
    runCatching(restoreQuickEntry).onFailure { Log.w(TAG, "show quick peek entry failed", it) }
    runCatching(syncDiary).onFailure { Log.w(TAG, "sync behavior diary failed", it) }
    runCatching(restoreReminders).onFailure { Log.w(TAG, "reschedule reminders failed", it) }
    // The 23:30 check reads the restored morning briefing, or falls back to the daily conversation.
    runCatching(syncCompanion).onFailure { Log.w(TAG, "sync companion alarm failed", it) }
}
