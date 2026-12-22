package com.paras.tailbridge

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import javax.crypto.KeyGenerator

class DnsOwnershipTest {
    private val account=Enrollment("self",7,"demo","tn123")
    private val origin="https://controlplane.tailscale.com"
    private fun policy()=configuration(JSONObject("""{
        "nameservers":[{"address":"1.1.1.1","useWithExitNode":true}],
        "preferences":{"overrideLocalDNS":true,"magicDNS":true},
        "splitDNS":{"lab.test":[{"address":"fd00::53","useWithExitNode":true}],"untouched.test":null},
        "searchPaths":["lab.test"]}"""))

    @Test fun fallbackIsNotActiveAndOnlyScopedFilesAreEligible() {
        val result=profileComparison(JSONObject("""{"NextDNSMatch":false,"NextDNSFallback":true}"""))
        assertTrue(result.contains("fallback"))
        val name="tailbridge.dns.v2."+dnsScope(account,origin)
        assertTrue(scopedDnsFile(name+".bak"))
        assertFalse(scopedDnsFile(name+".other"))
        assertFalse(scopedDnsFile("user-file"))
        assertEquals("v1",legacyEnvelope("v1:iv:body").first())
        for(invalid in listOf(null,"plaintext","v1::empty","v2:iv:body")) assertTrue(runCatching{legacyEnvelope(invalid)}.isFailure)
    }

    @Test fun syntheticCredentialIsolation() {
        val key=KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val id=dnsScope(account,origin)
        val token="fixture-only".toByteArray()
        val sealed=sealDns(key,id,token,true)
        assertArrayEquals(token,sealDns(key,id,sealed,false))
        val scopes=listOf(dnsScope(account.copy(userId=8),origin),dnsScope(account.copy(selfId="other"),origin),
            dnsScope(account.copy(stableTailnetId="other"),origin),dnsScope(account,"https://login.tailscale.com"))
        for(s in scopes) assertTrue(runCatching{sealDns(key,s,sealed,false)}.isFailure)
        sealed[13]=(sealed[13].toInt() xor 1).toByte()
        assertTrue(runCatching{sealDns(key,id,sealed,false)}.isFailure)
        assertTrue(runCatching{dnsScope(account,"https://head.example")}.isFailure)
        assertTrue(dnsDenial(401).contains("revoked"))
        assertTrue(dnsDenial(403).contains("permission"))
    }

    @Test fun preservesExitMetadataAndSplitRules(){
        val c=policy()
        val result=proposed(c,DnsSetting.GLOBAL,"9.9.9.9, 1.1.1.1")
        assertTrue(result.getJSONArray("nameservers").getJSONObject(1).getBoolean("useWithExitNode"))
        assertEquals(canonicalDns(c.get("splitDNS")),canonicalDns(result.get("splitDNS")))
        val split=proposed(c,DnsSetting.SPLIT,"lab.test = fd00::53, 192.0.2.1")
        assertTrue(split.getJSONObject("splitDNS").has("untouched.test"))
        assertTrue(split.getJSONObject("splitDNS").getJSONArray("lab.test").getJSONObject(0).getBoolean("useWithExitNode"))
        assertEquals("false",section(proposed(c,DnsSetting.MAGIC,"false"),DnsSetting.MAGIC))
        assertTrue(runCatching{proposed(c,DnsSetting.GLOBAL,"")}.isFailure)
        assertEquals("",section(proposed(proposed(c,DnsSetting.OVERRIDE,"false"),DnsSetting.GLOBAL,""),DnsSetting.GLOBAL))
        for(bad in listOf("::1","0.0.0.0","100.100.100.100","https://dns.invalid/query","fd00::1,fd00:0::1"))
            assertTrue(bad,runCatching{proposed(c,DnsSetting.GLOBAL,bad)}.isFailure)
        assertTrue(runCatching{proposed(c,DnsSetting.SEARCH,"Lab.test.,lab.test")}.isFailure)
        for(value in dnsPresets.values) proposed(c,DnsSetting.GLOBAL,value)
    }

    @Test fun concurrentEditsOfflineAndLostAccount()=runBlocking {
        val c=policy()
        val desired=proposed(c,DnsSetting.SEARCH,"private.example")
        var writes=0
        var guards=0
        val changed=proposed(c,DnsSetting.MAGIC,"false")
        assertTrue(runCatching{commitConfiguration(c,desired,{}){if(it!=null)writes++;changed}}.isFailure)
        assertTrue(runCatching{commitConfiguration(c,desired,{check(++guards<2)}){if(it!=null)writes++;c}}.isFailure)
        assertTrue(runCatching{commitConfiguration(c,desired,{}){throw java.io.IOException()}}.isFailure)
        assertEquals(0,writes)
        assertTrue(runCatching{commitConfiguration(c,desired,{}){if(it!=null)writes++;c}}.isFailure)
        assertEquals(1,writes)
        var live=c
        val readback=commitConfiguration(c,desired,{}){if(it!=null)live=it;live}
        assertEquals(canonicalDns(desired),canonicalDns(readback))
    }

    @Test fun adguardPrivateDnsAndUnknownObservations() {
        assertTrue(dnsOwner(true,false,listOf("10.0.0.1")).contains("unverified"))
        assertTrue(dnsOwner(true,null,emptyList()).contains("unknown"))
        assertTrue(dnsOwner(true,true,emptyList()).contains("unknown"))
        assertTrue(dnsOwner(true,true,listOf("100.100.100.100")).contains("conflicts"))
        assertTrue(dnsOwner(false,true,emptyList()).contains("Private DNS"))
        assertTrue(dnsOwner(null,null,emptyList()).contains("unknown"))
        assertTrue(dnsOwner(false,false,listOf("192.0.2.1")).contains("likely"))
        for(v in listOf("C3A884","https://dns.nextdns.io/c3a884","2a07:a8c1::c3:a884"))assertEquals("c3a884",nextCode(v))
        for(v in listOf("zzzzzz","2a07:a8c0:1::c3:a884","https://dns.nextdns.io/c3a884?q"))assertNull(nextCode(v))
    }
}
