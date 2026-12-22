package com.paras.tailbridge

import org.junit.Assert.*
import org.junit.Test

class DashboardTest {
    @Test fun runningAloneDoesNotEstablishConnectivity() {
        val state = Snapshot("Running", "phone", emptyList(), listOf("100.64.0.1"), "example", false,
            enrollment = Enrollment("self", 1, "example", "stable"))
        assertNotEquals("Connected", state.connectionLabel())
        assertEquals("Connected", state.copy(selfOnline = true).connectionLabel())
        assertNotEquals("Connected", state.copy(selfOnline = true, addresses = emptyList()).connectionLabel())
        assertTrue(state.copy(selfOnline = true, healthWarnings = 1).connectionLabel().startsWith("Degraded"))
        assertEquals("Disconnected", state.copy(state = "Stopped").connectionLabel())
    }

    @Test fun extendedThemesAreOnlyReadFromNewPreferences() {
        for (mode in 3..4) {
            assertEquals(mode, preferredMode(mode, 0))
            assertEquals(0, preferredMode(null, mode))
        }
    }
}
