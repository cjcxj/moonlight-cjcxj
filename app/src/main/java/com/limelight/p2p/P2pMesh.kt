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
    private var netstackAttached = false
    private var nextProxyRetryAt = 0L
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
        scope.launch {
            lifecycle.withLock {
                // Application.onCreate and the session service both call us;
                // a second restart would leave+rejoin the room immediately.
                if (session != null) return@withLock
                restartLocked(server, room, ctx.applicationContext)
            }
        }
    }

    fun stop() {
        scope.launch { lifecycle.withLock { stopLocked() } }
    }

    fun isConfigured(ctx: Context): Boolean =
        enabled(ctx) && server(ctx).isNotEmpty() && room(ctx).isNotEmpty()

    /**
     * On-demand bring-up, the shape the upstream strict-direct runtime uses:
     * called when the user opens a host and no direct route works. Joins the
     * room, waits for the peer, prefers the member whose announced name matches
     * the Moonlight host name, and starts the loopback proxy. Returns false on
     * timeout so the caller can fall back to the normal route selection.
     */
    suspend fun ensureForHost(hostId: String, hostName: String): Boolean = lifecycle.withLock {
        val ctx = appContext ?: return false
        if (!isConfigured(ctx)) return false
        if (proxyReady) {
            val s = session
            if (s != null) {
                val vip = runCatching { s.localIP() }.getOrNull().orEmpty()
                val pick = if (vip.isEmpty()) "" else selectTarget(s, vip, hostName, hostId)
                if (pick.isNotEmpty() && pick == _state.value.targetIp) {
                    return true
                }
                // Already serving another host: point the proxy at this one.
                runCatching { s.stopStreamProxy() }
            }
            proxyReady = false
        }
        if (session == null) {
            restartLocked(server(ctx), room(ctx), ctx)
        }
        var waited = 0
        while (waited < 20_000) {
            val s = session
            if (s == null) return false
            val vip = runCatching { s.localIP() }.getOrNull().orEmpty()
            if (vip.isNotEmpty()) {
                val pick = selectTarget(s, vip, hostName, hostId)
                if (pick.isNotEmpty()) {
                    try {
                        if (!netstackAttached) {
                            s.attachNetstack(1280L)
                            netstackAttached = true
                        }
                        s.startStreamProxy(pick)
                        proxyReady = true
                        _state.value = UiState(
                            Status.ONLINE, localIp = vip, targetIp = pick,
                            message = "串流通道就绪：127.0.0.1 → $pick",
                        )
                        Log.i(TAG, "on-demand proxy 127.0.0.1 -> $pick (host $hostName)")
                        return true
                    } catch (e: Exception) {
                        Log.w(TAG, "on-demand proxy failed", e)
                    }
                }
            }
            kotlinx.coroutines.delay(500)
            waited += 500
        }
        false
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
            stopLocked()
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

    /**
     * Picks the streaming peer. A configured target virtual IP wins and is the
     * only acceptable peer (the caller keeps waiting for it); otherwise the
     * member whose announced name matches the Moonlight host name, then the
     * first other member.
     */
    private fun selectTarget(s: Session, vip: String, hostName: String = "", hostId: String = ""): String {
        val configured = appContext?.let { ctx -> P2pHostTargets.get(ctx, hostId) }.orEmpty()
        if (configured.isNotEmpty() && configured != vip) {
            var i = 0L
            val count = runCatching { s.memberCount() }.getOrDefault(0L)
            while (i < count) {
                val ip = runCatching { s.memberAt(i) }.getOrNull()?.getVirtualIP().orEmpty()
                if (ip == configured) return configured
                i++
            }
            return ""
        }
        val want = hostName.trim().lowercase()
        val bound = appContext?.let { ctx -> P2pHostTargets.all(ctx) }.orEmpty()
        var firstOther = ""
        var named = ""
        var boundHere = ""
        var i = 0L
        val count = runCatching { s.memberCount() }.getOrDefault(0L)
        while (i < count) {
            val m = runCatching { s.memberAt(i) }.getOrNull()
            val ip = m?.getVirtualIP().orEmpty()
            if (ip.isNotEmpty() && ip != vip) {
                if (firstOther.isEmpty()) firstOther = ip
                if (boundHere.isEmpty() && bound.contains(ip)) boundHere = ip
                val nm = m?.getName().orEmpty().lowercase()
                if (named.isEmpty() && want.isNotEmpty() && nm.isNotEmpty() &&
                    (nm == want || nm.contains(want) || want.contains(nm))
                ) {
                    named = ip
                }
            }
            i++
        }
        // A host bound from the action sheet should win over the room order,
        // otherwise every fresh start points at whoever joined first.
        return boundHere.ifEmpty { named.ifEmpty { firstOther } }
    }

    private suspend fun ensureProxy(s: Session) {
        if (proxyReady) return
        if (System.currentTimeMillis() < nextProxyRetryAt) return
        val vip = runCatching { s.localIP() }.getOrNull().orEmpty()
        if (vip.isEmpty()) return
        val target = selectTarget(s, vip)
        if (target.isEmpty()) {
            _state.value = UiState(Status.CONNECTING, localIp = vip, message = "已入房，等待对端节点…")
            return
        }
        try {
            if (!netstackAttached) {
                s.attachNetstack(1280L)
                netstackAttached = true
            }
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
            if (e.message?.contains("already attached", ignoreCase = true) == true) {
                // A previous attach half-succeeded; keep the flag and retry the proxy later.
                netstackAttached = true
            }
            nextProxyRetryAt = System.currentTimeMillis() + 30_000
            _state.value = UiState(
                Status.ERROR,
                localIp = vip,
                targetIp = target,
                message = "串流通道启动失败：${e.message}",
            )
        }
        if (proxyReady) {
            ticker?.cancel()
            ticker = null
        }
    }

    private fun stopLocked() {
        ticker?.cancel()
        ticker = null
        proxyReady = false
        netstackAttached = false
        nextProxyRetryAt = 0L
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
