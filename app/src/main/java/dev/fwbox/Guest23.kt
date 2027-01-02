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
    const val FRAME_WIDTH = 480
    const val FRAME_HEIGHT = 800
    private const val FRAME_BYTES = FRAME_WIDTH * FRAME_HEIGHT * 2
    private const val URL_ = "https://dl.google.com/android/repository/sys-img/android/armeabi-v7a-10_r05.zip"
    private const val SHA1 = "8537616a7add47cce24c60f18bc2429e3dc90ae3"
    private var running = false
    private val lifecycleLock = Any()
    private var generation = 0L
    private var input: java.io.OutputStream? = null

    private val frameLock = Any()
    @Volatile var screen: android.graphics.Bitmap? = null
        private set
    var booted by androidx.compose.runtime.mutableStateOf(false)
    private val procs = mutableListOf<Process>()

    /** binderd, servicemanager, surfaceflinger, bootanimation; the screen is the file dev/graphics/fb0. */
    fun boot(files: File, lib: File) {
        val token = synchronized(lifecycleLock) {
            if (booted || running) return
            booted = true
            ++generation
        }
        thread(name = "FirmwareBox-Android23") {
            try {
                killLeftovers()
                val root = File(files, "guest23")
                if (!File(root, ".ready3").exists()) prepare(root)
                if (!isCurrent(token)) return@thread
                val suffix = if (android.os.Process.is64Bit()) "" else "32"
                val engine = File(lib, "libqemu_senses$suffix.so")
                check(engine.isFile && engine.canExecute()) { "ARM$suffix SENSES engine is missing or not executable: $engine" }
                val daemonFile = File(lib, "libbinderd$suffix.so")
                val initFile = File(lib, "libinit$suffix.so")
                check(daemonFile.isFile && initFile.isFile) { "Android 2.3 runtime components are missing" }

                val logs = File(root, "dev/log").apply { mkdirs() }
                listOf("main", "system", "events", "radio").forEach { File(logs, it).writeBytes(ByteArray(0)) }
                val fb = File(root, "dev/graphics/fb0").apply { parentFile!!.mkdirs() }
                java.io.RandomAccessFile(fb, "rw").use { it.setLength(FRAME_BYTES.toLong()) }
                File(root, "system/lib/egl/egl.cfg").writeText("0 0 android\n")
                File(root, "data").mkdirs()
                val tmp = File(root, "tmp").apply { mkdirs() }
                val sock = File(files, "binder.sock").path

                val daemon = ProcessBuilder(daemonFile.path, sock)
                    .redirectErrorStream(true).redirectOutput(File(root, "binderd.log")).start()
                if (!registerProcess(token, daemon)) { daemon.destroyForcibly(); return@thread }
                if (!daemon.isAlive) error("Binder daemon exited during startup")

                Thread.sleep(300)
                if (!isCurrent(token)) return@thread
                val init = ProcessBuilder(initFile.path, root.path, engine.path,
                    "servicemanager", "vold", "netd", "installd", "media", "zygote")
                init.environment().apply {
                    put("GUEST_BINDER", sock)
                    put("TMPDIR", tmp.path)
                    put("INIT_QUIT_ON_EOF", "1")
                    put("GUEST_FB_W", FRAME_WIDTH.toString())
                    put("GUEST_FB_H", FRAME_HEIGHT.toString())
                    put("GUEST_IN_W", FRAME_WIDTH.toString())
                    put("GUEST_IN_H", FRAME_HEIGHT.toString())
                }
                val p = init.redirectErrorStream(true).redirectOutput(File(root, "init.log")).start()
                if (!registerProcess(token, p)) { p.destroyForcibly(); return@thread }
                synchronized(lifecycleLock) { if (generation == token) input = p.outputStream }
                Vm.add("Android 2.3 is booting; the first start takes several minutes")

                val mapped = java.io.RandomAccessFile(fb, "r").use {
                    it.channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, FRAME_BYTES.toLong())
                }
                val frames = Array(2) {
                    android.graphics.Bitmap.createBitmap(FRAME_WIDTH, FRAME_HEIGHT, android.graphics.Bitmap.Config.RGB_565)
                }
                val buffers = Array(2) { ByteArray(FRAME_BYTES) }
                val pixelBuffers = Array(2) { java.nio.ByteBuffer.wrap(buffers[it]) }
                var current = 0
                var shown = -1
                while (isCurrent(token)) {
                    if (!p.isAlive) error("Android init exited; see guest23/init.log")
                    if (!daemon.isAlive) error("Binder daemon exited; see guest23/binderd.log")
                    val bytes = buffers[current]
                    mapped.position(0)
                    mapped.get(bytes)
                    if (shown < 0 || !bytes.contentEquals(buffers[1 - current])) {
                        val pixelBuffer = pixelBuffers[current]
                        pixelBuffer.position(0)
                        pixelBuffer.limit(bytes.size)
                        synchronized(frameLock) {
                            frames[current].copyPixelsFromBuffer(pixelBuffer)
                            screen = frames[current]
                        }
                        shown = current
                    }
                    current = 1 - current
                    Thread.sleep(16)
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (e: Throwable) {
                Vm.add("Android 2.3: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                finishBoot(token)
            }
        }
    }

    private fun isCurrent(token: Long): Boolean =
        synchronized(lifecycleLock) { booted && generation == token }

    private fun registerProcess(token: Long, process: Process): Boolean =
        synchronized(lifecycleLock) {
            if (!booted || generation != token) false
            else { procs.add(process); true }
        }

    private fun finishBoot(token: Long) {
        val old = synchronized(lifecycleLock) {
            if (generation != token) return
            booted = false
            runCatching { input?.close() }
            input = null
            procs.toList().also { procs.clear() }
        }
        old.forEach { runCatching { it.destroy() } }
        synchronized(frameLock) { screen = null }
        thread(name = "FirmwareBox-Android23-cleanup") {
            Thread.sleep(500)
            if (synchronized(lifecycleLock) { generation == token && !booted }) killLeftovers()
        }
    }

    private fun killLeftoversLater() {
        val token = synchronized(lifecycleLock) { generation }
        thread {
            Thread.sleep(500)
            if (synchronized(lifecycleLock) { generation == token && !booted }) killLeftovers()
        }
    }

    /** Android gives each app its own process group, so guests of an earlier run can survive Stop. */
    private fun killLeftovers() {
        File("/proc").list().orEmpty().mapNotNull { it.toIntOrNull() }.forEach { pid ->
            val exe = runCatching { android.system.Os.readlink("/proc/$pid/exe") }.getOrDefault("")
            if (listOf("libqemu_senses", "libinit", "libbinderd").any { it in exe })
                runCatching { android.os.Process.killProcess(pid) }
        }
    }

    fun stop() {
        val tokenAndProcesses = synchronized(lifecycleLock) {
            generation++
            booted = false
            runCatching { input?.close() }
            input = null
            val old = procs.toList()
            procs.clear()
            generation to old
        }
        synchronized(frameLock) { screen = null }
        thread(name = "FirmwareBox-Android23-stop") {
            tokenAndProcesses.second.forEach { p ->
                runCatching { p.destroy() }
                if (runCatching { p.waitFor(300, TimeUnit.MILLISECONDS) }.getOrDefault(false).not())
                    runCatching { p.destroyForcibly() }
            }
            Thread.sleep(300)
            if (synchronized(lifecycleLock) { generation == tokenAndProcesses.first && !booted })
                killLeftovers()
        }
    }

    private val sender = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** Send a complete protocol-A contact frame; an empty frame releases every finger. */
    fun touch(points: List<TouchProtocol.Point>, width: Int, height: Int) {
        val bytes = TouchProtocol.encode(points, width, height)
        sender.execute {
            val stream = synchronized(lifecycleLock) { input }
            runCatching { stream?.apply { write(bytes); flush() } }
        }
    }

    internal fun drawFrame(
        canvas: android.graphics.Canvas,
        destination: android.graphics.Rect,
        paint: android.graphics.Paint
    ) {
        synchronized(frameLock) {
            screen?.let { canvas.drawBitmap(it, null, destination, paint) }
        }
    }

    private fun tail(f: File, max: Int): List<String> = java.io.RandomAccessFile(f, "r").use {
        val from = maxOf(0L, it.length() - max); it.seek(from)
        ByteArray((it.length() - from).toInt()).also(it::readFully).toString(Charsets.UTF_8).lines().filter { l -> l.isNotBlank() }
    }

    private fun ticks(t: File) = runCatching {
        val f = File(t, "stat").readText().substringAfterLast(") ").split(' ')
        f[0] to f[11].toLong() + f[12].toLong()
    }.getOrDefault("?" to 0L)

    /** logcat first, then engine logs, then what each process is doing: the log view keeps the end. */
    fun report(files: File) = thread {
        val root = File(files, "guest23")
        Vm.log = ""
        Vm.add("== logcat (last lines)")
        logcat(files)
        Vm.log = Vm.log.takeLast(2000)
        // why it died: these lines are usually far above the end of the log
        val why = Regex("terminated by signal|Exit zygote|WATCHDOG|FATAL EXCEPTION IN SYSTEM|has died|[Ll]ow ?[Mm]emory|OutOfMemory|Fatal signal|Boot is finished|BOOT_COMPLETED|cannot map|cannot dup|MemoryHeap|IMemory|ashmem|mmap")
        listOf("main", "system").forEach { n ->
            val f = File(root, "dev/log/$n")
            if (f.exists()) Vm.add("== deaths in $n\n" + tail(f, 2_000_000).flatMap { it.split('\u0000') }
                .filter { why.containsMatchIn(it) }.takeLast(14).joinToString("\n") { it.trim().take(160) })
        }
        root.listFiles().orEmpty().filter { it.name.endsWith(".log") && it.name !in setOf("out.log", "zygote.log") }.forEach {
            val lines = tail(it, 20000)
            val exits = lines.filter { l -> " exited " in l || "peak" in l || "warn" in l }.takeLast(8)
            Vm.add("== ${it.name}\n" + (exits + lines.takeLast(6)).joinToString("\n") { l -> l.take(160) })
        }
        val own = File("/proc").listFiles().orEmpty().filter { d -> d.name.toIntOrNull() != null &&
            runCatching { File(d, "cmdline").readText().let { "senses" in it || "libinit32" in it } }.getOrDefault(false) }
        val tasks = own.flatMap { p -> File(p, "task").listFiles().orEmpty().map { p.name to it } }
        val before = tasks.map { ticks(it.second).second }
        Thread.sleep(3000)
        listOf("zygote.log").map { File(root, it) }.filter { it.exists() }.forEach { f ->
            val all = tail(f, 400_000); val at = all.indexOfLast { "сигнал" in it && "гость" in it }
            if (at >= 0) Vm.add("== crash\n" + all.drop(at).take(45).joinToString("\n") { it.take(150) })
        }
        val slow = File(root, "dev/log/main").takeIf { it.exists() }?.let { tail(it, 2_000_000).sumOf { l -> Regex("waitForCondition").findAll(l).count() } }
        Vm.add("== frame buffer wait timeouts: $slow")
        Vm.add("== threads: pid/tid state cpu-ticks-in-3s")
        tasks.forEachIndexed { i, (pid, t) ->
            val (state, now) = ticks(t)
            if (now - before[i] > 0 || state == "R") Vm.add("$pid/${t.name} $state ${now - before[i]}")
        }
        // the newest child of zygote is system_server; trace lines start with the thread id
        val server = own.map { it.name.toInt() }.maxOrNull() ?: return@thread
        val ids = File("/proc/$server/task").list().orEmpty().toSet()
        val zy = File(root, "zygote.log")
        if (!zy.exists()) return@thread
        val lines = tail(zy, 3_000_000).filter { it.substringBefore(' ') in ids }
        Vm.add("== system_server $server: ${lines.size} traced calls, trace file ${zy.length() / 1024} KB")
        Vm.add(lines.groupingBy { it.substringAfter(' ').substringBefore('(') }.eachCount().entries
            .sortedByDescending { it.value }.take(8).joinToString { "${it.key}=${it.value}" })
        Vm.add(lines.takeLast(30).joinToString("\n") { it.take(130) })
        Vm.add("== errors\n" + tail(zy, 3_000_000).filter { Regex("SIG[A-Z]{3}|QEMU|Bad system|qemu:|blocked syscall").containsMatchIn(it) }.takeLast(6).joinToString("\n") { it.take(150) })
    }

    fun logcat(files: File) {
        val record = Regex("([\\x02-\\x07])([ -~]{1,40})\u0000([^\u0000]*)\u0000")
        listOf("main", "system").forEach { n ->
            val f = File(files, "guest23/dev/log/$n")
            if (f.exists()) record.findAll(f.readText(Charsets.ISO_8859_1)).toList().filterNot { "Preloaded " in it.groupValues[3] }.takeLast(40).forEach {
                Vm.add("?.VDIWEF"[it.groupValues[1][0].code.coerceAtMost(7)] + "/" + it.groupValues[2] + ": " + it.groupValues[3].trim()) }
        }
    }

    fun run(files: File, lib: File) {
        if (running) return
        running = true
        thread {
            runCatching {
                val root = File(files, "guest23")
                if (!File(root, ".ready3").exists()) prepare(root)
                val suffix = if (android.os.Process.is64Bit()) "" else "32"
                val engine = File(lib, "libqemu_senses$suffix.so")
                if (!engine.isFile || !engine.canExecute()) return@runCatching Vm.add("ARM$suffix SENSES engine is missing or not executable")
                exec(engine, root, 30, "/system/bin/sh", "-c", "echo GUEST-SH-OK; ls /system/bin")
                val sock = File(files, "binder.sock").path
                val daemon = ProcessBuilder(File(lib, "libbinderd$suffix.so").path, sock)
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
        if (File(root, ".ready3").exists()) return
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
            val rd = z.entries().asSequence().first { it.name.endsWith("ramdisk.img") }
            ramdisk(java.util.zip.GZIPInputStream(z.getInputStream(rd)).use { it.readBytes() }, root)
        }
        java.io.RandomAccessFile(img, "r").use { Ext4(it).extract(File(root, "system")) }
        img.delete(); File(root, ".ready3").createNewFile()
    }

    // cpio "newc": 110-byte hex header, name, data, each padded to 4 bytes
    private fun ramdisk(d: ByteArray, root: File) {
        var o = 0
        fun hex(at: Int) = String(d, o + at, 8).toInt(16)
        while (o + 110 < d.size && String(d, o, 6) == "070701") {
            val size = hex(54); val length = hex(94)
            val name = String(d, o + 110, length - 1)
            val start = (o + 110 + length + 3) and 3.inv()
            if (name in setOf("init.rc", "init.goldfish.rc", "default.prop")) File(root, name).writeBytes(d.copyOfRange(start, start + size))
            o = (start + size + 3) and 3.inv()
        }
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
