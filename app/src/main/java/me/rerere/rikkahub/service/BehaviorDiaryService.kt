package me.rerere.rikkahub.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.BehaviorDiaryCalculator
import me.rerere.rikkahub.data.BehaviorDiaryEvent
import me.rerere.rikkahub.data.BehaviorDiaryPrefs
import me.rerere.rikkahub.data.BehaviorDiaryStore
import me.rerere.rikkahub.data.BehaviorDiarySummary
import me.rerere.rikkahub.data.WakePrefs
import me.rerere.rikkahub.data.ai.tools.local.computeForegroundTime
import me.rerere.rikkahub.data.ai.tools.local.resolveAppName
import me.rerere.rikkahub.data.ai.tools.local.resolveLauncherPackages
import me.rerere.rikkahub.data.behaviorDiaryDeliveryDate
import me.rerere.rikkahub.data.isBehaviorDiaryAlarmDue
import me.rerere.rikkahub.data.shouldSkipBehaviorDiaryNoData
import me.rerere.rikkahub.utils.hasUsageStatsPermission
import org.koin.java.KoinJavaComponent
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.uuid.Uuid

private const val TAG = "BehaviorDiary"
private const val ACTION_BEHAVIOR_DIARY = "me.rerere.rikkahub.action.BEHAVIOR_DIARY"
private const val REQUEST_CODE = 0x4244
private val behaviorDiaryDeliveryLock = Mutex()

internal data class BehaviorDiarySchedule(
    val triggerAt: Long,
    val date: LocalDate,
)

internal object BehaviorDiaryScheduler {
    fun restoreIfMissing(context: Context) {
        if (BehaviorDiaryPrefs.enabled(context) && existingAlarm(context) == null) sync(context)
    }

    fun sync(context: Context, now: Long = System.currentTimeMillis()) {
        if (!BehaviorDiaryPrefs.enabled(context)) {
            cancel(context)
            return
        }
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val schedule = nextSchedule(
            now = now,
            sendMinutes = BehaviorDiaryPrefs.sendTimeMinutes(context),
            zone = ZoneId.systemDefault(),
        )
        val pending = pendingIntent(context)
        BehaviorDiaryPrefs.setSchedule(context, schedule.date, schedule.triggerAt)
        runCatching {
            scheduleAlarm(
                canScheduleExact = { Build.VERSION.SDK_INT < 31 || alarmManager.canScheduleExactAlarms() },
                exact = {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        schedule.triggerAt,
                        pending
                    )
                },
                inexact = { alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, schedule.triggerAt, pending) },
            )
        }.onFailure {
            // A token without a registered alarm would prevent restoreIfMissing from retrying.
            cancel(context)
            Log.w(TAG, "schedule failed", it)
        }
    }

    internal fun scheduleAlarm(canScheduleExact: () -> Boolean, exact: () -> Unit, inexact: () -> Unit) {
        try {
            if (canScheduleExact()) return exact()
        } catch (_: SecurityException) {
            // Exact-alarm access may be revoked between the permission check and registration.
        }
        inexact()
    }

    internal fun nextSchedule(now: Long, sendMinutes: Int, zone: ZoneId): BehaviorDiarySchedule {
        val triggerAt = nextTriggerAt(now, sendMinutes, zone)
        return BehaviorDiarySchedule(
            triggerAt = triggerAt,
            date = Instant.ofEpochMilli(triggerAt).atZone(zone).toLocalDate(),
        )
    }

    internal fun nextTriggerAt(now: Long, sendMinutes: Int, zone: ZoneId): Long {
        val minutes = sendMinutes.coerceIn(0, 23 * 60 + 59)
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val time = LocalTime.of(minutes / 60, minutes % 60)
        val target = today.atTime(time).atZone(zone).toInstant().toEpochMilli()
        // A DST gap can move today's target forward. Resolve tomorrow from the configured time.
        return if (target > now) target else today.plusDays(1).atTime(time).atZone(zone).toInstant().toEpochMilli()
    }

    fun cancel(context: Context) {
        BehaviorDiaryPrefs.clearScheduledDate(context)
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val pending = existingAlarm(context) ?: return
        runCatching { alarmManager?.cancel(pending) }
        runCatching { pending.cancel() }
    }

    private fun existingAlarm(context: Context): PendingIntent? = PendingIntent.getBroadcast(
        context,
        REQUEST_CODE,
        Intent(context, BehaviorDiaryReceiver::class.java).setAction(ACTION_BEHAVIOR_DIARY),
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST_CODE,
        Intent(context, BehaviorDiaryReceiver::class.java).setAction(ACTION_BEHAVIOR_DIARY),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

class BehaviorDiaryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_BEHAVIOR_DIARY) return
        val pending = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                behaviorDiaryDeliveryLock.withLock {
                    deliver(appContext)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "delivery failed", t)
            } finally {
                runCatching { BehaviorDiaryScheduler.sync(appContext) }
                pending.finish()
            }
        }
    }

    internal suspend fun deliver(
        context: Context,
        nowMillis: Long = System.currentTimeMillis(),
        collect: (Context, LocalDate) -> BehaviorDiarySummary = ::collectSummary,
        postNotice: suspend (Context, BehaviorDiarySummary) -> Unit = ::postDiaryNotice,
    ) {
        if (!BehaviorDiaryPrefs.enabled(context)) return
        val today = Instant.ofEpochMilli(nowMillis).atZone(ZoneId.systemDefault()).toLocalDate()
        val scheduledTriggerAt = BehaviorDiaryPrefs.scheduledTriggerAt(context)
        // A duplicate PendingIntent can arrive after the first delivery has already scheduled the
        // next day. Do not treat that future alarm as due yet.
        if (!isBehaviorDiaryAlarmDue(nowMillis, scheduledTriggerAt)) return
        // The date is persisted when the alarm is scheduled. The PendingIntent is intentionally
        // date-free, so this remains stable when the receiver schedules the next alarm. A delivery
        // after midnight therefore completes the persisted scheduled date rather than today's
        // partial summary.
        val scheduledDate = BehaviorDiaryPrefs.scheduledDate(context)
            ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val lastProcessedDate = BehaviorDiaryPrefs.lastProcessedDate(context)
            ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val deliveryDate = behaviorDiaryDeliveryDate(today, scheduledDate, lastProcessedDate) ?: return
        val date = deliveryDate.toString()

        val summary = collect(context, deliveryDate)
        BehaviorDiaryStore.save(context, summary, BehaviorDiaryPrefs.retentionDays(context))
        val skip = shouldSkipBehaviorDiaryNoData(
            hasData = summary.hasData,
            skipWhenNoData = BehaviorDiaryPrefs.skipWhenNoData(context),
        )
        if (!skip && WakePrefs.aiMessageEnabled(context)) {
            postNotice(context, summary)
            Log.i(TAG, "diary notice queued for $date")
        } else {
            Log.i(TAG, "diary recorded without AI message for $date (status=${summary.status})")
        }
        // A local-only day is final too. Enqueuing a notice does not confirm an AI reply.
        BehaviorDiaryPrefs.markProcessed(context, date)
    }

    private suspend fun postDiaryNotice(context: Context, summary: BehaviorDiarySummary) {
        val date = summary.date
        val chatService = KoinJavaComponent.getKoin().get<ChatService>()
        val fallback = CompanionPrefs.dailyConversationId(context)
        val configured = BehaviorDiaryPrefs.targetConversationId(context)
            .let { raw -> runCatching { Uuid.parse(raw) }.getOrNull() }
        val configuredAvailable = configured?.let { chatService.getConversation(it) != null } == true
        val target = chooseBehaviorDiaryTarget(configured, fallback) { id ->
            id == configured && configuredAvailable
        }
        chatService.ensureConversationLoaded(target)
        chatService.postNotice(
            conversationId = target,
            key = "behavior-diary-$date",
            notice = UIMessagePart.Notice(
                title = context.getString(R.string.behavior_diary_notice_title),
                text = buildBehaviorDiaryPrompt(
                    summary,
                    context.resources.configuration.locales[0],
                    context::getString,
                ),
                metadata = buildJsonObject {
                    put("behavior_diary", true)
                    put("date", date)
                    put("status", summary.status)
                },
            ),
            wakeWhenPaused = true,
        )
    }

    @Suppress("DEPRECATION", "NewApi")
    private fun collectSummary(context: Context, date: LocalDate): BehaviorDiarySummary {
        if (!context.hasUsageStatsPermission()) {
            return BehaviorDiarySummary(
                date = date.toString(),
                status = BehaviorDiarySummary.STATUS_NO_PERMISSION,
            )
        }
        val manager = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return BehaviorDiarySummary(date.toString(), status = BehaviorDiarySummary.STATUS_NO_DATA)
        val zone = ZoneId.systemDefault()
        val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val packages = resolveLauncherPackages(context.packageManager)
        val foreground = computeForegroundTime(manager, start, minOf(end, System.currentTimeMillis()), packages)
        val events = mutableListOf<BehaviorDiaryEvent>()
        val usageEvents = manager.queryEvents(start, minOf(end, System.currentTimeMillis()))
        val event = UsageEvents.Event()
        while (usageEvents.hasNextEvent()) {
            usageEvents.getNextEvent(event)
            val type = event.eventType
            events += BehaviorDiaryEvent(
                timestamp = event.timeStamp,
                packageName = event.packageName,
                countsAsActivity = type == UsageEvents.Event.ACTIVITY_RESUMED ||
                    type == UsageEvents.Event.MOVE_TO_FOREGROUND ||
                    type == UsageEvents.Event.SCREEN_INTERACTIVE ||
                    type == UsageEvents.Event.KEYGUARD_HIDDEN,
                screenInteractive = type == UsageEvents.Event.SCREEN_INTERACTIVE,
                keyguardHidden = type == UsageEvents.Event.KEYGUARD_HIDDEN,
            )
        }
        val appNames = foreground.keys.associateWith { resolveAppName(context.packageManager, it) }
        return BehaviorDiaryCalculator.summarize(date, foreground, events, appNames)
    }
}

internal fun chooseBehaviorDiaryTarget(
    configured: Uuid?,
    fallback: Uuid,
    exists: (Uuid) -> Boolean,
): Uuid = configured?.takeIf(exists) ?: fallback

internal fun isBehaviorDiaryTimeChange(action: String?): Boolean =
    action == Intent.ACTION_TIME_CHANGED || action == Intent.ACTION_TIMEZONE_CHANGED

class BehaviorDiaryTimeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!isBehaviorDiaryTimeChange(intent.action)) return
        runCatching { BehaviorDiaryScheduler.sync(context.applicationContext) }
            .onFailure { Log.w(TAG, "reschedule after time change failed", it) }
    }
}

internal fun buildBehaviorDiaryPrompt(
    summary: BehaviorDiarySummary,
    locale: Locale,
    string: (Int) -> String,
): String = buildString {
    fun format(id: Int, vararg args: Any) = String.format(locale, string(id), *args)

    fun duration(milliseconds: Long): String {
        val minutes = (milliseconds / 60_000L).coerceAtLeast(0L)
        return if (minutes < 60) {
            format(R.string.behavior_diary_prompt_duration_minutes, minutes)
        } else {
            format(R.string.behavior_diary_prompt_duration_hours, minutes / 60, minutes % 60)
        }
    }

    appendLine(string(R.string.behavior_diary_prompt_intro))
    appendLine(string(R.string.behavior_diary_prompt_rules))
    if (summary.status == BehaviorDiarySummary.STATUS_NO_PERMISSION) {
        appendLine(string(R.string.behavior_diary_prompt_no_permission))
        return@buildString
    }
    if (!summary.hasData) {
        appendLine(string(R.string.behavior_diary_prompt_no_data))
        return@buildString
    }
    appendLine(format(R.string.behavior_diary_prompt_total_foreground, duration(summary.totalForegroundMs)))
    if (summary.topApps.isNotEmpty()) {
        val topApps = summary.topApps.joinToString(string(R.string.behavior_diary_prompt_top_apps_separator)) {
            format(R.string.behavior_diary_prompt_top_app, it.appName, duration(it.foregroundMs))
        }
        appendLine(format(R.string.behavior_diary_prompt_top_apps, topApps))
    }
    appendLine(format(R.string.behavior_diary_prompt_screen_stats, summary.screenInteractiveCount, summary.unlockCount))
    val formatter = DateTimeFormatter.ofPattern("HH:mm", locale).withZone(ZoneId.systemDefault())
    summary.firstActivityAt?.let {
        appendLine(format(R.string.behavior_diary_prompt_first_activity, formatter.format(Instant.ofEpochMilli(it))))
    }
    summary.lastActivityAt?.let {
        appendLine(format(R.string.behavior_diary_prompt_last_activity, formatter.format(Instant.ofEpochMilli(it))))
    }
    append(string(R.string.behavior_diary_prompt_closing))
}
