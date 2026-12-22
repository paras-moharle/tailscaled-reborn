package com.paras.tailbridge

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AdminTest {
    @Test fun identitiesAndReadback() {
        val rev = "a".repeat(64)
        val data = """{"Contract":1,"Revision":"$rev","Current":{"ID":"aa01","NodeID":"node"},"Accounts":[{"Name":"same","ID":"aa01"},{"Name":"same","ID":"aa02"}],"Server":"","Hostname":"phone","Exit":"peer","Routes":["10.0.0.0/8","fd00::/64"],"LAN":true,"Offering":false}"""
        val result = decodeAdmin(data)
        assertEquals("aa02", result.accounts.last().id)
        assertEquals("10.0.0.0/8, fd00::/64", result.routes)
        assertTrue(runCatching { decodeAdmin(data.replace("aa02","aa01")) }.isFailure)
        val op = Control.Admin(rev, AdminAction.SWITCH, "aa02", "same")
        assertEquals("admin-v1", op.argument)
        assertEquals("aa02", op.payload().getString("Value"))
        assertEquals(rev, op.payload().getString("Revision"))
        val reply = JSONObject("""{"Contract":1,"Verified":true,"Action":"switch"}""")
        assertTrue(op.verified(reply))
        assertFalse(op.verified(reply.put("Action","exit")))
        assertFalse(op.verified(reply.put("Action","switch").put("Verified",false)))
    }

    @Test fun scopedDnsReport() {
        val raw = """{"Contract":1,"Node":"n","MagicDNS":true,"Name":"phone.lab.invalid","Search":["lab.invalid"],"Split":{"lab.invalid":[]},"Global":["NextDNS"]}"""
        assertTrue(decodeResolvers(raw,"n").description.contains("Built-in resolver"))
        assertTrue(runCatching { decodeResolvers(raw,"other") }.isFailure)
        val ip = java.net.InetAddress.getByName("100.64.0.1")
        val v6 = java.net.InetAddress.getByName("fd00::1")
        assertEquals("Android · IPv4 matched · IPv6 no answer",resolutionResult(listOf(ip,v6),listOf(ip)))
        assertTrue(resolutionResult(listOf(ip),listOf(java.net.InetAddress.getByName("100.64.0.2"))).contains("unexpected address"))
    }
}
