package com.paras.tailbridge

import android.content.Context
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import android.net.Uri
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

@Composable
internal fun RecoveryPanel(account: Enrollment?) {
    val context = LocalContext.current
    val store = remember { context.getSharedPreferences("transfers", Context.MODE_PRIVATE) }
    val version by Transfers.revision.collectAsStateWithLifecycle()
    var jobs by remember(account) { mutableStateOf(emptyMap<String, String>()) }
    var specs by remember(account) { mutableStateOf(emptyMap<String, SavedJob>()) }
    var missing by remember { mutableStateOf(emptySet<String>()) }
    var message by remember(account) { mutableStateOf("") }
    var pending by remember { mutableStateOf<String?>(null) }
    var remove by remember { mutableStateOf<String?>(null) }
    var selection by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val progress = remember { kotlinx.coroutines.flow.MutableStateFlow<Preparation?>(null) }
    var checking by remember { mutableStateOf<Job?>(null) }
    val activity = LocalActivity.current ?: return
    LaunchedEffect(version, account) {
        val all = withContext(Dispatchers.IO) { store.all }
        val decoded = withContext(Dispatchers.Default) {
            all.entries.mapNotNull { (key, raw) ->
                if (!key.startsWith("spec.") || raw !is String) null
                else runCatching { key.removePrefix("spec.") to SavedJob.decode(raw) }.getOrNull()
            }.toMap()
        }
        specs = decoded.filterValues { it.account == account }
        jobs = pendingJobs(all).filterKeys { !Transfers.owns(it) && (it in specs || "spec.$it" !in all) }
        val retained = withContext(Dispatchers.IO) {
            context.contentResolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri.toString() }.toSet()
        }
        missing = specs.filter { (key, job) -> neededSources(job.sources.size, jobs[key]).any { job.sources[it].uri !in retained } }.keys
    }
    fun retry(key: String, picked: List<Uri>? = null) {
        val spec = specs[key] ?: return
        val prior = jobs[key] ?: return
        if (pending != null || Transfers.owns(key)) return
        pending = key
        message = ""
        progress.value = null
        checking = scope.launch {
            try {
                val batch = context.restoreJob(key, spec, prior, picked) { progress.value = it }
                ensureActive()
                checking = null
                Transfers.request(activity, batch)
                if (withTimeoutOrNull(8000) { batch.accepted.first { it } } != true) {
                    if (!batch.accepted.value) Transfers.release(batch)
                    message = "Handoff unconfirmed. Check the queue before retrying."
                }
            } catch (e: CancellationException) { throw e }
            catch (e: SourceIssue) { message = e.message.orEmpty() }
            catch (_: SecurityException) { message = "Source permission required. Choose the original selection again." }
            catch (_: java.io.FileNotFoundException) { message = "Source unavailable. Locate the original files." }
            catch (_: Exception) { message = "Cannot resume. Check the account, recipients and original file contents." }
            finally { pending = null; checking = null; progress.value = null }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        selection?.let { if (uris.isNotEmpty()) retry(it, uris) }
        selection = null
    }
    val tree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        selection?.let { if (uri != null) retry(it, listOf(uri)) }
        selection = null
    }
    if (jobs.isNotEmpty()) FocusLine(Mark.PULSE,"Needs attention","Check the destination first. Retry only confirmed unsent files. An uncertain transfer may have arrived. Removing a checkpoint cannot recall a file.")
    if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.error)
    for ((slot, summary) in jobs) key(slot) {
        val spec = specs[slot]
        var expanded by rememberSaveable { mutableStateOf(false) }

        val valid = spec != null && runCatching {
            DeliveryQueue(spec.sources.size, spec.peers.size, summary)
        }.isSuccess
        val retryable = valid && summary.any { it == '-' || it == 'F' }
        RoundedGroup {
            val status = when {
                !valid -> "Unverified checkpoint"
                !retryable && '?' !in summary -> "Accepted by sender"
                '?' in summary -> "Uncertain outcome"
                'F' in summary -> "Failed before sending"
                store.getString("state.$slot", "") == "Cancelled" -> "Cancelled"
                slot in missing -> "Check source permission"
                else -> "Interrupted"
            }
            Text(status, style = MaterialTheme.typography.titleSmall)
            Text(spec?.sources?.firstOrNull()?.name ?: "Legacy checkpoint · verify receipt before removing. Source identity unavailable.")
            Text("${summary.count { it == 'A' }} accepted · ${summary.count { it == '?' }} uncertain · ${summary.count { it == '-' || it == 'F' }} retryable")
            if (valid) TextButton({ expanded = !expanded }) { Text(if (expanded) "Hide details" else "Review outcomes") }
            if (expanded && valid) {
                val rows = remember(summary) { DeliveryQueue.details(summary) }
                var page by rememberSaveable(slot) { mutableIntStateOf(0) }
                val width = spec.sources.size
                val outcomes = summary.substringAfter('/')
                val count = outcomes.length
                for (i in page * 12 until minOf(count, (page + 1) * 12)) {
                    val index = i / width
                    if (i % width == 0 || i % 12 == 0) {
                        Text(rows[index])
                        Text(spec.peers[index], style = MaterialTheme.typography.labelMedium)
                    }
                    Text(spec.sources[i % width].name + " · " + when (outcomes[i]) {
                        'A' -> "Accepted by sender"
                        '?' -> "Uncertain · verify at recipient"
                        'F' -> "Failed before send"
                        else -> "Unstarted"
                    })
                }
                if (count > 12) Row {
                    TextButton({ page-- }, enabled = page > 0) { Text("Previous") }
                    TextButton({ page++ }, enabled = (page + 1) * 12 < count) { Text("Next") }
                }
            }
            if (retryable) {
                if (pending == slot && checking != null) {
                    VerificationStatus(progress)
                    TextButton({ checking?.cancel() }) { Text("Cancel verification") }
                }
                PrimaryAction({ retry(slot) }, enabled = pending == null) {
                    if (pending == slot) { CircularProgressIndicator(Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)) }
                    Text(if (pending != slot) "Retry safe transfers" else if (checking != null) "Checking sources…" else "Updating…")
                }
                val needed = neededSources(spec.sources.size, summary)
                if (slot in missing || 'F' in summary) Text("Choose the original " +
                    (if (spec.sources.first().folder) "folder" else "files in order") +
                    ". Use a local copy if the provider only opens once.")
                Text("Required · " + needed.take(3).joinToString { spec.sources[it].name } +
                    if (needed.size > 3) " and ${needed.size - 3} more" else "")
                TextButton({
                    selection = slot
                    if (spec.sources.first().folder) tree.launch(null) else picker.launch(arrayOf("*/*"))
                }, enabled = pending == null) { Text("Choose sources and retry") }
            }
            TextButton({ remove = slot }, enabled = pending == null) { Text("Remove checkpoint") }
        }
    }
    remove?.let { slot ->
        AlertDialog(onDismissRequest = { remove = null }, title = { Text("Remove saved transfer?") },
            text = { Text("Files remain in place. Losing the retry record can cause duplicate sends later.") },
            confirmButton = { TextButton({
                val expected = jobs[slot]
                val manifest = specs[slot]
                if (pending == null && expected != null && !Transfers.owns(slot)) {
                    pending = slot
                    scope.launch {
                        try {
                            val removed = withContext(Dispatchers.IO) {
                                if (!TransferGate.beginControl()) return@withContext false
                                try {
                                    synchronized(SourceGrants) {
                                        val raw = store.getString("spec.$slot", null)
                                        if (pendingJobs(store.all)[slot] != expected ||
                                            raw?.let(SavedJob::decode) != manifest) return@synchronized false
                                        val edit = store.edit().remove(jobSlot(slot)).remove("spec.$slot").remove("state.$slot")
                                        if (store.getString("pendingKey", null) == slot) edit.remove("pendingKey").remove("pendingPairs")
                                        edit.commit().also { ok -> if (ok) SourceGrants.prune(context.applicationContext) }
                                    }
                                } finally { TransferGate.endControl() }
                            }
                            if (!removed) message = "Transfer active or changed. Review the queue before removing."
                        } catch (_: Exception) { message = "Could not confirm removal. Review saved transfers." }
                        finally { pending = null; Transfers.changed() }
                    }
                }
                remove = null
            }) { Text("Remove") } }, dismissButton = { TextButton({ remove = null }) { Text("Cancel") } })
    }
}


@Composable
internal fun VerificationStatus(progress: kotlinx.coroutines.flow.StateFlow<Preparation?>) {
    val state by progress.collectAsStateWithLifecycle()
    val item = state ?: return
    val context = LocalContext.current
    val fraction = item.fraction
    val amount = android.text.format.Formatter.formatShortFileSize(context, item.bytes)
    val label = if (fraction == null) amount else "$amount · ${(fraction * 100).toInt()}%"
    Text("Verifying ${item.name}", maxLines = 1, overflow = TextOverflow.Ellipsis,
        style = MaterialTheme.typography.labelLarge)
    val bar = Modifier.fillMaxWidth().semantics { stateDescription = label }
    if (fraction == null) LinearProgressIndicator(bar)
    else LinearProgressIndicator(progress = { fraction }, modifier = bar)
    Text(label, style = MaterialTheme.typography.bodySmall)
}
