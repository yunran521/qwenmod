package me.rerere.rikkahub.ui.pages.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.service.ConversationInbox
import me.rerere.rikkahub.service.InputAdmissionDecision
import me.rerere.rikkahub.service.InputPhase
import me.rerere.rikkahub.service.admitChatInput
import me.rerere.rikkahub.ui.hooks.ChatInputState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ChatContinuationInputTest {
    private val prompt = "Continue without repeating."
    private val source = UIMessage.assistant("partial").copy(streamInterrupted = true)
    private val conversation = Conversation(assistantId = Uuid.random(), messageNodes = listOf(source.toMessageNode()))
    private val quote = MessageQuote(source.id, quotedText = "partial")
    private val input = ChatInputState()
    private val inbox = ConversationInbox()
    private var confirmations = 0
    private var missingModel = 0
    private var duplicates = 0
    private var sends = 0

    private fun request(hasModel: Boolean = true, send: () -> Unit = {}) {
        input.requestContinuation(
            prompt = prompt,
            hasModel = hasModel,
            inbox = inbox.state.value,
            onSend = {
                sends++
                send()
            },
            onMissingModel = { missingModel++ },
            onDuplicate = { duplicates++ },
            onConfirmAppend = { confirmations++ },
        )
    }

    private fun submit() = runBlocking {
        input.submit(onRejected = { error("Unexpected rejection") }) { parts, editingId, snapshot ->
            assertNull(editingId)
            assertNull(snapshot)
            val decision = conversation.admitChatInput(parts, true, InputPhase.Idle, snapshot, limit = 10)
            assertTrue(decision is InputAdmissionDecision.Queue)
            inbox.enqueue(parts, answer = true, quote = snapshot) != null
        }
    }

    @Test
    fun `one tap admits a single plain continuation and another tap cannot duplicate the queued turn`() {
        request { submit() }
        request { submit() }
        assertEquals(1, sends)
        val queued = inbox.state.value.messages.single()
        assertTrue(queued.answer)
        assertEquals(listOf(UIMessagePart.Text(prompt)), queued.parts)
        assertNull(queued.quote)
        assertTrue(input.isEmpty())
        inbox.remove(queued.id)
        request { submit() }
        assertEquals(2, sends)
        assertEquals(1, inbox.state.value.messages.size)
    }

    @Test
    fun `quote only requires confirmation and cancel leaves the draft untouched`() {
        input.updateQuote(quote)
        val before = input.toDraft()
        request()
        assertEquals(1, confirmations)
        assertEquals(before, input.toDraft())
        request()
        input.appendContinuationIfNeeded(prompt)
        assertEquals(before.copy(text = prompt), input.toDraft())
        assertEquals(0, sends)
    }

    @Test
    fun `confirmation appends once to the latest text preserving attachment and quote`() {
        input.setMessageText("first")
        input.updateQuote(quote)
        input.messageContent = listOf(UIMessagePart.Image("file:///image.png"))
        request()
        assertEquals(1, confirmations)
        input.setMessageText("latest")
        val before = input.toDraft()
        input.appendContinuationIfNeeded(prompt)
        input.appendContinuationIfNeeded(prompt)
        request()
        assertEquals(before.copy(text = "latest\n$prompt"), input.toDraft())
        assertEquals(1, duplicates)
        assertEquals(0, sends)
    }

    @Test
    fun `an edit starting before confirmation cannot be submitted or changed`() {
        input.updateQuote(quote)
        request()
        input.editingMessage = Uuid.random()
        val before = input.toDraft()
        input.appendContinuationIfNeeded(prompt)
        request()
        assertEquals(before, input.toDraft())
        assertEquals(1, confirmations)
        assertEquals(0, sends)
    }

    @Test
    fun `missing model keeps the prompt for retry without sending`() {
        request(hasModel = false)
        request()
        assertEquals(1, missingModel)
        assertEquals(1, duplicates)
        assertEquals(prompt, input.toDraft().text)
        assertEquals(0, sends)
    }

    @Test
    fun `pending import keeps the prompt until the attachment arrives`() = runBlocking {
        input.trackImport {
            request()
            input.messageContent = listOf(UIMessagePart.Image("file:///import.png"))
        }
        assertEquals(prompt, input.toDraft().text)
        assertEquals(1, input.messageContent.size)
        assertEquals(0, sends)
        assertFalse(input.isImporting())
    }

    @Test
    fun `rejection then cancellation retains prompt and manual retry enqueues once`() {
        var rejected = false
        request {
            runBlocking {
                input.submit(onRejected = { rejected = true }) { _, _, _ -> false }
            }
        }
        assertTrue(rejected)
        assertEquals(prompt, input.toDraft().text)
        try {
            runBlocking {
                input.submit(
                    onRejected = { error("Unexpected rejection") }
                ) { _, _, _ -> throw CancellationException() }
            }
            error("Expected cancellation")
        } catch (_: CancellationException) {
            assertEquals(prompt, input.toDraft().text)
        }
        submit()
        assertEquals(1, inbox.state.value.messages.size)
        assertTrue(input.isEmpty())
    }
}
