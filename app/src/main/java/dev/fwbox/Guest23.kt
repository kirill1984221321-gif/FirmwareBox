package dev.fwbox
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
                if (!File(root, ".ready2").exists()) prepare(root)
                val engine = File(lib, "libqemu_senses32.so")
                if (!engine.exists()) return@runCatching Vm.add("This needs a 32-bit ARM phone")
                exec(engine, root, 30, "/system/bin/sh", "-c", "echo GUEST-SH-OK; ls /system/bin")
                val sock = File(files, "binder.sock").path
                val daemon = ProcessBuilder(File(lib, "libbinderd32.so").path, sock)
                    .redirectErrorStream(true).redirectOutput(File(root, "binderd.log")).start()
                var sm: Process? = null
                try {
                    Thread.sleep(300)
                    sm = guest(engine, root, sock, File(root, "sm.log"), "/system/bin/servicemanager")
                    Thread.sleep(3000)
                    exec(engine, root, 20, "/system/bin/service", "list", sock = sock)
                    Vm.add("servicemanager alive: ${sm.isAlive}\n" + File(root, "sm.log").readText().takeLast(800))
                } finally { sm?.destroy(); daemon.destroy() }
                Vm.add(File(root, "binderd.log").readText().takeLast(500))
            }.onFailure { Vm.add("Android 2.3: $it") }
            running = false
        }
    }

    private fun guest(engine: File, root: File, sock: String, out: File, vararg cmd: String): Process =
        ProcessBuilder(listOf(engine.path, "-L", root.path, "-E", "PATH=/system/bin",
            "-E", "LD_LIBRARY_PATH=/system/lib", root.path + cmd[0]) + cmd.drop(1))
            .redirectErrorStream(true).redirectOutput(out).apply { environment()["GUEST_BINDER"] = sock }.start()

    private fun exec(engine: File, root: File, seconds: Long, vararg cmd: String, sock: String = "") {
        Vm.add("> ${cmd[0]}")
        val out = File(root, "out.log")
        val p = guest(engine, root, sock, out, *cmd)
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
                if (e.name.endsWith("system.img")) {
                    val img = File(root, "system.img")
                    sparseCopy(z, img)
                    java.io.RandomAccessFile(img, "r").use { Ext4(it).extract(File(root, "system")) }
                    img.delete()
                    break
                }
            }
        }
        zip.delete(); File(root, ".ready2").createNewFile()
    }

    // the image is mostly zeros: skip those blocks instead of writing them
    private fun sparseCopy(src: java.io.InputStream, dst: File) = java.io.RandomAccessFile(dst, "rw").use { o ->
        val b = ByteArray(65536); var size = 0L
        while (true) { val n = src.read(b); if (n < 0) break
            if ((0 until n).any { b[it] != 0.toByte() }) { o.seek(size); o.write(b, 0, n) }
            size += n }
        o.setLength(size)
    }
}
