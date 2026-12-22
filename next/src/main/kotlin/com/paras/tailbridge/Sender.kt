package com.paras.tailbridge

import java.io.File

internal val devBuild = BuildConfig.DEBUG || BuildConfig.BUILD_TYPE == "profile"

// PackageManager supplies this directory. Never accept it from the caller.
internal fun devSenderPath(debug: Boolean, dir: String): String? {
    if (!debug || !Regex("/data/app/(~~[A-Za-z0-9_=-]+/)?com[.]tailbridge[.]dev-[A-Za-z0-9_=-]+/lib/arm64").matches(dir)) return null
    return "$dir/librebornsend.so"
}

internal fun senderCommand(dir: String): String? {
    val path = devSenderPath(devBuild, dir) ?: return null
    val file = File(path)
    return if (file.isFile && file.canExecute() && file.canonicalPath == path)
        "exec '$path' 2>/dev/null" else null
}

// Single Dev-only transport check. No file, account or peer information logged.
internal object DevCheck {
    private val started = java.util.concurrent.atomic.AtomicBoolean()
    suspend fun once(dir: String) {
        if (!devBuild || !started.compareAndSet(false, true)) return
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val result = try {
                val process = RootBackend.checkSender(dir) ?: return@withContext
                try {
                    process.outputStream.close()
                    when {
                        !process.waitFor(8, java.util.concurrent.TimeUnit.SECONDS) -> "TIMEOUT"
                        process.exitValue() == 0 -> "OK"
                        process.exitValue() == 3 -> "SOCKET"
                        else -> "EXEC"
                    }
                } finally { process.destroyForcibly() }
            } catch (_: Exception) { "FAILED" }
            android.util.Log.i("TailBridgeMetrics", "share_probe=$result")
        }
    }
}
