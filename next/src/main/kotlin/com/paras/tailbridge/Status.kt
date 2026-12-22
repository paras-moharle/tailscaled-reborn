package com.paras.tailbridge

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

enum class TunnelMode { KERNEL, USERSPACE, UNKNOWN }
enum class Authentication { SIGN_IN, MACHINE_APPROVAL, SESSION_ACTIVE, UNKNOWN }
enum class PathState { OFFLINE, IDLE, DIRECT, PEER_RELAY, DERP, UNKNOWN }

// Scoped to this device enrollment. Never use display names or addresses as identity.
data class Enrollment(val selfId: String, val userId: Long, val tailnet: String, val stableTailnetId: String)
data class Recipient(val enrollment: Enrollment, val peerId: String)

data class Peer(val id: String, val name: String, val address: String, val online: Boolean,
                val os: String, val active: Boolean, val exitCapable: Boolean,
                val path: PathState = PathState.UNKNOWN, val taildrop: Int = 0, val addresses: List<String> = listOf(address), val lastSeen: Long? = null) {
    // ipnstate.TaildropTargetStatus, upstream 1.104.7. Older daemons may omit it.
    val sendRestriction: String? get() = when {
        !online || taildrop == 5 -> "Offline"
        taildrop == 0 || taildrop == 1 -> null
        taildrop == 4 -> "Taildrop disabled"
        taildrop == 7 -> "Unsupported system"
        taildrop == 8 -> "No peer API"
        taildrop == 9 -> "Different owner"
        else -> "Taildrop unavailable"
    }
}
enum class BackendOwner { ROOT_MODULE, UNKNOWN }

data class Snapshot(val state: String, val device: String, val peers: List<Peer>,
    val addresses: List<String>, val dnsSuffix: String, val exitNode: Boolean,
    val mode: TunnelMode = TunnelMode.UNKNOWN, val enrollment: Enrollment? = null,
    val healthWarnings: Int? = null, val selfOnline: Boolean? = null, val engineVersion: String? = null, val integrated: Boolean = false,
    val owner: BackendOwner = BackendOwner.UNKNOWN, val features:Set<String>?=null,
    val expired:Boolean=false, val exitId:String="", val exitOnline:Boolean?=null) {
    val authentication get() = when (state) {
        "NeedsLogin" -> Authentication.SIGN_IN
        "NeedsMachineAuth" -> Authentication.MACHINE_APPROVAL
        "Running" -> Authentication.SESSION_ACTIVE
        else -> Authentication.UNKNOWN
    }

    fun recipient(peerId: String): Recipient? {
        if (state != "Running" || enrollment == null || peerId == enrollment.selfId) return null
        return peers.singleOrNull { it.id == peerId }?.let { Recipient(enrollment, it.id) }
    }

    // Call on a freshly read snapshot before dispatch, including retries.
    fun resolve(target: Recipient): Peer? {
        if (recipient(target.peerId) != target) return null
        return peers.singleOrNull { it.id == target.peerId && it.sendRestriction == null }
    }
}

private fun JSONObject.text(key: String) = (opt(key) as? String).orEmpty()

private fun JSONObject.pathState(): PathState = when {
    opt("Online") == false -> PathState.OFFLINE
    opt("Online") != true -> PathState.UNKNOWN
    opt("Active") == false -> PathState.IDLE
    opt("Active") != true -> PathState.UNKNOWN
    text("CurAddr").isNotBlank() -> PathState.DIRECT
    text("PeerRelay").isNotBlank() -> PathState.PEER_RELAY
    text("Relay").isNotBlank() -> PathState.DERP
    else -> PathState.UNKNOWN
}

fun decodeStatus(raw: String): Snapshot {
    val data = JSONObject(raw)
    val integrated = data.has("Contract")
    if(integrated && data.opt("Contract") != 1) throw StatusFailure(ReadFailure.INCOMPATIBLE)
    val state = data.get("BackendState") as? String ?: error("Missing state")
    require(state.isNotBlank())
    val nodes = if (data.isNull("Peer")) JSONObject() else data.getJSONObject("Peer")
    val ids = mutableSetOf<String>()
    val peers = nodes.keys().asSequence().map { key ->
        val node = nodes.getJSONObject(key)
        val id = node.get("ID") as? String ?: error("Missing ID")
        require(id.isNotBlank() && id == id.trim() && ids.add(id))
        val ips=node.optJSONArray("TailscaleIPs")?.let { arr -> List(arr.length()){arr.getString(it)}.distinct() }.orEmpty()
        val ip=ips.firstOrNull().orEmpty()
        val last=node.text("LastSeen").takeIf { node.opt("Online")==false && it.isNotEmpty() && !it.startsWith("0001") }
            ?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }
        Peer(id, node.text("HostName").ifBlank { id }, ip, node.opt("Online") == true,
            node.optString("OS"), node.optBoolean("Active"), node.optBoolean("ExitNodeOption") && !node.optBoolean("Expired"), node.pathState(),
            if (node.has("TaildropTarget")) node.opt("TaildropTarget") as? Int ?: -1 else 0,ips,last)
    }.sortedWith(compareByDescending<Peer> { it.online }.thenBy { it.name }.thenBy { it.id }).toList()
    val self = data.optJSONObject("Self")
    val ips = data.optJSONArray("TailscaleIPs") ?: self?.optJSONArray("TailscaleIPs")
    val addresses = List(ips?.length() ?: 0) { ips!!.getString(it) }
    val network = data.optJSONObject("CurrentTailnet")
    val suffix = network?.text("MagicDNSSuffix").orEmpty().ifBlank { data.text("MagicDNSSuffix") }
    val name = network?.text("Name").orEmpty()
    val localId = self?.text("ID").orEmpty()
    val user = when (val value = self?.opt("UserID")) {
        is Long -> value
        is Int -> value.toLong()
        else -> 0L
    }
    val enrollment = if (localId.isNotBlank() && user > 0 && name.isNotBlank())
        Enrollment(localId, user, name, network?.text("StableID").orEmpty()) else null
    val owner = when {
        !integrated || !data.has("Owner") -> BackendOwner.UNKNOWN
        data.opt("Owner") == "root-module" -> BackendOwner.ROOT_MODULE
        else -> throw StatusFailure(ReadFailure.INCOMPATIBLE)
    }
    val mode = when (data.opt("TUN")) {
        true -> TunnelMode.KERNEL
        false -> TunnelMode.USERSPACE
        else -> TunnelMode.UNKNOWN
    }
    return Snapshot(state, self?.text("HostName").orEmpty(), peers, addresses,
        suffix, data.optJSONObject("ExitNodeStatus") != null, mode, enrollment,
        data.optJSONArray("Health")?.length(), self?.opt("Online") as? Boolean,
        data.text("Version").takeIf { it.matches(Regex("[0-9][0-9a-zA-Z.+_-]{0,79}")) }, integrated, owner,
        if(owner==BackendOwner.ROOT_MODULE) data.text("Features").takeIf { it.isNotBlank() }
            ?.split(" ")?.toSet()?.plus(setOf("network-v1","lifecycle-v1")) else null,
        self?.optBoolean("Expired")==true, data.optJSONObject("ExitNodeStatus")?.optString("ID").orEmpty(),
        data.optJSONObject("ExitNodeStatus")?.opt("Online") as? Boolean)
}

data class NetworkFlags(val dns: Boolean?, val routes: Boolean?, val shields: Boolean?, val ssh: Boolean?,
                        val snat: Boolean? = null, val offerExit: Boolean? = null)

fun decodeFlags(raw: String): NetworkFlags {
    val data = JSONObject(raw)
    if (data.has("dns")) return NetworkFlags(data.opt("dns") as? Boolean, data.opt("routes") as? Boolean,
        data.opt("shields") as? Boolean, data.opt("ssh") as? Boolean,
        data.opt("snat") as? Boolean, data.opt("offerexit") as? Boolean)
    return NetworkFlags(data.opt("CorpDNS") as? Boolean, data.opt("RouteAll") as? Boolean,
        data.opt("ShieldsUp") as? Boolean, data.opt("RunSSH") as? Boolean)
}

internal fun dnsReport(raw: String): String {
    val data = JSONObject(raw)
    require(data.opt("Contract") == 1)
    fun label(key: String) = when (data.opt(key)) {
        "matched" -> "matched"
        "mismatch" -> "unexpected address"
        "no-answer" -> "no answer"
        "failed" -> "failed"
        "unassigned" -> "unassigned"
        "unavailable" -> "unavailable"
        else -> error("Unknown DNS response")
    }
    return "Daemon MagicDNS · IPv4 ${label("IPv4")} · IPv6 ${label("IPv6")}"
}

interface StatusReader {
    suspend fun dnsHealth(): String
    suspend fun networkFlags(): NetworkFlags
    suspend fun read(): Snapshot
    suspend fun version(): String
}

enum class ReadFailure(val guidance: String) {
    SKIPPED("Root has not been checked. Check access to manage the module."),
    INCOMPATIBLE("Backend protocol mismatch. Install a compatible Reborn module and TailBridge pair."),
    ROOT("Root authorization failed or was declined. Allow TailBridge in your root manager, then retry."),
    NO_SU("Could not start su. This build requires a working root manager and the Reborn module."),
    TIMEOUT("Root or the module took too long to respond. Check the authorization prompt and retry."),
    DISABLED("Reborn is disabled or pending removal. Review the module in your root manager."),
    STOPPED("A saved stop request survives reboot. Start the daemon to check your connection."),
    MODULE("Reborn is missing or incomplete. Install the full module through your root manager, reboot, then refresh TailBridge."),
    DAEMON("The daemon did not respond. Check its status and retry."),
    RESPONSE("Could not read the module response.")
}

class StatusFailure(val reason: ReadFailure) : Exception()

object ModuleStatus : StatusReader {
    suspend fun supportsStreaming(): Boolean = try {
        "send-v1" in execute(Query.CAPABILITIES).trim().split(" ")
    } catch (_: StatusFailure) {
        false
    }

    override suspend fun dnsHealth() = dnsReport(execute(Query.DNS_HEALTH))
    override suspend fun networkFlags() = decodeFlags(execute(Query.FLAGS))
    internal suspend fun driveAccess() = JSONObject(execute(Query.DRIVE_ACCESS))
    internal suspend fun service() = JSONObject(execute(Query.DOCTOR)).also { diagnosticPreview(it) }
    internal suspend fun logEvents() = sanitizedEvents(execute(Query.LOGS))
    internal suspend fun doctor() = diagnosticPreview(JSONObject(execute(Query.DOCTOR)))
    override suspend fun read() = withContext(Dispatchers.Default) { decodeStatus(execute(Query.STATUS)) }
    override suspend fun version() = execute(Query.VERSION).lineSequence().first().trim().also {
        require(it.matches(Regex("[0-9][0-9a-zA-Z.+_-]{0,79}")))
    }

    internal suspend fun adb(op: AdbAction, scope: String) = parseAdb(JSONObject(execute(Query.ADB, op, scope)))

    private suspend fun execute(query: Query, adb: AdbAction = AdbAction.STATUS, scope: String = ""): String = withContext(Dispatchers.IO) {
        val process = try {
            RootBackend.query(query, adb, scope)
        } catch (_: java.io.IOException) {
            throw StatusFailure(ReadFailure.NO_SU)
        }
        val expired = java.util.concurrent.atomic.AtomicBoolean()
        val watchdog = thread(isDaemon = true) {
            try {
                if (!process.waitFor(12, TimeUnit.SECONDS)) { expired.set(true); process.destroyForcibly() }
            } catch (_: InterruptedException) {
                // Reader finished.
            }
        }
        try {
            process.outputStream.close()
            val bytes = ByteArrayOutputStream()
            process.inputStream.use { stream ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    check(bytes.size() + count <= 4 * 1024 * 1024)
                    bytes.write(buffer, 0, count)
                }
            }
            statusFailure(process.waitFor(), expired.get())?.let { throw StatusFailure(it) }
            bytes.toString("UTF-8")
        } catch (e: java.io.IOException) {
            throw StatusFailure(if (expired.get()) ReadFailure.TIMEOUT else ReadFailure.RESPONSE)
        } finally {
            watchdog.interrupt()
            process.destroy()
        }
    }
}

fun List<Peer>.matching(search: String, onlineOnly: Boolean): List<Peer> {
    val term = search.trim()
    if (term.isEmpty()) return if (onlineOnly) filter { it.online } else this
    return filter { peer ->
        (!onlineOnly || peer.online) && (peer.name.contains(term, true) ||
            peer.addresses.any { it.contains(term,true) } || peer.os.contains(term, true))
    }
}

internal fun Snapshot.connectionLabel(): String = if(expired) "Authorization expired" else when (state) {
    "NeedsLogin" -> "Sign in required"
    "NeedsMachineAuth" -> "Awaiting approval"
    "NoState" -> "Waiting for daemon status"
    "Starting" -> "Connecting"
    "Stopped" -> "Disconnected"
    "Running" -> when {
        selfOnline == false -> "Degraded · Control offline"
        (healthWarnings ?: 0) > 0 -> "Degraded · Check network health"
        selfOnline == true && addresses.isNotEmpty() && enrollment != null -> "Connected"
        else -> "Running · Connection unverified"
    }
    else -> state.ifBlank { "Status unavailable" }
}

internal fun statusFailure(exit: Int, timeout: Boolean): ReadFailure? = when {
    timeout || exit == 124 -> ReadFailure.TIMEOUT
    exit == 0 -> null
    exit == 41 -> ReadFailure.MODULE
    exit == 42 -> ReadFailure.DAEMON
    exit == 43 -> ReadFailure.DISABLED
    exit == 45 -> ReadFailure.STOPPED
    else -> ReadFailure.ROOT
}

internal val ReadFailure?.canQueryController: Boolean
    get() = this == null || this == ReadFailure.DAEMON || this == ReadFailure.STOPPED


// A legacy controller needs a separate query, at most once per observed state.
internal fun needCapabilities(controls:Boolean,loading:Boolean,status:Snapshot?,cached:Set<String>?)=
    controls && !loading && status?.features==null && cached==null

internal fun ReadFailure?.requiresRootRetry() =
    this==ReadFailure.ROOT || this==ReadFailure.NO_SU || this==ReadFailure.TIMEOUT

// Validate the privileged output again before allowing clipboard or export.
internal fun sanitizedEvents(raw: String): String {
    val categories = setOf("No events", "Other event", "Failure signal", "Warning",
        "State transition", "Connectivity", "DNS", "Control plane")
    val lines = raw.trim().lines()
    require(lines.size in 1..80 && lines.all { it in categories })
    return lines.joinToString("\n")
}
