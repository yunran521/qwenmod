package me.rerere.ai.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.time.Duration.Companion.ZERO

class AgentLoopTest {
    private val model = Model(modelId = "test-model")
    private val provider = FakeProvider()
    private val hooks = RecordingHooks(model)

    private fun request(
        messages: List<UIMessage> = listOf(UIMessage.user("hi")),
        tools: List<Tool> = emptyList(),
        stream: Boolean = true,
        maxSteps: Int = 256,
        retry: RetryPolicy = RetryPolicy.NONE,
    ) = AgentRequest(
        provider = provider,
        providerSetting = ProviderSetting.OpenAI(),
        messages = messages,
        tools = { tools },
        stream = stream,
        maxSteps = maxSteps,
        retry = retry,
    )

    private suspend fun runToEnd(
        request: AgentRequest = request(),
        hooks: AgentHooks = this.hooks,
    ) = runAgent(request, hooks).toList()

    // 模拟会改内容的输出转换：给这一步新增的文本加后缀，之前步骤的文本不能被重复处理，也不能漏掉
    private val suffixHooks = object : AgentHooks by hooks {
        override suspend fun finishStep(message: UIMessage, newPartsFrom: Int) = message.copy(
            parts = message.parts.mapIndexed { index, part ->
                if (index >= newPartsFrom && part is UIMessagePart.Text) part.copy(text = part.text + "!") else part
            }
        )
    }

    @Test
    fun `reply without tool calls completes after one request`() = runTest {
        provider.stream {
            text("hello")
            finish()
        }

        val events = runToEnd()

        val finished = events.finished()
        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals(listOf("hello"), finished.message.texts())
        assertEquals(MessageRole.ASSISTANT, finished.message.role)
        assertEquals(model.id, finished.message.modelId)
        assertNotNull(finished.message.finishedAt)
        assertEquals(1, provider.requests.size)
        // 第一步还没有内容的助手消息不能发给模型
        assertEquals(listOf(MessageRole.USER), hooks.prepared.single().map { it.role })
        assertEquals(setOf(finished.message.id), events.messageIds())
    }

    @Test
    fun `tool results go back to the model inside the same assistant message`() = runTest {
        val received = mutableListOf<JsonElement>()
        val search = tool("search") { args ->
            received += args
            listOf(UIMessagePart.Text("result"))
        }
        provider.stream {
            toolCall("call-1", "search", """{"q":"kotlin"}""")
            finish()
        }
        provider.stream {
            text("answer")
            finish()
        }

        val finished = runToEnd(request(tools = listOf(search))).finished()

        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals("kotlin", received.single().jsonObject["q"]?.jsonPrimitive?.content)
        assertEquals("result", finished.message.tool("call-1").outputText())
        assertEquals(listOf("answer"), finished.message.texts())
        // 第二步发给模型的是带工具结果的同一条助手消息，工具声明来自 AgentRequest
        val second = provider.requests[1]
        assertEquals(finished.message.id, second.messages.last().id)
        assertTrue(second.messages.last().tool("call-1").isExecuted)
        assertEquals(listOf("search"), second.params.tools.map { it.name })
        // 第二步新生成的 part 从工具调用之后开始
        assertEquals(listOf(0, 1), hooks.newPartsFrom)
    }

    @Test
    fun `a tool needing approval holds back the whole batch`() = runTest {
        val executed = mutableListOf<String>()
        val tools = listOf(
            tool("write", needsApproval = true) {
                executed += "write"
                ok()
            },
            tool("read") {
                executed += "read"
                ok()
            },
        )
        provider.stream {
            toolCall("call-1", "write")
            toolCall("call-2", "read")
            finish()
        }

        val finished = runToEnd(request(tools = tools)).finished()

        assertEquals(AgentFinishReason.AwaitingApproval(setOf("call-1")), finished.reason)
        assertEquals(ToolApprovalState.Pending, finished.message.tool("call-1").approvalState)
        assertEquals(ToolApprovalState.Auto, finished.message.tool("call-2").approvalState)
        assertTrue(executed.isEmpty())
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun `snapshot approval belongs to the decided call even when auto siblings share metadata`() = runTest {
        val policy = SnapshotApproval { args ->
            if ("write" in args.jsonObject) "one" else null
        }
        val other = SnapshotApproval { "one" }
        val guarded = Tool("guarded", "", needsApproval = policy) {
            assertFalse(other.isApproved("one"))
            assertFalse(policy.isApproved("two"))
            listOf(UIMessagePart.Text(if (policy.isApproved("one")) "approved" else "automatic"))
        }
        val metadata = Json.parseToJsonElement("""{"existing":"kept"}""").jsonObject
        val write = UIMessagePart.Tool("write", "guarded", """{"write":true}""", metadata = metadata)
        val waiting = runToEnd(request(listOf(assistant(write)), listOf(guarded))).finished()
        assertEquals(AgentFinishReason.AwaitingApproval(setOf("write")), waiting.reason)
        val card = waiting.message.tool("write")
        assertEquals(metadata["existing"], card.metadata?.get("existing"))
        val sibling = card.copy(toolCallId = "read", input = "{}", approvalState = ToolApprovalState.Auto)
        val approved = assistant(card, sibling).withApproval("write", ToolApprovalState.Approved)
        provider.stream {
            text("done")
            finish()
        }
        val resumed = runToEnd(request(listOf(approved), listOf(guarded.copy()))).finished()
        assertEquals("approved", resumed.message.tool("write").outputText())
        assertEquals("automatic", resumed.message.tool("read").outputText())
        assertFalse(policy.isApproved("one"))
    }

    @Test
    fun `resuming after approval runs every remaining tool in call order`() = runTest {
        val executed = mutableListOf<String>()
        val tools = listOf(
            tool("write", needsApproval = true) {
                executed += "write"
                ok()
            },
            tool("read") {
                executed += "read"
                ok()
            },
        )
        val user = UIMessage.user("hi")
        provider.stream {
            toolCall("call-1", "write")
            toolCall("call-2", "read")
            finish()
        }
        val waiting = runToEnd(request(messages = listOf(user), tools = tools)).finished().message

        provider.stream {
            text("done")
            finish()
        }
        val approved = waiting.withApproval("call-1", ToolApprovalState.Approved)
        val finished = runToEnd(request(messages = listOf(user, approved), tools = tools)).finished()

        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals(listOf("write", "read"), executed)
        assertEquals(waiting.id, finished.message.id)
        assertTrue(provider.requests[1].messages.last().getTools().all { it.isExecuted })
    }

    @Test
    fun `resuming re-checks approval for tools that have not been decided`() = runTest {
        var executed = false
        val tools = listOf(tool("shell", needsApproval = true) {
            executed = true
            ok()
        })
        val message = assistant(UIMessagePart.Tool("call-1", "shell", "{}"))

        val finished = runToEnd(request(messages = listOf(UIMessage.user("hi"), message), tools = tools)).finished()

        assertEquals(AgentFinishReason.AwaitingApproval(setOf("call-1")), finished.reason)
        assertFalse(executed)
        assertTrue(provider.requests.isEmpty())
    }

    @Test
    fun `denied and answered tools get outputs without executing`() = runTest {
        val executed = mutableListOf<String>()
        val tools = listOf(
            tool("ask_user", needsApproval = true) {
                executed += "ask_user"
                ok()
            },
            tool("delete", needsApproval = true) {
                executed += "delete"
                ok()
            },
        )
        val message = assistant(
            UIMessagePart.Tool("call-1", "ask_user", "{}", approvalState = ToolApprovalState.Answered("blue")),
            UIMessagePart.Tool("call-2", "delete", "{}", approvalState = ToolApprovalState.Denied("too risky")),
        )
        provider.stream {
            text("ok")
            finish()
        }

        val finished = runToEnd(request(messages = listOf(UIMessage.user("hi"), message), tools = tools)).finished()

        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals("blue", finished.message.tool("call-1").outputText())
        assertTrue(finished.message.tool("call-2").outputText().contains("too risky"))
        val denied = Json.parseToJsonElement(finished.message.tool("call-2").outputText()).jsonObject
        assertEquals("too risky", denied["user_denial_reason"]?.jsonPrimitive?.content)
        assertNull(denied["reason"])
        assertTrue(executed.isEmpty())
        // 没有真正运行的工具不计时
        assertNull(finished.message.tool("call-1").startedAt)
        assertNull(finished.message.tool("call-2").startedAt)
    }

    @Test
    fun `stopping during tool execution keeps results of tools that already ran`() = runTest {
        val secondStarted = CompletableDeferred<Unit>()
        val tools = listOf(
            tool("first") { listOf(UIMessagePart.Text("first done")) },
            tool("second") {
                secondStarted.complete(Unit)
                awaitCancellation()
            },
        )
        provider.stream {
            toolCall("call-1", "first")
            toolCall("call-2", "second")
            finish()
        }

        val events = mutableListOf<AgentEvent>()
        val job = launch { runAgent(request(tools = tools), hooks).toList(events) }
        secondStarted.await()
        job.cancelAndJoin()

        val last = (events.last() as AgentEvent.MessageUpdated).message
        assertEquals("first done", last.tool("call-1").outputText())
        assertNotNull(last.tool("call-1").startedAt)
        assertNotNull(last.tool("call-1").finishedAt)
        assertFalse(last.tool("call-2").isExecuted)
        // 开始执行时就写入了 startedAt，界面能实时计时
        assertNotNull(last.tool("call-2").startedAt)
        assertNull(last.tool("call-2").finishedAt)
    }

    @Test
    fun `tool failures are reported to the model and the run continues`() = runTest {
        val tools = listOf(tool("broken") { throw IllegalStateException("disk full") })
        provider.stream {
            toolCall("call-1", "broken")
            finish()
        }
        provider.stream {
            text("sorry")
            finish()
        }

        val finished = runToEnd(request(tools = tools)).finished()

        val output = finished.message.tool("call-1").outputText()
        assertTrue(output.contains("IllegalStateException"))
        assertTrue(output.contains("disk full"))
        assertEquals(AgentFinishReason.Completed, finished.reason)
    }

    @Test
    fun `tool failure text sent to the model hides credentials in urls`() = runTest {
        val tools = listOf(
            tool("mcp_search") {
                throw IOException(
                    "Connect timeout has expired [url=http://mcp.example.com/mcp?key=SECRET-123, connect_timeout=unknown ms]",
                    IllegalStateException("retry https://user:hunter2@example.com/api?token=SECRET-456"),
                )
            }
        )
        provider.stream {
            toolCall("call-1", "mcp_search")
            finish()
        }
        provider.stream {
            text("sorry")
            finish()
        }

        val output = runToEnd(request(tools = tools)).finished().message.tool("call-1").outputText()

        assertFalse(output, output.contains("SECRET"))
        assertFalse(output, output.contains("hunter2"))
        assertTrue(output, output.contains("java.io.IOException"))
        assertTrue(output, output.contains("Connect timeout has expired"))
        assertTrue(output, output.contains("mcp.example.com/mcp?key="))
    }

    @Test
    fun `invalid arguments and unknown tools are reported instead of executed`() = runTest {
        var executed = false
        val tools = listOf(tool("search") {
            executed = true
            ok()
        })
        provider.stream {
            toolCall("call-1", "search", "{bad")
            toolCall("call-2", "missing")
            finish()
        }
        provider.stream {
            text("ok")
            finish()
        }

        val message = runToEnd(request(tools = tools)).finished().message

        assertTrue(message.tool("call-1").outputText().contains("Invalid tool arguments JSON for search"))
        assertTrue(message.tool("call-2").outputText().contains("Tool missing not found"))
        assertFalse(executed)
    }

    @Test
    fun `a tool returning nothing still counts as executed and does not run again`() = runTest {
        var runs = 0
        val tools = listOf(tool("silent") {
            runs++
            emptyList()
        })
        provider.stream {
            toolCall("call-1", "silent")
            finish()
        }
        provider.stream {
            toolCall("call-2", "silent")
            finish()
        }
        provider.stream {
            text("done")
            finish()
        }

        val message = runToEnd(request(tools = tools)).finished().message

        assertEquals(2, runs)
        assertTrue(message.getTools().all { it.isExecuted })
    }

    @Test
    fun `tools added while running are declared and executable from the next step`() = runTest {
        val weather = tool("weather") { listOf(UIMessagePart.Text("sunny")) }
        var active = emptyList<Tool>()
        val requestTools = tool("request_tools") {
            active = active + weather
            ok()
        }
        active = listOf(requestTools)
        provider.stream {
            toolCall("call-1", "request_tools")
            finish()
        }
        provider.stream {
            toolCall("call-2", "weather")
            finish()
        }
        provider.stream {
            text("done")
            finish()
        }

        val message = runToEnd(request().copy(tools = { active })).finished().message

        assertEquals(
            listOf(listOf("request_tools"), listOf("request_tools", "weather"), listOf("request_tools", "weather")),
            provider.requests.map { request -> request.params.tools.map { it.name } },
        )
        assertEquals("sunny", message.tool("call-2").outputText())
    }

    @Test
    fun `a steer that skips the request does not lose a tool added just before`() = runTest {
        var active = emptyList<Tool>()
        var prepared = 0
        var pending: UIMessagePart? = null
        val requestTools = tool("request_tools") {
            active = active + tool("weather") { listOf(UIMessagePart.Text("sunny")) }
            ok()
        }
        active = listOf(requestTools)
        val steerHooks = object : AgentHooks by hooks {
            override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
                // 补入 weather 之后、发出请求之前插话，这一步不请求模型
                if (++prepared == 2) pending = notice("steer")
                return hooks.prepareStep(messages)
            }

            override suspend fun pendingParts() = listOfNotNull(pending).also { pending = null }

            override suspend fun hasPendingInput() = pending != null
        }
        provider.stream {
            toolCall("call-1", "request_tools")
            finish()
        }
        provider.stream {
            toolCall("call-2", "weather")
            finish()
        }
        provider.stream {
            text("done")
            finish()
        }

        val message = runToEnd(request().copy(tools = { active }), steerHooks).finished().message

        assertEquals(
            listOf(listOf("request_tools"), listOf("request_tools", "weather"), listOf("request_tools", "weather")),
            provider.requests.map { request -> request.params.tools.map { it.name } },
        )
        assertTrue(message.parts.any { it == notice("steer") })
        assertEquals("sunny", message.tool("call-2").outputText())
    }

    @Test
    fun `a tool added by an earlier call in the same batch cannot skip approval`() = runTest {
        var executed = false
        val shell = tool("shell", needsApproval = true) {
            executed = true
            ok()
        }
        var active = emptyList<Tool>()
        val requestTools = tool("request_tools") {
            active = active + shell
            ok()
        }
        active = listOf(requestTools)
        // 同一批里先点菜再调用：审批在这一批执行之前就判断完了，那时还没有 shell 的定义
        provider.stream {
            toolCall("call-1", "request_tools")
            toolCall("call-2", "shell")
            finish()
        }
        provider.stream {
            toolCall("call-3", "shell")
            finish()
        }

        val dropHooks = DropHooks(hooks)
        val finished = runToEnd(request().copy(tools = { active }), dropHooks).finished()

        assertFalse(executed)
        // 记录的是判断时那份工具，不是已经补入之后的
        assertEquals(
            listOf(Triple("shell", listOf("request_tools"), ToolCallDropReason.NOT_DECLARED)),
            dropHooks.dropped,
        )
        assertTrue(finished.message.tool("call-2").outputText().contains("not found"))
        assertEquals(AgentFinishReason.AwaitingApproval(setOf("call-3")), finished.reason)
    }

    @Test
    fun `no tool is declared or executed once the repeated call guard stops the loop`() = runTest {
        var otherExecuted = false
        val tools = listOf(
            tool("search"),
            tool("other") {
                otherExecuted = true
                ok()
            },
        )
        repeat(6) { index ->
            provider.stream {
                toolCall("call-$index", "search")
                finish()
            }
        }
        provider.stream {
            toolCall("call-other", "other")
            finish()
        }
        provider.stream {
            text("stuck")
            finish()
        }

        val dropHooks = DropHooks(hooks)
        val finished = runToEnd(request(tools = tools), dropHooks).finished()

        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals(listOf("search", "other"), provider.requests[5].params.tools.map { it.name })
        assertEquals(
            listOf(Triple("other", emptyList<String>(), ToolCallDropReason.TOOLS_DISABLED)),
            dropHooks.dropped,
        )
        assertTrue(provider.requests.drop(6).all { it.params.tools.isEmpty() })
        assertFalse(otherExecuted)
    }

    @Test
    fun `pausing after tools ends the run before the next request and a rerun continues`() = runTest {
        val pausing = object : AgentHooks by hooks {
            val asked = mutableListOf<UIMessage>()

            override suspend fun shouldPause(message: UIMessage): Boolean {
                asked += message
                return true
            }
        }
        provider.stream {
            toolCall("call-1", "search")
            finish()
        }

        val paused = runToEnd(request(tools = listOf(tool("search"))), pausing).finished()

        assertEquals(AgentFinishReason.Paused, paused.reason)
        assertTrue(paused.message.tool("call-1").isExecuted)
        assertEquals(1, provider.requests.size)
        assertTrue(pausing.asked.single().tool("call-1").isExecuted)

        // 接着这条消息再运行：工具已经执行完，不会还没请求模型就再次暂停
        provider.stream {
            text("done")
            finish()
        }
        val finished = runToEnd(
            request(messages = listOf(UIMessage.user("hi"), paused.message), tools = listOf(tool("search"))),
            pausing,
        ).finished()

        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals(listOf("done"), finished.message.texts())
        assertEquals(1, pausing.asked.size)
    }

    @Test
    fun `step limit ends the run after the last request's tools are executed`() = runTest {
        provider.stream {
            toolCall("call-1", "search")
            finish()
        }

        val finished = runToEnd(request(tools = listOf(tool("search")), maxSteps = 1)).finished()

        assertEquals(AgentFinishReason.StepLimitReached, finished.reason)
        assertTrue(finished.message.tool("call-1").isExecuted)
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun `finishStep only has to process the parts produced by the current step`() = runTest {
        provider.stream {
            text("checking")
            toolCall("call-1", "search")
            finish()
        }
        provider.stream {
            text("done")
            finish()
        }

        val message = runToEnd(request(tools = listOf(tool("search"))), suffixHooks).finished().message

        assertEquals(listOf("checking!", "done!"), message.texts())
        // 下一步发给模型的是处理后的内容
        assertEquals(listOf("checking!"), provider.requests[1].messages.last().texts())
    }

    @Test
    fun `preview output is only emitted and never merged back into the step`() = runTest {
        val previewHooks = object : AgentHooks by hooks {
            override suspend fun previewStep(message: UIMessage, newPartsFrom: Int) = message.copy(
                parts = message.parts.map { part ->
                    if (part is UIMessagePart.Text) part.copy(text = part.text.uppercase()) else part
                }
            )
        }
        provider.stream {
            emit(StreamChunk.TextStart("text"))
            emit(StreamChunk.TextDelta("text", "hel"))
            emit(StreamChunk.TextDelta("text", "lo"))
            emit(StreamChunk.TextEnd("text"))
            finish()
        }

        val events = runToEnd(hooks = previewHooks)

        val previews = events.filterIsInstance<AgentEvent.MessageUpdated>().dropLast(1).map { it.message.texts() }
        assertTrue(listOf("HEL") in previews)
        assertTrue(listOf("HELLO") in previews)
        // 这一步结束时拿到的是原始内容，预览时的改动不会混进去
        assertEquals(listOf("hello"), events.finished().message.texts())
    }

    @Test
    fun `usage accumulates across steps while context tokens follow the last request`() = runTest {
        provider.stream {
            toolCall("call-1", "search")
            usage(100, 10)
            finish()
        }
        provider.stream {
            text("answer")
            usage(150, 20)
            finish()
        }

        val message = runToEnd(request(tools = listOf(tool("search")))).finished().message

        assertEquals(250, message.usage?.promptTokens)
        assertEquals(30, message.usage?.completionTokens)
        assertEquals(TokenUsage(promptTokens = 150, completionTokens = 20, totalTokens = 170), message.lastUsage)
        assertEquals(2, message.stepCount)
        assertNotNull(message.generationTimeMs)
    }

    @Test
    fun `partial text blocks retries and survives serialization with the interruption flag`() = runTest {
        provider.stream {
            text("partial")
            throw IOException("connection reset")
        }
        provider.stream {
            text("full")
            finish()
        }

        val events = mutableListOf<AgentEvent>()
        val error = runCatching {
            runAgent(request(retry = RetryPolicy.NETWORK), hooks).collect { events += it }
        }.exceptionOrNull()

        assertTrue(error is IOException)
        assertEquals(1, provider.requests.size)
        val interrupted = events.filterIsInstance<AgentEvent.MessageUpdated>().last().message
        assertEquals(listOf("partial"), interrupted.texts())
        assertTrue(interrupted.streamInterrupted)
        assertEquals(interrupted, Json.decodeFromString<UIMessage>(Json.encodeToString(interrupted)))
        assertEquals(1, events.messageIds().size)
        assertEquals(1, events.count {
            it is AgentEvent.MessageUpdated && it.message.streamInterrupted
        })
    }

    @Test
    fun `stream interruption finishes raw content instead of re-transforming preview`() = runTest {
        val transformHooks = object : AgentHooks by hooks {
            override suspend fun previewStep(message: UIMessage, newPartsFrom: Int) = message.copy(
                parts = message.parts.mapIndexed { index, part ->
                    if (index >= newPartsFrom && part is UIMessagePart.Text) part.copy(text = part.text + "!") else part
                }
            )

            override suspend fun finishStep(message: UIMessage, newPartsFrom: Int) = message.copy(
                parts = message.parts.mapIndexed { index, part ->
                    if (index >= newPartsFrom && part is UIMessagePart.Text) part.copy(text = part.text + "!") else part
                }
            )
        }
        provider.stream {
            text("partial")
            throw IOException("connection reset")
        }

        val events = mutableListOf<AgentEvent>()
        val error = runCatching {
            runAgent(request(), transformHooks).collect { events += it }
        }.exceptionOrNull()

        assertTrue(error is IOException)
        val interrupted = events.filterIsInstance<AgentEvent.MessageUpdated>().last().message
        // 预览已经带过一次后缀，收尾只能对原始内容再处理一次，不能变成 partial!!
        assertEquals(listOf("partial!"), interrupted.texts())
        assertTrue(interrupted.streamInterrupted)
    }

    @Test
    fun `partial reasoning blocks retries and marks the stream interrupted`() = runTest {
        provider.stream {
            emit(StreamChunk.ReasoningStart("reasoning"))
            emit(StreamChunk.ReasoningDelta("reasoning", "still thinking"))
            throw IOException("Software caused connection abort")
        }
        provider.stream {
            text("full")
            finish()
        }

        val events = mutableListOf<AgentEvent>()
        val error = runCatching {
            runAgent(request(retry = RetryPolicy.NETWORK), hooks).collect { events += it }
        }.exceptionOrNull()

        assertTrue(error is IOException)
        assertEquals(1, provider.requests.size)
        val interrupted = events.filterIsInstance<AgentEvent.MessageUpdated>().last().message
        assertTrue(interrupted.streamInterrupted)
        assertEquals("still thinking", interrupted.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
    }

    @Test
    fun `metadata-only reasoning preview still marks the stream interrupted`() = runTest {
        val metadata = buildJsonObject { put("reasoning_details", "summary") }
        provider.stream {
            emit(StreamChunk.ReasoningStart("reasoning", metadata))
            emit(StreamChunk.ReasoningDelta("reasoning", "", metadata))
            throw IOException("stream was reset: CANCEL")
        }

        val events = mutableListOf<AgentEvent>()
        val error = runCatching {
            runAgent(request(retry = RetryPolicy.NONE), hooks).collect { events += it }
        }.exceptionOrNull()

        assertTrue(error is IOException)
        val interrupted = events.filterIsInstance<AgentEvent.MessageUpdated>().last().message
        assertTrue(interrupted.streamInterrupted)
        assertTrue(interrupted.parts.any { it is UIMessagePart.Reasoning })
    }

    @Test
    fun `reasoning-only completed stream is marked interrupted for continuation`() = runTest {
        val metadata = buildJsonObject { put("reasoning_details", "summary") }
        provider.stream {
            emit(StreamChunk.ReasoningStart("reasoning", metadata))
            emit(StreamChunk.ReasoningDelta("reasoning", "", metadata))
            // 有些供应商会额外发一个空的文本壳，不能因此把空收尾当正常完成
            emit(StreamChunk.TextStart("text"))
            emit(StreamChunk.TextDelta("text", ""))
            emit(StreamChunk.TextEnd("text"))
            finish()
        }

        val events = runToEnd()

        val finished = events.finished()
        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertTrue(finished.message.streamInterrupted)
        assertNull(finished.message.finishedAt)
        assertTrue(finished.message.parts.any { it is UIMessagePart.Reasoning })
    }

    @Test
    fun `reasoning followed by a real answer is not marked interrupted`() = runTest {
        provider.stream {
            emit(StreamChunk.ReasoningStart("reasoning"))
            emit(StreamChunk.ReasoningDelta("reasoning", "thinking"))
            emit(StreamChunk.ReasoningEnd("reasoning"))
            text("answer")
            finish()
        }

        val finished = runToEnd().finished()

        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertFalse(finished.message.streamInterrupted)
        assertNotNull(finished.message.finishedAt)
    }

    @Test
    fun `relay stream error after partial content keeps it and marks the stream interrupted`() = runTest {
        provider.stream {
            text("partial")
            throw me.rerere.ai.util.HttpException("Software caused connection abort")
        }
        provider.stream {
            text("full")
            finish()
        }

        val events = mutableListOf<AgentEvent>()
        val error = runCatching {
            runAgent(request(retry = RetryPolicy.NETWORK), hooks).collect { events += it }
        }.exceptionOrNull()

        assertTrue(error is me.rerere.ai.util.HttpException)
        assertEquals(1, provider.requests.size)
        val interrupted = events.filterIsInstance<AgentEvent.MessageUpdated>().last().message
        assertEquals(listOf("partial"), interrupted.texts())
        assertTrue(interrupted.streamInterrupted)
        assertEquals(1, events.messageIds().size)
    }

    @Test
    fun `stream retry remains enabled before the first chunk`() = runTest {
        provider.stream { throw IOException("connection reset") }
        provider.stream {
            text("full")
            finish()
        }

        val events = runToEnd(request(retry = RetryPolicy.NETWORK))

        val retrying = events.filterIsInstance<AgentEvent.Retrying>().single()
        assertEquals(1, retrying.attempt.retry)
        assertEquals(3, retrying.attempt.maxRetries)
        assertEquals(listOf("full"), events.finished().message.texts())
        assertEquals(2, provider.requests.size)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `stream retry measures generation from the first chunk of the successful attempt`() = runTest {
        val previous = assistant(UIMessagePart.Text("before")).copy(generationTimeMs = 50L, stepCount = 1)
        provider.stream {
            delay(100)
            emit(StreamChunk.TextStart("empty"))
            emit(StreamChunk.TextDelta("empty", ""))
            delay(200)
            throw IOException("connection reset")
        }
        provider.stream {
            delay(300)
            emit(StreamChunk.TextStart("answer"))
            delay(40)
            emit(StreamChunk.TextDelta("answer", "recovered"))
            delay(60)
            emit(StreamChunk.TextEnd("answer"))
            usage(100, 10)
            finish()
        }

        val events = mutableListOf<AgentEvent>()
        AgentLoop(
            request(messages = listOf(UIMessage.user("hi"), previous), retry = RetryPolicy.NETWORK),
            hooks,
            events = FlowCollector { events += it },
            streamTimeSource = testScheduler.timeSource,
        ).run()

        // 总耗时含失败的 300ms、退避 1s、成功请求首包前的 300ms 和首包后的 100ms。
        assertEquals(1_700L, testScheduler.currentTime)
        assertEquals(1, events.filterIsInstance<AgentEvent.Retrying>().size)
        assertEquals(setOf(previous.id), events.messageIds())
        val result = events.finished().message
        assertEquals(previous.createdAt, result.createdAt)
        assertEquals(2, result.stepCount)
        assertEquals(listOf("before", "recovered"), result.texts())
        assertEquals(150L, result.generationTimeMs)
        val preview = events.filterIsInstance<AgentEvent.MessageUpdated>().first { "recovered" in it.message.texts() }
        assertEquals(90L, preview.message.generationTimeMs)
    }

    @Test
    fun `stream retry eligibility matrix ignores non-content events`() = runTest {
        data class Case(
            val name: String,
            val shouldRetry: Boolean,
            val firstStream: suspend FlowCollector<StreamChunk>.() -> Unit,
        )

        val cases = listOf(
            Case("metadata-only", true) {
                emit(StreamChunk.ReasoningStart("reasoning", metadata = buildJsonObject {
                    put("signature", "metadata")
                }))
            },
            Case("empty-content", true) {
                emit(StreamChunk.TextStart("text"))
                emit(StreamChunk.TextDelta("text", ""))
                emit(StreamChunk.TextEnd("text"))
            },
            Case("image-only", true) {
                emit(StreamChunk.ImageStart("image"))
                emit(StreamChunk.ImageDelta("image", "AAA"))
                emit(StreamChunk.ImageEnd("image"))
            },
            Case("role-only", true) {
                emit(StreamChunk.TextStart("role-only"))
            },
            Case("normal-finish", false) {
                finish()
            },
            Case("partial-text", false) {
                text("partial")
            },
        )

        cases.forEach { case ->
            val candidate = FakeProvider()
            candidate.stream {
                case.firstStream(this)
                throw IOException("connection reset")
            }
            candidate.stream {
                text("recovered")
                finish()
            }
            val events = mutableListOf<AgentEvent>()
            val failure = runCatching {
                runAgent(
                    AgentRequest(
                        provider = candidate,
                        providerSetting = ProviderSetting.OpenAI(),
                        messages = listOf(UIMessage.user("hi")),
                        tools = { emptyList() },
                        stream = true,
                        retry = RetryPolicy(maxRetries = 1, initialDelay = ZERO),
                    ),
                    RecordingHooks(model),
                ).collect { events += it }
            }.exceptionOrNull()

            if (case.shouldRetry) {
                assertNull("${case.name} should recover", failure)
                assertEquals("${case.name} should retry once", 2, candidate.requests.size)
                assertEquals(listOf("recovered"), events.finished().message.texts())
                assertEquals(setOf(events.finished().message.id), events.messageIds())
                assertFalse(events.filterIsInstance<AgentEvent.MessageUpdated>().any { it.message.streamInterrupted })
            } else {
                assertTrue("${case.name} should propagate the callback error", failure is IOException)
                assertEquals("${case.name} must not retry", 1, candidate.requests.size)
                val interrupted = events.filterIsInstance<AgentEvent.MessageUpdated>()
                    .any { it.message.streamInterrupted }
                assertEquals(
                    "${case.name} interruption state",
                    case.name == "partial-text",
                    interrupted,
                )
            }
        }
    }

    @Test
    fun `stream interruption drops pending tools but keeps executed tools`() = runTest {
        val executed = UIMessagePart.Tool(
            toolCallId = "done",
            toolName = "search",
            input = "{}",
            output = ok(),
        )
        provider.stream {
            text("partial")
            toolCall("pending", "search")
            throw IOException("connection reset")
        }

        val events = mutableListOf<AgentEvent>()
        val error = runCatching {
            runAgent(
                request(
                    messages = listOf(UIMessage.user("hi"), assistant(executed)),
                    tools = listOf(tool("search")),
                    retry = RetryPolicy.NETWORK,
                ),
                hooks,
            ).collect { events += it }
        }.exceptionOrNull()

        assertTrue(error is IOException)
        val interrupted = events.filterIsInstance<AgentEvent.MessageUpdated>().last().message
        assertTrue(interrupted.streamInterrupted)
        assertTrue(interrupted.parts.any { it is UIMessagePart.Tool && it.toolCallId == "done" })
        assertTrue(interrupted.parts.none { it is UIMessagePart.Tool && it.toolCallId == "pending" })
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun `failures in the collector are not retried as network errors`() = runTest {
        provider.stream {
            text("hello")
            finish()
        }

        val error = runCatching {
            runAgent(request(retry = RetryPolicy.NETWORK), hooks).collect { event ->
                if (event is AgentEvent.MessageUpdated) throw IOException("ui failed")
            }
        }.exceptionOrNull()

        assertTrue(error is IOException)
        assertEquals("ui failed", error?.message)
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun `errors other than network failures are not retried`() = runTest {
        provider.stream { throw IllegalArgumentException("bad request") }

        val error = runCatching { runToEnd(request(retry = RetryPolicy.NETWORK)) }.exceptionOrNull()

        assertTrue(error is IllegalArgumentException)
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun `non-streaming steps merge into the same message`() = runTest {
        provider.result(
            assistant(UIMessagePart.Text("let me search"), UIMessagePart.Tool("call-1", "search", "{}")),
            usage = TokenUsage(promptTokens = 10, completionTokens = 2),
        )
        provider.result(
            UIMessage.assistant("answer"),
            usage = TokenUsage(promptTokens = 20, completionTokens = 3),
        )

        val events = runToEnd(request(tools = listOf(tool("search")), stream = false))

        val finished = events.finished()
        val message = finished.message
        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertTrue(message.tool("call-1").isExecuted)
        assertEquals(listOf("let me search", "answer"), message.texts())
        assertEquals(30, message.usage?.promptTokens)
        assertEquals(TokenUsage(promptTokens = 20, completionTokens = 3), message.lastUsage)
        assertEquals(setOf(message.id), events.messageIds())
    }

    @Test
    fun `non-streaming text after a step that ended with text is still transformed`() = runTest {
        provider.result(assistant(UIMessagePart.Tool("call-1", "search", "{}"), UIMessagePart.Text("before")))
        provider.result(UIMessage.assistant("after"))

        val message = runToEnd(request(tools = listOf(tool("search")), stream = false), suffixHooks)
            .finished().message

        assertEquals(listOf("before!", "after!"), message.texts())
    }

    @Test
    fun `pending parts start a new turn and go out with the first request`() = runTest {
        val noticeHooks = PendingHooks(hooks, listOf(notice("a")))
        provider.stream {
            text("seen")
            finish()
        }

        val events = runToEnd(hooks = noticeHooks)

        val message = events.finished().message
        assertEquals(notice("a"), message.parts.first())
        assertEquals(listOf("seen"), message.texts())
        assertEquals(model.id, message.modelId)
        assertEquals(notice("a"), provider.requests.single().messages.last().parts.single())
        // 追加的 part 不算这一步生成的
        assertEquals(listOf(1), hooks.newPartsFrom)
        assertEquals(setOf(message.id), events.messageIds())
    }

    @Test
    fun `a notice before the first request and its retries use the assigned usage id`() = runTest {
        val id = kotlin.uuid.Uuid.random()
        provider.stream {
            emit(StreamChunk.TextStart("empty"))
            emit(StreamChunk.TextDelta("empty", ""))
            throw IOException("connection reset")
        }
        provider.stream {
            text("full")
            usage(10, 2)
            usage(10, 2)
            finish()
        }

        val events = runToEnd(
            request(retry = RetryPolicy.NETWORK).copy(messageId = id),
            PendingHooks(hooks, listOf(notice("queued"))),
        )

        val message = events.finished().message
        assertEquals(2, provider.requests.size)
        assertEquals(1, events.filterIsInstance<AgentEvent.Retrying>().size)
        assertEquals(setOf(id), events.messageIds())
        assertEquals(id, message.id)
        assertEquals(notice("queued"), message.parts.first())
        assertEquals(listOf("full"), message.texts())
        assertEquals(10, message.usage?.promptTokens)
        assertEquals(2, message.usage?.completionTokens)
    }

    @Test
    fun `pending parts are appended after executed tools`() = runTest {
        val noticeHooks = PendingHooks(hooks, emptyList(), listOf(notice("a")))
        provider.stream {
            toolCall("call-1", "search")
            finish()
        }
        provider.stream {
            text("done")
            finish()
        }

        val message = runToEnd(request(tools = listOf(tool("search"))), noticeHooks).finished().message

        assertEquals(
            listOf(UIMessagePart.Tool::class, UIMessagePart.Notice::class, UIMessagePart.Text::class),
            message.parts.map { it::class },
        )
        assertEquals(notice("a"), provider.requests[1].messages.last().parts.last())
    }

    @Test
    fun `a message ending with a notice is answered as a new turn`() = runTest {
        val noticeHooks = PendingHooks(hooks, listOf(notice("b")))
        provider.stream {
            text("handled")
            finish()
        }

        val message = runToEnd(
            request(messages = listOf(UIMessage.user("hi"), assistant(notice("a")))),
            noticeHooks,
        ).finished().message

        assertEquals(listOf(notice("a"), notice("b")), message.parts.take(2))
        assertEquals(listOf("handled"), message.texts())
        assertEquals(model.id, message.modelId)
    }

    @Test
    fun `continuing a reply does not ask for pending parts`() = runTest {
        val noticeHooks = PendingHooks(hooks, listOf(notice("a")))
        provider.stream {
            text(" more", id = "more")
            finish()
        }

        val message = runToEnd(
            request(messages = listOf(UIMessage.user("hi"), assistant(UIMessagePart.Text("partial")))),
            noticeHooks,
        ).finished().message

        assertEquals(0, noticeHooks.calls)
        assertTrue(message.parts.none { it is UIMessagePart.Notice })
    }

    @Test
    fun `seal pending input runs on completed terminal but not while awaiting approval`() = runTest {
        var seals = 0
        val sealHooks = object : AgentHooks by hooks {
            override suspend fun sealPendingInput() {
                seals++
            }
        }
        provider.stream {
            text("done")
            finish()
        }
        val completed = runToEnd(hooks = sealHooks).finished()
        assertEquals(AgentFinishReason.Completed, completed.reason)
        assertEquals(1, seals)

        provider.stream {
            toolCall("call-approval", "write")
            finish()
        }
        val approval = runToEnd(
            request(tools = listOf(tool("write", needsApproval = true) { ok() })),
            sealHooks,
        ).finished()
        assertTrue(approval.reason is AgentFinishReason.AwaitingApproval)
        assertEquals(1, seals)
    }

    @Test
    fun `a steer arriving after a step is consumed next step instead of completing`() = runTest {
        var pending: UIMessagePart? = null
        val dynamicHooks = object : AgentHooks by hooks {
            override suspend fun pendingParts(): List<UIMessagePart> {
                val value = pending ?: return emptyList()
                pending = null
                return listOf(value)
            }

            override suspend fun hasPendingInput(): Boolean = pending != null
        }
        provider.stream {
            text("first")
            pending = notice("steer")
            finish()
        }
        provider.stream {
            text("second")
            finish()
        }

        val finished = runToEnd(hooks = dynamicHooks).finished()

        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals(listOf("first", "second"), finished.message.texts())
        assertTrue(finished.message.parts.any { it == notice("steer") })
        assertEquals(2, provider.requests.size)
        assertTrue(provider.requests[1].messages.last().parts.any { it == notice("steer") })
        assertNull(pending)
    }

    @Test
    fun `a steer arriving during prepareStep skips the model request and starts the next step`() = runTest {
        var pending: UIMessagePart? = null
        var prepared = 0
        val dynamicHooks = object : AgentHooks by hooks {
            override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
                prepared++
                if (prepared == 1) pending = notice("during-prepare")
                return hooks.prepareStep(messages)
            }

            override suspend fun pendingParts(): List<UIMessagePart> {
                val value = pending ?: return emptyList()
                pending = null
                return listOf(value)
            }

            override suspend fun hasPendingInput(): Boolean = pending != null
        }
        provider.stream {
            text("answer")
            finish()
        }

        val finished = runToEnd(hooks = dynamicHooks).finished()

        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals(2, prepared)
        assertEquals(1, provider.requests.size)
        assertEquals(listOf("answer"), finished.message.texts())
        assertTrue(finished.message.parts.any { it == notice("during-prepare") })
    }

    @Test
    fun `a step interrupted by the user is finished once and later steps keep the result`() = runTest {
        val redirected = CompletableDeferred<Unit>()
        var redirects = 0
        var steerTaken = false
        val steerHooks = object : AgentHooks by suffixHooks {
            override suspend fun awaitRedirect() {
                if (redirects++ == 0) redirected.await() else awaitCancellation()
            }

            override suspend fun pendingParts(): List<UIMessagePart> {
                if (!redirected.isCompleted || steerTaken) return emptyList()
                steerTaken = true
                return listOf(notice("steer"))
            }
        }
        provider.stream {
            text("partial")
            redirected.complete(Unit)
            awaitCancellation()
        }
        provider.stream {
            text("done")
            finish()
        }

        val events = runToEnd(hooks = steerHooks)

        // 打断后发出的消息已经处理过，调用方写进会话的就是处理后的内容
        val afterInterrupt = events.filterIsInstance<AgentEvent.MessageUpdated>()
            .map { it.message.texts() }
            .first { "partial!" in it }
        assertEquals(listOf("partial!"), afterInterrupt)
        assertEquals(listOf("partial!", "done!"), events.finished().message.texts())
        assertEquals(listOf("partial!"), provider.requests[1].messages.last().texts())
    }
}

/** 按调用顺序依次返回预设的响应，并记录每次请求 */
private class FakeProvider : Provider<ProviderSetting> {
    data class Request(val messages: List<UIMessage>, val params: TextGenerationParams)

    val requests = mutableListOf<Request>()
    private val streams = ArrayDeque<suspend FlowCollector<StreamChunk>.() -> Unit>()
    private val results = ArrayDeque<TextGenerationResult>()

    fun stream(block: suspend FlowCollector<StreamChunk>.() -> Unit) {
        streams += block
    }

    fun result(message: UIMessage, usage: TokenUsage? = null) {
        results += TextGenerationResult(id = "result", model = "test-model", message = message, usage = usage)
    }

    override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

    override suspend fun generateText(
        providerSetting: ProviderSetting,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        requests += Request(messages, params)
        return results.removeFirst()
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> {
        requests += Request(messages, params)
        val block = streams.removeFirst()
        return flow { block() }
    }
}

private class RecordingHooks(private val model: Model) : AgentHooks {
    val prepared = mutableListOf<List<UIMessage>>()
    val newPartsFrom = mutableListOf<Int>()

    override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
        prepared += messages
        return StepRequest(messages, TextGenerationParams(model = model))
    }

    override suspend fun finishStep(message: UIMessage, newPartsFrom: Int): UIMessage {
        this.newPartsFrom += newPartsFrom
        return message
    }
}

/** 依次返回预设的 pending parts，用完后返回空 */
private class PendingHooks(
    delegate: AgentHooks,
    vararg batches: List<UIMessagePart>,
) : AgentHooks by delegate {
    private val batches = ArrayDeque(batches.toList())
    var calls = 0

    override suspend fun pendingParts(): List<UIMessagePart> {
        calls++
        return batches.removeFirstOrNull().orEmpty()
    }
}

/** 记录被丢弃的工具调用：工具名、判断时的工具、原因 */
private class DropHooks(delegate: AgentHooks) : AgentHooks by delegate {
    val dropped = mutableListOf<Triple<String, List<String>, ToolCallDropReason>>()

    override suspend fun onToolCallDropped(toolName: String, activeTools: List<Tool>, reason: ToolCallDropReason) {
        dropped += Triple(toolName, activeTools.map { it.name }, reason)
    }
}

private fun notice(name: String) = UIMessagePart.Notice(title = name, text = "<notice>$name</notice>")

private suspend fun FlowCollector<StreamChunk>.text(text: String, id: String = "text") {
    emit(StreamChunk.TextStart(id))
    emit(StreamChunk.TextDelta(id, text))
    emit(StreamChunk.TextEnd(id))
}

private suspend fun FlowCollector<StreamChunk>.toolCall(id: String, name: String, input: String = "{}") {
    emit(StreamChunk.ToolCallStart(id, name))
    emit(StreamChunk.ToolCallDelta(id, inputDelta = input))
    emit(StreamChunk.ToolCallEnd(id))
}

private suspend fun FlowCollector<StreamChunk>.usage(prompt: Int, completion: Int) {
    emit(StreamChunk.Usage(TokenUsage(promptTokens = prompt, completionTokens = completion)))
}

private suspend fun FlowCollector<StreamChunk>.finish() {
    emit(StreamChunk.Finish(finishReason = "stop"))
}

private fun tool(
    name: String,
    needsApproval: Boolean = false,
    execute: suspend (JsonElement) -> List<UIMessagePart> = { ok() },
) = Tool(name = name, description = name, needsApproval = { needsApproval }, execute = execute)

private fun ok() = listOf(UIMessagePart.Text("ok"))

private fun assistant(vararg parts: UIMessagePart) = UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())

private fun UIMessage.tool(id: String) = getTools().single { it.toolCallId == id }

private fun UIMessage.texts() = parts.filterIsInstance<UIMessagePart.Text>().map { it.text }

private fun UIMessage.withApproval(id: String, state: ToolApprovalState) = copy(
    parts = parts.map { part ->
        if (part is UIMessagePart.Tool && part.toolCallId == id) part.copy(approvalState = state) else part
    }
)

private fun UIMessagePart.Tool.outputText() =
    output.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

private fun List<AgentEvent>.finished() = last() as AgentEvent.Finished

private fun List<AgentEvent>.messageIds() =
    filterIsInstance<AgentEvent.MessageUpdated>().map { it.message.id }.toSet()
