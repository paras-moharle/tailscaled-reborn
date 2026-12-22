package com.paras.tailbridge

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal enum class Policy(val key: String, val title: String, val warning: String) {
    DNS("dns", "Use Tailscale DNS", "Changes the daemon DNS preference. Android resolver behavior can vary."),
    ROUTES("routes", "Accept routes", "Routes from other devices can change how network traffic reaches subnets."),
    SHIELDS("shields", "Shields up", "Enabling this blocks incoming connections. Disabling it restores access under tailnet policy."),
    SNAT("snat", "Source NAT for subnet routes", "Turning this off requires return routes on your network. Exit node traffic may fail without source NAT."),
    OFFER_EXIT("offerexit", "Offer this device as an exit node", "Other devices may route internet traffic through this phone. Check source NAT, forwarding and administrator approval."),
    SSH("ssh", "Tailscale SSH", "Enabling this starts an SSH server subject to tailnet policy. Disabling it can interrupt remote access.");

    fun read(flags: NetworkFlags) = when (this) {
        DNS -> flags.dns
        ROUTES -> flags.routes
        SHIELDS -> flags.shields
        SSH -> flags.ssh
        SNAT -> flags.snat
        OFFER_EXIT -> flags.offerExit
    }
}

internal enum class LifecycleAction(val argument: String, val title: String) {
    START("start", "Start"), STOP("stop", "Stop"), RESTART("restart", "Restart")
}

// Every command is built exclusively from fixed enum literals and booleans.
internal sealed class Control(val argument: String, val title: String, val warning: String) {
    abstract fun verified(result: JSONObject): Boolean

    class Admin(val revision: String, val action: AdminAction, val value: String, label: String) : Control(
        "admin-v1", action.label, label + "\n\n" + when (action) {
            AdminAction.CONNECTION -> "This changes the connection preference without removing your account. Check Home for the actual status."
            AdminAction.REMOVE -> "This deletes the saved local profile. You will need to sign in again to use it."
            AdminAction.ADD, AdminAction.SWITCH -> "This changes the active account and interrupts connections. Saved accounts remain available."
            AdminAction.DNS_POLICY -> "Changes only this profile’s DNS acceptance and policy record. Check Android and your VPN separately. No VPN or Private DNS settings will be changed."
            AdminAction.SHIELDS -> Policy.SHIELDS.warning
            AdminAction.SSH -> Policy.SSH.warning
            AdminAction.ACCEPT -> Policy.ROUTES.warning
            AdminAction.SNAT -> Policy.SNAT.warning
            AdminAction.OFFER -> Policy.OFFER_EXIT.warning
            AdminAction.ROUTES -> "Review which networks to share. Forwarding and tailnet approval may also be required."
            AdminAction.EXIT, AdminAction.LAN -> "This changes how your traffic reaches the internet or local devices."
            AdminAction.HOSTNAME -> "The name visible to other devices may change."
        }
    ) {
        fun payload() = JSONObject().put("Revision", revision).put("Action", action.key).put("Value", value)
        override fun verified(result: JSONObject) = result.opt("Contract") == 1 &&
            result.opt("Verified") == true && result.opt("Action") == action.key
    }

    class Change(val policy: Policy, val enable: Boolean) : Control(
        "network ${policy.key} " + if (enable) "on" else "off",
        policy.title + if (enable) " · On" else " · Off", policy.warning
    ) {
        override fun verified(result: JSONObject) = result.opt(policy.key) == enable
    }

    class Activate(val active: String, val target: String, rollback: Boolean, version: String = "") : Control(
        if (rollback) "update confirm-rollback" else "update confirm-apply",
        if (rollback) "Restore previous daemon" else "Install daemon $version",
        "The daemon will restart. Active transfers defer activation. Confirm build ${target.take(12)}."
    ) {
        init { require(active.matches(digestPattern) && target.matches(digestPattern) && target != active) }
        override fun verified(result: JSONObject) = result.opt("contract") == 1 && result.opt("ok") == true &&
            result.opt("updated") == true && result.opt("active") == target
    }

    class Logout(val enrollment: Enrollment) : Control(
        "session-v1 logout", "Sign out", "Disconnect this device from the current account. You will need to sign in again."
    ) {
        override fun verified(result: JSONObject) = result.opt("ok") == true && result.opt("state") == "NeedsLogin"
    }

    class Service(val action: LifecycleAction) : Control(
        action.argument, "${action.title} daemon",
        if (action == LifecycleAction.START) "Start the existing module daemon with its saved configuration."
        else "This can interrupt transfers and remote sessions."
    ) {
        override fun verified(result: JSONObject): Boolean {
            val expected = action != LifecycleAction.STOP
            return result.opt("api") == expected && result.opt("owned") == expected &&
                result.opt("wanted") == if (expected) "running" else "stopped"
        }
    }
}

internal suspend fun applyControl(op: Control): String = withContext(Dispatchers.IO) {
    if (!TransferGate.beginControl())
        return@withContext "Finish or cancel the active transfer before changing accounts or routes."
    try { executeControl(op) } finally { TransferGate.endControl() }
}

private fun executeControl(op: Control): String {
    val child = RootBackend.control(op)
    try {
        child.outputStream.use {
            if (op is Control.Admin) it.write(op.payload().toString().toByteArray())
            if (op is Control.Activate) {
                val approval = JSONObject().put("Active", op.active).put("Target", op.target)
                it.write(approval.toString().toByteArray())
            }
            if (op is Control.Logout) {
                val identity = JSONObject().put("ID", op.enrollment.selfId).put("UserID", op.enrollment.userId)
                it.write(identity.toString().toByteArray())
            }
        }
        // The only successful replies are small, sanitized JSON records.
        if (!child.waitFor(if (op is Control.Activate) 450L else 65L, TimeUnit.SECONDS)) return "Timed out. Refresh before retrying."
        return when (child.exitValue()) {
            75 -> "Transfers are active. Wait for them to finish before retrying."
            41 -> "This module lacks the Reborn controller."
            0 -> {
                val reply = child.inputStream.bufferedReader().use { it.readText() }
                if (reply.length <= 2048 && op.verified(JSONObject(reply))) {
                    when {
                        op is Control.Admin && op.action == AdminAction.ADD -> "Server selected. Sign in with the browser."
                        op is Control.Change || op is Control.Admin -> "${op.title} preference confirmed"
                        else -> "${op.title} verified"
                    }
                }
                else "Unexpected state. Refresh before retrying."
            }
            else -> if (op is Control.Admin) {
                val reason = child.inputStream.bufferedReader().use { input ->
                    runCatching { JSONObject(input.readLine().orEmpty()).optString("Error") }.getOrNull()
                }
                when (reason) {
                    "drift" -> "DNS changed or a write was interrupted. Refresh and release the record before choosing another policy."
                    "storage" -> "Cannot save the previous DNS state. Check module storage."
                    "conflict" -> "Clear the selected exit and enable source NAT before offering this device."
                    "invalid" -> "Invalid value. Check the hostname, server or network prefixes."
                    "busy" -> "Transfers are active. Wait until they finish, then retry."
                    "stale" -> "Account or preferences changed. Refresh and review again."
                    "offering" -> "Stop offering this exit before selecting another or disabling source NAT."
                    "unavailable" -> if(op.action==AdminAction.DNS_POLICY) "Check the active profile. Split mode requires MagicDNS or scoped routes without a global override." else "Profile or selected peer unavailable."
                    else -> "Change unconfirmed. Refresh before retrying."
                }
            } else if (op is Control.Activate) {
                val reason = child.inputStream.bufferedReader().use { input ->
                    runCatching { JSONObject(input.readLine().orEmpty()).optString("reason") }.getOrNull()
                }
                updateOutcome(reason?.takeIf { it.isNotBlank() } ?: "unconfirmed")
            } else "Change unconfirmed. Check root access and module status."
        }
    } finally {
        child.destroyForcibly()
    }
}

internal suspend fun controllerFeatures(): Set<String> = withContext(Dispatchers.IO) {
    try {
        val p = RootBackend.capabilities()
        try {
            p.outputStream.close()
            if (p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0)
                p.inputStream.bufferedReader().use { it.readLine().orEmpty().split(" ").toSet() }
            else emptySet()
        } finally { p.destroyForcibly() }
    } catch (_: java.io.IOException) { emptySet() }
}


internal fun loginLink(result: JSONObject): String {
    check(result.opt("ok") == true)
    val raw = result.getString("url")
    val uri = java.net.URI(raw)
    require(raw.length <= 2048 && uri.scheme == "https" && !uri.host.isNullOrEmpty() &&
        uri.userInfo == null && uri.fragment == null && !uri.path.isNullOrEmpty())
    return raw
}

internal suspend fun requestLogin(revision:String,resume:Boolean): String? = withContext(Dispatchers.IO) {
    check(TransferGate.beginControl())
    try { loginRequest(revision,resume) } finally { TransferGate.endControl() }
}

private fun loginRequest(revision:String,resume:Boolean): String? {
    require(digestPattern.matches(revision))
    val process = RootBackend.login(resume)
    try {
        process.outputStream.use { it.write(revision.toByteArray()) }
        check(process.waitFor(40, TimeUnit.SECONDS) && process.exitValue() == 0)
        val reply = process.inputStream.bufferedReader().use { it.readText() }
        check(reply.length <= 4096)
        val json=JSONObject(reply)
        if(json.optBoolean("alreadyLoggedIn") && json.optBoolean("ok")) return null
        return loginLink(json)
    } finally {
        process.destroyForcibly()
    }
}

internal fun recentHandoff(start:Long,now:Long) = start>0 && now>=start && now-start<10*60*1000L

internal suspend fun checkConnection(target: Recipient): String = withContext(Dispatchers.IO) {
    val child=RootBackend.peerCheck()
    try {
        val account=target.enrollment
        child.outputStream.use { it.write(JSONObject().put("Self",account.selfId).put("User",account.userId)
            .put("Tailnet",account.stableTailnetId).put("Peer",target.peerId).toString().toByteArray()) }
        check(child.waitFor(20,TimeUnit.SECONDS) && child.exitValue()==0)
        val result=JSONObject(child.inputStream.bufferedReader().use { it.readLine() })
        val route=result.getString("Path")
        val us=result.getLong("Micros")
        check(result.getString("Peer")==target.peerId && route in setOf("direct","DERP","peer relay","unknown") && us in 0..60000000)
        "Last reply · "+(if(us<1000)"<1" else (us/1000).toString())+" ms · $route"
    } finally { child.destroyForcibly() }
}
