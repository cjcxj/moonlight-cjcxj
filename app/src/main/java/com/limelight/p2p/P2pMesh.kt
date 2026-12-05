package com.limelight.p2p

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import p2p.Config
import p2p.Listener
import p2p.P2p
import p2p.Session
import java.util.UUID

/**
 * Embedded P2P mesh for streaming: joins a room, punches to the host and
 * exposes the host's Sunshine ports on 127.0.0.1 through a userspace stack.
 * No VpnService, no system VPN slot -- Moonlight is pointed at loopback.
 */
object P2pMesh {
    private const val TAG = "P2pMesh"
    private const val PREFS = "p2p_mesh"

    enum class Status { OFF, CONNECTING, ONLINE, ERROR }

    data class UiState(
        val status: Status = Status.OFF,
        val localIp: String = "",
        val targetIp: String = "",
        val message: String = "未启用",
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** The loopback listeners are up; Moonlight may connect to 127.0.0.1. */
    @Volatile
    var proxyReady: Boolean = false
        private set

    private var appContext: Context? = null
    private var session: Session? = null
    private var ticker: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lifecycle = Mutex()

    private val listener = Listener { event, _, data ->
        onSdkEvent(event, data?.toString(Charsets.UTF_8).orEmpty())
    }

    fun init(context: Context) {
        if (appContext == null) appContext = context.applicationContext
    }

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun server(ctx: Context): String = prefs(ctx).getString("server", "").orEmpty()

    fun room(ctx: Context): String = prefs(ctx).getString("room", "").orEmpty()

    fun token(ctx: Context): String = prefs(ctx).getString("token", "").orEmpty()

    fun enabled(ctx: Context): Boolean = prefs(ctx).getBoolean("enabled", false)

    fun save(ctx: Context, server: String, room: String, token: String, enabled: Boolean) {
        prefs(ctx).edit()
            .putString("server", server.trim())
            .putString("room", room.trim())
            .putString("token", token.trim())
            .putBoolean("enabled", enabled)
            .apply()
    }

    private fun deviceId(ctx: Context): String {
        val p = prefs(ctx)
        p.getString("device_id", null)?.takeIf { it.isNotEmpty() }?.let { return it }
        val id = UUID.randomUUID().toString()
        p.edit().putString("device_id", id).apply()
        return id
    }

    /** Starts (or restarts) the mesh when it is enabled and configured. */
    fun startIfEnabled(ctx: Context) {
        init(ctx)
        if (!enabled(ctx)) {
            _state.value = UiState()
            return
        }
        val server = server(ctx)
        val room = room(ctx)
        if (server.isEmpty() || room.isEmpty()) {
            _state.value = UiState(Status.ERROR, message = "未配置服务器与房间")
            return
        }
        scope.launch { lifecycle.withLock { restartLocked(server, room, ctx.applicationContext) } }
    }

    fun stop() {
        scope.launch { lifecycle.withLock { stopLocked() } }
    }

    private suspend fun restartLocked(server: String, room: String, ctx: Context) {
        val token = token(ctx)
        stopLocked()
        _state.value = UiState(Status.CONNECTING, message = "正在接入房间 #$room…")
        try {
            val cfg = Config().apply {
                setServerAddr(server)
                setSTUNAddr(server)
                setDeviceID(deviceId(ctx))
                setSTUNSecondaries("")
                setToken(token)
                setAuthUser("")
                setAuthSecret("")
                setTLS(false)
                setTLSServerName("")
                setTLSInsecureSkipVerify(false)
                setPlaintext(false)
                setLegacyMesh(false)
                setDebug(true)
                setPortPrediction(true)
                setEnableLAN(true)
                setEnableUPnP(true)
                setEnableIPv6(true)
                setTimeoutSec(15L)
                setProbeIntervalMs(200L)
                setPunchTimeoutMs(4000L)
                setPredictionSockets(128L)
                setPeerPortOffset(20L)
                setSymmetricSpray(1024L)
                setSprayIPMax(64L)
                setPunchPPS(1500L)
                setEscalateAfterMs(2000L)
                try {
                    setName(Build.MODEL ?: "Android")
                } catch (_: Throwable) {
                }
            }
            val s = Session(cfg, listener)
            session = s
            s.connect(room)
        } catch (e: Exception) {
            _state.value = UiState(Status.ERROR, message = "会话创建失败：${e.message}")
            return
        }
        startTickerLocked()
    }

    private fun startTickerLocked() {
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive) {
                delay(2000)
                val s = session ?: continue
                ensureProxy(s)
            }
        }
    }

    private suspend fun ensureProxy(s: Session) {
        if (proxyReady) return
        val vip = runCatching { s.localIP() }.getOrNull().orEmpty()
        if (vip.isEmpty()) return
        val count = runCatching { s.memberCount() }.getOrDefault(0L)
        var target = ""
        var i = 0L
        while (i < count) {
            val m = runCatching { s.memberAt(i) }.getOrNull()
            val ip = m?.getVirtualIP().orEmpty()
            if (ip.isNotEmpty() && ip != vip) {
                target = ip
                break
            }
            i++
        }
        if (target.isEmpty()) {
            _state.value = UiState(Status.CONNECTING, localIp = vip, message = "已入房，等待对端节点…")
            return
        }
        try {
            s.attachNetstack(1280L)
            s.startStreamProxy(target)
            proxyReady = true
            _state.value = UiState(
                Status.ONLINE,
                localIp = vip,
                targetIp = target,
                message = "串流通道就绪：127.0.0.1 → $target",
            )
            Log.i(TAG, "proxy ready 127.0.0.1 -> $target (local $vip)")
        } catch (e: Exception) {
            _state.value = UiState(
                Status.ERROR,
                localIp = vip,
                targetIp = target,
                message = "串流通道启动失败：${e.message}",
            )
        }
    }

    private fun stopLocked() {
        ticker?.cancel()
        ticker = null
        proxyReady = false
        val s = session
        session = null
        runCatching { s?.stopStreamProxy() }
        runCatching { s?.disconnect() }
        _state.value = UiState()
    }

    private fun onSdkEvent(event: Long, text: String) {
        when (event) {
            P2p.EventStateChanged -> when (text) {
                P2p.StateClosed, P2p.StateFailed -> {
                    proxyReady = false
                    val s = state.value
                    _state.value = s.copy(status = Status.ERROR, message = "会话已断开")
                }
                P2p.StateConnected -> {
                    val s = state.value
                    if (s.status != Status.ONLINE) {
                        _state.value = s.copy(status = Status.CONNECTING, message = "信令已连接，正在打洞…")
                    }
                }
            }
            else -> Unit
        }
    }
}
