package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.InboxState
import me.rerere.rikkahub.ui.hooks.ChatInputState

internal enum class ContinuationDraftDecision {
    FILL,
    CONFIRM_APPEND,
    ALREADY_PRESENT,
}

internal fun continuationDraftDecision(
    text: String,
    hasOtherParts: Boolean,
    prompt: String,
): ContinuationDraftDecision = when {
    text.isBlank() && !hasOtherParts -> ContinuationDraftDecision.FILL
    text.contains(prompt) -> ContinuationDraftDecision.ALREADY_PRESENT
    else -> ContinuationDraftDecision.CONFIRM_APPEND
}

internal fun ChatInputState.requestContinuation(
    prompt: String,
    hasModel: Boolean,
    inbox: InboxState,
    onSend: () -> Unit,
    onMissingModel: () -> Unit,
    onDuplicate: () -> Unit,
    onConfirmAppend: () -> Unit,
) {
    if (isEditing()) return
    val decision = continuationDraftDecision(
        text = textContent.text.toString(),
        hasOtherParts = messageContent.isNotEmpty() || quote != null,
        prompt = prompt,
    )
    when (decision) {
        ContinuationDraftDecision.ALREADY_PRESENT -> onDuplicate()
        ContinuationDraftDecision.CONFIRM_APPEND -> onConfirmAppend()
        ContinuationDraftDecision.FILL -> {
            // A paused or busy inbox can still contain the previous tap after the input was cleared.
            val text = UIMessagePart.Text(prompt)
            val queued = inbox.messages.any { it.answer && it.quote == null && it.parts.singleOrNull() == text }
            if (queued || inbox.steers.any { it.quote == null && it.text == prompt }) return
            appendText(prompt)
            if (!hasModel) {
                onMissingModel()
            } else if (!isImporting()) {
                onSend()
            }
        }
    }
}

internal fun ChatInputState.appendContinuationIfNeeded(prompt: String) {
    if (!isEditing() && !textContent.text.contains(prompt)) appendText(prompt)
}
