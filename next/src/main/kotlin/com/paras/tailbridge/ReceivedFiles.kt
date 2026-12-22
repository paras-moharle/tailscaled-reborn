package com.paras.tailbridge

import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject

internal data class Received(val id: String, val name: String, val original: String, val folder: String,
    val hash: String, val size: Long, val at: Long, val deviceWide: Boolean)

internal fun receivedRows(raw: String, owner: Enrollment?): List<Received> {
    val data = JSONObject(raw)
    require(data.getInt("Contract") == 1)
    val files = data.getJSONArray("Files")
    require(files.length() <= 30)
    val scope = owner?.let {
        MessageDigest.getInstance("SHA-256").digest("${it.selfId}/${it.userId}".toByteArray())
            .joinToString("") { b -> "%02x".format(b) }
    }
    return (0 until files.length()).mapNotNull {
        val file = files.getJSONObject(it)
        val account = file.getString("Account")
        if (account.isNotEmpty() && account != scope) return@mapNotNull null
        require(file.getString("Outcome") == "published")
        Received(file.getString("ID"), file.getString("Published"), file.getString("Original"),
            file.getString("Folder"), file.getString("Hash"), file.getLong("Bytes"), file.getLong("At"),
            account.isEmpty()).also { row ->
            require(row.id.matches(Regex("[0-9a-f]{32}")) && localName(row.name) &&
                row.size >= 0 && row.at > 0 && row.hash.matches(Regex("[A-Za-z0-9_-]{43}")))
        }
    }.distinctBy { it.id }
}

private suspend fun history(owner: Enrollment?, remove: List<String>) = withContext(Dispatchers.IO) {
    val child = RootBackend.receipts(remove.isNotEmpty())
    try {
        val output = async {
            child.inputStream.use { input ->
                val bytes = ByteArray(513 * 1024)
                var n = 0
                while (n < bytes.size) {
                    val count = input.read(bytes, n, bytes.size - n)
                    if (count < 0) break
                    n += count
                }
                check(n < bytes.size)
                String(bytes, 0, n, Charsets.UTF_8)
            }
        }
        child.outputStream.use { if (remove.isNotEmpty()) it.write(JSONArray(remove).toString().toByteArray()) }
        check(child.waitFor(8, TimeUnit.SECONDS) && child.exitValue() == 0)
        receivedRows(output.await(), owner).also { rows -> check(rows.none { it.id in remove }) }
    } finally { child.destroyForcibly() }
}

internal fun receivingDocumentId(path: String, primary: String): String {
    val folder = requireNotNull(localFolder(path, primary))
    val id = if (path.startsWith("$primary/")) "primary:" + path.removePrefix("$primary/")
        else path.removePrefix("/storage/").replaceFirst("/", ":")
    require(matchesReceiveTree(id, folder, primary))
    return id
}

private data class InboxRequest(val row: Received, val choose: Boolean, val share: Boolean, val delete: Boolean)

private class FolderAccess : java.io.IOException()

private suspend fun Context.verifiedFile(row: Received, deleting: Boolean): Uri {
    val inbox = Inbox(this)
    if (inbox.directory.path != row.folder) throw SourceIssue("The receiving folder changed. Find ${row.name} in the previous folder.")
    val tree = inbox.tree
    val uri = if (tree != null) {
        DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree).trimEnd('/') + "/" + row.name)
    } else Uri.Builder().scheme("content").authority("$packageName.files").appendPath(row.name).build()
    if (deleting) {
        if (tree == null || contentResolver.persistedUriPermissions.none { it.uri == tree && it.isWritePermission })
            throw FolderAccess()
        val fields = arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE, Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS)
        contentResolver.query(uri, fields, null, null, null)?.use {
            if (it.count != 1 || !it.moveToFirst()) throw java.io.FileNotFoundException()
            if (it.getString(0) != row.name || it.isNull(1) || it.getLong(1) != row.size ||
                it.getString(2) == Document.MIME_TYPE_DIR || it.getInt(3) and Document.FLAG_SUPPORTS_DELETE == 0)
                throw SourceIssue("This item changed or cannot be deleted. Check the receiving folder.")
        } ?: throw FolderAccess()
    }
    val task = currentCoroutineContext()
    val hash = checkNotNull(contentResolver.openInputStream(uri)).use {
        fingerprint(it, ByteArray(65536)) { task.ensureActive() }
    }
    if (java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(hash) != row.hash)
        throw SourceIssue("${row.name} has changed since arrival. Open the receiving folder to inspect it.")
    task.ensureActive()
    return uri
}

private suspend fun Context.fileAction(row: Received, share: Boolean, choose: Boolean) = withContext(Dispatchers.IO) {
    val uri = verifiedFile(row, false)
    val mime = mime(row.name)
    val action = if (share) Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
        else Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
    action.clipData = ClipData.newRawUri(null, uri)
    action.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    if (choose || share) Intent.createChooser(action, null) else action
}

@Composable
internal fun ReceivedFiles(owner: Enrollment?) = key(owner) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val revision by ReceiptEvents.revision.collectAsStateWithLifecycle()
    var rows by remember { mutableStateOf(emptyList<Received>()) }
    var pending by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(emptyList<String>()) }
    var expanded by remember { mutableStateOf(true) }
    var refresh by remember { mutableIntStateOf(0) }
    val date = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    var note by remember { mutableStateOf<String?>(null) }
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    note?.let { body ->
        AlertDialog(onDismissRequest={ note=null },title={Text("Text preview")},
            text={ androidx.compose.foundation.lazy.LazyColumn { item { Text(body.take(6000)) }
                if(body.length>6000) item { Text("Preview shortened. Copy includes the complete text.") } } },
            confirmButton={TextButton({
                clipboard.setText(androidx.compose.ui.text.AnnotatedString(body))
                note=null
            }) {Text("Copy text")}},
            dismissButton={TextButton({note=null}) {Text("Close")}})
    }
    fun run(action: suspend () -> Unit) {
        if (pending) return
        pending = true
        message = ""
        scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "Check module access and refresh. Displayed history may be stale." }
            finally { pending = false }
        }
    }
    var reconnect by remember { mutableStateOf<InboxRequest?>(null) }
    var picking by remember { mutableStateOf(false) }
    var deletion by remember { mutableStateOf<Received?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        val request = reconnect
        picking = false
        reconnect = null
        if (tree != null && request != null) run {
            val row = request.row
            try {
                withContext(Dispatchers.IO) {
                    require(tree.scheme == "content" && tree.authority == "com.android.externalstorage.documents")
                    val path = folderFromTree(DocumentsContract.getTreeDocumentId(tree), android.os.Environment.getExternalStorageDirectory().path)
                    require(path == row.folder && context.folder().path == path)
                    val resolver = context.contentResolver
                    resolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    if (request.delete && context.checkUriPermission(tree, android.os.Process.myPid(), android.os.Process.myUid(), Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED)
                        resolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    check(context.getSharedPreferences("tailbridge", Context.MODE_PRIVATE).edit()
                        .putString("receive_uri", tree.toString()).commit())
                    check(Inbox(context).tree == tree)
                }
                if (row !in history(owner, emptyList())) throw SourceIssue("History changed. Refresh files and try again.")
                if (request.delete) deletion = row
                else context.startActivity(context.fileAction(row, request.share, request.choose))
            } catch (e: CancellationException) { throw e }
            catch (e: SourceIssue) { message = e.message.orEmpty() }
            catch (_: android.content.ActivityNotFoundException) { message = "Install an app that opens this file type." }
            catch (_: java.io.FileNotFoundException) { message = "Can’t find ${row.name}. Check the receiving folder." }
            catch (_: Exception) { message = "Tap the file again and choose ${java.io.File(row.folder).name}." }
        }
    }
    fun perform(row: Received, choose: Boolean = false, share: Boolean = false, delete: Boolean = false) = run {
        reconnect = null
        try {
            if (!delete) context.startActivity(context.fileAction(row, share, choose))
            else {
                if (row !in history(owner, emptyList())) throw SourceIssue("History changed. Refresh files and try again.")
                withContext(Dispatchers.IO) {
                    val uri = context.verifiedFile(row, true)
                    if (!DocumentsContract.deleteDocument(context.contentResolver, uri))
                        throw SourceIssue("Deletion could not be confirmed. Check the receiving folder.")
                }
                rows = rows.filterNot { it.id == row.id }
                rows = history(owner, listOf(row.id))
            }
        } catch (e: CancellationException) { throw e }
        catch (e: SourceIssue) { message = e.message.orEmpty() }
        catch (_: android.content.ActivityNotFoundException) { message = "Install an app that can open this type of file." }
        catch (e: Exception) {
            if (e is SecurityException || e is java.io.IOException) {
                val needsAccess = e is FolderAccess || withContext(Dispatchers.IO) {
                    runCatching { Inbox(context).tree == null }.getOrDefault(false)
                }
                if (needsAccess) reconnect = InboxRequest(row, choose, share, delete)
                else message = "Can’t read ${row.name}. Check the receiving folder."
            } else message = "Couldn’t finish this action. Check the folder and refresh files."
        }
    }
    deletion?.let { row ->
        AlertDialog(onDismissRequest = { deletion = null }, title = { Text("Delete ${row.name}?") },
            text = { Text("This permanently deletes this file from the receiving folder and removes its history entry.") },
            confirmButton = { TextButton({ deletion = null; perform(row, delete = true) }, enabled = !pending) {
                Text("Delete file", color = MaterialTheme.colorScheme.error)
            } }, dismissButton = { TextButton({ deletion = null }) { Text("Cancel") } })
    }
    LaunchedEffect(revision, refresh) {
        snapshotFlow { pending }.first { !it }
        run { rows = history(owner, emptyList()) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (pending) LinearProgressIndicator(Modifier.fillMaxWidth())
        else if (rows.isEmpty() && message.isEmpty()) QuietState(Mark.FOLDER,"No received files yet","Files sent to this phone with Taildrop will appear here.")
        if (message.isNotEmpty()) Text(message, color = MaterialTheme.colorScheme.error)
        if (!picking) reconnect?.let { request ->
            val name = java.io.File(request.row.folder).name
            AlertDialog(
                onDismissRequest = { reconnect = null },
                title = { Text(if (request.delete) "Allow file deletion?" else "Open received files?") },
                text = {
                    Text("In Android, select “$name” and tap “Use this folder”. " +
                        if (request.delete) "You’ll confirm the file before it’s deleted."
                        else "TailBridge will remember this folder and open your file.")
                },
                confirmButton = {
                    TextButton({
                        try {
                            val id = receivingDocumentId(request.row.folder, android.os.Environment.getExternalStorageDirectory().path)
                            picking = true
                            picker.launch(DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", id))
                        } catch (_: Exception) {
                            picking = false
                            reconnect = null
                            message = "Android couldn’t open the folder picker. Check your Files app."
                        }
                    }) { Text("Continue") }
                },
                dismissButton = { TextButton({ reconnect = null }) { Text("Cancel") } }
            )
        }
        for (row in rows.take(if (expanded) 30 else 3)) key(row.id) {
            var menu by remember { mutableStateOf(false) }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f))
            Row(Modifier.clickable(enabled = !pending, onClickLabel = "Open file") { perform(row) },
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                FeatureIcon(when (row.name.substringAfterLast('.', "").lowercase()) {
                    "jpg", "jpeg", "mp4", "webp", "png", "gif" -> Mark.MEDIA
                    "txt", "md" -> Mark.TEXT
                    else -> Mark.FILE
                })
                Spacer(Modifier.size(12.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(row.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    if (row.original != row.name) Text("Originally ${row.original}", style = MaterialTheme.typography.bodySmall)
                    Text(android.text.format.Formatter.formatFileSize(context, row.size) + " · " +
                        date.format(Date(row.at)) + if (row.deviceWide) " · Shared inbox" else "",
                        style = MaterialTheme.typography.bodySmall)
                }
                Box {
                    IconButton({ menu = true }, enabled = !pending) { Icon(androidx.compose.ui.res.painterResource(R.drawable.ic_more), "Actions for ${row.name}") }
                    DropdownMenu(menu, { menu = false }) {
                        if(row.name.endsWith(".txt",true) && row.size in 0L..524288L)
                            DropdownMenuItem(text={Text("Preview & copy")}, onClick={
                                menu=false
                                run {
                                    try {
                                        note=withContext(Dispatchers.IO) {
                                            check(context.folder().path==row.folder)
                                            val uri=Uri.Builder().scheme("content").authority("${context.packageName}.files").appendPath(row.name).build()
                                            checkNotNull(context.contentResolver.openInputStream(uri)).use { readNote(it,row.size.toInt(),row.hash) }
                                        }
                                    } catch (e:CancellationException){throw e}
                                    catch(_:Exception){message="Cannot preview this file. Check access, contents and UTF-8 encoding."}
                                }
                            })
                        DropdownMenuItem(text = { Text("Open with") }, onClick = { menu = false; perform(row, choose = true) })
                        DropdownMenuItem(text = { Text("Share") }, onClick = { menu = false; perform(row, share = true) })
                        DropdownMenuItem(text = { Text("Delete file", color = MaterialTheme.colorScheme.error) },
                            onClick = { menu = false; deletion = row })
                        DropdownMenuItem(text = { Text("Remove from history") }, onClick = {
                            menu = false
                            confirm = listOf(row.id)
                        })
                    }
                }
            }
        }
        if (rows.size > 3) TextButton({ expanded = !expanded }) { Text(if (expanded) "Show fewer" else "Show all files") }
        TextButton({ refresh++ }, enabled = !pending) { Text("Refresh files") }
        if (rows.isNotEmpty()) TextButton({ confirm = rows.map { it.id } }, enabled = !pending) { Text("Clear listed history") }
    }
    if (confirm.isNotEmpty()) AlertDialog(onDismissRequest = { confirm = emptyList() },
        title = { Text("Remove ${confirm.size} records?") },
        text = { Text("This also clears these entries in the module history. Files stay in place.") },
        confirmButton = { TextButton({
            val ids = confirm
            confirm = emptyList()
            run { rows = history(owner, ids) }
        }, enabled = !pending) { Text("Remove") } },
        dismissButton = { TextButton({ confirm = emptyList() }) { Text("Cancel") } })
}

internal fun readNote(input:java.io.InputStream, length:Int, expected:String):String {
    require(length in 0..524288)
    val bytes=ByteArray(length)
    java.io.DataInputStream(input).readFully(bytes)
    check(input.read()==-1 && MessageDigest.getInstance("SHA-256").apply { update(bytes) }.finishHash()==expected)
    return bytes.decodeToString(throwOnInvalidSequence=true)
}
