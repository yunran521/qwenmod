package me.rerere.rikkahub.ui.floating

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.PowerManager
import android.os.SystemClock
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRController
import me.rerere.asr.ASRState
import me.rerere.common.android.RedactedLog
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.FloatingBallRecordingForegroundService
import me.rerere.rikkahub.service.InputAdmissionDecision
import me.rerere.rikkahub.ui.pages.chat.createVoiceAsr
import me.rerere.tts.controller.TtsPlaybackInterlock
import okhttp3.OkHttpClient
import kotlin.math.hypot
import kotlin.math.min
import kotlin.uuid.Uuid

internal enum class FloatingBallExecutionMode { NONE, VIRTUAL_SCREEN, MAIN_SCREEN }

internal data class FloatingBallTarget(
    val conversationId: Uuid,
    val mode: FloatingBallExecutionMode,
    val job: Job,
)

internal enum class FloatingBallPhase {
    IDLE,
    ARMED,
    DRAGGING,
    RECORDING,
    CANCEL_PENDING,
    TRANSCRIBING,
    CONFIRMING,
    SENT,
    QUEUED,
    DRAFTED,
    CANCELLED,
    PROMPT,
    ERROR,
}

internal data class FloatingBallInteractionState(
    val phase: FloatingBallPhase = FloatingBallPhase.IDLE,
    val mode: FloatingBallExecutionMode = FloatingBallExecutionMode.NONE,
    val conversationId: Uuid? = null,
    val transcript: String = "",
    val finalText: String = "",
    val remainingMillis: Long = 0L,
    val message: String? = null,
    val cancelPending: Boolean = false,
)

internal fun floatingBallConfirmationTimeout(text: String): Long =
    (2_000L + (text.length / 20) * 500L).coerceAtMost(4_000L)

internal fun floatingBallAdmissionMessage(decision: InputAdmissionDecision): FloatingBallPhase = when (decision) {
    is InputAdmissionDecision.Steer -> FloatingBallPhase.SENT
    is InputAdmissionDecision.Queue -> FloatingBallPhase.QUEUED
    is InputAdmissionDecision.Reject -> FloatingBallPhase.DRAFTED
}

internal fun floatingBallCompletedText(state: ASRState): String? =
    state.takeIf { it.errorMessage == null && it.voiceTurn.isComplete }
        ?.voiceTurn
        ?.finalText
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

internal fun floatingBallClearIsCurrent(
    capturedGeneration: Long,
    currentGeneration: Long,
    capturedPhase: FloatingBallPhase,
    currentPhase: FloatingBallPhase,
): Boolean = capturedGeneration == currentGeneration && capturedPhase == currentPhase

/** Pure gesture arbitration with a real slide-out cancel region. */
internal class FloatingBallGestureArbiter(
    private val touchSlop: Float = 12f,
    private val cancelRegionRadius: Float = 96f,
) {
    private var phase = FloatingBallPhase.IDLE
    private var target: FloatingBallTarget? = null
    private var downX = 0f
    private var downY = 0f

    internal sealed interface Effect {
        data object None : Effect
        data object Tap : Effect
        data object Drag : Effect
        data object Prompt : Effect
        data object CancelPending : Effect
        data object ResumeRecording : Effect
        data class Record(val target: FloatingBallTarget) : Effect
        data class Stop(val target: FloatingBallTarget) : Effect
        data class FinishRecording(val target: FloatingBallTarget) : Effect
        data object CancelRecording : Effect
        data object Cancel : Effect
    }

    fun press(target: FloatingBallTarget?, x: Float = 0f, y: Float = 0f): Boolean {
        if (phase in setOf(
                FloatingBallPhase.SENT,
                FloatingBallPhase.QUEUED,
                FloatingBallPhase.DRAFTED,
                FloatingBallPhase.CANCELLED,
                FloatingBallPhase.PROMPT,
                FloatingBallPhase.ERROR,
            )
        ) {
            phase = FloatingBallPhase.IDLE
            this.target = null
        }
        if (phase != FloatingBallPhase.IDLE) return false
        this.target = target
        downX = x
        downY = y
        phase = FloatingBallPhase.ARMED
        return true
    }

    fun move(x: Float, y: Float): Effect {
        val distance = hypot(x - downX, y - downY)
        if (phase == FloatingBallPhase.ARMED && distance > touchSlop) {
            phase = FloatingBallPhase.DRAGGING
            return Effect.Drag
        }
        if (phase == FloatingBallPhase.RECORDING && distance > cancelRegionRadius) {
            phase = FloatingBallPhase.CANCEL_PENDING
            return Effect.CancelPending
        }
        if (phase == FloatingBallPhase.CANCEL_PENDING && distance <= cancelRegionRadius) {
            phase = FloatingBallPhase.RECORDING
            return Effect.ResumeRecording
        }
        return Effect.None
    }

    fun dragStart(): Effect = when (phase) {
        FloatingBallPhase.ARMED -> {
            phase = FloatingBallPhase.DRAGGING
            Effect.Drag
        }

        FloatingBallPhase.RECORDING,
        FloatingBallPhase.CANCEL_PENDING -> Effect.None

        else -> Effect.None
    }

    fun longPress(currentMode: FloatingBallExecutionMode): Effect {
        if (phase != FloatingBallPhase.ARMED) return Effect.None
        val locked = target
        if (locked == null) {
            phase = FloatingBallPhase.PROMPT
            return Effect.Prompt
        }
        if (currentMode != locked.mode) {
            phase = FloatingBallPhase.CANCELLED
            return Effect.Cancel
        }
        return when (locked.mode) {
            FloatingBallExecutionMode.VIRTUAL_SCREEN -> {
                phase = FloatingBallPhase.RECORDING
                Effect.Record(locked)
            }

            FloatingBallExecutionMode.MAIN_SCREEN -> {
                phase = FloatingBallPhase.SENT
                Effect.Stop(locked)
            }

            FloatingBallExecutionMode.NONE -> {
                phase = FloatingBallPhase.PROMPT
                Effect.Prompt
            }
        }
    }

    fun release(): Effect = when (phase) {
        FloatingBallPhase.ARMED -> {
            phase = FloatingBallPhase.IDLE
            target = null
            Effect.Tap
        }

        FloatingBallPhase.DRAGGING -> {
            phase = FloatingBallPhase.IDLE
            target = null
            Effect.None
        }

        FloatingBallPhase.RECORDING -> {
            val locked = target
            if (locked == null) {
                phase = FloatingBallPhase.IDLE
                Effect.CancelRecording
            } else {
                phase = FloatingBallPhase.TRANSCRIBING
                Effect.FinishRecording(locked)
            }
        }

        FloatingBallPhase.CANCEL_PENDING -> {
            phase = FloatingBallPhase.CANCELLED
            target = null
            Effect.CancelRecording
        }

        FloatingBallPhase.CANCELLED,
        FloatingBallPhase.PROMPT,
        FloatingBallPhase.SENT,
        FloatingBallPhase.QUEUED,
        FloatingBallPhase.DRAFTED -> {
            phase = FloatingBallPhase.IDLE
            target = null
            Effect.None
        }

        else -> Effect.None
    }

    fun cancel(): Effect {
        val wasRecording = phase == FloatingBallPhase.RECORDING ||
            phase == FloatingBallPhase.CANCEL_PENDING || phase == FloatingBallPhase.TRANSCRIBING
        phase = FloatingBallPhase.CANCELLED
        target = null
        return if (wasRecording) Effect.CancelRecording else Effect.Cancel
    }

    fun modeChanged(currentMode: FloatingBallExecutionMode): Effect {
        val locked = target ?: return Effect.None
        if (phase == FloatingBallPhase.ARMED || phase == FloatingBallPhase.RECORDING ||
            phase == FloatingBallPhase.CANCEL_PENDING || phase == FloatingBallPhase.TRANSCRIBING ||
            phase == FloatingBallPhase.CONFIRMING) {
            if (currentMode != FloatingBallExecutionMode.NONE && currentMode != locked.mode) {
                val wasRecording = phase == FloatingBallPhase.RECORDING ||
                    phase == FloatingBallPhase.CANCEL_PENDING || phase == FloatingBallPhase.TRANSCRIBING
                phase = FloatingBallPhase.CANCELLED
                target = null
                return if (wasRecording) Effect.CancelRecording else Effect.Cancel
            }
        }
        return Effect.None
    }

    fun beginConfirming() {
        if (phase == FloatingBallPhase.TRANSCRIBING) phase = FloatingBallPhase.CONFIRMING
    }

    fun providerFailed() {
        if (phase == FloatingBallPhase.RECORDING) phase = FloatingBallPhase.TRANSCRIBING
    }

    fun confirmSent() {
        phase = FloatingBallPhase.SENT
        target = null
    }

    fun confirmQueued() {
        phase = FloatingBallPhase.QUEUED
        target = null
    }

    fun confirmDrafted() {
        phase = FloatingBallPhase.DRAFTED
        target = null
    }

    fun confirmCancelled() {
        phase = FloatingBallPhase.IDLE
        target = null
    }

    fun isConfirming(): Boolean = phase == FloatingBallPhase.CONFIRMING
    fun phase(): FloatingBallPhase = phase
}

internal class FloatingBallInterruptionController(
    private val scope: CoroutineScope,
    private val currentTarget: () -> FloatingBallTarget?,
    private val currentMode: () -> FloatingBallExecutionMode,
    private val acquireRecording: suspend (onDestroyed: () -> Unit) -> AutoCloseable?,
    private val isScreenInteractive: () -> Boolean,
    private val hasPermission: () -> Boolean,
    private val createAsr: () -> ASRController?,
    private val stopGeneration: suspend (Uuid) -> Unit,
    private val enqueue: (FloatingBallTarget, List<UIMessagePart>) -> InputAdmissionDecision?,
    private val saveDraft: suspend (Uuid, String) -> Boolean,
    private val strings: (Int) -> String,
    private val show: (Int) -> Unit,
    private val overlayGranted: () -> Boolean,
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
    private val reportError: (String, Throwable) -> Unit = { message, error ->
        RedactedLog.e("FloatingBallRecording", message, error)
    },
) {
    constructor(
        context: Context,
        scope: CoroutineScope,
        settingsStore: SettingsStore,
        httpClient: OkHttpClient,
        lazyChatService: Lazy<ChatService>,
        overlayGranted: () -> Boolean,
        currentTarget: () -> FloatingBallTarget?,
        currentMode: () -> FloatingBallExecutionMode,
    ) : this(
        scope = scope,
        currentTarget = currentTarget,
        currentMode = currentMode,
        overlayGranted = overlayGranted,
        acquireRecording = { FloatingBallRecordingForegroundService.acquire(context, it) },
        isScreenInteractive = {
            val keyguard = context.getSystemService(KeyguardManager::class.java)
            val power = context.getSystemService(PowerManager::class.java)
            keyguard?.isKeyguardLocked != true && power?.isInteractive != false
        },
        hasPermission = {
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        },
        createAsr = {
            settingsStore.settingsFlow.value.getSelectedASRProvider()?.let { provider ->
                createVoiceAsr(
                    context,
                    httpClient,
                    provider,
                    assistantSession = true,
                    requestAudioFocus = false,
                    audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION,
                )
            }
        },
        // Floating windows are installed at startup, before a chat is needed.
        stopGeneration = { id -> lazyChatService.value.stopGeneration(id) },
        enqueue = { target, content ->
            lazyChatService.value.enqueueFloatingMessage(target.conversationId, content, target.job)
        },
        saveDraft = { id, text -> lazyChatService.value.saveFloatingDraft(id, text) },
        strings = context::getString,
        show = { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() },
    )

    private val arbiter = FloatingBallGestureArbiter()
    private val mutableState = MutableStateFlow(FloatingBallInteractionState())
    val state: StateFlow<FloatingBallInteractionState> = mutableState.asStateFlow()

    private class Recording(val lease: AutoCloseable) {
        var asr: ASRController? = null
        var playbackGate: AutoCloseable? = null
        var monitor: Job? = null
        var stopRequested = false
    }

    @Volatile
    private var recording: Recording? = null
    private var recordingJob: Job? = null
    private var confirmationJob: Job? = null
    private var clearJob: Job? = null
    private var generation = 0L
    private var draftReason: Int? = null

    // Once the owner is gone, a later window or generation must not re-enable auto-send.
    private fun checkOwner(target: FloatingBallTarget) {
        if (draftReason == null && (!target.job.isActive || currentTarget() != target)) {
            draftReason = R.string.floating_ball_task_ended_draft
        }
    }

    private fun draftReasonFor(target: FloatingBallTarget): Int? {
        checkOwner(target)
        if (!overlayGranted()) return R.string.floating_ball_rejected
        return draftReason
    }

    fun onPointerDown(x: Float = 0f, y: Float = 0f) {
        val target = currentTarget()
        if (!arbiter.press(target, x, y)) return
        draftReason = null
        clearJob?.cancel()
        generation++
        mutableState.value = FloatingBallInteractionState(
            phase = FloatingBallPhase.ARMED,
            mode = target?.mode ?: FloatingBallExecutionMode.NONE,
            conversationId = target?.conversationId,
        )
    }

    fun onPointerMove(x: Float, y: Float) = apply(arbiter.move(x, y))

    fun onPointerUp(): Boolean {
        if (isHolding() && (!isScreenInteractive() || !overlayGranted())) {
            onPointerCancel()
            return false
        }
        val dragging = arbiter.phase() == FloatingBallPhase.DRAGGING
        val effect = arbiter.release()
        apply(effect)
        if (dragging || effect == FloatingBallGestureArbiter.Effect.Tap) resetState()
        return effect == FloatingBallGestureArbiter.Effect.Tap
    }

    fun onPointerCancel() {
        when (arbiter.phase()) {
            FloatingBallPhase.IDLE -> return
            FloatingBallPhase.ARMED,
            FloatingBallPhase.DRAGGING -> {
                arbiter.release()
                resetState()
                return
            }
            else -> Unit
        }
        apply(arbiter.cancel())
    }

    fun onDragStart() = apply(arbiter.dragStart())

    fun onLongPress() {
        if (arbiter.phase() != FloatingBallPhase.ARMED) return
        if (!isScreenInteractive()) {
            mutableState.value = mutableState.value.copy(
                phase = FloatingBallPhase.ERROR,
                message = strings(R.string.floating_ball_screen_locked),
            )
            arbiter.confirmCancelled()
            show(R.string.floating_ball_screen_locked)
            scheduleClear()
            return
        }
        apply(arbiter.longPress(currentMode()))
    }

    fun onModeChanged(mode: FloatingBallExecutionMode) = apply(arbiter.modeChanged(mode))

    fun onOverlayPermissionLost() {
        draftReason = R.string.floating_ball_rejected
        when (arbiter.phase()) {
            FloatingBallPhase.ARMED, FloatingBallPhase.RECORDING, FloatingBallPhase.CANCEL_PENDING -> onPointerCancel()
            FloatingBallPhase.TRANSCRIBING -> {
                // Keep an already completed final. Never accept callbacks arriving after revocation.
                val active = recording ?: return
                if (active.asr?.state?.value?.let(::floatingBallCompletedText) == null) onPointerCancel()
            }
            else -> Unit
        }
    }

    fun cancelConfirmation() {
        if (!arbiter.isConfirming()) return
        confirmationJob?.cancel()
        arbiter.confirmCancelled()
        resetState()
        show(R.string.floating_ball_cancelled)
    }

    fun rerecord() {
        if (!arbiter.isConfirming()) return
        confirmationJob?.cancel()
        arbiter.confirmCancelled()
        resetState()
        show(R.string.floating_ball_rerecord)
    }

    fun cleanup() {
        generation++
        confirmationJob?.cancel()
        cancelRecorder()
        arbiter.confirmCancelled()
        resetState()
    }

    private fun apply(effect: FloatingBallGestureArbiter.Effect) {
        when (effect) {
            FloatingBallGestureArbiter.Effect.None,
            FloatingBallGestureArbiter.Effect.Tap -> Unit
            FloatingBallGestureArbiter.Effect.Drag -> {
                mutableState.value = FloatingBallInteractionState(phase = FloatingBallPhase.DRAGGING)
            }
            FloatingBallGestureArbiter.Effect.CancelPending -> {
                mutableState.value = mutableState.value.copy(
                    phase = FloatingBallPhase.CANCEL_PENDING,
                    cancelPending = true,
                    message = strings(R.string.floating_ball_release_to_cancel),
                )
            }
            FloatingBallGestureArbiter.Effect.ResumeRecording -> {
                mutableState.value = mutableState.value.copy(
                    phase = FloatingBallPhase.RECORDING,
                    cancelPending = false,
                    message = strings(R.string.floating_ball_recording),
                )
            }
            FloatingBallGestureArbiter.Effect.Prompt -> {
                mutableState.value = mutableState.value.copy(phase = FloatingBallPhase.PROMPT)
                show(R.string.floating_ball_no_task)
                scheduleClear()
            }
            is FloatingBallGestureArbiter.Effect.Record -> startRecording(effect.target)
            is FloatingBallGestureArbiter.Effect.Stop -> {
                scope.launch {
                    if (currentTarget() == effect.target && effect.target.job.isActive) {
                        stopGeneration(effect.target.conversationId)
                    }
                }
                mutableState.value = mutableState.value.copy(
                    phase = FloatingBallPhase.SENT,
                    message = strings(R.string.floating_ball_stopped),
                )
                show(R.string.floating_ball_stopped)
                scheduleClear()
            }
            is FloatingBallGestureArbiter.Effect.FinishRecording -> {
                checkOwner(effect.target)
                finishRecording()
            }
            FloatingBallGestureArbiter.Effect.CancelRecording -> {
                cancelRecorder()
                confirmationJob?.cancel()
                mutableState.value = mutableState.value.copy(
                    phase = FloatingBallPhase.CANCELLED,
                    cancelPending = false,
                    message = strings(R.string.floating_ball_cancelled),
                )
                show(R.string.floating_ball_cancelled)
                scheduleClear()
            }
            FloatingBallGestureArbiter.Effect.Cancel -> {
                cancelRecorder()
                confirmationJob?.cancel()
                mutableState.value = FloatingBallInteractionState(
                    phase = FloatingBallPhase.CANCELLED,
                    message = strings(R.string.floating_ball_mode_changed),
                )
                show(R.string.floating_ball_mode_changed)
                scheduleClear()
            }
        }
    }

    private fun startRecording(target: FloatingBallTarget) {
        clearJob?.cancel()
        if (recordingJob?.isActive == true) return
        val capturedGeneration = generation
        recordingJob = scope.launch {
            if (!overlayGranted() || currentTarget() != target || !target.job.isActive) {
                onPointerCancel()
                return@launch
            }
            if (!hasPermission()) {
                failRecording(R.string.floating_ball_mic_permission)
                return@launch
            }

            // The service acknowledgement is the admission gate. Never construct AudioRecord
            // before Android confirms the microphone foreground type was accepted.
            val lease = acquireRecording {
                if (generation == capturedGeneration) {
                    cleanup()
                    show(R.string.floating_ball_recording_service_failed)
                }
            }
            if (lease == null) {
                if (capturedGeneration == generation) failRecording(R.string.floating_ball_recording_service_failed)
                return@launch
            }
            if (capturedGeneration != generation || !isHolding()) {
                lease.close()
                return@launch
            }

            val active = Recording(lease)
            recording = active
            val result = try {
                if (!overlayGranted() || currentTarget() != target || !target.job.isActive) {
                    onPointerCancel()
                    return@launch
                }
                // Lock and permission state can change while Android is promoting the service.
                if (!isScreenInteractive()) {
                    failRecording(R.string.floating_ball_screen_locked)
                    return@launch
                }
                if (!hasPermission()) {
                    failRecording(R.string.floating_ball_mic_permission)
                    return@launch
                }
                val asr = createAsr() ?: run {
                    failRecording(R.string.floating_ball_asr_setup)
                    return@launch
                }
                active.asr = asr
                if (arbiter.phase() == FloatingBallPhase.RECORDING) {
                    mutableState.value = mutableState.value.copy(
                        phase = FloatingBallPhase.RECORDING,
                        message = strings(R.string.floating_ball_recording),
                    )
                }
                // Stop this app's speech without taking focus or changing the foreground app's route.
                val gate = TtsPlaybackInterlock.beginCapture()
                if (recording !== active) {
                    gate.close()
                    return@launch
                }
                active.playbackGate = gate
                asr.start { text ->
                    // Provider callbacks can arrive off the main thread, including after a retry.
                    mutableState.update { latest ->
                        val capturing = latest.phase == FloatingBallPhase.RECORDING ||
                            latest.phase == FloatingBallPhase.CANCEL_PENDING
                        if (recording === active && capturing) latest.copy(transcript = text) else latest
                    }
                }

                // Losing overlay access need not trigger a render, especially while awaiting a final.
                active.monitor = launch {
                    while (recording === active) {
                        delay(100)
                        if (!overlayGranted()) {
                            onOverlayPermissionLost()
                            break
                        }
                        checkOwner(target)
                    }
                }

                // Providers can fail asynchronously while the finger is still down.
                val last = combine(asr.state, state) { provider, interaction ->
                    provider.takeIf { it.errorMessage != null || interaction.phase == FloatingBallPhase.TRANSCRIBING }
                }.filterNotNull().first()
                if (arbiter.phase() == FloatingBallPhase.CANCEL_PENDING) {
                    apply(arbiter.cancel())
                    return@launch
                }
                if (last.errorMessage != null) {
                    arbiter.providerFailed()
                    showTranscribing()
                    last
                } else {
                    active.stopRequested = true
                    asr.stop()
                    withTimeoutOrNull(15_000L) {
                        asr.state.first { it.voiceTurn.isComplete || it.errorMessage != null }
                    } ?: ASRState(transcript = asr.state.value.transcript)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                reportError("Unable to record or finalize speech", error)
                if (arbiter.phase() != FloatingBallPhase.TRANSCRIBING) {
                    failRecording(R.string.floating_ball_asr_failed)
                    return@launch
                }
                ASRState(transcript = mutableState.value.transcript, errorMessage = "ASR stopped unexpectedly")
            } finally {
                // Also runs when AppScope is cancelled or ASR construction/start/stop fails.
                disposeRecording(active)
            }
            if (capturedGeneration != generation || arbiter.phase() != FloatingBallPhase.TRANSCRIBING) return@launch
            val finalText = floatingBallCompletedText(result)
            if (finalText == null) {
                val partialText = result.transcript.trim().ifEmpty { mutableState.value.transcript.trim() }
                if (partialText.isNotBlank()) {
                    mutableState.value = mutableState.value.copy(transcript = partialText)
                    val saved = persistDraft(target.conversationId, partialText)
                    if (!saved) {
                        failRecording(
                            R.string.floating_ball_draft_save_failed,
                            retainText = partialText,
                            clear = false,
                        )
                        return@launch
                    }
                }
                failRecording(
                    if (result.errorMessage != null) {
                        R.string.floating_ball_asr_failed
                    } else {
                        R.string.floating_ball_asr_timeout
                    },
                )
                return@launch
            }
            draftReasonFor(target)?.let {
                saveDraftAndShow(target, finalText, it)
                return@launch
            }
            arbiter.beginConfirming()
            val timeout = floatingBallConfirmationTimeout(finalText)
            mutableState.value = mutableState.value.copy(
                phase = FloatingBallPhase.CONFIRMING,
                finalText = finalText,
                remainingMillis = timeout,
                message = strings(R.string.floating_ball_confirmation),
            )
            confirmationJob?.cancel()
            confirmationJob = launchConfirmation(target, finalText, timeout, capturedGeneration)
        }
    }

    private fun isHolding() = arbiter.phase() == FloatingBallPhase.RECORDING ||
        arbiter.phase() == FloatingBallPhase.CANCEL_PENDING

    private fun finishRecording() {
        if (recording == null) {
            cancelRecorder()
            arbiter.confirmCancelled()
            resetState()
            return
        }
        showTranscribing()
    }

    private fun showTranscribing() {
        mutableState.value = mutableState.value.copy(
            phase = FloatingBallPhase.TRANSCRIBING,
            message = strings(R.string.floating_ball_transcribing),
            cancelPending = false,
        )
    }

    private fun launchConfirmation(target: FloatingBallTarget, text: String, timeout: Long, capturedGeneration: Long) =
        scope.launch {
            val started = elapsedRealtime()
            while (arbiter.isConfirming() && capturedGeneration == generation) {
                val remaining = timeout - (elapsedRealtime() - started)
                if (remaining <= 0L) break
                draftReasonFor(target)?.let {
                    saveDraftAndShow(target, text, it)
                    return@launch
                }
                mutableState.value = mutableState.value.copy(remainingMillis = remaining)
                delay(min(100L, remaining))
            }
            if (!arbiter.isConfirming() || capturedGeneration != generation) return@launch
            if (!isScreenInteractive()) {
                cancelConfirmation()
                return@launch
            }
            val mode = currentMode()
            draftReasonFor(target)?.let {
                saveDraftAndShow(target, text, it)
                return@launch
            }
            when (mode) {
                FloatingBallExecutionMode.MAIN_SCREEN -> {
                    arbiter.confirmCancelled()
                    mutableState.value = FloatingBallInteractionState(
                        phase = FloatingBallPhase.CANCELLED,
                        message = strings(R.string.floating_ball_mode_changed),
                    )
                    show(R.string.floating_ball_mode_changed)
                    scheduleClear()
                }
                FloatingBallExecutionMode.NONE -> saveDraftAndShow(
                    target,
                    text,
                    R.string.floating_ball_task_ended_draft
                )
                FloatingBallExecutionMode.VIRTUAL_SCREEN -> {
                    val decision = try {
                        enqueue(target, listOf(UIMessagePart.Text(text)))
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        reportError("Unable to submit speech interruption", error)
                        saveDraftAndShow(target, text, R.string.floating_ball_send_failed)
                        return@launch
                    }
                    when (decision) {
                        null -> saveDraftAndShow(target, text, R.string.floating_ball_task_ended_draft)
                        is InputAdmissionDecision.Steer -> {
                            arbiter.confirmSent()
                            mutableState.value = FloatingBallInteractionState(
                                phase = FloatingBallPhase.SENT,
                                mode = target.mode,
                                conversationId = target.conversationId,
                                finalText = text,
                                message = strings(R.string.floating_ball_sent),
                            )
                            show(R.string.floating_ball_sent)
                            scheduleClear()
                        }
                        is InputAdmissionDecision.Queue -> {
                            arbiter.confirmQueued()
                            mutableState.value = FloatingBallInteractionState(
                                phase = FloatingBallPhase.QUEUED,
                                mode = target.mode,
                                conversationId = target.conversationId,
                                finalText = text,
                                message = strings(R.string.floating_ball_queued),
                            )
                            show(R.string.floating_ball_queued)
                            scheduleClear()
                        }
                        is InputAdmissionDecision.Reject -> saveDraftAndShow(
                            target,
                            text,
                            R.string.floating_ball_rejected,
                        )
                    }
                }
            }
        }

    private suspend fun saveDraftAndShow(target: FloatingBallTarget, text: String, messageRes: Int) {
        val saved = persistDraft(target.conversationId, text)
        if (!saved) {
            arbiter.confirmCancelled()
            mutableState.value = FloatingBallInteractionState(
                phase = FloatingBallPhase.ERROR,
                mode = target.mode,
                conversationId = target.conversationId,
                finalText = text,
                message = strings(R.string.floating_ball_draft_save_failed),
            )
            show(R.string.floating_ball_draft_save_failed)
            return
        }
        arbiter.confirmDrafted()
        mutableState.value = FloatingBallInteractionState(
            phase = FloatingBallPhase.DRAFTED,
            mode = target.mode,
            conversationId = target.conversationId,
            finalText = text,
            message = strings(messageRes),
        )
        show(messageRes)
        scheduleClear()
    }

    private fun failRecording(messageRes: Int, retainText: String? = null, clear: Boolean = true) {
        arbiter.confirmCancelled()
        mutableState.value = mutableState.value.copy(
            phase = FloatingBallPhase.ERROR,
            finalText = retainText ?: mutableState.value.finalText,
            transcript = retainText ?: mutableState.value.transcript,
            message = strings(messageRes),
            cancelPending = false,
        )
        show(messageRes)
        if (clear) scheduleClear()
    }

    private suspend fun persistDraft(conversationId: Uuid, text: String): Boolean = try {
        saveDraft(conversationId, text)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        reportError("Unable to save speech draft", error)
        false
    }

    private fun cancelRecorder() {
        recordingJob?.cancel()
        recordingJob = null
        recording?.let(::disposeRecording)
    }

    private fun disposeRecording(active: Recording) {
        if (recording !== active) return
        recording = null
        active.monitor?.cancel()
        try {
            active.asr?.let { asr ->
                // During finalization stop() has already flushed the provider's last audio frame.
                if (!active.stopRequested) {
                    runCatching { asr.stop() }.onFailure { reportError("Unable to stop recording", it) }
                }
                runCatching { asr.dispose() }.onFailure { reportError("Unable to dispose recorder", it) }
            }
        } finally {
            try {
                active.lease.close()
            } finally {
                active.playbackGate?.close()
            }
        }
    }

    private fun scheduleClear() {
        clearJob?.cancel()
        val capturedGeneration = generation
        // Releasing a long press resets the gesture before its feedback has finished displaying.
        val capturedPhase = mutableState.value.phase
        clearJob = scope.launch {
            delay(700L)
            if (floatingBallClearIsCurrent(capturedGeneration, generation, capturedPhase, mutableState.value.phase)) {
                arbiter.confirmCancelled()
                mutableState.value = FloatingBallInteractionState()
            }
        }
    }

    private fun resetState() {
        clearJob?.cancel()
        mutableState.value = FloatingBallInteractionState()
    }
}
