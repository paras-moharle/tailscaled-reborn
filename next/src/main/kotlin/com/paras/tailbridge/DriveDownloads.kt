package com.paras.tailbridge

import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.SystemClock
import android.provider.DocumentsContract as Docs
import android.provider.DocumentsContract.Document as Doc
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject

private class DriveIssue(reason: String) : Exception(reason)

internal data class LocalCopy(val name: String, val uri: String, val digest: String)
internal data class DownloadState(val grant: DriveGrant, val id: String, val message: String,
    val active: Boolean = true, val bytes: Long = 0, val size: Long = -1,
    val rate: Long? = null, val eta: Long? = null, val copies: List<LocalCopy> = emptyList(),
    val sampled: Long = 0)

internal fun downloaded(raw: String): List<LocalCopy> {
    val rows = JSONArray(raw)
    require(rows.length() <= 16)
    return List(rows.length()) { i ->
        val row = rows.getJSONObject(i)
        LocalCopy(row.getString("name"), row.getString("uri"), row.getString("hash"))
    }
}

internal fun sameRemote(expected: RemoteItem, observed: RemoteItem): Boolean =
    expected.path == observed.path && expected.peer.isNotBlank() && expected.peer == observed.peer &&
        observed.online && !observed.folder && expected.revision == observed.revision &&
        (expected.size < 0 || expected.size == observed.size) && expected.modified == observed.modified

private fun Context.requireCurrent(access: DriveGrant, file: RemoteItem, signal: CancellationSignal) {
    signal.throwIfCanceled()
    val stat = driveRows(access, file.path, "stat", signal, file.peer).single().remoteItem()
    if (!sameRemote(file, stat)) throw DriveIssue("Remote file changed or went offline. Refresh before restarting.")
}

internal fun Context.verifyLocal(uri: Uri, expected: String, checkActive: () -> Unit) {
    val hash = checkNotNull(contentResolver.openInputStream(uri)).use { fingerprint(it, ByteArray(65536), checkActive = checkActive) }
    check(java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(hash) == expected)
}

private fun Context.localNameOf(uri: Uri): String =
    checkNotNull(contentResolver.query(uri, arrayOf(Doc.COLUMN_DISPLAY_NAME),null,null,null)).use {
        check(it.moveToFirst())
        it.getString(0)
    }

internal fun copyName(original: String, used: Set<String>, suffix: String): String {
    require(localName(original))
    if (original.lowercase() !in used) return original
    val ext = original.substringAfterLast('.', "").takeIf { it.length in 1..20 }?.let { ".$it" }.orEmpty()
    var stem = original.removeSuffix(ext)
    while (stem.toByteArray().size > 180) stem = stem.dropLast(1)
    return "$stem ($suffix)$ext".also { require(localName(it) && it.lowercase() !in used) }
}

private fun Context.conflicts(tree: Uri, files: List<RemoteItem>, signal: CancellationSignal): MutableSet<String> {
    val wanted = files.map { it.name.lowercase() }.toSet()
    val found = mutableSetOf<String>()
    val uri = Docs.buildChildDocumentsUriUsingTree(tree,Docs.getTreeDocumentId(tree))
    checkNotNull(contentResolver.query(uri,arrayOf(Doc.COLUMN_DISPLAY_NAME),null,null,null,signal)).use { rows ->
        while (rows.moveToNext()) {
            signal.throwIfCanceled()
            val name = rows.getString(0).lowercase()
            if (name in wanted) found.add(name)
        }
    }
    return found
}

// A single finite, process-local queue. A killed process never resumes or
// publishes a partial file. Only the system local storage provider is eligible.
internal object DriveDownloads {
    private data class Run(val grant: DriveGrant, val id: String, val signal: CancellationSignal)
    private val running = AtomicReference<Run?>()
    val state = MutableStateFlow<DownloadState?>(null)
    fun cancel(access: DriveGrant, id: String? = null) {
        val run = running.get() ?: return
        if (run.grant == access && (id == null || run.id == id)) run.signal.cancel()
    }
    private fun Context.records(access: DriveGrant) =
        getSharedPreferences("drive_downloads_" + access.nonce,Context.MODE_PRIVATE)

    fun previous(context: Context, access: DriveGrant): DownloadState? {
        val store = context.records(access)
        val message = store.getString("message",null) ?: return null
        return DownloadState(access,"",message,false,copies = downloaded(store.getString("copies","[]")!!))
    }

    fun start(context: Context, access: DriveGrant, tree: Uri, files: List<RemoteItem>): Boolean {
        require(files.size in 1..16 && files.all { it.online && !it.folder && it.peer.isNotBlank() })
        val task = Run(access, UUID.randomUUID().toString(), CancellationSignal())
        if (!running.compareAndSet(null,task)) return false
        state.value = DownloadState(access,task.id,"Preparing ${files.size} files")
        val app = context.applicationContext
        thread(name = "Taildrive download") {
            val store = app.records(access)
            var copies = emptyList<LocalCopy>()
            var message = "Interrupted. Review the folder and restart remaining downloads."
            fun save(note: String): Boolean {
                val data = JSONArray(copies.map { JSONObject().put("uri",it.uri).put("name",it.name).put("hash",it.digest) })
                return store.edit().putString("message",note).putString("copies",data.toString()).commit()
            }
            try {
                if (tree.scheme!="content" || tree.authority!="com.android.externalstorage.documents" || !Docs.isTreeUri(tree))
                    throw DriveIssue("Choose a folder on internal or removable storage, outside Taildrive.")
                val parent = Docs.buildDocumentUriUsingTree(tree,Docs.getTreeDocumentId(tree))
                val used = app.conflicts(tree,files,task.signal)
                for ((index,file) in files.withIndex()) {
                    val target = copyName(file.name,used,UUID.randomUUID().toString().take(12))
                    task.signal.throwIfCanceled()
                    val prefix = "${index+1}/${files.size} · ${file.name}" + if (files.size > index+1) " · ${files.size-index-1} queued" else ""
                    state.value = DownloadState(access,task.id,"Preparing $prefix",copies=copies)
                    app.requireCurrent(access,file,task.signal)
                    val partial = "TailBridge-${UUID.randomUUID()}.partial"
                    check(save("Interrupted at $prefix. Check for $partial before restarting."))
                    val resolver = app.contentResolver
                    val tmp = checkNotNull(Docs.createDocument(resolver,parent,"application/octet-stream",partial))
                    var publishing = false
                    try {
                        check(app.localNameOf(tmp) == partial)
                        val hash = MessageDigest.getInstance("SHA-256")
                        val start = SystemClock.elapsedRealtime()
                        var last = start
                        var previous = 0L
                        var speed = 0L
                        var stable = 0
                        val fd = checkNotNull(resolver.openFileDescriptor(tmp,"w"))
                        val count = android.os.ParcelFileDescriptor.AutoCloseOutputStream(fd).use { output ->
                            val capacity = runCatching {
                                val info = android.system.Os.fstatvfs(fd.fileDescriptor)
                                Math.multiplyExact(info.f_bavail,info.f_frsize)
                            }.getOrNull()
                            if (capacity != null && capacity >= 0 && file.size > capacity)
                                throw DriveIssue("Not enough free space for ${file.name}")

                            val written = app.streamDrive(access,file,DigestOutputStream(output,hash),task.signal) { n ->
                                val now = SystemClock.elapsedRealtime()
                                if (now-last >= 500) {
                                    val sample = (n-previous)*1000/(now-last)
                                    stable = if (speed > 0 && sample in speed/2..speed*2) stable+1 else 0
                                    speed = if (speed==0L) sample else (speed*3+sample)/4
                                    state.value = DownloadState(access,task.id,prefix,bytes=n,size=file.size,
                                        rate=speed.takeIf { it>0 },eta=if (stable>=2 && speed>0 && file.size>n)
                                            (file.size-n+speed-1)/speed else null,copies=copies,sampled=now)
                                    previous=n
                                    last=now
                                }
                            }
                            fd.fileDescriptor.sync()
                            fd.checkError()
                            written
                        }
                        state.value = DownloadState(access,task.id,"Verifying $prefix · ${byteLabel(count)}",copies=copies)
                        val digest = hash.finishHash()
                        app.verifyLocal(tmp,digest) { task.signal.throwIfCanceled() }
                        app.requireCurrent(access,file,task.signal)
                        task.signal.throwIfCanceled()
                        check(app.grant()==access && app.localNameOf(tmp)==partial)
                        // The system ExternalStorageProvider chooses a unique name on conflict.
                        publishing = true
                        val result = checkNotNull(Docs.renameDocument(resolver,tmp,target))
                        val name = app.localNameOf(result)
                        used.add(name.lowercase())
                        copies = copies + LocalCopy(name,result.toString(),digest)
                        check(save("Saved ${copies.size} of ${files.size}. Review the folder before restarting."))
                    } finally {
                        if (!publishing) runCatching {
                            if (app.localNameOf(tmp)==partial) Docs.deleteDocument(resolver,tmp)
                        }
                    }
                }
                message = "Saved and verified ${copies.size} of ${files.size}"
            } catch (e: Exception) {
                val reason = when {
                    task.signal.isCanceled -> "Cancelled"
                    e is DriveIssue -> e.message
                    e is SecurityException -> "Folder permission lost. Choose the folder again"
                    e is java.io.IOException -> "Read or storage failure. Check connectivity and free space"
                    else -> "Check access, available space and the remote revision"
                }
                message = "$reason · ${copies.size}/${files.size} saved. Review the folder before restarting."
            } finally {
                if (!runCatching { save(message) }.getOrDefault(false)) message += " History unavailable."
                state.value = DownloadState(access,task.id,message,false,copies=copies)
                running.compareAndSet(task,null)
            }
        }
        return true
    }
}
