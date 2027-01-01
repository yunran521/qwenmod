package me.rerere.rikkahub.data.event

import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.ui.UIMessage
import kotlin.uuid.Uuid

sealed class AppEvent {
    data class Speak(val text: String) : AppEvent()
    data object OpenUsageAccessSettings : AppEvent()

    /** 生成刚开始，用于立刻发布初始 Live Update，不必等第一段流式输出。 */
    data class ChatGenerationStarted(
        val conversationId: Uuid,
    ) : AppEvent()

    /** 聊天生成过程中的流式更新，由 ChatNotificationManager 消费用于 Live Update 通知。 */
    data class ChatGenerationUpdate(
        val conversationId: Uuid,
        val lastMessage: UIMessage,
        val senderName: String,
    ) : AppEvent()

    /**
     * 聊天生成结束（完成、失败或取消）。
     * [contentPreview] 为 null 时仅取消 Live Update 通知，不发送完成通知。
     * 审批和异常退出也可能带有预览，只有 [finishReason] 明确为 Completed 时允许静默。
     */
    data class ChatGenerationEnded(
        val conversationId: Uuid,
        val senderName: String,
        val contentPreview: String?,
        val finishReason: AgentFinishReason? = null,
    ) : AppEvent()
}
