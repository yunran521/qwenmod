package me.rerere.rikkahub.service

import android.app.Application
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.CHAT_COMPLETED_SILENT_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.model.GenerationPhase
import me.rerere.rikkahub.data.model.generationPhase
import me.rerere.rikkahub.utils.cancelNotification
import me.rerere.rikkahub.utils.sendNotification
import me.rerere.rikkahub.utils.shouldUseLiveUpdateSubText
import kotlin.uuid.Uuid

internal fun AssistantOverlayCoordinator.isHostedInAssistantOverlay(conversationId: Uuid): Boolean =
    state.value.activeSession?.conversationId == conversationId

// Live Update 通知节流间隔：流式输出每个chunk都会触发一次更新，
// notify() 是 binder IPC 且系统本身会对高频更新限流，必须在应用侧节流
private const val LIVE_UPDATE_NOTIFICATION_THROTTLE_MS = 1000L

// 生成结束后，“完成”状态在 Live Update / 流体云上多保留 5 秒再收起
internal const val LIVE_UPDATE_COMPLETED_HOLD_MS = 5000L
internal const val LIVE_UPDATE_EXTRA_COMPLETED = "me.rerere.rikkahub.live_update_completed"
internal const val LIVE_UPDATE_EXTRA_CONVERSATION_ID = "me.rerere.rikkahub.live_update_conversation_id"
private const val COMPLETED_NOTIFICATION_ID = 1

// Both notification IDs are shared. Only the conversation that last posted successfully owns each ID.
internal class ChatNotificationOwners(private val cancel: (Int) -> Unit) {
    private val liveUpdateLastSentAt = mutableMapOf<Uuid, Long>()
    private var liveUpdateOwner: Uuid? = null
    private var lastCompletedNotificationConversationId: Uuid? = null
    private var lastCompletedNotificationSilent = false

    fun postLiveUpdate(conversationId: Uuid, now: Long, post: () -> Boolean) {
        val lastSentAt = liveUpdateLastSentAt[conversationId]
        if (lastSentAt != null && now - lastSentAt < LIVE_UPDATE_NOTIFICATION_THROTTLE_MS) return
        liveUpdateLastSentAt[conversationId] = now
        if (post()) liveUpdateOwner = conversationId
    }

    /**
     * 不节流地发布最终（完成）状态，确保结束瞬间一定覆盖最后一条流式进度。
     */
    fun postLiveUpdateFinal(conversationId: Uuid, post: () -> Boolean): Boolean {
        liveUpdateLastSentAt.remove(conversationId)
        val posted = post()
        if (posted) liveUpdateOwner = conversationId
        return posted
    }

    fun postCompleted(conversationId: Uuid, silent: Boolean = false, post: () -> Boolean) {
        if (post()) {
            lastCompletedNotificationConversationId = conversationId
            lastCompletedNotificationSilent = silent
        }
    }

    /** Check the observed route and post under one lock so a concurrent rebind cannot change the decision. */
    fun postCompletedGuarded(
        event: AppEvent.ChatGenerationEnded,
        coordinator: AssistantOverlayCoordinator,
        observedRevision: Long,
        screenVisible: Boolean,
        post: (NotificationSilence) -> Boolean,
    ) {
        val kind = when (event.finishReason) {
            AgentFinishReason.Completed -> NotificationKind.COMPLETION
            is AgentFinishReason.AwaitingApproval -> NotificationKind.APPROVAL
            else -> NotificationKind.ERROR
        }
        coordinator.withNotificationPresenceLock {
            val snapshot = coordinator.currentPresenceFor(event.conversationId, observedRevision)
                ?: NotificationPresenceSnapshot.Empty
            // A locked or sleeping display cannot prove a visual route. TTS is independent.
            val presence = if (screenVisible) snapshot else snapshot.copy(visible = false)
            val silence = NotificationSilencePolicy(
                kind = kind,
                presence = presence.toPolicyPresence(),
                systemAudible = presence.systemAudible,
                sameConversation = presence.conversationId == event.conversationId,
            )
            postCompleted(event.conversationId, silent = silence == NotificationSilence.SILENT) { post(silence) }
        }
    }

    fun cancelLiveUpdateNotification(conversationId: Uuid) {
        liveUpdateLastSentAt.remove(conversationId)
        if (liveUpdateOwner != conversationId) return
        liveUpdateOwner = null
        // 前台服务持有通知时系统会保留它；启动失败时则清理普通 ongoing 通知。
        cancel(ChatGenerationForegroundService.NOTIFICATION_ID)
    }

    /**
     * 仅解除归属与节流记录，不取消通知（通知已被新一轮生成的前台服务覆盖时使用）。
     */
    fun forgetLiveUpdate(conversationId: Uuid) {
        liveUpdateLastSentAt.remove(conversationId)
        if (liveUpdateOwner == conversationId) liveUpdateOwner = null
    }

    suspend fun observeBindings(coordinator: AssistantOverlayCoordinator) {
        coordinator.state.map { it.activeSession?.conversationId }.distinctUntilChanged().collect { boundId ->
            if (boundId == null) return@collect
            // 悬浮球/悬浮小窗开始对话时，Live Update 仍要跟随生成进度展示在流体云/胶囊上；
            // 打开对应会话时仅清掉普通完成通知，静默完成通知保留在通知中心。
            if (lastCompletedNotificationConversationId == boundId && !lastCompletedNotificationSilent) {
                lastCompletedNotificationConversationId = null
                lastCompletedNotificationSilent = false
                cancel(COMPLETED_NOTIFICATION_ID)
            }
        }
    }
}

/** All operations, including timer expiry, run on the manager's serial delivery dispatcher. */
internal class ChatCompletionDelivery(
    private val scope: CoroutineScope,
    private val isForeground: () -> Boolean,
    private val notificationsEnabled: () -> Boolean,
    private val forgetLiveUpdate: (Uuid) -> Unit,
    private val post: (AppEvent.ChatGenerationEnded, Long) -> Unit,
) {
    private class Pending(val event: AppEvent.ChatGenerationEnded, val revision: Long, val timer: Job)

    private var pending: Pending? = null

    fun isHolding(conversationId: Uuid) = pending?.event?.conversationId == conversationId

    fun interrupt(nextConversationId: Uuid) {
        val held = pending ?: return
        pending = null
        held.timer.cancel()
        // The next foreground service may already own the shared Live Update ID.
        val event = held.event
        forgetLiveUpdate(event.conversationId)
        // A retry supersedes its own alert. A different chat must not swallow an approval or error.
        if (event.conversationId != nextConversationId && event.finishReason != AgentFinishReason.Completed) {
            postIfAllowed(event, held.revision)
        }
    }

    fun hold(event: AppEvent.ChatGenerationEnded, observedRevision: Long, onExpiry: () -> Unit) {
        val timer = scope.launch {
            delay(LIVE_UPDATE_COMPLETED_HOLD_MS)
            if (pending?.timer !== coroutineContext.job) return@launch
            pending = null
            onExpiry()
            postIfAllowed(event, observedRevision)
        }
        pending = Pending(event, observedRevision, timer)
    }

    fun postIfAllowed(event: AppEvent.ChatGenerationEnded, observedRevision: Long) {
        if (event.contentPreview == null || isForeground() || !notificationsEnabled()) return
        post(event, observedRevision)
    }
}

/**
 * 订阅 [AppEventBus] 上的聊天生成事件，负责后台生成相关的系统通知
 * （Live Update 进度通知和生成完成通知）。
 */
class ChatNotificationManager(
    private val context: Application,
    private val appScope: AppScope,
    eventBus: AppEventBus,
    private val settingsStore: SettingsStore,
    private val overlayCoordinator: AssistantOverlayCoordinator,
    private val liveUpdateStatus: LiveUpdateStatus,
) {
    private val isForeground = MutableStateFlow(false)
    private val notifications = ChatNotificationOwners(context::cancelNotification)

    // Serialize每个非挂起的发布/归属变更，以及完成态 5 秒保留的到期清理。
    private val delivery = Dispatchers.Default.limitedParallelism(1)
    private val completion = ChatCompletionDelivery(
        scope = appScope + delivery,
        isForeground = { isForeground.value },
        notificationsEnabled = { settingsStore.settingsFlow.value.displaySetting.enableNotificationOnMessageGeneration },
        forgetLiveUpdate = ::forgetLiveUpdate,
        post = ::postCompletedNotification,
    )

    // 只有产生过 ChatGenerationUpdate 的会话在这里；和前台服务快照一起判断是否还有别的生成
    private val activeConversations = mutableSetOf<Uuid>()

    init {
        // ProcessLifecycleOwner 要求在主线程注册观察者
        appScope.launch {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_START -> isForeground.value = true
                        Lifecycle.Event.ON_STOP -> isForeground.value = false
                        else -> {}
                    }
                }
            )
        }
        // Serialize each non-suspending post/owner update with cancellation on bind.
        appScope.launch(delivery) { notifications.observeBindings(overlayCoordinator) }
        appScope.launch(delivery) {
            eventBus.events.collect { event ->
                when (event) {
                    is AppEvent.ChatGenerationStarted -> handleGenerationStarted(event)
                    is AppEvent.ChatGenerationUpdate -> handleGenerationUpdate(event)
                    is AppEvent.ChatGenerationEnded -> handleGenerationEnded(event)
                    else -> {}
                }
            }
        }
    }

    private fun cancelLiveUpdate(conversationId: Uuid) {
        notifications.cancelLiveUpdateNotification(conversationId)
        liveUpdateStatus.clear(conversationId)
    }

    private fun forgetLiveUpdate(conversationId: Uuid) {
        notifications.forgetLiveUpdate(conversationId)
        liveUpdateStatus.clear(conversationId)
    }

    private fun hasOtherActiveGenerations(excluding: Uuid): Boolean {
        if (activeConversations.any { it != excluding }) return true
        return ChatGenerationForegroundService.activeConversationIds.any { it != excluding.toString() }
    }

    private fun handleGenerationStarted(event: AppEvent.ChatGenerationStarted) {
        activeConversations += event.conversationId
        completion.interrupt(event.conversationId)
        liveUpdateStatus.clear(event.conversationId)
        val displaySetting = settingsStore.settingsFlow.value.displaySetting
        if (!displaySetting.enableNotificationOnMessageGeneration) return
        if (!displaySetting.enableLiveUpdateNotification) return
        // 立刻发布初始 Live Update，不再等待第一段流式文本；发布成功后悬浮球才会隐藏
        notifications.postLiveUpdateFinal(event.conversationId) {
            val posted = sendLiveUpdateStartedNotification(event.conversationId)
            if (posted) liveUpdateStatus.markActive(event.conversationId)
            posted
        }
    }

    private fun handleGenerationUpdate(event: AppEvent.ChatGenerationUpdate) {
        activeConversations += event.conversationId
        // 新一轮流式更新到来，上一轮“完成”状态的保留计时不再有效
        completion.interrupt(event.conversationId)
        // Live Update 与悬浮球/悬浮小窗并存：即使通过悬浮窗对话或在应用前台，
        // 也让流体云 / 原子岛 / Now Bar / Live Updates 跟随生成进度更新。
        val displaySetting = settingsStore.settingsFlow.value.displaySetting
        if (!displaySetting.enableNotificationOnMessageGeneration) return
        if (!displaySetting.enableLiveUpdateNotification) return

        notifications.postLiveUpdate(event.conversationId, SystemClock.elapsedRealtime()) {
            val posted = sendLiveUpdateNotification(event.conversationId, event.lastMessage, event.senderName)
            if (posted) {
                liveUpdateStatus.markActive(event.conversationId)
            } else {
                liveUpdateStatus.clear(event.conversationId)
            }
            posted
        }
    }

    private fun handleGenerationEnded(event: AppEvent.ChatGenerationEnded) {
        // 取消生成时 finally 与 catch 可能连续发出两条结束事件，保留已经发布的完成态
        if (completion.isHolding(event.conversationId)) return
        // Capture before the Live Update hold. A hide or switch during the delay invalidates silence
        // even if the same conversation is visible again when the notification is delivered.
        val observedRevision = overlayCoordinator.notificationPresence.value.revision
        activeConversations.remove(event.conversationId)
        val otherRunning = hasOtherActiveGenerations(event.conversationId)

        val displaySetting = settingsStore.settingsFlow.value.displaySetting
        val liveUpdateEnabled =
            displaySetting.enableNotificationOnMessageGeneration &&
                displaySetting.enableLiveUpdateNotification
        if (!liveUpdateEnabled) {
            completion.interrupt(event.conversationId)
            cancelLiveUpdate(event.conversationId)
            completion.postIfAllowed(event, observedRevision)
            return
        }

        val contentPreview = event.contentPreview
        if (contentPreview == null) {
            // 生成前失败/取消的兜底事件：立即收掉本会话的通知
            cancelLiveUpdate(event.conversationId)
            return
        }

        if (otherRunning) {
            // 还有其他生成正在进行：不能把它的 Live Update 覆盖成本会话的“完成”状态
            completion.interrupt(event.conversationId)
            cancelLiveUpdate(event.conversationId)
            completion.postIfAllowed(event, observedRevision)
            return
        }

        completion.interrupt(event.conversationId)
        val posted = notifications.postLiveUpdateFinal(event.conversationId) {
            val ok = sendLiveUpdateCompletedNotification(event.conversationId, event.senderName, contentPreview)
            if (ok) {
                liveUpdateStatus.markActive(event.conversationId)
            } else {
                liveUpdateStatus.clear(event.conversationId)
            }
            ok
        }
        if (!posted) {
            cancelLiveUpdate(event.conversationId)
            completion.postIfAllowed(event, observedRevision)
            return
        }

        completion.hold(event, observedRevision) {
            when {
                hasOtherActiveGenerations(event.conversationId) ->
                    forgetLiveUpdate(event.conversationId)
                isCompletedLiveUpdateShowing(event.conversationId) ->
                    cancelLiveUpdate(event.conversationId)
                else ->
                    // 通知 ID 已被新一轮生成的前台服务覆盖，不能误取消
                    forgetLiveUpdate(event.conversationId)
            }
        }
    }

    private fun postCompletedNotification(event: AppEvent.ChatGenerationEnded, observedRevision: Long) {
        val contentPreview = event.contentPreview ?: return
        val screenVisible = runCatching {
            context.getSystemService(PowerManager::class.java)?.isInteractive == true &&
                context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false
        }.getOrDefault(false)
        notifications.postCompletedGuarded(
            event,
            overlayCoordinator,
            observedRevision,
            screenVisible,
        ) { silence ->
            sendGenerationDoneNotification(event.conversationId, event.senderName, contentPreview, silence)
        }
    }

    private fun isCompletedLiveUpdateShowing(conversationId: Uuid): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return true
        val active = runCatching { manager.activeNotifications }.getOrNull() ?: return true
        return active.any { sbn ->
            sbn.id == ChatGenerationForegroundService.NOTIFICATION_ID &&
                sbn.notification.extras?.getBoolean(LIVE_UPDATE_EXTRA_COMPLETED, false) == true &&
                sbn.notification.extras?.getString(LIVE_UPDATE_EXTRA_CONVERSATION_ID) ==
                conversationId.toString()
        }
    }

    private fun sendGenerationDoneNotification(
        conversationId: Uuid,
        senderName: String,
        contentPreview: String,
        silence: NotificationSilence,
    ): Boolean {
        val silent = silence == NotificationSilence.SILENT
        return context.sendNotification(
            channelId = if (silent) CHAT_COMPLETED_SILENT_NOTIFICATION_CHANNEL_ID else CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
            notificationId = COMPLETED_NOTIFICATION_ID
        ) {
            title = senderName
            content = contentPreview
            autoCancel = true
            useDefaults = !silent
            category = NotificationCompat.CATEGORY_MESSAGE
            contentIntent = getPendingIntent(context, conversationId, preferFloatingPanel = false)
        }
    }

    private fun sendLiveUpdateStartedNotification(conversationId: Uuid): Boolean {
        val statusText = context.getString(R.string.notification_live_update_title)
        val useSubText = shouldUseLiveUpdateSubText()
        return context.sendNotification(
            channelId = CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
            notificationId = ChatGenerationForegroundService.NOTIFICATION_ID,
        ) {
            title = context.getString(R.string.app_name)
            content = statusText
            subText = if (useSubText) context.getString(R.string.notification_live_update_thinking) else null
            ongoing = true
            onlyAlertOnce = true
            category = NotificationCompat.CATEGORY_PROGRESS
            useProgressStyle = true
            contentIntent = getPendingIntent(context, conversationId, preferFloatingPanel = true)
            requestPromotedOngoing = true
            shortCriticalText = context.getString(R.string.notification_live_update_chip_thinking)
        }
    }

    private fun sendLiveUpdateCompletedNotification(
        conversationId: Uuid,
        senderName: String,
        contentPreview: String,
    ): Boolean {
        val doneStatus = context.getString(R.string.floating_chat_status_done)
        val preview = contentPreview.trim().ifBlank { doneStatus }
        val useSubText = shouldUseLiveUpdateSubText()
        val liveUpdateExtras = Bundle().apply {
            putBoolean(LIVE_UPDATE_EXTRA_COMPLETED, true)
            putString(LIVE_UPDATE_EXTRA_CONVERSATION_ID, conversationId.toString())
        }

        return context.sendNotification(
            channelId = CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
            notificationId = ChatGenerationForegroundService.NOTIFICATION_ID,
        ) {
            title = senderName
            content = preview
            subText = if (useSubText) doneStatus else null
            ongoing = true
            onlyAlertOnce = true
            category = NotificationCompat.CATEGORY_STATUS
            // 完成态不再转圈：改为静态文案，但仍保持 promoted ongoing 以留在流体云/灵动岛
            useBigTextStyle = true
            useProgressStyle = false
            contentIntent = getPendingIntent(context, conversationId, preferFloatingPanel = true)
            requestPromotedOngoing = true
            shortCriticalText = doneStatus
            extras = liveUpdateExtras
            timeoutAfter = LIVE_UPDATE_COMPLETED_HOLD_MS
        }
    }

    private fun sendLiveUpdateNotification(
        conversationId: Uuid,
        lastMessage: UIMessage,
        senderName: String
    ): Boolean {
        // 确定当前状态
        val (chipText, statusText, contentText) = determineNotificationContent(lastMessage)
        val useSubText = shouldUseLiveUpdateSubText()

        return context.sendNotification(
            channelId = CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
            // 更新前台服务正在使用的同一条通知，避免重复显示生成进度。
            notificationId = ChatGenerationForegroundService.NOTIFICATION_ID
        ) {
            title = senderName
            // ColorOS 16 会用非空 subText 覆盖详情行，OPPO 上省略 subText，空白内容才回退到状态文字。
            content = if (!useSubText && contentText.isBlank()) statusText else contentText
            subText = if (useSubText) statusText else null
            ongoing = true
            onlyAlertOnce = true
            category = NotificationCompat.CATEGORY_PROGRESS
            useProgressStyle = true
            contentIntent = getPendingIntent(context, conversationId, preferFloatingPanel = true)
            requestPromotedOngoing = true
            shortCriticalText = chipText
        }
    }

    private fun determineNotificationContent(message: UIMessage): Triple<String, String, String> =
        when (val phase = message.generationPhase()) {
            is GenerationPhase.RunningTool -> Triple(
                context.getString(R.string.notification_live_update_chip_tool),
                context.getString(R.string.notification_live_update_tool, phase.toolName),
                phase.input.take(100)
            )

            is GenerationPhase.Thinking -> Triple(
                context.getString(R.string.notification_live_update_chip_thinking),
                context.getString(R.string.notification_live_update_thinking),
                phase.reasoning.takeLast(200)
            )

            is GenerationPhase.Writing -> Triple(
                context.getString(R.string.notification_live_update_chip_writing),
                context.getString(R.string.notification_live_update_writing),
                phase.text.takeLast(200)
            )

            GenerationPhase.Waiting -> Triple(
                context.getString(R.string.notification_live_update_chip_writing),
                context.getString(R.string.notification_live_update_title),
                ""
            )
        }

    private fun getPendingIntent(
        context: Context,
        conversationId: Uuid,
        preferFloatingPanel: Boolean,
    ): PendingIntent {
        val floatingEnabled = settingsStore.settingsFlow.value.displaySetting.enableFloatingChatWindow
        return conversationPendingIntent(
            context = context,
            conversationId = conversationId.toString(),
            requestCode = conversationId.hashCode(),
            preferFloatingPanel = preferFloatingPanel,
            floatingPanelEnabled = floatingEnabled,
        )
    }
}
