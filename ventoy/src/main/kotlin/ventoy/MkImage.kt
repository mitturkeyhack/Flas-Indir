package ventoy

import java.io.File

/** Bilgisayarda sınama: aynı kurulum koduyla disk imajı üretir. */
fun main(args: Array<String>) {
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
