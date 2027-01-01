package me.rerere.rikkahub.data

import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.R
import me.rerere.rikkahub.overlayTestStrings
import me.rerere.rikkahub.service.BehaviorDiaryReceiver
import me.rerere.rikkahub.service.BehaviorDiaryScheduler
import me.rerere.rikkahub.service.buildBehaviorDiaryPrompt
import me.rerere.rikkahub.service.chooseBehaviorDiaryTarget
import me.rerere.rikkahub.service.isBehaviorDiaryTimeChange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlin.uuid.Uuid

class BehaviorDiaryTest {
    @Test
    fun summaryCalculatesTotalsTopAppsAndActivityBounds() {
        val summary = BehaviorDiaryCalculator.summarize(
            date = LocalDate.of(2026, 12, 31),
            foregroundMsByPackage = mapOf("chat" to 120_000L, "video" to 300_000L, "zero" to 0L),
            events = listOf(
                BehaviorDiaryEvent(1_000L, screenInteractive = true),
                BehaviorDiaryEvent(2_000L, keyguardHidden = true),
                BehaviorDiaryEvent(3_000L, countsAsActivity = false),
            ),
            appNames = mapOf("video" to "Video", "chat" to "Chat"),
            topCount = 1,
        )

        assertEquals(420_000L, summary.totalForegroundMs)
        assertEquals(listOf("video"), summary.topApps.map { it.packageName })
        assertEquals(1, summary.screenInteractiveCount)
        assertEquals(1, summary.unlockCount)
        assertEquals(1_000L, summary.firstActivityAt)
        assertEquals(2_000L, summary.lastActivityAt)
    }

    @Test
    fun noDataSummaryAndPromptStayExplicit() {
        val summary = BehaviorDiaryCalculator.summarize(
            LocalDate.of(2026, 12, 31),
            emptyMap(),
            emptyList()
        )
        assertTrue(!summary.hasData)
        val strings = overlayTestStrings("values")
        val emptyPrompt = buildBehaviorDiaryPrompt(summary, Locale.US, strings)
        assertTrue(emptyPrompt.contains("No phone usage data is available today"))
        assertFalse(emptyPrompt.contains("Total foreground time"))

        val permission = summary.copy(status = BehaviorDiarySummary.STATUS_NO_PERMISSION)
        val permissionPrompt = buildBehaviorDiaryPrompt(permission, Locale.US, strings)
        assertTrue(permissionPrompt.contains("Usage access"))
        assertFalse(permissionPrompt.contains("No phone usage data"))
        assertFalse(permissionPrompt.contains("Total foreground time"))
    }

    @Test
    fun chineseDiaryResourcesFormatUsageAndDistinguishMissingPermissionFromEmptyData() {
        val summary = BehaviorDiarySummary(
            date = "2026-12-31",
            totalForegroundMs = 3_720_000L,
            topApps = listOf(BehaviorDiaryApp("a", "A", 3_600_000L), BehaviorDiaryApp("b", "B", 120_000L)),
            screenInteractiveCount = 4,
            unlockCount = 3,
        )
        val empty = BehaviorDiarySummary(summary.date, status = BehaviorDiarySummary.STATUS_NO_DATA)
        val permission = empty.copy(status = BehaviorDiarySummary.STATUS_NO_PERMISSION)
        for (directory in listOf("values-zh", "values-zh-rCN")) {
            val strings = overlayTestStrings(directory)
            assertEquals("每日行为日记", strings(R.string.behavior_diary_notice_title))
            assertEquals("每日行为日记", strings(R.string.assistant_page_local_tools_behavior_diary_title))
            val prompt = buildBehaviorDiaryPrompt(summary, Locale.CHINA, strings)
            assertTrue(prompt.contains("总前台使用时长：1小时2分钟"))
            assertTrue(prompt.contains("最常用应用：A 1小时0分钟、B 2分钟"))
            assertTrue(prompt.contains("亮屏次数：4，解锁次数：3"))
            assertFalse(prompt.contains("首次活跃"))
            assertFalse(prompt.contains("最后活跃"))
            assertTrue(buildBehaviorDiaryPrompt(empty, Locale.CHINA, strings).contains("没有可用的手机使用数据"))
            assertTrue(buildBehaviorDiaryPrompt(permission, Locale.CHINA, strings).contains("使用情况访问权限"))
        }
    }

    @Test
    fun schedulerIsIdempotentForSameInstantAndMovesAfterDateChanges() {
        val zone = ZoneOffset.ofHours(8)
        val now = Instant.parse("2026-12-31T13:00:00Z").toEpochMilli()
        val first = BehaviorDiaryScheduler.nextTriggerAt(now, 22 * 60 + 30, zone)
        val second = BehaviorDiaryScheduler.nextTriggerAt(now, 22 * 60 + 30, zone)
        assertEquals(first, second)
        assertEquals(LocalDate.of(2026, 12, 31), Instant.ofEpochMilli(first).atZone(zone).toLocalDate())
        assertEquals(22, Instant.ofEpochMilli(first).atZone(zone).hour)
        assertEquals(30, Instant.ofEpochMilli(first).atZone(zone).minute)

        val after = Instant.parse("2026-12-31T15:00:00Z").toEpochMilli()
        val nextDate = BehaviorDiaryScheduler.nextTriggerAt(after, 22 * 60 + 30, zone)
        assertEquals(LocalDate.of(2027, 1, 1), Instant.ofEpochMilli(nextDate).atZone(zone).toLocalDate())
    }

    @Test
    fun timezoneChangeRecomputesTheNextLocalSendTime() {
        val now = Instant.parse("2026-12-31T15:00:00Z").toEpochMilli()
        val east = BehaviorDiaryScheduler.nextSchedule(now, 22 * 60 + 30, ZoneOffset.ofHours(8))
        val west = BehaviorDiaryScheduler.nextSchedule(now, 22 * 60 + 30, ZoneOffset.ofHours(-5))

        assertEquals(LocalDate.of(2027, 1, 1), east.date)
        assertEquals(Instant.parse("2027-01-01T14:30:00Z"), Instant.ofEpochMilli(east.triggerAt))
        assertEquals(LocalDate.of(2026, 12, 31), west.date)
        assertEquals(Instant.parse("2027-01-01T03:30:00Z"), Instant.ofEpochMilli(west.triggerAt))
    }

    @Test
    fun springForwardGapDoesNotShiftTheNextDaysConfiguredTime() {
        val zone = ZoneId.of("America/New_York")
        // 02:30 is skipped on March 14. The next day has a normal 02:30 again.
        val now = Instant.parse("2027-03-14T08:00:00Z").toEpochMilli()
        val next = BehaviorDiaryScheduler.nextSchedule(now, 2 * 60 + 30, zone)
        assertEquals(Instant.parse("2027-03-15T06:30:00Z"), Instant.ofEpochMilli(next.triggerAt))
    }

    @Test
    fun fallBackOverlapUsesOnlyTheFirstOccurrenceOfTheConfiguredTime() {
        val zone = ZoneId.of("America/New_York")
        val now = Instant.parse("2027-11-07T05:00:00Z").toEpochMilli()
        val first = BehaviorDiaryScheduler.nextSchedule(now, 90, zone)
        val next = BehaviorDiaryScheduler.nextSchedule(first.triggerAt, 90, zone)
        assertEquals(Instant.parse("2027-11-07T05:30:00Z"), Instant.ofEpochMilli(first.triggerAt))
        assertEquals(Instant.parse("2027-11-08T06:30:00Z"), Instant.ofEpochMilli(next.triggerAt))
    }

    @Test
    fun alarmRegistrationUsesExactWhenAllowedAndFallsBackOnceWhenDeniedOrRevoked() {
        val calls = mutableListOf<String>()
        BehaviorDiaryScheduler.scheduleAlarm({ true }, { calls += "exact" }, { calls += "inexact" })
        assertEquals(listOf("exact"), calls)
        calls.clear()
        BehaviorDiaryScheduler.scheduleAlarm({ false }, { calls += "exact" }, { calls += "inexact" })
        assertEquals(listOf("inexact"), calls)
        calls.clear()
        BehaviorDiaryScheduler.scheduleAlarm(
            canScheduleExact = { true },
            exact = {
                calls += "exact"
                throw SecurityException("revoked")
            },
            inexact = { calls += "inexact" },
        )
        assertEquals(listOf("exact", "inexact"), calls)
    }

    @Test
    fun aDelayedAlarmCannotOverwriteTodaysSkipOrSendGuard() {
        val today = LocalDate.of(2027, 1, 1)
        assertFalse(shouldDeliverBehaviorDiary(today, today.minusDays(1), lastProcessedDate = today))
        assertFalse(shouldDeliverBehaviorDiary(today, today.plusDays(1), lastProcessedDate = null))
    }

    @Test
    fun consecutiveSchedulesCarryTheNextDateAndDeliverOncePerDay() {
        val zone = ZoneOffset.ofHours(8)
        val first = BehaviorDiaryScheduler.nextSchedule(
            Instant.parse("2026-12-31T13:00:00Z").toEpochMilli(),
            22 * 60 + 30,
            zone,
        )
        val second = BehaviorDiaryScheduler.nextSchedule(first.triggerAt + 1, 22 * 60 + 30, zone)

        assertEquals(LocalDate.of(2026, 12, 31), first.date)
        assertEquals(LocalDate.of(2027, 1, 1), second.date)
        assertNotEquals(first.date, second.date)
        assertTrue(shouldDeliverBehaviorDiary(first.date, first.date, null))
        assertFalse(shouldDeliverBehaviorDiary(first.date, first.date, first.date))
        assertTrue(shouldDeliverBehaviorDiary(second.date, second.date, first.date))
    }

    @Test
    fun delayedDeliveryUsesScheduledDayAcrossMidnightAndOnlyOnce() {
        val scheduledDay = LocalDate.of(2026, 12, 31)
        val afterMidnight = LocalDate.of(2027, 1, 1)

        assertEquals(
            scheduledDay,
            behaviorDiaryDeliveryDate(afterMidnight, scheduledDay, lastProcessedDate = null),
        )
        assertEquals(
            null,
            behaviorDiaryDeliveryDate(afterMidnight, scheduledDay, lastProcessedDate = scheduledDay),
        )
        assertEquals(
            afterMidnight,
            behaviorDiaryDeliveryDate(afterMidnight, scheduledDate = null, lastProcessedDate = scheduledDay),
        )
        assertEquals(
            null,
            behaviorDiaryDeliveryDate(afterMidnight, scheduledDay.minusDays(1), lastProcessedDate = null),
        )
        assertTrue(isBehaviorDiaryAlarmDue(nowMillis = 2_000L, scheduledTriggerAt = 1_000L))
        assertFalse(isBehaviorDiaryAlarmDue(nowMillis = 999L, scheduledTriggerAt = 1_000L))
    }

    @Test
    fun reschedulingKeepsTheNextAlarmDateAndDoesNotBackfillOlderDates() {
        val zone = ZoneOffset.ofHours(8)
        val beforeSend = Instant.parse("2026-12-31T13:00:00Z").toEpochMilli()
        val afterSend = Instant.parse("2026-12-31T15:00:01Z").toEpochMilli()

        val current = BehaviorDiaryScheduler.nextSchedule(beforeSend, 22 * 60 + 30, zone)
        val next = BehaviorDiaryScheduler.nextSchedule(afterSend, 22 * 60 + 30, zone)
        assertEquals(LocalDate.of(2026, 12, 31), current.date)
        assertEquals(LocalDate.of(2027, 1, 1), next.date)
        assertEquals(
            null,
            behaviorDiaryDeliveryDate(
                today = LocalDate.of(2027, 1, 2),
                scheduledDate = LocalDate.of(2026, 12, 31),
                lastProcessedDate = null,
            ),
        )
    }

    @Test
    fun missingPermissionAndNoDataRemainVisibleByDefault() {
        assertFalse(BehaviorDiaryPrefs.DEFAULT_SKIP_WHEN_NO_DATA)
        assertFalse(shouldSkipBehaviorDiaryNoData(hasData = false, skipWhenNoData = false))
        assertTrue(shouldSkipBehaviorDiaryNoData(hasData = false, skipWhenNoData = true))
        assertFalse(shouldSkipBehaviorDiaryNoData(hasData = true, skipWhenNoData = true))
    }

    @Test
    fun fallbackConversationIsUsedWhenConfiguredSelectionIsUnavailable() {
        val configured = Uuid.parse("00000000-0000-0000-0000-000000000001")
        val fallback = Uuid.parse("00000000-0000-0000-0000-000000000002")

        assertEquals(fallback, chooseBehaviorDiaryTarget(configured, fallback) { false })
        assertEquals(configured, chooseBehaviorDiaryTarget(configured, fallback) { true })
        assertEquals(fallback, chooseBehaviorDiaryTarget(null, fallback) { true })
    }

    @Test
    fun timeChangesUseTheDiaryReceiverWithoutChangingBootReceiverSemantics() {
        assertTrue(isBehaviorDiaryTimeChange(Intent.ACTION_TIME_CHANGED))
        assertTrue(isBehaviorDiaryTimeChange(Intent.ACTION_TIMEZONE_CHANGED))
        assertFalse(isBehaviorDiaryTimeChange(Intent.ACTION_BOOT_COMPLETED))
        assertFalse(isBehaviorDiaryTimeChange(Intent.ACTION_MY_PACKAGE_REPLACED))
    }

    @Test
    fun clearingSummariesKeepsTheSameDaySendGuard() {
        val context = DiaryPrefsContext()
        val today = LocalDate.of(2026, 12, 31)
        val summary = BehaviorDiarySummary(today.toString(), totalForegroundMs = 1L)
        BehaviorDiaryStore.save(context, summary, 30)
        BehaviorDiaryPrefs.markProcessed(context, summary.date)
        assertEquals(listOf(summary), BehaviorDiaryStore.list(context))
        BehaviorDiaryStore.clear(context)
        assertTrue(BehaviorDiaryStore.list(context).isEmpty())
        val processed = LocalDate.parse(BehaviorDiaryPrefs.lastProcessedDate(context))
        assertFalse(shouldDeliverBehaviorDiary(today, today, processed))
    }

    @Test
    fun disabledWakeGateRecordsLocallyAndReopeningNeverReplaysThatDay() = runTest {
        val context = DiaryPrefsContext()
        val date = LocalDate.of(2026, 12, 31)
        val now = date.atTime(22, 30).atZone(ZoneId.systemDefault())
        val collected = mutableListOf<LocalDate>()
        val queued = mutableListOf<String>()
        suspend fun trigger(at: Long) {
            BehaviorDiaryReceiver().deliver(
                context,
                nowMillis = at,
                collect = { _, day ->
                    collected += day
                    BehaviorDiarySummary(day.toString(), totalForegroundMs = 60_000L)
                },
                postNotice = { _, summary -> queued += summary.date },
            )
        }

        BehaviorDiaryPrefs.setEnabled(context, true)
        WakePrefs.setAiMessageEnabled(context, false)
        val due = now.toInstant().toEpochMilli()
        BehaviorDiaryPrefs.setSchedule(context, date, due)
        trigger(due)
        assertEquals(listOf(BehaviorDiarySummary(date.toString(), 60_000L)), BehaviorDiaryStore.list(context))
        assertEquals(date.toString(), BehaviorDiaryPrefs.lastProcessedDate(context))
        assertTrue(queued.isEmpty())

        WakePrefs.setAiMessageEnabled(context, true)
        trigger(due + 1)
        assertEquals(listOf(date), collected)
        assertTrue(queued.isEmpty())

        val tomorrow = date.plusDays(1)
        val next = now.plusDays(1).toInstant().toEpochMilli()
        BehaviorDiaryPrefs.setSchedule(context, tomorrow, next)
        trigger(next - 1)
        assertEquals(listOf(date), collected)
        trigger(next)
        trigger(next + 1)
        assertEquals(listOf(date, tomorrow), collected)
        assertEquals(listOf(tomorrow.toString()), queued)
        assertEquals(tomorrow.toString(), BehaviorDiaryPrefs.lastProcessedDate(context))
    }

    @Test
    fun delayedPermissionStatusIsStoredOnceAndOnlyQueuedWhenAllowed() = runTest {
        val date = LocalDate.of(2026, 12, 31)
        val midnight = date.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val missing = BehaviorDiarySummary(date.toString(), status = BehaviorDiarySummary.STATUS_NO_PERMISSION)
        for (skip in listOf(false, true)) {
            val context = DiaryPrefsContext()
            BehaviorDiaryPrefs.setEnabled(context, true)
            BehaviorDiaryPrefs.setSchedule(context, date, midnight - 60_000)
            BehaviorDiaryPrefs.setSkipWhenNoData(context, skip)
            val queued = mutableListOf<BehaviorDiarySummary>()
            repeat(2) {
                BehaviorDiaryReceiver().deliver(
                    context,
                    nowMillis = midnight + 60_000,
                    collect = { _, day -> missing.copy(date = day.toString()) },
                    postNotice = { _, summary -> queued += summary },
                )
            }
            assertEquals(listOf(missing), BehaviorDiaryStore.list(context))
            assertEquals(date.toString(), BehaviorDiaryPrefs.lastProcessedDate(context))
            assertEquals(if (skip) emptyList() else listOf(missing), queued)
        }
    }

    @Test
    fun disabledDiaryIgnoresAPendingBroadcastEvenWithTheWakeGateOpen() = runTest {
        val context = DiaryPrefsContext()
        WakePrefs.setAiMessageEnabled(context, true)
        BehaviorDiaryReceiver().deliver(
            context,
            collect = { _, _ -> error("disabled diary collected usage") },
            postNotice = { _, _ -> error("disabled diary queued a notice") },
        )
        assertTrue(BehaviorDiaryStore.list(context).isEmpty())
        assertEquals(null, BehaviorDiaryPrefs.lastProcessedDate(context))
    }

    @Test
    fun promptIncludesOnlyAvailableFieldsAndStyleGuidance() {
        val strings = overlayTestStrings("values")
        assertEquals("Daily behavior diary", strings(R.string.behavior_diary_notice_title))
        val prompt = buildBehaviorDiaryPrompt(
            BehaviorDiarySummary(
                date = "2026-12-31",
                totalForegroundMs = 3_600_000L,
                topApps = listOf(BehaviorDiaryApp("p", "Example", 3_600_000L)),
                screenInteractiveCount = 4,
                unlockCount = 3,
                firstActivityAt = 0L,
                lastActivityAt = 60_000L,
            ),
            Locale.US,
            strings,
        )
        assertTrue(prompt.contains("Example"))
        assertTrue(prompt.contains("First activity"))
        assertTrue(prompt.contains("Last activity"))
        assertTrue(prompt.contains("Screen-on count: 4"))
        assertTrue(prompt.contains("2-4 sentences"))
        assertTrue(prompt.contains("Do not invent missing data"))
    }
}

// Exercise the real store, wake gate and diary preferences with independent in-memory files.
private class DiaryPrefsContext : ContextWrapper(null) {
    private val files = mutableMapOf<String, MutableMap<String, Any?>>()

    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        val values = files.getOrPut(name) { mutableMapOf() }
        return Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(SharedPreferences::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getBoolean", "getInt", "getLong", "getString" -> values[args[0]] ?: args[1]
                "edit" -> editor(values)
                else -> error("Unexpected preferences call: ${method.name}")
            }
        } as SharedPreferences
    }

    private fun editor(values: MutableMap<String, Any?>): SharedPreferences.Editor {
        val pending = mutableMapOf<String, Any?>()
        return Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "putBoolean", "putInt", "putLong", "putString", "remove" -> {
                    pending[args[0] as String] = args.getOrNull(1)
                    proxy
                }
                "apply" -> pending.forEach { (key, value) ->
                    if (value == null) values.remove(key) else values[key] = value
                }
                else -> error("Unexpected editor call: ${method.name}")
            }
        } as SharedPreferences.Editor
    }
}
