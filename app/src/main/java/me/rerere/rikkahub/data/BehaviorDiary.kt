package me.rerere.rikkahub.data

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.LocalDate
import java.util.Locale

/** A deliberately small, local-only record of one day's device activity. */
@Serializable
data class BehaviorDiaryApp(
    val packageName: String,
    val appName: String,
    val foregroundMs: Long,
)

@Serializable
data class BehaviorDiarySummary(
    val date: String,
    val totalForegroundMs: Long = 0,
    val topApps: List<BehaviorDiaryApp> = emptyList(),
    val screenInteractiveCount: Int = 0,
    val unlockCount: Int = 0,
    val firstActivityAt: Long? = null,
    val lastActivityAt: Long? = null,
    val status: String = STATUS_OK,
) {
    val hasData: Boolean
        get() = totalForegroundMs > 0L || topApps.isNotEmpty() || screenInteractiveCount > 0 ||
            unlockCount > 0 || firstActivityAt != null || lastActivityAt != null

    companion object {
        const val STATUS_OK = "ok"
        const val STATUS_NO_PERMISSION = "no_permission"
        const val STATUS_NO_DATA = "no_data"
    }
}

/** Android UsageEvents are converted to this platform-neutral shape before calculation. */
data class BehaviorDiaryEvent(
    val timestamp: Long,
    val packageName: String? = null,
    val countsAsActivity: Boolean = true,
    val screenInteractive: Boolean = false,
    val keyguardHidden: Boolean = false,
)

object BehaviorDiaryCalculator {
    fun summarize(
        date: LocalDate,
        foregroundMsByPackage: Map<String, Long>,
        events: List<BehaviorDiaryEvent>,
        appNames: Map<String, String> = emptyMap(),
        topCount: Int = 5,
    ): BehaviorDiarySummary {
        val apps = foregroundMsByPackage.asSequence()
            .filter { it.value > 0L }
            .sortedByDescending { it.value }
            .take(topCount.coerceIn(1, 10))
            .map { (packageName, foregroundMs) ->
                BehaviorDiaryApp(
                    packageName = packageName,
                    appName = appNames[packageName].orEmpty().ifBlank { packageName },
                    foregroundMs = foregroundMs,
                )
            }
            .toList()
        val activityEvents = events.filter { it.countsAsActivity }
        return BehaviorDiarySummary(
            date = date.toString(),
            totalForegroundMs = foregroundMsByPackage.values.sumOf { it.coerceAtLeast(0L) },
            topApps = apps,
            screenInteractiveCount = events.count { it.screenInteractive },
            unlockCount = events.count { it.keyguardHidden },
            firstActivityAt = activityEvents.minOfOrNull { it.timestamp },
            lastActivityAt = activityEvents.maxOfOrNull { it.timestamp },
            status = if (foregroundMsByPackage.values.any { it > 0L } || activityEvents.isNotEmpty()) {
                BehaviorDiarySummary.STATUS_OK
            } else {
                BehaviorDiarySummary.STATUS_NO_DATA
            },
        )
    }
}

object BehaviorDiaryStore {
    private const val PREFS = "behavior_diary_store"
    private const val KEY_SUMMARIES = "summaries"
    private val json = Json { ignoreUnknownKeys = true }

    fun list(context: Context): List<BehaviorDiarySummary> = runCatching {
        json.decodeFromString<List<BehaviorDiarySummary>>(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_SUMMARIES, "[]") ?: "[]"
        )
    }.getOrDefault(emptyList())

    fun save(context: Context, summary: BehaviorDiarySummary, retentionDays: Int) {
        val retained = (list(context).filterNot { it.date == summary.date } + summary)
            .sortedByDescending { it.date }
            .take(retentionDays.coerceIn(1, 365))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SUMMARIES, json.encodeToString(retained))
            .apply()
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_SUMMARIES)
            .apply()
    }
}

object BehaviorDiaryPrefs {
    private const val PREFS = "behavior_diary_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_SEND_MINUTES = "send_minutes"
    private const val KEY_TARGET = "target_conversation"
    private const val KEY_SKIP_NO_DATA = "skip_no_data"
    private const val KEY_RETENTION_DAYS = "retention_days"

    // Keep the stored key from earlier builds. Skipping or recording locally also consumes the date.
    private const val KEY_LAST_PROCESSED_DATE = "last_sent_date"
    private const val KEY_SCHEDULED_DATE = "scheduled_date"
    private const val KEY_SCHEDULED_TRIGGER_AT = "scheduled_trigger_at"
    const val DEFAULT_SEND_MINUTES = 22 * 60 + 30
    const val DEFAULT_RETENTION_DAYS = 30
    const val DEFAULT_SKIP_WHEN_NO_DATA = false

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, value).apply()
    }

    fun sendTimeMinutes(context: Context): Int =
        prefs(context).getInt(KEY_SEND_MINUTES, DEFAULT_SEND_MINUTES).coerceIn(0, 23 * 60 + 59)

    fun sendTimeText(context: Context): String {
        val minutes = sendTimeMinutes(context)
        return "%02d:%02d".format(Locale.ROOT, minutes / 60, minutes % 60)
    }

    fun setSendTimeText(context: Context, value: String): Boolean {
        val parts = value.trim().split(':')
        val hours = parts.getOrNull(0)?.toIntOrNull()
        val minutes = parts.getOrNull(1)?.toIntOrNull()
        if (hours == null || minutes == null || hours !in 0..23 || minutes !in 0..59) return false
        prefs(context).edit().putInt(KEY_SEND_MINUTES, hours * 60 + minutes).apply()
        return true
    }

    fun targetConversationId(context: Context): String =
        prefs(context).getString(KEY_TARGET, "")?.trim().orEmpty()

    fun setTargetConversationId(context: Context, value: String) {
        prefs(context).edit().putString(KEY_TARGET, value.trim()).apply()
    }

    fun skipWhenNoData(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SKIP_NO_DATA, DEFAULT_SKIP_WHEN_NO_DATA)

    fun setSkipWhenNoData(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_SKIP_NO_DATA, value).apply()
    }

    fun retentionDays(context: Context): Int =
        prefs(context).getInt(KEY_RETENTION_DAYS, DEFAULT_RETENTION_DAYS).coerceIn(1, 365)

    fun setRetentionDays(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_RETENTION_DAYS, value.coerceIn(1, 365)).apply()
    }

    fun lastProcessedDate(context: Context): String? = prefs(context).getString(KEY_LAST_PROCESSED_DATE, null)

    fun markProcessed(context: Context, date: String) {
        prefs(context).edit().putString(KEY_LAST_PROCESSED_DATE, date).apply()
    }

    fun scheduledDate(context: Context): String? = prefs(context).getString(KEY_SCHEDULED_DATE, null)

    fun setSchedule(context: Context, date: LocalDate, triggerAt: Long) {
        prefs(context).edit()
            .putString(KEY_SCHEDULED_DATE, date.toString())
            .putLong(KEY_SCHEDULED_TRIGGER_AT, triggerAt)
            .apply()
    }

    fun clearScheduledDate(context: Context) {
        prefs(context).edit()
            .remove(KEY_SCHEDULED_DATE)
            .remove(KEY_SCHEDULED_TRIGGER_AT)
            .apply()
    }

    fun scheduledTriggerAt(context: Context): Long? =
        prefs(context).getLong(KEY_SCHEDULED_TRIGGER_AT, Long.MIN_VALUE)
            .takeUnless { it == Long.MIN_VALUE }

    fun skipToday(context: Context) {
        markProcessed(context, LocalDate.now().toString())
    }
}

/**
 * Returns the diary date represented by an alarm delivery, or null when it must be ignored.
 *
 * [scheduledDate] is the local calendar date for which the currently registered alarm was
 * scheduled. It is persisted independently of the date-free PendingIntent, so delivery after
 * midnight can still finish the previous day's diary. Only the scheduled date and the immediately
 * following local date are accepted. Older dates are missed alarms and are intentionally skipped.
 */
internal fun behaviorDiaryDeliveryDate(
    today: LocalDate,
    scheduledDate: LocalDate?,
    lastProcessedDate: LocalDate?,
): LocalDate? {
    val intendedDate = scheduledDate ?: today
    if (intendedDate.isAfter(today) || intendedDate.isBefore(today.minusDays(1))) return null
    // A late broadcast must not replace today's processing or "skip today" marker.
    if (lastProcessedDate == intendedDate || lastProcessedDate == today) return null
    return intendedDate
}

internal fun isBehaviorDiaryAlarmDue(nowMillis: Long, scheduledTriggerAt: Long?): Boolean =
    scheduledTriggerAt == null || nowMillis >= scheduledTriggerAt

internal fun shouldDeliverBehaviorDiary(
    today: LocalDate,
    scheduledDate: LocalDate?,
    lastProcessedDate: LocalDate?,
): Boolean = behaviorDiaryDeliveryDate(today, scheduledDate, lastProcessedDate) != null

internal fun shouldSkipBehaviorDiaryNoData(hasData: Boolean, skipWhenNoData: Boolean): Boolean =
    !hasData && skipWhenNoData
