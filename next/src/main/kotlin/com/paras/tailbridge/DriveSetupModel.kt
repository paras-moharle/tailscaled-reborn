package com.paras.tailbridge

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal fun shareLabel(s:String) = s.length in 1..64 && s.trim()==s && s.matches(Regex("[a-z0-9_ ()]+"))

internal fun driveIPv4(addresses:List<String>) = addresses.singleOrNull { ip ->
    val parts=ip.split('.')
    parts.size==4 && parts.all { it.toIntOrNull() in 0..255 && it.toInt().toString()==it } &&
        parts[0]=="100" && parts[1].toInt() in 64..127
}

internal fun driveSelector(s:String) = s.length<=254 && (
    s.matches(Regex("[a-zA-Z0-9_+.%-]+@[a-zA-Z0-9-]+([.][a-zA-Z0-9-]+)+")) ||
        s.matches(Regex("(group|tag):[a-zA-Z][a-zA-Z0-9-]*")))

internal data class DriveDraft(val attributes:String,val grant:String,val reference:String)

internal fun driveDraft(phone:String,pc:String,owner:String,host:String,share:String,write:Boolean=false):DriveDraft {
    require(phone!=pc && listOf(phone,pc).all { driveIPv4(listOf(it))==it })
    require(shareLabel(share) && driveSelector(owner) && driveSelector(host))
    fun array(value:Any)=JSONArray().put(value)
    fun feature(target:String,name:String)=JSONObject().put("target",array(target)).put("attr",array(name))
    val access=feature(owner,"drive:access")
    val attributes=array(access)
    if(owner==host) access.getJSONArray("attr").put("drive:share")
    else attributes.put(feature(host,"drive:share"))
    val permit=JSONObject().put("shares",array(share)).put("access",if(write)"rw" else "ro")
    val grant=JSONObject().put("src",array(phone)).put("dst",array(pc))
        .put("app",JSONObject().put("tailscale.com/cap/drive",array(permit)))
    return DriveDraft((0 until attributes.length()).joinToString(",\n"){attributes.getJSONObject(it).toString(2)},
        grant.toString(2),JSONObject().put("nodeAttrs",attributes).put("grants",array(grant)).toString(2))
}

internal fun shareCommand(label:String,path:String):String {
    require(shareLabel(label) && path.startsWith("/") && path.length in 2..1024 &&
        path.none { it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' } &&
        path.drop(1).split('/').none { it.isBlank() || it=="." || it==".." })
    return "tailscale drive share '$label' '" + path.replace("'","'\\''") + "'"
}

internal fun setupPlatform(os:String)=when(os.lowercase()){
    "linux" -> "Linux"
    "windows" -> "Windows"
    "darwin","macos" -> "macOS"
    else -> ""
}

internal data class DriveDestination(val path:String,val peer:String,val scope:String)
internal class SetupIssue(val hint:String):Exception()

// A transient scope for read-only discovery. Do not publish a DocumentsProvider root.
internal suspend fun verifyDrive(account:Enrollment, peer:String, name:String,
                                 stage:(String)->Unit):DriveDestination {
    val live=ModuleStatus.read()
    if(live.enrollment!=account || live.expired || live.state!="Running")
        throw SetupIssue("Connection or account changed. Return to requirements.")
    val device=live.peers.singleOrNull { it.id==peer } ?: throw SetupIssue("Choose the computer again. Its identity changed.")
    if(!device.online) throw SetupIssue("Computer offline. Wake it and connect Tailscale.")
    require(shareLabel(name) && peer.isNotBlank())
    val scope=account.driveScope()
    val access=DriveGrant(scope,UUID.randomUUID().toString())
    stage("Checking phone access")
    val features=ModuleStatus.driveAccess()
    if(features.opt("access")!=true)throw SetupIssue(driveAdvice(features))
    val root=providerRead { signal ->
        val info=JSONObject(String(driveCall(JSONObject().put("Action","discover"),signal)))
        check(info.getInt("Contract")==2 && info.getString("Scope")==scope)
        info.getString("Scope")
    }
    suspend fun list(path:String,id:String="")=providerRead { signal ->
        val reply=JSONArray(String(driveCall(JSONObject().put("Action","list").put("Path",path)
            .put("Scope",root).put("Peer",id),signal)))
        access.directory(path,List(reply.length()){reply.getJSONObject(it)})
    }
    stage("Finding your network")
    val nets=list("/").filter { it.folder }
    if(nets.isEmpty()) throw SetupIssue("No network folders visible yet. Check access and refresh.")
    val network=nets.singleOrNull() ?: nets.singleOrNull { it.name==account.tailnet }
        ?: throw SetupIssue("Multiple networks found. Choose the correct network in Drive.")
    stage("Matching computer")
    val host=list(network.path).singleOrNull { it.folder && it.peer==peer }
        ?: throw SetupIssue("Computer not visible. Check its sharing feature, folder and network grant.")
    if(!host.online) throw SetupIssue("The computer went offline. Reconnect it and retry.")
    stage("Finding the shared folder")
    val share=list(host.path,peer).singleOrNull { it.folder && it.peer==peer && it.name==name }
        ?: throw SetupIssue("No matching share visible. Check spelling, sharing and the grant for this phone.")
    stage("Reading the folder listing")
    list(share.path,peer)
    return DriveDestination(share.path,peer,scope)
}
