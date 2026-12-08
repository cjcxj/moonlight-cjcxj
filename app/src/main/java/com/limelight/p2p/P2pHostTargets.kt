package com.limelight.p2p

import android.content.Context

/** Per-host binding: which virtual IP in the room is this Moonlight host. */
object P2pHostTargets {
    private const val PREFS = "p2p_host_targets"

    fun get(ctx: Context, uuid: String?): String {
        if (uuid.isNullOrEmpty()) return ""
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(uuid, "").orEmpty()
    }

    /** Every bound virtual IP, regardless of which host it belongs to. */
    fun all(ctx: Context): List<String> =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all.values
            .filterIsInstance<String>()
            .filter { it.isNotEmpty() }

    fun set(ctx: Context, uuid: String?, vip: String) {
        if (uuid.isNullOrEmpty()) return
        val trimmed = vip.trim()
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (trimmed.isEmpty()) {
            prefs.edit().remove(uuid).apply()
        } else {
            prefs.edit().putString(uuid, trimmed).apply()
        }
    }
}
