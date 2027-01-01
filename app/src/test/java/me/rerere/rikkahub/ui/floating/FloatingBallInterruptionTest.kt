package me.rerere.rikkahub.ui.floating

import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import me.rerere.asr.ASRState
import me.rerere.asr.ASRVoiceTurn
import me.rerere.rikkahub.service.AdmissionRejectReason
import me.rerere.rikkahub.service.BackgroundShellForegroundService
import me.rerere.rikkahub.service.ChatGenerationForegroundService
import me.rerere.rikkahub.service.FloatingBallForegroundStartHandshake
import me.rerere.rikkahub.service.FloatingBallRecordingForegroundService
import me.rerere.rikkahub.service.InputAdmissionDecision
import me.rerere.rikkahub.service.MediaCreationForegroundService
import me.rerere.rikkahub.service.MemoryDreamForegroundService
import me.rerere.rikkahub.service.WebServerService
import me.rerere.tts.controller.TtsPlaybackInterlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class FloatingBallInterruptionTest {
    private val conversation = Uuid.random()
    private val virtual = FloatingBallTarget(conversation, FloatingBallExecutionMode.VIRTUAL_SCREEN, Job())
    private val main = FloatingBallTarget(conversation, FloatingBallExecutionMode.MAIN_SCREEN, Job())

    @Test
    fun tapAndDragAreArbitratedBeforeLongPress() {
        val tap = FloatingBallGestureArbiter()
        tap.press(virtual)
        assertEquals(FloatingBallGestureArbiter.Effect.Tap, tap.release())

        val drag = FloatingBallGestureArbiter(touchSlop = 8f)
        drag.press(virtual, x = 10f, y = 10f)
        assertEquals(FloatingBallGestureArbiter.Effect.Drag, drag.move(19f, 10f))
        assertEquals(FloatingBallGestureArbiter.Effect.None, drag.longPress(FloatingBallExecutionMode.VIRTUAL_SCREEN))
        assertEquals(FloatingBallGestureArbiter.Effect.None, drag.release())
    }

    @Test
    fun longPressLocksTargetAndCancelsOnScreenSwitch() {
        val arbiter = FloatingBallGestureArbiter()
        arbiter.press(virtual)
        assertEquals(
            FloatingBallGestureArbiter.Effect.Record(virtual),
            arbiter.longPress(FloatingBallExecutionMode.VIRTUAL_SCREEN)
        )
        assertEquals(
            FloatingBallGestureArbiter.Effect.CancelRecording,
            arbiter.modeChanged(FloatingBallExecutionMode.MAIN_SCREEN)
        )
        assertEquals(FloatingBallGestureArbiter.Effect.None, arbiter.release())
    }

    @Test
    fun mainScreenLongPressStopsOnceAndNeverRecords() {
        val arbiter = FloatingBallGestureArbiter()
        arbiter.press(main)
        assertEquals(
            FloatingBallGestureArbiter.Effect.Stop(main),
            arbiter.longPress(FloatingBallExecutionMode.MAIN_SCREEN)
        )
        assertEquals(FloatingBallGestureArbiter.Effect.None, arbiter.longPress(FloatingBallExecutionMode.MAIN_SCREEN))
        assertTrue(arbiter.release() == FloatingBallGestureArbiter.Effect.None)
    }

    @Test
    fun terminalStateAllowsASecondLongPressAfterTheFirstOneSettles() {
        val arbiter = FloatingBallGestureArbiter()
        arbiter.press(main)
        assertTrue(arbiter.longPress(FloatingBallExecutionMode.MAIN_SCREEN) is FloatingBallGestureArbiter.Effect.Stop)
        arbiter.confirmSent()
        arbiter.press(main)
        assertTrue(arbiter.longPress(FloatingBallExecutionMode.MAIN_SCREEN) is FloatingBallGestureArbiter.Effect.Stop)
    }

    @Test
    fun recordingCancelRegionSupportsSmallMovementAndSlideBack() {
        val arbiter = FloatingBallGestureArbiter(touchSlop = 8f, cancelRegionRadius = 40f)
        arbiter.press(virtual, x = 0f, y = 0f)
        assertEquals(
            FloatingBallGestureArbiter.Effect.Record(virtual),
            arbiter.longPress(FloatingBallExecutionMode.VIRTUAL_SCREEN)
        )
        assertEquals(FloatingBallGestureArbiter.Effect.None, arbiter.move(12f, 0f))
        assertEquals(FloatingBallGestureArbiter.Effect.CancelPending, arbiter.move(45f, 0f))
        assertEquals(FloatingBallGestureArbiter.Effect.ResumeRecording, arbiter.move(20f, 0f))
        assertTrue(arbiter.release() is FloatingBallGestureArbiter.Effect.FinishRecording)
    }

    @Test
    fun releaseOutsideCancelRegionCancelsWithoutTranscribing() {
        val arbiter = FloatingBallGestureArbiter(cancelRegionRadius = 40f)
        arbiter.press(virtual)
        arbiter.longPress(FloatingBallExecutionMode.VIRTUAL_SCREEN)
        arbiter.move(50f, 0f)
        assertEquals(FloatingBallGestureArbiter.Effect.CancelRecording, arbiter.release())
        assertEquals(FloatingBallPhase.CANCELLED, arbiter.phase())
    }

    @Test
    fun noTaskIsPromptedWithoutMicOrStopAction() {
        val arbiter = FloatingBallGestureArbiter()
        arbiter.press(null)
        assertEquals(FloatingBallGestureArbiter.Effect.Prompt, arbiter.longPress(FloatingBallExecutionMode.NONE))
        assertEquals(FloatingBallGestureArbiter.Effect.None, arbiter.release())
    }

    @Test
    fun confirmationTimeoutIsShortAndBounded() {
        assertEquals(2_000L, floatingBallConfirmationTimeout("short"))
        assertTrue(floatingBallConfirmationTimeout("x".repeat(200)) in 2_000L..4_000L)
        assertEquals(4_000L, floatingBallConfirmationTimeout("x".repeat(400)))
    }

    @Test
    fun admissionResultsMapToVisibleFloatingStates() {
        assertEquals(
            FloatingBallPhase.SENT,
            floatingBallAdmissionMessage(
                InputAdmissionDecision.Steer("go", me.rerere.rikkahub.service.SteerTiming.NEXT_STEP)
            ),
        )
        assertEquals(
            FloatingBallPhase.QUEUED,
            floatingBallAdmissionMessage(InputAdmissionDecision.Queue()),
        )
        assertEquals(
            FloatingBallPhase.DRAFTED,
            floatingBallAdmissionMessage(InputAdmissionDecision.Reject(AdmissionRejectReason.EMPTY)),
        )
    }

    @Test
    fun incompleteOrErroredRecognitionNeverProducesConfirmationText() {
        assertNull(floatingBallCompletedText(ASRState(transcript = "partial")))
        assertNull(
            floatingBallCompletedText(
                ASRState(
                    transcript = "partial",
                    errorMessage = "provider unavailable",
                    voiceTurn = ASRVoiceTurn(speechEnded = true, finalText = "partial"),
                ),
            ),
        )
        assertEquals(
            "final text",
            floatingBallCompletedText(
                ASRState(voiceTurn = ASRVoiceTurn(speechEnded = true, finalText = " final text ")),
            ),
        )
    }

    @Test
    fun staleClearGenerationCannotResetNewGesture() {
        assertFalse(
            floatingBallClearIsCurrent(
                capturedGeneration = 4L,
                currentGeneration = 5L,
                capturedPhase = FloatingBallPhase.PROMPT,
                currentPhase = FloatingBallPhase.RECORDING,
            ),
        )
        assertTrue(
            floatingBallClearIsCurrent(
                capturedGeneration = 4L,
                currentGeneration = 4L,
                capturedPhase = FloatingBallPhase.PROMPT,
                currentPhase = FloatingBallPhase.PROMPT,
            ),
        )
    }

    @Test
    fun cancellationLeavesTheArbiterIdleAndReadyForCleanup() {
        val arbiter = FloatingBallGestureArbiter()
        arbiter.press(virtual)
        arbiter.longPress(FloatingBallExecutionMode.VIRTUAL_SCREEN)
        assertEquals(FloatingBallGestureArbiter.Effect.CancelRecording, arbiter.cancel())
        assertEquals(FloatingBallPhase.CANCELLED, arbiter.phase())
        arbiter.confirmCancelled()
        assertEquals(FloatingBallPhase.IDLE, arbiter.phase())
    }

    @Test
    fun recordingForegroundHandshakeReportsOnlyTheServiceResult() = runBlocking {
        val errors = mutableListOf<Throwable?>()
        val handshake = FloatingBallForegroundStartHandshake { _, error -> errors += error }
        var accepted = true
        val stopped = mutableListOf<Int>()
        val host = handshake.Host(
            enterForeground = { if (!accepted) throw SecurityException() },
            removeForeground = {},
            stopSelfResult = { stopped.add(it) },
            stopService = { error("Unexpected component-wide stop") },
        )
        val entered = handshake.acquire({ host.onStartCommand(it, 1) }, {})
        assertTrue(entered != null)
        entered?.close()
        accepted = false
        val rejected = handshake.acquire({ host.onStartCommand(it, 2) }, {})
        assertNull(rejected)
        assertTrue(errors.single() is SecurityException)
        assertEquals(listOf(1, 2), stopped)
    }

    @Test
    fun foregroundServicesUseDistinctStableNotificationIds() {
        assertEquals(
            listOf(2001, 2002, 2003, 2004, 2005, 2006),
            listOf(
                WebServerService.NOTIFICATION_ID,
                ChatGenerationForegroundService.NOTIFICATION_ID,
                MediaCreationForegroundService.NOTIFICATION_ID,
                MemoryDreamForegroundService.NOTIFICATION_ID,
                BackgroundShellForegroundService.NOTIFICATION_ID,
                FloatingBallRecordingForegroundService.NOTIFICATION_ID,
            ),
        )
    }

    @Test
    fun startingFloatingAsrStopsRegisteredTtsWithoutAudioFocusTakeover() {
        var stopCount = 0
        val registration = TtsPlaybackInterlock.register { stopCount++ }
        try {
            TtsPlaybackInterlock.stopPlayback()
            assertEquals(1, stopCount)
        } finally {
            registration.close()
        }
    }
}
