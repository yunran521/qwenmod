package me.rerere.rikkahub.assistant

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRController
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.asr.ASRVoiceTurn
import me.rerere.asr.calculateRmsAmplitude
import me.rerere.rikkahub.R
import me.rerere.rikkahub.overlayTestStrings
import me.rerere.rikkahub.service.VoiceTurnHandle
import me.rerere.rikkahub.ui.assistant.cancelListeningIfUncommitted
import me.rerere.tts.model.PlaybackState
import me.rerere.tts.model.PlaybackStatus
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class AssistantVoiceCoordinatorTest {
    @Test fun transientFocusIsReleasedOnceOnCancellationCompletionAndFailure() = runTest {
        var releases = 0
        val release = { releases += 1 }
        val playback = launch {
            withAssistantTtsFocus(request = { true }, abandon = release) { awaitCancellation() }
        }
        runCurrent()
        assertEquals(0, releases)
        playback.cancelAndJoin()
        assertEquals(1, releases)

        withAssistantTtsFocus(request = { true }, abandon = release) { }
        assertEquals(2, releases)
        try {
            withAssistantTtsFocus(request = { true }, abandon = release) {
                throw AssistantTtsPlaybackException("decoder")
            }
            fail("Playback failure must propagate")
        } catch (e: AssistantTtsPlaybackException) {
            assertEquals("decoder", e.message)
        }
        assertEquals(3, releases)
        withAssistantTtsFocus(request = { false }, abandon = release) { fail("No focus was granted") }
        assertEquals(3, releases)
    }

    @Test fun ttsCompletionLoopHasExplicitTerminalStatesAndADeadline() = runTest {
        val playback = MutableStateFlow(PlaybackState())
        val speaking = MutableStateFlow(false)
        val error = MutableStateFlow<String?>(null)

        assertEquals(
            AssistantTtsPlaybackTerminal.NO_AUDIO,
            awaitAssistantTtsPlayback(playback, speaking, error, audioFocusGranted = { true }),
        )

        playback.value = PlaybackState(status = PlaybackStatus.Playing)
        speaking.value = true
        val completed = backgroundScope.async {
            awaitAssistantTtsPlayback(playback, speaking, error, audioFocusGranted = { true })
        }
        runCurrent()
        speaking.value = false
        playback.value = PlaybackState(status = PlaybackStatus.Ended)
        runCurrent()
        assertEquals(AssistantTtsPlaybackTerminal.COMPLETED, completed.await())

        playback.value = PlaybackState(status = PlaybackStatus.Error, errorMessage = "decoder")
        try {
            awaitAssistantTtsPlayback(playback, speaking, error, audioFocusGranted = { true })
            fail("TTS errors must terminate the completion loop")
        } catch (e: AssistantTtsPlaybackException) {
            assertEquals("decoder", e.message)
        }

        playback.value = PlaybackState(status = PlaybackStatus.Playing)
        assertEquals(
            AssistantTtsPlaybackTerminal.AUDIO_FOCUS_LOST,
            awaitAssistantTtsPlayback(playback, speaking, error, audioFocusGranted = { false }),
        )

        assertEquals(
            AssistantTtsPlaybackTerminal.TIMEOUT,
            awaitAssistantTtsPlayback(
                playback,
                speaking,
                error,
                audioFocusGranted = { true },
                timeoutMs = 1L,
            ),
        )

        val cancelled = backgroundScope.launch {
            awaitAssistantTtsPlayback(
                MutableStateFlow(PlaybackState(status = PlaybackStatus.Buffering)),
                MutableStateFlow(false),
                MutableStateFlow<String?>(null),
                audioFocusGranted = { true },
            )
        }
        runCurrent()
        cancelled.cancelAndJoin()
    }

    @Test fun minimizeDisposesCaptureButKeepsCommittedSpeechAndItsWaiter() = runTest {
        val rig = Rig(this)
        val voice = rig.voice
        voice.startListening()
        voice.cancelListeningIfUncommitted()
        runCurrent()
        assertEquals(AssistantVoicePhase.IDLE, voice.voicePhase.value)
        voice.startListening()
        runCurrent()
        voice.cancelListeningIfUncommitted()
        runCurrent()
        assertTrue(rig.recorder.disposed)
        assertTrue(rig.sent.isEmpty())

        val committed = Rig(this)
        committed.voice.startListening()
        runCurrent()
        committed.voice.stopListeningAndSendNow()
        runCurrent()
        committed.voice.cancelListeningIfUncommitted()
        assertEquals(AssistantVoicePhase.FINALIZING_ASR, committed.voice.voicePhase.value)
        val state = committed.recorder.state
        state.value = state.value.copy(voiceTurn = ASRVoiceTurn("turn", true, "final"))
        runCurrent()
        committed.voice.cancelListeningIfUncommitted()
        assertEquals(listOf(UIMessagePart.Text("final")), committed.sent.single())
        assertEquals(AssistantVoicePhase.THINKING_STREAMING, committed.voice.voicePhase.value)
        committed.reply.complete("ok")
        runCurrent()
        assertEquals(AssistantVoicePhase.IDLE, committed.voice.voicePhase.value)
    }

    @Test fun hardwareWakeRetriesErrorsAndInterruptsPlaybackWithoutDisablingContinuousVoice() = runTest {
        val r = Rig(backgroundScope)
        r.voice.setContinuousVoiceEnabled(true)
        r.voice.wakeListening()
        runCurrent()
        r.recorder.state.value = ASRState(status = ASRStatus.Error, errorMessage = "failed")
        runCurrent()
        assertEquals(AssistantVoicePhase.ERROR, r.voice.voicePhase.value)
        r.voice.wakeListening()
        runCurrent()
        assertEquals(AssistantVoicePhase.LISTENING, r.voice.voicePhase.value)
        assertNull(r.voice.errorMessage.value)
        r.recorder.state.value = ASRState(voiceTurn = ASRVoiceTurn("a", true, "question"))
        r.reply.complete("answer")
        runCurrent()
        assertEquals(AssistantVoicePhase.SPEAKING_TTS, r.voice.voicePhase.value)
        r.voice.cancelListeningForTyping()
        r.voice.wakeListening()
        runCurrent()
        assertTrue(r.playbackStopped)
        assertEquals(AssistantVoicePhase.LISTENING, r.voice.voicePhase.value)
        r.voice.setTtsEnabled(false)
        r.recorder.state.value = ASRState(voiceTurn = ASRVoiceTurn("b", true, "next"))
        runCurrent()
        assertEquals(2, r.sent.size)
        assertEquals(AssistantVoicePhase.LISTENING, r.voice.voicePhase.value)
    }

    @Test fun interruptedAutomaticTtsClearsAudibilityRoute() = runTest {
        val r = Rig(this)
        r.voice.setTtsEnabled(true)
        r.reply.complete("answer")
        r.voice.startListening()
        runCurrent()
        r.recorder.state.value = ASRState(voiceTurn = ASRVoiceTurn("a", true, "voice"))
        runCurrent()
        assertEquals(AssistantVoicePhase.SPEAKING_TTS, r.voice.voicePhase.value)
        assertTrue(r.audibility.contains(true))
        r.voice.interruptResponse()
        runCurrent()
        assertEquals(false, r.audibility.last())
    }

    private class Recorder : ASRController {
        override val state = MutableStateFlow(ASRState())
        var disposed = false
        var paused = false
        var stops = 0
        override fun start(onTranscriptChange: (String) -> Unit) {
            state.value = ASRState(status = ASRStatus.Listening)
        }
        override fun stop() {
            stops++
            state.value = state.value.copy(status = ASRStatus.Stopping)
        }
        override fun pauseCapture() { paused = true }
        override fun dispose() { disposed = true }
        fun pcm(vararg bytes: Byte) {
            state.value = state.value.copy(amplitudes = listOf(calculateRmsAmplitude(bytes, bytes.size)))
        }
    }

    private class Rig(
        scope: CoroutineScope,
        realtime: Boolean = true,
        autoPlay: Boolean = false,
        strings: (Int) -> String = { "resource:$it" },
    ) {
        val diagnostics = mutableListOf<String>()
        val recorder = Recorder()
        val sent = mutableListOf<List<UIMessagePart>>()
        val reply = CompletableDeferred<String?>()
        var permission = true
        val spoken = mutableListOf<String>()
        var playbackStopped = false
        val audibility = mutableListOf<Boolean>()
        var attachments: List<UIMessagePart> = emptyList()
        var consumed = 0
        var reject = false
        var payload: AssistantTurnContext? = null
        var requested = 0
        val voice = AssistantVoiceCoordinator(
            scope = scope,
            hasPermission = { permission },
            strings = strings,
            logAsrFailure = { diagnostics.add(it) },
            createCapture = { AssistantCapture(recorder, realtime) },
            screenContextSupplier = { requested++; payload },
            userAttachmentsSupplier = { attachments },
            onUserAttachmentsConsumed = { consumed++; attachments = emptyList() },
            send = {
                check(!reject) { "rejected" }
                sent.add(it)
                VoiceTurnHandle(Uuid.random(), reply)
            },
            autoPlay = { autoPlay },
            onSystemAudibleChanged = { audibility += it },
            speak = {
                spoken.add(it)
                audibility += true
                try {
                    awaitCancellation()
                } finally {
                    playbackStopped = true
                }
            },
            noSpeechTimeoutMs = 1_000,
        )
    }

    private fun CoroutineScope.wake(
        initial: () -> Boolean = { false },
        load: (suspend () -> Boolean?)? = null,
        save: (Boolean) -> Unit = {},
    ) = AssistantVoiceCoordinator(
        scope = this,
        hasPermission = { true },
        strings = { "resource:$it" },
        createCapture = { error("Unexpected recording") },
        screenContextSupplier = { null },
        send = { null },
        noSpeechTimeoutMs = 1_000,
        initialTtsEnabled = initial,
        loadInitialTtsEnabled = load,
        onTtsEnabledChanged = save,
    )

    @Test fun voiceReplyChoiceSurvivesNewWakesInBothDirections() = runTest {
        val changes = mutableListOf<Boolean>()
        fun nextWake(default: Boolean) = wake(
            initial = { changes.lastOrNull() ?: default },
            save = { changes.add(it) },
        )
        nextWake(false).setTtsEnabled(true)
        val second = nextWake(false)
        assertTrue(second.ttsEnabled.value)
        second.setTtsEnabled(false)
        assertFalse(nextWake(true).ttsEnabled.value)
        assertEquals(listOf(true, false), changes)
    }

    @Test fun lateAutoplayDefaultOnlyAppliesBeforeAnExplicitChoice() = runTest {
        val loaded = CompletableDeferred<Boolean>()
        val untouched = wake(load = { loaded.await() })
        val toggled = wake(load = { loaded.await() })
        runCurrent()
        assertFalse(untouched.ttsEnabled.value)
        toggled.setTtsEnabled(true)
        toggled.setTtsEnabled(false)
        loaded.complete(true)
        runCurrent()
        assertTrue(untouched.ttsEnabled.value)
        assertFalse(toggled.ttsEnabled.value)
    }

    @Test fun typedSendIsSingleTurnAndRetryStartsWithFreshEndpointAfterManualFlush() = runTest {
        val r = Rig(this, realtime = false)
        r.voice.setContinuousVoiceEnabled(true)
        r.reply.complete("")
        r.voice.submitText("typed")
        runCurrent()
        assertEquals(AssistantVoicePhase.IDLE, r.voice.voicePhase.value)
        r.voice.retry()
        runCurrent()
        r.voice.stopListeningAndSendNow()
        runCurrent()
        r.recorder.state.value = ASRState(status = ASRStatus.Idle, transcript = "spoken")
        runCurrent()
        assertEquals(AssistantVoicePhase.LISTENING, r.voice.voicePhase.value)
        assertNull(r.voice.submittedTurnId.value)
        assertEquals(1, r.recorder.stops)
        advanceTimeBy(1_001)
        assertEquals(AssistantVoicePhase.IDLE, r.voice.voicePhase.value)
        assertEquals(2, r.sent.size)
        assertTrue(r.spoken.isEmpty())
    }

    @Test fun withdrawalCancellationAndGenerationFailureNeverContinue() = runTest {
        for (end in listOf("withdrawn", "cancelled", "failed")) {
            val r = Rig(this)
            r.voice.setContinuousVoiceEnabled(true)
            r.voice.startListening()
            runCurrent()
            r.recorder.state.value = ASRState(voiceTurn = ASRVoiceTurn("a", true, "question"))
            runCurrent()
            when (end) {
                "withdrawn" -> r.reply.complete(null)
                "cancelled" -> r.reply.cancel()
                "failed" -> r.reply.completeExceptionally(IllegalStateException("failed"))
            }
            runCurrent()
            if (end == "failed") {
                assertEquals(AssistantVoicePhase.ERROR, r.voice.voicePhase.value)
                assertEquals("failed", r.voice.errorMessage.value)
                assertEquals(r.voice.submittedTurnId.value, r.voice.failedReplyTurnId)
            } else {
                assertEquals(AssistantVoicePhase.IDLE, r.voice.voicePhase.value)
                assertNull(r.voice.errorMessage.value)
            }
            assertTrue(r.spoken.isEmpty())
            assertTrue(r.voice.continuousVoiceEnabled.value)
        }
    }

    @Test fun defaultKeyboardAndVoiceStaySilent() = runTest {
        for (typed in listOf(true, false)) {
            val r = Rig(backgroundScope)
            if (typed) r.voice.submitText("keyboard") else {
                r.voice.startListening()
                runCurrent()
                r.recorder.state.value = ASRState(voiceTurn = ASRVoiceTurn("a", true, "voice"))
            }
            r.reply.complete("answer")
            runCurrent()
            assertEquals(1, r.sent.size)
            assertTrue(r.spoken.isEmpty())
            assertEquals(AssistantVoicePhase.IDLE, r.voice.voicePhase.value)
        }
    }

    @Test fun keyboardAutoplayRequiresBothPreferenceAndSessionSpeaker() = runTest {
        val r = Rig(this, autoPlay = true)
        assertTrue(r.voice.ttsEnabled.value)
        r.reply.complete("read once")
        r.voice.submitText("first")
        runCurrent()
        assertEquals(listOf("read once"), r.spoken)
        r.voice.setTtsEnabled(false)
        runCurrent()
        r.voice.submitText("second")
        runCurrent()
        assertTrue(r.playbackStopped)
        assertEquals(2, r.sent.size)
        assertEquals(listOf("read once"), r.spoken)
    }

    @Test fun sessionOptInIsVoiceOnlyAndMutingStopsAndPreventsPlayback() = runTest {
        val r = Rig(this)
        assertFalse(r.voice.ttsEnabled.value)
        r.voice.setTtsEnabled(true)
        r.reply.complete("answer")
        r.voice.submitText("typed")
        runCurrent()
        assertTrue(r.spoken.isEmpty())
        for (i in 1..2) {
            r.voice.startListening()
            runCurrent()
            r.recorder.state.value = ASRState(voiceTurn = ASRVoiceTurn("a", true, "voice"))
            runCurrent()
            assertEquals(listOf("answer"), r.spoken)
            r.voice.setTtsEnabled(false)
            runCurrent()
            assertTrue(r.playbackStopped)
            assertEquals(AssistantVoicePhase.IDLE, r.voice.voicePhase.value)
        }
        assertEquals(3, r.sent.size)
    }

    @Test fun cancelledGenerationIsNotSpokenOrReportedAsSuccessfulText() = runTest {
        val r = Rig(this, autoPlay = true)
        r.voice.submitText("question")
        runCurrent()
        r.reply.cancel()
        runCurrent()
        assertEquals(AssistantVoicePhase.IDLE, r.voice.voicePhase.value)
        assertNull(r.voice.errorMessage.value)
        assertTrue(r.spoken.isEmpty())
    }

    @Test fun closingAndScopeTeardownStopWaitingButLeaveTheSubmittedTurnToTheSession() = runTest {
        for (close in listOf(true, false)) {
            val job = Job()
            val r = Rig(CoroutineScope(job + UnconfinedTestDispatcher(testScheduler)), autoPlay = true)
            r.voice.setTtsEnabled(true)
            r.voice.submitText("voice")
            assertEquals(1, r.sent.size)
            if (close) {
                r.voice.close()
                assertEquals(AssistantVoicePhase.IDLE, r.voice.voicePhase.value)
                assertEquals("", r.voice.lastUserTranscript.value)
            }
            job.cancel()
            assertTrue(r.reply.isActive)
            r.reply.complete("late")
            assertTrue(r.spoken.isEmpty())
        }
    }

    @Test fun vadWaitsForFinalAndSendsImageExactlyOnce() = runTest {
        val r = Rig(this, autoPlay = true)
        val image = UIMessagePart.Image(url = "file:///screen.jpg")
        r.payload = AssistantScreenPayload(image)
        r.voice.startListening()
        assertEquals(AssistantVoicePhase.CONNECTING, r.voice.voicePhase.value)
        runCurrent()
        assertEquals(AssistantVoicePhase.LISTENING, r.voice.voicePhase.value)
        r.recorder.pcm(-1, 127, 0, -128)
        runCurrent()
        assertEquals(1f, r.voice.audioLevel.value, 0.001f)
        val state = r.recorder.state
        state.value = state.value.copy(transcript = "hel", voiceTurn = ASRVoiceTurn("a"))
        runCurrent()
        assertEquals("hel", r.voice.partialTranscript.value)
        advanceTimeBy(2_000)
        state.value = state.value.copy(voiceTurn = state.value.voiceTurn.stopped("a"))
        runCurrent()
        assertTrue(r.recorder.paused)
        assertEquals(AssistantVoicePhase.FINALIZING_ASR, r.voice.voicePhase.value)
        assertEquals(0, r.requested)
        state.value = state.value.copy(voiceTurn = state.value.voiceTurn.completed("a", " hello "))
        runCurrent()
        assertTrue(r.recorder.disposed)
        assertEquals("hello", r.voice.lastUserTranscript.value)
        assertEquals(listOf(image, UIMessagePart.Text("hello")), r.sent.single())
        assertEquals(AssistantVoicePhase.THINKING_STREAMING, r.voice.voicePhase.value)
        r.reply.complete("world")
        runCurrent()
        assertEquals(AssistantVoicePhase.SPEAKING_TTS, r.voice.voicePhase.value)
        r.voice.interruptResponse()
        runCurrent()
        assertTrue(r.playbackStopped)
        assertEquals(AssistantVoicePhase.IDLE, r.voice.voicePhase.value)
    }

    @Test fun idleTimeoutDisposesWithoutFlushOrSend() = runTest {
        for (realtime in listOf(true, false)) {
            val r = Rig(this, realtime)
            r.voice.startListening()
            runCurrent()
            r.recorder.pcm(0, 0)
            advanceTimeBy(1_001)
            assertTrue(r.recorder.disposed)
            assertEquals(0, r.recorder.stops)
            assertEquals(0, r.requested)
            assertTrue(r.sent.isEmpty())
            assertEquals(AssistantVoicePhase.IDLE, r.voice.voicePhase.value)
        }
    }

    @Test fun noiseMistakenForSpeechRestartsTheIdleTimeout() = runTest {
        val r = Rig(this)
        r.voice.startListening()
        runCurrent()
        val state = r.recorder.state
        state.value = state.value.copy(voiceTurn = ASRVoiceTurn("noise"))
        advanceTimeBy(5_000)
        assertFalse(r.recorder.disposed)
        state.value = state.value.copy(voiceTurn = ASRVoiceTurn())
        advanceTimeBy(999)
        assertFalse(r.recorder.disposed)
        advanceTimeBy(2)
        assertTrue(r.recorder.disposed)
        assertEquals(AssistantVoicePhase.IDLE, r.voice.voicePhase.value)
        assertNull(r.voice.errorMessage.value)
        assertTrue(r.sent.isEmpty())
    }

    @Test fun httpSilenceRestartsOnSpeechAndWaitsForFlush() = runTest {
        val r = Rig(this, realtime = false)
        r.voice.startListening()
        runCurrent()
        repeat(2) {
            r.recorder.pcm(0, 64)
            runCurrent()
            r.recorder.pcm(0, 0)
            advanceTimeBy(800)
            assertEquals(0, r.recorder.stops)
        }
        advanceTimeBy(101)
        assertEquals(1, r.recorder.stops)
        assertTrue(r.sent.isEmpty())
        r.recorder.state.value = ASRState(status = ASRStatus.Idle, transcript = "done")
        runCurrent()
        assertEquals(listOf(UIMessagePart.Text("done")), r.sent.single())
        r.voice.interruptResponse()
        runCurrent()
        assertEquals(AssistantVoicePhase.IDLE, r.voice.voicePhase.value)
    }

    @Test fun manualStopAndEmptyFinalNeverSendPartial() = runTest {
        val r = Rig(this, realtime = false)
        r.voice.startListening()
        runCurrent()
        r.voice.stopListeningAndSendNow()
        runCurrent()
        assertEquals(1, r.recorder.stops)
        r.recorder.state.value = ASRState(status = ASRStatus.Idle, transcript = "  ")
        runCurrent()
        assertTrue(r.sent.isEmpty())
        assertEquals(0, r.requested)
    }

    @Test fun permissionRetryCancelAndLateFinal() = runTest {
        val r = Rig(this)
        r.permission = false
        r.voice.startListening()
        runCurrent()
        assertEquals(AssistantVoicePhase.ERROR, r.voice.voicePhase.value)
        assertNotNull(r.voice.errorMessage.value)
        r.permission = true
        r.voice.retry()
        runCurrent()
        assertNull(r.voice.errorMessage.value)
        r.voice.cancelListening()
        r.recorder.state.value = ASRState(voiceTurn = ASRVoiceTurn("a", true, "late"))
        runCurrent()
        assertTrue(r.recorder.disposed)
        assertTrue(r.sent.isEmpty())
        assertEquals(0f, r.voice.audioLevel.value, 0f)
    }

    @Test fun typedTextReplacesRecordingAndUsesSameSupplier() = runTest {
        val r = Rig(this)
        r.payload = AssistantScreenPayload(UIMessagePart.Text("屏幕文字"))
        r.voice.startListening()
        runCurrent()
        r.voice.submitText(" 输入 ")
        r.reply.complete(null)
        runCurrent()
        assertTrue(r.recorder.disposed)
        assertEquals(listOf(UIMessagePart.Text("屏幕文字"), UIMessagePart.Text("输入")), r.sent.single())
        assertEquals(AssistantVoicePhase.IDLE, r.voice.voicePhase.value)
    }

    @Test fun typedAndSpokenTurnsOrderFilesBeforeScreenAndTextAndConsumeOnAdmission() = runTest {
        val photo = UIMessagePart.Image("file:///photo.jpg")
        val file = UIMessagePart.Document("file:///a.pdf", "a.pdf", "application/pdf")
        val screen = UIMessagePart.Image("file:///screen.jpg")
        for (typed in listOf(true, false)) {
            val r = Rig(backgroundScope)
            var committed = false
            r.attachments = listOf(photo, file)
            r.payload = AssistantScreenPayload(screen, commit = { committed = true })
            if (typed) {
                r.voice.submitText("  describe  ")
            } else {
                r.voice.startListening()
                runCurrent()
                assertEquals(0, r.consumed)
                r.recorder.state.value = ASRState(voiceTurn = ASRVoiceTurn("voice", true, "describe"))
            }
            runCurrent()
            assertEquals(listOf(photo, file, screen, UIMessagePart.Text("describe")), r.sent.single())
            assertTrue(committed)
            assertTrue(r.attachments.isEmpty())
            assertEquals(1, r.consumed)
            assertFalse(r.reply.isCompleted)
            r.reply.complete("ok")
            runCurrent()
            assertEquals(1, r.consumed)
        }
    }

    @Test fun textOnlyDecisionNeverConsumesFilesEvenWhenTheDraftIsBlank() = runTest {
        val photo = UIMessagePart.Image("file:///keep.jpg")
        for (draft in listOf("   ", "  question  ")) {
            val r = Rig(backgroundScope)
            r.attachments = listOf(photo)
            r.payload = AssistantTurnContext.TextOnly
            r.voice.submitText(draft)
            runCurrent()
            assertEquals(1, r.requested)
            if (draft.isBlank()) {
                assertTrue(r.sent.isEmpty())
                assertEquals(AssistantVoicePhase.IDLE, r.voice.voicePhase.value)
            } else {
                assertEquals(listOf(UIMessagePart.Text("question")), r.sent.single())
            }
            assertEquals(listOf(photo), r.attachments)
            assertEquals(0, r.consumed)
        }
    }

    @Test fun blankTypedTurnWithOnlyFilesDoesNotCreateAnEmptyTextPart() = runTest {
        val r = Rig(backgroundScope)
        val document = UIMessagePart.Document("file:///draft.txt", "draft.txt")
        r.attachments = listOf(document)
        r.voice.submitText("   ")
        runCurrent()
        assertEquals(listOf(document), r.sent.single())
        assertEquals(1, r.consumed)
        r.reply.complete(null)
        runCurrent()
        r.voice.submitText("")
        runCurrent()
        assertEquals(1, r.sent.size)
    }

    @Test fun enqueueRejectionRetainsUserFilesAndRollsBackOnlyPreparedScreen() = runTest {
        val r = Rig(backgroundScope)
        val photo = UIMessagePart.Image("file:///keep.jpg")
        var rollbacks = 0
        r.attachments = listOf(photo)
        r.payload = AssistantScreenPayload(UIMessagePart.Text("context"), rollback = { rollbacks++ })
        r.reject = true
        r.voice.submitText("retry me")
        runCurrent()
        assertEquals(1, rollbacks)
        assertEquals(0, r.consumed)
        assertEquals(listOf(photo), r.attachments)
        assertEquals(AssistantVoicePhase.ERROR, r.voice.voicePhase.value)
        r.reject = false
        r.voice.submitText("retry me")
        runCurrent()
        assertEquals(1, r.consumed)
        assertEquals(photo, r.sent.single().first())
    }

    @Test fun silenceNeverSubmitsAnAttachmentWithoutAnExplicitSend() = runTest {
        val r = Rig(backgroundScope)
        val photo = UIMessagePart.Image("file:///keep.jpg")
        r.attachments = listOf(photo)
        r.voice.startListening()
        advanceTimeBy(1_001)
        runCurrent()
        assertTrue(r.sent.isEmpty())
        assertEquals(listOf(photo), r.attachments)
        assertEquals(0, r.consumed)
    }

    @Test fun requestMemoryFailureOnTheVoiceHandleDoesNotOverrideTheLocalizedChatError() = runTest {
        val rig = Rig(backgroundScope)
        rig.voice.submitText("question")
        runCurrent()
        rig.reply.completeExceptionally(IllegalStateException("Out of memory while building the request.", OutOfMemoryError()))
        runCurrent()
        assertEquals("resource:${R.string.error_title_generation}", rig.voice.errorMessage.value)
    }

    @Test fun adapterFailureUsesTheSelectedLocaleAndKeepsDiagnosticsSeparate() = runTest {
        for ((directory, expected) in listOf(
            "values" to "Could not start speech recognition. Try again.",
            "values-zh" to "无法启动语音识别，请重试",
        )) {
            val rig = Rig(backgroundScope, strings = overlayTestStrings(directory))
            rig.voice.startListening()
            runCurrent()
            val raw = "Failed to initialize ASR session"
            rig.recorder.state.value = ASRState(status = ASRStatus.Error, errorMessage = raw)
            runCurrent()
            assertEquals(expected, rig.voice.errorMessage.value)
            assertEquals(listOf(raw), rig.diagnostics)
            assertTrue(rig.recorder.disposed)
            assertTrue(rig.sent.isEmpty())
        }
    }

    @Test fun adapterFailureCategoriesResolveDuringFinalization() = runTest {
        val cases = mapOf(
            "Microphone permission is required" to R.string.assistant_wake_mic_permission,
            "Failed to finish ASR session" to R.string.assistant_wake_asr_finish_failed,
            "Timed out waiting for final ASR result" to R.string.assistant_wake_asr_timeout,
            "ASR websocket failed" to R.string.assistant_wake_asr_network,
            "Audio recording failed" to R.string.assistant_wake_asr_audio_failed,
            "AudioRecord read error: -3" to R.string.assistant_wake_asr_audio_failed,
            "Invalid ASR response" to R.string.assistant_wake_asr_invalid_response,
            "Unsupported ASR response type: 7" to R.string.assistant_wake_asr_invalid_response,
            "The Volcengine ASR endpoint is outdated. Change the WebSocket URL" to R.string.assistant_wake_asr_endpoint,
            "ASR error 42: detail" to R.string.assistant_wake_asr_failed,
        )
        for ((message, reason) in cases) {
            val rig = Rig(backgroundScope)
            rig.voice.startListening()
            runCurrent()
            rig.voice.stopListeningAndSendNow()
            runCurrent()
            assertEquals(AssistantVoicePhase.FINALIZING_ASR, rig.voice.voicePhase.value)
            rig.recorder.state.value = ASRState(status = ASRStatus.Error, errorMessage = message)
            runCurrent()
            assertEquals("resource:$reason", rig.voice.errorMessage.value)
            assertEquals(listOf(message), rig.diagnostics)
            assertTrue(rig.sent.isEmpty())
        }
    }

    @Test fun microphoneAndAsrFailuresUseTheHostStringResolver() = runTest {
        val rig = Rig(backgroundScope)
        rig.permission = false
        rig.voice.startListening()
        runCurrent()
        assertEquals("resource:${R.string.assistant_wake_mic_permission}", rig.voice.errorMessage.value)
        rig.permission = true
        rig.voice.retry()
        runCurrent()
        rig.recorder.state.value = ASRState(status = ASRStatus.Error)
        runCurrent()
        assertEquals("resource:${R.string.assistant_wake_asr_failed}", rig.voice.errorMessage.value)
        assertTrue(rig.sent.isEmpty())
    }
}
