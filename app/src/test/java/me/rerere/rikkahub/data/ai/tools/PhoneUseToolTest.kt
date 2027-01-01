package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.buildPhoneUseTool
import me.rerere.rikkahub.data.ai.tools.local.phoneUseActionOf
import me.rerere.rikkahub.data.ai.tools.local.describe
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.phoneuse.PhoneApp
import me.rerere.rikkahub.phoneuse.PhoneBounds
import me.rerere.rikkahub.phoneuse.PhoneCollectionInfo
import me.rerere.rikkahub.phoneuse.PhoneCollectionItemInfo
import me.rerere.rikkahub.phoneuse.PhoneController
import me.rerere.rikkahub.phoneuse.PhoneElement
import me.rerere.rikkahub.phoneuse.PhoneGestureSegment
import me.rerere.rikkahub.phoneuse.PhoneKey
import me.rerere.rikkahub.phoneuse.PhoneNodeAction
import me.rerere.rikkahub.phoneuse.PhonePoint
import me.rerere.rikkahub.phoneuse.PhoneRangeInfo
import me.rerere.rikkahub.phoneuse.PhoneLayerPolicy
import me.rerere.rikkahub.phoneuse.PhoneScreen
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import me.rerere.rikkahub.phoneuse.PhoneWindowSnapshot
import me.rerere.rikkahub.service.ConversationSession
import me.rerere.rikkahub.service.FakeConversationStore
import me.rerere.rikkahub.service.TurnResult
import me.rerere.rikkahub.service.launchToolApproval
import me.rerere.rikkahub.ui.components.message.forPreview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.uuid.Uuid

class PhoneUseToolTest {
    private val manager = PhoneUseManager()
    private val controller = FakeController(manager)
    private val savedScreenshots = mutableListOf<ByteArray>()
    private var floatingWindowOn = true
    private var checkedInSystem = false
    private val tool: Tool = buildPhoneUseTool(
        manager = manager,
        saveScreenshot = {
            savedScreenshots += it
            "file:///screenshot.jpg"
        },
        isFloatingWindowOn = { floatingWindowOn },
        isCheckedInSystem = { checkedInSystem },
    )

    // Start at the tool boundary and pause after the batch. No model, network or device.
    private suspend fun runBatch(vararg calls: UIMessagePart.Tool): AgentEvent.Finished {
        val request = AgentRequest(
            provider = object : Provider<ProviderSetting> {
                override suspend fun listModels(providerSetting: ProviderSetting) = error("offline")

                override suspend fun generateText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ) = error("offline")

                override suspend fun streamText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ) = error("offline")
            },
            providerSetting = ProviderSetting.OpenAI(),
            messages = listOf(UIMessage.assistant("").copy(parts = calls.toList())),
            tools = { listOf(tool) },
        )
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) = error("offline")
            override suspend fun shouldPause(message: UIMessage) = true
        }
        return runAgent(request, hooks).last() as AgentEvent.Finished
    }

    private fun request(args: JsonObject, id: String = "step") = UIMessagePart.Tool(id, tool.name, args.toString())

    private suspend fun pending(args: JsonObject): UIMessagePart.Tool {
        val result = runBatch(request(args))
        assertEquals(AgentFinishReason.AwaitingApproval(setOf("step")), result.reason)
        return result.message.getTools().single().also { assertTrue(it.isPending) }
    }

    private suspend fun resume(call: UIMessagePart.Tool): String {
        val result = runBatch(call.copy(approvalState = ToolApprovalState.Approved))
        assertEquals(AgentFinishReason.Paused, result.reason)
        return result.message.getTools().single().output.text()
    }

    private fun List<UIMessagePart>.text() = filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }

    private suspend fun call(build: JsonObjectBuilder.() -> Unit): String {
        val args = buildJsonObject(build)
        return if (tool.needsApproval(args)) resume(pending(args)) else tool.execute(args).text()
    }

    private val tap = buildJsonObject { put("action", "tap"); put("element", 0) }
    private val observe = buildJsonObject { put("action", "observe") }

    @Test
    fun `unobserved tap stays blocked when a sibling observes before execution`() = runTest {
        manager.attach(controller)
        assertFalse(tool.needsApproval(tap))
        val batch = runBatch(request(observe, "read"), request(tap))
        assertEquals(AgentFinishReason.Paused, batch.reason)
        assertTrue(batch.message.getTools().first().output.text().contains("Elements"))
        assertTrue(batch.message.getTools().last().output.text().contains("stopped"))
        assertTrue(controller.gestures.isEmpty())
        assertEquals(1, controller.captureCalls)
        assertTrue(tool.needsApproval(tap))
        assertTrue(tool.execute(tap).text().contains("stopped"))
        assertTrue(controller.gestures.isEmpty())
    }

    @Test
    fun `truncated output never prompts or dispatches even with complete JSON and a prior approval`() = runTest {
        manager.attach(controller)
        tool.execute(observe)
        val approved = pending(tap).copy(approvalState = ToolApprovalState.Approved)
        for (call in listOf(request(tap), approved)) {
            val truncated = call.copy(metadata = buildJsonObject {
                call.metadata?.forEach { (key, value) -> put(key, value) }
                put("agent.truncatedInput", true)
            })
            val result = runBatch(truncated)
            assertEquals(AgentFinishReason.Paused, result.reason)
            assertTrue(result.message.getTools().single().output.text().contains("截断"))
        }
        assertTrue(controller.gestures.isEmpty())
    }

    @Test
    fun `pending and missing approval evidence cannot dispatch`() = runTest {
        manager.attach(controller)
        assertTrue(tool.execute(observe).text().contains("Elements"))
        val card = pending(tap)
        assertTrue(controller.gestures.isEmpty())
        assertTrue(resume(card.copy(metadata = null)).contains("stopped"))
        assertTrue(controller.gestures.isEmpty())
        assertEquals(1, controller.captureCalls)
        assertTrue(resume(pending(tap)).contains("tap done"))
        assertEquals(1, controller.gestures.size)
    }

    @Test
    fun `lost overlay or service timeout after approval dispatches nothing`() = runTest {
        manager.attach(controller)
        assertTrue(tool.execute(observe).text().contains("Elements"))
        val beforeOverlayLoss = pending(tap)
        floatingWindowOn = false
        assertFalse(tool.needsApproval(tap))
        assertTrue(resume(beforeOverlayLoss).contains("floating window"))
        floatingWindowOn = true
        val beforeDisconnect = pending(tap)
        checkedInSystem = true
        manager.detach(controller)
        assertTrue(resume(beforeDisconnect).contains("turn it off and on again"))
        assertTrue(controller.gestures.isEmpty())
        assertFalse(manager.acting.value)
    }

    @Test
    fun `session decisions resume the exact pending call and only approval dispatches`() = runTest {
        manager.attach(controller)
        assertTrue(tool.execute(observe).text().contains("Elements"))
        for (decision in listOf(ToolApprovalState.Denied("declined"), ToolApprovalState.Approved)) {
            val card = pending(tap)
            val reply = UIMessage.assistant("").copy(parts = listOf(card))
            val initial = Conversation.ofId(Uuid.random(), messages = listOf(reply.toMessageNode()))
            val store = FakeConversationStore()
            val session = ConversationSession(initial.id, initial, backgroundScope, store, {})
            session.initialize(load = { initial })
            assertTrue(controller.gestures.isEmpty())
            var output: String? = null
            session.launchToolApproval(
                card.toolCallId, decision, MutableSharedFlow(),
                appInForeground = { true },
                createJob = { _, block -> backgroundScope.launch(start = CoroutineStart.LAZY) { block() } },
                initialize = {},
                continueTurn = {
                    val decided = session.state.value.currentMessages.single().getTools().single()
                    assertEquals(card.copy(approvalState = decision), decided)
                    val result = runBatch(decided)
                    output = result.message.getTools().single().output.text()
                    TurnResult.Finished(result.reason)
                },
                onFailure = { throw it },
            )
            session.getJob()?.join()
            val allowed = decision == ToolApprovalState.Approved
            val expected = if (allowed) "tap done" else "declined"
            assertTrue(checkNotNull(output).contains(expected))
            assertEquals(if (allowed) 1 else 0, controller.gestures.size)
        }
    }

    @Test
    fun `a new observation in the approved batch invalidates the previously approved tap`() = runTest {
        manager.attach(controller)
        assertTrue(tool.execute(observe).text().contains("Elements"))
        val result = runBatch(request(observe, "read"), request(tap))
        assertEquals(AgentFinishReason.AwaitingApproval(setOf("step")), result.reason)
        assertEquals(1, controller.captureCalls)
        val calls = result.message.getTools()
        val resumed = runBatch(calls.first(), calls.last().copy(approvalState = ToolApprovalState.Approved))
        assertTrue(resumed.message.getTools().last().output.text().contains("target changed"))
        assertEquals(2, controller.captureCalls)
        assertTrue(controller.gestures.isEmpty())
    }

    @Test
    fun `truncated and keyboard covered screens allow repeated structural reads only`() = runTest {
        manager.attach(controller)
        controller.firstLabel = "private label"
        controller.extraElements = listOf(
            coveredText.copy(label = "private covered text"),
            coveredText.copy(
                index = 4, covered = false, editable = true, label = "private value",
                error = "private error", stateDescription = "private state", resourceId = "private_id",
            ),
        )
        for ((truncated, count) in listOf(true to 0, false to 3, true to 3)) {
            controller.truncated = truncated
            controller.omittedCoveredCount = count
            repeat(2) {
                val result = tool.execute(observe).text()
                assertTrue(result, "Incomplete observation" in result)
                assertTrue(result, "text redacted" in result)
                assertTrue(result, "[0] clickable" in result)
                assertFalse(result, "private" in result)
                assertFalse(result, "[3]" in result)
                assertEquals(truncated, "truncated" in result)
                assertEquals(count > 0, "Keyboard: visible" in result)
                assertEquals(count > 0, "3 element(s) were omitted" in result)
            }
            for (action in declaredActions - setOf("observe", "wait", "list_apps")) {
                val args = buildJsonObject {
                    put("action", action)
                    put("element", 0)
                    put("app", "Demo")
                    put("key", "home")
                }
                assertFalse(action, tool.needsApproval(args))
                assertTrue(action, tool.execute(args).text().contains("stopped for your safety"))
            }
        }
        assertEquals(6, controller.captureCalls)
        assertEquals(0, controller.screenshotCalls)
        assertTrue(savedScreenshots.isEmpty())
        assertTrue(controller.gestures.isEmpty())
        assertTrue(controller.nodeActions.isEmpty())
        assertTrue(controller.texts.isEmpty())
        assertTrue(controller.keys.isEmpty())
        assertTrue(controller.opened.isEmpty())
        assertTrue(controller.strokeGestures.isEmpty())
    }

    @Test
    fun `sensitive observations hide field and sibling values without asking for approval`() = runTest {
        manager.attach(controller)
        for (truncated in listOf(false, true)) {
            controller.truncated = truncated
            for (label in listOf("Password", "Verification code", "Confirm payment", "Lock screen")) {
                controller.firstLabel = label
                controller.extraElements = listOf(coveredText.copy(
                    covered = false, label = "123456", error = "secret", stateDescription = "secret",
                ))
                val output = tool.execute(observe).text()
                assertTrue(output, "Sensitive screen" in output)
                assertFalse(output, "123456" in output || "secret" in output || label in output)
                assertFalse(tool.needsApproval(tap))
                val result = runBatch(request(tap))
                assertEquals(AgentFinishReason.Paused, result.reason)
                assertTrue(result.message.getTools().single().output.text().contains("stopped for your safety"))
                assertTrue(call { put("action", "screenshot") }.contains("stopped for your safety"))
            }
        }
        assertTrue(controller.gestures.isEmpty())
        assertEquals(0, controller.screenshotCalls)
    }

    @Test
    fun `approved actions never type into or expose a newly sensitive screen`() = runTest {
        manager.attach(controller)
        assertTrue(tool.execute(observe).text().contains("Elements"))
        val type = buildJsonObject {
            put("action", "type")
            put("element", 1)
            put("submit", true)
            put("text", "private typed text")
        }
        val card = pending(type)
        assertFalse(card.metadata.toString().contains("private typed text"))
        assertFalse(card.forPreview().input.contains("private typed text"))
        controller.firstLabel = "Verification code"
        assertTrue(resume(card).contains("target changed"))
        assertTrue(controller.texts.isEmpty())
        assertTrue(controller.keys.isEmpty())
        controller.firstLabel = "Send"
        controller.afterGesture = { controller.firstLabel = "Payment 987654" }
        val result = resume(pending(tap))
        assertTrue(result, "Sensitive screen" in result)
        assertFalse(result, "987654" in result)
        assertFalse(tool.needsApproval(type))
        assertTrue(tool.execute(type).text().contains("stopped for your safety"))
        assertTrue(controller.texts.isEmpty())
    }

    @Test
    fun `initial app launch requires approval and a later launch rechecks the observed screen`() = runTest {
        manager.attach(controller)
        val open = buildJsonObject { put("action", "open_app"); put("app", "Demo") }
        assertTrue(tool.execute(open).text().contains("stopped"))
        val first = pending(open)
        assertEquals(0, controller.captureCalls)
        assertTrue(controller.opened.isEmpty())
        assertTrue(resume(first).contains("Opened Demo"))
        assertEquals(listOf("com.demo"), controller.opened)
        val next = pending(open)
        controller.firstLabel = "Confirm payment"
        assertTrue(resume(next).contains("target changed"))
        assertEquals(listOf("com.demo"), controller.opened)
        assertEquals(1, controller.captureCalls)
    }

    @Test
    fun `protected keys and invalid targets never prompt or dispatch`() = runTest {
        manager.attach(controller)
        controller.extraElements = listOf(coveredText)
        assertTrue(tool.execute(observe).text().contains("Elements"))
        for (key in listOf("lock_screen", "power_dialog", "ACCESSIBILITY_SHORTCUT")) {
            val args = buildJsonObject { put("action", "press"); put("key", key) }
            assertFalse(tool.needsApproval(args))
            assertTrue(tool.execute(args).text().contains("stopped for your safety"))
        }
        for (index in listOf(3, 19)) {
            val args = buildJsonObject { put("action", "tap"); put("element", index) }
            assertFalse(tool.needsApproval(args))
            assertTrue(runBatch(request(args)).message.getTools().single().output.text().contains("Element $index"))
        }
        assertTrue(controller.gestures.isEmpty())
        assertTrue(controller.keys.isEmpty())
        assertEquals(1, controller.captureCalls)
    }

    @Test
    fun `fails with guidance when the accessibility service is off`() = runTest {
        val error = runCatching { call { put("action", "observe") } }.exceptionOrNull()
        assertTrue(error!!.message!!.contains("not enabled"))
    }

    @Test
    fun `read only actions skip approval while ordinary actions require it`() = runTest {
        manager.attach(controller)
        assertFalse(tool.needsApproval(buildJsonObject { put("action", "observe") }))
        assertFalse(tool.needsApproval(buildJsonObject { put("action", "screenshot") }))
        assertFalse(tool.needsApproval(tap))
        assertTrue(tool.needsApproval(buildJsonObject { put("action", "open_app"); put("app", "Demo") }))
        assertTrue(tool.execute(observe).text().contains("Elements"))
        assertTrue(tool.needsApproval(tap))
        assertFalse(tool.needsApproval(buildJsonObject { put("action", "unknown") }))
    }

    @Test
    fun `sensitive screenshot is handed back before image capture`() = runTest {
        manager.attach(controller)
        controller.extraElements = listOf(
            PhoneElement(
                index = 3, className = "EditText", label = "Verification code", resourceId = "otp_code",
                left = 0, top = 0, right = 100, bottom = 100, clickable = false, editable = true,
                scrollable = false, checked = null, focused = true,
            ),
        )

        val output = call { put("action", "screenshot") }

        assertTrue(output.contains("stopped for your safety"))
        assertEquals(0, controller.screenshotCalls)
        assertTrue(savedScreenshots.isEmpty())
    }

    @Test
    fun `covered verification text is redacted even when the tree is complete`() = runTest {
        manager.attach(controller)
        controller.extraElements = listOf(coveredText.copy(label = "Verification code 654321"))
        val output = tool.execute(observe).text()
        assertTrue(output.contains("Sensitive screen"))
        assertFalse(output.contains("654321"))
        assertFalse(tool.needsApproval(tap))
        assertTrue(call { put("action", "screenshot") }.contains("stopped"))
        assertEquals(0, controller.screenshotCalls)
        assertTrue(savedScreenshots.isEmpty())
    }

    @Test
    fun `sensitive changes during initial screenshot never reach storage OCR or model`() = runTest {
        manager.attach(controller)
        controller.afterScreenshot = { controller.firstLabel = "Verification code 654321" }
        val parts = tool.execute(buildJsonObject { put("action", "screenshot") })
        assertTrue(parts.single() is UIMessagePart.Text)
        assertTrue(parts.text().contains("stopped"))
        assertFalse(parts.text().contains("654321"))
        assertFalse(parts.text().contains("screen_ocr"))
        assertEquals(1, controller.captureCalls)
        assertEquals(1, controller.screenshotCalls)
        assertTrue(savedScreenshots.isEmpty())
        assertFalse(manager.acting.value)
    }

    @Test
    fun `transient window or loss of supervision discards screenshot despite matching final tree`() = runTest {
        manager.attach(controller)
        tool.execute(observe)
        val changes = listOf<() -> Unit>(
            { controller.uiChangeSequence++ },
            { floatingWindowOn = false },
            { manager.detach(controller) },
        )
        for (change in changes) {
            floatingWindowOn = true
            controller.afterScreenshot = change
            val parts = tool.execute(buildJsonObject { put("action", "screenshot") })
            assertTrue(parts.single() is UIMessagePart.Text)
            assertTrue(parts.text().contains("stopped"))
            assertTrue(savedScreenshots.isEmpty())
            assertFalse(manager.acting.value)
        }
        assertEquals(1, controller.captureCalls)
        assertEquals(changes.size, controller.screenshotCalls)
    }

    @Test
    fun `ordinary screenshot is captured`() = runTest {
        manager.attach(controller)

        val output = call { put("action", "screenshot") }

        assertTrue(output.contains("Screenshot of Demo"))
        assertEquals(1, controller.captureCalls)
        assertEquals(1, controller.screenshotCalls)
        assertEquals(1, savedScreenshots.size)
    }

    @Test
    fun `approved tap is hard handed back on a password screen`() = runTest {
        manager.attach(controller)
        controller.extraElements = listOf(
            PhoneElement(
                index = 3, className = "EditText", label = "Password", resourceId = "password",
                left = 0, top = 0, right = 100, bottom = 100, clickable = false, editable = true,
                scrollable = false, checked = null, focused = true, password = true, inputType = "password",
            ),
        )
        val observation = call { put("action", "observe") }
        assertTrue(observation, "Sensitive screen" in observation)
        assertFalse(observation, "Password" in observation)
        assertFalse(tool.needsApproval(tap))
        val output = call {
            put("action", "tap")
            put("element", 0)
        }
        assertTrue(output.contains("stopped for your safety"))
        assertTrue(controller.gestures.isEmpty())
    }

    @Test
    fun `explains a service stopped by the system while still checked in settings`() = runTest {
        checkedInSystem = true
        val error = runCatching { call { put("action", "observe") } }.exceptionOrNull()
        assertTrue(error!!.message!!.contains("turn it off and on again"))
    }

    @Test
    fun `waits for a service that is still connecting`() = runTest {
        checkedInSystem = true
        launch {
            delay(500)
            manager.attach(controller)
        }
        assertTrue(call { put("action", "observe") }.isNotEmpty())
    }

    @Test
    fun `refuses to run while the floating window is off`() = runTest {
        manager.attach(controller)
        floatingWindowOn = false
        val error = runCatching {
            call {
                put("action", "press")
                put("key", "home")
            }
        }.exceptionOrNull()
        assertTrue(error!!.message!!.contains("floating window"))
        assertTrue(controller.keys.isEmpty())
    }

    @Test
    fun `observe lists elements on the grid`() = runTest {
        manager.attach(controller)
        val output = call { put("action", "observe") }
        assertTrue(output.contains("App: Demo (com.demo)"))
        // 中心 (540,1200) 在 1080x2400 的屏幕上是网格的 (500,500)
        assertTrue(output.contains("[0] Button \"Send\" clickable @(500,500)"))
        assertTrue(output.contains("[1] EditText \"Message\" editable focused @(250,900)"))
        // 没有文字的元素用资源 ID 说明用途，有文字的不带
        assertTrue(output.contains("[2] ImageView #btn_more clickable @(879,62)"))
        assertFalse(output.contains("ignored_when_labeled"))
    }

    @Test
    fun `tap on element hits its center in pixels while overlays yield`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        val output = call {
            put("action", "tap")
            put("element", 0)
        }
        assertEquals(listOf(540f, 1200f, 540f, 1200f), controller.gestures.single())
        assertEquals(listOf(true), controller.actingDuringGesture)
        assertFalse(manager.acting.value)
        // 结果直接带回操作后的界面
        assertTrue(output.startsWith("tap done."))
        assertTrue(output.contains("Elements"))
    }

    @Test
    fun `approved action uses the observed snapshot without a pre-action recapture`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        controller.captureCalls = 0
        call {
            put("action", "tap")
            put("element", 0)
        }
        assertEquals(1, controller.captureCalls) // only the post-action result description
        assertEquals(listOf(540f, 1200f, 540f, 1200f), controller.gestures.single())
    }

    @Test
    fun `changed live screen hands approved action back before touching`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        controller.snapshotCurrent = false
        val output = call {
            put("action", "tap")
            put("element", 0)
        }
        assertTrue(output.contains("observed screen or target changed"))
        assertTrue(controller.gestures.isEmpty())
    }

    @Test
    fun `same index replacement and changed coordinate screen cannot receive approval`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        val click = buildJsonObject {
            put("action", "click")
            put("element", 0)
        }
        assertTrue(tool.needsApproval(click))
        val pendingClick = pending(click)
        controller.firstLabel = "Delete"
        assertTrue(resume(pendingClick).contains("target changed"))
        assertTrue(controller.nodeActions.isEmpty())
        assertEquals(1, controller.captureCalls)

        call { put("action", "observe") }
        val tap = buildJsonObject {
            put("action", "tap")
            put("x", 500)
            put("y", 500)
        }
        assertTrue(tool.needsApproval(tap))
        val pendingTap = pending(tap)
        controller.visible = listOf("com.other")
        assertTrue(resume(pendingTap).contains("target changed"))
        assertTrue(controller.gestures.isEmpty())
        assertEquals(2, controller.captureCalls)
    }

    @Test
    fun `new observe cannot rebind a pending approval to another element`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        assertTrue(tool.needsApproval(tap))
        val old = pending(tap)
        controller.firstLabel = "Delete"
        call { put("action", "observe") }
        val replacement = pending(tap)
        assertTrue(resume(old).contains("target changed"))
        assertTrue(controller.gestures.isEmpty())
        assertTrue(tool.needsApproval(tap))
        assertTrue(resume(replacement).contains("tap done"))
        assertEquals(1, controller.gestures.size)
    }

    @Test
    fun `failed node action cannot fall back to a different target`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        controller.nodeActionSucceeds = false
        controller.afterNodeAction = { controller.firstLabel = "Delete" }
        val result = call {
            put("action", "click")
            put("element", 0)
        }
        assertTrue(result.contains("target changed"))
        assertEquals(1, controller.nodeActions.size)
        assertTrue(controller.gestures.isEmpty())
    }

    @Test
    fun `new password field or incomplete screen never reaches screenshot storage`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        controller.extraElements = listOf(coveredText.copy(covered = false, password = true, label = "Password"))
        assertTrue(call { put("action", "screenshot") }.contains("stopped"))
        controller.extraElements = emptyList()
        controller.truncated = true
        call { put("action", "observe") }
        assertTrue(call { put("action", "screenshot") }.contains("stopped for your safety"))
        assertEquals(0, controller.screenshotCalls)
        assertTrue(savedScreenshots.isEmpty())
    }

    @Test
    fun `phone use preview excludes plain text JSON OCR and screenshots without changing model output`() {
        val tool = UIMessagePart.Tool(
            toolCallId = "preview",
            toolName = "phone_use",
            input = """{"action":"screenshot"}""",
            output = listOf(
                UIMessagePart.Text("private screen text"),
                UIMessagePart.Text("""{"ocr":"secret"}"""),
                UIMessagePart.Image(url = "file:///private.jpg"),
            ),
        )
        assertTrue(tool.forPreview().output.isEmpty())
        val typed = tool.copy(input = """{"action":"type","element":1,"text":"私密内容","submit":true}""")
        assertFalse(typed.forPreview().input.contains("私密内容"))
        assertTrue(typed.forPreview().input.contains("submit=true"))
        assertEquals(3, tool.output.size)
        assertEquals(tool.output, tool.copy(toolName = "other").forPreview().output)
    }

    @Test
    fun `list apps and wait do not capture the screen`() = runTest {
        manager.attach(controller)
        call { put("action", "list_apps") }
        call { put("action", "wait") }
        assertEquals(0, controller.captureCalls)
    }

    @Test
    fun `tap by grid coordinates converts to pixels`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        // 模型有时把数字写成字符串
        call {
            put("action", "tap")
            put("x", "250")
            put("y", 750)
        }
        assertEquals(listOf(270f, 1800f, 270f, 1800f), controller.gestures.single())
    }

    @Test
    fun `scroll down moves the finger up`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        call {
            put("action", "scroll")
            put("direction", "down")
        }
        val (fromX, fromY, toX, toY) = controller.gestures.single()
        assertEquals(fromX, toX)
        assertTrue(fromY > toY)
    }

    @Test
    fun `stale element index is rejected`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        val error = runCatching {
            call {
                put("action", "tap")
                put("element", 9)
            }
        }.exceptionOrNull()
        assertTrue(error!!.message!!.contains("Observe the screen again"))
        assertTrue(controller.gestures.isEmpty())
    }

    private val coveredText = PhoneElement(
        index = 3, className = "TextView", label = "标题", resourceId = null,
        left = 40, top = 220, right = 900, bottom = 290,
        clickable = false, editable = false, scrollable = false, checked = null, focused = false, covered = true,
    )

    /** 工具声明给模型的全部动作 */
    private val declaredActions = (tool.parameters() as InputSchema.Obj)
        .properties.getValue("action").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content }

    // 不收 'element' 的动作。新增动作不在这里就必须拒绝被盖住的元素，漏了判断时下面的用例会失败
    private val actionsWithoutElement =
        setOf("observe", "screenshot", "press", "open_app", "list_apps", "wait", "gesture")

    /** 带齐各动作的其他必填参数，免得还没用到落点就因为缺参数报错 */
    private suspend fun act(action: String, target: JsonObjectBuilder.() -> Unit) = runCatching {
        call {
            put("action", action)
            put("text", "hi")
            put("key", "home")
            put("app", "Demo App")
            put("to_x", 500)
            put("to_y", 900)
            put("segments", """[{"strokes":[[[500,800],[500,400]]]}]""")
            target()
        }
    }

    @Test
    fun `every action that takes an element refuses a covered one`() = runTest {
        manager.attach(controller)
        controller.extraElements = listOf(coveredText)
        assertTrue(call { put("action", "observe") }.contains("[3] TextView \"标题\" covered @(435,106)"))

        for (action in declaredActions - actionsWithoutElement) {
            val error = act(action) { put("element", 3) }.exceptionOrNull()
            assertTrue("$action: $error", error?.message.orEmpty().contains("Element 3 is covered"))
        }
        assertTrue(controller.gestures.isEmpty())
        assertTrue(controller.strokeGestures.isEmpty())
        assertTrue(controller.nodeActions.isEmpty())
        assertTrue(controller.texts.isEmpty())

        for (action in actionsWithoutElement) {
            assertTrue(act(action) { put("element", 3) }.getOrThrow().isNotEmpty())
        }
    }

    @Test
    fun `the refusal offers coordinates only for actions that use them`() = runTest {
        manager.attach(controller)
        controller.extraElements = listOf(coveredText)
        call { put("action", "observe") }
        val advice = act("click") { put("element", 3) }.exceptionOrNull()?.message.orEmpty()
        assertTrue(advice, advice.contains("omit 'element' and pass x=435, y=106"))
        val named = advice.split(Regex("[^a-z_]+")).toSet()

        for (action in declaredActions - actionsWithoutElement) {
            controller.gestures.clear()
            controller.strokeGestures.clear()
            act(action) {
                put("x", 435)
                put("y", 106)
            }
            // 双指手势取起点的中心
            val starts = controller.gestures.map { (x, y) -> PhonePoint(x, y) } +
                controller.strokeGestures.flatMap { it.first().strokes }.map { it.points.first() }
            val landed = starts.isNotEmpty() &&
                abs(starts.map { it.x }.average() - 470) < 2 && abs(starts.map { it.y }.average() - 255) < 2
            assertEquals(action, landed, action in named)
        }
    }

    @Test
    fun `all installed apps can be listed and opened`() = runTest {
        manager.attach(controller)
        assertTrue(call { put("action", "list_apps") }.contains("Alipay"))
        call {
            put("action", "open_app")
            put("app", "Alipay")
        }
        assertEquals(listOf("com.eg.android.AlipayGphone"), controller.opened)
    }

    @Test
    fun `apps that were previously blocked can be observed and operated`() = runTest {
        manager.attach(controller)
        controller.visible = listOf("com.eg.android.AlipayGphone")
        val output = call { put("action", "observe") }
        assertTrue(output.contains("Elements"))
        call {
            put("action", "tap")
            put("element", 0)
        }
        assertEquals(1, controller.gestures.size)
    }

    @Test
    fun `type with submit sets text then presses enter`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        call {
            put("action", "type")
            put("element", 1)
            put("text", "hi")
            put("submit", true)
        }
        assertEquals(listOf(1 to "hi"), controller.texts)
        assertEquals(listOf(PhoneKey.ENTER), controller.keys)
    }

    @Test
    fun `click uses the node action when supported`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        val output = call {
            put("action", "click")
            put("element", 0)
        }
        assertEquals(listOf(0 to PhoneNodeAction.CLICK), controller.nodeActions)
        assertTrue(controller.gestures.isEmpty())
        assertTrue(output.startsWith("click done."))
        assertTrue(controller.idleWaits.isNotEmpty())
    }

    @Test
    fun `click falls back to a touch when the node rejects the action`() = runTest {
        manager.attach(controller)
        controller.nodeActionSucceeds = false
        call { put("action", "observe") }
        val output = call {
            put("action", "click")
            put("element", 0)
        }
        assertEquals(listOf(540f, 1200f, 540f, 1200f), controller.gestures.single())
        assertTrue(output.startsWith("click (touch fallback) done."))
    }

    @Test
    fun `expand reports failure with the current screen when unsupported`() = runTest {
        manager.attach(controller)
        controller.nodeActionSucceeds = false
        call { put("action", "observe") }
        val output = call {
            put("action", "expand")
            put("element", 0)
        }
        assertEquals(listOf(0 to PhoneNodeAction.EXPAND), controller.nodeActions)
        assertTrue(controller.gestures.isEmpty())
        assertTrue(output.startsWith("expand failed:"))
        assertTrue(output.contains("App: Demo (com.demo)"))
    }

    @Test
    fun `drag holds then moves in two connected segments`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        call {
            put("action", "drag")
            put("x", 250)
            put("y", 250)
            put("to_x", 750)
            put("to_y", 750)
        }
        val segments = controller.strokeGestures.single()
        assertEquals(2, segments.size)
        val hold = segments[0].strokes.single()
        assertEquals(1, hold.points.size)
        assertNear(270f, hold.points.first().x)
        assertNear(600f, hold.points.first().y)
        assertEquals(600L, hold.durationMs)
        val move = segments[1].strokes.single()
        assertEquals(1, move.points.size)
        assertNear(810f, move.points.single().x)
        assertNear(1800f, move.points.single().y)
    }

    @Test
    fun `zoom in moves two fingers apart around the screen center`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        call { put("action", "zoom_in") }
        val strokes = controller.strokeGestures.single().single().strokes
        assertEquals(2, strokes.size)
        val left = strokes[0].points
        val right = strokes[1].points
        assertTrue(left.first().x > left.last().x)
        assertTrue(right.first().x < right.last().x)
        assertNear(1200f, left.first().y)
    }

    @Test
    fun `gesture parses nested multi-finger segments from a json string`() = runTest {
        manager.attach(controller)
        call { put("action", "observe") }
        call {
            put("action", "gesture")
            put(
                "segments",
                """[{"duration_ms":300,"strokes":[[[500,800],[500,400]],[[500,850],[500,450]]]}]"""
            )
        }
        val segment = controller.strokeGestures.single().single()
        assertEquals(2, segment.strokes.size)
        assertEquals(300L, segment.strokes.first().durationMs)
        assertNear(540f, segment.strokes[0].points.first().x)
        assertNear(1920f, segment.strokes[0].points.first().y)
        assertNear(960f, segment.strokes[0].points.last().y)
    }

    @Test
    fun `observe shows extended node attributes`() = runTest {
        manager.attach(controller)
        controller.extraElements = listOf(
            PhoneElement(
                index = 3,
                className = "EditText",
                label = "Volume",
                resourceId = null,
                left = 100, top = 300, right = 500, bottom = 360,
                clickable = false, editable = true, scrollable = false, checked = null, focused = false,
                enabled = false, selected = true, inputType = "number", maxLength = 8,
                stateDescription = "Half", error = "Too short",
                range = PhoneRangeInfo("percent", 0f, 1f, 0.5f),
                collection = PhoneCollectionInfo(3, 4, false),
                collectionItem = PhoneCollectionItemInfo(1, 1, 2, 2, true),
                actions = listOf("expand", "click"),
            )
        )
        val output = call { put("action", "observe") }
        assertTrue(
            output.contains(
                "[3] EditText \"Volume\" editable input=number maxlen=8 selected disabled " +
                    "state=\"Half\" error=\"Too short\" range=0.5/0-1 items=3 cols=4 row=1 col=2 span=1x2 heading actions=expand"
            )
        )
    }

    @Test
    fun `describe labels window layer and overlay state for multiple windows`() {
        val top = PhoneWindowSnapshot(
            id = 2, type = PhoneLayerPolicy.TYPE_APPLICATION, layer = 20,
            packageName = "tv.danmaku.bili", title = "Search", focused = true, active = true,
            bounds = PhoneBounds(0, 0, 1080, 2400), touchOutside = true,
        )
        val lower = PhoneWindowSnapshot(
            id = 1, type = PhoneLayerPolicy.TYPE_APPLICATION, layer = 10,
            packageName = "tv.danmaku.bili", title = "Main", focused = false, active = true,
            bounds = PhoneBounds(0, 0, 1080, 2400),
        )
        val layers = PhoneLayerPolicy.computeLayers(listOf(lower, top))
        val screen = PhoneScreen(
            packageName = "tv.danmaku.bili",
            appLabel = "Bilibili",
            packages = setOf("tv.danmaku.bili"),
            width = 1080,
            height = 2400,
            keyboardVisible = false,
            elements = listOf(
                PhoneElement(
                    index = 0, className = "TextView", label = "搜索建议", resourceId = null,
                    left = 100, top = 200, right = 700, bottom = 280,
                    clickable = true, editable = false, scrollable = false, checked = null, focused = false,
                    window = 0, layer = 20, paintOrder = 42,
                )
            ),
            truncated = false,
            windows = layers,
            overlay = true,
            overlayReason = "touch_outside",
        )
        val out = describe(screen)
        assertTrue(out.contains("Windows (top to bottom): [0] tv.danmaku.bili application layer=20 focused active touch_outside"))
        assertTrue(out.contains("[1] tv.danmaku.bili application layer=10 active COVERED(by 0)"))
        assertTrue(
            out.contains(
                "Overlay(touch_outside): covered elements are omitted, except plain text covered inside its own window, " +
                    "which is marked covered; z= is paint order inside the window."
            )
        )
        assertTrue(out.contains("[0] w=0 z=42 TextView \"搜索建议\" clickable"))
    }

    @Test
    fun `elements omitted as covered are counted without recommending blocked actions`() {
        val screen = PhoneScreen(
            packageName = "com.example",
            appLabel = null,
            packages = setOf("com.example"),
            width = 1080,
            height = 2400,
            keyboardVisible = false,
            elements = emptyList(),
            truncated = false,
            overlay = true,
            overlayReason = "view_overlap",
            omittedCoveredCount = 3,
        )
        val out = describe(screen)
        assertTrue(out, "3 element(s) were omitted because they look covered" in out)
        assertTrue(out, "Incomplete observation" in out)
        assertFalse(out, "action=tap" in out)
        assertTrue(out, "Screenshots and actions are blocked" in out)

        assertFalse("omitted because" in describe(screen.copy(omittedCoveredCount = 0)))
    }

    @Test
    fun `action name is read from complete input only`() {
        assertEquals("tap", phoneUseActionOf("""{"action":"tap","element":3}"""))
        assertNull(phoneUseActionOf("""{"action":"untrusted content 654321"}"""))
        assertNull(phoneUseActionOf("""{"action":"ta"""))
        assertNull(phoneUseActionOf(""))
    }

    private fun assertNear(expected: Float, actual: Float) {
        assertEquals(expected.toDouble(), actual.toDouble(), 0.01)
    }

    private class FakeController(private val manager: PhoneUseManager) : PhoneController {
        val gestures = mutableListOf<List<Float>>()
        val actingDuringGesture = mutableListOf<Boolean>()
        val keys = mutableListOf<PhoneKey>()
        val texts = mutableListOf<Pair<Int?, String>>()
        val opened = mutableListOf<String>()
        val nodeActions = mutableListOf<Pair<Int, PhoneNodeAction>>()
        val strokeGestures = mutableListOf<List<PhoneGestureSegment>>()
        val idleWaits = mutableListOf<Pair<Long, Long>>()
        var screenshotCalls = 0
        override var uiChangeSequence = 0L
        var afterScreenshot: () -> Unit = {}
        var captureCalls = 0
        var snapshotCurrent = true
        var nodeActionSucceeds = true
        var afterGesture: () -> Unit = {}
        var extraElements: List<PhoneElement> = emptyList()

        // 最上层的在前
        var visible = listOf("com.demo")

        override fun visiblePackages() = visible.toSet()

        var firstLabel = "Send"
        var truncated = false
        var omittedCoveredCount = 0
        var afterNodeAction: () -> Unit = {}

        override suspend fun captureScreen(): PhoneScreen {
            captureCalls++
            return liveScreen()
        }

        private fun liveScreen() = PhoneScreen(
            packageName = visible.first(),
            packages = visible.toSet(),
            appLabel = "Demo",
            width = 1080,
            height = 2400,
            keyboardVisible = omittedCoveredCount > 0,
            elements = listOf(
                element(0, "Button", firstLabel, 440, 1100, 640, 1300, clickable = true),
                element(1, "EditText", "Message", 0, 2100, 540, 2220, editable = true, focused = true),
                element(2, "ImageView", "", 900, 100, 1000, 200, clickable = true, resourceId = "btn_more"),
            ) + extraElements,
            truncated = truncated,
            omittedCoveredCount = omittedCoveredCount,
        )

        override suspend fun isSnapshotCurrent(snapshot: PhoneScreen): Boolean =
            snapshotCurrent && liveScreen() == snapshot

        override suspend fun screenshot(maxSide: Int): ByteArray {
            screenshotCalls++
            afterScreenshot()
            return ByteArray(0)
        }

        override suspend fun gesture(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long): Boolean {
            gestures += listOf(fromX, fromY, toX, toY)
            afterGesture()
            actingDuringGesture += manager.acting.value
            return true
        }

        override suspend fun strokeGesture(segments: List<PhoneGestureSegment>): Boolean {
            strokeGestures += segments
            actingDuringGesture += manager.acting.value
            return true
        }

        override suspend fun nodeAction(snapshot: PhoneScreen, elementIndex: Int, action: PhoneNodeAction): Boolean {
            nodeActions += elementIndex to action
            afterNodeAction()
            return nodeActionSucceeds
        }

        override suspend fun awaitUiIdle(quietMs: Long, timeoutMs: Long): Boolean {
            idleWaits += quietMs to timeoutMs
            return true
        }

        override suspend fun setText(snapshot: PhoneScreen, elementIndex: Int, text: String): Boolean {
            texts += elementIndex to text
            return true
        }

        override suspend fun pressKey(key: PhoneKey): Boolean {
            keys += key
            return true
        }

        override fun listApps() = listOf(
            PhoneApp("com.demo", "Demo App"),
            PhoneApp("com.eg.android.AlipayGphone", "Alipay"),
        )

        override fun openApp(packageName: String): Boolean {
            opened += packageName
            return true
        }

        private fun element(
            index: Int,
            className: String,
            label: String,
            left: Int,
            top: Int,
            right: Int,
            bottom: Int,
            clickable: Boolean = false,
            editable: Boolean = false,
            focused: Boolean = false,
            resourceId: String? = "ignored_when_labeled",
        ) = PhoneElement(
            index, className, label, resourceId, left, top, right, bottom, clickable, editable, false, null, focused,
        )
    }
}
