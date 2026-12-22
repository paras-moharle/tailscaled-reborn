package com.paras.tailbridge

import android.os.Bundle
import androidx.core.content.edit
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.*
import androidx.lifecycle.compose.LifecycleStartEffect
import kotlinx.coroutines.CancellationException

class NextActivity : ComponentActivity() {
    internal var entryRevision by mutableIntStateOf(0)
        private set

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        if (notificationPage(intent.action) == null) return
        setIntent(intent)
        entryRevision++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val prefs = getSharedPreferences("next_appearance", MODE_PRIVATE)
        val install = packageManager.getPackageInfo(packageName,0)
        val retry=prefs.getBoolean("root_retry",false)
        val introduce = retry || (install.firstInstallTime==install.lastUpdateTime &&
            !prefs.getBoolean("root_explained",false))
        setContent {
            var offline by rememberSaveable { mutableStateOf(false) }
            var welcome by rememberSaveable { mutableStateOf(introduce) }
            var theme by remember { mutableStateOf(preferredAppearance()) }
            BridgeTheme(theme) {
                if(welcome) Surface(Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.background) {
                    Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement=Arrangement.spacedBy(16.dp)) {
                        Spacer(Modifier.height(24.dp))
                        Text("TailBridge",style=MaterialTheme.typography.titleMedium,color=MaterialTheme.colorScheme.primary)
                        Text(if(retry)"Reconnect to your module" else "Your devices, together.",style=MaterialTheme.typography.headlineLarge)
                        Text("Connect to your network and move files between your devices.",
                            color=MaterialTheme.colorScheme.onSurfaceVariant)
                        BridgeSpan()
                        Text("Allow root access",style=MaterialTheme.typography.titleLarge)
                        Text("TailBridge uses root to talk to the Reborn module on this phone. Approve the request in your root manager.")
                        Text("Already connected? Your existing account stays in place.",style=MaterialTheme.typography.bodyMedium,
                            color=MaterialTheme.colorScheme.onSurfaceVariant)
                        PrimaryAction({
                            prefs.edit { putBoolean("root_explained",true) }
                            welcome=false
                        },Modifier.fillMaxWidth().heightIn(min=52.dp)){Text(if(retry)"Try root again" else "Get started")}
                        TextButton({ offline=true; welcome=false }){Text("Explore without root")}
                        Topic("Need the module?") {
                            Text("Install the full Reborn module with your root manager and reboot first. You can use it without this app. Storage and notifications are optional.")
                        }
                    }
                } else Dashboard(ModuleStatus, offline, theme, applicationInfo.nativeLibraryDir) {
                    theme = AppearanceChoice(it)
                    prefs.edit { putInt("mode", it) }
                }
            }
        }
    }
}

@Composable
private fun Dashboard(reader: StatusReader, offline: Boolean, theme: AppearanceChoice, nativeDir: String, changeTheme: (Int) -> Unit) {
    val applicationContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    var revision by remember { mutableIntStateOf(0) }
    var active by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var failure by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<ReadFailure?>(if (offline) ReadFailure.SKIPPED else null) }
    var refreshed by remember { mutableLongStateOf(0L) }
    var snapshot by remember { mutableStateOf<Snapshot?>(null) }
    LifecycleStartEffect(Unit) {
        active = true
        onStopOrDispose { active = false }
    }
    var checkedLegacy by remember { mutableStateOf(false) }
    var reviewLegacy by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    LaunchedEffect(active, loading, reading, failure, revision) {
        if (active && !loading && !reading) {
            val interval = reconcileDelay(failure) ?: return@LaunchedEffect
            kotlinx.coroutines.delay(interval)
            if (active && !loading && !reading) revision++
        }
    }
    LaunchedEffect(active, revision) {
        if (!active) return@LaunchedEffect
        if (!failure.canQueryController) { loading = false; return@LaunchedEffect }
        reading = true
        if (snapshot == null) loading = true
        val started = android.os.SystemClock.elapsedRealtime()
        failure = null
        snapshot = try {
            reader.read()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: StatusFailure) {
            failure = e.reason
            null
        } catch (_: Exception) {
            failure = ReadFailure.RESPONSE
            null
        }
        reading = false
        val preferences=applicationContext.getSharedPreferences("next_appearance",android.content.Context.MODE_PRIVATE)
        val retry=failure.requiresRootRetry()
        if(preferences.getBoolean("root_retry",false)!=retry) preferences.edit { putBoolean("root_retry",retry) }
        if(snapshot!=null) refreshed=System.currentTimeMillis()
        val owner=snapshot?.enrollment?.takeIf { it.stableTailnetId.isNotBlank() }
        if (owner!=null || snapshot?.state=="NeedsLogin") {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                applicationContext.invalidateForeignDrive(if(snapshot?.state=="NeedsLogin")null else owner)
            }
        }
        if (BuildConfig.DEBUG || BuildConfig.BUILD_TYPE == "profile") {
            val elapsed = android.os.SystemClock.elapsedRealtime() - started
            android.util.Log.i("TailBridgeMetrics", "read_ok=${snapshot != null} elapsed_ms=$elapsed result=${failure?.name ?: "OK"}")
        }
        loading = false
        val eligible = canReviewLegacy(applicationContext.packageName, snapshot, preferences.getBoolean("legacyReviewed", false))
        if (!eligible) {
            if (reviewLegacy) checkedLegacy = false
            reviewLegacy = false
        } else if (!checkedLegacy) {
            reviewLegacy = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                historicalCompanion(applicationContext)
            }
            checkedLegacy = true
        }
        if (snapshot != null && devBuild) DevCheck.once(nativeDir)
    }
    if (active && reviewLegacy && !loading && !reading && failure == null) {
        LegacyRemovalOffer {
            applicationContext.getSharedPreferences("next_appearance", android.content.Context.MODE_PRIVATE)
                .edit { putBoolean("legacyReviewed", true) }
            reviewLegacy = false
        }
    }
    if (active && checkedLegacy && !reviewLegacy && !loading && failure == null &&
        snapshot?.state=="Running" && snapshot?.enrollment!=null) NotificationWelcome()
    BridgeShell(reader, snapshot, loading, failure, theme, changeTheme, refreshed) { if(!loading){ loading=true; failure = null; revision++ } }
}

internal fun reconcileDelay(failure: ReadFailure?): Long? = when (failure) {
    null -> 60_000L
    ReadFailure.STOPPED, ReadFailure.DAEMON -> 120_000L
    else -> null // never repeat a declined, skipped or timed-out root request
}

internal fun shouldIntroduceAlerts(api:Int, granted:Boolean, decided:Boolean) = api>=33 && !granted && !decided

@Composable
private fun NotificationWelcome() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { context.getSharedPreferences("alerts",android.content.Context.MODE_PRIVATE) }
    var decided by remember { mutableStateOf(prefs.contains("choice")) }
    if(android.os.Build.VERSION.SDK_INT < 33) return
    val permission=android.Manifest.permission.POST_NOTIFICATIONS
    val request=androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { allowed ->
        prefs.edit { putString("choice",if(allowed) "allowed" else "denied") }
    }
    if(decided) return
    val granted=context.checkSelfPermission(permission)==android.content.pm.PackageManager.PERMISSION_GRANTED
    fun finishChoice(choice:String) {
        prefs.edit { putString("choice",choice) }
        decided=true
    }
    if(!shouldIntroduceAlerts(android.os.Build.VERSION.SDK_INT, granted, decided)) {
        SideEffect { finishChoice("allowed") }
        return
    }
    val activity=context as? android.app.Activity
    if(activity?.shouldShowRequestPermissionRationale(permission)==true) {
        SideEffect { finishChoice("denied") }
        return
    }
    AlertDialog(onDismissRequest={finishChoice("later")},icon={Symbol(Mark.BELL)},
        title={Text("Stay in the loop")},
        text={Text("See incoming files, transfer progress and engine alerts. Files still arrive with notifications off. Change this anytime in Permissions & alerts.")},
        confirmButton={TextButton({finishChoice("asked"); request.launch(permission)}) {Text("Allow notifications")}},
        dismissButton={TextButton({finishChoice("later")}) {Text("Maybe later")}})
}
