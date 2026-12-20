package com.grandy.grandchatoffline.util

import android.content.Context

object Prefs {
    private const val NAME = "grandchat_prefs"
    private const val KEY_ANCHOR_LIMIT = "anchor_at_system_limit"
    private const val KEY_LAST_SOS_MS = "last_sos_sent_ms"

    fun isAnchorAtSystemLimit(ctx: Context): Boolean = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getBoolean(KEY_ANCHOR_LIMIT, false)
    fun setAnchorAtSystemLimit(ctx: Context, enabled: Boolean) = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_ANCHOR_LIMIT, enabled).apply()
    fun getLastSosSentMs(ctx: Context): Long = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getLong(KEY_LAST_SOS_MS, 0L)
    fun setLastSosSentMs(ctx: Context, ms: Long) = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putLong(KEY_LAST_SOS_MS, ms).apply()
}
