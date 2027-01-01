package me.rerere.rikkahub.service

import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.silentCompletionChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

class ChatNotificationManagerTest {
    private fun completion(id: Uuid) =
        AppEvent.ChatGenerationEnded(id, "assistant", "done", AgentFinishReason.Completed)

    private class DeliveryFixture(scope: CoroutineScope) {
        val coordinator = AssistantOverlayCoordinator()
        val status = LiveUpdateStatus()
        val cancelled = mutableListOf<Int>()
        val posted = mutableListOf<Pair<Uuid, NotificationSilence>>()
        val owners = ChatNotificationOwners { cancelled += it }
        var foreground = false
        var enabled = true
        val delivery = ChatCompletionDelivery(
            scope = scope,
            isForeground = { foreground },
            notificationsEnabled = { enabled },
            forgetLiveUpdate = { id ->
                owners.forgetLiveUpdate(id)
                status.clear(id)
            },
        ) { event, revision ->
            owners.postCompletedGuarded(event, coordinator, revision, screenVisible = true) {
                posted += event.conversationId to it
                true
            }
        }

        fun start(id: Uuid) {
            delivery.interrupt(id)
            owners.postLiveUpdateFinal(id) { true }
            status.markActive(id)
        }

        fun finish(event: AppEvent.ChatGenerationEnded) {
            val id = event.conversationId
            if (delivery.isHolding(id)) return
            start(id)
            delivery.hold(event, coordinator.notificationPresence.value.revision) {
                owners.cancelLiveUpdateNotification(id)
                status.clear(id)
            }
        }
    }

    private fun checkInterruptedAlert(reason: AgentFinishReason?) = runTest {
        val first = Uuid.random()
        val next = Uuid.random()
        val fixture = DeliveryFixture(this)
        fixture.coordinator.onVoiceSessionShown(Any(), first)
        fixture.finish(completion(first).copy(finishReason = reason))
        testScheduler.advanceTimeBy(LIVE_UPDATE_COMPLETED_HOLD_MS - 1)
        assertTrue(fixture.posted.isEmpty())
        fixture.start(next)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(first to NotificationSilence.LOUD), fixture.posted)
        assertTrue(fixture.cancelled.isEmpty())
        assertEquals(next, fixture.status.conversationId.value)
        fixture.owners.cancelLiveUpdateNotification(next)
        assertEquals(listOf(ChatGenerationForegroundService.NOTIFICATION_ID), fixture.cancelled)
    }

    @Test
    fun anotherChatStartingDuringTheHoldDeliversApprovalOnceWithoutCancellingItsLiveUpdate() =
        checkInterruptedAlert(AgentFinishReason.AwaitingApproval(setOf("tool")))

    @Test
    fun anotherChatStartingDuringTheHoldDeliversErrorOnceWithoutCancellingItsLiveUpdate() =
        checkInterruptedAlert(null)

    @Test
    fun consecutiveHandoffsDoNotReplayAnOldTimerOrCancelTheNewestChat() = runTest {
        val fixture = DeliveryFixture(this)
        val approval = completion(Uuid.random()).copy(finishReason = AgentFinishReason.AwaitingApproval(setOf("tool")))
        val error = completion(Uuid.random()).copy(finishReason = null)
        val last = Uuid.random()
        fixture.finish(approval)
        testScheduler.advanceTimeBy(100)
        fixture.start(error.conversationId)
        fixture.finish(error)
        // The first deadline has passed, the second is still 99 ms away.
        testScheduler.advanceTimeBy(LIVE_UPDATE_COMPLETED_HOLD_MS - 100 + 1)
        assertTrue(fixture.delivery.isHolding(error.conversationId))
        assertEquals(listOf(approval.conversationId to NotificationSilence.LOUD), fixture.posted)
        fixture.start(last)
        fixture.start(last)
        testScheduler.advanceUntilIdle()
        assertEquals(
            listOf(
                approval.conversationId to NotificationSilence.LOUD,
                error.conversationId to NotificationSilence.LOUD
            ),
            fixture.posted,
        )
        assertEquals(last, fixture.status.conversationId.value)
        assertTrue(fixture.cancelled.isEmpty())
    }

    @Test
    fun sameConversationRetrySupersedesOldAlertAndPreservesNewHold() = runTest {
        val fixture = DeliveryFixture(this)
        val id = Uuid.random()
        fixture.coordinator.onVoiceSessionShown(Any(), id)
        fixture.finish(completion(id).copy(finishReason = null))
        testScheduler.advanceTimeBy(100)
        fixture.start(id)
        fixture.finish(completion(id))
        testScheduler.advanceTimeBy(LIVE_UPDATE_COMPLETED_HOLD_MS - 1)
        assertTrue(fixture.posted.isEmpty())
        assertTrue(fixture.cancelled.isEmpty())
        assertTrue(fixture.delivery.isHolding(id))
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(id to NotificationSilence.SILENT), fixture.posted)
        assertEquals(listOf(ChatGenerationForegroundService.NOTIFICATION_ID), fixture.cancelled)
    }

    @Test
    fun uninterruptedApprovalExpiresOnceEvenWithCancellationFallbackAndLateStart() = runTest {
        val fixture = DeliveryFixture(this)
        val id = Uuid.random()
        fixture.finish(completion(id).copy(finishReason = AgentFinishReason.AwaitingApproval(setOf("tool"))))
        fixture.finish(AppEvent.ChatGenerationEnded(id, "assistant", null))
        testScheduler.advanceTimeBy(LIVE_UPDATE_COMPLETED_HOLD_MS)
        assertTrue(fixture.posted.isEmpty())
        testScheduler.runCurrent()
        assertEquals(listOf(id to NotificationSilence.LOUD), fixture.posted)
        fixture.start(Uuid.random())
        testScheduler.advanceUntilIdle()
        assertEquals(1, fixture.posted.size)
        assertEquals(listOf(ChatGenerationForegroundService.NOTIFICATION_ID), fixture.cancelled)
    }

    @Test
    fun interruptedAlertRechecksForegroundAndSettingsWithoutReplayingOnReturn() = runTest {
        val fixture = DeliveryFixture(this)
        val first = completion(Uuid.random()).copy(finishReason = null)
        val next = Uuid.random()
        fixture.finish(first)
        fixture.foreground = true
        fixture.start(next)
        fixture.foreground = false
        fixture.finish(first)
        fixture.enabled = false
        fixture.start(next)
        fixture.enabled = true
        fixture.start(next)
        testScheduler.advanceUntilIdle()
        assertTrue(fixture.posted.isEmpty())
        assertTrue(fixture.cancelled.isEmpty())
    }

    @Test
    fun interruptedOrdinaryReplyAndPreviewlessFallbackDoNotGenerateExtraAlerts() = runTest {
        val fixture = DeliveryFixture(this)
        val reply = completion(Uuid.random())
        fixture.finish(reply)
        fixture.start(Uuid.random())
        fixture.delivery.postIfAllowed(reply.copy(contentPreview = null, finishReason = null), 0L)
        testScheduler.advanceUntilIdle()
        assertTrue(fixture.posted.isEmpty())
        assertTrue(fixture.cancelled.isEmpty())
    }

    @Test
    fun previewAloneCannotSilenceApprovalFailedOrIncompleteTurns() {
        val coordinator = AssistantOverlayCoordinator()
        val id = Uuid.random()
        coordinator.onVoiceSessionShown(Any(), id)
        coordinator.onConversationAudibilityChanged(id, true)
        val revision = coordinator.notificationPresence.value.revision
        val owners = ChatNotificationOwners { }
        val preview = AppEvent.ChatGenerationEnded(id, "assistant", "partial")
        val reasons = listOf(
            null,
            AgentFinishReason.AwaitingApproval(setOf("tool")),
            AgentFinishReason.StepLimitReached,
            AgentFinishReason.Paused,
        )
        for (reason in reasons) {
            val event = preview.copy(finishReason = reason)
            var result: NotificationSilence? = null
            owners.postCompletedGuarded(event, coordinator, revision, screenVisible = true) {
                result = it
                true
            }
            assertEquals("finishReason=$reason", NotificationSilence.LOUD, result)
        }
    }

    @Test
    fun silentCompletionChannelIsSeparateLowImportanceAndQuiet() {
        val channel = silentCompletionChannel("Silent replies")
        assertEquals("chat_completed_silent", channel.id)
        assertFalse(channel.id == CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID)
        assertFalse(channel.id == CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID)
        assertEquals(NotificationManagerCompat.IMPORTANCE_LOW, channel.importance)
        assertEquals(null, channel.sound)
        assertFalse(channel.shouldVibrate())
    }

    @Test
    fun bindingKeepsLiveUpdateButClearsCompletedNotification() = runTest {
        val coordinator = AssistantOverlayCoordinator()
        val token = Any()
        val hosted = Uuid.fromLongs(0, 1)
        val other = Uuid.fromLongs(0, 2)
        val cancelled = mutableListOf<Int>()
        val notifications = ChatNotificationOwners { cancelled += it }
        backgroundScope.launch { notifications.observeBindings(coordinator) }
        coordinator.onVoiceSessionShown(token)
        testScheduler.runCurrent()

        notifications.postLiveUpdate(hosted, now = 0) { true }
        notifications.postCompleted(other) { true }
        notifications.postCompleted(hosted) { false }
        coordinator.onVoiceSessionConversationBound(token, hosted)
        testScheduler.runCurrent()
        // 悬浮球/小窗绑定会话时，正在生成中的 Live Update 通知继续保留给流体云/胶囊展示。
        assertEquals(emptyList<Int>(), cancelled)

        coordinator.onVoiceSessionHidden(token)
        testScheduler.runCurrent()
        notifications.postLiveUpdate(hosted, now = 1001) { true }
        notifications.postCompleted(hosted) { true }
        coordinator.onVoiceSessionShown(token, hosted)
        testScheduler.runCurrent()
        // 只有绑定会话对应的“生成完成”通知会被清掉，Live Update 仍不在取消列表里。
        assertEquals(listOf(1), cancelled)
    }

    @Test
    fun bothGenerationEventsBelongOnlyToTheBoundCardOrOrbUntilHidden() {
        val coordinator = AssistantOverlayCoordinator()
        val token = Any()
        val hosted = Uuid.random()
        val other = Uuid.random()
        fun checkEvents(id: Uuid, suppressed: Boolean) {
            val update = AppEvent.ChatGenerationUpdate(id, UIMessage.assistant("partial"), "assistant")
            val ended = completion(id)
            assertEquals(suppressed, coordinator.isHostedInAssistantOverlay(update.conversationId))
            assertEquals(suppressed, coordinator.isHostedInAssistantOverlay(ended.conversationId))
        }
        coordinator.onVoiceSessionShown(token)
        checkEvents(hosted, false)
        coordinator.onVoiceSessionConversationBound(token, hosted)
        for (minimized in listOf(false, true)) {
            coordinator.onVoiceSessionMinimizedChanged(token, minimized)
            checkEvents(hosted, true)
            checkEvents(other, false)
        }
        coordinator.onVoiceSessionHidden(token)
        checkEvents(hosted, false)
    }

    @Test
    fun finalLiveUpdateStateIsNotThrottledAndCanBeForgottenWithoutCancelling() {
        val a = Uuid.fromLongs(0, 10)
        val cancelled = mutableListOf<Int>()
        val notifications = ChatNotificationOwners { cancelled += it }
        notifications.postLiveUpdate(a, now = 10) { true }

        assertTrue(notifications.postLiveUpdateFinal(a) { true })
        notifications.forgetLiveUpdate(a)
        notifications.cancelLiveUpdateNotification(a)
        assertEquals(emptyList<Int>(), cancelled)

        assertTrue(notifications.postLiveUpdateFinal(a) { true })
        notifications.cancelLiveUpdateNotification(a)
        assertEquals(listOf(ChatGenerationForegroundService.NOTIFICATION_ID), cancelled)
    }

    @Test
    fun liveUpdateStatusClearsOnlyMatchingConversation() {
        val a = Uuid.fromLongs(0, 20)
        val b = Uuid.fromLongs(0, 21)
        val status = LiveUpdateStatus()
        status.markActive(a)
        assertEquals(a, status.conversationId.value)
        status.clear(b)
        assertEquals(a, status.conversationId.value)
        status.clear(a)
        assertEquals(null, status.conversationId.value)
    }

    @Test
    fun silentCompletionRemainsPostedWhenItsOverlayBinds() = runTest {
        val coordinator = AssistantOverlayCoordinator()
        val token = Any()
        val conversation = Uuid.fromLongs(0, 3)
        val cancelled = mutableListOf<Int>()
        val notifications = ChatNotificationOwners { cancelled += it }
        backgroundScope.launch { notifications.observeBindings(coordinator) }
        coordinator.onVoiceSessionShown(token, conversation)
        val revision = coordinator.notificationPresence.value.revision
        notifications.postCompletedGuarded(completion(conversation), coordinator, revision, screenVisible = true) {
            assertEquals(NotificationSilence.SILENT, it)
            true
        }
        coordinator.onVoiceSessionHidden(token)
        testScheduler.runCurrent()
        coordinator.onVoiceSessionShown(token)
        coordinator.onVoiceSessionConversationBound(token, conversation)
        testScheduler.runCurrent()
        assertEquals(emptyList<Int>(), cancelled)
    }

    @Test
    fun lockedOrSleepingScreenRequiresVerifiedAudioForSilence() {
        val coordinator = AssistantOverlayCoordinator()
        val conversation = Uuid.random()
        val token = Any()
        coordinator.onVoiceSessionShown(token, conversation, minimized = true)
        val owners = ChatNotificationOwners { }
        val posted = mutableListOf<NotificationSilence>()
        fun post() {
            val revision = coordinator.notificationPresence.value.revision
            owners.postCompletedGuarded(completion(conversation), coordinator, revision, screenVisible = false) {
                posted += it
                true
            }
        }
        post()
        coordinator.onConversationAudibilityChanged(conversation, true)
        post()
        coordinator.onConversationAudibilityChanged(conversation, false)
        post()
        assertEquals(listOf(NotificationSilence.NORMAL, NotificationSilence.SILENT, NotificationSilence.NORMAL), posted)
    }

    @Test
    fun hideAndReopenDuringLiveUpdateHoldInvalidatesTheOriginalRevision() = runTest {
        val fixture = DeliveryFixture(this)
        val token = Any()
        val conversation = Uuid.random()
        fixture.coordinator.onVoiceSessionShown(token, conversation)
        fixture.finish(completion(conversation))
        testScheduler.runCurrent()
        fixture.coordinator.onVoiceSessionVisualChanged(token, false)
        fixture.coordinator.onVoiceSessionVisualChanged(token, true)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(conversation to NotificationSilence.NORMAL), fixture.posted)
    }

    @Test
    fun concurrentHideAndConversationSwitchCannotRaceACompletionPresenceGuard() {
        val coordinator = AssistantOverlayCoordinator()
        val token = Any()
        val nextToken = Any()
        val conversation = Uuid.fromLongs(0, 4)
        val nextConversation = Uuid.fromLongs(0, 5)
        coordinator.onVoiceSessionShown(token, conversation)

        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val switchStarted = CountDownLatch(1)
        val switchFinished = CountDownLatch(1)
        val completionSawCurrentPresence = AtomicBoolean(false)
        val observedRevision = coordinator.notificationPresence.value.revision
        val owners = ChatNotificationOwners { }
        val completion = thread(start = true) {
            owners.postCompletedGuarded(completion(conversation), coordinator, observedRevision, screenVisible = true) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                completionSawCurrentPresence.set(it == NotificationSilence.SILENT)
                true
            }
        }
        assertTrue(entered.await(1, TimeUnit.SECONDS))

        val switch = thread(start = true) {
            switchStarted.countDown()
            coordinator.onVoiceSessionHidden(token)
            coordinator.onVoiceSessionShown(nextToken, nextConversation)
            switchFinished.countDown()
        }
        assertTrue(switchStarted.await(1, TimeUnit.SECONDS))
        assertFalse(switchFinished.await(100, TimeUnit.MILLISECONDS))

        release.countDown()
        completion.join(1_000)
        switch.join(1_000)
        assertTrue(completionSawCurrentPresence.get())
        assertTrue(coordinator.currentPresenceFor(nextConversation) != null)
        assertEquals(null, coordinator.currentPresenceFor(conversation))

        var staleCompletion: NotificationSilence? = null
        owners.postCompletedGuarded(completion(conversation), coordinator, observedRevision, screenVisible = true) {
            staleCompletion = it
            true
        }
        assertEquals(NotificationSilence.NORMAL, staleCompletion)
    }
}
