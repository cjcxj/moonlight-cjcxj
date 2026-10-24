package com.limelight.utils

import android.content.Context
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View

import com.limelight.Game
import com.limelight.preferences.PreferenceConfiguration
import kotlin.math.roundToInt

class PanZoomHandler(
    context: Context,
    private val game: Game,
    private val streamView: View,
    private val cursorOverlay: View,
    private val prefConfig: PreferenceConfiguration
) {
    private val scaleGestureDetector: ScaleGestureDetector
    private val gestureDetector: GestureDetector
    private var parent: View? = null
    private var scaleFactor = 1.0f
    private var childX = 0f
    private var childY = 0f
    private var parentWidth = 0f
    private var parentHeight = 0f
    private var childWidth = 0f
    private var childHeight = 0f
    private var userTransformActive = false
    var onUserTransform: (() -> Unit)? = null

    /**
     * 输入法避让偏移（负值 = 画面上移）。
     *
     * 它**不参与** [constrainToBounds] 的边界约束 —— 避让的本意就是把画面推出
     * 正常边界之外，让底部藏到键盘下面去，所以不能被夹回来。
     * 因此它作为一个独立的量叠加在 [childY] 之上，由 [ImeCaretAdjuster] 驱动。
     */
    private var imeOffsetY = 0f

    /**
     * childX/childY 是否已与真实布局位置对齐。
     *
     * 坑：handleSurfaceChange() 开头是 `if (childWidth == 0f || parent == null) return`，
     * 而 childWidth 只由 updateDimensions() 赋值，后者又只在该 return 之后与
     * constrainToBounds() 里被调用 —— 于是在用户第一次缩放/拖动之前，
     * constrainToBounds() 从未执行，childX/childY 一直是 0，而 streamView 的真实
     * 位置来自布局居中。此时若直接 applyTransform()，画面会瞬间跳到左上角。
     * 所以在首次施加偏移前，先用 streamView 的实际位置播种。
     */
    private var seeded = false

    init {
        scaleGestureDetector = ScaleGestureDetector(context, ScaleListener())
        gestureDetector = GestureDetector(context, GestureListener())

        // Everything gets easier with 0,0 as the pivot point
        streamView.pivotX = 0f
        streamView.pivotY = 0f
        cursorOverlay.pivotX = 0f
        cursorOverlay.pivotY = 0f
    }

    fun handleTouchEvent(motionEvent: MotionEvent) {
        scaleGestureDetector.onTouchEvent(motionEvent)
        gestureDetector.onTouchEvent(motionEvent)
    }

    private fun updateDimensions(): Boolean {
        if (parent == null) parent = streamView.parent as? View
        val currentParent = parent ?: return false
        childHeight = streamView.height * scaleFactor
        childWidth = streamView.width * scaleFactor
        parentWidth = currentParent.width.toFloat()
        parentHeight = currentParent.height.toFloat()
        return streamView.width > 0 && streamView.height > 0 &&
            currentParent.width > 0 && currentParent.height > 0
    }

    private fun constrainToBounds() {
        if (!updateDimensions()) return

        if (parentWidth >= childWidth) {
            childX = (parentWidth - childWidth) / 2
        } else {
            val boundaryX = parentWidth - childWidth
            childX = maxOf(boundaryX, minOf(childX, 0f))
        }

        if (parentHeight >= childHeight) {
            childY = (parentHeight - childHeight) / 2
        } else {
            val boundaryY = parentHeight - childHeight
            childY = maxOf(boundaryY, minOf(childY, 0f))
        }

        seeded = true
        applyTransform()
    }

    private fun applyTransform() {
        streamView.scaleX = scaleFactor
        streamView.scaleY = scaleFactor
        streamView.x = childX
        // y 取整到像素：SurfaceView 亚像素位置会触发合成器缩放拷贝，导致画面模糊
        val positionY = (childY + imeOffsetY).roundToInt().toFloat()
        streamView.y = positionY

        cursorOverlay.scaleX = scaleFactor
        cursorOverlay.scaleY = scaleFactor
        cursorOverlay.x = childX
        cursorOverlay.y = positionY
    }

    /**
     * 设置输入法避让偏移。负值把画面整体上移。
     * 由 [ImeCaretAdjuster] 在输入法弹出/收起、或 PC 端文本光标位置变化时调用。
     */
    fun setImeOffset(offsetY: Float) {
        if (imeOffsetY == offsetY) return
        seedFromLayoutIfNeeded()
        imeOffsetY = offsetY
        applyTransform()
    }

    fun getImeOffset(): Float = imeOffsetY

    private fun seedFromLayoutIfNeeded() {
        if (seeded) return
        if (streamView.width == 0 || streamView.height == 0) return
        childX = streamView.x
        childY = streamView.y - imeOffsetY
        seeded = true
    }

    /**
     * 画面当前的可视顶端（含输入法偏移）。
     * 直接读 streamView.y 而不是 childY —— 见 [seeded] 的说明，
     * 在用户手动缩放/拖动之前 childY 与真实位置无关。
     */
    fun getVisualTop(): Float = streamView.y

    /** 画面当前的可视高度（已含缩放） */
    fun getVisualHeight(): Float = streamView.height * scaleFactor

    fun getParentHeight(): Float {
        val p = parent ?: streamView.parent as? View
        return p?.height?.toFloat() ?: 0f
    }

    fun setImeOffsetY(offsetY: Float) {
        imeOffsetY = offsetY.coerceAtMost(0f)
        if (childWidth == 0f || childHeight == 0f || parent == null) return
        applyTransform()
    }

    fun captureYToParent(y: Int, captureHeight: Int): Float {
        if (captureHeight <= 0) return childY
        if (!updateDimensions()) return childY
        return childY + y.coerceIn(0, captureHeight).toFloat() / captureHeight * childHeight
    }

    fun handleSurfaceChange() {
        if (!userTransformActive) {
            // DisplayPositionManager owns the base placement until the user pans or zooms.
            // View.left/top exclude our temporary translation and therefore preserve every
            // gravity, offset, stretch, rotation, and resolution-driven layout update.
            parent = streamView.parent as? View
            if (!updateDimensions()) return
            childX = streamView.left.toFloat()
            childY = streamView.top.toFloat()
            applyTransform()
            return
        }

        if (childWidth == 0f || parent == null) return

        val prevChildWidth = childWidth
        val prevChildHeight = childHeight
        val prevParentWidth = parentWidth
        val prevParentHeight = parentHeight

        if (!updateDimensions()) return

        val viewScaleX = childWidth / prevChildWidth
        val viewScaleY = childHeight / prevChildHeight

        val dPivotX1 = childX - prevParentWidth / 2
        val dPivotY1 = childY - prevParentHeight / 2

        val dPivotX2 = dPivotX1 * viewScaleX
        val dPivotY2 = dPivotY1 * viewScaleY

        childX = dPivotX2 + parentWidth / 2
        childY = dPivotY2 + parentHeight / 2

        constrainToBounds()
    }

    private inner class ScaleListener : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val previousX = childX
            val previousY = childY
            val previousScale = scaleFactor
            var newScaleFactor = scaleFactor * detector.scaleFactor
            newScaleFactor = maxOf(1f, minOf(newScaleFactor, MAX_SCALE)) // Apply minimum scale

            // Calculate pivot point
            val focusX = detector.focusX
            val focusY = detector.focusY

            val dPivotX = (childX - focusX) / scaleFactor * newScaleFactor
            val dPivotY = (childY + imeOffsetY - focusY) / scaleFactor * newScaleFactor

            childX = focusX + dPivotX
            childY = focusY + dPivotY - imeOffsetY

            scaleFactor = newScaleFactor

            constrainToBounds()
            if (childX != previousX || childY != previousY || scaleFactor != previousScale) {
                userTransformActive = true
                onUserTransform?.invoke()
            }
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            game.updatePipAutoEnter()
        }
    }

    private inner class GestureListener : GestureDetector.SimpleOnGestureListener() {
        override fun onScroll(
            e1: MotionEvent?,
            e2: MotionEvent,
            distanceX: Float,
            distanceY: Float
        ): Boolean {
            val previousX = childX
            val previousY = childY
            // View coordinates include the temporary IME offset. Gesture state
            // must remain in the persistent base transform or the IME offset is
            // folded into childY and applied twice on the next transform.
            childX -= distanceX
            childY -= distanceY

            constrainToBounds()
            if (childX != previousX || childY != previousY) {
                userTransformActive = true
                onUserTransform?.invoke()
            }
            return true
        }
    }

    companion object {
        private const val MAX_SCALE = 10.0f
    }
}
