package com.grandy.grandchatoffline.util

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

object AppShareHelper {
    fun shareOwnApk(ctx: Context) {
        try {
            val src = File(ctx.applicationInfo.sourceDir)
            val dir = File(ctx.cacheDir, "shared").apply { mkdirs() }
            val dst = File(dir, "GrandChatOffline-v1.0.apk")
            src.copyTo(dst, overwrite = true)
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", dst)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/vnd.android.package-archive"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ctx.startActivity(Intent.createChooser(intent, "Bagikan APK GrandChatOffline"))
        } catch (e: Exception) {
            Toast.makeText(ctx, "Gagal membagikan APK: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    fun openReceivedFile(ctx: Context, filePath: String) {
        val file = File(filePath)
        if (!file.exists()) { Toast.makeText(ctx, "File sudah tidak ada di perangkat.", Toast.LENGTH_SHORT).show(); return }
        try {
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
            ctx.startActivity(Intent(Intent.ACTION_VIEW).apply { setDataAndType(uri, mime); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) })
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(ctx, "Tidak ada aplikasi untuk membuka file ini.", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(ctx, "Gagal membuka file: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }
}
