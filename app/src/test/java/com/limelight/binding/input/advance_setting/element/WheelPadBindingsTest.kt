package com.limelight.binding.input.advance_setting.element

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WheelPadBindingsTest {
    @Test fun popupCommitsOneFullLoopAndNeverPartiallyExecutesAHoldChord() {
        val press = CrownBindingActions.Step.Input("k51", true)
        val steps = listOf(CrownBindingActions.Step.Wait(100), press, press.copy(down = false))
        val loop = CrownBindingActions.encodeMacro(steps, repeat = true)
        val hold = CrownBindingActions.encodeMacro(listOf(press), hold = true)
        assertEquals("k59+${CrownBindingActions.encodeMacro(steps)}", WheelPadBindings.popupAction("k59+$loop"))
        assertEquals(null, WheelPadBindings.popupAction("k59+$hold"))
        assertEquals("gb42", WheelPadBindings.popupAction("gb42"))
        assertEquals("k59+$hold", WheelPadBindings.load(WheelPadBindings.serialize(listOf("k59+$hold", "m1")), null, 2).values[0])
    }

    @Test fun macroCommasNeverSplitNeighbouringSectorsOrChangeChordKeys() {
        val macro = CrownBindingActions.encodeMacro(listOf(
            CrownBindingActions.Step.Input("k51", true), CrownBindingActions.Step.Wait(45),
            CrownBindingActions.Step.Input("k51", false)
        ))
        val sectors = listOf("gb42", "k59+$macro+m1", "", macro, "k32", "")
        val stored = WheelPadBindings.serialize(sectors)
        assertEquals(sectors.size - 1, stored.count { it == ',' })
        val loaded = WheelPadBindings.load(stored, null, sectors.size)
        assertEquals(sectors, loaded.values)
        assertEquals(stored, WheelPadBindings.serialize(loaded.values))
    }

    @Test
    fun emptyAndTrailingSlotsRetainTheirBindings() {
        val loaded = WheelPadBindings.load("k51,,k47,", null, 4)
        assertEquals(listOf("k51", "", "k47", ""), loaded.values)
        assertEquals(listOf("", "", "", ""), loaded.names)
    }

    @Test
    fun legacyInlineNamesKeepTheirSectorAndPipeCharacters() {
        val loaded = WheelPadBindings.load("k51|Up,gb42|Group|extra,,k47", null, 4)
        assertEquals(listOf("k51", "gb42", "", "k47"), loaded.values)
        assertEquals(listOf("Up", "Group|extra", "", ""), loaded.names)
    }

    @Test
    fun separateNamesPreserveCommasAndOverrideLegacyNames() {
        val loaded = WheelPadBindings.load("k51|Old,,gb42", listOf("Up,", "", "Group|one,two"), 3)
        assertEquals(listOf("k51", "", "gb42"), loaded.values)
        assertEquals(listOf("Up,", "", "Group|one,two"), loaded.names)
    }

    @Test
    fun missingValuesAndShortNameArraysArePaddedIndependently() {
        val loaded = WheelPadBindings.load("k51", listOf("First", "Second"), 4)
        assertEquals(listOf("k51", "null", "null", "null"), loaded.values)
        assertEquals(listOf("First", "Second", "", ""), loaded.names)
        assertEquals(listOf("null", "null"), WheelPadBindings.load(null, null, 2).values)
    }

    @Test
    fun excessSavedSlotsCannotBreakCountReductionOrReappearOnExpansion() {
        val loaded = WheelPadBindings.load("k51|Up,k32|Right,k47|Down,k29|Left,k30,k31,k32", null, 4)
        assertEquals(listOf("k51", "k32", "k47", "k29"), loaded.values)
        assertEquals(listOf("Up", "Right", "Down", "Left"), loaded.names)
        WheelPadBindings.resize(loaded.values, loaded.names, 2)
        assertEquals(listOf("k51", "k32"), loaded.values)
        assertEquals(listOf("Up", "Right"), loaded.names)
        WheelPadBindings.resize(loaded.values, loaded.names, 3)
        assertEquals(listOf("k51", "k32", "null"), loaded.values)
        assertEquals(listOf("Up", "Right", ""), loaded.names)
    }

    @Test
    fun resizingUnequalListsPreservesExistingSlotsWithoutUnderflow() {
        val values = mutableListOf("k51", "k32", "k47", "k29", "k30")
        val names = mutableListOf("First")
        WheelPadBindings.resize(values, names, 2)
        assertEquals(listOf("k51", "k32"), values)
        assertEquals(listOf("First", ""), names)
    }

    @Test
    fun layerActionsEscapeAttachmentPipesAndMacroCommasPerSectorAndChord() {
        val macro = CrownBindingActions.encodeMacro(listOf(
            CrownBindingActions.Step.Input("k51", true),
            CrownBindingActions.Step.Wait(45),
            CrownBindingActions.Step.Input("k51", false)
        ))
        val sectors = listOf(
            "@toggle:L|k51",
            "@hold:layer-2|$macro",
            "k59+@switch:L|m1+k32",
            "",
            "@toggle:layer-9",
            "gb42"
        )
        val stored = WheelPadBindings.serialize(sectors)
        assertEquals("@toggle:L/k51,", WheelPadBindings.serialize(listOf("@toggle:L|k51", "")))
        assertTrue(stored.startsWith("@toggle:L/k51,@hold:layer-2/CMAC:"))
        assertEquals(sectors.size - 1, stored.count { it == ',' })
        assertTrue(stored.contains("%2C"))
        val loaded = WheelPadBindings.load(stored, null, sectors.size)
        assertEquals(sectors, loaded.values)
        assertEquals(stored, WheelPadBindings.serialize(loaded.values))
    }

    @Test
    fun legacyLayerAttachmentsAndInlineNamesRemainRecognizable() {
        val loaded = WheelPadBindings.load(
            "@toggle:L|k51,@hold:L|k32|Up,@switch:L|Name,k59+@toggle:L|k51|held,k47",
            null,
            5
        )
        assertEquals(listOf(
            "@toggle:L|k51", "@hold:L|k32", "@switch:L", "k59+@toggle:L|k51", "k47"
        ), loaded.values)
        assertEquals(listOf("", "Up", "Name", "held", ""), loaded.names)
    }

    @Test
    fun separateNamesOverrideLegacyLayerAttachmentNames() {
        val loaded = WheelPadBindings.load(
            "@toggle:L|k51,@hold:L|k32|Legacy",
            listOf("Toggle", "Hold"),
            2
        )
        assertEquals(listOf("@toggle:L|k51", "@hold:L|k32"), loaded.values)
        assertEquals(listOf("Toggle", "Hold"), loaded.names)
    }

    @Test
    fun plainKeyNamesAndLayerIdsAreNotGloballyDecoded() {
        val plain = WheelPadBindings.load("k51%2C,k51%7C", null, 2)
        assertEquals(listOf("k51%2C", "k51%7C"), plain.values)
        assertEquals("k51%2C,k51%7C", WheelPadBindings.serialize(plain.values))

        val action = "@toggle:L%2Cx|k51"
        val stored = WheelPadBindings.serialize(listOf(action, ""))
        assertEquals("@toggle:L%2Cx/k51,", stored)
        assertEquals(action, WheelPadBindings.load(stored, null, 2).values[0])

        val literalPercentLayerId = "@toggle:L%7Ck51"
        val storedLiteral = WheelPadBindings.serialize(listOf(literalPercentLayerId, ""))
        assertEquals("$literalPercentLayerId,", storedLiteral)
        assertEquals(literalPercentLayerId, WheelPadBindings.load(storedLiteral, null, 2).values[0])
        assertEquals(literalPercentLayerId, WheelPadBindings.load(literalPercentLayerId, null, 2).values[0])

        val attachedToPercentLayerId = "$literalPercentLayerId|k32"
        val storedAttached = WheelPadBindings.serialize(listOf(attachedToPercentLayerId, ""))
        assertEquals("$literalPercentLayerId/k32,", storedAttached)
        assertEquals(attachedToPercentLayerId, WheelPadBindings.load(storedAttached, null, 2).values[0])

        val rawPercentMacro = "CMAC:%2C"
        val storedMacro = WheelPadBindings.serialize(listOf(rawPercentMacro, ""))
        assertEquals("CMAC:%252C,", storedMacro)
        assertEquals(rawPercentMacro, WheelPadBindings.load(storedMacro, null, 2).values[0])
    }

    @Test
    fun popupRejectsHoldsAndNormalizesRepeatedAttachedOrDirectMacrosOnce() {
        val press = CrownBindingActions.Step.Input("k51", true)
        val steps = listOf(press, press.copy(down = false))
        val once = CrownBindingActions.encodeMacro(steps)
        val repeated = CrownBindingActions.encodeMacro(steps, repeat = true)
        val held = CrownBindingActions.encodeMacro(listOf(press), hold = true)

        assertEquals("@toggle:L|$once", WheelPadBindings.popupAction("@toggle:L|$repeated"))
        assertNull(WheelPadBindings.popupAction("@toggle:L|$held"))
        assertNull(WheelPadBindings.popupAction("@toggle:L|CMAC:not-json"))
        assertNull(WheelPadBindings.popupAction("CMAC:not-json"))
        assertNull(WheelPadBindings.popupAction("k59+$held"))
        assertEquals("k59+$once", WheelPadBindings.popupAction("k59+$repeated"))
        assertEquals(
            "@toggle:L|$once+k59",
            WheelPadBindings.popupAction("@toggle:L|$repeated+k59")
        )
        assertEquals(
            "k59+$once+@hold:L|m1",
            WheelPadBindings.popupAction("k59+$repeated+@hold:L|m1")
        )
        assertEquals("@toggle:L|k51", WheelPadBindings.popupAction("@toggle:L|k51"))
    }
}
