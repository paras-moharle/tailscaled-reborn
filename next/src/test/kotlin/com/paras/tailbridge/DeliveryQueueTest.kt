package com.paras.tailbridge

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DeliveryQueueTest {
    @Test fun controlsExcludePendingAndRunningJobsInBothDirections() {
        assertTrue(TransferGate.admit("first"))
        assertTrue(TransferGate.admit("second"))
        TransferGate.release("first")
        assertFalse(TransferGate.beginControl())
        TransferGate.release("second")
        assertTrue(TransferGate.beginControl())
        try {
            assertFalse(TransferGate.admit("later"))
            assertFalse(TransferGate.beginControl())
        } finally { TransferGate.endControl() }
    }

    @Test fun independentCheckpointsSurviveRecreation() {
        val entries = mutableMapOf("pendingKey" to "a", "pendingPairs" to "2/A-",
            jobSlot("b") to "1/?", jobSlot("c") to "1/-", "history" to "unrelated")
        assertEquals(mapOf("a" to "2/A-", "b" to "1/?", "c" to "1/-"), pendingJobs(entries))
        entries[jobSlot("a")] = "2/A?"
        entries.remove(jobSlot("c"))
        assertEquals(mapOf("a" to "2/A?", "b" to "1/?"), pendingJobs(entries))
    }

    @Test fun independentAndNoBlindRetries() = runBlocking {
        val q = DeliveryQueue(3,2)
        val events = mutableListOf<Pair<Int,Int>>()
        repeat(2) {
            q.drain({false}) { recipient,file,n ->
                events.add(recipient to file)
                if (n == 2 || n == 4) error("fixture")
            }
        }
        assertEquals(listOf(0 to 0,0 to 1,0 to 2,1 to 0,1 to 1,1 to 2), events)
        assertEquals(4,q.accepted)
        assertEquals("3/A?A?AA",q.summary())
        assertTrue(DeliveryQueue.details(q.summary()).last().endsWith("files 1"))
    }
    @Test fun cancelBetweenPairs() = runBlocking {
        val q = DeliveryQueue(2,2)
        var cancelled = false
        q.drain({cancelled}) { _,_,n ->
            if (n == 2) { cancelled = true; error("cancelled") }
        }
        assertEquals("2/A?--",q.summary())
        assertTrue(DeliveryQueue.details("2/A?z").isEmpty())
    }
    @Test fun fullBatch() = runBlocking {
        val q = DeliveryQueue(128,4)
        q.drain({false}) { _,_,_ -> }
        assertEquals(512,q.accepted)
        assertEquals(4, DeliveryQueue.details(q.summary()).size)
    }

    @Test fun resumeOnlyNeverDispatchedPairs() = runBlocking {
        val q = DeliveryQueue(2, 2, "2/A?--")
        val checkpoints = mutableListOf<String>()
        val sent = mutableListOf<Int>()
        q.drain({false}, { checkpoints.add(it) }) { _, _, n -> sent.add(n) }
        assertEquals(listOf(3, 4), sent)
        assertEquals(listOf("2/A??-", "2/A?A-", "2/A?A?", "2/A?AA"), checkpoints)
        for (raw in listOf("1/A?--", "2/A", "2/A?z-", "2/A?---")) {
            assertThrows(IllegalArgumentException::class.java) { DeliveryQueue(2, 2, raw) }
        }
    }

    @Test fun failedCheckpointStopsDispatch() {
        var sent = 0
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                DeliveryQueue(2, 1).drain({false}, { error("storage full") }) { _, _, _ -> sent++ }
            }
        }
        assertEquals(0, sent)
    }

    @Test fun resumeRequiresSameAccountFilesAndTargets() {
        val first = "content://test/one" to FileInfo("one", 1)
        val second = "content://test/two" to FileInfo("two", 2)
        val target = Recipient(Enrollment("a", 42, "lab", "t"), "peer")
        val files = listOf(first, second)
        val key = transferKey(files, listOf(target))
        assertNotEquals(key, transferKey(files.reversed(), listOf(target)))
        assertNotEquals(key, transferKey(files, listOf(target.copy(peerId = "other"))))
        assertNotEquals(key, transferKey(files, listOf(target.copy(enrollment = target.enrollment.copy(userId = 43)))))
        assertNotEquals(key, transferKey(listOf(first.copy(second = FileInfo("one", 2)), second), listOf(target)))
    }
}
