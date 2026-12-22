package com.paras.tailbridge

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

private const val official = "https://tailscale.com/docs/features/taildrive"
private const val console = "https://login.tailscale.com/admin/acls"
private const val cli = "https://tailscale.com/docs/reference/tailscale-cli"
internal const val driveGuideTitle = "How to set up Taildrive"

private val chapters = listOf(
    "What is Taildrive?", "Find your devices", "Open Access controls", "Open the JSON editor",
    "Enable Taildrive", "Grant folder access", "Save your changes", "Share a folder",
    "Confirm your shared folder", "Open TailBridge Drive"
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun DriveSetup(close: () -> Unit) {
    val pager = rememberPagerState { chapters.size }
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    var menu by remember { mutableStateOf(false) }
    var platform by rememberSaveable { mutableStateOf("Linux") }
    fun jump(index: Int) {
        scope.launch { pager.animateScrollToPage(index.coerceIn(chapters.indices)) }
    }
    ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.surface, shape = MaterialTheme.shapes.extraLarge) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxHeight < 460.dp || androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.4f
            Column(Modifier.fillMaxWidth().height(if (compact) maxHeight else maxHeight * .84f)) {
                Row(Modifier.fillMaxWidth().padding(horizontal=12.dp),verticalAlignment=Alignment.CenterVertically) {
                    Box {
                        TextButton({menu=true}) {
                            Symbol(Mark.LIST, "Choose chapter")
                            Text("  ${pager.currentPage + 1} / ${chapters.size}")
                        }
                        DropdownMenu(menu,{menu=false}) {
                            chapters.forEachIndexed { i, title ->
                                DropdownMenuItem({ Text("${i+1}  $title") },{menu=false; jump(i)})
                            }
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    val handler=androidx.compose.ui.platform.LocalUriHandler.current
                    var failed by remember { mutableStateOf(false) }
                    IconButton({failed=runCatching {handler.openUri(official)}.isFailure}) {
                        Symbol(Mark.LINK,"Official Taildrive documentation")
                    }
                    if(failed) AlertDialog({failed=false},confirmButton={TextButton({failed=false}) {Text("Close")}},
                        text={CopyBlock("Copy official link",official)})
                    IconButton(close) {Symbol(Mark.CLOSE,"Close guide",colors.onSurface)}
                }
                HorizontalPager(pager,Modifier.weight(1f).fillMaxWidth(),verticalAlignment=Alignment.Top) { index ->
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=20.dp,vertical=8.dp),
                        verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        Lesson(index,platform) {platform=it}
                        GuideLink("Official Taildrive documentation",official)
                    }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=4.dp),
                    horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically) {
                    IconButton({jump(pager.currentPage-1)},enabled=pager.currentPage>0) {
                        Symbol(Mark.BACK,"Previous chapter",LocalContentColor.current)
                    }
                    Row(Modifier.weight(1f),horizontalArrangement=Arrangement.spacedBy(4.dp,Alignment.CenterHorizontally)) {
                        chapters.indices.forEach { i ->
                            val current = pager.currentPage==i
                            val width by animateDpAsState(if(current) 18.dp else 5.dp,label="Chapter")
                            Box(Modifier.size(width,5.dp).background(if(current) colors.primary else colors.outlineVariant,CircleShape))
                        }
                    }
                    val last = pager.currentPage==chapters.lastIndex
                    PrimaryAction({if(last) close() else jump(pager.currentPage+1)}) {Text(if(last) "Done" else "Next")}
                }
            }
        }
    }
}

@Composable private fun Lesson(page:Int, platform:String, choose:(String)->Unit) {
    val sample by remember { lazy { driveDraft("100.90.0.10","100.90.0.20","alex@example.com","alex@example.com","test") } }
    when(page) {
        0 -> DevicePairArt()
        1 -> SetupImage(R.drawable.drive_step_1,"Machines • Addresses column")
        2 -> SetupImage(R.drawable.drive_access,"Admin sidebar • Access controls")
        3 -> SetupImage(R.drawable.drive_step_2,"Access controls • JSON editor")
        4 -> SetupImage(R.drawable.drive_step_3,"Device features • nodeAttrs")
        5 -> SetupImage(R.drawable.drive_step_4,"Folder permission • grants")
        else -> FeatureIcon(when(page){6,8->Mark.CHECK;7->Mark.FOLDER;else->Mark.DRIVE})
    }
    Text(chapters[page],style=MaterialTheme.typography.headlineSmall)
    when(page) {
        0 -> {
            Text("Browse a computer folder from your phone. Files stay on the computer until you download them.")
            Text("Connect both devices to the same Tailscale network. Keep the computer awake. You can read this guide offline and skip to any chapter using the list above.")
            GuideLink("Get Tailscale for your computer","https://tailscale.com/download")
        }
        1 -> {
            Text("In Machines, find the phone and computer by name. Note the dotted address starting with 100 for each. Check the owner login under each device name.")
            GuideLink("Open Machines","https://login.tailscale.com/admin/machines")
        }
        2 -> {
            Text("In the Tailscale Admin Console, expand Access controls in the sidebar. If you cannot edit network rules, ask your administrator to follow chapters 4–7.")
            GuideLink("Open Admin Console",console)
        }
        3 -> {
            Text("Choose JSON editor, then Edit file. Keep a private backup of your current policy. Find nodeAttrs and grants. Each is a list between [ and ].")
            Text("Insert a new item before the closing ]. Add a comma after the previous item if there is one. Keep existing rules, including SSH. Never paste over the whole file.")
            GuideLink("Open access controls",console)
        }
        4,5 -> {
            val features=page==4
            val key=if(features)"nodeAttrs" else "grants"
            val code=if(features)sample.attributes else sample.grant
            Text(if(features) "drive:access lets a device browse. drive:share lets it offer folders. This example enables both features for every device under one login."
                else "Give one phone read-only access to one folder on one computer. Other existing rules may already allow more access.")
            Text("What to change",style=MaterialTheme.typography.titleMedium)
            if(features) {
                FieldSummary("alex@example.com","Your Tailscale login if both devices have the same owner. For different owners, use separate entries with access for the phone owner and share for the computer owner.")
            } else {
                FieldSummary("src  •  100.90.0.10","Your phone’s Tailscale IPv4")
                FieldSummary("dst  •  100.90.0.20","Your computer’s Tailscale IPv4")
                FieldSummary("shares  •  test","The share name on the computer, not its path")
                FieldSummary("access  •  ro","Keep ro for reading. rw also allows changes, potentially including deletion by other clients.")
            }
            Text("Paste this item inside $key before ]. Separate items with a comma. Replace the examples before saving.")
            if(features) Text("If your login is already listed, add only the missing features inside its attr list.")
            CopyBlock("Copy item",code,true)
            Topic("No $key list yet?") {
                Text("Add this section once inside the outer braces. Separate it from adjacent sections with a comma.")
                CopyBlock("Copy new section","\"$key\": [\n$code\n]",true)
            }
        }
        6 -> {
            Text("Use Preview changes and Preview rules. Confirm only the intended entries changed and the phone can read the named share. Then choose Save.")
            Text("If the editor flags a line, check the preceding comma, matching brackets and straight double quotes. Merge duplicate lists under one key. If unsure, discard your edits and start from the saved policy.")
            GuideLink("Review in Admin Console",console)
        }
        7 -> {
            PlatformPicker(platform,choose)
            Text("What to change",style=MaterialTheme.typography.titleMedium)
            Text("Use test as the share name or match the name in grants. TaildriveTest is a new local folder under your home directory. Keep the path quoted. Choose a folder with no sensitive files.")
            HostSteps(platform,"test")
            GuideLink("Official CLI reference",cli)
        }
        8 -> {
            PlatformPicker(platform,choose)
            if(platform=="macOS") Text("Open Tailscale → Settings → File Sharing. Check that the shared folder and its name match the grant.")
            else {
                Text("Run this on the computer. Look for test beside the folder you selected. If missing, check the sharing command and your local permissions.")
                CopyBlock("Copy list command","tailscale drive list")
            }
            Text("Place a harmless document inside the folder. A share listing alone cannot verify phone access.")
        }
        9 -> {
            Text("Close this guide. In Drive, enable access for your current account if prompted. Open the network, computer and share, then tap your test file.")
            Topic("Can’t find the folder?") {
                Text("Refresh Drive. Check the computer is awake, both devices are connected, and the share name matches the grant. Check root access and the native tunnel on this phone. Android Files stays read-only.")
            }
            GuideLink("Check Machines","https://login.tailscale.com/admin/machines")
        }
    }
}

@Composable private fun PlatformPicker(selected:String,choose:(String)->Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)){
        listOf("Linux","Windows","macOS").forEach { name ->
            FilterChip(selected==name,{choose(name)},{Text(name)})
        }
    }
}

@Composable private fun HostSteps(platform:String,name:String) {

    Text("Use a new share name. Reusing one may change an existing share.")
    when(platform) {
        "Linux" -> {

            Text("Open a terminal as your normal user. Check existing shares and the user shown under As.")
            CopyBlock("List shares","tailscale drive list")
            Text("Leave the path blank for a dedicated test folder, or enter an existing absolute path.")

            CopyBlock("Copy Linux command", """mkdir -m 700 -- "${'$'}HOME/TaildriveTest" &&
tailscale drive share '$name' "${'$'}HOME/TaildriveTest" """.trimEnd())
            Text("Look for Sharing … as … and list again. If denied, ask an administrator about operator access. Using sudo can expose files as root.")
        }
        "Windows" -> {
            Text("In PowerShell, list shares. Use a new folder in your profile. Stop if the name is already listed.")
            CopyBlock("List shares","tailscale drive list")
            CopyBlock("Copy PowerShell command","\$p = Join-Path \$HOME 'TaildriveTest'\nif (!(Test-Path -LiteralPath \$p)) {\n  New-Item -ItemType Directory -Path \$p -ErrorAction Stop\n  tailscale drive share '$name' \$p\n} else { Write-Warning 'Choose a new folder' }")
            Text("Run the list command again. The As column is blank on Windows. Confirm the service can access the folder.")
        }
        "macOS" -> {
            var store by rememberSaveable {mutableStateOf(true)}
            Text("Which Tailscale app did you install? Choose the matching command and run it in Terminal.")
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                FilterChip(store,{store=true},{Text("App Store")})
                FilterChip(!store,{store=false},{Text("Tailscale website")})
            }
            CopyBlock("Show File Sharing",if(store)"defaults write io.tailscale.ipn.macos FileSharingConfiguration -string show"
                else "defaults write \"\$HOME/Library/Preferences/io.tailscale.ipn.macsys.plist\" FileSharingConfiguration show")
            Text("Quit and reopen Tailscale. Settings → File Sharing → Choose Shared Folders → +. Pick the folder. Double-click its name and rename it to $name. Select − to stop sharing.")
        }
    }
    if(platform!="macOS") Topic("Stop sharing this folder"){
        Text("Disconnects everyone using this share. It does not delete the folder.")
        CopyBlock("Copy removal command","tailscale drive unshare '$name'")
    }

}
