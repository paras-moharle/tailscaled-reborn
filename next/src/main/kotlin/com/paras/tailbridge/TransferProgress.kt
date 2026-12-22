package com.paras.tailbridge

import java.util.Locale
import kotlin.math.ceil

internal fun byteLabel(n: Long): String {
    if (n < 1024) return "$n B"
    var value = n.toDouble()
    for (unit in listOf("KiB", "MiB", "GiB", "TiB", "PiB", "EiB")) {
        value /= 1024
        if (value < 1024) return String.format(Locale.ROOT, "%.1f %s", value, unit)
    }
    return "$n B"
}

internal data class TransferProgress(val text: String, val percent: Int? = null, val filePercent: Int? = null,
    val fileIndex: Int = -1, val deviceIndex: Int = -1, val rows: List<String> = emptyList(),
    val streamed: Long = 0, val overallBytes: Long? = null, val totalBytes: Long? = null,
    val speed: Long? = null, val seconds: Long? = null, val confirming: Boolean = false,
    val jobId: String = "") {
    val accepted get() = rows.sumOf { row -> row.count { it == 'A' } }
    val uncertain get() = rows.sumOf { row -> row.count { it == '?' } }
    val pending get() = rows.sumOf { row -> row.count { it == '-' } }
}

internal class PairMeter(sizes: List<Long>, queue: DeliveryQueue, index: Int, start: Long, private val jobId: String = "") {
    private val slots = queue.summary().substringAfter('/')
    private val accepted = queue.accepted
    private val uncertain = slots.count { it == '?' } - 1
    private val size = sizes[index % sizes.size]
    private val deviceIndex = index / sizes.size
    private val fileIndex = index % sizes.size
    private val rows = slots.replaceRange(index, index + 1, "*").chunked(queue.files)
    private val position = "Device ${index / sizes.size + 1}/${queue.recipients} · File ${index % sizes.size + 1}/${queue.files}"
    private val total = if (sizes.any { it < 0 }) null else runCatching {
        Math.multiplyExact(sizes.fold(0L) { n, s -> Math.addExact(n, s) }, queue.recipients.toLong())
    }.getOrNull()
    private val prior = if (total == null) 0L else slots.indices.sumOf {
        if (slots[it] == 'A') sizes[it % sizes.size] else 0L
    }
    private var lastTime = start
    private var lastBytes = 0L
    private var rate = 0.0
    private var samples = 0
    private var stable = 0
    private var stalled: TransferProgress? = null

    init {
        require(queue.files == sizes.size && slots[index] == '?')
    }

    fun sample(bytes: Long, now: Long, confirming: Boolean = false): TransferProgress {
        require(bytes >= lastBytes && (size < 0 || bytes <= size))
        val interval = now - lastTime
        if (interval >= 1000 && !confirming) {
            val speed = (bytes - lastBytes) * 1000.0 / interval
            stable = if (speed > 0 && (samples == 0 || speed in rate * 0.5..rate * 1.5)) stable + 1 else 0
            if (speed == 0.0) {
                rate = 0.0
                samples = 0
            } else rate = if (samples++ == 0) speed else rate * 0.7 + speed * 0.3
            lastTime = now
            lastBytes = bytes
        }
        // Keep the clock current during backpressure but skip rebuilding the
        // same formatted progress once the stale speed has been cleared.
        if (!confirming && rate == 0.0) stalled?.takeIf { it.streamed == bytes }?.let { return it }
        val done = prior + bytes
        val percent = total?.takeIf { it > 0 }?.let { (done * 100.0 / it).toInt().coerceAtMost(99) }
        val file = if (size > 0) (bytes * 100.0 / size).toInt().coerceAtMost(100) else null
        val text = buildString {
            append("$position · ${byteLabel(bytes)}")
            if (size >= 0) append(" / ${byteLabel(size)}")
            if (confirming) append(" · Awaiting daemon confirmation")
            else if (rate >= 1) {
                append(" · ${byteLabel(rate.toLong())}/s")
                if (stable >= 3 && size > bytes) append(" · ~${ceil((size - bytes) / rate).toLong()}s left in file")
            }
            append("\n$accepted/${slots.length} accepted")
            if (uncertain > 0) append(" · $uncertain uncertain")
            if (percent != null) append(" · $percent% overall (${byteLabel(done)} / ${byteLabel(total!!)})")
        }
        val speed = rate.takeIf { !confirming && it >= 1 }?.toLong()
        val eta = if (speed != null && stable >= 3 && size > bytes) ceil((size - bytes) / rate).toLong() else null
        return TransferProgress(text, percent, file, fileIndex, deviceIndex, rows, bytes,
            if (total == null) null else done, total, speed, eta, confirming, jobId).also {
                stalled = if (!confirming && rate == 0.0) it else null
            }
    }
}
