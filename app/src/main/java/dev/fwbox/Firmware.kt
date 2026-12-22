package dev.fwbox
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

private fun le(b: ByteArray) = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
private fun head(f: File, n: Int = 64) = ByteArray(n).also { b -> f.inputStream().use { it.read(b) } }
private fun isSparse(f: File) = le(head(f)).getInt(0) == 0xED26FF3A.toInt()
private fun isBoot(f: File) = String(head(f), 0, 8) == "ANDROID!"

/** Unpacks archives, splits boot images and expands sparse images inside [dir]. */
fun prepare(file: File, dir: File, log: (String) -> Unit) {
    val h = head(file, 512)
    when {
        h[0] == 'P'.code.toByte() && h[1] == 'K'.code.toByte() -> {
            ZipInputStream(file.inputStream().buffered()).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    val out = File(dir, e.name)
                    require(out.canonicalPath.startsWith(dir.canonicalPath + File.separator)) { "Unsafe path: ${e.name}" }
                    if (e.isDirectory) continue
                    out.parentFile!!.mkdirs()
                    out.outputStream().use { z.copyTo(it) }
                }
            }
            file.delete()
        }
        h[0] == 0x1f.toByte() && h[1] == 0x8b.toByte() && file.name.endsWith(".img.gz") -> {
            GZIPInputStream(file.inputStream()).use { i -> File(dir, file.name.removeSuffix(".gz")).outputStream().use { i.copyTo(it) } }
            file.delete()
        }
        String(h, 257, 5) == "ustar" -> { untar(file, dir); file.delete() }
    }
    dir.walk().filter { it.isFile }.toList().forEach {
        if (isSparse(it)) { log("Expanding sparse ${it.name}"); unsparse(it) }
        if (isBoot(it) && it.name.startsWith("boot")) splitBoot(it, dir)
    }
}

private fun unsparse(f: File) {
    val tmp = File(f.path + ".raw")
    RandomAccessFile(f, "r").use { src -> RandomAccessFile(tmp, "rw").use { dst ->
        fun read(n: Int) = le(ByteArray(n).also { src.readFully(it) })
        val h = read(28)
        val fileHdr = h.getShort(8).toInt(); val chunkHdr = h.getShort(10).toInt()
        val block = h.getInt(12).toLong()
        src.seek(fileHdr.toLong())
        val buf = ByteArray(1 shl 16)
        repeat(h.getInt(20)) {
            val c = read(12); src.skipBytes(chunkHdr - 12)
            val type = c.getShort(0).toInt() and 0xffff
            var len = c.getInt(4) * block
            when (type) {
                0xCAC1 -> while (len > 0) { val n = minOf(len, buf.size.toLong()).toInt(); src.readFully(buf, 0, n); dst.write(buf, 0, n); len -= n }
                0xCAC2 -> { val v = ByteArray(4).also { src.readFully(it) }
                    for (i in buf.indices) buf[i] = v[i % 4]
                    while (len > 0) { val n = minOf(len, buf.size.toLong()).toInt(); dst.write(buf, 0, n); len -= n } }
                0xCAC3 -> dst.seek(dst.filePointer + len)
                0xCAC4 -> src.skipBytes(4)
                else -> error("Bad sparse chunk")
            }
        }
        dst.setLength(dst.filePointer)
    } }
    check(tmp.renameTo(f))
}

private fun splitBoot(f: File, dir: File) = RandomAccessFile(f, "r").use { r ->
    val h = le(ByteArray(48).also { r.readFully(it) })
    val v3 = h.getInt(40) in 3..4
    val page = if (v3) 4096L else h.getInt(36).toLong()
    val kSize = h.getInt(8); val rSize = h.getInt(if (v3) 12 else 16)
    fun cut(off: Long, n: Int, name: String) {
        if (n <= 0 || off + n > r.length()) return
        r.seek(off); File(dir, name).writeBytes(ByteArray(n).also { r.readFully(it) })
    }
    cut(page, kSize, "kernel")
    cut(page + (kSize + page - 1) / page * page, rSize, "ramdisk.img")
}

// Samsung .tar.md5 is a TAR with a checksum line appended; parsing stops there
private fun untar(f: File, dir: File) = f.inputStream().buffered().use { i ->
    val h = ByteArray(512); val buf = ByteArray(1 shl 16)
    while (i.readNBytesCompat(h, 512) == 512 && String(h, 257, 5) == "ustar") {
        val name = String(h, 0, 100).substringBefore('\u0000')
        var left = String(h, 124, 11).trim().toLong(8)
        var pad = (512 - left % 512) % 512
        val out = File(dir, name)
        require(out.canonicalPath.startsWith(dir.canonicalPath + File.separator)) { "Unsafe path: $name" }
        val regular = h[156] == 0.toByte() || h[156] == '0'.code.toByte()
        if (regular) out.parentFile!!.mkdirs()
        (if (regular) out.outputStream() else null).use { o ->
            while (left > 0) {
                val n = i.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                check(n > 0) { "Truncated TAR" }
                o?.write(buf, 0, n); left -= n
            }
        }
        while (pad > 0) { check(i.read() >= 0); pad-- }
    }
}

// InputStream.readNBytes needs API 33
private fun java.io.InputStream.readNBytesCompat(b: ByteArray, len: Int): Int {
    var n = 0
    while (n < len) { val r = read(b, n, len - n); if (r < 0) break; n += r }
    return n
}
