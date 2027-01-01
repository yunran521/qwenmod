package me.rerere.rikkahub.ui.assistant

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioManager
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateIntOffsetAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp as lerpColor
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.toOffset
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Camera01
import me.rerere.hugeicons.stroke.Code
import me.rerere.hugeicons.stroke.FileAdd
import me.rerere.hugeicons.stroke.ImageAdd01
import me.rerere.hugeicons.stroke.MessageAdd01
import me.rerere.hugeicons.stroke.ScanText
import me.rerere.hugeicons.stroke.ScrollVertical
import me.rerere.hugeicons.stroke.Share03
import me.rerere.hugeicons.stroke.StopCircle
import me.rerere.hugeicons.stroke.Voice
import me.rerere.hugeicons.stroke.VolumeHigh
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.AssistantStageLatencyLogger
import me.rerere.rikkahub.assistant.AssistantVoicePhase
import me.rerere.rikkahub.assistant.ScreenCaptureStatus
import me.rerere.rikkahub.service.NotificationAudioState
import me.rerere.rikkahub.ui.assistant.AssistantAttachmentBridge.Mode
import me.rerere.rikkahub.ui.components.richtext.MaterialMarkdown
import me.rerere.rikkahub.ui.hooks.rememberCustomTtsState
import me.rerere.tts.model.PlaybackStatus

private val AnchorSaver = listSaver<AssistantAnchor, Any>(
    save = { listOf(it.horizontal.name, it.verticalBottomFraction, it.releasedTop, it.displayHeight) },
    restore = {
        AssistantAnchor(
            HorizontalSnap.valueOf(it[0] as String), it[1] as Float, it[2] as Int, it[3] as Int,
        )
    },
)

private fun Modifier.blockPointerInputWhen(blocked: Boolean): Modifier =
    if (!blocked) this else pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
            }
        }
    }

internal const val WakeCardEntranceLeadInMs = 55L
internal val CardReturnSpring = spring<Float>(Spring.DampingRatioNoBouncy, stiffness = 320f, visibilityThreshold = 0.5f)
internal val WakeCardEntranceSpring = spring<Float>(dampingRatio = 0.76f, stiffness = 175f)

internal fun wakeCardEntranceDelayMs(wakePulseId: Int) = if (wakePulseId > 0) WakeCardEntranceLeadInMs else 0L

internal fun GeminiAssistantUiState.canListenOnContinuousEnable(playing: Boolean, draft: String): Boolean =
    voicePhase == AssistantVoicePhase.IDLE && !generating && pendingTools.isEmpty() &&
        !awaitingScreenDecision && !playing && draft.isBlank()

// Each delivery has its own identity, even for repeated presses of the same key.
internal class WakeDisplayCommand(val minimized: Boolean)

@Composable
internal fun GeminiAssistantOverlay(
    state: GeminiAssistantUiState,
    driver: GeminiAssistantSessionDriver?,
    draft: String,
    onDraftChange: (String) -> Unit,
    wakePulseId: Int,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    onLeave: () -> Unit,
    onLaunchFullChat: (IntRect) -> Boolean,
    onFinishOpenChat: () -> Unit,
    onNewChat: () -> Unit,
    onPickAttachment: (Mode) -> Unit,
    onTouchableBoundsChanged: (List<IntRect>) -> Unit,
    displayCommand: WakeDisplayCommand?,
    onMinimizedChanged: (Boolean) -> Unit = {},
    onSystemAudibleChanged: (Boolean) -> Unit = {},
) {
    // Apply the latest command in this frame, not in a coroutine after rendering the card.
    var minimized by rememberSaveable(displayCommand) { mutableStateOf(displayCommand?.minimized == true) }
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val context = LocalContext.current
    val tts = rememberCustomTtsState(requestAssistantAudioFocus = true)
    val speaking by tts.isSpeaking.collectAsStateWithLifecycle()
    val ttsError by tts.error.collectAsStateWithLifecycle()
    val playbackState by tts.playbackState.collectAsStateWithLifecycle()
    val audioFocusGranted by tts.audioFocusGranted.collectAsStateWithLifecycle()
    val audioManager = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }
    fun readAudioState(): NotificationAudioState {
        val manager = audioManager
        val volume = runCatching { manager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0 }.getOrDefault(0)
        val muted = runCatching { manager?.isStreamMute(AudioManager.STREAM_MUSIC) ?: true }.getOrDefault(true)
        return NotificationAudioState(
            speaking = speaking,
            playbackPlaying = playbackState.status == PlaybackStatus.Playing,
            volume = volume,
            muted = muted,
            audioFocusGranted = audioFocusGranted,
            ttsError = ttsError != null || playbackState.status == PlaybackStatus.Error,
        )
    }
    LaunchedEffect(speaking, playbackState.status, audioFocusGranted, ttsError) {
        do {
            // Poll while speaking so a volume/mute change revokes silence without waiting for a
            // later Compose state update. Every unknown or failed signal stays loud.
            onSystemAudibleChanged(readAudioState().systemAudible)
            if (!speaking) break
            delay(250L)
        } while (isActive)
    }
    val view = LocalView.current
    val keepScreenOn = state.keepScreenOn(readingAloud = speaking)
    DisposableEffect(view, keepScreenOn) {
        view.keepScreenOn = keepScreenOn
        onDispose { view.keepScreenOn = false }
    }
    val activity = OverlayActivity(
        generating = state.generating, listening = state.listening || state.voiceBusy, audioLevel = state.audioLevel,
        error = state.error != null || ttsError != null, pendingTools = state.pendingTools.isNotEmpty(),
        hasReply = state.reply.isNotEmpty(),
    )
    LaunchedEffect(displayCommand) {
        if (displayCommand == null) return@LaunchedEffect
        tts.stop()
        menuOpen = false
        focus.clearFocus()
        keyboard?.hide()
    }
    LaunchedEffect(state.awaitingScreenDecision) {
        if (state.awaitingScreenDecision) {
            minimized = false
            menuOpen = false
        }
    }
    val cardMode = state.mode(draft, menuOpen || ttsError != null, false)
    val pill = state.mode(draft, menuOpen || ttsError != null, minimized) == AssistantMode.MINIMIZED_PILL
    val approval = stringResource(R.string.assistant_overlay_approval)
    val digest = remember(state.userMessageId, state.generating, state.error, state.reply, state.pendingTools, approval) {
        orbReplyDigest(state) { count, name -> if (count == 1) "$approval · $name" else "$approval ($count) · $name" }
    }
    var orbReplies by remember { mutableStateOf(OrbReplyState()) }
    val nextReplies = orbReplies.advance(pill, state, digest)
    if (nextReplies != orbReplies) SideEffect { orbReplies = nextReplies }
    val activeDigest = nextReplies.active(digest)
    val motion = MaterialTheme.motionScheme
    val entrance = remember(wakePulseId) { Animatable(0f) }
    LaunchedEffect(wakePulseId) {
        delay(wakeCardEntranceDelayMs(wakePulseId))
        entrance.animateTo(1f, WakeCardEntranceSpring)
    }
    val morph = remember { Animatable(if (pill) 0f else 1f) }
    SideEffect { onMinimizedChanged(pill) }
    LaunchedEffect(pill) {
        if (pill) morph.animateTo(0f, spring(dampingRatio = 0.86f, stiffness = 430f))
        else morph.animateTo(1f, spring(dampingRatio = 0.78f, stiffness = 380f))
    }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = AbsoluteAlignment.TopLeft) {
        val density = LocalDensity.current
        val direction = LocalLayoutDirection.current
        val bars = WindowInsets.systemBars.union(WindowInsets.displayCutout)
        val ime = WindowInsets.ime.getBottom(density)
        // Recompute the input region after the final IME placement, even if the editor stays idle.
        LaunchedEffect(view, ime) {
            withFrameNanos { view.rootView.requestApplyInsets() }
        }
        val windowSize = IntSize(constraints.maxWidth, constraints.maxHeight)
        val insets = IntRect(
            bars.getLeft(density, direction), bars.getTop(density),
            bars.getRight(density, direction), bars.getBottom(density),
        )
        val edgeGap = with(density) { 8.dp.roundToPx() }
        val cardSpace = AssistantDragPhysics.fromInsets(windowSize, insets, ime, density.density)
        val orbSpace = AssistantDragPhysics.fromInsets(
            windowSize, insets.copy(left = insets.left + edgeGap, right = insets.right + edgeGap), ime, density.density,
        )
        val usableHeight = with(density) { cardSpace.height.toDp() }
        val targetWidth = cardSpace.surfaceWidth(cardMode, density.density)
        val width by animateDpAsState(with(density) { targetWidth.toDp() }, motion.defaultSpatialSpec(), label = "assistant width")
        var cardAnchor by rememberSaveable(stateSaver = AnchorSaver) { mutableStateOf(WakeCardAnchor) }
        var orbAnchor by rememberSaveable(stateSaver = AnchorSaver) { mutableStateOf(MiniOrbAnchor) }
        var lastCardSize by remember { mutableStateOf(IntSize.Zero) }
        val cardSize = if (lastCardSize != IntSize.Zero) lastCardSize else {
            IntSize(targetWidth, with(density) { 156.dp.roundToPx() })
        }
        val diameter = with(density) { 60.dp.roundToPx() }
        val orbSize = IntSize(diameter, diameter)
        val dragScope = rememberCoroutineScope()
        val cardOffsetX = remember { Animatable(0f) }
        val cardPosition: (IntSize) -> IntOffset = { size ->
            val anchor = cardSpace.resolveAnchor(cardAnchor, size, false)
            cardSpace.clamp(anchor.copy(x = anchor.x + cardOffsetX.value.roundToInt()), size)
        }
        val cardRect = IntRect(cardPosition(cardSize), cardSize)
        val dragCard = rememberAssistantDrag(
            position = cardPosition,
            onMove = { point, size ->
                val dragged = cardSpace.clamp(point, size)
                cardAnchor = cardSpace.captureAnchor(dragged, size, false)
                val dx = dragged.x - cardSpace.bottomCenter(size).x
                // Interrupt any return spring in the pointer event, without waiting for another frame.
                dragScope.launch(start = CoroutineStart.UNDISPATCHED) { cardOffsetX.snapTo(dx.toFloat()) }
            },
            onRelease = {
                if (cardOffsetX.value != 0f) dragScope.launch { cardOffsetX.animateTo(0f, CardReturnSpring) }
            },
        )

        var orbDrag by remember { mutableStateOf<IntOffset?>(null) }
        var orbDismissVisible by remember { mutableStateOf(false) }
        var inDismissZone by remember { mutableStateOf(false) }
        var imploding by remember { mutableStateOf(false) }
        val implode = remember { Animatable(1f) }
        val targetCenter = orbSpace.orbDismissTargetCenter(density.density)
        val captureRadius = with(density) { 74.dp.toPx() }
        val orbDestination = orbDrag?.let { orbSpace.clamp(it, orbSize) }
            ?: orbSpace.resolveAnchor(orbAnchor, orbSize, true)
        val settled by animateIntOffsetAsState(
            orbDestination, if (orbDrag != null) snap() else spring(dampingRatio = 0.78f, stiffness = 430f),
            label = "orb edge snap",
        )
        val orbPoint = if (orbDrag != null) orbDestination else orbSpace.clamp(settled, orbSize)
        val orbRect = IntRect(orbPoint, orbSize)
        fun setCaptured(captured: Boolean) {
            if (inDismissZone == captured) return
            inDismissZone = captured
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        val restore = { minimized = false }
        val dragOrb = rememberAssistantDrag(
            position = { orbPoint },
            onTap = restore,
            onHold = { orbDismissVisible = true },
            onMove = { point, size ->
                orbDismissVisible = true
                orbDrag = point
                val center = IntRect(orbSpace.clamp(point, size), size).center.toOffset()
                setCaptured(isWithinOrbDismissZone(center, targetCenter, captureRadius))
            },
            onDrop = { point, size, cancelled ->
                if (!cancelled && inDismissZone) {
                    imploding = true
                    onTouchableBoundsChanged(emptyList())
                } else {
                    if (!cancelled && orbDrag != null) orbAnchor = orbSpace.captureAnchor(point, size, true)
                    orbDrag = null
                    orbDismissVisible = false
                    setCaptured(false)
                }
            },
        )
        LaunchedEffect(imploding) {
            if (imploding) {
                implode.animateTo(0f, tween(100))
                onClose()
            }
        }
        var maximizeOriginRect by remember { mutableStateOf<IntRect?>(null) }
        var maximizeCardOffset by remember { mutableStateOf<IntOffset?>(null) }
        val maximizing = maximizeOriginRect != null
        val maximizeExpand = remember { Animatable(0f) }
        LaunchedEffect(maximizing) {
            if (!maximizing) return@LaunchedEffect
            try {
                maximizeExpand.animateTo(1f, tween(240, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)))
            } finally {
                // Even a cancelled transition must release the voice window above RouteActivity.
                onFinishOpenChat()
            }
        }
        val bubbleLayout = OrbBubbleLayout(orbRect, orbSpace, gap = edgeGap)
        val bubble = activeDigest?.takeIf {
            orbDrag == null && !imploding && !maximizing && bubbleLayout.availableWidth > 0
        }
        // A visible bubble publishes its own transformed bounds together with the orb.
        if (bubble == null) {
            val bounds = when {
                imploding || maximizing -> emptyList()
                pill -> listOf(orbRect)
                else -> with(density) { assistantCardTouchableRects(cardRect) }
            }
            SideEffect { onTouchableBoundsChanged(bounds) }
        }

        val t = morph.value.coerceIn(0f, 1f)
        val travel = lerpIntRect(orbRect, cardRect, t)
        val compact = cardMode == AssistantMode.LISTENING_CAPSULE
        val handleSpacer = with(density) { AssistantHandleSpacerHeight.roundToPx() }
        val triggerOpenChat: () -> Unit = open@{
            if (maximizeOriginRect != null || imploding || driver == null) return@open
            tts.stop()
            focus.clearFocus()
            keyboard?.hide()
            val origin = assistantCardSurfaceRect(cardRect, handleSpacer)
            if (onLaunchFullChat(origin)) {
                maximizeCardOffset = cardRect.topLeft
                maximizeOriginRect = origin
                onTouchableBoundsChanged(emptyList())
            }
        }
        val surface = Modifier.layout { measurable, constraints ->
            val child = measurable.measure(constraints)
            layout(constraints.maxWidth, constraints.maxHeight) {
                val placed = maximizeCardOffset ?: cardPosition(IntSize(child.width, child.height))
                child.place(placed)
            }
        }.width(width.coerceAtMost(with(density) { cardSpace.width.toDp() }))
            .heightIn(max = usableHeight)
            .onSizeChanged { if (it.width > 0 && it.height > 0) lastCardSize = it }
            .then(if (!pill && !maximizing) dragCard else Modifier.clearAndSetSemantics { })
            .blockPointerInputWhen(pill || maximizing)
            .graphicsLayer {
                val f = if (maximizing) 1f else entrance.value
                transformOrigin = TransformOrigin(0.5f, 1f)
                scaleX = 0.90f + 0.10f * f
                scaleY = scaleX
                val clearance = cardSpace.bottomCenter(cardSize).y - cardRect.top
                translationY = (34.dp.toPx() * (1f - f)).coerceAtMost(clearance.toFloat())
                alpha = (f / 0.72f).coerceIn(0f, 1f)
            }.graphicsLayer {
                val origin = maximizeOriginRect
                if (origin != null) {
                    applyMaximizeTransform(
                        origin, checkNotNull(maximizeCardOffset), handleSpacer, windowSize, maximizeExpand.value,
                    )
                } else if (t < 0.996f) {
                    val delta = travel.center - cardRect.center
                    translationX = delta.x.toFloat()
                    translationY = delta.y.toFloat()
                    scaleX = minOf(travel.width / size.width, travel.height / size.height)
                    scaleY = scaleX
                    shape = RoundedCornerShape(lerp(30.dp, AssistantCardCornerRadius, t))
                    clip = true
                    alpha = ((t - 0.12f) / 0.88f).coerceIn(0f, 1f)
                }
            }
        val playing = speaking || state.phase == AssistantPhase.SPEAKING
        val reply = remember(state.reply) { state.replyText() }
        fun pick(mode: Mode) {
            tts.stop()
            onPickAttachment(mode)
        }
        val pageEnabled = !state.sending && !state.pausedForUser
        val secondary = if (driver == null) emptyList() else listOfNotNull(
            OverlayActionItem(stringResource(R.string.assistant_page_summary), HugeIcons.ScanText, enabled = pageEnabled) {
                tts.stop()
                driver.summarizeCurrentPage()
            },
            OverlayActionItem(stringResource(R.string.assistant_page_html), HugeIcons.Code, enabled = pageEnabled) {
                tts.stop()
                driver.readCurrentHtml()
            },
            OverlayActionItem(stringResource(R.string.assistant_page_long), HugeIcons.ScrollVertical, enabled = pageEnabled) {
                tts.stop()
                driver.captureLongScreenshot()
            },
            OverlayActionItem(stringResource(R.string.assistant_overlay_camera), HugeIcons.Camera01, enabled = !state.sending) { pick(Mode.CAMERA) },
            OverlayActionItem(stringResource(R.string.assistant_overlay_gallery), HugeIcons.ImageAdd01, enabled = !state.sending) { pick(Mode.GALLERY) },
            OverlayActionItem(stringResource(R.string.assistant_overlay_file), HugeIcons.FileAdd, enabled = !state.sending) { pick(Mode.DOCUMENT) },
            OverlayActionItem(
                stringResource(if (state.isSharing) R.string.assistant_overlay_stop_share else R.string.assistant_overlay_share),
                HugeIcons.Share03, selected = state.isSharing,
            ) { driver.setSharing(!state.isSharing) },
            OverlayActionItem(stringResource(state.voiceReplyLabel), HugeIcons.VolumeHigh, selected = state.ttsEnabled) {
                tts.stop()
                driver.setTtsEnabled(!state.ttsEnabled)
            },
            OverlayActionItem(stringResource(state.continuousVoiceLabel), HugeIcons.Voice, selected = state.continuousVoiceEnabled) {
                val enable = !state.continuousVoiceEnabled
                driver.setContinuousVoiceEnabled(enable)
                if (enable && state.canListenOnContinuousEnable(playing, draft)) {
                    driver.listen()
                }
            },
            if (playing || reply.isNotBlank()) OverlayActionItem(
                stringResource(if (playing) R.string.assistant_overlay_stop_read else R.string.assistant_overlay_read),
                if (playing) HugeIcons.StopCircle else HugeIcons.VolumeHigh, selected = playing,
                enabled = playing || (!state.generating && state.error == null),
            ) {
                when {
                    speaking -> tts.stop()
                    playing -> driver.stopGeneration()
                    else -> { driver.cancelListening(); tts.speak(reply) }
                }
            } else null,
            OverlayActionItem(stringResource(R.string.assistant_overlay_new_chat), HugeIcons.MessageAdd01) {
                tts.stop()
                onNewChat()
            },
        )
        val focusRequester = remember { FocusRequester() }
        val window = LocalWindowInfo.current
        val currentlyMinimized by rememberUpdatedState(pill)
        LaunchedEffect(driver, maximizing) {
            if (driver == null || maximizing) return@LaunchedEffect
            driver.requestInitialTypingFocus.first { it }
            // A retained session can compose before its window regains focus.
            snapshotFlow { window.isWindowFocused && !currentlyMinimized && morph.value >= 0.98f }.first { it }
            withFrameNanos { }
            if (currentlyMinimized || !driver.requestInitialTypingFocus.value || driver.state.value.generating) return@LaunchedEffect
            // The field's focus callback consumes the request via cancelListening().
            if (focusRequester.requestFocus()) {
                withFrameNanos { }
                keyboard?.show()
            }
        }
        // Keep the actual card above the expanding surface until its contents fade out.
        maximizeOriginRect?.let { origin ->
            MaximizeContainerTransformOverlay(
                origin, windowSize, expand = { maximizeExpand.value },
                title = state.status(driver != null), preview = reply.ifBlank { state.transcript },
            )
        }
        if (!pill || t > 0.004f) {
            UnifiedAssistantOverlayCard(
                title = state.status(driver != null), activity = activity, state = state, driver = driver,
                draft = draft, onDraftChange = onDraftChange,
                onSend = {
                    tts.stop()
                    menuOpen = false
                    driver?.send(draft) {
                        onDraftChange("")
                        focus.clearFocus()
                        keyboard?.hide()
                    }
                },
                onOpenChat = triggerOpenChat,
                onMinimize = { menuOpen = false; minimized = true }, onClose = onClose,
                modifier = surface, compact = compact, usableHeight = usableHeight,
                replyText = reply, playing = playing, plusMenuOpen = menuOpen, onMenuChange = { menuOpen = it },
                focusRequester = focusRequester,
                onMicClick = { tts.stop(); driver?.listen() },
                micLabel = stringResource(when (state.voicePhase) {
                    AssistantVoicePhase.LISTENING -> R.string.assistant_overlay_finish_speech
                    AssistantVoicePhase.ERROR -> R.string.assistant_overlay_ask_again
                    else -> R.string.assistant_overlay_mic
                }),
                stopLabel = stringResource(if (state.awaitingToolApproval) R.string.assistant_overlay_cancel_turn else R.string.assistant_overlay_stop),
                secondaryActions = secondary,
            ) {
                (state.error ?: ttsError)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (driver == null) {
                    if (state.error != null) TextButton(onClick = onRetry) { Text(stringResource(R.string.assistant_overlay_retry)) }
                } else {
                    if (state.pageBusy) {
                        PageProgressRow(state, driver)
                    } else {
                        state.pageNotice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        if (state.microphoneRequired) MicrophonePermission(onLeave)
                        Conversation(state, driver, triggerOpenChat)
                    }
                }
            }
        }
        if (bubble != null) key(state.userMessageId) {
            AssistantOrbReplyBubble(
                digest = bubble,
                layout = bubbleLayout,
                onTouchableBoundsChanged = onTouchableBoundsChanged,
                onVisible = {
                    val stage = bubble.stage
                    val id = state.userMessageId
                    if (stage != null && id != null) {
                        AssistantStageLatencyLogger.shared.find(id)?.bubbleVisible(stage, bubble.key.hashCode())
                    }
                },
                onDismiss = { orbReplies = orbReplies.dismiss(bubble) },
                onExpand = {
                    orbReplies = orbReplies.dismiss(bubble)
                    restore()
                },
                modifier = Modifier.heightIn(max = usableHeight),
            )
        }
        if (!maximizing && pill && orbDismissVisible) OrbDismissTarget(targetCenter, inDismissZone)
        if (!maximizing && (pill || t < 0.996f)) {
            UnifiedFloatingMiniOrb(
                activity, onClick = restore,
                modifier = Modifier.absoluteOffset { orbRect.topLeft }.size(60.dp)
                    .then(if (pill && !imploding) dragOrb else Modifier.clearAndSetSemantics { })
                    .blockPointerInputWhen(!pill || imploding)
                    .graphicsLayer {
                        val center = travel.center.toOffset()
                        val position = if (inDismissZone) lerp(center, targetCenter, 1f - 0.35f * implode.value) else center
                        val delta = position - orbRect.center.toOffset()
                        translationX = delta.x
                        translationY = delta.y
                        alpha = (1f - t * 1.85f).coerceIn(0f, 1f)
                        scaleX = if (inDismissZone) 0.86f * implode.value else 1f + 0.22f * t
                        scaleY = scaleX
                    },
            )
        }
    }
}

internal fun assistantCardSurfaceRect(cardRect: IntRect, handleSpacerPx: Int): IntRect =
    cardRect.copy(top = (cardRect.top + handleSpacerPx).coerceAtMost(cardRect.bottom))

internal fun lerpMaximizeContainerRect(startSurfaceRect: IntRect, windowSize: IntSize, progress: Float): IntRect =
    lerpIntRect(startSurfaceRect, IntRect(IntOffset.Zero, windowSize), progress)

internal data class MaximizeLayerTransform(
    val scaleX: Float,
    val scaleY: Float,
    val translationX: Float,
    val translationY: Float,
)

internal fun computeMaximizeLayerTransform(
    origin: IntRect,
    placedCardOffset: IntOffset,
    liveCardSize: IntSize,
    handleSpacer: Int,
    windowSize: IntSize,
    progress: Float,
): MaximizeLayerTransform {
    val rect = lerpMaximizeContainerRect(origin, windowSize, progress)
    val liveSurfaceWidth = liveCardSize.width.coerceAtLeast(1)
    val liveSurfaceHeight = (liveCardSize.height - handleSpacer).coerceAtLeast(1)
    val scaleY = rect.height.toFloat() / liveSurfaceHeight
    return MaximizeLayerTransform(
        scaleX = rect.width.toFloat() / liveSurfaceWidth,
        scaleY = scaleY,
        translationX = (rect.left - placedCardOffset.x).toFloat(),
        // The handle spacer is part of the scaled column, but not the visible surface.
        translationY = rect.top - placedCardOffset.y - handleSpacer * scaleY,
    )
}

internal fun GraphicsLayerScope.applyMaximizeTransform(
    origin: IntRect,
    placedCardOffset: IntOffset,
    handleSpacer: Int,
    windowSize: IntSize,
    progress: Float,
) {
    val transform = computeMaximizeLayerTransform(
        origin, placedCardOffset, IntSize(size.width.roundToInt(), size.height.roundToInt()),
        handleSpacer, windowSize, progress,
    )
    transformOrigin = TransformOrigin(0f, 0f)
    scaleX = transform.scaleX
    scaleY = transform.scaleY
    translationX = transform.translationX
    translationY = transform.translationY
    shape = RoundedCornerShape(lerp(AssistantCardCornerRadius, 0.dp, progress))
    clip = true
    alpha = (1f - progress / 0.55f).coerceIn(0f, 1f)
}

@Composable
private fun MaximizeContainerTransformOverlay(
    origin: IntRect,
    windowSize: IntSize,
    expand: () -> Float,
    title: String,
    preview: String,
) {
    val progress = expand()
    val rect = lerpMaximizeContainerRect(origin, windowSize, progress)
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    Surface(
        modifier = Modifier.absoluteOffset { rect.topLeft }
            .size(with(density) { rect.width.toDp() }, with(density) { rect.height.toDp() })
            .graphicsLayer { alpha = ((1f - progress) / 0.12f).coerceIn(0f, 1f) }
            .clearAndSetSemantics { },
        shape = RoundedCornerShape(lerp(AssistantCardCornerRadius, 0.dp, progress)),
        shadowElevation = lerp(6.dp, 0.dp, progress),
        color = lerpColor(colors.surfaceContainer, colors.background, progress),
        contentColor = colors.onSurface,
    ) {
        Column(
            Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp)
                .graphicsLayer { alpha = ((progress - 0.12f) / 0.55f).coerceIn(0f, 1f) },
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.weight(1f))
            if (preview.isNotBlank()) {
                Text(
                    preview, Modifier.padding(bottom = 16.dp), maxLines = 3,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                )
            }
            Spacer(Modifier.fillMaxWidth().height(48.dp).background(colors.surfaceContainerHigh, CircleShape))
        }
    }
}

private enum class WakeZoomPhase { Waiting, Squeeze, Rebound, Handoff, Done }

internal const val WakeZoomSqueezeScale = 0.935f
internal const val WakeZoomSqueezeDurationMs = 240
internal const val WakeZoomHandoffDurationMs = 80
internal val WakeZoomRebound = spring(
    dampingRatio = 0.62f,
    stiffness = 135f,
    visibilityThreshold = 0.0005f,
)

internal fun wakeZoomRimIntensity(scale: Float, glow: Float): Float {
    val squeeze = ((1f - scale) / (1f - WakeZoomSqueezeScale)).coerceIn(0f, 1f)
    return minOf(glow, 0.78f * squeeze)
}

@Composable
internal fun WakeScreenZoomEffect(
    wakePulseId: Int,
    wakeScreenshot: Bitmap?,
    awaitingWakeScreenshot: Boolean,
    flowTurns: () -> Float,
    glow: () -> Float,
) {
    if (wakePulseId <= 0) return
    val latestScreenshot = rememberUpdatedState(wakeScreenshot)
    val latestAwaiting = rememberUpdatedState(awaitingWakeScreenshot)
    var phase by remember(wakePulseId) { mutableStateOf(WakeZoomPhase.Waiting) }
    var activeBitmap by remember(wakePulseId) { mutableStateOf<Bitmap?>(null) }
    val zoom = remember(wakePulseId) { Animatable(1f) }
    val opacity = remember(wakePulseId) { Animatable(1f) }
    LaunchedEffect(wakePulseId) {
        try {
            val bitmap = latestScreenshot.value?.takeIf { !it.isRecycled } ?: if (latestAwaiting.value) {
                withTimeoutOrNull(360) {
                    snapshotFlow { latestScreenshot.value to latestAwaiting.value }
                        .first { (bmp, awaiting) -> (bmp != null && !bmp.isRecycled) || !awaiting }
                        .first?.takeIf { !it.isRecycled }
                }
            } else null
            if (bitmap == null || bitmap.isRecycled) return@LaunchedEffect
            activeBitmap = bitmap
            phase = WakeZoomPhase.Squeeze
            zoom.animateTo(
                WakeZoomSqueezeScale,
                tween(WakeZoomSqueezeDurationMs, easing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)),
            )
            phase = WakeZoomPhase.Rebound
            zoom.animateTo(1f, WakeZoomRebound, initialVelocity = 0f)
            // Keep the live window fully masked until the screenshot is back at 1:1.
            phase = WakeZoomPhase.Handoff
            opacity.animateTo(0f, tween(WakeZoomHandoffDurationMs))
        } finally {
            phase = WakeZoomPhase.Done
            activeBitmap = null
        }
    }
    if (phase == WakeZoomPhase.Waiting || phase == WakeZoomPhase.Done) return

    // A draw-only layer: never contributes to the window's input region.
    val source = activeBitmap?.takeIf { !it.isRecycled } ?: return
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = opacity.value }.drawBehind {
        drawRect(Color.Black)
    }) {
        Box(Modifier.fillMaxSize().graphicsLayer {
            scaleX = zoom.value
            scaleY = zoom.value
            shape = RoundedCornerShape(32.dp)
            clip = true
        }) {
            Spacer(Modifier.fillMaxSize().drawWithCache {
                val image = source.asImageBitmap()
                val src = IntSize(source.width, source.height)
                val dst = IntSize(size.width.roundToInt(), size.height.roundToInt())
                onDrawBehind {
                    if (!source.isRecycled) {
                        drawImage(image, srcSize = src, dstSize = dst, filterQuality = FilterQuality.Low)
                    }
                }
            })
            Spacer(Modifier.fillMaxSize().drawWithCache {
                val rim = WakeSweepRim(size, density, 32.dp.toPx())
                onDrawBehind {
                    val intensity = wakeZoomRimIntensity(zoom.value, glow())
                    if (intensity > 0f) rim.draw(this, flowTurns(), intensity)
                }
            })
        }
    }
}

@Composable
private fun MicrophonePermission(onLeave: () -> Unit) {
    val context = LocalContext.current
    Text(stringResource(R.string.assistant_wake_microphone_hint), style = MaterialTheme.typography.bodyMedium)
    FilledTonalButton(onClick = {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
            onLeave()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, R.string.assistant_wake_microphone_hint, Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            Toast.makeText(context, R.string.assistant_wake_microphone_hint, Toast.LENGTH_LONG).show()
        }
    }) { Text(stringResource(R.string.assistant_wake_microphone_action)) }
}

@Composable
private fun PageProgressRow(state: GeminiAssistantUiState, driver: GeminiAssistantSessionDriver) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        Text(
            when {
                state.isCapturingLongScreenshot -> stringResource(R.string.assistant_page_frames, state.longScreenshotFrameCount)
                state.isReadingHtml -> stringResource(R.string.assistant_page_reading)
                else -> stringResource(R.string.assistant_wake_capturing)
            },
            Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
        )
        if (state.isCapturingLongScreenshot) {
            TextButton(onClick = driver::stopLongScreenshot) { Text(stringResource(R.string.assistant_overlay_stop)) }
        }
    }
}

@Composable
private fun GeminiAssistantUiState.status(ready: Boolean): String = stringResource(when {
    !ready -> if (error == null) R.string.assistant_overlay_preparing else R.string.assistant_overlay_unavailable
    voicePhase == AssistantVoicePhase.CONNECTING -> R.string.assistant_wake_connecting
    voicePhase == AssistantVoicePhase.FINALIZING_ASR -> R.string.assistant_wake_finalizing
    pendingTools.isNotEmpty() -> R.string.assistant_overlay_approval
    awaitingScreenDecision -> R.string.assistant_overlay_confirm_screen
    phase == AssistantPhase.THINKING -> R.string.assistant_overlay_thinking
    phase == AssistantPhase.STREAMING -> R.string.assistant_overlay_generating
    phase == AssistantPhase.SPEAKING -> R.string.assistant_overlay_reading
    else -> R.string.assistant_overlay_title
})

@Composable
private fun ColumnScope.Conversation(state: GeminiAssistantUiState, driver: GeminiAssistantSessionDriver, onOpenChat: () -> Unit) {
    val context = LocalContext.current
    if (state.isSharing) {
        Surface(
            onClick = { driver.setSharing(false) },
            shape = CircleShape,
            color = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        ) {
            Text(stringResource(R.string.assistant_overlay_sharing), Modifier.padding(12.dp))
        }
    }
    OverlayCaptureStatus(state.captureStatus)
    if (state.awaitingScreenDecision) {
        val sharedTurn = state.captureStatus == ScreenCaptureStatus.IDLE && state.attachedScreen == null
        if (sharedTurn) {
            Text(
                if (state.isSharing) stringResource(R.string.assistant_overlay_share_failed) else stringResource(R.string.assistant_overlay_share_stopped),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        FlowRow(Modifier.fillMaxWidth()) {
            if (!sharedTurn || state.isSharing) {
                TextButton(onClick = { driver.captureScreen(true) }) { Text(if (sharedTurn) stringResource(R.string.assistant_overlay_retry) else stringResource(R.string.assistant_overlay_retry_capture)) }
            }
            state.attachedScreen?.let { previous ->
                TextButton(onClick = driver::sendExistingScreen) {
                    Text(if (previous.isTextFallback) stringResource(R.string.assistant_overlay_existing_text) else stringResource(R.string.assistant_overlay_existing_image))
                }
            }
            TextButton(onClick = driver::sendTextOnly) { Text(stringResource(R.string.assistant_overlay_text_only)) }
        }
    }
    if (state.attachedScreen == null && !state.awaitingScreenDecision && state.captureStatus == ScreenCaptureStatus.CAPTURE_FAILED) {
        TextButton(onClick = { driver.captureScreen(true) }) { Text(stringResource(R.string.assistant_overlay_accessibility_retake)) }
    }
    if (!state.hasConversation) return
    if (state.transcript.isNotBlank()) {
        var promptExpanded by rememberSaveable(state.userMessageId) { mutableStateOf(false) }
        var promptOverflows by remember(state.userMessageId, state.transcript) { mutableStateOf(false) }
        val toggle = if (promptExpanded || promptOverflows || '\n' in state.transcript) {
            Modifier.clickable { promptExpanded = !promptExpanded }
        } else Modifier
        Surface(
            modifier = Modifier.align(Alignment.End),
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ) {
            Text(
                state.transcript, toggle.padding(horizontal = 10.dp, vertical = 5.dp),
                style = MaterialTheme.typography.bodySmall,
                maxLines = if (promptExpanded) Int.MAX_VALUE else 1,
                overflow = if (promptExpanded) TextOverflow.Clip else TextOverflow.Ellipsis,
                onTextLayout = { result ->
                    if (!promptExpanded) promptOverflows = result.hasVisualOverflow
                },
            )
        }
    }
    state.reply.forEach { part ->
        when (part) {
            is UIMessagePart.Text -> MaterialMarkdown(
                part.text, style = MaterialTheme.typography.bodyMedium, streaming = state.generating,
                onLinkClick = { url ->
                    val uri = url.toUri()
                    if (uri.scheme == "https" || uri.scheme == "http") {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        } catch (_: ActivityNotFoundException) {
                            Toast.makeText(context, R.string.assistant_overlay_no_browser, Toast.LENGTH_SHORT).show()
                        }
                    }
                },
            )
            is UIMessagePart.Image -> OverlayReplyImage(part.url)
            is UIMessagePart.Tool -> if (!part.isPending) {
                Text(part.toolName, style = MaterialTheme.typography.labelMedium)
            }
            is UIMessagePart.ServerTool -> Text(part.toolName, style = MaterialTheme.typography.labelMedium)
            else -> Unit
        }
    }
    state.pendingTools.forEach { tool ->
        PendingToolCard(
            tool = tool,
            onApproval = { approved -> driver.approve(tool.toolCallId, approved) },
            onOpenConversation = onOpenChat,
        )
    }
}
