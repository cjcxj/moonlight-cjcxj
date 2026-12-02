package com.limelight.sideband

import android.os.Handler
import android.os.Looper
import com.limelight.LimeLog
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 鼠标模式建议管理器
 *
 * PC 端 MouseModeModule 识别到全屏游戏 / 指针捕获后推送 CmdID=103：
 *   {"mode":"relative","reason":"fullscreen"}
 * 本类只负责解析并派发到主线程；是否切换、何时切换由 [Listener]（Game）决定。
 *
 * 服务端只向在 HELLO 中声明 "mouse_mode":true 的连接推送，声明见
 * [com.limelight.CursorServiceManager] 建连后的 HELLO。
 */
class MouseModeControlManager(
    private val handler: Handler = Handler(Looper.getMainLooper())
) : SidebandCommandDispatcher {

    interface Listener {
        /**
         * @param absolute true = 绝对模式（桌面），false = 相对模式（游戏捕获指针）
         * @param reason   PC 端判定依据，见 SidebandCmd.MOUSE_MODE_HINT 注释
         */
        fun onMouseModeHint(absolute: Boolean, reason: String)
    }

    private val listeners = CopyOnWriteArrayList<Listener>()

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    override fun onCommand(cmdId: Int, reqId: Int, payload: ByteArray) {
        if (cmdId != SidebandCmd.MOUSE_MODE_HINT) return

        val json = try {
            JSONObject(String(payload, Charsets.UTF_8))
        } catch (e: Exception) {
            LimeLog.warning("Sideband: 鼠标模式提示解析失败: ${e.message}")
            return
        }

        val absolute = when (json.optString("mode")) {
            "absolute" -> true
            "relative" -> false
            else -> return
        }
        val reason = json.optString("reason", "")

        handler.post {
            for (listener in listeners) {
                try {
                    listener.onMouseModeHint(absolute, reason)
                } catch (e: Exception) {
                    LimeLog.warning("Sideband: 鼠标模式监听器异常: ${e.message}")
                }
            }
        }
    }
}
