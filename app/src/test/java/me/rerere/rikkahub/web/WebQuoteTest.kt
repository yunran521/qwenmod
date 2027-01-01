package me.rerere.rikkahub.web

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.editMessage
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.service.ConversationInbox
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.EditMessageRequest
import me.rerere.rikkahub.web.dto.SendMessageRequest
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.dto.toQueueDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class WebQuoteTest {
    private val source = UIMessage.assistant("intro\n\nanswer")
    private val quote = MessageQuote(source.id, sourcePartIndex = 0, paragraphIndex = 1, quotedText = "answer")
    private val user = UIMessage(role = MessageRole.USER, parts = emptyList(), quote = quote)

    @Test
    fun `a quote-only message can round trip through a web snapshot and send request`() {
        val request = JsonInstant.decodeFromString<SendMessageRequest>(JsonInstant.encodeToString(user.toDto()))
        assertEquals(SendMessageRequest(emptyList(), quote), request)
    }

    @Test
    fun `web queue keeps a quote-only record without requesting a reply`() {
        val inbox = ConversationInbox()
        inbox.enqueue(emptyList(), answer = false, quote = quote)
        val queued = inbox.state.value.toQueueDto().messages.single()
        val request = JsonInstant.decodeFromString<SendMessageRequest>(JsonInstant.encodeToString(queued))
        assertFalse(queued.answer)
        assertEquals(quote, request.quote)
    }

    @Test
    fun queuedSteerAndFallbackExposeTheSameSnapshotWithoutChangingTheText() {
        val inbox = ConversationInbox()
        inbox.enqueueSteer("follow up", quote = quote)
        val steer = inbox.state.value.toQueueDto().steers.single()
        assertEquals("follow up", steer.text)
        assertEquals(quote, steer.quote)
        assertEquals(1, inbox.promoteSteersToQueue())
        val queue = inbox.state.value.toQueueDto()
        assertTrue(queue.steers.isEmpty())
        val message = queue.messages.single()
        assertEquals(quote, message.quote)
        assertEquals(UIMessage.user("follow up").parts, message.parts)
    }

    @Test
    fun `omitting quote preserves it but removing the last content is rejected`() {
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(source.toMessageNode(), user.toMessageNode()),
        )
        val request = JsonInstant.decodeFromString<EditMessageRequest>("""{"parts":[]}""")
        assertFalse(request.clearQuote)
        val edited = conversation.editMessage(user.id, request.parts, preserveQuote = request.preserveQuote)
        assertEquals(2, edited.messageNodes.last().messages.size)
        assertEquals(quote, edited.currentMessages.last().quote)
        val clear = JsonInstant.decodeFromString<EditMessageRequest>("""{"parts":[],"clearQuote":true}""")
        assertTrue(clear.clearQuote)
        assertSame(conversation, conversation.editMessage(user.id, clear.parts, preserveQuote = clear.preserveQuote))
        val cleared = conversation.editMessage(
            user.id,
            UIMessage.user("body").parts,
            preserveQuote = clear.preserveQuote
        )
        assertNull(cleared.currentMessages.last().quote)
    }
}
