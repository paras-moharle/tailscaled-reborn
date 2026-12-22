package com.paras.tailbridge

import org.junit.Assert.*
import org.junit.Test

class GuideTest {
    @Test fun daemonReportIsDistinctFromVerifiedGeneration() {
        val version = "1.106.7-td2641f8fb-reborn.r8"
        assertEquals("Daemon reports · 1.106.7 r8", engineStatus(null, version))
        assertEquals("Engine stopped", engineStatus(org.json.JSONObject().put("paused", true), version))
        assertEquals("Running version unavailable", engineStatus(null, "$version secret"))
    }

    @Test fun driveGuidanceNeedsExplicitEvidence() {
        val status = org.json.JSONObject().put("access", false)
        assertTrue(driveAdvice(status).contains("drive:access"))
        assertTrue(driveAdvice(status.put("native", false)).contains("kernel tunnel"))
        assertFalse(driveAdvice(null).contains("drive:access"))
    }

    @Test fun authorizationFailureRequiresManualRetry() {
        for (exit in listOf(1, 40, 41, 43, 127)) assertFalse(statusFailure(exit, false).canQueryController)
        assertEquals(ReadFailure.TIMEOUT, statusFailure(0, true))
        assertFalse(statusFailure(42, true).canQueryController)
        assertTrue(statusFailure(45, false).canQueryController)
        assertTrue(statusFailure(42, false).canQueryController)
        assertNull(statusFailure(0, false))
    }

    @Test fun multilineGuidePreservesParametersAndOmitsProse() {
        val entries = commands("reborn admin ACTION VALUE  switch ID\n   or remove ID\nreborn update policy manual|notify|automatic HOURS  set interval\nFor native options")
        assertEquals(2, entries.size)
        assertEquals("switch ID or remove ID", entries.first().description)
        assertEquals("Updates", entries.last().category)
        assertTrue(entries.last().syntax.endsWith(" HOURS"))
    }
}

class DiagnosticPreviewTest {
    @Test fun healthyDaemonDoesNotHideFailedPublication() {
        val data = org.json.JSONObject().put("owned", true).put("api", true)
            .put("lastSweep", "storage").put("private", "synthetic-secret")
        val summary = diagnosticSummary(data)
        assertTrue(summary.contains("Service responding"))
        assertTrue(summary.contains("receiving folder"))
        assertFalse(summary.contains("synthetic-secret"))
        assertFalse(diagnosticSummary(data.put("lastSweep", "published")).contains("could not"))
    }

    @Test fun rejectsFreeTextAndKeepsProcessSeparateFromApi() {
        val report = diagnosticPreview(org.json.JSONObject().put("owned", true).put("api", false)
            .put("state", "Running private").put("online", "private").put("extra", "private").put("recovery", "exhausted").put("lastSweep", "partial").put("consecutiveFailuresCapped", 6))
        assertFalse(report.contains("private"))
        assertTrue(report.contains("Owned daemon · Yes"))
        assertTrue(report.contains("LocalAPI responsive · No"))
        assertTrue(report.contains("Recovery · exhausted"))
        assertTrue(report.contains("Some files pending"))
        assertTrue(report.contains("Consecutive inbox failures · 6+"))
    }
}

class ModuleGuideTest {
    @Test fun safeCopiesAreConcreteDocumentedInspections() {
        val source = java.io.File("../tailscale/scripts/reborn").readText()
        val help = commands(source.substringBefore("\nUSAGE\n"))
        assertTrue(help.size >= 35)
        val examples = help.mapNotNull { it.example }.distinct()
        assertTrue(examples.containsAll(listOf("reborn update status", "reborn companion status", "reborn doctor")))
        examples.forEach { assertTrue(it.matches(Regex("reborn [a-z]+( [a-z]+)?"))) }
    }

    @Test fun componentPreviewRejectsUntrustedStrings() {
        val data = org.json.JSONObject().put("owned", true).put("api", true)
            .put("module","v1.2.3").put("engine","1.106.7-td2641f8fb-reborn.r2")
        assertTrue(diagnosticPreview(data).contains("reborn.r2"))
        data.put("module","v1.2.3/private").put("engine","1.106.7 private")
            .put("update",org.json.JSONObject().put("result","private"))
        assertFalse(diagnosticPreview(data).contains("private"))
    }
}

class AccessObservationTest {
    @Test fun noAutomaticRetryOnSkippedOrDeniedRoot() {
        for (failure in listOf(ReadFailure.SKIPPED, ReadFailure.ROOT, ReadFailure.NO_SU, ReadFailure.TIMEOUT))
            assertFalse(failure.canQueryController)
        assertEquals(4, setOf(networkObservation(false,false,false),networkObservation(true,true,false),
            networkObservation(true,false,false),networkObservation(true,false,true)).size)
    }
}
