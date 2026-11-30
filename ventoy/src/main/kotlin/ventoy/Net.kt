package ventoy

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

object Net {
    private const val UA = "Mozilla/5.0 (Linux; Android 9) FlasIndir/1.0"

    /** GitHub'daki son Ventoy sürümünün etiketini (ör. v1.1.05) bulur. */
    fun latestVentoyTag(): String {
        var lastErr: Exception? = null
        repeat(3) {
            try {
                val c = URL("https://github.com/ventoy/Ventoy/releases/latest").openConnection() as HttpURLConnection
                c.instanceFollowRedirects = false
                c.connectTimeout = 15000
                c.readTimeout = 20000
                c.setRequestProperty("User-Agent", UA)
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc != null && loc.contains("/tag/")) return loc.substringAfterLast("/tag/")
            } catch (e: Exception) {
                lastErr = e
            }
            try {
                val c = URL("https://github.com/ventoy/Ventoy/releases/latest").openConnection() as HttpURLConnection
                c.connectTimeout = 15000
                c.readTimeout = 20000
                c.setRequestProperty("User-Agent", UA)
                c.responseCode
                val u = c.url.toString()
                c.disconnect()
                if (u.contains("/tag/")) return u.substringAfterLast("/tag/")
            } catch (e: Exception) {
                lastErr = e
            }
            try {
                val c = URL("https://api.github.com/repos/ventoy/Ventoy/releases/latest").openConnection() as HttpURLConnection
                c.connectTimeout = 15000
                c.readTimeout = 20000
                c.setRequestProperty("User-Agent", UA)
                val body = c.inputStream.bufferedReader().readText()
                c.disconnect()
                val m = Regex("\"tag_name\"\\s*:\\s*\"([^\"]+)\"").find(body)
                if (m != null) return m.groupValues[1]
            } catch (e: Exception) {
                lastErr = e
            }
            Thread.sleep(1500)
        }
        throw IOException("Ventoy sürümü bulunamadı: ${lastErr?.message}")
    }

    fun ventoyTarUrl(tag: String): String {
        val ver = tag.removePrefix("v")
        return "https://github.com/ventoy/Ventoy/releases/download/$tag/ventoy-$ver-linux.tar.gz"
    }

    /** Kopunca kaldığı yerden devam eden basit indirici. */
    fun download(url: String, dest: File, onProgress: (done: Long, total: Long) -> Unit = { _, _ -> }) {
        dest.parentFile?.mkdirs()
        var attempt = 0
        while (true) {
            try {
                val have = if (dest.exists()) dest.length() else 0L
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 15000
                c.readTimeout = 20000
                c.setRequestProperty("User-Agent", UA)
                if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
                val code = c.responseCode
                if (code == 416 && have > 0) {
                    c.disconnect()
                    onProgress(have, have)
                    return
                }
                if (code != 200 && code != 206) {
                    c.disconnect()
                    throw IOException("HTTP $code")
                }
                val resumed = code == 206 && have > 0
                val len = c.contentLengthLong
                val start = if (resumed) have else 0L
                val total = if (len > 0) start + len else -1L
                var done = start
                FileOutputStream(dest, resumed).use { out ->
                    c.inputStream.use { inp ->
                        val buf = ByteArray(128 * 1024)
                        while (true) {
                            val n = inp.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            onProgress(done, total)
                        }
                    }
                }
                if (total > 0 && done < total) throw IOException("Bağlantı koptu")
                return
            } catch (e: IOException) {
                attempt++
                if (attempt >= 8) throw IOException("İndirilemedi: ${e.message}")
                Thread.sleep(3000)
            }
        }
    }
}

/** Ventoy .tar.gz içinden gereken üç dosyayı çıkarır. */
object Tar {
    fun extractVentoy(tgz: File, outDir: File): VentoyFiles {
        outDir.mkdirs()
        val wanted = mapOf(
            "boot/boot.img" to File(outDir, "boot.img"),
            "boot/core.img.xz" to File(outDir, "core.img.xz"),
            "ventoy/ventoy.disk.img.xz" to File(outDir, "ventoy.disk.img.xz")
        )
        val found = HashSet<String>()
        GZIPInputStream(tgz.inputStream().buffered(), 64 * 1024).use { gz ->
            var longName: String? = null
            val hdr = ByteArray(512)
            while (true) {
                if (!readFully(gz, hdr)) break
                if (hdr.all { it == 0.toByte() }) break
                var name = longName ?: cstr(hdr, 0, 100)
                longName = null
                val prefix = cstr(hdr, 345, 155)
                if (name.length < 100 && prefix.isNotEmpty() && !name.startsWith(prefix)) name = "$prefix/$name"
                val size = cstr(hdr, 124, 12).trim().ifEmpty { "0" }.toLong(8)
                val type = hdr[156].toInt().toChar()
                val padded = alignUp(size, 512)
                if (type == 'L') {
                    val b = ByteArray(padded.toInt())
                    readFully(gz, b)
                    longName = cstr(b, 0, size.toInt())
                    continue
                }
                val key = wanted.keys.firstOrNull { name.endsWith("/$it") || name == it }
                if (key != null && (type == '0' || type == 0.toChar())) {
                    FileOutputStream(wanted.getValue(key)).use { out ->
                        var left = size
                        val buf = ByteArray(64 * 1024)
                        while (left > 0) {
                            val n = gz.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                            if (n < 0) throw IOException("Ventoy paketi eksik")
                            out.write(buf, 0, n)
                            left -= n
                        }
                    }
                    skip(gz, padded - size)
                    found.add(key)
                } else {
                    skip(gz, padded)
                }
            }
        }
        if (found.size != wanted.size) throw IOException("Ventoy paketinde gereken dosyalar yok")
        return VentoyFiles(wanted.getValue("boot/boot.img"), wanted.getValue("boot/core.img.xz"), wanted.getValue("ventoy/ventoy.disk.img.xz"))
    }

    private fun cstr(b: ByteArray, off: Int, len: Int): String {
        var e = off
        while (e < off + len && b[e] != 0.toByte()) e++
        return String(b, off, e - off, Charsets.UTF_8)
    }

    private fun readFully(i: InputStream, b: ByteArray): Boolean {
        var n = 0
        while (n < b.size) {
            val r = i.read(b, n, b.size - n)
            if (r < 0) return n != 0 && throw IOException("Ventoy paketi eksik")
            n += r
        }
        return true
    }

    private fun skip(i: InputStream, count: Long) {
        var left = count
        val buf = ByteArray(64 * 1024)
        while (left > 0) {
            val n = i.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) throw IOException("Ventoy paketi eksik")
            left -= n
        }
    }
}
