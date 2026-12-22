package com.paras.tailbridge

// A local record of daemon responses, never a receipt from the remote device.
internal data class TransferRecord(val time: Long, val accepted: Int, val total: Int, val outcome: String, val hasNote:Boolean=false) {
    init {
        require(total in 1..512 && accepted in 0..total && time > 0)
        require(outcome in setOf("Accepted", "Cancelled", "Interrupted"))
        require((accepted == total) == (outcome == "Accepted"))
    }
    fun encode() = "$time,$accepted,$total,$outcome" + if (hasNote) ",txt" else ""

    companion object {
        fun records(raw: String): List<TransferRecord> = raw.lineSequence().take(10).mapNotNull {
            val parts = it.split(',')
            if (parts.size != 4 && !(parts.size==5 && parts.last()=="txt")) null else runCatching {
                TransferRecord(parts[0].toLong(), parts[1].toInt(), parts[2].toInt(), parts[3],parts.size==5)
            }.getOrNull()
        }.toList()
    }
}

internal fun addRecord(raw: String, item: TransferRecord) =
    (listOf(item) + TransferRecord.records(raw)).take(10).joinToString("\n") { it.encode() }
