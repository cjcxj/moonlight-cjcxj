package com.limelight.binding.input.advance_setting.element

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Sliders exposed by the material workshop panel (Stage 7 / S6). */
internal enum class CrownMaterialSlider {
    TOP_HIGHLIGHT,
    THICKNESS,
    GLOW_RADIUS,
    GLOW_STRENGTH,
    PRESS_SCALE,
    PRESS_SINK
}

/**
 * Pure JVM-friendly mapping between workshop SeekBar progress (0..100) and
 * [CrownMaterialParams] values, plus the numeric label formatting used by the UI.
 *
 * Slider contract:
 * - TOP_HIGHLIGHT: 0..100 <-> 0.00..1.00 (default 34 -> 0.34)
 * - THICKNESS:     0..100 <-> 0.0..8.0dp (default 25 -> 2.0dp)
 * - GLOW_RADIUS:   0..100 <-> 0..24dp (default 33 -> ~7.92dp, displayed as 8dp)
 * - GLOW_STRENGTH: 0..100 <-> 0.0..1.0 (default 60 -> 0.6)
 * - PRESS_SCALE:   0..100 <-> 0.80..1.00 (default 70 -> 0.94)
 * - PRESS_SINK:    0..100 <-> 0.0..6.0dp (default 25 -> 1.5dp)
 */
internal object CrownMaterialWorkshopMapping {
    const val MAX_PROGRESS = 100

    fun progressFor(slider: CrownMaterialSlider, params: CrownMaterialParams): Int {
        val normalized = params.normalize()
        val raw = when (slider) {
            CrownMaterialSlider.TOP_HIGHLIGHT -> normalized.topHighlight * 100f
            CrownMaterialSlider.THICKNESS ->
                (normalized.thicknessDp - CrownMaterialParams.MIN_THICKNESS_DP) /
                    (CrownMaterialParams.MAX_THICKNESS_DP - CrownMaterialParams.MIN_THICKNESS_DP) * 100f
            CrownMaterialSlider.GLOW_RADIUS ->
                (normalized.glowRadiusDp - CrownMaterialParams.MIN_GLOW_RADIUS_DP) /
                    (CrownMaterialParams.MAX_GLOW_RADIUS_DP - CrownMaterialParams.MIN_GLOW_RADIUS_DP) * 100f
            CrownMaterialSlider.GLOW_STRENGTH -> normalized.glowStrength * 100f
            CrownMaterialSlider.PRESS_SCALE ->
                (normalized.pressScale - CrownMaterialParams.MIN_PRESS_SCALE) /
                    (CrownMaterialParams.MAX_PRESS_SCALE - CrownMaterialParams.MIN_PRESS_SCALE) * 100f
            CrownMaterialSlider.PRESS_SINK ->
                (normalized.pressSinkDp - CrownMaterialParams.MIN_PRESS_SINK_DP) /
                    (CrownMaterialParams.MAX_PRESS_SINK_DP - CrownMaterialParams.MIN_PRESS_SINK_DP) * 100f
        }
        return raw.roundToInt().coerceIn(0, MAX_PROGRESS)
    }

    fun applyProgress(
        params: CrownMaterialParams,
        slider: CrownMaterialSlider,
        progress: Int
    ): CrownMaterialParams {
        val p = progress.coerceIn(0, MAX_PROGRESS)
        val fraction = p / MAX_PROGRESS.toFloat()
        val updated = when (slider) {
            CrownMaterialSlider.TOP_HIGHLIGHT ->
                params.copy(topHighlight = fraction)
            CrownMaterialSlider.THICKNESS ->
                params.copy(
                    thicknessDp = CrownMaterialParams.MIN_THICKNESS_DP +
                        (CrownMaterialParams.MAX_THICKNESS_DP - CrownMaterialParams.MIN_THICKNESS_DP) * fraction
                )
            CrownMaterialSlider.GLOW_RADIUS ->
                params.copy(
                    glowRadiusDp = CrownMaterialParams.MIN_GLOW_RADIUS_DP +
                        (CrownMaterialParams.MAX_GLOW_RADIUS_DP - CrownMaterialParams.MIN_GLOW_RADIUS_DP) * fraction
                )
            CrownMaterialSlider.GLOW_STRENGTH ->
                params.copy(
                    glowStrength = CrownMaterialParams.MIN_GLOW_STRENGTH +
                        (CrownMaterialParams.MAX_GLOW_STRENGTH - CrownMaterialParams.MIN_GLOW_STRENGTH) * fraction
                )
            CrownMaterialSlider.PRESS_SCALE ->
                params.copy(
                    pressScale = CrownMaterialParams.MIN_PRESS_SCALE +
                        (CrownMaterialParams.MAX_PRESS_SCALE - CrownMaterialParams.MIN_PRESS_SCALE) * fraction
                )
            CrownMaterialSlider.PRESS_SINK ->
                params.copy(
                    pressSinkDp = CrownMaterialParams.MIN_PRESS_SINK_DP +
                        (CrownMaterialParams.MAX_PRESS_SINK_DP - CrownMaterialParams.MIN_PRESS_SINK_DP) * fraction
                )
        }
        return updated.normalize()
    }

    fun formatValue(slider: CrownMaterialSlider, params: CrownMaterialParams): String {
        val normalized = params.normalize()
        return when (slider) {
            CrownMaterialSlider.TOP_HIGHLIGHT ->
                String.format(Locale.US, "%.2f", normalized.topHighlight)
            CrownMaterialSlider.THICKNESS ->
                String.format(Locale.US, "%.1f", normalized.thicknessDp) + "dp"
            CrownMaterialSlider.GLOW_RADIUS -> formatGlowRadius(normalized.glowRadiusDp)
            CrownMaterialSlider.GLOW_STRENGTH -> trimTrailingZero(
                String.format(Locale.US, "%.2f", normalized.glowStrength)
            )
            CrownMaterialSlider.PRESS_SCALE ->
                String.format(Locale.US, "%.2f", normalized.pressScale)
            CrownMaterialSlider.PRESS_SINK ->
                String.format(Locale.US, "%.1f", normalized.pressSinkDp) + "dp"
        }
    }

    private fun formatGlowRadius(radiusDp: Float): String {
        val nearest = radiusDp.roundToInt()
        return if (abs(radiusDp - nearest) < 0.09f) {
            "${nearest}dp"
        } else {
            String.format(Locale.US, "%.1f", radiusDp) + "dp"
        }
    }

    private fun trimTrailingZero(value: String): String {
        return if (value.endsWith("0")) value.dropLast(1) else value
    }
}
