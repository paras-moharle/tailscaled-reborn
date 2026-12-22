package com.paras.tailbridge

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException

private fun unavailable(): Nothing = throw FileNotFoundException("Local delivery unavailable")

// Read through the app's own storage permissions. No caller-provided path reaches su.
internal fun Context.folder(): File {
    val path = getSharedPreferences("tailbridge", Context.MODE_PRIVATE).getString("receive_dir", "") ?: unavailable()
    val dir = localFolder(path, Environment.getExternalStorageDirectory().path) ?: unavailable()
    if (dir.canonicalFile != dir) unavailable()
    return dir
}

private fun File.delivery(id: String): File {
    if (!localName(id)) unavailable()
    val result = File(this, id)
    if (result.canonicalFile != result || !result.isFile) unavailable()
    return result
}

private fun File.openRead(mode: String): ParcelFileDescriptor {
    if (mode != "r") unavailable()
    try {
        val closeOnExec = if (android.os.Build.VERSION.SDK_INT >= 27) OsConstants.O_CLOEXEC else 0
        val fd = Os.open(path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or
            OsConstants.O_NONBLOCK or closeOnExec, 0)
        try {
            if (!OsConstants.S_ISREG(Os.fstat(fd).st_mode)) unavailable()
            val copy = ParcelFileDescriptor.dup(fd)
            try {
                if (Os.readlink("/proc/self/fd/${copy.fd}") != path) unavailable()
                return copy
            } catch (e: Exception) {
                copy.close()
                throw e
            }
        } finally { Os.close(fd) }
    } catch (_: android.system.ErrnoException) { unavailable() }
}

// Persisted grants are checked again for each request. A stale or mismatched
// tree never authorizes a different path. No grant is acquired or released here.
internal class Inbox(private val context: Context) {
    val directory = context.folder()
    private val resolver = context.contentResolver
    val tree = context.getSharedPreferences("tailbridge", Context.MODE_PRIVATE)
        .getString("receive_uri", null)?.takeIf { it.isNotEmpty() }?.let(Uri::parse)?.takeIf { uri ->
            uri.scheme == "content" && uri.authority == "com.android.externalstorage.documents" &&
                DocumentsContract.isTreeUri(uri) &&
                matchesReceiveTree(DocumentsContract.getTreeDocumentId(uri), directory,
                    Environment.getExternalStorageDirectory().path) &&
                resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        }

    fun readable() = tree != null || directory.canRead()

    fun open(id: String, mode: String, signal: CancellationSignal? = null): ParcelFileDescriptor {
        if (!localName(id) || mode != "r") unavailable()
        if (tree == null) return directory.delivery(id).openRead(mode)
        val target = DocumentsContract.buildDocumentUriUsingTree(tree,
            DocumentsContract.getTreeDocumentId(tree).trimEnd('/') + "/" + id)
        return resolver.openFileDescriptor(target, "r", signal) ?: unavailable()
    }

    fun entries(cursor: MatrixCursor, wanted: String? = null) {
        if (wanted != null && !localName(wanted)) unavailable()
        if (tree == null) {
            if (wanted != null) cursor.addFile(directory.delivery(wanted))
            else for (name in (directory.list() ?: unavailable()).sorted()) {
                try { cursor.addFile(directory.delivery(name)) } catch (_: java.io.IOException) { continue }
            }
            return
        }
        val parent = DocumentsContract.getTreeDocumentId(tree)
        val prefix = parent.trimEnd('/') + "/"
        val uri = if (wanted == null) DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
            else DocumentsContract.buildDocumentUriUsingTree(tree, prefix + wanted)
        val result = resolver.query(uri, columns, null, null, null) ?: unavailable()
        result.use {
            while (it.moveToNext()) {
                val name = it.getString(1) ?: continue
                if (!localName(name) || (wanted != null && wanted != name) ||
                    it.getString(0) != prefix + name || it.getString(2) == Document.MIME_TYPE_DIR) continue
                cursor.append(mapOf(Document.COLUMN_DOCUMENT_ID to name, Document.COLUMN_DISPLAY_NAME to name,
                    Document.COLUMN_MIME_TYPE to mime(name), Document.COLUMN_FLAGS to 0,
                    Document.COLUMN_SIZE to if (it.isNull(3)) null else it.getLong(3),
                    Document.COLUMN_LAST_MODIFIED to if (it.isNull(4)) null else it.getLong(4)))
            }
        }
        if (wanted != null && cursor.count != 1) unavailable()
    }
}

internal fun commonMime(name: String): String? = when (name.substringAfterLast('.', "").lowercase()) {
    "txt", "log", "ini", "conf" -> "text/plain"
    "md" -> "text/markdown"
    "csv" -> "text/csv"
    "pdf" -> "application/pdf"
    "json" -> "application/json"
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "gif", "webp", "heic", "avif" -> "image/" + name.substringAfterLast('.').lowercase()
    "mp4", "m4v" -> "video/mp4"
    "mkv" -> "video/x-matroska"
    "webm" -> "video/webm"
    "mov" -> "video/quicktime"
    "avi" -> "video/x-msvideo"
    "mp3" -> "audio/mpeg"
    "m4a" -> "audio/mp4"
    "wav" -> "audio/wav"
    "flac" -> "audio/flac"
    "ogg", "opus" -> "audio/ogg"
    else -> null
}

internal fun mime(name: String) = commonMime(name) ?: MimeTypeMap.getSingleton()
    .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

private fun MatrixCursor.append(values: Map<String, Any?>) {
    addRow(columnNames.map { values[it] })
}

private val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
    Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS)

private fun MatrixCursor.addFile(file: File, root: Boolean = false) {
    append(mapOf(Document.COLUMN_DOCUMENT_ID to if (root) LOCAL_ROOT else file.name,
        Document.COLUMN_DISPLAY_NAME to file.name,
        Document.COLUMN_MIME_TYPE to if (root) Document.MIME_TYPE_DIR else mime(file.name),
        Document.COLUMN_SIZE to if (root) null else file.length(),
        Document.COLUMN_LAST_MODIFIED to file.lastModified(), Document.COLUMN_FLAGS to 0))
}

class TailscaleDocuments : DocumentsProvider() {
    override fun onCreate() = true
    override fun queryRoots(projection: Array<out String>?): MatrixCursor {
        val row = mapOf(Root.COLUMN_ROOT_ID to LOCAL_ROOT, Root.COLUMN_DOCUMENT_ID to LOCAL_ROOT,
            Root.COLUMN_TITLE to "Taildrop", Root.COLUMN_FLAGS to Root.FLAG_LOCAL_ONLY)
        return MatrixCursor(projection ?: row.keys.toTypedArray()).apply {
            if (runCatching { Inbox(requireNotNull(context)).readable() }.getOrDefault(false)) append(row)
        }
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): MatrixCursor {
        val inbox = Inbox(requireNotNull(context))
        return MatrixCursor(projection ?: columns).apply {
            if (documentId == LOCAL_ROOT) addFile(inbox.directory, true) else inbox.entries(this, documentId)
        }
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?,
                                     sortOrder: String?): MatrixCursor {
        if (parentDocumentId != LOCAL_ROOT) unavailable()
        val inbox = Inbox(requireNotNull(context))
        return MatrixCursor(projection ?: columns).apply { inbox.entries(this) }
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        signal?.throwIfCanceled()
        return Inbox(requireNotNull(context)).open(documentId, mode, signal)
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String) =
        parentDocumentId == LOCAL_ROOT && runCatching {
            localName(documentId) && queryDocument(documentId, columns).use { it.count == 1 }
        }.getOrDefault(false)
}

class FilesProvider : ContentProvider() {
    override fun onCreate() = true
    private fun name(uri: Uri) = uri.pathSegments.singleOrNull()?.takeIf(::localName) ?: unavailable()

    override fun getType(uri: Uri) = if (uri.pathSegments == listOf(".")) Document.MIME_TYPE_DIR
        else mime(name(uri))

    override fun openFile(uri: Uri, mode: String) = Inbox(requireNotNull(context)).open(name(uri), mode)
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
        val inbox = Inbox(requireNotNull(context))
        return MatrixCursor(projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
            inbox.entries(this, name(uri))
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
