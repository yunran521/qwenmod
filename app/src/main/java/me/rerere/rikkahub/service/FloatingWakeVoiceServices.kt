package me.rerere.rikkahub.service

import android.app.ActivityOptions
import android.app.KeyguardManager
import android.app.assist.AssistContent
import android.app.assist.AssistStructure
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Region
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.util.Log
import android.view.View
import android.view.Window
import android.view.WindowManager.LayoutParams
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.IntRect
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.conversationIntent
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import me.rerere.rikkahub.ui.assistant.AssistantAttachmentActivity
import me.rerere.rikkahub.ui.assistant.AssistantAttachmentBridge
import me.rerere.rikkahub.ui.assistant.AssistantScreenSnapshot
import me.rerere.rikkahub.ui.assistant.GeminiAssistantOverlay
import me.rerere.rikkahub.ui.assistant.GeminiAssistantSessionDriver
import me.rerere.rikkahub.ui.assistant.GeminiAssistantUiState
import me.rerere.rikkahub.ui.assistant.WakeDisplayCommand
import me.rerere.rikkahub.ui.assistant.WakeScreenEdgeAurora
import me.rerere.rikkahub.ui.assistant.WakeScreenZoomEffect
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import org.koin.java.KoinJavaComponent
import java.lang.ref.WeakReference
import kotlin.uuid.Uuid

private const val RESUME_STASH = "resume_attachment_stash"
private const val STASH_REQUEST = "attachment_request"

internal fun shouldDismissWakeOnSystemClose(minimized: Boolean, pickingAttachment: Boolean): Boolean =
    !minimized && !pickingAttachment

/** 窗口最小化、隐形或正在展开成聊天页时系统仍会把焦点给它，返回键和键盘要留给下面的应用 */
internal fun wakeWindowTakesKeys(minimized: Boolean, passThrough: Boolean): Boolean = !minimized && !passThrough

internal fun shouldReuseOpenWakeSession(
    hasActiveScope: Boolean,
    hasActiveDriver: Boolean,
    openingFullChat: Boolean,
    pickingAttachment: Boolean,
    resumeStash: Boolean,
    fromKeyguard: Boolean,
    deviceLocked: Boolean,
): Boolean = hasActiveScope && hasActiveDriver && !openingFullChat && !pickingAttachment &&
    !resumeStash && !fromKeyguard && !deviceLocked

// A hidden capture keeps its live session, but must not start the microphone.
internal fun shouldWakeVoiceOnReuse(captureHidden: Boolean, pickingAttachment: Boolean): Boolean =
    !captureHidden && !pickingAttachment

internal fun shouldAwaitWakeScreenshot(
    resume: Boolean,
    fromKeyguard: Boolean,
    showFlags: Int,
    disabledContext: Int,
    userDisabledContext: Int,
    alreadyDelivered: Boolean,
): Boolean = !resume && !fromKeyguard && !alreadyDelivered &&
    (showFlags and VoiceInteractionSession.SHOW_WITH_SCREENSHOT) != 0 &&
    ((disabledContext or userDisabledContext) and VoiceInteractionSession.SHOW_WITH_SCREENSHOT) == 0

internal fun isLightLuminanceSample(argbPixels: IntArray): Boolean {
    if (argbPixels.isEmpty()) return false
    val luminance = argbPixels.sumOf { pixel ->
        0.2126 * (pixel shr 16 and 255) + 0.7152 * (pixel shr 8 and 255) + 0.0722 * (pixel and 255)
    }
    return luminance / argbPixels.size / 255.0 > 0.55
}

internal fun sampleBarLuminance(width: Int, height: Int, pixelAt: (Int, Int) -> Int): Pair<Boolean, Boolean> {
    // Sample the centers of the first and last rows of a virtual 8 x 8 grid.
    fun lightAt(y: Int) = isLightLuminanceSample(IntArray(8) { i -> pixelAt((2 * i + 1) * width / 16, y) })
    return lightAt(height / 16) to lightAt(15 * height / 16)
}

private fun Bitmap.lightBarSamples(): Pair<Boolean, Boolean>? = runCatching {
    if (isRecycled) return null
    val sample = if (config == Bitmap.Config.HARDWARE) copy(Bitmap.Config.ARGB_8888, false) ?: return null else this
    try {
        sampleBarLuminance(sample.width, sample.height, sample::getPixel)
    } finally {
        if (sample !== this) sample.recycle()
    }
}.getOrNull()

class FloatingWakeVoiceInteractionService : VoiceInteractionService() {
    companion object {
        private var current: WeakReference<FloatingWakeVoiceInteractionService>? = null
        internal var nativeInvocationEnabled = false
            private set

        fun syncInvocationEffect() {
            current?.get()?.applyInvocationEffect()
        }

        internal fun resumeAttachments(id: String) {
            val service = current?.get() ?: return // A replacement service retries this in onReady.
            if (!FloatingWakePrefs.isSystemAssistantEnabled(service)) {
                AssistantAttachmentBridge.discard()
                return
            }
            runCatching {
                service.showSession(Bundle().apply {
                    putBoolean(RESUME_STASH, true)
                    putString(STASH_REQUEST, id)
                }, 0)
            }.onFailure { Log.w("FloatingWakeVoice", "Could not resume attachment picker", it) }
        }
    }

    override fun onReady() {
        super.onReady()
        current = WeakReference(this)
        syncInvocationEffect()
        AssistantAttachmentBridge.readyId?.let { resumeAttachments(it) }
    }

    private fun applyInvocationEffect() {
        val enabled = FloatingWakePrefs.isSystemAssistantEnabled(this)
        nativeInvocationEnabled = runCatching {
            VoiceInteractionService::class.java
                .getMethod("setInvocationEffectEnabled", Boolean::class.javaPrimitiveType)
                .invoke(this, enabled)
            enabled
        }.getOrElse {
            if (it !is NoSuchMethodException) Log.w("FloatingWakeVoice", "Using local entrance motion", it)
            false
        }
    }

    override fun onDestroy() {
        if (current?.get() === this) {
            current = null
            nativeInvocationEnabled = false
        }
        super.onDestroy()
    }

    override fun onLaunchVoiceAssistFromKeyguard() {
        showSession(
            Bundle().apply { putBoolean("from_keyguard", true) },
            VoiceInteractionSession.SHOW_WITH_ASSIST or VoiceInteractionSession.SHOW_WITH_SCREENSHOT,
        )
    }
}

class FloatingWakeVoiceSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = FloatingWakeVoiceSession(this)
}

/** Retain the requested operation until the driver is ready, including across a failed startup. */
internal class WakeStartup(private val start: (request: String?, newChat: Boolean) -> Unit) {
    private var resumeRequest: String? = null
    private var pendingNewChat = false

    fun begin(request: String? = null, newChat: Boolean = false) {
        resumeRequest = request
        pendingNewChat = newChat
        retry()
    }

    fun retry() = start(resumeRequest, pendingNewChat)

    fun clear() {
        resumeRequest = null
        pendingNewChat = false
    }

    fun end(incomingResume: String? = null) {
        // A previous, already hidden session must not discard a replacement session's result.
        val request = resumeRequest
        if (request != null && request != incomingResume && AssistantAttachmentBridge.readyId == request) {
            AssistantAttachmentBridge.discard()
        }
        clear()
    }
}

// Only the first callback for this wake (animation or watchdog) may tear down its window.
internal class WakeSessionToken {
    var openingFullChat by mutableStateOf(false)
    var sessionMinimized = false
        private set
    var displayCommand by mutableStateOf<WakeDisplayCommand?>(null)
        private set
    private var appliedCommand: WakeDisplayCommand? = null

    fun reinvoke() {
        displayCommand = WakeDisplayCommand(minimized = false)
    }

    fun requestBack(passThrough: Boolean): Boolean {
        // A delivered Back can supersede Power before the expanded frame commits.
        val expanding = displayCommand !== appliedCommand && displayCommand?.minimized == false
        if (passThrough || sessionMinimized && !expanding) return false
        displayCommand = WakeDisplayCommand(minimized = true)
        return true
    }

    fun onMinimizedChanged(command: WakeDisplayCommand?, pill: Boolean) {
        appliedCommand = command
        sessionMinimized = pill
    }

    fun consumeOpenChat(expectedToken: Any?): Boolean {
        if (!openingFullChat || expectedToken !== this) return false
        openingFullChat = false
        return true
    }
}

private class FloatingWakeVoiceSession(context: Context) : VoiceInteractionSession(context),
    SavedStateRegistryOwner, ViewModelStoreOwner {
    override val lifecycle = LifecycleRegistry(this)
    override val viewModelStore = ViewModelStore()
    private val savedState = SavedStateRegistryController.create(this)
    override val savedStateRegistry get() = savedState.savedStateRegistry

    private var compose: ComposeView? = null
    private var scope by mutableStateOf<CoroutineScope?>(null)
    private var driver by mutableStateOf<GeminiAssistantSessionDriver?>(null)
    private var ui by mutableStateOf(GeminiAssistantUiState())
    private var sessionToken: WakeSessionToken? = null
    private var conversationId: Uuid? = null
    private var draft by mutableStateOf("")
    private val startup = WakeStartup(::startWake)
    private var fromKeyguard = false
    private var screen = MutableStateFlow(AssistantScreenSnapshot())
    private var lightBars: Pair<Boolean, Boolean>? = null
    private var sampledScreenshot: Bitmap? = null
    private var touchable = emptyList<IntRect>()
    private var hidden by mutableStateOf(false)
    private val openingFullChat get() = sessionToken?.openingFullChat == true
    // 隐形或正在展开成聊天页时，触摸和按键都不归助手
    private val passThrough get() = hidden || openingFullChat
    private val sessionMinimized get() = sessionToken?.sessionMinimized == true
    private var wakePulseId by mutableStateOf(0)
    private var reusingOpenSession = false

    private var acceptingContext = true
    private var wakeScreenshotDelivered by mutableStateOf(false)
    private var expectingWakeScreenshot by mutableStateOf(false)

    init {
        setTheme(android.R.style.Theme_Translucent_NoTitleBar)
    }

    override fun onCreate() {
        super.onCreate()
        savedState.performAttach()
        savedState.performRestore(null)
        lifecycle.currentState = Lifecycle.State.CREATED
    }

    private fun defaultLightBars(): Pair<Boolean, Boolean> {
        val light = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) !=
            Configuration.UI_MODE_NIGHT_YES
        return light to light
    }

    private fun applySystemBarAppearance(host: Window) {
        val (lightTop, lightBottom) = lightBars ?: defaultLightBars()
        WindowCompat.getInsetsController(host, host.decorView).apply {
            isAppearanceLightStatusBars = lightTop
            isAppearanceLightNavigationBars = lightBottom
        }
    }

    // Reassert after show/attachment: only Compose should move the card for the IME.
    @Suppress("DEPRECATION")
    private fun enforceHostWindowFlags(): Window {
        val host = requireNotNull(window.window)
        val decor = host.decorView
        val previousFlags = host.attributes.flags
        val previousMode = host.attributes.softInputMode
        val previousCutout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            host.attributes.layoutInDisplayCutoutMode
        } else 0
        // Assist screenshots include the entire display, including the camera cutout strip.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            host.attributes.layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            host.attributes.layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        host.setLayout(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        host.clearFlags(LayoutParams.FLAG_DIM_BEHIND or LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        if (!wakeWindowTakesKeys(sessionMinimized, passThrough)) {
            host.addFlags(LayoutParams.FLAG_NOT_TOUCH_MODAL or LayoutParams.FLAG_NOT_FOCUSABLE)
        } else {
            host.clearFlags(LayoutParams.FLAG_NOT_FOCUSABLE)
            host.addFlags(LayoutParams.FLAG_NOT_TOUCH_MODAL)
        }
        host.addFlags(LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        host.clearFlags(LayoutParams.FLAG_TRANSLUCENT_STATUS or LayoutParams.FLAG_TRANSLUCENT_NAVIGATION)
        host.statusBarColor = Color.TRANSPARENT
        host.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) host.navigationBarDividerColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            host.isStatusBarContrastEnforced = false
            host.isNavigationBarContrastEnforced = false
        }
        WindowCompat.setDecorFitsSystemWindows(host, false)
        applySystemBarAppearance(host)
        val mode = LayoutParams.SOFT_INPUT_STATE_HIDDEN or LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        host.setSoftInputMode(mode)
        if (host.attributes.softInputMode != mode) {
            host.attributes = host.attributes.apply { softInputMode = mode }
        }
        // The attached decor can retain a separate copy of the initial flags and pan mode.
        val attached = decor.layoutParams as? LayoutParams
        val flags = host.attributes.flags
        val cutoutChanged = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            (previousCutout != host.attributes.layoutInDisplayCutoutMode ||
                attached?.layoutInDisplayCutoutMode != host.attributes.layoutInDisplayCutoutMode)
        if (decor.isAttachedToWindow && (previousFlags != flags || previousMode != mode ||
                attached?.flags != flags || attached.softInputMode != mode || cutoutChanged)) {
            host.windowManager.updateViewLayout(decor, host.attributes)
        }
        return host
    }

    override fun onCloseSystemDialogs() {
        if (!shouldDismissWakeOnSystemClose(sessionMinimized, AssistantAttachmentBridge.isPicking.value)) return
        super.onCloseSystemDialogs()
    }

    override fun onBackPressed() {
        if (driver == null && ui.error != null) {
            if (wakeWindowTakesKeys(sessionMinimized, passThrough)) super.onBackPressed()
            return
        }
        if (sessionToken?.requestBack(passThrough) == true) driver?.onMinimizeFromBack()
    }

    private fun launchFullChat(sourceBounds: IntRect): Boolean {
        val id = conversationId ?: return false
        val token = sessionToken ?: return false
        if (token.openingFullChat) return false
        val intent = conversationIntent(context, id.toString())
        val options = window.window?.decorView?.let { decor ->
            ActivityOptions.makeScaleUpAnimation(
                decor, sourceBounds.left, sourceBounds.top,
                sourceBounds.width.coerceAtLeast(1), sourceBounds.height.coerceAtLeast(1),
            ).toBundle()
        }
        // The framework only accepts an assistant launch while the session is still shown.
        try {
            if (Build.VERSION.SDK_INT >= 34 && options != null) {
                startAssistantActivity(intent, options)
            } else {
                startAssistantActivity(intent)
            }
        } catch (e: RuntimeException) {
            Log.w("FloatingWakeVoice", "Assistant launch failed; trying a new task", e)
            try {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), options)
            } catch (fallback: RuntimeException) {
                Log.w("FloatingWakeVoice", "Unable to open full chat", fallback)
                return false
            }
        }
        token.openingFullChat = true
        // RouteActivity can take focus and suspend Compose frames before the animation ends.
        Handler(Looper.getMainLooper()).postDelayed({ finishOpenChat(token) }, 420L)
        enforceHostWindowFlags()
        return true
    }

    private fun finishOpenChat(expectedToken: Any?) {
        if (sessionToken?.consumeOpenChat(expectedToken) != true) return
        endWake()
        hide()
        finish()
    }

    // Read the changing conversation, audio level and draft in a separate restart scope.
    @Composable
    private fun WakeAssistantContent() {
        val wakeToken = sessionToken ?: return
        val command = wakeToken.displayCommand
        GeminiAssistantOverlay(
            state = ui,
            driver = driver,
            draft = draft,
            onDraftChange = { draft = it },
            wakePulseId = wakePulseId,
            displayCommand = command,
            onRetry = startup::retry,
            onPickAttachment = ::pickAttachment,
            onNewChat = { startup.begin(newChat = true) },
            onClose = {
                driver?.onClose()
                endWake()
                finish()
            },
            onLeave = ::hide,
            onLaunchFullChat = ::launchFullChat,
            onFinishOpenChat = { finishOpenChat(wakeToken) },
            onMinimizedChanged = { minimized ->
                val changed = wakeToken.sessionMinimized != minimized
                wakeToken.onMinimizedChanged(command, minimized)
                if (changed && sessionToken === wakeToken) {
                    enforceHostWindowFlags()
                    KoinJavaComponent.getKoin().getOrNull<AssistantOverlayCoordinator>()
                        ?.onVoiceSessionMinimizedChanged(wakeToken, minimized)
                }
            },
            onSystemAudibleChanged = { audible ->
                KoinJavaComponent.getKoin().getOrNull<AssistantOverlayCoordinator>()
                    ?.onVoiceSessionAudibilityChanged(wakeToken, audible)
            },
            onTouchableBoundsChanged = { bounds ->
                // Rotation may move a hidden orb. Only the published region is suppressed.
                if (touchable != bounds) {
                    touchable = bounds
                    if (!hidden) window.window?.decorView?.requestApplyInsets()
                }
            },
        )
    }

    override fun onCreateContentView(): View {
        val host = enforceHostWindowFlags()
        host.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        // The window recomposer looks up owners above the ComposeView, at the decor root.
        host.decorView.apply {
            setViewTreeLifecycleOwner(this@FloatingWakeVoiceSession)
            setViewTreeSavedStateRegistryOwner(this@FloatingWakeVoiceSession)
            setViewTreeViewModelStoreOwner(this@FloatingWakeVoiceSession)
        }
        val content = ComposeView(context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        }
        content.setContent {
            val wake = scope ?: return@setContent
            RikkahubTheme {
                key(wake) {
                    Box(Modifier.fillMaxSize()) {
                        val currentScreen by screen.collectAsState()
                        WakeScreenEdgeAurora(
                            wakePulseId = wakePulseId,
                            maximizing = openingFullChat,
                            captureHidden = hidden,
                        ) { pulse, flowTurns, glow ->
                            WakeScreenZoomEffect(
                                wakePulseId = pulse,
                                wakeScreenshot = currentScreen.screenshot,
                                awaitingWakeScreenshot = expectingWakeScreenshot && !wakeScreenshotDelivered,
                                flowTurns = flowTurns,
                                glow = glow,
                            )
                        }
                        WakeAssistantContent()
                    }
                }
            }
        }
        compose = content
        return object : FrameLayout(context) {
            init {
                setBackgroundColor(Color.TRANSPARENT)
                addView(content, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            }

            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (hasWindowFocus) enforceHostWindowFlags()
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val host = enforceHostWindowFlags()
        compose?.requestLayout()
        host.decorView.requestApplyInsets()
    }

    private fun canReuseOpenSession(resume: Boolean, keyguard: Boolean) = shouldReuseOpenWakeSession(
        hasActiveScope = scope != null,
        hasActiveDriver = driver != null,
        openingFullChat = openingFullChat,
        pickingAttachment = AssistantAttachmentBridge.isPicking.value,
        resumeStash = resume,
        fromKeyguard = keyguard,
        deviceLocked = context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true,
    )

    override fun onPrepareShow(args: Bundle?, showFlags: Int) {
        super.onPrepareShow(args, showFlags)
        enforceHostWindowFlags()
        val resume = args?.getBoolean(RESUME_STASH) == true
        reusingOpenSession = canReuseOpenSession(resume, args?.getBoolean("from_keyguard") == true)
        if (!reusingOpenSession && scope != null) {
            endWake(incomingResume = if (resume) args.getString(STASH_REQUEST) else null)
        }
        // A screenshot (including a null result) may already have arrived before the first show.
        expectingWakeScreenshot = false
        acceptingContext = true
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val host = enforceHostWindowFlags()
        host.decorView.post { enforceHostWindowFlags() }
        lifecycle.currentState = Lifecycle.State.RESUMED
        fromKeyguard = args?.getBoolean("from_keyguard") == true
        val resume = args?.getBoolean(RESUME_STASH) == true
        val request = if (resume) args.getString(STASH_REQUEST) else null
        if (reusingOpenSession) {
            reusingOpenSession = false
            if (canReuseOpenSession(resume, fromKeyguard)) {
                if (!shouldWakeVoiceOnReuse(hidden, AssistantAttachmentBridge.isPicking.value)) return
                sessionToken?.reinvoke()
                driver?.wakeVoiceFromHardware()
                return
            }
            // The device may have locked or the card started maximizing since onPrepareShow.
            endWake(incomingResume = request)
            acceptingContext = true
        }
        if (resume && request == null) {
            hide()
            return
        }
        expectingWakeScreenshot = shouldAwaitWakeScreenshot(
            resume, fromKeyguard, showFlags, disabledShowContext, userDisabledShowContext, wakeScreenshotDelivered,
        )
        if (!resume && !fromKeyguard) wakePulseId++
        startup.begin(request)
        // A retained, already attached view was explicitly disposed on hide.
        compose?.takeIf { it.isAttachedToWindow }?.createComposition()
    }

    private fun pickAttachment(mode: AssistantAttachmentBridge.Mode) {
        val active = driver ?: return
        val id = conversationId ?: return
        if (AssistantAttachmentBridge.isPicking.value || active.state.value.sending) return
        val request = active.stashAttachments(id, draft)
        try {
            startAssistantActivity(AssistantAttachmentActivity.intent(context, request, mode))
        } catch (e: RuntimeException) {
            Log.w("FloatingWakeVoice", "Could not open attachment picker", e)
            AssistantAttachmentBridge.complete(
                request, emptyList(), context.getString(R.string.assistant_overlay_attachment_failed),
            ) { FloatingWakeVoiceInteractionService.resumeAttachments(it) }
        }
    }

    private fun startWake(request: String?, newChat: Boolean) {
        val stash = request?.let { AssistantAttachmentBridge.peek(it) }
        if (request != null && stash == null) {
            hide() // Stale result from an earlier session: never auto-listen or bind it to another chat.
            return
        }
        if (stash == null) {
            AssistantAttachmentBridge.discard()
        }
        if (scope == null) {
            lightBars = null
            sampledScreenshot = null
        } else {
            // key(wake) remounts the overlay on retry and new chat. Do not replay the show pulse.
            wakePulseId = 0
        }
        val koin = KoinJavaComponent.getKoin()
        val coordinator = koin.get<AssistantOverlayCoordinator>()
        val acting = koin.get<PhoneUseManager>().acting
        val token = WakeSessionToken()
        sessionToken = token
        // A retry can reuse an already hidden host. setCaptureHidden then has no change to publish.
        coordinator.onVoiceSessionShown(token, stash?.conversationId, visible = !hidden)
        driver?.onHide()
        driver = null
        conversationId = null
        scope?.cancel()
        touchable = emptyList()
        draft = ""
        ui = GeminiAssistantUiState(ttsEnabled = stash?.ttsEnabled ?: FloatingWakePrefs.voiceReplyEnabled(context.applicationContext) ?: false)
        val wake = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = wake
        // Context may arrive before onShow, or sampling may have been cancelled by a retry.
        screen.value.screenshot?.let(::sampleLightBars)
        val picking = AssistantAttachmentBridge.isPicking
        setCaptureHidden(coordinator.state.value.capturingOverlayScreen || acting.value || picking.value)
        wake.launch {
            coordinator.screenHidden(acting, picking).collect { if (scope === wake) setCaptureHidden(it) }
        }
        wake.launch {
            try {
                if (context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true) {
                    throw WakeFailure(R.string.assistant_wake_unlock_required)
                }
                val controller = koin.get<FloatingWakeController>()
                val id = if (newChat) controller.startNewAssistantConversation()
                else controller.triggerFromAssistant(stash?.conversationId)
                coordinator.onVoiceSessionConversationBound(token, id)
                val chat = koin.get<ChatService>()
                chat.addConversationReference(id)
                try {
                    // Acquiring a reference alone does not load saved pending approvals.
                    chat.initializeConversation(id, syncGlobalAssistantSelection = false)
                    if (context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true) {
                        throw WakeFailure(R.string.assistant_wake_unlock_required)
                    }
                    conversationId = id
                    val active = koin.get<GeminiAssistantSessionDriver.Factory>().create(wake, id, screen) { capture ->
                        coordinator.withCaptureHidden {
                            // Commit the zero-alpha window and empty input region before reading pixels.
                            awaitFrame()
                            awaitFrame()
                            capture()
                        }
                    }
                    driver = active
                    if (stash != null) {
                        check(AssistantAttachmentBridge.take(requireNotNull(request)) === stash)
                        draft = stash.draft
                        active.restoreAttachments(stash)
                    } else if (!newChat && token.displayCommand?.minimized != true) {
                        // Back may have arrived while initializeConversation was suspended.
                        active.onShow(fromKeyguard)
                    }
                    startup.clear()
                    active.state.collect { ui = it }
                } finally {
                    chat.removeConversationReference(id)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("FloatingWakeVoice", "Assistant startup failed", e)
                driver?.onHide()
                driver = null
                conversationId = null
                val reason = (e as? WakeFailure)?.reason ?: R.string.assistant_wake_startup_failed
                ui = GeminiAssistantUiState(error = context.getString(reason))
            }
        }
    }

    private fun setCaptureHidden(value: Boolean) {
        if (hidden == value) return
        hidden = value
        sessionToken?.let { token ->
            KoinJavaComponent.getKoin().getOrNull<AssistantOverlayCoordinator>()
                ?.onVoiceSessionVisualChanged(token, visible = !value)
        }
        if (!value) compose?.requestLayout()
        val host = requireNotNull(window.window)
        host.attributes = host.attributes.apply { alpha = if (value) 0f else 1f }
        enforceHostWindowFlags()
        host.decorView.requestApplyInsets()
    }

    override fun onComputeInsets(outInsets: Insets) {
        outInsets.contentInsets.setEmpty()
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
        outInsets.touchableRegion.setEmpty()
        if (passThrough || scope == null) return
        for (rect in touchable) {
            outInsets.touchableRegion.op(rect.left, rect.top, rect.right, rect.bottom, Region.Op.UNION)
        }
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        if (!acceptingContext) return
        wakeScreenshotDelivered = true
        expectingWakeScreenshot = false
        if (screen.value.screenshot === screenshot) return
        screen.value = screen.value.copy(screenshot = screenshot)
        if (screenshot != null) {
            sampleLightBars(screenshot)
        } else {
            sampledScreenshot = null
            lightBars = null
            window.window?.let(::applySystemBarAppearance)
        }
    }

    private fun sampleLightBars(screenshot: Bitmap) {
        if (screenshot === sampledScreenshot) return
        scope?.launch {
            val sampled = withContext(Dispatchers.Default) { screenshot.lightBarSamples() }
            if (acceptingContext && screen.value.screenshot === screenshot) {
                sampledScreenshot = screenshot
                lightBars = sampled
                window.window?.let(::applySystemBarAppearance)
            }
        }
    }

    @RequiresApi(29)
    override fun onHandleAssist(state: AssistState) {
        if (state.isFocused && acceptingContext) screen.value = screen.value.copy(structure = state.assistStructure)
    }

    @Deprecated("Called on Android 8 and 9")
    override fun onHandleAssist(data: Bundle?, structure: AssistStructure?, content: AssistContent?) {
        if (acceptingContext) screen.value = screen.value.copy(structure = structure)
    }

    private fun endWake(incomingResume: String? = null) {
        reusingOpenSession = false
        sessionToken?.openingFullChat = false
        driver?.onHide()
        sessionToken?.let { KoinJavaComponent.getKoin().getOrNull<AssistantOverlayCoordinator>()?.onVoiceSessionHidden(it) }
        sessionToken = null
        acceptingContext = false
        wakeScreenshotDelivered = false
        expectingWakeScreenshot = false
        wakePulseId = 0
        sampledScreenshot = null
        lightBars = null
        scope?.cancel()
        scope = null
        driver = null
        conversationId = null
        ui = GeminiAssistantUiState()
        draft = ""
        startup.end(incomingResume)
        screen.value = AssistantScreenSnapshot()
        screen = MutableStateFlow(AssistantScreenSnapshot())
        touchable = emptyList()
        setCaptureHidden(false)
        compose?.disposeComposition()
    }

    override fun onHide() {
        val interruptedHandoff = openingFullChat
        endWake()
        lifecycle.currentState = Lifecycle.State.CREATED
        super.onHide()
        if (interruptedHandoff) finish()
    }

    override fun onDestroy() {
        endWake()
        lifecycle.currentState = Lifecycle.State.DESTROYED
        viewModelStore.clear()
        compose = null
        super.onDestroy()
    }
}

/** voice-interaction-service XML 要求声明 recognitionService；小窗唤醒不做语音识别，提供空实现占位。 */
class FloatingWakeRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent, callback: Callback) = Unit

    override fun onStopListening(callback: Callback) = Unit

    override fun onCancel(callback: Callback) = Unit
}
