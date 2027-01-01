package me.rerere.ai.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.core.sum
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.util.json
import me.rerere.common.http.CredentialRedactor
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

// 输出为空的工具会被当成没执行过，之后每一步都会再执行一次，所以换成占位文本
private const val EMPTY_TOOL_OUTPUT = "(no output)"
private const val DEFAULT_TOOL_TIMEOUT_MILLIS = 60_000L
private const val MAX_SELF_MANAGED_TOOL_TIMEOUT_MILLIS = 15 * 60_000L
private const val TRUNCATED_INPUT = "agent.truncatedInput"
private const val TRUNCATED_ERROR = "工具参数可能因输出长度限制被截断，已拒绝写入。请缩小单次写入规模或分段重试，并确保每次都提供完整的 JSON。"

private class StreamChunkHandlingException(override val cause: Throwable) : RuntimeException(cause)

internal class AgentLoop(
    private val request: AgentRequest,
    private val hooks: AgentHooks,
    private val events: FlowCollector<AgentEvent>,
    private val defaultToolTimeoutMillis: Long = DEFAULT_TOOL_TIMEOUT_MILLIS,
    private val streamTimeSource: TimeSource = TimeSource.Monotonic,
) {
    private val history: List<UIMessage>

    // 本轮的助手消息；新的一轮在第一次请求模型时才创建
    private var message: UIMessage?

    // MOD r14: 插话打断当前模型请求后，下一步要强制把插话拼进去并重新请求
    private var steerInterrupted = false

    // MOD r14: 防死胡同保护：连续相同工具+相同参数达到阈值后停止调用工具，让模型直接向用户交代
    private var forceFinalAnswer = false
    private var lastToolFingerprint: String? = null
    private var sameToolStreak = 0

    // 声明、审批、执行共用的这一份工具，每次请求模型前更新；初始值用来处理恢复运行时还没执行的调用
    private var stepTools: List<Tool> = request.tools()

    init {
        val last = request.messages.lastOrNull()
        if (last?.role == MessageRole.ASSISTANT) {
            history = request.messages.dropLast(1)
            message = last
        } else {
            history = request.messages
            message = null
        }
    }

    suspend fun run() {
        var steps = 0
        while (true) {
            val current = message
            var toolsExecuted = false
            if (current != null && current.getTools().any { !it.isExecuted }) {
                val pending = requestApprovals(current)
                if (pending.isNotEmpty()) return finish(AgentFinishReason.AwaitingApproval(pending))
                executeTools()
                toolsExecuted = true
            } else if (current != null && steps > 0 && !steerInterrupted && !hooks.hasPendingInput()) {
                return finish(AgentFinishReason.Completed)
            }
            if (steps == request.maxSteps) return finish(AgentFinishReason.StepLimitReached)
            // 只在刚执行完工具时问：接着一条已经执行完的消息继续时不问，否则暂停之后再运行又会立刻暂停
            if (toolsExecuted && !forceFinalAnswer && hooks.shouldPause(checkNotNull(message))) {
                return finish(AgentFinishReason.Paused)
            }
            // 上一段回复结束时才到的插话也要强制拼进消息，让模型把它当作用户的新指示，而不是续写
            if (hooks.hasPendingInput()) steerInterrupted = true
            steerInterrupted = generateStep()
            steps++
        }
    }

    // 新的工具调用按定义判断是否需要审批，需要的标为 Pending；返回仍在等待审批的调用
    private suspend fun requestApprovals(current: UIMessage): Set<String> {
        val updated = current.copy(
            parts = current.parts.map { part ->
                if (part !is UIMessagePart.Tool || part.isExecuted || !part.canRun()) return@map part
                val definition = findTool(part.toolName) ?: return@map part
                // 普通工具沿用 inputAsJson 的空对象回退；写入工具不允许用它掩盖残缺参数。
                val args = if (definition.requiresCompleteOutput()) {
                    if (part.isTruncated()) return@map part
                    try {
                        json.parseToJsonElement(part.input)
                    } catch (_: IllegalArgumentException) {
                        return@map part.markTruncated()
                    }
                } else {
                    part.inputAsJson()
                }
                part.requestApproval(definition, args)
            }
        )
        if (updated != current) update(updated)
        return updated.getTools().filter { it.isPending }.mapTo(LinkedHashSet()) { it.toolCallId }
    }

    // 首步可能先写入插话或通知，必须和用量流水使用同一个消息 id。
    private fun newReply(modelId: Uuid? = null) = UIMessage(
        id = request.messageId ?: Uuid.random(),
        role = MessageRole.ASSISTANT,
        parts = emptyList(),
        modelId = modelId,
    )

    /** 返回 true 表示本次模型请求被用户插话打断，需要带着插话立刻重新请求 */
    private suspend fun generateStep(): Boolean {
        var recoveryAttempts = 0
        while (true) {
            appendPendingParts(force = steerInterrupted)
            val current = message
            val historyForStep = if (current == null || current.parts.isEmpty()) history else history + current
            val step = hooks.prepareStep(historyForStep)
            stepTools = if (forceFinalAnswer) emptyList() else request.tools()
            val params = step.params.copy(tools = stepTools)
            // 只带着追加内容创建的消息还没有模型 id
            val base = current?.let { it.copy(modelId = it.modelId ?: params.model.id) } ?: newReply(params.model.id)
            // MOD r18: prepareStep 可能挂起；若期间刚插入插话，不白跑一次模型请求，直接进入下一步消费。
            if (hooks.hasPendingInput()) return true
            val (generated, interrupted) = if (request.stream) {
                stream(step.messages, params, base)
            } else {
                generate(step.messages, params, base)
            }
            if (interrupted) {
                // 保留被打断前已经流出的半截内容，丢弃这批没跑完的工具调用（否则下一轮会去执行它们）；
                // 下轮把插话拼进来重新请求。已执行完的历史工具调用保留。
                // 半截内容同样做这一步的收尾处理（比如把 data: 图片转存成文件）：之后的步骤不会再处理这些 part
                val cleaned = generated.copy(
                    parts = generated.parts.filterNot { it is UIMessagePart.Tool && !it.isExecuted },
                )
                update(hooks.finishStep(cleaned, newPartsFrom = base.parts.size).copy(finishedAt = null))
                return true
            }
            val finishedStep = hooks.finishStep(generated, newPartsFrom = base.parts.size)
            // 只有思考没有正文/工具的空收尾（常见于中转在断流时直接补 [DONE]）同样保留为可续写的中断
            val finished = if (generated.streamInterrupted || finishedStep.isReasoningOnlyStep(base)) {
                finishedStep.copy(streamInterrupted = true, finishedAt = null)
            } else {
                finishedStep.copy(finishedAt = now())
            }
            if (recoveryAttempts == 0 && !forceFinalAnswer && hooks.recoverStep(finished, base, stepTools)) {
                // MOD r38: 撤回刚流出的文本/工具卡片，保留之前步骤，按调用方更新后的工具重试这一次生成
                recoveryAttempts++
                update(base.copy(finishedAt = null))
                continue
            }
            update(finished)
            return false
        }
    }

    // 续写普通回复时最后一个 part 不是执行完的工具或通知，这时追加会把续写变成新的一轮
    private suspend fun appendPendingParts(force: Boolean = false) {
        val current = message
        if (!force && current != null && !current.parts.lastOrNull().isModelsTurn()) return
        val parts = hooks.pendingParts()
        if (parts.isEmpty()) return
        val base = current ?: newReply()
        update(base.copy(parts = base.parts + parts))
    }

    private suspend fun stream(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        base: UIMessage,
    ): Pair<UIMessage, Boolean> {
        // 多轮工具调用共用同一条助手消息，消息上已有的 usage 和耗时来自之前的步骤。
        // 本步从清空的统计开始（merge 只适合同一次请求内的快照），再与之前的步骤累加。
        val stepStart = base.copy(usage = null, generationTimeMs = null, streamInterrupted = false)
        var latest = stepStart
        // 断流收尾时交给 finishStep 的原始内容（带本步统计）；预览是它经过 visualTransforms 后的结果，
        // 不能拿预览再跑一遍 finishStep，否则非幂等正则会被应用两次
        var lastRaw: UIMessage? = null
        var meaningfulContentObserved = false
        var recoverableTerminalObserved = false
        val retry = request.retry.copy(retryOn = {
            !meaningfulContentObserved && !recoverableTerminalObserved && request.retry.retryOn(it)
        })
        var interrupted = false
        var interruptionEmitted = false
        suspend fun emitInterruption() {
            // 有些 OpenAI 兼容中转把思考内容放在 reasoning_details 元数据里，此时 reasoning 文本为空，
            // meaningfulContentObserved 可能仍是 false，但界面上已经留下了“思考了 X 秒”这条消息。
            val partial = lastRaw ?: latest
            val hasPreviewParts = partial.parts.size > base.parts.size
            if ((!meaningfulContentObserved && !hasPreviewParts) || recoverableTerminalObserved ||
                interruptionEmitted) {
                return
            }
            val cleaned = partial.copy(
                parts = partial.parts.filterNot { it is UIMessagePart.Tool && !it.isExecuted },
                streamInterrupted = true,
                finishedAt = null,
            )
            update(hooks.finishStep(cleaned, newPartsFrom = base.parts.size).copy(
                streamInterrupted = true,
                finishedAt = null,
            ))
            interruptionEmitted = true
        }
        try {
            coroutineScope {
                var workFailure: Throwable? = null
                val work = launch {
                    try {
                        latest = withRetry(retry, onRetry = { events.emit(AgentEvent.Retrying(it)) }) {
                            val handler = StreamChunkHandler(params.model)
                            var attempt = stepStart
                            // 生成速度按本次尝试从首个 chunk 起的耗时计算，排除失败尝试、退避和首包等待。
                            var firstChunk: TimeMark? = null
                            request.provider.streamText(request.providerSetting, messages, params).collect { chunk ->
                                try {
                                    val mark = firstChunk ?: streamTimeSource.markNow().also { firstChunk = it }
                                    attempt = handler.handle(listOf(attempt), chunk).single()
                                    if (chunk is StreamChunk.Finish) {
                                        attempt = attempt.guardOutputLimit(chunk.finishReason, base.parts.size)
                                    }
                                    latest = attempt
                                    if (chunk.isMeaningfulAssistantContent()) meaningfulContentObserved = true
                                    if (chunk is StreamChunk.Finish) recoverableTerminalObserved = true
                                    val raw = attempt.withStepStats(base, mark.elapsedNow())
                                    lastRaw = raw
                                    preview(raw, newPartsFrom = base.parts.size)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Throwable) {
                                    // Merge and downstream failures are not network failures, so do not retry.
                                    throw StreamChunkHandlingException(e)
                                }
                            }
                            attempt.withStepStats(base, firstChunk?.elapsedNow() ?: Duration.ZERO)
                        }
                    } catch (e: Throwable) {
                        // 任何非取消导致的流式中断（包括中转站把上游断开包装成 SSE error / HttpException）
                        // 都应保留已生成的部分内容并提供续写，不要只认 IOException。
                        if (e !is CancellationException) emitInterruption()
                        // Keep the parent scope active so a partial stream can be emitted before propagating the failure.
                        workFailure = e
                    }
                }
                val redirect = launch {
                    hooks.awaitRedirect()
                    interrupted = true
                    work.cancel()
                }
                try {
                    work.join()
                } finally {
                    redirect.cancel()
                }
                workFailure?.let { failure ->
                    if (!(interrupted && failure is CancellationException)) throw failure
                }
            }
            return latest to interrupted
        } catch (e: StreamChunkHandlingException) {
            throw e.cause
        } catch (e: java.io.IOException) {
            emitInterruption()
            throw e
        }
    }

    private suspend fun generate(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        base: UIMessage,
    ): Pair<UIMessage, Boolean> {
        // 非流式拿不到首 token 时间，只能统计最后一次尝试的整个请求耗时
        var requestMark = TimeSource.Monotonic.markNow()
        var latest = base
        var interrupted = false
        coroutineScope {
            val work = launch {
                val result = withRetry(request.retry, onRetry = { events.emit(AgentEvent.Retrying(it)) }) {
                    requestMark = TimeSource.Monotonic.markNow()
                    request.provider.generateText(request.providerSetting, messages, params)
                }
                val requestTime = requestMark.elapsedNow()
                // 和流式一样只追加 part，不并进之前步骤的文本或推理里，否则 newPartsFrom 之后就不全是这一步的内容了。
                // 一次请求只有一份 usage；没有返回时保持为空，累加时沿用之前步骤的统计
                val generated = base.copy(
                    parts = base.parts + result.message.parts,
                    annotations = result.message.annotations.ifEmpty { base.annotations },
                    modelId = params.model.id,
                    usage = result.usage,
                    streamInterrupted = false,
                ).guardOutputLimit(
                    result.finishReason,
                    base.parts.size
                ).finishReasoning().withStepStats(base, requestTime)
                latest = generated
                preview(generated, newPartsFrom = base.parts.size)
            }
            val redirect = launch {
                hooks.awaitRedirect()
                interrupted = true
                work.cancel()
            }
            try {
                work.join()
            } finally {
                redirect.cancel()
            }
        }
        return latest to interrupted
    }

    // UIMessage 本身不保存结束原因。将标记随本步调用保存，等待审批后重建循环也不会漏掉。
    private fun UIMessage.guardOutputLimit(reason: String?, from: Int): UIMessage {
        when (val finish = reason?.trim()?.lowercase() ?: return this) {
            "length", "max_tokens", "max_output_tokens", "incomplete" -> Unit
            else -> if (!finish.startsWith("incomplete:")) return this
        }
        return copy(parts = parts.mapIndexed { index, part ->
            if (index >= from && part is UIMessagePart.Tool && !part.isExecuted) part.markTruncated() else part
        })
    }

    // 先判定整批，避免在遇到写操作或未知工具之前就并发启动读操作。
    private suspend fun executeTools() = coroutineScope {
        // Provider IDs may be blank or reused. During execution only notices are appended.
        val tools = checkNotNull(message).parts.mapIndexedNotNull { index, part ->
            if (part is UIMessagePart.Tool && !part.isExecuted) IndexedValue(index, part) else null
        }
        val readOnlyBatch = tools.all { (_, call) ->
            call.approvalState == ToolApprovalState.Auto && !call.isTruncated() &&
                findTool(call.toolName)?.isReadOnlySafe == true && call.hasCompleteArguments()
        }
        val permits = if (readOnlyBatch) Semaphore(4) else null
        class Read(val partIndex: Int, val streak: Int, val result: Deferred<UIMessagePart.Tool>)
        val reads = ArrayDeque<Read>()
        var guardNoticeAdded = false

        suspend fun publish(partIndex: Int, completed: UIMessagePart.Tool, streak: Int) {
            updateTool(partIndex, completed)
            if (streak == 3 && !guardNoticeAdded) {
                guardNoticeAdded = true
                appendGuardNotice(
                    "进度提醒",
                    "你已经连续 3 次用相同参数调用同一个工具，看起来没有进展。" +
                        "下一步请重新读屏/检查上一步结果，换一种做法；如果确实卡住或信息不足，直接向用户说明并询问，不要继续重复同样的操作。",
                )
            }
        }

        suspend fun drainReads(readyOnly: Boolean = false) {
            while (reads.isNotEmpty()) {
                val read = reads.first()
                if (readyOnly && !read.result.isCompleted) break
                publish(read.partIndex, read.result.await(), read.streak)
                reads.removeFirst()
            }
        }

        for ((partIndex, tool) in tools) {
            currentCoroutineContext().ensureActive()
            val fingerprint = "${tool.toolName}\n${tool.input}"
            if (fingerprint == lastToolFingerprint) {
                sameToolStreak++
            } else {
                lastToolFingerprint = fingerprint
                sameToolStreak = 1
            }

            val runs = tool.canRun()
            val blocked = runs && tool.isTruncated() && findTool(tool.toolName)?.requiresCompleteOutput() == true
            val permit = permits?.takeIf { sameToolStreak < 6 }
            // 在父协程取许可，排队期间不计时，拿到许可后再检查是否有插话。
            permit?.acquire()
            drainReads(readyOnly = permit != null)

            // MOD r14: 用户刚插话：不再执行旧计划里的工具，标记为跳过，让模型下一步重新决策
            if (hooks.hasPendingInput()) {
                permit?.release()
                drainReads()
                markSkipped(
                    partIndex,
                    tool,
                    "用户刚插入新消息，这一步按旧计划跳过了；请先按用户的新要求重新判断下一步，不要重复旧步骤。",
                )
                continue
            }

            // MOD r14: 防死胡同：连续多步用相同参数调同一个工具，直接停掉工具，让模型向用户交代
            if (sameToolStreak >= 6) {
                forceFinalAnswer = true
                markSkipped(
                    partIndex,
                    tool,
                    "防死胡同保护：已连续多次用相同参数调用 ${tool.toolName} 且没有进展，自动停止本次调用。",
                )
                if (!guardNoticeAdded) {
                    guardNoticeAdded = true
                    appendGuardNotice(
                        "防死胡同保护已触发",
                        "你已经连续 6 次用相同参数调用同一个工具，仍然没有进展，因此工具已被自动停用。" +
                            "现在不要再调用任何工具：请直接向用户说明卡在哪里、已经尝试过什么、当前屏幕/状态是什么，" +
                            "并询问用户下一步该怎么做。",
                    )
                }
                continue
            }

            if (blocked) {
                val rejected = tool.copy(output = errorOutput(TRUNCATED_ERROR), finishedAt = Clock.System.now())
                publish(partIndex, rejected, sameToolStreak)
                continue
            }

            // 只给真正运行的工具计时；开始时先写一次，界面才能在执行中实时显示耗时
            val started = if (runs) tool.copy(startedAt = Clock.System.now(), finishedAt = null) else tool
            if (runs) updateTool(partIndex, started)
            suspend fun complete(): UIMessagePart.Tool {
                val output = execute(started)
                return started.copy(output = output, finishedAt = if (runs) Clock.System.now() else started.finishedAt)
            }
            if (permit != null) {
                reads.addLast(Read(partIndex, sameToolStreak, async {
                    try {
                        complete()
                    } finally {
                        permit.release()
                    }
                }))
            } else {
                publish(partIndex, complete(), sameToolStreak)
            }
        }
        drainReads()
    }

    private suspend fun markSkipped(partIndex: Int, tool: UIMessagePart.Tool, reason: String) {
        updateTool(partIndex, tool.copy(output = errorOutput(reason), finishedAt = Clock.System.now()))
    }

    private suspend fun appendGuardNotice(title: String, text: String) {
        val current = checkNotNull(message)
        update(current.copy(parts = current.parts + UIMessagePart.Notice(title = title, text = text)))
    }

    private suspend fun updateTool(partIndex: Int, updated: UIMessagePart.Tool) {
        val current = checkNotNull(message)
        check(partIndex in current.parts.indices && current.parts[partIndex] is UIMessagePart.Tool)
        update(current.copy(parts = current.parts.toMutableList().also { it[partIndex] = updated }))
    }

    private suspend fun execute(tool: UIMessagePart.Tool): List<UIMessagePart> =
        when (val state = tool.approvalState) {
            is ToolApprovalState.Denied -> {
                val denialReason = state.reason.ifBlank { "No reason provided" }
                errorOutput(
                    error = "Tool execution denied by user. User denial reason: $denialReason",
                    extra = buildJsonObject { put("user_denial_reason", denialReason) },
                )
            }

            is ToolApprovalState.Answered -> listOf(UIMessagePart.Text(state.answer))
            ToolApprovalState.Auto, ToolApprovalState.Approved -> runTool(tool)
            ToolApprovalState.Pending -> error("Tool ${tool.toolCallId} is still waiting for approval")
        }

    private suspend fun runTool(tool: UIMessagePart.Tool): List<UIMessagePart> = try {
        val definition = findTool(tool.toolName)
        if (definition == null) {
            // MOD r40: 缺失工具不再静默变成一般错误，先交给上层落路由事件便于追踪模型尝试调用的名字
            // 保护触发的那一批用的还是停用之前的工具，只有下一步起才是空的
            val disabled = forceFinalAnswer && stepTools.isEmpty()
            hooks.onToolCallDropped(
                toolName = tool.toolName,
                activeTools = stepTools,
                reason = if (disabled) ToolCallDropReason.TOOLS_DISABLED else ToolCallDropReason.NOT_DECLARED,
            )
            error("Tool ${tool.toolName} not found")
        }
        val args = runCatching { json.parseToJsonElement(tool.input.ifBlank { "{}" }) }
            .getOrElse { error("Invalid tool arguments JSON for ${tool.toolName}: ${it.message}") }
        val configured = definition.timeoutMillis
        val timeout = when {
            configured == null -> defaultToolTimeoutMillis
            configured > 0L -> minOf(configured, MAX_SELF_MANAGED_TOOL_TIMEOUT_MILLIS)
            else -> MAX_SELF_MANAGED_TOOL_TIMEOUT_MILLIS
        }
        currentCoroutineContext().ensureActive()
        val output = withTimeout(timeout) {
            val policy = definition.needsApproval
            if (policy is SnapshotApproval) policy.execute(tool, definition, args) else definition.execute(args)
        }
        currentCoroutineContext().ensureActive()
        output.ifEmpty { listOf(UIMessagePart.Text(EMPTY_TOOL_OUTPUT)) }
    } catch (e: TimeoutCancellationException) {
        // 父任务的超时也是 TimeoutCancellationException，只有当前协程仍活跃时才是工具自身超时。
        currentCoroutineContext().ensureActive()
        errorOutput("工具执行超时 (tool timed out)。请检查执行结果后再决定是否重试。")
    } catch (e: CancellationException) {
        // 取消必须向上传播，否则停止生成会被误报为工具执行错误
        currentCoroutineContext().ensureActive()
        throw e
    } catch (e: Throwable) {
        currentCoroutineContext().ensureActive()
        // 工具结果会发给模型并存进会话，异常里 URL 带的 key、OkHttp 报出的非法头值都要先遮掉
        errorOutput(CredentialRedactor.redactText("[${e.javaClass.name}] ${e.message}\n${e.stackTraceToString()}"))
    }

    private fun findTool(name: String) = stepTools.find { it.name == name }

    private suspend fun update(updated: UIMessage) {
        message = updated
        events.emit(AgentEvent.MessageUpdated(updated))
    }

    // 生成中途的内容只发给调用方，这一步结束前循环内部一直基于原始内容合并
    private suspend fun preview(generating: UIMessage, newPartsFrom: Int): UIMessage {
        val rendered = hooks.previewStep(generating, newPartsFrom)
        events.emit(AgentEvent.MessageUpdated(rendered))
        return rendered
    }

    private suspend fun finish(reason: AgentFinishReason) {
        // MOD r18: 等待审批仍可插话；其它终态返回前原子关闭入口，避免界面已显示插话却无人消费。
        if (reason !is AgentFinishReason.AwaitingApproval) {
            hooks.sealPendingInput()
        }
        events.emit(AgentEvent.Finished(checkNotNull(message), reason))
    }
}

private fun Tool.requiresCompleteOutput() = rejectOnTruncatedOutput || name == "file_write" || name == "file_edit" ||
    name.endsWith("_write_file") || name.endsWith("_edit_file")

// A stream can end mid-argument even without a length finish reason. runTool reports the parse error.
private fun UIMessagePart.Tool.hasCompleteArguments(): Boolean = try {
    json.parseToJsonElement(input.ifBlank { "{}" })
    true
} catch (_: IllegalArgumentException) {
    false
}

private fun UIMessagePart.Tool.canRun() =
    approvalState == ToolApprovalState.Auto || approvalState == ToolApprovalState.Approved

private fun UIMessagePart.Tool.markTruncated() =
    copy(metadata = JsonObject(metadata.orEmpty() + (TRUNCATED_INPUT to JsonPrimitive(true))))

private fun UIMessagePart.Tool.isTruncated() = metadata?.get(TRUNCATED_INPUT) == JsonPrimitive(true)

private fun UIMessagePart?.isModelsTurn() =
    (this is UIMessagePart.Tool && isExecuted) || this is UIMessagePart.Notice

// 这一步新增的部分只有思考或空白文本，没有任何实际答复（正文、工具、媒体等）
private fun UIMessage.isReasoningOnlyStep(base: UIMessage): Boolean {
    val newParts = if (parts.size > base.parts.size) parts.drop(base.parts.size) else parts
    return newParts.isNotEmpty() && newParts.all { part ->
        part is UIMessagePart.Reasoning || (part is UIMessagePart.Text && part.text.isBlank())
    }
}

/**
 * Events that carry an actual assistant contribution. Structural, metadata, image and terminal events are
 * deliberately excluded so they cannot disable a safe network retry or mark a stream as interrupted.
 */
private fun StreamChunk.isMeaningfulAssistantContent(): Boolean = when (this) {
    is StreamChunk.TextDelta -> text.isNotEmpty()
    is StreamChunk.ReasoningDelta -> text.isNotEmpty()
    is StreamChunk.ToolCallStart -> toolName.isNotEmpty()
    is StreamChunk.ToolCallDelta -> toolNameDelta.isNotEmpty() || inputDelta.isNotEmpty()
    is StreamChunk.ToolCallOutput -> output.isNotEmpty()
    is StreamChunk.ServerToolStart -> toolName.isNotEmpty() || input != null
    is StreamChunk.ServerToolInputDelta -> inputDelta.isNotEmpty()
    is StreamChunk.ServerToolEnd -> input != null || output != null
    else -> false
}

private fun errorOutput(error: String, extra: JsonObject? = null): List<UIMessagePart> =
    listOf(UIMessagePart.Text(buildJsonObject {
        if (extra != null) extra.forEach { (key, value) -> put(key, value) }
        put("error", error)
    }.toString()))

// 把本步的 usage 和生成耗时累加到之前步骤的统计上；接收者只带本步的 usage
private fun UIMessage.withStepStats(stepBase: UIMessage, stepTime: Duration): UIMessage = copy(
    usage = stepBase.usage.sum(usage),
    generationTimeMs = (stepBase.generationTimeMs ?: 0L) + stepTime.inWholeMilliseconds,
    // 上下文占用只看最后一次请求，usage 是多步累计值；本步没返回 usage 时沿用之前步骤的
    lastUsage = usage ?: stepBase.lastUsage,
    stepCount = (stepBase.stepCount ?: 0) + 1,
)

private fun now() = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
