package com.paras.tailbridge

import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiveReportTest {
    @Test fun outcomes() {
        val empty = """{"contract":1,"published":0,"pending":0,"collection":"ok"}"""
        assertTrue(receiveReport(empty, 0).contains("No new"))
        assertTrue(runCatching { receiveReport(empty, 1) }.isFailure)
        assertTrue(receiveReport("""{"contract":1,"error":"busy"}""", 1).contains("Already"))
        val partial = receiveReport("""{"contract":1,"published":2,"pending":1,"collection":"failed"}""", 1)
        assertTrue(partial.contains("Published: 2") && partial.contains("Pending: 1") && partial.contains("failed"))
    }
}
