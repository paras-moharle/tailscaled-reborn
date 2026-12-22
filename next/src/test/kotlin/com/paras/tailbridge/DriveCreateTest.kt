package com.paras.tailbridge

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DriveCreateTest {
    @Test fun oneUnambiguousName() {
        for (name in listOf("..",".","a/b","a\\b","%2f","x:","a?b","a#b","trailing.","\n","é".repeat(81))) assertFalse(name,driveLeaf(name))
        assertTrue(driveLeaf("Trip 2026.jpg"))
    }

    @Test fun incompleteProofIsUncertain() {
        val digest="a".repeat(64)
        val reply=JSONObject().put("Bytes",42).put("Digest",digest)
        fun outcome(size:Long=-1,hash:String=digest,state:String="verified") =
            createOutcome(state,true,42,size,hash,reply)
        assertEquals("Verified copy",outcome())
        assertTrue(outcome(43).startsWith("Uncertain"))
        assertTrue(outcome(hash="b".repeat(64)).startsWith("Uncertain"))
        assertTrue(outcome(state="created").startsWith("Uncertain"))
        assertTrue(outcome(state="conflict").contains("conflict"))
        assertTrue(outcome(state="denied").contains("denied"))
        assertTrue(outcome(state="unexpected").startsWith("Uncertain"))
    }
}
