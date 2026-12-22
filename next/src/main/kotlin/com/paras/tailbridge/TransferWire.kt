package com.paras.tailbridge

import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import org.json.JSONObject

data class FileInfo(val name: String, val size: Long)

// Upstream feature/taildrop/taildrop.go reserves both suffixes before PutFile.
internal fun reservedTaildropName(name: String) = name.endsWith(".partial") || name.endsWith(".deleted")

fun transferHeader(target: Recipient, file: FileInfo): String {
    require(!reservedTaildropName(file.name))
    require(file.size >= -1 && file.name.isNotBlank() && file.name !in listOf(".", ".."))
    require(file.name.none { it.isISOControl() || it == '/' || it == '\\' })
    require(file.name.toByteArray().size <= 255)
    val owner = target.enrollment
    return JSONObject().put("SelfID", owner.selfId).put("UserID", owner.userId)
        .put("Tailnet", owner.tailnet).put("StableTailnetID", owner.stableTailnetId)
        .put("PeerID", target.peerId).put("Name", file.name).put("Size", file.size)
        .toString().also { require(it.toByteArray().size < 8191) }
}

// Local stdin framing only. Without the final zero, a revoked provider, killed
// process or cancelled stream fails even when the original size was unknown.
fun streamFile(input: InputStream, output: OutputStream, header: String, size: Long,
               expectedHash: String? = null, progress: (Long) -> Unit) {
    val pipe = DataOutputStream(output)
    pipe.write((header + "\n").toByteArray())
    val hash = expectedHash?.let { java.security.MessageDigest.getInstance("SHA-256") }
    val buffer = ByteArray(65536)
    var total = 0L
    while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        require(n > 0 && (size < 0 || total + n <= size))
        hash?.update(buffer, 0, n)
        pipe.writeInt(n)
        pipe.write(buffer, 0, n)
        total += n
        progress(total)
    }
    require(size == -1L || total == size)
    if (hash != null) require(hash.finishHash() == expectedHash)
    progress(total)
    pipe.writeInt(0)
    pipe.flush()
}

// Never include the text in an Intent to the service, a log or a job manifest.
internal fun sharedText(value: CharSequence?, streams: Int, multiple: Boolean): ByteArray? {
    if (value.isNullOrBlank() || (!multiple && streams > 0)) return null
    require(streams < 128 && value.length <= 512 * 1024)
    return value.toString().toByteArray(Charsets.UTF_8).also { require(it.size <= 512 * 1024) }
}

// EXTRA_STREAM is authoritative. ClipData often mirrors it for grant delivery.
// Keep intentional repetitions in the source list, never append grant-only items.
internal fun streamSelection(streams: List<String>, clips: List<String>): List<String> {
    require(streams.size <= 128 && clips.size <= 128)
    return streams.ifEmpty { clips }.onEach { value ->
        require(value.length <= 8192 && value.startsWith("content://") &&
            value.removePrefix("content://").substringBefore('/').substringBefore('?')
                .substringBefore('#').isNotBlank() && value.none { it.isISOControl() })
    }
}

internal fun requireShareGrant(granted: Boolean) {
    if (!granted) throw SourceIssue("Read access expired. Select the file again in Files.")
}

internal fun textFilename(bytes:ByteArray, digest:String):String {
    val body = bytes.toString(Charsets.UTF_8).trim()
    val kind = if (body.none { it.isWhitespace() } && (body.startsWith("https://",true) || body.startsWith("http://",true))) "Link" else "Note"
    return "$kind-${digest.take(16)}.txt"
}
