package com.paras.tailbridge

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

internal fun serviceSummary(o:JSONObject):String = when {
    o.optString("wanted")=="stopped" && (o.opt("owned")==true || o.opt("api")==true) -> "Stop requested · a process still responds. Inspect before restarting."
    o.optString("wanted")=="stopped" -> "Stopped by request · start to resume"
    o.optString("generation")=="pending" -> "Engine transition pending · inspect Updates & recovery"
    o.opt("supervisor")==false -> "Supervisor unavailable · check module startup and permissions"
    o.optString("recovery")=="exhausted" -> "Automatic recovery paused · review diagnostics before a manual restart"
    o.opt("owned")!=true && o.opt("api")==true -> "Untracked LocalAPI · avoid starting another daemon"
    o.opt("owned")!=true -> "No verified daemon process · check service startup"
    o.opt("api")!=true -> "Process present · LocalAPI unavailable"
    o.optString("state")=="NeedsLogin" -> "Service responding · sign in on Home"
    o.optString("state")=="Starting" -> "Service responding · connecting"
    else -> "Service responding · check Home for connectivity"
}

@Composable
internal fun ServicePanel(refreshKey:Long,busy:Boolean,request:(Control)->Unit) {
    var details by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var report by remember { mutableStateOf<JSONObject?>(null) }
    var failed by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(refreshKey,retry,busy){
        if(busy)return@LaunchedEffect
        loading=true
        try { report=ModuleStatus.service();failed=false }
        catch(e:CancellationException){throw e}
        catch(_:Exception){failed=true;report=null}
        finally{loading=false}
    }
    val info=report
    Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
        FocusLine(Mark.POWER,"Background service","The module runs independently of TailBridge. Startup controls whether it starts after reboot. Stopping interrupts connections and can delay incoming files.")
        if(loading || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        FieldSummary("Service status",when {
            busy -> "Checking the requested change…"
            failed -> "Service check failed. Review root and module access."
            info==null -> "Reading service state…"
            else -> serviceSummary(info)
        })
        if(info!=null){
            if(info.optString("policy")=="review") Text("Previous routing or forwarding ownership is uncertain. Inspect routes in Network.",color=MaterialTheme.colorScheme.error)
            val stamp=info.optLong("lastHealth")
            if(details && stamp in 1..System.currentTimeMillis()/1000)
                Text("Last supervisor success · "+java.text.DateFormat.getDateTimeInstance().format(java.util.Date(stamp*1000)),style=MaterialTheme.typography.bodySmall)
            val enabled=!busy && !loading && info.optString("generation")!="pending"
            if(info.opt("owned")==true){
                for(action in listOf(LifecycleAction.RESTART,LifecycleAction.STOP)){
                    OutlineAction({request(Control.Service(action))},enabled=enabled,modifier=Modifier.fillMaxWidth()){Text(action.title+" service")}
                }
            } else if(info.opt("api")==false) PrimaryAction({request(Control.Service(LifecycleAction.START))},enabled=enabled){Text("Start service")}
            TextButton({details=!details}){Text(if(details)"Hide service details" else "Service details")}
            AnimatedVisibility(details,enter=expandVertically(animationSpec=spring(stiffness=600f))){
                Text(remember(info){diagnosticPreview(info)},style=MaterialTheme.typography.bodyMedium)
            }
        }
        if (failed || details) TextButton({retry++},enabled=!busy&&!loading){Text("Refresh service")}
    }
}
