package me.rerere.rikkahub.service

import android.app.Application
import android.app.PendingIntent
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.RetryAttempt
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.RikkaCard
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.ai.ui.isVisibleIn
import me.rerere.ai.ui.toNotificationSummary
import me.rerere.ai.ui.toPlainTextSummary
import me.rerere.common.android.Logging
import me.rerere.common.android.RedactedLog
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.AssistantStageLatencyLogger
import me.rerere.rikkahub.assistant.indicatesToolFailure
import me.rerere.rikkahub.conversationIntent
import me.rerere.rikkahub.utils.NotificationUtil
import me.rerere.rikkahub.utils.sendNotification
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.ConversationMetaGenerator
import me.rerere.rikkahub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkahub.data.ai.TranslationHandler
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.prompts.buildCompressPrompt
import me.rerere.rikkahub.data.ai.tools.InvalidMcpServerNamesException
import me.rerere.rikkahub.data.ai.tools.local.ALARM_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.RelativeAlarmFastPath
import me.rerere.rikkahub.data.ai.tools.local.SystemClockLauncher
import me.rerere.rikkahub.data.ai.tools.local.systemClockLauncher
import me.rerere.rikkahub.data.ai.tools.selector.ExplicitToolCommand
import me.rerere.rikkahub.data.ai.tools.selector.ToolCommandParser
import me.rerere.rikkahub.data.ai.tools.selector.ToolRouterMissClassifier
import me.rerere.rikkahub.data.ai.tools.selector.ToolSelectionSessionState
import me.rerere.rikkahub.data.ai.tools.shouldUseExternalWebSearch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.files.ChatDraftStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.model.cancelInterruptedTools
import me.rerere.rikkahub.data.model.cancelPendingToolsForSteer
import me.rerere.rikkahub.data.model.deleteMessage
import me.rerere.rikkahub.data.model.editMessage
import me.rerere.rikkahub.data.model.fillModelSnapshots
import me.rerere.rikkahub.data.model.fork
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.model.getStoredAssistantOf
import me.rerere.rikkahub.data.model.insertContextCheckpoint
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import me.rerere.rikkahub.data.model.lastContextTokens
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.pendingToolCalls
import me.rerere.rikkahub.data.model.replaceUserRegexes
import me.rerere.rikkahub.data.model.selectBranch
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.model.withAssistantUpdate
import me.rerere.rikkahub.data.model.withNodeFavorite
import me.rerere.rikkahub.data.model.withTranslation
import me.rerere.rikkahub.data.model.withoutConversationFields
import me.rerere.rikkahub.data.model.withoutUnresumableToolCalls
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.tts.provider.TTSManager
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

private const val TAG = "ChatService"

internal const val NO_REGENERATION_INPUT = "这条消息前面没有用户消息，无法重新生成"

internal fun Conversation.syncFloatingWakeConversation(
    title: String,
    storedAssistant: Assistant,
): Conversation {
    val nextTitle = if (this.title.isBlank()) title else this.title
    val pinned = this.config
    val nextPinned = pinned?.copy(
        workspaceId = storedAssistant.workspaceId,
        enabledSkills = storedAssistant.enabledSkills,
    )
    val nextWorkspaceCwd = if (pinned != null && pinned.workspaceId != storedAssistant.workspaceId) {
        null
    } else {
        this.workspaceCwd
    }
    return if (
        nextTitle == this.title &&
        nextPinned == pinned &&
        nextWorkspaceCwd == this.workspaceCwd
    ) {
        this
    } else {
        copy(
            title = nextTitle,
            config = nextPinned,
            workspaceCwd = nextWorkspaceCwd,
        )
    }
}

/** 重新生成第 [nodeIndex] 个节点的助手回复时发给模型的历史 */
private fun Conversation.regenerationHistory(nodeIndex: Int): List<UIMessage> =
    currentMessages.take(nodeIndex).dropLastWhile { it.role == MessageRole.ASSISTANT }

/**
 * 能否重新生成这条消息：前面只有开场白这类助手消息时没有可以回复的内容，请求里一条消息都没有，
 * 服务商会拒绝或乱答。用户消息总是可以；找不到这条消息时交给调用方原有的处理
 */
internal fun Conversation.canRegenerate(messageId: Uuid): Boolean {
    val index = messageNodes.indexOfFirst { node -> node.messages.any { it.id == messageId } }
    if (index == -1 || messageNodes[index].role == MessageRole.USER) return true
    return regenerationHistory(index).isNotEmpty()
}

/** 一次 agent 运行发给模型的消息，和回复要写进的节点 */
internal class ReplyTarget(val history: List<UIMessage>, val nodeId: Uuid) {
    /** 接着已有的助手消息写时是它的 id，新开回复时为空 */
    val continuedMessageId: Uuid? get() = history.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }?.id

    // 重新生成的不同分支共用节点，但必须按消息分别计费。续写则沿用原消息。
    val replyMessageId: Uuid = continuedMessageId ?: Uuid.random()
}

/**
 * 默认接着当前分支的末尾回复，末尾是助手消息时接着它写（审批之后、中途压缩失败之后）。
 * 重新生成是对前面的输入重新回复，回复一定是 [regenerateNodeId] 节点的新分支。紧挨在它前面的助手消息
 * （比如暂停卡片前面那条被停止的回复）不能当成要续写的消息，也不发给模型：
 * 否则请求以助手消息结尾，不支持预填充的模型会直接报错
 */
internal fun replyTargetOf(conversation: Conversation, regenerateNodeId: Uuid?): ReplyTarget {
    val nodes = conversation.messageNodes
    if (regenerateNodeId != null) {
        val index = nodes.indexOfFirst { it.id == regenerateNodeId }
        check(index != -1) { "Message node $regenerateNodeId not found" }
        val history = conversation.regenerationHistory(index)
        // 发起前已经用 canRegenerate 拒绝过；会话在那之后又被改动时仍不能发出一条消息都没有的请求
        check(history.isNotEmpty()) { NO_REGENERATION_INPUT }
        return ReplyTarget(history, regenerateNodeId)
    }
    val history = conversation.currentMessages
    val nodeId = if (history.lastOrNull()?.role == MessageRole.ASSISTANT) nodes[history.lastIndex].id else Uuid.random()
    return ReplyTarget(history, nodeId)
}

// 一轮回复里连续调用工具可以跑很久，每隔这么久把已经执行完的步骤落一次库
private val TurnCheckpointInterval = 30.seconds

// MOD r14: 暂停后用户说这些话就自动带上续跑检查点
private val ResumeCommandRegex = Regex("(继续|接着做|接着来|继续吧|继续弄|接着弄|continue|resume)", RegexOption.IGNORE_CASE)

// r13: 流式文本增量最快按这个间隔合并推给界面（工具状态/通知等非文本更新仍立即生效）
private const val STREAM_UI_MIN_INTERVAL_MS = 50L

data class ChatError(
    val id: Uuid = Uuid.random(),
    val title: String? = null,
    val error: Throwable,
    val conversationId: Uuid? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val solution: ChatErrorSolution? = null,
)

enum class ChatErrorSolution {
    CheckFastModelSettings,
}

internal sealed interface TurnResult {
    data class Finished(val reason: AgentFinishReason) : TurnResult
    data class Failed(val error: Exception) : TurnResult
}

internal fun CompletableDeferred<String?>.completeVoiceReply(result: TurnResult, text: () -> String) {
    when (result) {
        is TurnResult.Failed -> completeExceptionally(result.error)
        is TurnResult.Finished -> if (result.reason !is AgentFinishReason.AwaitingApproval) {
            completeWith(runCatching(text))
        }
    }
}

private fun isAppInForeground() = AppForegroundTracker.isResumed()

/** One playback route for both the initial job and every continuation. */
internal suspend fun ConversationSession.deliverTurnResult(
    message: QueuedMessage?,
    result: TurnResult?,
    generationDone: MutableSharedFlow<Uuid>,
    appInForeground: () -> Boolean = ::isAppInForeground,
) {
    // 判断和送出在同一把锁里，不会刚判断完就被移交，把结果送给已经不等的一方
    synchronized(this) {
        val reply = message?.reply
        if (reply != null && !isHandedOff(message)) {
            reply.completeVoiceReply(checkNotNull(result)) {
                state.value.voiceTurnReplies(message.id)
                    .joinToString("\n") { it.toText() }.trim()
            }
            return
        }
    }
    val handedOffVoice = consumeHandedOffVoiceDelivery(message, result)
    if (!handedOffVoice || appInForeground()) generationDone.emit(id)
}

/** Bind a standalone command to the next answering user message before considering shortcuts. */
internal class NextTurnToolOverrides(private val selection: ToolSelectionSessionState) {
    private val pending = ConcurrentHashMap<Uuid, ExplicitToolCommand>()

    fun register(conversationId: Uuid, command: ExplicitToolCommand) {
        pending[conversationId] = command
    }

    fun bind(conversationId: Uuid, queued: QueuedMessage, inlineCommand: ExplicitToolCommand?): Boolean {
        if (!queued.answer) return false
        val previous = pending.remove(conversationId)
        val command = inlineCommand ?: previous ?: return false
        selection.registerTurnOverride(conversationId.toString(), queued.id.toString(), command)
        return true
    }
}

/** Called only after the new user node is saved; regeneration, edits and approvals bypass it. */
internal suspend fun ConversationSession.tryRelativeAlarmTurn(
    queued: QueuedMessage,
    assistant: Assistant,
    latency: AssistantStageLatencyLogger = AssistantStageLatencyLogger.shared,
    hasToolOverride: Boolean = false,
    clock: java.time.Clock = java.time.Clock.systemDefaultZone(),
    launcher: SystemClockLauncher,
): UIMessage? {
    if (hasToolOverride || !queued.answer || queued.isEditing || queued.queueHint == QueueHint.STEER_FALLBACK) return null
    val text = (queued.parts.singleOrNull() as? UIMessagePart.Text)?.text ?: return null
    val command = RelativeAlarmFastPath.match(assistant, text) ?: return null
    val job = currentCoroutineContext().job
    synchronized(this) {
        job.ensureActive()
        val conversation = state.value
        if (assistant.allowConversationSystemPrompt && !conversation.customSystemPrompt.isNullOrBlank()) return null
        val user = conversation.currentMessages.lastOrNull() ?: return null
        // Never act on rewritten input or race a pending steer into a different command.
        if (user.id != queued.id || user.role != MessageRole.USER || user.parts != queued.parts) return null
        if (getJob() !== job || inbox.hasSteers() || !closeSteerGate()) return null
    }

    val existing = latency.find(queued.id)
    val trace = existing ?: latency.start(voice = false).also { it.enqueued(queued.id) }
    try {
        val nodeId = Uuid.random()
        val tool = UIMessagePart.Tool(
            toolCallId = Uuid.random().toString(),
            toolName = ALARM_TOOL_NAME,
            input = command.input.toString(),
            startedAt = kotlin.time.Clock.System.now(),
        )
        val running = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool), stepCount = 0)
        val result = trace.measureTool(ALARM_TOOL_NAME, { !it.payload.indicatesToolFailure(ALARM_TOOL_NAME) }) {
            RelativeAlarmFastPath.tryExecute(command, clock, launcher) {
                publishReply(job, nodeId, running)
            }
        }
        val finishedAt = kotlin.time.Clock.System.now()
        val completed = tool.copy(
            output = listOf(UIMessagePart.Text(result.payload.toString())),
            finishedAt = finishedAt,
        )
        val message = running.copy(
            parts = listOf(completed, UIMessagePart.Text(result.confirmationText)),
            finishedAt = finishedAt.toLocalDateTime(TimeZone.currentSystemDefault()),
        )
        update { it.copy(chatSuggestions = emptyList()) }
        publishReply(job, nodeId, message)
        finishGeneration()
        return message
    } finally {
        // Voice-owned traces include first audio and are closed by the voice coordinator.
        if (existing == null) trace.finish()
    }
}

// The UI sends only an ID. Never guess which call was selected if several are pending with that ID.
private fun Conversation.decidePendingTool(toolCallId: String, decision: ToolApprovalState): Conversation? {
    val target = pendingToolCalls.singleOrNull { it.toolCallId == toolCallId } ?: return null
    val node = messageNodes.first { node -> node.currentMessage.parts.any { it === target } }
    val message = node.currentMessage
    val parts = message.parts.map { if (it === target) target.copy(approvalState = decision) else it }
    return upsertMessage(node.id, message.copy(parts = parts))
}

/** Bind before starting: an approval can arrive while the previous job is still flushing. */
internal fun ConversationSession.launchToolApproval(
    toolCallId: String,
    decision: ToolApprovalState,
    generationDone: MutableSharedFlow<Uuid>,
    hideFromFloatingOverlay: Boolean = false,
    appInForeground: () -> Boolean = ::isAppInForeground,
    createJob: (Boolean, suspend () -> Unit) -> Job,
    initialize: suspend () -> Unit,
    continueTurn: suspend () -> TurnResult,
    onFailure: (Exception) -> Unit,
) = synchronized(this) {
    val previous = getJob()
    val owner = assistantTurn
    val replyId = owner?.let { bindAssistantApproval(it, toolCallId) ?: return@synchronized }
    val cancelOnStop = sharesCancellationWith(owner)
    val pending = state.value.pendingToolCalls
    if (isInitialized && pending.singleOrNull { it.toolCallId == toolCallId } == null) return@synchronized
    val hasOtherPendingTools = pending.any { it.toolCallId != toolCallId }
    val job = createJob(!hasOtherPendingTools) {
        try {
            afterPreviousGeneration(previous, cancelOnStop) {
                // join() alone also succeeds when the publisher was cancelled after binding.
                if (owner != null && cancelOnStop && previous?.isCancelled == true) {
                    throw CancellationException("Assistant reply publisher cancelled")
                }
                initialize()
                val updated = tryUpdate { current ->
                    if (owner == null) return@tryUpdate current.decidePendingTool(toolCallId, decision)
                    if (bindAssistantApproval(owner, toolCallId) != replyId) return@tryUpdate null
                    current.editApprovalReply(checkNotNull(replyId)) { it.decidePendingTool(toolCallId, decision) }
                } ?: return@afterPreviousGeneration
                flush()
                currentCoroutineContext().ensureActive()
                if (owner != null && !canResumeAssistantTurn(owner)) return@afterPreviousGeneration
                if (!updated.isAwaitingToolApproval) {
                    deliverTurnResult(owner, continueTurn(), generationDone, appInForeground)
                } else if (owner == null || isHandedOff(owner)) {
                    deliverTurnResult(owner, null, generationDone, appInForeground)
                }
            }
        } catch (e: Exception) {
            owner?.reply?.completeExceptionally(e)
            onFailure(e)
        }
    }
    setJob(job, cancelPrevious = false, message = owner, hideFromFloatingOverlay = hideFromFloatingOverlay)
}

/**
 * Overlay follow-ups always belong to a new turn. In particular, even "resume" is content.
 * MOD r18: 仍走统一准入：生成中纯文本转为插话，其余明确排队并记录原因。
 */
internal fun ConversationSession.enqueueFloatingMessage(content: List<UIMessagePart>) {
    when (val admission = decideInputAdmission(content, answer = true, phase = inputPhase())) {
        is InputAdmissionDecision.Steer -> inbox.enqueueSteer(admission.text, admission.timing)
        is InputAdmissionDecision.Queue -> inbox.enqueue(content, answer = true, queueHint = admission.hint)
        is InputAdmissionDecision.Reject -> Unit
    }
}

internal fun ConversationSession.checkVoiceAdmission(message: (Int) -> String) {
    val queue = inbox.state.value
    check(!queue.paused || queue.messages.isEmpty()) { message(R.string.chat_page_voice_resume_queue) }
    check(!state.value.isAwaitingToolApproval) { message(R.string.chat_page_voice_tools_before_resume) }
}

/** The inbox no longer owns dispatched uploads, but history only owns them after the user node is appended. */
internal fun ConversationSession.watchSubmission(
    job: Job,
    queued: QueuedMessage,
    cleanup: (QueuedMessage) -> Unit,
) {
    job.invokeOnCompletion { cause ->
        if (cause != null) queued.reply?.completeExceptionally(cause)
        val abandoned = synchronized(this) {
            if (submittingMessage?.id != queued.id) return@synchronized false
            submittingMessage = null
            // Cancellation during flush is not abandonment: the node already owns its files.
            queued.assistantOwned && state.value.getMessageNodeByMessageId(queued.id) == null
        }
        if (abandoned) cleanup(queued)
    }
}

class ChatService(
    private val context: Application,
    private val appScope: AppScope,
    private val appEventBus: AppEventBus,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val requestFactory: ChatRequestFactory,
    private val memoryConsolidationScheduler: MemoryConsolidationScheduler,
    private val translationHandler: TranslationHandler,
    private val metaGenerator: ConversationMetaGenerator,
    val mcpManager: McpManager,
    private val filesManager: FilesManager,
    private val folderRepository: FolderRepository,
    private val backgroundShellManager: BackgroundShellManager,
    private val draftStore: ChatDraftStore,
    private val ttsManager: TTSManager,
    private val providerManager: ProviderManager,
    private val toolSelectionState: ToolSelectionSessionState,
) {
    private val nextTurnTools = NextTurnToolOverrides(toolSelectionState)
    private val conversationStore = object : ConversationStore {
        override suspend fun prepareWrite(): (Conversation) -> Conversation {
            // 会话落库即视为开始，此时把助手的配置固定到会话上
            val settings = settingsStore.awaitLoaded()
            return { it.bindConfig(settings).fillModelSnapshots(settings) }
        }

        override suspend fun write(previous: Conversation?, current: Conversation): Conversation {
            val stored = if (previous == null && !conversationRepo.existsConversationById(current.id)) {
                conversationRepo.insertConversation(current)
            } else {
                // r13: 传入上一次落库的快照，只重写新增/改动的节点和对应全文索引
                conversationRepo.updateConversation(current, previous)
            }
            if (previous != null && previous.messageNodes !== stored.messageNodes) {
                // 已经提交了，回收旧文件和收藏失败只留下垃圾，不能让会话当成没写入
                try {
                    withContext(Dispatchers.IO) { deleteUnreferencedFiles(previous, stored) }
                    val currentNodeIds = stored.messageNodes.mapTo(HashSet()) { it.id }
                    val removedNodeIds = previous.messageNodes.map { it.id }.filterNot { it in currentNodeIds }
                    if (removedNodeIds.isNotEmpty()) conversationRepo.deleteNodeFavorites(stored.id, removedNodeIds)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    RedactedLog.w(TAG, "write: cleanup after saving ${stored.id} failed", e)
                }
            }
            return stored
        }
    }

    private val sessionManager = ConversationSessionManager(
        scope = appScope,
        store = conversationStore,
        createInitialConversation = { id ->
            Conversation.ofId(id, assistantId = settingsStore.settingsFlow.value.getCurrentAssistant().id)
        },
        onGenerationFinished = ::onSessionGenerationFinished,
        onSessionRemoved = memoryConsolidationScheduler::onConversationLeft,
    )

    private val _errors = MutableStateFlow<List<ChatError>>(emptyList())
    val errors: StateFlow<List<ChatError>> = _errors.asStateFlow()

    fun addError(
        error: Throwable,
        conversationId: Uuid? = null,
        title: String? = null,
        solution: ChatErrorSolution? = null,
    ) {
        if (error is CancellationException) return
        _errors.update {
            it + ChatError(title = title, error = error, conversationId = conversationId, solution = solution)
        }
    }

    fun dismissError(id: Uuid) {
        _errors.update { list -> list.filter { it.id != id } }
    }

    fun clearAllErrors() {
        _errors.value = emptyList()
    }

    private val _generationDoneFlow = MutableSharedFlow<Uuid>()
    val generationDoneFlow: SharedFlow<Uuid> = _generationDoneFlow.asSharedFlow()

    // 会话被删除后发出，还开着这个会话的页面据此清空输入框（草稿和附件已经删掉了）
    private val _conversationDeletedFlow = MutableSharedFlow<Uuid>(extraBufferCapacity = 16)
    val conversationDeletedFlow: SharedFlow<Uuid> = _conversationDeletedFlow.asSharedFlow()

    fun cleanup() = runCatching { sessionManager.cleanup() }

    init {
        appScope.launch {
            backgroundShellManager.noticeEvents.collect { event ->
                when (event) {
                    is BackgroundShellNoticeEvent.Posted -> postNotice(event.conversationId, event.key, event.notice)
                    is BackgroundShellNoticeEvent.Withdrawn ->
                        sessionManager.get(event.conversationId)?.inbox?.withdraw(event.key)
                }
            }
        }
    }

    private fun onSessionGenerationFinished(session: ConversationSession, cause: Throwable?) {
        // 取消只来自停止（已自行暂停）或删除，这里再暂停会盖掉停止后用户发送时恢复的队列
        if (cause != null && cause !is CancellationException) session.inbox.pause()
        val awaitingApproval = session.state.value.isAwaitingToolApproval
        if (awaitingApproval) {
            session.inbox.failReplyWaiters(context.getString(R.string.chat_page_voice_tool_approval))
        }
        var resumedForSteer = false
        synchronized(session) {
            if (cause == null && awaitingApproval) {
                // MOD r18: 等待审批仍可插话。若插话在上一段 run 的终态缝隙里到达，这里补一次
                // 作废 pending tool 并立刻续跑，不能再让它留在 steers 里无人消费。
                if (session.inbox.hasSteers()) {
                    if (session.tryUpdate { it.cancelPendingToolsForSteer() } != null) {
                        launchContinuationAfterApprovalSteerLocked(session)
                        resumedForSteer = true
                    } else {
                        // 状态不再能作废工具时退回显式排队，避免插话悬空。
                        session.closeSteerGate()
                        session.inbox.promoteSteersToQueue()
                    }
                }
            } else {
                // MOD r18: 失败/取消/停止时显式关闭入口并把未消费插话转到队首（暂停队列里可见可恢复）。
                session.closeSteerGate()
                session.inbox.promoteSteersToQueue()
            }
        }
        if (resumedForSteer) return
        appScope.launch {
            // 先压缩再处理收件箱：压缩任务结束时会再回到这里
            if (cause == null && launchAutoCompressIfNeeded(session) != null) return@launch
            dispatchInbox(session.id)
        }
    }

    /**
     * MOD r18: 把等待审批时收到的插话作为当前回复的重新规划输入。
     * 必须在 synchronized(session) 内调用；先原子作废 pending tool，再续跑当前回复。
     */
    private fun acceptApprovalSteerLocked(
        session: ConversationSession,
        admission: InputAdmissionDecision.Steer,
    ) {
        val cancelled = session.tryUpdate { it.cancelPendingToolsForSteer() }
        if (cancelled == null) {
            // 状态已被并发解除审批（理论上同锁内不会发生）；保留插话，交给下一轮确定消费。
            session.inbox.enqueueSteer(admission.text, admission.timing, admission.quote)
            dispatchInbox(session.id)
            return
        }
        session.inbox.enqueueSteer(admission.text, admission.timing, admission.quote)
        launchContinuationAfterApprovalSteerLocked(session)
    }

    /** 必须在 synchronized(session) 内调用：绑定到当前任务槽，等待上一任务收尾后带着插话重新进入模型循环。 */
    private fun launchContinuationAfterApprovalSteerLocked(session: ConversationSession) {
        val conversationId = session.id
        val previous = session.getJob()
        val job = launchGenerationJob(conversationId = conversationId) {
            try {
                afterPreviousGeneration(previous) {
                    ensureInitialized(session)
                    session.flush()
                    currentCoroutineContext().ensureActive()
                    val result = runTurn(session)
                    session.deliverTurnResult(null, result, _generationDoneFlow)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportFailure(session, e, R.string.error_title_tool_approval)
            }
        }
        session.setJob(job, cancelPrevious = false)
    }

    // 保留 UI/Web 的入口，生命周期和状态查询统一交给 SessionManager。
    fun addConversationReference(conversationId: Uuid) {
        sessionManager.acquire(conversationId)
    }

    fun removeConversationReference(conversationId: Uuid) {
        sessionManager.release(conversationId)
    }

    fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation> =
        sessionManager.getConversationFlow(conversationId)

    /** 会话的最新内容：已加载的以内存为准，否则读数据库 */
    suspend fun getConversation(conversationId: Uuid): Conversation? =
        sessionManager.get(conversationId)?.takeIf { it.isInitialized }?.state?.value
            ?: conversationRepo.getConversationById(conversationId)

    fun getGenerationJobStateFlow(conversationId: Uuid): Flow<Job?> =
        sessionManager.getGenerationJobStateFlow(conversationId)

    fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?> =
        sessionManager.getProcessingStatusFlow(conversationId)

    fun getReplyMessageIdFlow(conversationId: Uuid): StateFlow<Uuid?> =
        sessionManager.getReplyMessageIdFlow(conversationId)

    fun getGenerationStartedAtFlow(conversationId: Uuid): StateFlow<Long?> =
        sessionManager.getGenerationStartedAtFlow(conversationId)

    fun getConversationJobs(): Flow<Map<Uuid, Job?>> = sessionManager.getConversationJobs()

    fun getFloatingTrackableJobs(): Flow<Map<Uuid, Job>> = sessionManager.getFloatingTrackableJobs()

    fun getAwaitingApprovalConversations(): Flow<Set<Uuid>> =
        sessionManager.getAwaitingApprovalConversations()

    /** 任务槽里的任务在做什么，槽空着时是 null */
    fun getActivityFlow(conversationId: Uuid): Flow<SessionActivity?> =
        sessionManager.getActivityFlow(conversationId)

    /** MOD r18: 当前是否接纳插话（生成期间为 true，压缩/收尾/暂停为 false） */
    fun getSteerGateFlow(conversationId: Uuid): Flow<Boolean> =
        sessionManager.getSteerGateFlow(conversationId)

    private fun launchGenerationJob(
        conversationId: Uuid,
        keepAliveInBackground: Boolean = true,
        activity: SessionActivity = SessionActivity.Generating,
        block: suspend () -> Unit,
    ): Job {
        if (!keepAliveInBackground) return appScope.launch(start = CoroutineStart.LAZY) { block() }

        return appScope.launch(start = CoroutineStart.LAZY) {
            val generationId = Uuid.random()
            val foregroundStarted = ChatGenerationForegroundService.acquire(
                context = context,
                generationId = generationId,
                conversationId = conversationId,
                activity = activity,
            )
            if (activity == SessionActivity.Generating) {
                // 立刻发一条初始 Live Update，避免刚发送就退出时等不到首个流式更新
                appEventBus.tryEmit(AppEvent.ChatGenerationStarted(conversationId))
            }
            try {
                block()
            } finally {
                if (foregroundStarted) {
                    ChatGenerationForegroundService.release(context, generationId)
                }
            }
        }
    }

    // ---- 初始化对话 ----

    /** 会话是否已经落库；内存里没有这个会话时按已落库处理 */
    fun isConversationPersisted(conversationId: Uuid): Boolean =
        sessionManager.snapshot().firstOrNull { it.id == conversationId }?.existsInDatabase ?: true

    /**
     * 加载会话；后台唤醒时保留主界面选中的助手。
     * 会话还不存在时用 [assistantId] 新建（为空则用当前助手）：显式传入，避免其他会话初始化时并发改了当前助手。
     */
    suspend fun initializeConversation(
        conversationId: Uuid,
        assistantId: Uuid? = null,
        syncGlobalAssistantSelection: Boolean = true,
    ) {
        withLoadedSession(conversationId, newConversationAssistantId = assistantId) { session ->
            session.syncAssistantSelection(syncGlobalAssistantSelection, settingsStore::selectAssistant)
        }
    }

    /**
     * 用户打开会话（聊天页、网页端打开会话）：加载会话并把当前助手切成会话所属的助手。
     */
    suspend fun openConversation(conversationId: Uuid, assistantId: Uuid? = null) {
        initializeConversation(conversationId, assistantId, syncGlobalAssistantSelection = true)
    }

    /**
     * 只加载会话，不存在时按当前助手新建，不改当前助手。
     * 后台入口和对会话的写操作用它：用户没有打开这个会话，当前助手不能跟着变
     */
    suspend fun ensureConversationLoaded(conversationId: Uuid) {
        withLoadedSession(conversationId) {}
    }

    private suspend fun ensureInitialized(session: ConversationSession) {
        session.initialize(
            load = { loadConversation(session.id) },
            create = { newConversation(session.id) },
        )
    }

    /** 持有会话引用并确保已加载后执行 [block]；[createIfMissing] 为 false 时数据库里没有就抛 NotFoundException */
    private suspend fun <T> withLoadedSession(
        conversationId: Uuid,
        createIfMissing: Boolean = true,
        newConversationAssistantId: Uuid? = null,
        block: suspend (ConversationSession) -> T,
    ): T = sessionManager.withSession(conversationId) { session ->
        session.initialize(
            load = { loadConversation(conversationId) },
            create = {
                if (!createIfMissing) throw NotFoundException("Conversation not found")
                newConversation(conversationId, newConversationAssistantId)
            },
        )
        block(session)
    }

    // 带上助手的预设消息；[assistantId] 为空或助手已被删除时用当前助手
    private suspend fun newConversation(conversationId: Uuid, assistantId: Uuid? = null): Conversation {
        val settings = settingsStore.awaitLoaded()
        val assistant = assistantId?.let { settings.getAssistantById(it) } ?: settings.getCurrentAssistant()
        return Conversation.ofId(
            id = conversationId,
            assistantId = assistant.id,
            newConversation = true
        ).updateCurrentMessages(assistant.presetMessages)
    }

    // 引入会话配置之前创建的会话没有固定配置，加载时按助手当前的值补上，之后不再随助手变化。
    private suspend fun loadConversation(conversationId: Uuid): Conversation? {
        val conversation = conversationRepo.getConversationById(conversationId) ?: return null
        // settingsFlow 在启动初期还是占位值，固定配置必须基于真实设置
        val bound = conversation.bindConfig(settingsStore.awaitLoaded())
        if (bound !== conversation) conversationRepo.updateConversationConfig(bound)
        return bound
    }

    /**
     * 加载会话后在最新状态上修改并落库。
     * 删除消息或切换分支也可能解除工具审批阻塞，落库后重新检查队列。
     */
    private suspend fun mutate(conversationId: Uuid, transform: (Conversation) -> Conversation): Conversation =
        withLoadedSession(conversationId) { session ->
            session.update(transform)
            session.flush().also { dispatchInbox(conversationId) }
        }

    // 只删上次落库时引用、这次落库不再引用的文件；只在内存里出现过的文件宁可漏删也不误删
    // 必须在本次落库之后调用：仓库还要确认没有别的会话引用同一文件
    private suspend fun deleteUnreferencedFiles(previous: Conversation, current: Conversation) {
        val session = sessionManager.get(current.id)
        val queuedFiles = (session?.inbox?.state?.value?.messages.orEmpty() +
            listOfNotNull(session?.submittingMessage))
            .flatMap { it.parts }.localFileUrls().map { it.toUri() }
        val retainedFiles = (current.files + queuedFiles).toSet()
        val deletedFiles = previous.files.filter { it !in retainedFiles }
        if (deletedFiles.isNotEmpty()) {
            conversationRepo.deleteUnreferencedChatFiles(deletedFiles)
        }
    }

    // ---- 发送消息 ----

    fun getInboxFlow(conversationId: Uuid): StateFlow<InboxState> =
        sessionManager.getInboxFlow(conversationId)

    /** 删除收件箱里的一项：用户输入连同只被它引用的附件一起删，通知/插话直接丢弃 */
    fun removeInboxItem(conversationId: Uuid, itemId: Uuid) {
        val session = sessionManager.get(conversationId)
        if (session?.inbox?.removeSteer(itemId) == true) return
        (session?.inbox?.remove(itemId) as? QueuedMessage)
            ?.let(::cleanupQueuedAttachments)
        dispatchInbox(conversationId)
    }

    fun beginEditQueuedMessage(conversationId: Uuid, messageId: Uuid): QueuedMessage? =
        sessionManager.get(conversationId)?.inbox?.beginEdit(messageId)

    fun finishEditQueuedMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>? = null
    ) {
        sessionManager.get(conversationId)?.inbox?.finishEdit(messageId, parts)
            ?.let(::cleanupQueuedAttachments)
        dispatchInbox(conversationId)
    }

    private fun cleanupQueuedAttachments(previous: QueuedMessage) {
        val candidates = previous.parts.localFileUrls()
        if (candidates.isEmpty()) return
        appScope.launch {
            try {
                // 未打开的会话及未选中的分支也可能引用同一附件。
                val persistedReferences = conversationRepo.findReferencedFileUrls(candidates)
                // 数据库查询挂起期间队列可能已推进，删除前重新读取内存引用。
                val currentSessions = sessionManager.snapshot()
                val unusedFiles = unreferencedQueuedAttachmentUrls(
                    previous = previous,
                    conversations = currentSessions.map { it.state.value },
                    pendingMessages = currentSessions.flatMap {
                        it.inbox.state.value.messages + listOfNotNull(it.submittingMessage)
                    },
                ) - persistedReferences
                if (unusedFiles.isNotEmpty()) {
                    filesManager.deleteChatFiles(unusedFiles.map { it.toUri() })
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // 无法确认引用时保留文件，避免误删。
                RedactedLog.w(TAG, "Failed to clean queued attachments", e)
            }
        }
    }

    fun resumeInbox(conversationId: Uuid) {
        sessionManager.get(conversationId)?.inbox?.resume()
        dispatchInbox(conversationId)
    }

    fun enqueueFloatingMessage(conversationId: Uuid, content: List<UIMessagePart>) {
        if (content.isEmptyInputMessage()) return
        val session = sessionManager.getOrCreate(conversationId)
        synchronized(session) {
            val phase = session.inputPhase()
            when (val admission = decideInputAdmission(content, answer = true, phase)) {
                is InputAdmissionDecision.Reject -> return
                is InputAdmissionDecision.Steer -> {
                    if (phase == InputPhase.AwaitingApproval) {
                        acceptApprovalSteerLocked(session, admission)
                    } else {
                        session.inbox.enqueueSteer(admission.text, admission.timing)
                    }
                }
                is InputAdmissionDecision.Queue -> {
                    session.inbox.enqueue(content, answer = true, queueHint = admission.hint)
                    dispatchInbox(conversationId)
                }
            }
        }
    }

    fun sendMessage(conversationId: Uuid, content: List<UIMessagePart>, answer: Boolean = true) {
        sendMessageWithAdmission(conversationId, content, answer)
    }

    private fun ConversationSession.admitInput(
        content: List<UIMessagePart>,
        answer: Boolean,
        phase: InputPhase,
        quote: MessageQuote?,
    ): InputAdmissionDecision {
        if (quote == null) return decideInputAdmission(content, answer, phase)
        val current = state.value
        val limit = settingsStore.settingsFlow.value.getAssistantOf(current).contextMessageLimit
        return current.admitChatInput(content, answer, phase, quote, limit)
    }

    /**
     * MOD Web #37: 发送并返回准入结果（插话 / 入队 / 拒绝），供 Web 端展示发送结果状态。
     */
    fun sendMessageWithAdmission(
        conversationId: Uuid,
        content: List<UIMessagePart>,
        answer: Boolean = true,
        quote: MessageQuote? = null,
    ): InputAdmissionDecision? {
        if (content.isEmptyInputMessage() && quote?.isEmpty != false) return null
        val session = sessionManager.getOrCreate(conversationId)
        synchronized(session) {
            // MOD r18: 所有文本/附件/长按发送共用统一准入，不再只看 isGenerating + Generating。
            val phase = session.inputPhase()
            return when (val admission = session.admitInput(content, answer, phase, quote)) {
                is InputAdmissionDecision.Reject -> null
                is InputAdmissionDecision.Steer -> {
                    if (phase == InputPhase.AwaitingApproval) {
                        acceptApprovalSteerLocked(session, admission)
                    } else {
                        session.inbox.enqueueSteer(admission.text, admission.timing, admission.quote) ?: return null
                    }
                    admission
                }
                is InputAdmissionDecision.Queue -> {
                    // 没有排队的用户输入时，新消息就是用户要继续的意思；等待中的通知跟着这一轮发出
                    // MOD r14: 停止后用户直接说“继续/接着做”时，即使队列里还有别的待发消息也恢复队列
                    val resumeText = content.filterIsInstance<UIMessagePart.Text>().joinToString(" ").trim()
                    val queueEmpty = session.inbox.state.value.messages.isEmpty()
                    val shouldResume = queueEmpty ||
                        (resumeText.isNotEmpty() && ResumeCommandRegex.containsMatchIn(resumeText))
                    var hint = admission.hint
                    if (shouldResume) {
                        session.inbox.resume()
                        if (hint == QueueHint.PAUSED) hint = QueueHint.NONE
                    }
                    session.inbox.enqueue(content, answer, queueHint = hint, quote = quote) ?: return null
                    dispatchInbox(conversationId)
                    if (hint == admission.hint) admission else admission.copy(hint = hint)
                }
            }
        }
    }

    /**
     * MOD r18: 排队消息的「立即发送 / 改为插话」。
     * 当前可接纳且是纯文本时转为 steer 尽快生效；压缩/收尾/附件等原因不可接纳时移到队首并写明原因；
     * 空闲或暂停（用户主动点击视为恢复）时直接移到队首立即派发。
     */
    fun sendQueuedMessageNow(conversationId: Uuid, messageId: Uuid) {
        val session = sessionManager.get(conversationId) ?: return
        synchronized(session) {
            val message = session.inbox.state.value.messages.find { it.id == messageId } ?: return
            if (message.isEditing) return
            val phase = session.inputPhase()
            when (val admission = session.admitInput(message.parts, message.answer, phase, message.quote)) {
                is InputAdmissionDecision.Reject -> return
                is InputAdmissionDecision.Steer -> {
                    if (message.assistantOwned || message.reply != null) {
                        session.inbox.moveMessageToHead(message.id)
                        session.inbox.setQueueHint(message.id, QueueHint.VOICE_TURN_REQUIRED)
                        return
                    }
                    val removed = session.inbox.remove(message.id) as? QueuedMessage ?: return
                    if (phase == InputPhase.AwaitingApproval) {
                        acceptApprovalSteerLocked(session, admission)
                    } else {
                        session.inbox.enqueueSteer(admission.text, admission.timing, admission.quote)
                    }
                    cleanupQueuedAttachments(removed)
                }
                is InputAdmissionDecision.Queue -> {
                    session.inbox.moveMessageToHead(message.id)
                    if (phase == InputPhase.Idle || phase == InputPhase.Paused) {
                        if (session.inbox.state.value.paused) session.inbox.resume()
                        session.inbox.setQueueHint(message.id, QueueHint.NONE)
                        dispatchInbox(conversationId)
                    } else {
                        session.inbox.setQueueHint(message.id, admission.hint)
                    }
                }
            }
        }
    }

    internal fun checkVoiceAdmission(conversationId: Uuid) {
        sessionManager.getOrCreate(conversationId).checkVoiceAdmission(context::getString)
    }

    /** Enqueue immediately; the result belongs to this item even after edits or later turns. */
    fun enqueueVoiceMessage(conversationId: Uuid, text: String): Deferred<String?> =
        enqueueVoiceMessage(conversationId, listOf(UIMessagePart.Text(text)), assistantOwned = false).completion

    internal fun enqueueVoiceMessage(
        conversationId: Uuid,
        parts: List<UIMessagePart>,
        assistantOwned: Boolean = true,
        trace: AssistantStageLatencyLogger.Turn? = null,
        spokenVoice: Boolean = true,
    ): VoiceTurnHandle {
        val session = sessionManager.getOrCreate(conversationId)
        return synchronized(session) {
            check(!parts.isEmptyInputMessage()) { context.getString(R.string.chat_page_voice_empty) }
            // Check again under the dispatch lock: preparing a shared frame may have suspended.
            session.checkVoiceAdmission(context::getString)
            val phase = session.inputPhase()
            val admission = decideInputAdmission(parts, answer = true, phase)
            check(admission !is InputAdmissionDecision.Reject) { context.getString(R.string.chat_page_voice_empty) }
            // MOD r18: 语音需要独立回复节点，不能直接转成当前 run 的 Notice；仍明确走统一相位，
            // 并在排队项上展示原因，避免静默降级。
            val hint = when (phase) {
                InputPhase.Compressing -> QueueHint.COMPRESSING
                InputPhase.TerminalCommitting -> QueueHint.TERMINAL_COMMITTING
                InputPhase.Streaming, InputPhase.ToolExecuting -> QueueHint.VOICE_TURN_REQUIRED
                InputPhase.Paused, InputPhase.Idle -> QueueHint.NONE
                InputPhase.AwaitingApproval -> QueueHint.VOICE_TURN_REQUIRED
            }
            if (session.inbox.state.value.messages.isEmpty()) session.inbox.resume()
            val handle = session.enqueueVoiceTurn(parts, assistantOwned, queueHint = hint, spokenVoice = spokenVoice)
            trace?.enqueued(handle.turnId) // Publish the binding before dispatch can start the agent.
            dispatchInbox(conversationId)
            handle
        }
    }

    /**
     * 放入一条运行时通知，例如后台命令结束。
     * 正在生成时这一轮在下一步请求模型前取走；空闲时主动开一轮，不用等用户再发消息。
     */
    fun postNotice(
        conversationId: Uuid,
        key: String,
        notice: UIMessagePart.Notice,
        wakeWhenPaused: Boolean = false,
    ) {
        sessionManager.getOrCreate(conversationId).inbox.post(key, notice, wakeWhenPaused)
        dispatchInbox(conversationId)
    }

    /**
     * #25: 宿主/提醒/后台发带原生卡片的 Notice。
     * [text] 是发给模型与降级展示的摘要；卡片进入聊天后由 ChatMessageNotices 渲染，
     * 送达时发一条系统通知摘要并可深链定位到这条消息。AI 对话内 show_card 不走此入口。
     */
    fun postCard(
        conversationId: Uuid,
        key: String,
        title: String,
        card: RikkaCard,
        text: String = card.toPlainTextSummary(),
        wakeWhenPaused: Boolean = false,
        metadata: JsonObject? = null,
        replaceNotificationId: Int? = null,
    ) {
        val noticeMetadata = buildJsonObject {
            metadata?.forEach { (name, value) -> put(name, value) }
            if (metadata == null) put("card_notice", "true")
            replaceNotificationId?.let { put("replace_notification_id", it) }
        }
        postNotice(
            conversationId = conversationId,
            key = key,
            notice = UIMessagePart.Notice(
                title = title,
                text = text,
                card = card,
                metadata = noticeMetadata,
            ),
            wakeWhenPaused = wakeWhenPaused,
        )
    }

    /**
     * MOD r17: 陪看结束后把总结作为一条助手消息直接写进对话（不触发新一轮模型生成）。
     * 会话不存在时按当前助手新建，首次写入同时补上标题。
     */
    suspend fun appendCompanionSummary(
        conversationId: Uuid,
        text: String,
        title: String = "AI 陪看",
    ) {
        if (text.isBlank()) return
        withLoadedSession(conversationId) { session ->
            session.update { conversation ->
                val summary = UIMessage.assistant(text).let { it.copy(finishedAt = it.createdAt) }
                conversation.copy(
                    title = conversation.title.ifBlank { title },
                    messageNodes = conversation.messageNodes + summary.toMessageNode(),
                    updateAt = Instant.now(),
                )
            }
            session.flush()
        }
    }

    /**
     * MOD r18.6: 组合键小窗使用的固定会话；不存在时按当前助手创建，标题为空时补成 [title]。
     * 已存在的用户对话不会被改名；已固定会话配置时同步所属助手最新的 workspaceId 与 enabledSkills。
     */
    suspend fun ensureFloatingWakeConversation(conversationId: Uuid, title: String) {
        val settings = settingsStore.awaitLoaded()
        withLoadedSession(conversationId) { session ->
            val current = session.state.value
            val updated = current.syncFloatingWakeConversation(
                title = title,
                storedAssistant = settings.getStoredAssistantOf(current),
            )
            if (updated != current) {
                session.update { conv ->
                    conv.syncFloatingWakeConversation(
                        title = title,
                        storedAssistant = settings.getStoredAssistantOf(conv),
                    )
                }
                session.flush()
            }
        }
    }

    /** 会话空闲时从收件箱开始下一轮：先发用户输入，只剩通知时单独开一轮 */
    private fun dispatchInbox(conversationId: Uuid): Job? {
        val session = sessionManager.get(conversationId) ?: return null
        synchronized(session) {
            if (!session.canStartNextTurn) return null
            return when (val next = session.inbox.takeNext() ?: return null) {
                is InboxTurn.Message -> {
                    session.submittingMessage = next.message
                    sendQueuedMessage(session, next.message)
                }

                InboxTurn.Notices -> sendQueuedNotices(session)
            }
        }
    }

    private fun sendQueuedMessage(session: ConversationSession, queued: QueuedMessage): Job {
        val conversationId = session.id
        // 新消息开始初始化前就清掉旧回复，初始化失败或任务启动前取消也不能留下旧预览。
        session.replyMessageId.value = null
        val job = launchGenerationJob(
            conversationId = conversationId,
            keepAliveInBackground = queued.answer,
        ) {
            try {
                ensureInitialized(session)
                finishInterruptedPendingTools(session)

                val assistant = settingsStore.awaitLoaded().getStoredAssistantOf(session.state.value)
                var processedContent = queued.parts.replaceUserRegexes(assistant)

                // MOD r38: `/tools all` / `/tools <server>` 在请求构造前本地拦截，命令本身不发给模型、不写持久设置。
                val commandText = processedContent
                    .filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n") { it.text }
                val parsedToolCommand = ToolCommandParser.parse(commandText)
                if (parsedToolCommand != null) {
                    val command = parsedToolCommand.command
                    processedContent = buildList {
                        if (parsedToolCommand.remainder.isNotBlank()) {
                            add(UIMessagePart.Text(parsedToolCommand.remainder))
                        }
                        addAll(processedContent.filterNot { it is UIMessagePart.Text })
                    }
                    val hasContent = processedContent.any { part ->
                        part !is UIMessagePart.Text || part.text.isNotBlank()
                    }
                    if (!hasContent && queued.quote?.isEmpty != false) {
                        nextTurnTools.register(conversationId, command)
                        val targetLabel = when (command) {
                            ExplicitToolCommand.All -> "全量工具"
                            is ExplicitToolCommand.Server -> "MCP server ${command.name} 的全部工具"
                        }
                        val ack = UIMessage(
                            role = MessageRole.ASSISTANT,
                            parts = listOf(UIMessagePart.Text("已为下一轮启用${targetLabel}，仅下一轮生效。")),
                        )
                        session.update { it.copy(messageNodes = it.messageNodes + ack.toMessageNode()) }
                        session.flush()
                        session.submittingMessage = null
                        session.deliverTurnResult(
                            queued,
                            TurnResult.Finished(AgentFinishReason.Completed),
                            _generationDoneFlow,
                        )
                        return@launchGenerationJob
                    }
                }

                // 等待中的通知存成用户消息之前的节点：写进回复的话，重新生成时就丢了。
                // 不回复时留在收件箱，这一轮结束后单独开一轮
                val notices = if (queued.answer) session.inbox.takeNotices() else emptyList()
                if (notices.any { it.isMorningBriefNotice() }) session.pendingMorningCompanion = true
                // MOD r14: 上次任务被手动暂停，这句“继续/接着做”把断点提示放在用户消息之前
                val resumeNotice = if (queued.answer) buildResumeNotice(session, processedContent) else null
                session.update {
                    it.copy(
                        messageNodes = it.messageNodes +
                            listOfNotNull(
                                notices.takeIf { n -> n.isNotEmpty() }?.toNoticeNode(),
                                resumeNotice?.let { notice ->
                                    UIMessage(
                                        role = MessageRole.USER,
                                        parts = listOf(notice)
                                    ).toMessageNode()
                                },
                            ) +
                            UIMessage(
                                role = MessageRole.USER,
                                id = queued.id,
                                parts = processedContent,
                                quote = queued.quote,
                            ).toMessageNode(),
                    )
                }
                val saved = session.flush()
                session.submittingMessage = null

                // Notices, queued turns or compression can move the window after admission.
                if (queued.answer && queued.quote != null && processedContent.isEmptyInputMessage()) {
                    val limit = settingsStore.settingsFlow.value.getAssistantOf(saved).contextMessageLimit
                    check(queued.quote.isVisibleIn(saved.currentMessages, limit)) {
                        context.getString(R.string.chat_quote_unavailable_context)
                    }
                }
                val hasOverride = nextTurnTools.bind(conversationId, queued, parsedToolCommand?.command)
                val localReply = if (notices.isEmpty() && resumeNotice == null) {
                    session.tryRelativeAlarmTurn(
                        queued, assistant, hasToolOverride = hasOverride, launcher = systemClockLauncher(context),
                    )
                } else null
                val result = when {
                    !queued.answer -> null
                    localReply == null -> runTurn(session)
                    else -> {
                        val sender = assistant.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
                        appEventBus.tryEmit(AppEvent.ChatGenerationUpdate(conversationId, localReply, sender))
                        appEventBus.emit(AppEvent.ChatGenerationEnded(conversationId, sender, localReply.toText().take(50)))
                        TurnResult.Finished(AgentFinishReason.Completed)
                    }
                }

                if (!queued.assistantOwned && queued.reply != null && result is TurnResult.Finished &&
                    result.reason is AgentFinishReason.AwaitingApproval
                ) {
                    // The chat-page voice observer has no wake overlay to manage approvals.
                    val message = context.getString(R.string.chat_page_voice_tool_approval)
                    queued.reply.completeExceptionally(IllegalStateException(message))
                } else {
                    session.deliverTurnResult(queued, result, _generationDoneFlow)
                }
            } catch (e: Exception) {
                queued.reply?.completeExceptionally(e)
                RedactedLog.w(TAG, "Send message failed", e)
                reportFailure(session, e, R.string.error_title_send_message)
            }
        }
        session.watchSubmission(job, queued, ::cleanupQueuedAttachments)
        session.setJob(job, message = queued)
        return job
    }

    /** 只有通知在等时开的一轮：通知存成一个 user 节点，模型的回复是它的下一个节点 */
    private fun sendQueuedNotices(session: ConversationSession): Job {
        val conversationId = session.id
        session.replyMessageId.value = null
        val job = launchGenerationJob(conversationId = conversationId) {
            try {
                // 通知来自已经开始过的会话；会话刚被删除时不能重新创建
                session.initialize(
                    load = { loadConversation(conversationId) },
                    create = { throw NotFoundException("Conversation not found") },
                )
                // 加载前不知道是否在等审批；审批后执行完工具，这一轮会自己取走通知
                if (session.state.value.isAwaitingToolApproval) return@launchGenerationJob
                val notices = session.inbox.takeNotices()
                if (notices.isEmpty()) return@launchGenerationJob
                if (notices.any { it.isMorningBriefNotice() }) session.pendingMorningCompanion = true
                // 存成 user 节点：重新生成和分支都和普通消息一样
                val noticeNode = notices.toNoticeNode()
                session.update { it.copy(messageNodes = it.messageNodes + noticeNode) }
                session.flush()
                // #25: 带卡片 Notice 在消息落库后发系统通知摘要，messageId 用于点击直达卡片所在消息
                notices.forEach { notice ->
                    val card = notice.card
                    if (card != null) {
                        postCardSummaryNotification(
                            conversationId = conversationId,
                            messageId = noticeNode.id,
                            title = notice.title,
                            summary = card.toNotificationSummary(),
                            replaceNotificationId = notice.metadata
                                ?.get("replace_notification_id")
                                ?.jsonPrimitive
                                ?.intOrNull,
                        )
                    }
                }
                runTurn(session)
                _generationDoneFlow.emit(conversationId)
            } catch (e: NotFoundException) {
                Log.w(TAG, "sendQueuedNotices: conversation $conversationId not found, dropping notices")
                session.inbox.takeNotices()
            } catch (e: Exception) {
                reportFailure(session, e, R.string.error_title_generation)
            }
        }
        session.setJob(job)
        return job
    }

    private fun List<UIMessagePart.Notice>.toNoticeNode() =
        UIMessage(role = MessageRole.USER, parts = this).toMessageNode()

    /** #25: 宿主/提醒/后台带卡片 Notice 的系统通知摘要，点击直达具体卡片消息 */
    private fun postCardSummaryNotification(
        conversationId: Uuid,
        messageId: Uuid,
        title: String,
        summary: String,
        replaceNotificationId: Int? = null,
    ) {
        val notificationId = 40_000 + (messageId.toString().hashCode() and 0x3FFF)
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            conversationIntent(context, conversationId.toString(), messageId.toString()),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val posted = context.sendNotification(
            channelId = CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
            notificationId = notificationId,
        ) {
            this.title = title
            content = summary
            autoCancel = true
            useDefaults = true
            useBigTextStyle = true
            category = NotificationCompat.CATEGORY_MESSAGE
            contentIntent = pendingIntent
        }
        if (posted && replaceNotificationId != null) {
            NotificationUtil.cancel(context, replaceNotificationId)
        }
    }

    private fun UIMessagePart.Notice.isMorningBriefNotice(): Boolean =
        metadata?.get("morning_brief")?.jsonPrimitive?.contentOrNull == "true"

    /**
     * MOD r14: 上一次任务是手动停止的（末尾有一条带 paused_task 标记的“任务已暂停”通知），
     * 用户这次消息里说“继续/接着做”时，在用户消息前插一条明确的续跑指令。
     */
    private fun buildResumeNotice(session: ConversationSession, content: List<UIMessagePart>): UIMessagePart.Notice? {
        val text = content.filterIsInstance<UIMessagePart.Text>().joinToString(" ").trim()
        if (text.isEmpty() || !ResumeCommandRegex.containsMatchIn(text)) return null
        val messages = session.state.value.currentMessages
        val paused = messages.asReversed()
            .firstOrNull { it.role == MessageRole.ASSISTANT }
            ?.parts
            ?.filterIsInstance<UIMessagePart.Notice>()
            ?.any { it.metadata?.get("paused_task")?.jsonPrimitive?.contentOrNull == "true" } == true
        if (!paused) return null
        return UIMessagePart.Notice(
            title = "续跑检查点",
            text = "用户要你接着上次暂停的任务继续。请先重新读取当前屏幕/已执行工具结果确认状态，" +
                "从未完成处接着做，不要重复已经完成的步骤；上次中断时结果不确定的操作要先核实，再决定是否重新执行。" +
                "如果用户在这句话里补充了新要求，以新要求为准。",
            metadata = buildJsonObject { put("resume_task", "true") },
        )
    }

    /** MOD r14: 手动停止时在会话末尾留一个可续跑的断点卡片，不要求模型额外调用，立即落库 */
    private suspend fun appendPausedCheckpoint(session: ConversationSession) {
        if (!session.isInitialized) return
        val messages = session.state.value.currentMessages
        val lastUserText = messages.lastOrNull { it.role == MessageRole.USER && !it.isNoticeOnly }
            ?.toText()?.trim()?.take(400).orEmpty()
        val lastAssistant = messages.lastOrNull { it.role == MessageRole.ASSISTANT }
        val toolNames = lastAssistant?.getTools()?.map { it.toolName }?.distinct()?.take(12).orEmpty()
        val text = buildString {
            if (lastUserText.isNotBlank()) appendLine("上次请求：$lastUserText")
            if (toolNames.isNotEmpty()) appendLine("本轮尝试过的工具：${toolNames.joinToString("、")}")
            append("任务已手动暂停。直接回复“继续”或补充新的要求，我会先核对当前屏幕，再从断点接着做，不重走已完成的步骤。")
        }
        val notice = UIMessagePart.Notice(
            title = "任务已暂停 · 可续跑",
            text = text,
            metadata = buildJsonObject { put("paused_task", "true") },
        )
        session.update {
            it.copy(messageNodes =
                it.messageNodes + UIMessage(role = MessageRole.ASSISTANT, parts = listOf(notice)).toMessageNode())
        }
        session.flush()
    }

    // 发送、重新生成和审批失败时报告错误并暂停队列，排队的消息等用户处理完再继续
    private fun reportFailure(session: ConversationSession, error: Exception, @StringRes title: Int) {
        if (error is CancellationException) throw error
        session.inbox.pause()
        addError(error, session.id, title = context.getString(title))
    }

    // ---- 重新生成消息 ----

    /**
     * 重新生成用户消息时去掉它之后的节点再回复；重新生成助手消息时在它的节点上新开一个分支。
     * 会话已加载且没法重新生成时只报告错误，不取消正在进行的生成，也不改会话和收件箱
     */
    fun regenerateAtMessage(conversationId: Uuid, messageId: Uuid) {
        val loaded = sessionManager.get(conversationId)?.takeIf { it.isInitialized }?.state?.value
        if (loaded != null && !loaded.canRegenerate(messageId)) {
            addError(
                IllegalStateException(NO_REGENERATION_INPUT),
                conversationId,
                title = context.getString(R.string.error_title_regenerate_message),
            )
            return
        }
        val session = sessionManager.getOrCreate(conversationId)
        synchronized(session) {
            val previousJob = session.getJob()
            val job = launchGenerationJob(conversationId = conversationId) {
                try {
                    previousJob?.join()
                    session.replyMessageId.value = null
                    ensureInitialized(session)
                    val node = session.state.value.getMessageNodeByMessageId(messageId)
                        ?: return@launchGenerationJob

                    if (node.role == MessageRole.USER) {
                        session.tryUpdate { conversation ->
                            val index = conversation.messageNodes.indexOfFirst { it.id == node.id }
                            // 查找之后这条消息被删掉了
                            if (index == -1) return@tryUpdate null
                            conversation.copy(messageNodes = conversation.messageNodes.take(index + 1))
                        } ?: return@launchGenerationJob
                        session.flush()
                        runTurn(session)
                    } else {
                        runTurn(session, regenerateNodeId = node.id)
                    }

                    _generationDoneFlow.emit(conversationId)
                } catch (e: Exception) {
                    reportFailure(session, e, R.string.error_title_regenerate_message)
                }
            }

            session.setJob(job)
        }
    }

    // ---- 处理工具调用审批 ----

    fun handleToolApproval(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String = "",
        answer: String? = null,
        fromVoiceOverlay: Boolean = false,
    ) {
        val session = sessionManager.getOrCreate(conversationId)
        val decision = when {
            answer != null -> ToolApprovalState.Answered(answer)
            approved -> ToolApprovalState.Approved
            else -> ToolApprovalState.Denied(reason)
        }
        session.launchToolApproval(
            toolCallId, decision, _generationDoneFlow,
            hideFromFloatingOverlay = fromVoiceOverlay,
            createJob = { keepAlive, block -> launchGenerationJob(conversationId, keepAlive, block = block) },
            initialize = { ensureInitialized(session) },
            continueTurn = { runTurn(session) },
            onFailure = { reportFailure(session, it, R.string.error_title_tool_approval) },
        )
    }

    // ---- 生成回复 ----

    /**
     * 生成一轮回复：请求模型、执行工具，直到模型不再调用工具、有工具需要审批或达到步数上限。
     *
     * 默认接着当前分支的末尾回复；[regenerateNodeId] 不为空时只发送这个节点之前的消息，回复作为它的新分支。
     * 发送的最后一条是助手消息时从它继续（比如审批之后），回复写回那条消息。
     * 开了自动压缩时，工具执行完发现上下文占用达到阈值就在这里压缩，之后的步骤写进检查点后面新的一条回复。
     * 失败时报告错误、暂停消息队列并返回 [TurnResult.Failed]；取消时直接抛出。
     */
    private suspend fun runTurn(
        session: ConversationSession,
        regenerateNodeId: Uuid? = null,
    ): TurnResult {
        val conversationId = session.id
        val generationJob = currentCoroutineContext().job
        // MOD r18: 新一轮开始前清掉上一轮遗留的语音气泡标记
        me.rerere.rikkahub.data.ai.tools.local.VoiceMessageRequests.clear(conversationId)
        // 先清理上一轮状态；确定历史后，仅为真正的续写恢复消息 ID。
        session.replyMessageId.value = null
        // 生成开始前失败时通知只用来取消 Live Update，用不到发送者名称
        var senderName = ""
        try {
            val settings = settingsStore.awaitLoaded()
            // 清掉上一轮的建议；没法继续执行的工具调用发给模型会被拒绝，先去掉。
            // 重新生成时只清理要发给模型的节点，被重新生成的节点保持原样，旧回复留作分支
            val conversation = session.update { latest ->
                val untilNode = regenerateNodeId
                    ?.let { nodeId -> latest.messageNodes.indexOfFirst { it.id == nodeId } }
                    ?.takeIf { it != -1 }
                    ?: latest.messageNodes.size
                latest.copy(chatSuggestions = emptyList()).withoutUnresumableToolCalls(untilNode)
            }

            var target = replyTargetOf(conversation, regenerateNodeId)
            // 接着上一条助手消息写时就是它，否则等第一次输出。要在 createContext 之前换掉，
            // 它会挂起也可能失败，期间或失败后不能还指着上一轮的回复
            session.replyMessageId.value = target.continuedMessageId
            // 中途压缩把检查点插在回复之后；重新生成较早的消息时后面还有别的节点，不压缩
            val canCompress = regenerateNodeId == null || conversation.messageNodes.lastOrNull()?.id == regenerateNodeId

            val input = session.assistantInputFor(target.history)
            val turn = requestFactory.createContext(
                settings, conversation, isVoiceTurn = input?.spokenVoice == true,
                history = target.history, allowShortText = input == null,
            )
            turn.trace = session.assistantTurn?.let { AssistantStageLatencyLogger.shared.find(it.id) }
            senderName = if (turn.assistant.useAssistantAvatar) {
                turn.assistant.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
            } else {
                turn.model.displayName
            }
            warnIfToolsUnavailable(turn, conversationId)

            var finishReason: AgentFinishReason? = null
            // 上一段是压缩后新开的；摘要加系统提示词本身就超过阈值时再压也没用，这一轮不再压缩
            var afterCompression = false
            var compressionUseless = false
            var lastCheckpoint = TimeSource.Monotonic.markNow()
            var lastReplyNodeId: Uuid? = null
            try {
                while (true) {
                    val replyNodeId = target.nodeId
                    lastReplyNodeId = replyNodeId
                    val freshReply = afterCompression
                    val (request, hooks) = requestFactory.createAgent(
                        turn = turn,
                        messages = target.history,
                        messageId = target.replyMessageId,
                        processingStatus = session.processingStatus,
                        takePendingParts = { session.inbox.takeSteers() + session.inbox.takeNotices() },
                        // MOD r18: StateFlow 状态等待，订阅前到达的插话也不会丢
                        awaitRedirect = { session.inbox.awaitSteer() },
                        hasPendingInput = { session.inbox.hasSteers() },
                        // MOD r18: AgentLoop 返回终态前原子关闭接收入口，未消费插话转队首下一轮
                        sealPendingInput = {
                            synchronized(session) {
                                session.closeSteerGate()
                                session.inbox.promoteSteersToQueue()
                            }
                        },
                        pauseAfterTools = pause@{ message ->
                            if (!canCompress || compressionUseless) return@pause false
                            // 同一条回复只试一次，压缩失败后接着它写时不再重试
                            if (message.id == session.autoCompressedReplyId) return@pause false
                            if (!reachesAutoCompressThreshold(turn.model, message.contextTokens())) return@pause false
                            if (freshReply && (message.stepCount ?: 0) <= 1) {
                                compressionUseless = true
                                return@pause false
                            }
                            true
                        },
                    )
                    finishReason = null
                    // r13: 流式文本分片合并到 ~20Hz 再推给会话/界面，避免每个 SSE 分片都触发整页重组和 Markdown 重排。
                    // 模型上下文仍在 AgentLoop 内部按全部内容累积；工具开始/结束等非文本更新立即生效，结束时一定冲刷最后一条。
                    var pendingStreamUpdate: UIMessage? = null
                    var lastUiUpdateAt = 0L
                    suspend fun applyMessageUpdate(message: UIMessage) {
                        // 生成过程中只有网络重试的提示会留着，收到新内容说明重试已经成功
                        session.processingStatus.value = null
                        session.publishReply(generationJob, replyNodeId, message)
                        // 通知等边缘副作用由 ChatNotificationManager 消费；
                        // tryEmit 不挂起，事件丢失只影响单次通知更新，不能反压生成链
                        appEventBus.tryEmit(
                            AppEvent.ChatGenerationUpdate(conversationId, message, senderName)
                        )
                        // 平时等这一轮结束才落库，中途进程崩溃或被杀时整轮的操作都没了 (#2377)。
                        // 工具执行完是完整的一步，只在这里存，不会把生成到一半的内容写进库
                        if (message.endsWithExecutedTool() &&
                            lastCheckpoint.elapsedNow() >= TurnCheckpointInterval
                        ) {
                            lastCheckpoint = TimeSource.Monotonic.markNow()
                            saveTurnCheckpoint(session)
                        }
                    }
                    suspend fun flushPendingStreamUpdate() {
                        val message = pendingStreamUpdate ?: return
                        pendingStreamUpdate = null
                        applyMessageUpdate(message)
                    }
                    try {
                        runAgent(request, hooks).flowOn(Dispatchers.IO).collect { event ->
                            when (event) {
                                is AgentEvent.MessageUpdated -> {
                                    val isStreamingText = event.message.parts.lastOrNull().let { part ->
                                        part is UIMessagePart.Text || part is UIMessagePart.Reasoning
                                    }
                                    val now = android.os.SystemClock.uptimeMillis()
                                    if (!isStreamingText || lastUiUpdateAt == 0L ||
                                        now - lastUiUpdateAt >= STREAM_UI_MIN_INTERVAL_MS
                                    ) {
                                        pendingStreamUpdate = null
                                        applyMessageUpdate(event.message)
                                        lastUiUpdateAt = now
                                    } else {
                                        pendingStreamUpdate = event.message
                                    }
                                }

                                is AgentEvent.Retrying -> {
                                    flushPendingStreamUpdate()
                                    logRetry(event.attempt)
                                    session.processingStatus.value = retryStatus(event.attempt)
                                }

                                is AgentEvent.Finished -> {
                                    flushPendingStreamUpdate()
                                    Log.i(TAG, "runTurn: finished (${event.reason})")
                                    finishReason = event.reason
                                }
                            }
                        }
                    } finally {
                        withContext(NonCancellable) { flushPendingStreamUpdate() }
                    }
                    if (finishReason != AgentFinishReason.Paused) break

                    afterCompression = compressMidTurn(session, turn)
                    // 压缩成功：检查点在末尾，新开一条回复；失败：接着刚才那条回复写
                    target = replyTargetOf(session.state.value, regenerateNodeId = null)
                    session.replyMessageId.value = target.continuedMessageId
                }
                // MOD r18: 模型调用 send_voice_message 后，本轮回复完成时把回复文字合成 TTS 并附成语音气泡
                if (finishReason == AgentFinishReason.Completed &&
                    me.rerere.rikkahub.data.ai.tools.local.VoiceMessageRequests.consume(conversationId)
                ) {
                    val replyNode = lastReplyNodeId
                    if (replyNode != null) {
                        session.processingStatus.value = "正在合成语音消息…"
                        try {
                            val attached = CompanionContent.attachVoiceBubble(
                                ttsManager = ttsManager,
                                settings = settings,
                                filesManager = filesManager,
                                session = session,
                                replyNodeId = replyNode,
                            )
                            if (!attached) Log.w(TAG, "attachVoiceBubble returned false")
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            RedactedLog.w(TAG, "attachVoiceBubble failed", e)
                        } finally {
                            session.processingStatus.value = null
                        }
                    }
                }
                // MOD r14: 早安简报正文生成完后，附上 TTS 语音；偶尔再附一张日常照片
                if (finishReason == AgentFinishReason.Completed && session.pendingMorningCompanion) {
                    session.pendingMorningCompanion = false
                    val replyNode = lastReplyNodeId
                    if (replyNode != null) {
                        session.processingStatus.value = "正在准备早安语音…"
                        try {
                            CompanionContent.attachMorningVoice(
                                ttsManager = ttsManager,
                                settings = settings,
                                filesManager = filesManager,
                                session = session,
                                replyNodeId = replyNode,
                            )
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            RedactedLog.w(TAG, "attachMorningVoice failed", e)
                        }
                        session.processingStatus.value = "正在记录今天的日常…"
                        try {
                            CompanionContent.maybeAppendDailyPhoto(
                                context = context,
                                providerManager = providerManager,
                                settings = settings,
                                filesManager = filesManager,
                                session = session,
                            )
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            RedactedLog.w(TAG, "maybeAppendDailyPhoto failed", e)
                        }
                        session.processingStatus.value = null
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    session.pendingMorningCompanion = false
                    me.rerere.rikkahub.data.ai.tools.local.VoiceMessageRequests.clear(conversationId)
                    session.processingStatus.value = null
                    // 可能被取消了，或者意外结束，兜底保存
                    val finished = session.finishGeneration()
                    // MOD r6: 一轮结束（含取消）自动销毁后台虚拟屏，不跨任务保留
                    // r41 #8: 销毁会做 binder/节点读取，挪到 IO 线程避免阻塞主线程并在主线程等自身窗口死锁
                    withContext(Dispatchers.IO) {
                        runCatching {
                            org.koin.java.KoinJavaComponent.getKoin()
                                .get<me.rerere.rikkahub.vscreen.VirtualScreenManager>().autoDestroy()
                        }
                    }
                    // 生成结束：取消 Live Update 通知，后台时发送完成通知
                    appEventBus.emit(
                        AppEvent.ChatGenerationEnded(
                            conversationId = conversationId,
                            senderName = senderName,
                            contentPreview = finished.currentMessages.lastOrNull()
                                ?.toText()?.take(50)?.trim() ?: "",
                        )
                    )
                }
            }

            val reason = checkNotNull(finishReason)
            // 等待审批时这一轮还没结束，标题、建议和记忆整理等审批之后再做
            if (reason !is AgentFinishReason.AwaitingApproval) {
                recordToolTurnOutcome(turn, session.state.value)
                sessionManager.launchWithSession(conversationId) { generateTitle(conversationId) }
                sessionManager.launchWithSession(conversationId) { generateSuggestion(conversationId) }
                if (turn.assistant.enableMemory) memoryConsolidationScheduler.onTurnFinished(session.state.value)
            }
            return TurnResult.Finished(reason)
        } catch (e: CancellationException) {
            appEventBus.tryEmit(AppEvent.ChatGenerationEnded(conversationId, senderName, null))
            throw e
        } catch (e: InvalidMcpServerNamesException) {
            session.inbox.pause()
            val failure = IllegalStateException(
                context.getString(R.string.error_mcp_invalid_server_name, e.names.joinToString(", "))
            )
            addError(failure, conversationId)
            return TurnResult.Failed(failure)
        } catch (e: Exception) {
            // 兜底取消 Live Update 通知（生成开始前失败时上面的 finally 不会执行）
            appEventBus.tryEmit(AppEvent.ChatGenerationEnded(conversationId, senderName, null))
            session.inbox.pause()
            RedactedLog.w(TAG, "Generation failed", e)
            addError(e, conversationId, title = context.getString(R.string.error_title_generation))
            Logging.log(TAG, "runTurn: $e")
            Logging.log(TAG, e.stackTraceToString())
            return TurnResult.Failed(e)
        } catch (e: OutOfMemoryError) {
            // 组装请求体时一次性分配上百 MB（多张大图的 base64）会 OOM。它不是 Exception，
            // 不接住就只会落到 AppScope 打日志，界面看不到任何错误 (#2365)。
            // 抛出后那块大分配已随栈展开释放，可以继续运行
            appEventBus.tryEmit(AppEvent.ChatGenerationEnded(conversationId, senderName, null))
            session.inbox.pause()
            RedactedLog.e(TAG, "runTurn: out of memory", e)
            Logging.log(TAG, "runTurn: $e")
            val failure = IllegalStateException(
                "Out of memory while building the request. The conversation likely contains too many " +
                    "or too large images; remove some of them or start a new conversation.",
                e,
            )
            addError(failure, conversationId, title = context.getString(R.string.error_title_generation))
            return TurnResult.Failed(failure)
        }
    }

    // 中途落库只是多一层保险，失败了不影响这一轮继续，结束时还会再存一次
    private suspend fun saveTurnCheckpoint(session: ConversationSession) {
        try {
            session.flush()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            RedactedLog.w(TAG, "Failed to save turn checkpoint for ${session.id}", e)
        }
    }

    /** R38：一轮结束时把最终助手消息里的未知工具/参数错误/缺工具文本并入本轮 miss，再更新连续计数。 */
    private fun recordToolTurnOutcome(turn: ChatTurnContext, conversation: Conversation) {
        val conversationKey = turn.conversationId.toString()
        val userMessageId = turn.routingSnapshot.userMessageId
        val assistant = conversation.currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT }
        if (assistant != null) {
            val text = assistant.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
            val calls = assistant.parts.filterIsInstance<UIMessagePart.Tool>().map { tool ->
                val output = tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                tool.toolName to output.ifBlank { null }
            }
            val classification = ToolRouterMissClassifier.classify(
                assistantText = text,
                toolCalls = calls,
                selectedNames = turn.toolSet.declaredNames,
                availableNames = turn.allTools.map { it.name }.toSet(),
                unavailableNames = turn.unavailableToolNames,
            )
            toolSelectionState.markTurnMiss(conversationKey, userMessageId, classification.kinds)
        }
        toolSelectionState.recordTurnOutcome(
            conversationId = conversationKey,
            userMessageId = userMessageId,
            mode = turn.toolSelection.mode,
            missCounted = toolSelectionState.hasCountedMiss(conversationKey, userMessageId),
            hadMiss = toolSelectionState.hasAnyMiss(conversationKey, userMessageId),
            truncatedDomainCount = turn.toolSelection.truncatedDomains.size,
        )
    }

    // 模型不支持工具调用时，搜索和 MCP 工具都不会生效，提醒一下
    private fun warnIfToolsUnavailable(turn: ChatTurnContext, conversationId: Uuid) {
        if (ModelAbility.TOOL in turn.model.abilities) return
        if (shouldUseExternalWebSearch(turn.assistant, turn.model) ||
            mcpManager.getAllAvailableTools(turn.assistant).isNotEmpty()
        ) {
            addError(
                IllegalStateException(context.getString(R.string.tools_warning)),
                conversationId,
                title = context.getString(R.string.error_title_tool_unavailable)
            )
        }
    }

    private fun logRetry(attempt: RetryAttempt) {
        RedactedLog.w(
            TAG,
            "Provider connection failed, retrying in ${attempt.delay} (${attempt.retry}/${attempt.maxRetries})",
            attempt.cause,
        )
    }

    private fun retryStatus(attempt: RetryAttempt): String {
        val reason = when (attempt.cause) {
            is UnknownHostException -> R.string.chat_generation_network_unknown_host
            is SocketTimeoutException -> R.string.chat_generation_network_timeout
            is ConnectException, is NoRouteToHostException -> R.string.chat_generation_network_unreachable
            else -> R.string.chat_generation_network_disconnected
        }
        return context.getString(
            R.string.chat_generation_network_retrying,
            context.getString(reason),
            attempt.retry,
            attempt.maxRetries,
        )
    }

    private suspend fun finishInterruptedPendingTools(session: ConversationSession) {
        session.tryUpdate { it.cancelInterruptedTools() }
        session.flush()
    }

    // ---- 生成标题 ----

    suspend fun generateTitle(
        conversationId: Uuid,
        force: Boolean = false
    ): Unit = withContext(Dispatchers.IO) {
        withLoadedSession<Unit>(conversationId) { session ->
            val incarnation = session.incarnation
            val conversation = session.state.value
            if (!force && conversation.title.isNotBlank()) return@withLoadedSession

            val settings = settingsStore.awaitLoaded()
            // 关掉自动生成后只跳过对话结束时的自动调用，手动重新生成照常执行
            if (!force && !settings.enableAutoTitle) return@withLoadedSession

            runCatching {
                val title = metaGenerator.generateTitle(settings, conversation)
                // 只写标题这一列：这时可能已经在生成下一轮，不能把还没生成完的内容一起落库。
                // 生成期间会话被删除的话不写入
                session.updateMetadata(
                    transform = { it.copy(title = title) },
                    persist = { conversationRepo.updateTitle(conversationId, title) },
                    expectedIncarnation = incarnation,
                )
            }.onFailure {
                RedactedLog.w(TAG, "Generate title failed", it)
                addError(
                    error = it,
                    conversationId = conversationId,
                    title = context.getString(R.string.error_title_generate_title),
                    solution = ChatErrorSolution.CheckFastModelSettings,
                )
            }
        }
    }

    // ---- 生成建议 ----

    private suspend fun generateSuggestion(conversationId: Uuid): Unit = withContext(Dispatchers.IO) {
        sessionManager.withSession<Unit>(conversationId) { session ->
            runCatching {
                val settings = settingsStore.awaitLoaded()
                if (!settings.enableSuggestion) return@runCatching

                // 上一轮的建议在这一轮开始时已经清掉了
                ensureInitialized(session)
                val incarnation = session.incarnation
                val suggestions = metaGenerator.generateSuggestions(settings, session.state.value)
                    ?: return@runCatching

                // 只写建议这一列，理由同标题
                session.updateMetadata(
                    transform = { it.copy(chatSuggestions = suggestions) },
                    persist = { conversationRepo.updateChatSuggestions(conversationId, suggestions) },
                    expectedIncarnation = incarnation,
                )
            }.onFailure {
                RedactedLog.w(TAG, "Generate suggestions failed", it)
            }
        }
    }

    // ---- 压缩对话历史 ----

    /**
     * 开始把上一个检查点之后的消息压缩成摘要检查点，不等它完成。
     *
     * 压缩和生成一样在会话的任务槽里跑：聊天页显示压缩中，切换对话、离开页面都不影响，停止生成可以取消；
     * 失败报告到这个对话的错误里。返回失败只表示没能开始，比如正在生成。
     *
     * [keepRecentMessages] 为 0 时压缩全部消息，请求和上一轮对话前缀一致，缓存命中最好；
     * 大于 0 时最近的这些消息不参与压缩、留在检查点之后，对话已经超出模型上下文、整段发不出去时用来缩小压缩请求。
     */
    suspend fun compressConversation(
        conversationId: Uuid,
        additionalPrompt: String,
        keepRecentMessages: Int = 0,
    ): Result<Unit> = runCatching {
        withLoadedSession(conversationId) { session ->
            synchronized(session) {
                // 生成中的回复还没写完，压缩不到它，检查点也不能插到它前面。
                // 等审批时允许压缩：保留区可以把待审批的工具留在检查点之后
                check(session.getJob() == null) { context.getString(R.string.chat_page_compress_blocked_generating) }
                launchCompressionJob(
                    session = session,
                    additionalPrompt = additionalPrompt,
                    keepRecentMessages = keepRecentMessages,
                    clearSuggestions = true,
                ) { result ->
                    // 停止生成取消的不算失败，addError 会忽略
                    result.onFailure { e ->
                        addError(e, session.id, title = context.getString(R.string.error_title_compress_conversation))
                    }
                }
            }
        }
    }

    /**
     * 回复结束后上下文占用达到设置的比例时开一个任务自动压缩，返回这个任务；不需要压缩时返回 null。
     * 上一轮失败或被停止时队列是暂停的，这时不压缩，等用户恢复队列、下一轮结束后再看。
     */
    private fun launchAutoCompressIfNeeded(session: ConversationSession): Job? {
        synchronized(session) {
            val settings = settingsStore.settingsFlow.value
            if (!settings.enableAutoCompress || !session.isInitialized) return null
            if (!session.canStartNextTurn || session.inbox.state.value.paused) return null
            val conversation = session.state.value
            val reply = conversation.currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT } ?: return null
            if (reply.id == session.autoCompressedReplyId) return null
            // 已经压缩过的话检查点在回复之后，这里取到的是 null
            val model = settings.findModelById(reply.modelId) ?: settings.getChatModelOf(conversation) ?: return null
            if (!reachesAutoCompressThreshold(model, conversation.lastContextTokens())) return null

            session.autoCompressedReplyId = reply.id
            return launchCompressionJob(
                session = session,
                additionalPrompt = "",
                keepRecentMessages = 0,
                // 建议是这一轮刚生成的，自动压缩不清掉
                clearSuggestions = false,
            ) { result ->
                result.onFailure { e ->
                    RedactedLog.w(TAG, "Auto compression failed", e)
                    // 这一轮的回复已经完成，压缩失败不暂停队列；取消时 addError 会忽略
                    addError(e, session.id, title = context.getString(R.string.error_title_auto_compress))
                }
            }
        }
    }

    /**
     * 开一个压缩任务占住任务槽，调用方须持有会话锁并确认槽是空的。
     *
     * 和生成共用任务槽：期间界面显示加载中，新消息照常排队、压缩完再发，停止生成能取消它，
     * 重新生成会取消它，审批会排在它后面。[onResult] 恰好调用一次，取消时收到 CancellationException。
     * 失败只交给 [onResult]，任务本身正常结束，免得被当成生成失败暂停收件箱。
     */
    private fun launchCompressionJob(
        session: ConversationSession,
        additionalPrompt: String,
        keepRecentMessages: Int,
        clearSuggestions: Boolean,
        onResult: (Result<Unit>) -> Unit,
    ): Job {
        // 成功回调之后、任务结束之前被取消的话完成回调还会再报一次取消，只认第一次
        val delivered = AtomicBoolean(false)
        val deliver = { result: Result<Unit> -> if (delivered.compareAndSet(false, true)) onResult(result) }
        val job = launchGenerationJob(conversationId = session.id, activity = SessionActivity.Compressing) {
            session.processingStatus.value = context.getString(R.string.chat_page_compressing)
            try {
                insertCompressionCheckpoint(session, additionalPrompt, keepRecentMessages, clearSuggestions)
                deliver(Result.success(Unit))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                deliver(Result.failure(e))
            } finally {
                session.processingStatus.value = null
            }
        }
        // 包括任务还没进入函数体就被取消的情况
        job.invokeOnCompletion { cause -> if (cause != null) deliver(Result.failure(cause)) }
        session.setJob(job, activity = SessionActivity.Compressing)
        return job
    }

    private fun reachesAutoCompressThreshold(model: Model, contextTokens: Int?): Boolean {
        val settings = settingsStore.settingsFlow.value
        if (!settings.enableAutoCompress || contextTokens == null || model.contextLength <= 0) return false
        return contextTokens >= model.contextLength * settings.autoCompressThreshold
    }

    /**
     * 一轮回复的中途压缩上下文：这时回复里的工具都已经执行完，把到它为止的全部消息压成检查点。
     * 在生成任务里直接做，任务槽和前台服务一直占着，停止生成同样能取消。
     *
     * @return 是否压缩成功；失败时报告错误，这一轮照常继续
     */
    private suspend fun compressMidTurn(session: ConversationSession, turn: ChatTurnContext): Boolean {
        val reply = session.state.value.currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT }
        session.autoCompressedReplyId = reply?.id
        // 压缩前把已经生成的内容存下来
        session.finishGeneration()
        session.setActivity(SessionActivity.Compressing)
        session.processingStatus.value = context.getString(R.string.chat_page_compressing)
        return try {
            insertCompressionCheckpoint(
                session = session,
                additionalPrompt = "",
                keepRecentMessages = 0,
                clearSuggestions = false,
                activeTurn = turn,
            )
            true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            RedactedLog.w(TAG, "Mid-turn compression failed", e)
            addError(e, session.id, title = context.getString(R.string.error_title_auto_compress))
            false
        } finally {
            session.processingStatus.value = null
            // 被取消时任务槽可能已经换成别的任务，不能改它的状态
            if (currentCoroutineContext().isActive) session.setActivity(SessionActivity.Generating)
        }
    }

    /**
     * 把上一个检查点之后、最近 [keepRecentMessages] 条之前的消息压缩成摘要检查点。
     * 只在占着任务槽的任务里调用：期间别的生成开始时会先取消它，提交时不用再检查是否在生成。
     */
    private suspend fun insertCompressionCheckpoint(
        session: ConversationSession,
        additionalPrompt: String,
        keepRecentMessages: Int,
        clearSuggestions: Boolean,
        activeTurn: ChatTurnContext? = null,
    ) {
        val conversation = session.state.value
        val nodes = conversation.messageNodes
        val checkpointIndex = nodes.indexOfLast { it.currentMessage.isContextCheckpoint }
        // 压缩范围是 (checkpointIndex, endIndex)，之后的节点原样保留
        val endIndex = nodes.size - keepRecentMessages.coerceAtLeast(0)
        // 上一个检查点之后没有可压缩的消息
        if (endIndex <= checkpointIndex + 1) {
            throw IllegalStateException(
                context.getString(
                    if (keepRecentMessages > 0) {
                        R.string.chat_page_compress_not_enough_messages
                    } else {
                        R.string.chat_page_compress_nothing_to_compress
                    }
                )
            )
        }
        // 未完成的工具调用没有结果，请求会被服务端拒绝；压到检查点之前也再不会执行。
        // 保留区里的不发给压缩请求，压缩后照常留在检查点之后，不用检查
        check(nodes.subList(checkpointIndex + 1, endIndex).none { node ->
            node.currentMessage.getTools().any { it.isPending || it.canResumeExecution }
        }) { context.getString(R.string.chat_page_compress_handle_pending_tools) }

        // 必须和对话用同一个模型、同一套请求组装，才能命中提示词缓存
        val turn = activeTurn ?: session.assistantInputFor(conversation.currentMessages).let { input ->
            requestFactory.createContext(
                settingsStore.awaitLoaded(), conversation, isVoiceTurn = input?.spokenVoice == true,
                allowShortText = input == null,
            )
        }
        val summary = requestFactory.generateCompressionSummary(
            turn = turn,
            messages = conversation.currentMessages.take(endIndex),
            compressPrompt = buildCompressPrompt(
                additionalPrompt = additionalPrompt,
                locale = Locale.getDefault().displayName,
                midTurn = activeTurn != null,
            ),
        )

        // 原消息原样保留，摘要插在压缩范围的最后一条消息之后。摘要生成期间对话可能已变化，
        // 因此按节点定位插入到最新状态。
        session.update { latest ->
            val updated = latest.insertContextCheckpoint(
                afterNodeId = nodes[endIndex - 1].id,
                summary = summary,
            ) ?: throw IllegalStateException(
                context.getString(R.string.chat_page_compress_conversation_changed)
            )
            if (clearSuggestions) updated.copy(chatSuggestions = emptyList()) else updated
        }
        session.flush()
    }

    // ---- 聊天页配置 ----

    /**
     * 聊天页对助手的修改：会话持有的字段只改当前会话，其余写回助手设置。
     *
     * @param update 接收会话视角下的助手，返回修改后的助手
     */
    suspend fun updateChatAssistant(conversationId: Uuid, update: (Assistant) -> Assistant) {
        withLoadedSession(conversationId) { session ->
            val settings = settingsStore.awaitLoaded()
            val conversation = session.state.value
            val stored = settings.getStoredAssistantOf(conversation)
            val updated = update(settings.getAssistantOf(conversation))
            val assistant = updated.withoutConversationFields(conversation, stored)
            session.updateMetadata(
                transform = { it.withAssistantUpdate(updated, settings) },
                persist = conversationRepo::updateConversationConfig,
            )
            if (assistant != stored) {
                settingsStore.update { latest ->
                    latest.copy(assistants = latest.assistants.map { if (it.id == assistant.id) assistant else it })
                }
            }
        }
    }

    /**
     * 切换搜索方式，传 null 的一项保持不变。
     * 模型内置搜索在会话开始前是模型自身的开关，开始后固定在会话上。
     */
    suspend fun updateChatSearch(
        conversationId: Uuid,
        enableWebSearch: Boolean? = null,
        builtInSearch: Boolean? = null,
    ) {
        withLoadedSession(conversationId) { session ->
            val conversation = session.state.value
            if (conversation.config != null) {
                session.updateMetadata(
                    transform = {
                        it.copy(
                            config = it.config?.let { config ->
                                config.copy(
                                    enableWebSearch = enableWebSearch ?: config.enableWebSearch,
                                    builtInSearch = builtInSearch ?: config.builtInSearch,
                                )
                            }
                        )
                    },
                    persist = conversationRepo::updateConversationConfig,
                )
                return@withLoadedSession
            }
            settingsStore.update { settings ->
                val assistant = settings.getAssistantOf(conversation)
                val model = settings.getChatModelOf(conversation)
                settings.copy(
                    assistants = if (enableWebSearch == null) {
                        settings.assistants
                    } else {
                        settings.assistants.map {
                            if (it.id == assistant.id) it.copy(enableWebSearch = enableWebSearch) else it
                        }
                    },
                    providers = if (builtInSearch == null || model == null) {
                        settings.providers
                    } else {
                        settings.providers.map { provider ->
                            provider.editModel(
                                model.copy(
                                    tools = if (builtInSearch) {
                                        model.tools + BuiltInTools.Search
                                    } else {
                                        model.tools - BuiltInTools.Search
                                    }
                                )
                            )
                        }
                    },
                )
            }
        }
    }

    // 工作目录和配置一起按列落库；还没落过库的新会话先留在内存里，发出第一条消息时一起写入
    suspend fun updateWorkspaceCwd(conversationId: Uuid, workspaceCwd: String?) {
        withLoadedSession(conversationId) { session ->
            session.updateMetadata(
                transform = { it.copy(workspaceCwd = workspaceCwd) },
                persist = conversationRepo::updateConversationConfig,
            )
        }
    }

    suspend fun updateConversationSystemPrompt(conversationId: Uuid, systemPrompt: String?) {
        updateColumn(
            conversationId = conversationId,
            transform = { it.copy(customSystemPrompt = systemPrompt) },
            persist = { conversationRepo.updateCustomSystemPrompt(conversationId, systemPrompt) },
        )
    }

    suspend fun updateTitle(conversationId: Uuid, title: String) {
        updateColumn(
            conversationId = conversationId,
            transform = { it.copy(title = title) },
            persist = { conversationRepo.updateTitle(conversationId, title) },
        )
    }

    /**
     * 用户在聊天页改的单列字段：已落库的会话只写这一列，生成中也不会顺带写入还没生成完的回复；
     * 还没落过库的新会话整份落库，留下记录（没有内容的新会话仍然不写）。
     */
    private suspend fun updateColumn(
        conversationId: Uuid,
        transform: (Conversation) -> Conversation,
        persist: suspend () -> Unit,
    ) {
        withLoadedSession(conversationId) { session ->
            session.updateMetadata(transform, persist = { persist() })
            if (!session.existsInDatabase) session.flush()
        }
    }

    // ---- 会话元数据 ----

    private suspend fun updateConversationMetadata(
        conversationId: Uuid,
        transform: (Conversation) -> Conversation,
        persist: suspend (Conversation) -> Unit,
    ) {
        withLoadedSession(conversationId, createIfMissing = false) { session ->
            session.updateMetadata(transform, persist)
        }
    }

    suspend fun toggleConversationPinned(conversationId: Uuid) {
        updateConversationMetadata(
            conversationId = conversationId,
            transform = { it.copy(isPinned = !it.isPinned) },
            persist = { conversationRepo.updatePinStatus(conversationId, it.isPinned) },
        )
    }

    suspend fun moveConversationToAssistant(conversationId: Uuid, assistantId: Uuid) {
        updateConversationMetadata(
            conversationId = conversationId,
            // 文件夹属于助手，移动后清除原助手的文件夹归属。
            transform = { it.copy(assistantId = assistantId, folderId = null) },
            persist = { conversationRepo.updateConversationAssistant(conversationId, it.assistantId) },
        )
    }

    /**
     * 移动会话到文件夹（folderId 为 null 表示移出到未归类）。
     * 有 session 的会话先改内存，免得之后整份落库时写回旧的文件夹；没有的只改这一列，不必加载整个会话。
     */
    suspend fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?) {
        if (sessionManager.get(conversationId) == null) {
            conversationRepo.updateConversationFolderId(conversationId, folderId)
            // 写库期间页面可能刚好打开了这个会话，加载时读到的可能是旧值，再同步一次内存
            if (sessionManager.get(conversationId) == null) return
        }
        updateConversationMetadata(
            conversationId = conversationId,
            transform = { it.copy(folderId = folderId) },
            persist = { conversationRepo.updateConversationFolderId(conversationId, folderId) },
        )
    }

    /**
     * 还没开始的新会话跟随抽屉里选中的文件夹，首次落库时归入；已经落库的会话不受影响，移动走 [moveConversationToFolder]。
     */
    suspend fun updateDraftConversationFolder(conversationId: Uuid, folderId: Uuid?) {
        val folder = folderId?.let { folderRepository.getFolderById(it) }
        withLoadedSession(conversationId) { session ->
            session.updateDraft { latest ->
                // 文件夹属于助手：已被删除或不属于会话的助手时不归入
                val target = folder?.takeIf { it.assistantId == latest.assistantId }?.id
                if (latest.folderId == target) latest else latest.copy(folderId = target)
            }
        }
    }

    /**
     * 文件夹内是否存在正在生成回复的会话。
     * 仅活跃 session 可能在生成；内存态 folderId 为权威（移动会先同步内存态）。
     */
    fun hasGeneratingConversationInFolder(folderId: Uuid): Boolean {
        return sessionManager.snapshot().any { it.isGenerating && it.state.value.folderId == folderId }
    }

    /**
     * 删除文件夹（folder_id 归属会被清空，会话本身保留）。
     * 已加载的会话先改内存再删库，之后落库不会写回已删除的文件夹。
     */
    suspend fun deleteFolder(folderId: Uuid) {
        sessionManager.snapshot()
            .filter { it.isInitialized && it.state.value.folderId == folderId }
            .forEach { session ->
                // 这一列由下面删文件夹时统一清空，这里只改内存，不让会话因此变成有未落库的修改
                session.updateMetadata(
                    transform = { if (it.folderId == folderId) it.copy(folderId = null) else it },
                    persist = {},
                )
            }
        folderRepository.deleteFolder(folderId)
    }

    // ---- 删除会话 ----

    /**
     * 删除会话：停掉生成后在会话的写锁内删库，内存换成一个还没落过库的新会话。
     * 还停在这个会话上的页面看到的是空会话，之后再发消息会新建记录，不会写回已删除的那条。
     */
    suspend fun deleteConversation(conversationId: Uuid) {
        val session = sessionManager.getOrCreate(conversationId)
        discardQueuedMessages(session)
        session.replace(newConversation(conversationId), existsInDatabase = false) { previous ->
            val persisted = conversationRepo.getConversationById(conversationId)
            persisted?.let { conversationRepo.deleteConversation(it) }
            // 数据库那份不知道只在内存里出现过的附件，同样要确认没有别的会话引用
            previous?.let { prev ->
                val persistedFiles = persisted?.files.orEmpty().toSet()
                conversationRepo.deleteUnreferencedChatFiles(prev.files.filterNot { it in persistedFiles })
            }
        }
        sessionManager.removeIfIdle(session)
        draftStore.discard(conversationId)
        _conversationDeletedFlow.emit(conversationId)
        // 后台命令随会话一起终止, 撤销删除也不会恢复; 终止要等宽限期, 不阻塞删除
        appScope.launch { backgroundShellManager.killConversation(conversationId) }
    }

    suspend fun deleteConversationsOfAssistant(assistantId: Uuid) {
        val persisted = conversationRepo.getConversationsOfAssistant(assistantId).first().map { it.id }
        val loaded = sessionManager.snapshot()
            .filter { it.isInitialized && it.state.value.assistantId == assistantId }
            .map { it.id }
        (persisted + loaded).distinct().forEach { deleteConversation(it) }
    }

    private fun discardQueuedMessages(session: ConversationSession) {
        session.inbox.pause()
        session.inbox.state.value.messages.forEach { queued ->
            (session.inbox.remove(queued.id) as? QueuedMessage)?.let(::cleanupQueuedAttachments)
        }
        session.inbox.takeNotices()
    }

    // ---- 翻译消息 ----

    fun translateMessage(
        conversationId: Uuid,
        message: UIMessage,
        targetLanguage: Locale
    ) {
        appScope.launch(Dispatchers.IO) {
            sessionManager.withSession<Unit>(conversationId) { session ->
                try {
                    ensureInitialized(session)
                    val settings = settingsStore.awaitLoaded()

                    val messageText = message.parts.filterIsInstance<UIMessagePart.Text>()
                        .joinToString("\n\n") { it.text }
                        .trim()

                    if (messageText.isBlank()) return@withSession

                    val loadingText = context.getString(R.string.translating)
                    session.update { it.withTranslation(message.id, loadingText) }

                    translationHandler.translateText(
                        settings = settings,
                        sourceText = messageText,
                        targetLanguage = targetLanguage
                    ) { translatedText ->
                        session.update { it.withTranslation(message.id, translatedText) }
                    }.collect()

                    session.flush()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    if (session.isInitialized) session.update { it.withTranslation(message.id, null) }
                    addError(e, conversationId, title = context.getString(R.string.error_title_translate_message))
                }
            }
        }
    }

    suspend fun clearTranslationField(conversationId: Uuid, messageId: Uuid) {
        mutate(conversationId) { it.withTranslation(messageId, null) }
    }

    // ---- 消息操作 ----

    suspend fun editMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>,
        quote: MessageQuote? = null,
        preserveQuote: Boolean = false,
    ): Boolean {
        val settings = settingsStore.awaitLoaded()
        return withLoadedSession(conversationId) { session ->
            session.tryUpdate { conversation ->
                conversation.editMessage(
                    messageId,
                    parts.replaceUserRegexes(settings.getStoredAssistantOf(conversation)),
                    quote,
                    preserveQuote,
                ).takeUnless { it === conversation }
            } ?: return@withLoadedSession false
            session.flush()
            dispatchInbox(conversationId)
            true
        }
    }

    suspend fun forkConversationAtMessage(
        conversationId: Uuid,
        messageId: Uuid
    ): Conversation {
        val source = withLoadedSession(conversationId) { it.state.value }
        val existingTitles = conversationRepo.getTitlesOfAssistant(source.assistantId)
        val prepare = conversationStore.prepareWrite()
        // 要复制截至这条消息所有分支的附件，可能很多很大，不能占着调用方的线程（聊天页是主线程）
        return withContext(Dispatchers.IO) {
            // 新会话直接落库，打开时再从数据库加载
            persistFork(
                buildFork = { copyFile -> source.fork(messageId, existingTitles, copyFile)?.let(prepare) },
                copyFile = ::copyChatFile,
                insert = { conversationRepo.insertConversation(it) },
                deleteCopies = { urls -> filesManager.deleteChatFiles(urls.map { it.toUri() }) },
                afterInsert = { memoryConsolidationScheduler.onConversationForked(it) },
                onAfterInsertFailure = {
                    RedactedLog.w(
                        TAG,
                        "forkConversationAtMessage: marking memory progress failed",
                        it
                    )
                },
            ) ?: throw NotFoundException("Message not found")
        }
    }

    // 源文件已经不在时没有可复制的，保留原引用，和源会话里一样显示为丢失，不因此无法创建分支
    private fun copyChatFile(url: String): String {
        val uri = url.toUri()
        if (!uri.toFile().exists()) return url
        return filesManager.createChatFilesByContents(listOf(uri)).firstOrNull()?.toString()
            ?: throw IOException("Failed to copy attachment $url")
    }

    suspend fun selectMessageNode(
        conversationId: Uuid,
        nodeId: Uuid,
        selectIndex: Int
    ) {
        mutate(conversationId) { conversation ->
            val targetNode = conversation.messageNodes.firstOrNull { it.id == nodeId }
                ?: throw NotFoundException("Message node not found")
            if (selectIndex !in targetNode.messages.indices) {
                throw BadRequestException("Invalid selectIndex")
            }
            if (targetNode.selectIndex == selectIndex) return@mutate conversation
            conversation.selectBranch(nodeId, selectIndex)
        }
    }

    // 收藏记录在单独的表里，节点上的标记只用于显示，不需要落库
    suspend fun setNodeFavorite(conversationId: Uuid, nodeId: Uuid, favorite: Boolean) {
        val session = sessionManager.get(conversationId)?.takeIf { it.isInitialized } ?: return
        session.updateMetadata(transform = { it.withNodeFavorite(nodeId, favorite) }, persist = {})
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        messageId: Uuid,
        failIfMissing: Boolean = true,
    ) {
        mutate(conversationId) { conversation ->
            conversation.deleteMessage(messageId)
                ?: if (failIfMissing) throw NotFoundException("Message not found") else conversation
        }
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        message: UIMessage,
    ) {
        deleteMessage(conversationId, message.id, failIfMissing = false)
    }

    /** 见 [ConversationSession.ordinaryTask] */
    internal fun getOrdinaryTask(conversationId: Uuid): SessionActivity? =
        sessionManager.get(conversationId)?.ordinaryTask

    /** 见 [ConversationSession.cancelFromAssistant] */
    internal fun cancelFromAssistant(conversationId: Uuid): Boolean =
        sessionManager.get(conversationId)?.cancelFromAssistant { withdrawn ->
            cleanupQueuedAttachments(withdrawn)
            dispatchInbox(conversationId)
        } == true

    /** 见 [ConversationSession.releaseAssistantOwnership] */
    internal fun releaseAssistantOwnership(conversationId: Uuid) {
        sessionManager.get(conversationId)?.releaseAssistantOwnership()
    }

    // 不清理会话缓存
    suspend fun stopGeneration(conversationId: Uuid) {
        val session = sessionManager.get(conversationId) ?: return
        val jobs = synchronized(session) {
            session.inbox.pause()
            // MOD r18: 停止是 cancel 信号，不是插话；立即关闭入口并把未消费插话放进暂停队列。
            session.closeSteerGate()
            session.inbox.promoteSteersToQueue()
            session.cancelJobs()
        }
        if (jobs.isEmpty()) return
        jobs.forEach { it.join() }
        if (session.isInitialized) {
            finishInterruptedPendingTools(session)
            // MOD r14: 停止不等于丢掉进度；留一张带 paused_task 标记的断点卡片，用户说“继续”即可接着跑
            runCatching {
                withContext(kotlinx.coroutines.NonCancellable) { appendPausedCheckpoint(session) }
            }
                .onFailure { RedactedLog.w(TAG, "appendPausedCheckpoint failed", it) }
        }
    }
}

// 一批工具按顺序执行，最后一个有了结果就是都执行完了；模型开始回复后末尾是新内容，不再成立
private fun UIMessage.endsWithExecutedTool(): Boolean =
    (parts.lastOrNull() as? UIMessagePart.Tool)?.isExecuted == true
