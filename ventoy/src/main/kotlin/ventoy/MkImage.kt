package ventoy

import java.io.File

/** Bilgisayarda sınama: aynı kurulum koduyla disk imajı üretir. */
fun main(args: Array<String>) {
    if (args[0] == "probetest") {
        val gib = 1L shl 21
        val claimed = 62L * gib - 12345
        for (realGiB in listOf(4L, 8L, 16L, 32L)) {
            val r = Probe.usableBlocks(FakeWrapDisk(claimed, realGiB * gib))
            println("sahte ${realGiB}GiB -> kullanilabilir ${r * 512 / 1e9} GB")
            if (r <= 0 || r > realGiB * gib) throw IllegalStateException("PROBE FAIL $realGiB")
        }
        val ok = Probe.usableBlocks(FakeWrapDisk(claimed, claimed))
        println("saglam -> ${ok * 512 / 1e9} GB")
        if (ok != claimed) throw IllegalStateException("PROBE FAIL saglam")
        println("PROBE OK")
        return
    }
    val out = File(args[0])
    val sizeMiB = args[1].toLong()
    val work = File(args[2])
    work.mkdirs()
    val tgz = File(work, "ventoy.tar.gz")
    if (!tgz.exists()) {
        val tag = Net.latestVentoyTag()
        println("Ventoy sürümü: $tag")
        Net.download(Net.ventoyTarUrl(tag), tgz) { d, t ->
            if (t > 0 && d == t) println("İndirildi: $d bayt")
        }
    }
    val files = Tar.extractVentoy(tgz, File(work, "files"))
    val disk = FileDisk(out, sizeMiB * 1024 * 1024)
    var last = -1
    Installer(disk, files) { stage, pct ->
        val key = stage * 1000 + pct / 10
        if (key != last) {
            last = key
            println("aşama $stage %$pct")
        }
    }.install()
    disk.close()
    println("TAMAM")
}
