package com.limelight.binding.input.advance_setting.element

import android.content.ContentValues
import android.content.Intent
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.preference.PreferenceManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.limelight.Game
import com.limelight.R
import com.limelight.binding.PlatformBinding
import com.limelight.binding.video.MediaCodecDecoderRenderer
import com.limelight.binding.input.advance_setting.sqlite.SuperConfigDatabaseHelper
import com.limelight.utils.Dialog
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Independent-package real Sunshine stream test for shared Crown keys and held macros.
 * Host-side checks confirm received events through the localhost check endpoint.
 */
@RunWith(AndroidJUnit4::class)
class CrownLiveStreamTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val testContext get() = instrumentation.targetContext.also {
        check(it.packageName == "com.limelight.crown_host_test")
    }

    @Test
    fun prepareIdentity() {
        val context = testContext
        val certificate = PlatformBinding.getCryptoProvider(context).getClientCertificate()
        assertNotNull("Client certificate must be generated", certificate)
        assertTrue("Persisted client certificate file must exist", File(context.filesDir, "client.crt").isFile)
        assertTrue("Persisted client key file must exist", File(context.filesDir, "client.key").isFile)
        val reloaded = PlatformBinding.getCryptoProvider(context).getClientCertificate()
        assertArrayEquals("Client certificate must be stable across providers",
            certificate.encoded, reloaded.encoded)
        Log.i(TAG, "phase=identity result=ok")
    }

    @Test
    fun sharedKeysAndHeldMacroAcrossDisconnect() {
        val arguments = InstrumentationRegistry.getArguments()
        val networkCut = arguments.getString("outage") == "network"
        val appId = arguments.getString("appId")?.toIntOrNull()
            ?: throw AssertionError("appId argument must be a decimal integer")
        val hostUuid = arguments.getString("uuid")?.takeIf { it.isNotBlank() }
            ?: throw AssertionError("Missing uuid argument")
        val certBase64 = arguments.getString("cert")?.takeIf { it.isNotBlank() }
            ?: throw AssertionError("Missing cert argument")
        val serverCert = Base64.decode(certBase64, Base64.NO_WRAP)
        assertTrue("cert argument must decode to DER bytes", serverCert.isNotEmpty())

        val profileId = System.currentTimeMillis()
        configureStreamPreferences(profileId)
        var firstScenario: ActivityScenario<Game>? = null
        var secondScenario: ActivityScenario<Game>? = null
        try {
            val database = SuperConfigDatabaseHelper(testContext)
            try {
                assertTrue("Expected a blank independent test database",
                    database.queryAllConfigIds().isEmpty())
                createProfile(database, profileId)
            } finally {
                database.close()
            }
            Log.i(TAG, "phase=profile elements=3 result=ok")

            firstScenario = ActivityScenario.launch<Game>(
                buildLaunchIntent(appId, hostUuid, serverCert)
            )
            waitForConnected(firstScenario, CONNECT_TIMEOUT_MS)
            loadProfileOnRealPath(firstScenario, profileId)
            waitForProfileLayout(firstScenario, PROFILE_TIMEOUT_MS)

            var sharedDownTime = 0L
            firstScenario.onActivity { game ->
                val layer = requireLayer(game)
                val elements = requireProfileElements(game)
                val controller = requireController(game)
                sharedDownTime = SystemClock.uptimeMillis()
                dispatchTouches(
                    layer,
                    listOf(POINTER_A to elements.getValue(A1_ELEMENT_ID)),
                    MotionEvent.ACTION_DOWN,
                    sharedDownTime,
                    sharedDownTime
                )
                dispatchTouches(
                    layer,
                    listOf(
                        POINTER_A to elements.getValue(A1_ELEMENT_ID),
                        POINTER_B to elements.getValue(A2_ELEMENT_ID)
                    ),
                    MotionEvent.ACTION_POINTER_DOWN or
                        (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    sharedDownTime,
                    sharedDownTime + 10L
                )
                assertTrue("First A button must be pressed",
                    elements.getValue(A1_ELEMENT_ID).isPressed)
                assertTrue("Second A button must be pressed",
                    elements.getValue(A2_ELEMENT_ID).isPressed)
                assertEquals("Two A buttons must share one active key",
                    setOf(KEY_A), routerActiveKeys(controller))
                assertTrue("No macro should be active",
                    routerMacroExecutors(controller).isEmpty())
            }
            checkHost("first")

            firstScenario.onActivity { game ->
                val layer = requireLayer(game)
                val elements = requireProfileElements(game)
                val controller = requireController(game)
                dispatchTouches(
                    layer,
                    listOf(
                        POINTER_A to elements.getValue(A1_ELEMENT_ID),
                        POINTER_B to elements.getValue(A2_ELEMENT_ID)
                    ),
                    MotionEvent.ACTION_POINTER_UP or
                        (0 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    sharedDownTime,
                    sharedDownTime + 20L
                )
                assertFalse("Released first A button must not be pressed",
                    elements.getValue(A1_ELEMENT_ID).isPressed)
                assertTrue("Remaining second A button must stay pressed",
                    elements.getValue(A2_ELEMENT_ID).isPressed)
                assertEquals("Shared A key must stay down while one finger remains",
                    setOf(KEY_A), routerActiveKeys(controller))
                assertTrue("No macro should be active",
                    routerMacroExecutors(controller).isEmpty())
            }
            checkHost("partial")

            firstScenario.onActivity { game ->
                val layer = requireLayer(game)
                val elements = requireProfileElements(game)
                val controller = requireController(game)
                dispatchTouches(
                    layer,
                    listOf(POINTER_B to elements.getValue(A2_ELEMENT_ID)),
                    MotionEvent.ACTION_UP,
                    sharedDownTime,
                    sharedDownTime + 30L
                )
                assertProfileIdle(elements, controller)
            }
            checkHost("released")

            var macroDownTime = 0L
            firstScenario.onActivity { game ->
                assertTrue("Stream must be connected before the host cut stage",
                    game.connected)
                val layer = requireLayer(game)
                val elements = requireProfileElements(game)
                val controller = requireController(game)
                macroDownTime = SystemClock.uptimeMillis()
                dispatchTouches(
                    layer,
                    listOf(POINTER_A to elements.getValue(MACRO_ELEMENT_ID)),
                    MotionEvent.ACTION_DOWN,
                    macroDownTime,
                    macroDownTime
                )
                assertTrue("Held macro button must be pressed",
                    elements.getValue(MACRO_ELEMENT_ID).isPressed)
                assertEquals("Macro must press W immediately",
                    setOf(KEY_W), routerActiveKeys(controller))
                assertEquals("Held macro executor must be running",
                    1, routerMacroExecutors(controller).size)
                assertFalse("Q must not be pressed before the macro wait finishes",
                    routerActiveKeys(controller).contains(KEY_Q))
                if (networkCut) {
                    val fingers = listOf(POINTER_A to elements.getValue(MACRO_ELEMENT_ID),
                        POINTER_B to elements.getValue(A1_ELEMENT_ID),
                        2 to elements.getValue(A2_ELEMENT_ID))
                    for (index in 1..2) {
                        dispatchTouches(layer, fingers.take(index + 1), MotionEvent.ACTION_POINTER_DOWN or
                            (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), macroDownTime,
                            SystemClock.uptimeMillis())
                    }
                    assertTrue("All three controls must be held", fingers.all { it.second.isPressed })
                    assertEquals(setOf(KEY_A, KEY_W), routerActiveKeys(controller))
                    val owners = routerOwners(controller)
                    assertEquals(2, owners.ownersOf(CrownInputOwners.Channel(
                        CrownInputOwners.Kind.KEY, KEY_A.toInt())).size)
                    assertEquals(1, owners.ownersOf(CrownInputOwners.Channel(
                        CrownInputOwners.Kind.KEY, KEY_W.toInt())).size)
                    assertEquals(1, routerMacroExecutors(controller).size)
                    Log.i(TAG, "phase=held fingers=3 sharedA=2 W=true executors=1")
                }
            }
            // Keep the macro finger down across the host-side cut and restore.
            checkHost("cut")
            waitForDisconnected(firstScenario, DISCONNECT_TIMEOUT_MS)

            firstScenario.onActivity { game ->
                val elements = requireProfileElements(game)
                val controller = requireController(game)
                assertProfileIdle(elements, controller)
            }
            Log.i(TAG, "phase=cut-cleanup result=ok")
            if (networkCut) checkHost("restore")

            firstScenario.close()
            firstScenario = null

            secondScenario = ActivityScenario.launch<Game>(
                buildLaunchIntent(appId, hostUuid, serverCert)
            )
            waitForConnected(secondScenario, CONNECT_TIMEOUT_MS)
            loadProfileOnRealPath(secondScenario, profileId)
            waitForProfileLayout(secondScenario, PROFILE_TIMEOUT_MS)

            secondScenario.onActivity { game ->
                assertProfileIdle(requireProfileElements(game), requireController(game))
            }
            checkHost("clean")
            secondScenario.onActivity { game ->
                assertTrue(game.connected)
                assertProfileIdle(requireProfileElements(game), requireController(game))
            }

            var plainADownTime = 0L
            secondScenario.onActivity { game ->
                val layer = requireLayer(game)
                val elements = requireProfileElements(game)
                val controller = requireController(game)
                plainADownTime = SystemClock.uptimeMillis()
                dispatchTouches(
                    layer,
                    listOf(POINTER_A to elements.getValue(A1_ELEMENT_ID)),
                    MotionEvent.ACTION_DOWN,
                    plainADownTime,
                    plainADownTime
                )
                assertTrue("Repeated A press must press its control",
                    elements.getValue(A1_ELEMENT_ID).isPressed)
                assertEquals("Repeated A press must emit A down",
                    setOf(KEY_A), routerActiveKeys(controller))
                assertTrue("Repeated A press must not start a macro",
                    routerMacroExecutors(controller).isEmpty())
            }
            secondScenario.onActivity { game ->
                val layer = requireLayer(game)
                val elements = requireProfileElements(game)
                val controller = requireController(game)
                dispatchTouches(
                    layer,
                    listOf(POINTER_A to elements.getValue(A1_ELEMENT_ID)),
                    MotionEvent.ACTION_UP,
                    plainADownTime,
                    plainADownTime + 10L
                )
                assertProfileIdle(elements, controller)
            }
            Log.i(TAG, "phase=a-repeat result=ok")

            var plainMacroDownTime = 0L
            secondScenario.onActivity { game ->
                val layer = requireLayer(game)
                val elements = requireProfileElements(game)
                val controller = requireController(game)
                plainMacroDownTime = SystemClock.uptimeMillis()
                dispatchTouches(
                    layer,
                    listOf(POINTER_A to elements.getValue(MACRO_ELEMENT_ID)),
                    MotionEvent.ACTION_DOWN,
                    plainMacroDownTime,
                    plainMacroDownTime
                )
                assertTrue("Repeated macro press must press its control",
                    elements.getValue(MACRO_ELEMENT_ID).isPressed)
                assertEquals("Repeated macro press must emit W down",
                    setOf(KEY_W), routerActiveKeys(controller))
                assertEquals("Repeated macro executor must be running",
                    1, routerMacroExecutors(controller).size)
            }
            secondScenario.onActivity { game ->
                val layer = requireLayer(game)
                val elements = requireProfileElements(game)
                val controller = requireController(game)
                dispatchTouches(
                    layer,
                    listOf(POINTER_A to elements.getValue(MACRO_ELEMENT_ID)),
                    MotionEvent.ACTION_UP,
                    plainMacroDownTime,
                    plainMacroDownTime + 10L
                )
                assertProfileIdle(elements, controller)
            }
            Log.i(TAG, "phase=macro-repeat result=ok")

            checkHost("done")
            Log.i(TAG, "result=PASS stages=${if (networkCut) 7 else 6}")
        } finally {
            try {
                firstScenario?.close()
                secondScenario?.close()
            } finally {
                SuperConfigDatabaseHelper(testContext).use { database ->
                    database.deleteConfig(profileId)
                }
            }
        }
    }

    private fun createProfile(database: SuperConfigDatabaseHelper, profileId: Long) {
        database.insertConfig(ContentValues().apply {
            put("config_id", profileId)
            put("config_name", "Crown live stream")
            put("touch_enable", "true")
            put("touch_mode", "false")
            put("touch_sense", 100)
        })
        val holdMacro = CrownBindingActions.encodeMacro(
            listOf(
                CrownBindingActions.Step.Input("k51", true),
                CrownBindingActions.Step.Wait(30_000),
                CrownBindingActions.Step.Input("k45", true)
            ),
            hold = true
        )
        val bindings = listOf(
            Triple(A1_ELEMENT_ID, KEY_A_TAG, "A1"),
            Triple(A2_ELEMENT_ID, KEY_A_TAG, "A2"),
            Triple(MACRO_ELEMENT_ID, holdMacro, "Held macro")
        )
        bindings.forEachIndexed { index, (elementId, binding, label) ->
            val ratio = (index + 1f) / (bindings.size + 1f)
            val extras = """{"refW":1280,"refH":720,"anchorX":$ratio,"anchorY":0.5,"relW":0.13,"relH":0.13}"""
            database.insertElement(DigitalCommonButton.getInitialInfo().apply {
                put("config_id", profileId)
                put("element_id", elementId)
                put(Element.COLUMN_STRING_ELEMENT_VALUE, binding)
                put(Element.COLUMN_STRING_ELEMENT_TEXT, label)
                put(Element.COLUMN_INT_ELEMENT_CENTRAL_X, (1280f * ratio).toInt())
                put(Element.COLUMN_INT_ELEMENT_CENTRAL_Y, 360)
                put(Element.COLUMN_STRING_EXTRA_ATTRIBUTES, extras)
            })
        }
    }

    private fun configureStreamPreferences(profileId: Long) {
        val preferences = PreferenceManager.getDefaultSharedPreferences(testContext)
        val committed = preferences.edit()
            .putString("list_resolution", "640x360")
            .putString("list_fps", "30")
            .putInt("seekbar_bitrate_kbps", 2000)
            .putString("video_format", "neverh265")
            .putBoolean("checkbox_enable_hdr", false)
            .putString("list_hdr_mode", "0")
            .putBoolean("checkbox_host_audio", true)
            .putString("list_audio_config", "2")
            .putString("list_audio_codec", "auto")
            .putBoolean("checkbox_enable_audio_passthrough", false)
            .putBoolean("checkbox_enable_audiofx", false)
            .putBoolean("checkbox_enable_spatializer", false)
            .putBoolean("checkbox_enable_mic", false)
            .putBoolean("checkbox_audio_vibration", false)
            .putBoolean("checkbox_show_onscreen_controls", false)
            .putBoolean("checkbox_show_onscreen_keyboard", true)
            .putBoolean("checkbox_enable_perf_overlay", false)
            .putBoolean("checkbox_enable_jitter_monitor", false)
            .putBoolean("checkbox_enable_pip", false)
            .putBoolean("checkbox_adaptive_bitrate", false)
            .putBoolean("checkbox_enable_metered_bitrate", false)
            .putBoolean("use_external_display", false)
            .putBoolean("checkbox_control_only", false)
            .putBoolean("checkbox_clipboard_sync_text", false)
            .putBoolean("checkbox_clipboard_sync_image", false)
            .putBoolean("checkbox_enable_float_ball", false)
            .putBoolean("checkbox_usb_driver", false)
            .putBoolean("checkbox_dualsense_wireless_bridge", false)
            .putBoolean("checkbox_config_sync_auto_snapshot", false)
            .putBoolean("checkbox_config_sync_background_sync", false)
            .putBoolean("checkbox_config_sync_external_snapshot", false)
            .putLong("current_config_id", profileId)
            .commit()
        assertTrue("Failed to persist stream preferences", committed)
    }

    private fun buildLaunchIntent(appId: Int, hostUuid: String, serverCert: ByteArray): Intent =
        Intent(testContext, Game::class.java).apply {
            putExtra(Game.EXTRA_HOST, "10.0.2.2")
            putExtra(Game.EXTRA_PORT, 49389)
            putExtra(Game.EXTRA_HTTPS_PORT, 49384)
            putExtra(Game.EXTRA_APP_NAME, "Desktop")
            putExtra(Game.EXTRA_APP_ID, appId)
            putExtra(Game.EXTRA_APP_HDR, false)
            putExtra(Game.EXTRA_UNIQUEID, "0123456789abcdef")
            putExtra(Game.EXTRA_PC_UUID, hostUuid)
            putExtra(Game.EXTRA_PC_NAME, "CrownLab")
            putExtra(Game.EXTRA_SERVER_CERT, serverCert)
        }

    private fun loadProfileOnRealPath(scenario: ActivityScenario<Game>, profileId: Long) {
        scenario.onActivity { game ->
            game.initializeControllerManager()
            val manager = game.controllerManager
                ?: throw AssertionError("ControllerManager must be initialized")
            manager.show()
            val controller = manager.elementController
                ?: throw AssertionError("ElementController must be initialized")
            assertEquals("Persisted selection", profileId, manager.pageConfigController!!.currentConfigId)
            assertEquals("Expected the isolated profile to be active",
                profileId, controller.elements.firstOrNull()?.configId)
        }
    }

    private fun waitForConnected(scenario: ActivityScenario<Game>, timeoutMs: Long) {
        val renderer = Game::class.java.getDeclaredField("decoderRenderer").apply { isAccessible = true }
        val firstFrame = MediaCodecDecoderRenderer::class.java.getDeclaredField("firstFrameDelivered")
            .apply { isAccessible = true }
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            var connected = false
            scenario.onActivity { game ->
                connected = game.connected && renderer.get(game)?.let { firstFrame.getBoolean(it) } == true
            }
            if (connected) {
                Log.i(TAG, "phase=connected firstFrameDelivered=true")
                return
            }
            Thread.sleep(100L)
        }
        throw AssertionError("No connected Game with a rendered video frame within ${timeoutMs}ms")
    }

    private fun waitForDisconnected(scenario: ActivityScenario<Game>, timeoutMs: Long) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            var connected = true
            scenario.onActivity { game ->
                connected = game.connected || !game.displayedFailureDialog || !Dialog.hasVisibleDialog()
            }
            if (!connected) return
            Thread.sleep(100L)
        }
        throw AssertionError("No disconnect with a visible termination dialog within ${timeoutMs}ms")
    }

    private fun waitForProfileLayout(scenario: ActivityScenario<Game>, timeoutMs: Long) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            var ready = false
            scenario.onActivity { game ->
                val layer = game.findViewById<View>(R.id.layer_2_element)
                val controller = game.controllerManager?.elementController
                ready = layer != null && controller != null &&
                    layer.isShown && layer.width > 0 && layer.height > 0 &&
                    controller.elements.size == 3 &&
                    controller.elements.all {
                        it.isShown && it.width > 0 && it.height > 0
                    }
            }
            if (ready) return
            Thread.sleep(50L)
        }
        throw AssertionError("Crown profile layout did not become ready within ${timeoutMs}ms")
    }

    private fun checkHost(stage: String) {
        val connection = URL("$HOST_CHECK_BASE/check/$stage").openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 5_000
            connection.readTimeout = HOST_READ_TIMEOUT_MS
            connection.useCaches = false
            val status = connection.responseCode
            if (status != HttpURLConnection.HTTP_OK) {
                throw AssertionError("Host check '$stage' failed with HTTP $status")
            }
            connection.inputStream.use { it.readBytes() }
            Log.i(TAG, "phase=$stage result=ok")
        } finally {
            connection.disconnect()
        }
    }

    private fun requireController(game: Game): ElementController =
        game.controllerManager?.elementController
            ?: throw AssertionError("ElementController must be initialized")

    private fun requireLayer(game: Game): FrameLayout =
        game.findViewById<FrameLayout?>(R.id.layer_2_element)
            ?: throw AssertionError("Crown element layer is missing")

    private fun requireProfileElements(game: Game): Map<Long, Element> {
        val controller = requireController(game)
        val byId = controller.elements.associateBy {
            it.elementId ?: throw AssertionError("Loaded element has no id")
        }
        assertEquals("Expected the three isolated profile elements",
            setOf(A1_ELEMENT_ID, A2_ELEMENT_ID, MACRO_ELEMENT_ID), byId.keys)
        return byId
    }

    private fun assertProfileIdle(elements: Map<Long, Element>, controller: ElementController) {
        for ((id, element) in elements) {
            assertFalse("Element $id must not remain pressed", element.isPressed)
        }
        assertTrue("Router active keys must be empty", routerActiveKeys(controller).isEmpty())
        assertTrue("Router owners must be empty", routerOwners(controller).activeChannels().isEmpty())
        assertTrue("Router macro executors must be empty",
            routerMacroExecutors(controller).isEmpty())
    }

    private fun dispatchTouches(
        layer: FrameLayout,
        points: List<Pair<Int, View>>,
        action: Int,
        downTime: Long,
        eventTime: Long
    ) {
        assertTrue("At least one touch point is required", points.isNotEmpty())
        val properties = Array(points.size) { index ->
            MotionEvent.PointerProperties().apply {
                id = points[index].first
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coordinates = Array(points.size) { index ->
            val target = points[index].second
            val targetLocation = IntArray(2).also { target.getLocationInWindow(it) }
            val layerLocation = IntArray(2).also { layer.getLocationInWindow(it) }
            MotionEvent.PointerCoords().apply {
                x = targetLocation[0] - layerLocation[0] + target.width / 2f
                y = targetLocation[1] - layerLocation[1] + target.height / 2f
                pressure = 1f
                size = 1f
            }
        }
        val event = MotionEvent.obtain(
            downTime,
            eventTime,
            action,
            points.size,
            properties,
            coordinates,
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )
        try {
            assertTrue(
                "Crown layer must consume touch action ${action and MotionEvent.ACTION_MASK}",
                layer.dispatchTouchEvent(event)
            )
        } finally {
            event.recycle()
        }
    }

    private fun actionRouter(controller: ElementController): Any {
        val field = ElementController::class.java.declaredFields.firstOrNull {
            it.name == "actionRouter" || it.name == "actionRouter\$delegate"
        } ?: throw AssertionError("actionRouter field not found")
        field.isAccessible = true
        val raw = field.get(controller) ?: throw AssertionError("actionRouter is null")
        val router = if (raw is Lazy<*>) raw.value else raw
        return router ?: throw AssertionError("actionRouter delegate is not initialized")
    }

    private fun routerOwners(controller: ElementController): CrownInputOwners {
        val router = actionRouter(controller)
        val field = router.javaClass.getDeclaredField("inputOwners").apply { isAccessible = true }
        return field.get(router) as CrownInputOwners
    }

    @Suppress("UNCHECKED_CAST")
    private fun routerActiveKeys(controller: ElementController): Set<Short> {
        val router = actionRouter(controller)
        val field = router.javaClass.getDeclaredField("activeKeys").apply { isAccessible = true }
        return (field.get(router) as Set<Short>).toSet()
    }

    @Suppress("UNCHECKED_CAST")
    private fun routerMacroExecutors(controller: ElementController): Set<Any> {
        val router = actionRouter(controller)
        val field = router.javaClass.getDeclaredField("macroExecutors").apply {
            isAccessible = true
        }
        return (field.get(router) as Set<Any>).toSet()
    }

    private companion object {
        const val TAG = "CrownHostTest"
        const val HOST_CHECK_BASE = "http://127.0.0.1:49732"
        const val HOST_READ_TIMEOUT_MS = 35_000
        const val CONNECT_TIMEOUT_MS = 30_000L
        const val DISCONNECT_TIMEOUT_MS = 15_000L
        const val PROFILE_TIMEOUT_MS = 5_000L

        const val A1_ELEMENT_ID = 1L
        const val A2_ELEMENT_ID = 2L
        const val MACRO_ELEMENT_ID = 3L
        const val KEY_A_TAG = "k29"
        val KEY_A: Short = 29.toShort()
        val KEY_W: Short = 51.toShort()
        val KEY_Q: Short = 45.toShort()
        const val POINTER_A = 0
        const val POINTER_B = 1
    }
}
