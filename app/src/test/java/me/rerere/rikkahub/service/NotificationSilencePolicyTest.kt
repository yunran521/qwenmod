package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class NotificationSilencePolicyTest {
    private val conversation = Uuid.fromLongs(0L, 1L)
    private val otherConversation = Uuid.fromLongs(0L, 2L)
    private val reachable = NotificationPresence(
        conversationId = conversation,
        revision = 7L,
        timestampMillis = 100L,
        reachable = true,
    )
    private val unreachable = reachable.copy(reachable = false)

    @Test
    fun reachableCompletionInTheSameConversationIsSilent() {
        assertEquals(
            NotificationSilence.SILENT,
            NotificationSilencePolicy(NotificationKind.COMPLETION, reachable, true, sameConversation = true),
        )
    }

    @Test
    fun unreachableCompletionStaysNormal() {
        assertEquals(
            NotificationSilence.NORMAL,
            NotificationSilencePolicy(NotificationKind.COMPLETION, unreachable, true, sameConversation = true),
        )
        assertEquals(
            NotificationSilence.NORMAL,
            NotificationSilencePolicy(NotificationKind.COMPLETION, reachable, false, sameConversation = true),
        )
    }

    @Test
    fun visualReachabilityCanSilenceWithoutAudioButUncertainAudioStaysNormal() {
        assertEquals(
            NotificationSilence.SILENT,
            NotificationSilencePolicy(
                NotificationKind.COMPLETION,
                reachable.copy(visual = true),
                systemAudible = false,
                sameConversation = true,
            ),
        )
        assertEquals(
            NotificationSilence.NORMAL,
            NotificationSilencePolicy(
                NotificationKind.COMPLETION,
                reachable,
                systemAudible = false,
                sameConversation = true,
            ),
        )
    }

    @Test
    fun ttsOnlyReachabilityCanSilenceWithoutVisualOverlay() {
        val ttsOnly = NotificationPresenceSnapshot(
            conversationId = conversation,
            revision = 8L,
            timestampMillis = 101L,
            visible = false,
            attached = true,
            systemAudible = true,
        )
        assertFalse(ttsOnly.visual)
        assertTrue(ttsOnly.ttsReachable)
        assertTrue(ttsOnly.reachable)
        assertEquals(
            NotificationSilence.SILENT,
            NotificationSilencePolicy(
                NotificationKind.COMPLETION,
                ttsOnly.toPolicyPresence(),
                systemAudible = true,
                sameConversation = true,
            ),
        )
    }

    @Test
    fun minimizedPillRemainsAVisualReachableRoute() {
        val coordinator = AssistantOverlayCoordinator { 100L }
        val token = Any()
        coordinator.onVoiceSessionShown(token, conversation, minimized = true)
        val pill = coordinator.notificationPresence.value

        assertTrue(pill.visual)
        assertTrue(pill.reachable)
        assertTrue(coordinator.currentPresenceFor(conversation, pill.revision) === pill)
        coordinator.onVoiceSessionMinimizedChanged(token, false)
        assertTrue(coordinator.notificationPresence.value.visual)
    }

    @Test
    fun ttsOnlySnapshotSurvivesVisualRouteLossAndRevisionChanges() {
        val coordinator = AssistantOverlayCoordinator { 100L }
        val token = Any()
        coordinator.onVoiceSessionShown(token, conversation)
        coordinator.onVoiceSessionVisualChanged(token, false)
        coordinator.onVoiceSessionAudibilityChanged(token, true)
        val audible = coordinator.notificationPresence.value

        assertFalse(audible.visual)
        assertTrue(audible.reachable)
        assertEquals(audible, coordinator.currentPresenceFor(conversation, audible.revision))
        coordinator.onVoiceSessionAudibilityChanged(token, false)
        assertNull(coordinator.currentPresenceFor(conversation, audible.revision))
    }

    @Test
    fun explicitVisualHiddenStateSurvivesBindingAndMinimization() {
        val coordinator = AssistantOverlayCoordinator { 100L }
        val token = Any()

        coordinator.onVoiceSessionShown(token)
        coordinator.onVoiceSessionVisualChanged(token, visible = false)
        coordinator.onVoiceSessionConversationBound(token, conversation)
        assertFalse(coordinator.notificationPresence.value.visible)
        assertFalse(coordinator.notificationPresence.value.visual)

        coordinator.onVoiceSessionMinimizedChanged(token, minimized = true)
        assertFalse(coordinator.notificationPresence.value.visible)
        assertFalse(coordinator.notificationPresence.value.visual)
    }

    @Test
    fun verifiedAudibilitySurvivesBindingAndMinimization() {
        val coordinator = AssistantOverlayCoordinator { 100L }
        val token = Any()

        coordinator.onVoiceSessionShown(token)
        coordinator.onVoiceSessionAudibilityChanged(token, systemAudible = true)
        coordinator.onVoiceSessionConversationBound(token, conversation)
        assertTrue(coordinator.notificationPresence.value.systemAudible)
        assertTrue(coordinator.notificationPresence.value.ttsReachable)

        coordinator.onVoiceSessionMinimizedChanged(token, minimized = true)
        assertTrue(coordinator.notificationPresence.value.systemAudible)
        assertTrue(coordinator.notificationPresence.value.ttsReachable)
    }

    @Test
    fun mutedZeroVolumeAndTtsErrorsAreNotSystemAudible() {
        val base = NotificationAudioState(
            speaking = true,
            playbackPlaying = true,
            volume = 5,
            muted = false,
            audioFocusGranted = true,
            ttsError = false,
        )
        assertTrue(base.systemAudible)
        assertFalse(base.copy(volume = 0).systemAudible)
        assertFalse(base.copy(muted = true).systemAudible)
        assertFalse(base.copy(ttsError = true).systemAudible)
        assertFalse(base.copy(audioFocusGranted = false).systemAudible)
        assertFalse(base.copy(speaking = false).systemAudible)
        assertFalse(base.copy(playbackPlaying = false).systemAudible)
    }

    @Test
    fun differentConversationCompletionStaysNormal() {
        val presence = reachable.copy(conversationId = otherConversation)
        assertEquals(
            NotificationSilence.NORMAL,
            NotificationSilencePolicy(NotificationKind.COMPLETION, presence, true, sameConversation = false),
        )
    }

    @Test
    fun nonCompletionNotificationsRemainLoudEvenWhenBothRoutesAreAvailable() {
        listOf(
            NotificationKind.ERROR,
            NotificationKind.APPROVAL,
            NotificationKind.VERIFICATION,
            NotificationKind.PAYMENT,
            NotificationKind.PASSWORD,
            NotificationKind.TEST,
            NotificationKind.ALARM,
            NotificationKind.REMINDER,
        ).forEach { kind ->
            assertEquals(
                kind.name,
                NotificationSilence.LOUD,
                NotificationSilencePolicy(kind, reachable.copy(visual = true), true, sameConversation = true),
            )
            assertEquals(
                kind.name,
                NotificationSilence.LOUD,
                NotificationSilencePolicy(kind, unreachable, false, sameConversation = false),
            )
        }
    }

    @Test
    fun issueMatrixCoversReachabilityKindAndConversationIsolation() {
        listOf(true, false).forEach { isReachable ->
            listOf(true, false).forEach { sameConversation ->
                NotificationKind.entries.forEach { kind ->
                    val result = NotificationSilencePolicy(
                        kind = kind,
                        presence = reachable.copy(reachable = isReachable),
                        systemAudible = true,
                        sameConversation = sameConversation,
                    )
                    val expected = when {
                        kind != NotificationKind.COMPLETION -> NotificationSilence.LOUD
                        isReachable && sameConversation -> NotificationSilence.SILENT
                        else -> NotificationSilence.NORMAL
                    }
                    assertEquals("$kind reachable=$isReachable same=$sameConversation", expected, result)
                }
            }
        }
    }

    @Test
    fun hiddenSessionCannotCarryAudioIntoAnotherConversationOrWake() {
        val coordinator = AssistantOverlayCoordinator()
        val token = Any()
        coordinator.onVoiceSessionShown(token, conversation, visible = false)
        coordinator.onConversationAudibilityChanged(conversation, true)
        assertTrue(coordinator.notificationPresence.value.ttsReachable)

        coordinator.onVoiceSessionConversationBound(token, otherConversation)
        coordinator.onConversationAudibilityChanged(conversation, true)
        assertFalse(coordinator.notificationPresence.value.systemAudible)
        assertNull(coordinator.currentPresenceFor(otherConversation))

        val nextToken = Any()
        coordinator.onVoiceSessionShown(nextToken, otherConversation, visible = false)
        coordinator.onVoiceSessionAudibilityChanged(token, true)
        coordinator.onVoiceSessionVisualChanged(token, true)
        assertNull(coordinator.currentPresenceFor(otherConversation))
        coordinator.onVoiceSessionVisualChanged(nextToken, true)
        assertTrue(coordinator.notificationPresence.value.visual)
    }

    @Test
    fun presenceSnapshotRevisionRejectsStaleConversationState() {
        var now = 10L
        val coordinator = AssistantOverlayCoordinator { now }
        val token = Any()
        coordinator.onVoiceSessionShown(token)
        coordinator.onVoiceSessionConversationBound(token, conversation)
        val old = coordinator.notificationPresence.value
        assertFalse(old.systemAudible)
        coordinator.onVoiceSessionAudibilityChanged(token, true)
        assertTrue(coordinator.notificationPresence.value.systemAudible)
        coordinator.onVoiceSessionAudibilityChanged(token, false)
        assertFalse(coordinator.notificationPresence.value.systemAudible)
        coordinator.onVoiceSessionConversationBound(token, otherConversation)
        val current = coordinator.notificationPresence.value

        assertFalse(coordinator.isCurrentPresence(old))
        assertTrue(coordinator.isCurrentPresence(current))
        assertNull(coordinator.currentPresenceFor(conversation, old.revision))
        assertNull(coordinator.currentPresenceFor(otherConversation, old.revision))
        assertEquals(current, coordinator.currentPresenceFor(otherConversation, current.revision))
        assertTrue(current.revision > old.revision)
        assertTrue(current.timestampMillis >= old.timestampMillis)

        now = 20L
        coordinator.onVoiceSessionHidden(token)
        assertFalse(coordinator.notificationPresence.value.reachable)
        assertTrue(coordinator.notificationPresence.value.revision > current.revision)
    }
}
