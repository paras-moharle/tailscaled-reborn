package com.paras.tailbridge

import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract as Docs
import android.provider.DocumentsContract.Document as Doc
import java.io.*
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal data class FolderEntry(val path: String, val uri: Uri, val directory: Boolean, val size: Long)

internal fun validateFolderCount(count:Int) = require(count in 0..4096) { "Folder exceeds the item limit" }

internal fun archiveSegment(name: String): String {
    require(name.isNotBlank() && name != "." && name != ".." && name.toByteArray().size <= 255)
    require(name.none { it.isISOControl() || it in "/\\:" })
    return name
}

internal fun archiveName(label:String):String {
    var end = label.length
    while (label.substring(0,end).toByteArray().size > 251) end = label.offsetByCodePoints(end,-1)
    return label.take(end) + ".zip"
}

internal fun ContentResolver.folderSelection(tree: Uri, signal: CancellationSignal): SharedItem {
    require(Docs.isTreeUri(tree))
    val root = Docs.getTreeDocumentId(tree)
    val rootUri = Docs.buildDocumentUriUsingTree(tree, root)
    val label = query(rootUri, arrayOf(Doc.COLUMN_DISPLAY_NAME, Doc.COLUMN_MIME_TYPE), null, null, null, signal)?.use {
        check(it.moveToFirst())
        require(it.getString(it.getColumnIndexOrThrow(Doc.COLUMN_MIME_TYPE)) == Doc.MIME_TYPE_DIR)
        archiveSegment(it.getString(it.getColumnIndexOrThrow(Doc.COLUMN_DISPLAY_NAME)))
    } ?: error("Folder unavailable")
    val entries = mutableListOf<FolderEntry>()
    val seen = mutableSetOf(root)
    val names = mutableSetOf<String>()
    fun visit(id: String, prefix: String, depth: Int) {
        if (depth > 32) throw SourceIssue("More than 32 folder levels. Choose a smaller branch.")
        val children = Docs.buildChildDocumentsUriUsingTree(tree, id)
        val columns = arrayOf(Doc.COLUMN_DOCUMENT_ID, Doc.COLUMN_DISPLAY_NAME, Doc.COLUMN_MIME_TYPE, Doc.COLUMN_SIZE)
        val subdirs = mutableListOf<Pair<String, String>>()
        checkNotNull(query(children, columns, null, null, null, signal)).use { cursor ->
            val extras = cursor.extras
            if (extras.getBoolean(Docs.EXTRA_LOADING) || !extras.getString(Docs.EXTRA_ERROR).isNullOrBlank())
                throw SourceIssue("Folder listing incomplete. Wait for the files to sync and retry.")
            val idColumn = cursor.getColumnIndexOrThrow(Doc.COLUMN_DOCUMENT_ID)
            val nameColumn = cursor.getColumnIndexOrThrow(Doc.COLUMN_DISPLAY_NAME)
            val typeColumn = cursor.getColumnIndexOrThrow(Doc.COLUMN_MIME_TYPE)
            val sizeColumn = cursor.getColumnIndex(Doc.COLUMN_SIZE)
            while (cursor.moveToNext()) {
                signal.throwIfCanceled()
                val child = cursor.getString(idColumn)
                val path = prefix + archiveSegment(cursor.getString(nameColumn))
                validateFolderCount(entries.size + 1)
                if (!seen.add(child) || !names.add(path.lowercase())) throw SourceIssue("Duplicate paths or a folder loop. Select a smaller folder or rename conflicting items.")
                if (path.toByteArray().size > 1024) throw SourceIssue("A path is too long. Select a deeper folder.")
                val dir = requireNotNull(cursor.getString(typeColumn)) == Doc.MIME_TYPE_DIR
                val size = if (sizeColumn < 0 || cursor.isNull(sizeColumn)) -1L else cursor.getLong(sizeColumn).coerceAtLeast(-1)
                entries.add(FolderEntry(path, Docs.buildDocumentUriUsingTree(tree, child), dir, size))
                if (dir) subdirs.add(child to "$path/")
            }
        }
        for ((child, path) in subdirs) visit(child, path, depth + 1)
    }
    visit(root, "", 0)
    signal.throwIfCanceled()
    // Keep the folder type explicit even when no children exist. Never open a tree as a stream.
    if (entries.isEmpty()) entries.add(FolderEntry(label, rootUri, true, 0))
    return SharedItem(tree, FileInfo(archiveName(label), -1), entries.sortedBy { it.path })
}

// Only emit the frame terminator after all entries and the ZIP directory succeed.
internal fun streamArchive(output: OutputStream, header: String, progress: (Long) -> Unit,
                           write: (ZipOutputStream) -> Unit) {
    val pipe = DataOutputStream(output)
    pipe.write((header + "\n").toByteArray())
    var bytes = 0L
    val frames = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            var pos = 0
            while (pos < len) {
                val n = minOf(65536, len - pos)
                pipe.writeInt(n)
                pipe.write(b, off + pos, n)
                bytes += n
                progress(bytes)
                pos += n
            }
        }
    }
    ZipOutputStream(BufferedOutputStream(frames, 65536)).use { zip ->
        zip.setLevel(0)
        write(zip)
    }
    pipe.writeInt(0)
    pipe.flush()
}

internal fun ContentResolver.writeEntries(zip: ZipOutputStream, entries: List<FolderEntry>,
                                         signal: CancellationSignal, expectedHash: String, source: (InputStream?) -> Unit) {
    val buffer = ByteArray(65536)
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    for (entry in entries) {
        signal.throwIfCanceled()
        digest.entryHeader(entry.path, entry.directory)
        zip.putNextEntry(ZipEntry(entry.path + if (entry.directory) "/" else "").apply { time=315532800000L })
        if (!entry.directory) {
            checkNotNull(openAssetFileDescriptor(entry.uri, "r", signal)).use { fd ->
                fd.createInputStream().use { input ->
                    source(input)
                    signal.throwIfCanceled()
                    val part = java.security.MessageDigest.getInstance("SHA-256")
                    var count = 0L
                    while (true) {
                        signal.throwIfCanceled()
                        val n = input.read(buffer)
                        if (n < 0) break
                        require(n > 0)
                        part.update(buffer, 0, n)
                        zip.write(buffer, 0, n)
                        count += n
                    }
                    digest.update(part.digest())
                    check(entry.size < 0 || count == entry.size)
                    source(null)
                }
            }
        }
        zip.closeEntry()
    }
    signal.throwIfCanceled()
    check(digest.finishHash() == expectedHash)
}
