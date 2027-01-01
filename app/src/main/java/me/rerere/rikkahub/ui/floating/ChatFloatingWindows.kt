package me.rerere.rikkahub.ui.floating

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.unit.Dp
import androidx.core.net.toUri
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.petterp.floatingx.compose.compose
import com.petterp.floatingx.core.FloatingX
import com.petterp.floatingx.core.FxControl
import com.petterp.floatingx.core.FxListener
import com.petterp.floatingx.core.animation.FxAnimations
import com.petterp.floatingx.core.gesture.FxDrag
import com.petterp.floatingx.core.gesture.FxGesture
import com.petterp.floatingx.core.layout.FxAdsorb
import com.petterp.floatingx.core.layout.FxGravity
import com.petterp.floatingx.core.storage.FxSpStorage
import com.petterp.floatingx.system.container.FxWindowContainer
import com.petterp.floatingx.system.permission.FxPermission
import com.petterp.floatingx.system.permission.FxPermissionStrategy
import com.petterp.floatingx.system.systemHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.CredentialRedactor
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.conversationIntent
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.GenerationPhase
import me.rerere.rikkahub.data.model.generationPhase
import me.rerere.rikkahub.data.model.pendingToolCalls
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.ai.tools.local.PHONE_USE_TOOL_NAME
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.ChatFloatingTracker
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.InboxState
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import me.rerere.rikkahub.vscreen.VirtualScreenManager
import okhttp3.OkHttpClient
import kotlin.uuid.Uuid

private const val TAG = "ChatFloatingWindows"
private const val BUBBLE_TAG = "chat_floating_bubble"
private const val PANEL_TAG = "chat_floating_panel"
private const val INTERACTION_TAG = "chat_floating_interaction"
private const val PANEL_TOP_OFFSET_DP = 8f

internal inline fun renderFloatingBallInteraction(
    phase: FloatingBallPhase,
    permitted: Boolean,
    dispose: () -> Unit,
    ensureWindow: (visible: Boolean) -> Unit,
) {
    if (phase == FloatingBallPhase.IDLE || !permitted) {
        dispose()
        return
    }
    ensureWindow(phase != FloatingBallPhase.ARMED && phase != FloatingBallPhase.DRAGGING)
}

/**
 * 把 [ChatFloatingTracker] 的结果显示成系统悬浮窗：收起时是贴边的小图标，展开是固定在顶部的面板。
 * 两个窗口共用这里汇总的一份 [FloatingChatUiState]。FloatingX 只能在主线程操作，协程都跑在 AppScope 上。
 */
class ChatFloatingWindows(
    private val context: Application,
    private val appScope: AppScope,
    private val tracker: ChatFloatingTracker,
    private val phoneUseManager: PhoneUseManager,
    private val virtualScreenManager: VirtualScreenManager,
    private val settingsStore: SettingsStore,
    private val httpClient: OkHttpClient,
    lazyChatService: Lazy<ChatService>,
) {
    private val chatService by lazyChatService
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private var bubble: FxControl? = null
    private var panel: FxControl? = null
    private var interaction: FxControl? = null
    private val interruption = FloatingBallInterruptionController(
        context = context,
        scope = appScope,
        settingsStore = settingsStore,
        httpClient = httpClient,
        lazyChatService = lazyChatService,
        overlayGranted = { FxPermission.isGranted(context) },
        currentTarget = ::floatingBallTarget,
        currentMode = { executionMode(tracker.window.value?.conversationId) },
    )

    // 悬浮窗显示期间一直汇总，气泡和面板切换时直接拿到当前状态，不会先空一帧
    private val uiState: StateFlow<FloatingChatUiState?> = tracker.window
        .map { it?.conversationId }
        .distinctUntilChanged()
        .flatMapLatest { id -> if (id == null) flowOf(null) else chatState(id) }
        .stateIn(appScope, SharingStarted.Eagerly, null)

    // 悬浮窗的 Context 不是 Activity，默认的 UriHandler 打开链接时缺少 NEW_TASK 会崩溃
    private val uriHandler = object : UriHandler {
        override fun openUri(uri: String) {
            val intent = Intent(Intent.ACTION_VIEW, uri.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
            } catch (e: ActivityNotFoundException) {
                Log.w(TAG, "openUri: no activity for ${CredentialRedactor.redactUrl(uri)}", e)
            }
        }
    }

    init {
        appScope.launch {
            tracker.window.map { it?.expanded }.distinctUntilChanged().collect(::render)
        }
        appScope.launch {
            interruption.state.map { it.phase }.distinctUntilChanged().collect { renderInteraction(it) }
        }
        appScope.launch {
            phoneUseManager.acting.collect(::yieldScreen)
        }
        appScope.launch {
            combine(
                tracker.window.map { it?.conversationId },
                phoneUseManager.acting,
                virtualScreenManager.sessionActive,
            ) { conversationId, _, _ -> executionMode(conversationId) }
                .distinctUntilChanged()
                .collect(interruption::onModeChanged)
        }
    }

    /**
     * Phone Use 截图或执行手势时让出屏幕：悬浮窗不能出现在截图里，也不能挡住落在它位置上的点击。
     * 不用 hide()，它带动画，每个动作都收起再弹出会一直闪；这里只让窗口透明并且不接收触摸。
     * 透明度要改窗口参数而不是 View：Android 12 起，触摸穿过不透明的悬浮窗落到别的应用上会被系统丢弃，
     * 系统看的是窗口的透明度。
     */
    private fun yieldScreen(yielding: Boolean) {
        // 展开的面板盖住屏幕上半部分还占着输入焦点，模型操作时直接收起
        if (yielding) tracker.collapse()
        listOfNotNull(bubble, panel, interaction).forEach { control ->
            val window = generateSequence(control.contentView?.parent) { it.parent }
                .filterIsInstance<FxWindowContainer>()
                .firstOrNull() ?: return@forEach
            window.windowParams.alpha = if (yielding) 0f else 1f
            window.setWindowTouchable(!yielding)
            // setWindowTouchable 在标志没变时不会提交，透明度单独提交一次
            if (window.isAttachedToWm) windowManager.updateViewLayout(window, window.windowParams)
        }
    }

    private fun chatState(id: Uuid): Flow<FloatingChatUiState> {
        // 只显示这一轮的错误。开始时间要用启动任务时记下的，等这里观察到任务再取会晚于快速失败时报的错
        val error = combine(chatService.errors, chatService.getGenerationStartedAtFlow(id)) { errors, since ->
            since?.let { errors.lastOrNull { it.conversationId == id && it.timestamp >= since } }
        }
        val conversation = combine(chatService.getConversationFlow(id), chatService.getReplyMessageIdFlow(id), ::Pair)
        return combine(
            conversation,
            chatService.getGenerationJobStateFlow(id).map { it != null },
            chatService.getProcessingStatusFlow(id),
            chatService.getInboxFlow(id),
            error,
        ) { (conversation, replyMessageId), generating, processingStatus, queue, error ->
            buildFloatingChatUiState(conversation, replyMessageId, generating, processingStatus, queue, error)
        }.flowOn(Dispatchers.Default)
    }

    private fun render(expanded: Boolean?) {
        // 后台弹不出权限申请页，没有权限就不显示
        val permitted = FxPermission.isGranted(context)
        if (!permitted) interruption.onOverlayPermissionLost()
        if (expanded == null || !permitted) {
            bubble?.cancel()
            panel?.cancel()
            bubble = null
            panel = null
            disposeInteraction()
            return
        }
        val bubble = bubble ?: installBubble().also { bubble = it }
        if (expanded) {
            bubble.hide()
            (panel ?: installPanel().also { panel = it }).show()
        } else {
            panel?.hide()
            bubble.show()
        }
    }

    private fun renderInteraction(phase: FloatingBallPhase) {
        val permitted = FxPermission.isGranted(context)
        if (!permitted) interruption.onOverlayPermissionLost()
        renderFloatingBallInteraction(phase, permitted, ::disposeInteraction) { visible ->
            val control = interaction ?: installInteraction().also { interaction = it }
            positionInteraction()
            if (visible) control.show() else control.hide()
        }
    }

    private fun disposeInteraction() {
        interaction?.cancel()
        interaction = null
    }

    private fun positionInteraction() {
        val bubblePosition = bubble?.position ?: return
        val control = interaction ?: return
        val screenWidth = context.resources.displayMetrics.widthPixels.toFloat()
        val rightSide = bubblePosition.x >= screenWidth / 2f
        val offset = if (rightSide) -dp(300f) else dp(64f)
        control.moveTo(bubblePosition.x + offset, bubblePosition.y, false)
    }

    private fun installBubble(): FxControl {
        val control = FloatingX.install(BUBBLE_TAG) {
            compose {
                WindowContent { state ->
                    ChatFloatingBubble(
                        state = state,
                        onClick = tracker::expand,
                        onPointerDown = interruption::onPointerDown,
                        onPointerMove = interruption::onPointerMove,
                        onPointerUp = interruption::onPointerUp,
                        onPointerCancel = interruption::onPointerCancel,
                        onDragStart = interruption::onDragStart,
                        onLongPress = interruption::onLongPress,
                    )
                }
            }
            anchor(FxGravity.CENTER_END, dy = -dp(96f))
            margin(left = dp(8f), right = dp(8f))
            adsorb(FxAdsorb.horizontal())
            // Tap is dispatched by the pointer arbiter after it has ruled out drag and long-press.
            // FloatingX still owns window dragging and supplies a backup long-press callback.
            gesture(FxGesture(click = false, longPress = true, drag = FxDrag.IMMEDIATE, longPressTimeout = 400L))
            persist(FxSpStorage(context))
            animation(FxAnimations.scale())
            systemHost(context) { permission(FxPermissionStrategy.skip()) }
        }
        control.addListener(object : FxListener {
            override fun onLongClick(control: FxControl, view: android.view.View) {
                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                interruption.onLongPress()
            }

            override fun onDragStart(control: FxControl) {
                interruption.onDragStart()
            }

            override fun onDrag(control: FxControl, dx: Float, dy: Float) {
                positionInteraction()
            }

            override fun onDragEnd(control: FxControl, dx: Float, dy: Float) {
                positionInteraction()
            }

            override fun onPositionChanged(control: FxControl, anchor: com.petterp.floatingx.core.layout.FxAnchor) {
                positionInteraction()
            }
        })
        return control
    }

    private fun installInteraction(): FxControl = FloatingX.install(INTERACTION_TAG) {
        compose {
            WindowContent { _ ->
                val interactionState by interruption.state.collectAsStateWithLifecycle(
                    minActiveState = Lifecycle.State.RESUMED,
                )
                ChatFloatingInteraction(
                    interaction = interactionState,
                    onCancelConfirmation = interruption::cancelConfirmation,
                    onRerecord = interruption::rerecord,
                )
            }
        }
        anchor(FxGravity.CENTER_END, dy = -dp(96f))
        margin(left = dp(8f), right = dp(72f))
        gesture(FxGesture(click = false, longPress = false, drag = FxDrag.DISABLED))
        animation(FxAnimations.fade())
        systemHost(context) {
            permission(FxPermissionStrategy.skip())
            layoutParams {
                it.width = dp(280f).toInt()
                it.flags = it.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            }
        }
    }

    private fun installPanel(): FxControl = FloatingX.install(PANEL_TAG) {
        compose {
            WindowContent { state ->
                val conversationId = state.conversationId
                val window by tracker.window.collectAsStateWithLifecycle(
                    minActiveState = Lifecycle.State.RESUMED
                )
                ChatFloatingPanel(
                    state = state,
                    maxHeight = rememberPanelMaxHeight(),
                    autoFocusRequestId = window?.focusRequestId ?: 0L,
                    onCollapse = tracker::collapse,
                    onDismiss = tracker::dismiss,
                    onOpenConversation = { openConversation(conversationId) },
                    onToolApproval = { toolCallId, approved ->
                        chatService.handleToolApproval(conversationId, toolCallId, approved)
                    },
                    onStop = { appScope.launch { chatService.stopGeneration(conversationId) } },
                    onSend = { text -> chatService.enqueueFloatingMessage(conversationId, listOf(UIMessagePart.Text(text))) },
                    onResumeQueue = { chatService.resumeInbox(conversationId) },
                )
            }
        }
        anchor(FxGravity.TOP_CENTER, dy = dp(PANEL_TOP_OFFSET_DP))
        gesture(FxGesture(click = false, longPress = false, drag = FxDrag.DISABLED))
        animation(FxAnimations.fade())
        systemHost(context) {
            permission(FxPermissionStrategy.skip())
            layoutParams {
                // 面板里有输入框，窗口要能获得焦点才能弹键盘；收起时窗口是 GONE，不会抢走其他应用的焦点
                it.flags = it.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv() and
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM.inv()
                // wrap_content 的窗口会先按对话框宽度（约 320dp）测量，面板会被压窄
                it.width = WindowManager.LayoutParams.MATCH_PARENT
                // 键盘弹出时由系统调整可用区域；是否真正弹出输入法由打开来源决定
                it.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
            }
            onBackPressed {
                tracker.collapse()
                true
            }
        }
    }

    private fun floatingBallTarget(): FloatingBallTarget? {
        val conversationId = tracker.window.value?.conversationId ?: return null
        val job = chatService.activeFloatingJob(conversationId) ?: return null
        return executionMode(conversationId).takeIf { it != FloatingBallExecutionMode.NONE }
            ?.let { FloatingBallTarget(conversationId, it, job) }
    }

    private fun executionMode(conversationId: Uuid?): FloatingBallExecutionMode {
        if (conversationId == null) return FloatingBallExecutionMode.NONE
        val conversation = chatService.getConversationFlow(conversationId).value
        val tools = conversation.currentMessages.asReversed().asSequence().flatMap { it.parts.asReversed() }
            .filterIsInstance<UIMessagePart.Tool>()
        val activeTool = tools.firstOrNull { it.startedAt != null && it.finishedAt == null }
        return when {
            activeTool?.toolName == PHONE_USE_TOOL_NAME -> FloatingBallExecutionMode.MAIN_SCREEN
            activeTool?.toolName == "virtual_screen" -> FloatingBallExecutionMode.VIRTUAL_SCREEN
            phoneUseManager.acting.value -> FloatingBallExecutionMode.MAIN_SCREEN
            virtualScreenManager.sessionActive.value -> FloatingBallExecutionMode.VIRTUAL_SCREEN
            else -> FloatingBallExecutionMode.NONE
        }
    }

    // 窗口隐藏时生命周期退回 STARTED，只在显示时订阅，流式输出不会让隐藏的窗口跟着重组
    @Composable
    private fun WindowContent(content: @Composable (FloatingChatUiState) -> Unit) {
        val state by uiState.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
        // 悬浮窗只在应用退到后台时显示，这时 Activity 上的常亮标志已经失效，Phone Use 操作别的应用时屏幕会按时熄灭。
        // 生成期间改由显示着的悬浮窗保持亮屏。隐藏的窗口是 GONE，它的标志不起作用；手动按电源键锁屏不受影响
        val view = LocalView.current
        val generating = state?.generating == true
        DisposableEffect(view, generating) {
            view.keepScreenOn = generating
            onDispose { view.keepScreenOn = false }
        }
        RikkahubTheme {
            CompositionLocalProvider(LocalUriHandler provides uriHandler) {
                state?.let { content(it) }
            }
        }
    }

    // 面板窗口是 wrap_content 且不受屏幕限制（FloatingX 用了 NO_LIMITS），内容多了会伸出屏幕底部，按可用高度封顶
    @Composable
    private fun rememberPanelMaxHeight(): Dp {
        val configuration = LocalConfiguration.current
        val density = LocalDensity.current
        return remember(configuration, density) {
            with(density) { (safeScreenHeight() - dp(PANEL_TOP_OFFSET_DP)).toDp() }
        }
    }

    // 和 FloatingX 摆放窗口用的安全区一致：R 及以上去掉屏幕级的系统栏和刘海，R 以下没有公开入口，用不含导航栏的高度
    private fun safeScreenHeight(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return context.resources.displayMetrics.heightPixels
        val metrics = context.getSystemService(WindowManager::class.java).currentWindowMetrics
        val insets = WindowInsetsCompat.toWindowInsetsCompat(metrics.windowInsets)
            .getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        return metrics.bounds.height() - insets.top - insets.bottom
    }

    private fun openConversation(conversationId: Uuid) {
        // 有悬浮窗权限的应用允许从后台启动 Activity
        context.startActivity(
            conversationIntent(context, conversationId.toString()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    private fun dp(value: Float): Float = value * context.resources.displayMetrics.density
}

/** [replyMessageId] 是本轮正在写的助手消息，这一轮还没有输出时为空 */
internal fun buildFloatingChatUiState(
    conversation: Conversation,
    replyMessageId: Uuid?,
    generating: Boolean,
    processingStatus: String?,
    queue: InboxState,
    error: ChatError?,
): FloatingChatUiState {
    // 不看末尾也不看节点选中的分支：重新生成较早的消息时，后面的节点还在，用户也可能切回了旧回复
    val reply = replyMessageId?.let { id ->
        conversation.messageNodes.firstNotNullOfOrNull { node -> node.messages.firstOrNull { it.id == id } }
    }
    val text = reply?.parts?.filterIsInstance<UIMessagePart.Text>()?.lastOrNull()?.text?.trim().orEmpty()
    val reasoning = reply?.parts?.filterIsInstance<UIMessagePart.Reasoning>()?.lastOrNull()?.reasoning?.trim().orEmpty()
    return FloatingChatUiState(
        conversationId = conversation.id,
        title = conversation.title,
        generating = generating,
        processingStatus = processingStatus,
        phase = reply?.generationPhase() ?: GenerationPhase.Waiting,
        hasReply = reply != null,
        // 还没写正文时显示思考内容。按 Markdown 渲染，不能截断，切在代码块中间后面会整段错乱
        preview = text.ifEmpty { reasoning },
        previewIsReasoning = text.isEmpty(),
        // 和 ChatService 判断是否在等审批用同一个条件，否则快速回复会被审批挡住却看不到原因
        pendingTools = conversation.pendingToolCalls,
        queuedCount = queue.items.size,
        queuePaused = queue.paused,
        error = error,
    )
}
