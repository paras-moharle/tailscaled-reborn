package com.paras.tailbridge

import org.junit.Assert.*
import org.junit.Test

class NetworkEvidenceTest {
    @Test fun requestedIsNotEffective() {
        assertTrue(exitReport("a", "", true).contains("unconfirmed"))
        assertTrue(exitReport("a", "b", true).contains("differs"))
        assertTrue(exitReport("a", "a", false).contains("offline"))
        assertTrue(exitReport("a", "a", null).contains("unknown"))
        assertTrue(exitReport("a", "a", true).contains("online"))
    }
    @Test fun revisionAndActionRequired() {
        val op = Control.Admin("a".repeat(64), AdminAction.ACCEPT, "on", "Enable")
        assertEquals("a".repeat(64), op.payload().getString("Revision"))
        val response = org.json.JSONObject("""{"Contract":1,"Verified":true,"Action":"offer"}""")
        assertFalse(op.verified(response))
        assertTrue(op.verified(response.put("Action", "accept")))
    }
}
