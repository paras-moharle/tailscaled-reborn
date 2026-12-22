package com.paras.tailbridge

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UpdatesTest {
    @Test fun interruptedGenerationNeverOffersStaleApproval() {
        val local=JSONObject().put("ok",true).put("contract",1).put("trusted",true)
            .put("active","1".repeat(64)).put("rollback","2".repeat(64))
        for (key in listOf("paused","recovery")) {
            assertTrue(review(local.put(key,true),JSONObject()).actions.isEmpty())
            local.remove(key)
        }
        assertTrue(updateOutcome("storage").contains("storage"))
        assertTrue(updateOutcome("restored-awaiting-start").contains("health"))
    }
    @Test fun revisionsAndRecovery() {
        val value = JSONObject().put("version","1.106.7").put("patch",2)
        assertEquals("1.106.7 r2", generation(value))
        assertNull(generation(value.put("version","1.106.7?redirect")))
        val local = JSONObject().put("contract",1).put("ok",true).put("trusted",true)
            .put("active","1".repeat(64)).put("rollback","")
        for (result in listOf("expired","state-review-required","quarantined","paused","cancelled")) {
            val review = review(local.put("last",JSONObject().put("result",result)),null)
            assertTrue(review.actions.isEmpty())
            assertFalse(review.message.contains("No fresh"))
        }
    }

    @Test fun offlineNeverOffersCachedInstall() {
        val data = JSONObject().put("contract", 1).put("ok", true).put("active", "1".repeat(64))
            .put("rollback", "").put("trusted", true).put("last", JSONObject().put("result", "offline"))
        val state = review(data, null)
        assertTrue(state.message.contains("internet"))
        assertTrue(state.actions.isEmpty())
        data.put("policy", JSONObject().put("mode", "notify").put("hours", 12))
        assertEquals("notify" to 12, policyOf(data))
        data.getJSONObject("policy").put("hours", 0)
        assertTrue(runCatching { policyOf(data) }.isFailure)
    }

    @Test fun reviewAndConfirm() {
        val a = "1".repeat(64)
        val b = "2".repeat(64)
        val local = JSONObject().put("contract", 1).put("ok", true).put("active", a)
            .put("rollback", "").put("trusted", false)
        assertTrue(review(local, null).actions.isEmpty())
        local.put("rollback", b).put("trusted", true)
        assertEquals("update confirm-rollback", review(local, null).actions.single().argument)
        val remote = JSONObject().put("contract", 1).put("ok", true).put("active", a).put("target", "3".repeat(64))
            .put("source", "tuf").put("latest", "1.104.7").put("available", true).put("quarantined", false)
        val op = review(local, remote).actions.first()
        assertEquals("update confirm-apply", op.argument)
        assertFalse(op.verified(JSONObject().put("ok", true)))
        assertEquals(1, review(local, remote.put("quarantined", true)).actions.size)
        assertTrue(runCatching { review(local, remote.put("active", b)) }.isFailure)
        val result = JSONObject().put("ok", true).put("contract", 1).put("updated", true).put("active", b)
        assertFalse(op.verified(result))
        assertTrue(op.verified(result.put("active", op.target)))
    }
}

class PolicyReadbackTest {
    @org.junit.Test fun rejectSupersededPolicy() {
        fun observed(hours: Int) = org.json.JSONObject().put("policy",
            org.json.JSONObject().put("mode","notify").put("hours",hours))
        check(policyStillCurrent(observed(24), observed(24)))
        check(!policyStillCurrent(null, observed(24)))
        check(!policyStillCurrent(observed(24), observed(48)))
    }
}
