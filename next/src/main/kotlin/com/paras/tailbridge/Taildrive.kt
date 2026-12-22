package com.paras.tailbridge

import android.content.Context
import android.content.Intent
import android.database.MatrixCursor
import android.os.*
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.ErrnoException
import android.system.OsConstants
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

internal data class DriveGrant(val scope: String, val nonce: String) {
    init {
        require(scope.matches(Regex("[0-9a-f]{64}")))
        require(UUID.fromString(nonce).toString() == nonce)
    }
    fun id(path: String, peer: String = ""): String {
        require(peer.matches(Regex("[A-Za-z0-9_-]{0,128}")))
        require(path.startsWith("/") && path.toByteArray().size <= 2048)
        if (path != "/") require(path.drop(1).split('/').all { segment ->
            segment.isNotEmpty() && segment != "." && segment != ".." && segment.none { it.isISOControl() || it in "\\%" }
        })
        return nonce + peer + path
    }
    fun peer(id: String) = id.removePrefix(nonce).substringBefore('/')
    fun path(id: String): String {
        val path = id.substring(id.indexOf('/'))
        require(id(path, peer(id)) == id)
        return path
    }
    fun child(parent: String, child: String): Boolean = runCatching {
        val root = path(parent)
        val candidate = path(child)
        (peer(parent).isEmpty() || peer(parent) == peer(child)) && candidate != root && candidate.startsWith(root.trimEnd('/') + "/")
    }.getOrDefault(false)
}

internal fun Context.drivePrefs() = getSharedPreferences("drive_access", Context.MODE_PRIVATE)
internal fun Context.grant(): DriveGrant? = runCatching {
    val raw = drivePrefs().getString("active", null) ?: return null
    DriveGrant(raw.substringBefore(':'), raw.substringAfter(':'))
}.getOrNull()

internal fun driveCall(query: JSONObject, signal: CancellationSignal? = null, owner: DriveGrant? = null): ByteArray {
    signal?.throwIfCanceled()
    val process = RootBackend.drive()
    if (owner != null) DriveProcesses.attach(owner, process)
    signal?.setOnCancelListener { process.destroyForcibly() }
    val guard = kotlin.concurrent.thread(isDaemon = true) {
        try {
            if (!process.waitFor(26, TimeUnit.SECONDS)) process.destroyForcibly()
        } catch (_: InterruptedException) { }
    }
    try {
        process.outputStream.use { it.write(query.put("Contract", 2).toString().toByteArray()) }
        val expected = query.optInt("Length", 0)
        if (expected in 1..524288 && query.optString("Action") == "read") {
            val data = ByteArray(expected)
            java.io.DataInputStream(process.inputStream).use { input ->
                input.readFully(data)
                check(input.read() == -1)
            }
            signal?.throwIfCanceled()
            check(process.waitFor() == 0)
            return data
        }
        val result = ByteArrayOutputStream()
        process.inputStream.use { stream ->
            val buffer = ByteArray(32768)
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                check(result.size() + n <= 4 * 1024 * 1024)
                result.write(buffer, 0, n)
            }
        }
        signal?.throwIfCanceled()
        check(process.waitFor() == 0)
        return result.toByteArray()
    } finally {
        signal?.setOnCancelListener(null)
        DriveProcesses.detach(process)
        guard.interrupt()
        process.destroyForcibly()
    }
}

internal fun Context.driveRequest(grant: DriveGrant, path: String, action: String, signal: CancellationSignal? = null,
                                 range: JSONObject = JSONObject()): ByteArray {
    check(grant == grant())
    val bytes = driveCall(range.put("Scope", grant.scope).put("Path", path).put("Action", action), signal, grant)
    check(grant == grant())
    return bytes
}

internal fun Context.driveRows(grant: DriveGrant, path: String, action: String, signal: CancellationSignal? = null, peer: String = ""): List<JSONObject> {
    val array = JSONArray(String(driveRequest(grant, path, action, signal, JSONObject().put("Peer",peer))))
    return List(array.length()) { array.getJSONObject(it) }
}

internal fun driveAdvice(status: JSONObject?): String = when {
    status?.opt("running") == false -> "Connect to Tailscale, then try again."
    status?.opt("native") == false -> "Taildrive needs a kernel tunnel. Check Connection details on Home."
    status?.opt("access") == false -> "Ask your network administrator to allow this phone to browse shared folders (drive:access)."
    status?.opt("access") == true -> "Taildrive access is enabled. Check the active account and whether a shared device is reachable."
    else -> "Could not verify Taildrive. Refresh your connection and try again."
}

@Composable
internal fun DrivePanel(available: Boolean, account: Enrollment?, create: Boolean, peers: List<Peer>, settings: () -> Unit, setup:()->Unit, destination:DriveDestination?, handled:()->Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var grant by remember { mutableStateOf(context.grant()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember(account) { mutableStateOf("") }
    DisposableEffect(context) {
        val prefs = context.drivePrefs()
        val observer = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "active") grant = context.grant()
        }
        prefs.registerOnSharedPreferenceChangeListener(observer)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(observer) }
    }
    val eligible = available && account != null && account.stableTailnetId.isNotBlank()
    val matching = eligible && grant?.scope == remember(account) { account?.driveScope() }
    val authority = context.packageName + ".drive"
    var manage by rememberSaveable { mutableStateOf(false) }
    val browser = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    val activeGrant = grant
    if (matching && activeGrant != null && !manage) {
        browser.SaveableStateProvider(activeGrant.nonce) {
            RemoteBrowser(activeGrant, create, peers, { manage = true }, settings,setup,destination,handled)
        }
        return
    }
    androidx.activity.compose.BackHandler(manage) { manage = false }
    Column(Modifier.widthIn(max = 600.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (manage) IconButton({ manage = false }) { Symbol(Mark.BACK, "Back to Drive") }
        if(!matching) DevicePairArt() else FeatureIcon(Mark.DRIVE)
        Text(if (matching) "Drive access" else "Your computer, within reach", style = MaterialTheme.typography.headlineSmall)
        Text(if (matching) "Open shared files here or in Android Files. Apps can read files you choose."
            else "Browse files from your other devices. Enable access for this account to show shared folders here and in Android Files.",
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (message.isNotEmpty()) Text(message)
        SoftAction(setup) {Text(driveGuideTitle)}
        if(eligible && !matching && grant==null) {
            SoftAction({
                busy=true
                scope.launch {
                    try { message=driveAdvice(ModuleStatus.driveAccess()) }
                    catch(e:CancellationException){throw e}
                    catch(_:Exception){message="Check root access and the connection, then retry."}
                    finally { busy=false }
                }
            },enabled=!busy){ Text("Already set up? Check connection") }
        }
        GuideLink("Open Admin Console","https://login.tailscale.com/admin/acls")
        grant?.let { active ->
            if (!matching) Text("This connection cannot use the saved access. Check the signed-in account before enabling it again.")
            if (matching) TextButton(enabled = !busy, onClick = {
                val root = DocumentsContract.buildRootUri(authority, active.nonce)
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, root).setDataAndType(root, Root.MIME_TYPE_ITEM))
                } catch (_: Exception) { message = "Open Android Files and select Taildrive in the sidebar." }
            }) { Text("Open in Files") }
        }
        if (!eligible && grant == null) Text("Connect to Tailscale with the supported module and kernel tunnel to continue.")
        if (eligible || grant != null) PrimaryAction(enabled = !busy, onClick = {
            if (busy) return@PrimaryAction
            busy = true
            val enable = grant == null
            message = ""
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val key = if (enable) {
                            val reply = JSONObject(String(driveCall(JSONObject().put("Action", "discover"))))
                            check(reply.getInt("Contract") == 2 && reply.getString("Scope") == account?.driveScope())
                            val access = DriveGrant(reply.getString("Scope"), UUID.randomUUID().toString())
                            // Require a working root listing before publishing the root.
                            JSONArray(String(driveCall(JSONObject().put("Action", "list").put("Scope", access.scope).put("Path", "/"))))
                            access.scope + ":" + access.nonce
                        } else null
                        synchronized(DriveProcesses) {
                            check(context.grant() == grant)
                            val before = context.grant()
                            check(context.drivePrefs().edit().putString("active", key).commit())
                            if (!enable) before?.let { DriveProcesses.revoke(it) }
                        }
                        context.contentResolver.notifyChange(DocumentsContract.buildRootsUri(authority), null)
                    }
                    message = if (enable) "Access enabled for this account." else "Access revoked."
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    if (enable) {
                        val status = try { ModuleStatus.driveAccess() }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { null }
                        message = driveAdvice(status)
                    } else message = "Could not verify revocation."
                } finally { grant = context.grant(); busy = false }
            }
        }) { Text(if (busy) "Checking…" else if (grant == null) "Enable Drive & Android Files" else "Revoke access") }
    }
}

private inline fun <T> remote(block: () -> T): T = try { block() }
catch (e: OperationCanceledException) { throw e }
catch (_: Exception) { throw FileNotFoundException("Taildrive unavailable or permission revoked") }

class RemoteDocuments : DocumentsProvider() {
    private val descriptors = java.util.concurrent.Semaphore(8)
    private val app get() = requireNotNull(context)
    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): MatrixCursor {
        val cursor = MatrixCursor(projection ?: arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_FLAGS))
        val grant = app.grant() ?: return cursor
        if (!app.live(grant)) return cursor
        val values = mapOf(Root.COLUMN_ROOT_ID to grant.nonce, Root.COLUMN_DOCUMENT_ID to grant.id("/"),
            Root.COLUMN_TITLE to "Taildrive", Root.COLUMN_FLAGS to 0)
        cursor.addRow(cursor.columnNames.map { values[it] })
        return cursor
    }

    private fun rows(id: String, projection: Array<out String>?, action: String) = remote {
        val grant = checkNotNull(app.grant())
        val path = grant.path(id)
        val data = app.driveRows(grant, path, action, peer = grant.peer(id))
        val cursor = MatrixCursor(projection ?: arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS))
        for (entry in data) {
            val p = entry.getString("Path")
            val name = if (p == "/") "Taildrive" else p.substringAfterLast('/')
            val dir = entry.getBoolean("Directory")
            val values = mapOf(Document.COLUMN_DOCUMENT_ID to grant.id(p, entry.getString("Peer")), Document.COLUMN_DISPLAY_NAME to name,
                Document.COLUMN_MIME_TYPE to if (dir) Document.MIME_TYPE_DIR else mime(name),
                Document.COLUMN_SIZE to entry.getLong("Size").takeIf { !dir && it >= 0 },
                Document.COLUMN_LAST_MODIFIED to entry.getLong("Modified").takeIf { it > 0 },
                Document.COLUMN_FLAGS to 0)
            cursor.addRow(cursor.columnNames.map { values[it] })
        }
        cursor
    }
    override fun queryDocument(documentId: String, projection: Array<out String>?) = rows(documentId, projection, "stat")
    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?) =
        rows(parentDocumentId, projection, "list")
    override fun isChildDocument(parentDocumentId: String, documentId: String) =
        app.grant()?.let { it.child(parentDocumentId, documentId) && app.live(it) } == true

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor = remote {
        check(mode == "r")
        val access = checkNotNull(app.grant())
        val path = access.path(documentId)
        val peer = access.peer(documentId)
        val entry = app.driveRows(access, path, "stat", signal, peer).single()
        check(peer.isNotBlank() && entry.getString("Peer") == peer)
        val length = entry.getLong("Size")
        check(!entry.getBoolean("Directory") && entry.getString("Path") == path)
        val revision = entry.getString("Revision")
        if (!entry.getBoolean("Seekable")) return@remote app.drivePipe(access, entry.remoteItem(), signal)
        check(length >= 0 && revision.isNotBlank())
        check(descriptors.tryAcquire())
        val worker = HandlerThread("Taildrive read")
        try {
            worker.start()
            app.getSystemService(StorageManager::class.java).openProxyFileDescriptor(
                ParcelFileDescriptor.MODE_READ_ONLY, object : ProxyFileDescriptorCallback() {
                    override fun onGetSize() = length
                    override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                        if (app.grant() != access || signal?.isCanceled == true || offset < 0) throw ErrnoException("Revoked", OsConstants.EIO)
                        if (offset >= length) return 0
                        val n = minOf(size.toLong(), length - offset, 512L * 1024).toInt()
                        if (n == 0) return 0
                        try {
                            val range = JSONObject().put("Peer",peer).put("Revision", revision).put("Offset", offset).put("Size", length).put("Length", n)
                            val bytes = app.driveRequest(access, path, "read", signal, range)
                            check(bytes.size == n)
                            bytes.copyInto(data)
                            return n
                        } catch (_: Exception) { throw ErrnoException("Taildrive read", OsConstants.EIO) }
                    }
                    override fun onRelease() { worker.quitSafely(); descriptors.release() }
                }, Handler(worker.looper))
        } catch (e: Exception) { worker.quitSafely(); descriptors.release(); throw e }
    }
}
