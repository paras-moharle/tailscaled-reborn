package com.paras.tailbridge

import androidx.core.content.edit

import android.content.Context
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import org.json.JSONObject

internal fun Enrollment.driveScope() = MessageDigest.getInstance("SHA-256")
    .digest("$selfId\u0000$userId\u0000$stableTailnetId".toByteArray())
    .joinToString("") { "%02x".format(it) }

internal fun Context.invalidateForeignDrive(account: Enrollment?) {
    val old = grant() ?: return
    if (old.scope == account?.driveScope()) return
    synchronized(DriveProcesses) {
        if (grant() != old) return
        val cleared = drivePrefs().edit().remove("active").commit()
        if (!cleared) drivePrefs().edit { remove("active") }
        DriveProcesses.revoke(old)
    }
    runCatching { contentResolver.notifyChange(android.provider.DocumentsContract.buildRootsUri("$packageName.drive"), null) }
}

internal object DriveProcesses {
    private val calls = ConcurrentHashMap<Process, DriveGrant>()
    fun attach(grant: DriveGrant, process: Process) { calls[process] = grant }
    fun detach(process: Process) { calls.remove(process) }
    fun revoke(grant: DriveGrant) {
        DriveDownloads.cancel(grant)
        DriveCreates.cancel(grant)
        calls.forEach { (process, owner) -> if (owner == grant) process.destroyForcibly() }
    }
}

internal fun Context.live(access: DriveGrant) = runCatching {
    grant() == access && JSONObject(String(driveCall(JSONObject().put("Action","discover"), owner = access)))
        .let { it.getInt("Contract") == 2 && it.getString("Scope") == access.scope } && grant() == access
}.getOrDefault(false)

// Retain the final block until the backend has checked EOF, identity and authorization.
internal fun copyDrive(input: InputStream, output: OutputStream, expected: Long,
    allowed: () -> Boolean, confirmed: () -> Boolean, progress: (Long) -> Unit): Long {
    require(expected >= -1)
    var previous = ByteArray(65536)
    var next = ByteArray(65536)
    var held = 0
    var total = 0L
    fun emit() {
        check(allowed())
        if (held > 0) {
            output.write(previous, 0, held)
            total += held
            progress(total)
        }
    }
    while (true) {
        check(allowed())
        val n = input.read(next)
        if (n == -1) break
        check(n > 0 && (expected < 0 || expected - total - held >= n))
        emit()
        val temp = previous
        previous = next
        next = temp
        held = n
    }
    check((expected < 0 || total + held == expected) && confirmed())
    emit()
    output.flush()
    return total
}

internal fun Context.streamDrive(access: DriveGrant, file: RemoteItem, output: OutputStream,
    signal: CancellationSignal, progress: (Long) -> Unit): Long {
    check(!file.folder && file.online && file.peer.isNotBlank() && grant() == access)
    signal.throwIfCanceled()
    val query = JSONObject().put("Contract",2).put("Action","stream").put("Scope",access.scope)
        .put("Path",file.path).put("Peer",file.peer).put("Revision",file.revision).put("Size",file.size)
    val child = RootBackend.drive()
    DriveProcesses.attach(access, child)
    val last = AtomicLong(System.nanoTime())
    val guard = thread(isDaemon = true, name = "Drive timeout") {
        try {
            while (!child.waitFor(4, TimeUnit.SECONDS)) {
                if (System.nanoTime() - last.get() > 35_000_000_000L || grant() != access) {
                    child.destroyForcibly()
                    break
                }
            }
        } catch (_: InterruptedException) { }
    }
    try {
        signal.setOnCancelListener { child.destroyForcibly() }
        check(grant() == access)
        child.outputStream.use { it.write(query.toString().toByteArray()) }
        return child.inputStream.use { input ->
            copyDrive(input, output, file.size, { !signal.isCanceled && grant() == access },
                { child.waitFor(8,TimeUnit.SECONDS) && child.exitValue() == 0 }) {
                    last.lazySet(System.nanoTime())
                    progress(it)
                }
        }
    } finally {
        signal.setOnCancelListener(null)
        guard.interrupt()
        DriveProcesses.detach(child)
        child.destroyForcibly()
    }
}

private val pipeSlots = Semaphore(4)

internal fun Context.drivePipe(access: DriveGrant, file: RemoteItem, cancellation: CancellationSignal?): ParcelFileDescriptor {
    check(pipeSlots.tryAcquire())
    val pipe = try { ParcelFileDescriptor.createReliablePipe() } catch (e: Exception) {
        pipeSlots.release()
        throw e
    }
    val signal = cancellation ?: CancellationSignal()
    thread(isDaemon = true, name = "Taildrive sequential") {
        val writer = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
        try {
            streamDrive(access, file, writer, signal) {}
        } catch (_: Exception) {
            runCatching { pipe[1].closeWithError("Taildrive read interrupted") }
        } finally {
            runCatching { writer.close() }
            pipeSlots.release()
        }
    }
    return pipe[0]
}
