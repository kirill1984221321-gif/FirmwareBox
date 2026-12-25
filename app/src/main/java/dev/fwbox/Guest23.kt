package dev.fwbox
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Downloads Google's Android 2.3 emulator image and runs its sh and servicemanager. */
object Guest23 {
    private const val URL_ = "https://dl.google.com/android/repository/sys-img/android/armeabi-v7a-10_r05.zip"
    private const val SHA1 = "8537616a7add47cce24c60f18bc2429e3dc90ae3"
    private var running = false

    var screen by androidx.compose.runtime.mutableStateOf<android.graphics.Bitmap?>(null)
    var booted by androidx.compose.runtime.mutableStateOf(false)
    private val procs = mutableListOf<Process>()

    /** binderd, servicemanager, surfaceflinger, bootanimation; the screen is the file dev/graphics/fb0. */
    fun boot(files: File, lib: File) {
        if (booted || running) return
        booted = true
        thread {
            runCatching {
                val root = File(files, "guest23")
                if (!File(root, ".ready2").exists()) prepare(root)
                val engine = File(lib, "libqemu_senses32.so")
                check(engine.exists()) { "This needs a 32-bit ARM phone" }
                val logs = File(root, "dev/log").apply { mkdirs() }
                listOf("main", "system", "events", "radio").forEach { File(logs, it).writeBytes(ByteArray(0)) }
                val fb = File(root, "dev/graphics/fb0").apply { parentFile!!.mkdirs() }
                java.io.RandomAccessFile(fb, "rw").use { it.setLength(0); it.setLength(768000) }
                File(root, "system/lib/egl/egl.cfg").writeText("0 0 android\n")
                File(root, "data").mkdirs(); val tmp = File(root, "tmp").apply { mkdirs() }
                val sock = File(files, "binder.sock").path
                procs += ProcessBuilder(File(lib, "libbinderd32.so").path, sock).redirectErrorStream(true)
                    .redirectOutput(File(root, "binderd.log")).start()
                Thread.sleep(300)
                for ((name, pause) in listOf("servicemanager" to 2000L, "surfaceflinger" to 6000L, "bootanimation" to 0L)) {
                    if (!booted) break
                    val env = listOf("PATH=/system/bin", "LD_LIBRARY_PATH=/system/lib", "ANDROID_ROOT=/system",
                        "ANDROID_DATA=/data", "ANDROID_ASSETS=/system/app", "ANDROID_BOOTLOGO=1")
                    val b = ProcessBuilder(listOf(engine.path, "-L", root.path) + env.flatMap { listOf("-E", it) } + "${root.path}/system/bin/$name")
                    b.environment()["GUEST_BINDER"] = sock; b.environment()["TMPDIR"] = tmp.path
                    procs += b.redirectErrorStream(true).redirectOutput(File(root, "$name.log")).start()
                    Vm.add("Started $name"); Thread.sleep(pause)
                }
                val bmp = android.graphics.Bitmap.createBitmap(480, 800, android.graphics.Bitmap.Config.RGB_565)
                val bytes = ByteArray(768000)
                while (booted) {
                    java.io.RandomAccessFile(fb, "r").use { it.readFully(bytes) }
                    bmp.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(bytes))
                    screen = bmp.copy(android.graphics.Bitmap.Config.RGB_565, false)
                    Thread.sleep(100)
                }
            }.onFailure { Vm.add("Android 2.3: $it") }
            stop()
        }
    }

    fun stop() { booted = false; synchronized(procs) { procs.forEach { it.destroy() }; procs.clear() } }

    fun logcat(files: File) {
        val record = Regex("([\\x02-\\x07])([ -~]{1,40})\u0000([^\u0000]*)\u0000")
        listOf("main", "system").forEach { n ->
            val f = File(files, "guest23/dev/log/$n")
            if (f.exists()) record.findAll(f.readText(Charsets.ISO_8859_1)).toList().takeLast(60).forEach {
                Vm.add("?.VDIWEF"[it.groupValues[1][0].code.coerceAtMost(7)] + "/" + it.groupValues[2] + ": " + it.groupValues[3].trim()) }
        }
    }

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

    // one preparation at a time: both buttons (and Stop followed by Boot) can ask for it
    @Synchronized private fun prepare(root: File) {
        if (File(root, ".ready2").exists()) return
        root.deleteRecursively(); root.mkdirs()
        val zip = File(root.parentFile, "android23.zip")
        if (!zip.exists() || sha1(zip) != SHA1) {
            Vm.add("Downloading Android 2.3 from Google (65 MB)…")
            val part = File(zip.path + ".part")
            java.net.URL(URL_).openStream().use { i -> part.outputStream().use { i.copyTo(it) } }
            check(sha1(part) == SHA1) { "Download is incomplete, press the button again" }
            check(part.renameTo(zip))
        }
        Vm.add("Unpacking…")
        val img = File(root, "system.img")
        java.util.zip.ZipFile(zip).use { z ->
            val entry = z.entries().asSequence().first { it.name.endsWith("system.img") }
            z.getInputStream(entry).use { sparseCopy(it, img) }
        }
        java.io.RandomAccessFile(img, "r").use { Ext4(it).extract(File(root, "system")) }
        img.delete(); File(root, ".ready2").createNewFile()
    }

    private fun sha1(f: File): String {
        val d = MessageDigest.getInstance("SHA-1"); val b = ByteArray(1 shl 16)
        f.inputStream().use { while (true) { val n = it.read(b); if (n < 0) break; d.update(b, 0, n) } }
        return d.digest().joinToString("") { "%02x".format(it) }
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
