package com.paras.tailbridge

import org.junit.Assert.*
import org.junit.Test

class SenderTest {
    @Test fun onlyInstalledDebugLibraryIsEligible() {
        val dir = "/data/app/~~a_b==/com.tailbridge.dev-1_C==/lib/arm64"
        assertEquals("$dir/librebornsend.so", devSenderPath(true, dir))
        assertNull(devSenderPath(false, dir))
        for (bad in listOf(dir.replace(".dev", ""), dir.replace("1_C", "../x"),
            dir.replace("1_C", "'; echo"), dir.replace("/data/app", "/sdcard"), "$dir\n")) {
            assertNull(devSenderPath(true, bad))
        }
    }
}
