package com.paras.tailbridge

import org.junit.Assert.*
import org.junit.Test

class IdentityTest {
    private val fixture = """{"BackendState":"Running","TUN":true,"Health":["private warning"],
        "CurrentTailnet":{"StableID":"snapshot1","Name":"one","MagicDNSSuffix":"example.invalid"},
        "Self":{"ID":"local","UserID":12,"Online":false},
        "Peer":{"key":{"ID":"a","HostName":"same","Online":true,"Active":true,
          "TailscaleIPs":["100.64.0.1"],"CurAddr":"endpoint","Relay":"xyz"},
          "other":{"ID":"b","HostName":"same","Online":true,"Active":false}}}"""

    @Test fun independentSignals() {
        val s = decodeStatus(fixture)
        assertEquals(TunnelMode.KERNEL, s.mode)
        assertEquals(false, s.selfOnline)
        assertEquals(Authentication.SESSION_ACTIVE, s.authentication)
        assertEquals(1, s.healthWarnings)
        assertEquals("example.invalid", s.dnsSuffix)
        assertEquals(listOf(PathState.DIRECT, PathState.IDLE), s.peers.map { it.path })
        assertFalse(s.toString().contains("private warning"))
        assertEquals(TunnelMode.USERSPACE, decodeStatus(fixture.replaceFirst("true", "false")).mode)
        for (value in listOf("null", "1", "\"false\""))
            assertEquals(TunnelMode.UNKNOWN, decodeStatus(fixture.replaceFirst("true", value)).mode)
        val stopped = decodeStatus("""{"BackendState":"Stopped"}""")
        assertEquals(TunnelMode.UNKNOWN, stopped.mode)
        assertEquals(Authentication.UNKNOWN, stopped.authentication)
    }

    @Test fun identitySurvivesAddressChangeOnlyWithinEnrollment() {
        val target = requireNotNull(decodeStatus(fixture).recipient("a"))
        val moved = decodeStatus(fixture.replace("100.64.0.1", "100.64.0.9"))
        assertEquals("100.64.0.9", moved.resolve(target)?.address)
        for ((before, after) in listOf("snapshot1" to "snapshot2", "one" to "two", "12" to "13", "local" to "new",
                "\"a\"" to "\"c\"", "Running" to "Stopped", "true" to "false")) {
            assertNull(decodeStatus(fixture.replace(before, after)).resolve(target))
        }
        assertNull(decodeStatus(fixture.replace("12", "null")).recipient("a"))
        assertNull(decodeStatus(fixture.replace("true", "\"true\"")).resolve(target))
    }
}
