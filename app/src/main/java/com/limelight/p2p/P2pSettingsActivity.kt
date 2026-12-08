package com.limelight.p2p

import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import com.limelight.ui.ThemedActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Minimal settings for the embedded mesh: signalling server, room, on/off. */
class P2pSettingsActivity : ThemedActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        fun pad(v: Int) = (v * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad(24), pad(24), pad(24), pad(24))
        }
        val title = TextView(this).apply {
            text = "P2P 串流通道（无 VPN）"
            textSize = 20f
        }
        val intro = TextView(this).apply {
            text = "填写信令服务器与房间后启用：Moonlight 会自动入房、打洞，并把串流主机的端口映射到 127.0.0.1。"
            textSize = 13f
            setPadding(0, pad(8), 0, pad(8))
        }
        val server = EditText(this).apply {
            this.hint = "服务器地址（IP:端口）"
            inputType = InputType.TYPE_CLASS_TEXT
            setText(P2pMesh.server(this@P2pSettingsActivity))
        }
        val room = EditText(this).apply {
            this.hint = "房间名"
            setText(P2pMesh.room(this@P2pSettingsActivity))
        }
        val token = EditText(this).apply {
            this.hint = "房间口令（服务器开了鉴权时填，可留空）"
            setText(P2pMesh.token(this@P2pSettingsActivity))
        }
        val targetIp = EditText(this).apply {
            this.hint = "PC 虚拟 IP（如 10.9.0.10，可留空自动选择）"
            setText(P2pMesh.targetIp(this@P2pSettingsActivity))
        }
        val enabled = Switch(this).apply {
            text = "启用（打开 Moonlight 时自动接入）"
            isChecked = P2pMesh.enabled(this@P2pSettingsActivity)
        }
        val status = TextView(this).apply {
            text = P2pMesh.state.value.message
            textSize = 13f
            setPadding(0, pad(12), 0, pad(8))
        }
        scope.launch {
            P2pMesh.state.collectLatest { st ->
                status.text = buildString {
                    append(st.message)
                    if (st.localIp.isNotEmpty()) append("\n本机虚拟 IP：${st.localIp}")
                    if (st.targetIp.isNotEmpty()) append(" · 串流目标：${st.targetIp}")
                }
            }
        }
        val apply = Button(this).apply {
            text = "保存并应用"
        }
        apply.setOnClickListener {
            val s = server.text.toString().trim()
            val r = room.text.toString().trim()
            val on = enabled.isChecked
            if (on && (s.isEmpty() || r.isEmpty())) {
                status.text = "启用前请填写服务器与房间"
                return@setOnClickListener
            }
            P2pMesh.save(this, s, r, token.text.toString(), targetIp.text.toString(), on)
            if (on) {
                P2pSessionService.start(this)
                status.text = "已保存，正在接入…"
            } else {
                P2pSessionService.stop(this)
                P2pMesh.stop()
                status.text = "已关闭"
            }
        }

        root.addView(title)
        root.addView(intro)
        root.addView(server)
        root.addView(room)
        root.addView(token)
        root.addView(targetIp)
        root.addView(enabled)
        root.addView(status)
        root.addView(apply)
        setContentView(root)
    }
}
