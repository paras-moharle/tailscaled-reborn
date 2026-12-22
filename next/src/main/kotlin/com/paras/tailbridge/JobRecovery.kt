package com.paras.tailbridge

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import androidx.core.content.edit
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

internal data class SourceRef(val uri: String, val name: String, val size: Long, val folder: Boolean, val hash: String)
internal data class SavedJob(val id: String, val account: Enrollment, val peers: List<String>, val sources: List<SourceRef>) {
    init {
        require(java.util.UUID.fromString(id).toString() == id)
        require(account.selfId.isNotBlank() && account.userId > 0 && peers.distinct().size == peers.size)
        require(sources.size in 1..128 && peers.size in 1..512 && peers.size * sources.size <= 512)
        require(peers.all { it.isNotBlank() && it != account.selfId })
        require(sources.all { it.uri.startsWith("content://") && it.size >= -1 && it.hash.matches(Regex("[A-Za-z0-9_-]{43}")) })
        require(sources.none { it.folder } || sources.size == 1)
    }

    fun encode(): String = JSONObject().put("v", 1).put("id", id)
        .put("self", account.selfId).put("user", account.userId).put("tailnet", account.tailnet)
        .put("network", account.stableTailnetId).put("peers", JSONArray(peers))
        .put("files", JSONArray(sources.map {
            JSONObject().put("uri", it.uri).put("name", it.name).put("size", it.size)
                .put("folder", it.folder).put("hash", it.hash)
        })).toString().also { require(it.toByteArray().size <= 256 * 1024) }

    fun validate(snapshot: Snapshot, files: List<SourceRef>, summary: String): List<Recipient> {
        require(snapshot.enrollment == account && files.size == sources.size)
        val queue = DeliveryQueue(files.size, peers.size, summary)
        require(queue.summary().any { it == '-' || it == 'F' })
        for (i in files.indices) if (files[i].copy(uri = sources[i].uri) != sources[i])
            throw SourceIssue("${sources[i].name} changed. Choose the original content or start a new transfer.")
        return peers.mapIndexed { i, id ->
            val target = Recipient(account, id)
            val row = summary.substringAfter('/').substring(i * files.size, (i+1) * files.size)
            if (row.any { it == '-' || it == 'F' }) require(snapshot.resolve(target) != null)
            target
        }
    }

    companion object {
        fun decode(raw: String): SavedJob {
            require(raw.length <= 256 * 1024)
            val d = JSONObject(raw)
            require(d.getInt("v") == 1)
            val p = d.getJSONArray("peers")
            val f = d.getJSONArray("files")
            return SavedJob(d.getString("id"), Enrollment(d.getString("self"), d.getLong("user"),
                d.getString("tailnet"), d.getString("network")), List(p.length()) { p.getString(it) },
                List(f.length()) { index ->
                    val item = f.getJSONObject(index)
                    SourceRef(item.getString("uri"), item.getString("name"), item.getLong("size"),
                        item.getBoolean("folder"), item.getString("hash"))
                })
        }
    }
}

internal fun MessageDigest.finishHash(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(digest())
internal fun MessageDigest.entryHeader(path: String, dir: Boolean) {
    update(path.toByteArray())
    update(if (dir) 1.toByte() else 0.toByte())
}

// Hash each entry independently so that file content cannot be confused with path delimiters.
internal fun fingerprint(input: InputStream, buffer: ByteArray, measured: (Int) -> Unit = {}, checkActive: () -> Unit): ByteArray {
    val hash = MessageDigest.getInstance("SHA-256")
    while (true) {
        checkActive()
        val n = input.read(buffer)
        if (n == -1) break
        require(n > 0)
        hash.update(buffer, 0, n)
        measured(n)
    }
    return hash.digest()
}

internal class SourceIssue(message: String) : IllegalArgumentException(message)

internal data class Preparation(val name: String, val bytes: Long, val total: Long?) {
    val fraction get() = total?.takeIf { it > 0 && bytes <= it }?.let { bytes.toFloat() / it }
}

internal fun preparationSize(lengths: List<Long>): Long? {
    var total = 0L
    for (n in lengths) {
        if (n < 0 || n > Long.MAX_VALUE - total) return null
        total += n
    }
    return total
}

internal suspend fun ContentResolver.identify(files: List<SharedItem>,
    report: (Preparation) -> Unit = {}): List<SourceRef> = coroutineScope {
    val lastActivity = java.util.concurrent.atomic.AtomicLong(android.os.SystemClock.elapsedRealtime())
    val active = java.util.concurrent.atomic.AtomicReference<InputStream?>()
    val work = async(Dispatchers.IO) {
        providerRead { signal ->
            val buffer = ByteArray(65536)
            val total = preparationSize(files.flatMap { file ->
                if (file.entries.isEmpty()) listOf(file.info.size)
                else file.entries.filterNot { it.directory }.map { it.size }
            })
            var bytes = 0L
            var next = 0L
            fun hash(uri: Uri, name: String, length: Long): ByteArray {
                ensureActive()
                val start = bytes
                fun sample() {
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now >= next) {
                        ensureActive()
                        lastActivity.set(now)
                        report(Preparation(name, bytes, total))
                        next = now + 150
                    }
                }
                sample()
                try {
                    val fd = openAssetFileDescriptor(uri, "r", signal) ?: throw java.io.FileNotFoundException()
                    return fd.use {
                        it.createInputStream().use { input ->
                            active.set(input)
                            fingerprint(input, buffer, { n -> bytes += n; sample() }) { ensureActive() }
                        }
                    }.also {
                        if (length >= 0 && bytes - start != length)
                            throw SourceIssue("$name changed or was truncated. Choose the original again.")
                    }
                } catch (_: SecurityException) {
                    throw SourceIssue("Access lost to $name. Choose it again to renew permission.")
                } catch (_: java.io.FileNotFoundException) {
                    throw SourceIssue("$name is missing or cannot be reopened. Choose a local copy.")
                } catch (_: java.io.IOException) {
                    throw SourceIssue("Cannot finish reading $name. Check the source or download a local copy.")
                } finally { active.set(null) }
            }
            files.map { file ->
                val value = if (file.inline != null) {
                    MessageDigest.getInstance("SHA-256").apply { update(file.inline) }.finishHash()
                } else if (file.entries.isEmpty()) Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(hash(file.uri, file.info.name, file.info.size))
                else {
                    val observed=folderSelection(file.uri,signal)
                    if(observed.info!=file.info || observed.entries!=file.entries)
                        throw SourceIssue("Folder contents changed. Choose the folder again before sending.")
                    val digest = MessageDigest.getInstance("SHA-256")
                    for (entry in file.entries) {
                        ensureActive()
                        digest.entryHeader(entry.path, entry.directory)
                        if (!entry.directory) digest.update(hash(entry.uri, entry.path, entry.size))
                    }
                    digest.finishHash()
                }
                SourceRef(file.uri.toString(), file.info.name, file.info.size, file.entries.isNotEmpty(), value)
            }
        }
    }
    try {
        while (!work.isCompleted) {
            if (withTimeoutOrNull(15000L) { work.join() } == null &&
                android.os.SystemClock.elapsedRealtime() - lastActivity.get() >= 120000L) {
                throw SourceIssue("File provider stalled. Check access or choose a local copy.")
            }
        }
        work.await()
    } finally {
        if (!work.isCompleted) {
            work.cancel()
            active.getAndSet(null)?.let { stream ->
                Dispatchers.IO.dispatch(kotlin.coroutines.EmptyCoroutineContext, Runnable { runCatching { stream.close() } })
            }
        }
    }
}

internal fun releasable(owned: Set<String>, receive: String?, manifests: Collection<String>): Set<String> {
    val unused = owned.toMutableSet()
    if (receive != null) unused.remove(receive)
    for (raw in manifests) {
        val job = runCatching { SavedJob.decode(raw) }.getOrNull() ?: return emptySet()
        for (file in job.sources) unused.remove(file.uri)
    }
    return unused
}

// Serialize grant ownership with admission. Never release pre-existing or receiving grants.
internal object SourceGrants {
    // Also protect a queued handoff while its service is still starting.
    private val reserved = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()
    fun reserve(batch: Batch) { reserved[batch.id] = batch.requiredUris().map { it.toString() }.toSet() }
    fun release(batch: Batch) { reserved.remove(batch.id) }

    @Synchronized fun admit(context: Context, batch: Batch, save: (String) -> Boolean): Boolean {
        val raw = batch.manifest.encode()
        val store = context.getSharedPreferences("transfers", Context.MODE_PRIVATE)
        val owned = store.getStringSet("sourceGrants", emptySet()).orEmpty().toMutableSet()
        val resolver = context.contentResolver
        val held = resolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri }.toSet()
        for (uri in batch.requiredUris()) if (uri !in held) try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            owned.add(uri.toString())
        } catch (_: SecurityException) {
            // Temporary grants still work through service ClipData.
        }
        store.edit { putStringSet("sourceGrants", owned) }
        return save(raw)
    }

    @Synchronized fun prune(context: Context) {
        val store = context.getSharedPreferences("transfers", Context.MODE_PRIVATE)
        val owned = store.getStringSet("sourceGrants", emptySet()).orEmpty()
        if (owned.isEmpty()) return
        val receive = context.getSharedPreferences("tailbridge", Context.MODE_PRIVATE).getString("receive_uri", null)
        val manifests = store.all.filterKeys { it.startsWith("spec.") }.values.map { it as? String ?: return }
        val unused = releasable(owned, receive, manifests) - reserved.values.flatten().toSet()
        for (uri in unused) try {
            context.contentResolver.releasePersistableUriPermission(uri.toUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) { /* Already revoked. */ }
        store.edit { putStringSet("sourceGrants", owned - unused) }
    }
}

internal fun neededSources(count: Int, prior: String?): List<Int> {
    val slots = prior?.substringAfter('/') ?: return (0 until count).toList()
    return (0 until count).filter { i -> (i until slots.length step count).any { slots[it] in "-F" } }
}

internal fun Batch.requiredUris() = neededSources(files.size, prior).filter { files[it].inline == null }.map { files[it].uri }

internal suspend fun Context.restoreJob(key: String, saved: SavedJob, prior: String, picked: List<Uri>?, report: (Preparation) -> Unit = {}): Batch =
    withContext(Dispatchers.IO) {
        val snapshot = ModuleStatus.read()
        require(snapshot.enrollment == saved.account)
        val needed = neededSources(saved.sources.size, prior)
        require(needed.isNotEmpty() && (picked == null || picked.size == needed.size))
        val files = saved.sources.mapIndexed { i, old ->
            val index = needed.indexOf(i)
            val uri = if (index >= 0 && picked != null) picked[index] else old.uri.toUri()
            require(uri.scheme == "content")
            if (index >= 0 && uri.authority == "$packageName.inline")
                throw SourceIssue("Choose the original UTF-8 text file to resume this interrupted share.")
            if (old.folder) withTimeoutOrNull(30000L) {
                providerRead { signal -> contentResolver.folderSelection(uri, signal) }
            } ?: throw SourceIssue("Folder provider timed out. Choose the source again.")
            else SharedItem(uri, FileInfo(old.name, old.size))
        }
        val refs = saved.sources.toMutableList()
        contentResolver.identify(needed.map { files[it] }, report).forEachIndexed { i, ref -> refs[needed[i]] = ref }
        val targets = saved.validate(snapshot, refs, prior)
        require(snapshot.integrated || ModuleStatus.supportsStreaming())
        val labels = snapshot.peers.filter { it.id in saved.peers }.associate { it.id to it.name }
        Batch(files, targets, false, prior, labels = labels, manifest = saved.copy(sources = refs), recoveryKey = key)
    }

// Two ordinary workers plus one reserve only when both original calls have
// been cancelled but their providers still hold Binder threads.
internal class ProviderSlots {
    private var occupied = 0
    private var abandoned = 0
    @Synchronized fun acquire(): Lease {
        if (occupied >= 2 && !(occupied == 2 && abandoned == 2))
            throw SourceIssue("File providers are busy or stalled. Wait for them to respond, or reopen TailBridge after stopping the stalled provider.")
        occupied++
        return Lease()
    }
    inner class Lease {
        private var cancelled = false
        private var done = false
        fun abandon() = synchronized(this@ProviderSlots) {
            if (!done && !cancelled) { cancelled = true; abandoned++ }
        }
        fun release() = synchronized(this@ProviderSlots) {
            if (!done) {
                done = true
                occupied--
                if (cancelled) abandoned--
            }
        }
    }
}
