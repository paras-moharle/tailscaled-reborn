package com.paras.tailbridge

internal enum class Query(val operation: String) {
    ADB(""),
    DOCTOR(""), LOGS(""),
    DNS_HEALTH(""),
    DRIVE_ACCESS("status --json --peers=false 2>/dev/null | /data/adb/tailscale/bin/jq -c " +
        "'{running:(.BackendState==\"Running\"),native:.TUN,access:(.Self.CapMap | if type==\"object\" then has(\"drive:access\") else null end)}'"),
    STATUS("status --json"),
    VERSION("version"),
    CAPABILITIES("version >/dev/null 2>&1 && timeout 4 /data/adb/tailscale/bin/tailscaled --reborn-capabilities"),
    // Project only non-sensitive booleans inside the privileged process.
    FLAGS("debug prefs 2>/dev/null | /data/adb/tailscale/bin/jq -ce '{CorpDNS,RouteAll,ShieldsUp,RunSSH}'")
}

// Only fixed operations cross this boundary. Callers own stream lifetime and cancellation.
internal object RootBackend {
    private const val CLI = "/data/adb/tailscale/scripts/reborn"

    private fun start(command: String, merge: Boolean = false) =
        ProcessBuilder("/system/bin/su", "-c", command).redirectErrorStream(merge).start()

    fun receive() = start("exec $CLI receive")
    fun receipts(remove: Boolean) = start("exec $CLI " + if (remove) "remove-receipts-v1" else "receipts")
    fun drive() = start("exec $CLI drive-read-v2")
    fun driveCreate() = start("exec $CLI drive-create-v1")
    fun folder(set: Boolean) = start("exec $CLI " + if (set) "folder-if" else "folder")
    fun nextDns() = start("exec $CLI nextdns-v1")
    fun resolvers() = start("exec $CLI resolvers-v1")
    fun inspectNetwork() = start("exec $CLI network-inspect-v1")
    fun admin() = start("exec $CLI admin")
    fun capabilities() = start("exec $CLI capabilities")
    fun peerCheck() = start("exec $CLI peer-check-v1")
    fun login(resume:Boolean) = start("exec $CLI session-v2 " + if(resume)"resume" else "begin")
    fun updatePolicy(mode: String, hours: Int): Process {
        require(mode in listOf("manual", "notify", "automatic") && hours in 24..168)
        return start("exec $CLI policy-if")
    }
    fun followUpdates() = start("exec $CLI update watch")
    fun cancelUpdate(id: String): Process {
        require(id.matches(digestPattern))
        return start("exec $CLI update cancel $id")
    }
    fun update(check: Boolean) = start("exec $CLI update " + if (check) "check" else "inspect")
    fun checkSender(dir: String) = senderCommand(dir)?.let { start("$it --check") }
    fun send(devDir: String?) = start(
        if (devDir == null) "exec /data/adb/tailscale/bin/tailscaled --reborn-send 2>/dev/null"
        else checkNotNull(senderCommand(devDir))
    )

    fun control(op: Control): Process {
        val command = when (op) {
            is Control.Change -> "exec $CLI ${op.argument} 2>/dev/null"
            is Control.Admin, is Control.Activate, is Control.Logout -> "exec $CLI ${op.argument}"
            is Control.Service -> "$CLI ${op.argument} >/dev/null && exec $CLI doctor"
        }
        return start("test -x $CLI || exit 41; $command", merge = true)
    }

    fun query(query: Query, adb: AdbAction = AdbAction.STATUS, scope: String = ""): Process {
        val legacy = "timeout 8 /data/adb/tailscale/bin/tailscale ${query.operation}"
        val operation = when (query) {
            Query.ADB -> "exec $CLI adb " + adb.argument(scope)
            Query.LOGS -> "timeout 8 $CLI logs"
            Query.DOCTOR -> "timeout 8 $CLI doctor"
            Query.DNS_HEALTH -> "exec $CLI dns-health-v1"
            Query.STATUS -> "if [ -x $CLI ]; then timeout 8 $CLI snapshot-v1 2>/dev/null || { case $? in 2) $legacy ;; 124) exit 124 ;; *) false ;; esac; }; else $legacy; fi"
            Query.FLAGS -> "if [ -x $CLI ]; then timeout 8 $CLI network; else $legacy; fi"
            else -> legacy
        }
        return start(
            "test $(id -u) = 0 || exit 40; " +
                "for marker in disable remove; do test ! -e /data/adb/modules/paras-tailscaled/\$marker || exit 43; done; " +
                "test -x /data/adb/tailscale/bin/tailscale || exit 41; " +
                "{ $operation; } || { [ $? != 124 ] || exit 124; grep -qx stopped /data/adb/tailscale/run/daemon.wanted 2>/dev/null && exit 45; exit 42; }", merge = true)
    }
}
