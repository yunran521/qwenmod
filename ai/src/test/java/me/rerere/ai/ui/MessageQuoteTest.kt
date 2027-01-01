package me.rerere.ai.ui

import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class MessageQuoteTest {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    @Test
    fun `quote serializes and old messages decode without quote`() {
        val source = Uuid.random()
        val quote = MessageQuote(source, paragraphIndex = 1, quotedText = "second")
        val encoded = json.encodeToString(UIMessage.serializer(), UIMessage.user("follow up").copy(quote = quote))
        assertEquals(quote, json.decodeFromString<UIMessage>(encoded).quote)
        val legacy = json.encodeToString(UIMessage.serializer(), UIMessage.user("old"))
        assertEquals(null, json.decodeFromString<UIMessage>(legacy).quote)
    }

    @Test
    fun `quote visibility follows context limit`() {
        val old = UIMessage.assistant("old")
        val current = UIMessage.user("current")
        val quote = MessageQuote(old.id, quotedText = "old")
        assertFalse(quote.isVisibleIn(listOf(old, current), 1))
        assertTrue(quote.isVisibleIn(listOf(old, current), 0))
    }

    @Test
    fun `anchor truncates and leaves full historical answer untouched`() {
        val source = UIMessage.assistant("full answer")
        val quote = MessageQuote(source.id, quotedText = "a".repeat(2_100))
        val user = UIMessage.user("question").copy(quote = quote)
        val anchored = user.withQuoteAnchor()
        assertTrue(anchored.toText().contains("question"))
        assertTrue(anchored.toText().length < 2_100)
        assertEquals(quote, user.quote)
        assertFalse(anchored.toText().contains("full answer"))
    }

    @Test
    fun `anchor merges all text parts and remains eligible for template transformation`() {
        val quote = MessageQuote(Uuid.random(), quotedText = "answer")
        val user = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("first"),
                UIMessagePart.Image("file:///image.png"),
                UIMessagePart.Text("second"),
            ),
            quote = quote,
        )

        val anchored = user.withQuoteAnchor()
        val textParts = anchored.parts.filterIsInstance<UIMessagePart.Text>()

        assertFalse(anchored.isSynthetic)
        assertEquals(1, textParts.size)
        assertEquals(1, anchored.parts.count { it is UIMessagePart.Image })
        assertEquals(null, anchored.quote)
        assertEquals(1, textParts.single().text.windowed("first".length).count { it == "first" })
        assertEquals(1, textParts.single().text.windowed("second".length).count { it == "second" })
    }

    @Test
    fun `quote-only user message renders its persisted snapshot into the request anchor`() {
        val quote = MessageQuote(Uuid.random(), quotedText = "saved source")
        val user = UIMessage(role = MessageRole.USER, parts = emptyList(), quote = quote)

        val anchored = user.withQuoteAnchor()

        assertEquals(null, anchored.quote)
        assertEquals(1, anchored.parts.size)
        assertTrue(anchored.toText().contains("> saved source"))
    }

    @Test
    fun `paragraph index is stable in prompt anchor`() {
        val quote = MessageQuote(Uuid.random(), paragraphIndex = 2, quotedText = "line one\nline two")
        assertTrue(quote.anchorText("ask").contains("paragraph 3"))
        assertTrue(quote.anchorText("ask").contains("> line one\n> line two"))
    }
}
