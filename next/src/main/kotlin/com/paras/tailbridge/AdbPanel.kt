package com.paras.tailbridge

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

internal enum class AdbAction {
    STATUS, SESSION, BOOT, OFF;
    fun argument(scope: String): String = when (this) {
        STATUS -> "status"
        OFF -> "off"
        else -> {
            require(scope.matches(Regex("[0-9a-f]{64}")))
            name.lowercase() + " " + scope
        }
    }
}

internal data class AdbState(
    val configured: Boolean, val enabled: Boolean, val persistent: Boolean,
    val eligible: Boolean, val cleanup: Boolean, val scope: String,
    val command: String, val reason: String
)

internal fun parseAdb(json: JSONObject): AdbState {
    require(json.getInt("Contract") == 1)
    return AdbState(json.getBoolean("Configured"), json.getBoolean("Enabled"),
        json.getBoolean("Persistent"), json.getBoolean("Eligible"), json.getBoolean("Cleanup"),
        json.getString("Scope"), json.getString("Command"), json.getString("Reason")).also {
        if (it.eligible) AdbAction.SESSION.argument(it.scope)
        require(!it.enabled || (it.configured && it.eligible &&
            it.command.matches(Regex("adb connect (?:[0-9.]+|\\[[0-9a-f:]+]):5555"))))
    }
}

@Composable
internal fun AdbPanel(tailnet: String?) {
    val scope = rememberCoroutineScope()
    val touch = LocalHapticFeedback.current

    var state by remember { mutableStateOf<AdbState?>(null) }
    var pending by remember { mutableStateOf<AdbAction?>(null) }
    var confirm by remember { mutableStateOf<AdbAction?>(null) }
    var message by remember { mutableStateOf("") }
    fun runAction(action: AdbAction) {
        if (pending != null) return
        val key = state?.scope.orEmpty()
        pending = action
        message = ""
        scope.launch {
            try {
                state = ModuleStatus.adb(action, key)
                if (action != AdbAction.STATUS && (state?.enabled == true ||
                        action == AdbAction.OFF && state?.cleanup == false)) {
                    touch.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: StatusFailure) {
                state = null
                message = e.reason.guidance + " Access changes are unconfirmed. Refresh before retrying."
            } catch (_: Exception) {
                state = null
                message = "Result unknown. Check root access and refresh before trying again. To revoke from a root terminal use reborn adb off."
            } finally { pending = null }
        }
    }
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        runAction(AdbAction.STATUS)
        onPauseOrDispose { confirm = null; state = null }
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FocusLine(Mark.TERMINAL,"Debug over Tailscale","Use this only from your own trusted computer. Verify its Android debugging fingerprint. Authorized computers can control this phone. Turn debugging off when finished.")
        Text("Only allow debugging from a computer you trust.",style=MaterialTheme.typography.bodyMedium)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tailnet ?: "Account unavailable", style = MaterialTheme.typography.titleMedium)
                Text("Requires root and USB debugging. Android asks you to approve each computer.",
                    style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                if (pending != null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(when (pending) {
                        AdbAction.STATUS -> "Checking isolation…"
                        AdbAction.OFF -> "Revoking access…"
                        else -> "Preparing secure access…"
                    })
                }
                val data = state
                if (data != null && pending == null) {
                    Text(when {
                        data.enabled -> if (data.persistent) "Enabled · start on boot" else "Enabled until reboot"
                        data.configured -> "Configured · unavailable"
                        data.eligible -> "Off"
                        else -> "Unavailable"
                    }, style = MaterialTheme.typography.titleSmall)
                    Text(data.reason)
                    if (data.enabled) Text("Encrypted tailnet · TCP 5555 → private Android socket. No LAN port requested.",
                        style = MaterialTheme.typography.bodySmall)
                    if (data.enabled) {
                        CopyBlock("Copy connect command",data.command)
                        Topic("Connect from a trusted computer") {
                            Text("Run the command there. Unlock this phone and verify the fingerprint before allowing access. If unreachable, check your network rules for TCP 5555.")
                        }
                    }
                    if (data.configured || data.cleanup) {
                        OutlineAction({ runAction(AdbAction.OFF) }) { Text("Disable and release access") }
                    }
                    if (data.eligible) {
                        if (!data.enabled || data.persistent) PrimaryAction({ confirm = AdbAction.SESSION }) {
                            Text(if (data.persistent) "Switch to this boot only" else "Enable until reboot")
                        }
                        if (!data.enabled || !data.persistent) OutlineAction({ confirm = AdbAction.BOOT }) {
                            Text("Enable and start on boot")
                        }
                    }
                }
                if (message.isNotEmpty()) Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                TextButton({ runAction(AdbAction.STATUS) }, enabled = pending == null) { Text("Refresh access") }
            }
    }
    confirm?.let { action ->
        AlertDialog(onDismissRequest = { confirm = null },
            title = { Text(if (action == AdbAction.BOOT) "Enable after every reboot?" else "Enable until reboot?") },
            text = { Text("Authorized computers can control this phone. ADB setup may restart the Android debugging daemon and interrupt USB sessions. Only a verified local socket is allowed. Tailscale must be connected to the same account. Disable here to revoke the route. Android keeps saved computer authorizations.",
                Modifier.verticalScroll(rememberScrollState())) },
            dismissButton = { TextButton({ confirm = null }) { Text("Cancel") } },
            confirmButton = { TextButton({ confirm = null; runAction(action) }) { Text("Enable access") } })
    }
}
