package me.rerere.rikkahub.di

import android.content.Context
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.AssistantScreenContextManager
import me.rerere.rikkahub.assistant.AssistantScreenShareController
import me.rerere.rikkahub.assistant.AssistantVoiceCoordinator
import me.rerere.rikkahub.assistant.LongScreenshotCapturer
import me.rerere.rikkahub.assistant.asRunner
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.ui.assistant.GeminiAssistantSessionDriver
import me.rerere.rikkahub.ui.assistant.WakeSessionDriver
import me.rerere.rikkahub.ui.assistant.assistantConversation
import me.rerere.rikkahub.ui.assistant.discardAssistantFiles
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.local.LocalTools
import me.rerere.rikkahub.data.ai.tools.selector.ToolRouterLogger
import me.rerere.rikkahub.data.ai.tools.selector.ToolSelectionSessionState
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import me.rerere.rikkahub.service.AssistantOverlayCoordinator
import me.rerere.rikkahub.service.BackgroundShellManager
import me.rerere.rikkahub.service.ChatFloatingTracker
import me.rerere.rikkahub.service.ChatNotificationManager
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.FloatingWakeController
import me.rerere.rikkahub.service.FloatingWakePrefs
import me.rerere.rikkahub.service.shouldAutoListenOnWake
import me.rerere.rikkahub.service.MediaCreationService
import me.rerere.rikkahub.ui.floating.ChatFloatingWindows
import me.rerere.rikkahub.vscreen.VirtualScreenManager
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceTerminalSessionManager
import me.rerere.rikkahub.utils.EmojiData
import me.rerere.rikkahub.utils.EmojiUtils
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.SoundEffectPlayer
import me.rerere.rikkahub.utils.UpdateChecker
import me.rerere.rikkahub.web.WebServerManager
import me.rerere.tts.provider.TTSManager
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module

internal fun StateFlow<Settings>.preferredAssistantImageModel(): String = value.displaySetting.defaultAssistantImageModelId

val appModule = module {
    single<Json> { JsonInstant }

    single {
        AppEventBus()
    }

    single {
        PhoneUseManager(androidContext())
    }

    single {
        VirtualScreenManager(get())
    }

    single {
        val settings = get<SettingsStore>()
        LocalTools(
            get(), get(), get(), settings, get(), get(), get(),
            preferredModelIdProvider = settings.settingsFlow::preferredAssistantImageModel,
        )
    }

    factory { AssistantScreenContextManager(context = get(), phoneUseManager = get(), filesManager = get()) }
    factory { AssistantScreenShareController(context = get(), filesManager = get()) }
    single<GeminiAssistantSessionDriver.Factory> {
        val chat by lazy { get<ChatService>() }
        GeminiAssistantSessionDriver.Factory { scope, id, screen, hideOverlay ->
            WakeSessionDriver(
                scope = scope,
                screen = screen,
                hideOverlay = hideOverlay,
                frameTimeoutMessage = get<Context>().getString(R.string.assistant_wake_frame_timeout),
                screenManager = get(),
                longScreenshotRunner = LongScreenshotCapturer(
                    context = get(),
                    phoneUseManager = get(),
                    filesManager = get(),
                    systemScreenshot = { screen.value.screenshot },
                ).asRunner(),
                shareController = get(),
                strings = get<Context>()::getString,
                conversation = chat.assistantConversation(id, get<Context>().getString(R.string.floating_chat_status_failed)),
                toolApproval = { key, approved -> chat.handleToolApproval(id, key, approved, fromVoiceOverlay = true) },
                ordinaryTask = { chat.getOrdinaryTask(id) },
                cancelOwnTurns = { chat.cancelFromAssistant(id) },
                stopConversation = { get<AppScope>().launch { chat.stopGeneration(id) } },
                releaseConversation = {
                    chat.releaseAssistantOwnership(id)
                    get<ChatFloatingTracker>().syncForeground()
                },
                shouldAutoListenOnWake = {
                    shouldAutoListenOnWake(
                        hasSelectedAsrProvider = get<SettingsStore>().awaitLoaded().getSelectedASRProvider() != null,
                        autoListenPref = FloatingWakePrefs.isAutoListenOnWake(get()),
                        continuousVoicePref = FloatingWakePrefs.isContinuousVoiceEnabled(get()),
                    )
                },
                discardUserAttachments = get<FilesManager>()::discardAssistantFiles,
                createVoice = { supplier ->
                    AssistantVoiceCoordinator(
                        context = get(), scope = scope, conversationId = id, chatService = chat,
                        settingsStore = get(), client = get(), ttsManager = get(), screenContextSupplier = supplier,
                        onSystemAudibleChanged = { audible ->
                            get<AssistantOverlayCoordinator>().onConversationAudibilityChanged(id, audible)
                        },
                    )
                },
            )
        }
    }

    single {
        UpdateChecker(
            client = get(),
            appScope = get(),
        )
    }

    single {
        AppScope()
    }

    single<EmojiData> {
        EmojiUtils.loadEmoji(get())
    }

    single {
        TTSManager(get())
    }

    single {
        SoundEffectPlayer(get())
    }

    single {
        WorkspaceTerminalSessionManager(get(), get(), get(), get())
    }

    // 生成通知与业务解耦：ChatService 只发事件，通知由这里消费；
    // createdAtStart 保证进程启动即订阅，否则后台生成的事件会因无订阅者而丢失
    single(createdAtStart = true) {
        ChatNotificationManager(
            context = get(),
            appScope = get(),
            eventBus = get(),
            settingsStore = get(),
            overlayCoordinator = get(),
            liveUpdateStatus = get(),
        )
    }

    single { AssistantOverlayCoordinator() }
    single { me.rerere.rikkahub.service.LiveUpdateStatus() }

    // ChatService 只在后台才用到，延迟创建
    single {
        ChatFloatingTracker(
            context = get(),
            appScope = get(),
            lazyChatService = lazy { get() },
            settingsStore = get(),
            liveUpdateStatus = get(),
        )
    }

    // 同上，进程启动即开始监听前后台切换
    single(createdAtStart = true) {
        ChatFloatingWindows(
            context = get(),
            appScope = get(),
            tracker = get(),
            phoneUseManager = get(),
            lazyChatService = lazy { get() },
        )
    }

    // MOD r18.6: 音量加 + 音量减组合键唤起小窗（Shizuku 主监听 + 无障碍兜底）
    single(createdAtStart = true) {
        FloatingWakeController(
            context = get(),
            appScope = get(),
            tracker = get(),
            settingsStore = get(),
            lazyChatService = lazy { get() },
        )
    }

    single { ToolSelectionSessionState() }

    single {
        val settingsStore: SettingsStore = get()
        ToolRouterLogger(
            context = get(),
            recordUserText = { settingsStore.settingsFlow.value.toolRouterRecordUserText },
        )
    }

    single {
        ChatToolFactory(
            context = get(),
            memoryRepository = get(),
            conversationRepository = get(),
            localTools = get(),
            mcpManager = get(),
            skillManager = get(),
            workspaceRepository = get(),
            backgroundShellManager = get(),
            toolSelectionState = get(),
            toolRouterLogger = get(),
        )
    }

    single {
        BackgroundShellManager(
            context = get(),
            workspaceRepository = get(),
        )
    }

    single {
        ChatRequestFactory(
            context = get(),
            providerManager = get(),
            usageRecorder = get(),
            chatToolFactory = get(),
            memoryRepository = get(),
            templateTransformer = get(),
            workspaceRepository = get(),
            toolSelectionState = get(),
            toolRouterLogger = get(),
        )
    }

    single {
        ChatService(
            context = get(),
            appScope = get(),
            appEventBus = get(),
            settingsStore = get(),
            conversationRepo = get(),
            requestFactory = get(),
            memoryConsolidationScheduler = get(),
            translationHandler = get(),
            metaGenerator = get(),
            mcpManager = get(),
            filesManager = get(),
            folderRepository = get(),
            backgroundShellManager = get(),
            draftStore = get(),
            ttsManager = get(),
            providerManager = get(),
            toolSelectionState = get(),
        )
    }

    single {
        MediaCreationService(
            context = get(),
            appScope = get(),
            settingsStore = get(),
            repository = get(),
            manager = get(),
            remoteFileStore = get(),
            okHttpClient = get(),
        )
    }

    single {
        WebServerManager(
            context = get(),
            appScope = get(),
            chatService = get(),
            conversationRepo = get(),
            folderRepo = get(),
            settingsStore = get(),
            filesManager = get()
        )
    }
}
