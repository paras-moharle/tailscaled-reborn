package com.paras.tailbridge

import androidx.core.content.edit

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.*
import androidx.core.net.toUri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.*

internal enum class GuidePage(val title: String, val summary: String) {
    ACCESS("Permissions & access", "Root, ADB access, notifications, files and background activity"),
    DIAGNOSTICS("Diagnostics", "Check daemon ownership, recovery, receiver and network status"),
    CLI("Termux guide", "Search and copy commands for the independent module"),
    ABOUT("About TailBridge", "Versions, project links and open-source notices")
}

internal data class CommandHelp(val syntax: String, val description: String) {
    val category = when (syntax.substringAfter("reborn ").substringBefore(' ')) {
        "admin", "login", "login|logout" -> "Accounts & admin"
        "update", "companion" -> "Updates"
        "adb", "network", "nextdns-v1", "resolvers-v1", "dns-health-v1" -> "Network"
        "folder", "receive", "receipts", "receiver", "drive-read-v2", "drive-create-v1", "incoming-v1" -> "Files"
        else -> "System"
    }
    // Only offer complete read-only invocations. Never copy a shell pipeline or placeholder.
    val example = when (syntax.substringAfter("reborn ").substringBefore(' ')) {
        "update" -> "reborn update status"
        "admin" -> "reborn admin"
        "adb" -> "reborn adb status"
        "companion" -> "reborn companion status"
        "network" -> "reborn network"
        "folder" -> "reborn folder"
        "status|peers" -> "reborn status"
        "version", "receiver", "doctor", "logs", "capabilities", "receipts" -> syntax
        else -> null
    }
}

internal fun commands(text: String): List<CommandHelp> = buildList {
    for (line in text.lines()) {
        if (line.startsWith("reborn ")) {
            val parts = line.split(Regex("  +"), limit = 2)
            add(CommandHelp(parts.first(), parts.getOrElse(1) { "" }))
        } else if (line.startsWith(" ") && isNotEmpty()) {
            val previous = removeAt(lastIndex)
            add(previous.copy(description = previous.description + " " + line.trim()))
        }
    }
}

private const val project = "https://github.com/paras-moharle/tailscaled-reborn"

@Composable
internal fun GuideScreen(page: GuidePage, snapshot: Snapshot?, failure: ReadFailure?, loading: Boolean,
                         retry: () -> Unit, navigate: (GuidePage) -> Unit, close: () -> Unit) {
    var article by rememberSaveable(page) { mutableStateOf("") }
    fun back() { if (article.isEmpty()) close() else article="" }
    BackHandler(onBack = ::back)
    val context = LocalContext.current
    var problem by remember { mutableStateOf("") }
    fun open(intent: Intent) {
        problem = try { context.startActivity(intent); "" }
        catch (_: Exception) { "No available app could open this destination." }
    }
    fun copy(value: String) {
        try { context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("TailBridge", value)) }
        catch (_: Exception) { problem = "Unable to copy. Check clipboard access." }
    }
    var revision by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { revision++; onPauseOrDispose {} }
    val alertPrefs=context.getSharedPreferences("alerts",android.content.Context.MODE_PRIVATE)
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        alertPrefs.edit { putString("choice",if(it) "allowed" else "denied") }
        revision++
    }
    val scope = rememberCoroutineScope()
    var report by remember(snapshot, failure) { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    val checking = job != null
    var components by remember(snapshot, failure) { mutableStateOf("") }
    var expanded by rememberSaveable { mutableStateOf(false) }
    fun inspect() {
        if (checking) return
        problem = ""
        expanded = false
        report = ""
        components = ""
        job = scope.launch {
            try {
                val data = ModuleStatus.service()
                ensureActive()
                val events = if (page != GuidePage.DIAGNOSTICS) "" else try { ModuleStatus.logEvents() }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { "Unavailable. Check module version and log access." }
                components = componentVersions(data)
                report = "Checked " + java.text.DateFormat.getDateTimeInstance().format(java.util.Date()) +
                    "\n" + diagnosticSummary(data) + "\n" + diagnosticPreview(data) +
                    "\n\nDaemon log · last 80 events within 64 KiB, oldest first. Categories only.\n" + events
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { problem = "Check root access and module compatibility, then retry." }
            finally { job = null }
        }
    }
    DisposableEffect(snapshot, failure) { onDispose { job?.cancel() } }
    var details by remember { mutableStateOf<List<String>>(emptyList()) }
    var asset by remember { mutableStateOf("") }
    var search by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(page, revision) {
        if (page == GuidePage.DIAGNOSTICS) {
            details = withContext(Dispatchers.IO) { androidNetwork(context) }
        } else if (page == GuidePage.ACCESS) {
            details = withContext(Dispatchers.IO) {
                try {
                    val manager = context.getSystemService(NotificationManager::class.java)
                    val prefs = context.getSharedPreferences("tailbridge", Context.MODE_PRIVATE)
                    val uri = prefs.getString("receive_uri", null)
                    val grants = context.contentResolver.persistedUriPermissions
                    buildList {
                        add(if (manager.areNotificationsEnabled()) "App notifications allowed" else "App notifications blocked")
                        for ((id, name) in mapOf("taildrop" to "Received files", "taildrop-progress" to "Incoming",
                            "taildrop-outgoing" to "Outgoing", "engine-updates" to "Engine updates")) {
                            val state = when (manager.getNotificationChannel(id)?.importance) {
                                null -> "Channel not created yet"
                                NotificationManager.IMPORTANCE_NONE -> "Blocked"
                                else -> "Channel enabled"
                            }
                            add("$name · $state")
                        }
                        add(if(context.grant()==null)"Taildrive in Files · off" else "Taildrive in Files · enabled, requires the matching account")
                        val power=context.getSystemService(android.os.PowerManager::class.java)
                        add(if(power.isIgnoringBatteryOptimizations(context.packageName)) "Battery optimization exemption active" else "Background work may be restricted by Android")
                        add("Persistent write grants · " + grants.count { it.isWritePermission })
                        add("Persistent read grants · " + grants.count { it.isReadPermission })
                        add(when {
                            uri == null -> "No saved receive-folder grant"
                            grants.any { it.uri.toString() == uri && it.isReadPermission } -> {
                                val folder=uri.toUri()
                                val id=android.provider.DocumentsContract.getTreeDocumentId(folder)
                                val doc=android.provider.DocumentsContract.buildDocumentUriUsingTree(folder,id)
                                val present=runCatching {
                                    context.contentResolver.query(doc,arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID),null,null,null)
                                        ?.use { it.moveToFirst() && it.getString(0)==id }==true
                                }.getOrDefault(false)
                                if(present)"Receive folder accessible · "+if(id.startsWith("primary:"))"internal storage" else "storage volume"
                                else "Receive folder inaccessible. Reconnect storage or select it again in Sharing & storage."
                            }
                            else -> "Folder grant missing. Choose the folder again in Sharing & storage."
                        })
                        if (Build.VERSION.SDK_INT >= 28) add(if (context.getSystemService(ActivityManager::class.java)
                            .isBackgroundRestricted) "Android restricts background activity" else "No Android app background restriction reported")
                    }
                } catch (_: Exception) { listOf("Could not read Android access. Review app settings.") }
            }
        } else if (page != GuidePage.DIAGNOSTICS && asset.isEmpty()) {
            asset = withContext(Dispatchers.IO) {
                context.assets.open(if (page == GuidePage.CLI) "commands.txt" else "notices.txt").bufferedReader().use { it.readText() }
            }
        }
    }
    val guide = remember(asset, page) { if (page == GuidePage.CLI) commands(asset) else emptyList() }
    val matches = remember(guide, search) {
        guide.filter {
            (it.category + " " + it.syntax + " " + it.description).contains(search.trim(), true) }.groupBy { it.category }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 20.dp)) {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            IconButton(::back) { Symbol(Mark.BACK,"Back") }
            PageTitle(article.ifEmpty { page.title }, Modifier.weight(1f))
        }
        if (problem.isNotEmpty()) Text(problem, color = MaterialTheme.colorScheme.error)
        if (page == GuidePage.CLI) {
            OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), singleLine = true, shape = MaterialTheme.shapes.large, label = { Text("Find a command") })
        }
        val guideState = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
        guideState.SaveableStateProvider(article.ifEmpty { "main" }) {
        key(search) {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(vertical = 16.dp)) {
                when (page) {

                    GuidePage.ACCESS -> when (article) {
                        "" -> {
                            item { Group("On this phone") {
                                Option(Mark.SHIELD, "Root & module", when {
                                    loading -> "Checking access…"
                                    failure == ReadFailure.STOPPED -> "Service stopped"
                                    failure != null -> "Review access"
                                    snapshot?.integrated==true -> "Module connected"
                                    snapshot!=null -> "Older module"
                                    else -> "Not checked"
                                }) { article="Root & module" }
                                Option(Mark.BELL, "Notifications",details.firstOrNull().orEmpty()) { article="Notifications" }
                                Option(Mark.FOLDER, "Files & background activity",
                                    details.firstOrNull { it.contains("folder",true) }.orEmpty()) { article="Files & background activity" }
                            } }
                            item { Group("Security") {
                                Option(Mark.LAPTOP,"Computer access","Android debugging permissions") { article="Computer access" }
                                Option(Mark.DNS,"DNS credentials","Review saved access") { article="DNS credentials" }
                            } }
                            item { Option(Mark.INFO,"Access details") { article="Access details" } }
                        }
                        "Root & module" -> item { Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
                            FocusLine(Mark.SHIELD,"Root access","Root allows TailBridge to control the installed module. Approve only the app you trust. Revoke access in your root manager.")
                            Text(failure?.guidance ?: if (snapshot!=null) "Access confirmed" else "Access not checked")
                            PrimaryAction(retry,enabled=!loading) { Text("Check access") }
                            TextButton({ open(Intent(Intent.ACTION_VIEW, "$project/releases".toUri())) }) { Text("Reborn releases ↗") }
                        } }
                        "Notifications" -> item { Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
                            Text("Get alerts about transfers, received files and engine updates.")
                            details.filter { it.contains("notification",true) || it.contains("channel",true) }.forEach { Text(it) }
                            if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                                != android.content.pm.PackageManager.PERMISSION_GRANTED)
                                {
                                val canAsk=(context as? android.app.Activity)?.shouldShowRequestPermissionRationale(android.Manifest.permission.POST_NOTIFICATIONS)==true
                                if(canAsk || alertPrefs.getString("choice",null) !in listOf("asked","denied","allowed"))
                                    PrimaryAction({ request.launch(android.Manifest.permission.POST_NOTIFICATIONS) }) { Text(if(canAsk) "Ask again" else "Allow notifications") }
                                else Text("Notifications are off. Allow them in Android settings.")
                            }
                            TextButton({ open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)) }) { Text("Manage channels in Android") }
                        } }
                        "Files & background activity" -> item { Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
                            FocusLine(Mark.FOLDER,"Storage access","Choose a receiving folder in Sharing & storage. If a source permission expires, reselect only the original files. Removing access does not delete them.")
                            Text("If a transfer stops, check battery restrictions and review Activity before retrying. Removing a job keeps your files.")
                            TextButton({ open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, ("package:" + context.packageName).toUri())) }) { Text("Android app settings") }
                        } }
                        "Computer access" -> item { Text("Check a computer’s RSA fingerprint before allowing debugging. Turn off ADB in Network before revoking root. Android’s Revoke USB debugging authorizations forgets all trusted computers.") }
                        "DNS credentials" -> item { DnsAccessRemoval() }
                        else -> items(details) { Text(it) }
                    }
                    GuidePage.DIAGNOSTICS -> {
                    item {
                        Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        FocusLine(Mark.PULSE,"Connection & file health","Check root, service and file handling. A local check cannot confirm that another device received your transfer.")
                        Text("Review the report before sharing. Nothing is sent automatically.",style=MaterialTheme.typography.bodyMedium)
                        if (!failure.canQueryController) Text(failure?.guidance.orEmpty())
                        if (!failure.canQueryController) TextButton({ navigate(GuidePage.ACCESS) }) { Text("Review permissions and storage") }
                        PrimaryAction(::inspect, enabled = failure.canQueryController && !checking && !loading) {
                            Text(if (checking) "Checking…" else "Run diagnostics")
                        }
                        if (checking) TextButton({ job?.cancel() }) { Text("Cancel") }
                        if (report.isNotEmpty()) {
                            Text(report.substringBefore("\nModule ·"),style=MaterialTheme.typography.bodyMedium)
                            TextButton({ expanded = !expanded }) { Text(if (expanded) "Hide preview" else "Preview full report") }
                            if (expanded) Text("Module ·" + report.substringAfter("\nModule ·"),style=MaterialTheme.typography.bodySmall)
                            if (expanded) {
                            TextButton({ copy(report) }) { Text("Copy summary") }
                            TextButton({
                                open(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                                    .putExtra(Intent.EXTRA_TEXT, report), "Share diagnostics"))
                            }) { Text("Share this summary") }
                        }
                        }
                        }
                    }
                    item { Topic("Device details") { details.forEach { Text(it) } } }
                    }

                    GuidePage.CLI -> {
                        item { Topic("Using Termux") {
                            Text("In a root shell, run reborn help. Replace uppercase values and choose one option separated by |.")
                            Text("Copying never runs a command. Restarting, signing out or updating can interrupt transfers.")
                            Text("Use reborn doctor to troubleshoot. Keep account and file details private.")
                        } }
                        if (matches.isEmpty()) item { if(asset.isEmpty()) Text("Loading guide…") else QuietState(Mark.TERMINAL,"No matching commands","Try a command name or a shorter description.") }
                        for ((category, categoryCommands) in matches) {
                            item { Text(category,style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary) }
                            items(categoryCommands) { cmd ->
                                Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
                                    Surface(color=MaterialTheme.colorScheme.surfaceContainer,shape=MaterialTheme.shapes.medium) {
                                        Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                                            Text(cmd.syntax,Modifier.weight(1f).padding(12.dp),fontFamily=FontFamily.Monospace,
                                                style=MaterialTheme.typography.bodySmall)
                                            IconButton({ copy(cmd.syntax) }) {
                                                Icon(androidx.compose.ui.res.painterResource(R.drawable.ic_copy),"Copy syntax")
                                            }
                                        }
                                    }
                                    Text(cmd.description,style=MaterialTheme.typography.bodyMedium)
                                    cmd.example?.let { example ->
                                        CopyBlock("Copy example",example)
                                    }
                                }
                            }
                        }
                    }
                    GuidePage.ABOUT -> when(article) {
                        "" -> {
                            item {
                                Column(Modifier.fillMaxWidth().auroraWash().padding(horizontal=16.dp,vertical=24.dp),
                                    horizontalAlignment=androidx.compose.ui.Alignment.CenterHorizontally,
                                    verticalArrangement=Arrangement.spacedBy(8.dp)) {
                                    Surface(shape=MaterialTheme.shapes.extraLarge,color=androidx.compose.ui.graphics.Color(0xFF151D35)) {
                                        Image(androidx.compose.ui.res.painterResource(R.drawable.ic_launcher),null,Modifier.size(88.dp).padding(14.dp))
                                    }
                                    Text("TailBridge",style=MaterialTheme.typography.headlineLarge)
                                    Text(BuildConfig.VERSION_NAME.substringBefore('-').removePrefix("v") +
                                        if(devBuild) " · Development" else if(BuildConfig.VERSION_NAME.contains("qualification")) " · Test build" else "",
                                        style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary)
                                    Text("Connect your devices and share files.",style=MaterialTheme.typography.bodyMedium,textAlign=androidx.compose.ui.text.style.TextAlign.Center)
                                }
                            }
                            item { Group("Project") {
                                Option(Mark.REPO,"GitHub ↗") { open(Intent(Intent.ACTION_VIEW,project.toUri())) }
                                Option(Mark.UPDATE,"What’s new ↗") { open(Intent(Intent.ACTION_VIEW,"$project/releases".toUri())) }
                                Option(Mark.ISSUE,"Report an issue ↗") { open(Intent(Intent.ACTION_VIEW,"$project/issues".toUri())) }
                                Option(Mark.PULSE,"Diagnostics & export") { navigate(GuidePage.DIAGNOSTICS) }
                            } }
                            item { Group("About this app") {
                                Option(Mark.INFO,"Version details") { article="Version details" }
                                Option(Mark.SHIELD,"Privacy") { article="Privacy" }
                                Option(Mark.PEOPLE,"Credits") { article="Credits" }
                                Option(Mark.FILE,"Open-source licenses") { article="Open-source licenses" }
                            } }
                        }
                        "Version details" -> item {
                            Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
                                val versions = "TailBridge " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ") " +
                                    BuildConfig.BUILD_TYPE + "\n" + components.ifEmpty { "Module and running engine not checked" }
                                CopyBlock("Copy component details",versions)
                                if (failure.canQueryController) PrimaryAction(::inspect, enabled = !checking && !loading) {
                                    Text(if (checking) "Checking…" else "Check components")
                                } else Text(failure?.guidance.orEmpty())
                            }
                        }
                        "Privacy" -> item { Text("The module keeps enrollment on this phone. TailBridge stores preferences and transfer records locally. Review the sanitized preview before sharing diagnostics.") }
                        "Credits" -> item { Column {
                            Text("Tailscaled Reborn is an independent, unofficial project built with Tailscale.")
                            Option(Mark.LINK,"Tailscale on GitHub ↗") { open(Intent(Intent.ACTION_VIEW,"https://github.com/tailscale/tailscale".toUri())) }
                        } }
                        else -> items(asset.split("\n\n")) { Text(it,style=MaterialTheme.typography.bodySmall) }
                    }
                }
            }
        }
        }
    }
}

// Never pass through free text from the daemon or a root manager.
internal fun diagnosticSummary(data: org.json.JSONObject): String {
    val warning = when (data.optString("lastSweep")) {
        "storage" -> "Files could not be saved. Check free space and the receiving folder."
        "partial" -> "Some files are still pending. Check the inbox in Sharing & storage."
        "failed" -> "Receiving failed. Check the inbox in Sharing & storage."
        else -> if (data.opt("receiver") == false) "Automatic receiving is not running." else null
    }
    return listOfNotNull(serviceSummary(data), warning).joinToString("\n")
}

internal fun diagnosticPreview(data: org.json.JSONObject): String {
    fun flag(key: String) = when (data.opt(key) as? Boolean) {
        true -> "Yes"
        false -> "No"
        null -> "Unknown"
    }
    fun value(key: String, allowed: String) = data.optString(key).takeIf { it in allowed.split(' ') } ?: "Unknown"
    require(data.opt("owned") is Boolean && data.opt("api") is Boolean)
    return listOf(
        componentVersions(data),
        "IPv4 assigned · " + flag("ipv4"),
        "IPv6 assigned · " + flag("ipv6"),
        "Exit selected · " + flag("exitSelected"),
        "Update result · " + (data.optJSONObject("update")?.optString("result")?.takeIf {
            it in "current available activated rolled-back expired quarantined offline verification storage permission state-review-required recovery-required incompatible module-upgrade-required busy settling checking downloading activating paused cancelled".split(' ')
        } ?: "Unknown"),
        "Requested state · " + value("wanted", "running stopped"),
        "Owned daemon · " + flag("owned"),
        "LocalAPI responsive · " + flag("api"),
        "Daemon state · " + value("state", "Running Starting NeedsLogin NeedsMachineAuth Stopped NoState"),
        "Tunnel · " + value("mode", "kernel userspace"),
        "Self online · " + flag("online"),
        "Supervisor · " + flag("supervisor"),
        "Runtime journal · " + value("generation","seed pending committed"),
        "Routing evidence · " + value("policy","old-boot review recorded clear"),
        "Recovery · " + value("recovery", "healthy degraded recovering exhausted missing disabled stopped"),
        "Receiver · " + flag("receiver"),
        "Last automatic inbox check · " + when (data.optString("lastSweep")) {
            "published" -> "Files published"
            "empty" -> "No new files"
            "starting" -> "Starting"
            "partial" -> "Some files pending. Check storage and daemon access."
            "storage" -> "Publication failed. Review storage, folder access and pending files."
            "failed" -> "Collection unconfirmed. Check the daemon, storage and module version."
            else -> "Unknown"
        },
        "Consecutive inbox failures · " + when (val n = data.optInt("consecutiveFailuresCapped", -1)) {
            in 0..5 -> n.toString()
            6 -> "6+"
            else -> "Unknown"
        },
        "Companion migration · " + value("companion", "pending disabled accepted unconfirmed")
    ).joinToString("\n")
}

@Composable
private fun DnsAccessRemoval() {
    val context=LocalContext.current.applicationContext
    val scope=rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf("") }
    Column {
        TextButton({confirm=true},enabled=!busy){ Text(if(busy)"Removing…" else "Remove all saved DNS credentials") }
        if(result.isNotEmpty()) Text(result)
    }
    if(confirm) AlertDialog(onDismissRequest={confirm=false},title={Text("Remove DNS credentials?")},
        text={Text("Removes local API tokens for all profiles, including the historical token. DNS settings and enrollment stay in place. Revoke access separately in Tailscale.")},
        confirmButton={TextButton({
            confirm=false
            busy=true
            scope.launch {
                result=try {
                    withContext(Dispatchers.IO){eraseStoredDns(context)}
                    "Saved DNS credentials cleared."
                } catch(e:CancellationException){throw e}
                catch(_:Exception){"Removal incomplete. Unlock and retry."}
                finally{busy=false}
            }
        }){Text("Remove all")}},dismissButton={TextButton({confirm=false}){Text("Cancel")}})
}

internal fun componentVersions(data: org.json.JSONObject): String {
    fun version(key: String, pattern: String) =
        data.optString(key).takeIf { it.length <= 90 && it.matches(Regex(pattern)) } ?: "Unknown"
    return "Module · " + version("module", "v?[0-9]+([.][0-9]+){2}(-profile)?") +
        "\nRunning engine · " + version("engine", "[0-9]+([.][0-9]+){2}(-t[a-f0-9]{7,40})?(-reborn[.]r[0-9]+)?")
}

internal fun networkObservation(active: Boolean, captive: Boolean, validated: Boolean): String = when {
    !active -> "No active Android network"
    captive -> "Sign in to the network before using internet services"
    validated -> "Internet validated by Android"
    else -> "Android has not validated internet access"
}

private fun androidNetwork(context: Context): List<String> = try {
    val manager = context.getSystemService(android.net.ConnectivityManager::class.java)
    val network = manager.activeNetwork
    val caps = manager.getNetworkCapabilities(network)
    buildList {
        add(networkObservation(network != null,
            caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true,
            caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true))
        if (caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true)
            add("Android VPN observed. If lookups fail, review DNS ownership in Network.")
        if (android.os.Build.VERSION.SDK_INT >= 28 && manager.getLinkProperties(network)?.isPrivateDnsActive == true)
            add("Android Private DNS active")
        add("Internet validation alone cannot confirm peer reachability. Test a device in Devices.")
    }
} catch (_: Exception) { listOf("Android network observation unavailable") }
