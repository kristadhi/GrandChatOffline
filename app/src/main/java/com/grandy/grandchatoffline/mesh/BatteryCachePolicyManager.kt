package com.grandy.grandchatoffline.mesh

import android.content.Context
import com.grandy.grandchatoffline.db.MeshDbHelper
import com.grandy.grandchatoffline.util.Prefs
import java.io.File

class BatteryCachePolicyManager(private val ctx: Context) {
    @Volatile var lastBatteryPercent: Int = 50
    @Volatile var lastIsCharging: Boolean = false

    fun getRelayFilesDir(): File = File(ctx.filesDir, "relay_files").apply { mkdirs() }
    fun getReceivedFilesDir(): File = File(ctx.filesDir, "received_files").apply { mkdirs() }

    fun getCurrentLimitBytes(): Long = getRelayCacheLimitBytes(lastBatteryPercent, lastIsCharging, Prefs.isAnchorAtSystemLimit(ctx))

    fun getRelayCacheLimitBytes(batteryPercent: Int, isCharging: Boolean, anchorAtSystemLimit: Boolean): Long = when {
        batteryPercent == 100 && isCharging -> 50L * 1024 * 1024
        anchorAtSystemLimit && batteryPercent >= 80 && isCharging -> 50L * 1024 * 1024
        batteryPercent >= 50 -> 10L * 1024 * 1024
        batteryPercent >= 20 -> 5L * 1024 * 1024
        else -> 0L
    }

    fun getPolicyLabel(): String = when (val mb = getCurrentLimitBytes() / (1024 * 1024)) {
        0L -> "Jeda (0 MB, baterai <20%)"
        50L -> "Anchor (50 MB FIFO)"
        else -> "$mb MB FIFO"
    }

    fun enforceFifo(db: MeshDbHelper): Int {
        val limit = getCurrentLimitBytes()
        val now = System.currentTimeMillis()
        var evicted = 0
        var total = db.getRelayTotalBytes()
        for (rec in db.getRelayEvictionList(now)) {
            val expired = rec.expiresAtMs < now
            if (!expired && total <= limit) continue
            db.deleteRelay(rec.msgId)
            rec.filePath?.let { p -> runCatching { File(p).delete() } }
            total = (total - rec.sizeBytes).coerceAtLeast(0L)
            evicted++
        }
        val valid = db.getActiveRelayFilePaths()
        getRelayFilesDir().listFiles()?.forEach { f -> if (f.absolutePath !in valid) runCatching { f.delete() } }
        return evicted
    }

    fun formatBytes(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> "%.2f MB".format(bytes / (1024.0 * 1024.0))
        bytes >= 1024 -> "%.1f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }
}
