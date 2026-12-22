package com.paras.tailbridge
import org.json.JSONObject
import org.junit.Test
import org.junit.Assert.*
class ServicePanelTest {
    @Test fun processAndConnectionAreIndependent(){
        val d=JSONObject("""{"owned":true,"api":false,"supervisor":true,"state":"Running"}""")
        assertTrue(serviceSummary(d).contains("unavailable"))
        assertTrue(serviceSummary(d.put("api",true).put("state","NeedsLogin")).contains("sign in"))
        assertTrue(serviceSummary(d.put("recovery","exhausted")).contains("paused"))
        assertTrue(serviceSummary(d.put("wanted","stopped")).contains("still responds"))
        assertTrue(serviceSummary(d.put("api",false).put("owned",false)).contains("Stopped by request"))
    }
}
