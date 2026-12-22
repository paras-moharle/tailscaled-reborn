package com.paras.tailbridge

import androidx.compose.foundation.layout.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import android.app.NotificationManager
import android.content.Intent
import android.provider.Settings
import kotlinx.coroutines.delay
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal val digestPattern = Regex("[0-9a-f]{64}")
internal data class UpdateReview(val message: String, val actions: List<Control.Activate>)

internal fun updateOutcome(result: String?): String = when (result) {
    "permission" -> "The module cannot write private storage. Check root access and file ownership."
    "interrupted" -> "An operation was interrupted. Review the installed version and check again."
    "restored-awaiting-start" -> "Previous engine restored. Check daemon health after startup."
    "unconfirmed" -> "Update unconfirmed. Inspect the engine and service status before retrying."
    "expired" -> "Signed metadata expired. Check the clock and wait for renewed metadata."
    "paused" -> "Engine intentionally stopped. Start it before installing."
    "module-upgrade-required" -> "Install a compatible module with verified distribution keys."
    "settling" -> "Waiting for the automatic installation safety delay."
    "daemon-not-settled" -> "Wait for the daemon to settle, then check again."
    "runtime-mismatch" -> "Running engine unconfirmed. Review service health before retrying."
    "recovery-required", "state-review-required" -> "Recovery needs review. Preserve daemon state and inspect reborn update status."
    "cancelled" -> "Update cancelled. Check again to restart the download."
    "activated", "rolled-back" -> "Last engine change passed its health check."
    "quarantined" -> "Blocked after rollback. Wait for a newer build."
    "current" -> "Current at the last signed check."
    "available" -> "A build was available. Check again to verify it before installation."
    "operation-busy" -> "Another operation is in progress. Retry when it finishes."
    "offline" -> "Cannot reach the update service. Check internet access and retry."
    "verification" -> "The update could not be verified. Check your clock and update source."
    "incompatible" -> "A compatible module update is required."
    "storage" -> "Insufficient storage. Free space and retry."
    "busy" -> "A transfer or protected session blocked activation. Wait for it to finish before retrying."
    else -> "No fresh signed check. Check again before installing."
}

internal fun review(local: JSONObject, remote: JSONObject?): UpdateReview {
    require(local.opt("contract") == 1 && local.opt("ok") == true)
    val active = local.getString("active")
    require(active.matches(digestPattern))
    if (local.optBoolean("recovery")) return UpdateReview(updateOutcome("recovery-required"), emptyList())
    val previous = local.getString("rollback")
    if (local.optBoolean("paused")) return UpdateReview(updateOutcome("paused"), emptyList())
    val actions = mutableListOf<Control.Activate>()
    if (previous.isNotEmpty()) actions.add(Control.Activate(active, previous, true))
    val message = when {
        local.opt("trusted") != true -> "This module has no verified update channel."
        remote == null && local.optJSONObject("progress")?.optBoolean("Active")==true ->
            "An operation stopped unexpectedly. Inspect the active generation before retrying."
        remote == null -> updateOutcome(local.optJSONObject("last")?.optString("result"))
        else -> {
            require(remote.opt("ok") == true && remote.opt("contract") == 1 &&
                remote.opt("active") == active && remote.opt("source") == "tuf")
            val target = remote.getString("target")
            val version = remote.getString("latest")
            require(target.matches(digestPattern) && version.matches(Regex("""[0-9]{1,6}(\.[0-9]{1,6}){2}""")))
            when {
                remote.opt("quarantined") == true -> "The latest build was rolled back."
                remote.opt("available") == true && remote.opt("quarantined") == false -> {
                    actions.add(0, Control.Activate(active, target, false, version))
                    val bytes = remote.optLong("bytes", 0)
                    val revision = remote.optLong("revision", 0)
                    "Verified engine $version" + (remote.optLong("patch").takeIf { it > 0 }?.let { " r$it" } ?: "") + (if (revision > 0) " · release $revision" else "") +
                        (if (bytes > 0) " · ${byteLabel(bytes)}" else "")
                }
                target == active && remote.opt("available") == false -> "Signed build $version is active."
                else -> error("Inconsistent update response")
            }
        }
    }
    return UpdateReview(message, actions)
}

private suspend fun updateReply(check: Boolean, mode: String? = null, hours: Int = 24, expected: Pair<String, Int>? = null) = withContext(Dispatchers.IO) {
    val process = if (mode == null) RootBackend.update(check) else RootBackend.updatePolicy(mode, hours)
    try {
        process.outputStream.use { out ->
            if (mode != null) {
                val prior = requireNotNull(expected)
                val request = JSONObject().put("mode",mode).put("hours",hours)
                    .put("expected", JSONObject().put("mode",prior.first).put("hours",prior.second))
                out.write(request.toString().toByteArray())
            }
        }
        check(process.waitFor(if (check) 320L else 20L, TimeUnit.SECONDS) && process.exitValue() == 0)
        val reply = process.inputStream.bufferedReader().use { it.readText() }
        require(reply.length <= 8192)
        JSONObject(reply)
    } finally { process.destroyForcibly() }
}

internal fun policyStillCurrent(previous: JSONObject?, observed: JSONObject): Boolean {
    val before = previous?.let { policyOf(it) } ?: return false
    return before == policyOf(observed)
}

internal fun policyOf(local: JSONObject): Pair<String, Int>? {
    val p = local.optJSONObject("policy") ?: return null
    val mode = p.getString("mode")
    val hours = p.getInt("hours")
    require(mode in listOf("manual", "notify", "automatic") && hours in 6..168)
    return mode to hours
}

internal fun engineStatus(data: JSONObject?, version: String?): String {
    if (data?.optBoolean("paused") == true) return "Engine stopped"
    generation(data?.optJSONObject("running"))?.let { return "Running · $it" }
    val parts = Regex("""([0-9]+[.][0-9]+[.][0-9]+)(?:-t[a-f0-9]{7,40})?(?:-reborn[.]r([1-9][0-9]{0,5}))?""")
        .matchEntire(version.orEmpty()) ?: return "Running version unavailable"
    val revision = parts.groupValues[2]
    return "Daemon reports · " + parts.groupValues[1] + if (revision.isEmpty()) "" else " r$revision"
}

internal fun generation(g: JSONObject?): String? {
    if (g == null) return null
    val v = g.optString("version")
    val r = g.optLong("patch")
    return if (v.matches(Regex("""[0-9]{1,6}(\.[0-9]{1,6}){2}""")) && r in 1L..999999L) "$v r$r" else null
}

private suspend fun follow(report: (JSONObject) -> Unit) = withContext(Dispatchers.IO) {
    val process = RootBackend.followUpdates()
    try {
        process.outputStream.close()
        process.inputStream.bufferedReader().use { input ->
            while (true) {
                val line = input.readLine() ?: break
                require(line.length <= 1024)
                val value = JSONObject(line)
                if (!value.optBoolean("Active")) break
                withContext(Dispatchers.Main) { report(value) }
            }
        }
    } finally { process.destroyForcibly() }
}

@Composable
private fun EngineProgress(event: JSONObject, stop: (String) -> Unit) {
    val done = event.optLong("Received")
    val size = event.optLong("Total")
    val rate = event.optLong("Rate")
    val phase = event.optString("Phase")
    Text(phase.replace('-', ' ').replaceFirstChar { it.uppercase() })
    if (phase == "downloading" && size > 0 && done in 0..size) {
        ByteTrack(done.toFloat()/size)
        Text(byteLabel(done) + " / " + byteLabel(size))
        if (rate > 0 && done < size) Text(byteLabel(rate) + "/s · about " + ((size-done+rate-1)/rate) + " s left")
    } else LinearProgressIndicator(Modifier.fillMaxWidth())
    val id = event.optString("ID")
    if (event.optBoolean("Cancelable") && id.matches(digestPattern)) {
        TextButton({ stop(id) }) { Text("Cancel update") }
    }
}

@Composable
internal fun UpdatePanel(engine: String?, applying: Boolean, initialOpen: Boolean, report:(String)->Unit, entryRevision: Int, request: (Control) -> Unit) {
    var open by rememberSaveable { mutableStateOf(initialOpen) }
    LaunchedEffect(entryRevision) {
        if (entryRevision > 0) open = true
    }
    var local by remember { mutableStateOf<JSONObject?>(null) }
    var result by remember { mutableStateOf<UpdateReview?>(null) }
    var working by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var live by remember { mutableStateOf<JSONObject?>(null) }
    var details by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val uri = LocalUriHandler.current
    var editing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    suspend fun load(check: Boolean, policy: Pair<String, Int>? = null) {
        if (working != null || applying) return
        error = null
        working = when {
            check -> "Checking signed metadata…"
            policy != null -> "Saving policy…"
            else -> "Reading installed generation…"
        }
        report("")
        result = null
        try {
            if (policy != null) {
                val observed = updateReply(false)
                if (!policyStillCurrent(local, observed)) {
                    local = observed
                    error = "Policy changed outside this screen. Review the current settings before saving again."
                    return
                }
                updateReply(false, policy.first, policy.second, policyOf(observed))
            }
            var checkFailed = false
            val remote = if (check) try { updateReply(true) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { checkFailed = true; null } else null
            val data = updateReply(false)
            if (policy != null) require(policyOf(data) == policy)
            policyOf(data)
            val checked=review(data,remote)
            result = if (checkFailed && data.optJSONObject("last")?.optString("result") in
                listOf("current","available","activated","rolled-back")) {
                UpdateReview("This check did not finish. The last recorded result is shown below.", emptyList())
            } else checked
            report(if(remote?.optBoolean("available")==true && checked.actions.any { it.title.startsWith("Install daemon") }) checked.message else "")
            local = data
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            local = null
            error = if (policy != null) "Policy not confirmed. Refresh to check for competing changes. Older controllers require reborn update policy in Termux."
                else "Could not confirm the installed generation or policy. Check module access and retry."
        } finally { working = null }
    }
    LaunchedEffect(open, applying) {
        live = null
        if (!open) return@LaunchedEffect
        if (!applying) load(false) else delay(500)
        if (applying || error != null) {
            var seen = false
            try {
                repeat(if (applying) 3 else 1) { attempt ->
                    if (!seen) {
                        if (attempt > 0) delay(650)
                        follow { seen = true; live = it; error = null }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Older controllers have no watch command. */ }
            live = null
            if (seen && !applying) { delay(300); load(false) }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) update@ {
        FocusLine(Mark.UPDATE,"Tailscale engine","Notify only checks for compatible signed versions. Automatic can restart your engine to install one. Manual waits for you. This does not update TailBridge or the module framework.")
        val runtime = if (applying || live != null) "Confirming status…" else engineStatus(local, engine)
        Observation("Running engine",if (details) runtime else runtime.replace(Regex(" r[0-9]+$"), ""))
        val event = live
        if (event != null) {
            EngineProgress(event) { id ->
                scope.launch {
                    val accepted = withContext(Dispatchers.IO) {
                        runCatching {
                            val process = RootBackend.cancelUpdate(id)
                            try { process.waitFor(10, TimeUnit.SECONDS) && process.exitValue()==0 }
                            finally { process.destroyForcibly() }
                        }.getOrDefault(false)
                    }
                    if (!accepted) error = "Cancellation unconfirmed. Activation may already have started."
                }
            }
        } else if (working != null || applying) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(working ?: "Confirming the change…")
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val enabled = working == null && !applying && live == null
        val data = local
        if (data == null) {
            SoftAction(enabled = enabled, onClick = { scope.launch { load(false) } }) { Text("Check again") }
            return@update
        }
        val installed = generation(data.optJSONObject("installed"))
        val cached = data.optJSONObject("cached")
        val lastBuild = generation(cached)
        if (data.optBoolean("recovery")) {
            Text(when (data.optString("transaction")) {
                "prepared", "quiescing" -> "Update interrupted before selection. Keep the current engine and run reborn update recover, then check again."
                "switching", "switched" -> "Engine selection needs verification. Preserve enrollment and inspect reborn update status before recovery."
                else -> updateOutcome("recovery-required")
            }, color=MaterialTheme.colorScheme.error)
            TextButton(onClick={scope.launch { load(false) }},enabled=enabled) { Text("Recheck recovery") }
            return@update
        }
        if (details && installed != null && data.optJSONObject("running") == null)
            Observation("Installed",installed)
        if (lastBuild != null && data.optLong("bytes") > 0) {
            Observation("Last signed version","$lastBuild · " + byteLabel(data.getLong("bytes")))
            val version = cached!!.getString("version")
            TextButton({ runCatching { uri.openUri("https://github.com/tailscale/tailscale/releases/tag/v$version") }
                .onFailure { error = "No browser available." } }) { Text("Upstream release notes") }
        }
        if (data.optBoolean("trusted")) Text("Installing restarts Tailscale. The app and module stay unchanged.",style=MaterialTheme.typography.bodySmall)
        val last = data.optJSONObject("last")
        if (details && last != null && last.optLong("attempt") > 0) {
            val fmt = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
            Text("Last attempt · " + fmt.format(java.util.Date(last.getLong("attempt") * 1000)))
            if (last.optLong("verified") > 0) Text("Last verified · ${last.optString("version")} · " +
                fmt.format(java.util.Date(last.getLong("verified") * 1000)))
            if (data.optLong("next") > 0) Text("Next eligible check · " + fmt.format(java.util.Date(data.getLong("next") * 1000)))
            Text("Last result · " + last.optString("result").replace('-', ' '))
        }
        val policy = policyOf(data)
        if (policy != null && (data.optBoolean("trusted") || details)) {
            OutlineAction(enabled = enabled, onClick = { editing = true }) {
                Text("Update policy · " + when (policy.first) {
                    "manual" -> "Manual only"
                    "notify" -> "Notify only · ${policy.second} h"
                    else -> "Automatic every ${policy.second} h"
                })
            }
            if (editing) PolicyDialog(policy) { next ->
                editing = false
                if (next != null) scope.launch { load(false, next) }
            }
        }
        result?.let { review ->
            if (enabled) Text(review.message, modifier=Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            if (data.optBoolean("trusted")) PrimaryAction(enabled = enabled, onClick = { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); scope.launch { load(true) } }) {
                Text("Check now")
            }
            for (op in review.actions) TextButton(enabled = enabled, onClick = { request(op) }) { Text(op.title) }
        }
        val manager = context.getSystemService(NotificationManager::class.java)
        val alerts = manager?.areNotificationsEnabled()==true &&
            manager.getNotificationChannel("engine-updates")?.importance != NotificationManager.IMPORTANCE_NONE
        TextButton({
            runCatching { context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)) }.onFailure { error="Open notification settings manually." }
        }) { Text(if (alerts) "Manage notifications" else "Alerts disabled · Open settings") }
        TextButton({ details = !details }) { Text(if (details) "Hide components and history" else "Components and history") }
        if (details) {
            Text("TailBridge ${BuildConfig.VERSION_NAME} · ${BuildConfig.BUILD_TYPE}")
            Text("Module · " + data.optString("moduleCode","Compatibility unconfirmed"))
            Text("App and framework upgrades are separate. This controller manages only the engine.")
            Text("Channel · " + (data.optJSONObject("installed")?.optString("channel") ?: "No signed channel configured"))
            Text("Active ID · " + data.getString("active").take(12))
            Text("Previous · " + (generation(data.optJSONObject("previous")) ?: "None verified"))
            if (data.optString("rollback").isEmpty()) Text("Rollback requires an intact previous engine and unchanged compatible state.")
            val history = data.optJSONArray("history")
            val format = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
            for (i in 0 until (history?.length() ?: 0)) {
                val item = history!!.getJSONObject(i)
                val build = item.optString("Version").takeIf { it.isNotBlank() }?.let { "$it r" + item.optLong("Patch") } ?: ""
                Text(format.format(java.util.Date(item.getLong("At")*1000)) + " · " + item.getString("Result").replace('-', ' ') + " " + build)
            }
        }
    }
}

@Composable
private fun PolicyDialog(initial: Pair<String, Int>, done: (Pair<String, Int>?) -> Unit) {
    var mode by rememberSaveable { mutableStateOf(initial.first) }
    var hours by rememberSaveable { mutableStateOf(initial.second.toString()) }
    AlertDialog(onDismissRequest = { done(null) }, title = { Text("Engine update policy") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                for ((key, label) in listOf("manual" to "Manual only", "notify" to "Notify only", "automatic" to "Automatic installation")) {
                    Surface(onClick={mode=key},shape=MaterialTheme.shapes.medium,
                        color=if(mode==key)MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Row(Modifier.fillMaxWidth().padding(12.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically,
                            horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                            RadioButton(mode==key,null)
                            Text(label,style=MaterialTheme.typography.titleMedium)
                        }
                    }
                }
                if (mode != "manual") OutlinedTextField(hours, { hours = it.take(3) }, singleLine = true,
                    label = { Text("Check interval · 24–168 hours") }, isError = hours.toIntOrNull() !in 24..168)
                Text(when (mode) {
                    "automatic" -> "Approved updates can restart the daemon and interrupt connections after the safety delay."
                    "notify" -> "The module checks periodically. You decide when to install. Alerts require notifications."
                    else -> "Scheduled checks are disabled. You can still check manually."
                })
            }
        }, dismissButton = { TextButton({ done(null) }) { Text("Cancel") } },
        confirmButton = { PrimaryAction(enabled = mode == "manual" || hours.toIntOrNull() in 24..168, onClick = {
            done(mode to if (mode == "manual") initial.second.coerceAtLeast(24) else hours.toInt())
        }) { Text(if (mode == "automatic") "Allow automatic installs" else "Save") } })
}
