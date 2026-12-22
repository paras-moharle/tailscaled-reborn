package com.paras.tailbridge

import org.junit.Assert.*
import org.junit.Test

class FreezeTest {
    @Test fun streamCompatibility() {
        val one = "content://media/images/1"
        assertEquals(listOf(one), streamSelection(listOf(one), listOf(one)))
        assertEquals(listOf(one, one), streamSelection(emptyList(), listOf(one, one)))
        for (bad in listOf("file:///tmp/f", "https://x", "content:///f", "content://", "content://x/a\n"))
            assertThrows(IllegalArgumentException::class.java) { streamSelection(listOf(bad), listOf(one)) }
        assertThrows(IllegalArgumentException::class.java) { streamSelection(List(129){one}, emptyList()) }
        requireShareGrant(true)
        assertThrows(SourceIssue::class.java) { requireShareGrant(false) }
        assertArrayEquals("caption".toByteArray(),sharedText("caption",2,true))
        assertNull(sharedText("caption", 1, false))
    }
    @Test fun exhaustedProviders() {
        val slots = ProviderSlots()
        val a = slots.acquire()
        val b = slots.acquire()
        assertThrows(SourceIssue::class.java) { slots.acquire() }
        a.abandon()
        b.abandon()
        repeat(100) {
            val recovery = slots.acquire()
            assertThrows(SourceIssue::class.java) { slots.acquire() }
            recovery.release()
        }
        a.release()
        b.release()
        slots.acquire().release()
    }
    @Test fun cancelledWorkersKeepPermitsUntilReturn() {
        val slots = ProviderSlots()
        val blocked = java.util.concurrent.CountDownLatch(2)
        val release = java.util.concurrent.CountDownLatch(1)
        val workers = List(2) {
            kotlin.concurrent.thread(isDaemon = true) {
                val lease = slots.acquire()
                try {
                    lease.abandon()
                    blocked.countDown()
                    release.await()
                } finally { lease.release() }
            }
        }
        try {
            assertTrue(blocked.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val healthy = slots.acquire()
            try {
                requireShareGrant(true)
                assertEquals("content://files/1",streamSelection(listOf("content://files/1"),emptyList()).single())
                assertThrows(SourceIssue::class.java) { slots.acquire() }
            } finally { healthy.release() }
        } finally {
            release.countDown()
            workers.forEach { it.join(5000) }
        }
        val normal = slots.acquire()
        slots.acquire().release()
        normal.release()
    }

    @Test fun preferenceContinuity() {
        val old = mapOf("dynamic_color" to true, "amoled_black" to true)
        assertEquals(4, migratedTheme(null, old, true))
        assertEquals(0, migratedTheme(null, old, false))
        assertEquals(3, migratedTheme(null, old + ("theme_mode" to 2), true))
        assertEquals(1, migratedTheme(1, old, true))
    }
    @Test fun legacyCombinations() {
        for (mode in 0..2) for (dynamic in listOf(false,true)) for (black in listOf(false,true)) {
            val old = mapOf("theme_mode" to mode, "dynamic_color" to dynamic, "amoled_black" to black)
            val inherited = appearanceChoice(null, old, true)
            assertTrue(inherited.inherited)
            assertEquals(dynamic, inherited.dynamic)
            assertEquals(black, inherited.blackWhenDark)
            assertEquals(AppearanceChoice(0), appearanceChoice(0, old, true))
            assertFalse(appearanceChoice(null, old, false).dynamic)
        }
        assertEquals(AppearanceChoice(0), appearanceChoice(null, emptyMap<String,Any>(), true))
    }
    @Test fun retentionAndRefresh() {
        assertEquals("DNS", sanitizedEvents("DNS\n"))
        assertThrows(IllegalArgumentException::class.java) { sanitizedEvents("DNS https://secret") }
        assertThrows(IllegalArgumentException::class.java) { sanitizedEvents("DNS\n".repeat(81)) }
        assertNull(reconcileDelay(ReadFailure.ROOT))
        assertNull(reconcileDelay(ReadFailure.TIMEOUT))
        assertNull(reconcileDelay(ReadFailure.SKIPPED))
        assertEquals(60_000L,reconcileDelay(null))
        assertEquals(120_000L,reconcileDelay(ReadFailure.DAEMON))
    }
}
