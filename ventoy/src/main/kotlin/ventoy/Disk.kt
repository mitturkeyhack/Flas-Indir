package ventoy

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** Ham disk: sadece 512 baytlık sektörlerle okur/yazar. */
interface RawDisk {
    val blockSize: Int
    val blocks: Long
    fun write(lba: Long, data: ByteArray)
    fun read(lba: Long, count: Int): ByteArray
    fun flush() {}
}

/** Test için dosyayı disk gibi kullanır. */
class FileDisk(path: File, sizeBytes: Long) : RawDisk {
    private val f = RandomAccessFile(path, "rw").apply { setLength(sizeBytes) }
    override val blockSize = 512
    override val blocks = sizeBytes / 512

    override fun write(lba: Long, data: ByteArray) {
        if (data.size % 512 != 0) throw IOException("Veri sektör katı değil")
        f.seek(lba * 512)
        f.write(data)
    }

    override fun read(lba: Long, count: Int): ByteArray {
        val b = ByteArray(count * 512)
        f.seek(lba * 512)
        f.readFully(b)
        return b
    }

    override fun flush() {
        f.fd.sync()
    }

    fun close() = f.close()
}

fun ceilDiv(a: Long, b: Long): Long = (a + b - 1) / b
fun alignUp(a: Long, b: Long): Long = ceilDiv(a, b) * b
