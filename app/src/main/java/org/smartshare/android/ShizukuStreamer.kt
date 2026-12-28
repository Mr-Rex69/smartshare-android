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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Shell-privileged service running inside Shizuku (ADB UID) to launch scrcpy-server
 * (`new_display + vd_destroy_content=false + raw_stream=true`), bridge `localabstract:scrcpy`
 * across a ParcelFileDescriptor socketpair, and start the requested app onto the VirtualDisplay.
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
        val localSocket = LocalSocket()
        var connected = false
        for (attempt in 0 until 50) {
            try {
                localSocket.connect(
                    LocalSocketAddress("scrcpy", LocalSocketAddress.Namespace.ABSTRACT),
                )
                connected = true
                break
            } catch (_: Throwable) {
                Thread.sleep(50)
            }
        }
        if (!connected) {
            destFd.close()
            return false
        }

        Thread({
            try {
                localSocket.use { ls ->
                    ParcelFileDescriptor.AutoCloseOutputStream(destFd).use { out ->
                        ls.inputStream.copyTo(out, bufferSize = 32 * 1024)
                    }
                }
            } catch (_: Throwable) {}
        }, "shizuku-scrcpy-pipe").start()

        if (packageName.isNotBlank()) {
            Thread({ launchPackageOnVirtualDisplay(packageName) }, "shizuku-launch-app").start()
        }
        return true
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
            .version(3)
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

    fun startAppStream(
        context: Context,
        handle: SmartShareHandle,
        sessionId: String,
        packageName: String?,
        width: Int,
        height: Int,
        dpi: Int,
    ) {
        val jar = ensureServerJar(context) ?: run {
            Log.w(TAG, "scrcpy-server.jar missing from assets/filesDir (session=$sessionId)")
            return
        }

        val shell = ensureBoundSync(context) ?: run {
            Log.w(TAG, "Shizuku shell service unavailable; grant Shizuku permission first")
            return
        }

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
        if (code != 0) {
            Log.e(TAG, "scrcpy-server failed to start (code=$code)")
            return
        }

        val pipe = ParcelFileDescriptor.createSocketPair()
        val readFd = pipe[0]
        val writeFd = pipe[1]

        if (!shell.bridgeScrcpyVideo(writeFd, packageName.orEmpty())) {
            readFd.close()
            Log.e(TAG, "Failed to bridge localabstract:scrcpy socket")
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
