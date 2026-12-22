package com.paras.tailbridge

import org.junit.Assert.*
import org.junit.Test

import java.io.File

class StatusTest {
    @org.junit.Test fun unknownBootStateDoesNotImplyLogout() {
        assertEquals("Waiting for daemon status", decodeStatus("""{"BackendState":"NoState"}""").connectionLabel())
    }

    @Test fun integratedContract() {
        val status = decodeStatus("""{"Contract":1,"BackendState":"Stopped","Version":"1.104.7","TUN":null}""")
        assertTrue(status.integrated)
        assertEquals(BackendOwner.UNKNOWN, status.owner)
        for (tun in listOf(true, false)) {
            val current = decodeStatus("""{"Contract":1,"Owner":"root-module","BackendState":"Running","TUN":$tun}""")
            assertEquals(BackendOwner.ROOT_MODULE, current.owner)
            assertEquals(if (tun) TunnelMode.KERNEL else TunnelMode.USERSPACE, current.mode)
        }
        assertTrue(runCatching { decodeStatus("""{"Contract":1,"Owner":"other","BackendState":"Running"}""") }.isFailure)
        assertEquals("1.104.7", status.engineVersion)
        assertEquals(TunnelMode.UNKNOWN, status.mode)
        assertTrue(runCatching { decodeStatus("""{"Contract":2,"BackendState":"Running"}""") }.isFailure)
        assertEquals(NetworkFlags(false, true, null, false),
            decodeFlags("""{"dns":false,"routes":true,"shields":null,"ssh":false}"""))
    }

    @Test fun duplicateNamesRemainDistinctAfterRefresh() {
        fun read(ip: String) = decodeStatus("""
            {"BackendState":"Running","Peer":{
                "a":{"ID":"first","HostName":"same","Online":false},
                "b":{"ID":"second","HostName":"same","Online":true,"TailscaleIPs":["$ip"]}
            }}
        """)
        val initial = read("100.64.0.2")
        val refreshed = read("100.64.0.3")
        assertEquals(listOf("second", "first"), initial.peers.map { it.id })
        assertEquals(initial.peers.first().id, refreshed.peers.first().id)
        assertNotEquals(initial.peers.first().address, refreshed.peers.first().address)
    }

    @Test fun ambiguousPeersFailClosed() {
        for (peers in listOf("""{"a":{"ID":"x"},"b":{"ID":"x"}}""", """{"a":{"ID":""}}""")) {
            assertThrows(IllegalArgumentException::class.java) {
                decodeStatus("""{"BackendState":"Running","Peer":$peers}""")
            }
        }
    }

    @Test fun loginAndStoppedStatesAreDistinct() {
        for (state in listOf("NeedsLogin", "Stopped", "Starting")) {
            val result = decodeStatus("""{"BackendState":"$state","Peer":null}""")
            assertEquals(state, result.state)
            assertTrue(result.peers.isEmpty())
        }
    }

    @Test fun isolatedSnapshotContracts() {
        val directory = System.getenv("NEXT_SNAPSHOTS")
        // Minimal redacted projections of the isolated CLI and bridge fixtures.
        val projections = mapOf("cli.json" to """{"BackendState":"NeedsLogin","TUN":false,"Peer":{}}""",
            "live.json" to """{"Contract":1,"BackendState":"NeedsLogin","TUN":false,"Peer":{}}""")
        for ((file, projection) in projections) {
            val result = decodeStatus(if (directory == null) projection else File(directory,file).readText())
            assertEquals(file == "live.json", result.integrated)
            assertEquals("NeedsLogin", result.state)
            assertEquals(TunnelMode.USERSPACE, result.mode)
            assertTrue(result.peers.isEmpty())
        }
    }

    @Test fun networkAndDeviceDetails() {
        val snapshot = decodeStatus("""
            {"BackendState":"Running","Self":{"HostName":"local"},
             "TailscaleIPs":["100.64.0.1","fd7a:115c:a1e0::1"],
             "MagicDNSSuffix":"lab.invalid","ExitNodeStatus":{"Online":true},
             "Peer":{"a":{"ID":"a","HostName":"Office","OS":"linux","Online":true,
                 "Active":true,"ExitNodeOption":true,"TailscaleIPs":["100.64.0.42"]},
                 "b":{"ID":"b","HostName":"Desk","OS":"windows","Online":false}}}
        """)
        assertEquals(2, snapshot.addresses.size)
        assertEquals("lab.invalid", snapshot.dnsSuffix)
        assertTrue(snapshot.exitNode)
        assertTrue(snapshot.peers.first().active)
        assertTrue(snapshot.peers.first().exitCapable)
        for (q in listOf(" oFFice ", "LINUX", ".42")) {
            assertEquals("a", snapshot.peers.matching(q, true).single().id)
        }
        assertTrue(snapshot.peers.matching("desk", true).isEmpty())
        assertEquals("b", snapshot.peers.matching("desk", false).single().id)
    }

    @Test fun removedPeersDoNotSurviveNextSnapshot() {
        val empty = decodeStatus("""{"BackendState":"Running","Peer":{}}""")
        assertTrue(empty.peers.isEmpty())
        assertTrue(empty.addresses.isEmpty())
        assertFalse(empty.exitNode)
    }

    @Test fun missingFlagsAreNeverReportedAsOff() {
        val flags = decodeFlags("""{"CorpDNS":true,"RouteAll":false,"ShieldsUp":"invalid"}""")
        assertEquals(true, flags.dns)
        assertEquals(false, flags.routes)
        assertNull(flags.shields)
        assertNull(flags.ssh)
    }
}
