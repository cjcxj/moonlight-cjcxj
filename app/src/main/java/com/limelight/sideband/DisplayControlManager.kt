package com.limelight.sideband

import android.os.Handler
import android.os.Looper
import com.limelight.LimeLog
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 显示器控制管理器
 *
 * 封装与 PC 端 moonlight-sideband 的 Display 模块交互逻辑：
 * - 列出所有显示器
 * - 切换主显示器
 * - 接收主显示器变化推送
 *
 * 使用方式：
 * 1. 创建实例并注册到 CursorServiceManager.commandDispatcher
 * 2. UI 层调用 [requestDisplayList] / [switchDisplay] 发起请求
 * 3. 通过 [DisplayListener] 回调接收结果
 *
 * 线程安全：所有方法可在任意线程调用；回调通过 [handler] 派发到指定线程。
 */
class DisplayControlManager(
    private val commandSender: CommandSender,
    private val handler: Handler = Handler(Looper.getMainLooper())
) : SidebandCommandDispatcher {

    /**
     * 发送指令的回调（由 CursorServiceManager 实现）
     */
    interface CommandSender {
        /**
         * 发送控制指令到 PC。返回是否成功（socket 已连接）。
         */
        fun sendSidebandCommand(cmdId: Int, reqId: Int, payload: ByteArray): Boolean

        /**
         * 旁路通道是否已连接（socket 输出流可用）。
         * 用于 UI 层显示连接状态和诊断错误。
         */
        fun isSidebandConnected(): Boolean

        /**
         * 本条连接是否已通过令牌认证。
         * PC 端对切换显示器 / 设分辨率 / 设缩放要求认证，只读查询不要求。
         */
        fun isSidebandAuthenticated(): Boolean

        /** 最后一次认证失败的原因，供 UI 提示 */
        fun getLastAuthError(): String?

        /**
         * 获取最后一次发送失败的错误信息（用于 UI 诊断）。
         * 返回 null 表示无错误或已成功发送。
         */
        fun getLastSendError(): String?
    }

    /**
     * 显示器信息
     */
    data class DisplayInfo(
        val id: String,
        val deviceId: String,
        val name: String,
        val adapter: String,
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val refreshRate: Int,
        val bitsPerPel: Int,
        val scale: Int,
        val isPrimary: Boolean,
        val isActive: Boolean
    )

    /**
     * 显示模式（分辨率+刷新率+色深）
     */
    data class DisplayMode(
        val width: Int,
        val height: Int,
        val refreshRate: Int,
        val bitsPerPel: Int
    )

    /**
     * 当前主显示器状态（精简）
     */
    data class CurrentDisplay(
        val displayId: String,
        val name: String,
        val width: Int,
        val height: Int,
        val refreshRate: Int,
        val scale: Int
    )

    /**
     * 监听器接口
     */
    interface DisplayListener {
        /** 显示器列表响应 */
        fun onDisplayList(displays: List<DisplayInfo>, error: String?)
        /** 切换显示器响应 */
        fun onDisplaySwitched(displayId: String, success: Boolean, error: String?)
        /** 主显示器变化推送（PC 主动） */
        fun onCurrentDisplayChanged(display: CurrentDisplay?)
        /** 模式列表响应 */
        fun onDisplayModes(displayId: String, modes: List<DisplayMode>, error: String?) {}
        /** 设置分辨率/刷新率响应 */
        fun onDisplayModeSet(displayId: String, w: Int, h: Int, refresh: Int,
                              success: Boolean, error: String?) {}
        /** 设置缩放响应 */
        fun onDisplayScaleSet(displayId: String, scale: Int, success: Boolean,
                               requiresSignOut: Boolean, error: String?) {}
    }

    private val listener = mutableListOf<DisplayListener>()
    private val nextReqId = AtomicInteger(1)

    /**
     * 专用发送线程。避免在主线程执行 socket I/O 触发 NetworkOnMainThreadException。
     * 单线程保证请求按顺序发送。
     */
    private val sendExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SidebandSender").apply { isDaemon = true }
    }

    // 待响应的请求：reqId -> (回调, 过期时间戳)
    private data class PendingCall(
        val type: Int,                  // 期望的响应 CmdID
        val callback: (ByteArray) -> Unit,
        val expireAt: Long
    )
    private val pendingCalls = ConcurrentHashMap<Int, PendingCall>()

    /** 请求超时时喂给回调的统一 payload，让各回调走自己的失败分支 */
    private val timeoutPayload = """{"ok":false,"error":"timeout"}""".toByteArray()

    fun addListener(l: DisplayListener) {
        listener.add(l)
    }

    fun removeListener(l: DisplayListener) {
        listener.remove(l)
    }

    // ========== 发送请求 ==========

    /**
     * 构造发送失败的错误消息。
     * 优先使用 [CommandSender.getLastSendError] 提供的具体原因。
     */
    private fun buildSendErrorMessage(): String {
        val detail = commandSender.getLastSendError()
        return if (!detail.isNullOrEmpty()) {
            "发送失败：$detail"
        } else if (!commandSender.isSidebandConnected()) {
            "未连接到 PC 旁路服务（请确认 moonlight-sideband.exe 正在运行）"
        } else {
            "发送失败（未知原因）"
        }
    }

    /**
     * 把 PC 端返回的机器可读错误码翻译成可以直接显示给用户的中文。
     *
     * PC 端回的是 "unauthorized" / "bad_token" 这类裸标识符，直接弹给用户没有意义，
     * 尤其是权限类错误必须告诉用户"去哪里解决"。所有失败回调都经过这里，
     * 因此调用方（GameMenu 等）拿到的已经是可读文案，无需各自再做映射。
     */
    private fun translateError(err: String?): String {
        if (err.isNullOrEmpty()) return "未知错误"
        return when (err) {
            "unauthorized"    -> "未授权：请先在「设置 → 旁路服务令牌」中填写 PC 端的令牌"
            "bad_token"       -> "令牌错误：请重新从 PC 端 moonlight_sideband.ini 复制 token"
            "server_no_token" -> "PC 端未配置令牌：请检查 moonlight_sideband.ini"
            "not_found"       -> "找不到该显示器（列表可能已过期，请重新获取）"
            "already_primary" -> "该显示器已经是主显示器"
            "not_active"      -> "该显示器当前未启用"
            "mode_not_found"  -> "该显示器不支持这个分辨率/刷新率组合"
            "invalid_scale"   -> "不支持的缩放比例"
            "invalid_payload" -> "请求参数有误"
            "api_failed"      -> "Windows 接口调用失败（详见 PC 端日志）"
            "registry_failed" -> "写入缩放设置失败（详见 PC 端日志）"
            "no_primary"      -> "PC 端当前没有主显示器"
            "timeout"         -> "请求超时（PC 端无响应）"
            else              -> err
        }
    }

    /**
     * 发送需要认证的指令之前先自查一次。
     * 未认证就直接回调失败，省掉一次无谓的网络往返和等待。
     * @return 未认证时返回提示文案，已认证返回 null
     */
    private fun checkAuthOrError(): String? {
        if (commandSender.isSidebandAuthenticated()) return null
        val reason = commandSender.getLastAuthError()
        return if (reason == "未配置令牌" || reason.isNullOrEmpty()) {
            "未授权：请先在「设置 → 旁路服务令牌」中填写 PC 端的令牌"
        } else {
            translateError(reason)
        }
    }

    /**
     * 请求显示器列表
     */
    fun requestDisplayList(timeoutMs: Long = 3000L) {
        val reqId = nextReqId.getAndIncrement()
        registerPendingCall(reqId, SidebandCmd.DISPLAY_LIST_RESP, timeoutMs) { payload ->
            val (displays, error) = parseDisplayList(payload)
            handler.post {
                listener.forEach { it.onDisplayList(displays, error) }
            }
        }
        // 在后台线程执行 socket I/O，避免 NetworkOnMainThreadException
        sendExecutor.execute {
            if (!commandSender.sendSidebandCommand(SidebandCmd.DISPLAY_LIST_REQ, reqId, ByteArray(0))) {
                pendingCalls.remove(reqId)
                val err = buildSendErrorMessage()
                handler.post {
                    listener.forEach { it.onDisplayList(emptyList(), err) }
                }
            }
        }
    }

    /**
     * 请求切换主显示器
     */
    fun switchDisplay(displayId: String, timeoutMs: Long = 5000L) {
        checkAuthOrError()?.let { authErr ->
            handler.post { listener.forEach { it.onDisplaySwitched(displayId, false, authErr) } }
            return
        }
        val reqId = nextReqId.getAndIncrement()
        val payload = JSONObject().apply {
            put("display_id", displayId)
        }.toString().toByteArray()

        registerPendingCall(reqId, SidebandCmd.DISPLAY_CURRENT, timeoutMs) { p ->
            val json = try { JSONObject(String(p)) } catch (_: Exception) { null }
            val ok = json?.optBoolean("ok", false) ?: false
            val err = translateError(json?.optString("error", ""))
            handler.post {
                listener.forEach { it.onDisplaySwitched(displayId, ok, if (ok) null else err) }
            }
        }
        sendExecutor.execute {
            if (!commandSender.sendSidebandCommand(SidebandCmd.DISPLAY_SWITCH, reqId, payload)) {
                pendingCalls.remove(reqId)
                val err = buildSendErrorMessage()
                handler.post {
                    listener.forEach { it.onDisplaySwitched(displayId, false, err) }
                }
            }
        }
    }

    /**
     * 请求某显示器支持的显示模式列表
     */
    fun requestDisplayModes(displayId: String, timeoutMs: Long = 3000L) {
        val reqId = nextReqId.getAndIncrement()
        val payload = JSONObject().apply {
            put("display_id", displayId)
        }.toString().toByteArray()

        registerPendingCall(reqId, SidebandCmd.DISPLAY_MODE_LIST_RESP, timeoutMs) { p ->
            val (modes, err) = parseModeList(p)
            handler.post {
                listener.forEach { it.onDisplayModes(displayId, modes, err) }
            }
        }
        sendExecutor.execute {
            if (!commandSender.sendSidebandCommand(SidebandCmd.DISPLAY_MODE_LIST_REQ, reqId, payload)) {
                pendingCalls.remove(reqId)
                val err = buildSendErrorMessage()
                handler.post {
                    listener.forEach { it.onDisplayModes(displayId, emptyList(), err) }
                }
            }
        }
    }

    /**
     * 设置显示器分辨率/刷新率（立即生效）
     */
    fun setDisplayMode(displayId: String, w: Int, h: Int, refresh: Int, timeoutMs: Long = 5000L) {
        checkAuthOrError()?.let { authErr ->
            handler.post { listener.forEach { it.onDisplayModeSet(displayId, w, h, refresh, false, authErr) } }
            return
        }
        val reqId = nextReqId.getAndIncrement()
        val payload = JSONObject().apply {
            put("display_id", displayId)
            put("w", w)
            put("h", h)
            put("refresh", refresh)
        }.toString().toByteArray()

        // PC 端用 DISPLAY_CURRENT 作为响应 CmdID
        registerPendingCall(reqId, SidebandCmd.DISPLAY_CURRENT, timeoutMs) { p ->
            val json = try { JSONObject(String(p)) } catch (_: Exception) { null }
            val ok = json?.optBoolean("ok", false) ?: false
            val err = translateError(json?.optString("error", ""))
            handler.post {
                listener.forEach { it.onDisplayModeSet(displayId, w, h, refresh, ok, if (ok) null else err) }
            }
        }
        sendExecutor.execute {
            if (!commandSender.sendSidebandCommand(SidebandCmd.DISPLAY_MODE_SET, reqId, payload)) {
                pendingCalls.remove(reqId)
                val err = buildSendErrorMessage()
                handler.post {
                    listener.forEach { it.onDisplayModeSet(displayId, w, h, refresh, false, err) }
                }
            }
        }
    }

    /**
     * 设置显示器缩放（写注册表，需注销/登录生效）
     * 仅允许：100/125/150/175/200/225/250/300
     */
    fun setDisplayScale(displayId: String, scale: Int, timeoutMs: Long = 3000L) {
        checkAuthOrError()?.let { authErr ->
            handler.post { listener.forEach { it.onDisplayScaleSet(displayId, scale, false, false, authErr) } }
            return
        }
        val reqId = nextReqId.getAndIncrement()
        val payload = JSONObject().apply {
            put("display_id", displayId)
            put("scale", scale)
        }.toString().toByteArray()

        // PC 端用 DISPLAY_SCALE_SET 作为响应 CmdID
        registerPendingCall(reqId, SidebandCmd.DISPLAY_SCALE_SET, timeoutMs) { p ->
            val json = try { JSONObject(String(p)) } catch (_: Exception) { null }
            val ok = json?.optBoolean("ok", false) ?: false
            val err = translateError(json?.optString("error", ""))
            val requiresSignOut = json?.optBoolean("requires_sign_out", false) ?: false
            handler.post {
                listener.forEach { it.onDisplayScaleSet(displayId, scale, ok, requiresSignOut, if (ok) null else err) }
            }
        }
        sendExecutor.execute {
            if (!commandSender.sendSidebandCommand(SidebandCmd.DISPLAY_SCALE_SET, reqId, payload)) {
                pendingCalls.remove(reqId)
                val err = buildSendErrorMessage()
                handler.post {
                    listener.forEach { it.onDisplayScaleSet(displayId, scale, false, false, err) }
                }
            }
        }
    }

    // ========== 接收响应（SidebandCommandDispatcher 实现） ==========

    override fun onCommand(cmdId: Int, reqId: Int, payload: ByteArray) {
        when (cmdId) {
            SidebandCmd.DISPLAY_LIST_RESP -> {
                val call = pendingCalls.remove(reqId)
                if (call != null) {
                    call.callback(payload)
                } else {
                    LimeLog.warning("DisplayCtrl: 收到未匹配的 LIST_RESP reqId=$reqId")
                }
            }
            SidebandCmd.DISPLAY_CURRENT -> {
                // 可能是 SWITCH/MODE_SET 的响应，也可能是 PC 主动推送
                val call = if (reqId > 0) pendingCalls.remove(reqId) else null
                if (call != null) {
                    call.callback(payload)
                } else {
                    // PC 主动推送当前显示器变化
                    handleCurrentDisplayPush(payload)
                }
            }
            SidebandCmd.DISPLAY_MODE_LIST_RESP -> {
                val call = pendingCalls.remove(reqId)
                if (call != null) {
                    call.callback(payload)
                } else {
                    LimeLog.warning("DisplayCtrl: 收到未匹配的 MODE_LIST_RESP reqId=$reqId")
                }
            }
            SidebandCmd.AUTH_RESP -> {
                // 指令因未授权被拒时的兜底响应。
                // 正常情况下 PC 端 DisplayModule 五条指令都声明了固定响应 cmd
                // （11/13/15/17），拒绝也会用那些 cmd 回，走不到这里；
                // 但协议允许模块不声明，所以不能假设它永远不出现。
                // 认证本身的结果由 CursorServiceManager 按 reqId 拦截，不会到这。
                val call = pendingCalls.remove(reqId)
                if (call != null) {
                    call.callback(payload)
                } else {
                    LimeLog.info("DisplayCtrl: 收到未匹配的 AUTH_RESP reqId=$reqId")
                }
            }
            SidebandCmd.DISPLAY_SCALE_SET -> {
                // 缩放设置的响应（PC 用相同 CmdID 回复）
                val call = pendingCalls.remove(reqId)
                if (call != null) {
                    call.callback(payload)
                } else {
                    LimeLog.warning("DisplayCtrl: 收到未匹配的 SCALE_SET reqId=$reqId")
                }
            }
            else -> {
                // 非本模块处理的指令，忽略
            }
        }
    }

    private fun handleCurrentDisplayPush(payload: ByteArray) {
        val json = try { JSONObject(String(payload)) } catch (_: Exception) {
            LimeLog.warning("DisplayCtrl: 收到无效 JSON 推送")
            return
        }
        if (!json.optBoolean("ok", false)) {
            handler.post { listener.forEach { it.onCurrentDisplayChanged(null) } }
            return
        }
        val display = CurrentDisplay(
            displayId = json.optString("display_id"),
            name = json.optString("name"),
            width = json.optInt("w"),
            height = json.optInt("h"),
            refreshRate = json.optInt("refresh"),
            scale = json.optInt("scale")
        )
        handler.post { listener.forEach { it.onCurrentDisplayChanged(display) } }
    }

    // ========== 辅助方法 ==========

    private fun registerPendingCall(
        reqId: Int, expectedRespCmd: Int, timeoutMs: Long, callback: (ByteArray) -> Unit
    ) {
        pendingCalls[reqId] = PendingCall(expectedRespCmd, callback, System.currentTimeMillis() + timeoutMs)
        // 设置超时清理
        handler.postDelayed({
            val removed = pendingCalls.remove(reqId)
            if (removed != null) {
                LimeLog.info("DisplayCtrl: 请求超时 reqId=$reqId")
                // 超时回调（错误）
                when (expectedRespCmd) {
                    SidebandCmd.DISPLAY_LIST_RESP -> {
                        listener.forEach { it.onDisplayList(emptyList(), "请求超时") }
                    }
                    // 其余一律走各自的回调，用统一的超时 payload 触发失败分支。
                    // 原先只处理了 DISPLAY_CURRENT，导致 setDisplayScale 和
                    // requestDisplayModes 超时后 UI 收不到任何回调，一直空等。
                    else -> callback(timeoutPayload)
                }
            }
        }, timeoutMs)
    }

    private fun parseDisplayList(payload: ByteArray): Pair<List<DisplayInfo>, String?> {
        return try {
            val arr = JSONArray(String(payload))
            val list = mutableListOf<DisplayInfo>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(DisplayInfo(
                    id = o.optString("id"),
                    deviceId = o.optString("device_id"),
                    name = o.optString("name"),
                    adapter = o.optString("adapter"),
                    x = o.optInt("x"),
                    y = o.optInt("y"),
                    width = o.optInt("w"),
                    height = o.optInt("h"),
                    refreshRate = o.optInt("refresh"),
                    bitsPerPel = o.optInt("bpp"),
                    scale = o.optInt("scale"),
                    isPrimary = o.optBoolean("is_primary"),
                    isActive = o.optBoolean("is_active")
                ))
            }
            list to null
        } catch (e: Exception) {
            LimeLog.warning("DisplayCtrl: 解析显示器列表失败: ${e.message}")
            // 尝试当作 error 响应
            val errJson = try { JSONObject(String(payload)) } catch (_: Exception) { null }
            val rawErr = errJson?.optString("error")
            val errMsg = if (rawErr.isNullOrEmpty()) "解析失败: ${e.message}" else translateError(rawErr)
            emptyList<DisplayInfo>() to errMsg
        }
    }

    private fun parseModeList(payload: ByteArray): Pair<List<DisplayMode>, String?> {
        return try {
            val root = JSONObject(String(payload))
            if (!root.optBoolean("ok", false)) {
                val err = translateError(root.optString("error", ""))
                return emptyList<DisplayMode>() to err
            }
            val arr = root.optJSONArray("modes") ?: return emptyList<DisplayMode>() to null
            val list = mutableListOf<DisplayMode>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(DisplayMode(
                    width = o.optInt("w"),
                    height = o.optInt("h"),
                    refreshRate = o.optInt("refresh"),
                    bitsPerPel = o.optInt("bpp")
                ))
            }
            list to null
        } catch (e: Exception) {
            LimeLog.warning("DisplayCtrl: 解析模式列表失败: ${e.message}")
            emptyList<DisplayMode>() to "解析失败: ${e.message}"
        }
    }
}
