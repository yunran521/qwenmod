package me.rerere.rikkahub.phoneuse

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import androidx.core.graphics.scale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.service.ScreenPeekNotifier
import me.rerere.rikkahub.service.VolumeChordWatcher
import org.koin.android.ext.android.inject
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val TAG = "PhoneUseService"
private const val MAX_ELEMENTS = 150
private const val MAX_LABEL_CHARS = 80

// GestureDescription 一次手势最多允许 10 根手指
private const val MAX_GESTURE_FINGERS = 10

// 节点自己不接受动作时最多往上找几层父节点
private const val NODE_ACTION_ANCESTOR_DEPTH = 4
private const val UI_IDLE_POLL_MS = 80L

// 没有自己文字的可点击容器，用里面的前几段文字当名字
private const val MAX_LABEL_PARTS = 3
private const val SCREENSHOT_RETRY_DELAY_MS = 1000L
private const val JPEG_QUALITY = 80

/**
 * Phone Use 的执行端：用户在系统无障碍设置里开启后，把自己登记到 [PhoneUseManager]。
 * 收到窗口和内容变化事件只记下最后变动时间，用来判断界面是否还在变化；读取窗口、派发手势仍只在工具调用时进行。
 */
class PhoneUseAccessibilityService : AccessibilityService(), PhoneController {
    private val manager: PhoneUseManager by inject()
    private val indicator by lazy { GestureIndicator(this) }

    private data class Observation(val screen: PhoneScreen, val nodes: List<AccessibilityNodeInfo>)

    private val observationLock = Any()
    private var observation: Observation? = null

    private fun replaceObservation(next: Observation?) {
        val previous = synchronized(observationLock) { observation.also { observation = next } }
        previous?.nodes?.forEach(::recycleQuietly)
    }

    // 最近一次来自别家应用的界面变化时间（uptimeMillis），用来等界面稳定
    @Volatile
    private var lastUiEventAt: Long = 0L

    @Volatile
    override var uiChangeSequence: Long = 0L
        private set

    override fun onServiceConnected() {
        Log.i(TAG, "onServiceConnected")
        manager.attach(this)
        // MOD r14: 无障碍连上后挂出通知栏读屏快捷入口（用户没主动隐藏时）
        runCatching {
            if (isPhoneUseCheckedInSystem(applicationContext)) {
                ScreenPeekNotifier.showQuickEntry(applicationContext)
            }
        }.onFailure { Log.w(TAG, "show quick peek entry failed", it) }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        manager.detach(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        manager.detach(this)
        indicator.dismiss()
        // r13: 释放持有的无障碍节点
        replaceObservation(null)
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun recycleQuietly(node: AccessibilityNodeInfo) {
        runCatching { node.recycle() }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        // 自己的窗口（悬浮窗、界面）引起的变化不算
        val pkg = event.packageName?.toString()
        if (pkg == packageName) return
        uiChangeSequence++
        if (pkg == null) return
        lastUiEventAt = SystemClock.uptimeMillis()
        if (me.rerere.rikkahub.skill.SkillRecorder.isRecording()) {
            me.rerere.rikkahub.skill.SkillRecorder.onAccessibilityEvent(event, applicationContext)
        }
    }

    override suspend fun awaitUiIdle(quietMs: Long, timeoutMs: Long): Boolean {
        return withContext(Dispatchers.Default) {
            val deadline = SystemClock.uptimeMillis() + timeoutMs
            var quiet = false
            while (true) {
                val now = SystemClock.uptimeMillis()
                val last = lastUiEventAt
                if (last == 0L || now - last >= quietMs) {
                    quiet = true
                    break
                }
                if (now >= deadline) break
                delay(minOf(UI_IDLE_POLL_MS, deadline - now).coerceAtLeast(1L))
            }
            quiet
        }
    }

    override fun onInterrupt() {}

    // MOD r18.6: 组合键小窗的无障碍兜底；只旁路喂给监听器，不消费音量键，系统音量调节照常
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                    VolumeChordWatcher.onKey(event.keyCode, down = true)
                }
                KeyEvent.ACTION_UP -> VolumeChordWatcher.onKey(event.keyCode, down = false)
            }
        }
        return super.onKeyEvent(event)
    }

    // ---- 读取屏幕 ----

    override fun visiblePackages(): Set<String> {
        val targets = targetWindows()
        return targets.mapNotNullTo(mutableSetOf()) { it.packageName }.also {
            targets.forEach { w -> recycleQuietly(w.root) }
        }
    }

    private data class WindowRoot(
        val windowId: Int,
        val layer: Int,
        val type: Int,
        val title: String,
        val focused: Boolean,
        val active: Boolean,
        val bounds: PhoneBounds,
        val packageName: String?,
        val root: AccessibilityNodeInfo,
    ) {
        fun snapshot(touchOutside: Boolean) = PhoneWindowSnapshot(
            id = windowId,
            type = type,
            layer = layer,
            packageName = packageName,
            title = title,
            focused = focused,
            active = active,
            bounds = bounds,
            touchOutside = touchOutside,
        )
    }

    private data class RawCandidate(
        val node: AccessibilityNodeInfo,
        val element: PhoneElement,
        /** 判断遮挡用的位置信息，windowIndex 是 targetWindows 排序后的下标，与 computeLayers 返回的 z 对应 */
        val area: PhonePaintNode,
    )

    /**
     * r37.1 A11Y-6: 系统给了 CollectionInfo 就用；B 站等 App 的 RecyclerView 不设 CollectionInfo 时，
     * 对可滚动容器按可见直接子节点的 bounds 推断 itemCount/列数，避免字段整体消失。
     */
    private fun collectionInfoOf(node: AccessibilityNodeInfo): PhoneCollectionInfo? {
        node.collectionInfo?.let { info ->
            if (info.rowCount > 0 || info.columnCount > 0) {
                // RecyclerView GridLayoutManager 的 rowCount 实际是 itemCount，按 itemCount 语义上报
                return PhoneCollectionInfo(info.rowCount, info.columnCount, info.isHierarchical)
            }
        }
        if (!node.isScrollable) return null
        val childBounds = ArrayList<PhoneBounds>()
        for (i in 0 until node.childCount) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            try {
                if (!child.isVisibleToUser) continue
                val r = Rect().also(child::getBoundsInScreen)
                if (r.width() > 0 && r.height() > 0) {
                    childBounds += PhoneBounds(r.left, r.top, r.right, r.bottom)
                }
            } finally {
                recycleQuietly(child)
            }
        }
        return PhoneCollectionPolicy.infer(childBounds)
    }

    private fun targetWindows(): List<WindowRoot> {
        val result = mutableListOf<WindowRoot>()
        for (w in windows) {
            val type = w.type
            if (type != AccessibilityWindowInfo.TYPE_APPLICATION &&
                !(type == AccessibilityWindowInfo.TYPE_SYSTEM && w.isFocused)
            ) {
                continue
            }
            val root = runCatching { w.root }.getOrNull() ?: continue
            val pkg = root.packageName?.toString()
            if (pkg == packageName) {
                recycleQuietly(root)
                continue
            }
            val rect = Rect().also(w::getBoundsInScreen)
            result += WindowRoot(
                windowId = w.id,
                layer = runCatching { w.layer }.getOrDefault(0),
                type = type,
                title = runCatching { w.title?.toString() }.getOrNull().orEmpty(),
                focused = runCatching { w.isFocused }.getOrDefault(false),
                active = runCatching { w.isActive }.getOrDefault(false),
                bounds = PhoneBounds(rect.left, rect.top, rect.right, rect.bottom),
                packageName = pkg,
                root = root,
            )
        }
        if (result.isEmpty()) {
            // 个别系统拿不到窗口列表，退回当前活动窗口
            val root = rootInActiveWindow
            val pkg = root?.packageName?.toString()
            if (root != null && pkg != packageName) {
                val rect = Rect().also(root::getBoundsInScreen)
                result += WindowRoot(
                    windowId = -1,
                    layer = 0,
                    type = AccessibilityWindowInfo.TYPE_APPLICATION,
                    title = "",
                    focused = true,
                    active = true,
                    bounds = PhoneBounds(rect.left, rect.top, rect.right, rect.bottom),
                    packageName = pkg,
                    root = root,
                )
            }
        }
        // 与 PhoneLayerPolicy.computeLayers 保持同一排序：layer 高的在上，同层按 id
        return result.sortedWith(compareByDescending<WindowRoot> { it.layer }.thenBy { it.windowId })
    }

    override suspend fun captureScreen(): PhoneScreen = withContext(Dispatchers.Default) {
        readScreen().also(::replaceObservation).screen
    }

    // A live check owns its temporary nodes and never publishes a new element index.
    private fun readScreen(): Observation {
        val size = screenSize()
        val screenBounds = Rect(0, 0, size.x, size.y)
        val targets = targetWindows()
        val touchOutside = BooleanArray(targets.size)
        val candidates = mutableListOf<RawCandidate>()
        val candidateNodes = Collections.newSetFromMap(IdentityHashMap<AccessibilityNodeInfo, Boolean>())
        val paintNodes = mutableListOf<PhonePaintNode>()
        val treeNodes = mutableListOf<PhoneTreeNode>()
        var visitSeq = 0
        var truncated = false

        fun visit(
            node: AccessibilityNodeInfo,
            absorbed: Boolean,
            windowIndex: Int,
            parentEnter: Int,
            childIndex: Int,
        ) {
            if (candidates.size >= MAX_ELEMENTS) {
                truncated = true
                return
            }
            val enter = visitSeq++
            val cls = node.className?.toString().orEmpty()
            treeNodes += PhoneTreeNode(enter, parentEnter, childIndex, node.drawingOrder, cls)
            val viewId = node.viewIdResourceName
            val visible = node.isVisibleToUser
            val nodeBounds = if (visible) Rect().also(node::getBoundsInScreen) else null
            val touch = visible && PhoneLayerPolicy.isTouchOutside(cls, viewId)
            if (touch) touchOutside[windowIndex] = true
            var childrenAbsorbed = absorbed
            val interactive = node.isClickable || node.isLongClickable || node.isEditable ||
                node.isScrollable || node.isCheckable
            // r41 #11: 只有可交互控件/遮罩才算表面；普通布局容器（childCount>0）不再当作遮罩，避免误判下方节点被盖
            val surface = interactive || touch
            if (nodeBounds != null) {
                val bounds = Rect(nodeBounds)
                var label = node.ownLabel()
                if (label.isEmpty() && node.isClickable) {
                    label = node.descendantLabels().joinToString(" ")
                    // 文字已经算进这个容器了，子节点里的纯文字不再单独列一遍
                    childrenAbsorbed = label.isNotEmpty()
                }
                val listed = interactive || (label.isNotEmpty() && !absorbed)
                if (listed && bounds.intersect(screenBounds)) {
                    val element = PhoneElement(
                        index = 0,
                        className = cls.substringAfterLast('.').ifEmpty { "View" },
                        label = label.clean(),
                        // 形如 com.example:id/btn_send，只留名字
                        resourceId = viewId?.substringAfterLast('/')?.takeIf { it.isNotBlank() },
                        left = bounds.left,
                        top = bounds.top,
                        right = bounds.right,
                        bottom = bounds.bottom,
                        clickable = node.isClickable,
                        editable = node.isEditable,
                        scrollable = node.isScrollable,
                        checked = if (node.isCheckable) node.isChecked else null,
                        focused = node.isEditable && node.isFocused,
                        enabled = node.isEnabled,
                        selected = node.isSelected,
                        focusable = node.isFocusable,
                        password = node.isPassword,
                        inputType = if (node.isEditable) inputTypeName(node.inputType) else null,
                        maxLength = if (node.isEditable) node.maxTextLength.takeIf { it > 0 } else null,
                        // r13: getStateDescription 是 API 30 新增的，低版本直接读会崩溃
                        stateDescription = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            @Suppress("NewApi")
                            node.stateDescription?.toString()?.takeIf { it.isNotBlank() }
                        } else {
                            null
                        },
                        error = node.error?.toString()?.takeIf { it.isNotBlank() },
                        range = node.rangeInfo?.let { info ->
                            PhoneRangeInfo(rangeTypeName(info.type), info.min, info.max, info.current)
                        },
                        collection = collectionInfoOf(node),
                        collectionItem = node.collectionItemInfo?.let { info ->
                            PhoneCollectionItemInfo(
                                row = info.rowIndex,
                                rowSpan = info.rowSpan,
                                column = info.columnIndex,
                                columnSpan = info.columnSpan,
                                heading = info.isHeading,
                            )
                        },
                        actions = node.actionList.mapNotNull { actionName(it.id) },
                    )
                    candidates += RawCandidate(
                        node = node,
                        element = element,
                        area = PhonePaintNode(
                            windowIndex = windowIndex,
                            enter = enter,
                            bounds = PhoneBounds(bounds.left, bounds.top, bounds.right, bounds.bottom),
                            surface = surface,
                        ),
                    )
                    candidateNodes += node
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { child ->
                    visit(child, childrenAbsorbed, windowIndex, enter, i)
                    if (child !in candidateNodes) recycleQuietly(child)
                }
            }
            if (nodeBounds != null && nodeBounds.width() > 0 && nodeBounds.height() > 0) {
                paintNodes += PhonePaintNode(
                    windowIndex = windowIndex,
                    enter = enter,
                    bounds = PhoneBounds(nodeBounds.left, nodeBounds.top, nodeBounds.right, nodeBounds.bottom),
                    surface = surface,
                )
            }
        }
        targets.forEachIndexed { index, target ->
            visit(target.root, absorbed = false, windowIndex = index, parentEnter = -1, childIndex = 0)
        }

        // r37 A11Y-4: 按 PhoneLayerPolicy.listingOf 过滤或标注被压住的元素，再重新连续编号（nodes 与 elements 一一对应）
        val snapshots = targets.mapIndexed { idx, w -> w.snapshot(touchOutside[idx]) }
        val layers = PhoneLayerPolicy.computeLayers(snapshots)
        val paintOrder = PhonePaintOrder(treeNodes)
        val elements = mutableListOf<PhoneElement>()
        val collected = mutableListOf<AccessibilityNodeInfo>()
        val kept = Collections.newSetFromMap(IdentityHashMap<AccessibilityNodeInfo, Boolean>())
        var hasViewOverlap = false
        var omittedCovered = 0
        for (c in candidates) {
            val listing = PhoneLayerPolicy.listingOf(c.area, layers, paintNodes, paintOrder)
            if (listing == PhoneListing.COVERED_TEXT || listing == PhoneListing.HIDDEN_BY_VIEW) hasViewOverlap = true
            if (listing == PhoneListing.HIDDEN_BY_VIEW || listing == PhoneListing.HIDDEN_BY_WINDOW) {
                omittedCovered++
                recycleQuietly(c.node)
                continue
            }
            val layer = layers[c.area.windowIndex]
            elements += c.element.copy(
                index = elements.size,
                window = layer.z,
                layer = layer.window.layer,
                paintOrder = paintOrder.rankOf(c.area.enter),
                covered = listing == PhoneListing.COVERED_TEXT,
            )
            collected += c.node
            kept += c.node
        }
        // 未被列为元素的 root 释放；被过滤的候选节点已在上面释放（重复 recycle 安全）
        targets.forEach { w -> if (w.root !in kept) recycleQuietly(w.root) }
        val topPackage = layers.firstOrNull()?.window?.packageName
        val packages = layers.mapNotNullTo(mutableSetOf()) { it.window.packageName }
        val hasTouchOutside = layers.any { it.window.touchOutside }
        val overlayReason = buildList {
            if (hasTouchOutside) add("touch_outside")
            if (hasViewOverlap) add("view_overlap")
        }.joinToString("+").takeIf { it.isNotEmpty() }
        val screen = PhoneScreen(
            packageName = topPackage,
            appLabel = topPackage?.let(::appLabel),
            packages = packages,
            width = size.x,
            height = size.y,
            keyboardVisible = windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD },
            elements = elements,
            truncated = truncated,
            windows = layers,
            overlay = overlayReason != null,
            overlayReason = overlayReason,
            omittedCoveredCount = omittedCovered,
        )
        return Observation(screen, collected)
    }

    override suspend fun isSnapshotCurrent(snapshot: PhoneScreen): Boolean = withContext(Dispatchers.Default) {
        val live = readScreen()
        try {
            // Compare the full visible tree (including added nodes, focus, bounds and password
            // flags) and Android's source/window node identities, even for identical-looking rows.
            synchronized(observationLock) {
                val observed = observation ?: return@synchronized false
                observed.screen === snapshot && live.screen == snapshot && observed.nodes == live.nodes
            }
        } finally {
            live.nodes.forEach(::recycleQuietly)
        }
    }

    // A concurrent observer can replace and recycle the node list after the freshness check.
    // Pin a copy under the same lock, never resolve an old index against the replacement.
    @Suppress("DEPRECATION")
    private inline fun withObservedNode(
        snapshot: PhoneScreen,
        index: Int,
        block: (AccessibilityNodeInfo) -> Boolean,
    ): Boolean {
        val node = synchronized(observationLock) {
            val current = observation ?: return false
            if (current.screen !== snapshot) return false
            AccessibilityNodeInfo.obtain(current.nodes.getOrNull(index) ?: return false)
        }
        return try {
            block(node)
        } finally {
            recycleQuietly(node)
        }
    }

    private fun AccessibilityNodeInfo.ownLabel(): String =
        text?.toString()?.takeIf { it.isNotBlank() }
            ?: contentDescription?.toString()?.takeIf { it.isNotBlank() }
            ?: hintText?.toString()?.takeIf { it.isNotBlank() }
            ?: ""

    private fun rangeTypeName(type: Int): String = when (type) {
        AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT -> "int"
        AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT -> "float"
        AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_PERCENT -> "percent"
        else -> "unknown"
    }

    private fun inputTypeName(inputType: Int): String? {
        val klass = inputType and InputType.TYPE_MASK_CLASS
        if (klass == InputType.TYPE_NULL) return null
        return when (klass) {
            InputType.TYPE_CLASS_TEXT -> when (inputType and InputType.TYPE_MASK_VARIATION) {
                InputType.TYPE_TEXT_VARIATION_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD -> "password"
                InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS -> "email"
                InputType.TYPE_TEXT_VARIATION_URI -> "uri"
                else -> if (inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0) "multiline" else "text"
            }
            InputType.TYPE_CLASS_NUMBER -> "number"
            InputType.TYPE_CLASS_PHONE -> "phone"
            InputType.TYPE_CLASS_DATETIME -> "datetime"
            else -> null
        }
    }

    private fun actionName(id: Int): String? {
        // ACTION_IME_ENTER 等是 API 30 才有的静态字段，低版本访问会 NoSuchFieldError，按系统版本分支
        val imeEnterId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            @Suppress("NewApi")
            AccessibilityAction.ACTION_IME_ENTER.id
        } else {
            Int.MIN_VALUE
        }
        return when (id) {
            AccessibilityAction.ACTION_CLICK.id -> "click"
            AccessibilityAction.ACTION_LONG_CLICK.id -> "long_click"
            AccessibilityAction.ACTION_SCROLL_FORWARD.id -> "scroll_forward"
            AccessibilityAction.ACTION_SCROLL_BACKWARD.id -> "scroll_backward"
            AccessibilityAction.ACTION_EXPAND.id -> "expand"
            AccessibilityAction.ACTION_COLLAPSE.id -> "collapse"
            AccessibilityAction.ACTION_SELECT.id -> "select"
            AccessibilityAction.ACTION_CLEAR_SELECTION.id -> "clear_selection"
            AccessibilityAction.ACTION_DISMISS.id -> "dismiss"
            AccessibilityAction.ACTION_SET_TEXT.id -> "set_text"
            imeEnterId -> "ime_enter"
            else -> null
        }
    }

    private fun AccessibilityNodeInfo.descendantLabels(): List<String> {
        val labels = mutableListOf<String>()
        fun collect(node: AccessibilityNodeInfo) {
            for (i in 0 until node.childCount) {
                if (labels.size >= MAX_LABEL_PARTS) return
                val child = node.getChild(i) ?: continue
                // 可点击的子节点自己会单独列出
                if (child.isClickable) {
                    recycleQuietly(child)
                    continue
                }
                child.ownLabel().takeIf { it.isNotEmpty() }?.let(labels::add)
                collect(child)
                recycleQuietly(child)
            }
        }
        collect(this)
        return labels
    }

    private fun String.clean() = replace('\n', ' ').trim().let {
        if (it.length > MAX_LABEL_CHARS) it.take(MAX_LABEL_CHARS) + "…" else it
    }

    private fun screenSize(): Point {
        val windowManager = getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            return Point(bounds.width(), bounds.height())
        }
        @Suppress("DEPRECATION")
        return Point().also { windowManager.defaultDisplay.getRealSize(it) }
    }

    private fun appLabel(packageName: String): String? = runCatching {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(packageName, 0)).toString()
    }.getOrNull()

    // ---- 截图 ----

    @SuppressLint("NewApi") // 下面 check() 已保证 Android 11+ 才会调用 takeScreenshot()
    override suspend fun screenshot(maxSide: Int): ByteArray {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) { "Screenshots need Android 11 or later." }
        val bitmap = try {
            takeScreenshot()
        } catch (e: ScreenshotIntervalException) {
            // 系统限制了两次截图的最小间隔
            delay(SCREENSHOT_RETRY_DELAY_MS)
            takeScreenshot()
        }
        // 一张全屏位图十几 MB，连续截图时等 GC 回收来不及，用完立刻释放
        return try {
            withContext(Dispatchers.Default) {
                val ratio = maxSide.toFloat() / maxOf(bitmap.width, bitmap.height)
                val scaled = if (ratio < 1f) {
                    bitmap.scale((bitmap.width * ratio).toInt(), (bitmap.height * ratio).toInt())
                } else {
                    bitmap
                }
                try {
                    ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
                        .toByteArray()
                } finally {
                    if (scaled !== bitmap) scaled.recycle()
                }
            }
        } finally {
            bitmap.recycle()
        }
    }

    private class ScreenshotIntervalException : IllegalStateException("Screenshot requested too frequently.")

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun takeScreenshot(): Bitmap = suspendCancellableCoroutine { continuation ->
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    // 硬件位图不能缩放和压缩，转成普通位图；硬件位图自己还引用着屏幕缓冲区，拷完就释放
                    val bitmap = screenshot.hardwareBuffer.use { buffer ->
                        val hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                        try {
                            hardware?.copy(Bitmap.Config.ARGB_8888, false)
                        } finally {
                            hardware?.recycle()
                        }
                    }
                    if (bitmap != null) {
                        continuation.resume(bitmap)
                    } else {
                        continuation.resumeWithException(IllegalStateException("Screenshot failed."))
                    }
                }

                override fun onFailure(errorCode: Int) {
                    continuation.resumeWithException(
                        if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                            ScreenshotIntervalException()
                        } else {
                            IllegalStateException("Screenshot failed (code $errorCode).")
                        }
                    )
                }
            },
        )
    }

    // ---- 操作 ----

    override suspend fun gesture(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long): Boolean {
        // 坐标不能为负；点击也补一段到原地的线，保证路径不为空
        val path = Path().apply {
            moveTo(fromX.coerceAtLeast(0f), fromY.coerceAtLeast(0f))
            lineTo(toX.coerceAtLeast(0f), toY.coerceAtLeast(0f))
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        // 效果和手势同时开始；覆盖层不接收触摸，不会挡住手势
        withContext(Dispatchers.Main) { indicator.show(fromX, fromY, toX, toY, durationMs) }
        return dispatchAndWait(gesture)
    }

    override suspend fun strokeGesture(segments: List<PhoneGestureSegment>): Boolean {
        if (segments.isEmpty()) return false
        val fingerCount = segments.first().strokes.size
        if (fingerCount <= 0 || fingerCount > MAX_GESTURE_FINGERS) return false
        if (segments.any { it.strokes.size != fingerCount }) return false
        if (segments.any { segment -> segment.strokes.any { it.durationMs <= 0 } }) return false
        if (segments.first().strokes.any { it.points.isEmpty() }) return false

        // 用第一根手指的起点和终点给用户看个大概轨迹
        val firstStart = segments.first().strokes.first().points.first()
        val firstEnd = segments.asReversed().firstNotNullOfOrNull {
            it.strokes.first().points.lastOrNull()
        } ?: firstStart
        val totalDuration = segments.sumOf { it.strokes.first().durationMs }
        return withContext(Dispatchers.Main) {
            indicator.show(firstStart.x, firstStart.y, firstEnd.x, firstEnd.y, totalDuration)
            suspendCancellableCoroutine { continuation ->
                // 在 onCompleted 回调里立刻派发下一段，手指保持按下状态继续走
                fun dispatch(
                    index: Int,
                    previousStrokes: List<GestureDescription.StrokeDescription>,
                    endpoints: List<PhonePoint>?,
                ) {
                    if (!continuation.isActive) return
                    val segment = segments[index]
                    val willContinue = index < segments.lastIndex
                    val nextEndpoints = ArrayList<PhonePoint>(fingerCount)
                    val strokes = segment.strokes.mapIndexed { finger, stroke ->
                        val previousEnd = endpoints?.get(finger)
                        val built = strokePath(stroke.points, previousEnd)
                        nextEndpoints += built.end
                        if (previousStrokes.isEmpty()) {
                            GestureDescription.StrokeDescription(built.path, 0, stroke.durationMs, willContinue)
                        } else {
                            previousStrokes[finger].continueStroke(built.path, 0, stroke.durationMs, willContinue)
                        }
                    }
                    val gesture = GestureDescription.Builder().apply {
                        strokes.forEach { addStroke(it) }
                    }.build()
                    val accepted = dispatchGesture(
                        gesture,
                        object : GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                val next = index + 1
                                if (next >= segments.size) {
                                    if (continuation.isActive) continuation.resume(true)
                                } else {
                                    dispatch(next, strokes, nextEndpoints)
                                }
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                if (continuation.isActive) continuation.resume(false)
                            }
                        },
                        null,
                    )
                    if (!accepted && continuation.isActive) continuation.resume(false)
                }
                dispatch(0, emptyList(), null)
            }
        }
    }

    private data class BuiltStroke(val path: Path, val end: PhonePoint)

    /**
     * 把一段手指的轨迹点交给 Path；有 [start] 时从上一段手指停下的位置起步，[points] 为空表示原地不动。
     * 路径完全没移动时会往屏幕内侧挪 1 像素：连续手势（willContinue / continueStroke）的路径不移动时
     * 系统会立刻回调 onCompleted，长按就会失效。
     */
    private fun strokePath(points: List<PhonePoint>, start: PhonePoint?): BuiltStroke {
        val first = start ?: points.first()
        val startX = first.x.coerceAtLeast(0f)
        val startY = first.y.coerceAtLeast(0f)
        val path = Path()
        path.moveTo(startX, startY)
        var moved = false
        var endX = startX
        var endY = startY
        points.forEach { point ->
            val x = point.x.coerceAtLeast(0f)
            val y = point.y.coerceAtLeast(0f)
            path.lineTo(x, y)
            if (x != startX || y != startY) moved = true
            endX = x
            endY = y
        }
        if (!moved) {
            val nudgedX = if (startX > 0f) startX - 1f else startX + 1f
            path.lineTo(nudgedX, startY)
            endX = nudgedX
            endY = startY
        }
        return BuiltStroke(path, PhonePoint(endX, endY))
    }

    private suspend fun dispatchAndWait(
        gesture: GestureDescription,
    ): Boolean = suspendCancellableCoroutine { continuation ->
        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (continuation.isActive) continuation.resume(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (continuation.isActive) continuation.resume(false)
                }
            },
            null,
        )
        if (!dispatched && continuation.isActive) continuation.resume(false)
    }

    override suspend fun nodeAction(
        snapshot: PhoneScreen,
        elementIndex: Int,
        action: PhoneNodeAction,
    ): Boolean = withContext(Dispatchers.Default) {
        withObservedNode(snapshot, elementIndex) { node -> performNodeAction(node, action) }
    }

    private fun performNodeAction(node: AccessibilityNodeInfo, action: PhoneNodeAction): Boolean {
        val actionId = action.accessibilityActionId()
        if (node.performAction(actionId)) return true
        // 模型可能选中了容器里的文字节点：可交互控件的点击不走父节点，免得点到整行把输入框挡住
        val climb = when (action) {
            PhoneNodeAction.CLICK, PhoneNodeAction.LONG_CLICK -> !node.isEditable
            else -> true
        }
        if (!climb) return false
        var parent = node.parent
        var depth = 0
        while (parent != null && depth < NODE_ACTION_ANCESTOR_DEPTH) {
            if (parent.performAction(actionId)) return true
            parent = parent.parent
            depth++
        }
        return false
    }

    private fun PhoneNodeAction.accessibilityActionId(): Int = when (this) {
        PhoneNodeAction.CLICK -> AccessibilityAction.ACTION_CLICK.id
        PhoneNodeAction.LONG_CLICK -> AccessibilityAction.ACTION_LONG_CLICK.id
        PhoneNodeAction.SCROLL_FORWARD -> AccessibilityAction.ACTION_SCROLL_FORWARD.id
        PhoneNodeAction.SCROLL_BACKWARD -> AccessibilityAction.ACTION_SCROLL_BACKWARD.id
        PhoneNodeAction.EXPAND -> AccessibilityAction.ACTION_EXPAND.id
        PhoneNodeAction.COLLAPSE -> AccessibilityAction.ACTION_COLLAPSE.id
        PhoneNodeAction.SELECT -> AccessibilityAction.ACTION_SELECT.id
        PhoneNodeAction.DISMISS -> AccessibilityAction.ACTION_DISMISS.id
    }

    override suspend fun setText(
        snapshot: PhoneScreen,
        elementIndex: Int,
        text: String,
    ): Boolean = withContext(Dispatchers.Default) {
        withObservedNode(snapshot, elementIndex) { input ->
            if (!input.isEditable) return@withObservedNode false
            input.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            input.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) },
            )
        }
    }

    private fun focusedInput(): AccessibilityNodeInfo? {
        val targets = targetWindows()
        try {
            return targets.firstNotNullOfOrNull { it.root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }
        } finally {
            targets.forEach { recycleQuietly(it.root) }
        }
    }

    private fun performGlobalActionIfSupported(action: Int, minApi: Int): Boolean =
        Build.VERSION.SDK_INT >= minApi && performGlobalAction(action)

    @SuppressLint("NewApi") // 各分支已用 performGlobalActionIfSupported / SDK 判断保护
    override suspend fun pressKey(key: PhoneKey): Boolean = when (key) {
        PhoneKey.BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
        PhoneKey.HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
        PhoneKey.RECENTS -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        PhoneKey.NOTIFICATIONS -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        PhoneKey.QUICK_SETTINGS -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        PhoneKey.POWER_DIALOG -> performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
        PhoneKey.LOCK_SCREEN -> performGlobalActionIfSupported(GLOBAL_ACTION_LOCK_SCREEN, Build.VERSION_CODES.P)
        PhoneKey.TAKE_SCREENSHOT -> performGlobalActionIfSupported(GLOBAL_ACTION_TAKE_SCREENSHOT, Build.VERSION_CODES.S)
        PhoneKey.TOGGLE_SPLIT_SCREEN -> performGlobalActionIfSupported(
            GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN,
            Build.VERSION_CODES.S,
        )
        PhoneKey.ACCESSIBILITY_SHORTCUT -> performGlobalActionIfSupported(
            GLOBAL_ACTION_ACCESSIBILITY_SHORTCUT,
            Build.VERSION_CODES.S,
        )
        PhoneKey.ENTER -> withContext(Dispatchers.Default) {
            check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                "Enter needs Android 11 or later. Tap the search or send button on screen instead."
            }
            focusedInput()?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) == true
        }
    }

    // ---- 应用 ----

    override fun listApps(): List<PhoneApp> {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(launcher, 0)
            .map { PhoneApp(it.activityInfo.packageName, it.loadLabel(packageManager).toString()) }
            .filter { it.packageName != packageName }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
    }

    // 开启了无障碍服务的应用可以从后台启动 Activity
    override fun openApp(packageName: String): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(packageName) ?: return false
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }
}
