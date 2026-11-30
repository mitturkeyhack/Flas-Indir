package com.mitturkeyhack.flasindir

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.jahnen.libaums.core.UsbMassStorageDevice
import me.jahnen.libaums.core.driver.BlockDeviceDriver
import me.jahnen.libaums.core.partition.PartitionTable
import me.jahnen.libaums.core.partition.PartitionTableEntry
import me.jahnen.libaums.core.partition.PartitionTableFactory
import ventoy.Installer
import ventoy.Net
import ventoy.RawDisk
import ventoy.Tar
import java.io.File
import java.io.IOException
import ventoy.LimitedDisk
import ventoy.Probe
import java.util.Locale
import java.lang.reflect.Modifier
import java.nio.ByteBuffer

enum class VPhase { IDLE, SEARCHING, READY, WORKING, DONE, ERROR }

data class VState(
    val phase: VPhase = VPhase.IDLE,
    val deviceName: String = "",
    val sizeBytes: Long = 0,
    val stage: Int = 0,
    val pct: Int = 0,
    val message: String = ""
)

class UsbDisk(private var d: BlockDeviceDriver, private val reopen: () -> BlockDeviceDriver) : RawDisk {
    override val blockSize: Int = d.blockSize
    override val blocks: Long = d.blocks

    override fun write(lba: Long, data: ByteArray) {
        var off = 0
        var cur = lba
        while (off < data.size) {
            val n = minOf(CHUNK, data.size - off)
            val part = data.copyOfRange(off, off + n)
            val at = cur
            retry("yazma", at) { d.write(at, ByteBuffer.wrap(part)) }
            cur += n / 512
            off += n
        }
    }

    override fun read(lba: Long, count: Int): ByteArray {
        val out = ByteArray(count * 512)
        var done = 0
        var cur = lba
        while (done < out.size) {
            val n = minOf(CHUNK, out.size - done)
            val arr = ByteArray(n)
            val at = cur
            retry("okuma", at) { d.read(at, ByteBuffer.wrap(arr)) }
            arr.copyInto(out, done)
            cur += n / 512
            done += n
        }
        return out
    }

    /** Hata olursa bekler, USB bağlantısını kapatıp yeniden açar ve aynı yerden devam eder. */
    private fun retry(what: String, lba: Long, op: () -> Unit) {
        var last: Exception? = null
        for (i in 0 until 6) {
            try { op(); return } catch (e: Exception) {
                last = e
                Thread.sleep(1500L * (i + 1))
                try { d = reopen() } catch (e2: Exception) { last = e2 }
            }
        }
        throw IOException("USB $what hatası (sektör $lba): ${last?.message}")
    }

    companion object {
        // Bazı telefonlar (ör. Huawei) USB'de 16 KB'den büyük aktarımlarda takılıyor
        const val CHUNK = 16384
    }
}

/** USB flash diski telefondan doğrudan Ventoy'a çevirir. */
object Vt {
    val state = MutableStateFlow(VState())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var dev: UsbMassStorageDevice? = null
    private var disk: RawDisk? = null
    private var hooked = false

    @Volatile
    private var captured: BlockDeviceDriver? = null

    private object EmptyTable : PartitionTable {
        override val size: Int = 0
        override val partitionTableEntries: List<PartitionTableEntry> = emptyList()
    }

    /** libaums bölüm tablosu aramadan önce ham diske ulaşmamızı sağlar. */
    private val hook = object : PartitionTableFactory.PartitionTableCreator {
        override fun read(blockDevice: BlockDeviceDriver): PartitionTable? {
            captured = blockDevice
            return EmptyTable
        }
    }

    private fun ensureHook() {
        if (hooked) return
        val f = PartitionTableFactory::class.java.getDeclaredField("partitionTables")
        f.isAccessible = true
        val target = if (Modifier.isStatic(f.modifiers)) null else PartitionTableFactory
        @Suppress("UNCHECKED_CAST")
        (f.get(target) as MutableList<PartitionTableFactory.PartitionTableCreator>).add(0, hook)
        hooked = true
    }

    fun reset() {
        closeDev()
        state.value = VState()
    }

    private fun closeDev() {
        try {
            dev?.close()
        } catch (_: Exception) {
        }
        dev = null
        disk = null
    }

    private fun err(msg: String) {
        state.value = VState(phase = VPhase.ERROR, message = msg)
    }

    fun scan(ctx: Context) {
        val app = ctx.applicationContext
        state.value = VState(phase = VPhase.SEARCHING)
        scope.launch {
            try {
                ensureHook()
                val usb = app.getSystemService(Context.USB_SERVICE) as UsbManager
                val devs = UsbMassStorageDevice.getMassStorageDevices(app)
                if (devs.isEmpty()) {
                    err("Flash disk bulunamadı. OTG ile takıp tekrar dene.")
                    return@launch
                }
                val d = devs[0]
                if (!usb.hasPermission(d.usbDevice)) {
                    requestPermission(app, usb, d.usbDevice)
                    return@launch
                }
                openDevice(app, d)
            } catch (e: Exception) {
                err("Flash disk açılamadı: ${e.message}")
            }
        }
    }

    private fun requestPermission(app: Context, usb: UsbManager, device: UsbDevice) {
        val action = "com.mitturkeyhack.flasindir.USB_PERMISSION"
        val recv = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                try {
                    app.unregisterReceiver(this)
                } catch (_: Exception) {
                }
                if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                    scan(app)
                } else {
                    err("USB izni verilmedi. İzin verip tekrar dene.")
                }
            }
        }
        ContextCompat.registerReceiver(app, recv, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val pi = PendingIntent.getBroadcast(app, 0, Intent(action).setPackage(app.packageName), flags)
        usb.requestPermission(device, pi)
    }

    /** Aynı flash diske yeniden bağlanır (izin tekrar istenmez). */
    private fun reopenRaw(app: Context): BlockDeviceDriver {
        try { dev?.close() } catch (_: Exception) {}
        dev = null
        Thread.sleep(1000)
        val usb = app.getSystemService(Context.USB_SERVICE) as UsbManager
        val d = UsbMassStorageDevice.getMassStorageDevices(app).firstOrNull()
            ?: throw IOException("Flash disk bağlantısı koptu")
        if (!usb.hasPermission(d.usbDevice)) throw IOException("Flash disk yeniden bağlandı, USB izni gerekiyor")
        captured = null
        d.init()
        dev = d
        return captured ?: throw IOException("Disk bilgisi okunamadı")
    }

    private fun openDevice(app: Context, d: UsbMassStorageDevice) {
        closeDev()
        captured = null
        d.init()
        val bd = captured ?: throw IOException("Disk bilgisi okunamadı")
        if (bd.blockSize != 512) {
            d.close()
            err("Bu flash diskin sektör boyutu ${bd.blockSize}. Sadece 512 baytlık diskler destekleniyor.")
            return
        }
        dev = d
        disk = UsbDisk(bd) { reopenRaw(app) }
        state.value = VState(
            phase = VPhase.READY,
            deviceName = d.usbDevice.productName ?: "USB Flash Disk",
            sizeBytes = bd.blocks * bd.blockSize
        )
    }

    private fun progress(stage: Int, pct: Int) {
        state.update { if (it.stage == stage && it.pct == pct) it else it.copy(stage = stage, pct = pct) }
    }

    fun install(ctx: Context) {
        val app = ctx.applicationContext
        val dsk = disk ?: return
        val cur = state.value
        state.value = VState(VPhase.WORKING, cur.deviceName, cur.sizeBytes, 0, 0)
        scope.launch {
            val work = File(app.cacheDir, "ventoy")
            try {
                work.deleteRecursively()
                work.mkdirs()
                val tag = Net.latestVentoyTag()
                // Tekrar denemede yeniden indirmesin diye çalışma klasörü dışında tutulur
                val tgz = File(app.cacheDir, "ventoy-$tag.tar.gz")
                Net.download(Net.ventoyTarUrl(tag), tgz) { d, t ->
                    if (t > 0) progress(0, (d * 100 / t).toInt())
                }
                progress(0, 100)
                val files = Tar.extractVentoy(tgz, File(work, "files"))
                // Sahte kapasite testi
                progress(1, 0)
                val usable = Probe.usableBlocks(dsk) { p -> progress(1, p) }
                val gb = { b: Long -> String.format(Locale.US, "%.1f", b * 512 / 1e9) }
                var note = ""
                var target: RawDisk = dsk
                if (usable < dsk.blocks) {
                    val need = 8_000_000_000L / 512
                    if (usable < need) {
                        closeDev()
                        err("Bu flash disk sahte: ${gb(dsk.blocks)} GB görünüyor ama gerçekte yaklaşık ${gb(usable)} GB alanı var. " +
                            "Windows için en az 8 GB gerçek alan gerekir. Başka bir flash disk kullan.")
                        return@launch
                    }
                    target = LimitedDisk(dsk, usable)
                    note = "Dikkat: Bu flash sahte çıktı. ${gb(dsk.blocks)} GB görünüyor ama gerçekte yaklaşık ${gb(usable)} GB. " +
                        "Ventoy sadece gerçek alana kuruldu, Windows için yeterli."
                }
                Installer(target, files) { st, p -> progress(st + 1, p) }.install()
                closeDev()
                state.update { it.copy(phase = VPhase.DONE, stage = 5, pct = 100, message = note) }
            } catch (e: Exception) {
                closeDev()
                err("Kurulum yarıda kaldı: ${e.message}. Flash diski çıkarıp tekrar takıp baştan dene.")
            } finally {
                work.deleteRecursively()
            }
        }
    }
}
