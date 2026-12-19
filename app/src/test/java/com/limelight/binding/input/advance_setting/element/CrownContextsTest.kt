package com.limelight.binding.input.advance_setting.element

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CrownContextsTest {
    private fun expectIllegal(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun defaultModelAndResolutionPreferLastActiveLayerThenBase() {
        val model = CrownContexts()
        assertEquals(listOf(CrownSet("base", "默认")), model.sets)
        assertTrue(model.overrides.isEmpty())

        val withLayers = model.addLayer("base", "瞄准").addLayer("base", "连发")
        val aim = withLayers.sets.first().layers[0].id
        val burst = withLayers.sets.first().layers[1].id
        assertNotEquals(aim, burst)

        val bound = withLayers
            .bind(1L, "base", "", "element_value", CrownOverride("k51", "W"))
            .bind(1L, "base", aim, "element_value", CrownOverride("k87", "F"))
            .bind(1L, "base", burst, "element_value", CrownOverride("k52", "X"))
        assertEquals(CrownOverride("k51", "W"), bound.get(1L, "base", "", "element_value"))
        assertEquals(CrownOverride("k87", "F"), bound.get(1L, "base", aim, "element_value"))
        assertNull(bound.get(1L, "base", burst, "element_up_value"))

        assertEquals(CrownOverride("k51", "W"), bound.resolve(1L, "base", emptyList(), "element_value"))
        assertEquals(CrownOverride("k51", "W"), bound.resolve(1L, "base", listOf("missing", ""), "element_value"))
        assertEquals(CrownOverride("k87", "F"), bound.resolve(1L, "base", listOf(aim), "element_value"))
        assertEquals(CrownOverride("k52", "X"), bound.resolve(1L, "base", listOf(aim, burst), "element_value"))
        assertEquals(CrownOverride("k87", "F"), bound.resolve(1L, "base", listOf(burst, aim), "element_value"))
        assertNull(bound.resolve(1L, "base", listOf(aim), "element_up_value"))

        val disabled = bound
            .bind(1L, "base", "", "element_value", CrownOverride("null", "禁用"))
            .bind(1L, "base", aim, "element_value", null)
        assertEquals(CrownOverride("null", "禁用"), disabled.resolve(1L, "base", emptyList(), "element_value"))
        assertEquals(CrownOverride("null", "禁用"), disabled.resolve(1L, "base", listOf(aim), "element_value"))
        assertNull(disabled.get(1L, "base", aim, "element_value"))
        val inherited = disabled.bind(1L, "base", "", "element_value", null)
        assertNull(inherited.get(1L, "base", "", "element_value"))
        assertEquals(CrownOverride("k52", "X"), inherited.get(1L, "base", burst, "element_value"))
        assertTrue(inherited.bind(1L, "base", burst, "element_value", null).overrides.isEmpty())
    }

    @Test
    fun namesIdsCapacitiesAndUnsupportedBindingsAreValidated() {
        val model = CrownContexts()
        assertEquals("瞄准", model.addLayer("base", "  瞄准  ").sets[0].layers[0].name)
        expectIllegal { model.addLayer("base", "   ") }
        expectIllegal { model.addLayer("base", "x".repeat(17)) }
        expectIllegal { model.addLayer("base", "瞄准").addLayer("base", "瞄准") }
        expectIllegal { model.addLayer("missing", "瞄准") }
        expectIllegal { model.renameLayer("base", "missing", "新名") }
        expectIllegal { model.renameSet("base", "  ") }
        expectIllegal { model.addLayer("base", "瞄\n准") }
        expectIllegal { model.renameSet("base", "主\t集") }
        expectIllegal { model.copySet("base", "副\u0007本", emptyMap()) }

        val renamed = model.renameSet("base", "主集")
        assertEquals("主集", renamed.sets[0].name)
        assertEquals("base", renamed.sets[0].id)

        var manyLayers = model
        for (index in 1..12) manyLayers = manyLayers.addLayer("base", "层$index")
        expectIllegal { manyLayers.addLayer("base", "层13") }
        expectIllegal { manyLayers.renameLayer("base", manyLayers.sets[0].layers[1].id, "层1") }

        var manySets = model
        for (index in 1..11) manySets = manySets.copySet("base", "集$index", emptyMap())
        assertEquals(12, manySets.sets.size)
        expectIllegal { manySets.copySet("base", "集12", emptyMap()) }
        expectIllegal { manySets.copySet("base", "集1", emptyMap()) }
        expectIllegal { manySets.deleteSet("missing") }
        assertEquals(11, manySets.deleteSet(manySets.sets.last().id).sets.size)

        val only = CrownContexts()
        expectIllegal { only.deleteSet("base") }
        expectIllegal { only.bind(1L, "base", "", "element_value", CrownOverride("DCS:42", "配置")) }
        expectIllegal { only.bind(1L, "base", "", "element_value", CrownOverride("gb12", "组")) }
        expectIllegal { only.bind(1L, "base", "", "element_unknown", CrownOverride("k51", "W")) }
        expectIllegal { only.bind(1L, "missing", "", "element_value", CrownOverride("k51", "W")) }
        expectIllegal { only.bind(1L, "base", "", "element_value", CrownOverride("@hold:missing", "层")) }
        val maxLabel = "x".repeat(256)
        assertEquals(
            CrownOverride("k51", maxLabel),
            only.bind(1L, "base", "", "element_value", CrownOverride("k51", maxLabel))
                .get(1L, "base", "", "element_value")
        )
        expectIllegal { only.bind(1L, "base", "", "element_value", CrownOverride("k51", "x".repeat(257))) }
    }

    @Test
    fun supportedTagsSlotsAndContextActions() {
        val validMacro = CrownBindingActions.encodeMacro(
            listOf(
                CrownBindingActions.Step.Input("k51", true),
                CrownBindingActions.Step.Input("k51", false)
            )
        )
        listOf(
            "k1", "k51", "k32767", "m1", "m5", "SU", "SD", "lt", "rt",
            "g1", "g4096", "g65535", "null", validMacro,
            "@set:base", "@hold:layer-1", "@toggle:layer-1"
        ).forEach { assertTrue(it, CrownContexts.supports(it)) }
        assertTrue(CrownOverride.supports("k51"))
        listOf("lt", "rt").forEach { tag ->
            val bound = CrownContexts().bind(1L, "base", "", "element_value", CrownOverride(tag, tag.uppercase()))
            assertEquals(CrownOverride(tag, tag.uppercase()), bound.get(1L, "base", "", "element_value"))
        }
        listOf(
            "", "k0", "k32768", "k-1", "m0", "m6", "g0", "g65536",
            "DCS:42", "gb12", "gb", "MMS", "CMS", "LS", "RS",
            "CLYR:base", "CHLD:aim", "CMAC:[]", "CMAC:[", " k51",
            "@set:", "@hold:", "@toggle:", "@set:a/b", "@other:x"
        ).forEach { assertFalse(it, CrownContexts.supports(it)) }

        val slots = listOf(
            "element_value", "element_up_value", "element_down_value",
            "element_left_value", "element_right_value", "element_middle_value"
        )
        assertEquals(slots, CrownContexts.SUPPORTED_SLOTS)
        slots.forEach {
            assertTrue(it, CrownContexts.isSupportedSlot(it))
            assertNotNullBinding(it)
        }
        assertFalse(CrownContexts.isSupportedSlot("element_other_value"))
    }

    private fun assertNotNullBinding(slot: String) {
        val bound = CrownContexts().bind(1L, "base", "", slot, CrownOverride("k51", "W"))
        assertEquals(CrownOverride("k51", "W"), bound.get(1L, "base", "", slot))
    }

    @Test
    fun copySetCopiesPortableOriginalsAndLayerReferencesButInheritsNonPortableOriginals() {
        val base = CrownContexts()
            .addLayer("base", "瞄准")
            .addLayer("base", "载具")
        val aim = base.sets[0].layers[0].id
        val model = base
            .bind(10L, "base", "", "element_value", CrownOverride("k51", "W"))
            .bind(10L, "base", aim, "element_value", CrownOverride("k87", "F"))
            .bind(10L, "base", "", "element_right_value", CrownOverride("@hold:$aim", "瞄准"))
            .bind(10L, "base", aim, "element_left_value", CrownOverride("@toggle:$aim", "锁定瞄准"))
            .bind(11L, "base", "", "element_down_value", CrownOverride("k30", "B"))
        val withExisting = model.copySet("base", "已有集", emptyMap())
        val existingId = withExisting.sets[1].id
        val withOther = withExisting.bind(
            10L, existingId, "", "element_middle_value", CrownOverride("m2", "中键")
        )
        val originals = mapOf(
            10L to mapOf(
                "element_value" to CrownOverride("k52", "X"),
                "element_up_value" to CrownOverride("DCS:7", "切配置"),
                "element_down_value" to CrownOverride("gb12", "组按键"),
                "element_left_value" to CrownOverride("null", "禁用")
            ),
            20L to mapOf(
                "element_middle_value" to CrownOverride("m3", "鼠标中键")
            )
        )
        val copied = withOther.copySet("base", "副本", originals)
        assertEquals(3, copied.sets.size)
        val copy = copied.sets[2]
        assertNotEquals("base", copy.id)
        assertNotEquals(existingId, copy.id)
        assertEquals("副本", copy.name)
        assertEquals(base.sets[0].layers.map { it.id }, copy.layers.map { it.id })
        assertEquals(base.sets[0].layers.map { it.name }, copy.layers.map { it.name })

        // Copying only appends the new set: every original override map stays intact.
        for ((elementId, elementOverrides) in withOther.overrides) {
            for ((key, value) in elementOverrides) {
                assertEquals("$elementId $key", value, copied.overrides[elementId]?.get(key))
            }
        }
        assertEquals(CrownOverride("k51", "W"), copied.get(10L, "base", "", "element_value"))
        assertEquals(CrownOverride("k87", "F"), copied.get(10L, "base", aim, "element_value"))
        assertEquals(CrownOverride("@hold:$aim", "瞄准"), copied.get(10L, "base", "", "element_right_value"))
        assertEquals(CrownOverride("@toggle:$aim", "锁定瞄准"), copied.get(10L, "base", aim, "element_left_value"))
        assertEquals(CrownOverride("k30", "B"), copied.get(11L, "base", "", "element_down_value"))
        assertEquals(CrownOverride("m2", "中键"), copied.get(10L, existingId, "", "element_middle_value"))

        assertEquals(CrownOverride("k51", "W"), copied.get(10L, copy.id, "", "element_value"))
        assertEquals(CrownOverride("k87", "F"), copied.get(10L, copy.id, aim, "element_value"))
        assertEquals(CrownOverride("null", "禁用"), copied.get(10L, copy.id, "", "element_left_value"))
        assertNull(copied.get(10L, copy.id, "", "element_up_value"))
        assertNull(copied.get(10L, copy.id, "", "element_down_value"))
        assertEquals(CrownOverride("@hold:$aim", "瞄准"), copied.resolve(10L, copy.id, emptyList(), "element_right_value"))
        assertEquals(CrownOverride("@toggle:$aim", "锁定瞄准"), copied.resolve(10L, copy.id, listOf(aim), "element_left_value"))
        assertEquals(CrownOverride("k30", "B"), copied.get(11L, copy.id, "", "element_down_value"))
        assertEquals(CrownOverride("m3", "鼠标中键"), copied.get(20L, copy.id, "", "element_middle_value"))

        // Deleting a layer in the source clears source references but leaves other sets intact.
        val sourceLayerDeleted = copied.deleteLayer("base", aim)
        assertNull(sourceLayerDeleted.get(10L, "base", "", "element_right_value"))
        assertNull(sourceLayerDeleted.get(10L, "base", aim, "element_value"))
        assertEquals(CrownOverride("k30", "B"), sourceLayerDeleted.get(11L, "base", "", "element_down_value"))
        assertEquals(CrownOverride("@hold:$aim", "瞄准"), sourceLayerDeleted.get(10L, copy.id, "", "element_right_value"))
        assertEquals(CrownOverride("@hold:$aim", "瞄准"), sourceLayerDeleted.get(10L, existingId, "", "element_right_value"))
        assertEquals(copy.layers.size, sourceLayerDeleted.sets[2].layers.size)
        assertEquals(CrownOverride("k87", "F"), sourceLayerDeleted.get(10L, copy.id, aim, "element_value"))
        assertEquals(
            CrownOverride("@toggle:$aim", "锁定瞄准"),
            sourceLayerDeleted.resolve(10L, copy.id, listOf(aim), "element_left_value")
        )
    }

    @Test
    fun deleteClearsSetAndLayerReferences() {
        val model = CrownContexts().addLayer("base", "瞄准")
        val aim = model.sets[0].layers[0].id
        val withSecond = model.copySet("base", "第二集", emptyMap())
        val secondId = withSecond.sets[1].id
        val filled = withSecond
            .bind(1L, "base", "", "element_value", CrownOverride("@set:$secondId", "切换"))
            .bind(1L, secondId, "", "element_value", CrownOverride("@set:base", "返回"))
            .bind(1L, "base", "", "element_up_value", CrownOverride("@hold:$aim", "瞄准"))
            .bind(1L, "base", "", "element_down_value", CrownOverride("@toggle:$aim", "切换"))
            .bind(1L, "base", aim, "element_value", CrownOverride("k51", "W"))

        val layerDeleted = filled.deleteLayer("base", aim)
        assertTrue(layerDeleted.sets[0].layers.isEmpty())
        assertNull(layerDeleted.get(1L, "base", "", "element_up_value"))
        assertNull(layerDeleted.get(1L, "base", "", "element_down_value"))
        assertNull(layerDeleted.get(1L, "base", aim, "element_value"))
        assertEquals(CrownOverride("@set:set-1", "切换"), layerDeleted.get(1L, "base", "", "element_value"))

        val setDeleted = filled.deleteSet(secondId)
        assertEquals(listOf("base"), setDeleted.sets.map { it.id })
        assertNull(setDeleted.get(1L, "base", "", "element_value"))
        assertEquals(CrownOverride("@hold:$aim", "瞄准"), setDeleted.get(1L, "base", "", "element_up_value"))
    }

    @Test
    fun encodeOnlyIncludesSelectedElementAndDecodeUsesProvidedRowIds() {
        val model = CrownContexts()
            .addLayer("base", "瞄准")
            .bind(7L, "base", "", "element_value", CrownOverride("k51", "W"))
            .bind(7L, "base", "layer-1", "element_up_value", CrownOverride("k87", "F"))
            .bind(8L, "base", "", "element_value", CrownOverride("k29", "A"))
        val encoded7 = model.encode(7L)
        assertTrue(encoded7.contains("\"version\":1"))
        assertTrue(encoded7.contains("\"sets\""))
        assertTrue(encoded7.contains("\"overrides\""))
        assertTrue(encoded7.contains("\"setId\":\"base\""))
        assertTrue(encoded7.contains("\"layerId\":\"layer-1\""))
        assertTrue(encoded7.contains("\"slot\":\"element_up_value\""))
        assertFalse(encoded7.contains("k29"))
        assertFalse(encoded7.contains("deviceId"))

        val decoded = CrownContexts.decode(mapOf(100L to encoded7, 200L to model.encode(8L)))
        assertEquals(model.sets, decoded.sets)
        assertEquals(
            CrownOverride("k51", "W"),
            decoded.get(100L, "base", "", "element_value")
        )
        assertEquals(
            CrownOverride("k87", "F"),
            decoded.get(100L, "base", "layer-1", "element_up_value")
        )
        assertEquals(
            CrownOverride("k29", "A"),
            decoded.get(200L, "base", "", "element_value")
        )
        assertNull(decoded.get(7L, "base", "", "element_value"))
    }

    @Test
    fun decodeSafelyFallsBackOnBadDataAndDropsInvalidOverrides() {
        assertEquals(CrownContexts(), CrownContexts.decode(emptyMap()))
        listOf("", "{", "[]", "{}", "null", "{\"version\":2,\"sets\":[]}").forEach {
            assertEquals(it, CrownContexts(), CrownContexts.decode(mapOf(1L to it)))
        }
        val valid = CrownContexts().bind(1L, "base", "", "element_value", CrownOverride("k51", "W")).encode(1L)
        assertEquals(1, CrownContexts.decode(mapOf(1L to "{bad", 2L to valid)).overrides[2L]?.size)

        val manuallyBuilt = valid.replace(
            "\"overrides\":[",
            "\"overrides\":[{\"setId\":\"base\",\"layerId\":\"\",\"slot\":\"element_value\",\"tag\":\"DCS:1\",\"label\":\"x\"}," +
                "{\"setId\":\"base\",\"layerId\":\"\",\"slot\":\"element_value\",\"tag\":\"gb1\",\"label\":\"x\"}," +
                "{\"setId\":\"base\",\"layerId\":\"\",\"slot\":\"element_other_value\",\"tag\":\"k52\",\"label\":\"x\"}," +
                "{\"setId\":\"base\",\"layerId\":\"missing\",\"slot\":\"element_value\",\"tag\":\"k53\",\"label\":\"x\"}," +
                "{\"setId\":\"base\",\"layerId\":\"\",\"slot\":\"element_up_value\",\"tag\":\"@set:missing\",\"label\":\"x\"}," +
                "{\"setId\":\"base\",\"layerId\":\"\",\"slot\":\"element_down_value\",\"tag\":\"m2\",\"label\":\"M\"},"
        )
        val filtered = CrownContexts.decode(mapOf(5L to manuallyBuilt))
        assertEquals(2, filtered.overrides[5L]?.size)
        assertEquals(CrownOverride("k51", "W"), filtered.get(5L, "base", "", "element_value"))
        assertEquals(CrownOverride("m2", "M"), filtered.get(5L, "base", "", "element_down_value"))
        assertNull(filtered.resolve(5L, "base", emptyList(), "element_up_value"))

        val trailing = valid + " trailing"
        assertEquals(CrownContexts(), CrownContexts.decode(mapOf(1L to trailing)))
        val longLabel = valid.replace("\"label\":\"W\"", "\"label\":\"${"x".repeat(257)}\"")
        assertEquals(CrownContexts(), CrownContexts.decode(mapOf(1L to longLabel)))
    }

    @Test
    fun layerStackOrdersActivationsKeepsHoldsAndToggleLocksIndependent() {
        val stack = CrownLayerStack()
        val otherStack = CrownLayerStack()
        val firstOwner = Any()
        val secondOwner = Any()
        assertTrue(stack.active.isEmpty())

        stack.hold("aim", firstOwner, true)
        stack.hold("rapid", secondOwner, true)
        stack.hold("aim", secondOwner, true)
        assertEquals(listOf("aim", "rapid"), stack.active)
        stack.hold("aim", firstOwner, false)
        assertEquals(listOf("aim", "rapid"), stack.active)
        stack.hold("aim", firstOwner, false)
        assertEquals(listOf("aim", "rapid"), stack.active)
        stack.hold("aim", secondOwner, false)
        assertEquals(listOf("rapid"), stack.active)

        // Locking while held keeps the layer active after the hold is released.
        stack.toggle("rapid")
        assertEquals(listOf("rapid"), stack.active)
        stack.hold("rapid", secondOwner, false)
        assertEquals(listOf("rapid"), stack.active)
        stack.toggle("rapid")
        assertTrue(stack.active.isEmpty())

        // Unlocking a still-held layer keeps it active until every hold source releases.
        stack.toggle("aim")
        assertEquals(listOf("aim"), stack.active)
        stack.hold("aim", firstOwner, true)
        stack.toggle("aim")
        assertEquals(listOf("aim"), stack.active)
        stack.hold("aim", firstOwner, false)
        assertTrue(stack.active.isEmpty())

        stack.hold("a", firstOwner, true)
        stack.hold("b", secondOwner, true)
        stack.toggle("a")
        stack.hold("a", secondOwner, true)
        stack.hold("a", firstOwner, false)
        assertEquals(listOf("a", "b"), stack.active)
        stack.hold("a", secondOwner, false)
        assertEquals(listOf("a", "b"), stack.active)
        stack.hold("b", secondOwner, false)
        assertEquals(listOf("a"), stack.active)
        stack.toggle("a")
        assertTrue(stack.active.isEmpty())

        stack.toggle("one")
        stack.hold("two", firstOwner, true)
        stack.clear()
        assertTrue(stack.active.isEmpty())
        assertTrue(otherStack.active.isEmpty())

        // Active is a cached read-only live view (no per-call list copy).
        stack.toggle("aim")
        val view = stack.active
        assertEquals(listOf("aim"), view)
        assertEquals(view, stack.active)
        try {
            @Suppress("UNCHECKED_CAST")
            val mutable = view as MutableList<String>
            mutable.add("other")
            fail("Active view must be read-only")
        } catch (_: UnsupportedOperationException) {
        }
        stack.clear()
        assertTrue(view.isEmpty())
        assertTrue(stack.active.isEmpty())
    }
}
