package org.smartshare.android

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import rikka.shizuku.Shizuku
import uniffi.smartshare_core.FfiAppStream
import uniffi.smartshare_core.SmartShareHandle
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Shell-privileged service running inside Shizuku (ADB UID) to launch scrcpy-server
 * and bridge `localabstract:scrcpy*` sockets bidirectionally with smart flushing.
 */
class ShizukuShellService : IShellService.Stub() {
    @Volatile
    private var proc: Process? = null

    override fun destroy() {
        stopScrcpyServer()
    }

    override fun launchScrcpyServer(serverJarFd: ParcelFileDescriptor, argsLine: String): Int {
        stopScrcpyServer()
        return try {
            val tmpJar = File("/data/local/tmp/smartshare-scrcpy.jar")
            val expectedLen = serverJarFd.statSize
            if (tmpJar.exists() && expectedLen > 0 && tmpJar.length() == expectedLen) {
                serverJarFd.close()
            } else {
                ParcelFileDescriptor.AutoCloseInputStream(serverJarFd).use { input ->
                    tmpJar.outputStream().use { out -> input.copyTo(out) }
                }
                tmpJar.setReadable(true, false)
            }

            val cmd = mutableListOf(
                "app_process",
                "/",
                "com.genymobile.scrcpy.Server",
            )
            cmd.addAll(argsLine.split(" ").filter { it.isNotBlank() })
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            pb.environment()["CLASSPATH"] = tmpJar.absolutePath
            val p = pb.start()
            proc = p
            Thread({
                try {
                    p.inputStream.bufferedReader().forEachLine { line ->
                        Log.i("ShizukuShellService", "[scrcpy] $line")
                    }
                } catch (_: Throwable) {}
            }, "shizuku-scrcpy-log").start()
            0
        } catch (e: Throwable) {
            Log.e("ShizukuShellService", "Failed to start scrcpy-server", e)
            -1
        }
    }

    override fun bridgeScrcpyVideo(destFd: ParcelFileDescriptor, packageName: String): Boolean {
        val localSocket = connectLocalAbstract("scrcpy") ?: run {
            destFd.close()
            return false
        }
        Thread({
            try {
                localSocket.use { ls ->
                    ParcelFileDescriptor.AutoCloseOutputStream(destFd).use { out ->
                        pumpSmart(ls.inputStream, out)
                    }
                }
            } catch (_: Throwable) {}
        }, "shizuku-scrcpy-pipe").start()

        if (packageName.isNotBlank()) {
            Thread({ launchPackageOnVirtualDisplay(packageName) }, "shizuku-launch-app").start()
        }
        return true
    }

    override fun bridgeLocalSocket(sockFd: ParcelFileDescriptor, socketName: String): Boolean {
        val localSocket = connectLocalAbstract(socketName) ?: run {
            sockFd.close()
            return false
        }
        val outDup = sockFd.dup()

        // Device -> App (video / audio / clipboard responses)
        Thread({
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(outDup).use { appOut ->
                    pumpSmart(localSocket.inputStream, appOut)
                }
            } catch (_: Throwable) {
            } finally {
                try { localSocket.close() } catch (_: Throwable) {}
            }
        }, "shizuku-up-$socketName").start()

        // App -> Device (touch / mouse / keyboard / scroll / control messages)
        Thread({
            try {
                ParcelFileDescriptor.AutoCloseInputStream(sockFd).use { appIn ->
                    pumpSmart(appIn, localSocket.outputStream)
                }
            } catch (_: Throwable) {
            } finally {
                try { localSocket.shutdownOutput() } catch (_: Throwable) {}
            }
        }, "shizuku-dn-$socketName").start()

        return true
    }

    private fun connectLocalAbstract(socketName: String): LocalSocket? {
        val localSocket = LocalSocket()
        for (attempt in 0 until 300) {
            try {
                localSocket.connect(
                    LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT),
                )
                try {
                    localSocket.receiveBufferSize = 256 * 1024
                    localSocket.sendBufferSize = 256 * 1024
                } catch (_: Throwable) {}
                return localSocket
            } catch (_: Throwable) {
                Thread.sleep(10)
            }
        }
        return null
    }

    private fun pumpSmart(input: InputStream, output: OutputStream) {
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            output.write(buf, 0, n)
            if (input.available() == 0) {
                output.flush()
            }
        }
    }

    private fun launchPackageOnVirtualDisplay(packageName: String) {
        try {
            var displayId: Int? = null
            for (attempt in 0 until 20) {
                Thread.sleep(150)
                val out = runShell("cmd", "display", "get-displays")
                displayId = findScrcpyDisplayId(out)
                if (displayId != null) break
            }
            val did = displayId ?: return
            val resolved = runShell("cmd", "package", "resolve-activity", "--brief", packageName)
                .lines()
                .lastOrNull { it.contains("/") }
                ?.trim()
                ?: return
            runShell("am", "start", "--display", did.toString(), "-n", resolved)
            Log.i("ShizukuShellService", "Launched $resolved on virtual display $did")
        } catch (e: Throwable) {
            Log.w("ShizukuShellService", "Failed launching $packageName on VirtualDisplay", e)
        }
    }

    private fun findScrcpyDisplayId(output: String): Int? {
        val regex = Regex("""Display id (\d+):\s*DisplayInfo\{"scrcpy"""")
        return regex.find(output)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun runShell(vararg cmd: String): String {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        p.waitFor()
        return text
    }

    override fun stopScrcpyServer() {
        proc?.destroy()
        proc = null
    }

    override fun grantAppOp(packageName: String, op: String): Boolean {
        return try {
            val p = ProcessBuilder("cmd", "appops", "set", packageName, op, "allow")
                .redirectErrorStream(true)
                .start()
            p.inputStream.bufferedReader().readText()
            p.waitFor() == 0
        } catch (_: Throwable) {
            false
        }
    }

    override fun readContentUri(uriString: String, destFd: ParcelFileDescriptor): Boolean {
        return try {
            val p = ProcessBuilder("content", "read", "--uri", uriString)
                .redirectErrorStream(false)
                .start()
            var copied = 0L
            ParcelFileDescriptor.AutoCloseOutputStream(destFd).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = p.inputStream.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    copied += n
                }
                out.flush()
            }
            p.waitFor() == 0 && copied > 0
        } catch (_: Throwable) {
            try { destFd.close() } catch (_: Throwable) {}
            false
        }
    }

    @Volatile
    private var clipboardProxy: Any? = null

    @Volatile
    private var getPrimaryClipMethod: java.lang.reflect.Method? = null

    override fun readPrimaryClip(): Bundle? {
        return try {
            if (clipboardProxy == null || getPrimaryClipMethod == null) {
                val sm = Class.forName("android.os.ServiceManager")
                val binder = sm.getMethod("getService", String::class.java).invoke(null, "clipboard") as? IBinder
                    ?: return null
                val stub = Class.forName("android.content.IClipboard\$Stub")
                val proxy = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder) ?: return null
                val method = proxy.javaClass.methods.firstOrNull { it.name == "getPrimaryClip" } ?: return null
                clipboardProxy = proxy
                getPrimaryClipMethod = method
            }
            val proxy = clipboardProxy ?: return null
            val method = getPrimaryClipMethod ?: return null
            val args = method.parameterTypes.mapIndexed { idx, cls ->
                when {
                    cls == String::class.java && idx == 0 -> "com.android.shell"
                    cls == String::class.java -> null
                    cls == Int::class.javaPrimitiveType || cls == Integer::class.java -> 0
                    else -> null
                }
            }.toTypedArray()
            val clip = method.invoke(proxy, *args) as? ClipData ?: return null
            if (clip.itemCount == 0) return null
            val item = clip.getItemAt(0)
            val bundle = Bundle()
            bundle.putLong("timestamp", clip.description.timestamp)
            if (clip.description.mimeTypeCount > 0) {
                bundle.putString("mime", clip.description.getMimeType(0))
            }
            item.uri?.let { bundle.putString("uri", it.toString()) }
            item.text?.toString()?.let { bundle.putString("text", it) }
            bundle
        } catch (_: Throwable) {
            clipboardProxy = null
            getPrimaryClipMethod = null
            null
        }
    }

    override fun dispatchMediaKey(keyName: String): Boolean {
        return try {
            val allowed = setOf("play", "pause", "play-pause", "next", "previous", "stop", "mute")
            if (keyName !in allowed) return false
            val p = ProcessBuilder("cmd", "media_session", "dispatch", keyName)
                .redirectErrorStream(true)
                .start()
            p.inputStream.bufferedReader().readText()
            p.waitFor() == 0
        } catch (_: Throwable) {
            false
        }
    }

    override fun grantBackgroundCapabilities(packageName: String) {
        try {
            runShell("cmd", "appops", "set", packageName, "SYSTEM_ALERT_WINDOW", "allow")
            runShell("dumpsys", "deviceidle", "whitelist", "+$packageName")
            runShell("pm", "grant", packageName, "android.permission.ANSWER_PHONE_CALLS")
            runShell("pm", "grant", packageName, "android.permission.READ_PHONE_STATE")
        } catch (_: Throwable) {}
    }

    override fun openUrl(url: String): Boolean {
        if (!(url.startsWith("https://") || url.startsWith("http://"))) return false
        return try {
            val out = runShell("am", "start", "-a", "android.intent.action.VIEW", "-d", url)
            !out.contains("Error:", ignoreCase = true)
        } catch (e: Throwable) {
            Log.w("ShizukuShellService", "openUrl failed", e)
            false
        }
    }

    override fun getRecentApps(): Array<String> {
        return try {
            val out = runShell("dumpsys", "activity", "recents")
            val activeDisplayId = findScrcpyDisplayId(runShell("cmd", "display", "get-displays")) ?: 0
            val hiddenPkgs = mutableSetOf<String>()
            val results = mutableListOf<String>()
            val seenPkgs = mutableSetOf<String>()
            val excluded = setOf(
                "com.android.systemui",
                "org.smartshare.android",
                "com.sec.android.app.launcher",
                "com.google.android.apps.nexuslauncher",
            )

            // Best-effort check of tasks currently visible on the virtual display.
            val displayTasks = mutableMapOf<Int, Int>()
            if (activeDisplayId > 0) {
                val actOut = runShell("dumpsys", "activity", "activities")
                var curDid = 0
                val dispRegex = Regex("""Display #(\d+)""")
                val taskRegex = Regex("""\* Task\{[0-9a-f]+ #(\d+)\b""")
                for (line in actOut.lineSequence()) {
                    dispRegex.find(line)?.let { curDid = it.groupValues[1].toIntOrNull() ?: 0 }
                    if (curDid == activeDisplayId) {
                        taskRegex.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { tid ->
                            displayTasks[tid] = curDid
                        }
                    }
                }
            }

            var curTaskId = 0
            var curIsStandard = false
            var curPkg: String? = null
            val recentHeader = Regex("""\* Recent #\d+: Task\{[0-9a-f]+ #(\d+) type=(\w+)""")
            val compRegex = Regex("""mActivityComponent=([A-Za-z0-9._]+)/""")
            val baseRegex = Regex("""baseActivity=\{([A-Za-z0-9._]+)/""")

            fun flush() {
                val pkg = curPkg
                if (curIsStandard && curTaskId > 0 && !pkg.isNullOrBlank() &&
                    pkg !in excluded && pkg !in hiddenPkgs && seenPkgs.add(pkg)
                ) {
                    val did = displayTasks[curTaskId] ?: 0
                    results.add("$pkg|$curTaskId|$did")
                }
                curTaskId = 0
                curIsStandard = false
                curPkg = null
            }

            for (line in out.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.startsWith("mHiddenTasks=")) {
                    Regex(""":([A-Za-z0-9._]+)(?:\s|\]|,)""").findAll(trimmed).forEach {
                        hiddenPkgs.add(it.groupValues[1])
                    }
                    continue
                }
                val hm = recentHeader.find(trimmed)
                if (hm != null) {
                    flush()
                    curTaskId = hm.groupValues[1].toIntOrNull() ?: 0
                    curIsStandard = hm.groupValues[2] == "standard"
                    continue
                }
                if (curIsStandard && curPkg == null) {
                    curPkg = compRegex.find(trimmed)?.groupValues?.getOrNull(1)
                        ?: baseRegex.find(trimmed)?.groupValues?.getOrNull(1)
                }
            }
            flush()
            results.take(20).toTypedArray()
        } catch (e: Throwable) {
            Log.w("ShizukuShellService", "getRecentApps failed", e)
            emptyArray()
        }
    }

    override fun launchAppOnDisplay(packageName: String, displayId: Int): Boolean {
        if (!Regex("""^[A-Za-z0-9._]+$""").matches(packageName)) return false
        return try {
            val targetDid = if (displayId > 0) {
                displayId
            } else {
                findScrcpyDisplayId(runShell("cmd", "display", "get-displays")) ?: 0
            }
            val resolved = runShell("cmd", "package", "resolve-activity", "--brief", packageName)
                .lines()
                .lastOrNull { it.contains("/") }
                ?.trim()
                ?: return false
            val out = if (targetDid > 0) {
                runShell("am", "start", "--display", targetDid.toString(), "-n", resolved)
            } else {
                runShell("am", "start", "-n", resolved)
            }
            !out.contains("Error:", ignoreCase = true)
        } catch (e: Throwable) {
            Log.w("ShizukuShellService", "launchAppOnDisplay failed", e)
            false
        }
    }

    override fun performCallAction(action: String, number: String): Boolean {
        return try {
            when (action) {
                "answer" -> {
                    val out = runShell("input", "keyevent", "KEYCODE_CALL")
                    Log.i("ShizukuShellService", "performCallAction(answer) KEYCODE_CALL: $out")
                    true
                }
                "decline", "end" -> {
                    val out = runShell("input", "keyevent", "KEYCODE_ENDCALL")
                    Log.i("ShizukuShellService", "performCallAction($action) KEYCODE_ENDCALL: $out")
                    true
                }
                "mute" -> {
                    // Speaker mute keyevent does not mute call microphone; handled via AudioManager.
                    false
                }
                "dial" -> {
                    val clean = number.filter { it.isDigit() || it in "+*#" }
                    if (clean.isEmpty()) return false
                    val out = runShell("am", "start", "-a", "android.intent.action.CALL", "-d", "tel:$clean")
                    if (out.contains("Error:", ignoreCase = true) || out.contains("Permission", ignoreCase = true)) {
                        val fallback = runShell("am", "start", "-a", "android.intent.action.DIAL", "-d", "tel:$clean")
                        !fallback.contains("Error:", ignoreCase = true)
                    } else {
                        true
                    }
                }
                else -> false
            }
        } catch (e: Throwable) {
            Log.w("ShizukuShellService", "performCallAction failed", e)
            false
        }
    }
}

object ShizukuStreamer {
    private const val TAG = "ShizukuStreamer"
    private const val REQ_CODE = 4920
    private const val SCRCPY_VERSION = "5.2"
    private val tunnelExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var boundService: IShellService? = null
    private var bindLatch: CountDownLatch? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            boundService = IShellService.Stub.asInterface(service)
            bindLatch?.countDown()
            Log.i(TAG, "Shizuku shell user service connected")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            boundService = null
        }
    }

    fun requestPermissionIfNeeded() {
        try {
            if (!Shizuku.pingBinder()) return
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(REQ_CODE)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Shizuku check failed", e)
        }
    }

    private fun ensureBoundSync(context: Context): IShellService? {
        boundService?.let { return it }
        if (!ClipboardBridge.isShizukuAvailable()) return null
        val latch = CountDownLatch(1)
        bindLatch = latch
        val args = Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuShellService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix("shell")
            .debuggable(false)
            .version(9)
        Shizuku.bindUserService(args, connection)
        latch.await(3, TimeUnit.SECONDS)
        return boundService
    }

    private fun ensureServerJar(context: Context): File? {
        val jar = File(context.filesDir, "scrcpy-server.jar")
        if (jar.exists()) return jar
        return try {
            context.assets.open("scrcpy-server.jar").use { input ->
                jar.outputStream().use { out -> input.copyTo(out) }
            }
            jar
        } catch (_: Throwable) {
            null
        }
    }

    fun launchScrcpyRawArgs(context: Context, argsLine: String) {
        val jar = ensureServerJar(context) ?: run {
            Log.w(TAG, "scrcpy-server.jar missing from assets/filesDir")
            return
        }
        val shell = ensureBoundSync(context) ?: run {
            Log.w(TAG, "Shizuku shell service unavailable; grant Shizuku permission first")
            return
        }
        val jarFd = ParcelFileDescriptor.open(jar, ParcelFileDescriptor.MODE_READ_ONLY)
        val code = jarFd.use { fd -> shell.launchScrcpyServer(fd, argsLine.trim()) }
        Log.i(TAG, "Launched scrcpy-server with code=$code args=$argsLine")
    }

    fun ensureOverlayGranted(context: Context): Boolean {
        return try {
            val shell = ensureBoundSync(context) ?: return false
            shell.grantBackgroundCapabilities(context.packageName)
            shell.grantAppOp(context.packageName, "SYSTEM_ALERT_WINDOW")
        } catch (_: Throwable) {
            false
        }
    }

    fun grantBackgroundCapabilities(context: Context) {
        try {
            ensureBoundSync(context)?.grantBackgroundCapabilities(context.packageName)
        } catch (_: Throwable) {}
    }

    fun readPrimaryClipViaShell(context: Context): Bundle? {
        return try {
            ensureBoundSync(context)?.readPrimaryClip()
        } catch (_: Throwable) {
            null
        }
    }

    fun dispatchMediaViaShell(context: Context, keyName: String): Boolean {
        return try {
            ensureBoundSync(context)?.dispatchMediaKey(keyName) == true
        } catch (_: Throwable) {
            false
        }
    }

    fun openUrlViaShell(context: Context, url: String): Boolean {
        return try {
            ensureBoundSync(context)?.openUrl(url) == true
        } catch (_: Throwable) {
            false
        }
    }

    fun getRecentAppsViaShell(context: Context): List<Triple<String, Int, Int>> {
        return try {
            val raw = ensureBoundSync(context)?.getRecentApps().orEmpty()
            raw.mapNotNull { entry ->
                val parts = entry.split('|')
                if (parts.size < 3) return@mapNotNull null
                val pkg = parts[0]
                val tid = parts[1].toIntOrNull() ?: return@mapNotNull null
                val did = parts[2].toIntOrNull() ?: 0
                Triple(pkg, tid, did)
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun launchAppOnDisplayViaShell(context: Context, packageName: String, displayId: Int): Boolean {
        return try {
            ensureBoundSync(context)?.launchAppOnDisplay(packageName, displayId) == true
        } catch (_: Throwable) {
            false
        }
    }

    fun performCallActionViaShell(context: Context, action: String, number: String = ""): Boolean {
        return try {
            ensureBoundSync(context)?.performCallAction(action, number) == true
        } catch (_: Throwable) {
            false
        }
    }

    fun readUriBytesViaShell(context: Context, uriString: String): ByteArray? {
        return try {
            val shell = ensureBoundSync(context) ?: return null
            val pipe = ParcelFileDescriptor.createPipe()
            val readFd = pipe[0]
            val writeFd = pipe[1]
            val outBuf = java.io.ByteArrayOutputStream()
            val reader = Thread({
                try {
                    ParcelFileDescriptor.AutoCloseInputStream(readFd).use { input ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            if (outBuf.size() + n <= 64 * 1024 * 1024) {
                                outBuf.write(buf, 0, n)
                            }
                        }
                    }
                } catch (_: Throwable) {}
            }, "uri-pipe-reader").apply { start() }
            val ok = try {
                shell.readContentUri(uriString, writeFd)
            } finally {
                try { writeFd.close() } catch (_: Throwable) {}
            }
            reader.join(5000)
            val bytes = outBuf.toByteArray()
            if (ok && bytes.isNotEmpty()) bytes else null
        } catch (_: Throwable) {
            null
        }
    }

    fun bridgeTunnel(
        context: Context,
        handle: SmartShareHandle,
        tunnelId: String,
        socketName: String,
    ) {
        // Strict single-threaded FIFO connection order guarantees video -> audio -> control never swap.
        tunnelExecutor.execute {
            val shell = ensureBoundSync(context) ?: run {
                Log.w(TAG, "Shizuku shell service unavailable for tunnel $socketName")
                return@execute
            }

            val pair = ParcelFileDescriptor.createSocketPair()
            val appFd = pair[0]
            val shellFd = pair[1]
            if (!shell.bridgeLocalSocket(shellFd, socketName)) {
                appFd.close()
                Log.e(TAG, "Failed bridging localabstract:$socketName")
                return@execute
            }

            // Hand raw Unix socket FD straight to Rust Tokio async copy_bidirectional (zero JNA per-chunk overhead!).
            try {
                handle.pumpTunnelFd(tunnelId, appFd.detachFd(), 5000u)
            } catch (e: Throwable) {
                Log.e(TAG, "Failed pumping tunnel $tunnelId into Rust", e)
            }
        }
    }

    fun startAppStream(
        context: Context,
        handle: SmartShareHandle,
        sessionId: String,
        packageName: String?,
        width: Int,
        height: Int,
        dpi: Int,
    ) {
        val jar = ensureServerJar(context) ?: return
        val shell = ensureBoundSync(context) ?: return

        val displaySpec = "${width}x${height}/$dpi"
        val args = buildString {
            append("$SCRCPY_VERSION tunnel_forward=true raw_stream=true video_codec=h264 ")
            append("audio=false control=false ")
            if (!packageName.isNullOrBlank()) {
                append("new_display=$displaySpec vd_destroy_content=false")
            }
        }
        val jarFd = ParcelFileDescriptor.open(jar, ParcelFileDescriptor.MODE_READ_ONLY)
        val code = jarFd.use { fd -> shell.launchScrcpyServer(fd, args.trim()) }
        if (code != 0) return

        val pipe = ParcelFileDescriptor.createSocketPair()
        val readFd = pipe[0]
        val writeFd = pipe[1]
        if (!shell.bridgeScrcpyVideo(writeFd, packageName.orEmpty())) {
            readFd.close()
            return
        }

        Thread({
            try {
                val quicStream = FfiAppStream.acceptVideo(handle, sessionId, 5000u)
                ParcelFileDescriptor.AutoCloseInputStream(readFd).use { input ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        quicStream.writeChunk(buf.copyOf(n))
                    }
                }
                quicStream.finish()
                quicStream.close()
            } catch (e: Throwable) {
                Log.e(TAG, "AppStream QUIC pump ended", e)
            }
        }, "smartshare-appstream-pump").start()
    }

    fun stopAppStream() {
        try {
            boundService?.stopScrcpyServer()
        } catch (_: Throwable) {}
    }
}
