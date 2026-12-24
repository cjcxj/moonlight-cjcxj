package com.limelight.binding.input.touchpad

import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.limelight.BuildConfig
import com.limelight.Game
import com.limelight.nvstream.jni.MoonBridge
import java.util.ArrayDeque

private inline fun logScreenPadGesture(message: () -> String) {
    if (BuildConfig.DEBUG) android.util.Log.i("ScreenPadGesture", message())
}

internal class ScreenNativeTouchpadController(
    private val game: Game,
    private val tryStartPanZoom: (MotionEvent, IntRange?) -> Boolean
) {
    private val screenNativeTouchpadHandler = ScreenNativeTouchpadHandler()
    private var screenNativeTouchpadSunshineUnsupported = false
    private var screenNativeTouchpadRouteActive = false
    private var screenTouchpadSwallowTail = false
    private var screenTouchpadGestureFullControl = false
    private var screenTouchpadGestureKeyboardFingers = 0
    private var screenTouchpadGesturePanZoomEnabled = false
    private val screenTouchpadGate = ScreenTouchpadGestureGate()
    private val screenTouchpadGateInput = ScreenTouchpadGateInput()
    private val screenTouchpadPendingEvents = ArrayDeque<MotionEvent>()
    private val screenTouchpadTimeoutHandler = Handler(Looper.getMainLooper())
    private val screenTouchpadTouchSlop = ViewConfiguration.get(game).scaledTouchSlop.toFloat()
    private var screenTouchpadTargetWidth = 0
    private var screenTouchpadTargetHeight = 0
    private var screenTouchpadXdpi = 0f
    private var screenTouchpadYdpi = 0f
    private val screenTouchpadTimeoutRunnable = object : Runnable {
        override fun run() {
            if (!screenNativeTouchpadRouteActive ||
                !isScreenNativeTouchpadActive() ||
                !game.grabbedInput
            ) {
                resetScreenTouchpadGateState()
                if (screenNativeTouchpadRouteActive) {
                    screenNativeTouchpadRouteActive = false
                    screenNativeTouchpadHandler.cancelAll(screenNativeTouchpadTransport)
                }
                return
            }
            val command = screenTouchpadGate.onTimeout(android.os.SystemClock.uptimeMillis())
            if (command != null) {
                logScreenPadGesture {
                    "window_timeout cmd=$command pending=${screenTouchpadPendingEvents.size}"
                }
            }
            if (command == ScreenTouchpadGateCommand.REPLAY) {
                replayScreenTouchpadPendingEvents()
            }
        }
    }
    private val screenNativeTouchpadTransport = object : ScreenTouchpadTransport {
        override fun sendFrame(
            contacts: List<Contact>,
            widthMm: Short,
            heightMm: Short,
            buttonState: Byte
        ): Boolean {
            if (contacts.isEmpty()) return true
            val hasDown = contacts.any { it.eventType == MoonBridge.LI_TOUCH_EVENT_DOWN }
            val conn = game.conn
            if (conn == null || !isHostNativeTouchpadSupported()) {
                if (hasDown) {
                    logScreenPadGesture {
                        "tx_down path=sunshine contacts=${contacts.size} ok=false unavailable"
                    }
                }
                return false
            }
            val res = TouchpadFrameSender.sendFrame(
                conn,
                contacts,
                widthMm,
                heightMm,
                buttonState
            )
            if (hasDown) {
                logScreenPadGesture {
                    "tx_down path=sunshine contacts=${contacts.size} rc=$res ok=${res == 0}"
                }
            }
            if (res == MoonBridge.LI_ERR_UNSUPPORTED) {
                screenNativeTouchpadSunshineUnsupported = true
                return false
            }
            return res == 0
        }

        override fun cancelAll(): Boolean {
            val conn = game.conn
            if (conn == null || !isHostNativeTouchpadSupported()) {
                logScreenPadGesture { "tx_cancel path=sunshine unavailable" }
                return true
            }
            val res = TouchpadFrameSender.sendCancelAll(conn)
            logScreenPadGesture {
                "tx_cancel path=sunshine rc=$res ok=${res == 0}"
            }
            if (res == MoonBridge.LI_ERR_UNSUPPORTED) {
                screenNativeTouchpadSunshineUnsupported = true
                return false
            }
            return res == 0
        }
    }

    /**
     * Handles the screen-native touchpad route. Returns false when this event is not
     * claimed by the route so the caller can continue with other touch paths.
     */
    fun handleTouchEvent(view: View?, event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            screenTouchpadSwallowTail = false
            resetScreenTouchpadGateState()
            val fullControl = game.prefConfig.screenNativeTouchpadFullControl
            screenTouchpadGestureFullControl = fullControl
            screenNativeTouchpadRouteActive = isScreenNativeTouchpadActive() &&
                screenTouchpadRouteAllowed(
                    fullControl = fullControl,
                    touchOverrideEnabled = game.getisTouchOverrideEnabled()
                )
            if (screenNativeTouchpadRouteActive) {
                screenTouchpadGestureKeyboardFingers =
                    game.prefConfig.nativeTouchFingersToToggleKeyboard
                screenTouchpadGesturePanZoomEnabled =
                    game.prefConfig.enableThreeFingerPanZoom
            }
        }
        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN && event.pointerCount == 3) {
            val logFull = if (screenNativeTouchpadRouteActive) {
                screenTouchpadGestureFullControl
            } else {
                game.prefConfig.screenNativeTouchpadFullControl
            }
            val logFingers = if (screenNativeTouchpadRouteActive) {
                screenTouchpadGestureKeyboardFingers
            } else {
                game.prefConfig.nativeTouchFingersToToggleKeyboard
            }
            val logPanZoom = if (screenNativeTouchpadRouteActive) {
                screenTouchpadGesturePanZoomEnabled
            } else {
                game.prefConfig.enableThreeFingerPanZoom
            }
            logScreenPadGesture {
                "third_down route=$screenNativeTouchpadRouteActive " +
                    "native=${isScreenNativeTouchpadActive()} full=$logFull " +
                    "fingers=$logFingers panzoom=$logPanZoom " +
                    "override=${game.getisTouchOverrideEnabled()}"
            }
        }
        if (screenNativeTouchpadRouteActive) {
            return handleScreenNativeTouchpadEvent(view, event)
        }
        if (screenTouchpadSwallowTail) {
            if (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                logScreenPadGesture {
                    "swallow_tail_end action=${event.actionMasked}"
                }
                screenTouchpadSwallowTail = false
            }
            return true
        }
        return false
    }

    fun cancel() {
        val hadGesture = screenNativeTouchpadRouteActive ||
            screenTouchpadGate.isPending ||
            screenTouchpadPendingEvents.isNotEmpty()
        resetScreenTouchpadGateState()
        if (screenNativeTouchpadRouteActive) {
            screenNativeTouchpadRouteActive = false
            screenNativeTouchpadHandler.cancelAll(screenNativeTouchpadTransport)
        }
        if (hadGesture) {
            screenTouchpadSwallowTail = true
            logScreenPadGesture { "route_cancel swallow_tail=true" }
        }
    }

    fun onPolicyChanged() {
        logScreenPadGesture {
            "policy_change native=${isScreenNativeTouchpadActive()} " +
                "full=${game.prefConfig.screenNativeTouchpadFullControl} " +
                "fingers=${game.prefConfig.nativeTouchFingersToToggleKeyboard} " +
                "panzoom=${game.prefConfig.enableThreeFingerPanZoom}"
        }
        cancel()
    }

    fun resetForNewConnection() {
        resetScreenTouchpadGateState()
        screenNativeTouchpadRouteActive = false
        screenTouchpadSwallowTail = false
        screenTouchpadGestureFullControl = false
        screenTouchpadGestureKeyboardFingers = 0
        screenTouchpadGesturePanZoomEnabled = false
        screenNativeTouchpadSunshineUnsupported = false
        screenNativeTouchpadHandler.reset()
    }

    private fun resetScreenTouchpadGateState() {
        screenTouchpadGate.reset()
        clearScreenTouchpadPendingEvents()
    }

    private fun clearScreenTouchpadPendingEvents() {
        screenTouchpadTimeoutHandler.removeCallbacks(screenTouchpadTimeoutRunnable)
        while (!screenTouchpadPendingEvents.isEmpty()) {
            screenTouchpadPendingEvents.removeFirst().recycle()
        }
    }

    private fun scheduleScreenTouchpadTimeout(downEventTime: Long) {
        screenTouchpadTimeoutHandler.removeCallbacks(screenTouchpadTimeoutRunnable)
        val delay = (downEventTime + ScreenTouchpadGestureGate.KEYBOARD_TAP_TIMEOUT_MS -
            android.os.SystemClock.uptimeMillis()).coerceAtLeast(0L)
        screenTouchpadTimeoutHandler.postDelayed(screenTouchpadTimeoutRunnable, delay)
    }

    private fun replayScreenTouchpadPendingEvents() {
        screenTouchpadTimeoutHandler.removeCallbacks(screenTouchpadTimeoutRunnable)
        val width = screenTouchpadTargetWidth
        val height = screenTouchpadTargetHeight
        val xdpi = screenTouchpadXdpi
        val ydpi = screenTouchpadYdpi
        while (!screenTouchpadPendingEvents.isEmpty()) {
            val pending = screenTouchpadPendingEvents.removeFirst()
            try {
                screenNativeTouchpadHandler.handleMotionEvent(
                    pending,
                    width,
                    height,
                    xdpi,
                    ydpi,
                    screenNativeTouchpadTransport
                )
            } finally {
                pending.recycle()
            }
        }
    }

    /**
     * Routes the active Screen Native Touchpad gesture. Full control bypasses all local
     * candidates. Otherwise the pure gate decides whether to pass, buffer, replay, hand
     * to local three-finger pan/zoom, cancel, or swallow an N-finger keyboard tap.
     */
    private fun handleScreenNativeTouchpadEvent(view: View?, event: MotionEvent): Boolean {
        val actionMasked = event.actionMasked
        val dm = view?.resources?.displayMetrics ?: game.resources.displayMetrics
        val targetW = view?.width?.takeIf { it > 0 } ?: game.streamView.width
        val targetH = view?.height?.takeIf { it > 0 } ?: game.streamView.height
        screenTouchpadTargetWidth = targetW
        screenTouchpadTargetHeight = targetH
        screenTouchpadXdpi = dm.xdpi
        screenTouchpadYdpi = dm.ydpi

        val action = when (actionMasked) {
            MotionEvent.ACTION_DOWN -> ScreenTouchpadGateAction.DOWN
            MotionEvent.ACTION_POINTER_DOWN -> ScreenTouchpadGateAction.POINTER_DOWN
            MotionEvent.ACTION_MOVE -> ScreenTouchpadGateAction.MOVE
            MotionEvent.ACTION_POINTER_UP -> ScreenTouchpadGateAction.POINTER_UP
            MotionEvent.ACTION_UP -> ScreenTouchpadGateAction.UP
            MotionEvent.ACTION_CANCEL -> ScreenTouchpadGateAction.CANCEL
            else -> ScreenTouchpadGateAction.OTHER
        }
        val count = event.pointerCount
        val fullControl = screenTouchpadGestureFullControl
        val keyboardFingers = screenTouchpadGestureKeyboardFingers
        val panZoomEnabled = screenTouchpadGesturePanZoomEnabled

        val input = screenTouchpadGateInput
        input.action = action
        input.eventTime = event.eventTime
        input.pointerCount = count
        input.flagsCanceled = (event.flags and MotionEvent.FLAG_CANCELED) != 0
        input.fullControl = fullControl
        input.keyboardFingers = keyboardFingers
        input.panZoomEnabled = panZoomEnabled
        input.slop = screenTouchpadTouchSlop
        input.historySize = 0

        // Only sample coordinates for the Nth-finger candidate or while a tap is pending;
        // other fingers are forwarded/handled without copying their samples.
        val needsPointerData = screenTouchpadGate.isPending ||
            (!fullControl && !panZoomEnabled &&
                keyboardFingers in SCREEN_TOUCHPAD_MIN_KEYBOARD_FINGERS..SCREEN_TOUCHPAD_MAX_KEYBOARD_FINGERS &&
                action == ScreenTouchpadGateAction.POINTER_DOWN && count == keyboardFingers)
        if (needsPointerData && count > 0) {
            input.ensurePointerCapacity(count)
            for (i in 0 until count) {
                input.pointerIds[i] = event.getPointerId(i)
                input.x[i] = event.getX(i)
                input.y[i] = event.getY(i)
            }
        }
        val needsHistory = screenTouchpadGate.isPending && event.historySize > 0 &&
            (actionMasked == MotionEvent.ACTION_MOVE ||
                actionMasked == MotionEvent.ACTION_POINTER_UP ||
                actionMasked == MotionEvent.ACTION_UP)
        if (needsHistory) {
            val history = event.historySize
            input.ensureHistoryCapacity(count, history)
            input.historySize = history
            for (i in 0 until count) {
                val hx = input.historyX[i]
                val hy = input.historyY[i]
                for (h in 0 until history) {
                    hx[h] = event.getHistoricalX(i, h)
                    hy[h] = event.getHistoricalY(i, h)
                }
            }
        }

        when (val command = screenTouchpadGate.decide(input)) {
            ScreenTouchpadGateCommand.PASS_THROUGH,
            ScreenTouchpadGateCommand.REPLAY_AND_PASS -> {
                if (command == ScreenTouchpadGateCommand.REPLAY_AND_PASS) {
                    logScreenPadGesture {
                        "replay_pass action=$actionMasked count=$count fingers=$keyboardFingers " +
                            "full=$fullControl panzoom=$panZoomEnabled"
                    }
                    replayScreenTouchpadPendingEvents()
                }
                screenNativeTouchpadHandler.handleMotionEvent(
                    event, targetW, targetH, dm.xdpi, dm.ydpi, screenNativeTouchpadTransport
                )
                if (actionMasked == MotionEvent.ACTION_UP || actionMasked == MotionEvent.ACTION_CANCEL) {
                    resetScreenTouchpadGateState()
                    screenNativeTouchpadRouteActive = false
                }
            }

            ScreenTouchpadGateCommand.PENDING -> {
                if (screenTouchpadPendingEvents.isEmpty()) {
                    logScreenPadGesture {
                        "pending_start action=$actionMasked count=$count fingers=$keyboardFingers"
                    }
                }
                screenTouchpadPendingEvents.addLast(MotionEvent.obtain(event))
                if (screenTouchpadPendingEvents.size == 1) {
                    scheduleScreenTouchpadTimeout(event.eventTime)
                }
            }

            ScreenTouchpadGateCommand.REPLAY -> {
                logScreenPadGesture {
                    "replay_action action=$actionMasked count=$count"
                }
                replayScreenTouchpadPendingEvents()
            }

            ScreenTouchpadGateCommand.TAKEOVER -> {
                val keyboardTapFingers = keyboardFingers
                    .takeIf { it > 0 }
                    ?.let { it..it }
                val started = tryStartPanZoom(event, keyboardTapFingers)
                logScreenPadGesture {
                    "takeover count=$count fingers=$keyboardFingers started=$started"
                }
                if (started) {
                    return true
                }
                screenNativeTouchpadHandler.handleMotionEvent(
                    event, targetW, targetH, dm.xdpi, dm.ydpi, screenNativeTouchpadTransport
                )
            }

            ScreenTouchpadGateCommand.CANCEL -> {
                logScreenPadGesture {
                    "gate_cancel action=$actionMasked count=$count fingers=$keyboardFingers"
                }
                resetScreenTouchpadGateState()
                screenNativeTouchpadHandler.cancelAll(screenNativeTouchpadTransport)
                screenNativeTouchpadRouteActive = false
            }

            ScreenTouchpadGateCommand.CANCEL_AND_SWALLOW -> {
                logScreenPadGesture {
                    "swallow_start action=$actionMasked count=$count fingers=$keyboardFingers"
                }
                clearScreenTouchpadPendingEvents()
                screenNativeTouchpadHandler.cancelAll(screenNativeTouchpadTransport)
            }

            ScreenTouchpadGateCommand.CONSUME -> {
                if (actionMasked == MotionEvent.ACTION_UP || actionMasked == MotionEvent.ACTION_CANCEL) {
                    logScreenPadGesture {
                        "swallow_end action=$actionMasked"
                    }
                    resetScreenTouchpadGateState()
                    screenNativeTouchpadRouteActive = false
                }
            }

            ScreenTouchpadGateCommand.CONSUME_TOGGLE_KEYBOARD -> {
                logScreenPadGesture {
                    "local_keyboard source=screenpad fingers=$keyboardFingers"
                }
                resetScreenTouchpadGateState()
                screenNativeTouchpadRouteActive = false
                game.toggleKeyboard()
            }
        }
        return true
    }

    private fun isHostNativeTouchpadSupported(): Boolean =
        game.conn != null &&
            !screenNativeTouchpadSunshineUnsupported &&
            (MoonBridge.getHostFeatureFlags() and MoonBridge.LI_FF_TOUCHPAD_FRAME_EVENTS) != 0

    private fun isScreenNativeTouchpadActive(): Boolean =
        isHostNativeTouchpadSupported() &&
            game.prefConfig.screenNativeTouchpad &&
            game.prefConfig.touchscreenTrackpad &&
            !game.prefConfig.enableNativeMousePointer &&
            !game.prefConfig.screenDs5Touchpad
}
