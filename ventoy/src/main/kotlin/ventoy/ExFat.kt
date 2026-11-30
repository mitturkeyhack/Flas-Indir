package ventoy

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Verilen bölümü exFAT olarak biçimlendirir (sadece üst veri yazılır, veri alanı silinmez). */
object ExFat {

    private fun ByteArray.u16(off: Int, v: Int) {
        this[off] = v.toByte(); this[off + 1] = (v shr 8).toByte()
    }

    private fun ByteArray.u32(off: Int, v: Long) {
        for (i in 0 until 4) this[off + i] = (v shr (8 * i)).toByte()
    }

    private fun ByteArray.u64(off: Int, v: Long) {
        for (i in 0 until 8) this[off + i] = (v shr (8 * i)).toByte()
    }

    private fun rotChecksum(sum: Long, b: Int): Long {
        val s = sum and 0xFFFFFFFFL
        return (((s shl 31) or (s shr 1)) + (b and 0xFF)) and 0xFFFFFFFFL
    }

    fun upcaseTable(): ByteArray {
        val o = ByteArrayOutputStream()
        fun w(v: Int) {
            o.write(v and 0xFF); o.write((v shr 8) and 0xFF)
        }
        w(0xFFFF); w(0x0061)
        for (c in 0x41..0x5A) w(c)
        w(0xFFFF); w(65536 - 0x7B)
        return o.toByteArray()
    }

    fun clusterSectorsFor(totalSectors: Long): Int =
        if (totalSectors > 32L * 2 * 1024 * 1024) 256 else 64

    fun format(
        disk: RawDisk,
        startLba: Long,
        sectors: Long,
        label: String,
        clusterSectors: Int,
        serial: Long,
        progress: (Int) -> Unit = {}
    ) {
        val fatOffset = 2048L
        val estClusters = sectors / clusterSectors
        val fatLen = ceilDiv((estClusters + 2) * 4, 512)
        val heapOffset = alignUp(fatOffset + fatLen, clusterSectors.toLong())
        val clusterCount = (sectors - heapOffset) / clusterSectors
        require(clusterCount in 16..0xFFFFFFF5L) { "Bölüm boyutu exFAT için uygun değil" }

        val clusterBytes = clusterSectors * 512
        val bitmapBytes = ceilDiv(clusterCount, 8)
        val bitmapClusters = ceilDiv(bitmapBytes, clusterBytes.toLong())
        val upcase = upcaseTable()
        val upcaseClusters = ceilDiv(upcase.size.toLong(), clusterBytes.toLong())
        val bitmapFirst = 2L
        val upcaseFirst = bitmapFirst + bitmapClusters
        val rootFirst = upcaseFirst + upcaseClusters
        val used = bitmapClusters + upcaseClusters + 1

        fun clusterLba(c: Long) = startLba + heapOffset + (c - 2) * clusterSectors

        // Önyükleme bölgesi: 12 sektör
        val region = ByteArray(12 * 512)
        region[0] = 0xEB.toByte(); region[1] = 0x76; region[2] = 0x90.toByte()
        "EXFAT   ".toByteArray(Charsets.US_ASCII).copyInto(region, 3)
        region.u64(64, startLba)
        region.u64(72, sectors)
        region.u32(80, fatOffset)
        region.u32(84, fatLen)
        region.u32(88, heapOffset)
        region.u32(92, clusterCount)
        region.u32(96, rootFirst)
        region.u32(100, serial)
        region.u16(104, 0x0100)
        region.u16(106, 0)
        region[108] = 9
        region[109] = Integer.numberOfTrailingZeros(clusterSectors).toByte()
        region[110] = 1
        region[111] = 0x80.toByte()
        region[112] = 0xFF.toByte()
        for (i in 120 until 510) region[i] = 0xF4.toByte()
        region[510] = 0x55; region[511] = 0xAA.toByte()
        for (s in 1..8) {
            val o = s * 512
            region[o + 508] = 0x00; region[o + 509] = 0x00
            region[o + 510] = 0x55; region[o + 511] = 0xAA.toByte()
        }
        var sum = 0L
        for (i in 0 until 11 * 512) {
            if (i == 106 || i == 107 || i == 112) continue
            sum = rotChecksum(sum, region[i].toInt())
        }
        for (i in 0 until 512 step 4) region.u32(11 * 512 + i, sum)

        disk.write(startLba, region)
        disk.write(startLba + 12, region)
        progress(10)

        // FAT: önce hepsini sıfırla
        val zero = ByteArray(256 * 512)
        var done = 0L
        while (done < fatLen) {
            val n = minOf(256L, fatLen - done).toInt()
            disk.write(startLba + fatOffset + done, if (n == 256) zero else ByteArray(n * 512))
            done += n
        }
        val fatHeadSectors = ceilDiv((rootFirst + 1) * 4, 512).toInt()
        val fat = ByteArray(fatHeadSectors * 512)
        fat.u32(0, 0xFFFFFFF8L)
        fat.u32(4, 0xFFFFFFFFL)
        fun chain(first: Long, count: Long) {
            for (i in 0 until count) {
                val c = first + i
                val next = if (i == count - 1) 0xFFFFFFFFL else c + 1
                fat.u32((c * 4).toInt(), next)
            }
        }
        chain(bitmapFirst, bitmapClusters)
        chain(upcaseFirst, upcaseClusters)
        chain(rootFirst, 1)
        disk.write(startLba + fatOffset, fat)
        progress(40)

        // Ayırma haritası
        val bitmap = ByteArray((bitmapClusters * clusterBytes).toInt())
        for (b in 0 until used) {
            bitmap[(b / 8).toInt()] = (bitmap[(b / 8).toInt()].toInt() or (1 shl (b % 8).toInt())).toByte()
        }
        writeChunked(disk, clusterLba(bitmapFirst), bitmap)
        progress(60)

        // Büyük harf tablosu
        val up = ByteArray((upcaseClusters * clusterBytes).toInt())
        upcase.copyInto(up)
        disk.write(clusterLba(upcaseFirst), up)

        // Kök dizin
        val root = ByteArray(clusterBytes)
        val lab = label.take(11)
        root[0] = 0x83.toByte()
        root[1] = lab.length.toByte()
        for ((i, ch) in lab.withIndex()) root.u16(2 + i * 2, ch.code)
        root[32] = 0x81.toByte()
        root[32 + 1] = 0
        root.u32(32 + 20, bitmapFirst)
        root.u64(32 + 24, bitmapBytes)
        var upSum = 0L
        for (b in upcase) upSum = rotChecksum(upSum, b.toInt())
        root[64] = 0x82.toByte()
        root.u32(64 + 4, upSum)
        root.u32(64 + 20, upcaseFirst)
        root.u64(64 + 24, upcase.size.toLong())
        disk.write(clusterLba(rootFirst), root)
        progress(100)
    }

    private fun writeChunked(disk: RawDisk, lba: Long, data: ByteArray) {
        val chunk = 256 * 512
        var off = 0
        while (off < data.size) {
            val n = minOf(chunk, data.size - off)
            disk.write(lba + off / 512, data.copyOfRange(off, off + n))
            off += n
        }
    }
}
