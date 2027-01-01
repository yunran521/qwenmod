package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.uuid.Uuid
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Notification01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.service.InboxState
import me.rerere.rikkahub.service.InputPhase
import me.rerere.rikkahub.service.QueueActionAvailability
import me.rerere.rikkahub.service.QueueActionBlock
import me.rerere.rikkahub.service.QueueActionKind
import me.rerere.rikkahub.service.QueueHint
import me.rerere.rikkahub.service.QueuedMessage
import me.rerere.rikkahub.service.QueuedNotice
import me.rerere.rikkahub.service.SteerTiming
import me.rerere.rikkahub.service.queuedMessageAction
import me.rerere.rikkahub.ui.components.message.MessageQuoteBlock
import me.rerere.rikkahub.ui.hooks.ChatInputState
import org.koin.compose.koinInject

@Composable
internal fun MessageQueuePanel(
    state: InboxState,
    phase: InputPhase = InputPhase.Idle,
    onRemove: (Uuid) -> Unit,
    onSendNow: (Uuid) -> Unit = {},
    onBeginEdit: (Uuid) -> QueuedMessage?,
    onFinishEdit: (Uuid, List<UIMessagePart>?) -> Unit,
    onResume: () -> Unit,
) {
    var editing by remember { mutableStateOf<QueuedMessage?>(null) }
    if (state.items.isNotEmpty() || state.steers.isNotEmpty()) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("chat_message_queue"),
        ) {
            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val steerHeader = steerHeader(state)
                    val queueHeader = queueHeader(state)
                    Text(
                        text = listOfNotNull(steerHeader, queueHeader).joinToString(" · "),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .weight(1f)
                            .padding(vertical = 8.dp),
                    )
                    if (state.paused) {
                        TextButton(onClick = onResume) { Text(stringResource(R.string.chat_page_queue_resume)) }
                    }
                }
                LazyColumn(modifier = Modifier.heightIn(max = 180.dp)) {
                    itemsIndexed(
                        state.items,
                        key = { _, item -> item.id }) { index, item ->
                        // 通知不能编辑，删除就是不再发给模型
                        if (item is QueuedNotice) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Notification01,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = item.notice.title,
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                TextButton(onClick = { onRemove(item.id) }) {
                                    Text(stringResource(R.string.chat_page_queue_remove))
                                }
                            }
                            return@itemsIndexed
                        }
                        val message = item as QueuedMessage
                        val action = queuedMessageAction(message, phase)
                        val hint = queueMessageHint(message, phase, state.paused, action)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            val attachmentLabels = listOf(
                                stringResource(R.string.chat_page_queue_image),
                                stringResource(R.string.chat_page_queue_file),
                                stringResource(R.string.chat_page_queue_audio),
                                stringResource(R.string.chat_page_queue_video),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${index + 1}. " + message.parts.joinToString(" ") {
                                        when (it) {
                                            is UIMessagePart.Text -> it.text
                                            is UIMessagePart.Image -> attachmentLabels[0]
                                            is UIMessagePart.Document -> attachmentLabels[1]
                                            is UIMessagePart.Audio -> attachmentLabels[2]
                                            is UIMessagePart.Video -> attachmentLabels[3]
                                            else -> ""
                                        }
                                    }.ifBlank { message.quote?.truncatedText(240).orEmpty() },
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (hint != null) {
                                    Text(
                                        text = hint,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (action.enabled) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.error
                                        },
                                    )
                                }
                            }
                            TextButton(
                                enabled = action.enabled,
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                onClick = { onSendNow(message.id) },
                            ) {
                                Text(if (action.kind == QueueActionKind.STEER) "改为插话" else "立即发送")
                            }
                            TextButton(
                                enabled = !message.isEditing,
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                onClick = { editing = onBeginEdit(message.id) },
                            ) {
                                Text(if (message.isEditing) stringResource(R.string.chat_page_queue_editing) else stringResource(R.string.edit))
                            }
                            TextButton(
                                enabled = !message.isEditing,
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                onClick = { onRemove(message.id) },
                            ) { Text(stringResource(R.string.chat_page_queue_remove)) }
                        }
                    }
                    itemsIndexed(
                        state.steers,
                        key = { _, item -> item.id }) { _, steer ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.Notification01,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "插话：${steer.text}",
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = steerTimingLabel(steer.timing),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            TextButton(
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                onClick = { onRemove(steer.id) },
                            ) {
                                Text(stringResource(R.string.chat_page_queue_remove))
                            }
                        }
                    }
                }
            }
        }
    }

    editing?.let { message ->
        val input = remember(message.id) {
            ChatInputState().apply {
                editingMessage = message.id
                setContents(message.parts)
                updateQuote(message.quote)
            }
        }
        // MOD: 这份输入状态属于对话框，在图片上画完的保存也归对话框的作用域，关掉对话框时取消并清理
        val importScope = rememberCoroutineScope()
        val filesManager: FilesManager = koinInject()
        val importer = remember(input) { ChatAttachmentImporter(importScope, input, filesManager) }
        ChatAttachmentImportEffects(importer)
        val finishEdit by rememberUpdatedState(onFinishEdit)
        // Leaving the page or dismissing the dialog must release the queue item.
        DisposableEffect(message.id) {
            onDispose { finishEdit(message.id, null) }
        }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(stringResource(R.string.chat_page_queue_edit_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    input.quote?.let { MessageQuoteBlock(it) }
                    if (input.messageContent.isNotEmpty()) MediaFileInputRow(input, importer)
                    TextField(
                        state = input.textContent,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("chat_queue_edit_text"),
                        lineLimits = TextFieldLineLimits.MultiLine(
                            minHeightInLines = 3,
                            maxHeightInLines = 8
                        ),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !input.isEmpty() && !input.isImporting(),
                    onClick = {
                        onFinishEdit(message.id, input.getContents())
                        editing = null
                    },
                ) { Text(stringResource(R.string.chat_page_save)) }
            },
            dismissButton = {
                TextButton(onClick = { editing = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

private fun steerHeader(state: InboxState): String? {
    if (state.steers.isEmpty()) return null
    val timings = state.steers.map { it.timing }.toSet()
    return when {
        SteerTiming.CANCEL_PENDING_TOOL in timings ->
            "已收到插话（${state.steers.size}）：原待审批动作不会执行，将重新规划"

        SteerTiming.AFTER_CURRENT_TOOL in timings ->
            "插话待生效（${state.steers.size}）：将在当前工具结束后生效"

        else -> "插话将在下一步生效（${state.steers.size}）"
    }
}

private fun queueHeader(state: InboxState): String? {
    val count = state.messages.size
    if (count == 0) return null
    return if (state.paused) "排队（已暂停） $count" else "排队消息 $count"
}

private fun steerTimingLabel(timing: SteerTiming): String = when (timing) {
    SteerTiming.NEXT_STEP -> "将在下一步生效"
    SteerTiming.AFTER_CURRENT_TOOL -> "将在当前工具结束后生效"
    SteerTiming.CANCEL_PENDING_TOOL -> "原待审批动作作废，随后重新规划"
}

private fun queueMessageHint(
    message: QueuedMessage,
    phase: InputPhase,
    paused: Boolean,
    action: QueueActionAvailability,
): String? {
    if (message.queueHint == QueueHint.STEER_FALLBACK) return "插话未及时消费，已排队，下一轮发送"
    val blockHint = when (action.block) {
        QueueActionBlock.EDITING -> "正在编辑"
        QueueActionBlock.ATTACHMENTS -> "含附件，已排队（当前不可插话）"
        QueueActionBlock.ANSWER_FALSE -> "仅记录，不触发回复"
        QueueActionBlock.COMPRESSING -> "正在压缩上下文，当前不可立即发送"
        QueueActionBlock.TERMINAL_COMMITTING -> "当前任务收尾中，暂不可立即发送"
        QueueActionBlock.VOICE_TURN_REQUIRED -> "语音消息需单独成轮，已排队（当前不可插话）"
        null -> null
    }
    if (blockHint != null) return blockHint
    if (!message.answer) return "仅记录，不触发回复"
    if (paused) return "队列已暂停，恢复后发送"
    if (action.enabled && action.kind == QueueActionKind.STEER) return "纯文本，可改为插话立即生效"
    if (phase == InputPhase.Compressing && message.queueHint == QueueHint.COMPRESSING) {
        return "正在压缩上下文，已排队"
    }
    return null
}