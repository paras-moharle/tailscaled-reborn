package com.paras.tailbridge

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ControlTest {
    @Test fun sessionHandoffAndLogout() {
        val link = "https://example.invalid/login"
        val reply = JSONObject().put("ok", true).put("url", link)
        assertEquals(link, loginLink(reply))
        for (bad in listOf("http://example.invalid/a", "https://x@y/a", "javascript:bad", "https://x/a#b"))
            assertTrue(runCatching { loginLink(reply.put("url", bad)) }.isFailure)
        val op = Control.Logout(Enrollment("test", 1, "example", "t"))
        assertFalse(op.verified(reply))
        assertFalse(op.verified(reply.put("state", "Running")))
        assertTrue(op.verified(reply.put("state", "NeedsLogin")))
        assertFalse(op.verified(reply.put("ok", false)))
    }

    @Test fun dnsChecksRejectMissingAndUnknownResults() {
        val data = JSONObject().put("Contract", 1).put("IPv4", "matched")
        assertTrue(runCatching { dnsReport(data.toString()) }.isFailure)
        assertTrue(runCatching { dnsReport(data.put("IPv6", "unknown").toString()) }.isFailure)
        assertTrue(dnsReport(data.put("IPv6", "mismatch").toString()).contains("IPv6 unexpected address"))
    }

    @Test fun routingFlagsAreOptionalAndStrict() {
        val flags = decodeFlags("""{"dns":false,"snat":true,"offerexit":false}""")
        assertEquals(true, Policy.SNAT.read(flags))
        assertEquals(false, Policy.OFFER_EXIT.read(flags))
        assertNull(Policy.SNAT.read(decodeFlags("""{"dns":true,"snat":"true"}""")))
        assertNull(Policy.OFFER_EXIT.read(decodeFlags("""{"CorpDNS":false}""")))
    }

    @Test fun policiesRequireExactBooleanReadback() {
        for (p in Policy.entries) for (value in listOf(true, false)) {
            val operation = Control.Change(p, value)
            assertTrue(operation.verified(JSONObject().put(p.key, value)))
            for (bad in listOf(!value, value.toString(), 1, JSONObject.NULL)) {
                assertFalse(operation.verified(JSONObject().put(p.key, bad)))
            }
            assertFalse(operation.verified(JSONObject()))
        }
    }
    @Test fun processAndApiAndIntentMustAgree() {
        for (op in LifecycleAction.entries) for (api in listOf(true,false))
            for (owned in listOf(true,false)) for (wanted in listOf("unknown","running","stopped")) {
                val response = JSONObject().put("api",api).put("owned",owned).put("wanted",wanted)
                val expected = if (op == LifecycleAction.STOP) !owned && !api && wanted == "stopped"
                    else owned && api && wanted == "running"
                assertEquals(expected, Control.Service(op).verified(response))
            }
    }
}
