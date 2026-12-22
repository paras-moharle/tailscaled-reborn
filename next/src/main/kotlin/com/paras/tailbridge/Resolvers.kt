package com.paras.tailbridge

import android.net.ConnectivityManager
import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import android.net.NetworkCapabilities
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress

internal data class ResolverPolicy(val name: String, val description: String)

internal fun decodeResolvers(text: String, node: String): ResolverPolicy {
    val data = JSONObject(text)
    require(node.isNotEmpty() && data.opt("Contract") == 1 && data.opt("Node") == node)
    val split = data.getJSONObject("Split")
    fun list(values: JSONArray?, empty: String): String =
        List(values?.length() ?: 0) { checkNotNull(values).getString(it) }.joinToString().ifEmpty { empty }
    return ResolverPolicy(data.getString("Name"), buildString {
        appendLine("Tailnet policy · MagicDNS " + if (data.getBoolean("MagicDNS")) "on" else "off")
        appendLine("Global · " + list(data.optJSONArray("Global"), "None reported"))
        appendLine("Fallback · " + list(data.optJSONArray("Fallback"), "None reported"))
        if(data.has("Legacy4")) {
            appendLine("Legacy DNS redirect · v4 "+data.optString("Legacy4")+" · v6 "+data.optString("Legacy6"))
            appendLine("Root route to 100.100.100.100 · "+data.optString("ServiceRoute").ifBlank{"unknown"})
            if(listOf("Legacy4","Legacy6").any{data.optString(it)=="matching redirect"})
                appendLine("Conflict possible. A matching rule has no ownership proof. Check the previous module before relying on filtering.")
        }
        append("Search · " + list(data.optJSONArray("Search"), "None"))
        split.keys().asSequence().sorted().forEach {
            append("\n$it → " + list(split.getJSONArray(it), "Built-in resolver"))
        }
    })
}

internal fun resolutionResult(expected: List<InetAddress>, actual: List<InetAddress>): String {
    fun family(size: Int): String {
        val want = expected.filter { it.address.size == size }
        val found = actual.filter { it.address.size == size }
        return when {
            want.isEmpty() -> "unassigned"
            found.isEmpty() -> "no answer"
            found.all { it in want } -> "matched"
            else -> "unexpected address"
        }
    }
    return "Android · IPv4 ${family(4)} · IPv6 ${family(16)}"
}

@Composable
internal fun ResolverPanel(snapshot: Snapshot, nextDns: Boolean, combined: Administration?=null, busy:Boolean=false, request:((Control)->Unit)?=null) {
    val account = snapshot.enrollment ?: return
    val node = account.selfId
    var edit by remember(account) { mutableStateOf(false) }
    var origin by remember(snapshot){ mutableStateOf(combined?.server.orEmpty()) }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var policy by remember(snapshot) { mutableStateOf<ResolverPolicy?>(null) }
    var status by remember(snapshot) { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    var nextTest by remember(account) { mutableStateOf(false) }
    var confirm by remember(account) { mutableStateOf(false) }
    val manager = context.getSystemService(ConnectivityManager::class.java)
    var epoch by remember(snapshot) { mutableLongStateOf(0L) }
    if (edit && hostedDnsOrigin(origin)) CloudDnsDialog(account,origin,{epoch}) { edit = false }
    var hosted by remember(snapshot) { mutableStateOf(combined?.node==node && hostedDnsOrigin(origin)) }
    DisposableEffect(manager, snapshot) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: android.net.Network, properties: android.net.LinkProperties) {
                invalidate()
            }
            override fun onLost(network: android.net.Network) = invalidate()
            private fun invalidate() {
                epoch++
                if (edit) status = "Network changed. Reload the hosted policy before applying changes."
                else if (policy != null || checking) status = "Network changed. Inspect DNS again."
                policy = null
                confirm = false
                nextTest = false
            }
        }
        val watching = runCatching {
            manager.registerDefaultNetworkCallback(callback, android.os.Handler(android.os.Looper.getMainLooper()))
        }.isSuccess
        onDispose { if (watching) runCatching { manager.unregisterNetworkCallback(callback) } }
    }
    LaunchedEffect(snapshot) {
        try {
            val admin = combined ?: readAdmin()
            origin = admin.server
            hosted = admin.node == node && hostedDnsOrigin(admin.server)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { hosted = false }
    }
    fun inspect(query: Boolean) {
        if(checking) return
        val started = epoch
        checking = true
        status = ""
        scope.launch {
            try {
                val network = manager.activeNetwork
                val props = network?.let { manager.getLinkProperties(it) }
                val privateDns = when {
                    Build.VERSION.SDK_INT < 28 || props == null -> "Unknown"
                    props.isPrivateDnsActive -> "Active"
                    else -> "Inactive"
                }
                val result = withContext(Dispatchers.IO) {
                    val p = RootBackend.resolvers()
                    try {
                        p.outputStream.close()
                        val text = p.inputStream.bufferedReader().use { it.readText() }
                        check(p.waitFor() == 0)
                        decodeResolvers(text, node)
                    } finally { p.destroyForcibly() }
                }
                check(started == epoch && network == manager.activeNetwork)
                val previous = policy
                policy = result
                val answer = if (!query) "" else {
                    check(result.name.isNotBlank() && previous?.name == result.name && network != null)
                    val observed = withContext(Dispatchers.IO) {
                        resolutionResult(snapshot.addresses.map { InetAddress.getByName(it) },
                            network.getAllByName(result.name + ".").toList())
                    }
                    check(started == epoch && manager.activeNetwork == network && ModuleStatus.read().enrollment == account)
                    "\n$observed"
                }
                status = "Android Private DNS · $privateDns$answer"
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { policy=null; status = "Resolver check unavailable. Refresh and try again." }
            finally { checking = false }
        }
    }
    Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {

        if ("dns-policy-v1" in snapshot.features.orEmpty() && combined!=null && request!=null)
            OwnershipPanel(combined,snapshot,epoch,busy || checking,request)
        else Text("Update the module for scoped DNS policy. Older versions may redirect VPN DNS.")
        if (!hosted || account.stableTailnetId.isBlank()) Text("Network-wide DNS is managed on your control server.",style=MaterialTheme.typography.bodySmall)
        Topic("Test DNS & MagicDNS", "Inspect network policy, then test a device name.") {
        if(checking) LinearProgressIndicator(Modifier.fillMaxWidth())
        SoftAction(enabled = !checking, onClick = { inspect(false) }) {
            Text(if (checking) "Checking DNS…" else "Inspect DNS policy")
        }
        AnimatedVisibility(policy!=null,enter=expandVertically(animationSpec=spring(stiffness=600f))) { Column { policy?.let {
            Text(it.description.lineSequence().first(), style = MaterialTheme.typography.titleMedium)
            Topic("Resolver details") { Text(it.description,style=MaterialTheme.typography.bodySmall) }
            if (it.name.isNotBlank()) TextButton(enabled = !checking, onClick = { confirm = true }) {
                Text("Test Android resolver")
            }
        }
        } }
        if (nextDns) TextButton(enabled = !checking, onClick = { nextTest = true }) { Text("Check NextDNS") }
        if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodySmall)
        }
        if (hosted && account.stableTailnetId.isNotBlank()) Group("Entire network") {
            Option(Mark.DNS,"DNS providers & domains","Administrator access · affects other devices",enabled=!checking){edit=true}
        }
    }
    if (nextTest) key(account,epoch) { NextDnsDialog(node, manager) { nextTest = false } }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text("Test the active network?") },
        text = { Text("Android will look up ${policy?.name}. If split DNS is unavailable the network resolver may see this name.") },
        confirmButton = { TextButton({ confirm = false; inspect(true) }) { Text("Test") } },
        dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } })
}

internal fun profileComparison(report:JSONObject) = when {
    report.getBoolean("NextDNSMatch") -> "Global profile matches. Actual use is unverified."
    report.optBoolean("NextDNSFallback") -> "Only the fallback profile matches. This does not establish use."
    else -> "No matching global or fallback profile. Check split DNS and device overrides."
}

internal fun nextDnsStatus(raw: String): String {
    val reply = JSONObject(raw)
    return when (reply.opt("status")) {
        "ok" -> if (reply.optString("profile").isNotBlank() && !reply.isNull("profile"))
            "NextDNS detected with a profile. Its fingerprint cannot confirm the profile ID."
        else "NextDNS detected. Profile unconfirmed."
        "unconfigured" -> "NextDNS reports no configured profile."
        "disabled" -> "NextDNS was not detected on this network."
        else -> "NextDNS status unavailable."
    }
}

@Composable
private fun NextDnsDialog(node: String, manager: ConnectivityManager, dismiss: () -> Unit) {
    var input by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = dismiss, title = { Text("Check NextDNS") }, text = {
        Column {
            Text("Compare the global tailnet policy locally. The separate network test contacts test.nextdns.io without sending the ID you enter.")
            OutlinedTextField(input, { if (it.length <= 128) { input = it; result = "" } },
                label = { Text("ID, DoH URL or profile IPv6") }, enabled = !busy, singleLine = true)
            TextButton(enabled = !busy && input.isNotBlank(), onClick = {
                busy = true
                scope.launch {
                    try {
                        val comparison = withContext(Dispatchers.IO) {
                            val p = RootBackend.nextDns()
                            try {
                                p.outputStream.use { it.write(input.trim().toByteArray()) }
                                val text = p.inputStream.bufferedReader().use { it.readText() }
                                check(p.waitFor() == 0)
                                decodeResolvers(text, node)
                                profileComparison(JSONObject(text))
                            } finally { p.destroyForcibly() }
                        }
                        result = comparison
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { result = "Check the six hexadecimal characters, URL or IPv6 address and your account." }
                    finally { busy = false }
                }
            }) { Text("Compare configuration") }
            if (result.isNotEmpty()) Text(result)
        }
    }, confirmButton = {
        TextButton(enabled = !busy, onClick = {
            busy = true
            scope.launch {
                try {
                    result = withContext(Dispatchers.IO) {
                        val active = checkNotNull(manager.activeNetwork)
                        val conn = active.openConnection(java.net.URL("https://test.nextdns.io/")) as javax.net.ssl.HttpsURLConnection
                        try {
                            conn.instanceFollowRedirects = false
                            conn.connectTimeout = 5000
                            conn.readTimeout = 5000
                            conn.useCaches = false
                            check(conn.responseCode == 200)
                            val raw = conn.inputStream.bufferedReader().use { reader ->
                                val buffer = CharArray(8193)
                                var n = 0
                                while (n < buffer.size) {
                                    val count = reader.read(buffer, n, buffer.size - n)
                                    if (count < 0) break
                                    n += count
                                }
                                require(n < buffer.size)
                                String(buffer, 0, n)
                            }
                            check(manager.activeNetwork == active && ModuleStatus.read().enrollment?.selfId == node)
                            nextDnsStatus(raw)
                        } finally { conn.disconnect() }
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { result = "Network test unavailable. No result confirmed." }
                finally { busy = false }
            }
        }) { Text(if (busy) "Checking…" else "Test network") }
    }, dismissButton = { TextButton(onClick = dismiss) { Text("Close") } })
}

internal fun dnsOwner(vpn:Boolean?, privateDns:Boolean?, servers:List<String>):String {
    val quad = servers.any { it=="100.100.100.100" || it=="fd7a:115c:a1e0:0:0:0:0:53" }
    return when {
        quad && (vpn==true || privateDns==true) -> "Multiple DNS signals · check for conflicts"
        privateDns==true && vpn==true -> "Private DNS and VPN detected · effective owner unknown"
        privateDns==true -> "Android Private DNS active · app overrides possible"
        quad -> "Tailscale resolver configured · use unverified"
        vpn==true && servers.isNotEmpty() -> "Android lists DNS servers on the VPN. Filtering is unverified."
        vpn==true -> "VPN detected · DNS owner unknown"
        vpn==false && privateDns==false && servers.isNotEmpty() -> "System DNS likely · app overrides possible"
        else -> "DNS owner unknown"
    }
}

@Composable
private fun OwnershipPanel(data:Administration,snapshot:Snapshot,epoch:Long,busy:Boolean,request:(Control)->Unit) {
    val manager=LocalContext.current.getSystemService(ConnectivityManager::class.java)
    val (vpn,privateDns,servers)=remember(epoch,snapshot){
        val n=manager.activeNetwork
        val link=n?.let { manager.getLinkProperties(it) }
        Triple(n?.let { manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) },
            if(Build.VERSION.SDK_INT>=28)link?.isPrivateDnsActive else null,link?.dnsServers?.mapNotNull { it.hostAddress }.orEmpty())
    }
    val lease=data.localDns
    if(lease==null) { QuietState(Mark.DNS,"DNS settings unavailable","Check root and module access, then reopen DNS."); return }
    val current=lease.getString("Policy")
    val accept=data.flags?.dns
    val conflict=lease.getBoolean("Pending") || current !in listOf("automatic","released") && accept!=lease.opt("Desired")
    var expanded by remember { mutableStateOf(false) }
    fun state(value:Boolean?)=when(value){true->"on";false->"off";null->"unknown"}
    val titles=mapOf("automatic" to "Automatic","external" to "Keep existing DNS",
        "managed" to "Use Tailscale DNS","split" to "Network domains only","released" to "Leave unchanged")
    val summary = when {
        conflict -> "DNS needs attention"
        current=="external" && accept==false -> "Tailscale DNS is off"
        else -> titles[current] ?: "Management unknown"
    }
    FocusLine(Mark.DNS,summary,"DNS finds addresses for names. Keep existing DNS if another app manages filtering. Tailscale DNS changes what the engine accepts. Android and individual apps may use different resolvers.")
    Group("On this phone") {
        Observation("Accept Tailscale DNS",state(accept))
        Observation("Android VPN",state(vpn))
        Observation("Private DNS",state(privateDns))
        Observation("Provider & filtering","Not verified")
    }
    if(vpn==true) {
        FocusLine(Mark.SHIELD,"Your VPN may handle DNS",
            "Android reports a VPN but does not identify its DNS provider here. If you use AdGuard, check DNS protection in AdGuard. Keep existing DNS leaves public filtering to your current setup. Test private names separately.")
    }
    val canSettle=lease.optBoolean("Pending") && current!="unknown" && accept==lease.opt("Desired")
    if(conflict) Text(if(canSettle) "Interrupted change. The preference now matches. Confirm the record without sending the change again."
        else "Preference changed or operation interrupted. Release the record to preserve the current value.",color=MaterialTheme.colorScheme.error)
    SoftAction({expanded=!expanded}){Text(if(expanded)"Close choices" else "Change phone DNS")}
    AnimatedVisibility(expanded,enter=expandVertically(animationSpec=spring(stiffness=600f))) {
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            fun change(mode:String,label:String){
                request(Control.Admin(data.revision,AdminAction.DNS_POLICY,mode,label))
            }
            if(canSettle) TextButton(enabled=!busy,onClick={change("settle","Keep the observed preference and finish recovery without changing DNS.")}) {
                Text("Confirm observed preference")
            }
            val options=linkedMapOf(
                "external" to "Keep AdGuard or system DNS · turn off daemon DNS acceptance",
                "managed" to "Use tailnet DNS · accept tailnet policy for explicit Tailscale queries",
                "split" to "Only tailnet domains · requires scoped DNS without global override and an external conditional forwarder",
                "automatic" to if(current=="released") "Automatic · preserve current acceptance" else "Automatic · restore prior acceptance (${state(lease.opt("Previous") as? Boolean)}) and stop managing",
                "released" to "Stop managing DNS · keep current acceptance and discard the recovery record"
            )
            for ((mode,label) in options) {
                if(conflict && mode!="released") continue
                val selected=current==mode && !conflict
                val hint=when(mode) {
                    "external" -> "Turn off Tailscale DNS. Keep your existing DNS settings."
                    "managed" -> "Accept the DNS policy set by your network."
                    "split" -> "Only private domains. Requires a compatible forwarding setup."
                    "automatic" -> if(current=="released") "Keep the current preference." else "Restore the previous preference when known."
                    else -> "Stop managing without changing the current preference."
                }
                Surface(onClick={change(mode,label)},enabled=!busy && accept!=null && !selected,
                    shape=MaterialTheme.shapes.medium,
                    color=if(selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer) {
                    Row(Modifier.fillMaxWidth().padding(12.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                        RadioButton(selected,null)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(titles.getValue(mode),style=MaterialTheme.typography.titleMedium)
                            Text(hint,style=MaterialTheme.typography.bodySmall)
                        }
                        if(mode=="split") Explain("Split DNS","Forward private names to Tailscale and leave public lookups with your normal provider. Without a conditional forwarder, private names may fail or reach public DNS.",Mark.DNS)
                    }
                }
            }
        }
    }
            Topic("Resolver addresses and compatibility") {
            Text(dnsOwner(vpn,privateDns,servers))
            Text("VPN ${state(vpn)} · Private DNS ${state(privateDns)}")
            Text("Android advertises · "+servers.joinToString().ifEmpty{"unknown"})
            Text("No Android redirects installed by this version. Private DNS, VPNs and individual apps can choose other resolvers. No leak protection.")
            Text("For AdGuard, keep VPN and DNS protection enabled. If your resolver supports conditional upstreams, send only the tailnet suffix "+
                snapshot.dnsSuffix.ifBlank{"shown in Tailscale"}+" and approved split domains to 100.100.100.100. Keep public DNS filtered. Do not add it as a global fallback or bypass VPN lockdown.")
            Text("Test MagicDNS and public filtering separately. If conditional forwarding is unavailable, use tailnet IPs and leave public DNS external.")
            }
}
