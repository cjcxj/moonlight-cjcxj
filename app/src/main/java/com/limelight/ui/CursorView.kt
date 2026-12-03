package com.limelight.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.limelight.R

class CursorView : View {

    // 网络接收到的光标
    private var cursorBitmap: Bitmap? = null
    private var pivotX = 0f
    private var pivotY = 0f

    // === 兜底方案 (默认光标) ===
    private var defaultCursorBitmap: Bitmap? = null
    private var defaultPivotX = 0f
    private var defaultPivotY = 0f

    // 状态
    private var cursorX = -100f
    private var cursorY = -100f
    private var inputWantsCursor = false
    private var hostCursorVisible = false
    private val paint = Paint()

    constructor(context: Context) : super(context) {
        init(context)
    }

    constructor(context: Context, attrs: AttributeSet?) : super(context, attrs) {
        init(context)
    }

    private fun init(context: Context) {
        elevation = 100f
        setWillNotDraw(false)

        // === 加载本地 SVG 作为兜底 ===
        val vectorDrawable = ContextCompat.getDrawable(context, R.drawable.arrow)
        if (vectorDrawable != null) {
            // 将 VectorDrawable 转为 Bitmap
            defaultCursorBitmap = Bitmap.createBitmap(DEFAULT_SIZE, DEFAULT_SIZE, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(defaultCursorBitmap!!)
            vectorDrawable.setBounds(0, 0, DEFAULT_SIZE, DEFAULT_SIZE)
            vectorDrawable.draw(canvas)

            // 设置默认热点 (箭头尖端: 6/24, 3/24)
            defaultPivotX = DEFAULT_SIZE * (6f / 24f)
            defaultPivotY = DEFAULT_SIZE * (3f / 24f)
        }
    }

    /**
     * 设置网络光标 (收到 UDP 包时调用)
     */
    fun setCursorBitmap(bitmap: Bitmap?, hotX: Int, hotY: Int) {
        this.cursorBitmap = bitmap
        this.pivotX = hotX.toFloat()
        this.pivotY = hotY.toFloat()
        invalidate()
    }

    /**
     * 重置为默认光标 (断连或初始化时调用)
     */
    fun resetToDefault() {
        this.cursorBitmap = null // 清空网络图片，触发 onDraw 里的回退逻辑
        invalidate()
    }

    fun updateCursorPosition(x: Float, y: Float) {
        // 视图已布局时把光标钳在画面内：外接鼠标/触摸事件可能把坐标带到画面外
        this.cursorX = if (width > 0) x.coerceIn(0f, (width - 1).toFloat()) else x
        this.cursorY = if (height > 0) y.coerceIn(0f, (height - 1).toFloat()) else y
        invalidate()
    }

    fun show() {
        inputWantsCursor = true
        // 合并后 master 版 CursorServiceManager（此前唯一调用 setHostCursorVisible 的位置）
        // 已被旁路服务版取代，hostCursorVisible 失去更新者；本地光标渲染
        // （LocalCursorRenderer.show）与 socket 光标通路都经 show() 直接决定显示，
        // 故此处一并置位，避免闸门恒为 false 导致光标永不显示。
        hostCursorVisible = true
        updateVisibility()
    }

    fun hide() {
        inputWantsCursor = false
        updateVisibility()
    }

    fun setHostCursorVisible(visible: Boolean) {
        hostCursorVisible = visible
        updateVisibility()
        invalidate()
    }

    private fun updateVisibility() {
        visibility = if (inputWantsCursor && hostCursorVisible) VISIBLE else GONE
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!inputWantsCursor || !hostCursorVisible) return

        val bmpToDraw: Bitmap?
        val pX: Float
        val pY: Float

        // === 核心逻辑：优先用网络图，没有就用兜底图 ===
        if (cursorBitmap != null) {
            bmpToDraw = cursorBitmap
            pX = pivotX
            pY = pivotY
        } else {
            // 兜底方案
            bmpToDraw = defaultCursorBitmap
            pX = defaultPivotX
            pY = defaultPivotY
        }

        if (bmpToDraw != null) {
            val left = cursorX - pX
            val top = cursorY - pY
            canvas.drawBitmap(bmpToDraw, left, top, paint)
        }
    }

    companion object {
        // 默认光标大小 (像素)
        private const val DEFAULT_SIZE = 24
    }
}
