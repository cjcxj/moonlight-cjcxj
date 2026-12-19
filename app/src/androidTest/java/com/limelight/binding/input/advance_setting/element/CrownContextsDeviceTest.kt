package com.limelight.binding.input.advance_setting.element

import android.content.ContentValues
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.inspector.WindowInspector
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.allViews
import androidx.core.view.children
import androidx.preference.PreferenceManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.limelight.R
import com.limelight.binding.input.advance_setting.share.CrownProfileShareManager
import com.limelight.binding.input.advance_setting.sqlite.SuperConfigDatabaseHelper
import com.limelight.preferences.CrownEditorActivity
import com.limelight.preferences.PreferenceConfiguration
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CrownContextsDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val slot = Element.COLUMN_STRING_ELEMENT_VALUE
    private val extras = Element.COLUMN_STRING_EXTRA_ATTRIBUTES
    private val sample = "动作集体验 · 步行与载具"

    private fun editor(combination: Boolean = false, switch: Boolean = false, joystick: Boolean = false, test: (ActivityScenario<CrownEditorActivity>, SuperConfigDatabaseHelper, Long) -> Unit) {
        val profile = -System.currentTimeMillis()
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val language = PreferenceConfiguration.LANGUAGE_PREF_STRING
        val previous = prefs.getString(language, null)
        SuperConfigDatabaseHelper(context).use { db ->
            try {
                if (captureEnabled()) prefs.edit().putString(language, "zh-CN").apply()
                db.insertConfig(ContentValues().apply {
                    put("config_id", profile)
                    put("config_name", sample)
                    put("touch_enable", "true")
                })
                val keys = listOf("跳跃" to "k62", "瞄准" to "null", "技能" to "null", "载具" to "null", "锁定" to "null")
                val positions = listOf(.79 to .61, .16 to .61, .16 to .34, .82 to .29, .32 to .61)
                keys.forEachIndexed { i, (name, key) ->
                    val (x, y) = positions[i]
                    val template = if (combination && i == 0) DigitalCombineButton.getInitialInfo().apply {
                        put(Element.COLUMN_STRING_ELEMENT_UP_VALUE, "k45")
                    } else if (joystick && i == 0) DigitalMovableButton.getInitialInfo().apply {
                        put(Element.COLUMN_INT_ELEMENT_MODE, 1)
                    } else if (switch && i == 4) DigitalSwitchButton.getInitialInfo() else DigitalCommonButton.getInitialInfo()
                    db.insertElement(template.apply {
                        put("config_id", profile)
                        put("element_id", i + 1L)
                        put(Element.COLUMN_STRING_ELEMENT_TEXT, name)
                        put(slot, key)
                        put(Element.COLUMN_INT_ELEMENT_CENTRAL_X, (1600 * x).toInt())
                        put(Element.COLUMN_INT_ELEMENT_CENTRAL_Y, (720 * y).toInt())
                        put(Element.COLUMN_INT_ELEMENT_WIDTH, 136)
                        put(Element.COLUMN_INT_ELEMENT_HEIGHT, 136)
                        put(extras, """{"refW":1600,"refH":720,"anchorX":$x,"anchorY":$y,"relW":0.19,"relH":0.19,"unknown":"keep"}""")
                    })
                }
                ActivityScenario.launch<CrownEditorActivity>(CrownEditorActivity.createIntent(context, profile)).use {
                    it.awaitEditorWindow()
                    test(it, db, profile)
                }
            } finally {
                if (captureEnabled()) prefs.edit().putString(language, previous).apply()
                db.deleteConfig(profile)
            }
        }
    }

    private fun CrownEditorActivity.controller(): ElementController {
        val first = findViewById<FrameLayout>(R.id.layer_2_element).children.filterIsInstance<Element>().first()
        return Element::class.java.getDeclaredField("elementController").apply { isAccessible = true }
            .get(first) as ElementController
    }

    private fun ElementController.sampleBindings(): CrownContexts {
        val base = contexts.setId
        var model = contexts.model.renameSet(base, "步行").addLayer(base, "瞄准").addLayer(base, "技能")
        val (aim, skill) = model.sets.first().layers
        model = model.bind(1, base, aim.id, slot, CrownOverride("k59", "屏息"))
            .bind(1, base, skill.id, slot, CrownOverride("k31", "滑铲"))
            .bind(2, base, "", slot, CrownOverride("@hold:${aim.id}", "瞄准"))
            .bind(3, base, "", slot, CrownOverride("@hold:${skill.id}", "技能"))
            .bind(5, base, "", slot, CrownOverride("@toggle:${aim.id}", "锁定"))
            .copySet(base, "载具", contexts.originals())
        val car = model.sets.last().id
        return model.bind(1, car, "", slot, CrownOverride("k51", "加速"))
            .bind(2, car, "", slot, CrownOverride("k47", "刹车"))
            .bind(3, car, "", slot, CrownOverride("k29", "左转"))
            .bind(5, car, "", slot, CrownOverride("k32", "右转"))
            .bind(4, car, "", slot, CrownOverride("@set:$base", "步行"))
            .bind(4, base, "", slot, CrownOverride("@set:$car", "载具"))
    }

    private fun ElementController.button(id: Long) = elements.single { it.elementId == id }

    private fun View.event(action: Int, down: Long = SystemClock.uptimeMillis()): Long {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, width / 2f, height / 2f, 0)
        try {
            assertTrue(onTouchEvent(event))
        } finally {
            event.recycle()
        }
        return down
    }

    private fun View.tap() = event(MotionEvent.ACTION_UP, event(MotionEvent.ACTION_DOWN))

    private fun ElementController.router(): CrownActionRouter {
        val delegate = ElementController::class.java.getDeclaredField("actionRouter\$delegate").apply { isAccessible = true }
        return (delegate.get(this) as Lazy<*>).value as CrownActionRouter
    }

    private fun ElementController.assertKeys(vararg keys: Int) {
        assertEquals(keys.map { it.toShort() }.toSet(), router().activeKeys.toSet())
    }

    @Test fun latchedToggleRespondsToEachTapAndClearsOnSetChange() = editor(switch = true) { scenario, _, _ ->
        scenario.onActivity { activity ->
            with(activity.controller()) {
                assertTrue(contexts.save(sampleBindings()))
                enterPlaytest()
                button(5).tap()
                assertEquals(1, contexts.activeLayers.size)
                button(5).tap()
                assertTrue(contexts.activeLayers.isEmpty())
                button(5).tap()
                button(4).tap()
                assertFalse(button(5).isPressed)
                assertTrue(contexts.activeLayers.isEmpty())
                button(5).tap()
                assertKeys(32)
                button(4).tap()
                assertKeys()
                assertFalse(button(5).isPressed)
            }
        }
    }

    @Test fun switchCancellationDoesNotInvertFutureTaps() = editor(switch = true) { scenario, _, _ ->
        scenario.onActivity { activity ->
            with(activity.controller()) {
                assertTrue(contexts.save(sampleBindings()))
                enterPlaytest()
                val key = button(5)
                val down = key.event(MotionEvent.ACTION_DOWN)
                assertEquals(1, contexts.activeLayers.size)
                key.event(MotionEvent.ACTION_CANCEL, down)
                assertFalse(key.isPressed)
                assertTrue("Cancelled switch left a locked layer", contexts.activeLayers.isEmpty())
                key.tap()
                assertTrue(key.isPressed)
                assertEquals(1, contexts.activeLayers.size)
                key.tap()
                assertTrue(contexts.activeLayers.isEmpty())
            }
        }
    }

    @Test fun setChangeCancelsForwardedJoystickTouchExactlyOnce() = editor(joystick = true) { scenario, _, _ ->
        scenario.onActivity { activity ->
            with(activity.controller()) {
                assertTrue(contexts.save(sampleBindings()))
                enterPlaytest()
                val key = button(1) as DigitalMovableButton
                val actions = mutableListOf<Int>()
                val times = mutableListOf<Long>()
                val positions = mutableListOf<Pair<Float, Float>>()
                var accept = true
                val target = DigitalMovableButton.JoystickTarget(activity.window.decorView) {
                    actions.add(it.actionMasked)
                    times.add(it.downTime)
                    positions.add(it.x to it.y)
                    accept
                }
                key.joystickTarget = { target }
                val first = key.event(MotionEvent.ACTION_DOWN)
                fun move(time: Long, delta: Float) {
                    val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE,
                        key.width / 2f + delta, key.height / 2f, 0)
                    try { key.onTouchEvent(event) } finally { event.recycle() }
                }
                move(first, 20f)
                assertKeys(62)
                button(4).tap()
                assertKeys()
                key.event(MotionEvent.ACTION_UP, first)
                cancelActiveInput()
                assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_CANCEL), actions)
                assertEquals(listOf(first, first, first), times)
                assertEquals(positions[1], positions[2])
                assertEquals(20f, positions[1].first - positions[0].first, 0.01f)
                actions.clear()
                key.tap()
                cancelActiveInput()
                assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), actions)
                actions.clear()
                key.event(MotionEvent.ACTION_CANCEL, key.event(MotionEvent.ACTION_DOWN))
                cancelActiveInput()
                assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), actions)
                actions.clear()
                val outside = key.event(MotionEvent.ACTION_DOWN)
                move(outside, target.view.width.toFloat())
                move(outside, 10f)
                key.event(MotionEvent.ACTION_UP, outside)
                cancelActiveInput()
                assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), actions)
                actions.clear()
                accept = false
                key.event(MotionEvent.ACTION_DOWN)
                cancelActiveInput()
                assertEquals(listOf(MotionEvent.ACTION_DOWN), actions)
            }
        }
    }

    @Test fun setChangeInsideCombinationStopsRemainingSlots() = editor(combination = true) { scenario, _, _ ->
        scenario.onActivity { activity ->
            with(activity.controller()) {
                val model = sampleBindings()
                val target = model.sets.last().id
                val second = Element.COLUMN_STRING_ELEMENT_UP_VALUE
                assertTrue(contexts.save(model.bind(1, contexts.setId, "", slot, CrownOverride("@set:$target", "切换"))
                    .bind(1, target, "", second, CrownOverride("k33", "E"))))
                enterPlaytest()
                button(1).tap()
                assertEquals(target, contexts.setId)
                assertKeys()
                val next = button(1).event(MotionEvent.ACTION_DOWN)
                assertKeys(51, 33)
                button(1).event(MotionEvent.ACTION_UP, next)
                assertKeys()
            }
        }
    }

    @Test fun disabledLayerBlocksFallbackAndSetSwitchCancelsHeldMacro() = editor { scenario, _, _ ->
        scenario.onActivity { activity ->
            with(activity.controller()) {
                val model = sampleBindings()
                val base = model.sets.first()
                val macro = CrownBindingActions.encodeMacro(listOf(
                    CrownBindingActions.Step.Input("k45", true), CrownBindingActions.Step.Wait(5000),
                    CrownBindingActions.Step.Input("k46", true)
                ), hold = true)
                assertTrue(contexts.save(model
                    .bind(1, base.id, base.layers.first().id, slot, CrownOverride(macro, "持续宏"))
                    .bind(1, base.id, base.layers.last().id, slot, CrownOverride("null", "禁用"))))
                enterPlaytest()
                button(2).event(MotionEvent.ACTION_DOWN)
                val skill = button(3).event(MotionEvent.ACTION_DOWN)
                button(1).tap()
                assertKeys()
                assertTrue(router().macroExecutors.isEmpty())
                button(3).event(MotionEvent.ACTION_UP, skill)
                val held = button(1).event(MotionEvent.ACTION_DOWN)
                assertKeys(45)
                assertEquals(1, router().macroExecutors.size)
                button(4).tap()
                button(1).event(MotionEvent.ACTION_UP, held)
                assertKeys()
                assertTrue(router().macroExecutors.isEmpty())
                assertTrue(contexts.activeLayers.isEmpty())
                assertFalse(button(1).isPressed)
            }
        }
    }

    @Test fun threeFingerWindowDispatchDoesNotRearmOldKeysAfterSetChange() = editor { scenario, _, _ ->
        scenario.onActivity { activity ->
            with(activity.controller()) {
                assertTrue(contexts.save(sampleBindings()))
                enterPlaytest()
                val down = SystemClock.uptimeMillis()
                var frame = 0L
                fun send(action: Int, vararg ids: Long) {
                    val props = Array(ids.size) { i -> MotionEvent.PointerProperties().apply {
                        id = ids[i].toInt()
                        toolType = MotionEvent.TOOL_TYPE_FINGER
                    } }
                    val coords = Array(ids.size) { i -> MotionEvent.PointerCoords().apply {
                        val target = button(ids[i])
                        val origin = IntArray(2).also { target.getLocationInWindow(it) }
                        x = origin[0] + target.width / 2f
                        y = origin[1] + target.height / 2f
                        pressure = 1f
                        size = 1f
                    } }
                    val event = MotionEvent.obtain(down, down + frame++, action, ids.size, props, coords,
                        0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
                    try { activity.window.decorView.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                val shift = MotionEvent.ACTION_POINTER_INDEX_SHIFT
                send(MotionEvent.ACTION_DOWN, 2)
                send(MotionEvent.ACTION_POINTER_DOWN or (1 shl shift), 2, 1)
                assertKeys(59)
                send(MotionEvent.ACTION_POINTER_DOWN or (2 shl shift), 2, 1, 4)
                assertEquals(contexts.model.sets.last().id, contexts.setId)
                assertKeys()
                send(MotionEvent.ACTION_POINTER_UP or (2 shl shift), 2, 1, 4)
                send(MotionEvent.ACTION_MOVE, 2, 1)
                send(MotionEvent.ACTION_POINTER_UP, 2, 1)
                send(MotionEvent.ACTION_UP, 1)
                assertKeys()
                send(MotionEvent.ACTION_DOWN, 1)
                assertKeys(51)
                send(MotionEvent.ACTION_UP, 1)
                assertKeys()
            }
        }
    }

    @Test fun heldTargetsSurviveLayerReorderingAndSetSwitchClearsOldTouches() = editor { scenario, db, profile ->
        scenario.onActivity { activity ->
            with(activity.controller()) {
                assertTrue(contexts.save(sampleBindings()))
                val persisted = db.exportConfig(profile)
                enterPlaytest()
                val aim = button(2).event(MotionEvent.ACTION_DOWN)
                val jump = button(1).event(MotionEvent.ACTION_DOWN)
                assertKeys(59)
                val skill = button(3).event(MotionEvent.ACTION_DOWN)
                button(2).event(MotionEvent.ACTION_UP, aim)
                assertKeys(59)
                button(1).event(MotionEvent.ACTION_UP, jump)
                assertKeys()
                val slide = button(1).event(MotionEvent.ACTION_DOWN)
                assertKeys(31)
                button(3).event(MotionEvent.ACTION_CANCEL, skill)
                assertTrue(contexts.activeLayers.isEmpty())
                button(1).event(MotionEvent.ACTION_UP, slide)
                assertKeys()
                button(5).tap()
                val held = button(2).event(MotionEvent.ACTION_DOWN)
                button(2).event(MotionEvent.ACTION_UP, held)
                assertEquals(1, contexts.activeLayers.size)
                val old = button(1).event(MotionEvent.ACTION_DOWN)
                assertKeys(59)
                button(4).tap()
                assertKeys()
                assertEquals(contexts.model.sets.last().id, contexts.setId)
                assertTrue(contexts.activeLayers.isEmpty())
                val fresh = button(1).event(MotionEvent.ACTION_DOWN, old + 10)
                button(1).event(MotionEvent.ACTION_UP, old)
                assertKeys(51)
                button(1).event(MotionEvent.ACTION_UP, fresh)
                assertKeys()
                button(4).tap()
                button(5).tap()
                cancelActiveInput()
                assertTrue(contexts.activeLayers.isEmpty())
                exitPlaytest()
                assertEquals(persisted, db.exportConfig(profile))
            }
        }
    }

    @Test fun historyCopyReloadAndNewProfilePreserveLocalSlots() = editor { scenario, db, profile ->
        scenario.onActivity { activity ->
            with(activity.controller()) {
                val model = sampleBindings()
                assertTrue(contexts.save(model))
                assertEquals(model.encode(1), button(1).crownExtraString(CrownContexts.EXTRA))
                undo()
                assertEquals(1, contexts.model.sets.size)
                redo()
                assertEquals(model, contexts.model)
                contexts.select(model.sets.last().id)
                setSelectedElement(button(1))
                applyQuickKeyToSelected("k32", "D")
                assertEquals("k32", contexts.resolve(button(1), slot)?.tag)
                assertEquals("k62", db.queryElementAttribute(profile, 1, slot))
                undo()
                assertEquals("k51", contexts.resolve(button(1), slot)?.tag)
                setSelectedElement(button(1))
                toggleMultiSelectMode()
                handleElementTapInEditMode(button(2))
                applyQuickFillToSelection(listOf("k33" to "E"))
                assertEquals("k33", contexts.resolve(button(1), slot)?.tag)
                assertEquals("k33", contexts.resolve(button(2), slot)?.tag)
                toggleMultiSelectMode()
                undo()
                assertEquals(model, contexts.model)
                duplicateElement(button(1))
                val copy = elements.single { it.elementId!! > 5L }
                assertEquals("k51", contexts.resolve(copy, slot)?.tag)
                undo()
                assertEquals(5, elements.size)
                button(1).persistCrownLayoutExtras()
                loadAllElement(profile)
                assertEquals(model, contexts.model)
            }
        }
        val bundle = CrownProfileShareManager.createBundle(sample, db.exportConfig(profile),
            CrownProfileShareManager.ExportMetadata("com.limelight.crown", 121531022L, "12.18.11",
                CrownProfileShareManager.LayoutBasis(1600, 720, 270, 1.6875f, "landscape")))
        val payload = CrownProfileShareManager.payloadForInstallAsNew(CrownProfileShareManager.parseImportText(bundle))
        val before = db.queryAllConfigIds().toSet()
        assertEquals(0, db.importConfig(payload))
        val imported = (db.queryAllConfigIds().toSet() - before).single()
        try {
            val ids = db.queryAllElementIds(imported)
            val rows = ids.associateWith { id ->
                val data = JSONObject(db.queryElementAttribute(imported, id, extras) as String)
                assertEquals("keep", data.getString("unknown"))
                data.getString(CrownContexts.EXTRA)
            }
            val model = CrownContexts.decode(rows)
            val jump = ids.single { db.queryElementAttribute(imported, it, slot) == "k62" }
            assertEquals("k51", model.resolve(jump, model.sets.last().id, emptyList(), slot)?.tag)
            if (captureEnabled()) context.filesDir.resolve("contexts.crown.json").writeText(bundle)
        } finally {
            db.deleteConfig(imported)
        }
    }

    private fun captureEnabled() = InstrumentationRegistry.getArguments().getString("crownPreview") == "1"

    private fun capture(name: String) {
        if (!captureEnabled()) return
        instrumentation.waitForIdleSync()
        SystemClock.sleep(300)
        val image = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            context.filesDir.resolve("$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally {
            image.recycle()
        }
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test fun manageAndBindThroughPanelDialogs() = editor { scenario, _, _ ->
        scenario.onActivity { activity ->
            val controller = activity.controller()
            controller.setSelectedElement(controller.button(1))
            assertTrue(activity.window.decorView.allViews.single { it.contentDescription == "动作集" }.performClick())
        }
        fun click(label: String, name: String? = null) {
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                val root = WindowInspector.getGlobalWindowViews().last { it.isShown && it.context.packageName == context.packageName }
                if (name != null) root.allViews.filterIsInstance<EditText>().single().setText(name)
                val target = root.allViews.firstOrNull { it.isShown && (it.contentDescription == label || it.tag == label) }
                assertTrue("Missing dialog action $label", target?.performClick() == true)
            }
        }
        click("从当前集复制新建动作集")
        click("复制并切换", "车辆")
        click("重命名动作集 车辆")
        click("保存", "载具")
        click("新增动作层")
        click("新增", "临时")
        click("重命名动作层")
        click("保存", "瞄准")
        click("设为禁用（阻断下层）")
        click("锁定层 瞄准")
        fun checkBinding(tag: String) = scenario.onActivity { activity ->
            with(activity.controller()) { assertEquals(tag, contexts.resolve(button(1), slot)?.tag) }
        }
        checkBinding("null")
        click("设为继承（清除当前覆盖）")
        checkBinding("k62")
        click("改绑动作（打开动作选择器）")
        click("k32")
        checkBinding("k32")
        click("编辑基础层")
        click("绑定切集、按住层或锁定层特殊动作")
        click("按住动作层")
        click("瞄准")
        scenario.onActivity { activity ->
            val session = activity.controller().contexts
            val layer = session.model.sets.last().layers.single()
            assertEquals("@hold:${layer.id}", session.model.get(1, session.setId, "", slot)?.tag)
        }
        click("编辑层 瞄准")
        click("删除动作层")
        click("删除")
        scenario.onActivity { activity ->
            val session = activity.controller().contexts
            assertTrue(session.model.sets.last().layers.isEmpty())
            assertTrue(session.activeLayers.isEmpty())
            assertNull(session.model.get(1, session.setId, "", slot))
        }
        click("删除动作集 载具")
        click("删除")
        click("关闭动作集面板")
        scenario.awaitEditorWindow()
        scenario.onActivity { assertEquals(CrownContexts(), it.controller().contexts.model) }
    }

    @Test fun actionSetOpensFromToolbarAndPlaytestShowsLiveLayer() = editor { scenario, _, _ ->
        scenario.onActivity { activity ->
            with(activity.controller()) {
                assertTrue(contexts.save(sampleBindings()))
                setSelectedElement(button(1))
            }
        }
        capture("contexts-toolbar")
        scenario.onActivity { activity ->
            with(activity.controller()) {
                val chips = arrayListOf<View>()
                activity.window.decorView.findViewsWithText(chips, "动作集", View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                assertTrue(chips.single { it.isShown }.performClick())
            }
        }
        capture("contexts-editor")
        instrumentation.waitForIdleSync()
        assertTrue(instrumentation.uiAutomation.rootInActiveWindow.findAccessibilityNodeInfosByText("步行").isNotEmpty())
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        scenario.awaitEditorWindow()
        scenario.onActivity { activity ->
            with(activity.controller()) {
                enterPlaytest()
                button(2).event(MotionEvent.ACTION_DOWN)
                assertEquals("k59", contexts.resolve(button(1), slot)?.tag)
            }
        }
        capture("contexts-aim")
        scenario.onActivity { activity ->
            assertTrue(activity.window.decorView.allViews.filterIsInstance<TextView>().any {
                it.isShown && it.text.toString() == "步行 › 瞄准"
            })
            with(activity.controller()) {
                button(4).tap()
                assertEquals("k51", contexts.resolve(button(1), slot)?.tag)
            }
        }
        capture("contexts-car")
    }
}
