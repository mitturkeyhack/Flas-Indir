package com.mitturkeyhack.flasindir

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

enum class Phase { IDLE, DOWNLOADING, RETRYING, PAUSED, DONE, HASHING, ERROR }

data class DlState(
    val phase: Phase = Phase.IDLE,
    val fileName: String = "",
    val done: Long = 0,
    val total: Long = -1,
    val speedBps: Long = 0,
    val message: String = "",
    val hashDone: Long = 0,
    val hash: String = "",
    val verified: Boolean? = null
)

class Fatal(msg: String) : Exception(msg)

interface Sink {
    fun length(): Long
    fun open(append: Boolean): OutputStream
    fun input(): InputStream
    fun delete()
}

class FileSink(private val f: File) : Sink {
    override fun length(): Long = if (f.exists()) f.length() else 0L
    override fun open(append: Boolean): OutputStream {
        f.parentFile?.mkdirs()
        return FileOutputStream(f, append)
    }
    override fun input(): InputStream = FileInputStream(f)
    override fun delete() {
        f.delete()
    }
}

class SafSink(private val ctx: Context, private val doc: DocumentFile) : Sink {
    override fun length(): Long = doc.length()

    override fun open(append: Boolean): OutputStream {
        val cr = ctx.contentResolver
        if (!append) {
            return cr.openOutputStream(doc.uri, "wt") ?: throw IOException("Dosya açılamadı")
        }
        try {
            val o = cr.openOutputStream(doc.uri, "wa")
            if (o != null) return o
        } catch (e: Exception) {
            // bazı sağlayıcılar "wa" desteklemez, aşağıdaki yönteme geç
        }
        val pfd = cr.openFileDescriptor(doc.uri, "rw") ?: throw IOException("Dosya açılamadı")
        val fos = FileOutputStream(pfd.fileDescriptor)
        fos.channel.position(doc.length())
        return object : FilterOutputStream(fos) {
            override fun write(b: ByteArray, off: Int, len: Int) {
                out.write(b, off, len)
            }

            override fun close() {
                try {
                    super.close()
                } finally {
                    pfd.close()
                }
            }
        }
    }

    override fun input(): InputStream =
        ctx.contentResolver.openInputStream(doc.uri) ?: throw IOException("Dosya açılamadı")

    override fun delete() {
        doc.delete()
    }
}

object Dl {
    val state = MutableStateFlow(DlState())

    @Volatile
    private var conn: HttpURLConnection? = null

    private const val UA = "Mozilla/5.0 (Linux; Android 9) FlasIndir/1.0"
    private const val FAT_LIMIT = 4L * 1024 * 1024 * 1024 - 1

    fun fail(msg: String) {
        state.update { it.copy(phase = Phase.ERROR, message = msg, speedBps = 0) }
    }

    fun abortConnection() {
        try {
            conn?.disconnect()
        } catch (_: Exception) {
        }
    }

    private fun writeHint(e: IOException, written: Long): String =
        if (written >= FAT_LIMIT - 8L * 1024 * 1024) {
            "Flash disk FAT32 olabilir, 4 GB'tan büyük dosya sığmaz. Flash diske Ventoy kur (exFAT olur) ve tekrar dene."
        } else {
            "Flash diske yazılamadı (${e.message}). Flash disk çıkmış ya da dolu olabilir. Takıp tekrar başlat, kaldığı yerden devam eder."
        }

    suspend fun run(url: String, sink: Sink, name: String) = withContext<Unit>(Dispatchers.IO) {
        var wait = 3000L
        state.value = DlState(phase = Phase.DOWNLOADING, fileName = name, done = sink.length())
        while (true) {
            ensureActive()
            var have = sink.length()
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                conn = c
                c.connectTimeout = 15000
                c.readTimeout = 20000
                c.setRequestProperty("User-Agent", UA)
                if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
                val code = c.responseCode
                if (code == 416 && have > 0) {
                    c.disconnect()
                    state.update {
                        it.copy(phase = Phase.DONE, done = have, total = have, speedBps = 0, message = "")
                    }
                    return@withContext
                }
                if (code != 200 && code != 206) {
                    c.disconnect()
                    if (code in 400..499 && code != 408 && code != 429) {
                        throw Fatal("Link geçersiz ya da süresi dolmuş (HTTP $code). Yeni link al.")
                    }
                    throw IOException("HTTP $code")
                }
                val resumed = code == 206 && have > 0
                if (!resumed) have = 0
                val len = c.contentLengthLong
                val total = if (len > 0) have + len else -1L
                var written = have
                state.update {
                    it.copy(phase = Phase.DOWNLOADING, done = written, total = total, message = "")
                }
                var lastT = System.nanoTime()
                var lastB = written
                val out = try {
                    sink.open(resumed)
                } catch (e: IOException) {
                    throw Fatal("Flash diskteki dosya açılamadı (${e.message}). Flash diski çıkarıp takıp klasörü yeniden seç.")
                }
                try {
                    c.inputStream.use { inp ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            ensureActive()
                            val n = inp.read(buf)
                            if (n < 0) break
                            try {
                                out.write(buf, 0, n)
                            } catch (e: IOException) {
                                throw Fatal(writeHint(e, written))
                            }
                            written += n
                            wait = 3000L
                            val now = System.nanoTime()
                            if (now - lastT >= 700_000_000L) {
                                val speed = (written - lastB) * 1_000_000_000L / (now - lastT)
                                lastB = written
                                lastT = now
                                val w = written
                                state.update {
                                    it.copy(phase = Phase.DOWNLOADING, done = w, speedBps = speed, message = "")
                                }
                            }
                        }
                    }
                } finally {
                    try {
                        out.close()
                    } catch (_: Exception) {
                    }
                }
                if (total > 0 && written < total) throw IOException("Bağlantı koptu")
                val w = written
                state.update {
                    it.copy(phase = Phase.DONE, done = w, total = if (total > 0) total else w, speedBps = 0, message = "")
                }
                return@withContext
            } catch (e: CancellationException) {
                throw e
            } catch (e: Fatal) {
                fail(e.message ?: "Hata")
                return@withContext
            } catch (e: IOException) {
                val sec = wait / 1000
                state.update {
                    it.copy(
                        phase = Phase.RETRYING,
                        speedBps = 0,
                        message = "Bağlantı koptu, $sec sn sonra kaldığı yerden devam edecek"
                    )
                }
                delay(wait)
                wait = minOf(wait * 2, 15000L)
            }
        }
    }

    suspend fun hash(sink: Sink, expected: String?) = withContext<Unit>(Dispatchers.IO) {
        state.update { it.copy(phase = Phase.HASHING, hashDone = 0, hash = "", verified = null) }
        val md = MessageDigest.getInstance("SHA-256")
        var n = 0L
        var lastT = 0L
        sink.input().use { inp ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                ensureActive()
                val r = inp.read(buf)
                if (r < 0) break
                md.update(buf, 0, r)
                n += r
                val now = System.nanoTime()
                if (now - lastT > 700_000_000L) {
                    lastT = now
                    val d = n
                    state.update { it.copy(hashDone = d) }
                }
            }
        }
        val hex = md.digest().joinToString("") { "%02x".format(it) }
        val exp = expected?.trim()?.lowercase()
        val total = n
        state.update {
            it.copy(
                phase = Phase.DONE,
                hash = hex,
                hashDone = total,
                verified = if (exp.isNullOrEmpty()) null else exp == hex
            )
        }
    }
}
