package com.paras.tailbridge

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

// The receiver reports device-wide batches. It does not attest a sender or account.
internal data class Arrival(val time: Long, val files: Int)
internal fun arrivals(raw: String) = raw.lineSequence().take(30).mapNotNull {
    val time = it.substringBefore(',').toLongOrNull() ?: return@mapNotNull null
    val count = it.substringAfter(',', "").toIntOrNull() ?: return@mapNotNull null
    if (time > 0 && count > 0) Arrival(time, count) else null
}.toList()

internal data class Inbound(val count: Int, val received: Long, val total: Long, val at: Long) {
    val fraction: Float? get() = if (total > 0 && received in 0..total)
        (received.toDouble() / total).toFloat() else null
}
internal object ReceiptEvents {
    val incoming = MutableStateFlow<Inbound?>(null)
    val revision = MutableStateFlow(0L)
    private fun prefs(context: Context) = context.getSharedPreferences("arrival_counts", Context.MODE_PRIVATE)
    fun read(context: Context) = arrivals(prefs(context).getString("history", "").orEmpty())

    @Synchronized fun record(context: Context, event: Arrival?): Boolean {
        val keep = if (event == null) emptyList() else listOf(event) + read(context).take(29)
        val ok = prefs(context).edit().putString("history", keep.joinToString("\n") { "${it.time},${it.files}" }).commit()
        revision.value++
        return ok
    }
}

internal fun receiveReport(raw: String, exit: Int): String {
    val data = org.json.JSONObject(raw)
    require(data.opt("contract") == 1)
    when (data.optString("error")) {
        "busy" -> return "Already receiving. Check the folder shortly."
        "publisher unavailable" -> return "Verified receiver unavailable. Check the module version."
    }
    val published = data.getInt("published")
    val pending = data.getInt("pending")
    val collection = data.getString("collection")
    require(published >= 0 && pending >= 0 && collection in setOf("ok", "failed", "storage"))
    require((exit == 0) == (pending == 0 && collection == "ok"))
    if (exit == 0 && published == 0) return "No new files found."
    return buildString {
        append("Published: $published.")
        if (pending > 0) append(" Pending: $pending. Check storage and folder access.")
        if (collection == "failed") append(" Collection failed. Check the daemon and available storage.")
        if (collection == "storage") append(" Check receive folder access.")
    }
}

private suspend fun receiveNow() = withContext(Dispatchers.IO) {
    val child = RootBackend.receive()
    try {
        child.outputStream.close()
        if (!child.waitFor(90, java.util.concurrent.TimeUnit.SECONDS))
            return@withContext "No result yet. A large file may still be processing. Check the receiving folder before trying again."
        receiveReport(child.inputStream.bufferedReader().use { it.readLine().orEmpty() }, child.exitValue())
    } finally { child.destroy() }
}

@Composable
internal fun ArrivalsPanel(canCheck: Boolean, preferences: Boolean = false) {
    val context = LocalContext.current
    val event by ReceiptEvents.incoming.collectAsStateWithLifecycle()
    val revision by ReceiptEvents.revision.collectAsStateWithLifecycle()
    var resumed by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { resumed++; onPauseOrDispose {} }
    var history by remember { mutableStateOf<List<Arrival>?>(null) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var clear by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf("") }
    var receiving by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    LaunchedEffect(revision, resumed) {
        if (preferences) history = withContext(Dispatchers.IO) { ReceiptEvents.read(context) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (!preferences) {
        event?.let { sample ->
            var stale by remember(sample) { mutableStateOf(SystemClock.elapsedRealtime() - sample.at >= 20000) }
            LaunchedEffect(sample) {
                delay((sample.at + 20000 - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                stale = true
            }
            if (stale) Text("No recent progress. Check the receiving folder for completed files.")
            else {
                val fraction = sample.fraction
                Text("${sample.count} incoming · " + byteLabel(sample.received) +
                    if (fraction == null) "" else " of " + byteLabel(sample.total))
                if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                if (sample.received == sample.total) Text("Waiting for publication")
            }
        }
        TextButton({
            val root = DocumentsContract.buildDocumentUri(context.packageName + ".docs", LOCAL_ROOT)
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(root, DocumentsContract.Document.MIME_TYPE_DIR)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                problem = ""
            } catch (_: Exception) { problem = "Choose the folder again or open the receiving location in Files." }
        }) { Text("Open receiving folder") }
        if (problem.isNotEmpty()) Text(problem, color = MaterialTheme.colorScheme.error)
        } else {
        Text("Inbox recovery", style = MaterialTheme.typography.titleMedium)
        Text("Files arrive automatically. Retry if something is missing.", style = MaterialTheme.typography.bodySmall)
        TextButton(enabled = canCheck && !receiving, onClick = {
            if (receiving) return@TextButton
            receiving = true
            result = ""
            scope.launch {
                try {
                    result = receiveNow()
                    ReceiptEvents.revision.value++
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    result = "Result unknown. Check root access, module and receiving folder."
                } finally { receiving = false }
            }
        }) { if (receiving) CircularProgressIndicator(Modifier.size(20.dp))
            Text(if (receiving) "Checking inbox…" else "Check inbox") }
        if (result.isNotEmpty()) Text(result)
        history?.takeIf { it.isNotEmpty() }?.let { rows ->
            Topic("Arrival history", "Counts include all accounts on this phone.") {
                val format = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
                for (row in rows.take(if (expanded) 30 else 2)) {
                    Text(format.format(Date(row.time)) + " · " + if (row.files == 1) "1 file received" else "${row.files} files received")
                }
                if (rows.size > 2) TextButton({ expanded = !expanded }) { Text(if (expanded) "Show fewer" else "Show all arrivals") }
                TextButton({ clear = true }) { Text("Clear batch counts") }
            }
        }
    }
    }
    if (clear) AlertDialog(onDismissRequest = { clear = false },
        title = { Text("Clear batch counts?") }, text = { Text("Only the saved counts and dates are removed. Your files stay in place.") },
        confirmButton = { TextButton({
            clear = false
            scope.launch {
                if (!withContext(Dispatchers.IO) { ReceiptEvents.record(context, null) }) problem = "Could not save the change."
            }
        }) { Text("Clear") } }, dismissButton = { TextButton({ clear = false }) { Text("Cancel") } })
}
