package me.rerere.rikkahub.assistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRController
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.rikkahub.data.datastore.getSelectedTTSProvider
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.FloatingWakePrefs
import me.rerere.rikkahub.service.NotificationAudioState
import me.rerere.rikkahub.service.VoiceTurnHandle
import me.rerere.rikkahub.ui.pages.chat.createVoiceAsr
import me.rerere.rikkahub.utils.extractQuotedContentAsText
import me.rerere.rikkahub.utils.removeBracketedContent
import me.rerere.rikkahub.utils.stripMarkdown
import me.rerere.tts.controller.TtsController
import me.rerere.tts.model.PlaybackStatus
import me.rerere.tts.provider.TTSManager
import okhttp3.OkHttpClient
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.uuid.Uuid

enum class AssistantVoicePhase { IDLE, CONNECTING, LISTENING, FINALIZING_ASR, THINKING_STREAMING, SPEAKING_TTS, ERROR }

private const val TTS_PLAYBACK_POLL_INTERVAL_MS = 100L
private const val TTS_PLAYBACK_TIMEOUT_MS = 60_000L

/** Terminal observations for the bounded TTS completion loop. */
internal enum class AssistantTtsPlaybackTerminal {
    COMPLETED,
    NO_AUDIO,
    AUDIO_FOCUS_LOST,
    TIMEOUT,
}

/** A provider or player error is terminal and should surface through the voice error state. */
internal class AssistantTtsPlaybackException(message: String) : IllegalStateException(message)

/** Hold transient focus only for the lifetime of this player, including interrupted playback. */
internal inline fun withAssistantTtsFocus(
    request: () -> Boolean,
    abandon: () -> Unit,
    play: () -> Unit,
) {
    if (!request()) return
    try {
        play()
    } finally {
        abandon()
    }
}

/**
 * Wait for one TTS request to reach a terminal state. Playback can briefly report [Playing]
 * before [isSpeaking] changes, so completion is based on both signals. An idle/ended player
 * before the first speaking observation is still terminal and must not leave the voice phase in
 * SPEAKING_TTS. The timeout bounds providers that never produce audio or a terminal state.
 */
internal suspend fun awaitAssistantTtsPlayback(
    playbackState: StateFlow<me.rerere.tts.model.PlaybackState>,
    isSpeaking: StateFlow<Boolean>,
    error: StateFlow<String?>,
    audioFocusGranted: () -> Boolean,
    timeoutMs: Long = TTS_PLAYBACK_TIMEOUT_MS,
    onState: (me.rerere.tts.model.PlaybackState, String?, Boolean) -> Unit = { _, _, _ -> },
): AssistantTtsPlaybackTerminal {
    return try {
        withTimeout<AssistantTtsPlaybackTerminal>(timeoutMs) {
            var started = false
            while (true) {
                val playback = playbackState.value
                val playbackError = error.value
                val speaking = isSpeaking.value
                onState(playback, playbackError, speaking)
                if (playbackError != null || playback.status == PlaybackStatus.Error) {
                    throw AssistantTtsPlaybackException(
                        playbackError ?: playback.errorMessage ?: "TTS playback failed",
                    )
                }
                if (speaking) started = true
                if (!audioFocusGranted()) return@withTimeout AssistantTtsPlaybackTerminal.AUDIO_FOCUS_LOST
                if (started && !speaking) return@withTimeout AssistantTtsPlaybackTerminal.COMPLETED
                if (!started && !speaking && playback.status in setOf(PlaybackStatus.Idle, PlaybackStatus.Ended)) {
                    return@withTimeout AssistantTtsPlaybackTerminal.NO_AUDIO
                }
                delay(TTS_PLAYBACK_POLL_INTERVAL_MS)
            }
            error("TTS completion loop unexpectedly exited")
        }
    } catch (_: TimeoutCancellationException) {
        AssistantTtsPlaybackTerminal.TIMEOUT
    }
}

internal data class AssistantCapture(val recorder: ASRController, val serverVad: Boolean)

internal suspend fun createAssistantCapture(context: Context, settingsStore: SettingsStore, client: OkHttpClient): AssistantCapture {
    val provider = checkNotNull(settingsStore.awaitLoaded().getSelectedASRProvider()) {
        context.getString(R.string.assistant_wake_asr_setup)
    }
    return AssistantCapture(
        createVoiceAsr(context.applicationContext, client, provider, assistantSession = true),
        provider.supportsServerVadVoiceMode,
    )
}

class AssistantVoiceCoordinator internal constructor(
    private val scope: CoroutineScope,
    private val hasPermission: () -> Boolean,
    private val strings: (Int) -> String,
    private val createCapture: suspend () -> AssistantCapture,
    private val screenContextSupplier: suspend () -> AssistantTurnContext?,
    private val send: AssistantStageLatencyLogger.Turn?.(List<UIMessagePart>) -> VoiceTurnHandle?,
    private val speak: (suspend AssistantStageLatencyLogger.Turn?.(String) -> Unit)? = null,
    private val onSystemAudibleChanged: (Boolean) -> Unit = {},
    private val latency: AssistantStageLatencyLogger? = null,
    private val noSpeechTimeoutMs: Long,
    private val checkAdmission: () -> Unit = {},
    private val autoPlay: () -> Boolean = { false },
    private val logAsrFailure: (String) -> Unit = { Log.w("AssistantVoice", it) },
    private val acquireMicrophoneHost: (suspend (onLost: () -> Unit) -> Closeable?)? = null,
    private val initialTtsEnabled: () -> Boolean = autoPlay,
    private val loadInitialTtsEnabled: (suspend () -> Boolean?)? = null,
    private val onTtsEnabledChanged: (Boolean) -> Unit = {},
    private val initialContinuousVoiceEnabled: () -> Boolean = { false },
    private val onContinuousVoiceEnabledChanged: (Boolean) -> Unit = {},
    private val continuousListenDelayMs: Long = 300L,
    private var userAttachmentsSupplier: () -> List<UIMessagePart> = { emptyList() },
    private val sendSpoken: AssistantStageLatencyLogger.Turn?.(List<UIMessagePart>) -> VoiceTurnHandle? = send,
    private var onUserAttachmentsConsumed: () -> Unit = {},
) {
    constructor(
        context: Context,
        scope: CoroutineScope,
        conversationId: Uuid,
        chatService: ChatService,
        settingsStore: SettingsStore,
        client: OkHttpClient,
        ttsManager: TTSManager,
        screenContextSupplier: suspend () -> AssistantTurnContext? = { null },
        noSpeechTimeoutMs: Long = 25_000L,
        userAttachmentsSupplier: () -> List<UIMessagePart> = { emptyList() },
        onUserAttachmentsConsumed: () -> Unit = {},
        onSystemAudibleChanged: (Boolean) -> Unit = {},
    ) : this(
        scope = scope,
        strings = context::getString,
        hasPermission = {
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        },
        createCapture = { createAssistantCapture(context, settingsStore, client) },
        screenContextSupplier = screenContextSupplier,
        userAttachmentsSupplier = userAttachmentsSupplier,
        onUserAttachmentsConsumed = onUserAttachmentsConsumed,
        autoPlay = { settingsStore.settingsFlow.value.displaySetting.autoPlayTTSAfterGeneration },
        initialTtsEnabled = {
            FloatingWakePrefs.voiceReplyEnabled(context.applicationContext)
                ?: settingsStore.settingsFlow.value.displaySetting.autoPlayTTSAfterGeneration
        },
        loadInitialTtsEnabled = {
            if (FloatingWakePrefs.voiceReplyEnabled(context.applicationContext) != null) null
            else settingsStore.awaitLoaded().displaySetting.autoPlayTTSAfterGeneration
        },
        onTtsEnabledChanged = { enabled -> FloatingWakePrefs.setVoiceReplyEnabled(context.applicationContext, enabled) },
        initialContinuousVoiceEnabled = { FloatingWakePrefs.isContinuousVoiceEnabled(context.applicationContext) },
        onContinuousVoiceEnabledChanged = { enabled ->
            FloatingWakePrefs.setContinuousVoiceEnabled(context.applicationContext, enabled)
        },
        checkAdmission = { chatService.checkVoiceAdmission(conversationId) },
        latency = AssistantStageLatencyLogger.shared,
        send = { parts -> chatService.enqueueVoiceMessage(conversationId, parts, trace = this, spokenVoice = false) },
        sendSpoken = { parts -> chatService.enqueueVoiceMessage(conversationId, parts, trace = this, spokenVoice = true) },
        speak = { reply ->
            val trace = this
            val settings = settingsStore.awaitLoaded()
            val provider = settings.getSelectedTTSProvider()
            var text = reply
            if (settings.displaySetting.ttsOnlyReadQuoted) text = text.extractQuotedContentAsText() ?: text
            if (settings.displaySetting.ttsOnlyReadOutsideBrackets) text = text.removeBracketedContent() ?: text
            text = text.stripMarkdown()
            if (provider != null && text.isNotBlank()) {
                val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val focusGranted = AtomicBoolean(false)
                val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener { change ->
                        focusGranted.set(change == AudioManager.AUDIOFOCUS_GAIN)
                    }
                    .build()
                withAssistantTtsFocus(
                    request = { audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED },
                    abandon = { audioManager.abandonAudioFocusRequest(focusRequest) },
                ) {
                    focusGranted.set(true)
                    val player = TtsController(context.applicationContext, ttsManager)
                    try {
                        player.setProvider(provider)
                        player.setSpeed(settings.defaultTTSPlaybackSpeed)
                        player.speak(text)
                        awaitAssistantTtsPlayback(
                            playbackState = player.playbackState,
                            isSpeaking = player.isSpeaking,
                            error = player.error,
                            audioFocusGranted = focusGranted::get,
                            onState = { playback, error, speaking ->
                                val volume = runCatching {
                                    audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                                }.getOrDefault(0)
                                val muted = runCatching {
                                    audioManager.isStreamMute(AudioManager.STREAM_MUSIC)
                                }.getOrDefault(true)
                                onSystemAudibleChanged(
                                    NotificationAudioState(
                                        speaking = speaking,
                                        playbackPlaying = playback.status == PlaybackStatus.Playing,
                                        volume = volume,
                                        muted = muted,
                                        audioFocusGranted = focusGranted.get(),
                                        ttsError = error != null || playback.status == PlaybackStatus.Error,
                                    ).systemAudible,
                                )
                                if (playback.status == PlaybackStatus.Playing) trace?.firstAudio()
                            },
                        )
                    } finally {
                        player.dispose()
                    }
                }
            }
        },
        onSystemAudibleChanged = onSystemAudibleChanged,
        noSpeechTimeoutMs = noSpeechTimeoutMs,
    )

    // The wake factory creates the coordinator before it has a reference to its driver.
    internal fun bindUserAttachments(supplier: () -> List<UIMessagePart>, consumed: () -> Unit) {
        userAttachmentsSupplier = supplier
        onUserAttachmentsConsumed = consumed
    }

    private var speakerToggled = false
    private val speaker = MutableStateFlow(initialTtsEnabled())
    val ttsEnabled = speaker.asStateFlow()
    private val continuous = MutableStateFlow(initialContinuousVoiceEnabled())
    val continuousVoiceEnabled = continuous.asStateFlow()
    private var suppressedAutoListenForTyping = false

    init {
        if (loadInitialTtsEnabled != null) {
            scope.launch {
                val loaded = loadInitialTtsEnabled.invoke()
                if (loaded != null && !speakerToggled) speaker.value = loaded
            }
        }
    }

    internal fun restoreTtsEnabled(enabled: Boolean) {
        speakerToggled = true
        speaker.value = enabled
    }

    fun setTtsEnabled(enabled: Boolean) {
        restoreTtsEnabled(enabled)
        onTtsEnabledChanged(enabled)
        if (!enabled && phase.value == AssistantVoicePhase.SPEAKING_TTS) reset()
    }

    internal fun restoreContinuousVoiceEnabled(enabled: Boolean) {
        continuous.value = enabled
    }

    fun setContinuousVoiceEnabled(enabled: Boolean) {
        restoreContinuousVoiceEnabled(enabled)
        onContinuousVoiceEnabledChanged(enabled)
        if (enabled && !speaker.value) setTtsEnabled(true)
    }

    private val phase = MutableStateFlow(AssistantVoicePhase.IDLE)
    val voicePhase = phase.asStateFlow()
    private val partial = MutableStateFlow("")
    val partialTranscript = partial.asStateFlow()
    private val last = MutableStateFlow("")
    val lastUserTranscript = last.asStateFlow()
    private val level = MutableStateFlow(0f)
    val audioLevel = level.asStateFlow()
    private val failure = MutableStateFlow<String?>(null)
    val errorMessage = failure.asStateFlow()
    internal var failedReplyTurnId: Uuid? = null
        private set
    private var turn: Job? = null
    private val submitted = MutableStateFlow<Uuid?>(null)
    val submittedTurnId = submitted.asStateFlow()
    private var finish = MutableStateFlow<Endpoint?>(null)
    private enum class Endpoint { SERVER, FLUSH, EMPTY }

    fun microphoneGranted() = hasPermission()

    fun startListening() {
        if (turn?.isActive == true) return
        suppressedAutoListenForTyping = false
        runTurn(null)
    }

    /** A hardware wake requests capture, never the mic button's stop-and-send action. */
    fun wakeListening() {
        suppressedAutoListenForTyping = false
        when (phase.value) {
            AssistantVoicePhase.CONNECTING, AssistantVoicePhase.LISTENING, AssistantVoicePhase.FINALIZING_ASR -> return
            AssistantVoicePhase.THINKING_STREAMING -> {
                // Don't discard an input still waiting for a screenshot or a user decision.
                if (submitted.value == null) return
                try {
                    checkAdmission()
                } catch (e: IllegalStateException) {
                    failure.value = e.message ?: strings(R.string.assistant_wake_voice_failed)
                    return
                }
                // Detach only our waiter. The session keeps generating and queues the next turn.
                interruptResponse()
            }
            AssistantVoicePhase.SPEAKING_TTS -> interruptResponse()
            AssistantVoicePhase.IDLE, AssistantVoicePhase.ERROR -> Unit
        }
        startListening()
    }

    fun retry() = startListening()

    fun stopListeningAndSendNow() {
        if (phase.value == AssistantVoicePhase.LISTENING) finish.value = Endpoint.FLUSH
    }

    fun submitText(text: String, allowAttachmentOnly: Boolean = false, onSent: () -> Unit = {}) {
        suppressedAutoListenForTyping = true
        if (text.isBlank() && !allowAttachmentOnly && userAttachmentsSupplier().isEmpty()) return
        if (phase.value == AssistantVoicePhase.SPEAKING_TTS) reset()
        cancelListening()
        if (turn?.isActive == true) return
        runTurn(text.trim(), onSent)
    }

    fun cancelListeningForTyping() {
        suppressedAutoListenForTyping = true
        cancelListening()
    }

    fun cancelListening() {
        when (phase.value) {
            AssistantVoicePhase.CONNECTING, AssistantVoicePhase.LISTENING,
            AssistantVoicePhase.FINALIZING_ASR, AssistantVoicePhase.ERROR -> reset()
            else -> Unit
        }
    }

    fun interruptResponse() = reset()

    /** 收起窗口：停止录音、等待和朗读；已经发出的回合归会话管，这里不碰 */
    fun close() {
        reset()
        last.value = ""
    }

    private fun reset() {
        turn?.cancel()
        partial.value = ""
        failedReplyTurnId = null
        failure.value = null
        level.value = 0f
        phase.value = AssistantVoicePhase.IDLE
    }

    private fun prepareTurn(typed: String?) {
        failedReplyTurnId = null
        failure.value = null
        partial.value = ""
        submitted.value = null
        if (typed == null) {
            finish = MutableStateFlow(null)
            phase.value = AssistantVoicePhase.CONNECTING
        } else {
            phase.value = AssistantVoicePhase.THINKING_STREAMING
        }
    }

    private fun canContinueListening() = continuous.value && !suppressedAutoListenForTyping && hasPermission()

    private fun runTurn(typed: String?, onSent: () -> Unit = {}) {
        prepareTurn(typed)
        val previous = turn
        turn = scope.launch(start = CoroutineStart.LAZY) {
            try {
                previous?.join()
                while (isActive) {
                    val text = typed ?: listen(finish).trim()
                    if (typed == null && text.isEmpty()) break
                    phase.value = AssistantVoicePhase.THINKING_STREAMING
                    last.value = text
                    val trace = latency?.start(voice = typed == null)
                    var submittedHandle: VoiceTurnHandle? = null
                    var spoke = false
                    try {
                        val handle = enqueue(text, trace, spokenVoice = typed == null) ?: break
                        submittedHandle = handle
                        submitted.value = handle.turnId
                        onSent()
                        val reply = try {
                            handle.completion.await()
                        } catch (e: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            break // Only the owned generation was cancelled, not the wake scope.
                        } catch (e: Exception) {
                            currentCoroutineContext().ensureActive()
                            failedReplyTurnId = handle.turnId
                            failure.value = localizeGenerationFailure(e)
                            phase.value = AssistantVoicePhase.ERROR
                            return@launch
                        }
                        currentCoroutineContext().ensureActive()
                        if (reply == null) break // Withdrawn or handed off; a blank reply is still a completed turn.
                        if (speak != null && reply.isNotBlank() && speaker.value && (typed == null || autoPlay())) {
                            phase.value = AssistantVoicePhase.SPEAKING_TTS
                            try {
                                speak(trace, reply)
                            } finally {
                                // A cancelled or failed speaker must never leave a stale audible route.
                                onSystemAudibleChanged(false)
                            }
                            spoke = true
                        }
                    } finally {
                        // A hardware wake may detach the waiter while the owned generation continues.
                        if (trace != null) {
                            val completion = submittedHandle?.completion
                            if (completion == null) trace.finish() else completion.invokeOnCompletion { cause ->
                                if (cause != null || spoke) trace.finish() else trace.finishAfterBubble(scope)
                            }
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    if (typed != null || !canContinueListening()) break
                    if (spoke && continuousListenDelayMs > 0) {
                        delay(continuousListenDelayMs) // Let the loudspeaker echo decay before reopening the mic.
                        if (!canContinueListening()) break
                    }
                    prepareTurn(null)
                }
                phase.value = AssistantVoicePhase.IDLE
            } catch (e: Exception) {
                if (e is CancellationException && !isActive) throw e
                failure.value = when {
                    e is TimeoutCancellationException -> strings(R.string.assistant_wake_asr_timeout)
                    e is RecognitionFailure -> {
                        e.message?.let(logAsrFailure)
                        strings(recognitionFailureText(e.message))
                    }
                    else -> e.message ?: strings(R.string.assistant_wake_voice_failed)
                }
                phase.value = AssistantVoicePhase.ERROR
            }
        }
        turn?.start()
    }

    // Coroutine stack recovery may wrap the original request failure.
    private fun localizeGenerationFailure(error: Exception): String {
        val causes = generateSequence<Throwable>(error) { it.cause }
        return when {
            causes.any { it is OutOfMemoryError } -> strings(R.string.error_title_generation)
            causes.any { it.message == "No chat model selected" } -> strings(R.string.assistant_wake_no_model)
            else -> error.message ?: strings(R.string.error_title_generation)
        }
    }

    private suspend fun enqueue(text: String, trace: AssistantStageLatencyLogger.Turn?, spokenVoice: Boolean): VoiceTurnHandle? {
        val send = if (spokenVoice) sendSpoken else this.send
        checkAdmission()
        val screen = when (val context = screenContextSupplier()) {
            AssistantTurnContext.TextOnly -> {
                if (text.isBlank()) return null
                currentCoroutineContext().ensureActive()
                return send(trace, listOf(UIMessagePart.Text(text)))
            }
            is AssistantScreenPayload -> context
            null -> null
        }
        val attachments = userAttachmentsSupplier()
        val handle = try {
            currentCoroutineContext().ensureActive()
            val parts = attachments + listOfNotNull(screen?.part, text.takeIf { it.isNotEmpty() }?.let { UIMessagePart.Text(it) })
            if (parts.isEmpty()) null else send(trace, parts)
        } catch (e: Exception) {
            screen?.rollback?.invoke()
            throw e
        }
        if (handle == null) {
            screen?.rollback?.invoke()
        } else {
            screen?.commit?.invoke()
            if (attachments.isNotEmpty()) onUserAttachmentsConsumed()
        }
        return handle
    }

    private suspend fun listen(endpoint: MutableStateFlow<Endpoint?>): String {
        check(hasPermission()) { strings(R.string.assistant_wake_mic_permission) }
        val host = acquireMicrophoneHost?.let { acquire ->
            checkNotNull(acquire(::cancelListening)) { strings(R.string.assistant_overlay_mic_unavailable) }
        }
        return host.use {
            // The activity launch suspends; permission can change before it becomes top-resumed.
            if (it != null) check(hasPermission()) { strings(R.string.assistant_wake_mic_permission) }
            capture(endpoint, it)
        }
    }

    private suspend fun capture(endpoint: MutableStateFlow<Endpoint?>, host: Closeable?): String {
        val (recorder, serverVad) = createCapture()
        try {
            currentCoroutineContext().ensureActive()
            recorder.start {}
            withTimeout(15_000) {
                recorder.state.first { state ->
                    state.checkError()
                    state.status != ASRStatus.Connecting
                }
            }
            phase.value = AssistantVoicePhase.LISTENING
            val end = withTimeout(120_000) { awaitEndpoint(recorder, serverVad, endpoint) }
            if (end == Endpoint.EMPTY) return ""
            phase.value = AssistantVoicePhase.FINALIZING_ASR
            level.value = 0f
            if (end == Endpoint.SERVER) recorder.pauseCapture() else recorder.stop()
            // Final results can arrive long after the mic stops. Do not hold the activity for them.
            host?.close()
            return withTimeout(if (serverVad) 15_000L else 60_000L) {
                val final = recorder.state.first { state ->
                    state.checkError()
                    partial.value = state.transcript
                    if (end == Endpoint.SERVER) {
                        check(state.voiceTurn.isComplete || state.status == ASRStatus.Listening) { strings(R.string.assistant_wake_asr_early_end) }
                        state.voiceTurn.isComplete
                    } else {
                        state.status == ASRStatus.Idle || state.voiceTurn.isComplete
                    }
                }
                final.voiceTurn.finalText ?: final.transcript
            }
        } finally {
            recorder.dispose()
            level.value = 0f
            partial.value = ""
        }
    }

    private suspend fun awaitEndpoint(
        recorder: ASRController,
        serverVad: Boolean,
        endpoint: MutableStateFlow<Endpoint?>,
    ): Endpoint = coroutineScope {
        fun armIdle() = launch {
            delay(noSpeechTimeoutMs)
            endpoint.compareAndSet(null, Endpoint.EMPTY)
        }
        var idle: Job? = armIdle()
        var silence: Job? = null
        var heard = false
        try {
            combine(recorder.state, endpoint) { state, request ->
                state.checkError()
                check(state.status == ASRStatus.Listening || state.voiceTurn.isComplete) { strings(R.string.assistant_wake_asr_disconnected) }
                partial.value = state.transcript
                // All six speech adapters already compute normalized PCM RMS (-60..0 dB).
                val rms = state.amplitudes.lastOrNull()?.coerceIn(0f, 1f) ?: 0f
                level.value = rms
                if (state.voiceTurn.itemId != null || state.transcript.isNotBlank() || (!serverVad && rms > 0.32f)) {
                    heard = true
                    idle?.cancel()
                    idle = null
                } else if (serverVad && idle == null) {
                    // 识别器发现刚才的“说话”是噪声并撤销了，重新等用户开口
                    idle = armIdle()
                }
                if (!serverVad && heard) {
                    if (rms > 0.32f) {
                        silence?.cancel()
                        silence = null
                    } else if (silence == null) {
                        silence = launch {
                            delay(900)
                            endpoint.compareAndSet(null, Endpoint.FLUSH)
                        }
                    }
                }
                if (serverVad && state.voiceTurn.speechEnded) Endpoint.SERVER else request
            }.first { it != null }!!
        } finally {
            idle?.cancel()
            silence?.cancel()
        }
    }
}

private class RecognitionFailure(message: String?) : Exception(message)

private fun ASRState.checkError() {
    if (status == ASRStatus.Error || errorMessage != null) throw RecognitionFailure(errorMessage)
}

// Speech adapters also serve non-overlay callers. Keep their diagnostics out of the localized UI.
private fun recognitionFailureText(message: String?): Int = when (message) {
    "Microphone permission is required" -> R.string.assistant_wake_mic_permission
    "Failed to initialize ASR session" -> R.string.assistant_wake_asr_start_failed
    "Failed to finish ASR session" -> R.string.assistant_wake_asr_finish_failed
    "Timed out waiting for final ASR result" -> R.string.assistant_wake_asr_timeout
    "ASR websocket failed" -> R.string.assistant_wake_asr_network
    "Audio recording failed" -> R.string.assistant_wake_asr_audio_failed
    "Invalid ASR response", "ASR response header is truncated", "Invalid ASR response header",
    "ASR response is truncated", "Invalid ASR payload size" -> R.string.assistant_wake_asr_invalid_response
    else -> when {
        message == null -> R.string.assistant_wake_asr_failed
        message.startsWith("The Volcengine ASR endpoint is outdated.") -> R.string.assistant_wake_asr_endpoint
        message.startsWith("AudioRecord read error:") -> R.string.assistant_wake_asr_audio_failed
        message.startsWith("Unsupported ASR response type:") || message.startsWith("Unsupported ASR compression:") ->
            R.string.assistant_wake_asr_invalid_response
        else -> R.string.assistant_wake_asr_failed
    }
}
