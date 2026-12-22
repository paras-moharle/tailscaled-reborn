package com.paras.tailbridge

import org.junit.Assert.*
import org.junit.Test

class GroupOneTest {
    private val account=Enrollment("self",7,"network","stable")
    private val peer=Peer("id","phone","100.70.0.1",true,"android",true,false)
    private val status=Snapshot("Running","local",listOf(peer),emptyList(),"",false,enrollment=account)

    @Test fun pickerRechecksIdentityAndConsumesOnlyOnce() {
        val target=Recipient(account,peer.id)
        val token=DeviceChoice.offer(target)
        assertNull(DeviceChoice.take("unknown",status))
        assertEquals(target,DeviceChoice.take(token,status))
        assertNull(DeviceChoice.take(token,status))
        for (changed in listOf(status.copy(state="Stopped"),status.copy(enrollment=account.copy(userId=8)),
            status.copy(enrollment=account.copy(stableTailnetId="other")),status.copy(peers=listOf(peer.copy(online=false))))) {
            val stale=DeviceChoice.offer(target)
            assertNull(DeviceChoice.take(stale,changed))
            assertNull(DeviceChoice.take(stale,status))
            assertNull(changed.resolve(target))
        }
    }

    @Test fun waitIsLocalAndBounded() {
        assertFalse(recentHandoff(0,1))
        assertFalse(recentHandoff(200,199))
        assertTrue(recentHandoff(200,600199))
        assertFalse(recentHandoff(200,600200))
        assertEquals("Authorization expired",status.copy(expired=true).connectionLabel())
    }

    @Test fun moduleAndPeerProjection() {
        val s=decodeStatus("""{"Contract":1,"Owner":"root-module","Features":"peer-check-v1 session-v2","BackendState":"Running",
            "Peer":{"p":{"ID":"p","HostName":"one","Online":false,"LastSeen":"2026-01-02T00:00:00Z","TailscaleIPs":["100.80.0.1","fd7a::1"]}}}""")
        assertTrue("session-v2" in s.features.orEmpty())
        assertNotNull(s.peers.matching("fd7a::1",false).single().lastSeen)
        assertTrue(s.peers.matching("fd7a::1",true).isEmpty())
        val legacy=s.copy(features=null)
        assertTrue(needCapabilities(true,false,legacy,null))
        assertFalse(needCapabilities(true,true,legacy,null))
        assertFalse(needCapabilities(true,false,legacy,emptySet()))
        assertFalse(needCapabilities(false,false,null,null))
        assertEquals(0,List(1000){needCapabilities(true,false,s,null)}.count { it })
        val error=runCatching {decodeStatus("""{"Contract":2}""")}.exceptionOrNull() as StatusFailure
        assertEquals(ReadFailure.INCOMPATIBLE,error.reason)
        assertFalse(error.reason.canQueryController)
    }

    @Test fun rootFailureNeverEnablesUnauthenticatedControls() {
        for((exit,expected) in mapOf(40 to ReadFailure.ROOT,41 to ReadFailure.MODULE,42 to ReadFailure.DAEMON,
            43 to ReadFailure.DISABLED,45 to ReadFailure.STOPPED))assertEquals(expected,statusFailure(exit,false))
        assertEquals(ReadFailure.TIMEOUT,statusFailure(0,true))
        assertTrue(statusFailure(124,false).requiresRootRetry())
        assertTrue(statusFailure(40,false).requiresRootRetry())
        assertFalse(statusFailure(0,false).requiresRootRetry())
        assertFalse(statusFailure(45,false).requiresRootRetry())
        assertFalse(ReadFailure.NO_SU.canQueryController)
        assertFalse(ReadFailure.ROOT.canQueryController)
    }
}
