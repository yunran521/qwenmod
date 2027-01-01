package me.rerere.rikkahub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.ai.ui.isVisibleIn
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.isAwaitingToolApproval

/** 会话此刻真实的输入接纳状态；UI 与运行时共用同一套判定。 */
enum class InputPhase {
    Idle,
    Streaming,
    ToolExecuting,
    AwaitingApproval,
    Compressing,
    TerminalCommitting,
    Paused,
}

/** 插话在哪个边界被消费，也用于 UI 说明等待时长。 */
enum class SteerTiming {
    NEXT_STEP,
    AFTER_CURRENT_TOOL,
    CANCEL_PENDING_TOOL,
}

/** 消息为什么只能排队；用于面板显式展示，避免“静默降级”。 */
enum class QueueHint {
    NONE,
    ATTACHMENT_NOT_STEERABLE,
    ANSWER_FALSE,
    COMPRESSING,
    TERMINAL_COMMITTING,
    PAUSED,
    STEER_FALLBACK,
    VOICE_TURN_REQUIRED,
}

enum class AdmissionRejectReason {
    EMPTY,
    QUOTE_UNAVAILABLE,
}

sealed interface InputAdmissionDecision {
    data class Steer(
        val text: String,
        val timing: SteerTiming,
        val quote: MessageQuote? = null
    ) : InputAdmissionDecision
    data class Queue(val hint: QueueHint = QueueHint.NONE) : InputAdmissionDecision
    data class Reject(val reason: AdmissionRejectReason) : InputAdmissionDecision
}

enum class QueueActionKind {
    SEND_NOW,
    STEER,
}

enum class QueueActionBlock {
    EDITING,
    ATTACHMENTS,
    ANSWER_FALSE,
    COMPRESSING,
    TERMINAL_COMMITTING,
    VOICE_TURN_REQUIRED,
}

data class QueueActionAvailability(
    val kind: QueueActionKind,
    val enabled: Boolean = true,
    val block: QueueActionBlock? = null,
)

internal fun Conversation.isToolExecuting(): Boolean =
    currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT }
        ?.parts
        ?.any { it is UIMessagePart.Tool && it.startedAt != null && it.finishedAt == null } == true

internal fun ConversationSession.inputPhase(): InputPhase {
    val conversation = state.value
    return resolveInputPhase(
        awaitingApproval = conversation.isAwaitingToolApproval,
        jobPresent = getJob() != null,
        activity = activity.value,
        steerGateOpen = steerGateOpen.value,
        submitting = submittingMessage != null,
        paused = inbox.state.value.paused,
        toolExecuting = conversation.isToolExecuting(),
    )
}

/** 把运行时状态压成唯一的接纳相位，判定顺序就是优先级：暂停 > 审批 > 压缩 > 生成 > 收尾 > 空闲。 */
internal fun resolveInputPhase(
    awaitingApproval: Boolean,
    jobPresent: Boolean,
    activity: SessionActivity?,
    steerGateOpen: Boolean,
    submitting: Boolean,
    paused: Boolean,
    toolExecuting: Boolean,
): InputPhase = when {
    paused -> InputPhase.Paused
    awaitingApproval -> InputPhase.AwaitingApproval
    jobPresent && activity == SessionActivity.Compressing -> InputPhase.Compressing
    jobPresent && activity == SessionActivity.Generating && steerGateOpen ->
        if (toolExecuting) InputPhase.ToolExecuting else InputPhase.Streaming
    jobPresent || submitting -> InputPhase.TerminalCommitting
    else -> InputPhase.Idle
}

internal fun List<UIMessagePart>.steerablePlainTextOrNull(): String? {
    if (isEmpty()) return null
    val texts = ArrayList<String>(size)
    for (part in this) {
        if (part !is UIMessagePart.Text) return null
        texts += part.text
    }
    return texts.joinToString("\n").trim().takeIf { it.isNotEmpty() }
}

/** A quote can fall out of context when the user message itself advances the window. */
internal fun Conversation.admitChatInput(
    content: List<UIMessagePart>,
    answer: Boolean,
    phase: InputPhase,
    quote: MessageQuote?,
    limit: Int,
): InputAdmissionDecision {
    val decision = decideInputAdmission(content, answer, phase, quote)
    if (quote == null || !answer || decision is InputAdmissionDecision.Reject) return decision
    if (decision is InputAdmissionDecision.Steer) {
        return decision.copy(quote = quote.takeIf { !it.isEmpty && it.isVisibleIn(currentMessages, limit) })
    }
    if (content.isEmptyInputMessage() && !quote.isVisibleIn(currentMessages + UIMessage.user(""), limit)) {
        return InputAdmissionDecision.Reject(AdmissionRejectReason.QUOTE_UNAVAILABLE)
    }
    return decision
}

/**
 * 所有文本/悬浮窗/长按入口的统一准入函数。
 * 纯文本且任务可接纳时直接插话；附件、仅记录、压缩中、收尾中、暂停都明确排队并带上原因。
 */
internal fun decideInputAdmission(
    content: List<UIMessagePart>,
    answer: Boolean,
    phase: InputPhase,
    quote: MessageQuote? = null,
): InputAdmissionDecision {
    if (content.isEmptyInputMessage() && quote?.isEmpty != false) {
        return InputAdmissionDecision.Reject(AdmissionRejectReason.EMPTY)
    }
    val text = content.steerablePlainTextOrNull()
    if (!answer) return InputAdmissionDecision.Queue(QueueHint.ANSWER_FALSE)
    if (text == null) {
        val hint = when (phase) {
            InputPhase.Streaming,
            InputPhase.ToolExecuting,
            InputPhase.AwaitingApproval -> QueueHint.ATTACHMENT_NOT_STEERABLE

            InputPhase.Compressing -> QueueHint.COMPRESSING
            InputPhase.TerminalCommitting -> QueueHint.TERMINAL_COMMITTING
            InputPhase.Paused -> QueueHint.PAUSED
            InputPhase.Idle -> QueueHint.NONE
        }
        return InputAdmissionDecision.Queue(hint)
    }
    return when (phase) {
        InputPhase.Idle -> InputAdmissionDecision.Queue(QueueHint.NONE)
        InputPhase.Streaming -> InputAdmissionDecision.Steer(text, SteerTiming.NEXT_STEP)
        InputPhase.ToolExecuting -> InputAdmissionDecision.Steer(text, SteerTiming.AFTER_CURRENT_TOOL)
        InputPhase.AwaitingApproval -> InputAdmissionDecision.Steer(text, SteerTiming.CANCEL_PENDING_TOOL)
        InputPhase.Compressing -> InputAdmissionDecision.Queue(QueueHint.COMPRESSING)
        InputPhase.TerminalCommitting -> InputAdmissionDecision.Queue(QueueHint.TERMINAL_COMMITTING)
        InputPhase.Paused -> InputAdmissionDecision.Queue(QueueHint.PAUSED)
    }
}

/** 排队消息的「立即发送 / 改为插话」按钮可用性；实际执行时服务端仍会按同一套相位重新判定。 */
internal fun queuedMessageAction(message: QueuedMessage, phase: InputPhase): QueueActionAvailability {
    if (message.isEditing) return QueueActionAvailability(QueueActionKind.SEND_NOW, enabled = false, block = QueueActionBlock.EDITING)
    val steerablePhase = phase == InputPhase.Streaming ||
        phase == InputPhase.ToolExecuting ||
        phase == InputPhase.AwaitingApproval
    if (!steerablePhase) {
        return when (phase) {
            InputPhase.Compressing ->
                QueueActionAvailability(QueueActionKind.SEND_NOW, enabled = false, block = QueueActionBlock.COMPRESSING)

            InputPhase.TerminalCommitting ->
                QueueActionAvailability(QueueActionKind.SEND_NOW, enabled = false, block = QueueActionBlock.TERMINAL_COMMITTING)

            else -> QueueActionAvailability(QueueActionKind.SEND_NOW, enabled = true)
        }
    }
    val block = when {
        message.assistantOwned || message.reply != null -> QueueActionBlock.VOICE_TURN_REQUIRED
        !message.answer -> QueueActionBlock.ANSWER_FALSE
        message.parts.steerablePlainTextOrNull() == null -> QueueActionBlock.ATTACHMENTS
        else -> null
    }
    return QueueActionAvailability(QueueActionKind.STEER, enabled = block == null, block = block)
}