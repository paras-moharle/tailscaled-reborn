package com.paras.tailbridge

import androidx.compose.ui.graphics.graphicsLayer

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged

import android.content.ClipData
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.compose.animation.Crossfade
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.focus.focusRequester
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal enum class Page(val label: String, val icon: Int) {
    HOME("Home", R.drawable.ic_system), DEVICES("Devices", R.drawable.ic_device),
    SHARE("Share", R.drawable.ic_send), DRIVE("Drive", R.drawable.ic_folder), NETWORK("Network", R.drawable.ic_globe),
    SETTINGS("Settings", R.drawable.ic_settings)
}

internal val primaryTabs = listOf(Page.HOME, Page.DEVICES, Page.SHARE, Page.DRIVE, Page.NETWORK)

internal fun notificationPage(action: String?) = when (action) {
    "com.tailbridge.UPDATES" -> Page.SETTINGS
    "com.tailbridge.TRANSFERS" -> Page.SHARE
    else -> null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BridgeShell(reader: StatusReader, snapshot: Snapshot?, loading: Boolean,
                failure: ReadFailure?, theme: AppearanceChoice, changeTheme: (Int) -> Unit, refreshed: Long, refresh: () -> Unit) {
    val host = androidx.activity.compose.LocalActivity.current as? NextActivity
    val entryRevision = host?.entryRevision ?: 0
    val destination = notificationPage(host?.intent?.action)
    val updateEntry = destination == Page.SETTINGS
    var page by rememberSaveable { mutableStateOf(destination ?: Page.HOME) }
    var query by rememberSaveable { mutableStateOf("") }
    var onlineOnly by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var pending by remember { mutableStateOf<Control?>(null) }
    var busy by remember { mutableStateOf(false) }
    var detail by rememberSaveable { mutableStateOf<GuidePage?>(null) }
    val controls = failure.canQueryController && page in listOf(Page.NETWORK, Page.SETTINGS, Page.SHARE, Page.DRIVE)
    var fallback by remember(snapshot,failure) { mutableStateOf<Set<String>?>(null) }
    LaunchedEffect(controls, loading, snapshot) {
        if (needCapabilities(controls,loading,snapshot,fallback)) fallback=controllerFeatures()
    }
    val features=snapshot?.features ?: fallback.takeUnless { loading || !failure.canQueryController }
    var authSince by rememberSaveable { mutableLongStateOf(0L) }
    var authRevision by rememberSaveable { mutableStateOf("") }
    var authMsg by rememberSaveable { mutableStateOf("") }
    var updateHint by remember(snapshot?.engineVersion) { mutableStateOf("") }
    val context=LocalContext.current
    LaunchedEffect(snapshot,loading,failure) {
        if(loading)return@LaunchedEffect
        pending=null
        if(authSince>0L) {
            authMsg=when {
                failure!=null -> "Sign-in interrupted. Check module access, then refresh."
                snapshot?.state=="Running" && snapshot.enrollment!=null -> "Active enrollment reported by the daemon. Check the account below."
                snapshot?.state=="NeedsMachineAuth" -> "Sign-in needs administrator approval."
                !recentHandoff(authSince,System.currentTimeMillis()) -> "Local wait expired. Check your account before starting again."
                else -> "Sign-in not confirmed. Finish in the browser, then refresh."
            }
            if(snapshot?.state=="Running" || !recentHandoff(authSince,System.currentTimeMillis())) authSince=0
        }
    }
    LaunchedEffect(authSince) {
        val start=authSince
        if(start>0L) {
            kotlinx.coroutines.delay((start+600000-System.currentTimeMillis()).coerceIn(0L,600000L))
            if(start==authSince) {
                authSince=0L
                authMsg="No recent confirmation. Refresh before reopening sign-in."
            }
        }
    }
    fun launchLogin(data:Administration,resume:Boolean) {
        if(busy || loading)return
        busy=true
        authMsg="Checking sign-in with the daemon…"
        scope.launch {
            try {
                val link=requestLogin(data.revision,resume)
                if(link==null){authMsg="Session changed. Refreshing account…"; refresh()}
                else {
                    authRevision=data.revision
                    authSince=System.currentTimeMillis()
                    authMsg="Waiting for the daemon to confirm sign-in."
                    context.startActivity(Intent(Intent.ACTION_VIEW,link.toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
                }
            } catch(e:CancellationException){throw e}
            catch(_:Exception){
                authMsg=if(resume)"No current browser link. Refresh and check the server before starting again."
                    else "Sign-in unconfirmed. Check the active profile, browser and transfers, then refresh."
            } finally { busy=false }
        }
    }
    val accountActions:@Composable (Administration)->Unit={data ->
        if(authMsg.isNotEmpty())Text(authMsg,Modifier.semantics { liveRegion=LiveRegionMode.Polite })
        if(snapshot?.state=="NeedsLogin") {
            if("session-v2" in features.orEmpty()) {
                val waiting=authSince>0L && authRevision==data.revision
                if(!waiting) PrimaryAction({launchLogin(data,false)},enabled=!busy&&!loading){Text(if (data.server.isBlank() || hostedDnsOrigin(data.server)) "Sign in with Tailscale" else "Sign in with your server")}
                TextButton({launchLogin(data,true)},enabled=!busy&&!loading){Text("Reopen existing sign-in")}
                if(waiting)TextButton({authSince=0;authMsg="Stopped waiting. Close the browser tab to abandon sign-in. A submitted request may still complete."}){Text("Stop waiting")}
            } else Text("Update the module for profile-checked browser login or use reborn login.")
        }
        TextButton(refresh,enabled=!loading&&!busy){Text("Check account status")}
    }
    pending?.let { op ->
        AlertDialog(onDismissRequest = { pending = null },
            title = { Text(op.title) }, text = { Text(op.warning, Modifier.verticalScroll(rememberScrollState())) },
            dismissButton = { TextButton({ pending = null }) { Text("Cancel") } },
            confirmButton = { ConfirmAction {
                if (busy || pending != op) return@ConfirmAction
                pending = null
                busy = true
                scope.launch {
                    val message = try { applyControl(op) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { "Unable to verify. Refresh before retrying." }
                    finally { busy = false }
                    refresh()
                    snackbar.showSnackbar(message)
                }
            } })
    }
    val current = snapshot.takeUnless { loading }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var favorites by remember(snapshot?.enrollment) { mutableStateOf(emptySet<String>()) }
    val feedback = LocalHapticFeedback.current
    var saving by remember { mutableStateOf(false) }
    var direct by remember { mutableStateOf(context.directSharing()) }
    var legacyRecipients by remember { mutableStateOf(false) }
    var savingDirect by remember { mutableStateOf(false) }
    var directError by remember { mutableStateOf(false) }
    LaunchedEffect(current, direct, loading) {
        if(loading)return@LaunchedEffect
        favorites = current?.let { context.loadFavorites(it) }.orEmpty()
        legacyRecipients = favorites.isEmpty() && current != null && kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            (context.getSharedPreferences("MainActivity", android.content.Context.MODE_PRIVATE)
                .all["targets"] as? String)?.isNotBlank() == true
        }
        if (!loading && android.os.Build.VERSION.SDK_INT >= 29) {
            directError = !context.syncDirectShare(current, favorites, direct)
        }
    }
    val peers = remember(snapshot, favorites) {
        snapshot?.peers.orEmpty().takeIf { snapshot?.state == "Running" }.orEmpty().prioritized(favorites)
    }


    val pinned = remember(peers, favorites) { peers.asSequence().filter { it.id in favorites }.take(4).toList() }
    val preview = remember(peers, pinned) { pinned.ifEmpty { peers.asSequence().filter { it.online }.take(4).toList() } }
    val duplicates = remember(peers) { duplicateDeviceNames(peers) }
    val available = if (page == Page.SHARE) remember(current, peers) {
        eligibleRecipients(current, peers)
    } else emptyList()
    val sections = if (page == Page.DEVICES) remember(peers, query, onlineOnly, favorites) {
        peers.matching(query, onlineOnly).favoriteSections(favorites)
    } else emptyList()
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedOwner by rememberSaveable { mutableStateOf<String?>(null) }
    val ownerKey=remember(snapshot?.enrollment){ snapshot?.enrollment?.driveScope() }
    fun showDevice(id:String) { selectedOwner=ownerKey; selected=id }
    LaunchedEffect(loading,ownerKey,snapshot?.state) {
        if(!loading && (ownerKey!=selectedOwner || snapshot?.state!="Running")) selected=null
    }
    val colors = MaterialTheme.colorScheme
    selected?.takeIf { selectedOwner==ownerKey }?.let { id -> peers.singleOrNull { it.id==id } }?.let { peer ->
        val recipient = snapshot?.recipient(peer.id)
        val pinned = peer.id in favorites
        key(recipient,peer.id) { DeviceDetails(peer,pinned,recipient,saving,loading,"peer-check-v1" in features.orEmpty(), {
            if (recipient != null && current!=null && !saving) {
                saving = true
                scope.launch {
                    try {
                        if (context.saveFavorite(recipient, !pinned)) {
                            favorites = context.loadFavorites(current)
                            if ((peer.id in favorites) != pinned) feedback.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            if (direct) directError = !context.syncDirectShare(current, favorites, true)
                        } else snackbar.showSnackbar("Could not save favorite")
                    } finally { saving = false }
                }
            }
        }) { selected = null } }
    }

    var part by rememberSaveable { mutableStateOf(if (updateEntry) SettingsPart.UPDATES else null) }
    var previous by rememberSaveable { mutableStateOf(Page.HOME) }
    var tab by rememberSaveable { mutableStateOf(if (destination == Page.SHARE) ShareTab.ACTIVITY else ShareTab.SEND) }
    var net by rememberSaveable { mutableStateOf<NetPage?>(null) }
    var shortcut by rememberSaveable { mutableStateOf(updateEntry) }
    fun settings(target: SettingsPart? = null) {
        shortcut = target != null
        previous = page
        part = target
        page = Page.SETTINGS
    }
    fun share(target: ShareTab) {
        tab = target
        page = Page.SHARE
    }
    fun back() {
        if (page == Page.NETWORK && net != null) { net = null; return }
        if (page == Page.SETTINGS) {
            if (part != null && !shortcut) part = null
            else { page = previous; part = null }
        } else page = Page.HOME
    }
    val positions = Page.entries.map { key(it) { rememberLazyListState() } }
    val sharePositions = ShareTab.entries.map { key(it) { rememberLazyListState() } }
    val settingPositions = SettingsPart.entries.map { key(it) { rememberLazyListState() } }
    val networkShortcutScroll = key(net) { rememberLazyListState() }
    val savedGuides = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    var origin by rememberSaveable { mutableStateOf<GuidePage?>(null) }
    LaunchedEffect(entryRevision) {
        if (entryRevision > 0 && destination != null) {
            selected = null
            detail = null
            origin = null
            pending = null
            page = destination
            previous = Page.HOME
            shortcut = true
            part = if (updateEntry) SettingsPart.UPDATES else null
            if (destination == Page.SHARE) tab = ShareTab.ACTIVITY
            if (destination == Page.SHARE) sharePositions[ShareTab.ACTIVITY.ordinal].scrollToItem(0)
            else settingPositions[SettingsPart.UPDATES.ordinal].scrollToItem(0)
        }
    }
    detail?.let {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            savedGuides.SaveableStateProvider(it.name) {
                GuideScreen(it, current, failure, loading, refresh, { target ->
                    origin = it
                    detail = target
                }) { detail = origin; origin = null }
            }
        }
        return
    }

    BackHandler(page != Page.HOME) { back() }
    val tabs = primaryTabs
    val driveState = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    Scaffold(snackbarHost = { SnackbarHost(snackbar) }, bottomBar = {
        if (page != Page.SETTINGS) Box {
            val config = androidx.compose.ui.platform.LocalConfiguration.current
            val compact = config.fontScale >= 1.5f || config.screenWidthDp < 350
            NavigationBar(containerColor = colors.surface, tonalElevation = 0.dp) {
                tabs.forEach { dest ->
                    NavigationBarItem(selected = page == dest,
                        colors=NavigationBarItemDefaults.colors(indicatorColor=colors.primary.copy(alpha=.13f),
                            selectedIconColor=colors.primary,selectedTextColor=colors.onSurface),
                        onClick = {
                        if (dest == Page.NETWORK && page == dest) net = null
                        page = dest
                    }, icon = {
                        val description = if (compact) dest.label else null
                        when (dest) {
                            Page.HOME -> Symbol(Mark.HOME, description, LocalContentColor.current)
                            Page.DRIVE -> Symbol(Mark.DRIVE, description, LocalContentColor.current)
                            Page.SHARE -> Symbol(Mark.SEND, description, LocalContentColor.current)
                            else -> Icon(painterResource(dest.icon), description)
                        }
                    }, label = if (compact) null else { { Text(dest.label, maxLines = 1) } })
                }
            }
            TabTrack(tabs.indexOf(page), tabs.size)
        }
    }) { inset ->
        val scroll = when (page) {
            Page.SHARE -> sharePositions[tab.ordinal]
            Page.SETTINGS -> part?.let { settingPositions[it.ordinal] } ?: positions[page.ordinal]
            Page.NETWORK -> if (net != null) networkShortcutScroll else positions[page.ordinal]
            else -> positions[page.ordinal]
        }
        Column(Modifier.fillMaxSize().padding(inset).imePadding(), horizontalAlignment = Alignment.CenterHorizontally) {
            if (page == Page.DRIVE) {
                var guide by rememberSaveable { mutableStateOf(false) }
                if(guide) DriveSetup { guide=false }
                if (loading) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    TextButton({guide=true}) {Text(driveGuideTitle)}
                } else driveState.SaveableStateProvider(ownerKey ?: "offline") {
                    val panels=androidx.compose.runtime.saveable.rememberSaveableStateHolder()
                    if(failure!=null) {
                        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp)) {
                            DevicePairArt()
                            AccessRetry(false,failure,refresh)
                            SoftAction({guide=true}) {Text(driveGuideTitle)}
                        }
                    } else panels.SaveableStateProvider("browser") {
                        DrivePanel("drive-read-v2" in features.orEmpty() && current?.mode == TunnelMode.KERNEL,
                            current?.enrollment,"drive-create-v1" in features.orEmpty(),current?.peers.orEmpty(),
                            {settings()},{guide=true},null,{})
                    }
                }
                return@Column
            }
            Row(Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (page == Page.SETTINGS || (page == Page.NETWORK && net != null)) IconButton(::back) { Symbol(Mark.BACK,"Back") }
                PageTitle(when(page) {
                    Page.HOME -> "TailBridge"
                    Page.NETWORK -> net?.title ?: "Network"
                    Page.SETTINGS -> part?.title ?: "Settings"
                    else -> page.label
                }, Modifier.weight(1f).padding(start = 4.dp))
                if (page == Page.NETWORK || page == Page.DEVICES) {
                    IconButton(refresh, enabled=!loading) { Icon(painterResource(R.drawable.ic_refresh),"Refresh status") }
                }
                if (page != Page.SETTINGS && !(page==Page.NETWORK && net!=null)) IconButton({ settings() }) {
                    Icon(painterResource(R.drawable.ic_settings), "Settings")
                }
            }
            if (page == Page.SHARE) {
                val config=androidx.compose.ui.platform.LocalConfiguration.current
                val choices:@Composable ()->Unit = {
                    ShareTab.entries.forEach { option ->
                        Tab(selected = option == tab, onClick = { tab = option },
                            selectedContentColor=colors.primary, unselectedContentColor=colors.onSurfaceVariant,
                            text = { Text(option.title,maxLines=1) })
                    }
                }
                if(config.screenWidthDp < 350 || config.fontScale > 1.2f)
                    PrimaryScrollableTabRow(selectedTabIndex=tab.ordinal,edgePadding=8.dp,containerColor=colors.background,tabs=choices)
                else PrimaryTabRow(selectedTabIndex=tab.ordinal,modifier=Modifier.widthIn(max=680.dp),
                    containerColor=colors.background,tabs=choices)
            }
            LazyColumn(Modifier.widthIn(max = 680.dp).fillMaxWidth(), state = scroll,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (page == Page.HOME) {
                    item {
                        ConnectionCard(snapshot, loading, failure, refresh) {
                            if(current != null && "admin-v1" in features.orEmpty() && "connection-v1" in features.orEmpty() && current.enrollment!=null && current.state in listOf("Running","Stopped") && !current.expired) {
                                val enable=current.state=="Stopped"
                                SoftAction({
                                    if(!busy){
                                        busy=true
                                        scope.launch {
                                            try {
                                                val a=readAdmin()
                                                check(a.node==current.enrollment.selfId)
                                                pending=Control.Admin(a.revision,AdminAction.CONNECTION,if(enable)"on" else "off",if(enable)"Connect" else "Disconnect")
                                            }catch(e:CancellationException){throw e}
                                            catch(_:Exception){snackbar.showSnackbar("Account unavailable or changed. Refresh and try again.")}
                                            finally {busy=false}
                                        }
                                    }
                                },enabled=!busy){if(busy)CircularProgressIndicator(Modifier.size(20.dp),strokeWidth=2.dp) else Text(if(enable)"Connect" else "Disconnect")}

                            }
                        }
                    }
                    item {
                        Row(Modifier.fillMaxWidth()) {
                            Quick(Mark.SEND, "Send", Modifier.weight(1f)) { share(ShareTab.SEND) }
                            Quick(Mark.INBOX, "Received", Modifier.weight(1f)) { share(ShareTab.RECEIVED) }
                            Quick(Mark.ROUTE, "Exit node", Modifier.weight(1f)) { net = NetPage.EXIT; page = Page.NETWORK }
                            Quick(Mark.INFO, "Details", Modifier.weight(1f)) { settings(SettingsPart.CONNECTION) }
                        }
                    }
                    if (failure != null || current?.state in listOf("NeedsLogin","NeedsMachineAuth","NoState") ||
                        current?.expired == true || current?.integrated == false || authSince > 0L) item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (failure == ReadFailure.STOPPED) {
                            PrimaryAction({ pending = Control.Service(LifecycleAction.START) }, enabled = !busy && !loading) {
                                Text("Start service")
                            }
                        } else if (failure == ReadFailure.DAEMON)
                            TextButton({settings(SettingsPart.SERVICE)}){ Text("Service & recovery") }

                        if(snapshot!=null && !snapshot.integrated) Text("Legacy module. Update Reborn to use account and transfer controls.")
                        if(current!=null && "admin-v1" in features.orEmpty()) {
                            if(current.expired || current.state=="NeedsLogin" || authSince>0L)
                                PrimaryAction({ settings(SettingsPart.ACCOUNT) }) { Text("Continue sign-in") }
                            if(current.state=="NeedsMachineAuth") Text("Waiting for administrator approval. Refresh after approval.")

                            }
                            if (current?.state == "NoState") TextButton(refresh) { Text("Check connection again") }
                            if (failure != null) TextButton({ detail = GuidePage.ACCESS }) { Text("Review access") }
                        }
                    }
                    if (snapshot != null) item {
                        SectionHeading(when {
                            loading -> "Last known devices"
                            pinned.isNotEmpty() -> "Favorites"
                            current?.state != "Running" -> "Devices"
                            else -> "Online devices"
                        }, "View all") { page = Page.DEVICES }
                    }
                    if (preview.isEmpty() && current?.state == "Running") item { QuietState(Mark.LAPTOP,"No other devices online","Connect another device to this network to send files.") }
                    items(preview, key = { it.id }) { peer ->
                        PeerShortcut(peer, { showDevice(peer.id) }, peer.name.trim().lowercase() in duplicates) {
                            current?.recipient(peer.id)?.takeIf { !current.expired && current.resolve(it) != null }?.let { target ->
                                ChooseFiles(target, compact = true)
                            }
                        }
                    }
                    item { RecentActivity({ share(ShareTab.RECEIVED) }) { share(ShareTab.ACTIVITY) } }
                }
                if (page == Page.DEVICES || page == Page.NETWORK) {
                    if (loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    else if (current?.state != "Running") item { Text(failure?.guidance ?: current?.connectionLabel().orEmpty()) }
                }
                when (page) {
                    Page.DEVICES -> {
                        if (legacyRecipients) item {
                            Text("Earlier recipients are saved without account identifiers. Star each trusted device again for this account.")
                        }
                        item {
                            Column {
                                Row(verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                                    IconButton({searchOpen=!searchOpen; if (!searchOpen) query=""}) {
                                        Symbol(Mark.SEARCH,if(searchOpen)"Close search" else "Search devices")
                                    }
                                    FilterChip(onlineOnly, { onlineOnly = !onlineOnly }, { Text("Online only") })
                                }
                                androidx.compose.animation.AnimatedVisibility(visible=searchOpen) {
                                    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
                                    LaunchedEffect(searchOpen) { if (searchOpen) focus.requestFocus() }
                                    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().focusRequester(focus),
                                        singleLine = true, label = { Text("Search name, address or platform") })
                                }
                            }
                        }
                        for ((heading, group) in sections) {
                            if (heading.isNotEmpty()) item { Text(heading, style = MaterialTheme.typography.labelLarge,
                                color = colors.onSurfaceVariant) }
                            items(group, key = { it.id }) { peer ->
                                PeerShortcut(peer, { showDevice(peer.id) }, peer.name.trim().lowercase() in duplicates) {
                                    current?.recipient(peer.id)?.takeIf { !current.expired && peer.sendRestriction == null }?.let {
                                        ChooseFiles(it, compact = true)
                                    }
                                }
                            }
                        }
                        if (sections.all { it.second.isEmpty() } && current?.state == "Running") item { QuietState(Mark.PEOPLE,"No matching devices","Clear the search or check which devices are connected.") }
                    }
                    Page.NETWORK -> {
                        val supported = features.orEmpty()
                        val inspect = "network-inspect-v1" in supported && "admin-v1" in supported
                        if (net == NetPage.ADB && "adb-tailnet-v1" in supported) item {
                            key(current?.enrollment) { AdbPanel(current?.enrollment?.tailnet) }
                        } else if (current != null) {
                            if (net == NetPage.ADDRESSES) item {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(current.device.ifBlank { "This device" }, style = MaterialTheme.typography.titleMedium)
                                    current.addresses.forEach { AddressRow(if (':' in it) "IPv6" else "IPv4", it) }
                                    if (current.dnsSuffix.isNotEmpty()) AddressRow("DNS suffix", current.dnsSuffix)
                                    Version(reader, current)
                                }
                            } else if ("admin-v1" in supported) item {
                                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                    key(current.enrollment) {
                                        AdminPanel(current, false, busy, section = net, choose = { net = it },
                                            refreshed = refreshed, network = if (inspect) reader else null) { pending = it }
                                    }
                                }
                            }
                            if (!inspect && net == null) {
                                if ("admin-v1" !in supported) item {
                                    Group("This phone") { Option(Mark.PHONE,"Device addresses") { net = NetPage.ADDRESSES } }
                                }
                                if ("resolvers-v1" in supported && current.state == "Running") item {
                                    ResolverPanel(current, "nextdns-v1" in supported)
                                }
                                item { NetworkPolicy(reader, current, supported, busy) { pending = it } }
                            }
                        }
                        if (net == null && "adb-tailnet-v1" in supported) item {
                            Group("Developer access") {
                                Option(Mark.TERMINAL, "ADB over Tailscale", "Debug from a trusted computer") { net=NetPage.ADB }
                            }
                        }
                    }
                    Page.DRIVE -> Unit
                    Page.SHARE -> {
                        if (!failure.canQueryController && !loading) item {
                            Column { Text(failure?.guidance.orEmpty()); TextButton(refresh) { Text("Check access") } }
                        }
                        when (tab) {
                            ShareTab.SEND -> {
                                item {
                                    Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
                                        ActiveTransfer()
                                        SendChoices()
                                    }
                                }
                                item { SectionHeading("Send to a device", "All devices") { page = Page.DEVICES } }
                                if (available.isEmpty()) item {
                                    if (loading) Text("Checking devices…") else QuietState(Mark.SEND,"No devices available yet","You can choose files now and select a recipient when they come online.")
                                }
                                items(available, key = { it.id }) { peer ->
                                    PeerShortcut(peer, { showDevice(peer.id) }, peer.name.trim().lowercase() in duplicates) {
                                        if (peer.id in favorites) Symbol(Mark.STAR, "Favorite")
                                        current?.recipient(peer.id)?.let { ChooseFiles(it, compact = true) }
                                    }
                                }
                            }
                            ShareTab.RECEIVED -> {
                                item { ArrivalsPanel(false) }
                                if ("receipts-v1" in features.orEmpty()) item { key(current?.enrollment) { ReceivedFiles(current?.enrollment) } }
                                else item { if (loading) Text("Checking files…") else QuietState(Mark.FOLDER,"File history unavailable","Open your receiving folder to check recent files.") }
                                item { TextButton({ settings(SettingsPart.SHARE) }) { Text("Sharing preferences") } }
                            }
                            ShareTab.ACTIVITY -> {
                                item {
                                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                        ActiveTransfer()
                                        key(current?.enrollment) { RecoveryPanel(current?.enrollment) }
                                        ActivityHistory()
                                    }
                                }
                            }
                        }
                    }
                    Page.SETTINGS -> when (part) {
                        null -> item {
                            SettingsIndex(current, theme.preset, updateHint, { part = it }, { detail = it }) {
                                net = null
                                page = Page.NETWORK
                            }
                        }
                        SettingsPart.CONNECTION -> item {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (current != null) {
                                    if (refreshed > 0) Text("Last checked " + java.text.DateFormat.getTimeInstance().format(java.util.Date(refreshed)))
                                    current.addresses.forEach { AddressRow(if (':' in it) "IPv6" else "IPv4", it) }
                                    Detail("Tunnel", when (current.mode) {
                                        TunnelMode.KERNEL -> "Kernel TUN"
                                        TunnelMode.USERSPACE -> "Userspace"
                                        else -> "Unknown"
                                    })
                                    current.enrollment?.let { Detail("Network", it.tailnet) }
                                    Detail("Exit node", if (current.exitNode) "Selected" else "None reported", R.drawable.ic_route)
                                    current.engineVersion?.let { Detail("Engine", it) }
                                    Detail("Health warnings", current.healthWarnings?.toString() ?: "Unavailable")

                                } else Text(failure?.guidance ?: "Checking connection…")
                                TextButton(refresh, enabled = !loading) { Text("Refresh connection") }
                            }
                        }
                        SettingsPart.ACCOUNT -> {
                        if ("admin-v1" in features.orEmpty() && current != null) item {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            key(current.enrollment) { AdminPanel(current, true, busy,accountActions, refreshed = refreshed) { pending = it } }
                            if ("session-v1" in features.orEmpty()) {
                            when (current.state) {
                                "NeedsMachineAuth" -> Text("Waiting for device approval")
                                "Running", "Stopped" -> current.enrollment?.let { enrollment ->
                                    TextButton(enabled = !busy, onClick = { pending = Control.Logout(enrollment) }) {
                                        Text("Sign out")
                                    }
                                }
                            }
                            }
                        }
                        }

                            else item { AccessRetry(loading, failure, refresh) }
                        }
                        SettingsPart.THEME -> item {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (theme.inherited) Text("Your previous appearance settings are active. Selecting a preset replaces that combination.")
                            Appearance(theme.preset, changeTheme)
                            if (theme.preset != 0 || theme.inherited) TextButton({ changeTheme(0) }) { Text("Reset theme to system") }
                            }
                        }

                        SettingsPart.SHARE -> {
                            if ("folder-v1" in features.orEmpty()) item { key(refreshed) { ReceiveFolder() } }
                            else item { AccessRetry(loading, failure, refresh) }
                        if (android.os.Build.VERSION.SDK_INT >= 29) item {
                            ListItem(modifier = Modifier.clip(MaterialTheme.shapes.large), colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainer), headlineContent = { Text("Direct Share") },
                                leadingContent={Explain("Direct Share","Show favorite devices in Android’s share menu. Choosing one opens a review screen. It never sends automatically.",Mark.SEND)},
                                supportingContent = { Text(when {
                                    directError -> "Android could not update sharing suggestions. Refresh to retry."
                                    direct && current?.enrollment?.stableTailnetId.isNullOrBlank() -> "Waiting for a stable tailnet identity."
                                    else -> "Suggest favorite devices when sharing."
                                }) }, trailingContent = {
                                    BridgeSwitch(checked = direct, enabled = !savingDirect, onCheckedChange = { requested ->
                                        savingDirect = true
                                        scope.launch {
                                            try {
                                                val saved = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                                    context.getSharedPreferences("next_appearance", android.content.Context.MODE_PRIVATE)
                                                        .edit().putBoolean("direct_share", requested).commit()
                                                }
                                                if (saved) direct = context.directSharing()
                                                else snackbar.showSnackbar("Could not save sharing suggestions. Check storage.")
                                            } finally { savingDirect = false }
                                        }
                                    })
                                })
                        }

                            item { ArrivalsPanel(!loading && failure.canQueryController, preferences = true) }
                        }
                        SettingsPart.UPDATES -> {
                        if ("generations-v1" in features.orEmpty()) item(key = "updates") {
                            key(entryRevision) { UpdatePanel(current?.engineVersion, busy, true, { updateHint=it },
                                if (updateEntry) entryRevision else 0) { pending = it } }
                        }

                            else item { AccessRetry(loading, failure, refresh) }
                        }
                        SettingsPart.SERVICE -> item {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if ("service-v1" in features.orEmpty()) {
                                ServicePanel(refreshed,busy || loading){pending=it}
                            } else if ("lifecycle-v1" in features.orEmpty()) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                                    for (action in LifecycleAction.entries) {
                                        TextButton({ pending = Control.Service(action) }, enabled = !busy && !loading) {
                                            Text(action.title)
                                        }
                                    }
                                }
                            } else Text(if (loading) "Checking controller…" else if (features == null) "Controller unavailable. Check root and module access."
                                else "Controller unavailable. Check the module version and root grant.")
                        }
                        }
                    }
                    Page.HOME -> Unit
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConnectionCard(state: Snapshot?, loading: Boolean, failure: ReadFailure?, refresh: () -> Unit, action: @Composable () -> Unit) {
    val title = when {
        loading -> if(state==null)"Checking connection" else "Refreshing · last known status"
        failure == ReadFailure.STOPPED -> "Service stopped"
        failure != null || state == null -> "Status unavailable"
        else -> state.heroLabel()
    }
    val palette = MaterialTheme.colorScheme
    val clipboard = LocalClipboardManager.current
    val address = state?.addresses?.firstOrNull { ':' !in it } ?: state?.addresses?.firstOrNull()

    val success = connectedColor()
    val glow = androidx.compose.animation.core.animateFloatAsState(
        if (title=="Connected") 1f else .35f, response, label="Connection light")
    val feedback = androidx.compose.ui.platform.LocalHapticFeedback.current
    Surface(shape = MaterialTheme.shapes.extraLarge, color = palette.surface) {
        Column(Modifier.background(androidx.compose.ui.graphics.Brush.linearGradient(listOf(
            palette.primary.copy(alpha=if(title=="Connected") .14f else .04f),
            palette.secondary.copy(alpha=.07f),palette.surface)))) {
            Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 20.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(9.dp).background(if (title == "Connected") success else palette.outline,
                        androidx.compose.foundation.shape.CircleShape))
                    Crossfade(title, label = "Connection state") { Text(it, style = MaterialTheme.typography.headlineLarge) }
                }
                state?.let {
                    Text(it.device.ifBlank { "This device" }, Modifier.padding(top = 4.dp),
                        color = palette.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
                }
                if (failure != null) Text(failure.guidance, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (failure != null && !loading || state?.state == "NeedsMachineAuth")
                    TextButton(refresh, enabled = !loading) { Text("Check again") }
            }
            Box(Modifier.graphicsLayer { alpha = glow.value }) { BridgeSpan() }
            FlowRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween) {
                if (address != null) TextButton({ clipboard.setText(AnnotatedString(address)); feedback.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove) }) {
                    Text(address, Modifier.widthIn(max = 204.dp), style=MaterialTheme.typography.labelLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.width(8.dp))
                    Icon(painterResource(R.drawable.ic_copy), "Copy Tailscale address", Modifier.size(16.dp))
                }
                action()
            }
        }
    }
}

@Composable private fun AccessRetry(loading: Boolean, failure: ReadFailure?, refresh: () -> Unit) {
    Column {
        Text(if (loading) "Checking availability…" else failure?.guidance ?: "This module does not report support for this feature.")
        if (!loading) TextButton(refresh) { Text("Check again") }
    }
}

@Composable
private fun Detail(title: String, subtitle: String, icon: Int = R.drawable.ic_globe, trailing: @Composable (() -> Unit)? = null) {
    Surface(shape = MaterialTheme.shapes.large) {
        ListItem(leadingContent = { Glyph(icon) }, headlineContent = { Text(title, fontWeight = FontWeight.Medium) },
            supportingContent = { Text(subtitle) }, trailingContent = trailing)
    }
}

@Composable
internal fun AddressRow(title: String, address: String) {
    val clipboard = LocalClipboardManager.current
    Surface(onClick = { clipboard.setText(AnnotatedString(address)) },
        shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
        ListItem(headlineContent = { Text(title) }, supportingContent = { Text(address) },
            trailingContent = { Icon(painterResource(R.drawable.ic_copy), "Copy $title") })
    }
}

@Composable
private fun Glyph(icon: Int) {
    Box(Modifier.size(44.dp).background(MaterialTheme.colorScheme.secondaryContainer,
        MaterialTheme.shapes.medium), contentAlignment = Alignment.Center) {
        Icon(painterResource(icon), null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DeviceDetails(peer: Peer, pinned: Boolean, recipient:Recipient?, saving: Boolean, refreshing:Boolean, ping:Boolean,
                          changeFavorite: () -> Unit, close: () -> Unit) {
    ModalBottomSheet(onDismissRequest = close) {
        LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    Symbol(peer.deviceMark())
                    Text(peer.name,Modifier.weight(1f),style=MaterialTheme.typography.headlineSmall)
                    IconButton(close) { Symbol(Mark.CLOSE,"Close") }
                }
            }
            if (recipient!=null && peer.online && recipient.enrollment.stableTailnetId.isNotEmpty() && peer.sendRestriction==null)
                item { ChooseFiles(recipient,!refreshing) }
            item { Detail(peer.os.ifBlank { "Device" }, when {
                !peer.online -> "Offline"
                peer.active -> "Online · Active"
                else -> "Online"
            }, R.drawable.ic_device) }
            if (refreshing) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (recipient!=null && peer.online && recipient.enrollment.stableTailnetId.isNotEmpty()) {
                if(ping) item {
                    var testing by remember { mutableStateOf(false) }
                    var result by remember { mutableStateOf("") }
                    val scope=rememberCoroutineScope()
                    SoftAction({
                        if(!testing) {
                            testing=true
                            result=""
                            scope.launch {
                                try { result=checkConnection(recipient) }
                                catch(e:CancellationException){throw e}
                                catch(_:Exception){result="No verified reply. Refresh the device list and check both connections."}
                                finally {testing=false}
                            }
                        }
                    },enabled=!testing && !refreshing) {
                        if(testing)CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp)
                        Text(if(testing)" Checking…" else "Check connection")
                    }
                    if(result.isNotEmpty())Text(result)
                }

            }
            if (recipient!=null) item {
                TextButton(onClick = changeFavorite, enabled = !saving && !refreshing) {
                    Crossfade(pinned, label = "Favorite") { saved -> Text(if (saved) "★ " else "☆ ") }
                    Text(if (saving) "Saving…" else if (pinned) "Remove from favorites" else "Add to favorites")
                }
            }
            if (peer.exitCapable) item { Detail("Exit node", "Advertised", R.drawable.ic_route) }
            item { Text("Network details",style=MaterialTheme.typography.labelLarge) }
            item { AddressRow("Device name",peer.name) }
            peer.addresses.filter { it.isNotBlank() }.forEach { ip -> item { AddressRow(if(':' in ip)"IPv6" else "IPv4",ip) } }
            peer.lastSeen?.let { item { Text("Last seen · "+java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it))) } }
            item { Text("Online status does not confirm reachability.",style=MaterialTheme.typography.bodySmall) }
            item { Detail("Last reported path", when (peer.path) {
                PathState.DIRECT -> "Direct"
                PathState.DERP -> "DERP relay"
                PathState.PEER_RELAY -> "Peer relay"
                PathState.IDLE -> "Idle"
                PathState.OFFLINE -> "Offline"
                PathState.UNKNOWN -> "Unknown"
            }, R.drawable.ic_route) }
            item { Detail("Taildrop", peer.sendRestriction ?: if (peer.taildrop == 1) "Available"
                else "Eligibility checked when sending", R.drawable.ic_send) }

        }
    }
}

@Composable
private fun Version(reader: StatusReader, snapshot: Snapshot) {
    var version by remember(snapshot) { mutableStateOf("Checking…") }
    LaunchedEffect(reader, snapshot) {
        version = try { snapshot.engineVersion ?: reader.version() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { "Unavailable" }
    }
    Detail("Tailscale version", version, R.drawable.ic_system)
}

@Composable
private fun ChooseFiles(target:Recipient?,enabled:Boolean=true, compact:Boolean=false, media:Boolean=false, tile:Boolean=false) {
    val context = LocalContext.current
    var error by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        if (uris.any { it.scheme != "content" }) {
            error = true
            return@rememberLauncherForActivityResult
        }
        val share = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            if(target!=null)putExtra("com.tailbridge.selection",DeviceChoice.offer(target))
            clipData = ClipData.newRawUri("Files", uris.first()).apply {
                uris.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            context.startActivity(share.setClass(context, ShareActivity::class.java))
        } catch (_: android.content.ActivityNotFoundException) {
            error = true
        } catch (_: SecurityException) {
            error = true
        }
    }

    val launch = {
        error = false
        try { picker.launch(if (media) arrayOf("image/*","video/*") else arrayOf("*/*")) }
        catch (_: Exception) { error = true }
    }
    when {
        compact -> IconButton(launch, enabled=enabled) { Symbol(Mark.SEND, "Send files") }
        tile -> ContentChoice(if (media) Mark.MEDIA else Mark.FILE, if (media) "Photos & videos" else "Files", if(media) "From storage" else "Any format",launch)
        else -> PrimaryAction(launch, Modifier.fillMaxWidth().heightIn(min=52.dp),enabled=enabled) { Text("Send files") }
    }
    if(error) Text("Unable to open the document picker or selected files.",color=MaterialTheme.colorScheme.error)
}

@Composable

private fun SendChoices() {
    val context = LocalContext.current
    var message by remember { mutableStateOf("") }
    var text by remember { mutableStateOf<String?>(null) }
    Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
        val wide=androidx.compose.ui.platform.LocalConfiguration.current.let { it.screenWidthDp >= 350 && it.fontScale < 1.45f }
        @Composable fun PairOf(left:@Composable ()->Unit,right:@Composable ()->Unit) {
            if(wide) Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                Box(Modifier.weight(1f).fillMaxHeight()){left()}
                Box(Modifier.weight(1f).fillMaxHeight()){right()}
            } else { left();right() }
        }
        PairOf({ChooseFiles(null,tile=true)},{ChooseFiles(null,media=true,tile=true)})
        PairOf({
            ContentChoice(Mark.FOLDER,"Folder","ZIP archive") {
                try { context.startActivity(Intent(context, ShareActivity::class.java).setAction(PICK_FOLDER)) }
                catch (_: Exception) { message = "Could not open the folder picker." }
            }
        },{
            ContentChoice(Mark.TEXT,"Text or link","UTF-8 file") { message="";text="" }
        })
        if (text == null && message.isNotEmpty()) Text(message, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
    }
    text?.let { value ->
        AlertDialog(onDismissRequest = { text = null }, title = { Text("Send text") },
            text = { OutlinedTextField(value, { text = it; message = "" }, minLines = 3, maxLines = 7,
                label = { Text("Message") }, supportingText = { Text(message.ifEmpty { "Sent as a UTF-8 .txt file" }) }) },
            confirmButton = { TextButton({
                try {
                    require(value.length <= 65536)
                    context.startActivity(Intent(context, ShareActivity::class.java).setAction(Intent.ACTION_SEND)
                        .setType("text/plain").putExtra(Intent.EXTRA_TEXT, value))
                    text = null
                } catch (_: Exception) { message = "Could not open sharing. Try a shorter message." }
            }, enabled = value.isNotBlank()) { Text("Choose devices") } },
            dismissButton = { TextButton({ text = null; message = "" }) { Text("Cancel") } })
    }
}

@Composable private fun RecentActivity(inbox: () -> Unit, open: () -> Unit) {
    val context = LocalContext.current
    val progress by Transfers.progress.collectAsStateWithLifecycle()
    val incoming by ReceiptEvents.revision.collectAsStateWithLifecycle()
    var received by remember { mutableStateOf<Arrival?>(null) }
    LaunchedEffect(incoming) {
        received = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ReceiptEvents.read(context).firstOrNull() }
    }
    val revision by Transfers.revision.collectAsStateWithLifecycle()
    val entries = remember(context, progress == null, revision) {
        TransferRecord.records(context.getSharedPreferences("transfers", android.content.Context.MODE_PRIVATE)
            .getString("history","").orEmpty())
    }
    if (received != null || progress != null || entries.isNotEmpty()) Column {
        SectionHeading("Recent activity","View all",open)
        progress?.let { Text(it.text) }
        received?.let {
            Option(Mark.INBOX, if (it.files == 1) "File received" else "Files received",
                java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
                    .format(java.util.Date(it.time)), action = inbox)
        }
        entries.take(if (received == null) 2 else 1).forEach { TransferLine(it) }
    }
}

@Composable private fun TransferLine(record: TransferRecord) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Symbol(Mark.SEND)
        Column(Modifier.weight(1f)) {
            Text(if(record.outcome=="Accepted") "Accepted for sending" else record.outcome, style = MaterialTheme.typography.titleMedium)
            if(record.hasNote) Text("UTF-8 text file · On Linux use tailscale file get ~/Downloads/",style=MaterialTheme.typography.bodySmall)
            Text((if(record.total==1 && record.accepted==1) "" else "${record.accepted} of ${record.total} accepted · ") +
                java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
                    .format(java.util.Date(record.time)), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable private fun ActivityHistory() {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val active by remember { Transfers.progress.map { it != null }.distinctUntilChanged() }.collectAsStateWithLifecycle(true)
            val waiting by Transfers.waiting.collectAsStateWithLifecycle()
            if (waiting.isNotEmpty()) Text("Queued · ${waiting.size}", style = MaterialTheme.typography.titleMedium)
            var cancelFailed by remember { mutableStateOf(false) }
            if (cancelFailed && waiting.isNotEmpty()) Text("Could not request cancellation. Check the transfer notification.")
            for (job in waiting) {
                TextButton({
                    runCatching { context.startService(Intent(context, TransferService::class.java).setAction("cancel-" + job.id)) }
                        .onFailure { cancelFailed = true }
                }) { Text("Cancel · ${job.files.first().info.name.take(28)} · ${job.files.size} × ${job.recipients.size}") }
            }
            val last = context.getSharedPreferences("transfers", android.content.Context.MODE_PRIVATE)
            var historyVersion by remember { mutableIntStateOf(0) }
            var clear by remember { mutableStateOf<String?>(null) }
            var historyError by remember { mutableStateOf(false) }
            val scope = rememberCoroutineScope()
            if (historyError) Text("History changed or a job is active. Review and try again.")
            clear?.let { expected ->
                AlertDialog(onDismissRequest = { clear = null },
                    title = { Text("Clear outgoing history?") },
                    text = { Text("Removes recent summaries for all accounts. Saved jobs and files stay in place.") },
                    confirmButton = { TextButton({
                        clear = null
                        scope.launch {
                            historyError = !kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                if (!TransferGate.beginControl()) false else try {
                                    last.getString("history", "") == expected &&
                                        last.edit().remove("history").remove("pairs").remove("last").commit()
                                } finally { TransferGate.endControl() }
                            }
                            historyVersion++
                        }
                    }) { Text("Clear") } },
                    dismissButton = { TextButton({ clear = null }) { Text("Cancel") } })
            }
            if (!active) key(historyVersion) {
                val entries = TransferRecord.records(last.getString("history", "").orEmpty())

                if (entries.isEmpty()) Text(last.getString("last", null) ?: "No outgoing transfers yet.")
                else {
                    Text("Sent from this phone", style = MaterialTheme.typography.titleMedium)
                    Text("Accepted means the sender finished. Check the other device for delivery.",
                        style = MaterialTheme.typography.bodySmall)
                    entries.take(10).forEach { TransferLine(it) }
                        val pairs = DeliveryQueue.details(last.getString("pairs", "").orEmpty())
                        if (pairs.isNotEmpty()) Topic("Latest file results") { pairs.forEach { Text(it) } }
                        HistoryReview { clear = last.getString("history", "") }

                }
            }
    }
}

@Composable
private fun Appearance(theme: Int, change: (Int) -> Unit) {
    Surface(shape = MaterialTheme.shapes.large) {
        Column(Modifier.selectableGroup()) {
            (listOf("Follow system", "Light", "Dark", "AMOLED black") +
                if (android.os.Build.VERSION.SDK_INT >= 31) listOf("Dynamic colors · Follow system") else emptyList()).forEachIndexed { index, label ->
                ListItem(modifier = Modifier.selectable(theme == index, role = Role.RadioButton) { change(index) },
                    leadingContent = { ThemeSample(index) },
                    headlineContent = { Text(label) },
                    trailingContent = { RadioButton(theme == index, null) })
            }
        }
    }
}

@Composable
internal fun NetworkPolicy(reader: StatusReader, snapshot: Snapshot, features: Set<String>,
                          busy: Boolean, combined: Administration? = null, section:NetPage? = null, request: (Control) -> Unit) {
    var flags by remember(snapshot,combined?.flags) { mutableStateOf<NetworkFlags?>(combined?.flags) }
    var failed by remember(snapshot) { mutableStateOf(false) }
    LaunchedEffect(reader, snapshot) {
        try {
            if (combined == null) flags = reader.networkFlags()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    val scope = rememberCoroutineScope()
    var dns by remember(snapshot) { mutableStateOf<String?>(null) }
    var checking by remember(snapshot) { mutableStateOf(false) }
    val policy = flags
    if (policy == null) {
        Text(if (failed) "Network preferences unavailable" else "Reading network preferences…")
        return
    }
    Surface(shape = MaterialTheme.shapes.large) {
        Column {
            if (section != NetPage.ACCESS && "dns-health-v1" in features && snapshot.state == "Running") {
                TextButton(enabled = !checking && !busy, onClick = {
                    checking = true
                    scope.launch {
                        try { dns = reader.dnsHealth() }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { dns = "Daemon MagicDNS unavailable" }
                        finally { checking = false }
                    }
                }) { Text(if (checking) "Checking…" else "Check daemon MagicDNS") }
                dns?.let { Text(it, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall) }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            for (option in listOf(Policy.ROUTES, Policy.SNAT, Policy.OFFER_EXIT, Policy.DNS, Policy.SHIELDS, Policy.SSH)) {
                val access = option == Policy.SSH || option == Policy.SHIELDS
                if (section != null && (section == NetPage.ACCESS) != access) continue
                if (option == Policy.DNS && "dns-policy-v1" in features) continue
                if (option == Policy.ROUTES || option == Policy.SHIELDS)
                    Text(if (option == Policy.ROUTES) "Route preferences" else "Access",
                        Modifier.padding(16.dp), style = MaterialTheme.typography.titleMedium)
                val routing = option == Policy.SNAT || option == Policy.OFFER_EXIT
                if (routing && "routing-v1" !in features) continue
                val supported = "network-v1" in features
                val enabled = option.read(policy)
                ListItem(headlineContent = { Text(option.title) },
                    leadingContent = { Explain(option.title,when(option) {
                        Policy.SHIELDS -> "Shields up blocks new connections from other Tailscale devices to this phone. Use it when you only need outgoing connections. It can prevent file reception."
                        Policy.SSH -> "Allows remote terminal sessions under your network’s SSH policy. Enable only for trusted administrators. Turning it off can interrupt sessions."
                        Policy.SNAT -> "For forwarded traffic, local devices see this phone as the source. Leave it on unless you have configured return routes to your Tailscale network."
                        else -> option.warning
                    },if(access) Mark.SHIELD else Mark.ROUTE) },
                    supportingContent = { Text(when(option) {
                        Policy.SHIELDS -> if(enabled==true) "New incoming connections blocked" else "Block incoming requests"
                        Policy.SSH -> "Remote terminal access"
                        Policy.ROUTES -> "Use networks shared by other devices"
                        Policy.SNAT -> "Use this phone’s address when forwarding"
                        Policy.OFFER_EXIT -> "Share this phone’s internet connection"
                        else -> "Accept network DNS settings"
                    }) }, trailingContent = {
                    if (supported && enabled != null) {
                        BridgeSwitch(checked = enabled, enabled = !busy,
                            onCheckedChange = { on ->
                                val action = when (option) {
                                    Policy.SHIELDS -> AdminAction.SHIELDS
                                    Policy.SSH -> AdminAction.SSH
                                    Policy.ROUTES -> AdminAction.ACCEPT
                                    Policy.SNAT -> AdminAction.SNAT
                                    Policy.OFFER_EXIT -> AdminAction.OFFER
                                    else -> null
                                }
                                if (combined != null && action != null)
                                    request(Control.Admin(combined.revision, action, if (on) "on" else "off", if (on) "Enable" else "Disable"))
                                else request(Control.Change(option, on))
                            })
                    } else Text(when (enabled) { true -> "On"; false -> "Off"; null -> "Unknown" })
                })
            }
        }
    }
}

@Composable
internal fun RoundedGroup(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
internal fun Topic(title: String, hint: String = "", initiallyOpen: Boolean = false,
                   content: @Composable ColumnScope.() -> Unit) {
    var open by rememberSaveable(title) { mutableStateOf(initiallyOpen) }
    Disclosure(title, hint, open, { open = !open }, content)
}

@Composable
internal fun Disclosure(title: String, hint: String, open: Boolean, toggle: () -> Unit,
                        content: @Composable ColumnScope.() -> Unit) {
    val angle by androidx.compose.animation.core.animateFloatAsState(if(open) 90f else 0f,
        animationSpec=androidx.compose.animation.core.spring(stiffness=550f), label="Details")
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().clickable(role=Role.Button, onClick=toggle)
            .heightIn(min=52.dp).padding(horizontal=4.dp,vertical=8.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            Text(title,Modifier.weight(1f),style=MaterialTheme.typography.titleMedium)
            Icon(painterResource(R.drawable.ic_chevron), if(open)"Collapse" else "Expand",
                Modifier.size(18.dp).rotate(angle),tint=MaterialTheme.colorScheme.onSurfaceVariant)
        }
        androidx.compose.animation.AnimatedVisibility(open) {
            Column(Modifier.fillMaxWidth().padding(horizontal=4.dp,vertical=8.dp),
                verticalArrangement=Arrangement.spacedBy(8.dp)) {
                if(hint.isNotBlank()) Text(hint,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                content()
            }
        }
    }
}
