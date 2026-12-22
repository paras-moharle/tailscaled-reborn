package com.paras.tailbridge

import java.io.*
import java.util.zip.*
import org.junit.Assert.*
import org.junit.Test

class FolderShareTest {
    @Test fun emptyPickedFolderIsValid() { validateFolderCount(0) }
    @Test fun unicodeAndLongLeafNames() {
        assertEquals("文 件 🌊", archiveSegment("文 件 🌊"))
        assertEquals("x".repeat(255), archiveSegment("x".repeat(255)))
    }
    @Test fun boundedArchiveName() {
        val name=archiveName("文".repeat(85))
        assertTrue(name.endsWith(".zip") && name.toByteArray().size <=255)
        assertTrue(runCatching { validateFolderCount(4097) }.isFailure)
    }
    @Test fun noteInteroperability() {
        for(body in listOf("文 🌊\nline two\r\n","https://example.org/a?q=1")) {
            val bytes=sharedText(body,0,false)!!
            val digest=java.security.MessageDigest.getInstance("SHA-256").apply{update(bytes)}.finishHash()
            assertEquals(body,readNote(bytes.inputStream(),bytes.size,digest))
            assertTrue(textFilename(bytes,digest).endsWith(".txt"))
            assertTrue(runCatching { readNote(bytes.inputStream(),bytes.size,"changed") }.isFailure)
            assertTrue(runCatching { readNote(bytes.inputStream(),bytes.size-1,digest) }.isFailure)
        }
    }
    @Test fun alertOfferIsOnceOnly() {
        assertTrue(shouldIntroduceAlerts(33,false,false))
        assertFalse(shouldIntroduceAlerts(32,false,false))
        assertFalse(shouldIntroduceAlerts(35,true,false))
        assertFalse(shouldIntroduceAlerts(35,false,true))
    }
    @Test fun framedArchiveMatchesInventoryAndBytes() {
        val inventory=linkedMapOf("empty/" to byteArrayOf(),"nested/" to byteArrayOf(),
            "nested/été 🌿.txt" to "hello\n世界".toByteArray(),"a/item" to byteArrayOf(1),"b/item" to byteArrayOf(2),"zero" to byteArrayOf())
        val out=ByteArrayOutputStream()
        streamArchive(out,"zip",{}) { zip ->
            for((name,bytes) in inventory) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        val frames=DataInputStream(out.toByteArray().inputStream())
        frames.skipBytes(4)
        val bytes=ByteArrayOutputStream()
        while(true) {
            val size=frames.readInt()
            if(size==0)break
            bytes.write(ByteArray(size).also {frames.readFully(it)})
        }
        assertEquals(-1,frames.read())
        ZipInputStream(bytes.toByteArray().inputStream()).use { zip ->
            for((name,data) in inventory) {
                assertEquals(name,zip.nextEntry.name)
                assertArrayEquals(data,zip.readBytes())
            }
            assertNull(zip.nextEntry)
        }
    }
    @Test fun rejectsUnsafeNames() {
        for (bad in listOf("..", "", ".", "/a", "a\\b", "C:", "bad\n")) {
            assertTrue(runCatching { archiveSegment(bad) }.isFailure)
        }
    }

    @Test fun framedZipPreservesNestedEntriesAndFailsClosed() {
        for (fail in listOf(false, true)) {
            val out = ByteArrayOutputStream()
            val result = runCatching {
                streamArchive(out, "h", {}) {
                    it.putNextEntry(ZipEntry("folder/file"))
                    it.write(ByteArray(160000) { 42 })
                    if (fail) throw IOException()
                }
            }
            assertEquals(fail, result.isFailure)
            val input = DataInputStream(out.toByteArray().inputStream())
            input.skipBytes(2)
            val zip = ByteArrayOutputStream()
            var complete = false
            while (input.available() > 0) {
                val n = input.readInt()
                if (n == 0) { complete = true; break }
                assertTrue(n in 1..65536)
                zip.write(ByteArray(n).also { input.readFully(it) })
            }
            assertEquals(!fail, complete)
            if (complete) ZipInputStream(zip.toByteArray().inputStream()).use {
                assertEquals("folder/file", it.nextEntry.name)
                assertEquals(160000, it.readBytes().size)
            }
        }
    }
}
