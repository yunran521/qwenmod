package me.rerere.rikkahub.ui.hooks

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.ChatDraft
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.service.AdmissionRejectReason
import me.rerere.rikkahub.service.ConversationInbox
import me.rerere.rikkahub.service.InputAdmissionDecision
import me.rerere.rikkahub.service.InputPhase
import me.rerere.rikkahub.service.admitChatInput
import me.rerere.rikkahub.service.nextMessage
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ChatInputStateTest {
    private fun editing(parts: List<UIMessagePart>) = ChatInputState().apply {
        editingMessage = Uuid.random()
        setContents(parts)
    }

    @Test
    fun `reasoning and text message allows editing reasoning in place`() {
        val reasoning = UIMessagePart.Reasoning("old thought")
        val state = editing(listOf(reasoning, UIMessagePart.Text("answer")))

        assertNotNull(state.editingReasoning)
        assertEquals(emptyList<UIMessagePart>(), state.messageContent)

        state.editingReasoning!!.setTextAndPlaceCursorAtEnd("new thought")
        state.textContent.setTextAndPlaceCursorAtEnd("new answer")

        assertEquals(
            listOf(reasoning.copy(reasoning = "new thought"), UIMessagePart.Text("new answer")),
            state.getContents(),
        )
    }

    @Test
    fun `blank reasoning is dropped`() {
        val state = editing(listOf(UIMessagePart.Reasoning("old thought"), UIMessagePart.Text("answer")))

        state.editingReasoning!!.setTextAndPlaceCursorAtEnd("  ")

        assertEquals(listOf(UIMessagePart.Text("answer")), state.getContents())
    }

    @Test
    fun `signed reasoning is not editable and kept as is`() {
        val reasoning = UIMessagePart.Reasoning(
            reasoning = "thought",
            metadata = buildJsonObject { put("signature", JsonPrimitive("sig")) },
        )
        val state = editing(listOf(reasoning, UIMessagePart.Text("answer")))

        assertNull(state.editingReasoning)
        state.textContent.setTextAndPlaceCursorAtEnd("new answer")

        assertEquals(listOf(reasoning, UIMessagePart.Text("new answer")), state.getContents())
    }

    @Test
    fun `message with other parts is not editable`() {
        val state = editing(
            listOf(
                UIMessagePart.Reasoning("thought"),
                UIMessagePart.Text("answer"),
                UIMessagePart.Image("file:///image.png"),
            )
        )

        assertNull(state.editingReasoning)
    }

    @Test
    fun `clear input resets reasoning editing`() {
        val state = editing(listOf(UIMessagePart.Reasoning("thought"), UIMessagePart.Text("answer")))

        state.clearInput()

        assertNull(state.editingReasoning)
    }

    @Test
    fun `editing draft round trips through json`() {
        val image = UIMessagePart.Image("file:///old.png")
        val added = UIMessagePart.Image("file:///new.png")
        val state = editing(listOf(UIMessagePart.Reasoning("thought"), UIMessagePart.Text("answer")))
        state.textContent.setTextAndPlaceCursorAtEnd("edited")
        state.editingReasoning!!.setTextAndPlaceCursorAtEnd("new thought")

        val json = JsonInstant.encodeToString(state.toDraft())
        val restored = ChatInputState().apply { restoreDraft(JsonInstant.decodeFromString<ChatDraft>(json)) }

        assertEquals(state.editingMessage, restored.editingMessage)
        assertEquals(state.getContents(), restored.getContents())

        val withAttachments = editing(listOf(UIMessagePart.Text("answer"), image))
        withAttachments.messageContent = withAttachments.messageContent + added
        val draft = withAttachments.toDraft()
        val restoredAttachments = ChatInputState().apply { restoreDraft(draft) }

        assertFalse(restoredAttachments.shouldDeleteFileOnRemove(image))
        assertTrue(restoredAttachments.shouldDeleteFileOnRemove(added))
        assertEquals(setOf(added.url), draft.ownedFileUrls())
    }

    @Test
    fun `quote draft round trips through json`() {
        val quote = MessageQuote(Uuid.random(), paragraphIndex = 0, quotedText = "quoted")
        val state = ChatInputState().apply {
            setMessageText("follow up")
            updateQuote(quote)
        }

        val restored = ChatInputState().apply {
            restoreDraft(JsonInstant.decodeFromString<ChatDraft>(JsonInstant.encodeToString(state.toDraft())))
        }

        assertEquals(quote, restored.quote)
        assertEquals("follow up", restored.textContent.text.toString())
    }

    @Test
    fun `quote-only draft is non-empty and survives restore`() {
        val quote = MessageQuote(Uuid.random(), paragraphIndex = 1, quotedText = "quoted only")
        val state = ChatInputState().apply { updateQuote(quote) }

        assertFalse(state.isEmpty())
        assertFalse(state.toDraft().isEmpty())

        val restored = ChatInputState().apply {
            restoreDraft(JsonInstant.decodeFromString<ChatDraft>(JsonInstant.encodeToString(state.toDraft())))
        }
        assertEquals(quote, restored.quote)
        assertFalse(restored.isEmpty())
    }

    @Test
    fun `a quote pushed outside the window warns and keeps the draft until a retry succeeds`() = runBlocking {
        val source = UIMessage.assistant("source")
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = listOf(source.toMessageNode()))
        val state = ChatInputState().apply { updateQuote(MessageQuote(source.id, quotedText = "source")) }
        val before = state.toDraft()
        var warnings = 0
        state.submit(onRejected = { warnings++ }) { parts, id, quote ->
            assertNull(id)
            val decision = conversation.admitChatInput(parts, true, InputPhase.Idle, quote, limit = 1)
            assertEquals(InputAdmissionDecision.Reject(AdmissionRejectReason.QUOTE_UNAVAILABLE), decision)
            decision !is InputAdmissionDecision.Reject
        }
        assertEquals(1, warnings)
        assertEquals(before, state.toDraft())

        val inbox = ConversationInbox()
        state.submit(onRejected = { warnings++ }) { parts, _, quote ->
            val decision = conversation.admitChatInput(parts, true, InputPhase.Idle, quote, limit = 2)
            decision is InputAdmissionDecision.Queue && inbox.enqueue(parts, quote = quote) != null
        }
        assertEquals(1, warnings)
        assertTrue(state.toDraft().isEmpty())
        assertEquals(before.quote, inbox.nextMessage()!!.quote)
    }

    @Test
    fun `rejected edit keeps a quote-only draft and late acceptance does not clear new input`() = runBlocking {
        val state = editing(emptyList())
        state.updateQuote(MessageQuote(Uuid.random(), quotedText = "source"))
        val before = state.toDraft()
        var warnings = 0
        state.submit(onRejected = { warnings++ }) { parts, id, quote ->
            assertEquals(before.editingMessageId, id)
            assertEquals(before.quote, quote)
            assertTrue(parts.isEmpty())
            false
        }
        assertEquals(1, warnings)
        assertEquals(before, state.toDraft())
        state.submit(onRejected = { warnings++ }) { _, _, _ ->
            state.setMessageText("new input")
            true
        }
        assertEquals("new input", state.toDraft().text)
        assertEquals(1, warnings)
    }

    @Test
    fun cancelledQuoteEditCanBeRetriedWithTheSameSnapshot() = runBlocking {
        val state = editing(emptyList())
        state.updateQuote(MessageQuote(Uuid.random(), quotedText = "saved source"))
        val before = state.toDraft()
        val cancellation = CancellationException("cancel edit")
        val failure = runCatching {
            state.submit(onRejected = { error("unexpected rejection") }) { _, _, _ -> throw cancellation }
        }.exceptionOrNull()
        assertEquals(cancellation, failure)
        assertEquals(before, state.toDraft())

        state.submit(onRejected = { error("unexpected rejection") }) { parts, id, quote ->
            assertTrue(parts.isEmpty())
            assertEquals(before.editingMessageId, id)
            assertEquals(before.quote, quote)
            true
        }
        assertTrue(state.toDraft().isEmpty())
    }

    @Test
    fun `blank quote does not enable sending or persist a draft`() {
        val state = ChatInputState().apply {
            updateQuote(MessageQuote(Uuid.random(), quotedText = "   "))
        }

        assertTrue(state.isEmpty())
        assertTrue(state.toDraft().isEmpty())
    }

    @Test
    fun `draft of missing message keeps text and new attachments`() {
        val original = UIMessagePart.Image("file:///old.png")
        val added = UIMessagePart.Image("file:///new.png")
        val draft = ChatDraft(
            text = "edited",
            parts = listOf(original, added),
            editingMessageId = Uuid.random(),
            editingParts = listOf(UIMessagePart.Text("answer"), original),
        )

        assertEquals(ChatDraft(text = "edited", parts = listOf(added)), draft.withoutEditing())
    }

    @Test
    fun `cleared input is an empty draft`() {
        val state = ChatInputState()
        state.setMessageText("hello")
        state.clearInput()

        assertTrue(state.toDraft().isEmpty())
    }

    @Test
    fun `exit editing keeps text and new attachments only`() {
        val original = UIMessagePart.Image("file:///old.png")
        val added = UIMessagePart.Image("file:///new.png")
        val state = editing(listOf(UIMessagePart.Text("answer"), original))
        state.messageContent = state.messageContent + added

        state.exitEditing()
        state.setMessageText("suggestion")

        assertFalse(state.isEditing())
        assertEquals(listOf(UIMessagePart.Text("suggestion"), added), state.getContents())
        assertEquals(setOf(added.url), state.toDraft().ownedFileUrls())
    }
}
