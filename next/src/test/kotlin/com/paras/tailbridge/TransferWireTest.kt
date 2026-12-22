package com.paras.tailbridge

import java.io.*
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class TransferWireTest {
    private val target = Recipient(Enrollment("self", 11, "test", "t"), "stable")
    private val header = transferHeader(target, FileInfo("quotes ' $ ü", -1))

    @Test fun namesNeverBecomePaths() {
        assertFalse(reservedTaildropName("x.partial.zip"))
        assertEquals("stable", JSONObject(header).getString("PeerID"))
        assertEquals("quotes ' $ ü", JSONObject(header).getString("Name"))
        for (name in listOf("", "..", "x.partial", "x.deleted", "a/b", "a\\b", "x\ny", "é".repeat(128))) {
            assertThrows(IllegalArgumentException::class.java) { transferHeader(target, FileInfo(name, -1)) }
        }
    }

    @Test fun emptyAndUnknownLength() {
        for (source in listOf(ByteArray(0), ByteArray(150000) { it.toByte() })) {
            val sink = ByteArrayOutputStream()
            streamFile(source.inputStream(), sink, header, -1) {}
            val frames = DataInputStream(sink.toByteArray().inputStream())
            val prefix = ByteArray(header.toByteArray().size + 1)
            frames.readFully(prefix)
            assertEquals(header + "\n", prefix.toString(Charsets.UTF_8))
            val copy = ByteArrayOutputStream()
            while (true) {
                val n = frames.readInt()
                if (n == 0) break
                assertTrue(n in 1..65536)
                val block = ByteArray(n)
                frames.readFully(block)
                copy.write(block)
            }
            assertArrayEquals(source, copy.toByteArray())
            assertEquals(-1, frames.read())
        }
    }

    @Test fun sourceFailureCannotWriteEndFrame() {
        val sink = ByteArrayOutputStream()
        val source = object : InputStream() {
            override fun read(): Int = throw IOException("revoked")
        }
        assertThrows(IOException::class.java) { streamFile(source, sink, header, -1) {} }
        assertEquals(header + "\n", sink.toString("UTF-8"))
        assertThrows(IllegalArgumentException::class.java) {
            streamFile(byteArrayOf(1).inputStream(), sink, header, 2) {}
        }
    }

    @Test fun largerThanFourGiBWithoutStaging() {
        val size = (1L shl 32) + 71
        var remaining = size
        var largestBlock = 0
        val synthetic = object : InputStream() {
            override fun read(): Int = error("must read blocks")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining == 0L) return -1
                largestBlock = maxOf(largestBlock, b.size)
                val n = minOf(len.toLong(), remaining).toInt()
                remaining -= n
                return n
            }
        }
        val sink = object : OutputStream() {
            override fun write(b: Int) {}
            override fun write(b: ByteArray, off: Int, len: Int) {}
        }
        var last = 0L
        streamFile(synthetic, sink, transferHeader(target, FileInfo("big", size)), size) { last = it }
        assertEquals(size, last)
        assertEquals(65536, largestBlock)
    }
}

class SharedTextTest {
    @org.junit.Test fun textAndCaptions() {
        val text = " A ☁ URL\n"
        check(sharedText(text,0,false)!!.decodeToString() == text)
        check(sharedText(text,1,false) == null)
        check(sharedText(text,2,true)!!.decodeToString() == text)
        check(sharedText(" ",0,false) == null)
        check(runCatching { sharedText(text,128,true) }.isFailure)
        check(runCatching { sharedText("☁".repeat(200000),0,true) }.isFailure)
    }
}
