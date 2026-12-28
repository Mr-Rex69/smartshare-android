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
 * with VirtualDisplay (`new_display + start_app + raw_stream=true`) and bridge
 * `localabstract:scrcpy` across a ParcelFileDescriptor socketpair into SmartShare's QUIC tunnel.
 */
class ShizukuShellService : IShellService.Stub() {
    @Volatile
    private var proc: Process? = null

    override fun destroy() {
        stopScrcpyServer()
    }

    override fun launchScrcpyServer(serverJarPath: String, argsLine: String): Int {
        stopScrcpyServer()
        return try {
            val cmd = mutableListOf(
                "app_process",
                "-Djava.class.path=$serverJarPath",
                "/",
                "com.genymobile.scrcpy.Server",
            )
            cmd.addAll(argsLine.split(" ").filter { it.isNotBlank() })
            proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            0
        } catch (e: Throwable) {
            Log.e("ShizukuShellService", "Failed to start scrcpy-server", e)
            -1
        }
    }

    override fun bridgeScrcpyVideo(destFd: ParcelFileDescriptor): Boolean {
        val localSocket = LocalSocket()
        var connected = false
        for (attempt in 0 until 40) {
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
        return true
    }

    override fun stopScrcpyServer() {
        proc?.destroy()
        proc = null
    }
}

object ShizukuStreamer {
    private const val TAG = "ShizukuStreamer"
    private const val REQ_CODE = 4920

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
            .version(2)
        Shizuku.bindUserService(args, connection)
        latch.await(3, TimeUnit.SECONDS)
        return boundService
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
        val jar = File(context.filesDir, "scrcpy-server.jar")
        if (!jar.exists()) {
            Log.w(
                TAG,
                "scrcpy-server.jar not bundled at ${jar.absolutePath}; " +
                    "drop scrcpy-server jar into filesDir for live VirtualDisplay streaming (session=$sessionId)",
            )
            return
        }

        val shell = ensureBoundSync(context) ?: run {
            Log.w(TAG, "Shizuku shell service unavailable; grant Shizuku permission first")
            return
        }

        val displaySpec = "${width}x${height}/$dpi"
        val args = buildString {
            append("3.1 tunnel_forward=true raw_stream=true video_codec=h264 ")
            append("audio=false control=false new_display=$displaySpec no_vd_destroy_content=true ")
            if (!packageName.isNullOrBlank()) {
                append("start_app=$packageName ")
            }
        }
        val code = shell.launchScrcpyServer(jar.absolutePath, args.trim())
        if (code != 0) {
            Log.e(TAG, "scrcpy-server failed to start (code=$code)")
            return
        }

        val pipe = ParcelFileDescriptor.createSocketPair()
        val readFd = pipe[0]
        val writeFd = pipe[1]

        if (!shell.bridgeScrcpyVideo(writeFd)) {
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
