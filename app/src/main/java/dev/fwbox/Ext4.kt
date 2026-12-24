package dev.fwbox
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/** Minimal read-only ext2/ext4 extractor. */
class Ext4(private val img: RandomAccessFile) {
    private fun read(off: Long, n: Int) = ByteBuffer.wrap(ByteArray(n).also { img.seek(off); img.readFully(it) }).order(ByteOrder.LITTLE_ENDIAN)
    private fun ByteBuffer.u16(i: Int) = getShort(i).toInt() and 0xffff
    private fun ByteBuffer.u32(i: Int) = getInt(i).toLong() and 0xffffffffL
    private val sb = read(1024, 1024).also { require(it.u16(56) == 0xEF53) { "Not an ext image" } }
    private val bs = 1024 shl sb.getInt(24)
    private val perGroup = sb.u32(40)
    private val inodeSize = sb.u16(88)
    private val wide = sb.getInt(96) and 0x80 != 0
    private val descSize = if (wide) sb.u16(254) else 32

    private fun inode(n: Long): ByteBuffer {
        val d = read((sb.u32(20) + 1) * bs + (n - 1) / perGroup * descSize, descSize)
        val table = d.u32(8) or (if (descSize >= 64) d.u32(40) shl 32 else 0L)
        return read(table * bs + (n - 1) % perGroup * inodeSize, 128)
    }

    /** Calls [out] with (file block, disk block, count) for every mapped run. */
    private fun blocks(ino: ByteBuffer, out: (Long, Long, Int) -> Unit) {
        if (ino.getInt(32) and 0x80000 != 0) {
            fun node(b: ByteBuffer, at: Int) {
                check(b.u16(at) == 0xF30A) { "Bad extent" }
                for (i in 0 until b.u16(at + 2)) {
                    val e = at + 12 + i * 12
                    if (b.u16(at + 6) == 0) {
                        val len = b.u16(e + 4)
                        if (len <= 32768) out(b.u32(e), b.u32(e + 8) or (b.u16(e + 6).toLong() shl 32), len)
                    } else node(read((b.u32(e + 4) or (b.u16(e + 8).toLong() shl 32)) * bs, bs), 0)
                }
            }
            node(ino, 40)
        } else {
            var logical = 0L
            fun walk(block: Long, depth: Int) {
                var span = 1L; repeat(depth) { span *= bs / 4 }
                if (block == 0L) { logical += span; return }
                if (depth == 0) { out(logical++, block, 1); return }
                val table = read(block * bs, bs)
                for (i in 0 until bs / 4) walk(table.u32(i * 4), depth - 1)
            }
            for (i in 0 until 12) walk(ino.u32(40 + i * 4), 0)
            for (d in 1..3) walk(ino.u32(88 + (d - 1) * 4), d)
        }
    }

    private fun copy(ino: ByteBuffer, to: File) {
        val size = ino.u32(4) or (ino.u32(108) shl 32)
        RandomAccessFile(to, "rw").use { o ->
            blocks(ino) { file, disk, count ->
                for (i in 0 until count) {
                    val at = (file + i) * bs
                    if (at < size) { o.seek(at); o.write(read((disk + i) * bs, bs).array(), 0, minOf(bs.toLong(), size - at).toInt()) }
                }
            }
            o.setLength(size)
        }
    }

    fun extract(to: File, number: Long = 2) {
        val ino = inode(number)
        when (ino.u16(0) and 0xf000) {
            0x4000 -> {
                to.mkdirs()
                blocks(ino) { _, disk, count ->
                    for (i in 0 until count) {
                        val b = read((disk + i) * bs, bs); var p = 0
                        while (p + 8 <= bs) {
                            val child = b.u32(p); val len = b.u16(p + 4); val n = b.get(p + 6).toInt() and 0xff
                            if (len < 8) break
                            val name = String(b.array(), p + 8, n)
                            if (child != 0L && name != "." && name != ".." && '/' !in name) extract(File(to, name), child)
                            p += len
                        }
                    }
                }
            }
            0x8000 -> { copy(ino, to); if (ino.u16(0) and 0x49 != 0) to.setExecutable(true, false) }  // qemu refuses non-executable programs
            0xA000 -> {
                val size = ino.u32(4).toInt()
                val target = if (size < 60) String(ino.array(), 40, size) else {
                    val t = File(to.path + ".link"); copy(ino, t); t.readText().also { t.delete() } }
                Files.createSymbolicLink(to.toPath(), File(target).toPath())
            }
        }
    }
}
