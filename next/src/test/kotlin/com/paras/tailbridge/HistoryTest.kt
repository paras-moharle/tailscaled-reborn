package com.paras.tailbridge

import org.junit.Assert.*
import org.junit.Test

class HistoryTest {
    @Test fun boundedIndependentAttempts() {
        var raw = ""
        for (n in 1L..15L) raw = addRecord(raw, TransferRecord(n, 2, 2, "Accepted"))
        assertEquals((15L downTo 6L).toList(), TransferRecord.records(raw).map { it.time })
        assertEquals(2, TransferRecord.records(addRecord(addRecord("", TransferRecord(1,0,1,"Cancelled")),
            TransferRecord(1,0,1,"Cancelled"))).size)
    }
    @Test fun noFalseSuccessOrArbitraryText() {
        val text = "1,0,1,Accepted\n1,1,1,Unknown\ninvalid\n2,1,3,Interrupted"
        assertEquals(listOf(TransferRecord(2,1,3,"Interrupted")), TransferRecord.records(text))
    }
}

class ArrivalsTest {
    @org.junit.Test fun ignoresMalformedAndBoundsHistory() {
        check(arrivals("1,2\n0,1\n3,-2\n4,1,name\n5,3") == listOf(Arrival(1,2), Arrival(5,3)))
        check(arrivals("1,1\n".repeat(100)).size == 30)
    }

    @org.junit.Test fun noInventedProgressWhenSizesAreUnknownOrInconsistent() {
        check(Inbound(2, 5, -1, 0).fraction == null)
        check(Inbound(2, 0, 0, 0).fraction == null)
        check(Inbound(2, 5, 4, 0).fraction == null)
        check(Inbound(2, 5, 10, 0).fraction == 0.5f)
    }
}
