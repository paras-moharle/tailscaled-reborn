package com.paras.tailbridge

import org.junit.Assert.*
import org.junit.Test

class TransferProgressTest {
    @Test fun noteHistoryAndPerFileEstimates() {
        val row=TransferRecord(42,1,1,"Accepted",true)
        assertEquals(listOf(row,TransferRecord(41,1,1,"Accepted")),TransferRecord.records(addRecord("41,1,1,Accepted",row)))
        assertEquals("≈ 16s left",fileEta(16))
        assertEquals("≈ 1m 2s left",fileEta(62))
    }
    @Test fun realStreamingCallbacksAdvanceOnlyAfterWritesAndWaitForAcceptance() = kotlinx.coroutines.runBlocking {
        val queue = DeliveryQueue(2, 2, "2/A-A?")
        val meterStates = mutableListOf<TransferProgress>()
        queue.drain({ false }) { _, _, index ->
            val meter = PairMeter(listOf(100L, 900L), queue, index - 1, 0)
            val source = object : java.io.ByteArrayInputStream(ByteArray(900)) {
                val sizes = listOf(100, 250, 550).iterator()
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    if (sizes.hasNext()) super.read(b, off, sizes.next()) else -1
            }
            val output = java.io.ByteArrayOutputStream()
            var time = 0L
            streamFile(source, output, "h", 900L) { bytes ->
                assertTrue(output.size() > bytes)
                time += 1000
                meterStates += meter.sample(bytes, time)
            }
            val waiting = meter.sample(900, time, true)
            assertEquals(2, queue.accepted)
            assertEquals(2, waiting.accepted)
            assertTrue(waiting.confirming)
        }
        assertEquals(listOf(15, 27, 55, 55), meterStates.map { it.percent })
        assertEquals(listOf(11, 38, 100, 100), meterStates.map { it.filePercent })
        assertEquals("2/AAA?", queue.summary())
    }

    @Test fun blockedWriterClearsStaleSpeedWithoutAdvancing() {
        val meter = PairMeter(listOf(10000L), DeliveryQueue(1, 1, "1/?"), 0, 0)
        for (i in 1L..3L) meter.sample(i * 1000, i * 1000)
        val stalled = meter.sample(3000, 4000)
        assertEquals(30, stalled.percent)
        assertNull(stalled.speed)
        assertNull(stalled.seconds)
        assertEquals(0, stalled.accepted)
    }

    @Test fun brokenOutputNeverCountsUnwrittenBytes() {
        val output = object : java.io.OutputStream() {
            override fun write(value: Int) { throw java.io.IOException() }
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len >= 10) throw java.io.IOException()
            }
        }
        val seen = mutableListOf<Long>()
        val result = runCatching { streamFile(ByteArray(100).inputStream(), output, "h", 100) { seen.add(it) } }
        assertTrue(result.isFailure)
        assertTrue(seen.isEmpty())
    }

    @Test fun weightedResumeCountsEachAcceptedPairOnce() {
        val meter = PairMeter(listOf(100L, 900L), DeliveryQueue(2, 2, "2/AA??"), 3, 0)
        val state = meter.sample(400, 1000)
        assertEquals(listOf("AA", "?*"), state.rows)
        assertEquals(2, state.accepted)
        assertEquals(1, state.uncertain)
        assertEquals(0, state.pending)
        assertEquals(1400L, state.overallBytes)
        assertEquals(2000L, state.totalBytes)
        assertEquals(70, state.percent)
        assertEquals(44, state.filePercent)
        assertTrue(state.text.contains("2/4 accepted · 1 uncertain"))
        assertEquals(95, meter.sample(900, 2000, true).percent)
    }

    @Test fun unknownZeroAndOverflowStayIndeterminate() {
        for (size in listOf(-1L, 0L, Long.MAX_VALUE)) {
            assertNull(PairMeter(listOf(size), DeliveryQueue(1, 2, "1/?-"), 0, 0).sample(0, 0).percent)
        }
    }

    @Test fun suppressEstimateAfterRateDrops() {
        val meter = PairMeter(listOf(20000L), DeliveryQueue(1, 1, "1/?"), 0, 0)
        for (i in 1L..3L) meter.sample(i * 1000, i * 1000)
        assertNull(meter.sample(3010, 4000).seconds)
    }

    @Test fun waitingForDaemonNeverClaimsCompletion() {
        val n = 8L shl 30
        val meter = PairMeter(listOf(n), DeliveryQueue(1, 1, "1/?"), 0, 0)
        for (i in 1L..3L) {
            val state = meter.sample(i * n / 4, i * 1000)
            assertEquals(i == 3L, state.text.contains("left in file"))
        }
        val final = meter.sample(n, 4100, true)
        assertNull(final.speed)
        assertNull(final.seconds)
        assertTrue(final.confirming)
        assertEquals(99, final.percent)
        assertEquals(100, final.filePercent)
        assertTrue(final.text.contains("Awaiting daemon"))
        assertFalse(final.text.contains("left in file"))
    }
}

class TransferIdleTest {
    @org.junit.Test fun stalledStreamReusesSampleButNeverSuppressesConfirmation() {
        val meter = PairMeter(listOf(10000L), DeliveryQueue(1, 1, "1/?"), 0, 0)
        check(meter.sample(1000,1000).speed != null)
        val stalled = meter.sample(1000,2000)
        check(stalled.speed == null)
        repeat(60) { check(meter.sample(1000,3000L + it*1000) === stalled) }
        check(meter.sample(2000,63000).speed == 1000L)
        val confirm = meter.sample(10000,64000,true)
        check(confirm.confirming && confirm.accepted == 0 && confirm.percent == 99)
    }
}
