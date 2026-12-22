package com.paras.tailbridge

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow

internal enum class Mark(val path: String) {
    BELL("M4 17L6 14V9A6 6 0 1 1 18 9V14L20 17ZM10 20Q12 23 14 20"),
    ISSUE("M12 3L22 20H2ZM12 9V13M12 16V16.3"),
    REPO("M6 7V16M18 7V10Q18 13 15 13H9Q6 13 6 16M4 5A2 2 0 1 0 8 5A2 2 0 1 0 4 5M16 5A2 2 0 1 0 20 5A2 2 0 1 0 16 5M4 18A2 2 0 1 0 8 18A2 2 0 1 0 4 18"),
    CLOSE("M6 6L18 18M18 6L6 18"),
    LINK("M14 3H21V10M21 3L10 14M10 5H4V20H19V14"),
    DNS("M3 4H21V10H3ZM3 14H21V20H3ZM7 7H8M7 17H8"),
    STAR("M12 2L15 9L22 10L17 15L18 22L12 18L6 22L7 15L2 10L9 9Z"),
    SEARCH("M3 10A7 7 0 1 1 17 10A7 7 0 1 1 3 10M15 15L21 21"),
    GRID("M3 3H10V10H3ZM14 3H21V10H14ZM3 14H10V21H3ZM14 14H21V21H14Z"),
    LIST("M3 5H5M9 5H21M3 12H5M9 12H21M3 19H5M9 19H21"),
    SORT("M3 5H16M3 11H13M3 17H9M18 10V21M14 17L18 21L22 17"),
    CHECK("M4 12L10 18L20 6"),
    HOME("M3 10L12 3L21 10V21H15V14H9V21H3Z"),
    PEOPLE("M3 21V19Q3 13 12 13Q21 13 21 19V21M8 7A4 4 0 1 1 16 7A4 4 0 1 1 8 7"),
    SEND("M3 4L22 12L3 20L6 12ZM6 12H21"),
    DRIVE("M3 14L6 5H18L21 14V20H3ZM3 14H21M16 17H17"),
    FILE("M5 3H14L19 8V21H5ZM14 3V8H19M9 12H15M9 16H13"),
    MEDIA("M3 4H21V20H3ZM3 16L9 10L15 16L18 13L21 16M15 8H16"),
    FOLDER("M2 5H9L11 8H22V20H2ZM2 11H22"),
    TEXT("M4 8V5H20V8M12 5V20M9 20H15"),
    INBOX("M4 12L2 15V20H22V15L20 12M2 15H8L10 17H14L16 15H22M12 3V12M8 8L12 12L16 8"),
    ROUTE("M3 19H17Q23 19 21 15Q20 12 17 12H7Q3 12 3 9Q3 5 7 5H20M16 2L20 5L16 8"),
    INFO("M2 12A10 10 0 1 1 22 12A10 10 0 1 1 2 12M12 11V17M12 7V7.5"),
    MOON("M20 15A9 9 0 1 1 9 3Q7 16 20 15Z"),
    SHIELD("M4 5L12 2L20 5V12Q20 18 12 22Q4 18 4 12ZM8 12L11 15L16 9"),
    PULSE("M2 12H7L10 4L14 20L17 12H22"),
    TERMINAL("M3 4H21V20H3ZM7 9L10 12L7 15M13 15H17"),
    POWER("M12 2V11M7 5A9 9 0 1 0 17 5"),
    WORKSTATION("M3 4H21V16H3ZM12 16V20M7 20H17M12 5V15M4 10H20"),
    SHELL("M3 4H21V17H3ZM7 8L10 11L7 14M13 14H17M2 20H22"),
    HANDSET("M7 2H17Q19 2 19 4V20Q19 22 17 22H7Q5 22 5 20V4Q5 2 7 2ZM11 5H13M10 19H14"),
    LAPTOP("M4 16V5H20V16ZM2 19H22"),
    PHONE("M6 2H18V22H6ZM11 18H13"),
    BACK("M20 12H4M11 5L4 12L11 19"),
    UPDATE("M20 11A8 8 0 1 0 19 17M20 4V11H14M12 8V15M9 12L12 15L15 12")
}

@Composable internal fun Symbol(mark: Mark, label: String? = null, tint: Color = MaterialTheme.colorScheme.primary) {
    val path = remember(mark) { PathParser().parsePathString(mark.path).toPath() }
    Canvas(Modifier.size(24.dp).semantics { if (label != null) contentDescription = label }) {
        scale(size.width / 24f, pivot = Offset.Zero) {
            drawPath(path, tint, style = Stroke(1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable internal fun Group(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, Modifier.padding(start = 6.dp,top=4.dp).semantics { heading() }, style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth(), content = content)
        }
    }
}

@Composable internal fun Option(mark: Mark, title: String, summary: String = "", enabled:Boolean = true, action: () -> Unit) {
    Row(Modifier.fillMaxWidth().graphicsLayer { alpha = if(enabled) 1f else .58f }.clickable(enabled=enabled,role = Role.Button, onClick = action)
        .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        FeatureIcon(mark)
        Column(Modifier.weight(1f)) {
            Text(title.removeSuffix(" ↗"), style = MaterialTheme.typography.bodyLarge)
            if (summary.isNotBlank()) Text(summary, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if(title.endsWith(" ↗")) Symbol(Mark.LINK,"Opens browser") else Icon(painterResource(R.drawable.ic_chevron), null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable internal fun Quick(mark: Mark, title: String, modifier: Modifier, click: () -> Unit) {
    val feedback = androidx.compose.ui.platform.LocalHapticFeedback.current
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by androidx.compose.animation.core.animateFloatAsState(if(pressed) .94f else 1f,
        animationSpec = response, label="Quick action")
    Column(modifier.graphicsLayer { scaleX=scale;scaleY=scale }.clickable(interactionSource=interaction,
        indication=LocalIndication.current,role = Role.Button) {
        feedback.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
        click()
    }.padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        val tone=featureTone(mark)
        Box(Modifier.size(48.dp).background(tone.copy(alpha=.14f), MaterialTheme.shapes.medium),
            contentAlignment = Alignment.Center) { Symbol(mark, tint = tone) }
        Text(title, style = MaterialTheme.typography.labelMedium, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

// One continuous span with two banks of cables. Keep the text on a solid surface.
@Composable internal fun BridgeSpan() {
    val c = MaterialTheme.colorScheme
    Canvas(Modifier.fillMaxWidth().height(68.dp)) {
        val w = size.width
        val h = size.height
        val light = Brush.linearGradient(listOf(c.primary, c.secondary))
        for ((x,tone) in listOf(.66f to c.secondary,.32f to c.primary)) {
            drawCircle(Brush.radialGradient(listOf(tone.copy(alpha=.22f),tone.copy(alpha=0f)),
                Offset(w*x,h*.5f),h*.5f),h*.5f,Offset(w*x,h*.5f))
        }
        val deck = h*.85f
        val line = Path().apply {
            moveTo(0f,deck)
            quadraticTo(w*.18f,deck,w*.32f,h*.22f)
            quadraticTo(w*.51f,h*1.12f,w*.70f,h*.12f)
            quadraticTo(w*.84f,deck,w,deck)
        }
        for (i in 1..39) {
            val x = i/40f
            val t = (x-.32f)/.38f
            val y = when {
                x < .32f -> .85f-.63f*x*x/(.32f*.32f)
                x > .70f -> .85f-.73f*(1-x)*(1-x)/.09f
                else -> .22f*(1-t)*(1-t)+2.24f*t*(1-t)+.12f*t*t
            }
            drawLine(light, Offset(w*x,h*y), Offset(w*x,deck), 1.dp.toPx(), alpha=.32f)
        }
        drawPath(line, light, style = Stroke(1.8.dp.toPx()))
        drawLine(light, Offset(0f,deck), Offset(w,deck), 1.dp.toPx())
        for ((x,y) in listOf(.32f to .22f,.7f to .12f)) {
            val top = Offset(w*x,h*y)
            drawLine(light, top, Offset(w*x,h), 2.dp.toPx())
            drawCircle(c.primary, 4.dp.toPx(), top)
            drawCircle(c.surface, 2.dp.toPx(), top)
        }
    }
}

internal enum class ShareTab(val title: String) { SEND("Send"), RECEIVED("Received"), ACTIVITY("Activity") }
internal enum class SettingsPart(val title: String) {
    ACCOUNT("Account"), THEME("Appearance"), SHARE("Sharing & storage"),
    SERVICE("Background service"), UPDATES("Updates"), CONNECTION("Connection details")
}

@Composable internal fun SettingsIndex(
    state: Snapshot?, theme: Int, updateHint: String, section: (SettingsPart) -> Unit, guide: (GuidePage) -> Unit, network: () -> Unit
) {
    var tutorial by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    if(tutorial) DriveSetup {tutorial=false}
    var query by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var searching by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val label=state?.enrollment?.tailnet.orEmpty().ifBlank { "Account & sign-in" }
    Column(verticalArrangement=Arrangement.spacedBy(16.dp)) {
        Row(verticalAlignment=Alignment.CenterVertically) {
            Surface({section(SettingsPart.ACCOUNT)},Modifier.weight(1f),color=Color.Transparent) {
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.size(48.dp).background(Brush.linearGradient(listOf(MaterialTheme.colorScheme.primaryContainer,MaterialTheme.colorScheme.secondaryContainer)),CircleShape),contentAlignment=Alignment.Center) {
                        if(state?.enrollment!=null) Text(label.take(1).uppercase(),style=MaterialTheme.typography.titleLarge)
                        else Symbol(Mark.PEOPLE)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(label,style=MaterialTheme.typography.titleMedium,maxLines=2,overflow=TextOverflow.Ellipsis)
                        Text("Manage accounts",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.primary)
                    }
                }
            }
            IconButton({searching=!searching;query=""}) {Symbol(if(searching) Mark.CLOSE else Mark.SEARCH,"Search settings")}
        }
        androidx.compose.animation.AnimatedVisibility(searching) {
            OutlinedTextField(query,{query=it},Modifier.fillMaxWidth(),singleLine=true,label={Text("Search settings")})
        }
        val terms=query.trim()
        val groups=listOf(
            "Preferences" to listOf("Appearance","Sharing & storage","Permissions & alerts"),
            "Connection" to listOf("Network preferences","Connection details"),
            "System" to listOf("Updates","Background service"),
            "Support" to listOf(driveGuideTitle,"Diagnostics","Command line","About TailBridge")
        )
        var found=false
        groups.forEach { (heading, names) ->
            val matches=names.filter { it.contains(terms,true) || heading.contains(terms,true) }
            if(matches.isNotEmpty()) {
                found=true
                Group(heading) {
                    for(name in matches) when(name) {
                        "Appearance" -> Option(Mark.MOON,name,listOf("System","Light","Dark","AMOLED","Dynamic").getOrNull(theme).orEmpty()){section(SettingsPart.THEME)}
                        "Sharing & storage" -> Option(Mark.FOLDER,name,"Receiving folder and sharing suggestions"){section(SettingsPart.SHARE)}
                        "Permissions & alerts" -> Option(Mark.BELL,name){guide(GuidePage.ACCESS)}
                        "Network preferences" -> Option(Mark.ROUTE,name,action=network)
                        "Connection details" -> Option(Mark.PULSE,name,state?.connectionLabel().orEmpty()){section(SettingsPart.CONNECTION)}
                        "Updates" -> Option(Mark.UPDATE,name,updateHint){section(SettingsPart.UPDATES)}
                        "Background service" -> Option(Mark.POWER,name,"Startup and recovery"){section(SettingsPart.SERVICE)}
                        driveGuideTitle -> Option(Mark.DRIVE,name,"Illustrated guide"){tutorial=true}
                        "Diagnostics" -> Option(Mark.SHIELD,name){guide(GuidePage.DIAGNOSTICS)}
                        "Command line" -> Option(Mark.TERMINAL,name){guide(GuidePage.CLI)}
                        "About TailBridge" -> Option(Mark.INFO,name){guide(GuidePage.ABOUT)}
                    }
                }
            }
        }
        if(!found) QuietState(Mark.SEARCH,"No matching settings","Try a shorter word, like DNS or files.")
    }
}

@Composable internal fun PeerShortcut(peer: Peer, open: () -> Unit, distinguish:Boolean, send: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clickable(role = Role.Button, onClick = open).padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(44.dp).background(MaterialTheme.colorScheme.surfaceContainer,MaterialTheme.shapes.medium),
                contentAlignment=Alignment.Center) {
                Symbol(peer.deviceMark())
                if (peer.online) Box(Modifier.align(Alignment.BottomEnd).size(12.dp)
                    .background(MaterialTheme.colorScheme.background,CircleShape).padding(2.dp)
                    .background(connectedColor(),CircleShape))
            }
            Column {
                Text(peer.name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                if (distinguish) Text(peer.address.ifBlank { peer.id },style=MaterialTheme.typography.bodySmall)
                Text(if (peer.online) "Online" else peer.lastSeen?.let {
                    "Last seen " + java.text.DateFormat.getDateInstance(java.text.DateFormat.SHORT).format(java.util.Date(it))
                } ?: "Offline", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        send()
    }
}

@Composable internal fun SectionHeading(title: String, more: String, action: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        TextButton(action) { Text(more) }
    }
}


internal fun eligibleRecipients(state: Snapshot?, peers: List<Peer>): List<Peer> {
    if (state?.state != "Running" || state.expired || state.enrollment == null) return emptyList()
    return peers.filter { it.id != state.enrollment.selfId && it.sendRestriction == null }
}

internal fun Snapshot.heroLabel() = when {
    expired -> "Sign in again"
    state == "NoState" -> "Checking connection"
    state == "Running" && selfOnline == false -> "Limited connection"
    state == "Running" && (healthWarnings ?: 0) > 0 -> "Needs attention"
    state == "Running" && connectionLabel() != "Connected" -> "Connection unverified"
    else -> connectionLabel()
}

internal fun Peer.deviceMark() = when(os.lowercase()) {
    "android" -> Mark.HANDSET
    "ios" -> Mark.PHONE
    "linux","freebsd" -> Mark.SHELL
    "windows" -> Mark.WORKSTATION
    "macos","darwin" -> Mark.LAPTOP
    else -> Mark.DRIVE
}

internal enum class NetPage(val title:String) {
    EXIT("Exit node"), DNS("DNS"), ACCESS("Incoming connections"), ROUTES("Routing"),
    DEVICE("Device name & subnets"), DETAILS("Network details"), ADDRESSES("Device addresses"), ADB("ADB over Tailscale")
}

@Composable internal fun connectedColor() = if (MaterialTheme.colorScheme.background.luminance() < .5f)
    Color(0xFF49D6A3) else Color(0xFF006745)

internal fun duplicateDeviceNames(peers: List<Peer>): Set<String> =
    peers.groupingBy { it.name.trim().lowercase() }.eachCount().filterValues { it > 1 }.keys

@Composable internal fun FieldSummary(label:String,value:String) {
    Column(Modifier.fillMaxWidth().padding(vertical=4.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
        Text(label,style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value,style=MaterialTheme.typography.bodyLarge)
    }
}

@Composable internal fun featureTone(mark:Mark):Color {
    val dark=MaterialTheme.colorScheme.background.luminance()<.5f
    return when(mark) {
        Mark.DNS,Mark.SEND,Mark.MEDIA -> if(dark) Color(0xFF65D7E8) else Color(0xFF006776)
        Mark.FOLDER,Mark.BELL -> if(dark) Color(0xFFF5BD62) else Color(0xFF8C5100)
        Mark.UPDATE,Mark.PULSE -> connectedColor()
        Mark.MOON,Mark.SHIELD,Mark.ROUTE -> MaterialTheme.colorScheme.secondary
        else -> MaterialTheme.colorScheme.primary
    }
}

@Composable internal fun FeatureIcon(mark:Mark) {
    val color=featureTone(mark)
    Box(Modifier.size(38.dp).background(color.copy(alpha=.12f),MaterialTheme.shapes.small),contentAlignment=Alignment.Center) { Symbol(mark,tint=color) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun Explain(title:String, body:String, mark:Mark=Mark.INFO) {
    var open by remember { mutableStateOf(false) }
    IconButton({open=true}) {Symbol(Mark.INFO,"About $title",MaterialTheme.colorScheme.onSurfaceVariant)}
    if(open) ModalBottomSheet(onDismissRequest={open=false}) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal=24.dp,vertical=16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            FeatureIcon(mark)
            Text(title,style=MaterialTheme.typography.titleLarge)
            Text(body)
            SoftAction({open=false}){Text("Got it")}
        }
    }
}

@Composable internal fun FocusLine(mark:Mark,title:String,explanation:String) {
    val tone=featureTone(mark)
    Row(Modifier.fillMaxWidth().background(Brush.horizontalGradient(listOf(tone.copy(alpha=.13f),tone.copy(alpha=.025f))),MaterialTheme.shapes.large).padding(start=12.dp,top=8.dp,bottom=8.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
        FeatureIcon(mark)
        Text(title,Modifier.weight(1f),style=MaterialTheme.typography.titleMedium)
        Explain(title,explanation,mark)
    }
}

@Composable internal fun ContentChoice(mark:Mark,title:String,hint:String,action:()->Unit) {
    val interaction=remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by androidx.compose.animation.core.animateFloatAsState(if(pressed) .96f else 1f,
        response,label="Pick content")
    val haptics=androidx.compose.ui.platform.LocalHapticFeedback.current
    Surface({haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove); action()},
        Modifier.fillMaxWidth().graphicsLayer {scaleX=scale;scaleY=scale},interactionSource=interaction,
        shape=MaterialTheme.shapes.large,color=MaterialTheme.colorScheme.surfaceContainer) {
        val tone = featureTone(mark)
        Column(Modifier.background(Brush.linearGradient(listOf(tone.copy(alpha=.09f), Color.Transparent)))
            .padding(16.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            FeatureIcon(mark)
            Spacer(Modifier.height(4.dp))
            Text(title,style=MaterialTheme.typography.titleMedium)
            Text(hint,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable internal fun ThemeSample(index:Int) {
    val bg=when(index) {1->Color(0xFFF4F6FB);2->Color(0xFF141720);3->Color.Black;else->MaterialTheme.colorScheme.background}
    val ink=if(bg.luminance()>.5f) Color(0xFF304FA5) else Color(0xFF829FFF)
    Box(Modifier.size(54.dp,40.dp).background(bg,MaterialTheme.shapes.small).border(1.dp,MaterialTheme.colorScheme.outlineVariant,MaterialTheme.shapes.small)) {
        if(index==4 || index==2) Icon(painterResource(if(index==4) R.drawable.ic_palette else R.drawable.ic_moon),null,Modifier.align(Alignment.CenterEnd).padding(end=4.dp).size(14.dp),tint=ink)
        Column(Modifier.padding(7.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Box(Modifier.size(23.dp,5.dp).background(if(index==4) MaterialTheme.colorScheme.tertiary else ink,CircleShape))
            repeat(2) {Box(Modifier.size(if(it==0 && index!=2 && index!=4) 38.dp else 24.dp,4.dp).background(ink.copy(alpha=.48f),CircleShape))}
        }
    }
}

@Composable internal fun QuietState(mark: Mark, title: String, help: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal=8.dp,vertical=16.dp).semantics(mergeDescendants=true){},
        horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        FeatureIcon(mark)
        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Text(title,style=MaterialTheme.typography.titleMedium)
            Text(help,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable internal fun PageTitle(title:String,modifier:Modifier=Modifier) {
    val type=MaterialTheme.typography
    val config=androidx.compose.ui.platform.LocalConfiguration.current
    val constrained=config.screenWidthDp < 360 || config.fontScale > 1.3f || title.length>20
    Text(title,modifier.semantics { heading() },style=if(constrained)type.titleLarge else type.headlineSmall)
}

@Composable internal fun Observation(label:String, value:String) {
    val stacked=androidx.compose.ui.platform.LocalDensity.current.fontScale>1.35f || value.length>16
    val line=Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=12.dp)
    if(stacked) Column(line) { FieldSummary(label,value) }
    else Row(line,verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        Text(label,Modifier.weight(1f),style=MaterialTheme.typography.bodyLarge)
        Text(value,style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable internal fun Modifier.auroraWash():Modifier {
    val c=MaterialTheme.colorScheme
    val wash=remember(c) { Brush.linearGradient(listOf(c.primary.copy(alpha=.12f), c.secondary.copy(alpha=.06f),c.surfaceContainer)) }
    return background(wash,MaterialTheme.shapes.extraLarge)
}
