package com.paras.tailbridge

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class Account(val id: String, val name: String, val origin:String="")
internal data class Administration(
    val revision: String, val current: String, val node: String, val accounts: List<Account>,
    val server: String, val hostname: String, val routes: String, val exit: String,
    val lan: Boolean, val offering: Boolean,
    val flags: NetworkFlags? = null, val observed: JSONObject? = null, val localDns: JSONObject? = null
)

internal fun decodeAdmin(raw: String): Administration {
    val data = JSONObject(raw)
    require(data.opt("Contract") == 1)
    val revision = data.getString("Revision")
    require(digestPattern.matches(revision))
    val current = data.getJSONObject("Current")
    val items = data.optJSONArray("Accounts")
    val accounts = List(items?.length() ?: 0) {
        val item = checkNotNull(items).getJSONObject(it)
        Account(item.getString("ID"), item.getString("Name"),item.optString("ControlURL"))
    }
    require(accounts.map { it.id }.distinct().size == accounts.size)
    val routes = data.optJSONArray("Routes")
    return Administration(revision, current.getString("ID"), current.getString("NodeID"), accounts,
        data.getString("Server"), data.getString("Hostname"),
        List(routes?.length() ?: 0) { checkNotNull(routes).getString(it) }.joinToString(", "),
        data.getString("Exit"), data.getBoolean("LAN"), data.getBoolean("Offering"),
        data.optJSONObject("Flags")?.let { decodeFlags(it.toString()) }, data.optJSONObject("Observed"), data.optJSONObject("LocalDNS"))
}

internal suspend fun readAdmin(inspect: Boolean = false): Administration = withContext(Dispatchers.IO) {
    val child = if (inspect) RootBackend.inspectNetwork() else RootBackend.admin()
    try {
        child.outputStream.close()
        val text = child.inputStream.bufferedReader().use { it.readText() }
        check(child.waitFor() == 0 && text.length <= 262144)
        decodeAdmin(text)
    } finally { child.destroyForcibly() }
}

internal enum class AdminAction(val key: String, val label: String) {
    CONNECTION("connection","Connection"), REMOVE("remove", "Remove saved account"), SWITCH("switch", "Switch account"), ADD("add", "Add account"),
    HOSTNAME("hostname", "Device hostname"), ROUTES("routes", "Advertised subnets"),
    DNS_POLICY("dns-policy","Device DNS policy"),
    SHIELDS("shields", "Shields up"), SSH("ssh", "Tailscale SSH"),
    ACCEPT("accept", "Accept routes"), SNAT("snat", "Source NAT"), OFFER("offer", "Offer exit node"),
    EXIT("exit", "Exit node"), LAN("lan", "Local network access")
}

@Composable
internal fun AdminPanel(snapshot: Snapshot, accounts: Boolean, busy: Boolean, login: (@Composable (Administration) -> Unit)?=null, network: StatusReader? = null, refreshed: Long, section: NetPage? = null, choose: ((NetPage)->Unit)? = null, request: (Control) -> Unit) {
    var admin by remember(snapshot.enrollment) { mutableStateOf<Administration?>(null) }
    var failed by remember(snapshot) { mutableStateOf(false) }
    LaunchedEffect(snapshot, refreshed) {
        try { admin = readAdmin(network != null); failed = false }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { admin = null; failed = true }
    }
    val data = admin
    if (data == null) {
        Text(if (failed) "Account and routing details unavailable. Refresh to retry." else "Reading account and routes…")
        return
    }
    if (snapshot.enrollment != null && snapshot.enrollment.selfId != data.node) {
        Text("Account changed. Refresh before editing.")
        return
    }
    var editor by remember(data.revision, accounts) { mutableStateOf<AdminAction?>(null) }
    var value by remember(data.revision, accounts) { mutableStateOf("") }
    val exit = snapshot.peers.find { it.id == data.exit }
    fun change(action: AdminAction, raw: String, label: String) {
        editor = null
        request(Control.Admin(data.revision, action, raw, label))
    }
    if (accounts) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val accountName = data.accounts.firstOrNull { it.id == data.current }?.name.orEmpty()
            if (data.current.isNotEmpty()) {
                Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(16.dp)) {
                    Surface(shape=androidx.compose.foundation.shape.CircleShape,color=MaterialTheme.colorScheme.secondaryContainer) {
                        Box(Modifier.size(56.dp),contentAlignment=androidx.compose.ui.Alignment.Center) {
                            Text(accountName.take(1).uppercase().ifBlank { "?" },style=MaterialTheme.typography.titleLarge)
                        }
                    }
                    Column(Modifier.weight(1f)) {
                        Text(accountName.ifBlank { "Current account" },style=MaterialTheme.typography.titleLarge)
                        Text(snapshot.device,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (data.server.isBlank() || hostedDnsOrigin(data.server)) AdminConsole()
            Topic("Server details", "Your account uses this server to find devices. Tap the address to copy it.") {
                if (data.server.isNotBlank()) AddressRow("Control server", data.server)
                if (data.server.isNotBlank() && !hostedDnsOrigin(data.server)) Text("Manage DNS on your own server.")
                else AddressRow("Admin console",ADMIN_CONSOLE)
            }
            login?.invoke(data)
            data.accounts.forEach { account ->
                val name = account.name.ifBlank { "Account" } + " · " + account.id + account.origin.takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty()
                if (account.id != data.current) Option(Mark.PEOPLE,account.name.ifBlank { account.id },
                    "Switch account",enabled=!busy) { change(AdminAction.SWITCH, account.id, name) }
                if (data.current.isNotEmpty() && account.id != data.current) {
                    TextButton(enabled = !busy, onClick = { change(AdminAction.REMOVE, account.id, name) }) {
                        Text("Remove " + account.name.ifBlank { account.id })
                    }
                }
            }
            SoftAction(enabled = !busy, onClick = { value = ""; editor = AdminAction.ADD }) {
                Text("Add account or custom server")
            }
        }
    } else if (data.current.isEmpty()) {
        Text("Sign in from Settings to manage this network.")
    } else if (choose != null) {
        val flags = data.flags
        val features = snapshot.features.orEmpty()
        val exitLabel = when {
            data.exit.isEmpty() -> "Off"
            exit?.online == true -> exit.name
            else -> "Selected device unavailable"
        }
        val dnsLabel = when {
            data.localDns?.optBoolean("Pending") == true -> "Check interrupted change"
            flags?.dns == false -> "Tailscale DNS off"
            flags?.dns == true -> "Tailscale DNS enabled"
            else -> "Check DNS settings"
        }
        when(section) {
            null -> {
                Group("Internet access") {
                    Option(Mark.ROUTE,"Exit node",exitLabel) { choose(NetPage.EXIT) }
                    if (network != null && "resolvers-v1" in features && snapshot.state=="Running")
                        Option(Mark.DNS,"DNS",dnsLabel) { choose(NetPage.DNS) }
                }
                Group("This device") {
                    Option(Mark.PHONE,"Device name & subnets",data.hostname.ifBlank { snapshot.device }) { choose(NetPage.DEVICE) }
                    if(network != null) Option(Mark.SHIELD,"Incoming connections",when(flags?.shields) {
                        true -> "Incoming connections blocked"
                        false -> if(flags.ssh==true) "SSH enabled" else "Network access rules apply"
                        null -> "Access rules and SSH"
                    }) { choose(NetPage.ACCESS) }
                    Option(Mark.INFO,"Device addresses") { choose(NetPage.ADDRESSES) }
                }
                if (network != null) Group("Advanced") {
                    Option(Mark.ROUTE,"Routing","Subnet routes and forwarding") { choose(NetPage.ROUTES) }
                    Option(Mark.PULSE,"Network details","Interfaces and VPN compatibility") { choose(NetPage.DETAILS) }
                }
            }
            NetPage.EXIT -> {
                FocusLine(Mark.ROUTE,"Route internet traffic","An exit node sends internet traffic through another device. Choose a trusted device. If it goes offline, internet access can stop. Local network access keeps nearby printers and routers reachable.")
            if (data.exit.isNotEmpty() && exit?.online != true)
                Text("Requested exit offline or missing. Clear it or choose another.", color = MaterialTheme.colorScheme.error)
            TextButton(enabled = !busy, onClick = { value = ""; editor = AdminAction.EXIT }) {
                Text(exit?.name ?: "Choose a device")
            }
            if (data.exit.isNotEmpty()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Allow local network access", Modifier.weight(1f))
                    BridgeSwitch(checked = data.lan, enabled = !busy, onCheckedChange = {
                        change(AdminAction.LAN, if (it) "on" else "off", if (it) "Allow" else "Block")
                    })
                }
            }

            }
            NetPage.DNS -> if (network!=null && snapshot.state=="Running" && "resolvers-v1" in features)
                ResolverPanel(snapshot, "nextdns-v1" in features, data, busy, request)
                else Text("Connect to your network to manage DNS.")
            NetPage.ACCESS, NetPage.ROUTES -> if (network!=null)
                NetworkPolicy(network,snapshot,features,busy,data,section,request)
                else Text("Network preferences are unavailable.")
            NetPage.DEVICE -> Group("Network identity") {
                FocusLine(Mark.ROUTE,"Advertise routes","Offer a local network to other devices through this phone. Forwarding must work and an administrator may need to approve the routes. Advertise only networks you control.")
                Option(Mark.PHONE,"Device name",data.hostname.ifEmpty { "Automatic" }, enabled=!busy) {
                    if (!busy) {value=data.hostname; editor=AdminAction.HOSTNAME}
                }
                Option(Mark.ROUTE,"Advertised subnets",data.routes.ifEmpty { "None" }, enabled=!busy) {
                    if (!busy) {value=data.routes; editor=AdminAction.ROUTES}
                }
                if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            NetPage.DETAILS -> NetworkEvidence(snapshot,data)
            else -> Unit
        }
    }
    editor?.let { action ->
        AlertDialog(onDismissRequest = { editor = null }, title = { Text(action.label) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (action == AdminAction.EXIT) {
                        if (data.exit.isNotEmpty()) TextButton(onClick = { change(action, "", "Clear exit and LAN access") }) { Text("Clear selection") }
                        OutlinedTextField(value, { value = it }, singleLine = true, label = { Text("Search by device or address") })
                        val choices = remember(snapshot, value) { snapshot.peers.filter {
                            it.exitCapable && it.online && (it.name.contains(value.trim(), true) ||
                                it.addresses.any { ip -> ip.contains(value.trim(), true) })
                        } }
                        if (data.offering) Text("Stop offering this phone as an exit node before selecting one.")
                        else if (snapshot.state != "Running" || snapshot.expired) Text("Connect before choosing a new exit.")
                        else if (choices.isEmpty()) QuietState(Mark.ROUTE,"No matching exit nodes","Try another name or check that the exit node is online.")
                        else choices.forEach { peer ->
                            val label = peer.name + " · " + peer.address
                            TextButton(enabled = !busy && peer.id != data.exit, onClick = { change(action, peer.id, label) }) { Text(label) }
                        }
                    } else {
                        Text(when (action) {
                            AdminAction.ADD -> "Leave blank for Tailscale or enter an HTTPS Headscale origin. Sign in with the browser after switching."
                            AdminAction.HOSTNAME -> "One DNS label. Leave blank to restore the default."
                            else -> "Comma-separated IPv4 or IPv6 networks in CIDR notation. Leave blank to withdraw all subnets. Exit advertisement is preserved."
                        })
                        OutlinedTextField(value, { if (it.length <= 4096) value = it.replace('\n', ',') }, singleLine = action != AdminAction.ROUTES,
                            label = { Text(if (action == AdminAction.ADD) "Server" else action.label) })
                        if (action == AdminAction.ROUTES) {
                            Text("Use network addresses, for example 192.168.8.0/24 or fd42::/64. Overlaps and reserved networks are rejected.")
                            val prefixes = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                            prefixes.forEachIndexed { i, prefix ->
                                TextButton(onClick = { value = prefixes.filterIndexed { j, _ -> j != i }.joinToString(", ") }) {
                                    Text("Remove $prefix")
                                }
                            }
                        }
                    }
                }
            },
            dismissButton = { TextButton({ editor = null }) { Text("Cancel") } },
            confirmButton = {
                if (action != AdminAction.EXIT) TextButton(enabled = !busy, onClick = {
                    change(action, value.trim(), value.trim().ifEmpty {
                        when (action) {
                            AdminAction.ADD -> "Tailscale"
                            AdminAction.HOSTNAME -> "Automatic"
                            else -> "Withdraw all subnets"
                        }
                    })
                }) { Text("Review") }
            })
    }
}

private const val ADMIN_CONSOLE = "https://login.tailscale.com/admin"

@Composable
internal fun AdminConsole() {
    val handler = androidx.compose.ui.platform.LocalUriHandler.current
    val context = androidx.compose.ui.platform.LocalContext.current
    var message by remember { mutableStateOf("") }
    Group("Network management") {
        Option(Mark.LINK,"Admin console ↗","Manage your network in the browser") {
            message = try { handler.openUri(ADMIN_CONSOLE); "" }
            catch (_:Exception) { "No browser available. Copy the link instead." }
        }
        if (message.isNotEmpty()) {
            Text(message)
            TextButton({
                message = try {
                    context.getSystemService(android.content.ClipboardManager::class.java)
                        .setPrimaryClip(android.content.ClipData.newPlainText("Tailscale admin", ADMIN_CONSOLE))
                    "Admin link copied"
                } catch (_: Exception) { "Could not copy the link." }
            }) { Text("Copy link") }
        }
    }
}
