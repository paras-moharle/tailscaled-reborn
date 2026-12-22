package com.paras.tailbridge

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal fun folderFromTree(id: String, primary: String): String {
    val volume = id.substringBefore(':')
    val relative = id.substringAfter(':', "")
    require(relative.isNotEmpty() && relative.split('/').all { it.isNotBlank() && it != "." && it != ".." })
    val base = when (volume) {
        "primary", "emulated" -> primary
        "home" -> "$primary/Documents"
        else -> "/storage/$volume"
    }
    val path = "$base/$relative"
    val dir = requireNotNull(localFolder(path, primary))
    require(matchesReceiveTree(id, dir, primary))
    return dir.path
}

private suspend fun receivePath(path: String? = null, expected: String? = null) = withContext(Dispatchers.IO) {
    val child = RootBackend.folder(path != null)
    try {
        child.outputStream.use { if (path != null) it.write(JSONObject().put("Expected", requireNotNull(expected)).put("Folder", path).toString().toByteArray()) }
        check(child.waitFor(10, TimeUnit.SECONDS) && child.exitValue() == 0)
        val data = JSONObject(child.inputStream.bufferedReader().use { it.readText() })
        require(data.opt("Contract") == 1)
        data.getString("Folder").also { require(path == null || it == path) }
    } finally { child.destroyForcibly() }
}

@Composable
internal fun ReceiveFolder() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var current by remember { mutableStateOf<String?>(null) }
    var reading by remember { mutableStateOf(true) }
    var revision by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    val primary = Environment.getExternalStorageDirectory().path
    fun update(tree: Uri?) {
        val expected = current ?: return
        if (busy || reading) return
        busy = true
        scope.launch {
            try {
                val folder = withContext(Dispatchers.IO) {
                    if (tree == null) return@withContext "$primary/Download/Tailscale"
                    require(tree.authority == "com.android.externalstorage.documents" && tree.scheme == "content")
                    val path = folderFromTree(DocumentsContract.getTreeDocumentId(tree), primary)
                    context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    path
                }
                val actual = receivePath()
                if (actual != expected) {
                    current = actual
                    message = "The module folder changed. Review it before choosing again."
                    return@launch
                }
                current = receivePath(folder, expected)
                val saved = withContext(Dispatchers.IO) {
                    context.getSharedPreferences("tailbridge", Context.MODE_PRIVATE).edit()
                        .putString("receive_dir", folder).putString("receive_uri", tree?.toString()).commit()
                }
                check(saved)
                context.contentResolver.notifyChange(DocumentsContract.buildRootsUri("${context.packageName}.docs"), null)
                message = "New deliveries use this folder from the next receiver sweep. Existing files stay in place."
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "Folder change unconfirmed. Refresh before retrying. Older modules require reborn folder in Termux." }
            finally { busy = false }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) update(uri)
    }
    LaunchedEffect(revision) {
        try { current = receivePath() } catch (e: CancellationException) { throw e }
        catch (_: Exception) { current = null }
        finally { reading = false }
    }
    Column {
        Text("Receive folder", style = MaterialTheme.typography.titleMedium)
        Text(if (reading) "Checking folder…" else current?.trimEnd('/')?.substringAfterLast('/') ?: "Folder unavailable")
        current?.let { path -> Topic("Folder location") { Text(path) } }
        if(current == null) TextButton({ reading = true; message = ""; revision++ }, enabled = !reading && !busy) { Text("Refresh folder") }
        SoftAction({ try { picker.launch(null) } catch (_: Exception) { message="Android folder picker unavailable." } }, enabled = !busy && !reading && current != null) { Text("Choose folder") }
        TextButton({ confirmReset = true }, enabled = !busy && !reading && current != null) { Text("Use Downloads/Tailscale") }
        if (confirmReset) AlertDialog(onDismissRequest = { confirmReset = false },
            title = { Text("Reset receiving folder?") },
            text = { Text("New files will go to Downloads/Tailscale. Existing files stay in place.") },
            confirmButton = { TextButton({ confirmReset = false; update(null) }) { Text("Reset") } },
            dismissButton = { TextButton({ confirmReset = false }) { Text("Cancel") } })
        if (message.isNotBlank()) Text(message)
    }
}
