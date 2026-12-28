package org.smartshare.android

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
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
import java.util.concurrent.TimeUnit

/**
 * Shell-privileged service running inside Shizuku (ADB UID) to launch scrcpy-server
 * and bridge `localabstract:scrcpy*` sockets bidirectionally across ParcelFileDescriptor
 * socketpairs for full mouse/touch/keyboard control, flex-display resizing, and audio.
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
            ParcelFileDescriptor.AutoCloseInputStream(serverJarFd).use { input ->
                tmpJar.outputStream().use { out -> input.copyTo(out) }
            }
            tmpJar.setReadable(true, false)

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
                        pumpFlush(ls.inputStream, out)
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
                    pumpFlush(localSocket.inputStream, appOut)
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
                    pumpFlush(appIn, localSocket.outputStream)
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
        for (attempt in 0 until 60) {
            try {
                localSocket.connect(
                    LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT),
                )
                return localSocket
            } catch (_: Throwable) {
                Thread.sleep(50)
            }
        }
        return null
    }

    private fun pumpFlush(input: InputStream, output: OutputStream) {
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            output.write(buf, 0, n)
            output.flush()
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
}

object ShizukuStreamer {
    private const val TAG = "ShizukuStreamer"
    private const val REQ_CODE = 4920
    private const val SCRCPY_VERSION = "5.2"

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
            .version(4)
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

    fun bridgeTunnel(
        context: Context,
        handle: SmartShareHandle,
        tunnelId: String,
        socketName: String,
    ) {
        Thread({
            val shell = ensureBoundSync(context) ?: run {
                Log.w(TAG, "Shizuku shell service unavailable for tunnel $socketName")
                return@Thread
            }
            val quicStream = try {
                FfiAppStream.acceptTunnel(handle, tunnelId, 5000u)
            } catch (e: Throwable) {
                Log.e(TAG, "Failed accepting QUIC tunnel $tunnelId", e)
                return@Thread
            }

            val pair = ParcelFileDescriptor.createSocketPair()
            val appFd = pair[0]
            val shellFd = pair[1]
            if (!shell.bridgeLocalSocket(shellFd, socketName)) {
                appFd.close()
                quicStream.finish()
                quicStream.close()
                Log.e(TAG, "Failed bridging localabstract:$socketName")
                return@Thread
            }

            val appOutDup = appFd.dup()
            // Upload: localabstract -> QUIC (video / audio)
            val up = Thread({
                try {
                    ParcelFileDescriptor.AutoCloseInputStream(appFd).use { input ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            quicStream.writeChunk(buf.copyOf(n))
                        }
                    }
                    quicStream.finish()
                } catch (_: Throwable) {
                } finally {
                    try { quicStream.close() } catch (_: Throwable) {}
                }
            }, "quic-up-$socketName")

            // Download: QUIC -> localabstract (control touch/mouse/keyboard)
            val dn = Thread({
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(appOutDup).use { output ->
                        while (true) {
                            val chunk = quicStream.readChunk(16384u)
                            if (chunk.isEmpty()) break
                            output.write(chunk)
                            output.flush()
                        }
                    }
                } catch (_: Throwable) {}
            }, "quic-dn-$socketName")

            up.start()
            dn.start()
        }, "tunnel-init-$socketName").start()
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
