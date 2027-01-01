package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.core.MessageRole
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMessageQuoteActionTest {
    @Test
    fun `assistant quote action is available with and without assistant bubbles`() {
        val withBubble =
            messageQuoteActionState(MessageRole.ASSISTANT, showAssistantBubble = true, sourceVisible = true)
        val withoutBubble =
            messageQuoteActionState(MessageRole.ASSISTANT, showAssistantBubble = false, sourceVisible = true)

        assertTrue(withBubble.bubbleLongPressEnabled)
        assertTrue(withBubble.actionSheetVisible)
        assertTrue(withBubble.enabled)
        assertFalse(withoutBubble.bubbleLongPressEnabled)
        assertTrue(withoutBubble.actionSheetVisible)
        assertTrue(withoutBubble.enabled)
    }

    @Test
    fun `trimmed or deleted assistant source keeps a disabled sheet action`() {
        for (showAssistantBubble in listOf(true, false)) {
            val state = messageQuoteActionState(
                MessageRole.ASSISTANT,
                showAssistantBubble = showAssistantBubble,
                sourceVisible = false,
            )
            assertFalse(state.bubbleLongPressEnabled)
            assertTrue(state.actionSheetVisible)
            assertFalse(state.enabled)
        }
    }

    @Test
    fun `user messages never expose assistant quote actions`() {
        val state = messageQuoteActionState(MessageRole.USER, showAssistantBubble = true, sourceVisible = true)

        assertFalse(state.bubbleLongPressEnabled)
        assertFalse(state.actionSheetVisible)
        assertFalse(state.enabled)
    }
}
