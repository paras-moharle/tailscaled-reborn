package com.paras.tailbridge
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class ReceivedFileTest {
    @Test fun dispatchUsesFinalExtension() {
        assertEquals("text/plain", commonMime("test.txt"))
        assertEquals("text/plain", commonMime("App.apk.TXT"))
        assertEquals("image/png", commonMime("85752-2.png"))
        assertEquals("application/pdf", commonMime("旅行.Pdf"))
        assertEquals("video/mp4", commonMime("folder.name.mp4"))
        assertEquals("video/x-matroska", commonMime("movie.MKV"))
        assertEquals("audio/mpeg", commonMime("music.mp3"))
        assertNull(commonMime("note.txt.apk"))
        assertNull(commonMime("txt"))
    }

    @Test fun reconnectOnlyExactDirectory() {
        val primary = "/storage/emulated/0"
        val folder = localFolder("", primary)!!
        assertEquals("primary:Download/Tailscale", receivingDocumentId(folder.path, primary))
        assertEquals("ABCD-1234:My files", receivingDocumentId("/storage/ABCD-1234/My files", primary))
        assertTrue(runCatching { receivingDocumentId("/data/private", primary) }.isFailure)
        assertEquals(folder.path, folderFromTree("primary:Download/Tailscale", primary))
        for (bad in listOf("primary:Download", "primary:Download/Tailscale2", "ABCD-1234:Download/Tailscale",
            "primary:Download/Tailscale/../Tailscale")) {
            assertFalse(matchesReceiveTree(bad, folder, primary))
        }
    }

    @Test fun publicationOnly() {
        val file = JSONObject().put("ID","a".repeat(32)).put("Folder","/local")
            .put("Published","旅行,1").put("Original","旅行").put("At",100).put("Bytes",0)
            .put("Account","").put("Hash","a".repeat(43)).put("Outcome","published")
        fun rows() = receivedRows("""{"Contract":1,"Files":[$file,$file]}""", null)
        assertEquals("旅行,1", rows().single().name)
        file.put("Account","other")
        assertTrue(rows().isEmpty())
        file.put("Account","").put("Published","../escape")
        assertTrue(runCatching { rows() }.isFailure)
        file.put("Published","ok").put("Outcome","uncertain")
        assertTrue(runCatching { rows() }.isFailure)
    }
}
