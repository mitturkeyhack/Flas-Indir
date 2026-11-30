package ventoy

import org.tukaani.xz.XZInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.SecureRandom
import java.util.zip.CRC32

class VentoyFiles(val bootImg: File, val coreImgXz: File, val diskImgXz: File)

/** Ventoy'u MBR düzeniyle kurar: 1. bölüm exFAT (veri), 2. bölüm 32 MiB (VTOYEFI). */
class Installer(
    private val disk: RawDisk,
    private val files: VentoyFiles,
    private val progress: (stage: Int, pct: Int) -> Unit
) {
    companion object {
        const val EFI_SECTORS = 65536L
        const val STAGE_PARTITION = 1
        const val STAGE_WRITE = 2
        const val STAGE_VERIFY = 3
    }

    private val rnd = SecureRandom()

    private fun chs(lba: Long): ByteArray {
        if (lba >= 1024L * 255 * 63) return byteArrayOf(0xFE.toByte(), 0xFF.toByte(), 0xFF.toByte())
        val c = lba / (255 * 63)
        val h = (lba / 63) % 255
        val s = (lba % 63) + 1
        return byteArrayOf(h.toByte(), (s or ((c shr 2) and 0xC0)).toByte(), c.toByte())
    }

    private fun entry(m: ByteArray, idx: Int, active: Boolean, type: Int, start: Long, count: Long) {
        val o = 446 + idx * 16
        m[o] = if (active) 0x80.toByte() else 0
        chs(start).copyInto(m, o + 1)
        m[o + 4] = type.toByte()
        chs(start + count - 1).copyInto(m, o + 5)
        for (i in 0 until 4) {
            m[o + 8 + i] = (start shr (8 * i)).toByte()
            m[o + 12 + i] = (count shr (8 * i)).toByte()
        }
    }

    private fun readXz(f: File): InputStream = XZInputStream(f.inputStream().buffered())

    fun install() {
        if (disk.blockSize != 512) {
            throw IOException("Bu flash diskin sektör boyutu ${disk.blockSize}. Sadece 512 baytlık diskler destekleniyor.")
        }
        val total = disk.blocks
        if (total < EFI_SECTORS + 2048 + 65536) throw IOException("Flash disk çok küçük")
        if (total > 0xFFFFFFFFL) throw IOException("Flash disk 2 TB'tan büyük, desteklenmiyor")

        var p1End = total - EFI_SECTORS - 1
        var p2Start = p1End + 1
        val mod = p2Start % 8
        if (mod > 0) {
            p1End -= mod
            p2Start = p1End + 1
        }
        val p1Start = 2048L
        val p1Sectors = p1End - p1Start + 1

        val boot = files.bootImg.readBytes()
        if (boot.size < 512) throw IOException("boot.img bozuk")

        // 1) bölümleme: eski izleri sil, exFAT üst verisini yaz
        progress(STAGE_PARTITION, 0)
        val zero = ByteArray(256 * 512)
        var z = 0L
        while (z < 2048) {
            disk.write(z, zero)
            z += 256
        }
        progress(STAGE_PARTITION, 10)
        val serial = rnd.nextInt().toLong() and 0xFFFFFFFFL
        ExFat.format(disk, p1Start, p1Sectors, "Ventoy", ExFat.clusterSectorsFor(p1Sectors), serial) {
            progress(STAGE_PARTITION, 10 + it * 9 / 10)
        }
        progress(STAGE_PARTITION, 100)

        // 2) önyükleme dosyaları
        progress(STAGE_WRITE, 0)
        val core = readXz(files.coreImgXz).use { it.readBytes() }
        if (core.size > 2047 * 512) throw IOException("core.img beklenenden büyük")
        val corePadded = core.copyOf(alignUp(core.size.toLong(), 512).toInt())
        disk.write(1, corePadded)
        val coreCrc = CRC32().apply { update(corePadded) }.value
        progress(STAGE_WRITE, 3)

        val efiCrc = CRC32()
        var written = 0L
        readXz(files.diskImgXz).use { inp ->
            val buf = ByteArray(256 * 512)
            while (written < EFI_SECTORS) {
                var n = 0
                while (n < buf.size) {
                    val r = inp.read(buf, n, buf.size - n)
                    if (r < 0) break
                    n += r
                }
                if (n == 0) break
                val len = alignUp(n.toLong(), 512).toInt()
                val chunk = if (len == buf.size && n == buf.size) buf else buf.copyOf(len)
                if (len != n) java.util.Arrays.fill(chunk, n, len, 0)
                disk.write(p2Start + written, chunk)
                efiCrc.update(chunk, 0, len)
                written += len / 512
                progress(STAGE_WRITE, 3 + (written * 97 / EFI_SECTORS).toInt())
            }
        }
        if (written != EFI_SECTORS) throw IOException("ventoy.disk.img beklenen boyutta değil ($written sektör)")
        progress(STAGE_WRITE, 100)

        // 3) bölüm tablosu (en son yazılır, yarım kalan kurulum geçerli görünmesin)
        val mbr = ByteArray(512)
        boot.copyInto(mbr, 0, 0, 440)
        val guid = ByteArray(16).also { rnd.nextBytes(it) }
        guid.copyInto(mbr, 384)
        val sig = ByteArray(4).also { rnd.nextBytes(it) }
        sig.copyInto(mbr, 440)
        entry(mbr, 0, true, 0x07, p1Start, p1Sectors)
        entry(mbr, 1, false, 0xEF, p2Start, EFI_SECTORS)
        mbr[510] = 0x55
        mbr[511] = 0xAA.toByte()
        disk.write(0, mbr)
        disk.flush()

        // 4) kontrol: yazılanı geri oku
        progress(STAGE_VERIFY, 0)
        if (!disk.read(0, 1).contentEquals(mbr)) throw IOException("Kontrol başarısız: bölüm tablosu yazılamadı")
        progress(STAGE_VERIFY, 10)
        val coreBack = CRC32().apply { update(disk.read(1, corePadded.size / 512)) }.value
        if (coreBack != coreCrc) throw IOException("Kontrol başarısız: önyükleme kodu yazılamadı")
        progress(STAGE_VERIFY, 20)
        val back = CRC32()
        var r = 0L
        while (r < EFI_SECTORS) {
            val n = minOf(256L, EFI_SECTORS - r).toInt()
            back.update(disk.read(p2Start + r, n))
            r += n
            progress(STAGE_VERIFY, 20 + (r * 80 / EFI_SECTORS).toInt())
        }
        if (back.value != efiCrc.value) throw IOException("Kontrol başarısız: Ventoy bölümü yazılamadı")
        val bs = disk.read(p1Start, 1)
        if (bs[3] != 'E'.code.toByte() || bs[510] != 0x55.toByte()) throw IOException("Kontrol başarısız: veri bölümü yazılamadı")
        progress(STAGE_VERIFY, 100)
    }
}
