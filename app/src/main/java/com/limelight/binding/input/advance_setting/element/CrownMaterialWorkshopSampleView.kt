package com.limelight.binding.input.advance_setting.element

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.View
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Material sample keycap drawn from [CrownMaterialTheme] + [CrownMaterialParams]
 * (and optionally the selected element's own [CrownElementStyle]).
 *
 * Contract: single primary rim border only; never draws a second inner rim ring.
 */
internal class CrownMaterialWorkshopSampleView(context: Context) : View(context) {
    private var theme: CrownMaterialTheme = CrownMaterialTheme.FROSTED_GLASS
    private var params: CrownMaterialParams = CrownMaterialParams.default()
    private var style: CrownElementStyle? = null
    private var sampleLabel: String = "W"

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val glossPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val sideRect = RectF()
    private val clipPath = Path()

    fun bind(
        theme: CrownMaterialTheme,
        params: CrownMaterialParams,
        style: CrownElementStyle?,
        label: String = "W"
    ) {
        this.theme = theme
        this.params = params.normalize()
        this.style = style
        this.sampleLabel = label
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        val density = resources.displayMetrics.density
        val w = width.toFloat()
        val h = height.toFloat()
        val normalColor = style?.normalColor ?: theme.defaultNormalColor
        val pressedColor = style?.pressedColor ?: theme.defaultPressedColor
        val backgroundColor = style?.backgroundColor ?: theme.defaultBackgroundColor
        val textColor = style?.normalTextColor ?: theme.defaultNormalTextColor

        if (theme == CrownMaterialTheme.PLAIN_TEXT) {
            drawPlainTextSample(canvas, w, h, density, textColor, style?.textSizePercent)
            return
        }
        textPaint.typeface = Typeface.DEFAULT_BOLD

        val thickness = params.thicknessDp.coerceIn(0f, CrownMaterialParams.MAX_THICKNESS_DP)
        val insetX = maxOf(8f * density, w * 0.14f)
        val insetY = maxOf(6f * density, h * 0.17f)
        val minLift = when (theme) {
            CrownMaterialTheme.TACTILE_CAP -> 2.4f * density
            CrownMaterialTheme.STEALTH_OUTLINE -> 0.4f * density
            else -> 0.7f * density
        }
        val lift = (thickness * density * 0.30f)
            .coerceAtLeast(minLift)
            .coerceAtMost(h * 0.22f)

        rect.set(insetX, insetY, w - insetX, h - insetY - lift)
        if (rect.width() <= 2f || rect.height() <= 2f) return
        val radius = min(rect.width() * 0.18f, 10f * density).coerceAtLeast(4f * density)
        clipPath.reset()
        clipPath.addRoundRect(rect, radius, radius, Path.Direction.CW)

        // Single outer halo (never an inner second ring).
        val baseGlow = if (theme == CrownMaterialTheme.CYBER_GLOW) {
            theme.glowAlpha.coerceAtLeast(0x30)
        } else {
            theme.glowAlpha
        }
        val glowAlpha = CrownMaterialParams.scaleGlowAlpha(baseGlow, params.glowStrength)
        val glowExtra = CrownMaterialParams.glowExtraRadiusPx(density, params.glowRadiusDp)
            .coerceAtMost(8f * density)
        if (glowAlpha > 0 && glowExtra > 0f) {
            val glowColor = if (theme == CrownMaterialTheme.CYBER_GLOW) pressedColor else normalColor
            strokePaint.shader = null
            strokePaint.style = Paint.Style.STROKE
            strokePaint.strokeWidth = 1.2f * density + glowExtra
            strokePaint.color = CrownMaterialWorkshopVisuals.withAlpha(glowColor, glowAlpha)
            canvas.drawPath(clipPath, strokePaint)
        }

        // Bottom 3D side wall / shadow.
        sideRect.set(rect)
        sideRect.offset(0f, lift)
        val sideAlpha = if (theme == CrownMaterialTheme.STEALTH_OUTLINE) {
            maxOf(Color.alpha(backgroundColor), 0x30)
        } else {
            maxOf(Color.alpha(backgroundColor), 0xCC)
        }
        fillPaint.shader = null
        fillPaint.style = Paint.Style.FILL
        fillPaint.color = CrownMaterialWorkshopVisuals.scaleRgb(backgroundColor, 0.55f, sideAlpha)
        canvas.drawRoundRect(sideRect, radius, radius, fillPaint)

        // Backdrop fill.
        fillPaint.color = backgroundColor
        canvas.drawPath(clipPath, fillPaint)

        // Layered glass gloss, clipped to the keycap.
        val gloss = CrownMaterialParams.glossStrengthFor(theme.glossStrength, params.topHighlight)
        if (gloss > 0.01f && Color.alpha(backgroundColor) > 0) {
            val checkpoint = canvas.save()
            canvas.clipPath(clipPath)
            val glossHeight = rect.height() * 0.58f
            glossPaint.shader = LinearGradient(
                rect.left,
                rect.top,
                rect.left,
                rect.top + glossHeight,
                CrownMaterialWorkshopVisuals.withAlpha(Color.WHITE, (gloss * 210f).roundToInt()),
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(rect.left, rect.top, rect.right, rect.top + glossHeight, glossPaint)
            canvas.restoreToCount(checkpoint)
        }

        // Single primary rim border.
        if (Color.alpha(normalColor) > 0) {
            strokePaint.shader = null
            strokePaint.style = Paint.Style.STROKE
            strokePaint.strokeWidth = (1.0f + thickness * 0.08f).coerceIn(1f, 2.2f) * density
            strokePaint.color = normalColor
            canvas.drawPath(clipPath, strokePaint)
        }

        // Sample key label.
        textPaint.color = textColor
        textPaint.textSize = min(rect.height() * 0.58f, 14f * density)
        val metrics = textPaint.fontMetrics
        val baseline = rect.centerY() - (metrics.ascent + metrics.descent) * 0.5f
        canvas.drawText(sampleLabel, rect.centerX(), baseline, textPaint)
    }

    private fun drawPlainTextSample(
        canvas: Canvas,
        w: Float,
        h: Float,
        density: Float,
        color: Int,
        textSizePercent: Int?
    ) {
        if (sampleLabel.isEmpty() || Color.alpha(color) == 0) return
        val safeDensity = if (density.isFinite() && density > 0f) density else 1f
        var targetSize = (h * ((textSizePercent ?: 28) / 100f)).coerceAtLeast(9f * safeDensity)
        val maxTextWidth = (w * 0.80f).coerceAtLeast(12f * safeDensity)

        textPaint.shader = null
        textPaint.style = Paint.Style.FILL
        textPaint.strokeWidth = 0f
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.typeface = Typeface.DEFAULT
        textPaint.clearShadowLayer()
        textPaint.color = color
        textPaint.isFakeBoldText = sampleLabel.length <= 4
        textPaint.textSize = targetSize
        val measured = textPaint.measureText(sampleLabel)
        if (measured > maxTextWidth && measured > 0f) {
            targetSize = (targetSize * (maxTextWidth / measured)).coerceAtLeast(8f * safeDensity)
            textPaint.textSize = targetSize
        }
        val metrics = textPaint.fontMetrics
        val baseline = h * 0.5f - (metrics.top + metrics.bottom) * 0.5f
        canvas.drawText(sampleLabel, w * 0.5f, baseline, textPaint)
        textPaint.clearShadowLayer()
    }
}

/** Shared visual helpers for workshop samples and the hold-to-preview keycap. */
internal object CrownMaterialWorkshopVisuals {
    fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)

    fun scaleRgb(color: Int, factor: Float, alpha: Int): Int {
        val safe = factor.coerceIn(0f, 2f)
        val r = (Color.red(color) * safe).roundToInt().coerceIn(0, 255)
        val g = (Color.green(color) * safe).roundToInt().coerceIn(0, 255)
        val b = (Color.blue(color) * safe).roundToInt().coerceIn(0, 255)
        return Color.argb(alpha.coerceIn(0, 255), r, g, b)
    }

    fun buildKeycapDrawable(
        theme: CrownMaterialTheme,
        params: CrownMaterialParams,
        style: CrownElementStyle?,
        pressed: Boolean,
        cornerRadiusPx: Float,
        strokeWidthPx: Float
    ): GradientDrawable {
        if (theme == CrownMaterialTheme.PLAIN_TEXT) {
            return GradientDrawable().apply {
                cornerRadius = cornerRadiusPx
                setColor(Color.TRANSPARENT)
                setStroke(0, Color.TRANSPARENT)
            }
        }
        val normalized = params.normalize()
        val normalColor = style?.normalColor ?: theme.defaultNormalColor
        val pressedColor = style?.pressedColor ?: theme.defaultPressedColor
        val backgroundColor = style?.backgroundColor ?: theme.defaultBackgroundColor
        val gloss = CrownMaterialParams.glossStrengthFor(theme.glossStrength, normalized.topHighlight)
        val base = if (pressed) {
            CrownMaterialTheme.mixColor(
                backgroundColor,
                pressedColor,
                (theme.pressFillAlpha / 255f).coerceIn(0f, 0.5f)
            )
        } else {
            backgroundColor
        }
        val top = CrownMaterialTheme.mixColor(base, Color.WHITE, (gloss * 0.8f).coerceIn(0f, 0.65f))
        val bottom = if (gloss > 0.01f) {
            CrownMaterialTheme.mixColor(base, Color.BLACK, gloss * 0.18f)
        } else {
            base
        }
        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(top, bottom)
        ).apply {
            cornerRadius = cornerRadiusPx
            val borderColor = if (pressed) {
                CrownMaterialTheme.mixColor(normalColor, pressedColor, 0.5f)
            } else {
                normalColor
            }
            setStroke(strokeWidthPx.roundToInt().coerceAtLeast(1), borderColor)
        }
    }
}
