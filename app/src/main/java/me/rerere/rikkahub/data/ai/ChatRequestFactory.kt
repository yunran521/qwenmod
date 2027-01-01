package me.rerere.rikkahub.data.ai

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.ToolCallDropReason
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.agent.withRetry
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.ai.ui.limitContext
import me.rerere.ai.ui.withQuoteAnchor
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.AssistantStageLatencyLogger
import me.rerere.rikkahub.data.ai.prompts.buildMemoryPrompt
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OcrTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.ThinkTagTransformer
import me.rerere.rikkahub.data.ai.transformers.TimeReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.onGenerationFinish
import me.rerere.rikkahub.data.ai.transformers.transformThinkTags
import me.rerere.rikkahub.data.ai.transformers.transforms
import me.rerere.rikkahub.data.ai.transformers.visualTransforms
import me.rerere.rikkahub.data.ai.tools.TurnToolSet
import me.rerere.rikkahub.data.ai.tools.selector.ConversationRoutingSnapshot
import me.rerere.rikkahub.data.ai.tools.selector.ConversationToolSelectionExtractor
import me.rerere.rikkahub.data.ai.tools.MemoryToolNames
import me.rerere.rikkahub.data.ai.transformers.TransientTurnTimeTransformer
import me.rerere.rikkahub.data.ai.tools.selector.ToolRouterLogger
import me.rerere.rikkahub.data.ai.tools.selector.ToolRouterMissClassifier
import me.rerere.rikkahub.data.ai.tools.selector.ToolSelectionResult
import me.rerere.rikkahub.data.ai.tools.selector.ToolSelectionSessionState
import me.rerere.rikkahub.utils.toLocalString
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MemoryFile
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.repository.memoryId
import kotlin.time.Clock
import kotlin.uuid.Uuid

private const val TAG = "ChatRequestFactory"

/** Instrument actual requests (including retries), not preparation, previews or UI throttling. */
internal class TimedAssistantProvider<T : ProviderSetting>(
    private val delegate: Provider<T>,
    private val trace: AssistantStageLatencyLogger.Turn,
) : Provider<T> by delegate {
    override suspend fun generateText(
        providerSetting: T,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        val round = trace.roundStart()
        try {
            return delegate.generateText(providerSetting, messages, params)
        } finally {
            round.end()
        }
    }

    override suspend fun streamText(
        providerSetting: T,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = flow {
        val round = trace.roundStart()
        try {
            delegate.streamText(providerSetting, messages, params).collect { chunk ->
                val content = when (chunk) {
                    is StreamChunk.TextDelta -> chunk.text.isNotEmpty()
                    is StreamChunk.ReasoningDelta -> chunk.text.isNotEmpty()
                    is StreamChunk.ToolCallStart -> chunk.toolName.isNotEmpty()
                    is StreamChunk.ToolCallDelta -> chunk.inputDelta.isNotEmpty() || chunk.toolNameDelta.isNotEmpty()
                    is StreamChunk.ServerToolStart, is StreamChunk.ImageDelta, is StreamChunk.ImageSnapshot -> true
                    else -> false
                }
                if (content) round.firstToken()
                emit(chunk)
            }
        } finally {
            round.end()
        }
    }
}

/**
 * 一轮对话的请求上下文，按会话固定的配置解析一次。
 *
 * 正常对话和压缩用同一份上下文组装请求，系统提示词、工具定义、参数和 sessionId 都相同，
 * 压缩请求的前缀才能和上一轮对话一致，命中提示词缓存。
 */
class ChatTurnContext(
    val settings: Settings,
    val assistant: Assistant,
    val model: Model,
    val providerSetting: ProviderSetting,
    val conversationId: Uuid,
    val conversationSystemPrompt: String?,
    val workspaceCwd: String?,
    val memories: List<MemoryFile>,
    val toolSet: TurnToolSet,
    val allTools: List<Tool>,
    val unavailableToolNames: Set<String>,
    val toolSelection: ToolSelectionResult,
    val routingSnapshot: ConversationRoutingSnapshot,
    /** Fixed for the whole turn, including retries and compression continuations. */
    val pricingSnapshot: TokenPricingSnapshot?,
    var selfHealUsed: Boolean = false,
    val isVoiceTurn: Boolean = false,
) {
    internal var trace: AssistantStageLatencyLogger.Turn? = null
    val tools: List<Tool> get() = toolSet.tools
}

private const val SHORT_TURN_LIMIT = 80

private fun isShortPlainInput(userText: String, hasMediaAttachments: Boolean) =
    !hasMediaAttachments && userText.isNotBlank() && userText.length <= SHORT_TURN_LIMIT

/** Resolve against enabled models only. Keep the conversation snapshot when the IDs match. */
fun resolveEffectiveChatModel(
    assistant: Assistant,
    primaryModel: Model,
    turnContext: ChatTurnContext?,
    hasMediaAttachments: Boolean,
    userText: String,
    findModelById: (Uuid) -> Model?,
): Model = resolveEffectiveChatModel(
    assistant, primaryModel, turnContext?.isVoiceTurn == true, hasMediaAttachments, userText, findModelById = findModelById,
)

// Provider and tools must be chosen before a ChatTurnContext can be constructed.
internal fun resolveEffectiveChatModel(
    assistant: Assistant,
    primaryModel: Model,
    isVoiceTurn: Boolean,
    hasMediaAttachments: Boolean,
    userText: String,
    allowShortText: Boolean = true,
    findModelById: (Uuid) -> Model?,
): Model {
    val secondaryId = assistant.voiceFastModelId ?: return primaryModel
    if (secondaryId == primaryModel.id) return primaryModel
    if (!isVoiceTurn && !allowShortText) return primaryModel
    if (!isShortPlainInput(userText, hasMediaAttachments)) return primaryModel
    return findModelById(secondaryId)?.takeIf { it.type == ModelType.CHAT } ?: primaryModel
}

internal fun Assistant.resolveReasoningLevel(
    isVoiceTurn: Boolean,
    userText: String,
    hasMediaAttachments: Boolean = false,
): ReasoningLevel =
    if (shortVoiceLowReasoning && isVoiceTurn && reasoningLevel == ReasoningLevel.AUTO &&
        isShortPlainInput(userText, hasMediaAttachments)
    ) ReasoningLevel.LOW else reasoningLevel

internal fun Assistant.applyServiceTier(model: Model): Model =
    serviceTierOverride.preference?.let { model.copy(serviceTier = it) } ?: model

/** 把会话变成发给模型的请求：系统提示词、上下文裁剪、输入输出转换都在这里 */
class ChatRequestFactory(
    private val context: Context,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder,
    private val chatToolFactory: ChatToolFactory,
    private val memoryRepository: MemoryRepository,
    templateTransformer: TemplateTransformer,
    workspaceRepository: WorkspaceRepository,
    private val toolSelectionState: ToolSelectionSessionState,
    private val toolRouterLogger: ToolRouterLogger,
) {
    private val inputTransformers: List<InputMessageTransformer> = listOf(
        TimeReminderTransformer,
        PromptInjectionTransformer,
        PlaceholderTransformer,
        DocumentAsPromptTransformer,
        OcrTransformer,
        templateTransformer,
        WorkspaceReminderTransformer(workspaceRepository),
    )

    private val outputTransformers: List<OutputMessageTransformer> = listOf(
        ThinkTagTransformer,
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
    )

    /** Keep model, provider and tool selection on the same settings snapshot for the whole turn. */
    internal class TurnRoute(
        settings: Settings,
        conversation: Conversation,
        val isVoiceTurn: Boolean,
        history: List<UIMessage> = conversation.currentMessages,
        allowShortText: Boolean = true,
    ) {
        // 模型、思考级别、搜索、工具等以会话上固定的配置为准
        val assistant = settings.getAssistantOf(conversation)
        private val primaryModel = settings.getChatModelOf(conversation)
            ?: throw IllegalStateException("No chat model selected")
        // Regeneration history is a prefix of the selected branch, not necessarily its latest turn.
        val snapshot = ConversationToolSelectionExtractor.extract(
            conversation = if (history.size == conversation.messageNodes.size) conversation else
                conversation.copy(messageNodes = conversation.messageNodes.take(history.size)),
            enabledSkillNames = assistant.enabledSkills,
        )
        private val candidates = settings.providers.filter { it.enabled }
        val model = resolveEffectiveChatModel(
            assistant = assistant,
            primaryModel = primaryModel,
            isVoiceTurn = isVoiceTurn,
            hasMediaAttachments = !snapshot?.attachments.isNullOrEmpty(),
            userText = snapshot?.userText.orEmpty(),
            allowShortText = allowShortText,
            findModelById = candidates::findModelById,
        )
        val provider = model.findProvider(
            if (model === primaryModel) settings.providers else candidates
        ) ?: error("Provider not found")
    }

    /** 解析本轮的助手、模型、记忆和工具；MCP 服务名不合法时抛出 InvalidMcpServerNamesException */
    suspend fun createContext(
        settings: Settings,
        conversation: Conversation,
        isVoiceTurn: Boolean = false,
        history: List<UIMessage> = conversation.currentMessages,
        allowShortText: Boolean = true,
    ): ChatTurnContext {
        val route = TurnRoute(settings, conversation, isVoiceTurn, history, allowShortText)
        val assistant = route.assistant
        val model = route.model
        val snapshot = route.snapshot
        val creation = chatToolFactory.createToolsWithRouting(
            settings = settings,
            assistant = assistant,
            model = model,
            conversationId = conversation.id,
            workspaceCwd = conversation.workspaceCwd,
            snapshot = snapshot,
        )
        // Decorate the whole pool before selection, including lazy injection and recovery.
        val mcpNames = creation.availableSpecs.filter { it.isMcp }.mapTo(hashSetOf()) { it.name }
        val allTools = creation.allAvailableTools.map { it.withChatExecutionPolicy(it.name in mcpNames) }
        val toolSet = TurnToolSet(
            selection = creation.selection,
            allTools = allTools,
            availableSpecs = creation.availableSpecs,
            toolPrompt = { it.systemPrompt(model, history) },
            onInjected = { injectedNames, declaredNames, selfHealed ->
                toolSelectionState.recordInjected(
                    conversationId = conversation.id.toString(),
                    userMessageId = creation.snapshot.userMessageId,
                    toolNames = injectedNames,
                    declaredNames = declaredNames,
                    selfHealed = selfHealed,
                )
            },
            onRequested = { request, added, skipped ->
                toolRouterLogger.logToolRequest(
                    conversationId = conversation.id.toString(),
                    snapshot = snapshot,
                    request = request,
                    added = added,
                    skipped = skipped,
                )
            },
        )
        return ChatTurnContext(
            settings = settings,
            assistant = assistant,
            model = model,
            providerSetting = route.provider,
            conversationId = conversation.id,
            conversationSystemPrompt = conversation.customSystemPrompt,
            workspaceCwd = conversation.workspaceCwd,
            memories = if (assistant.enableMemory) memoryRepository.getFiles(assistant.memoryId) else emptyList(),
            toolSet = toolSet,
            allTools = allTools,
            unavailableToolNames = creation.unavailableNames,
            toolSelection = creation.selection,
            routingSnapshot = creation.snapshot,
            pricingSnapshot = usageRecorder.snapshotFor(
                providerId = route.provider.id.toString(),
                modelId = model.id.toString(),
            ),
            isVoiceTurn = route.isVoiceTurn,
        )
    }

    /**
     * 本轮交给 runAgent 的请求和钩子。[messages] 的最后一条是助手消息时从它继续，否则新建一条助手消息。
     * [processingStatus] 用来显示 OCR 这类输入转换的进度；[takePendingParts] 取出要在请求模型前写进助手消息的通知。
     * [pauseAfterTools] 在一批工具执行完之后调用，返回 true 时这次运行以 Paused 结束。
     */
    fun createAgent(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        messageId: Uuid,
        processingStatus: MutableStateFlow<String?>,
        takePendingParts: suspend () -> List<UIMessagePart> = { emptyList() },
        pauseAfterTools: (UIMessage) -> Boolean = { false },
        // MOD r14: 运行中插话钩子
        awaitRedirect: suspend () -> Unit = { kotlinx.coroutines.awaitCancellation() },
        hasPendingInput: suspend () -> Boolean = { false },
        sealPendingInput: suspend () -> Unit = {},
    ): Pair<AgentRequest, AgentHooks> {
        turn.toolSet.restoreTurnState(messages)
        val trace = turn.trace
        val provider = usageRecorder.wrap(
            providerManager.getProviderByType(turn.providerSetting),
            UsageTag(UsageSource.CHAT, turn.assistant.id, turn.conversationId, messageId),
            pricingSnapshot = turn.pricingSnapshot,
            snapshotIsFixed = true,
        )
        val request = AgentRequest(
            provider = if (trace == null) provider else TimedAssistantProvider(provider, trace),
            providerSetting = turn.providerSetting,
            messages = messages,
            messageId = messageId,
            tools = { turn.tools.withToolLatency(trace) },
            stream = turn.assistant.streamOutput,
            retry = turn.settings.retryPolicy(),
        )
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
                Log.i(TAG, "prepareStep: ${turn.model.id}")
                return buildStep(turn, messages, processingStatus)
            }

            override suspend fun previewStep(message: UIMessage, newPartsFrom: Int) =
                message.transformNewParts(newPartsFrom) {
                    it.visualTransforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                }

            override suspend fun finishStep(message: UIMessage, newPartsFrom: Int) =
                message.transformNewParts(newPartsFrom) {
                    it.transforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                        .visualTransforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                        .onGenerationFinish(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                }

            override suspend fun pendingParts() = takePendingParts()

            override suspend fun recoverStep(
                message: UIMessage,
                base: UIMessage,
                activeTools: List<Tool>,
            ): Boolean {
                val newParts = if (base.parts.size <= message.parts.size) {
                    message.parts.drop(base.parts.size)
                } else {
                    message.parts
                }
                val text = newParts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                val calls = newParts.filterIsInstance<UIMessagePart.Tool>().map { tool ->
                    val output = tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                    tool.toolName to output.ifBlank { null }
                }
                val classification = ToolRouterMissClassifier.classify(
                    assistantText = text,
                    toolCalls = calls,
                    selectedNames = activeTools.map { it.name }.toSet(),
                    availableNames = turn.allTools.map { it.name }.toSet(),
                    unavailableNames = turn.unavailableToolNames,
                )
                if (classification.kinds.isEmpty()) return false

                val conversationKey = turn.conversationId.toString()
                toolSelectionState.markTurnMiss(
                    conversationId = conversationKey,
                    userMessageId = turn.routingSnapshot.userMessageId,
                    kinds = classification.kinds,
                )
                val canSelfHeal = classification.selfHealRequested && !turn.selfHealUsed
                toolRouterLogger.logRouterMiss(
                    conversationId = conversationKey,
                    snapshot = turn.routingSnapshot,
                    result = turn.toolSelection,
                    classification = classification,
                    activeToolNames = activeTools.map { it.name },
                    selfHealAttempted = canSelfHeal,
                    attemptedTools = calls.map { it.first },
                )
                if (!canSelfHeal) {
                    Log.w(TAG, "R38 step miss without self-heal: ${classification.kinds}")
                    return false
                }
                turn.selfHealUsed = true
                turn.toolSet.injectAll()
                val supersededParts = if (base.parts.size <= message.parts.size) message.parts.drop(base.parts.size) else message.parts
                val supersededTextChars = supersededParts.filterIsInstance<UIMessagePart.Text>().sumOf { it.text.length }
                val supersededCalls = supersededParts.filterIsInstance<UIMessagePart.Tool>().map { it.toolName }
                toolRouterLogger.logSelfHeal(
                    conversationId = conversationKey,
                    snapshot = turn.routingSnapshot,
                    kind = classification.kinds.joinToString("+") { it.name },
                    fullToolNames = turn.allTools.map { it.name },
                    supersededTextChars = supersededTextChars,
                    supersededToolCalls = supersededCalls,
                )
                Log.w(
                    TAG,
                    "R38 self-heal: kinds=${classification.kinds} missing=${classification.missingTools} " +
                        "full=${turn.allTools.size} supersededChars=$supersededTextChars supersededCalls=$supersededCalls",
                )
                return true
            }

            override suspend fun onToolCallDropped(
                toolName: String,
                activeTools: List<Tool>,
                reason: ToolCallDropReason,
            ) {
                toolRouterLogger.logToolCallDropped(
                    conversationId = turn.conversationId.toString(),
                    snapshot = turn.routingSnapshot,
                    toolName = toolName,
                    reason = when {
                        reason == ToolCallDropReason.TOOLS_DISABLED -> "tools_disabled"
                        toolName in turn.allTools.map { it.name } -> "not_injected"
                        else -> "unknown_tool"
                    },
                    activeToolNames = activeTools.map { it.name },
                )
            }

            override suspend fun awaitRedirect() = awaitRedirect()

            override suspend fun hasPendingInput() = hasPendingInput()

            override suspend fun sealPendingInput() = sealPendingInput()

            override suspend fun shouldPause(message: UIMessage) = pauseAfterTools(message)
        }
        return request to hooks
    }

    /**
     * 生成压缩摘要。
     *
     * 请求按正常对话组装（系统提示词、工具定义、参数和 sessionId 都相同），只在末尾追加压缩指令，
     * 前缀与上一轮对话一致，可以命中提示词缓存，模型也能看到工具调用和结果。
     * 工具定义必须保留：它属于请求前缀，去掉或改动 tool_choice 都会让缓存失效。
     */
    suspend fun generateCompressionSummary(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        compressPrompt: String,
    ): String {
        // 组装请求要把全部历史过一遍输入转换器，长对话要算好几秒：不能放在调用方的主线程上，
        // 这段纯计算里也检查不到取消。放进独立的协程，调用方取消时 await 立刻返回、不用等它算完；
        // 没算完的那份同时被取消，在下一个挂起点停下，最迟在发出请求之前
        val work = CoroutineScope(Dispatchers.IO).async { requestCompressionSummary(turn, messages, compressPrompt) }
        return try {
            work.await()
        } finally {
            work.cancel()
        }
    }

    private suspend fun requestCompressionSummary(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        compressPrompt: String,
    ): String {
        val (requestMessages, params) = buildStep(turn, messages)
        // 压缩指令不经过输入转换器，模板转换器会把其中的花括号当成模板语法
        val provider = usageRecorder.wrap(
            providerManager.getProviderByType(turn.providerSetting),
            UsageTag(UsageSource.COMPRESSION, turn.assistant.id, turn.conversationId),
            pricingSnapshot = turn.pricingSnapshot,
            snapshotIsFixed = true,
        )
        val result = withRetry(
            policy = turn.settings.retryPolicy(),
            onRetry = { Log.w(TAG, "Compression request failed, retrying in ${it.delay}", it.cause) },
        ) {
            provider.generateText(
                providerSetting = turn.providerSetting,
                messages = requestMessages + UIMessage.user(compressPrompt),
                // 助手的输出上限是给聊天回复定的，结构化摘要写不完会被截断；max_tokens 不属于请求前缀，改了不影响缓存
                params = params.copy(maxTokens = null),
            )
        }
        val summary = result.message.compressionSummaryOrNull()
            ?: error(context.getString(R.string.chat_page_compress_tool_call_response))
        return summary.ifBlank { error("Failed to generate compressed summary") }
    }

    /** 一步请求实际发出的消息和参数；正常对话和压缩共用，二者的请求前缀必须一致才能命中提示词缓存 */
    private suspend fun buildStep(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
    ): StepRequest {
        val assistant = turn.assistant
        val requestMessages = prepareChatMessages(
            messages, assistant.contextMessageLimit,
            toolSet = turn.toolSet,
            systemPrompt = {
                appendChatSystemPrompt(assistant, turn.conversationSystemPrompt, turn.memories, turn.toolSet)
            },
        ) { projected ->
            projected.transforms(
                transformers = inputTransformers,
                context = context,
                model = turn.model,
                assistant = assistant,
                settings = turn.settings,
                processingStatus = processingStatus,
                workspaceCwd = turn.workspaceCwd,
            )
        }
        val params = TextGenerationParams(
            model = assistant.applyServiceTier(turn.model),
            temperature = assistant.temperature,
            topP = assistant.topP,
            maxTokens = assistant.maxTokens,
            tools = turn.tools,
            reasoningLevel = assistant.resolveReasoningLevel(
                turn.isVoiceTurn, turn.routingSnapshot.userText, turn.routingSnapshot.attachments.isNotEmpty(),
            ),
            customHeaders = buildList {
                addAll(assistant.customHeaders)
                addAll(turn.model.customHeaders)
            },
            customBody = buildList {
                addAll(assistant.customBodies)
                addAll(turn.model.customBodies)
            },
            sessionId = turn.conversationId.toString(),
        )
        return StepRequest(requestMessages, params)
    }
}

internal fun StringBuilder.appendChatSystemPrompt(
    assistant: Assistant,
    conversationSystemPrompt: String?,
    memories: List<MemoryFile>,
    toolSet: TurnToolSet,
) {
    val effectiveSystemPrompt =
        if (assistant.allowConversationSystemPrompt && !conversationSystemPrompt.isNullOrBlank()) {
            conversationSystemPrompt
        } else {
            assistant.systemPrompt
        }
    if (effectiveSystemPrompt.isNotBlank()) {
        append(effectiveSystemPrompt)
    }

    // 记忆
    if (assistant.enableMemory) {
        appendLine()
        append(buildMemoryPrompt(memories))
    }
    toolSet.systemPrompts.forEach { prompt ->
        appendLine()
        append(prompt)
    }
    if (toolSet.manifest.injected) {
        appendLine()
        append(toolSet.manifest.text)
    }
}

internal fun List<Tool>.withToolLatency(trace: AssistantStageLatencyLogger.Turn?): List<Tool> =
    if (trace == null) this else map(trace::instrument)

internal fun Tool.withChatExecutionPolicy(isMcp: Boolean): Tool = when {
    // Allow a minute beyond the 10-minute MCP read or shell wait for reconnects and output.
    // A remote name never grants read-only privileges.
    isMcp -> copy(isReadOnlySafe = false, timeoutMillis = 660_000L)
    name == "workspace_shell" || name == "workspace_shell_output" -> copy(timeoutMillis = 660_000L)
    name == "workspace_write_file" || name == "workspace_edit_file" || name in MemoryToolNames.WRITES ->
        copy(rejectOnTruncatedOutput = true)
    // workspace_read_file can also materialize images as new chat attachments.
    else -> when (name) {
        "search_web", "scrape_web", "search_files", "recent_chats", "conversation_search", "use_skill",
        MemoryToolNames.READ, MemoryToolNames.LIST, MemoryToolNames.SEARCH -> copy(isReadOnlySafe = true)
        else -> this
    }
}

/** One local time snapshot per request, even across midnight or a device timezone change. */
internal suspend fun prepareChatMessages(
    messages: List<UIMessage>,
    limit: Int,
    clock: java.time.Clock = java.time.Clock.systemDefaultZone(),
    systemPrompt: StringBuilder.() -> Unit,
    toolSet: TurnToolSet? = null,
    transform: suspend (List<UIMessage>) -> List<UIMessage>,
): List<UIMessage> {
    val now = java.time.Clock.fixed(clock.instant(), clock.zone)
    val today = java.time.LocalDate.now(now)
    val system = buildString {
        systemPrompt()
        appendLine()
        append("Today is ${today.toLocalString(true)}.")
    }
    val projected = buildList {
        add(UIMessage.system(prompt = system).copy(isSynthetic = true))
        val visibleMessages = ContextOffloadPolicy.apply(messages.limitContext(limit)).withContinuationHint()
        val sources = visibleMessages.filter { it.role == MessageRole.ASSISTANT }.mapTo(hashSetOf()) { it.id }
        for (message in visibleMessages) {
            val quote = message.quote
            when {
                quote == null -> add(message)
                !quote.isEmpty && quote.sourceMessageId in sources -> add(message.withQuoteAnchor())
                // Retain stale snapshots in history, but never create a timestamp-only request.
                message.role != MessageRole.USER || !message.parts.isEmptyInputMessage() -> add(
                    message.copy(quote = null)
                )
            }
        }
    }
    // After reminders, injections and templates, before notices become synthetic user turns.
    val transformed = transform(projected)
    val frozen = toolSet?.freezeSystemMessage(transformed, today, now.zone) ?: transformed
    return TransientTurnTimeTransformer(now).applyTo(frozen).expandNotices()
}

private const val CONTINUATION_HINT =
    "The conversation history before this point was replaced by the summary above. " +
        "If a task was in progress, continue it from where it left off: do not reply to the summary itself, " +
        "and do not ask the user to repeat anything."

/**
 * 检查点后面不是用户消息时（一轮中途压缩，后面直接是助手的回复或什么都没有），告诉模型接着干活，
 * 否则它会把摘要当成用户发来的内容去回应。
 *
 * 按"后面不是用户消息"而不是"在末尾"判断：这一轮之后的请求里检查点仍然带着这段话，前缀不变，不影响提示词缓存。
 */
internal fun List<UIMessage>.withContinuationHint(): List<UIMessage> {
    val index = indexOfLast { it.isContextCheckpoint }
    if (index < 0 || getOrNull(index + 1)?.role == MessageRole.USER) return this
    val checkpoint = this[index]
    return toMutableList().also {
        it[index] = checkpoint.copy(parts = checkpoint.parts + UIMessagePart.Text(CONTINUATION_HINT))
    }
}

/**
 * 取出压缩请求回复里的摘要正文。
 *
 * 指令要求不调用工具，模型仍可能发起调用。这时附带的文本只是"我先看看文件"之类的说明，
 * 当成摘要保存会让之后的请求丢掉全部历史，所以返回 null 交给调用方报错。
 * 压缩请求不经过输出转换器，正文开头的 <think> 思考内容也要在这里剥掉，否则会存进摘要。
 */
internal fun UIMessage.compressionSummaryOrNull(): String? {
    if (getTools().isNotEmpty()) return null
    return listOf(this)
        .transformThinkTags(now = Clock.System.now(), generationFinished = true)
        .single()
        .toText()
        .trim()
}

/**
 * 输出转换只处理这一步新生成的 part：之前步骤的内容已经处理过，再处理一遍会让正则这类改写叠加，
 * 也能让每一步开头的 <think> 都被识别出来。
 */
internal suspend fun UIMessage.transformNewParts(
    newPartsFrom: Int,
    transform: suspend (List<UIMessage>) -> List<UIMessage>,
): UIMessage {
    val transformed = transform(listOf(copy(parts = parts.drop(newPartsFrom)))).single()
    return transformed.copy(parts = parts.take(newPartsFrom) + transformed.parts)
}

/** 标题、建议、记忆整理这类后台请求的参数：只带模型自己的自定义请求头和请求体 */
internal fun backgroundTextGenerationParams(
    model: Model,
    sessionId: Uuid,
    reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
): TextGenerationParams = TextGenerationParams(
    model = model,
    reasoningLevel = reasoningLevel,
    customHeaders = model.customHeaders,
    customBody = model.customBodies,
    sessionId = sessionId.toString(),
)

internal fun Settings.retryPolicy() =
    if (networkSetting.enableAutoRetry) RetryPolicy.NETWORK else RetryPolicy.NONE
