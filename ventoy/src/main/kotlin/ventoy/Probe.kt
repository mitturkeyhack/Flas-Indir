package ventoy

import java.security.SecureRandom

/**
 * Sahte kapasiteli flash diskleri yakalar.
 * Sahte diskler büyük görünür ama gerçek alanın ötesine yazılan veri ya kaybolur
 * ya da diskin başına "sarar" ve oradaki veriyi bozar.
 * Bu test düşük bir adrese ve sınanan adrese ayrı işaretler yazıp ikisini de geri okur.
 */
object Probe {
    private const val L = 4096L          // referans adres (sektör)
    private const val SECT = 8           // her işaret 4 KB
    private val rnd = SecureRandom()

    private fun mark(tag: Long): ByteArray {
        val b = ByteArray(SECT * 512)
        rnd.nextBytes(b)
        "FLASTEST".toByteArray().copyInto(b, 0)
        for (i in 0 until 8) b[8 + i] = (tag shr (8 * i)).toByte()
        return b
    }

    /** Güvenle kullanılabilecek sektör sayısını döndürür (disk sağlamsa disk.blocks). */
    fun usableBlocks(disk: RawDisk, progress: (Int) -> Unit = {}): Long {
        val total = disk.blocks
        val cands = sortedSetOf<Long>()
        var s = 1L shl 21 // 1 GiB (sektör)
        while (L + s + SECT <= total) { cands.add(s); s = s shl 1 }
        for (i in 1..32) {
            val c = (total * i / 32 - L - SECT) / 8 * 8
            if (c > 0) cands.add(c)
        }
        var lastGood = 0L
        val list = cands.toList()
        for ((idx, c) in list.withIndex()) {
            progress(idx * 100 / list.size)
            val ok = try {
                val a = mark(c * 2)
                val b = mark(c * 2 + 1)
                disk.write(L, a)
                disk.write(L + c, b)
                disk.flush()
                disk.read(L, SECT).contentEquals(a) && disk.read(L + c, SECT).contentEquals(b)
            } catch (e: Exception) {
                false
            }
            if (!ok) return lastGood
            lastGood = L + c + SECT
        }
        progress(100)
        return total
    }
}

/** Diskin yalnızca ilk [limit] sektörünü gösterir. */
class LimitedDisk(private val inner: RawDisk, private val limit: Long) : RawDisk {
    override val blockSize: Int get() = inner.blockSize
    override val blocks: Long get() = limit
    override fun write(lba: Long, data: ByteArray) = inner.write(lba, data)
    override fun read(lba: Long, count: Int) = inner.read(lba, count)
    override fun flush() = inner.flush()
}

/** Test için: büyük görünen ama gerçek kapasitenin ötesini başa saran sahte disk (bellekte, seyrek). */
class FakeWrapDisk(override val blocks: Long, private val real: Long) : RawDisk {
    override val blockSize = 512
    private val map = HashMap<Long, ByteArray>()
    override fun write(lba: Long, data: ByteArray) {
        for (i in 0 until data.size / 512) map[(lba + i) % real] = data.copyOfRange(i * 512, i * 512 + 512)
    }
    override fun read(lba: Long, count: Int): ByteArray {
        val out = ByteArray(count * 512)
        for (i in 0 until count) map[(lba + i) % real]?.copyInto(out, i * 512)
        return out
    }
}
