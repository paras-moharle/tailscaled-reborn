package com.paras.tailbridge

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp

internal fun exitReport(requested: String, actual: String, online: Boolean?): String = when {
    actual.isEmpty() -> if (requested.isEmpty()) "No active exit reported" else "Exit activation unconfirmed"
    requested != actual -> "Exit differs from request · refresh before switching"
    online == false -> "Daemon reports exit offline"
    online == true -> "Daemon reports selected exit online"
    else -> "Exit selected · availability unknown"
}

@Composable
internal fun NetworkEvidence(snapshot: Snapshot, data: Administration) {
    val manager = LocalContext.current.getSystemService(ConnectivityManager::class.java)
    var link by remember { mutableStateOf("Android network unknown") }
    var stale by remember { mutableStateOf(false) }
    DisposableEffect(manager) {
        var previous: Pair<Network?, String>? = null
        fun observe() {
            val network = manager?.activeNetwork
            val caps = network?.let { manager.getNetworkCapabilities(it) }
            link = when {
                network == null -> "No default network · reconnect and refresh"
                caps == null -> "Network capabilities unavailable"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "Android VPN active · check both routes for conflicts"
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> "Internet access unconfirmed · check sign-in or signal"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi · Android validated"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile · Android validated"
                else -> "Default network · Android validated"
            }
            val current = network to link
            if (previous != null && previous != current) stale = true
            previous = current
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = observe()
            override fun onLost(network: Network) = observe()
        }
        val registered = runCatching {
            observe()
            manager?.registerDefaultNetworkCallback(callback, android.os.Handler(android.os.Looper.getMainLooper()))
        }.isSuccess
        onDispose { if (registered) runCatching { manager?.unregisterNetworkCallback(callback) } }
    }
    val observed = data.observed
    fun flag(key: String) = when (observed?.opt(key)) { true -> "on"; false -> "off"; else -> "unknown" }
    fun route(key: String) = observed?.optString(key).orEmpty().ifBlank { "unavailable" }
    val tunnel = when (snapshot.mode) {
        TunnelMode.KERNEL -> "Kernel TUN · tailscale0 " + flag("InterfaceUp")
        TunnelMode.USERSPACE -> "Userspace · kernel routing unconfirmed"
        else -> "Tunnel unknown"
    }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val feedback = LocalHapticFeedback.current
    Surface(Modifier.fillMaxWidth(), shape=MaterialTheme.shapes.large) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FieldSummary("Tunnel",tunnel)
            FieldSummary("Android network",link)
            if (stale) Text("Network changed. Refresh before relying on these observations.", color = MaterialTheme.colorScheme.error)
            FieldSummary("Exit node",exitReport(data.exit, snapshot.exitId, snapshot.exitOnline))
            if ((data.offering || data.routes.isNotEmpty()) && (flag("Forward4") != "on" || flag("Forward6") != "on"))
                Text("Forwarding incomplete. Check netd and module access.", color = MaterialTheme.colorScheme.error)
            TextButton(onClick = {
                expanded = !expanded
                feedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }) { Text(if (expanded) "Hide diagnostics" else "Inspect routes & forwarding") }
            AnimatedVisibility(expanded, enter = expandVertically(animationSpec = spring(stiffness = 600f))) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("IPv4 · ${route("Route4")} · forwarding ${flag("Forward4")}")
                    Text("IPv6 · ${route("Route6")} · forwarding ${flag("Forward6")}")
                    Text("Root route lookups sample one public destination per family. App traffic, exit egress and administrator approval require separate checks.")
                    Text("If routes stay unavailable, check the uplink and VPN policy, then refresh. Advertising requires forwarding and tailnet approval.")
                }
            }
        }
    }
}
