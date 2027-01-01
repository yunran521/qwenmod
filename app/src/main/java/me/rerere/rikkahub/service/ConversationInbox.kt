package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.localFileUrls
import kotlin.uuid.Uuid

/** 收件箱里等待发给模型的一项 */
sealed interface InboxItem {
    val id: Uuid
}

/** 用户输入：等当前这一轮结束后各自开一轮 */
data class QueuedMessage(
    override val id: Uuid = Uuid.random(),
    val parts: List<UIMessagePart>,
    val quote: MessageQuote? = null,
    val answer: Boolean = true,
    val isEditing: Boolean = false,
    // 等结果的一方，只在内存里；撤回或移交给对话时得到 null
    val reply: CompletableDeferred<String?>? = null,
    // 助手窗口发出的回合，跨审批都归它，离开时移交给对话
    val assistantOwned: Boolean = false,
    /** MOD r18: 排队原因，面板显式展示；不会再静默降级成普通队列。 */
    val queueHint: QueueHint = QueueHint.NONE,
    val handedOffFromVoice: Boolean = false,
) : InboxItem

internal fun QueuedMessage.forFullChat() = copy(
    assistantOwned = false,
    reply = null,
    handedOffFromVoice = true,
    queueHint = if (queueHint == QueueHint.VOICE_TURN_REQUIRED) QueueHint.NONE else queueHint,
)

/**
 * 运行时事件，例如后台命令结束：正在生成时在下一步请求模型前插进这一轮，空闲时单独开一轮。
 * [key] 标识事件来源，来源可以据此撤回已经不需要发送的通知。
 */
data class QueuedNotice(
    override val id: Uuid = Uuid.random(),
    val key: String,
    val notice: UIMessagePart.Notice,
    /**
     * MOD r12: 定时提醒专用。收件箱处于暂停（上次生成出错或被停止）时，
     * 带这个标记的通知仍然要单独开一轮，不能静默卡在队列里。
     */
    val wakeWhenPaused: Boolean = false,
) : InboxItem

data class InboxState(
    val items: List<InboxItem> = emptyList(),
    val paused: Boolean = false,
    /** MOD r14: 正在执行的任务收到的插话，下一步工具/模型边界生效，不属于下一轮的排队消息 */
    val steers: List<QueuedSteer> = emptyList(),
) {
    val messages: List<QueuedMessage> get() = items.filterIsInstance<QueuedMessage>()
    val notices: List<QueuedNotice> get() = items.filterIsInstance<QueuedNotice>()
}

/** MOD r14: 运行中插话。会在当前任务下一步之前作为高优先级 Notice 注入，而不是等这一轮结束 */
data class QueuedSteer(
    override val id: Uuid = Uuid.random(),
    val text: String,
    val createdAt: Long = System.currentTimeMillis(),
    val timing: SteerTiming = SteerTiming.NEXT_STEP,
    val quote: MessageQuote? = null,
) : InboxItem

/** 收件箱决定的下一轮 */
sealed interface InboxTurn {
    /** 发送这条用户输入；要回复时等待中的通知存成它之前的节点 */
    data class Message(val message: QueuedMessage) : InboxTurn

    /** 只有通知在等，单独开一轮；通知在开始时用 [ConversationInbox.takeNotices] 取 */
    data object Notices : InboxTurn
}

internal fun unreferencedQueuedAttachmentUrls(
    previous: QueuedMessage,
    conversations: List<Conversation>,
    pendingMessages: List<QueuedMessage>,
): Set<String> {
    val retainedParts = conversations.flatMap { conversation ->
        conversation.messageNodes.flatMap { node -> node.messages.flatMap { it.parts } }
    } + pendingMessages.flatMap { it.parts }
    return previous.parts.localFileUrls() - retainedParts.localFileUrls()
}

/** Pending input is kept outside conversation history until dispatched. */
class MessageQueuePausedException : IllegalStateException()

/**
 * 会话收件箱：等待发给模型的用户输入和运行时事件，进入会话历史之前都放在这里。
 *
 * 暂停只挡住开始新的一轮；正在进行的一轮仍然会在步骤之间取走通知。
 */
class ConversationInbox {
    private val mutableState = MutableStateFlow(InboxState())
    val state = mutableState.asStateFlow()

    /**
     * MOD r18: 基于 StateFlow 状态等待插话，替代会丢失的 SharedFlow.tryEmit。
     * 订阅前已经入队的插话会立即被看到；只有 [takeSteers] 真正取走才算消费。
     */
    suspend fun awaitSteer() {
        state.first { it.steers.isNotEmpty() }
    }

    /** 放入一条运行中插话，StateFlow 状态变化会唤醒正在等待的模型请求，不会丢信号 */
    @Synchronized
    fun enqueueSteer(text: String, timing: SteerTiming = SteerTiming.NEXT_STEP, quote: MessageQuote? = null): Uuid? {
        val clean = text.trim()
        if (clean.isEmpty()) return null
        val steer = QueuedSteer(text = clean, timing = timing, quote = quote)
        mutableState.value = state.value.copy(steers = state.value.steers + steer)
        return steer.id
    }

    @Synchronized
    fun hasSteers(): Boolean = state.value.steers.isNotEmpty()

    /** 取走所有插话并转成 Notice；标题和前缀让模型明确这是用户最新、最高优先级的指示 */
    @Synchronized
    fun takeSteers(): List<UIMessagePart.Notice> {
        val steers = state.value.steers
        if (steers.isEmpty()) return emptyList()
        mutableState.value = state.value.copy(steers = emptyList())
        return steers.map { steer ->
            val instruction = when (steer.timing) {
                SteerTiming.CANCEL_PENDING_TOOL ->
                    "用户在你等待工具审批时插话；原待审批动作已经作废、不会执行。请直接按用户这句话重新规划，不要重试已被作废的动作。"

                SteerTiming.AFTER_CURRENT_TOOL ->
                    "用户在你执行工具时补充了下面这句话。当前正在执行的工具会先结束，请按最新指示决定下一步，不要重走已经完成的步骤。"

                SteerTiming.NEXT_STEP ->
                    "用户在你执行任务途中补充了下面这句话，请立刻按它调整当前任务，不要从头重走已经完成的步骤；如果用户叫停，就直接收尾并向用户交代进度。"
            }
            UIMessagePart.Notice(
                title = "用户插话 · 最高优先级",
                text = "$instruction\n\n${steer.quote?.anchorText(steer.text) ?: steer.text}",
                metadata = buildJsonObject {
                    put("steer", "true")
                    put("steer_id", steer.id.toString())
                    put("steer_timing", steer.timing.name)
                },
            )
        }
    }

    @Synchronized
    fun removeSteer(id: Uuid): Boolean {
        val current = state.value
        if (current.steers.none { it.id == id }) return false
        mutableState.value = current.copy(steers = current.steers.filterNot { it.id == id })
        return true
    }

    /**
     * MOD r14: 任务在本轮结束时没来得及取走的插话，转成普通排队消息，下一轮照常发送，绝不丢失。
     */
    @Synchronized
    fun promoteSteersToQueue(): Int {
        val current = state.value
        if (current.steers.isEmpty()) return 0
        val promoted = current.steers.map { steer ->
            QueuedMessage(
                parts = listOf(UIMessagePart.Text(steer.text)),
                quote = steer.quote,
                queueHint = QueueHint.STEER_FALLBACK,
            )
        }
        mutableState.value = current.copy(
            steers = emptyList(),
            // Eta 规则：插话未能被当前 run 消费时留在队首优先发出，不能埋到既有队列后面。
            items = promoted + current.items,
        )
        return promoted.size
    }

    @Synchronized
    fun moveMessageToHead(id: Uuid): Boolean {
        val current = state.value
        val message = current.messages.find { it.id == id } ?: return false
        if (message.isEditing) return false
        mutableState.value = current.copy(items = listOf(message) + current.items.filterNot { it.id == id })
        return true
    }

    @Synchronized
    fun setQueueHint(id: Uuid, hint: QueueHint): Boolean {
        val current = state.value
        if (current.messages.none { it.id == id }) return false
        mutableState.value = current.copy(
            items = current.items.map { item ->
                if (item is QueuedMessage && item.id == id) item.copy(queueHint = hint) else item
            }
        )
        return true
    }

    @Synchronized
    fun enqueue(
        parts: List<UIMessagePart>,
        answer: Boolean = true,
        reply: CompletableDeferred<String?>? = null,
        assistantOwned: Boolean = false,
        queueHint: QueueHint = QueueHint.NONE,
        quote: MessageQuote? = null,
    ): Uuid? {
        if (parts.isEmptyInputMessage() && quote?.isEmpty != false) {
            reply?.complete(null)
            return null
        }
        val message = QueuedMessage(
            parts = parts.toList(),
            quote = quote,
            answer = answer,
            reply = reply,
            assistantOwned = assistantOwned,
            queueHint = queueHint,
        )
        mutableState.value = state.value.copy(items = state.value.items + message)
        return message.id
    }

    /** 放入一条通知；同一来源已有没发出的通知时原地替换 */
    @Synchronized
    fun post(key: String, notice: UIMessagePart.Notice, wakeWhenPaused: Boolean = false) {
        val items = state.value.items
        val index = items.indexOfFirst { it is QueuedNotice && it.key == key }
        mutableState.value = state.value.copy(
            items = if (index == -1) {
                items + QueuedNotice(key = key, notice = notice, wakeWhenPaused = wakeWhenPaused)
            } else {
                items.toMutableList().apply {
                    set(index, (get(index) as QueuedNotice).copy(notice = notice, wakeWhenPaused = wakeWhenPaused))
                }
            },
        )
    }

    /** 撤回还没发出的通知；已经发出的不受影响 */
    @Synchronized
    fun withdraw(key: String) {
        mutableState.value = state.value.copy(
            items = state.value.items.filterNot { it is QueuedNotice && it.key == key },
        )
    }

    /**
     * 取出下一轮：先发用户输入，只剩通知时单独开一轮。
     * 正在编辑的队首挡住后面的用户输入，但不挡通知。
     */
    @Synchronized
    fun takeNext(): InboxTurn? {
        val current = state.value
        if (current.paused) {
            // MOD r12: 暂停挡用户输入，但不挡定时提醒通知；只放带 wakeWhenPaused 的通知单独开一轮
            val urgentNoticeWaiting = current.notices.any { it.wakeWhenPaused }
            return InboxTurn.Notices.takeIf { urgentNoticeWaiting }
        }
        val head = current.messages.firstOrNull()
        if (head != null && !head.isEditing) {
            mutableState.value = current.copy(items = current.items.filterNot { it.id == head.id })
            return InboxTurn.Message(head)
        }
        return InboxTurn.Notices.takeIf { current.notices.isNotEmpty() }
    }

    /** 取出全部通知，按放入顺序；不受暂停影响 */
    @Synchronized
    fun takeNotices(): List<UIMessagePart.Notice> {
        val current = state.value
        val notices = current.notices
        if (notices.isEmpty()) return emptyList()
        mutableState.value = current.copy(items = current.items.filterNot { it is QueuedNotice })
        return notices.map { it.notice }
    }

    /** 助手窗口离开时，它排队的输入变成对话里的普通消息 */
    @Synchronized
    internal fun handoffVoiceTurns() {
        val current = state.value
        val owned = current.messages.filter { it.assistantOwned }
        if (owned.isEmpty()) return
        mutableState.value = current.copy(items = current.items.map {
            if (it is QueuedMessage && it.assistantOwned) it.forFullChat() else it
        })
        owned.forEach { it.reply?.complete(null) }
    }

    /** 助手窗口结束时撤回它排队的输入 */
    @Synchronized
    internal fun removeAssistantMessages(): List<QueuedMessage> =
        state.value.messages.filter { it.assistantOwned }.onEach { remove(it.id) }

    @Synchronized
    fun remove(id: Uuid): InboxItem? {
        val removed = state.value.items.find { it.id == id } ?: return null
        mutableState.value = state.value.copy(items = state.value.items.filterNot { it.id == id })
        (removed as? QueuedMessage)?.reply?.complete(null)
        return removed
    }

    @Synchronized
    fun beginEdit(id: Uuid): QueuedMessage? {
        val message = state.value.messages.find { it.id == id && !it.isEditing } ?: return null
        mutableState.value = state.value.copy(
            items = state.value.items.map { if (it.id == id) message.copy(isEditing = true) else it },
        )
        return message
    }

    @Synchronized
    fun finishEdit(id: Uuid, parts: List<UIMessagePart>? = null): QueuedMessage? {
        val previous = state.value.messages.find { it.id == id } ?: return null
        if (parts != null && parts.isEmptyInputMessage() && previous.quote?.isEmpty != false) return null
        mutableState.value = state.value.copy(
            items = state.value.items.map {
                if (it.id == id) {
                    previous.copy(parts = parts?.toList() ?: previous.parts, isEditing = false)
                } else {
                    it
                }
            },
        )
        // 取消编辑只释放占位，不能清理原附件。
        return previous.takeIf { parts != null }
    }

    @Synchronized
    fun pause() {
        mutableState.value = state.value.copy(paused = true)
        state.value.messages.forEach { it.reply?.completeExceptionally(MessageQueuePausedException()) }
    }

    fun failReplyWaiters(message: String) {
        state.value.messages.forEach {
            it.reply?.completeExceptionally(IllegalStateException(message))
        }
    }

    @Synchronized
    fun resume() {
        mutableState.value = state.value.copy(paused = false)
    }
}
