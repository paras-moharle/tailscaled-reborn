package com.paras.tailbridge

import android.content.Intent
import android.os.CancellationSignal
import android.provider.DocumentsContract
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.animation.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.core.net.toUri
import androidx.core.content.edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.Color
import androidx.activity.compose.BackHandler
import androidx.compose.ui.semantics.*
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import kotlinx.coroutines.sync.withPermit
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.*
import org.json.JSONObject

internal data class RemoteItem(val path: String, val folder: Boolean, val size: Long, val modified: Long,
    val peer: String = "", val online: Boolean = true, val revision: String = "", val seekable: Boolean = false) {
    val name = path.substringAfterLast('/')
}

internal fun DriveGrant.directory(parent: String, rows: List<JSONObject>): List<RemoteItem> {
    id(parent)
    val seen = hashSetOf<String>()
    return rows.map {
        val path = it.getString("Path")
        id(path)
        require(path != "/" && path.substringBeforeLast('/').ifEmpty { "/" } == parent && seen.add(path))
        it.remoteItem()
    }
}


internal enum class DriveSort(val title: String) { NAME("Name"), DATE("Date"), SIZE("Size"), TYPE("Type") }

internal fun List<RemoteItem>.visibleItems(query: String, recent: Boolean) =
    arranged(query, if (recent) DriveSort.DATE else DriveSort.NAME, recent)

internal fun List<RemoteItem>.arranged(query: String, sort: DriveSort, descending: Boolean, nameOf:(RemoteItem)->String = { it.name }): List<RemoteItem> {
    val term = query.trim()
    val order = when (sort) {
        DriveSort.NAME -> compareBy<RemoteItem, String>(String.CASE_INSENSITIVE_ORDER) { nameOf(it) }
        DriveSort.DATE -> compareBy { it.modified }
        DriveSort.SIZE -> compareBy { it.size }
        DriveSort.TYPE -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.name.substringAfterLast('.', "") }
    }
    return filter { nameOf(it).contains(term, true) }.sortedWith(compareByDescending<RemoteItem> { it.folder }
        .then(if (descending) order.reversed() else order)
        .thenBy(String.CASE_INSENSITIVE_ORDER) { nameOf(it) }.thenBy { it.path })
}

internal val RemoteItem.depth get() = path.count { it == '/' }
internal val RemoteItem.previewable get() = !folder && online && seekable && revision.isNotBlank() &&
    peer.isNotBlank() && size in 1L..524288L && name.substringAfterLast('.', "").lowercase() in setOf("jpeg","jpg","png","webp")

internal fun retainSelection(before:List<RemoteItem>, after:List<RemoteItem>, selected:List<String>) =
    selected.filter { path ->
        val original = before.singleOrNull { it.path == path } ?: return@filter false
        val current = after.singleOrNull { it.path == path } ?: return@filter false
        !original.folder && original.online && sameRemote(original,current)
    }

internal fun JSONObject.remoteItem() = RemoteItem(getString("Path"),getBoolean("Directory"),
    getLong("Size"),getLong("Modified"),optString("Peer"),optBoolean("Online", true),
    optString("Revision"),optBoolean("Seekable"))

private fun RemoteItem.json() = JSONObject().put("Path",path).put("Directory",folder).put("Size",size)
    .put("Modified",modified).put("Peer",peer).put("Revision",revision).put("Online",online).put("Seekable",seekable)

@Composable
internal fun RemoteBrowser(access: DriveGrant, create: Boolean, peers: List<Peer>, manage: () -> Unit, settings: () -> Unit,setup:()->Unit,destination:DriveDestination?,handled:()->Unit) {
    val prefs = LocalContext.current.drivePrefs()
    var grid by remember { mutableStateOf(prefs.getBoolean("grid", false)) }
    var sort by remember { mutableStateOf(DriveSort.entries.getOrNull(prefs.getInt("order",0)) ?: DriveSort.NAME) }
    var descending by remember { mutableStateOf(prefs.getBoolean("descending", false)) }
    val devices = remember(peers) { peers.associateBy { it.id } }
    var home by rememberSaveable { mutableStateOf("/") }
    var folder by rememberSaveable { mutableStateOf("/") }
    var peer by rememberSaveable { mutableStateOf("") }
    val history = rememberSaveableStateHolder()
    var visited by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(folder,peer) {
        val id = access.id(folder,peer)
        val paths = (visited - id) + id
        paths.dropLast(16).forEach { history.removeState(it) }
        visited = paths.takeLast(16)
    }
    fun navigate(path: String, id: String = peer) {
        peer = if (path.count { it == '/' } >= 2) id else ""
        folder = path
    }

    LaunchedEffect(destination) {
        if(destination!=null) {
            if(destination.scope==access.scope) {
                home="/"+destination.path.drop(1).substringBefore('/')
                navigate(destination.path,destination.peer)
            }
            handled()
        }
    }
    fun up() {
        if (folder != home) navigate(folder.substringBeforeLast('/').ifEmpty { "/" })
    }
    BackHandler(folder != home) { up() }
    history.SaveableStateProvider(access.id(folder,peer)) {
        Directory(access,create,folder,peer,grid,{
            grid = !grid
            prefs.edit { putBoolean("grid",grid) }
        },sort,descending,{ key, desc ->
            sort = key
            descending = desc
            prefs.edit { putInt("order",key.ordinal); putBoolean("descending",desc) }
        }, devices, home, { home = it; navigate(it) }, ::up, manage, settings, setup, ::navigate)
    }
}

@OptIn(ExperimentalFoundationApi::class,ExperimentalMaterial3Api::class)
@Composable
private fun Directory(access: DriveGrant, create:Boolean, folder: String, peer: String, grid: Boolean, toggleGrid: () -> Unit,
    sort: DriveSort, descending: Boolean, change: (DriveSort,Boolean)->Unit, devices: Map<String, Peer>,
    home: String, setHome: (String)->Unit, up: ()->Unit, manage: ()->Unit, settings: ()->Unit, setup:()->Unit, navigate: (String,String) -> Unit) {
    val context = LocalContext.current
    var revision by remember { mutableIntStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    var selection by remember { mutableStateOf<List<String>>(emptyList()) }
    var pending by rememberSaveable { mutableStateOf("") }
    var confirm by rememberSaveable { mutableStateOf(false) }
    var entries by remember { mutableStateOf<List<RemoteItem>?>(null) }
    var error by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    val signal = remember(revision) { CancellationSignal() }
    DisposableEffect(signal) { onDispose { signal.cancel() } }
    LaunchedEffect(signal) {
        loading = true
        error = ""
        try {
            val previous = entries.orEmpty()
            entries = withContext(Dispatchers.IO) {
                access.directory(folder,context.driveRows(access,folder,"list",signal,peer))
            }

            val only = entries?.singleOrNull()
            if (folder == "/" && only?.folder == true && only.online) {
                setHome(only.path)
                return@LaunchedEffect
            }
            val retained = retainSelection(previous, entries.orEmpty(), selection)
            if (retained.size != selection.size) error = "Some selected files changed or went offline. Select them again."
            selection = retained
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            entries = null
            error = "Cannot reach this folder. Check that the computer is online and still sharing it."
        } finally { loading = false }
    }

    val shown = remember(query,sort,descending,entries,if (folder.count { it == '/' } == 1) devices else null) {
        val names: (RemoteItem) -> String = { it.displayName(devices[it.peer]) }
        entries.orEmpty().arranged(query,sort,descending,names)
    }
    val date = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT,DateFormat.SHORT) }
    var position by rememberSaveable { mutableIntStateOf(0) }
    var offset by rememberSaveable { mutableIntStateOf(0) }
    val state = rememberLazyGridState()
    LaunchedEffect(entries != null) {
        if (entries != null) {
            state.scrollToItem(position.coerceAtMost(shown.size),offset)
            snapshotFlow { state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset }.collect {
                position=it.first
                offset=it.second
            }
        }
    }
    val browserScope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri!=null && pending.isNotEmpty()) {
            try {
                val array=org.json.JSONArray(pending)
                val files = List(array.length()) { array.getJSONObject(it).remoteItem() }
                if (DriveDownloads.start(context,access,uri,files)) {
                    selection=emptyList()
                    browserScope.launch { state.scrollToItem(0) }
                }
                else error="Another download is active. Wait for it to finish."
            } catch (_: Exception) { error="Could not start. Select these files again." }
        }
        pending=""
    }
    fun prepare(files: List<RemoteItem>) {
        if (pending.isNotEmpty()) return
        pending=org.json.JSONArray(files.map { it.json() }).toString()
        confirm=true
    }
    if (confirm) AlertDialog(onDismissRequest={confirm=false;pending=""},title={Text("Save a new copy?")},
        text={Text("Choose a local or removable storage folder. Existing files stay in place. Duplicate names get a new name. Keep TailBridge open until verification finishes.")},
        confirmButton={TextButton({
            confirm=false
            try { picker.launch(null) } catch (_: Exception) { pending="";error="Folder picker unavailable." }
        }) { Text("Choose folder") }},
        dismissButton={TextButton({confirm=false;pending=""}) { Text("Cancel") }})

    val focus = remember { FocusRequester() }
    val feedback = LocalHapticFeedback.current
    val clipboard = LocalClipboardManager.current
    val depth = if (folder == "/") 0 else folder.count { it == '/' }
    val computer = devices[peer]
    val parts = remember(folder) { folder.split('/').filter { it.isNotBlank() } }
    fun title(index: Int): String = when(index) {
        0 -> "Shared devices"
        1 -> computer?.name?.takeIf { it.isNotBlank() } ?: parts[index]
        else -> parts[index]
    }
    var menu by remember { mutableStateOf(false) }
    var orderMenu by remember { mutableStateOf(false) }
    var actions by remember(entries) { mutableStateOf<RemoteItem?>(null) }
    var properties by remember(actions) { mutableStateOf(false) }
    var status by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val tiled = grid && LocalDensity.current.fontScale < 1.5f
    val canCreate = create && depth >= 3 && peer.isNotBlank()
    val selectable = remember(shown) { shown.asSequence().filter { !it.folder && it.online }.take(17).map { it.path }.toList() }
    fun select(file:RemoteItem) {
        if (loading || file.folder || !file.online) return
        selection = when {
            file.path in selection -> selection - file.path
            selection.size < 16 -> selection + file.path
            else -> { error = "Select up to 16 files per download."; return }
        }
        feedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    }
    fun open(file: RemoteItem, share: Boolean = false) {
        if (loading || !file.online || file !in entries.orEmpty() || context.grant() != access) {
            error = "This item is no longer available. Refresh and choose it again."
            return
        }
        if (file.folder) { navigate(file.path,file.peer); return }
        try {
            val uri = DocumentsContract.buildDocumentUri(context.packageName+".drive", access.id(file.path,file.peer))
            val intent = if (share) Intent(Intent.ACTION_SEND).setType(mime(file.name)).putExtra(Intent.EXTRA_STREAM,uri)
                else Intent(Intent.ACTION_VIEW).setDataAndType(uri,mime(file.name))
            intent.clipData = android.content.ClipData.newRawUri(null,uri)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            context.startActivity(Intent.createChooser(intent, if (share) null else "Open " + file.name))
        } catch (_: Exception) { error = "No compatible app could open this file. Check access or download a copy." }
    }
    fun clearSearch() { query=""; searching=false }
    BackHandler(searching || selection.isNotEmpty()) {
        if (selection.isNotEmpty()) selection=emptyList() else clearSearch()
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min=56.dp),verticalAlignment=Alignment.CenterVertically) {
            if (selection.isNotEmpty()) {
                IconButton({ selection=emptyList() }) { Symbol(Mark.BACK,"Clear selection") }
                Text("${selection.size} selected",Modifier.weight(1f),style=MaterialTheme.typography.titleMedium)
                if (selectable.size in 1..16) IconButton({selection=selectable}, enabled=!loading) {
                    Symbol(Mark.CHECK, "Select all visible files")
                }
                IconButton({prepare(entries.orEmpty().filter { it.path in selection })},
                    enabled=!loading && pending.isEmpty() && entries!=null) { Symbol(Mark.INBOX,"Download selected files") }
            } else {
                if (folder != home) IconButton(up) { Symbol(Mark.BACK,"Parent folder") }
                Text(if(folder==home) "Drive" else title(parts.lastIndex),
                    Modifier.weight(1f).padding(start=4.dp), style=MaterialTheme.typography.titleLarge,
                    maxLines=2,overflow=TextOverflow.Ellipsis)
                IconButton({ if(searching) clearSearch() else searching=true }) {
                    Symbol(Mark.SEARCH,if(searching)"Close search" else "Search")
                }
                Box {
                    IconButton({orderMenu=true}) { Symbol(Mark.SORT,"Sort by ${sort.title}") }
                    DropdownMenu(orderMenu,{orderMenu=false}) {
                        for (mode in DriveSort.entries) DropdownMenuItem(
                            text={ Text(mode.title) },leadingIcon={RadioButton(mode==sort,null)},
                            onClick={ change(mode, descending); orderMenu=false })
                        HorizontalDivider()
                        for (desc in listOf(false,true)) DropdownMenuItem(
                            text={ Text(if (desc) "Descending" else "Ascending") },leadingIcon={RadioButton(desc==descending,null)},
                            onClick={ change(sort,desc); orderMenu=false })
                    }
                }
                if (LocalDensity.current.fontScale < 1.5f) IconButton(toggleGrid) {
                    Symbol(if(grid) Mark.LIST else Mark.GRID,if(grid)"List view" else "Grid view")
                }
                Box {
                    IconButton({menu=true}) { Icon(painterResource(R.drawable.ic_more),"Drive options") }
                    DropdownMenu(menu,{menu=false}) {
                        DropdownMenuItem({Text("Refresh Drive")},{menu=false;revision++},enabled=!loading)
                        DropdownMenuItem({Text(driveGuideTitle)},{menu=false;setup()})
                        DropdownMenuItem({Text("Android Files & access")},{menu=false;manage()})
                        DropdownMenuItem({Text("TailBridge settings")},{menu=false;settings()})
                    }
                }
            }
        }
        AnimatedVisibility(searching) {
            LaunchedEffect(Unit) { focus.requestFocus() }
            OutlinedTextField(query,{query=it; browserScope.launch { state.scrollToItem(0) }},
                Modifier.fillMaxWidth().focusRequester(focus), singleLine=true,label={Text("Search this folder")})
        }
        if (folder != home && selection.isEmpty() && !searching) {
            val scroll = rememberScrollState()
            LaunchedEffect(scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
            Row(Modifier.horizontalScroll(scroll),verticalAlignment=Alignment.CenterVertically) {
                TextButton({navigate(home,"")}) { Text("Drive") }
                val first = if(home=="/") 0 else 1
                if (parts.size-first > 3) {
                    var ancestors by remember { mutableStateOf(false) }
                    Box {
                        IconButton({ancestors=true}) { Icon(painterResource(R.drawable.ic_more),"Earlier folders") }
                        DropdownMenu(ancestors,{ancestors=false}) {
                            for(i in first until parts.size-3) DropdownMenuItem({Text(title(i))},{
                                ancestors=false; navigate(parts.take(i+1).joinToString("/",prefix="/"),peer)
                            })
                        }
                    }
                }
                for(i in maxOf(first,parts.size-3)..parts.lastIndex) {
                    Icon(painterResource(R.drawable.ic_chevron),null,Modifier.size(14.dp),tint=colors.onSurfaceVariant)
                    TextButton({navigate(parts.take(i+1).joinToString("/",prefix="/"),peer)},enabled=i!=parts.lastIndex,
                        colors=ButtonDefaults.textButtonColors(disabledContentColor=colors.onSurface)) {
                        Text(title(i),Modifier.widthIn(max=156.dp), maxLines=1,overflow=TextOverflow.Ellipsis)
                    }
                }
            }
        }
        if (error.isNotBlank()) Row(verticalAlignment=Alignment.CenterVertically) {
            Text(error,Modifier.weight(1f),color=colors.error,style=MaterialTheme.typography.bodyMedium)
            TextButton({revision++}, enabled=!loading) { Text("Retry") }
            IconButton(setup) {Symbol(Mark.INFO,driveGuideTitle) }
        }
        val previews = remember(entries,revision) { PreviewPool() }
        PullToRefreshBox(isRefreshing=loading && entries!=null,onRefresh={ if(!loading)revision++ },
            modifier=Modifier.weight(1f)) {
            LazyVerticalGrid(if(tiled) GridCells.Adaptive(148.dp) else GridCells.Fixed(1),state=state,
                modifier=Modifier.fillMaxSize(),horizontalArrangement=Arrangement.spacedBy(12.dp),
                verticalArrangement=Arrangement.spacedBy(if(tiled) 12.dp else 0.dp),
                contentPadding=PaddingValues(bottom=16.dp)) {
                item(span={ GridItemSpan(maxLineSpan) }) {
                    Column {
                        if (depth <= 2 && !searching && !loading && !entries.isNullOrEmpty()) {
                            Text(if(depth == 2) "Shared folders" else "Shared devices",Modifier.padding(start=4.dp,top=12.dp,bottom=8.dp),
                                style=MaterialTheme.typography.titleMedium)
                        }
                        if (canCreate) CreatePanel(access,folder,peer,entries!=null && !loading) { revision++ }
                        if (loading && entries==null) {
                            repeat(4) {
                                Row(Modifier.fillMaxWidth().padding(vertical=12.dp),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                                    Spacer(Modifier.size(40.dp).background(colors.surfaceContainerHigh,MaterialTheme.shapes.small))
                                    Spacer(Modifier.padding(top=12.dp).fillMaxWidth(.55f).height(14.dp)
                                        .background(colors.surfaceContainerHigh,CircleShape))
                                }
                            }
                        } else if (shown.isEmpty() && error.isEmpty() && !loading) {
                            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment=Alignment.CenterHorizontally,
                                verticalArrangement=Arrangement.spacedBy(12.dp)) {
                                Symbol(if(query.isNotEmpty())Mark.SEARCH else Mark.FOLDER)
                                Text(when {
                                    query.isNotBlank() -> "No matching items"
                                    depth < 2 -> "No shared devices yet"
                                    depth == 2 -> "No folders shared with you"
                                    else -> "This folder is empty"
                                },style=MaterialTheme.typography.titleMedium)
                                if (query.isNotBlank()) TextButton(::clearSearch) { Text("Clear search") }
                                else if (depth <= 2) {
                                    Text("On your computer, share a folder using Taildrive. Ask your network administrator for permission to browse it.",
                                        style=MaterialTheme.typography.bodyMedium)
                                    TextButton(setup) { Text(driveGuideTitle) }
                                }
                            }
                        }
                    }
                }
                items(shown,key={it.path}) { file ->
                    val device = devices[file.peer]
                    DriveCell(access,file,device,tiled,previews,date,file.path in selection, !loading,
                        { if(selection.isEmpty()) open(file) else select(file) },
                        { if(file.folder) actions=file else select(file) }, { actions=file })
                }
            }
        }
        DriveTray(access,status,{status=!status})
    }
    actions?.let { file ->
        val enabled = file.online && !loading
        ModalBottomSheet(onDismissRequest = {actions=null}) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal=16.dp).padding(bottom=16.dp)) {
                Text(file.displayName(devices[file.peer]),style=MaterialTheme.typography.titleLarge)
                if (properties) {
                    Text(file.path,Modifier.padding(vertical=12.dp),style=MaterialTheme.typography.bodyMedium)
                    if (!file.online) Text("Computer offline")
                    if (file.modified>0) Text(date.format(Date(file.modified)))
                    if (!file.folder) {
                        if(file.size>=0) Text(byteLabel(file.size))
                        Text(mime(file.name))
                        Text(if(file.seekable)"Supports seeking" else "Download for seeking")
                    }
                } else {
                    if (!file.online) Text("Computer offline")
                    if (enabled && file.folder) Option(Mark.FOLDER,"Open") { actions=null;open(file) }
                    if (!file.folder && enabled) {
                        Option(Mark.ROUTE,"Open with") { actions=null;open(file) }
                        if (pending.isEmpty()) Option(Mark.INBOX,"Download") { actions=null;prepare(listOf(file)) }
                        Option(Mark.SEND,"Share") { actions=null;open(file,share=true) }
                        Option(Mark.LIST,if(file.path in selection)"Deselect" else "Select") { actions=null;select(file) }
                    }
                    Option(Mark.INFO,"Properties") { properties=true }
                }
                Option(Mark.TEXT,"Copy name") { clipboard.setText(AnnotatedString(file.name));actions=null }
                Option(Mark.ROUTE,"Copy path") { clipboard.setText(AnnotatedString(file.path));actions=null }
            }
        }
    }
}

private fun RemoteItem.displayName(device: Peer?) = when {
    folder && depth == 1 -> "Shared devices"
    folder && depth == 2 -> device?.name?.ifBlank { name } ?: name
    else -> name
}

internal fun previewSample(width:Int, height:Int): Int {
    require(width in 1..8192 && height in 1..8192)
    var sample = 1
    while (maxOf(width,height) > 128 * sample) sample *= 2
    return sample
}

private val previewSlots = kotlinx.coroutines.sync.Semaphore(2)
private class PreviewPool {
    val images = android.util.LruCache<String,android.graphics.Bitmap>(16)
    val permits = previewSlots
}

@Composable private fun DriveArtwork(item: RemoteItem, device: Peer?, grant: DriveGrant, pool: PreviewPool, tiled: Boolean) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < .5f
    val ext = item.name.substringAfterLast('.', "").lowercase()
    val (symbol, tint) = when {
        item.folder && item.depth == 2 -> (if (device?.os?.lowercase() in listOf("android","ios")) Mark.PHONE else Mark.LAPTOP) to colors.primary
        item.folder -> Mark.FOLDER to if(dark) Color(0xFFF4BC65) else Color(0xFF935600)
        ext in listOf("jpeg","jpg","png","webp","gif","mp4","mov","mkv") -> Mark.MEDIA to colors.secondary
        ext in listOf("mp3","flac","wav","ogg") -> Mark.PULSE to if(dark) Color(0xFF61D7CE) else Color(0xFF006661)
        ext == "pdf" -> Mark.FILE to colors.error
        ext in listOf("txt","md","doc","docx") -> Mark.TEXT to colors.primary
        else -> Mark.FILE to colors.onSurfaceVariant
    }
    val signal = remember(item,pool) { CancellationSignal() }
    DisposableEffect(signal) { onDispose { signal.cancel() } }
    var bitmap by remember(item,pool) { mutableStateOf(pool.images.get(item.path)) }
    if (item.previewable && bitmap == null) LaunchedEffect(signal) {
        delay(240)
        bitmap = withContext(Dispatchers.IO) {
            pool.permits.withPermit {
                ensureActive()
                try {
                    val data = context.driveRequest(grant,item.path,"read",signal,JSONObject()
                        .put("Peer",item.peer).put("Revision",item.revision).put("Offset",0)
                        .put("Size",item.size).put("Length",item.size))
                    val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds=true }
                    android.graphics.BitmapFactory.decodeByteArray(data,0,data.size,opts)
                    opts.inJustDecodeBounds=false
                    opts.inSampleSize = previewSample(opts.outWidth,opts.outHeight)
                    ensureActive()
                    android.graphics.BitmapFactory.decodeByteArray(data,0,data.size,opts)?.also {
                        signal.throwIfCanceled()
                        check(context.grant()==grant)
                        pool.images.put(item.path,it)
                    }
                } catch (e: CancellationException) { throw e }
                catch (_:Exception) { null }
            }
        }
    }
    Box(Modifier.size(if(tiled) 64.dp else 44.dp).clip(MaterialTheme.shapes.medium).background(tint.copy(alpha=.12f)),
        contentAlignment=Alignment.Center) {
        val image = bitmap
        if (image != null) Image(image.asImageBitmap(),null,Modifier.fillMaxSize(),
            contentScale=androidx.compose.ui.layout.ContentScale.Crop)
        else if (symbol == Mark.FOLDER) Canvas(Modifier.size(if(tiled) 44.dp else 30.dp)) {
            val w = size.width
            val h = size.height
            val radius = androidx.compose.ui.geometry.CornerRadius(w * .09f)
            drawRoundRect(tint.copy(alpha=.7f), androidx.compose.ui.geometry.Offset(.04f*w,.14f*h),
                androidx.compose.ui.geometry.Size(.44f*w,.35f*h), radius)
            drawRoundRect(tint.copy(alpha=.75f), androidx.compose.ui.geometry.Offset(.04f*w,.25f*h),
                androidx.compose.ui.geometry.Size(.92f*w,.56f*h), radius)
            drawRoundRect(tint, androidx.compose.ui.geometry.Offset(.04f*w,.37f*h),
                androidx.compose.ui.geometry.Size(.92f*w,.5f*h), radius)
        } else Symbol(symbol,tint=tint)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable private fun DriveCell(access:DriveGrant,file:RemoteItem, device:Peer?, tiled:Boolean, pool:PreviewPool,
    date:DateFormat, picked:Boolean, ready:Boolean, tap:()->Unit, hold:()->Unit, more:()->Unit) {
    val colors = MaterialTheme.colorScheme
    val name = remember(file,device) { file.displayName(device) }
    val background by animateColorAsState(if(picked) colors.secondaryContainer else if(tiled) colors.surfaceContainer
        else Color.Transparent,label="Selection")
    val label = when {
        !file.online -> "Offline"
        file.folder && file.depth == 1 -> "Network"
        file.folder && file.depth == 2 -> listOfNotNull(device?.os?.takeIf { it.isNotBlank() }, "Online").joinToString(" · ")
        file.folder && file.depth == 3 -> "Shared folder"
        else -> listOfNotNull(if(file.folder) "Folder" else if(file.size>=0) byteLabel(file.size) else "File",
            if(file.modified>0) date.format(Date(file.modified)) else null).joinToString(" · ")
    }
    val artwork: @Composable () -> Unit = {
        if (picked) Box(Modifier.size(if(tiled)64.dp else 44.dp).background(colors.primary,CircleShape),contentAlignment=Alignment.Center) {
            Symbol(Mark.CHECK,"Selected",colors.onPrimary)
        } else DriveArtwork(file,device,access,pool,tiled)
    }
    val description: @Composable () -> Unit = {
        Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Text(name,style=MaterialTheme.typography.titleMedium,maxLines=if(LocalDensity.current.fontScale>1.35f) 3 else 2,overflow=TextOverflow.Ellipsis)
            Text(label,style=MaterialTheme.typography.bodySmall,color=colors.onSurfaceVariant)
        }
    }
    val overflow: @Composable () -> Unit = {
        IconButton(more) { Icon(painterResource(R.drawable.ic_more),"Actions for $name") }
    }
    val mod = Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large).background(background)
        .semantics { selected=picked }
        .combinedClickable(enabled=ready && file.online, onClick=tap, onLongClick=hold,
            onLongClickLabel=if(file.folder)"Actions" else "Toggle selection",role=Role.Button)
    if (tiled) Column(mod.padding(start=12.dp,top=8.dp,end=4.dp,bottom=12.dp),
        verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) { artwork();overflow() }
        description()
    } else Row(mod.padding(start=4.dp,top=12.dp,bottom=12.dp),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        artwork()
        Box(Modifier.weight(1f)) { description() }
        overflow()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun DriveTray(access: DriveGrant, expanded:Boolean, toggle:()->Unit) {
    val current by DriveDownloads.state.collectAsStateWithLifecycle()
    val creating by DriveCreates.state.collectAsStateWithLifecycle()
    val context=LocalContext.current
    val previous by produceState<DownloadState?>(null,access) {
        value=withContext(Dispatchers.IO) { runCatching { DriveDownloads.previous(context,access) }.getOrNull() }
    }
    val download=current?.takeIf { it.grant==access } ?: previous
    val upload=creating?.takeIf { it.access==access }
    val label = when {
        download?.active==true && upload?.active==true -> "Uploading and downloading"
        download?.active==true -> download.message
        upload?.active==true -> upload.message
        download!=null || upload!=null -> "Transfer results"
        else -> return
    }
    Surface(color=MaterialTheme.colorScheme.surfaceContainer,shape=MaterialTheme.shapes.medium) {
        Column {
            Option(Mark.PULSE,label,action=toggle)
            if (download?.active == true && download.size > 0)
                ByteTrack(download.bytes.toFloat()/download.size)
            if (upload?.active == true && upload.size > 0)
                ByteTrack(upload.bytes.toFloat()/upload.size)
        }
    }
    if(expanded) ModalBottomSheet(onDismissRequest=toggle) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text("Transfers",style=MaterialTheme.typography.titleLarge)
            if (upload!=null) {
                UploadStatus(upload)
                if (!upload.active) {
                    val records by produceState(emptyList<String>(),upload.id) {
                        value = withContext(Dispatchers.IO) { DriveCreates.history(context,access) }
                    }
                    if (records.isNotEmpty()) LazyColumnRecords(records)
                }
            }
            DownloadSummary(access)
        }
    }
}

@Composable private fun UploadStatus(job:CreateProgress) {
    var fresh by remember(job.id) { mutableStateOf(false) }
    LaunchedEffect(job.sampled) {
        if(job.rate>0) {
            fresh=true
            delay((job.sampled+2200-android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0))
        }
        fresh=false
    }

    FieldSummary("Uploads & folders",job.message)
    if(job.active) {
            if(job.size>0) ByteTrack(job.bytes.toFloat()/job.size)
            else LinearProgressIndicator(Modifier.fillMaxWidth())
            if(job.bytes>0)Text(byteLabel(job.bytes)+(if(job.size>0)" / "+byteLabel(job.size) else "")+
                (if(fresh && job.rate>0)" · "+byteLabel(job.rate)+"/s" else "")+(job.eta?.takeIf { fresh }?.let{" · ~$it s"}?:""))
            TextButton({DriveCreates.cancel(job.access,job.id)}) { Text("Cancel remaining work") }

    }
}

@Composable
internal fun DownloadSummary(access: DriveGrant) {
    val context=LocalContext.current
    val current by DriveDownloads.state.collectAsStateWithLifecycle()
    var previous by remember(access) { mutableStateOf<DownloadState?>(null) }
    LaunchedEffect(access,current?.grant) {
        previous=withContext(Dispatchers.IO){runCatching{DriveDownloads.previous(context,access)}.getOrNull()}
    }
    val job=current?.takeIf { it.grant==access } ?: previous ?: return
    val scope=rememberCoroutineScope()
    var opening by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf("") }
    var fresh by remember(job.id) { mutableStateOf(false) }
    LaunchedEffect(job.sampled) {
        fresh = job.sampled > 0
        if (fresh) {
            delay((job.sampled+2200-android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0))
            fresh=false
        }
    }
    Column(Modifier.fillMaxWidth().animateContentSize(),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        FieldSummary("Downloads",job.message)
        if(job.active) {
            if(job.size<=0) LinearProgressIndicator(Modifier.fillMaxWidth())
            else ByteTrack(job.bytes.toFloat()/job.size)
            Text(byteLabel(job.bytes)+(if(job.size>=0)" / ${byteLabel(job.size)}" else "")+
                (job.rate?.takeIf { fresh }?.let{" · ${byteLabel(it)}/s"}?:"")+(job.eta?.takeIf { fresh }?.let{" · ~$it s"}?:""))
            TextButton({DriveDownloads.cancel(access,job.id)}) {Text("Cancel download")}
        }
        if(problem.isNotEmpty()) Text(problem,color=MaterialTheme.colorScheme.error)
        if (opening) LinearProgressIndicator(Modifier.fillMaxWidth())
        for (copy in job.copies) key(copy.uri) {
            var menu by remember {mutableStateOf(false)}
            Box {
                Option(Mark.FILE,copy.name,"Saved copy",enabled=!opening) { menu=true }
                DropdownMenu(menu,{menu=false}) {
                    for (share in listOf(false,true)) DropdownMenuItem({Text(if(share)"Share" else "Open")},{
                        menu=false
                        opening=true
                        scope.launch {
                            try {
                                val uri=copy.uri.toUri()
                                withContext(Dispatchers.IO) {
                                    val task=currentCoroutineContext()
                                    check(context.live(access))
                                    context.verifyLocal(uri,copy.digest){task.ensureActive()}
                                    check(context.grant()==access)
                                }
                                val intent=if(share) Intent(Intent.ACTION_SEND).setType(mime(copy.name)).putExtra(Intent.EXTRA_STREAM,uri)
                                    else Intent(Intent.ACTION_VIEW).setDataAndType(uri,mime(copy.name))
                                intent.clipData=android.content.ClipData.newRawUri(null,uri)
                                context.startActivity(Intent.createChooser(intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),null))
                            } catch(e:CancellationException){throw e}
                            catch(_:Exception){problem="File changed or access expired. Open the saved copy in Files."}
                            finally {opening=false}
                        }
                    })
                }
            }
        }
    }
}

@Composable
private fun CreatePanel(access:DriveGrant, folder:String, peer:String, enabled:Boolean, refresh:()->Unit) {
    val context=LocalContext.current
    val current by DriveCreates.state.collectAsStateWithLifecycle()
    val job=current?.takeIf { it.access==access }
    var dialog by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf("") }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var records by remember { mutableStateOf(emptyList<String>()) }
    var observed by remember { mutableStateOf(job?.takeUnless { it.active }?.id.orEmpty()) }
    val scope=rememberCoroutineScope()
    LaunchedEffect(job?.id,job?.active) {
        if(job?.active==true) observed=""
        else {
            records=withContext(Dispatchers.IO){ DriveCreates.history(context,access) }
            if(job!=null && observed!=job.id) {
                observed=job.id
                refresh()
            }
        }
    }
    fun submit(files:List<android.net.Uri>) {
        error=if(DriveCreates.start(context,access,folder,peer,name,files)) "" else "Choose up to 16 files and wait for active operations to finish."
    }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { files ->
        if(files.isNotEmpty())submit(files.distinct())
    }
    Column(Modifier.fillMaxWidth().animateContentSize()) {

        var choosing by remember(folder,access) { mutableStateOf(false) }
        if(job?.active!=true) {
            Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                TextButton({choosing=!choosing},enabled=enabled) { Text(if(choosing) "Hide file actions" else "Add to this folder") }
                Explain("Taildrive permissions","Browsing does not grant write access. The computer checks each new file or folder when you submit it. Android Files stays read-only. Ask the owner for write access if denied.",Mark.FOLDER)
                if(records.isNotEmpty()) TextButton({expanded=!expanded}) { Text("Activity") }
            }
            if(choosing) {
            Text("Write access unknown · checked when you submit",style=MaterialTheme.typography.bodySmall)
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SoftAction({dialog="Upload copies"},enabled=enabled) {
                    Icon(painterResource(R.drawable.ic_send),null,Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Upload")
                }
                TextButton({name="";dialog="New folder"},enabled=enabled) { Text("New folder") }
            }
            }
            if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
        }
    }
    if(expanded && records.isNotEmpty()) {
        LazyColumnRecords(records)
        TextButton({dialog="Clear activity"},enabled=job?.active!=true) { Text("Clear activity") }
    }
    if(dialog!="")AlertDialog(onDismissRequest={dialog=""},title={Text(dialog)},text={
        Column(Modifier.verticalScroll(rememberScrollState())) {
            if(dialog!="Clear activity") {
                Text("In " + folder.substringAfterLast('/'))
                Text("The computer must allow changes to this folder.", style=MaterialTheme.typography.bodySmall)
            }
            when(dialog) {
                "New folder" -> OutlinedTextField(name,{name=it},label={Text("Folder name")},singleLine=true,
                    isError=name.isNotEmpty()&&!driveLeaf(name),supportingText={Text("Use a single name without path separators or reserved characters.")})
                "Upload copies" -> Text("Choose up to 16 documents. Each gets a new Upload folder and a unique filename. Copies are visible while uploading. Keep TailBridge open. Interruptions may leave partial files. Check activity before starting again.")
                else -> Text("Remove local records for this account, including recovery hints? Remote files stay in place.")
            }
        }
    },confirmButton={TextButton({
        when(dialog) {
            "New folder" -> submit(emptyList())
            "Upload copies" -> try { picker.launch(arrayOf("*/*")) } catch(_:Exception){error="Document picker unavailable."}
            else -> scope.launch {
                if(withContext(Dispatchers.IO){DriveCreates.clear(context,access)})records=emptyList()
                else error="Cannot clear while operations are active or access has changed."
            }
        }
        dialog=""
    },enabled=dialog!="New folder"||driveLeaf(name)){ Text(when(dialog){"New folder"->"Create";"Upload copies"->"Choose files";else->"Clear"}) }},
    dismissButton={TextButton({dialog=""}){Text("Cancel")}})
}

@Composable
private fun LazyColumnRecords(records:List<String>) {
    androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max=240.dp)) {
        items(records.size) { i -> Text(records[i],Modifier.padding(vertical=8.dp),style=MaterialTheme.typography.bodySmall) }
    }
}
