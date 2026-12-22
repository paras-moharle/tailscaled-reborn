package com.paras.tailbridge

import org.junit.Assert.*
import org.junit.Test

class CloudDnsTest {
    @Test fun hostedEditingRequiresKnownControlOrigin() {
        check(hostedDnsOrigin("https://controlplane.tailscale.com/"))
        check(!hostedDnsOrigin("https://headscale.example"))
        check(!hostedDnsOrigin("https://login.tailscale.com.example"))
        check(!hostedDnsOrigin(""))
    }

    @Test fun policyFormats() {
        assertEquals("https://dns.nextdns.io/abc123", nameserver("https://dns.nextdns.io/ABC123"))
        for (bad in listOf("https://dns.nextdns.io/", "https://dns.nextdns.io/ABCXYZ",
            "https://user@dns.invalid/path", "http://example.invalid/path", "256.0.0.1", "example.invalid")) {
            assertTrue(runCatching { nameserver(bad) }.isFailure)
        }
        val global = dnsBody(DnsSetting.GLOBAL, "94.140.14.14, 94.140.15.15")
        assertEquals("94.140.14.14, 94.140.15.15", dnsText(DnsSetting.GLOBAL, global))
        val split = dnsBody(DnsSetting.SPLIT, "lab.example = 10.0.0.1\ncompany.example = 10.0.0.2")
        assertEquals(2, split.length())
        assertTrue(runCatching { dnsBody(DnsSetting.SPLIT,"example = 10.0.0.1\nexample = 10.0.0.2") }.isFailure)
        assertEquals("a.test, b.test", dnsText(DnsSetting.SEARCH,dnsBody(DnsSetting.SEARCH,"a.test,b.test")))
        assertEquals("false", dnsText(DnsSetting.MAGIC,dnsBody(DnsSetting.MAGIC,"false")))
        assertFalse(nextDnsStatus("""{"status":"ok","profile":"privatefingerprint"}""").contains("privatefingerprint"))
    }
}
