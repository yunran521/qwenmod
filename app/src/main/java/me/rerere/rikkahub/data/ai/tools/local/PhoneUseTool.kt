package me.rerere.rikkahub.data.ai.tools.local

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.agent.SnapshotApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.phoneuse.OnDeviceOcr
import me.rerere.rikkahub.phoneuse.OnDeviceOcrResult
import me.rerere.rikkahub.phoneuse.PhoneController
import me.rerere.rikkahub.phoneuse.PhoneElement
import me.rerere.rikkahub.phoneuse.PhoneGestureSegment
import me.rerere.rikkahub.phoneuse.PhoneKey
import me.rerere.rikkahub.phoneuse.PhoneLayerPolicy
import me.rerere.rikkahub.phoneuse.PhoneNodeAction
import me.rerere.rikkahub.phoneuse.PhonePoint
import me.rerere.rikkahub.phoneuse.PhoneScreen
import me.rerere.rikkahub.phoneuse.PhoneStroke
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import kotlin.uuid.Uuid

const val PHONE_USE_TOOL_NAME = "phone_use"
private const val PHONE_USE_POLICY_TAG = "PhoneUsePolicy"

// 坐标统一用 0-1000 的网格：截图发给模型前会被缩放，像素坐标对不上
private const val GRID = 1000

// 悬浮窗收到通知后要过一帧才真正从屏幕上消失
private const val OVERLAY_HIDE_MS = 120L

// 操作之后等界面稳定再读屏幕，结果直接带回新界面，省掉模型再调一次 observe
private const val SETTLE_MS = 800L
private const val OPEN_APP_SETTLE_MS = 1500L
// 固定等待之后再等界面安静下来，避免动画/加载还没结束时抓到旧界面
// r12: 必须大于无障碍配置的 notificationTimeout(500ms)，否则事件被节流在队列里时会被误判为"已安静"
private const val SETTLE_QUIET_MS = 650L
private const val SETTLE_MAX_EXTRA_MS = 1500L
private const val TAP_MS = 60L
private const val LONG_PRESS_MS = 700L
private const val SWIPE_MS = 350L
private const val ZOOM_MS = 400L
private const val DRAG_HOLD_MS = 600L
private const val DRAG_MOVE_MS = 450L
private const val SCREENSHOT_MAX_SIDE = 1568
private const val SCREENSHOT_OCR_TIMEOUT_MS = 1200L
private const val SCREENSHOT_OCR_MAX_CHARS = 1000

// 应用刚被拉起时系统还在绑定无障碍服务，稍等一下再判定服务没在运行
private const val SERVICE_CONNECT_WAIT_MS = 2000L

private const val MAX_GESTURE_FINGERS = 10
private const val MAX_GESTURE_SEGMENTS = 20
private const val MAX_GESTURE_POINTS_PER_STROKE = 200
private const val DEFAULT_GESTURE_DURATION_MS = 400.0

// 列表里只额外标出这些不常见的节点动作，click/scroll/set_text 已经由 clickable/scrollable/editable 表达
private val EXTRA_NODE_ACTIONS = setOf("long_click", "expand", "collapse", "select", "clear_selection", "dismiss")

private val ACTIONS = listOf(
    "observe", "screenshot", "tap", "long_press", "swipe", "scroll", "type", "press", "open_app", "list_apps", "wait",
    "click", "long_click", "scroll_forward", "scroll_backward", "expand", "collapse", "select", "dismiss",
    "zoom_in", "zoom_out", "drag", "gesture",
)

/** 悬浮窗和通知里显示当前在做哪个动作；参数还在流式输出时解析不出来，返回 null */
fun phoneUseActionOf(input: String): String? = runCatching {
    Json.parseToJsonElement(input).jsonObject["action"]?.jsonPrimitive?.contentOrNull
        ?.trim()?.lowercase()?.takeIf { it in ACTIONS }
}.getOrNull()

/**
 * [saveScreenshot] 把 JPEG 存成聊天文件并返回地址。
 * [isCheckedInSystem] 是系统无障碍设置里有没有勾选，用来区分「没开」和「开了但被系统停掉」。
 */
internal fun buildPhoneUseTool(
    manager: PhoneUseManager,
    saveScreenshot: (ByteArray) -> String,
    isFloatingWindowOn: () -> Boolean,
    isCheckedInSystem: () -> Boolean,
): Tool {
    val session = PhoneUseSession(
        manager,
        saveScreenshot,
        isFloatingWindowOn,
        isCheckedInSystem,
    )
    return Tool(
        name = PHONE_USE_TOOL_NAME,
        description = """
            Operate the user's Android phone: read the screen, tap, swipe, type and open apps.
            Workflow: observe (or open_app) first, then request an action in a separate step.
            Each element line shows flags: clickable, editable, scrollable, selected, disabled, password, state, error,
            range, items/cols/row/col and extra node actions. Multiple windows are listed top-to-bottom with their
            layer; when more than one window is present each element carries w=<window>. Elements covered by a
            higher window are omitted. Single-window view-level overlays are also detected; in that case Overlay(...)
            and per-element z=<paint order> are shown, covered controls are omitted, and covered plain text stays
            marked 'covered': read it, but act on the element on top of it instead.
            An incomplete or sensitive observation is redacted. Do not request screenshots or actions on it.
            Prefer node actions (click, long_click, scroll_forward,
            scroll_backward, expand, collapse, select, dismiss) on 'element'; they are more reliable than coordinates.
            Touch gestures: tap, long_press, swipe, scroll, drag (press-hold then drag for drag and drop),
            zoom_in / zoom_out (two-finger pinch) and gesture (custom multi-finger, multi-step paths).
            Every action that changes the screen returns the new element list, so you rarely need to call observe again.
            Prefer targeting elements by their index from the latest element list; indexes are only valid for that list.
            Coordinates are on a $GRID x $GRID grid: (0,0) is the top-left of the screen and ($GRID,$GRID) the bottom-right,
            in both the element list and screenshots.
            Use screenshot only when the element list is not enough (images, canvas, games, custom views).
            screenshot also runs on-device Chinese OCR and returns a <screen_ocr> text block alongside the image
            (default ocr=auto; set ocr=off to skip OCR); the block is marked ocr_empty when no text was found,
            truncated when longer than $SCREENSHOT_OCR_MAX_CHARS chars, or status=unavailable on timeout/init failure.
            Stop and ask the user before irreversible steps such as paying, sending messages or deleting data,
            unless they already told you to do exactly that.
        """.trimIndent().replace("\n", " "),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("action", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray { ACTIONS.forEach { add(it) } })
                        put(
                            "description",
                            "observe: list on-screen elements. screenshot: capture the screen as an image. " +
                                "tap / long_press: on 'element' or at 'x','y'. " +
                                "swipe: drag from 'x','y' to 'to_x','to_y'. " +
                                "scroll: scroll the content in 'direction', optionally inside 'element'. " +
                                "type: replace the text of an input field ('element', or the focused field) with 'text'. " +
                                "press: press 'key'. open_app: launch an app by 'app' (name or package). " +
                                "list_apps: list installed apps. wait: wait 'seconds' for loading. " +
                                "click / long_click / scroll_forward / scroll_backward / expand / collapse / select / dismiss: " +
                                "run that accessibility action on 'element' (click and long_click fall back to touch). " +
                                "zoom_in / zoom_out: two-finger pinch around 'element' or 'x','y' (default screen center). " +
                                "drag: press and hold 'element' or 'x','y' for 'hold_ms', then drag to 'to_x','to_y'. " +
                                "gesture: custom multi-finger, multi-step gesture described by 'segments'."
                        )
                    })
                    put("element", buildJsonObject {
                        put("type", "integer")
                        put("description", "Element index from the latest element list")
                    })
                    put("x", buildJsonObject { put("type", "number"); put("description", "0-$GRID") })
                    put("y", buildJsonObject { put("type", "number"); put("description", "0-$GRID") })
                    put("to_x", buildJsonObject { put("type", "number"); put("description", "0-$GRID, swipe end") })
                    put("to_y", buildJsonObject { put("type", "number"); put("description", "0-$GRID, swipe end") })
                    put("direction", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray { listOf("up", "down", "left", "right").forEach { add(it) } })
                        put("description", "For scroll: 'down' reveals content further down the page")
                    })
                    put("text", buildJsonObject { put("type", "string"); put("description", "Text for type") })
                    put("submit", buildJsonObject {
                        put("type", "boolean")
                        put("description", "For type: press enter afterwards (search, send)")
                    })
                    put("key", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray { PhoneKey.entries.forEach { add(it.name.lowercase()) } })
                    })
                    put("app", buildJsonObject {
                        put("type", "string")
                        put("description", "App name or package name for open_app")
                    })
                    put("seconds", buildJsonObject { put("type", "number"); put("description", "For wait, up to 10") })
                    put("hold_ms", buildJsonObject {
                        put("type", "number")
                        put("description", "For drag: how long to hold before dragging, default $DRAG_HOLD_MS, 100-3000")
                    })
                    put("ocr", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray { listOf("auto", "off").forEach { add(it) } })
                        put("description", "For screenshot: auto (default) runs local on-device Chinese OCR and appends a <screen_ocr> text block; off returns the image only.")
                    })
                    put("segments", buildJsonObject {
                        put("type", "array")
                        put(
                            "description",
                            "For gesture: steps executed in order without lifting fingers. Each step is an object with " +
                                "'duration_ms' and 'strokes': each stroke is one finger's list of [x,y] grid points; " +
                                "an empty stroke [] holds that finger still. All steps need the same number of strokes. " +
                                "Example two-finger swipe: [{\"duration_ms\":400,\"strokes\":[[[500,800],[500,300]],[[500,850],[500,350]]]}]"
                        )
                        put("items", buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject {
                                put("duration_ms", buildJsonObject { put("type", "number") })
                                put("strokes", buildJsonObject {
                                    put("type", "array")
                                    put("items", buildJsonObject {
                                        put("type", "array")
                                        put("items", buildJsonObject {
                                            put("type", "array")
                                            put("items", buildJsonObject { put("type", "number") })
                                        })
                                    })
                                })
                            })
                            put("required", buildJsonArray { add("strokes") })
                        })
                    })
                },
                required = listOf("action"),
            )
        },
        needsApproval = session.approval,
        rejectOnTruncatedOutput = true,
        execute = { session.execute(it.jsonObject) },
    )
}

/** 把本地 OCR 结果整理成附加的文本 part；不写日志、不落盘。 */
internal fun formatScreenshotOcrPart(mode: String, result: OnDeviceOcrResult?): String {
    if (mode == "off") return "<screen_ocr status=\"off\" />"
    if (result == null || result.status == OnDeviceOcrResult.STATUS_UNAVAILABLE) {
        return "<screen_ocr status=\"unavailable\" />"
    }
    if (result.empty || result.status == OnDeviceOcrResult.STATUS_EMPTY) {
        return "<screen_ocr ocr_empty=\"true\" />"
    }
    return buildString {
        append("<screen_ocr truncated=\"")
        append(result.truncated)
        append("\">\n")
        append(result.text)
        append("\n</screen_ocr>")
    }
}

private class PhoneUseSession(
    private val manager: PhoneUseManager,
    private val saveScreenshot: (ByteArray) -> String,
    private val isFloatingWindowOn: () -> Boolean,
    private val isCheckedInSystem: () -> Boolean,
) {
    // 模型可能一次发出多个调用，手势和元素编号都依赖顺序
    private val mutex = Mutex()

    // Publish identity and screen together. A different conversation or a sibling tool can
    // observe while a card is pending. Its approval must never rebind an earlier card.
    private class Observation(val screen: PhoneScreen?) {
        val id = Uuid.random().toString()
    }

    @Volatile
    private var observation = Observation(null)

    private val lastScreen get() = observation.screen

    val approval = SnapshotApproval { args ->
        val current = observation
        val decision = classifyPhoneUseRequest(args, current.screen)
        if (!decision.needsHostApproval || !isFloatingWindowOn()) return@SnapshotApproval null
        val params = args.jsonObject
        if (runCatching { params.validateTarget(current.screen) }.isFailure) return@SnapshotApproval null
        current.id
    }

    private fun hardHandBack(
        decision: PhoneUsePolicyDecision,
        action: String? = null,
        controller: PhoneController? = null,
    ): List<UIMessagePart> {
        val code = decision.reason?.name?.lowercase()?.take(32) ?: "unknown_action"
        val app = controller?.let { runCatching { it.visiblePackages().firstOrNull()?.take(80) }.getOrNull() }
        val safeAction = action?.filterNot(Char::isISOControl)?.take(32) ?: "unknown"
        Log.i(PHONE_USE_POLICY_TAG, "phone_use hand_back code=$code action=$safeAction app=${app ?: "unknown"}")
        return text(
            "Phone Use stopped for your safety. Complete this step yourself on the phone, then ask me to observe the screen again."
        )
    }

    private fun handBackForStaleObservation(action: String): List<UIMessagePart> {
        Log.i(PHONE_USE_POLICY_TAG, "phone_use hand_back code=stale_observation action=${action.take(32)}")
        return text(
            "Phone Use stopped because approval is missing or the observed screen or target changed. " +
                "Observe the screen again, then approve the new action."
        )
    }

    private suspend fun awaitController(): PhoneController {
        check(isCheckedInSystem()) {
            "Phone Use is not enabled. Ask the user to turn on \"千问大小姐 Phone Use\" in the system accessibility settings."
        }
        return withTimeoutOrNull(SERVICE_CONNECT_WAIT_MS) { manager.controller.filterNotNull().first() } ?: error(
            "\"千问大小姐 Phone Use\" is on in the system accessibility settings, but the system has stopped the service " +
                "(some phones do this when the app is swiped away from recent apps) and will not restart it by itself. " +
                "Ask the user to turn it off and on again in the accessibility settings. To keep it from happening again, " +
                "they can lock 千问大小姐 in recent apps and allow it to auto-start."
        )
    }

    suspend fun execute(params: JsonObject): List<UIMessagePart> = mutex.withLock {
        val actionDecision = classifyPhoneUseAction(params)
        if (actionDecision.mustHandBack) {
            return@withLock hardHandBack(actionDecision)
        }
        // 开启工具时已经要求过，这里防的是之后又把悬浮窗或它的权限关掉
        check(isFloatingWindowOn()) {
            "The background floating window is turned off, so the user cannot watch or stop you. " +
                "Ask them to turn it on in Settings > Notifications (and grant the overlay permission) first."
        }
        val controller = manager.controller.value ?: awaitController()
        val action = params.string("action")?.trim()?.lowercase() ?: return@withLock hardHandBack(
            PhoneUsePolicyDecision(PhoneUsePolicyTier.UNKNOWN),
        )
        if (action == "screenshot") return@withLock screenshot(controller, params)

        // Approval is tied to the immutable screen returned by the preceding observe. The
        // freshness check below never calls captureScreen, so it cannot replace lastScreen or
        // the service's node list with a different index mapping before the approved action.
        val observedScreen = if (action == "observe") capture(controller) else lastScreen
        val requestDecision = classifyPhoneUseRequest(params, observedScreen)
        if (requestDecision.mustHandBack) {
            if (observedScreen == null && actionDecision.needsHostApproval) {
                return@withLock handBackForStaleObservation(action)
            }
            return@withLock hardHandBack(requestDecision, action, controller)
        }
        if (requestDecision.needsHostApproval) {
            // Auto also reaches execute, possibly after an earlier observe in the same batch.
            // Neither a safe screen nor a successful preflight constitutes user approval.
            params.validateTarget(observedScreen)
            if (!approval.isApproved(observation.id)) {
                return@withLock handBackForStaleObservation(action)
            }
        }
        when (action) {
            "list_apps" -> text(
                controller.listApps()
                    .joinToString("\n") { "${it.label} (${it.packageName})" }
            )

            "open_app" -> {
                val app = resolveApp(controller, params.string("app") ?: error("app is required"))
                if (observedScreen != null && !controller.isSnapshotCurrent(observedScreen)) {
                    return@withLock handBackForStaleObservation(action)
                }
                check(controller.openApp(app.packageName)) { "Failed to open ${app.label}" }
                delay(OPEN_APP_SETTLE_MS)
                controller.awaitUiIdle(SETTLE_QUIET_MS, SETTLE_MAX_EXTRA_MS)
                text("Opened ${app.label}.\n" + describeCurrent(controller))
            }

            "wait" -> {
                delay(((params.number("seconds") ?: 2.0).coerceIn(0.5, 10.0) * 1000).toLong())
                controller.awaitUiIdle(SETTLE_QUIET_MS, SETTLE_MAX_EXTRA_MS)
                text("Waited ${params.number("seconds")?.coerceIn(0.5, 10.0) ?: 2.0} seconds.")
            }

            "press" -> {
                val key = params.string("key")?.let { name -> PhoneKey.entries.find { it.name.equals(name, true) } }
                    ?: error("key must be one of ${PhoneKey.entries.joinToString { it.name.lowercase() }}")
                act(controller, "press ${key.name.lowercase()}") { controller.pressKey(key) }
            }

            "observe" -> {
                text(describe(checkNotNull(observedScreen)))
            }

            "tap", "long_press" -> {
                val screen = checkNotNull(observedScreen)
                val (x, y) = targetPoint(screen, params)
                val duration = if (action == "tap") TAP_MS else LONG_PRESS_MS
                act(controller, action) { controller.gesture(x, y, x, y, duration) }
            }

            "swipe" -> {
                val screen = checkNotNull(observedScreen)
                val (fromX, fromY) = targetPoint(screen, params)
                val toX = screen.gridToX(params.number("to_x") ?: error("to_x is required"))
                val toY = screen.gridToY(params.number("to_y") ?: error("to_y is required"))
                act(controller, action) { controller.gesture(fromX, fromY, toX, toY, SWIPE_MS) }
            }

            "scroll" -> {
                val screen = checkNotNull(observedScreen)
                val area = params.int("element")?.let { screen.element(it) }
                val left = area?.left ?: 0
                val top = area?.top ?: 0
                val width = area?.let { it.right - it.left } ?: screen.width
                val height = area?.let { it.bottom - it.top } ?: screen.height
                val centerX = left + width / 2f
                val centerY = top + height / 2f
                // 手指移动方向和内容滚动方向相反；只滑中间一段，避开屏幕边缘的系统手势
                val dx = width * 0.3f
                val dy = height * 0.3f
                val (fromX, fromY, toX, toY) = when (params.string("direction") ?: "down") {
                    "down" -> listOf(centerX, centerY + dy, centerX, centerY - dy)
                    "up" -> listOf(centerX, centerY - dy, centerX, centerY + dy)
                    "right" -> listOf(centerX + dx, centerY, centerX - dx, centerY)
                    "left" -> listOf(centerX - dx, centerY, centerX + dx, centerY)
                    else -> error("direction must be one of up, down, left, right")
                }
                act(controller, action) { controller.gesture(fromX, fromY, toX, toY, SWIPE_MS) }
            }

            "type" -> {
                val input = params.string("text") ?: error("text is required")
                val screen = checkNotNull(observedScreen)
                val element = params.int("element")?.let(screen::element)
                    ?: screen.elements.singleOrNull { it.focused && it.editable && !it.covered }
                    ?: return@withLock handBackForStaleObservation(action)
                act(controller, action) {
                    controller.setText(screen, element.index, input) &&
                        (params.boolean("submit") != true || controller.pressKey(PhoneKey.ENTER))
                }
            }

            "click", "long_click", "scroll_forward", "scroll_backward", "expand", "collapse", "select", "dismiss" -> {
                val index = params.int("element") ?: error("element is required for $action")
                val screen = checkNotNull(observedScreen)
                val element = screen.element(index)
                if (!controller.isSnapshotCurrent(screen)) return@withLock handBackForStaleObservation(action)
                val nodeAction = PhoneNodeAction.entries.first { it.name.equals(action, ignoreCase = true) }
                if (controller.nodeAction(screen, index, nodeAction)) {
                    // 有些应用执行节点动作后界面异步变化，短等一下再抓界面
                    settleAndDescribe(controller, action)
                } else if (action == "click" || action == "long_click") {
                    val x = (element.left + element.right) / 2f
                    val y = (element.top + element.bottom) / 2f
                    val duration = if (action == "click") TAP_MS else LONG_PRESS_MS
                    act(controller, "$action (touch fallback)") { controller.gesture(x, y, x, y, duration) }
                } else {
                    text(
                        "$action failed: element $index (${element.className}) did not accept the accessibility action. " +
                            "Try 'scroll'/'swipe' or pick another element.\n" + describeCurrent(controller)
                    )
                }
            }

            "zoom_in", "zoom_out" -> {
                val screen = checkNotNull(observedScreen)
                val (centerX, centerY) = screen.focusPoint(params)
                val small = minOf(screen.width, screen.height) * 0.08f
                val large = minOf(screen.width, screen.height) * 0.22f
                val (startRadius, endRadius) = if (action == "zoom_in") small to large else large to small
                val maxX = screen.width.toFloat()
                val cy = centerY.coerceIn(0f, screen.height.toFloat())
                fun finger(sign: Float) = PhoneStroke(
                    points = listOf(
                        PhonePoint((centerX + sign * startRadius).coerceIn(0f, maxX), cy),
                        PhonePoint((centerX + sign * endRadius).coerceIn(0f, maxX), cy),
                    ),
                    durationMs = ZOOM_MS,
                )
                val segments = listOf(PhoneGestureSegment(listOf(finger(-1f), finger(1f))))
                act(controller, action) { controller.strokeGesture(segments) }
            }

            "drag" -> {
                val screen = checkNotNull(observedScreen)
                val (fromX, fromY) = targetPoint(screen, params)
                val toX = screen.gridToX(params.number("to_x") ?: error("to_x is required"))
                val toY = screen.gridToY(params.number("to_y") ?: error("to_y is required"))
                val holdMs = (params.number("hold_ms") ?: DRAG_HOLD_MS.toDouble()).coerceIn(100.0, 3000.0).toLong()
                val segments = listOf(
                    PhoneGestureSegment(listOf(PhoneStroke(listOf(PhonePoint(fromX, fromY)), holdMs))),
                    PhoneGestureSegment(listOf(PhoneStroke(listOf(PhonePoint(toX, toY)), DRAG_MOVE_MS))),
                )
                act(controller, action) { controller.strokeGesture(segments) }
            }

            "gesture" -> {
                val screen = checkNotNull(observedScreen)
                val segments = parseGestureSegments(params, screen)
                act(controller, action) { controller.strokeGesture(segments) }
            }

            else -> error("unknown action: $action, must be one of $ACTIONS")
        }
    }

    private suspend fun screenshot(controller: PhoneController, params: JsonObject): List<UIMessagePart> {
        val (screen, bytes) = hidingOverlays {
            // Inspect once after the overlay is gone. Do not replace a prior observation.
            val sequence = controller.uiChangeSequence ?: return handBackForStaleObservation("screenshot")
            val previous = lastScreen
            val current = previous ?: capture(controller)
            val decision = classifyPhoneUseRequest(params, current)
            if (decision.mustHandBack) return hardHandBack(decision, "screenshot", controller)
            if (previous != null && !controller.isSnapshotCurrent(previous)) {
                return handBackForStaleObservation("screenshot")
            }
            // Android may delay or retry the capture. Discard the bytes before storage or OCR
            // if even a temporary window appeared, or the observation is no longer current.
            val jpeg = controller.screenshot(SCREENSHOT_MAX_SIDE)
            if (!controller.isSnapshotCurrent(current) || controller.uiChangeSequence != sequence ||
                manager.controller.value !== controller || !isFloatingWindowOn()
            ) {
                return handBackForStaleObservation("screenshot")
            }
            current to jpeg
        }
        val ocrMode = params.string("ocr")?.trim()?.lowercase() ?: "auto"
        return coroutineScope {
            // 截图保存与本地 OCR 并行，OCR 失败/超时只降级为纯图片
            val savedUrl = async(Dispatchers.IO) { saveScreenshot(bytes) }
            val ocrResult = if (ocrMode == "off") {
                null
            } else {
                async(Dispatchers.Default) {
                    runCatching {
                        OnDeviceOcr.recognizeJpeg(
                            bytes = bytes,
                            maxChars = SCREENSHOT_OCR_MAX_CHARS,
                            timeoutMs = SCREENSHOT_OCR_TIMEOUT_MS,
                        )
                    }.getOrNull()
                }
            }
            val parts = mutableListOf<UIMessagePart>(
                UIMessagePart.Image(url = savedUrl.await()),
                UIMessagePart.Text(
                    "Screenshot of ${screen.appName()}. Locate points on a $GRID x $GRID grid: " +
                        "x = horizontal position / image width * $GRID, y = vertical position / image height * $GRID."
                ),
            )
            val ocr = ocrResult?.await()
            parts += UIMessagePart.Text(formatScreenshotOcrPart(ocrMode, ocr))
            parts
        }
    }

    /** 执行一个会改变界面的动作，返回执行后的新界面 */
    private suspend fun act(
        controller: PhoneController,
        name: String,
        block: suspend () -> Boolean,
    ): List<UIMessagePart> {
        // The overlay delay and a failed node action can both change the target.
        // Validate immediately before dispatch, including for coordinate fallbacks.
        val screen = lastScreen ?: return handBackForStaleObservation(name)
        val done = hidingOverlays {
            if (controller.isSnapshotCurrent(screen)) block() else null
        } ?: return handBackForStaleObservation(name)
        if (!done) {
            return text("$name failed: the system rejected it. Observe the screen and try another way.")
        }
        return settleAndDescribe(controller, name)
    }

    /** 动作成功后等界面稳定，返回带新界面的结果 */
    private suspend fun settleAndDescribe(controller: PhoneController, name: String): List<UIMessagePart> {
        delay(SETTLE_MS)
        controller.awaitUiIdle(SETTLE_QUIET_MS, SETTLE_MAX_EXTRA_MS)
        return text("$name done.\n" + describeCurrent(controller))
    }

    private suspend inline fun <T> hidingOverlays(block: () -> T): T =
        manager.acquireActingLease().use {
            delay(OVERLAY_HIDE_MS)
            block()
        }

    private suspend fun capture(controller: PhoneController): PhoneScreen =
        controller.captureScreen().also {
            observation = Observation(it)
        }

    /** 读取并描述当前界面 */
    private suspend fun describeCurrent(controller: PhoneController): String {
        val screen = capture(controller)
        return describe(screen)
    }

    private fun targetPoint(screen: PhoneScreen, params: JsonObject): Pair<Float, Float> {
        params.int("element")?.let { index ->
            val element = screen.element(index)
            return (element.left + element.right) / 2f to (element.top + element.bottom) / 2f
        }
        val x = params.number("x") ?: error("element or x,y is required")
        val y = params.number("y") ?: error("element or x,y is required")
        return screen.gridToX(x) to screen.gridToY(y)
    }

    private fun resolveApp(controller: PhoneController, query: String) = controller.listApps().let { apps ->
        apps.find { it.packageName == query }
            ?: apps.find { it.label.equals(query, ignoreCase = true) }
            ?: apps.find { it.label.contains(query, ignoreCase = true) }
            ?: error("App not found: $query. Use list_apps to see installed apps.")
    }
}

private fun text(text: String) = listOf(UIMessagePart.Text(text))

/** Pure checks shared by preflight and execution. Irrelevant element arguments are ignored. */
private fun JsonObject.validateTarget(screen: PhoneScreen?) {
    val action = string("action")?.trim()?.lowercase()
    when (action) {
        "open_app" -> return require(!string("app").isNullOrBlank()) { "app is required" }
        "press" -> return require(PhoneKey.entries.any { it.name.equals(string("key"), true) }) { "Unknown key" }
        "gesture" -> return require(!array("segments").isNullOrEmpty()) { "segments are required" }
    }
    val observed = checkNotNull(screen)
    val target = if ("element" in this) {
        val index = requireNotNull(int("element")) { "Invalid element" }
        require(number("element") == index.toDouble()) { "Invalid element" }
        observed.element(index)
    } else {
        null
    }
    when (action) {
        "type" -> {
            require(string("text") != null) { "text is required" }
            val field = target ?: observed.elements.singleOrNull { it.focused && it.editable && !it.covered }
            require(field?.editable == true) { "Observe the screen again and select an input field." }
        }
        "tap", "long_press", "swipe", "drag" -> {
            require(target != null || number("x") != null && number("y") != null) { "element or x,y is required" }
            if (action == "swipe" || action == "drag") {
                require(number("to_x") != null && number("to_y") != null) { "to_x and to_y are required" }
            }
        }
        "zoom_in", "zoom_out", "scroll" -> Unit
        else -> require(target != null) { "element is required for $action" }
    }
}

/**
 * 动作按下标取元素都走这里。被盖住的文字不接受：手势会落到盖在上面的视图，
 * 节点动作会转给它的可点击祖先，那个祖先可能正压在弹层背后，而系统执行节点动作时不检查遮挡
 */
private fun PhoneScreen.element(index: Int): PhoneElement {
    val element = elements.getOrNull(index)
        ?: error("Element $index is not in the latest element list. Observe the screen again.")
    if (!element.covered) return element
    val (x, y) = gridCenter(element)
    error(
        "Element $index is covered by another view in the same window, so nothing was done. " +
            "Use the element on top of it. Only tap, long_press, swipe, drag, zoom_in and zoom_out can also " +
            "act on that spot directly: omit 'element' and pass x=$x, y=$y."
    )
}

private fun PhoneScreen.gridCenter(element: PhoneElement): Pair<Int, Int> =
    (element.left + element.right) / 2 * GRID / width.coerceAtLeast(1) to
        (element.top + element.bottom) / 2 * GRID / height.coerceAtLeast(1)

/** 缩放等手势的落点：'element' 的中心，或网格 'x','y'，都没给时用屏幕中心 */
private fun PhoneScreen.focusPoint(params: JsonObject): Pair<Float, Float> {
    params.int("element")?.let { index ->
        val element = element(index)
        return (element.left + element.right) / 2f to (element.top + element.bottom) / 2f
    }
    val x = params.number("x")
    val y = params.number("y")
    if (x == null && y == null) return width / 2f to height / 2f
    if (x == null || y == null) error("x and y must be given together")
    return gridToX(x) to gridToY(y)
}

/** 解析 gesture 动作的 segments：每段手指数量相同，第一段每根手指至少一个点，后续段空数组表示停住不动 */
private fun parseGestureSegments(params: JsonObject, screen: PhoneScreen): List<PhoneGestureSegment> {
    val rawSegments = params.array("segments") ?: error("segments is required for gesture")
    require(rawSegments.isNotEmpty()) { "segments must not be empty" }
    require(rawSegments.size <= MAX_GESTURE_SEGMENTS) { "Too many segments (max $MAX_GESTURE_SEGMENTS)" }
    val segments = rawSegments.mapIndexed { segIndex, rawSegment ->
        val segment = rawSegment as? JsonObject
            ?: error("Segment $segIndex must be an object like {\"duration_ms\":400,\"strokes\":[...]}")
        val durationMs = (segment.number("duration_ms") ?: DEFAULT_GESTURE_DURATION_MS)
            .coerceIn(10.0, 10_000.0).toLong()
        val rawStrokes = segment.array("strokes") ?: error("Segment $segIndex needs 'strokes'")
        val strokes = rawStrokes.mapIndexed { strokeIndex, rawStroke ->
            val rawPoints = rawStroke as? JsonArray
                ?: error("Segment $segIndex stroke $strokeIndex must be a list of [x,y] points")
            require(rawPoints.size <= MAX_GESTURE_POINTS_PER_STROKE) {
                "Segment $segIndex stroke $strokeIndex has too many points (max $MAX_GESTURE_POINTS_PER_STROKE)"
            }
            val points = rawPoints.mapIndexed { pointIndex, rawPoint ->
                val pair = rawPoint as? JsonArray
                    ?: error("Segment $segIndex stroke $strokeIndex point $pointIndex must be [x,y]")
                if (pair.size != 2) error("Segment $segIndex stroke $strokeIndex point $pointIndex must be [x,y]")
                val x = pair[0].gridNumber(segIndex, strokeIndex, pointIndex)
                val y = pair[1].gridNumber(segIndex, strokeIndex, pointIndex)
                PhonePoint(screen.gridToX(x), screen.gridToY(y))
            }
            PhoneStroke(points = points, durationMs = durationMs)
        }
        PhoneGestureSegment(strokes)
    }
    val fingers = segments.first().strokes.size
    require(fingers in 1..MAX_GESTURE_FINGERS) { "gesture needs 1-$MAX_GESTURE_FINGERS strokes per segment" }
    require(segments.all { it.strokes.size == fingers }) { "Every segment must have the same number of strokes" }
    require(segments.first().strokes.all { it.points.isNotEmpty() }) {
        "The first segment needs at least one point in every stroke"
    }
    return segments
}

private fun JsonElement.gridNumber(seg: Int, stroke: Int, point: Int): Double =
    (this as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
        ?: error("Segment $seg stroke $stroke point $point needs numeric coordinates")

// 模型有时把数组也写成 JSON 字符串，两种都接受
private fun JsonObject.array(key: String): JsonArray? {
    val element = this[key] ?: return null
    if (element is JsonArray) return element
    val content = (element as? JsonPrimitive)?.contentOrNull ?: return null
    return runCatching { Json.parseToJsonElement(content) as? JsonArray }.getOrNull()
}

private fun PhoneScreen.gridToX(value: Double) = (value.coerceIn(0.0, GRID.toDouble()) / GRID * width).toFloat()

private fun PhoneScreen.gridToY(value: Double) = (value.coerceIn(0.0, GRID.toDouble()) / GRID * height).toFloat()

private fun PhoneScreen.appName() = when {
    packageName == null -> "unknown app"
    appLabel != null -> "$appLabel ($packageName)"
    else -> packageName
}

internal fun describe(screen: PhoneScreen): String = buildString {
    // This also protects the implicit observation returned by open_app and every action.
    // Missing nodes may include the label identifying a password or OTP field. In a partial
    // tree, expose only control structure, never app-supplied text, IDs or field values.
    val policy = classifyPhoneUseScreen(screen)
    if (screen.incomplete) {
        append("Incomplete observation (read-only, text redacted). ")
        if (screen.truncated) append("The element list was truncated. ")
        if (screen.omittedCoveredCount > 0) {
            append("${screen.omittedCoveredCount} element(s) were omitted because they look covered. ")
        }
        appendLine("Screenshots and actions are blocked until a complete, safe observation.")
        if (screen.keyboardVisible) appendLine("Keyboard: visible")
    }
    if (policy.tier == PhoneUsePolicyTier.HAND_BACK) {
        append("Sensitive screen. Contents redacted. Ask the user to complete this step privately.")
        return@buildString
    }
    if (screen.incomplete) {
        appendLine("Elements (visible structure only):")
        for (element in screen.elements) {
            if (element.covered) continue
            append("[${element.index}]")
            if (element.clickable) append(" clickable")
            if (element.editable) append(" editable")
            if (element.scrollable) append(" scrollable")
            if (element.focused) append(" focused")
            val (x, y) = screen.gridCenter(element)
            appendLine(" @($x,$y)")
        }
        return@buildString
    }
    if (policy.mustHandBack) {
        append("Unknown screen. Contents redacted.")
        return@buildString
    }
    appendLine("App: ${screen.appName()}")
    if (screen.keyboardVisible) appendLine("Keyboard: visible")
    // r37 A11Y-4: 多窗口/遮罩时给出窗口层级，避免把被遮住的下层窗口元素当成可点击
    val multiWindow = screen.windows.size > 1
    if (screen.windows.isNotEmpty() && (multiWindow || screen.overlay)) {
        append("Windows (top to bottom): ")
        screen.windows.forEachIndexed { i, layer ->
            if (i > 0) append("; ")
            append("[${layer.z}] ${layer.window.packageName ?: "unknown"} ")
            append("${PhoneLayerPolicy.typeName(layer.window.type)} layer=${layer.window.layer}")
            if (layer.window.focused) append(" focused")
            if (layer.window.active) append(" active")
            if (layer.window.touchOutside) append(" touch_outside")
            if (layer.covered) append(" COVERED(by ${layer.coveredBy})")
        }
        appendLine()
    }
    if (screen.overlay) {
        val reason = screen.overlayReason ?: "mask"
        appendLine(
            "Overlay($reason): covered elements are omitted, except plain text covered inside its own window, " +
                "which is marked covered; z= is paint order inside the window."
        )
    }
    if (screen.elements.isEmpty()) {
        append("No elements found. The screen may still be loading (wait), or needs a screenshot.")
        return@buildString
    }
    appendLine("Elements as [index] type \"label\" (or #resource-id when unlabeled) flags @(x,y):")
    screen.elements.forEach { element ->
        append("[${element.index}] ")
        if (multiWindow && element.window != null) append("w=${element.window} ")
        if (screen.overlay && element.paintOrder != null) append("z=${element.paintOrder} ")
        append(element.className)
        if (element.label.isNotEmpty()) {
            append(" \"${element.label}\"")
        } else {
            // 没有文字的图标按钮只剩资源 ID 能说明用途；有文字时不带，省些篇幅
            element.resourceId?.let { append(" #$it") }
        }
        if (element.covered) append(" covered")
        if (element.clickable) append(" clickable")
        if (element.editable) append(" editable")
        if (element.password) append(" password")
        element.inputType?.takeIf { it != "password" || !element.password }?.let { append(" input=$it") }
        element.maxLength?.let { append(" maxlen=$it") }
        if (element.scrollable) append(" scrollable")
        element.checked?.let { append(if (it) " checked" else " unchecked") }
        if (element.selected) append(" selected")
        if (element.focused) append(" focused")
        if (!element.enabled) append(" disabled")
        element.stateDescription?.let { append(" state=\"${it.oneLine()}\"") }
        element.error?.let { append(" error=\"${it.oneLine()}\"") }
        element.range?.let { range ->
            append(" range=${formatNumber(range.current)}/${formatNumber(range.min)}-${formatNumber(range.max)}")
        }
        element.collection?.let { collection ->
            if (collection.itemCount > 0 || collection.columnCount > 0) {
                append(" items=${collection.itemCount}")
                if (collection.columnCount > 0) append(" cols=${collection.columnCount}")
            }
        }
        element.collectionItem?.let { item ->
            append(" row=${item.row} col=${item.column}")
            if (item.rowSpan > 1 || item.columnSpan > 1) append(" span=${item.rowSpan}x${item.columnSpan}")
            if (item.heading) append(" heading")
        }
        val extraActions = element.actions.filter { it in EXTRA_NODE_ACTIONS }
        if (extraActions.isNotEmpty()) append(" actions=${extraActions.joinToString(",")}")
        val (x, y) = screen.gridCenter(element)
        appendLine(" @($x,$y)")
    }
}.trimEnd()

private fun String.oneLine(): String =
    replace('\n', ' ').trim().let { if (it.length > 40) it.take(40) + "…" else it }

private fun formatNumber(value: Float): String =
    if (value == value.toInt().toFloat()) value.toInt().toString() else value.toString()

// 模型有时把数字写成字符串，按内容解析
private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.number(key: String) = string(key)?.toDoubleOrNull()

private fun JsonObject.int(key: String) = number(key)?.toInt()

private fun JsonObject.boolean(key: String) = string(key)?.toBooleanStrictOrNull()
