package com.paras.tailbridge

import org.junit.Assert.*
import org.junit.Test

class MigrationTest {
    @Test fun settingsPrecedence() {
        for (mode in 0..2) assertEquals(mode, preferredMode(null, mode))
        assertEquals(1, preferredMode(1, 2))
        assertEquals(2, preferredMode(-1, 2))
        assertEquals(0, preferredMode("1", 4))
    }

    @Test fun storageScope() {
        val base = "/storage/emulated/0"
        assertEquals("$base/Download/Tailscale", localFolder("", base)?.path)
        val dir = requireNotNull(localFolder("", base))
        assertTrue(matchesReceiveTree("primary:Download/Tailscale", dir, base))
        assertFalse(matchesReceiveTree("primary:Download/Other", dir, base))
        assertFalse(matchesReceiveTree("primary:Download/../Download/Tailscale", dir, base))
        assertFalse(matchesReceiveTree("1234-ABCD:Download/Tailscale", dir, base))
        assertNotNull(localFolder("/storage/1234-ABCD/Downloads", base))
        for (path in listOf(base, "$base/../1/other", "/data/adb/tailscale", "/storage/emulated/10/other"))
            assertNull(localFolder(path, base))
        assertTrue(localName("Holiday .. 旅行.jpg"))
        for (bad in listOf("", ".", "..", "x/y", "../y", "x\\y", LOCAL_ROOT, "a\u0000b", "ä".repeat(128)))
            assertFalse(localName(bad))
    }
}
