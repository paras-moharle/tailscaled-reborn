package com.paras.tailbridge

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AdbTest {
    private val scope = "a".repeat(64)
    @Test fun fixedCommands() {
        assertEquals("session $scope", AdbAction.SESSION.argument(scope))
        assertEquals("boot $scope", AdbAction.BOOT.argument(scope))
        assertEquals("off", AdbAction.OFF.argument(""))
        assertTrue(runCatching { AdbAction.BOOT.argument("; exit") }.isFailure)
        assertEquals("Network", CommandHelp("reborn adb boot", "").category)
    }
    @Test fun verifiedCommandOnly() {
        val j = JSONObject("""{"Contract":1,"Configured":true,"Enabled":true,"Persistent":false,"Eligible":true,"Cleanup":false,"Scope":"$scope","Reason":"test","Command":"adb connect [fd7a:115c:a1e0::1]:5555"}""")
        assertTrue(parseAdb(j).enabled)
        assertTrue(runCatching { parseAdb(j.put("Command","adb connect 1.2.3.4:5555; exit")) }.isFailure)
        assertTrue(runCatching { parseAdb(j.put("Command","adb connect 100.64.0.1:5555").put("Eligible",false)) }.isFailure)
    }
}
