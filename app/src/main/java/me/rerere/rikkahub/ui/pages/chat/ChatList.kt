package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.activity.compose.LocalActivity
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalScrollCaptureInProgress
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlin.math.roundToInt
import kotlin.uuid.Uuid
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.ai.ui.MessageQuote
import me.rerere.ai.ui.visibleContext
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.withConversation
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.ui.components.message.ChatMessage
import me.rerere.rikkahub.ui.components.richtext.preview.LocalInlinePreviewTouchLock
import me.rerere.rikkahub.ui.components.ui.ErrorCardsDisplay
import me.rerere.rikkahub.ui.hooks.ImeLazyListAutoScroller
import me.rerere.rikkahub.ui.theme.ChatFontProvider
import me.rerere.rikkahub.utils.plus
import me.rerere.ui.components.ListSelectableItem

private const val TAG = "ChatList"
private const val LoadingIndicatorKey = "LoadingIndicator"
private const val ScrollBottomKey = "ScrollBottomKey"

private data class ReplyScrollState(
    val layout: LazyListLayoutInfo,
    val scrolling: Boolean,
    val canScrollForward: Boolean,
    val loading: Boolean,
    val scrollRequest: Int,
)

@Composable
fun ChatList(
    innerPadding: PaddingValues,
    conversation: Conversation,
    state: LazyListState,
    previewListState: LazyListState,
    selectionState: ChatSelectionState,
    scrollAnchor: ChatScrollAnchorState,
    loading: Boolean,
    compressing: Boolean = false,
    processingStatus: String? = null,
    previewMode: Boolean,
    onPreviewModeChange: (Boolean) -> Unit,
    settings: Settings,
    hazeState: HazeState,
    errors: List<ChatError> = emptyList(),
    onDismissError: (Uuid) -> Unit = {},
    onClearAllErrors: () -> Unit = {},
    onRegenerate: (UIMessage) -> Unit = {},
    onEdit: (UIMessage) -> Unit = {},
    onForkMessage: (UIMessage) -> Unit = {},
    onDelete: (UIMessage) -> Unit = {},
    onUpdateMessage: (MessageNode) -> Unit = {},
    onClickSuggestion: (String) -> Unit = {},
    onContinueDraft: ((String) -> Unit)? = null,
    onTranslate: ((UIMessage, java.util.Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onJumpToMessage: (Int) -> Unit = {},
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onQuote: ((MessageQuote) -> Unit)? = null,
    onQuoteClick: (Uuid) -> Unit = {},
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    onConversationSystemPromptChange: ((String?) -> Unit)? = null,
) {
    val previewProgress = rememberPreviewSwipeProgress(previewMode)
    val scope = rememberCoroutineScope()
    // Shared with ChatListNormal so a gesture that starts in a preview can also block the map swipe.
    val previewTouchLock = remember { mutableStateOf(false) }
    val currentPreviewMode by rememberUpdatedState(previewMode)
    val currentOnPreviewModeChange by rememberUpdatedState(onPreviewModeChange)
    val currentConversation by rememberUpdatedState(conversation)
    val swipeToConversationMap by rememberUpdatedState(settings.displaySetting.swipeToConversationMap)
    val layoutDirection = LocalLayoutDirection.current
    val layoutDirectionSign = if (layoutDirection == LayoutDirection.Rtl) -1f else 1f
    // 概览页只在露出来的时候组合，平时不占资源
    val showPreview by remember { derivedStateOf { previewProgress.value > 0f } }
    val showNormal by remember { derivedStateOf { previewProgress.value < 1f } }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .previewSwipeGesture(
                progress = previewProgress,
                scope = scope,
                layoutDirection = layoutDirection,
                // 关掉左滑进入后，从菜单打开的对话地图仍然可以右滑返回
                canEnterPreview = { swipeToConversationMap && currentConversation.messageNodes.isNotEmpty() },
                canSwipe = { !previewTouchLock.value },
                isPreviewMode = { currentPreviewMode },
                onPreviewModeChange = { currentOnPreviewModeChange(it) },
            ),
    ) {
        // 两页像翻页一样整体平移：聊天页向左滑出，概览页从右侧跟进
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val p = previewProgress.value
                    translationX = -p * size.width * layoutDirectionSign
                    alpha = if (showNormal) 1f - p * 0.4f else 0f
                },
        ) {
            ChatListNormal(
                innerPadding = innerPadding,
                conversation = conversation,
                state = state,
                scrollAnchor = scrollAnchor,
                loading = loading,
                compressing = compressing,
                processingStatus = processingStatus,
                settings = settings,
                previewTouchLock = previewTouchLock,
                hazeState = hazeState,
                errors = errors,
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                onRegenerate = onRegenerate,
                onEdit = onEdit,
                onForkMessage = onForkMessage,
                onDelete = onDelete,
                onUpdateMessage = onUpdateMessage,
                onClickSuggestion = onClickSuggestion,
                onContinueDraft = onContinueDraft,
                onTranslate = onTranslate,
                onClearTranslation = onClearTranslation,
                onToolApproval = onToolApproval,
                onToolAnswer = onToolAnswer,
                onQuote = onQuote,
                onQuoteClick = onQuoteClick,
                onToggleFavorite = onToggleFavorite,
                onConversationSystemPromptChange = onConversationSystemPromptChange,
                selectionState = selectionState,
            )
        }

        if (showPreview) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val p = previewProgress.value
                        translationX = (1f - p) * size.width * layoutDirectionSign
                        alpha = 0.4f + p * 0.6f
                    },
            ) {
                ChatListPreview(
                    innerPadding = innerPadding,
                    conversation = conversation,
                    chatListState = state,
                    listState = previewListState,
                    settings = settings,
                    hazeState = hazeState,
                    onJumpToMessage = onJumpToMessage,
                )
            }
        }
    }
}

// 顶部渐隐：消息滚到标题栏下面时逐渐透明，从状态栏一直淡出到标题栏下沿之外，保证标题可读。
// 让内容自己变透明而不是盖一层背景色，背景图和动态渐变背景才不会被盖住。
internal fun Modifier.topFadingEdge(height: Dp): Modifier = this
    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithCache {
        val fadeHeight = height.toPx()
        val brush = Brush.verticalGradient(
            0f to Color.Transparent,
            0.6f to Color.Black.copy(alpha = 0.15f),
            1f to Color.Black,
            startY = 0f,
            endY = fadeHeight,
        )
        onDrawWithContent {
            drawContent()
            drawRect(brush, size = Size(size.width, fadeHeight), blendMode = BlendMode.DstIn)
        }
    }

@Composable
private fun ChatListNormal(
    innerPadding: PaddingValues,
    conversation: Conversation,
    state: LazyListState,
    scrollAnchor: ChatScrollAnchorState,
    loading: Boolean,
    compressing: Boolean,
    processingStatus: String? = null,
    settings: Settings,
    previewTouchLock: MutableState<Boolean>,
    hazeState: HazeState,
    errors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    onRegenerate: (UIMessage) -> Unit,
    onEdit: (UIMessage) -> Unit,
    onForkMessage: (UIMessage) -> Unit,
    onDelete: (UIMessage) -> Unit,
    onUpdateMessage: (MessageNode) -> Unit,
    onClickSuggestion: (String) -> Unit,
    onContinueDraft: ((String) -> Unit)?,
    onTranslate: ((UIMessage, java.util.Locale) -> Unit)?,
    onClearTranslation: (UIMessage) -> Unit,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onQuote: ((MessageQuote) -> Unit)?,
    onQuoteClick: (Uuid) -> Unit,
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    onConversationSystemPromptChange: ((String?) -> Unit)? = null,
    selectionState: ChatSelectionState,
) {
    val scope = rememberCoroutineScope()
    val loadingState by rememberUpdatedState(loading)
    var isRecentScroll by remember { mutableStateOf(false) }
    val conversationUpdated by rememberUpdatedState(conversation)
    val density = LocalDensity.current
    // While a gesture that started inside an inline preview is down, the list must not steal it.
    var stickyFollowBottom by remember(state, conversation.id, scrollAnchor) { mutableStateOf(true) }
    // Pixels covered by the input bar; used when deciding whether the bottom spacer is visible.
    val inputBarHeightPx = with(density) { innerPadding.calculateBottomPadding().toPx() }.roundToInt()
    val activity = LocalActivity.current as? me.rerere.rikkahub.RouteActivity
    // 监听器只注册一次，设置和内边距要实时读：首次组合时设置可能还是 Settings.dummy()
    val currentDisplaySetting by rememberUpdatedState(settings.displaySetting)
    val currentInnerPadding by rememberUpdatedState(innerPadding)

    DisposableEffect(Unit) {
        val listener: (Boolean) -> Boolean = { isVolumeUp ->
            val displaySetting = currentDisplaySetting
            if (displaySetting.enableVolumeKeyScroll) {
                // 列表视口包含标题栏和输入区遮住的部分，翻页时只按可见区域计算
                val padding = currentInnerPadding
                val coveredPx = with(density) {
                    (padding.calculateTopPadding() + 32.dp + padding.calculateBottomPadding()).toPx()
                }
                val scrollAmount = (state.layoutInfo.viewportSize.height - coveredPx) *
                    displaySetting.volumeKeyScrollRatio
                scope.launch { state.scrollBy(if (isVolumeUp) -scrollAmount else scrollAmount) }
                true
            } else false
        }
        activity?.volumeKeyListeners?.add(listener)
        onDispose {
            activity?.volumeKeyListeners?.remove(listener)
            previewTouchLock.value = false
        }
    }

    fun LazyListLayoutInfo.isAtBottom(): Boolean {
        val lastItem = visibleItemsInfo.lastOrNull() ?: return false
        if (lastItem.key != ScrollBottomKey) return false
        val lastPos = lastItem.offset + lastItem.size
        val inputPos = viewportEndOffset - inputBarHeightPx
        return lastPos <= inputPos - 8
    }

    // 聊天选择
    val selectedItems = selectionState.selectedItems
    var showExportSheet by remember { mutableStateOf(false) }

    // 自动跟随键盘滚动
    ImeLazyListAutoScroller(lazyListState = state, canScroll = scrollAnchor::allowsImeScroll)

    // 发送后用户消息置顶，最后一条消息把下面不够一屏的部分用空白补上
    val lastNodeMinHeight = scrollAnchor.rememberLastNodeMinHeight(
        listState = state,
        nodes = conversation.messageNodes,
        bottomKey = ScrollBottomKey,
    )

    val assistant = remember(
        settings.assistants,
        conversation.assistantId,
        conversation.config,
        conversation.modeInjectionIds,
        conversation.lorebookIds,
    ) {
        // 工作区等配置在会话开始后以会话上固定的为准
        settings.getAssistantById(conversation.assistantId)?.withConversation(conversation)
    }
    val contextLimit = assistant?.contextMessageLimit
    val quoteSourceIds = remember(conversation.messageNodes, contextLimit) {
        if (contextLimit == null) emptySet() else {
            conversation.currentMessages.visibleContext(contextLimit).mapTo(hashSetOf()) { it.id }
        }
    }
    val modelById = remember(settings.providers) {
        settings.providers
            .flatMap { it.models }
            .associateBy { it.id }
    }
    val lastMessageIndex = conversation.messageNodes.lastIndex

    // 断流错误提示弹出时，把预留了提示条高度的列表底部滚出来，保证续写按钮不被浮层压住
    val lastStreamInterrupted = conversation.messageNodes.lastOrNull()?.currentMessage?.streamInterrupted == true
    LaunchedEffect(errors.isNotEmpty(), lastStreamInterrupted, loading) {
        if (errors.isNotEmpty() && lastStreamInterrupted && !loading) {
            withFrameNanos {}
            withFrameNanos {}
            state.requestScrollToItem(conversation.messageNodes.lastIndex + 10)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize(),
    ) {
        // 停在底部时跟随输出；有置顶的用户消息时回复在它下面展开，不跟随
        LaunchedEffect(state, conversation.id, scrollAnchor) {
            var wasLoading = false
            var wasAtBottom = false
            var lastScrollRequest = scrollAnchor.scrollRequest
            snapshotFlow {
                ReplyScrollState(
                    state.layoutInfo,
                    state.isScrollInProgress,
                    state.canScrollForward,
                    loadingState,
                    scrollAnchor.scrollRequest,
                )
            }.collect { (layout, scrolling, canScrollForward, loadingNow, scrollRequest) ->
                val followsRequest = scrollAnchor.followReply && scrollRequest != lastScrollRequest
                lastScrollRequest = scrollRequest
                if (scrollAnchor.nodeId != null || layout.visibleItemsInfo.isEmpty()) return@collect

                val atBottom = layout.isAtBottom() || !canScrollForward
                when {
                    followsRequest -> stickyFollowBottom = true
                    scrolling -> stickyFollowBottom = atBottom
                    atBottom -> stickyFollowBottom = true
                    loadingNow && !wasLoading ->
                        stickyFollowBottom = wasAtBottom || (scrollAnchor.followReply && scrollAnchor.scrollPending)
                }
                wasAtBottom = atBottom
                wasLoading = loadingNow

                // A document-driven preview can grow while the reply is streaming. Keep following
                // even if measuring the preview pushed the bottom spacer out of the viewport.
                if (!scrolling && loadingNow && stickyFollowBottom && canScrollForward) {
                    state.requestScrollToItem(conversationUpdated.messageNodes.lastIndex + 10)
                }
            }
        }

        // A lost ACTION_CANCEL must not leave the chat list permanently unscrollable.
        LaunchedEffect(previewTouchLock.value) {
            if (previewTouchLock.value) {
                delay(15_000)
                previewTouchLock.value = false
            }
        }

        // 判断最近是否滚动
        LaunchedEffect(state.isScrollInProgress) {
            if (state.isScrollInProgress) {
                isRecentScroll = true
                delay(1500)
                isRecentScroll = false
            } else {
                delay(1500)
                isRecentScroll = false
            }
        }

        ChatFontProvider(displaySetting = settings.displaySetting) {
          CompositionLocalProvider(
              LocalInlinePreviewTouchLock provides { active -> previewTouchLock.value = active },
          ) {
            LazyColumn(
                state = state,
                userScrollEnabled = !previewTouchLock.value,
                // 顶部留白放进 contentPadding，让消息可以滚动到透明标题栏下面
                contentPadding = PaddingValues(16.dp) + PaddingValues(
                    top = innerPadding.calculateTopPadding(),
                    // 错误提示浮层会盖住列表底部，给提示条预留高度，避免挡住“回复已中断 · 续写草稿”按钮
                    bottom = 32.dp + innerPadding.calculateBottomPadding() + if (errors.isNotEmpty()) 112.dp else 0.dp,
                ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .topFadingEdge(innerPadding.calculateTopPadding() + 24.dp)
                    .hazeSource(state = hazeState),
            ) {
            itemsIndexed(
                items = conversation.messageNodes,
                key = { index, item -> item.id },
            ) { index, node ->
                Column(
                    modifier = if (index == lastMessageIndex) Modifier.chatAnchorMinHeight(lastNodeMinHeight) else Modifier,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    ListSelectableItem(
                        key = node.id,
                        modifier = if (node.id == scrollAnchor.nodeId) Modifier.chatAnchorMessage(scrollAnchor) else Modifier,
                        onSelectChange = {
                            if (!selectedItems.contains(node.id)) {
                                selectedItems.add(node.id)
                            } else {
                                selectedItems.remove(node.id)
                            }
                        },
                        selectedKeys = selectedItems,
                        enabled = selectionState.selecting,
                    ) {
                        ChatMessage(
                            node = node,
                            model = node.currentMessage.modelId?.let(modelById::get)
                                ?: node.currentMessage.snapshotModel(),
                            assistant = assistant,
                            loading = loading && !compressing && index == lastMessageIndex,
                            onRegenerate = {
                                onRegenerate(node.currentMessage)
                            },
                            onEdit = {
                                onEdit(node.currentMessage)
                            },
                            onFork = {
                                onForkMessage(node.currentMessage)
                            },
                            onDelete = {
                                onDelete(node.currentMessage)
                            },
                            onShare = {
                                // 默认选中从第一条到这一条
                                selectionState.start(
                                    conversation.messageNodes.map { it.id }
                                        .subList(0, conversation.messageNodes.indexOf(node) + 1)
                                )
                            },
                            onUpdate = {
                                onUpdateMessage(it)
                            },
                            isFavorite = node.isFavorite,
                            onToggleFavorite = {
                                onToggleFavorite?.invoke(node)
                            },
                            onTranslate = onTranslate,
                            onClearTranslation = onClearTranslation,
                            onToolApproval = onToolApproval,
                            onToolAnswer = onToolAnswer,
                            onQuote = onQuote,
                            onQuoteClick = onQuoteClick,
                            lastMessage = index == lastMessageIndex,
                            quoteEnabled = node.currentMessage.id in quoteSourceIds,
                        )
                    }
                    if (onContinueDraft != null && !loading && !selectionState.selecting &&
                        index == lastMessageIndex && node.currentMessage.streamInterrupted
                    ) {
                        val prompt = stringResource(R.string.chat_page_continue_prompt)
                        FilledTonalButton(onClick = { onContinueDraft(prompt) }) {
                            Text(stringResource(R.string.chat_page_interrupted_continue))
                        }
                    }
                    // 加载行放在最后一条消息的 item 里，置顶补的空白才会在它下面，而不是把它挤到输入框上面
                    if (loading && index == lastMessageIndex) {
                        ChatLoadingIndicator(
                            processingStatus = processingStatus,
                            modifier = Modifier.align(Alignment.CenterHorizontally),
                        )
                    }
                }
            }

            if (!loading && assistant?.allowConversationSystemPrompt == true && onConversationSystemPromptChange != null) {
                item(key = "ConversationSystemPrompt") {
                    ConversationSystemPromptButton(
                        customSystemPrompt = conversation.customSystemPrompt,
                        onSystemPromptChange = onConversationSystemPromptChange,
                    )
                }
            }

            // 还没有消息时没有地方放加载行，单独占一项
            if (loading && conversation.messageNodes.isEmpty()) {
                item(LoadingIndicatorKey) {
                    ChatLoadingIndicator(processingStatus = processingStatus)
                }
            }

            // 为了能正确滚动到这
            item(ScrollBottomKey) {
                Spacer(
                    Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                )
            }
            }
          }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            // 错误消息卡片
            ErrorCardsDisplay(
                errors = errors,
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .zIndex(5f)
            )

            // 完成选择
            ChatSelectionToolbar(
                state = selectionState,
                allIds = conversation.messageNodes.map { it.id },
                onConfirm = {
                    selectionState.selecting = false
                    if (conversation.messageNodes.any { it.id in selectedItems }) {
                        showExportSheet = true
                    }
                },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .offset(y = -(48).dp),
            )

            // 导出对话框
            ChatExportSheet(
                visible = showExportSheet,
                onDismissRequest = {
                    showExportSheet = false
                    selectedItems.clear()
                },
                conversation = conversation,
                selectedMessages = conversation.messageNodes.filter { it.id in selectedItems }
                    .map { it.currentMessage }
            )

            val captureProgress = LocalScrollCaptureInProgress.current

            // 消息快速跳转
            MessageJumper(
                show = isRecentScroll && !state.isScrollInProgress && settings.displaySetting.showMessageJumper && !captureProgress,
                onLeft = settings.displaySetting.messageJumperOnLeft,
                scope = scope,
                state = state
            )

            // Suggestion
            if (conversation.chatSuggestions.isNotEmpty() && !captureProgress) {
                ChatSuggestionsRow(
                    conversation = conversation,
                    onClickSuggestion = onClickSuggestion,
                    modifier = Modifier.align(Alignment.BottomCenter)
                )
            }
        }
    }
}

// 压缩时也用这一行，processingStatus 显示的是压缩中
@Composable
private fun ChatLoadingIndicator(processingStatus: String?, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ContainedLoadingIndicator(
            modifier = Modifier.size(28.dp)
        )
        AnimatedVisibility(
            visible = processingStatus != null,
        ) {
            Text(
                text = processingStatus ?: "",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
