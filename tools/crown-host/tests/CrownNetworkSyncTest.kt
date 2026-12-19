package com.limelight.binding.input.advance_setting.element

import android.content.ContentValues
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.Log
import androidx.preference.PreferenceManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.limelight.binding.input.advance_setting.DirectConfigAction
import com.limelight.binding.input.advance_setting.sqlite.SuperConfigDatabaseHelper
import com.limelight.utils.ConfigurationSyncManager
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.security.SecureRandom

@RunWith(AndroidJUnit4::class)
class CrownNetworkSyncTest {
    private val testContext get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun encryptedDirectoryRoundTrip() {
        assertEquals("com.limelight.crown_host_test", testContext.packageName)
        val manager = ConfigurationSyncManager(testContext)
        val prefs = PreferenceManager.getDefaultSharedPreferences(testContext)
        val db = SuperConfigDatabaseHelper(testContext)
        val ownedIds = LinkedHashSet<Long>()
        try {
            assertTrue("Expected a blank independent test database", db.queryAllConfigIds().isEmpty())

            val primaryName = "crown-net-primary-${java.util.UUID.randomUUID()}"
            val targetName = "crown-net-target-${java.util.UUID.randomUUID()}"
            val targetConfigId = 1001L
            val primaryConfigId = 1002L
            ownedIds.add(targetConfigId)
            ownedIds.add(primaryConfigId)

            db.insertConfig(ContentValues().apply {
                put("config_id", targetConfigId)
                put("config_name", targetName)
                put("touch_enable", "true")
                put("touch_mode", "false")
                put("touch_sense", 55)
            })
            db.insertElement(DigitalCommonButton.getInitialInfo().apply {
                put("config_id", targetConfigId)
                put("element_id", 1L)
                put(Element.COLUMN_STRING_ELEMENT_TEXT, "第二配置按钮")
                put(Element.COLUMN_STRING_ELEMENT_VALUE, "k47")
            })

            db.insertConfig(ContentValues().apply {
                put("config_id", primaryConfigId)
                put("config_name", primaryName)
                put("touch_enable", "true")
                put("touch_mode", "false")
                put("touch_sense", 73)
                put("game_vibrator", "true")
                put("button_vibrator", "false")
                put("mouse_wheel_speed", 37)
                put("apply_touchpad_sensitivity", 1)
                put("apply_mouse_wheel_speed", 0)
                put("enhanced_touch", "true")
                put("quick_action_ids", "menu,back")
            })
            db.insertElement(DigitalCommonButton.getInitialInfo().apply {
                put("config_id", primaryConfigId)
                put("element_id", 101L)
                put(Element.COLUMN_STRING_ELEMENT_TEXT, "普通绑定")
                put(Element.COLUMN_STRING_ELEMENT_VALUE, "k51")
                put(Element.COLUMN_STRING_EXTRA_ATTRIBUTES, UNKNOWN_EXTENSION_JSON)
            })
            val holdSteps = listOf(
                CrownBindingActions.Step.Input("k51", true),
                CrownBindingActions.Step.Wait(40)
            )
            val holdMacro = CrownBindingActions.encodeMacro(holdSteps, hold = true)
            db.insertElement(DigitalCombineButton.getInitialInfo().apply {
                put("config_id", primaryConfigId)
                put("element_id", 102L)
                put(Element.COLUMN_STRING_ELEMENT_TEXT, "持续宏")
                put(Element.COLUMN_STRING_ELEMENT_VALUE, holdMacro)
            })
            db.insertElement(DigitalCommonButton.getInitialInfo().apply {
                put("config_id", primaryConfigId)
                put("element_id", 103L)
                put(Element.COLUMN_STRING_ELEMENT_TEXT, "切换第二配置")
                put(Element.COLUMN_STRING_ELEMENT_VALUE, DirectConfigAction.encode(targetConfigId))
            })
            assertEquals(2, db.queryAllConfigIds().size)
            Log.i(TAG, "phase=create configs=2 elements=4 result=ok")

            val password = randomPassword()
            assertTrue(ConfigurationSyncManager.canStoreExternalSyncPassword())
            assertTrue(manager.saveExternalSyncPassword(password))
            assertTrue(manager.hasExternalSyncPassword())
            assertTrue(
                prefs.edit()
                    .putString(ConfigurationSyncManager.PREF_EXTERNAL_SYNC_TREE_URI, TREE_URI)
                    .putBoolean(ConfigurationSyncManager.PREF_EXTERNAL_SNAPSHOT_ENABLED, true)
                    .putBoolean(ConfigurationSyncManager.PREF_BACKGROUND_SYNC_ENABLED, false)
                    .commit()
            )

            val exported = manager.exportSyncPackage()
            val expectedHash = manager.syncContentHash(exported)
            val preview = manager.previewSyncPackage(exported)
            assertFalse(preview.isEncrypted)
            assertEquals(2, preview.crownProfilesCount)
            Log.i(TAG, "phase=export crownProfiles=2 result=ok")

            val upload = manager.synchronizeWithExternalSnapshot()
            assertEquals(null, upload.errorMessage)
            assertTrue(upload.enabled && !upload.readExternal && upload.wroteExternal)
            assertEquals(expectedHash, upload.contentHash)
            Log.i(TAG, "phase=initial-sync wroteExternal=true result=ok")

            val readBack = waitForReadBack(manager, password, expectedHash)
            val unchanged = manager.synchronizeWithExternalSnapshot()
            assertEquals(null, unchanged.errorMessage)
            assertTrue(unchanged.readExternal && !unchanged.appliedMergedPackage && !unchanged.wroteExternal)
            assertEquals(upload.contentHash, unchanged.contentHash)
            Log.i(TAG, "phase=unchanged-sync readExternal=true redundantWrites=0 result=ok")
            db.deleteConfig(primaryConfigId)
            db.deleteConfig(targetConfigId)
            assertEquals(emptySet<Long>(), db.queryAllConfigIds().toSet())
            Log.i(TAG, "phase=delete-originals remaining=0 result=ok")

            val firstImport = manager.importSyncPackage(readBack, password)
            assertEquals(2, firstImport.crownProfilesImported)
            assertEquals(0, firstImport.crownProfilesFailed)
            val firstIds = verifyImportedState(
                db, primaryName, targetName, primaryConfigId, targetConfigId, holdMacro, holdSteps
            )
            ownedIds.add(firstIds.first)
            ownedIds.add(firstIds.second)
            Log.i(TAG, "phase=import-verify configs=2 dcsRemapped=true result=ok")

            val secondImport = manager.importSyncPackage(readBack, password)
            assertEquals(0, secondImport.crownProfilesFailed)
            val secondIds = verifyImportedState(
                db, primaryName, targetName, primaryConfigId, targetConfigId, holdMacro, holdSteps
            )
            ownedIds.add(secondIds.first)
            ownedIds.add(secondIds.second)
            Log.i(TAG, "phase=reimport-verify configs=2 duplicates=0 result=ok")
            Log.i(TAG, "result=PASS encrypted=true holdMacro=true dcsRemapped=true")
        } finally {
            try {
                check(
                    prefs.edit()
                        .remove(ConfigurationSyncManager.PREF_EXTERNAL_SYNC_TREE_URI)
                        .putBoolean(ConfigurationSyncManager.PREF_EXTERNAL_SNAPSHOT_ENABLED, false)
                        .putBoolean(ConfigurationSyncManager.PREF_BACKGROUND_SYNC_ENABLED, false)
                        .commit()
                ) { "Unable to disable external sync settings" }
                for (id in ownedIds) {
                    if (db.configExists(id)) db.deleteConfig(id)
                }
            } finally {
                db.close()
            }
        }
    }

    private fun verifyImportedState(
        db: SuperConfigDatabaseHelper,
        primaryName: String,
        targetName: String,
        originalPrimaryId: Long,
        originalTargetId: Long,
        expectedMacro: String,
        expectedMacroSteps: List<CrownBindingActions.Step>
    ): Pair<Long, Long> {
        val ids = db.queryAllConfigIds().toSet()
        assertEquals(2, ids.size)
        val primaryIds = ids.filter { db.queryConfigAttribute(it, "config_name", null) == primaryName }
        val targetIds = ids.filter { db.queryConfigAttribute(it, "config_name", null) == targetName }
        assertEquals(1, primaryIds.size)
        assertEquals(1, targetIds.size)
        val primaryId = primaryIds.single()
        val targetId = targetIds.single()
        assertTrue(primaryId != originalPrimaryId)
        assertTrue(targetId != originalTargetId)

        assertEquals("true", db.queryConfigAttribute(primaryId, "touch_enable", null))
        assertEquals(73, (db.queryConfigAttribute(primaryId, "touch_sense", null) as Number).toInt())
        assertEquals("true", db.queryConfigAttribute(primaryId, "game_vibrator", null))
        assertEquals("menu,back", db.queryConfigAttribute(primaryId, "quick_action_ids", null))

        val rows = db.queryAllElementIds(primaryId).associateWith {
            db.queryAllElementAttributes(primaryId, it)
        }
        assertEquals(3, rows.size)

        val ordinary = rows.values.single { it[Element.COLUMN_STRING_ELEMENT_TEXT] == "普通绑定" }
        assertEquals("k51", ordinary[Element.COLUMN_STRING_ELEMENT_VALUE])
        assertEquals(UNKNOWN_EXTENSION_JSON, ordinary[Element.COLUMN_STRING_EXTRA_ATTRIBUTES])
        val extras = JSONObject(ordinary[Element.COLUMN_STRING_EXTRA_ATTRIBUTES] as String)
        assertEquals("keep", extras.getJSONObject("crownUnknownSyncField").getString("label"))

        val macro = rows.values.single { it[Element.COLUMN_STRING_ELEMENT_TEXT] == "持续宏" }
        val storedMacro = macro[Element.COLUMN_STRING_ELEMENT_VALUE] as String
        assertEquals(expectedMacro, storedMacro)
        val parsedMacro = CrownBindingActions.parseMacro(storedMacro)
        assertTrue(parsedMacro.isValid)
        assertTrue(parsedMacro.hold)
        assertFalse(parsedMacro.repeat)
        assertEquals(expectedMacroSteps, parsedMacro.steps)

        val dcs = rows.values.single { it[Element.COLUMN_STRING_ELEMENT_TEXT] == "切换第二配置" }
        val storedDcs = dcs[Element.COLUMN_STRING_ELEMENT_VALUE] as String
        assertEquals(DirectConfigAction.encode(targetId), storedDcs)
        assertEquals(targetId, DirectConfigAction.parse(storedDcs))
        assertFalse(storedDcs.contains("DCS:p:"))

        val targetRows = db.queryAllElementIds(targetId).associateWith {
            db.queryAllElementAttributes(targetId, it)
        }
        assertEquals(1, targetRows.size)
        val targetRow = targetRows.values.single()
        assertEquals("第二配置按钮", targetRow[Element.COLUMN_STRING_ELEMENT_TEXT])
        assertEquals("k47", targetRow[Element.COLUMN_STRING_ELEMENT_VALUE])
        return primaryId to targetId
    }

    private fun waitForReadBack(
        syncManager: ConfigurationSyncManager,
        password: String,
        expectedHash: String
    ): String {
        val deadline = SystemClock.uptimeMillis() + READ_BACK_TIMEOUT_MS
        var attempts = 0
        while (true) {
            attempts++
            try {
                val plain = syncManager.readExternalSnapshot()
                assertEquals(expectedHash, syncManager.syncContentHash(plain))
                val raw = readRawExternalDocument(ConfigurationSyncManager.DEFAULT_FILE_NAME)
                assertTrue(ConfigurationSyncManager.isEncryptedSyncPackage(raw))
                val preview = syncManager.previewSyncPackage(raw, password)
                assertTrue(preview.isEncrypted)
                assertEquals(2, preview.crownProfilesCount)
                var wrongPasswordRejected = false
                try {
                    syncManager.decryptEncryptedSyncPackage(raw, password + "-wrong")
                } catch (_: JSONException) {
                    wrongPasswordRejected = true
                }
                assertTrue("Wrong password must be rejected", wrongPasswordRejected)
                assertEquals(plain, syncManager.decryptEncryptedSyncPackage(raw, password))
                Log.i(TAG, "phase=encrypted-check result=ok")
                Log.i(TAG, "phase=read-back attempts=$attempts result=ok")
                return plain
            } catch (e: IOException) {
                if (SystemClock.uptimeMillis() >= deadline) {
                    val failure = AssertionError(
                        "External snapshot not ready within ${READ_BACK_TIMEOUT_MS / 1000}s (attempts=$attempts)"
                    )
                    failure.initCause(e)
                    throw failure
                }
                Thread.sleep(200L)
            }
        }
    }

    private fun readRawExternalDocument(displayName: String): String {
        val treeUri = Uri.parse(TREE_URI)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri)
        )
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME
        )
        var documentUri: Uri? = null
        testContext.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            if (idColumn < 0 || nameColumn < 0) return@use
            while (cursor.moveToNext()) {
                if (cursor.getString(nameColumn) == displayName) {
                    documentUri = DocumentsContract.buildDocumentUriUsingTree(
                        treeUri,
                        cursor.getString(idColumn)
                    )
                    break
                }
            }
        }
        val uri = documentUri ?: throw IOException("External snapshot document not listed")
        return testContext.contentResolver.openInputStream(uri)
            ?.bufferedReader(Charsets.UTF_8)
            ?.use { it.readText() }
            ?: throw IOException("Unable to open external snapshot document")
    }

    private fun randomPassword(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString(separator = "") { "%02x".format(it) }
    }

    private companion object {
        const val TAG = "CrownHostTest"
        const val TREE_URI = "content://com.limelight.crown_host_test.documents/tree/root"
        const val READ_BACK_TIMEOUT_MS = 10_000L
        const val UNKNOWN_EXTENSION_JSON =
            """{"materialPreset":"frosted_glass","refW":1600,"refH":720,"crownUnknownSyncField":{"enabled":true,"label":"keep"}}"""
    }
}
