package com.paras.tailbridge

import androidx.compose.foundation.layout.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.URI
import java.net.URL
import javax.net.ssl.HttpsURLConnection

internal enum class DnsSetting(val label: String, val field: String) {
    GLOBAL("Global nameservers", "dns"),
    OVERRIDE("Override local DNS", "overrideLocalDNS"),
    MAGIC("MagicDNS", "magicDNS"),
    SEARCH("Search domains", "searchPaths"),
    SPLIT("Split DNS", "")
}

internal fun hostedDnsOrigin(server: String) = server.removeSuffix("/") in
    setOf("https://controlplane.tailscale.com", "https://login.tailscale.com")

internal fun domain(input: String): String {
    val text = input.trim().lowercase().removeSuffix(".")
    require(text.length in 1..253 && text.split('.').all {
        it.matches(Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?"))
    })
    return text
}

internal fun nameserver(raw: String): String {
    val s = raw.trim()
    if (s.startsWith("https://")) {
        val url = URI(s)
        require(url.host != null && url.rawUserInfo == null && url.rawQuery == null &&
            url.rawFragment == null && url.rawPath.length > 1 && url.port in -1..65535 && url.port != 0)
        if (url.host.equals("dns.nextdns.io", true)) {
            require(url.rawPath.matches(Regex("/[0-9a-fA-F]{6}")) && url.port == -1)
            return "https://dns.nextdns.io/" + url.rawPath.drop(1).lowercase()
        }
        return s
    }
    if (':' in s) {
        require(s.matches(Regex("[a-fA-F0-9:]+")) && InetAddress.getByName(s).address.size == 16)
        return InetAddress.getByName(s).hostAddress!!
    }
    require(s.split('.').let { parts -> parts.size == 4 && parts.all {
        it.matches(Regex("0|[1-9][0-9]{0,2}")) && it.toInt() in 0..255
    } })
    return s
}

private fun parseList(text: String, convert: (String) -> String): List<String> {
    if (text.isBlank()) return emptyList()
    val parts = text.split(',').map { convert(it.trim()) }
    require(parts.size <= 64 && parts.distinct().size == parts.size)
    return parts
}

internal fun dnsBody(setting: DnsSetting, text: String): JSONObject {
    val body = JSONObject()
    when (setting) {
        DnsSetting.OVERRIDE, DnsSetting.MAGIC -> body.put(setting.field, text.toBooleanStrict())
        DnsSetting.GLOBAL -> body.put(setting.field, JSONArray(parseList(text, ::nameserver)))
        DnsSetting.SEARCH -> body.put(setting.field, JSONArray(parseList(text, ::domain)))
        DnsSetting.SPLIT -> text.lineSequence().filter { it.isNotBlank() }.forEach { line ->
            require('=' in line)
            val name = domain(line.substringBefore('='))
            val servers = parseList(line.substringAfter('='), ::nameserver)
            require(!body.has(name) && servers.isNotEmpty())
            body.put(name, JSONArray(servers))
        }
    }
    return body
}

internal fun dnsText(setting: DnsSetting, data: JSONObject): String {
    fun list(key: String): String {
        val a = data.getJSONArray(key)
        return List(a.length()) { a.get(it) as String }.joinToString(", ")
    }
    return when (setting) {
        DnsSetting.OVERRIDE, DnsSetting.MAGIC -> (data.get(setting.field) as Boolean).toString()
        DnsSetting.SPLIT -> data.keys().asSequence().sorted().joinToString("\n") { it + " = " + list(it) }
        else -> list(setting.field)
    }
}

internal class DnsFailure(val reason: String) : Exception()

// Only the Android app talks to the hosted API. Never pass authorization to su,
// shell arguments, preferences, diagnostics or an origin supplied by a server.
internal fun dnsDenial(code:Int) = when(code) {
    401 -> "Invalid, expired or revoked token. Replace or remove it."
    403 -> "DNS permission denied. Check the target tailnet and token scope."
    404 -> "Tailnet or DNS configuration API unavailable."
    else -> "API rate limit reached. Wait before reloading."
}

private fun cloudRequest(id: String, token: String, body: JSONObject?): JSONObject {
    require(id.matches(Regex("[a-zA-Z0-9_-]{2,128}")) && token.isNotBlank() &&
        token.length <= 4096 && token.all { it.code in 33..126 })
    val conn = URL("https://api.tailscale.com/api/v2/tailnet/$id/dns/configuration")
        .openConnection() as HttpsURLConnection
    try {
        conn.useCaches = false
        conn.instanceFollowRedirects = false
        conn.connectTimeout = 8000
        conn.readTimeout = 12000
        conn.setRequestProperty("Authorization", "Bearer $token")
        if (body != null) {
            conn.requestMethod = "POST"
            val payload = body.toString().toByteArray()
            conn.setRequestProperty("Content-Type", "application/json")
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(payload.size)
            conn.outputStream.use { it.write(payload) }
        }
        when (conn.responseCode) {
            401, 403, 404, 429 -> throw DnsFailure(dnsDenial(conn.responseCode))
            400, 422 -> throw DnsFailure("The server rejected these DNS settings.")
            in 200..299 -> Unit
            else -> throw DnsFailure("Cloud request unconfirmed. Reload settings.")
        }
        if (body != null) return JSONObject()
        val text = conn.inputStream.bufferedReader().use { reader ->
            val buf = CharArray(65537)
            var used = 0
            while (used < buf.size) {
                val n = reader.read(buf, used, buf.size - used)
                if (n < 0) break
                used += n
            }
            require(used < buf.size)
            String(buf, 0, used)
        }
        return JSONObject(text)
    } finally { conn.disconnect() }
}

@Composable
private fun ProviderPicker(enabled:Boolean, draft:String, choose:(String)->Unit) {
    var open by remember { mutableStateOf(false) }

    var profile by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf("") }
    val names = dnsPresets.keys.toList() + listOf("NextDNS","Custom DNS")
    val match=dnsPresets.entries.firstOrNull { it.value.replace(" ","")==draft.replace(" ","") }?.key
    SoftAction({ open = !open }, enabled = enabled) {
        Text(if(open) "Close providers" else match?.let { "Provider · $it" } ?: "Choose provider")
    }
    AnimatedVisibility(open) {
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            FocusLine(Mark.DNS,"Network-wide draft","An override can replace local DNS on participating devices. If you rely on a VPN for filtering, review the effect before applying. MagicDNS names devices, while split DNS routes selected domains to particular servers.")
            Text("Review before applying. Devices using these servers may bypass local filtering.",style=MaterialTheme.typography.bodySmall)
            names.forEach { name ->
                val description=when(name) {
                    "Cloudflare" -> "General purpose · 1.1.1.1"
                    "Google" -> "Google Public DNS"
                    "Quad9" -> "Security filtering preset"
                    "OpenDNS" -> "Cisco public resolvers"
                    "AdGuard" -> "AdGuard DNS · ad filtering preset"
                    "AdGuard Family" -> "Family filtering preset"
                    "NextDNS" -> "Use your configuration ID"
                    else -> "Enter resolver addresses"
                }
                Surface({selected=if(selected==name) "" else name}, enabled=enabled,
                    shape=MaterialTheme.shapes.medium,color=if(match==name) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Row(Modifier.fillMaxWidth().padding(12.dp),horizontalArrangement=Arrangement.spacedBy(12.dp),
                        verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                        FeatureIcon(when(name) {
                            "AdGuard","Quad9" -> Mark.SHIELD
                            "AdGuard Family" -> Mark.PEOPLE
                            "NextDNS" -> Mark.PULSE
                            "OpenDNS" -> Mark.ROUTE
                            "Google" -> Mark.SEARCH
                            else -> Mark.DNS
                        })
                        Column(Modifier.weight(1f)) {
                            Text(name,style=MaterialTheme.typography.titleMedium)
                            Text(description,style=MaterialTheme.typography.bodySmall)
                        }
                        if(match==name) Symbol(Mark.CHECK,"Matches draft")
                        else if(selected==name) Symbol(Mark.CLOSE,"Close options")
                    }
                }
                if(selected==name) {
                    val preset=dnsPresets[name]
                    if(name=="NextDNS") OutlinedTextField(profile,{profile=it.take(128)},singleLine=true,enabled=enabled,
                        label={Text("NextDNS configuration ID")},
                        supportingText={Text(if(profile.isNotBlank() && nextCode(profile)==null)
                            "Check the six letters or digits in your NextDNS setup page."
                            else "Use the six-character ID from NextDNS Setup. Never enter your API key.")},
                        visualTransformation=androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        isError=profile.isNotBlank() && nextCode(profile)==null)
                    else Text(preset ?: "Add custom addresses in the draft below.",style=MaterialTheme.typography.bodySmall)
                    val code=nextCode(profile)
                    TextButton(enabled=enabled && (name!="NextDNS" || code!=null),onClick={
                        if(name=="NextDNS") {
                            val id=checkNotNull(code)
                            choose(listOf("a8c0","a8c1").joinToString(", ") { "2a07:$it::${id.take(2)}:${id.drop(2)}" })
                        } else if(preset!=null) choose(preset)
                        profile="";open=false
                    }) { Text(if(preset==null && name!="NextDNS") "Edit addresses" else "Use in draft") }
                }
            }
            Text("A preset does not verify active filtering or encryption.",style=MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun CloudDnsDialog(account: Enrollment, origin: String, epoch: () -> Long, close: () -> Unit) = key(account,origin) {
    val context = LocalContext.current.applicationContext
    val vault = remember { DnsVault(context,dnsScope(account,origin)) }
    var token by remember { mutableStateOf("") }
    var authenticated by remember { mutableStateOf("") }
    var persist by remember { mutableStateOf(false) }
    var legacy by remember { mutableStateOf(false) }
    var setting by remember { mutableStateOf(DnsSetting.GLOBAL) }
    var loaded by remember { mutableStateOf<JSONObject?>(null) }
    var input by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var loadedEpoch by remember { mutableLongStateOf(-1L) }
    val stale = loaded != null && loadedEpoch != epoch()
    var review by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    LaunchedEffect(Unit) { legacy = withContext(Dispatchers.IO) { runCatching { vault.legacyAvailable() }.getOrDefault(false) } }
    fun run(action:String) {
        if (busy) return
        busy=true
        message=""
        val started = epoch()
        val draft=loaded
        val write=action=="apply"
        scope.launch {
            try {
                if(action=="remove"){
                    token=""; authenticated=""; loaded=null; input=""; persist=false
                    withContext(Dispatchers.IO){vault.remove()}
                    message="Local credential removed. Revoke the token separately in Tailscale."
                    return@launch
                }
                val (confirmed,secret) = withContext(Dispatchers.IO) {
                    fun checkNetwork() {
                        if (epoch()!=started || write && loadedEpoch!=started)
                            throw DnsFailure("Network changed. Reload before retrying. A submitted change may already have applied.")
                    }
                    suspend fun guard() {
                        checkNetwork()
                        ensureActive()
                        val live = ModuleStatus.read()
                        val admin = readAdmin()
                        if (live.enrollment != account || live.state != "Running" || live.expired ||
                            admin.node != account.selfId || admin.server != origin || !hostedDnsOrigin(origin))
                            throw DnsFailure("Account or control server changed. Reopen this panel.")
                    }
                    val credential = try { when(action){
                        "saved" -> vault.load()
                        "legacy" -> vault.legacy()
                        "apply" -> authenticated
                        else -> token
                    } } catch (_:Exception) { throw DnsFailure("No readable key. Unlock the device or enter a replacement.") }
                    fun call(body:JSONObject?):JSONObject {
                        ensureActive()
                        checkNetwork()
                        return cloudRequest(account.stableTailnetId,credential,body)
                    }
                    val result=if(write) commitConfiguration(checkNotNull(draft),proposed(draft,setting,input),::guard,::call)
                    else {
                        guard()
                        val read=configuration(call(null))
                        guard()
                        checkNetwork()
                        if (persist && action!="saved") try { vault.save(credential) }
                        catch (_:Exception) { throw DnsFailure("Storage unconfirmed. Unlock or use a session token.") }
                        read
                    }
                    result to credential
                }
                token=""; authenticated=secret
                input=section(confirmed,setting)
                loadedEpoch=started
                loaded=confirmed
                message=if(write) "Policy verified. Device resolution must be tested separately."
                    else "Read access verified · write permission checked on apply."
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            } catch(e:CancellationException){throw e}
            catch(e:Exception){
                authenticated=""; loaded=null
                message=if(action=="remove") "Removal unconfirmed. Unlock and retry."
                    else (e as? DnsFailure)?.reason ?: "No verified result. Check connectivity and reload before retrying."
            } finally {busy=false; review=false; remove=false}
        }
    }
    val baseline = remember(loaded,setting){ loaded?.let { section(it,setting) } }
    val dirty = baseline!=null && baseline!=input
    AlertDialog(onDismissRequest={if(!busy) close()},properties=DialogProperties(securePolicy=SecureFlagPolicy.SecureOn),
        title={Text(when {remove -> "Remove saved access?"; review -> "Change tailnet DNS?"; else -> "Tailnet DNS"})},
        text={
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement=Arrangement.spacedBy(8.dp)){
                FieldSummary("Network",account.tailnet)
                if (review || remove) {
                    Text(account.stableTailnetId,style=MaterialTheme.typography.bodySmall)
                    Text(origin,style=MaterialTheme.typography.bodySmall)
                } else Topic("Server identity") {
                    Text(account.stableTailnetId)
                    Text(origin)
                }
                if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if(stale && !remove) {
                    Text("Network changed. This draft is stale. Discard it and load a fresh copy before applying.",color=MaterialTheme.colorScheme.error)
                    TextButton(enabled=!busy,onClick={review=false;loaded=null;authenticated="";input="";message=""}) { Text("Discard stale draft") }
                } else if(message.isNotBlank()) Text(message)
                when {
                    remove -> Text("Clears this profile’s saved and session token on this device. The historical Java key remains separate.")
                    review -> {
                        Text("${setting.label} · all participating devices. Avoid concurrent administrator edits.")
                        Text("Current\n"+baseline.orEmpty().ifBlank{"None"})
                        Text("Proposed\n"+input.ifBlank{"Clear list"})
                    }
                    loaded==null -> {
                        Text("Use a DNS-only access token for this tailnet. Leave saving off for this session only.")
                        OutlinedTextField(token,{if(it.length<=4096) token=it},label={Text("API access token")},enabled=!busy,
                            singleLine=true,visualTransformation=PasswordVisualTransformation(),
                            keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password))
                        Row { Checkbox(persist,{persist=it},enabled=!busy); Text("Save or replace after validation with Android Keystore") }
                        PrimaryAction({run("load")},enabled=!busy && token.isNotBlank()){Text("Validate & load")}
                        TextButton({run("saved")},enabled=!busy){Text("Use saved token")}
                        if(legacy) TextButton({run("legacy")},enabled=!busy){Text("Validate historical token for this tailnet")}
                    }
                    else -> {
                        DnsSetting.entries.forEach { option ->
                            TextButton(enabled=!busy && !dirty,onClick={setting=option;input=section(checkNotNull(loaded),option);message=""}){
                                Text((if(option==setting)"✓ " else "")+option.label)
                            }
                        }
                        if(setting==DnsSetting.MAGIC || setting==DnsSetting.OVERRIDE){
                            Text(if(setting==DnsSetting.MAGIC) "Resolve tailnet device names" else "Prefer global servers over local DNS. Requires global resolvers and can affect external filtering.")
                            BridgeSwitch(input=="true",{input=it.toString()},enabled=!busy)
                        } else {
                            Text(when(setting) {
                                DnsSetting.SEARCH -> "Ordered domains separated by commas"
                                DnsSetting.SPLIT -> "One suffix per line, e.g. lab.example = 10.0.0.1, 10.0.0.2"
                                else -> "Ordered IPv4 or IPv6 addresses separated by commas. This API accepts IPs, not custom URLs."
                            })
                            if(setting==DnsSetting.GLOBAL) ProviderPicker(!busy,input){input=it}
                            OutlinedTextField(input,{if(it.length<=16384)input=it},enabled=!busy,label={Text(setting.label)})
                        }
                        if(dirty) TextButton({input=baseline.orEmpty();message=""},enabled=!busy){Text("Discard draft")}
                        else TextButton({loaded=null;authenticated="";input="";message=""},enabled=!busy){Text("Change credential")}
                    }
                }
                if(!review&&!remove) TextButton({remove=true},enabled=!busy){Text("Remove saved token")}
            }
        },
        confirmButton={
            if(remove||dirty && !stale) TextButton(enabled=!busy,onClick={
                if(remove)run("remove") else if(review)run("apply")
                else if(runCatching{proposed(checkNotNull(loaded),setting,input)}.isSuccess){review=true;message=""}
                else message="Check for duplicates, invalid domains or resolver addresses. Override needs a global server."
            }){Text(if(remove)"Remove" else if(review)"Apply to tailnet" else "Review")}
        },
        dismissButton={TextButton({if(review||remove){review=false;remove=false}else close()},enabled=!busy){Text(if(review||remove)"Back" else "Close")}}
    )
}
