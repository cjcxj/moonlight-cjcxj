package com.limelight.utils

import android.app.Activity
import android.graphics.Rect
import android.os.Build
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import com.limelight.LimeLog

/**
 * 输入法避让：安卓端软键盘弹出时，把串流画面上移，避免键盘挡住 PC 端的
 * 文本插入符与中文候选框。
 *
 * 数据来源是旁路服务的文本光标状态包（CmdID=2）：PC 端 CursorModule 会持续
 * 上报插入符在**所在显示器高度中的位置**，单位是万分比（0..10000），
 * -1 表示当前不在文本输入状态。见 moonlight-sideband 的
 * CursorModule::UpdateTextCursorState。
 *
 * 坐标换算之所以简单，是因为 [com.limelight.ui.StreamView] 自己在 onMeasure
 * 里按宽高比测量，**它的边界就等于视频画面区域**（黑边来自它比父容器小 + 居中），
 * 所以万分比可以直接乘到 streamView 的高度上。
 *
 * 位移不是自己改 streamView.y —— [PanZoomHandler] 独占 streamView 的
 * x/y/scale，直接改会被它的边界约束抹掉。这里通过 [PanZoomHandler.setImeOffset]
 * 叠加一个独立的偏移量。
 *
 * 输入法高度有三条路径，互为兜底：
 *  1. API 30+ 的 WindowInsets.Type.ime()，由 insets 回调推送；
 *  2. 每次布局变化时主动查询 rootWindowInsets（回调不触发时的兜底）；
 *  3. API 30 以下退化为"窗口可见区域变化"，全屏沉浸式下通常探测不到，
 *     此时功能自动不生效。
 *
 * 排障：整条链路每个环节都打 `ImeCaret:` 前缀的日志，
 * 依次是 attach → imeHeight → caret → apply/skip，看哪一环断掉即可定位。
 */
class ImeCaretAdjuster(
    private val activity: Activity,
    private val streamView: View,
    private val panZoom: PanZoomHandler
) {

    /** 功能开关。关闭时立即复位画面。 */
    var enabled: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            if (!value) panZoom.setImeOffset(0f) else update()
        }

    /** PC 端插入符位置，万分比 0..10000；[CARET_INACTIVE] 表示不在输入状态 */
    private var caretPerTenThousand = CARET_INACTIVE

    /** 当前输入法遮挡高度（像素），0 表示未弹出或探测不到 */
    private var imeHeightPx = 0

    private var attached = false
    private var globalLayoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null

    /** 上一次 skip 的原因，用于避免同一原因刷屏 */
    private var lastSkipReason: String? = null

    fun attach() {
        if (attached) return
        attached = true

        // 让窗口自己不要因为输入法而平移/缩放，避免和我们的位移叠加成双重偏移。
        // 全屏串流界面本来也不需要系统的自动避让。
        activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // streamView 上没有其他 insets 监听者。原样返回 insets，保证继续向下派发。
            streamView.setOnApplyWindowInsetsListener { _, insets ->
                // insets 参数只当作"有变化"的触发信号，真实高度另行从 decorView 取
                val dispatched = insets.getInsets(WindowInsets.Type.ime()).bottom
                val raw = queryImeHeight()
                if (dispatched != raw) {
                    LimeLog.info("ImeCaret: insets 派发值=$dispatched 原始值=$raw（取原始值）")
                }
                onImeHeightChanged(raw, "listener")
                insets
            }
            streamView.requestApplyInsets()
        }

        // 无论哪个 API 版本都挂布局监听：
        // API 30+ 用来在 insets 回调不触发时主动补查，低版本用来做可见区域探测
        val listener = ViewTreeObserver.OnGlobalLayoutListener { pollImeHeight() }
        globalLayoutListener = listener
        streamView.viewTreeObserver.addOnGlobalLayoutListener(listener)

        LimeLog.info(
            "ImeCaret: attach sdk=${Build.VERSION.SDK_INT} path=" +
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) "ime-insets" else "legacy-visible-frame"
        )
    }

    fun detach() {
        if (!attached) return
        attached = false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            streamView.setOnApplyWindowInsetsListener(null)
        }
        globalLayoutListener?.let { streamView.viewTreeObserver.removeOnGlobalLayoutListener(it) }
        globalLayoutListener = null

        panZoom.setImeOffset(0f)
        LimeLog.info("ImeCaret: detach")
    }

    /**
     * 收到 PC 端文本光标状态。必须在 UI 线程调用。
     * @param perTenThousand 0..10000 的万分比，或 -1 表示退出输入状态
     */
    fun onCaretStateChanged(perTenThousand: Int) {
        if (caretPerTenThousand == perTenThousand) return
        caretPerTenThousand = perTenThousand
        LimeLog.info("ImeCaret: caret=$perTenThousand (${perTenThousand / 100f}%)")
        update()
    }

    /** 画面尺寸/位置变化后重新计算（供 onLayoutChange 调用） */
    fun refresh() {
        pollImeHeight()
        update()
    }

    /**
     * 查询当前输入法高度。
     *
     * 读的是 **decorView 的 rootWindowInsets**，不是回调里传进来的那份 ——
     * 回调拿到的是"经过祖先 View 处理后"的 insets，任一祖先消费掉一部分，
     * 子 View 看到的就是残值。实测 streamView 的回调只报 2px，
     * 而真实键盘有数百像素。rootWindowInsets 取的是窗口级原始值，不受影响。
     */
    private fun queryImeHeight(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return legacyImeHeight()
        val insets = activity.window.decorView.rootWindowInsets ?: return 0
        return insets.getInsets(WindowInsets.Type.ime()).bottom
    }

    /** 输入法是否可见（API 30+ 才有可靠答案） */
    private fun isImeVisible(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return imeHeightPx > 0
        val insets = activity.window.decorView.rootWindowInsets ?: return false
        return insets.isVisible(WindowInsets.Type.ime())
    }

    private fun pollImeHeight() {
        if (!attached) return
        onImeHeightChanged(queryImeHeight(), "poll")
    }

    private fun onImeHeightChanged(height: Int, source: String) {
        if (imeHeightPx == height) return
        imeHeightPx = height
        LimeLog.info("ImeCaret: imeHeight=$height visible=${isImeVisible()} (from $source)")
        update()
    }

    /**
     * API 30 以下的回退探测：比较窗口可见区域下沿与整窗高度。
     * 只有在窗口确实被输入法压缩时才有效。
     */
    private fun legacyImeHeight(): Int {
        val root = streamView.rootView ?: return 0
        val visible = Rect()
        root.getWindowVisibleDisplayFrame(visible)
        val diff = root.height - visible.bottom
        // 小于屏高 1/5 的多半是导航栏而不是输入法
        return if (diff > root.height / 5) diff else 0
    }

    private fun skip(reason: String) {
        panZoom.setImeOffset(0f)
        if (lastSkipReason != reason) {
            lastSkipReason = reason
            LimeLog.info("ImeCaret: skip - $reason")
        }
    }

    private fun update() {
        if (!enabled) {
            skip("功能未启用")
            return
        }
        if (!attached) return

        if (caretPerTenThousand < 0) {
            skip("PC 端不在文本输入状态 (caret=-1)")
            return
        }
        // 门槛判断：2px 这种残值不是键盘。没有键盘就绝不位移 ——
        // 否则插入符一靠近画面底部就会无故上移。
        val minImeHeightPx = MIN_IME_HEIGHT_DP * activity.resources.displayMetrics.density
        if (imeHeightPx < minImeHeightPx) {
            skip("输入法未弹出或高度异常小 (imeH=$imeHeightPx 门槛=${minImeHeightPx.toInt()} visible=${isImeVisible()})")
            return
        }

        val videoHeight = panZoom.getVisualHeight()
        val parentHeight = panZoom.getParentHeight()
        if (videoHeight <= 0f || parentHeight <= 0f) {
            skip("画面尺寸未就绪 videoH=$videoHeight parentH=$parentHeight")
            return
        }

        // getVisualTop() 返回 streamView 的真实 y（含当前偏移），
        // 减掉偏移得到"未避让时"的位置，否则每次计算都会叠加上一次的结果
        val baseTop = panZoom.getVisualTop() - panZoom.getImeOffset()
        val caretY = baseTop + videoHeight * (caretPerTenThousand / 10000f)
        val keyboardTop = parentHeight - imeHeightPx

        // 插入符下方要留出的空间：PC 端的中文候选框通常紧贴插入符下方弹出，
        // 它在 PC 屏幕上占的比例大致固定，所以用画面高度的百分比更稳，
        // 同时给一个 dp 下限，避免画面很小时留白不够。
        val minMarginPx = MIN_MARGIN_DP * activity.resources.displayMetrics.density
        val margin = maxOf(videoHeight * CARET_MARGIN_RATIO, minMarginPx)

        val overlap = (caretY + margin) - keyboardTop
        val offset = if (overlap > 0f) -minOf(overlap, videoHeight) else 0f

        lastSkipReason = null
        if (offset != panZoom.getImeOffset()) {
            LimeLog.info(
                "ImeCaret: apply offset=${offset.toInt()} | caret=${caretPerTenThousand / 100f}% " +
                        "top=${baseTop.toInt()} videoH=${videoHeight.toInt()} caretY=${caretY.toInt()} " +
                        "kbTop=${keyboardTop.toInt()} imeH=$imeHeightPx margin=${margin.toInt()} " +
                        "parentH=${parentHeight.toInt()}"
            )
        }
        panZoom.setImeOffset(offset)
    }

    companion object {
        /** PC 端用 -1 表示退出文本输入状态 */
        const val CARET_INACTIVE = -1

        /** 插入符下方保留的空间占画面高度的比例（给候选框留位置） */
        private const val CARET_MARGIN_RATIO = 0.08f

        /** 保留空间的下限（dp） */
        private const val MIN_MARGIN_DP = 48f

        /**
         * 低于这个高度不认为是输入法（dp）。
         * 实测某些机型在全屏下会报 2px 的残值，若不设门槛，
         * 插入符靠近画面底部时画面会无故上移。
         */
        private const val MIN_IME_HEIGHT_DP = 80f
    }
}
