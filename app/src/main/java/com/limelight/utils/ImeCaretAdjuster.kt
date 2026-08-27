package com.limelight.utils

import android.app.Activity
import android.graphics.Rect
import android.os.Build
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import com.limelight.LimeLog
import kotlin.math.roundToInt

/**
 * 输入法避让文本光标。
 *
 * 算法与"防遮挡光标"分支一致：不测量键盘真实高度（部分机型 + toggleSoftInput
 * 无焦点键盘下 insets/可见区域都量不到），直接在设置的"键盘高度阈值"里声明
 * 键盘占屏幕高度的比例（keyboardSizeRatio，默认 55%），由它推出键盘顶位置：
 *
 *   - 键盘顶位置 = 1 - 键盘高度比例
 *   - 键盘已弹出 且 光标 Y 位于键盘顶之下时：
 *     抬起量 = (光标百分比 - 键盘顶 + 5% 余量) × 画面高度
 *   - 键盘关闭：复位归零
 *   - 键盘开着但光标在安全区：保持现状（既不抬也不复位）
 *   - PC 端报告退出输入状态（caret=-1）但键盘还开着：不复位，防输入焦点抖动跳画面
 *
 * 光标位置数据来自旁路服务的文本光标状态包（CmdID=2）：PC 端 CursorModule 持续
 * 上报插入符在**所在显示器高度中的位置**，单位是万分比（0..10000），-1 表示不在
 * 输入状态。见 moonlight-sideband 的 CursorModule::UpdateTextCursorState。
 *
 * 位移不直接改 streamView —— [PanZoomHandler] 独占 x/y/scale，直接改会被它的
 * 边界约束抹掉。统一走 [PanZoomHandler.setImeOffset] 叠加独立偏移量。
 */
class ImeCaretAdjuster(
    private val activity: Activity,
    private val streamView: View,
    private val panZoom: PanZoomHandler,
    /** 键盘占屏幕高度的比例（0.0~1.0）。对应设置里的"键盘高度阈值"滑条。 */
    private val keyboardSizeRatio: Float = 0.55f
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

    /** 虚拟全键盘（应用内自绘键盘 KeyboardUIController）是否打开 */
    private var virtualKeyboardVisible = false

    private var attached = false
    private var globalLayoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null

    /** 上一次 skip 的原因，用于避免同一原因刷屏 */
    private var lastSkipReason: String? = null

    fun attach() {
        if (attached) return
        attached = true

        // 保持窗口可被输入法重绘（adjustResize）：低版本设备窗口被压缩后，
        // 可见区域差值才能测到键盘弹出；高版本 edge-to-edge 下无副作用。
        activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        // 布局监听：低版本用可见区域差值探测键盘，高版本作为兜底刷新
        val listener = ViewTreeObserver.OnGlobalLayoutListener { refresh() }
        globalLayoutListener = listener
        streamView.viewTreeObserver.addOnGlobalLayoutListener(listener)

        LimeLog.info("ImeCaret: attach sdk=${Build.VERSION.SDK_INT}")
    }

    fun detach() {
        if (!attached) return
        attached = false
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

    /**
     * 虚拟全键盘（应用内自绘键盘）显隐变化（UI 线程调用）。
     * 全键盘模式视为"键盘已弹出"，参与避让；迷你键盘不参与。
     */
    fun onVirtualKeyboardToggled(active: Boolean) {
        if (virtualKeyboardVisible == active) return
        virtualKeyboardVisible = active
        LimeLog.info("ImeCaret: 虚拟全键盘 visibility=$active")
        update()
    }

    /** 布局/画面变化后重新计算（供 onLayoutChange / 布局监听调用） */
    fun refresh() {
        update()
    }

    /** 键盘是否已弹出 */
    private fun isImeVisible(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val insets = activity.window.decorView.rootWindowInsets ?: return legacyImeVisible()
            return insets.isVisible(WindowInsets.Type.ime())
        }
        return legacyImeVisible()
    }

    /**
     * 低版本兜底探测：窗口可见区域下沿与整窗高度的差值超过 15% 认为键盘弹出。
     * 需要窗口确实被输入法压缩（adjustResize）才有效。
     */
    private fun legacyImeVisible(): Boolean {
        val root = streamView.rootView ?: return false
        val visible = Rect()
        root.getWindowVisibleDisplayFrame(visible)
        val keypadHeight = root.height - visible.bottom
        return keypadHeight > root.height * KEYBOARD_DETECT_RATIO
    }

    private fun skip(reason: String) {
        panZoom.setImeOffset(0f)
        if (lastSkipReason != reason) {
            lastSkipReason = reason
            LimeLog.info("ImeCaret: skip - $reason")
        }
    }

    /** 抬起/复位计算（与"防遮挡光标"分支算法一致） */
    private fun update() {
        if (!enabled) {
            skip("功能未启用")
            return
        }
        if (!attached) return

        val keyboardVisible = isImeVisible() || virtualKeyboardVisible

        if (caretPerTenThousand < 0) {
            // PC 端不在输入状态。键盘还开着时不要复位（防输入焦点抖动跳画面），
            // 等键盘真正关闭后再复位。
            if (!keyboardVisible) {
                skip("PC 端不在文本输入状态 (caret=-1)")
            }
            return
        }

        val caretPercent = caretPerTenThousand / 10000f
        // 键盘顶位置 = 屏幕高度 × (1 - 键盘占屏幕比例)
        val keyboardTopPercent = 1f - keyboardSizeRatio.coerceIn(0.05f, 0.95f)
        val targetOffset: Float = if (keyboardVisible && caretPercent > keyboardTopPercent) {
            // 光标被键盘挡住：抬起的量 = 超出键盘顶的比例 + 余量 × 画面高度
            val overlapPercent = caretPercent - keyboardTopPercent + LIFT_MARGIN_RATIO
            // 取整到像素：SurfaceView 亚像素位置会触发合成器缩放拷贝，导致画面模糊
            -(overlapPercent * panZoom.getVisualHeight()).roundToInt().toFloat()
        } else if (keyboardVisible) {
            // 键盘开着但光标在安全区：保持现状，不抬也不复位
            panZoom.getImeOffset()
        } else {
            // 键盘关闭：复位
            0f
        }

        lastSkipReason = null
        if (targetOffset != panZoom.getImeOffset()) {
            LimeLog.info(
                "ImeCaret: apply offset=${targetOffset.toInt()} | caret=${(caretPercent * 100).toInt()}% " +
                        "keyboard=$keyboardVisible"
            )
        }
        panZoom.setImeOffset(targetOffset)
    }

    companion object {
        /** PC 端用 -1 表示退出文本输入状态 */
        const val CARET_INACTIVE = -1

        /** 光标与键盘顶之间额外留出的余量比例（照顾候选框） */
        private const val LIFT_MARGIN_RATIO = 0.05f

        /** 低版本键盘探测：可见区域差超过屏高 15% 视为键盘弹出 */
        private const val KEYBOARD_DETECT_RATIO = 0.15f
    }
}