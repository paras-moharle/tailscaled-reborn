package com.paras.tailbridge

import org.junit.Assert.*
import org.junit.Test

class EligibilityTest {
    @Test fun statusRestrictionsSurviveResolution() {
        val account = Enrollment("self", 10, "net", "n")
        for (code in listOf("0","1","2","3","4","5","6","7","8","9","99","null","true")) {
            val s = decodeStatus("""{"BackendState":"Running","Peer":{"a":{"ID":"peer","Online":true,"TaildropTarget":$code}}}""")
                .copy(enrollment=account)
            assertEquals(code == "0" || code == "1", s.resolve(Recipient(account,"peer")) != null)
        }
    }
}
