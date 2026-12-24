package dev.fwbox
import android.system.Os
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

/** Downloads Google's Android 2.3 emulator image and runs its sh and servicemanager. */
object Guest23 {
    private const val URL_ = "https://dl.google.com/android/repository/sys-img/android/armeabi-v7a-10_r05.zip"
    private const val SHA1 = "8537616a7add47cce24c60f18bc2429e3dc90ae3"
    private var running = false

    fun run(files: File, lib: File) {
        if (running) return
        running = true
        thread {
            runCatching {
                val root = File(files, "guest23")
                if (!File(root, ".ready").exists()) prepare(root)
                val engine = File(lib, "libqemu_senses32.so")
                if (!engine.exists()) return@runCatching Vm.add("This needs a 32-bit ARM phone")
                exec(engine, root, 30, "/system/bin/sh", "-c", "echo GUEST-SH-OK; ls /system/bin")
                exec(engine, root, 8, "/system/bin/servicemanager")
            }.onFailure { Vm.add("Android 2.3: $it") }
            running = false
        }
    }

    private fun exec(engine: File, root: File, seconds: Long, vararg cmd: String) {
        Vm.add("> ${cmd[0]}")
        val out = File(root, "out.log")
        val p = ProcessBuilder(listOf(engine.path, "-L", root.path, "-E", "PATH=/system/bin",
            "-E", "LD_LIBRARY_PATH=/system/lib", root.path + cmd[0]) + cmd.drop(1))
            .redirectErrorStream(true).redirectOutput(out).start()
        val done = p.waitFor(seconds, TimeUnit.SECONDS)
        if (!done) p.destroy()
        Vm.add(out.readText().takeLast(2500))
        Vm.add(if (done) "Exit code: ${p.waitFor()}" else "Still running after $seconds s (stopped)")
    }

    private fun prepare(root: File) {
        root.deleteRecursively(); root.mkdirs()
        val zip = File(root, "image.zip")
        Vm.add("Downloading Android 2.3 from Google (65 MB)…")
        val sha = MessageDigest.getInstance("SHA-1")
        java.net.URL(URL_).openStream().use { i -> zip.outputStream().use { o ->
            val b = ByteArray(1 shl 16)
            while (true) { val n = i.read(b); if (n < 0) break; sha.update(b, 0, n); o.write(b, 0, n) }
        } }
        check(sha.digest().joinToString("") { "%02x".format(it) } == SHA1) { "Download is damaged" }
        Vm.add("Unpacking…")
        ZipInputStream(zip.inputStream().buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: error("No system.img in the archive")
                if (e.name.endsWith("system.img")) { unyaffs(z, File(root, "system")); break }
            }
        }
        zip.delete(); File(root, ".ready").createNewFile()
    }

    // YAFFS2 as written by mkyaffs2image: 2048 data bytes + 64 spare bytes per chunk
    private fun unyaffs(src: java.io.InputStream, dir: File) {
        dir.mkdirs()
        val input = java.io.DataInputStream(src)
        val page = ByteArray(2112)
        val le = ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN)
        val paths = HashMap<Int, File>().apply { put(1, dir) }
        val sizes = HashMap<Int, Long>()
        fun text(off: Int, len: Int) = String(page, off, len).substringBefore('\u0000')
        while (runCatching { input.readFully(page) }.isSuccess) {
            val id = le.getInt(2052); val chunk = le.getInt(2056); val bytes = le.getInt(2060)
            if (chunk == 0 && id != 1) { // 1 is the root itself, its name is unset
                val name = text(10, 255)
                if (name.isEmpty()) continue
                require(name != ".." && '/' !in name) { "Unsafe name" }
                val f = File(paths[le.getInt(4)] ?: continue, name)
                paths[id] = f
                when (le.getInt(0)) {
                    1 -> { f.outputStream().close(); sizes[id] = le.getInt(292).toLong() }
                    2 -> Os.symlink(text(300, 159), f.path)
                    3 -> f.mkdirs()
                }
            } else if (chunk != 0 && id in sizes) {
                java.io.RandomAccessFile(paths.getValue(id), "rw").use {
                    it.seek((chunk - 1) * 2048L); it.write(page, 0, bytes.coerceIn(0, 2048))
                }
            }
        }
    }
}
