package me.rerere.rikkahub.service

import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class MessageAdmissionTest {
    private val plainText = listOf(UIMessagePart.Text("换个方向"))
    private val withAttachment = listOf(UIMessagePart.Text("看图"), UIMessagePart.Image("file:///a.png"))

    @Test
    fun `resolve input phase keeps pause approval compression terminal priority stable`() {
        assertEquals(
            InputPhase.Paused,
            resolveInputPhase(
                awaitingApproval = true,
                jobPresent = true,
                activity = SessionActivity.Generating,
                steerGateOpen = true,
                submitting = true,
                paused = true,
                toolExecuting = true,
            ),
        )
        assertEquals(
            InputPhase.AwaitingApproval,
            resolveInputPhase(
                awaitingApproval = true,
                jobPresent = false,
                activity = null,
                steerGateOpen = false,
                submitting = false,
                paused = false,
                toolExecuting = false,
            ),
        )
        assertEquals(
            InputPhase.Compressing,
            resolveInputPhase(
                awaitingApproval = false,
                jobPresent = true,
                activity = SessionActivity.Compressing,
                steerGateOpen = false,
                submitting = false,
                paused = false,
                toolExecuting = false,
            ),
        )
        assertEquals(
            InputPhase.ToolExecuting,
            resolveInputPhase(
                awaitingApproval = false,
                jobPresent = true,
                activity = SessionActivity.Generating,
                steerGateOpen = true,
                submitting = false,
                paused = false,
                toolExecuting = true,
            ),
        )
        assertEquals(
            InputPhase.Streaming,
            resolveInputPhase(
                awaitingApproval = false,
                jobPresent = true,
                activity = SessionActivity.Generating,
                steerGateOpen = true,
                submitting = false,
                paused = false,
                toolExecuting = false,
            ),
        )
        // 生成任务还在但入口已关：属于收尾提交，不能当 Streaming 插话。
        assertEquals(
            InputPhase.TerminalCommitting,
            resolveInputPhase(
                awaitingApproval = false,
                jobPresent = true,
                activity = SessionActivity.Generating,
                steerGateOpen = false,
                submitting = false,
                paused = false,
                toolExecuting = false,
            ),
        )
        assertEquals(
            InputPhase.TerminalCommitting,
            resolveInputPhase(
                awaitingApproval = false,
                jobPresent = false,
                activity = null,
                steerGateOpen = false,
                submitting = true,
                paused = false,
                toolExecuting = false,
            ),
        )
        assertEquals(
            InputPhase.Idle,
            resolveInputPhase(
                awaitingApproval = false,
                jobPresent = false,
                activity = null,
                steerGateOpen = false,
                submitting = false,
                paused = false,
                toolExecuting = false,
            ),
        )
    }

    @Test
    fun `plain text steers in active phases with matching boundary`() {
        assertEquals(
            InputAdmissionDecision.Steer("换个方向", SteerTiming.NEXT_STEP),
            decideInputAdmission(plainText, answer = true, phase = InputPhase.Streaming),
        )
        assertEquals(
            InputAdmissionDecision.Steer("换个方向", SteerTiming.AFTER_CURRENT_TOOL),
            decideInputAdmission(plainText, answer = true, phase = InputPhase.ToolExecuting),
        )
        assertEquals(
            InputAdmissionDecision.Steer("换个方向", SteerTiming.CANCEL_PENDING_TOOL),
            decideInputAdmission(plainText, answer = true, phase = InputPhase.AwaitingApproval),
        )
        assertEquals(
            InputAdmissionDecision.Queue(QueueHint.NONE),
            decideInputAdmission(plainText, answer = true, phase = InputPhase.Idle),
        )
    }

    @Test
    fun `a valid quote admits an otherwise empty turn`() {
        val quote = MessageQuote(Uuid.random(), quotedText = "quoted source")

        assertEquals(
            InputAdmissionDecision.Queue(QueueHint.NONE),
            decideInputAdmission(emptyList(), answer = true, phase = InputPhase.Idle, quote = quote),
        )
        assertEquals(
            InputAdmissionDecision.Queue(QueueHint.ANSWER_FALSE),
            decideInputAdmission(emptyList(), answer = false, phase = InputPhase.Idle, quote = quote),
        )
        assertEquals(
            InputAdmissionDecision.Reject(AdmissionRejectReason.EMPTY),
            decideInputAdmission(emptyList(), answer = true, phase = InputPhase.Idle),
        )
    }

    @Test
    fun `active steers anchor only current sources and keep raw content on fallback`() {
        val source = UIMessage.assistant("answer")
        val quote = MessageQuote(source.id, paragraphIndex = 0, quotedText = "answer")
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = listOf(source.toMessageNode()))
        for (phase in listOf(InputPhase.Streaming, InputPhase.ToolExecuting, InputPhase.AwaitingApproval)) {
            val decision = conversation.admitChatInput(plainText, true, phase, quote, 0) as InputAdmissionDecision.Steer
            val inbox = ConversationInbox()
            inbox.enqueueSteer(decision.text, decision.timing, decision.quote)
            assertTrue(inbox.takeSteers().single().text.endsWith(quote.anchorText(plainText.single().text)))
            inbox.enqueueSteer(decision.text, decision.timing, decision.quote)
            assertEquals(1, inbox.promoteSteersToQueue())
            val promoted = inbox.nextMessage()!!
            assertEquals(quote, promoted.quote)
            assertEquals(plainText, promoted.parts)
            val stale = quote.copy(sourceMessageId = Uuid.random())
            assertEquals(decision.copy(quote = null), conversation.admitChatInput(plainText, true, phase, stale, 0))
        }
    }

    @Test
    fun `quote-only turns stay queued while a generation is active`() {
        val quote = MessageQuote(Uuid.random(), quotedText = "quoted source")

        for (phase in listOf(InputPhase.Streaming, InputPhase.ToolExecuting, InputPhase.AwaitingApproval)) {
            assertEquals(
                InputAdmissionDecision.Queue(QueueHint.ATTACHMENT_NOT_STEERABLE),
                decideInputAdmission(emptyList(), answer = true, phase = phase, quote = quote),
            )
        }
    }

    @Test
    fun `attachments answer false compression terminal and pause never silently become steer`() {
        for (phase in listOf(InputPhase.Streaming, InputPhase.ToolExecuting, InputPhase.AwaitingApproval)) {
            assertEquals(
                InputAdmissionDecision.Queue(QueueHint.ATTACHMENT_NOT_STEERABLE),
                decideInputAdmission(withAttachment, answer = true, phase = phase),
            )
        }
        for (phase in InputPhase.entries) {
            assertEquals(
                InputAdmissionDecision.Queue(QueueHint.ANSWER_FALSE),
                decideInputAdmission(plainText, answer = false, phase = phase),
            )
        }
        assertEquals(
            InputAdmissionDecision.Queue(QueueHint.COMPRESSING),
            decideInputAdmission(plainText, answer = true, phase = InputPhase.Compressing),
        )
        assertEquals(
            InputAdmissionDecision.Queue(QueueHint.COMPRESSING),
            decideInputAdmission(withAttachment, answer = true, phase = InputPhase.Compressing),
        )
        assertEquals(
            InputAdmissionDecision.Queue(QueueHint.TERMINAL_COMMITTING),
            decideInputAdmission(plainText, answer = true, phase = InputPhase.TerminalCommitting),
        )
        assertEquals(
            InputAdmissionDecision.Queue(QueueHint.PAUSED),
            decideInputAdmission(plainText, answer = true, phase = InputPhase.Paused),
        )
        assertEquals(
            InputAdmissionDecision.Queue(QueueHint.PAUSED),
            decideInputAdmission(withAttachment, answer = true, phase = InputPhase.Paused),
        )
        assertEquals(
            InputAdmissionDecision.Reject(AdmissionRejectReason.EMPTY),
            decideInputAdmission(listOf(UIMessagePart.Text("   ")), answer = true, phase = InputPhase.Streaming),
        )
    }

    @Test
    fun `queued message action exposes disabled reason and only steers when admissible`() {
        val text = QueuedMessage(parts = plainText)
        assertEquals(
            QueueActionAvailability(QueueActionKind.SEND_NOW, enabled = true),
            queuedMessageAction(text, InputPhase.Idle),
        )
        assertEquals(
            QueueActionAvailability(QueueActionKind.SEND_NOW, enabled = true),
            queuedMessageAction(text, InputPhase.Paused),
        )
        assertEquals(
            QueueActionAvailability(QueueActionKind.SEND_NOW, enabled = false, block = QueueActionBlock.COMPRESSING),
            queuedMessageAction(text, InputPhase.Compressing),
        )
        assertEquals(
            QueueActionAvailability(QueueActionKind.SEND_NOW, enabled = false, block = QueueActionBlock.TERMINAL_COMMITTING),
            queuedMessageAction(text, InputPhase.TerminalCommitting),
        )
        for (phase in listOf(InputPhase.Streaming, InputPhase.ToolExecuting, InputPhase.AwaitingApproval)) {
            assertEquals(
                QueueActionAvailability(QueueActionKind.STEER, enabled = true),
                queuedMessageAction(text, phase),
            )
            val attachment = queuedMessageAction(QueuedMessage(parts = withAttachment), phase)
            assertEquals(QueueActionKind.STEER, attachment.kind)
            assertFalse(attachment.enabled)
            assertEquals(QueueActionBlock.ATTACHMENTS, attachment.block)

            val noAnswer = queuedMessageAction(QueuedMessage(parts = plainText, answer = false), phase)
            assertEquals(QueueActionKind.STEER, noAnswer.kind)
            assertFalse(noAnswer.enabled)
            assertEquals(QueueActionBlock.ANSWER_FALSE, noAnswer.block)

            val voice = queuedMessageAction(QueuedMessage(parts = plainText, assistantOwned = true), phase)
            assertEquals(QueueActionKind.STEER, voice.kind)
            assertFalse(voice.enabled)
            assertEquals(QueueActionBlock.VOICE_TURN_REQUIRED, voice.block)

            val editing = queuedMessageAction(QueuedMessage(parts = plainText, isEditing = true), phase)
            assertEquals(QueueActionKind.SEND_NOW, editing.kind)
            assertFalse(editing.enabled)
            assertEquals(QueueActionBlock.EDITING, editing.block)
        }
        assertTrue(queuedMessageAction(text, InputPhase.Streaming).enabled)
    }
}