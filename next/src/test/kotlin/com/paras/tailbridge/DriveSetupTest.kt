package com.paras.tailbridge

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DriveSetupTest {
    private val phone="100.70.0.1"
    private val pc="100.70.0.2"
    private val email="alex@example.org"
    @Test fun narrowPolicy() {
        val d=driveDraft(phone,pc,email,email,"test")
        val ref=JSONObject(d.reference)
        assertEquals(2,ref.length())
        assertEquals(1,ref.getJSONArray("nodeAttrs").length())
        assertEquals(2,JSONObject(d.attributes).getJSONArray("attr").length())
        val grant=JSONObject(d.grant)
        assertEquals(phone,grant.getJSONArray("src").getString(0))
        assertEquals(pc,grant.getJSONArray("dst").getString(0))
        val rule=grant.getJSONObject("app").getJSONArray("tailscale.com/cap/drive").getJSONObject(0)
        assertEquals("test",rule.getJSONArray("shares").getString(0))
        assertEquals("ro",rule.getString("access"))
        assertFalse(d.reference.contains("*"))
        assertEquals(1,Regex("\"grants\"").findAll(d.reference).count())
        assertEquals(1,Regex("\"nodeAttrs\"").findAll(d.reference).count())
    }
    @Test fun distinctHostsAndOptIn() {
        val d=driveDraft(phone,pc,email,"tag:docs","photos (2)",true)
        val attrs=JSONObject(d.reference).getJSONArray("nodeAttrs")
        assertEquals(2,attrs.length())
        assertEquals("drive:share",attrs.getJSONObject(1).getJSONArray("attr").getString(0))
        assertTrue(d.grant.contains("\"rw\""))
    }
    @Test fun rejectUnverifiedInputs() {
        for(s in listOf("*","autogroup:member",pc,"group:*","admin","tag:x\n","foo@example.org\""))
            assertFalse(driveSelector(s))
        for(name in listOf("","..","*"," A","foo/bar","a'b","a\nb","one;two","TEST","a".repeat(65)))
            assertFalse(shareLabel(name))
        for(ip in listOf("127.0.0.1","100.63.1.1","100.128.1.1","100.80.0.256","100.070.0.1","*"))
            assertNull(driveIPv4(listOf(ip)))
        assertNull(driveIPv4(listOf(phone,pc)))
        assertTrue(runCatching{driveDraft(pc,pc,email,email,"test")}.isFailure)
    }
    @Test fun quoteLiteralPaths() {
        val path="/home/demo/One's \$HOME; touch X"
        assertEquals("tailscale drive share 'test' '/home/demo/One'\\''s \$HOME; touch X'",shareCommand("test",path))
        for(p in listOf("/","foo","-x","/a/../b","/dev\n/","/a\u0000b"))
            assertTrue(runCatching{shareCommand("test",p)}.isFailure)
    }
    @Test fun platformAndFailureGuidance() {
        assertEquals("macOS",setupPlatform("Darwin"))
        assertEquals("",setupPlatform("unknown"))
        assertTrue(driveAdvice(JSONObject().put("access",false)).contains("administrator"))
        assertFalse(driveAdvice(null).contains("enabled"))
        assertTrue(driveAdvice(JSONObject().put("running",false)).contains("Connect"))
    }
}
