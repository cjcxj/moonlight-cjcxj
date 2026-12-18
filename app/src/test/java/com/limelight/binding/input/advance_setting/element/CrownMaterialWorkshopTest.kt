package com.limelight.binding.input.advance_setting.element

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CrownMaterialWorkshopTest {

    @Test
    fun defaultProgressMatchesWorkshopContract() {
        val params = CrownMaterialParams.default()
        assertEquals(34, CrownMaterialWorkshopMapping.progressFor(CrownMaterialSlider.TOP_HIGHLIGHT, params))
        assertEquals(25, CrownMaterialWorkshopMapping.progressFor(CrownMaterialSlider.THICKNESS, params))
        assertEquals(33, CrownMaterialWorkshopMapping.progressFor(CrownMaterialSlider.GLOW_RADIUS, params))
        assertEquals(60, CrownMaterialWorkshopMapping.progressFor(CrownMaterialSlider.GLOW_STRENGTH, params))
        assertEquals(70, CrownMaterialWorkshopMapping.progressFor(CrownMaterialSlider.PRESS_SCALE, params))
        assertEquals(25, CrownMaterialWorkshopMapping.progressFor(CrownMaterialSlider.PRESS_SINK, params))
    }

    @Test
    fun applyProgressMapsAllSlidersAcrossFullRangeAndPreservesLockAccent() {
        val locked = CrownMaterialParams.default().copy(lockAccent = true)

        val highlightMax = CrownMaterialWorkshopMapping.applyProgress(locked, CrownMaterialSlider.TOP_HIGHLIGHT, 100)
        assertEquals(1f, highlightMax.topHighlight, 0.0001f)
        assertTrue(highlightMax.lockAccent)

        val thicknessMin = CrownMaterialWorkshopMapping.applyProgress(locked, CrownMaterialSlider.THICKNESS, 0)
        val thicknessMax = CrownMaterialWorkshopMapping.applyProgress(locked, CrownMaterialSlider.THICKNESS, 100)
        assertEquals(0f, thicknessMin.thicknessDp, 0.0001f)
        assertEquals(8f, thicknessMax.thicknessDp, 0.0001f)

        val glowRadiusMax = CrownMaterialWorkshopMapping.applyProgress(locked, CrownMaterialSlider.GLOW_RADIUS, 100)
        assertEquals(24f, glowRadiusMax.glowRadiusDp, 0.0001f)

        val strengthZero = CrownMaterialWorkshopMapping.applyProgress(locked, CrownMaterialSlider.GLOW_STRENGTH, 0)
        val strengthMax = CrownMaterialWorkshopMapping.applyProgress(locked, CrownMaterialSlider.GLOW_STRENGTH, 100)
        assertEquals(0f, strengthZero.glowStrength, 0.0001f)
        assertEquals(1f, strengthMax.glowStrength, 0.0001f)
        assertTrue(strengthMax.lockAccent)

        val scaleMin = CrownMaterialWorkshopMapping.applyProgress(locked, CrownMaterialSlider.PRESS_SCALE, 0)
        val scaleDefault = CrownMaterialWorkshopMapping.applyProgress(locked, CrownMaterialSlider.PRESS_SCALE, 70)
        val scaleMax = CrownMaterialWorkshopMapping.applyProgress(locked, CrownMaterialSlider.PRESS_SCALE, 100)
        assertEquals(0.80f, scaleMin.pressScale, 0.0001f)
        assertEquals(0.94f, scaleDefault.pressScale, 0.0001f)
        assertEquals(1.00f, scaleMax.pressScale, 0.0001f)

        val sinkMax = CrownMaterialWorkshopMapping.applyProgress(locked, CrownMaterialSlider.PRESS_SINK, 100)
        assertEquals(6f, sinkMax.pressSinkDp, 0.0001f)
    }

    @Test
    fun formatValueMatchesWorkshopLabels() {
        val params = CrownMaterialParams.default()
        assertEquals("0.34", CrownMaterialWorkshopMapping.formatValue(CrownMaterialSlider.TOP_HIGHLIGHT, params))
        assertEquals("2.0dp", CrownMaterialWorkshopMapping.formatValue(CrownMaterialSlider.THICKNESS, params))
        assertEquals("8dp", CrownMaterialWorkshopMapping.formatValue(CrownMaterialSlider.GLOW_RADIUS, params))
        assertEquals("0.6", CrownMaterialWorkshopMapping.formatValue(CrownMaterialSlider.GLOW_STRENGTH, params))
        assertEquals("0.94", CrownMaterialWorkshopMapping.formatValue(CrownMaterialSlider.PRESS_SCALE, params))
        assertEquals("1.5dp", CrownMaterialWorkshopMapping.formatValue(CrownMaterialSlider.PRESS_SINK, params))

        // Progress 33 maps to 7.92dp and still displays the contract's 8dp default label.
        val radiusAt33 = CrownMaterialWorkshopMapping.applyProgress(
            params, CrownMaterialSlider.GLOW_RADIUS, 33
        )
        assertEquals(7.92f, radiusAt33.glowRadiusDp, 0.0001f)
        assertEquals("8dp", CrownMaterialWorkshopMapping.formatValue(CrownMaterialSlider.GLOW_RADIUS, radiusAt33))
        val radiusAt50 = CrownMaterialWorkshopMapping.applyProgress(
            params, CrownMaterialSlider.GLOW_RADIUS, 50
        )
        assertEquals("12dp", CrownMaterialWorkshopMapping.formatValue(CrownMaterialSlider.GLOW_RADIUS, radiusAt50))
        val strengthAt0 = CrownMaterialWorkshopMapping.applyProgress(
            params, CrownMaterialSlider.GLOW_STRENGTH, 0
        )
        assertEquals("0.0", CrownMaterialWorkshopMapping.formatValue(CrownMaterialSlider.GLOW_STRENGTH, strengthAt0))
    }

    @Test
    fun progressRoundTripsAfterApplyProgress() {
        val params = CrownMaterialParams.default()
        for (slider in CrownMaterialSlider.values()) {
            for (progress in listOf(0, 25, 50, 70, 100)) {
                val updated = CrownMaterialWorkshopMapping.applyProgress(params, slider, progress)
                assertEquals(
                    "slider=$slider progress=$progress",
                    progress,
                    CrownMaterialWorkshopMapping.progressFor(slider, updated)
                )
            }
        }
    }

    @Test
    fun progressClampsOutOfRangeInputs() {
        val params = CrownMaterialParams.default()
        val low = CrownMaterialWorkshopMapping.applyProgress(params, CrownMaterialSlider.TOP_HIGHLIGHT, -20)
        val high = CrownMaterialWorkshopMapping.applyProgress(params, CrownMaterialSlider.TOP_HIGHLIGHT, 240)
        assertEquals(0f, low.topHighlight, 0.0001f)
        assertEquals(1f, high.topHighlight, 0.0001f)
        assertEquals(0, CrownMaterialWorkshopMapping.progressFor(CrownMaterialSlider.TOP_HIGHLIGHT, low))
        assertEquals(100, CrownMaterialWorkshopMapping.progressFor(CrownMaterialSlider.TOP_HIGHLIGHT, high))
    }
}
