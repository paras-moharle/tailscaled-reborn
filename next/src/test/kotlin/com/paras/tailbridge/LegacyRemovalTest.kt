package com.paras.tailbridge

import org.junit.Test

class LegacyRemovalTest {
    @Test fun cleanInstallOrUnrecognizedPackageSkipsRemoval() {
        check(!historicalSignerMatches(null))
        check(!historicalSignerMatches("00".repeat(32)))
        check(historicalSignerMatches(OLD_SIGNER))
        check(!canReviewLegacy("com.tailbridge", null, false))
    }

    @Test fun onlyVerifiedProductionSetup() {
        val ready = Snapshot("Running", "host", emptyList(), emptyList(), "", false,
            owner = BackendOwner.ROOT_MODULE, integrated = true,
            enrollment = Enrollment("self", 1L, "test", "team"))
        check(canReviewLegacy("com.tailbridge", ready, false))
        check(!canReviewLegacy("com.tailbridge.dev", ready, false))
        check(!canReviewLegacy("com.tailbridge", ready, true))
        for (s in listOf(null, ready.copy(owner = BackendOwner.UNKNOWN), ready.copy(enrollment = null),
            ready.copy(state = "NeedsLogin"), ready.copy(expired = true), ready.copy(integrated = false))) {
            check(!canReviewLegacy("com.tailbridge", s, false))
        }
    }
}
