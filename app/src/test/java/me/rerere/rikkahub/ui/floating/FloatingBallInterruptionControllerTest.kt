package me.rerere.rikkahub.ui.floating

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRController
import me.rerere.asr.ASRState
import me.rerere.asr.ASRVoiceTurn
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.service.AdmissionRejectReason
import me.rerere.rikkahub.service.ConversationSession
import me.rerere.rikkahub.service.FakeConversationStore
import me.rerere.rikkahub.service.FloatingBallForegroundStartHandshake
import me.rerere.rikkahub.service.InputAdmissionDecision
import me.rerere.rikkahub.service.SteerTiming
import me.rerere.rikkahub.service.activeFloatingJob
import me.rerere.tts.controller.TtsPlaybackInterlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class FloatingBallInterruptionControllerTest {
    // Only the Android calls are fake. Use the same start, removal and destruction paths as the Service.
    private class Service {
        val errors = mutableListOf<String>()
        val handshake = FloatingBallForegroundStartHandshake { message, _ -> errors += message }
        val starts = mutableListOf<String>()
        val stops = mutableListOf<Int>()
        val releases get() = stops.size
        var foreground = false
        private var accepted = true
        private var id = 0
        val host = handshake.Host(
            enterForeground = {
                if (!accepted) throw SecurityException("Microphone rejected")
                foreground = true
            },
            removeForeground = { foreground = false },
            stopSelfResult = { stops.add(it) },
            stopService = { error("Unexpected component-wide stop") },
        )

        suspend fun acquire(onDestroyed: () -> Unit) = handshake.acquire({ starts += it }, onDestroyed)

        fun deliver(token: String, accepted: Boolean = true): Boolean {
            this.accepted = accepted
            return host.onStartCommand(token, ++id)
        }
    }

    private class Recorder : ASRController {
        override val state = MutableStateFlow(ASRState())
        lateinit var transcript: (String) -> Unit
        var starts = 0
        var stops = 0
        var disposals = 0
        var failStart = false
        var failStop = false
        var failDispose = false

        override fun start(onTranscriptChange: (String) -> Unit) {
            starts++
            check(!failStart)
            transcript = onTranscriptChange
        }

        override fun stop() {
            stops++
            check(!failStop)
        }

        override fun dispose() {
            disposals++
            check(!failDispose)
        }
    }

    private class Rig(private val scope: TestScope, owner: CoroutineScope = scope) {
        val id = Uuid.random()
        var targetId: Uuid? = id
        var task = Job()
        var overlay = true
        var mode = FloatingBallExecutionMode.VIRTUAL_SCREEN
        var permission = true
        var interactive = true
        val service = Service()
        val recorders = mutableListOf<Recorder>()
        val errors = mutableListOf<Throwable>()
        var createRecorder: () -> Recorder? = { Recorder() }
        val stopped = mutableListOf<Uuid>()
        val sent = mutableListOf<Pair<Uuid, String>>()
        val drafts = mutableListOf<Pair<Uuid, String>>()
        val saved = CompletableDeferred<Boolean>()
        val notices = mutableListOf<Int>()
        var decision: InputAdmissionDecision? = InputAdmissionDecision.Reject(AdmissionRejectReason.EMPTY)
        val controller = FloatingBallInterruptionController(
            scope = owner,
            currentTarget = { targetId?.let { FloatingBallTarget(it, mode, task) } },
            currentMode = { mode },
            acquireRecording = service::acquire,
            isScreenInteractive = { interactive },
            hasPermission = { permission },
            overlayGranted = { overlay },
            createAsr = { createRecorder()?.also { recorders += it } },
            stopGeneration = { stopped += it },
            enqueue = { target, parts ->
                assertTrue(target.job === task)
                sent += target.conversationId to (parts.single() as UIMessagePart.Text).text
                decision
            },
            saveDraft = { conversation, text ->
                drafts += conversation to text
                saved.await()
            },
            strings = { "string-$it" },
            show = { notices += it },
            elapsedRealtime = { scope.testScheduler.currentTime },
            reportError = { _, error -> errors += error },
        )
        val state get() = controller.state.value

        fun hold() {
            controller.onPointerDown()
            controller.onLongPress()
            scope.runCurrent()
        }

        fun record(): Recorder {
            hold()
            assertTrue(service.deliver(service.starts.last()))
            scope.runCurrent()
            return recorders.last()
        }

        fun releaseWithFinal(text: String) {
            record().state.value = ASRState(voiceTurn = ASRVoiceTurn(speechEnded = true, finalText = text))
            assertFalse(controller.onPointerUp())
            scope.runCurrent()
            assertEquals(FloatingBallPhase.CONFIRMING, state.phase)
            scope.advanceTimeBy(floatingBallConfirmationTimeout(text))
            scope.runCurrent()
        }

        fun assertPendingDraft(text: String, phase: FloatingBallPhase) {
            // Stay suspended past the normal feedback clear time.
            scope.advanceTimeBy(1_000)
            scope.runCurrent()
            assertEquals(listOf(id to text), drafts)
            assertEquals(phase, state.phase)
            assertEquals(text, state.finalText.ifBlank { state.transcript })
            assertTrue(notices.isEmpty())
        }

        fun assertRetainedError(text: String) {
            scope.advanceTimeBy(5_000)
            scope.runCurrent()
            assertEquals(FloatingBallPhase.ERROR, state.phase)
            assertEquals(id, state.conversationId)
            assertEquals(text, state.finalText)
            assertEquals("string-${R.string.floating_ball_draft_save_failed}", state.message)
            assertEquals(listOf(R.string.floating_ball_draft_save_failed), notices)
        }
    }

    @Test
    fun onlyTheMatchingForegroundAcknowledgementCanConstructAndStartAsr() = runTest {
        val r = Rig(this)
        var startsAtTtsStop = -1
        val registration = TtsPlaybackInterlock.register { startsAtTtsStop = r.recorders.single().starts }
        try {
            r.hold()
            r.controller.onLongPress() // FloatingX and the pointer loop may both report this hold.
            assertFalse(r.service.deliver("unrelated"))
            assertFalse(r.service.foreground)
            advanceTimeBy(2_999)
            runCurrent()
            assertTrue(r.recorders.isEmpty())
            val token = r.service.starts.single()
            assertTrue(r.service.deliver(token))
            runCurrent()
            assertFalse(r.service.deliver(token))
            assertTrue(r.service.foreground)
            assertEquals(0, startsAtTtsStop)
            assertEquals(1, r.recorders.single().starts)
            assertEquals(FloatingBallPhase.RECORDING, r.state.phase)
            r.controller.onPointerCancel()
            assertEquals(1, r.recorders.single().stops)
            assertEquals(1, r.recorders.single().disposals)
            assertEquals(listOf(1, 3), r.service.stops)
            assertFalse(r.service.foreground)
        } finally {
            registration.close()
        }
    }

    @Test
    fun failedPlaybackStopStillStopsOtherPlayersAndReleasesTheMicrophoneWithoutCapture() = runTest {
        val r = Rig(this)
        var stopped = 0
        val failed = TtsPlaybackInterlock.register { error("player stop failed") }
        val other = TtsPlaybackInterlock.register { stopped++ }
        try {
            val recorder = r.record()
            assertEquals(1, stopped)
            assertEquals(0, recorder.starts)
            assertEquals(1, recorder.disposals)
            assertEquals(1, r.service.releases)
            assertFalse(r.service.foreground)
            assertEquals("player stop failed", r.errors.single().suppressed.single().message)
            assertEquals(R.string.floating_ball_asr_failed, r.notices.single())
        } finally {
            failed.close()
            other.close()
        }
        assertEquals(1, r.record().starts)
        assertEquals(1, stopped)
        r.controller.onPointerCancel()
    }

    @Test
    fun permissionAndForegroundDenialNeverConstructAsr() = runTest {
        val r = Rig(this)
        r.permission = false
        r.hold()
        assertTrue(r.service.starts.isEmpty())
        assertEquals(R.string.floating_ball_mic_permission, r.notices.single())
        assertFalse(r.controller.onPointerUp())

        r.permission = true
        r.hold()
        val token = r.service.starts.single()
        assertFalse(r.service.deliver(token, accepted = false))
        assertEquals(1, r.service.releases)
        assertFalse(r.service.foreground)
        runCurrent()
        assertEquals(FloatingBallPhase.ERROR, r.state.phase)
        assertEquals(R.string.floating_ball_recording_service_failed, r.notices.last())
        assertFalse(r.service.deliver(token))
        assertTrue(r.recorders.isEmpty())
        assertFalse(r.controller.onPointerUp())
    }

    @Test
    fun timedOutStartStopsServiceAndLateSuccessCannotAdmitTheNextHold() = runTest {
        val r = Rig(this)
        r.hold()
        val expired = r.service.starts.single()
        advanceTimeBy(3_000)
        runCurrent()
        assertFalse(r.service.foreground)
        assertEquals(R.string.floating_ball_recording_service_failed, r.notices.single())
        assertFalse(r.controller.onPointerUp())

        r.hold()
        assertFalse(r.service.deliver(expired))
        assertEquals(1, r.service.releases)
        assertFalse(r.service.foreground)
        advanceTimeBy(800)
        runCurrent()
        assertTrue(r.recorders.isEmpty())
        assertTrue(r.service.deliver(r.service.starts.last()))
        runCurrent()
        assertEquals(1, r.recorders.single().starts)
        assertEquals(1, r.service.releases)
        r.controller.onPointerCancel()
    }

    @Test
    fun releasingBeforeAdmissionAndCancellingAnUndeliveredSuccessBothReleaseTheLease() = runTest {
        val r = Rig(this)
        r.hold()
        val token = r.service.starts.single()
        assertFalse(r.controller.onPointerUp())
        runCurrent()
        assertFalse(r.service.deliver(token))
        assertEquals(1, r.service.releases)
        assertFalse(r.service.foreground)

        r.hold()
        assertTrue(r.service.deliver(r.service.starts.last()))
        r.controller.onPointerCancel()
        advanceTimeBy(4_000)
        runCurrent()
        assertEquals(2, r.service.releases)
        assertTrue(r.recorders.isEmpty())
        assertEquals(FloatingBallPhase.IDLE, r.state.phase)
    }

    @Test
    fun destroyedServiceDisposesCaptureWithoutStartingAnotherStopRequest() = runTest {
        val r = Rig(this)
        val old = r.record()
        r.service.host.onDestroy()
        assertFalse(r.service.foreground)
        assertEquals(1, old.stops)
        assertEquals(1, old.disposals)
        assertEquals(0, r.service.releases)
        assertEquals(FloatingBallPhase.IDLE, r.state.phase)
        assertFalse(r.controller.onPointerUp())

        val current = r.record()
        current.transcript("new")
        old.transcript("late")
        assertEquals("new", r.state.transcript)
        r.controller.onPointerCancel()
        assertEquals(1, r.service.releases)
    }

    @Test
    fun cancellationDuringFinalizationCannotDisposeTwiceOrClearAnImmediateRetry() = runTest {
        val r = Rig(this)
        val old = r.record()
        assertFalse(r.controller.onPointerUp())
        runCurrent()
        assertEquals(1, old.stops)
        r.controller.onModeChanged(FloatingBallExecutionMode.MAIN_SCREEN)
        assertEquals(FloatingBallPhase.CANCELLED, r.state.phase)

        val next = r.record()
        old.state.value = ASRState(voiceTurn = ASRVoiceTurn(speechEnded = true, finalText = "late"))
        advanceTimeBy(16_000)
        assertEquals(1, old.stops)
        assertEquals(1, old.disposals)
        assertEquals(1, r.service.releases)
        assertEquals(0, next.disposals)
        assertEquals(FloatingBallPhase.RECORDING, r.state.phase)
        assertTrue(r.sent.isEmpty())
        assertTrue(r.drafts.isEmpty())
        r.controller.onPointerCancel()
    }

    @Test
    fun losingPermissionOrLockingWhileWaitingClosesTheLeaseWithoutConstructingAsr() = runTest {
        val r = Rig(this)
        r.hold()
        r.permission = false
        assertTrue(r.service.deliver(r.service.starts.last()))
        runCurrent()
        assertEquals(R.string.floating_ball_mic_permission, r.notices.single())
        assertFalse(r.service.foreground)
        r.permission = true
        r.hold()
        r.interactive = false
        assertTrue(r.service.deliver(r.service.starts.last()))
        runCurrent()
        assertEquals(R.string.floating_ball_screen_locked, r.notices.last())
        assertTrue(r.recorders.isEmpty())
        assertEquals(2, r.service.releases)
        assertFalse(r.service.foreground)
    }

    @Test
    fun cancellingOutsideTheBubbleDuringAdmissionDoesNotStartAsrOnLateDelivery() = runTest {
        val r = Rig(this)
        r.hold()
        r.controller.onPointerMove(180f, 0f)
        assertEquals(FloatingBallPhase.CANCEL_PENDING, r.state.phase)
        assertFalse(r.controller.onPointerUp())
        assertFalse(r.service.deliver(r.service.starts.single()))
        runCurrent()
        assertEquals(1, r.service.releases)
        assertFalse(r.service.foreground)
        assertTrue(r.recorders.isEmpty())
        assertEquals(FloatingBallPhase.CANCELLED, r.state.phase)
    }

    @Test
    fun overlayLossOrLockAtReleaseStopsCaptureWithoutSendingOrSaving() = runTest {
        for (overlayLost in listOf(true, false)) {
            val r = Rig(this)
            val recorder = r.record()
            recorder.transcript("unconfirmed")
            if (overlayLost) r.controller.onOverlayPermissionLost() else r.interactive = false
            assertFalse(r.controller.onPointerUp())
            assertFalse(r.service.foreground)
            assertEquals(1, r.service.releases)
            assertEquals(1, recorder.disposals)
            advanceTimeBy(16_000)
            assertTrue(r.sent.isEmpty())
            assertTrue(r.drafts.isEmpty())
        }
    }

    @Test
    fun lockDuringConfirmationPreventsDelayedSend() = runTest {
        val r = Rig(this)
        r.record().state.value = ASRState(voiceTurn = ASRVoiceTurn(speechEnded = true, finalText = "hold"))
        assertFalse(r.controller.onPointerUp())
        runCurrent()
        assertEquals(FloatingBallPhase.CONFIRMING, r.state.phase)
        r.interactive = false
        advanceTimeBy(5_000)
        assertFalse(r.service.foreground)
        assertEquals(FloatingBallPhase.IDLE, r.state.phase)
        assertTrue(r.sent.isEmpty())
        assertTrue(r.drafts.isEmpty())
    }

    @Test
    fun scopeCancellationReleasesAnActiveOrFinalizingRecorder() = runTest {
        for (finish in listOf(false, true)) {
            val job = Job()
            val r = Rig(this, CoroutineScope(coroutineContext + job))
            val recorder = r.record()
            if (finish) {
                assertFalse(r.controller.onPointerUp())
                runCurrent()
            }
            job.cancel()
            runCurrent()
            assertEquals(1, recorder.stops)
            assertEquals(1, recorder.disposals)
            assertEquals(1, r.service.releases)
            assertFalse(r.service.foreground)
            assertTrue(r.drafts.isEmpty())
            assertTrue(r.sent.isEmpty())
        }
    }

    @Test
    fun asrConstructionFailureOrMissingConfigurationClosesTheAdmittedLease() = runTest {
        val r = Rig(this)
        r.createRecorder = { error("bad config") }
        r.hold()
        assertTrue(r.service.deliver(r.service.starts.last()))
        runCurrent()
        assertEquals(R.string.floating_ball_asr_failed, r.notices.single())
        assertEquals(1, r.errors.size)
        assertFalse(r.service.foreground)
        r.createRecorder = { null }
        r.hold()
        assertTrue(r.service.deliver(r.service.starts.last()))
        runCurrent()
        assertEquals(R.string.floating_ball_asr_setup, r.notices.last())
        assertEquals(2, r.service.releases)
        assertFalse(r.service.foreground)
        assertTrue(r.recorders.isEmpty())
    }

    @Test
    fun failedStartStopAndDisposeAreReportedAndCannotStrandTheService() = runTest {
        val r = Rig(this)
        r.createRecorder = {
            Recorder().apply {
                failStart = true
                failStop = true
                failDispose = true
            }
        }
        val recorder = r.record()
        assertEquals(1, recorder.stops)
        assertEquals(1, recorder.disposals)
        assertEquals(3, r.errors.size)
        assertEquals(R.string.floating_ball_asr_failed, r.notices.single())
        assertFalse(r.service.foreground)
        assertEquals(1, r.service.releases)
        r.createRecorder = { Recorder() }
        val retry = r.record()
        assertEquals(1, retry.starts)
        assertTrue(r.service.foreground)
        r.controller.onPointerCancel()
        assertEquals(2, r.service.releases)
    }

    @Test
    fun providerFailureWhileHeldReleasesBeforeWritingThePartialDraft() = runTest {
        val r = Rig(this)
        val recorder = r.record()
        recorder.state.value = ASRState(transcript = "keep", errorMessage = "lost connection")
        runCurrent()
        assertFalse(r.service.foreground)
        assertEquals(1, recorder.stops)
        assertEquals(1, recorder.disposals)
        assertEquals(1, r.service.releases)
        r.service.host.onDestroy()
        assertFalse(r.controller.onPointerUp())
        r.assertPendingDraft("keep", FloatingBallPhase.TRANSCRIBING)
        r.saved.complete(false)
        r.assertRetainedError("keep")
    }

    @Test
    fun cancellingDuringAdmissionThenRetryingWithoutAnEventLoopTurnKeepsTheNewHold() = runTest {
        val r = Rig(this)
        r.hold()
        val old = r.service.starts.single()
        assertTrue(r.service.deliver(old))
        r.controller.onPointerCancel()
        val retry = r.record()
        assertFalse(r.service.deliver(old))
        assertTrue(r.service.foreground)
        assertEquals(1, r.recorders.size)
        assertEquals(0, retry.disposals)
        r.controller.onPointerCancel()
        assertEquals(1, retry.disposals)
        assertEquals(listOf(1, 3), r.service.stops)
    }

    @Test
    fun stopFailureKeepsPartialTextAndReleasesBeforeAWriteCompletes() = runTest {
        val r = Rig(this)
        val recorder = r.record()
        recorder.transcript("keep")
        recorder.failStop = true
        assertFalse(r.controller.onPointerUp())
        runCurrent()
        assertEquals(1, r.errors.size)
        assertEquals(1, recorder.stops)
        assertEquals(1, recorder.disposals)
        assertFalse(r.service.foreground)
        r.assertPendingDraft("keep", FloatingBallPhase.TRANSCRIBING)
        r.saved.complete(false)
        r.assertRetainedError("keep")
    }

    @Test
    fun onlyTapRequestsExpansionAndMainScreenLongPressStopsOnce() = runTest {
        val r = Rig(this)
        r.controller.onPointerDown()
        assertTrue(r.controller.onPointerUp())
        assertFalse(r.controller.onPointerUp())
        assertEquals(FloatingBallPhase.IDLE, r.state.phase)

        r.controller.onPointerDown()
        r.controller.onDragStart()
        r.controller.onLongPress()
        assertFalse(r.controller.onPointerUp())
        assertEquals(FloatingBallPhase.IDLE, r.state.phase)

        r.mode = FloatingBallExecutionMode.MAIN_SCREEN
        r.hold()
        r.controller.onLongPress()
        assertFalse(r.controller.onPointerUp())
        assertFalse(r.controller.onPointerUp())
        advanceTimeBy(701)
        assertEquals(listOf(r.id), r.stopped)
        assertEquals(FloatingBallPhase.IDLE, r.state.phase)
        assertTrue(r.service.starts.isEmpty())
        assertEquals(0, r.service.releases)
    }

    @Test
    fun initialIdleAndPermissionLossNeverInstallAnInteractionWindow() = runTest {
        val r = Rig(this)
        val visibility = mutableListOf<Boolean>()
        var disposed = false
        fun render(permitted: Boolean = true) {
            disposed = false
            renderFloatingBallInteraction(r.state.phase, permitted, { disposed = true }) { visibility += it }
        }

        render()
        assertTrue(visibility.isEmpty())
        r.record()
        render()
        assertEquals(listOf(true), visibility)
        render(permitted = false)
        assertTrue(disposed)
        r.controller.onPointerCancel()
        advanceTimeBy(701)
        render()
        assertEquals(listOf(true), visibility)
        assertTrue(disposed)
    }

    @Test
    fun providerFailureWaitsForPartialDraftBeforeShowingErrorAndClearing() = runTest {
        val r = Rig(this)
        val recorder = r.record()
        recorder.transcript("early")
        recorder.state.value = ASRState(transcript = "partial", errorMessage = "offline")
        assertFalse(r.controller.onPointerUp())
        r.assertPendingDraft("partial", FloatingBallPhase.TRANSCRIBING)
        assertEquals(1, recorder.disposals)
        assertEquals(1, r.service.releases)
        r.saved.complete(true)
        runCurrent()
        assertEquals(R.string.floating_ball_asr_failed, r.notices.single())
        assertEquals("partial", r.state.transcript)
        advanceTimeBy(701)
        assertEquals(FloatingBallPhase.IDLE, r.state.phase)
        assertTrue(r.sent.isEmpty())
    }

    @Test
    fun recognitionTimeoutNeverSendsPartialTextAndRetainsItOnWriteException() = runTest {
        val r = Rig(this)
        r.record().transcript("unfinished")
        assertFalse(r.controller.onPointerUp())
        advanceTimeBy(15_000)
        runCurrent()
        r.assertPendingDraft("unfinished", FloatingBallPhase.TRANSCRIBING)
        r.saved.completeExceptionally(IOException("disk full"))
        r.assertRetainedError("unfinished")
        assertTrue(r.sent.isEmpty())
    }

    @Test
    fun floatingJobFollowsOnlyTheLiveVisibleGenerationAndNeverTheRetainedSession() = runTest {
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), backgroundScope, FakeConversationStore(), {})
        val original = Job()
        val replacement = Job()
        session.setJob(original)
        assertTrue(session.activeFloatingJob() === original)
        session.setJob(replacement, cancelPrevious = false, hideFromFloatingOverlay = true)
        assertTrue(original.isActive)
        assertEquals(null, session.activeFloatingJob())
        replacement.cancel()
        original.cancel()
        assertEquals(null, session.activeFloatingJob())
        val next = Job()
        session.setJob(next)
        assertTrue(session.activeFloatingJob() === next)
        next.cancel()
        assertEquals(null, session.activeFloatingJob())
    }

    @Test
    fun retainedVirtualScreenWithoutItsTaskOnlyDraftsTheFinalInTheOriginalConversation() = runTest {
        val r = Rig(this)
        r.saved.complete(true)
        r.decision = InputAdmissionDecision.Queue()
        val recorder = r.record()
        r.targetId = null // autoDestroyEnabled=false, so the virtual screen is still present.
        recorder.state.value = ASRState(voiceTurn = ASRVoiceTurn(speechEnded = true, finalText = "original"))
        r.controller.onPointerUp()
        runCurrent()
        advanceTimeBy(5_000)
        assertTrue(r.sent.isEmpty())
        assertEquals(listOf(r.id to "original"), r.drafts)
        assertFalse(r.service.foreground)
    }

    @Test
    fun switchingConversationsAtTheDeadlineCannotRedirectOrSendTheOriginalText() = runTest {
        val r = Rig(this)
        r.saved.complete(true)
        r.decision = InputAdmissionDecision.Queue()
        r.record().state.value = ASRState(voiceTurn = ASRVoiceTurn(speechEnded = true, finalText = "original"))
        r.controller.onPointerUp()
        runCurrent()
        advanceTimeBy(floatingBallConfirmationTimeout("original"))
        r.targetId = Uuid.random()
        runCurrent()
        assertTrue(r.sent.isEmpty())
        assertEquals(listOf(r.id to "original"), r.drafts)
    }

    @Test
    fun lostOverlayDuringTranscriptionDisposesAndIgnoresLateFinal() = runTest {
        val r = Rig(this)
        r.decision = InputAdmissionDecision.Queue()
        val recorder = r.record()
        recorder.transcript("unfinished")
        r.controller.onPointerUp()
        runCurrent()
        r.controller.onOverlayPermissionLost()
        recorder.state.value = ASRState(voiceTurn = ASRVoiceTurn(speechEnded = true, finalText = "late"))
        advanceTimeBy(5_000)
        assertTrue(r.sent.isEmpty())
        assertTrue(r.drafts.isEmpty())
        assertFalse(r.service.foreground)
        assertEquals(1, recorder.disposals)
    }

    @Test
    fun lostOverlayDuringConfirmationDraftsOnceWithoutSendingEvenAfterTheDeadline() = runTest {
        val r = Rig(this)
        r.saved.complete(true)
        r.decision = InputAdmissionDecision.Queue()
        r.record().state.value = ASRState(voiceTurn = ASRVoiceTurn(speechEnded = true, finalText = "keep"))
        r.controller.onPointerUp()
        runCurrent()
        assertEquals(FloatingBallPhase.CONFIRMING, r.state.phase)
        repeat(2) { r.controller.onOverlayPermissionLost() }
        advanceTimeBy(5_000)
        assertTrue(r.sent.isEmpty())
        assertEquals(listOf(r.id to "keep"), r.drafts)
    }

    @Test
    fun replacedTaskInTheSameConversationCannotInheritSpeechEvenIfTheFirstJobIsStillActive() = runTest {
        val r = Rig(this)
        r.saved.complete(true)
        r.decision = InputAdmissionDecision.Queue()
        val recorder = r.record()
        r.controller.onPointerUp()
        runCurrent()
        val original = r.task
        r.task = Job()
        advanceTimeBy(110)
        r.task = original
        recorder.state.value = ASRState(voiceTurn = ASRVoiceTurn(speechEnded = true, finalText = "old"))
        advanceTimeBy(5_000)
        assertTrue(r.sent.isEmpty())
        assertEquals(listOf(r.id to "old"), r.drafts)
    }

    @Test
    fun cancelledJobAtTheDeadlineDoesNotNeedAWindowOrModeChange() = runTest {
        val r = Rig(this)
        r.saved.complete(true)
        r.decision = InputAdmissionDecision.Queue()
        r.record().state.value = ASRState(voiceTurn = ASRVoiceTurn(speechEnded = true, finalText = "old"))
        r.controller.onPointerUp()
        runCurrent()
        advanceTimeBy(floatingBallConfirmationTimeout("old"))
        r.task.cancel()
        runCurrent()
        assertTrue(r.sent.isEmpty())
        assertEquals(listOf(r.id to "old"), r.drafts)
    }

    @Test
    fun completedFinalSurvivesRevocationBeforeTheCollectorRuns() = runTest {
        val r = Rig(this)
        r.saved.complete(false)
        val recorder = r.record()
        r.controller.onPointerUp()
        runCurrent()
        recorder.state.value = ASRState(voiceTurn = ASRVoiceTurn(speechEnded = true, finalText = "complete"))
        r.controller.onOverlayPermissionLost()
        advanceTimeBy(5_000)
        assertTrue(r.sent.isEmpty())
        assertEquals(listOf(r.id to "complete"), r.drafts)
        assertEquals("complete", r.state.finalText)
        assertEquals(FloatingBallPhase.ERROR, r.state.phase)
        assertFalse(r.service.foreground)
    }

    @Test
    fun revocationWithoutAWindowCallbackStopsTranscriptionAndBlocksTheFinalCountdownTick() = runTest {
        val r = Rig(this)
        r.saved.complete(true)
        val old = r.record()
        r.controller.onPointerUp()
        runCurrent()
        r.overlay = false
        advanceTimeBy(101)
        assertEquals(1, old.disposals)
        assertFalse(r.service.foreground)
        r.overlay = true
        val next = r.record()
        old.state.value = ASRState(voiceTurn = ASRVoiceTurn(speechEnded = true, finalText = "late"))
        next.state.value = ASRState(voiceTurn = ASRVoiceTurn(speechEnded = true, finalText = "keep"))
        r.controller.onPointerUp()
        runCurrent()
        advanceTimeBy(floatingBallConfirmationTimeout("keep"))
        r.overlay = false
        runCurrent()
        assertTrue(r.sent.isEmpty())
        assertEquals(listOf(r.id to "keep"), r.drafts)
    }

    @Test
    fun ownerLostAtServiceAdmissionDraftsTheFinalInsteadOfReportingItSent() = runTest {
        val r = Rig(this)
        r.decision = null
        r.saved.complete(true)
        r.releaseWithFinal("keep this")
        assertEquals(FloatingBallPhase.DRAFTED, r.state.phase)
        assertEquals(listOf(r.id to "keep this"), r.drafts)
        assertEquals(listOf(R.string.floating_ball_task_ended_draft), r.notices)
    }

    @Test
    fun admittedFinalsShowSentOrQueuedWithoutSavingDrafts() = runTest {
        val r = Rig(this)
        r.decision = InputAdmissionDecision.Steer("first", SteerTiming.NEXT_STEP)
        r.releaseWithFinal("first")
        assertEquals(FloatingBallPhase.SENT, r.state.phase)
        r.decision = InputAdmissionDecision.Queue()
        r.releaseWithFinal("second")
        assertEquals(FloatingBallPhase.QUEUED, r.state.phase)
        assertEquals(listOf(r.id to "first", r.id to "second"), r.sent)
        assertEquals(listOf(R.string.floating_ball_sent, R.string.floating_ball_queued), r.notices)
        assertTrue(r.drafts.isEmpty())
    }

    @Test
    fun rejectedFinalReportsDraftedOnlyAfterSuccessfulWrite() = runTest {
        val r = Rig(this)
        r.releaseWithFinal("change course")
        assertFalse(r.service.foreground)
        r.service.host.onDestroy()
        assertEquals(listOf(r.id to "change course"), r.sent)
        r.assertPendingDraft("change course", FloatingBallPhase.CONFIRMING)
        r.saved.complete(true)
        runCurrent()
        assertEquals(FloatingBallPhase.DRAFTED, r.state.phase)
        assertEquals(R.string.floating_ball_rejected, r.notices.single())
        assertEquals("change course", r.state.finalText)
        advanceTimeBy(701)
        assertEquals(FloatingBallPhase.IDLE, r.state.phase)
    }

    @Test
    fun rejectedFinalSurvivesFailedWriteWithoutASuccessNoticeOrDelayedClear() = runTest {
        val r = Rig(this)
        r.releaseWithFinal("keep this")
        r.assertPendingDraft("keep this", FloatingBallPhase.CONFIRMING)
        r.saved.complete(false)
        r.assertRetainedError("keep this")
        assertEquals(listOf(r.id to "keep this"), r.sent)
    }
}
