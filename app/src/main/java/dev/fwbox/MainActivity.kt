package dev.fwbox
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource as str
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import kotlin.concurrent.thread

data class Skin(val name: String, val hue: Float = 220f, val light: Float = .25f,
                val bezel: Float = 10f, val corner: Float = 28f, val pill: Boolean = true)

// Process-wide, so the guest and its log survive activity recreation (language change)
object Vm {
    var process by mutableStateOf<Process?>(null)
    var log by mutableStateOf("")
    var busy by mutableStateOf(false)
    fun add(s: String) { log = (log + s + "\n").takeLast(12000) }

    fun start(qemu: File, fw: File, shared: File, mem: Int) {
        val rootfs = fw.listFiles().orEmpty().firstOrNull { f -> listOf(".tar.gz", ".tgz", ".ext4").any { f.name.endsWith(it) } && f.name != "disk.ext4" }
        if (rootfs != null && !File(qemu.parentFile, "libuml.so").exists()) return add("UML is 64-bit only. Choose test-linux.")
        if (rootfs != null) return uml(qemu.parentFile!!, fw, rootfs, shared, mem)
        if (!qemu.exists()) return add("No QEMU engine in this build (see README)")
        val files = fw.walk().filter { it.isFile }.toList()
        val kernel = files.firstOrNull { it.name in setOf("kernel", "Image", "kernel-ranchu", "zImage") }
            ?: return add("No kernel found. A disk image alone cannot boot.")
        val cmd = mutableListOf(qemu.path, "-M", "virt", "-cpu", "cortex-a57", "-m", "${if (android.os.Process.is64Bit()) mem else minOf(mem, 512)}",
            "-accel", if (android.os.Process.is64Bit()) "tcg,thread=multi,tb-size=256" else "tcg,tb-size=64",
            "-smp", if (android.os.Process.is64Bit()) "${Runtime.getRuntime().availableProcessors().coerceIn(1, 4)}" else "1",
            "-nographic", "-nic", "none", "-monitor", "none", "-serial", "stdio", "-kernel", kernel.path,
            "-append", "console=ttyAMA0 quiet loglevel=3")
        files.firstOrNull { it.name.startsWith("ramdisk") }?.let { cmd += listOf("-initrd", it.path) }
        files.filter { it.extension == "img" && !it.name.startsWith("ramdisk") && !it.name.startsWith("boot") }
            .forEachIndexed { i, f -> cmd += listOf("-drive", "if=none,format=raw,file=${f.path},id=d$i",
                "-device", "virtio-blk-device,drive=d$i") }
        cmd += listOf("-drive", "if=none,format=raw,readonly=on,file=fat:${shared.path},id=sh",
            "-device", "virtio-blk-device,drive=sh")
        launch(ProcessBuilder(cmd))
    }

    private var noSeccomp = false
    private var retry: (() -> Unit)? = null

    private fun uml(lib: File, fw: File, rootfs: File, shared: File, mem: Int) {
        val files = fw.parentFile!!.parentFile!!
        val tmp = File(files, "tmp").apply { mkdirs() }
        val image = rootfs.name.endsWith(".ext4")
        val disk = if (image) rootfs else File(fw, "disk.ext4")
        busy = true
        thread {
            runCatching {
                if (!disk.exists()) { add("Creating 2 GB disk…"); inflate(File(files, "uml/blank"), disk) }
                fun so(n: String) = File(lib, "lib$n.so").path
                val cmd = mutableListOf(so("umnet"), "--passt", so("passt"), "--dns", "1.1.1.1", "--", so("uml"),
                    "mem=${mem}M", "ubd0=${disk.path}", "initrd=${File(files, "uml/initrd").path}", "rdinit=/init",
                    "stub_exe=${so("stub")}", "panic=-1", "con=null", "con0=fd:0,fd:1", "fwshare=${shared.path}")
                if (!image) cmd += "fwtar=${rootfs.path}"
                if (noSeccomp) cmd += "seccomp=off"
                retry = if (noSeccomp) null else ({ noSeccomp = true; uml(lib, fw, rootfs, shared, mem) })
                launch(ProcessBuilder(cmd).apply { environment()["TMPDIR"] = tmp.path; environment()["HOME"] = tmp.path })
            }.onFailure { disk.takeIf { !image }?.delete(); add("Start failed: ${it.message}") }
            busy = false
        }
    }

    // gunzip into a sparse file: zero blocks are skipped, not written
    private fun inflate(src: File, dst: File) {
        val part = File(dst.path + ".part"); val b = ByteArray(65536)
        java.util.zip.GZIPInputStream(src.inputStream()).use { i -> java.io.RandomAccessFile(part, "rw").use { o ->
            var size = 0L
            while (true) { val n = i.read(b); if (n < 0) break
                if ((0 until n).any { b[it] != 0.toByte() }) { o.seek(size); o.write(b, 0, n) }
                size += n }
            o.setLength(size)
        } }
        check(part.renameTo(dst))
    }

    private fun launch(builder: ProcessBuilder) {
        runCatching { builder.redirectErrorStream(true).start() }
            .onSuccess { p -> process = p; thread {
                runCatching {
                    // read chunks, so a shell prompt without a newline still shows
                    val r = p.inputStream.reader(); val b = CharArray(2048)
                    while (true) { val n = r.read(b); if (n < 0) break
                        log = (log + String(b, 0, n).replace(Regex("\u001B\\[[0-9;?]*[A-Za-z]|\r"), "")).takeLast(12000) }
                }
                val code = p.waitFor(); add("Exited: $code")
                if (process == p) { process = null
                    val again = retry; retry = null
                    if (code == 159 && again != null) { add("Blocked by Android seccomp, retrying with ptrace…"); again() } } } }
            .onFailure { add("Start failed: ${it.message}") }
    }
    fun send(line: String) = process.let { p -> thread {
        runCatching { p?.outputStream?.apply { write("$line\n".toByteArray()); flush() } }
            .onFailure { add("Send failed: ${it.message}") }
    } }
    // runs a tiny ARM32 program under AEmulator's qemu-user, to see whether it works on this phone
    fun test32(lib: File) = thread {
        add("ARM32 engine test…")
        runCatching {
            val senses = File(lib, "libqemu_senses32.so")
            val p = ProcessBuilder((if (senses.exists()) senses else File(lib, "libqemu_aemuplus_arm.so")).path, "-0", "busybox", File(lib, "libbusybox32.so").path,
                "sh", "-c", "echo ARM32-OK").redirectErrorStream(true).start()
            if (!p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) { p.destroy(); add("Timeout") }
            add(p.inputStream.bufferedReader().readText().takeLast(4000) + "Exit code: ${p.waitFor()}")
        }.onFailure { add("Test failed: ${it.message}") }
    }

    fun stop() {
        val p = process ?: return
        send("sync; poweroff -f")
        thread { if (!p.waitFor(4, java.util.concurrent.TimeUnit.SECONDS)) p.destroy() }
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b); enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            val colors = if (android.os.Build.VERSION.SDK_INT >= 31) {
                if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            } else if (dark) darkColorScheme() else lightColorScheme()
            MaterialTheme(colors) { App() }
        }
    }

    private fun name(u: Uri) = contentResolver.query(u, null, null, null, null)?.use {
        it.moveToFirst(); it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
    }?.let { File(it).name } ?: "file"

    private fun copy(u: Uri, dir: File): File {
        dir.mkdirs()
        return File(dir, name(u)).also { f -> contentResolver.openInputStream(u)!!.use { i -> f.outputStream().use { i.copyTo(it) } } }
    }

    @Composable fun App() {
        val ctx = LocalContext.current
        val prefs = remember { ctx.getSharedPreferences("s", 0) }
        val root = remember { File(filesDir, "fw").apply { mkdirs() } }
        val shared = remember { getExternalFilesDir("shared")!! }
        remember {
            val uml = File(applicationInfo.nativeLibraryDir, "libuml.so").exists()
            (listOf("test" to File(root, "test-linux")) + if (uml) listOf("alpine" to File(root, "alpine-uml"), "uml" to File(filesDir, "uml")) else emptyList())
                .forEach { (asset, dir) ->
                    val names = assets.list(asset).orEmpty()
                    if (names.isNotEmpty()) dir.mkdirs()
                    names.forEach { n -> assets.open("$asset/$n").use { i -> File(dir, n).outputStream().use { i.copyTo(it) } } }
                }
            if (prefs.getString("fw", null) == null) prefs.edit().putString("fw", if (uml) "alpine-uml" else "test-linux").apply()
        }
        var tab by remember { mutableIntStateOf(0) }
        var fw by remember { mutableStateOf(prefs.getString("fw", null)) }
        var mem by remember { mutableFloatStateOf(prefs.getFloat("mem", 1024f)) }
        var skin by remember { mutableStateOf(load(prefs.getString("skin", null))) }
        var saved by remember { mutableStateOf(prefs.getStringSet("skins", emptySet())!!.map(::load)) }

        var removed by remember { mutableIntStateOf(0) }
        val pick = rememberLauncherForActivityResult(OpenMultipleDocuments()) { uris ->
            if (uris.isEmpty()) return@rememberLauncherForActivityResult
            Vm.busy = true
            thread {
                val dir = File(root, "${name(uris[0]).take(40)}-${System.currentTimeMillis() % 100000}")
                runCatching { uris.forEach { prepare(copy(it, dir), dir, Vm::add) } }
                    .onSuccess { fw = dir.name; prefs.edit().putString("fw", fw).apply(); Vm.add("Imported") }
                    .onFailure { dir.deleteRecursively(); Vm.add("Import failed: ${it.message}") }
                Vm.busy = false
            }
        }
        val share = rememberLauncherForActivityResult(OpenMultipleDocuments()) { uris ->
            thread { uris.forEach { runCatching { copy(it, shared) }.onFailure { e -> Vm.add("${e.message}") } } }
        }

        Scaffold(bottomBar = { NavigationBar {
            listOf(R.string.device to "▶", R.string.logs to "≡", R.string.themes to "◐", R.string.settings to "⚙")
                .forEachIndexed { i, (label, icon) -> NavigationBarItem(tab == i, { tab = i }, { Text(icon) }, label = { Text(str(label)) }) }
        } }) { pad ->
            Column(Modifier.padding(pad).padding(16.dp).fillMaxSize().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                key(removed) { when (tab) {
                    0 -> {
                        Guest23.screen?.takeIf { Guest23.booted }?.let {
                            Image(it.asImageBitmap(), null, Modifier.width(288.dp).height(480.dp).background(Color.Black)
                                .pointerInput(Unit) { awaitPointerEventScope { while (true) {
                                    val c = awaitPointerEvent().changes.first()
                                    Guest23.touch((c.position.x * 480 / size.width).toInt(), (c.position.y * 800 / size.height).toInt(), c.pressed)
                                    c.consume() } } }) }
                        Button({ if (Guest23.booted) Guest23.stop()
                            else Guest23.boot(filesDir, File(applicationInfo.nativeLibraryDir)) }) {
                            Text(if (Guest23.booted) "Stop Android 2.3" else "Boot Android 2.3") }
                        OutlinedButton({ Guest23.report(filesDir); tab = 1 }) { Text("logcat") }
                        Device(skin, if (fw == null) str(R.string.nofw) else Vm.log.takeLast(900))
                        if (Vm.busy) { LinearProgressIndicator(); Text(str(R.string.working)) }
                        val on = Vm.process != null
                        Button({ if (on) Vm.stop() else Vm.start(File(applicationInfo.nativeLibraryDir, "libqemu.so"),
                            File(root, fw!!), shared, mem.toInt()) }, enabled = fw != null && !Vm.busy) {
                            Text(str(if (on) R.string.stop else R.string.start)) }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val audio = getSystemService(AudioManager::class.java)
                            listOf(R.string.voldown to -1, R.string.volup to 1).forEach { (l, d) ->
                                OutlinedButton({ audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, d, AudioManager.FLAG_SHOW_UI) }) { Text(str(l)) } }
                        }
                        FilledTonalButton({ pick.launch(arrayOf("*/*")) }, enabled = !on && !Vm.busy) { Text(str(R.string.import_fw)) }
                        OutlinedButton({ tab = 1; Vm.test32(File(applicationInfo.nativeLibraryDir)) }) { Text("Test ARM32 engine") }
                        if (!on && !Vm.busy) root.listFiles()?.sortedBy { it.name }?.forEach { d ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(fw == d.name, { fw = d.name; prefs.edit().putString("fw", fw).apply() })
                                Text(d.name, Modifier.weight(1f))
                                TextButton({ d.deleteRecursively(); fw = if (fw == d.name) null else fw
                                    prefs.edit().putString("fw", fw).apply(); removed++ }) { Text(str(R.string.delete)) }
                            }
                        }
                    }
                    1 -> {
                        Button({ Guest23.run(filesDir, File(applicationInfo.nativeLibraryDir)) }) { Text("Android 2.3 (Google)") }
                        Button({ getSystemService(android.content.ClipboardManager::class.java)
                            .setPrimaryClip(android.content.ClipData.newPlainText("log", Vm.log)) }) { Text("Copy log") }
                        var cmd by remember { mutableStateOf("") }
                        OutlinedTextField(cmd, { cmd = it }, Modifier.fillMaxWidth(), singleLine = true,
                            enabled = Vm.process != null, label = { Text(str(R.string.command)) },
                            trailingIcon = { TextButton({ Vm.send(cmd); cmd = "" }, enabled = Vm.process != null) { Text("⏎") } })
                        Text(Vm.log, Modifier.fillMaxWidth(), fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    }
                    2 -> {
                        Device(skin, "12:00")
                        Slider(skin.hue, { skin = skin.copy(hue = it) }, valueRange = 0f..360f)
                        Slider(skin.light, { skin = skin.copy(light = it) }, valueRange = .05f..(.9f))
                        Slider(skin.bezel, { skin = skin.copy(bezel = it) }, valueRange = 2f..24f)
                        Slider(skin.corner, { skin = skin.copy(corner = it) }, valueRange = 0f..48f)
                        Switch(skin.pill, { skin = skin.copy(pill = it) })
                        OutlinedTextField(skin.name, { skin = skin.copy(name = it.replace("|", "")) }, label = { Text(str(R.string.name)) })
                        Button({
                            saved = saved.filter { it.name != skin.name } + skin
                            prefs.edit().putString("skin", skin.pack()).putStringSet("skins", saved.map { it.pack() }.toSet()).apply()
                        }) { Text(str(R.string.save)) }
                        saved.forEach { s -> TextButton({ skin = s; prefs.edit().putString("skin", s.pack()).apply() }) { Text(s.name) } }
                    }
                    else -> {
                        Text("${str(R.string.memory)}: ${mem.toInt()}")
                        Slider(mem, { mem = it; prefs.edit().putFloat("mem", it).apply() }, valueRange = 256f..3072f, steps = 10)
                        FilledTonalButton({ share.launch(arrayOf("*/*")) }) { Text(str(R.string.share)) }
                        if (android.os.Build.VERSION.SDK_INT >= 33) OutlinedButton({
                            startActivity(Intent(Settings.ACTION_APP_LOCALE_SETTINGS, Uri.parse("package:$packageName"))) }) { Text(str(R.string.language)) }
                    }
                } }
            }
        }
    }
}

fun Skin.pack() = "$name|$hue|$light|$bezel|$corner|$pill"
fun load(s: String?) = s?.split("|")?.let { Skin(it[0], it[1].toFloat(), it[2].toFloat(), it[3].toFloat(), it[4].toFloat(), it[5].toBoolean()) } ?: Skin("Slate")

@Composable fun Device(s: Skin, screen: String) {
    val frame = Color.hsl(s.hue, .35f, s.light)
    Column(Modifier.width(260.dp).height(440.dp)
        .background(frame, RoundedCornerShape(s.corner.dp)).padding(s.bezel.dp)) {
        Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black).padding(8.dp), Alignment.BottomStart) {
            Text(screen, color = Color.White, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
        }
        Box(Modifier.fillMaxWidth().height(28.dp).background(Color.Black), Alignment.Center) {
            if (s.pill) Box(Modifier.size(90.dp, 5.dp).background(Color.White, RoundedCornerShape(3.dp)))
            else Text("◀      ●      ■", color = Color.White)
        }
    }
}
