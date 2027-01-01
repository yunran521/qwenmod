package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuoteRequestTest {
    private val source = UIMessage.assistant("first\n\nsecond")
    private val quote = MessageQuote(source.id, sourcePartIndex = 0, paragraphIndex = 1, quotedText = "second")
    private val user = UIMessage(role = MessageRole.USER, parts = emptyList(), quote = quote)

    @Test
    fun `quote-only turn becomes a single anchor before templates while the full source stays intact`() = runBlocking {
        val request = prepareChatMessages(listOf(source, user), limit = 0, systemPrompt = {}) { projected ->
            val turn = projected.last()
            assertEquals(listOf(UIMessagePart.Text(quote.anchorText(""))), turn.parts)
            assertFalse(turn.isSynthetic)
            assertNull(turn.quote)
            projected
        }
        assertEquals(source, request[1])
        assertTrue(request.last().toText().contains("> second"))
        assertEquals(quote, user.quote)
        assertTrue(user.parts.isEmpty())
    }

    @Test
    fun `trimmed quote-only history cannot turn into a timestamp-only user request`() = runBlocking {
        val request = prepareChatMessages(listOf(source, user), limit = 1, systemPrompt = {}) { it }
        assertFalse(request.any { it.id == user.id })
        assertFalse(request.any { "second" in it.toText() })
    }

    @Test
    fun `a checkpoint hides a stale quote without losing the actual question`() = runBlocking {
        val checkpoint = UIMessage.user("summary").copy(isContextCheckpoint = true)
        val question = user.copy(parts = listOf(UIMessagePart.Text("follow up")))
        val request = prepareChatMessages(listOf(source, checkpoint, question), limit = 0, systemPrompt = {}) { it }
        assertTrue(request.last().toText().startsWith("follow up"))
        assertFalse(request.any { "second" in it.toText() })
        assertNull(request.last().quote)
    }
}
