package com.paras.tailbridge

import kotlinx.coroutines.CancellationException

// App-local admission includes tickets still waiting for the service.
internal object TransferGate {
    private val tickets = mutableSetOf<String>()
    private var controlling = false
    @Synchronized fun admit(id: String) = !controlling && tickets.add(id)
    @Synchronized fun release(id: String) { tickets.remove(id) }
    @Synchronized fun beginControl(): Boolean {
        if (controlling || tickets.isNotEmpty()) return false
        controlling = true
        return true
    }
    @Synchronized fun endControl() { controlling = false }
}

// Each slot represents one recipient/file pair in confirmation order.
// A failed response is ambiguous. Never retry automatically.
internal class TransferAttempt(private val id: String) {
    private val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
    val cancelled get() = stopped.get()
    fun cancel(action: String?) = action == "cancel-$id" && stopped.compareAndSet(false, true)
}

internal fun admissionMatches(previous: String?, requested: String?, savedId: String?, jobId: String) =
    requested == previous && if (previous == null) savedId == null else savedId == jobId

internal class BeforeSendFailure : Exception()

internal class DeliveryQueue(val files: Int, val recipients: Int, saved: String? = null) {
    init {
        require(files in 1..128 && recipients in 1..512 && files * recipients <= 512)
    }
    private val slots = if (saved == null) CharArray(files * recipients) { '-' } else {
        require(saved.substringBefore('/') == files.toString() && saved.contains('/'))
        val states = saved.substringAfter('/')
        require(states.length == files * recipients && states.all { it in "A?F-" })
        states.toCharArray()
    }
    val total get() = slots.size
    val accepted get() = slots.count { it == 'A' }

    suspend fun drain(cancelled: () -> Boolean, checkpoint: (String) -> Unit = {},
                      send: suspend (Int, Int, Int) -> Unit) {
        for (index in slots.indices) {
            if (cancelled()) break
            if (slots[index] !in "-F") continue
            slots[index] = '?'
            // Persist uncertainty before any bytes can reach the daemon.
            checkpoint(summary())
            if (cancelled()) {
                slots[index] = '-'
                checkpoint(summary())
                break
            }
            try {
                send(index / files, index % files, index + 1)
                slots[index] = 'A'
            } catch (_: BeforeSendFailure) {
                slots[index] = 'F'
                checkpoint(summary())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (cancelled()) break
            }
            if (slots[index] == 'A') checkpoint(summary())
        }
    }

    fun summary() = "$files/" + slots.concatToString()

    companion object {
        fun details(raw: String): List<String> {
            val files = raw.substringBefore('/').toIntOrNull() ?: return emptyList()
            val slots = raw.substringAfter('/', "")
            if (files !in 1..128 || slots.length !in 1..512 || slots.length % files != 0 ||
                slots.any { it !in "A?F-" }) return emptyList()
            return slots.chunked(files).mapIndexed { i, row ->
                val unknown = row.indices.filter { row[it] == '?' }.joinToString { (it + 1).toString() }
                val pending = row.count { it == '-' }
                buildString {
                    append("Recipient ${i+1} · ${row.count { it == 'A' }}/$files accepted")
                    if (unknown.isNotEmpty()) append(" · Unconfirmed files $unknown")
                    if ('F' in row) append(" · ${row.count { it == 'F' }} failed before send")
                    if (pending > 0) append(" · $pending unstarted")
                }
            }
        }
    }
}

// Equality only. Recoverable metadata is stored separately in private preferences.
internal fun transferKey(sources: List<Pair<String, FileInfo>>, targets: List<Recipient>): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    fun field(value: String) {
        val bytes = value.toByteArray()
        digest.update(bytes.size.toString().toByteArray())
        digest.update(':'.code.toByte())
        digest.update(bytes)
    }
    field("transfer-v1")
    field(sources.size.toString())
    for ((uri, file) in sources) {
        field(uri)
        field(file.name)
        field(file.size.toString())
    }
    for (target in targets) {
        field(target.enrollment.selfId)
        field(target.enrollment.userId.toString())
        field(target.enrollment.tailnet)
        field(target.enrollment.stableTailnetId)
        field(target.peerId)
    }
    return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest())
}

internal fun jobSlot(key: String) = "job.$key"

internal fun pendingJobs(entries: Map<String, *>): Map<String, String> = buildMap {
    val old = entries["pendingKey"] as? String
    val original = entries["pendingPairs"] as? String
    if (old != null && original != null) put(old, original)
    for ((name, value) in entries) {
        if (name.startsWith("job.") && value is String) put(name.removePrefix("job."), value)
    }
}
