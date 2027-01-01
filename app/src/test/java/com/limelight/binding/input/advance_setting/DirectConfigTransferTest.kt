package com.limelight.binding.input.advance_setting

import com.limelight.binding.input.advance_setting.element.CrownBindingActions
import com.limelight.binding.input.advance_setting.element.WheelPadBindings
import com.limelight.binding.input.advance_setting.share.CrownCompatibleBindings
import com.limelight.utils.MathUtils
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DirectConfigTransferTest {
    private fun payload(value: String, elementType: Int? = null): String {
        val settings = "{\"config_id\":10}"
        val element = JSONObject().put("element_value", value).put("element_text", "DCS:0")
        if (elementType != null) element.put("element_type", elementType)
        val elements = JSONArray().put(element).toString()
        return JSONObject().put("version", 1).put("settings", settings).put("elements", elements)
            .put("md5", MathUtils.computeMD5("1$settings$elements")).toString()
    }

    private fun decodedBackupElement(payload: String): JSONObject {
        val decoded = JSONObject(CrownCompatibleBindings.decode(payload))
        return JSONArray(decoded.getString("elements")).getJSONObject(0)
    }

    @Test fun standaloneImportNeverTrustsForeignNumericOrPortableIds() {
        assertEquals("DCS:disabled", DirectConfigTransfer.forImport("DCS:0", false))
        assertEquals("DCS:disabled", DirectConfigTransfer.forImport("DCS:p:other", false))
        assertEquals("DCS:disabled", DirectConfigTransfer.forImport("DCS:0", true))
    }

    @Test fun wheelCombinationsPreserveOtherKeysGroupsAndLabels() {
        assertEquals("k111+DCS:disabled|DCS:42,gb9|Group",
            DirectConfigTransfer.forImport("k111+DCS:0|DCS:42,gb9|Group", false))
        assertEquals("CSW", DirectConfigTransfer.forImport("CSW", false))
    }

    @Test fun oldPayloadWithoutDirectActionsIsByteIdentical() {
        val original = payload("k111")
        assertEquals(original, DirectConfigTransfer.forBackup(original, emptyMap()))
    }

    @Test fun backupUsesExistingStableIdentityAndUpdatesChecksum() {
        val exported = JSONObject(DirectConfigTransfer.forBackup(payload("DCS:0"), mapOf(0L to "profile-B")))
        val element = JSONArray(exported.getString("elements")).getJSONObject(0)
        assertEquals("DCS:p:profile-B", element.getString("element_value"))
        assertEquals("DCS:0", element.getString("element_text"))
        assertEquals(MathUtils.computeMD5("1${exported.getString("settings")}${exported.getString("elements")}"),
            exported.getString("md5"))
        assertEquals("DCS:999", DirectConfigTransfer.restoreValue(
            DirectConfigTransfer.forImport(element.getString("element_value"), true),
            emptyMap(), mapOf("profile-B" to 999L)))
    }

    @Test fun missingTargetNeverFallsBackToRecipientDefaultConfig() {
        assertEquals("DCS:disabled", DirectConfigTransfer.restoreValue(
            "DCS:p:missing", emptyMap(), mapOf("recipient-default" to 0L)))
        val exported = JSONObject(DirectConfigTransfer.forBackup(payload("DCS:999"), emptyMap()))
        assertEquals("DCS:disabled", JSONArray(exported.getString("elements"))
            .getJSONObject(0).getString("element_value"))
    }

    @Test fun replacementAndDeletionOnlyChangeKnownLocalTargetsOnce() {
        assertEquals("DCS:20+DCS:disabled+DCS:50|Label", DirectConfigTransfer.restoreValue(
            "DCS:10+DCS:30+DCS:50|Label", mapOf(10L to 20L, 20L to 40L, 30L to null), emptyMap()))
    }

    @Test fun portableIdentityEscapesWheelSeparators() {
        val identity = "profile +,|中文"
        val exported = JSONObject(DirectConfigTransfer.forBackup(payload("k111+DCS:0|Label"), mapOf(0L to identity)))
        val value = JSONArray(exported.getString("elements")).getJSONObject(0).getString("element_value")
        assertEquals("k111+DCS:91|Label", DirectConfigTransfer.restoreValue(value, emptyMap(), mapOf(identity to 91L)))
    }

    @Test fun importAndRestoreMapActionsAfterLegacyAttachmentsWithoutTouchingNames() {
        val macro = CrownBindingActions.encodeMacro(listOf(
            CrownBindingActions.Step.Input("k51", true),
            CrownBindingActions.Step.Input("k51", false)
        ))
        val macroStored = WheelPadBindings.serialize(listOf(macro))
        val value = listOf(
            macroStored,
            "@hold:L|k65+DCS:0|旧名+DCS:9",
            "@toggle:L/k51+DCS:1|新名+@hold:L",
            "@switch:L|DCS:2",
            "DCS:3+DCS:4|显示",
            "",
            "k47+"
        ).joinToString(",")
        val sanitized = listOf(
            macroStored,
            "@hold:L|k65+DCS:disabled|旧名+DCS:9",
            "@toggle:L/k51+DCS:disabled|新名+@hold:L",
            "@switch:L|DCS:2",
            "DCS:disabled+DCS:disabled|显示",
            "",
            "k47+"
        ).joinToString(",")
        assertEquals(sanitized, DirectConfigTransfer.forImport(value, false))
        assertEquals(sanitized, DirectConfigTransfer.forImport(value, true))
        assertEquals(listOf(
            macroStored,
            "@hold:L|k65+DCS:10|旧名+DCS:9",
            "@toggle:L/k51+DCS:disabled|新名+@hold:L",
            "@switch:L|DCS:2",
            "DCS:13+DCS:disabled|显示",
            "",
            "k47+"
        ).joinToString(","), DirectConfigTransfer.restoreValue(
            value, mapOf(0L to 10L, 1L to null, 3L to 13L, 4L to null), emptyMap()
        ))
    }

    @Test fun nonWheelRawMacrosAndLabelsKeepOriginalCompatibility() {
        val rawMacro = CrownBindingActions.encodeMacro(listOf(
            CrownBindingActions.Step.Input("k51", true),
            CrownBindingActions.Step.Wait(45),
            CrownBindingActions.Step.Input("k51", false)
        ))
        assertEquals(rawMacro, DirectConfigTransfer.forImport(rawMacro, false))
        val macroPayload = payload(rawMacro, 0)
        val backedUp = DirectConfigTransfer.forBackup(macroPayload, emptyMap())
        assertEquals(rawMacro, decodedBackupElement(backedUp).getString("element_value"))
        assertEquals("k51|DCS:0+DCS:1", DirectConfigTransfer.forImport("k51|DCS:0+DCS:1", false))
        assertEquals("DCS:disabled|DCS:5", DirectConfigTransfer.forImport("DCS:0|DCS:5", false))
    }

    @Test fun backupAndRestoreShareWheelBoundaryAndKeepTargetLimits() {
        val source = "@hold:L|k65+DCS:0|旧名+DCS:9,@toggle:L/k51+DCS:999|显示+保留,,"
        val exported = DirectConfigTransfer.forBackup(payload(source, 54), mapOf(0L to "profile-B"))
        val portable = decodedBackupElement(exported).getString("element_value")
        assertEquals("@hold:L|k65+DCS:p:profile-B|旧名+DCS:9,@toggle:L/k51+DCS:disabled|显示+保留,,", portable)
        assertEquals(portable, DirectConfigTransfer.forImport(portable, true))
        assertEquals(
            "@hold:L|k65+DCS:disabled|旧名+DCS:9,@toggle:L/k51+DCS:disabled|显示+保留,,",
            DirectConfigTransfer.forImport(portable, false)
        )
        assertEquals(
            "@hold:L|k65+DCS:91|旧名+DCS:9,@toggle:L/k51+DCS:disabled|显示+保留,,",
            DirectConfigTransfer.restoreValue(portable, emptyMap(), mapOf("profile-B" to 91L))
        )
    }
}
