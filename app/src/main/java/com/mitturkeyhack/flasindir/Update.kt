package com.mitturkeyhack.flasindir

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import ventoy.Net
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object Update {
    private const val BASE = "https://github.com/mitturkeyhack/flas-indir/releases/latest/download/"

    class NeedPermission : Exception("Bilinmeyen kaynaklardan kurulum izni gerekli")

    fun currentCode(ctx: Context): Int {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt()
        else @Suppress("DEPRECATION") pi.versionCode
    }

    /** GitHub'daki son sürümün numarası; ulaşılamazsa null. */
    fun latestCode(): Int? {
        return try {
            val c = URL(BASE + "version.txt").openConnection() as HttpURLConnection
            c.connectTimeout = 15000
            c.readTimeout = 15000
            c.setRequestProperty("User-Agent", "FlasIndir")
            val txt = c.inputStream.bufferedReader().readText().trim()
            c.disconnect()
            txt.toIntOrNull()
        } catch (e: Exception) {
            null
        }
    }

    fun downloadAndInstall(ctx: Context, onProgress: (Int) -> Unit) {
        val f = File(ctx.cacheDir, "update/FlasIndir.apk")
        f.delete()
        Net.download(BASE + "FlasIndir.apk", f) { d, t ->
            if (t > 0) onProgress((d * 100 / t).toInt())
        }
        install(ctx, f)
    }

    private fun install(ctx: Context, f: File) {
        if (Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            throw NeedPermission()
        }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
