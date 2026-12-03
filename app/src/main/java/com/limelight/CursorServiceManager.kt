package com.limelight

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.Gravity
import android.view.PointerIcon
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import com.limelight.binding.input.touch.LocalCursorRenderer
import com.limelight.binding.input.touch.RelativeTouchContext
import com.limelight.binding.input.touch.TouchContext
import com.limelight.preferences.PreferenceConfiguration
import com.limelight.sideband.AudioControlManager
import com.limelight.sideband.DisplayControlManager
import com.limelight.sideband.MouseModeControlManager
import com.limelight.sideband.SidebandCmd
import com.limelight.sideband.SidebandCommandDispatcher
import com.limelight.sideband.SidebandProtocol
import com.limelight.ui.CursorView
import com.limelight.ui.StreamView
import org.json.JSONObject
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

/**
 * 光标服务管理器
 * 负责光标网络服务（接收服务端光标变化）、动画播放、本地光标渲染器管理。
 * 从 Game 类提取，减少 Game 的职责范围。
 *
 * 此类同时承担旁路通道双向通信职责：
 * - 接收 PC 端控制指令包并分发到 [commandDispatchers]
 * - 通过 [sendSidebandCommand] 向 PC 发送控制指令
 */
class CursorServiceManager(
    private val streamView: StreamView,
    private val cursorOverlay: CursorView?,
    private val prefConfig: PreferenceConfiguration,
    private val relativeTouchContextMap: Array<TouchContext?>,
    private val uiCallback: UiCallback
) : DisplayControlManager.CommandSender {

    /**
     * UI 回调接口，用于与 Activity 交互
     */
    interface UiCallback {
        fun runOnUi(runnable: Runnable)
        fun isActivityAlive(): Boolean
        /** 兼容 12.12.0 调用方：主机不支持新光标模式时提示（sideband 版不触发，留空实现） */
        fun onLocalCursorFallback() {}
    }

    private var cursorNetworkThread: Thread? = null
    @Volatile
    private var isCursorNetworking = false
    private var cursorSocket: Socket? = null
    @Volatile
    private var cursorSocketOutput: OutputStream? = null
    private var computerIpAddress: String? = null

    /**
     * 最后一次发送失败的错误信息（用于 UI 诊断）。
     * 由 [sendSidebandCommand] 在失败路径写入，成功发送时清空。
     */
    @Volatile
    private var lastSendError: String? = null

    /**
     * 本条连接是否已通过令牌认证。
     *
     * 注意：认证状态绑定在 **TCP 连接** 上，不是绑定设备。
     * PC 端为每条连接独立记录，因此断线重连、PC 端重启之后都必须重新认证。
     * 所以这里在每次建立连接时重置为 false，断开时也重置 —— 千万不要持久化它。
     */
    @Volatile
    private var sidebandAuthenticated = false

    /** 最后一次认证失败的原因（用于 UI 提示） */
    @Volatile
    private var lastAuthError: String? = null

    private var currentAnimationTask: Runnable? = null
    private val animationHandler = Handler(Looper.getMainLooper())

    private val cursorCache = LruCache<Int, Bitmap>(100)

    /** 系统鼠标指针模式下，触摸操作由 overlay 代为显示主机光标（PointerIcon 只跟随真实指针）。 */
    @Volatile
    private var touchCursorVisible = false

    /** 串流输出到外接屏/演示屏时，PointerIcon 无法画到视频画面，退回主机合成光标。 */
    private var externalDisplayActive = false

    /**
     * 主机提示“游戏捕获指针”时，会话内暂停触控板的本地光标覆盖层。
     * 只影响渲染，不改用户的 [PreferenceConfiguration.enableLocalCursorRendering]，
     * 也不停旁路通道 —— 停了就收不到后续“回到桌面”的恢复提示。
     */
    @Volatile
    private var localCursorSuppressed = false

    /** 所有相对触控上下文共享的本地光标渲染器（主机只有一个光标，位置必须唯一）。 */
    private var localCursorRenderer: LocalCursorRenderer? = null

    /** 最近一次覆盖层光标位置（进入桌面模式时立即按它显示，避免等第一帧鼠标事件） */
    private var lastTouchCursorX = Float.NaN
    private var lastTouchCursorY = Float.NaN

    /** 最近一次收到的光标图案，触摸光标 overlay 直接复用 */
    private var lastCursorBitmap: Bitmap? = null
    private var lastCursorHotX = 0
    private var lastCursorHotY = 0

    // ========== 旁路指令分发 ==========

    /**
     * 指令分发器集合。PC 端发来的控制指令会按注册顺序分发给所有分发器。
     * 线程安全：使用 ConcurrentHashMap，支持运行时增删。
     */
    private val commandDispatchers = ConcurrentHashMap<String, SidebandCommandDispatcher>()

    /**
     * 注册指令分发器
     * @param key 唯一键，用于后续 [unregisterCommandDispatcher] 移除
     */
    fun registerCommandDispatcher(key: String, dispatcher: SidebandCommandDispatcher) {
        commandDispatchers[key] = dispatcher
    }

    fun unregisterCommandDispatcher(key: String) {
        commandDispatchers.remove(key)
    }

    /**
     * PC 端文本插入符位置监听。
     * 用于安卓端输入法弹出时避让，避免键盘挡住 PC 上的插入符与候选框。
     */
    fun interface TextCaretListener {
        /**
         * @param caretPerTenThousand 插入符在 PC 显示器高度中的位置，
         *        万分比 0..10000；-1 表示当前不在文本输入状态
         */
        fun onTextCaretChanged(caretPerTenThousand: Int)
    }

    @Volatile
    private var textCaretListener: TextCaretListener? = null

    /** 避免"收到插入符包但无监听者"的警告刷屏 */
    @Volatile
    private var warnedNoCaretListener = false

    fun setTextCaretListener(listener: TextCaretListener?) {
        textCaretListener = listener
    }

    /**
     * 向 PC 发送控制指令
     * @return true 表示已发送（socket 已连接）；false 表示未连接
     */
    override fun sendSidebandCommand(cmdId: Int, reqId: Int, payload: ByteArray): Boolean {
        if (!isCursorNetworking) {
            lastSendError = "光标服务未运行"
            LimeLog.warning("Sideband: 发送失败 - 光标服务未运行 (cmdId=$cmdId)")
            return false
        }
        val out = cursorSocketOutput
        if (out == null) {
            lastSendError = "socket 未连接（等待重连中）"
            LimeLog.warning("Sideband: 发送失败 - socket 未连接（等待重连中）(cmdId=$cmdId)")
            return false
        }

        // 包格式: [BodyLen(4)] [MAGIC_HASH(4)] [CmdID(4)] [ReqID(4)] [PayloadLen(4)] [Payload...]
        val bodyLen = SidebandProtocol.COMMAND_HEADER_SIZE + payload.size
        val packet = ByteBuffer.allocate(4 + bodyLen).order(ByteOrder.LITTLE_ENDIAN)
        packet.putInt(bodyLen)
        packet.putInt(SidebandProtocol.MAGIC_HASH)
        packet.putInt(cmdId)
        packet.putInt(reqId)
        packet.putInt(payload.size)
        if (payload.isNotEmpty()) {
            packet.put(payload)
        }

        return try {
            synchronized(this) {
                out.write(packet.array())
                out.flush()
            }
            lastSendError = null
            true
        } catch (e: Exception) {
            lastSendError = "${e.javaClass.simpleName}: ${e.message}"
            LimeLog.warning("Sideband: 发送指令失败 cmdId=$cmdId reqId=$reqId: ${e.javaClass.simpleName}: ${e.message}")
            // 发送失败通常意味着连接已断开，主动关闭触发重连
            try { cursorSocket?.close() } catch (_: Exception) {}
            cursorSocketOutput = null
            false
        }
    }

    override fun getLastSendError(): String? = lastSendError

    /**
     * 旁路通道是否已连接（socket 输出流可用）。
     * UI 层可用于显示连接状态。
     */
    override fun isSidebandConnected(): Boolean = isCursorNetworking && cursorSocketOutput != null

    override fun isSidebandAuthenticated(): Boolean = sidebandAuthenticated

    override fun getLastAuthError(): String? = lastAuthError

    /**
     * 发送认证请求。在 socket 建立后立即调用。
     *
     * 令牌为空时不发送，只记一条日志 —— 此时行为与加入认证之前完全一致：
     * 光标推送和只读查询正常，只有改系统状态的指令会被 PC 端拒绝。
     */
    private fun sendAuthRequest() {
        val token = prefConfig.sidebandToken
        if (token.isEmpty()) {
            lastAuthError = "未配置令牌"
            LimeLog.info("Sideband: 未配置令牌，跳过认证（光标与只读查询不受影响）")
            return
        }

        val payload = JSONObject().apply { put("token", token) }.toString().toByteArray()
        // 用一个独立的 reqId，避免与 DisplayControlManager 的 nextReqId（从 1 递增）撞号。
        // 也不能用 0 —— PC 端主动推送用的就是 reqId=0，客户端靠它区分推送与响应。
        if (sendSidebandCommand(SidebandCmd.AUTH_REQ, AUTH_REQ_ID, payload)) {
            LimeLog.info("Sideband: 已发送认证请求")
        } else {
            lastAuthError = "认证请求发送失败"
            LimeLog.warning("Sideband: 认证请求发送失败")
        }
    }

    /**
     * 声明本端支持的旁路扩展能力。每次连接建立后都要重发。
     *
     * PC 端只向声明了 "mouse_mode":true 的连接推送 CmdID=103；
     * 不声明 caret_ext 是因为本端仍走老的 CmdID=2 文本光标包。
     * 老服务端会忽略未知字段，只回一张能力表。
     */
    private fun sendHello() {
        val payload = JSONObject().apply {
            put("proto_ver", 1)
            // 能力始终声明；自动开关只在本地决定是否应用。
            // 这样会话中打开开关时，已经收到的建议可以立即生效。
            put("mouse_mode", true)
        }.toString().toByteArray()

        if (sendSidebandCommand(SidebandCmd.HELLO, HELLO_REQ_ID, payload)) {
            LimeLog.info("Sideband: 已发送 HELLO（mouse_mode）")
        } else {
            LimeLog.warning("Sideband: HELLO 发送失败")
        }
    }

    /**
     * 处理 PC 端返回的认证结果。
     * 注意 AUTH_RESP 有两种来源，靠 reqId 区分：
     *   reqId == AUTH_REQ_ID  → 这是本次认证的结果
     *   其它                  → 是某条指令因未授权被拒的兜底响应（交给分发器处理）
     */
    private fun handleAuthResponse(reqId: Int, payload: ByteArray) {
        if (reqId != AUTH_REQ_ID) return

        val json = try { JSONObject(String(payload)) } catch (_: Exception) { null }
        val ok = json?.optBoolean("ok", false) ?: false
        if (ok) {
            sidebandAuthenticated = true
            lastAuthError = null
            LimeLog.info("Sideband: 认证通过")
        } else {
            sidebandAuthenticated = false
            val err = json?.optString("error", "") ?: ""
            lastAuthError = if (err.isEmpty()) "认证失败" else err
            // 不要在这里自动重试：PC 端对连错令牌有次数限制，连错 5 次会直接断开连接
            LimeLog.warning("Sideband: 认证失败 error=$err")
        }
    }

    /**
     * 确保旁路通道服务正在运行（按需启动）。
     * 如果服务未运行，使用给定主机地址启动；如果已运行则保持不变。
     * 不会停止已运行的服务（即使原本是为光标渲染启动的）。
     *
     * @param hostAddress PC 端 IP 地址
     * @return true 表示服务已在运行或已启动；false 表示 hostAddress 为空
     */
    fun ensureServiceRunning(hostAddress: String?): Boolean {
        if (hostAddress.isNullOrEmpty()) return false
        computerIpAddress = hostAddress
        if (!isCursorNetworking) {
            LimeLog.info("CursorNet: 按需启动旁路通道服务 host=$hostAddress")
            startService()
        }
        return true
    }

    /**
     * 创建 [DisplayControlManager] 并自动注册为指令分发器。
     * 返回的实例可用于发起显示器控制请求。
     */
    fun createDisplayControlManager(): DisplayControlManager {
        val mgr = DisplayControlManager(this, animationHandler)
        registerCommandDispatcher("display", mgr)
        return mgr
    }

    /**
     * 创建 [AudioControlManager] 并自动注册为指令分发器。
     * 与显示器控制共用同一条 TCP 连接与同一次认证。
     */
    fun createAudioControlManager(): AudioControlManager {
        val mgr = AudioControlManager(this, animationHandler)
        registerCommandDispatcher("audio", mgr)
        return mgr
    }

    /**
     * 创建 [MouseModeControlManager] 并自动注册为指令分发器。
     * PC 端只向 HELLO 声明 "mouse_mode":true 的连接推送 CmdID=103。
     */
    fun createMouseModeControlManager(): MouseModeControlManager {
        val mgr = MouseModeControlManager(animationHandler)
        registerCommandDispatcher("mouse_mode", mgr)
        return mgr
    }

    // ========== 本地光标渲染器管理 ==========

    fun initializeLocalCursorRenderers(width: Int, height: Int) {
        if (cursorOverlay == null) return

        val renderer = localCursorRenderer
        val shared = if (renderer == null) {
            LocalCursorRenderer(cursorOverlay, width, height).also { localCursorRenderer = it }
        } else {
            renderer.setViewDimensions(width, height)
            renderer
        }

        val shouldShow = prefConfig.enableLocalCursorRendering &&
                !localCursorSuppressed &&
                prefConfig.touchscreenTrackpad &&
                !prefConfig.usesSystemMousePointer &&
                !externalDisplayActive

        for (context in relativeTouchContextMap) {
            if (context != null && context is RelativeTouchContext) {
                context.setLocalCursorRenderer(shared)
                context.setEnableLocalCursorRendering(shouldShow)
            }
        }
        applyLocalCursorVisibility(shouldShow)
    }

    fun destroyLocalCursorRenderers() {
        localCursorRenderer?.let {
            it.hide()
            it.destroy()
        }
        localCursorRenderer = null
        for (context in relativeTouchContextMap) {
            if (context != null && context is RelativeTouchContext) {
                context.setLocalCursorRenderer(null)
            }
        }
    }

    fun refreshLocalCursorState(enabled: Boolean) {
        if (!prefConfig.usesSystemMousePointer) {
            touchCursorVisible = false
        }
        val shouldRender = enabled && !localCursorSuppressed &&
                !prefConfig.usesSystemMousePointer && !externalDisplayActive

        for (context in relativeTouchContextMap) {
            if (context != null && context is RelativeTouchContext) {
                context.setEnableLocalCursorRendering(shouldRender)
            }
        }
        applyLocalCursorVisibility(shouldRender)
        // 外接鼠标的自动切换依赖旁路通道下发 CmdID=103，
        // 即使本地光标渲染关着也要保持连接（触控板场景由本地光标本身拉起）。
        updateServiceState(enabled || keepSidebandForAutoMouseMode())
    }

    private fun keepSidebandForAutoMouseMode(): Boolean =
        prefConfig.enableAutoMouseMode &&
        prefConfig.supportsDesktopMouseMode &&
        prefConfig.enableNativeMousePointer

    /**
     * 主机建议相对（游戏捕获指针）时暂停本地光标覆盖层，回到绝对（桌面）时恢复。
     * 会话内生效，不改用户保存的本地光标开关，也不停旁路通道。
     */
    fun setLocalCursorSuppressed(suppressed: Boolean) {
        if (localCursorSuppressed == suppressed) return
        localCursorSuppressed = suppressed

        val shouldRender = prefConfig.enableLocalCursorRendering &&
                !localCursorSuppressed &&
                prefConfig.touchscreenTrackpad &&
                !prefConfig.usesSystemMousePointer &&
                !externalDisplayActive

        for (context in relativeTouchContextMap) {
            if (context != null && context is RelativeTouchContext) {
                context.setEnableLocalCursorRendering(shouldRender)
            }
        }
        applyLocalCursorVisibility(shouldRender)
    }

    /** 覆盖层可见性只由共享渲染器控制，各触控上下文不再各自 show/hide。 */
    private fun applyLocalCursorVisibility(visible: Boolean) {
        localCursorRenderer?.let {
            if (visible) it.show() else it.hide()
        }
    }

    /**
     * 外接屏/演示屏切换回调。
     * PointerIcon 只能画在本机输入屏，外接输出时退回主机合成光标。
     */
    fun setExternalDisplayActive(active: Boolean) {
        if (externalDisplayActive == active) return
        externalDisplayActive = active
        refreshCursorMode()
    }

    /** 系统指针模式下触摸时，由 overlay 代为显示主机光标（PointerIcon 只跟随真实指针）。 */
    fun showTouchCursorAt(x: Float, y: Float) {
        if (!prefConfig.usesSystemMousePointer || externalDisplayActive || cursorOverlay == null) return

        lastTouchCursorX = x
        lastTouchCursorY = y
        touchCursorVisible = true
        val bmp = lastCursorBitmap
        if (bmp != null) {
            cursorOverlay.setCursorBitmap(bmp, lastCursorHotX, lastCursorHotY)
        } else {
            cursorOverlay.resetToDefault()
        }
        cursorOverlay.updateCursorPosition(x, y)
        cursorOverlay.show()
    }

    fun hideTouchCursor() {
        if (!touchCursorVisible) return

        touchCursorVisible = false
        cursorOverlay?.hide()
        if (!(Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && prefConfig.usesSystemMousePointer)) {
            cursorOverlay?.resetToDefault()
        }
    }

    /**
     * 外接鼠标 + 远程桌面模式：隐藏系统指针，改由覆盖层绘制宿主光标。
     * 系统指针可以移出视频画面，捕获切换后还会退回安卓默认箭头；
     * 覆盖层始终留在画面内，样式直接取缓存的主机光标。
     */
    private fun usesDesktopCursorOverlay(): Boolean =
        prefConfig.usesSystemMousePointer && !externalDisplayActive && cursorOverlay != null

    /** 桌面模式是否由覆盖层绘制光标（此时鼠标移动应保留覆盖层，不能再隐藏）。 */
    fun isDesktopCursorOverlayActive(): Boolean = usesDesktopCursorOverlay()

    /** 进入/刷新桌面光标呈现：覆盖层模式隐藏系统箭头，退出时恢复。 */
    private fun applyDesktopCursorPresentation() {
        // View.pointerIcon / PointerIcon 都是 API 24+：低版本只保留覆盖层路径
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            hideTouchCursor()
            return
        }
        if (usesDesktopCursorOverlay()) {
            uiCallback.runOnUi {
                if (!uiCallback.isActivityAlive()) return@runOnUi
                try {
                    val nullIcon = PointerIcon.getSystemIcon(
                        streamView.context, PointerIcon.TYPE_NULL
                    )
                    streamView.pointerIcon = nullIcon
                    // 整个窗口隐藏系统箭头：指针移出画面时也不露出安卓默认样式，
                    // 画面内由覆盖层绘制宿主光标。
                    streamView.rootView?.pointerIcon = nullIcon
                    // 有上次位置就立即显示，不用等第一帧鼠标事件
                    if (!lastTouchCursorX.isNaN()) {
                        showTouchCursorAt(lastTouchCursorX, lastTouchCursorY)
                    }
                } catch (_: Exception) {}
            }
        } else {
            hideTouchCursor()
            uiCallback.runOnUi {
                if (!uiCallback.isActivityAlive()) return@runOnUi
                try {
                    streamView.rootView?.pointerIcon = null
                } catch (_: Exception) {}
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && prefConfig.usesSystemMousePointer) {
                applyHostPointerIcon()
            }
        }
    }

    /** 系统指针模式（外接屏/无覆盖层）下立即恢复缓存的宿主光标样式，避免退回安卓默认箭头。 */
    @RequiresApi(Build.VERSION_CODES.N)
    private fun applyHostPointerIcon() {
        val bmp = lastCursorBitmap
        uiCallback.runOnUi {
            if (!uiCallback.isActivityAlive()) return@runOnUi
            try {
                streamView.pointerIcon = if (bmp != null) {
                    PointerIcon.create(bmp, lastCursorHotX.toFloat(), lastCursorHotY.toFloat())
                } else {
                    PointerIcon.getSystemIcon(streamView.context, PointerIcon.TYPE_ARROW)
                }
            } catch (_: Exception) {}
        }
    }

    // ========== 光标与视频流同步 ==========

    fun syncCursorWithStream() {
        if (cursorOverlay == null) return

        val x = streamView.x
        val y = streamView.y
        val w = streamView.width
        val h = streamView.height

        if (w == 0 || h == 0) return

        val params = cursorOverlay.layoutParams

        if (params is FrameLayout.LayoutParams) {
            params.gravity = Gravity.TOP or Gravity.LEFT
        }

        var needLayout = false
        if (params.width != w || params.height != h) {
            params.width = w
            params.height = h
            needLayout = true
        }

        if (needLayout) {
            cursorOverlay.layoutParams = params
        }

        cursorOverlay.pivotX = streamView.pivotX
        cursorOverlay.pivotY = streamView.pivotY
        cursorOverlay.scaleX = streamView.scaleX
        cursorOverlay.scaleY = streamView.scaleY
        cursorOverlay.x = x
        cursorOverlay.y = y

        initializeLocalCursorRenderers(w, h)

        LimeLog.info("CursorFix: Sync executed: W=$w H=$h X=$x")
    }

    // ========== 光标网络服务 ==========

    fun startService() {
        if (isCursorNetworking) return
        isCursorNetworking = true

        cursorNetworkThread = Thread {
            while (isCursorNetworking) {
                try {
                    val socket = Socket()
                    cursorSocket = socket
                    socket.connect(InetSocketAddress(computerIpAddress, CURSOR_PORT), 3000)
                    socket.tcpNoDelay = true
                    val dis = DataInputStream(socket.getInputStream())
                    cursorSocketOutput = socket.getOutputStream()

                    cursorCache.evictAll()

                    // 新连接一律从未认证开始，然后立即提交令牌。
                    // 这是重连路径的必经之处，因此重连后会自动重新认证。
                    sidebandAuthenticated = false
                    sendHello()
                    sendAuthRequest()

                    while (isCursorNetworking) {
                        val lenBytes = ByteArray(4)
                        dis.readFully(lenBytes)
                        val packetLen = (lenBytes[0].toInt() and 0xFF) or
                                ((lenBytes[1].toInt() and 0xFF) shl 8) or
                                ((lenBytes[2].toInt() and 0xFF) shl 16) or
                                ((lenBytes[3].toInt() and 0xFF) shl 24)

                        val bodyData = ByteArray(packetLen)
                        dis.readFully(bodyData)

                        val wrapped = ByteBuffer.wrap(bodyData)
                        wrapped.order(ByteOrder.LITTLE_ENDIAN)

                        val cursorHash = wrapped.int

                        if (cursorHash == SidebandProtocol.MAGIC_HASH) {
                            // 控制指令包: [Hash][CmdID][ReqID][PayloadLen][Payload...]
                            handleSidebandCommand(wrapped, packetLen)
                            continue
                        }

                        // 普通光标包: [Hash][HotX][HotY][Frames][Delay][PNG...]
                        val hotX = wrapped.int
                        val hotY = wrapped.int
                        val frameCount = wrapped.int
                        val frameDelay = wrapped.int

                        val headerSize = 20
                        val pngSize = packetLen - headerSize

                        var targetBitmap: Bitmap?

                        if (pngSize > 0) {
                            targetBitmap = BitmapFactory.decodeByteArray(bodyData, headerSize, pngSize)
                            if (targetBitmap != null) {
                                cursorCache.put(cursorHash, targetBitmap)
                            }
                        } else {
                            targetBitmap = cursorCache.get(cursorHash)
                            if (targetBitmap == null) {
                                LimeLog.warning("CursorNet: 缓存未命中! Hash: $cursorHash")
                                continue
                            }
                        }

                        if (targetBitmap != null) {
                            val finalBmp = targetBitmap
                            uiCallback.runOnUi { handleCursorUpdate(finalBmp, hotX, hotY, frameCount, frameDelay) }
                        }
                    }
                } catch (e: Exception) {
                    LimeLog.warning("CursorNet: Connection disconnected or failed: ${e.message}")
                } finally {
                    try { cursorSocket?.close() } catch (_: Exception) {}
                    cursorSocket = null
                    cursorSocketOutput = null
                    // 认证随连接失效
                    sidebandAuthenticated = false

                    if (isCursorNetworking) {
                        stopCurrentAnimation()
                        restoreDefaultCursor()

                        LimeLog.info("CursorNet: 2秒后重试连接...")
                        try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
                    }
                }
            }
            LimeLog.info("CursorNet: 服务线程已退出")
        }.also { it.start() }
    }

    /**
     * 处理 PC 端发来的控制指令包
     * 输入的 [wrapped] 已经读取了 Hash（MAGIC_HASH），位置在 CmdID 之前。
     */
    private fun handleSidebandCommand(wrapped: ByteBuffer, packetLen: Int) {
        if (packetLen < SidebandProtocol.COMMAND_HEADER_SIZE) {
            LimeLog.warning("Sideband: 控制包长度不足: $packetLen")
            return
        }
        val cmdId = wrapped.int
        val reqId = wrapped.int
        val thirdField = wrapped.int

        // ⚠ 老格式文本光标包（CmdID=2）必须在通用长度校验**之前**处理。
        //
        // 它的 body 是固定 20 字节：[Hash][CmdID=2][YPercent][0][0]，
        // 第三个槽位是恒为 0 的填充，并不是 PayloadLen。而新格式控制包的
        // body 是 16 + PayloadLen，所以老包永远算出 20 != 16+0，
        // 会被下面那道校验判为畸形并丢弃 —— 表现就是 logcat 里刷屏的
        // "PayloadLen 不匹配 declared=0 actual=4"，而插入符位置一条都送不出去。
        if (cmdId == SidebandCmd.TEXT_CURSOR_STATE) {
            // 老格式：reqId 槽位实际就是插入符位置，
            // 单位是**万分比**（0..10000，不是百分比），-1 表示退出输入状态。
            // 见 PC 端 CursorModule::UpdateTextCursorState。
            val caretPerTenThousand = reqId
            val l = textCaretListener
            if (l != null) {
                uiCallback.runOnUi { l.onTextCaretChanged(caretPerTenThousand) }
            } else if (!warnedNoCaretListener) {
                // 只警告一次：包确实收到了，但没人处理 —— 多半是输入法避让功能被关掉了
                warnedNoCaretListener = true
                LimeLog.warning("Sideband: 收到文本光标状态但无监听者（输入法避让未启用？）")
            }
            return
        }

        // 以下为新格式控制指令包：[Hash][CmdID][ReqID][PayloadLen][Payload...]
        val payloadLen = thirdField
        val expectedBodyLen = SidebandProtocol.COMMAND_HEADER_SIZE + payloadLen
        if (packetLen != expectedBodyLen) {
            LimeLog.warning("Sideband: PayloadLen 不匹配 cmd=$cmdId declared=$payloadLen actual=${packetLen - SidebandProtocol.COMMAND_HEADER_SIZE}")
            return
        }

        val payload = if (payloadLen > 0) {
            ByteArray(payloadLen).also { wrapped.get(it) }
        } else {
            ByteArray(0)
        }

        // 认证响应：只有 reqId 匹配本次认证请求时才在这里消费；
        // 其余 AUTH_RESP（指令被拒的兜底响应）继续往下分发给各分发器
        if (cmdId == SidebandCmd.AUTH_RESP) {
            handleAuthResponse(reqId, payload)
            if (reqId == AUTH_REQ_ID) return
        }

        // 分发给所有注册的分发器
        for (dispatcher in commandDispatchers.values) {
            try {
                dispatcher.onCommand(cmdId, reqId, payload)
            } catch (e: Exception) {
                LimeLog.warning("Sideband: 分发器异常 cmdId=$cmdId: ${e.message}")
            }
        }
    }

    fun stopService() {
        isCursorNetworking = false
        touchCursorVisible = false
        externalDisplayActive = false

        cursorNetworkThread?.interrupt()

        try { cursorSocket?.close() } catch (_: Exception) {}
        cursorSocket = null

        uiCallback.runOnUi {
            if (!uiCallback.isActivityAlive()) return@runOnUi
            restoreDefaultCursorOnUiThread()
        }

        LimeLog.info("CursorNet: 服务已停止")
    }

    fun updateServiceState(shouldRun: Boolean) {
        updateServiceState(shouldRun, null)
    }

    fun updateServiceState(shouldRun: Boolean, hostAddress: String?) {
        if (hostAddress != null) {
            computerIpAddress = hostAddress
        }

        if (shouldRun) {
            if (!isCursorNetworking && computerIpAddress != null) {
                LimeLog.info("CursorNet: Enabling cursor service during stream with host: $computerIpAddress")
                startService()
            }
        } else {
            if (isCursorNetworking) {
                LimeLog.info("CursorNet: Disabling cursor service during stream")
                stopService()
            }
        }
    }

    fun isServiceRunning(): Boolean = isCursorNetworking

    // ========== 12.12.0 兼容接口（sideband 版主架构下为空实现/委托） ==========

    /** 连接开始钩子（12.12.0 语义）。sideband 服务由 [ensureServiceRunning] 按需启动，无需动作。 */
    fun onConnectionStarted() {}

    /**
     * 光标模式刷新（12.12.0 语义）。
     * 合并后各调用方（游戏菜单"本地光标渲染"开关、触摸模式切换）经由此处
     * 应用渲染器开关状态并同步几何，委托 [refreshLocalCursorState]。
     */
    fun refreshCursorMode() {
        refreshLocalCursorState(prefConfig.enableLocalCursorRendering)
        syncCursorWithStream()
        applyDesktopCursorPresentation()
    }

    /**
     * 串流分辨率变化（12.12.0 语义）。
     * sideband 版光标由服务端推送驱动，仅同步几何即可。
     */
    fun onStreamResolutionChanged(width: Int, height: Int) {
        syncCursorWithStream()
    }

    /**
     * common-c 光标更新入口（12.12.0 语义）。
     * sideband 版的光标帧由旁路通道 socket 驱动（见 [handleCursorUpdate]），此处忽略。
     */
    fun onCursorUpdate(
        flags: Int,
        shapeId: Int,
        width: Int,
        height: Int,
        hotspotX: Int,
        hotspotY: Int,
        bgraPixels: ByteArray?
    ) {}

    /** 销毁（12.12.0 语义）：停止旁路通道服务并清理光标呈现。 */
    fun destroy() {
        stopService()
    }

    // ========== 内部方法 ==========

    private fun stopCurrentAnimation() {
        animationHandler.removeCallbacksAndMessages(null)
        currentAnimationTask = null
    }

    private fun handleCursorUpdate(spriteSheet: Bitmap, hotX: Int, hotY: Int, frameCount: Int, frameDelay: Int) {
        stopCurrentAnimation()

        if (frameCount <= 1) {
            setSystemOrOverlayCursor(spriteSheet, hotX, hotY)
            return
        }

        try {
            val singleFrameW = spriteSheet.width
            val singleFrameH = spriteSheet.height / frameCount

            val frames = Array(frameCount) { i ->
                Bitmap.createBitmap(spriteSheet, 0, i * singleFrameH, singleFrameW, singleFrameH)
            }

            currentAnimationTask = object : Runnable {
                var index = 0
                override fun run() {
                    if (!isCursorNetworking) return
                    setSystemOrOverlayCursor(frames[index], hotX, hotY)
                    index = (index + 1) % frameCount
                    animationHandler.postDelayed(this, if (frameDelay > 0) frameDelay.toLong() else 33L)
                }
            }.also { it.run() }
        } catch (e: Exception) {
            LimeLog.warning("CursorNet: 动画处理失败: ${e.message}")
            setSystemOrOverlayCursor(spriteSheet, hotX, hotY)
        }
    }

    private fun setSystemOrOverlayCursor(bitmap: Bitmap, hotX: Int, hotY: Int) {
        lastCursorBitmap = bitmap
        lastCursorHotX = hotX
        lastCursorHotY = hotY
        if (externalDisplayActive) {
            // 外接屏：PointerIcon 只能画在本机屏，光标交给主机合成
            restoreDefaultCursorOnUiThread()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && prefConfig.usesSystemMousePointer) {
            if (usesDesktopCursorOverlay()) {
                // 桌面覆盖层模式：样式直接喂给覆盖层，系统指针保持隐藏
                cursorOverlay?.setCursorBitmap(bitmap, hotX, hotY)
            } else {
                uiCallback.runOnUi {
                    if (!uiCallback.isActivityAlive()) return@runOnUi
                    try {
                        streamView.pointerIcon = PointerIcon.create(
                            bitmap, hotX.toFloat(), hotY.toFloat()
                        )
                    } catch (_: Exception) {}
                }
            }
            if (touchCursorVisible) {
                cursorOverlay?.setCursorBitmap(bitmap, hotX, hotY)
            }
        } else {
            cursorOverlay?.setCursorBitmap(bitmap, hotX, hotY)
        }
    }

    private fun restoreDefaultCursor() {
        uiCallback.runOnUi { restoreDefaultCursorOnUiThread() }
    }

    private fun restoreDefaultCursorOnUiThread() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && prefConfig.usesSystemMousePointer) {
            try {
                streamView.pointerIcon = PointerIcon.getSystemIcon(
                    streamView.context, PointerIcon.TYPE_ARROW
                )
            } catch (_: Exception) {}
        } else {
            cursorOverlay?.resetToDefault()
        }
    }

    companion object {
        private const val CURSOR_PORT = 5005

        /**
         * 认证请求专用的 reqId。
         * 取一个 DisplayControlManager 的 nextReqId（从 1 递增）不可能达到的值，
         * 避免与业务请求撞号；也不能用 0，那是 PC 端主动推送的保留值。
         */
        private const val AUTH_REQ_ID = Int.MAX_VALUE

        /** HELLO 专用的 reqId，同样避开业务请求与 PC 推送的保留值。 */
        private const val HELLO_REQ_ID = Int.MAX_VALUE - 1
    }
}

internal object CursorModePolicy {
    fun shouldShowPlaceholderSystemCursor(
        cursorStateKnown: Boolean,
        hostCursorVisible: Boolean,
        hasCursorShape: Boolean,
        usesSystemMousePointer: Boolean
    ): Boolean {
        return usesSystemMousePointer &&
                (!cursorStateKnown || (hostCursorVisible && !hasCursorShape))
    }

    fun shouldUseLocalMode(
        nativePointerSupported: Boolean,
        nativePointerEnabled: Boolean,
        touchpadEnabled: Boolean,
        localCursorEnabled: Boolean,
        hasCursorOverlay: Boolean,
        externalDisplayActive: Boolean = false
    ): Boolean {
        // Android may keep the system pointer on the tablet's input display. A
        // PointerIcon on the Presentation cannot move it to the video display.
        // Keep the host cursor in the video for external output, including when
        // the saved touchpad preference requests a local overlay on the tablet.
        if (externalDisplayActive) return false

        val nativePointer = nativePointerSupported && nativePointerEnabled
        val touchpadOverlay = touchpadEnabled && localCursorEnabled && hasCursorOverlay
        return nativePointer || touchpadOverlay
    }

    fun shouldRenderTouchpadOverlay(
        localModeActive: Boolean,
        nativePointerSupported: Boolean,
        touchpadEnabled: Boolean,
        localCursorEnabled: Boolean,
        nativePointerEnabled: Boolean
    ): Boolean {
        return localModeActive && touchpadEnabled && localCursorEnabled &&
                !(nativePointerSupported && nativePointerEnabled)
    }
}

internal object CursorPixelConverter {
    fun bgraToArgb(pixels: ByteArray): IntArray {
        require(pixels.size % 4 == 0) { "BGRA payload length must be divisible by 4" }
        return IntArray(pixels.size / 4) { index ->
            val offset = index * 4
            val b = pixels[offset].toInt() and 0xFF
            val g = pixels[offset + 1].toInt() and 0xFF
            val r = pixels[offset + 2].toInt() and 0xFF
            val a = pixels[offset + 3].toInt() and 0xFF
            (a shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
}
