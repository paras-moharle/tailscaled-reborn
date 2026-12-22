package com.paras.tailbridge

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal fun dnsScope(a: Enrollment, server: String): String {
    require(hostedDnsOrigin(server) && a.stableTailnetId.isNotBlank() && a.userId > 0 && a.selfId.isNotBlank())
    val parts = listOf(server.removeSuffix("/"), a.stableTailnetId, a.userId.toString(), a.selfId)
    val bytes = parts.joinToString("") { "${it.length}:$it" }.toByteArray()
    return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

internal fun sealDns(key: SecretKey, scope: String, raw: ByteArray, encrypt: Boolean): ByteArray {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    if (encrypt) cipher.init(Cipher.ENCRYPT_MODE, key)
    else {
        require(raw.size in 29..4124)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, raw, 0, 12))
    }
    cipher.updateAAD(scope.toByteArray())
    if (!encrypt) return cipher.doFinal(raw, 12, raw.size - 12)
    require(cipher.iv.size == 12)
    return cipher.iv + cipher.doFinal(raw)
}

// IO dispatcher only. An unreadable credential requires explicit removal.
internal class DnsVault(private val context: Context, private val scope: String) {
    private val alias = "tailbridge.dns.v2.$scope"
    private fun file() = AtomicFile(File(context.noBackupFilesDir, alias))
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun key(create: Boolean): SecretKey {
        val existing = store().getKey(alias, null)
        if (existing != null) return existing as SecretKey
        check(create)
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
        if (android.os.Build.VERSION.SDK_INT >= 28) spec.setUnlockedDeviceRequired(true)
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").apply { init(spec.build()) }.generateKey()
    }
    fun load(): String {
        val bytes = sealDns(key(false), scope, file().readFully(), false)
        return try { String(bytes, Charsets.UTF_8) } finally { bytes.fill(0) }
    }
    fun save(token: String) {
        val raw = token.toByteArray()
        val data = try { sealDns(key(true), scope, raw, true) } finally { raw.fill(0) }
        val f = file()
        val out = f.startWrite()
        try { out.write(data); f.finishWrite(out) }
        catch (e: Exception) { f.failWrite(out); throw e }
        check(load() == token)
    }
    fun remove() {
        val ks = store()
        if (ks.containsAlias(alias)) ks.deleteEntry(alias)
        file().delete()
        check(!ks.containsAlias(alias) && !file().baseFile.exists())
    }
    fun legacyAvailable() = context.getSharedPreferences("tailnet_api", Context.MODE_PRIVATE)
        .getString("token", null)?.startsWith("v1:") == true
    // Only on explicit import. Never try the historical unscoped plaintext format.
    fun legacy(): String {
        val old = legacyEnvelope(context.getSharedPreferences("tailnet_api", Context.MODE_PRIVATE).getString("token", null))
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, store().getKey("tailbridge.tailnet.token", null),
            GCMParameterSpec(128, android.util.Base64.decode(old[1], 2)))
        return String(c.doFinal(android.util.Base64.decode(old[2], 2)), Charsets.UTF_8)
    }
}

internal fun legacyEnvelope(value:String?):List<String> {
    val fields=requireNotNull(value).split(':')
    require(fields.size==3 && fields.first()=="v1" && fields.drop(1).all { it.isNotEmpty() && it.length<=8192 })
    return fields
}

internal fun scopedDnsFile(name:String)=Regex("tailbridge[.]dns[.]v2[.][0-9a-f]{64}([.](new|bak))?").matches(name)

// Also available when the original account, root or network is unavailable.
internal fun eraseStoredDns(context: Context) {
    val ks=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val alias=Regex("tailbridge[.]dns[.]v2[.][0-9a-f]{64}")
    val names=ks.aliases().toList().filter { alias.matches(it) }
    for (name in names) {
        ks.deleteEntry(name)
        check(!ks.containsAlias(name))
    }
    val files=checkNotNull(context.noBackupFilesDir.listFiles())
    for (file in files) if (scopedDnsFile(file.name)) {
        check(!file.exists() || file.delete())
    }
    val legacy=context.getSharedPreferences("tailnet_api", Context.MODE_PRIVATE)
    if(legacy.contains("token")) {
        // The asynchronous KTX helper cannot report a failed disk write.
        val deletion = legacy.edit().remove("token")
        check(deletion.commit() && !legacy.contains("token"))
    }
    if(ks.containsAlias("tailbridge.tailnet.token")) ks.deleteEntry("tailbridge.tailnet.token")
}
