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
 * 声音输出控制管理器
 *
 * 封装与 PC 端 moonlight-sideband 的 Audio 模块交互逻辑，对应 Windows 设置里
 * "选择播放声音的位置"那一页：一份输出设备列表 + 每台设备的音量与静音开关。
 *
 * 使用方式与 [DisplayControlManager] 一致：
 * 1. 由 CursorServiceManager 创建并注册为指令分发器
 * 2. UI 层调用 [requestAudioList] / [setDefaultDevice] / [setVolume] / [setMuted]
 * 3. 通过 [AudioListener] 回调接收结果；PC 端设备变化或本机改了音量时，
 *    由 [AudioListener.onAudioList] 收到同一结构的推送
 *
 * 线程安全：所有方法可在任意线程调用；回调统一派发到 [handler]（默认主线程）。
 */
class AudioControlManager(
    private val commandSender: DisplayControlManager.CommandSender,
    private val handler: Handler = Handler(Looper.getMainLooper())
) : SidebandCommandDispatcher {

    /**
     * 一台输出设备。字段与 PC 端 AUDIO_LIST_RESP 的 JSON 一一对应。
     */
    data class AudioDeviceInfo(
        val id: String,
        val name: String,
        val volume: Int,          // 0-100，与 PC 上音量滑条同一标度
        val muted: Boolean,
        val isDefault: Boolean,   // 即"默认设备"（eConsole 角色）
        val isDefaultComm: Boolean,
        val state: String         // active / disabled / not_present / unplugged
    )

    interface AudioListener {
        /** 设备列表响应，以及 PC 端主动推送的状态变化（两者结构相同） */
        fun onAudioList(devices: List<AudioDeviceInfo>, error: String?)

        /** 写操作（切默认设备 / 改音量 / 改静音）的结果，统一由 AUDIO_OP_RESP 回来 */
        fun onAudioOp(deviceId: String, success: Boolean, error: String?) {}
    }

    private val listeners = mutableListOf<AudioListener>()
    private val nextReqId = AtomicInteger(1)

    /** 专用发送线程：避免在主线程做 socket I/O 触发 NetworkOnMainThreadException */
    private val sendExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SidebandAudioSender").apply { isDaemon = true }
    }

    private data class PendingCall(val callback: (ByteArray) -> Unit)
    private val pendingCalls = ConcurrentHashMap<Int, PendingCall>()

    private val timeoutPayload = """{"ok":false,"error":"timeout"}""".toByteArray()

    fun addListener(l: AudioListener) {
        listeners.add(l)
    }

    fun removeListener(l: AudioListener) {
        listeners.remove(l)
    }

    // ========== 发送请求 ==========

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
     * 把 PC 端返回的机器可读错误码翻译成能直接显示的中文。
     * 与 DisplayControlManager 同一套约定：调用方拿到的已经是可读文案。
     */
    private fun translateError(err: String?): String {
        if (err.isNullOrEmpty()) return "未知错误"
        return when (err) {
            "unauthorized"    -> "未授权：请先在「设置 → 旁路服务令牌」中填写 PC 端的令牌"
            "bad_token"       -> "令牌错误：请重新从 PC 端 moonlight_sideband.ini 复制 token"
            "server_no_token" -> "PC 端未配置令牌：请检查 moonlight_sideband.ini"
            "not_found"       -> "找不到该输出设备（列表可能已过期，请重新获取）"
            "not_applied"     -> "PC 端报告切换成功但默认设备并没有变（详见 PC 端日志）"
            "invalid_payload" -> "请求参数有误"
            "api_failed"      -> "Windows 音频接口调用失败（详见 PC 端日志）"
            "timeout"         -> "请求超时（PC 端无响应）"
            else              -> err
        }
    }

    /**
     * 写指令前先自查认证状态，未认证就直接回调失败，省一次网络往返。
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

    fun requestAudioList(timeoutMs: Long = 3000L) {
        val reqId = nextReqId.getAndIncrement()
        registerPendingCall(reqId, timeoutMs) { payload ->
            val (devices, error) = parseDeviceList(payload)
            handler.post { listeners.forEach { it.onAudioList(devices, error) } }
        }
        sendExecutor.execute {
            if (!commandSender.sendSidebandCommand(SidebandCmd.AUDIO_LIST_REQ, reqId, ByteArray(0))) {
                pendingCalls.remove(reqId)
                val err = buildSendErrorMessage()
                handler.post { listeners.forEach { it.onAudioList(emptyList(), err) } }
            }
        }
    }

    fun setDefaultDevice(deviceId: String, timeoutMs: Long = 5000L) =
        sendWrite(SidebandCmd.AUDIO_DEFAULT_SET, deviceId, timeoutMs) {
            JSONObject().put("device_id", deviceId)
        }

    fun setVolume(deviceId: String, volume: Int, timeoutMs: Long = 3000L) =
        sendWrite(SidebandCmd.AUDIO_VOLUME_SET, deviceId, timeoutMs) {
            JSONObject().apply {
                put("device_id", deviceId)
                put("volume", volume)
            }
        }

    fun setMuted(deviceId: String, muted: Boolean, timeoutMs: Long = 3000L) =
        sendWrite(SidebandCmd.AUDIO_MUTE_SET, deviceId, timeoutMs) {
            JSONObject().apply {
                put("device_id", deviceId)
                put("muted", muted)
            }
        }

    /**
     * 三条写指令的公共路径：payload 的构造延迟到发送线程里做，
     * 但 deviceId 等参数已在调用线程校验过（非法值直接回调，不发包）。
     */
    private fun sendWrite(
        cmdId: Int,
        deviceId: String,
        timeoutMs: Long,
        buildPayload: () -> JSONObject
    ) {
        if (deviceId.isEmpty()) {
            handler.post {
                listeners.forEach { it.onAudioOp(deviceId, false, "请求参数有误") }
            }
            return
        }
        checkAuthOrError()?.let { authErr ->
            handler.post { listeners.forEach { it.onAudioOp(deviceId, false, authErr) } }
            return
        }

        val reqId = nextReqId.getAndIncrement()
        registerPendingCall(reqId, timeoutMs) { p ->
            val json = try { JSONObject(String(p)) } catch (_: Exception) { null }
            val ok = json?.optBoolean("ok", false) ?: false
            val err = translateError(json?.optString("error", ""))
            handler.post {
                listeners.forEach { it.onAudioOp(deviceId, ok, if (ok) null else err) }
            }
        }
        sendExecutor.execute {
            val payload = buildPayload().toString().toByteArray()
            if (!commandSender.sendSidebandCommand(cmdId, reqId, payload)) {
                pendingCalls.remove(reqId)
                val err = buildSendErrorMessage()
                handler.post { listeners.forEach { it.onAudioOp(deviceId, false, err) } }
            }
        }
    }

    // ========== 接收响应与推送 ==========

    override fun onCommand(cmdId: Int, reqId: Int, payload: ByteArray) {
        when (cmdId) {
            SidebandCmd.AUDIO_LIST_RESP, SidebandCmd.AUDIO_OP_RESP -> {
                val call = pendingCalls.remove(reqId)
                if (call != null) {
                    call.callback(payload)
                } else {
                    LimeLog.warning("AudioCtrl: 收到未匹配的响应 cmd=$cmdId reqId=$reqId")
                }
            }
            SidebandCmd.AUDIO_STATE -> {
                // PC 端主动推送（reqId 恒为 0）：设备插拔、本机改了默认设备或音量
                val (devices, error) = parseDeviceList(payload)
                handler.post { listeners.forEach { it.onAudioList(devices, error) } }
            }
            SidebandCmd.AUTH_RESP -> {
                // 未授权被拒的兜底响应。正常不会走到（PC 端对 32/33/34 声明了
                // 固定响应 cmd=35），但协议允许模块不声明，不能假设它永远不出现。
                val call = pendingCalls.remove(reqId)
                if (call != null) {
                    call.callback(payload)
                } else {
                    LimeLog.info("AudioCtrl: 收到未匹配的 AUTH_RESP reqId=$reqId")
                }
            }
            else -> {
                // 非本模块处理的指令，忽略
            }
        }
    }

    private fun parseDeviceList(payload: ByteArray): Pair<List<AudioDeviceInfo>, String?> {
        return try {
            val root = JSONObject(String(payload))
            val arr: JSONArray = root.optJSONArray("devices")
                ?: return emptyList<AudioDeviceInfo>() to
                        if (root.has("error")) translateError(root.optString("error")) else null
            val list = mutableListOf<AudioDeviceInfo>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    AudioDeviceInfo(
                        id = o.optString("id"),
                        name = o.optString("name"),
                        volume = o.optInt("volume"),
                        muted = o.optBoolean("muted"),
                        isDefault = o.optBoolean("is_default"),
                        isDefaultComm = o.optBoolean("is_default_comm"),
                        state = o.optString("state")
                    )
                )
            }
            list to null
        } catch (e: Exception) {
            LimeLog.warning("AudioCtrl: 解析输出设备列表失败: ${e.message}")
            emptyList<AudioDeviceInfo>() to "解析失败: ${e.message}"
        }
    }

    private fun registerPendingCall(reqId: Int, timeoutMs: Long, callback: (ByteArray) -> Unit) {
        pendingCalls[reqId] = PendingCall(callback)
        handler.postDelayed({
            if (pendingCalls.remove(reqId) != null) {
                LimeLog.info("AudioCtrl: 请求超时 reqId=$reqId")
                callback(timeoutPayload)
            }
        }, timeoutMs)
    }
}
