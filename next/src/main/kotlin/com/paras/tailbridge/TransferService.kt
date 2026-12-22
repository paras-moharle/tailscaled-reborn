package com.paras.tailbridge

import androidx.core.content.edit

import android.app.*
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.os.CancellationSignal
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

internal data class SharedItem(val uri: Uri, val info: FileInfo, val entries: List<FolderEntry> = emptyList(), val inline: ByteArray? = null)
internal data class Batch(val files: List<SharedItem>, val recipients: List<Recipient>,
                          val useDevSender: Boolean, val prior: String? = null,
                          val id: String = UUID.randomUUID().toString(),
                          val labels: Map<String, String> = emptyMap(),
                          val manifest: SavedJob, val recoveryKey: String? = null) {
    val key = recoveryKey ?: transferKey(files.flatMap { item ->
        listOf(item.uri.toString() to item.info) + item.entries.map {
            it.uri.toString() to FileInfo(it.path + if (it.directory) "/" else "", it.size)
        }
    }, recipients)
    val accepted = MutableStateFlow(false)
    val attempt = TransferAttempt(id)
    @Volatile var retired = false
}

// Main-thread ticket ownership. Only a service start carrying this batch's
// URI grants can promote it to the serial dispatcher.
internal object Transfers {
    val revision = MutableStateFlow(0L)
    fun changed() { revision.value++ }
    val current = AtomicReference<Batch?>(null)
    val progress = MutableStateFlow<TransferProgress?>(null)
    private val tickets = linkedMapOf<String, Batch>()
    val waiting = MutableStateFlow<List<Batch>>(emptyList())
    fun refreshWaiting() {
        changed()
        waiting.value = tickets.values.filter { it !== current.get() && it.accepted.value }
    }
    fun owns(key: String) = tickets.values.any { it.key == key }
    fun ticket(id: String?) = tickets[id]
    fun hasWork() = tickets.isNotEmpty()
    fun release(batch: Batch) {
        batch.retired = true
        SourceGrants.release(batch)
        if (tickets[batch.id] === batch) tickets.remove(batch.id)
        TransferGate.release(batch.id)
        current.compareAndSet(batch, null)
        refreshWaiting()
    }
    fun request(activity: Activity, batch: Batch) {
        check(tickets.size < 12 && tickets.values.none { it.key == batch.key })
        check(TransferGate.admit(batch.id))
        tickets[batch.id] = batch
        changed()
        try {
            SourceGrants.reserve(batch)
            val intent = Intent(activity, TransferService::class.java).apply {
                action = batch.id
                val uris = batch.requiredUris()
                if (uris.isNotEmpty()) {
                    clipData = ClipData.newRawUri("files", uris.first()).apply {
                        uris.drop(1).forEach { addItem(ClipData.Item(it)) }
                    }
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            activity.startForegroundService(intent) ?: error("Service unavailable")
        } catch (e: Exception) {
            release(batch)
            throw e
        }
    }
}

class TransferService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Cancellation belongs to one handoff. A delayed callback must never
    // observe the next handoff's child, provider or signal.
    private class Session {
        @Volatile var cancelled = false
        val signal = CancellationSignal()
        @Volatile var child: Process? = null
        @Volatile var streaming: Job? = null
        @Volatile var stalled = false
        @Volatile var source: java.io.InputStream? = null
        fun abort() {
            cancelled = true
            streaming?.cancel()
            runCatching { child?.destroyForcibly() }
            runCatching { source?.close() }
            signal.cancel()
        }
    }
    private var active: Session? = null
    private var running: Batch? = null
    private val manager by lazy { getSystemService(NotificationManager::class.java) }
    private val channel = "taildrop-outgoing"
    private val notice = 301
    private var lastNotice = 0L

    override fun onBind(intent: Intent?) = null

    private fun notification(message: String, active: Boolean, percent: Int? = null, job: Batch? = running): Notification {
        val builder = Notification.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_send)
            .setContentTitle(if (job == null) "TailBridge" else
                "${job.files.size} file${if (job.files.size == 1) "" else "s"} · ${job.recipients.size} device${if (job.recipients.size == 1) "" else "s"}")
            .setContentIntent(PendingIntent.getActivity(this, 305, Intent(this, NextActivity::class.java)
                .setAction("com.tailbridge.TRANSFERS"), PendingIntent.FLAG_IMMUTABLE))
            .setGroup("taildrop.outgoing")
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setStyle(Notification.BigTextStyle().bigText(message))
            .setContentText(message).setOnlyAlertOnce(true).setOngoing(active)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
        if (active) {
            builder.setProgress(100, percent ?: 0, percent == null)
            val cancel = Intent(this, TransferService::class.java).setAction("cancel-" + job?.id)
            builder.addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?,
                "Cancel", PendingIntent.getService(this, 0, cancel, PendingIntent.FLAG_IMMUTABLE)).build())
        }
        return builder.build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running?.attempt?.cancel(intent?.action) == true) {
            active?.let { job ->
                job.cancelled = true
                scope.launch { job.abort() }
            }
            return START_NOT_STICKY
        }
        val cancel = intent?.action?.takeIf { it.startsWith("cancel-") }
        if (cancel != null) {
            val target = Transfers.ticket(cancel.removePrefix("cancel-"))
            if (target != null && target.accepted.value && target.attempt.cancel(cancel) && queued.remove(target)) {
                // Keep the durable checkpoint, including earlier uncertain pairs.
                getSharedPreferences("transfers", MODE_PRIVATE).edit { putString("state." + target.key, "Cancelled") }
                Transfers.release(target)
                dispatchNext()
            }
            if (!Transfers.hasWork()) stopSelf(startId)
            return START_NOT_STICKY
        }
        val batch = Transfers.ticket(intent?.action)
        if (batch == null) {
            if (!Transfers.hasWork()) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (running === batch || queued.any { it === batch }) return START_NOT_STICKY
        queued.addLast(batch)
        if (running == null && queued.size == 1) {
            try {
                manager.createNotificationChannel(NotificationChannel(channel, "Transfers", NotificationManager.IMPORTANCE_LOW))
                startForeground(notice, notification("Preparing transfer", false))
            } catch (_: RuntimeException) {
                queued.remove(batch)
                Transfers.release(batch)
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }
        scope.launch {
            val saved = runCatching {
                val queue = DeliveryQueue(batch.files.size, batch.recipients.size, batch.prior)
                val store = getSharedPreferences("transfers", MODE_PRIVATE)
                synchronized(SourceGrants) {
                    val old = store.getString("spec." + batch.key, null)?.let(SavedJob::decode)
                    check(!batch.retired && admissionMatches(pendingJobs(store.all)[batch.key],
                        batch.prior, old?.id, batch.manifest.id))
                    SourceGrants.admit(this@TransferService, batch) { encoded ->
                        check(!batch.retired)
                        store.edit().putString(jobSlot(batch.key), queue.summary())
                            .putString("spec." + batch.key, encoded)
                            .putString("state." + batch.key, "Queued").commit()
                    }
                }
            }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                if (!saved || Transfers.ticket(batch.id) !== batch) {
                    queued.remove(batch)
                    Transfers.release(batch)
                } else {
                    SourceGrants.release(batch) // durable manifest now protects all sources
                    batch.accepted.value = true
                }
                dispatchNext()
                Transfers.refreshWaiting()
            }
        }
        return START_NOT_STICKY
    }

    private val queued = ArrayDeque<Batch>()
    private fun dispatchNext() {
        if (running != null) return
        val batch = queued.firstOrNull()
        if (batch == null) {
            if (!Transfers.hasWork()) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                Transfers.progress.value = null
                stopSelf()
            }
            return
        }
        if (!batch.accepted.value) return
        queued.removeFirst()
        Transfers.current.set(batch)
        Transfers.refreshWaiting()
        running = batch
        val session = Session()
        active = session
        runCatching { manager.notify(notice, notification("Preparing transfer", true)) }
        Transfers.progress.value = TransferProgress("Preparing transfer", jobId = batch.id)
        scope.launch {
            val store = getSharedPreferences("transfers", MODE_PRIVATE)
            val queue = DeliveryQueue(batch.files.size, batch.recipients.size, batch.prior)
            val total = queue.total
            var durable = false
            fun persist(summary: String) = synchronized(SourceGrants) {
                check(!batch.retired)
                val edit = store.edit().putString(jobSlot(batch.key), summary)
                if (store.getString("pendingKey", null) == batch.key) edit.remove("pendingKey").remove("pendingPairs")
                check(edit.commit())
            }
            try {
                // Admission already committed the initial checkpoint.
                durable = true
                val sizes = batch.files.map { it.info.size }
                queue.drain({ session.cancelled || !isActive || Transfers.current.get() !== batch }, ::persist) { recipient, file, index ->
                    val meter = PairMeter(sizes, queue, index - 1, SystemClock.elapsedRealtime(), batch.id)
                    Transfers.progress.value = meter.sample(0, SystemClock.elapsedRealtime())
                    try {
                        session.send(batch.files[file], batch.recipients[recipient], meter, batch.useDevSender, batch.manifest.sources[file].hash)
                    } finally {
                        session.source = null
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                durable = false
            } finally {
                val count = queue.accepted
                val finalPairs = queue.summary()
                val uncertain = finalPairs.count { it == '?' }
                val result = when {
                    !durable -> "Transfer checkpoint failed. Verify receipt before retrying."
                    count == total && batch.files.any { it.inline != null } -> "Accepted for sending · text travels as a .txt file"
                    count == total -> "Accepted for sending"
                    session.stalled -> "Source or sender stalled. Check receipt before retrying · $count of $total accepted"
                    session.cancelled -> "Cancelled · $count of $total accepted"
                    'F' in finalPairs -> "Could not reopen source or start sender. Review in Share · $count of $total accepted"
                    else -> "Transfer interrupted · $count of $total accepted"
                } + if (uncertain > 0) " · $uncertain uncertain" else ""
                val outcome = when {
                    count == total -> "Accepted"
                    session.cancelled -> "Cancelled"
                    else -> "Interrupted"
                }
                val recorded = runCatching { synchronized(SourceGrants) {
                    check(!batch.retired)
                    val entry = TransferRecord(System.currentTimeMillis(), count, total, outcome,batch.files.any { it.inline!=null })
                    val edit = store.edit().putString("history", addRecord(store.getString("history", "").orEmpty(), entry))
                        .putString("last", result).putString("pairs", finalPairs)
                    if (durable && count == total) {
                        edit.remove(jobSlot(batch.key)).remove("spec." + batch.key).remove("state." + batch.key)
                    } else edit.putString("state." + batch.key, outcome)
                    check(edit.commit())
                    if (count == total) SourceGrants.prune(this@TransferService)
                } }.isSuccess
                withContext(NonCancellable + Dispatchers.Main) {
                    if (Transfers.current.get() !== batch) return@withContext
                    active = null
                    Transfers.release(batch)
                    running = null
                    dispatchNext()
                    runCatching { manager.notify(batch.id, 302, notification(if (recorded) result else "$result · History unavailable", false, job = batch)) }
                }
            }
        }
    }

    private fun publish(progress: TransferProgress) {
        val job = Transfers.current.get()?.takeIf { it.id == progress.jobId } ?: return
        Transfers.progress.value = progress
        val now = SystemClock.elapsedRealtime()
        if (now - lastNotice < 750L) return
        lastNotice = now
        val peer = job.recipients[progress.deviceIndex].peerId
        val label = job.labels[peer]?.filterNot { it.isISOControl() }?.take(40)
        val text = if (label.isNullOrBlank()) progress.text else "$label · ${progress.text}"
        runCatching { manager.notify(notice, notification(text, true, progress.percent, job)) }
    }

    private suspend fun Session.send(item: SharedItem, target: Recipient, meter: PairMeter, useDevSender: Boolean, hash: String) {
        val header = transferHeader(target, item.info)
        signal.throwIfCanceled()
        val process = try { RootBackend.send(if (useDevSender) applicationInfo.nativeLibraryDir else null) }
            catch (_: java.io.IOException) { throw BeforeSendFailure() }
        child = process
        val streamed = java.util.concurrent.atomic.AtomicLong()
        // Sample independently of writes so backpressure clears stale speed and ETA.
        val sampler = scope.launch {
            var last: TransferProgress? = null
            while (isActive) {
                delay(1000)
                val state = meter.sample(streamed.get(), SystemClock.elapsedRealtime())
                if (state != last) publish(state)
                last = state
            }
        }
        val watchdog = scope.launch {
            var previous = 0L
            var lastProgress = SystemClock.elapsedRealtime()
            while (isActive) {
                delay(15_000)
                val now = SystemClock.elapsedRealtime()
                val bytes = streamed.get()
                if (bytes != previous) { previous = bytes; lastProgress = now }
                if (streaming != null && now - lastProgress >= 120_000L) {
                    stalled = true
                    abort()
                    break
                }
            }
        }
        try {
            signal.throwIfCanceled()
            // Cancel the waiter even if a provider ignores CancellationSignal.
            // A detached writer owns only this pair's pipe. Its durable state
            // stays uncertain until the sender explicitly acknowledges it.
            coroutineScope {
                streaming = coroutineContext[Job]
                try {
                    if (cancelled) throw CancellationException("Transfer cancelled")
                    providerRead { providerSignal ->
                        process.outputStream.use { output ->
                            val progress: (Long) -> Unit = { bytes ->
                                providerSignal.throwIfCanceled()
                                streamed.lazySet(bytes)
                            }
                            if (item.inline != null) {
                                streamFile(item.inline.inputStream(), output, header, item.info.size, hash, progress)
                            } else if (item.entries.isEmpty()) {
                                val opened = try { contentResolver.openAssetFileDescriptor(item.uri, "r", providerSignal) }
                                catch (_: SecurityException) { null }
                                catch (_: java.io.IOException) { null }
                                (opened ?: throw BeforeSendFailure()).use { fd ->
                                    fd.createInputStream().use { input ->
                                        source = input
                                        providerSignal.throwIfCanceled()
                                        streamFile(input, output, header, item.info.size, hash, progress)
                                    }
                                }
                            } else streamArchive(output, header, progress) { zip ->
                                contentResolver.writeEntries(zip, item.entries, providerSignal, hash) { source = it }
                                check(contentResolver.folderSelection(item.uri, providerSignal).entries==item.entries)
                                providerSignal.throwIfCanceled()
                            }
                        }
                    }
                } finally { streaming = null }
            }
            sampler.cancelAndJoin()
            publish(meter.sample(streamed.get(), SystemClock.elapsedRealtime(), true))
            check(process.waitFor(120, java.util.concurrent.TimeUnit.SECONDS))
            check(process.exitValue() == 0 && process.inputStream.bufferedReader().readLine() == "accepted")
        } finally {
            withContext(NonCancellable) { sampler.cancelAndJoin() }
            watchdog.cancel()
            process.destroyForcibly()
            child = null
            source = null
        }
    }

    // Android may end a dataSync foreground allowance with jobs still queued.
    // Leave all durable pairs for explicit review, including the in-flight '?'.
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        queued.forEach(Transfers::release)
        running?.let { batch ->
            Transfers.release(batch)
            Transfers.progress.value = null
            active?.let { job -> kotlin.concurrent.thread { job.abort() } }
        }
        super.onDestroy()
    }
}
