package com.paras.tailbridge

import androidx.compose.ui.draw.clip

import androidx.core.content.edit

import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import android.net.Uri
import androidx.core.net.toUri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

internal const val PICK_FOLDER = "com.tailbridge.PICK_FOLDER"

class ShareActivity : ComponentActivity() {
    private var requested = false
    private var windowed by mutableStateOf(false)
    private var focused = false

    private fun metric(value: String) {
        if (devBuild) android.util.Log.i("TailBridgeMetrics", "share_$value")
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("requested", requested)
        super.onSaveInstanceState(outState)
    }

    @androidx.annotation.RequiresApi(29)
    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        focused = isTopResumedActivity
        updatePlacement()
    }

    private fun updatePlacement() {
        windowed = isInMultiWindowMode
        if (!focused || isFinishing || isDestroyed) return
        metric("multi=$isInMultiWindowMode")
        metric("root=$isTaskRoot")
        if (!shouldExpand(Build.VERSION.SDK_INT, windowed, isTaskRoot,
                isInPictureInPictureMode, requested)) return
        if (Build.VERSION.SDK_INT >= 34) {
            requested = true
            try {
                requestFullscreenMode(FULLSCREEN_MODE_REQUEST_ENTER,
                    object : android.os.OutcomeReceiver<Void, Throwable> {
                        override fun onResult(result: Void?) { metric("request=APPROVED") }
                        override fun onError(error: Throwable) { metric("request=DENIED") }
                    })
            } catch (_: RuntimeException) {
                metric("request=UNAVAILABLE")
            }
        }
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        windowed = isInMultiWindowMode
        window.decorView.post { updatePlacement() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requested = savedInstanceState?.getBoolean("requested") == true
        windowed = isInMultiWindowMode
        enableEdgeToEdge()
        val theme = preferredAppearance()
        setContent { BridgeTheme(theme) { SenderScreen() } }
    }

    @Suppress("DEPRECATION")
    private fun selection(): List<Uri> {
        val raw = intent.extras?.get(Intent.EXTRA_STREAM)
        val streams = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(raw)
            Intent.ACTION_SEND_MULTIPLE -> if (raw == null) emptyList() else raw as? List<*> ?: error("Invalid streams")
            else -> error("Invalid action")
        }
        require(streams.size <= 128)
        val clip = intent.clipData
        val count = clip?.itemCount ?: 0
        require(count <= 128)
        val names = streams.map { value ->
            require(value is Uri || value is String)
            value.toString()
        }
        val clips = List(count) { clip?.getItemAt(it)?.uri?.toString() }.filterNotNull()
        return streamSelection(names, clips).map { name ->
            val uri = name.toUri()
            require(uri.scheme == "content" && !uri.authority.isNullOrBlank())
            requireShareGrant(checkUriPermission(uri, android.os.Process.myPid(), android.os.Process.myUid(),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED)
            uri
        }
    }

    private fun describe(uri: Uri, index: Int, signal: android.os.CancellationSignal): SharedItem {
        if (android.provider.DocumentsContract.isTreeUri(uri) && !android.provider.DocumentsContract.isDocumentUri(this,uri))
            throw SourceIssue("Choose Folder in Share to send a ZIP archive.")
        if(contentResolver.getType(uri)==android.provider.DocumentsContract.Document.MIME_TYPE_DIR)
            throw SourceIssue("Select this directory with Share → Folder.")
        var name = "Shared file ${index + 1}"
        var size = -1L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null, null, null, signal)?.use { c ->
            if (c.moveToFirst()) {
                val label = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val length = c.getColumnIndex(OpenableColumns.SIZE)
                if (label >= 0 && !c.isNull(label)) name = c.getString(label)
                if (length >= 0 && !c.isNull(length)) size = c.getLong(length).coerceAtLeast(-1)
            }
        }
        return SharedItem(uri, FileInfo(name, size))
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun SenderScreen() {
        var revision by remember { mutableIntStateOf(0) }
        var files by remember { mutableStateOf(emptyList<SharedItem>()) }
        var status by remember { mutableStateOf<Snapshot?>(null) }
        var favorites by remember { mutableStateOf(emptySet<String>()) }
        var selected by remember { mutableStateOf(emptySet<Recipient>()) }
        var savedPeers by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
        var savedOwner by rememberSaveable { mutableStateOf<String?>(null) }
        val haptic = LocalHapticFeedback.current
        var error by remember { mutableStateOf<String?>(null) }
        var useDevSender by remember { mutableStateOf(false) }
        var staleShortcut by remember { mutableStateOf(false) }
        var expanded by rememberSaveable { mutableStateOf(false) }
        var ready by remember { mutableStateOf(false) }
        var ticket by rememberSaveable { mutableStateOf<String?>(null) }
        var permissionAsked by rememberSaveable { mutableStateOf(false) }
        var notificationAllowed by remember {
            mutableStateOf(Build.VERSION.SDK_INT < 33 ||
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
        }
        val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            getSharedPreferences("alerts",MODE_PRIVATE).edit { putString("choice",if(it) "allowed" else "denied") }
            notificationAllowed = it
            permissionAsked = true
        }
        var recovery by remember { mutableStateOf<Pair<Batch, String>?>(null) }
        fun submit(batch: Batch) {
            try {
                Transfers.request(this@ShareActivity, batch)
                ticket = batch.id
            } catch (_: Exception) {
                error = "Could not start. Check file access and active transfers, then retry."
                ready = false
            }
        }
        recovery?.let { (batch, saved) ->
            val pending = saved.count { it == '-' || it == 'F' }
            val matches = saved.isNotEmpty()
            AlertDialog(onDismissRequest = { recovery = null },
                title = { Text("Previous transfer interrupted") },
                text = { Text(when {
                    !matches -> "Unreadable checkpoint. Verify receipt before starting again."
                    pending == 0 -> "No unstarted files remain. Check receipt before sending again."
                    else -> "$pending unstarted. Continue with the selected files as they are now. Accepted and unconfirmed deliveries will be skipped."
                }) },
                confirmButton = {
                    TextButton({
                        recovery = null
                        if (matches && pending > 0) submit(batch.copy(prior = saved))
                    }) { Text(if (matches && pending > 0) "Continue unstarted" else "Close") }
                },
                dismissButton = { TextButton({ recovery = null }) { Text("Cancel") } })
        }
        var preparing by remember { mutableStateOf(false) }
        var showPreparation by remember { mutableStateOf(false) }
        LaunchedEffect(preparing) {
            showPreparation=false
            if(preparing) { delay(250); showPreparation=true }
        }
        var preparation by remember { mutableStateOf<Job?>(null) }
        val prepareScope = rememberCoroutineScope()
        val progress = remember { kotlinx.coroutines.flow.MutableStateFlow<Preparation?>(null) }
        var sourceError by remember { mutableStateOf<String?>(null) }
        val focus = LocalFocusManager.current
        val requester = remember { FocusRequester() }
        val handingOff = ticket != null || recovery != null || preparing
        LaunchedEffect(ticket) {
            val id = ticket ?: return@LaunchedEffect
            val job = Transfers.ticket(id)
            if (job == null) {
                ticket = null
                error = "Transfer status unavailable. Check history before retrying."
                return@LaunchedEffect
            }
            withTimeoutOrNull(8000) { job.accepted.first { it } }
            if (job.accepted.value) finish()
            else {
                Transfers.release(job)
                ticket = null
                error = "Handoff unconfirmed. Check saved transfers before retrying."
            }
        }
        var tree by rememberSaveable { mutableStateOf<Uri?>(null) }
        var picking by rememberSaveable { mutableStateOf(false) }
        val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
            if (it == null) finish() else tree = it
        }
        LaunchedEffect(revision, tree) {
            if (intent.action == PICK_FOLDER && tree == null) {
                if (!picking) {
                    picking = true
                    try { folder.launch(null) } catch (_: android.content.ActivityNotFoundException) {
                        picking=false
                        error="No Android folder picker is available. Enable the system Files app."
                    }
                }
                return@LaunchedEffect
            }
            ready = false
            selected = emptySet()
            files = emptyList()
            status = null
            error = null
            try {
                files = withTimeoutOrNull(30000L) {
                    providerRead { signal ->
                        if (intent.action == PICK_FOLDER)
                            listOf(contentResolver.folderSelection(checkNotNull(tree), signal))
                        else {
                            val uris = selection()
                            val items = uris.mapIndexed { i, uri ->
                                signal.throwIfCanceled()
                                describe(uri, i, signal)
                            }
                            val bytes = sharedText(intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
                                ?: intent.clipData?.takeIf { items.isEmpty() && it.itemCount == 1 }?.getItemAt(0)?.text,
                                items.size, intent.action == Intent.ACTION_SEND_MULTIPLE)
                            if (bytes == null) items.also { require(it.isNotEmpty()) }
                            else {
                                val digest = java.security.MessageDigest.getInstance("SHA-256")
                                    .apply { update(bytes) }.finishHash()
                                items + SharedItem("content://$packageName.inline/$digest".toUri(),
                                    FileInfo(textFilename(bytes,digest), bytes.size.toLong()), inline = bytes)
                            }
                        }
                    }
                } ?: run {
                    error = "File provider timed out. Check the source and retry."
                    return@LaunchedEffect
                }
                files.forEach { require(it.info.name.isNotBlank()) }
                if (files.any { reservedTaildropName(it.info.name) }) {
                    status = null
                    error = "Taildrop reserves .partial and .deleted. Rename or archive those files and share again."
                    return@LaunchedEffect
                }
                val current = ModuleStatus.read()
                favorites = loadFavorites(current)
                status = current.copy(peers = current.peers.prioritized(favorites))
                useDevSender = current.state == "Running" && current.enrollment != null &&
                    !current.integrated && !ModuleStatus.supportsStreaming()
                error = when {
                    current.state != "Running" -> "Connect Tailscale first, then retry."
                    current.enrollment == null -> "The daemon did not report an active account."
                    useDevSender && withContext(Dispatchers.IO) {
                        senderCommand(applicationInfo.nativeLibraryDir) == null
                    } -> "The module has no streaming command and this installation has no compatible sender. Install a matching TailBridge build."
                    current.peers.isEmpty() -> "No other devices found. Check your account and retry."
                    else -> null
                }
                ready = error == null
                val choice=intent.getStringExtra("com.tailbridge.selection")
                val shortcut = if (Build.VERSION.SDK_INT >= 29) intent.getStringExtra(Intent.EXTRA_SHORTCUT_ID) else null
                val owner = current.enrollment?.let { transferKey(emptyList(), listOf(Recipient(it, it.selfId))) }
                if (ready && owner != null && savedOwner == owner) {
                    selected = savedPeers.mapNotNull { current.recipient(it)?.takeIf { r -> current.resolve(r) != null } }.toSet()
                } else if(ready && choice!=null) {
                    val target=DeviceChoice.take(choice,current)
                    staleShortcut=target==null
                    selected=setOfNotNull(target)
                } else if (ready && shortcut != null) {
                    val target = if (directSharing()) current.directRecipient(shortcut, favorites) else null
                    staleShortcut = target == null
                    if (target != null) selected = setOf(target)
                }
                savedOwner = owner
                savedPeers = ArrayList(selected.map { it.peerId })
                metric("ready=$ready")
                metric("compat=$useDevSender")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: SourceIssue) { error = e.message }
            catch (e: StatusFailure) { metric("read=FAILED"); error = e.reason.guidance }
            catch (_: SecurityException) { error = "Read access expired. Select the original folder or files again." }
            catch (_: IllegalArgumentException) { error = if (intent.action == PICK_FOLDER)
                "Check for unsafe names or more than 4,096 items. Try a smaller folder."
                else "Check the selection. Text must fit in 512 KiB." }
            catch (_: Exception) { error = if (files.isNotEmpty()) "Could not load devices. Check the module and retry."
                else "The provider could not list this selection. Download a local copy or select it again." }
        }
        var search by rememberSaveable { mutableStateOf("") }
        var searching by rememberSaveable { mutableStateOf(false) }
        val visible = remember(status, search, favorites) {
            status?.peers.orEmpty().matching(search, false).favoriteSections(favorites)
        }
        val duplicateNames = remember(status) { duplicateDeviceNames(status?.peers.orEmpty()) }
        ShareSurface(windowed, handingOff, { finish() }) { compact ->
                if (!compact) Row(verticalAlignment=Alignment.CenterVertically) {
                    Text("Send with TailBridge",Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
                    IconButton({ finish() },enabled=!handingOff && !preparing) { Symbol(Mark.CLOSE,"Close sharing") }
                }
                LazyColumn(Modifier.weight(1f).fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    item {
                        Row(Modifier.fillMaxWidth().padding(vertical=12.dp),verticalAlignment=Alignment.CenterVertically,
                            horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                            if (!compact && !expanded) when {
                                files.firstOrNull()?.inline != null -> Symbol(Mark.TEXT)
                                files.firstOrNull()?.entries?.isNotEmpty() == true -> Symbol(Mark.FOLDER)
                                else -> FilePreview(files.firstOrNull())
                            }
                            Column(Modifier.weight(1f)) {
                                val first = files.firstOrNull()?.info
                                Text(when {
                                    first == null -> if(error == null)"Preparing files…" else "Can’t open the shared items"
                                    files.size == 1 -> first.name
                                    else -> "${files.size} files"
                                },style=MaterialTheme.typography.titleMedium,maxLines=2,overflow=TextOverflow.Ellipsis)
                                if (first!=null) {
                                    val bytes = remember(files) { preparationSize(files.map { it.info.size }) ?: -1L }
                                    Text(if(bytes<0)"Size unknown" else Formatter.formatShortFileSize(this@ShareActivity,bytes),
                                        color=MaterialTheme.colorScheme.onSurfaceVariant,style=MaterialTheme.typography.bodySmall)
                                }
                                if(files.any { it.inline!=null }) Text("Sent as a UTF-8 .txt file, not to the clipboard. On Linux, run tailscale file get ~/Downloads/ to collect it.",style=MaterialTheme.typography.bodySmall)
                                files.singleOrNull()?.entries?.takeIf { it.isNotEmpty() }?.let { entries ->
                                    Text("ZIP · ${entries.size} items. Hidden files may be included.",style=MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                    if (files.size > 1) {
                        item { TextButton({ expanded = !expanded }) { Text(if (expanded) "Hide files" else "Review files") } }
                        if (expanded) items(files.size, key = { "source-$it" }) { index ->
                            val file = files[index]
                            ListItem(modifier=Modifier.clip(MaterialTheme.shapes.medium), headlineContent = { Text(file.info.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                leadingContent = { FilePreview(file, 40) },
                                supportingContent = { Text(if (file.info.size < 0) "Unknown size" else
                                    Formatter.formatShortFileSize(this@ShareActivity, file.info.size)) })
                        }
                    }
                    if (Build.VERSION.SDK_INT >= 33 && ready && !notificationAllowed) item {
                        if (permissionAsked) Text("Notifications are off. Check progress in Share.",
                            style = MaterialTheme.typography.bodySmall)
                        else TextButton({ notifications.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                            Text("Enable transfer notifications")
                        }
                    }
                    if (ready) item {
                        TextButton({ searching = !searching; if (!searching) { search = ""; focus.clearFocus() } }) {
                            Text(if (searching) "Close search" else "Find a device")
                        }
                        AnimatedVisibility(searching) {
                            LaunchedEffect(searching) { if (searching) requester.requestFocus() }
                        OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth().focusRequester(requester),
                            label = { Text("Find a device") }, singleLine = true, shape = MaterialTheme.shapes.large,
                            trailingIcon = if (search.isEmpty()) null else ({ TextButton({ search = "" }) { Text("Clear") } }))
                        }
                        if (visible.isEmpty()) QuietState(Mark.SEARCH,"No matching devices","Clear the search or check your other device’s connection.")
                        else if (visible.none { (_, group) -> group.any { it.sendRestriction == null } })
                            Text("No available recipients in this list", Modifier.padding(12.dp))
                    }
                    if (staleShortcut) item { Text("This suggestion is no longer available. Choose a device.") }
                    if (error != null) item {
                        Text(error.orEmpty(), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            color = MaterialTheme.colorScheme.error)
                        TextButton({
                            if(intent.action==PICK_FOLDER && files.isEmpty()) {picking=false; tree=null}
                            revision++
                        }) { Text(if(intent.action==PICK_FOLDER && files.isEmpty()) "Choose folder again" else "Retry") }
                    } else if (!ready) item { RecipientPlaceholder() }
                    else for ((heading, group) in visible) {
                        if (heading.isNotEmpty()) item {
                            Text(heading, Modifier.fillMaxWidth().padding(12.dp), style = MaterialTheme.typography.titleSmall)
                        }
                        items(group, key = { it.id }) { peer ->
                            val target = status?.recipient(peer.id)
                            val checked = target in selected
                            val scale by animateFloatAsState(if (checked) 1.08f else 1f, spring(stiffness = 500f), label = "Selection")
                            val enabled = target != null && peer.sendRestriction == null && !handingOff
                            ListItem(
                                headlineContent = { Text((if (peer.id in favorites) "★ " else "") + peer.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                supportingContent = { Text(listOfNotNull(peer.os.takeIf { it.isNotBlank() },
                                    peer.address.ifBlank {peer.id}.takeIf { peer.name.trim().lowercase() in duplicateNames },
                                    peer.sendRestriction ?: "Online").joinToString(" · ")) },
                                colors = ListItemDefaults.colors(containerColor=if(checked) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface),
                                leadingContent = { FeatureIcon(peer.deviceMark()) },
                                trailingContent = { Checkbox(checked, null, enabled = enabled, modifier = Modifier.graphicsLayer { scaleX = scale; scaleY = scale }) },
                                modifier = Modifier.clip(MaterialTheme.shapes.medium).toggleable(checked, enabled, Role.Checkbox) {
                                    if (target != null) {
                                        selected = if (it) selected + target else selected - target
                                        savedPeers = ArrayList(selected.map { peer -> peer.peerId })
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    }
                                })
                        }
                    }
                }
                if (preparing && showPreparation) VerificationStatus(progress)
                sourceError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (selected.size * files.size > 512) Text("Select fewer devices or files (512 deliveries maximum).")
                Row(Modifier.fillMaxWidth().padding(vertical = if (compact) 4.dp else 14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    SoftAction({ if (preparing) preparation?.cancel() else finish() }, Modifier.weight(1f).heightIn(min = 52.dp), enabled = !handingOff || preparing) {
                        Text("Cancel")
                    }
                    PrimaryAction({
                        if (preparing || ticket != null) return@PrimaryAction
                        focus.clearFocus()
                        progress.value = null
                        sourceError = null
                        preparing = true
                        val sources = files
                        val targets = selected.sortedBy { it.peerId }
                        val peers = status?.peers.orEmpty()
                        val dev = useDevSender
                        preparation = prepareScope.launch {
                            try {
                                val (batch, saved) = withContext(Dispatchers.IO) {
                                    require(sources.size * targets.size in 1..512)
                                    val ids = targets.mapTo(mutableSetOf()) { it.peerId }
                                    val refs = contentResolver.identify(sources) { progress.value = it }
                                    val spec = SavedJob(java.util.UUID.randomUUID().toString(), targets.first().enrollment,
                                        targets.map { it.peerId }, refs)
                                    val job = Batch(sources, targets, dev, manifest = spec,
                                        labels = peers.filter { it.id in ids }.associate { it.id to it.name })
                                    for (item in sources) transferHeader(targets.first(), item.info)
                                    val store = getSharedPreferences("transfers", MODE_PRIVATE)
                                    val previous = store.getString("spec." + job.key, null)?.let(SavedJob::decode)
                                    if (previous != null && previous.sources != refs) throw SourceIssue("Saved sources differ. Review the interrupted transfer in Share before sending.")
                                    require(previous != null || job.key !in pendingJobs(store.all)) { "Unverifiable legacy checkpoint" }
                                    job.copy(manifest = previous ?: spec) to pendingJobs(store.all)[job.key]
                                }
                                if (saved == null) submit(batch) else {
                                    val matches = runCatching {
                                        DeliveryQueue(sources.size, targets.size, saved)
                                    }.isSuccess
                                    recovery = batch to if (matches) saved else ""
                                }
                            } catch (e: CancellationException) { throw e }
                            catch (e: SourceIssue) { sourceError = e.message }
                            catch (_: Exception) {
                                ready = false
                                error = "Could not start. Check access and active transfers. Changed files require a new job."
                            } finally { preparing = false }
                        }
                    }, Modifier.weight(1f).heightIn(min = 52.dp), enabled = ready && selected.isNotEmpty() && selected.size * files.size <= 512 && !handingOff) {
                        if (handingOff) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(when {
                            ticket!=null -> "Starting…"
                            handingOff -> "Preparing…"
                            selected.isEmpty() -> "Send"
                            else -> "Send to ${selected.size}"
                        })
                    }
                }
        }
    }
}

// Never resize another application's task or retry after a configuration change.
internal fun shouldExpand(api: Int, multi: Boolean, root: Boolean, pip: Boolean, attempted: Boolean) =
    api >= 34 && multi && root && !pip && !attempted

// Cap uncooperative Binder calls even when a provider ignores cancellation.
private val metadataSlots = ProviderSlots()

internal suspend fun <T> providerRead(read: (android.os.CancellationSignal) -> T): T =
    suspendCancellableCoroutine { continuation ->
        val lease = metadataSlots.acquire()
        val signal = android.os.CancellationSignal()
        continuation.invokeOnCancellation {
            lease.abandon()
            Dispatchers.IO.dispatch(kotlin.coroutines.EmptyCoroutineContext, Runnable { runCatching { signal.cancel() } })
        }
        Dispatchers.IO.dispatch(kotlin.coroutines.EmptyCoroutineContext, Runnable {
            try {
                if (continuation.isActive) continuation.resumeWith(runCatching { read(signal) })
            } finally { lease.release() }
        })
    }
