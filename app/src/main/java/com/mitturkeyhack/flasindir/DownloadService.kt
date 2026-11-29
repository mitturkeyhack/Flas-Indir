package com.mitturkeyhack.flasindir

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var cancelling = false
    private var sink: Sink? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startDownload(intent)
            ACTION_HASH -> startHash(intent)
            ACTION_PAUSE -> {
                cancelling = false
                job?.cancel()
                Dl.abortConnection()
            }
            ACTION_CANCEL -> {
                cancelling = true
                job?.cancel()
                Dl.abortConnection()
            }
        }
        return START_NOT_STICKY
    }

    private fun makeSink(i: Intent, name: String, create: Boolean): Sink? {
        i.getStringExtra("testDir")?.let { return FileSink(File(it, name)) }
        val folder = i.getStringExtra("folder") ?: return null
        val tree = DocumentFile.fromTreeUri(this, Uri.parse(folder)) ?: return null
        var doc = tree.findFile(name)
        if (doc == null && create) doc = tree.createFile("application/octet-stream", name)
        return doc?.let { SafSink(this, it) }
    }

    private fun startDownload(i: Intent) {
        goForeground()
        if (job?.isActive == true) return
        val url = i.getStringExtra("url")
        val name = i.getStringExtra("name") ?: "windows.iso"
        if (url == null) {
            Dl.fail("Link boş")
            finish()
            return
        }
        val s = try {
            makeSink(i, name, true)
        } catch (e: Exception) {
            null
        }
        if (s == null) {
            Dl.fail("Flash diske dosya oluşturulamadı. Flash diski takıp klasörü yeniden seç.")
            finish()
            return
        }
        sink = s
        cancelling = false
        acquireLocks()
        job = scope.launch {
            val watcher = launch { Dl.state.collect { updateNotification(it) } }
            try {
                Dl.run(url, s, name)
            } catch (e: CancellationException) {
                if (cancelling) {
                    try {
                        s.delete()
                    } catch (_: Exception) {
                    }
                    Dl.state.value = DlState()
                } else {
                    Dl.state.update { it.copy(phase = Phase.PAUSED, speedBps = 0, message = "") }
                }
            } finally {
                watcher.cancel()
                finish()
            }
        }
    }

    private fun startHash(i: Intent) {
        goForeground()
        if (job?.isActive == true) return
        val name = i.getStringExtra("name") ?: return finish()
        val s = try {
            makeSink(i, name, false)
        } catch (e: Exception) {
            null
        }
        if (s == null) {
            Dl.fail("Dosya bulunamadı")
            finish()
            return
        }
        acquireLocks()
        job = scope.launch {
            try {
                Dl.hash(s, i.getStringExtra("expected"))
            } catch (e: CancellationException) {
                Dl.state.update { it.copy(phase = Phase.DONE) }
            } catch (e: Exception) {
                Dl.state.update { it.copy(phase = Phase.DONE, message = "Doğrulama yapılamadı") }
            } finally {
                finish()
            }
        }
    }

    private fun finish() {
        releaseLocks()
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(STOP_FOREGROUND_DETACH)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(false)
        }
        updateNotification(Dl.state.value)
        stopSelf()
    }

    private fun goForeground() {
        ensureChannel()
        val n = buildNotification("Flaş İndir", "Hazırlanıyor…", -1, 0, true)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "İndirme", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
    }

    private fun buildNotification(title: String, text: String, max: Int, progress: Int, ongoing: Boolean): Notification {
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(
                if (ongoing) android.R.drawable.stat_sys_download else android.R.drawable.stat_sys_download_done
            )
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
        if (max > 0) b.setProgress(max, progress, false) else if (ongoing) b.setProgress(0, 0, true)
        return b.build()
    }

    private fun updateNotification(st: DlState) {
        val nm = getSystemService(NotificationManager::class.java)
        val n = when (st.phase) {
            Phase.DOWNLOADING, Phase.RETRYING -> {
                val pct = if (st.total > 0) (st.done * 100 / st.total).toInt() else 0
                val text = if (st.phase == Phase.RETRYING) "Bağlantı koptu, devam edecek" else "%$pct · ${fmtSpeed(st.speedBps)}"
                buildNotification(st.fileName, text, if (st.total > 0) 100 else -1, pct, true)
            }
            Phase.HASHING -> buildNotification("Doğrulanıyor", st.fileName, -1, 0, true)
            Phase.DONE -> buildNotification("İndirme tamamlandı", st.fileName, -1, 0, false)
            Phase.PAUSED -> buildNotification("Duraklatıldı", st.fileName, -1, 0, false)
            Phase.ERROR -> buildNotification("İndirme durdu", st.message, -1, 0, false)
            Phase.IDLE -> return
        }
        nm.notify(NOTIF_ID, n)
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        if (wake == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "flasindir:dl").apply {
                acquire(6 * 60 * 60 * 1000L)
            }
        }
        if (wifi == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "flasindir:wifi").apply { acquire() }
        }
    }

    private fun releaseLocks() {
        try {
            wake?.let { if (it.isHeld) it.release() }
            wifi?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wake = null
        wifi = null
    }

    override fun onDestroy() {
        releaseLocks()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "flasindir.START"
        const val ACTION_HASH = "flasindir.HASH"
        const val ACTION_PAUSE = "flasindir.PAUSE"
        const val ACTION_CANCEL = "flasindir.CANCEL"
        private const val CHANNEL = "indirme"
        private const val NOTIF_ID = 1

        fun start(ctx: Context, url: String, name: String, folder: String?, testDir: String?) {
            val i = Intent(ctx, DownloadService::class.java).setAction(ACTION_START)
                .putExtra("url", url).putExtra("name", name)
                .putExtra("folder", folder).putExtra("testDir", testDir)
            ContextCompat.startForegroundService(ctx, i)
        }

        fun startHash(ctx: Context, name: String, folder: String?, expected: String) {
            val i = Intent(ctx, DownloadService::class.java).setAction(ACTION_HASH)
                .putExtra("name", name).putExtra("folder", folder).putExtra("expected", expected)
            ContextCompat.startForegroundService(ctx, i)
        }

        fun send(ctx: Context, action: String) {
            ctx.startService(Intent(ctx, DownloadService::class.java).setAction(action))
        }
    }
}
