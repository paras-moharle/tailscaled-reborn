package com.paras.tailbridge

import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress

internal val dnsPresets = linkedMapOf(
    "Cloudflare" to "1.1.1.1, 1.0.0.1",
    "Quad9" to "9.9.9.9, 149.112.112.112",
    "Google" to "8.8.8.8, 8.8.4.4",
    "OpenDNS" to "208.67.222.222, 208.67.220.220",
    "AdGuard" to "94.140.14.14, 94.140.15.15",
    "AdGuard Family" to "94.140.14.15, 94.140.15.16"
)

internal fun nextCode(input: String): String? {
    val id = input.trim().lowercase().removePrefix("https://dns.nextdns.io/")
    if (id.matches(Regex("[0-9a-f]{6}"))) return id
    if (':' !in id || !id.matches(Regex("[a-f0-9:]+"))) return null
    val b = runCatching { InetAddress.getByName(id).address }.getOrNull() ?: return null
    if (b.size != 16 || b[0].toInt()!=42 || b[1].toInt()!=7 || b[2].toInt()!=-88 ||
        b[3].toInt() !in -64..-63 || (4..12).any { b[it].toInt()!=0 }) return null
    return b.takeLast(3).joinToString("") { "%02x".format(it) }
}

internal fun canonicalDns(v: Any?): String = when (v) {
    is JSONObject -> v.keys().asSequence().sorted().joinToString(",", "{", "}") { JSONObject.quote(it)+":"+canonicalDns(v.get(it)) }
    is JSONArray -> (0 until v.length()).joinToString(",", "[", "]") { canonicalDns(v.get(it)) }
    is String -> JSONObject.quote(v)
    else -> v.toString()
}

private fun resolverAddress(s: String): String {
    val ip = nameserver(s)
    require(!ip.startsWith("https:")) { "IP address required" }
    val a = InetAddress.getByName(ip)
    require(!a.isAnyLocalAddress && !a.isMulticastAddress && !a.isLoopbackAddress &&
        !a.isLinkLocalAddress && ip != "100.100.100.100" && a != InetAddress.getByName("fd7a:115c:a1e0::53"))
    return ip
}

private fun addresses(a: JSONArray): JSONArray = JSONArray().apply {
    for (i in 0 until a.length()) put(resolverAddress(a.getJSONObject(i).getString("address")))
}

// Normalize address spelling, preserving order, exit-node flags and null split entries.
internal fun configuration(raw: JSONObject): JSONObject {
    val copy = JSONObject(raw.toString())
    val prefs = copy.getJSONObject("preferences")
    require(prefs.get("magicDNS") is Boolean && prefs.get("overrideLocalDNS") is Boolean)
    fun normalize(a: JSONArray) {
        for (i in 0 until a.length()) {
            val r = a.getJSONObject(i)
            r.put("address", resolverAddress(r.getString("address")))
            if (!r.has("useWithExitNode")) r.put("useWithExitNode", false)
            require(r.get("useWithExitNode") is Boolean)
        }
    }
    for (k in listOf("nameservers","searchPaths")) if (copy.isNull(k)) copy.put(k, JSONArray())
    if (copy.isNull("splitDNS")) copy.put("splitDNS", JSONObject())
    normalize(copy.getJSONArray("nameservers"))
    val split = copy.getJSONObject("splitDNS")
    for (name in split.keys()) if (!split.isNull(name)) normalize(split.getJSONArray(name))
    return copy
}

internal fun section(c: JSONObject, s: DnsSetting): String = when(s) {
    DnsSetting.OVERRIDE, DnsSetting.MAGIC -> dnsText(s,c.getJSONObject("preferences"))
    DnsSetting.GLOBAL -> dnsText(s,JSONObject().put("dns",addresses(c.getJSONArray("nameservers"))))
    DnsSetting.SEARCH -> dnsText(s,c)
    DnsSetting.SPLIT -> {
        val split = c.getJSONObject("splitDNS")
        val rows = JSONObject()
        for (name in split.keys()) if (!split.isNull(name)) rows.put(name,addresses(split.getJSONArray(name)))
        dnsText(s,rows)
    }
}

internal fun proposed(c: JSONObject,s: DnsSetting,text:String): JSONObject {
    val result = configuration(c)
    val body = dnsBody(s,text)
    val prefs = result.getJSONObject("preferences")
    fun rows(old: JSONArray?, values: JSONArray): JSONArray = JSONArray().apply {
        val existing = (0 until (old?.length() ?: 0)).map { old!!.getJSONObject(it) }
        require(existing.distinctBy { it.getString("address") }.size == existing.size)
        for (i in 0 until values.length()) {
            val addr = resolverAddress(values.getString(i))
            put(existing.find { it.getString("address")==addr } ?: JSONObject().put("address",addr).put("useWithExitNode",false))
        }
    }
    when(s) {
        DnsSetting.OVERRIDE,DnsSetting.MAGIC -> prefs.put(s.field,body.getBoolean(s.field))
        DnsSetting.GLOBAL -> result.put("nameservers",rows(result.getJSONArray("nameservers"),body.getJSONArray("dns")))
        DnsSetting.SEARCH -> result.put(s.field,body.getJSONArray(s.field))
        DnsSetting.SPLIT -> {
            val old = result.getJSONObject("splitDNS")
            val new = JSONObject()
            for (name in old.keys()) {
                require(name == domain(name))
                if (old.isNull(name)) { require(!body.has(name)); new.put(name,JSONObject.NULL) }
            }
            for (name in body.keys()) new.put(name,rows(old.optJSONArray(name),body.getJSONArray(name)))
            result.put("splitDNS",new)
        }
    }
    require(!prefs.getBoolean("overrideLocalDNS") || result.getJSONArray("nameservers").length()>0)
    return result
}

internal suspend fun commitConfiguration(before: JSONObject, desired: JSONObject, guard: suspend () -> Unit,
    request: (JSONObject?) -> JSONObject): JSONObject {
    guard()
    val current = configuration(request(null))
    if (canonicalDns(current)!=canonicalDns(before)) throw DnsFailure("Policy changed elsewhere. Load it again before editing.")
    if (canonicalDns(current)==canonicalDns(desired)) return current
    guard()
    request(desired)
    guard()
    val after = configuration(request(null))
    guard()
    if (canonicalDns(after)!=canonicalDns(desired)) throw DnsFailure("Readback differs. Reload before making more changes.")
    return after
}
