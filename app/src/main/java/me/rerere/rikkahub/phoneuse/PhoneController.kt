package me.rerere.rikkahub.phoneuse

import android.content.ComponentName
import android.content.Context
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.service.RuntimeWakeLock

/** 进度条、滑块等节点的取值范围；[type] 是 int / float / percent / unknown */
data class PhoneRangeInfo(val type: String, val min: Float, val max: Float, val current: Float)

/**
 * 列表或网格容器本身的信息；行列数为 -1 时表示未知。
 * r37 A11Y-6: Android RecyclerView 的 GridLayoutManager 会把 itemCount 填进 CollectionInfo.rowCount
 * （观测值 5x2→8x2→12x2 随加载变化），不再把它当"行数"输出；按 itemCount + columnCount 两个明确字段上报。
 */
data class PhoneCollectionInfo(val itemCount: Int, val columnCount: Int, val hierarchical: Boolean)

/** 列表或网格里某个子项的位置（都是 0 开始的索引） */
data class PhoneCollectionItemInfo(
    val row: Int,
    val rowSpan: Int,
    val column: Int,
    val columnSpan: Int,
    val heading: Boolean,
)

/** 屏幕上的像素点 */
data class PhonePoint(val x: Float, val y: Float)

/** 一根手指在一段手势里的轨迹；[points] 为空表示停在原地不动（只能用在后续段） */
data class PhoneStroke(val points: List<PhonePoint>, val durationMs: Long)

/** 一次派发里同时按下的手指集合；分段手势由多个按顺序派发、手指不抬起的段组成 */
data class PhoneGestureSegment(val strokes: List<PhoneStroke>)

/** 元素上可以直接执行的无障碍节点动作，比按坐标点更准 */
enum class PhoneNodeAction {
    CLICK,
    LONG_CLICK,
    SCROLL_FORWARD,
    SCROLL_BACKWARD,
    EXPAND,
    COLLAPSE,
    SELECT,
    DISMISS,
}

/** 屏幕上一个可以操作或带文字的元素，[index] 在下一次 [PhoneController.captureScreen] 之前有效，坐标是屏幕像素 */
data class PhoneElement(
    val index: Int,
    val className: String,
    val label: String,
    /** 布局里的资源 ID 名（如 btn_send），应用没有设置或被系统隐藏时为空 */
    val resourceId: String?,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checked: Boolean?,
    val focused: Boolean,
    val enabled: Boolean = true,
    val selected: Boolean = false,
    val focusable: Boolean = false,
    val password: Boolean = false,
    /** 输入框类型：text / password / email / uri / multiline / number / phone / datetime */
    val inputType: String? = null,
    /** 输入框允许的最大字符数，没限制时为空 */
    val maxLength: Int? = null,
    /** 系统朗读的状态描述，比如开关的“已开启” */
    val stateDescription: String? = null,
    /** 输入校验错误提示 */
    val error: String? = null,
    val range: PhoneRangeInfo? = null,
    val collection: PhoneCollectionInfo? = null,
    val collectionItem: PhoneCollectionItemInfo? = null,
    /** 节点支持的已知动作，如 click / long_click / expand / collapse / select / dismiss */
    val actions: List<String> = emptyList(),
    /** r37 A11Y-4: 所属窗口在 [PhoneScreen.windows] 里的层级下标（0 最上层） */
    val window: Int? = null,
    /** r37 A11Y-4: 所属窗口的原始 window layer，便于对照 */
    val layer: Int? = null,
    /** r37.1 A11Y-4: 同窗口内的绘制序号，越大越靠上层 */
    val paintOrder: Int? = null,
    /** 被同窗口上层视图盖住的纯文字，只能读，任何动作都不能以它为目标 */
    val covered: Boolean = false,
)

data class PhoneScreen(
    val packageName: String?,
    val appLabel: String?,
    /** 这份元素来自哪些应用的窗口，[packageName] 只是最上层的那个 */
    val packages: Set<String>,
    val width: Int,
    val height: Int,
    val keyboardVisible: Boolean,
    val elements: List<PhoneElement>,
    /** 元素太多时只保留前面的一部分 */
    val truncated: Boolean,
    /** r37 A11Y-4: 本次采集的窗口层级，最上层在前；多窗口元素按 w= 标注，被遮窗口的元素不再列出 */
    val windows: List<PhoneWindowLayer> = emptyList(),
    /** r37 A11Y-4: 无障碍树里检测到 touch_outside 类遮罩层，或同窗口视图级遮挡 */
    val overlay: Boolean = false,
    /** r37.1 A11Y-4: 遮罩来源说明，如 touch_outside / view_overlap / touch_outside+view_overlap */
    val overlayReason: String? = null,
    /** 因判定被上层窗口或视图盖住而没有列出的元素个数 */
    val omittedCoveredCount: Int = 0,
)

data class PhoneApp(val packageName: String, val label: String)

enum class PhoneKey {
    BACK,
    HOME,
    RECENTS,
    NOTIFICATIONS,
    QUICK_SETTINGS,
    POWER_DIALOG,
    LOCK_SCREEN,
    TAKE_SCREENSHOT,
    TOGGLE_SPLIT_SCREEN,
    ACCESSIBILITY_SHORTCUT,
    ENTER,
}

/**
 * 操作手机的底层能力，坐标都是屏幕像素。
 * 实现是 github 渠道的无障碍服务，用户在系统设置里开启后才存在；Play 版没有实现。
 */
interface PhoneController {
    /**
     * 屏幕上所有可见窗口所属的应用，和 [captureScreen] 读取的窗口范围一致，不算本应用自己的悬浮窗。
     * 分屏或下拉通知栏时不止一个；只用来判断屏幕上有谁，不影响元素编号
     */
    fun visiblePackages(): Set<String>

    /** 读取当前屏幕上的元素，不包含本应用自己的悬浮窗 */
    suspend fun captureScreen(): PhoneScreen

    /**
     * Checks whether [snapshot] is still live without replacing the immutable observation or
     * the service's node list. Implementations fail closed when they cannot prove freshness.
     */
    suspend fun isSnapshotCurrent(snapshot: PhoneScreen): Boolean = false

    /** Changes on external UI events, including a transient window that closes during a screenshot. */
    val uiChangeSequence: Long? get() = null

    /** JPEG 截图，长边不超过 [maxSide] */
    suspend fun screenshot(maxSide: Int): ByteArray

    /** 起点和终点相同时是点击，[durationMs] 决定是轻点还是长按 */
    suspend fun gesture(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long): Boolean

    /**
     * 多指、分段手势：按顺序派发 [segments]，一段结束时手指不抬起，下一段从停下的位置继续。
     * 每一段里的手指数量必须相同；第一段每根手指至少有一个点
     */
    suspend fun strokeGesture(segments: List<PhoneGestureSegment>): Boolean

    /** 对 [snapshot] 里编号为 [elementIndex] 的元素执行节点动作，快照失效或不支持时返回 false */
    suspend fun nodeAction(snapshot: PhoneScreen, elementIndex: Int, action: PhoneNodeAction): Boolean

    /** 等界面安静下来：离最近一次界面变化事件超过 [quietMs]，最多等 [timeoutMs]；安静了返回 true */
    suspend fun awaitUiIdle(quietMs: Long, timeoutMs: Long): Boolean

    /** 只在 [snapshot] 仍有效时把文字填进 [elementIndex] 指向的输入框 */
    suspend fun setText(snapshot: PhoneScreen, elementIndex: Int, text: String): Boolean

    suspend fun pressKey(key: PhoneKey): Boolean

    fun listApps(): List<PhoneApp>

    fun openApp(packageName: String): Boolean
}

/**
 * 后台悬浮窗是否真的能显示：开关打开并且有悬浮窗权限。
 * Phone Use 要求它开着，用户才看得到 AI 在做什么、随时能停。
 */
fun isFloatingChatWindowOn(context: Context, settings: Settings): Boolean =
    settings.displaySetting.enableFloatingChatWindow && android.provider.Settings.canDrawOverlays(context)

// 服务类只在 github 渠道里，这里按名字找
internal const val PHONE_USE_SERVICE_CLASS = "me.rerere.rikkahub.phoneuse.PhoneUseAccessibilityService"

/**
 * 系统无障碍设置里是否勾选了 Phone Use。勾选了不代表服务在运行：
 * ColorOS 等系统在最近任务里划掉应用后会停掉服务，设置里却仍显示开启，也不会再自动绑定，只能让用户关掉重开。
 */
fun isPhoneUseCheckedInSystem(context: Context): Boolean {
    val enabled = android.provider.Settings.Secure.getString(
        context.contentResolver,
        android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
    ) ?: return false
    val target = ComponentName(context.packageName, PHONE_USE_SERVICE_CLASS)
    return enabled.split(':').any { ComponentName.unflattenFromString(it) == target }
}

/** 无障碍服务连接后把自己登记在这里，工具和设置页从这里拿 */
class PhoneUseManager(
    private val appContext: Context? = null,
) {
    companion object {
        private const val WAKE_REASON = "phone_use"

        /** Play 版没有无障碍服务；截图和回车键是 Android 11 才有的接口，更低的版本不提供 */
        val isSupported: Boolean
            get() = !BuildConfig.IS_PLAY_STORE && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    }

    private val _controller = MutableStateFlow<PhoneController?>(null)
    val controller: StateFlow<PhoneController?> = _controller.asStateFlow()

    private val actingOwners = mutableSetOf<Any>()
    private val _acting = MutableStateFlow(false)

    /** 正在截图或执行手势，这期间悬浮窗要让出屏幕：不能出现在截图里，也不能挡住点击 */
    val acting: StateFlow<Boolean> = _acting.asStateFlow()

    fun attach(controller: PhoneController) {
        _controller.value = controller
    }

    fun detach(controller: PhoneController) {
        _controller.compareAndSet(controller, null)
    }

    fun setActing(acting: Boolean) = updateActing("legacy_default", acting)

    fun acquireActingLease(): AutoCloseable {
        val owner = Any()
        updateActing(owner, true)
        return AutoCloseable { updateActing(owner, false) }
    }

    @Synchronized
    private fun updateActing(owner: Any, active: Boolean) {
        if (active) actingOwners.add(owner) else actingOwners.remove(owner)
        _acting.value = actingOwners.isNotEmpty()
        appContext?.let { RuntimeWakeLock.setActive(it, WAKE_REASON, _acting.value) }
    }
}
