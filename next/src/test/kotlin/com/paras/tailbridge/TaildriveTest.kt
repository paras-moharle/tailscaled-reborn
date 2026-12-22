package com.paras.tailbridge

import org.junit.Assert.*
import org.junit.Test

class TaildriveTest {
    @Test fun documentIdsAreBoundToOneGrantAndSubtree() {
        val first = DriveGrant("a".repeat(64), java.util.UUID.randomUUID().toString())
        val second = DriveGrant(first.scope, java.util.UUID.randomUUID().toString())
        val folder = first.id("/peer/share")
        val child = first.id("/peer/share/photo.jpg")
        assertTrue(first.child(folder, child))
        assertFalse(first.child(folder, first.id("/peer/shared/photo.jpg")))
        assertFalse(second.child(folder, child))
        assertFalse(first.child(folder, second.id("/peer/share/photo.jpg")))
        for (p in listOf("//", "/peer/../private", "/peer/%2f", "/a\\b", "/share/")) {
            assertTrue(runCatching { first.id(p) }.isFailure)
        }
    }
}

class RemoteDirectoryTest {
    @Test fun onlyImmediateChildrenCanBeListed() {
        val grant = DriveGrant("b".repeat(64), java.util.UUID.randomUUID().toString())
        fun row(path: String) = org.json.JSONObject().put("Path", path).put("Directory", false).put("Size", 5).put("Modified", 0)
        val child = row("/share/été.pdf")
        assertEquals("été.pdf", grant.directory("/share", listOf(child)).single().name)
        for (invalid in listOf("/other/a", "/share/a/b", "/share/..", "/share/été.pdf"))
            assertTrue(runCatching { grant.directory("/share", listOf(child, row(invalid))) }.isFailure)
    }

    @Test fun foldersFirstWithLocalSearchAndSort() {
        val files = listOf(RemoteItem("/abc", false, 1, 1), RemoteItem("/ABC2", false, 1, 3), RemoteItem("/z", true, -1, 0))
        assertEquals(listOf("z", "abc", "ABC2"), files.visibleItems("", false).map { it.name })
        assertEquals(listOf("ABC2", "abc"), files.visibleItems(" ab ", true).map { it.name })
    }
}

class DriveTransferTest {
    private val grant = DriveGrant("a".repeat(64),java.util.UUID.randomUUID().toString())
    private val file = RemoteItem("/tail/peer/share/name",false,9,11,"n1",true,"revision",true)

    @Test fun subtreeCannotFollowAnotherDevice() {
        val tree = grant.id("/tail/peer","n1")
        val old = grant.id(file.path,"n1")
        assertEquals(file.path,grant.path(old))
        assertTrue(grant.child(tree, old))
        assertFalse(grant.child(tree,grant.id(file.path,"n2")))
        assertFalse(sameRemote(file,file.copy(peer="n2")))
        assertFalse(sameRemote(file,file.copy(online=false)))
        assertFalse(sameRemote(file,file.copy(revision="new")))
        assertFalse(sameRemote(file,file.copy(modified=15)))
        assertTrue(sameRemote(file,file))
        assertNotEquals(Enrollment("a",1,"x","A").driveScope(), Enrollment("a",1,"x","B").driveScope())
    }

    @Test fun streamingOnlyCompletesAfterAuthorization() {
        val body = ByteArray(256*1024+13) { it.toByte() }
        for (length in listOf(-1L,body.size.toLong())) {
            val out = java.io.ByteArrayOutputStream()
            val samples = mutableListOf<Long>()
            val count = copyDrive(body.inputStream(),out,length,{true},{true}) { samples.add(it) }
            assertEquals(body.size.toLong(),count)
            assertEquals(count,samples.last())
            assertArrayEquals(body,out.toByteArray())
        }
        for(mode in listOf("changed","revoked","truncated","overrun","cancelled")) {
            val out = java.io.ByteArrayOutputStream()
            var checks=0
            val length=body.size.toLong()+when(mode){"truncated"->1;"overrun"->-1;else->0}
            assertTrue(runCatching {
                copyDrive(body.inputStream(),out,length,{
                    if(mode=="cancelled" && checks>2) throw kotlinx.coroutines.CancellationException()
                    ++checks<=3 || mode!="revoked"
                },{mode!="changed"}) {}
            }.isFailure)
            assertTrue(out.size()<body.size)
        }
    }
}

class DownloadNameTest {
    @Test fun copyDoesNotReuseExistingName() {
        assertEquals("report.pdf",copyName("report.pdf",emptySet(),"abc"))
        assertEquals("REPORT (abc).pdf",copyName("REPORT.pdf",setOf("report.pdf"),"abc"))
        assertTrue(runCatching { copyName("../a",emptySet(),"abc") }.isFailure)
        assertTrue(runCatching { copyName("a",setOf("a","a (b)"),"b") }.isFailure)
    }
}

class DriveBrowserTest {
    private val file = RemoteItem("/net/pc/docs/a.png",false,42,10,"p",true,"rev",true)
    private val other = file.copy(path="/net/pc/docs/b.jpg",size=5,modified=20)
    private val folder = file.copy(path="/net/pc/docs/z",folder=true)

    @Test fun folderFirstInBothDirectionsAndEverySort() {
        val rows = listOf(other,file,folder)
        for (sort in DriveSort.entries) {
            val first = if (sort == DriveSort.NAME || sort == DriveSort.DATE) file else other
            assertEquals(listOf(folder,first),rows.arranged("",sort,false).take(2))
            assertEquals(listOf(folder,rows.first { it != folder && it != first }),rows.arranged("",sort,true).take(2))
        }
        assertEquals(listOf(file),rows.arranged(" A.PnG ", DriveSort.TYPE,true))
        assertEquals(listOf(other),rows.arranged("rog",DriveSort.NAME,false) { if(it==other)"ROG" else "Laptop" })
    }

    @Test fun staleSelectionCannotRetargetChangedContents() {
        val selected = listOf(file.path,other.path)
        for (changed in listOf(file.copy(revision="new"),file.copy(peer="other"),file.copy(online=false),
            file.copy(modified=123),file.copy(folder=true),file.copy(size=23))) {
            assertEquals(listOf(other.path),retainSelection(listOf(file,other),listOf(changed,other),selected))
        }
    }

    @Test fun previewsRequireSmallRevisionBoundImages() {
        assertTrue(file.copy(size=524288).previewable)
        for (invalid in listOf(folder,file.copy(peer=""),file.copy(revision=""),file.copy(online=false),
            file.copy(seekable=false),file.copy(size=524289),file.copy(size=-1),file.copy(path="/net/pc/docs/test.pdf")))
            assertFalse(invalid.previewable)
    }

    @Test fun largeDirectoryHasStableOrderAndNoDroppedRows() {
        val rows = (0 until 5000).map { file.copy(path="/net/pc/docs/$it.png",size=it.toLong()) }
        val samples = List(12) {
            val start = System.nanoTime()
            val sorted = rows.arranged("",DriveSort.SIZE,true)
            val elapsed = (System.nanoTime()-start)/1000
            assertEquals(rows.reversed(),sorted)
            elapsed
        }.drop(2).sorted()
        println("5k file host sort median_us=" + (samples[4]+samples[5])/2)
    }
    @Test fun thumbnailSampleIsBoundedEvenAtImageEdges() {
        for (width in listOf(1,128,129,255,257,4097,8192)) {
            val sample = previewSample(width,1)
            assertTrue(sample >= 1 && width <= 128 * sample)
            assertEquals(sample, previewSample(1,width))
        }
        assertTrue(runCatching { previewSample(0, 32) }.isFailure)
        assertTrue(runCatching { previewSample(32, 8193) }.isFailure)
    }
}
