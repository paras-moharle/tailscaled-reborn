package com.paras.tailbridge

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlinx.coroutines.runBlocking

class RecoveryTest {
    @Test fun retrySkipsSourcesWithOnlyFinalOrAmbiguousPairs() {
        assertEquals(listOf(1,3), neededSources(4,"4/A-?A?AAF"))
        assertTrue(neededSources(2,"2/A??A").isEmpty())
    }
    private val account = Enrollment("self", 4, "team", "stable")
    private val peer = Peer("p", "Laptop", "", true, "linux", false, false)
    private val snapshot = Snapshot("Running", "", listOf(peer), emptyList(), "", false, enrollment = account)
    private fun ref(bytes: String) = SourceRef("content://files/source", "a", 3, false,
        Base64.getUrlEncoder().withoutPadding().encodeToString(fingerprint(bytes.byteInputStream(), ByteArray(2)) {}))
    private val source = ref("abc")
    private val spec = SavedJob(java.util.UUID.randomUUID().toString(), account, listOf("p"), listOf(source))

    @Test fun restartReauthorizationAndRejection() {
        val restored = SavedJob.decode(spec.encode())
        assertEquals(spec, restored)
        assertEquals("p", restored.validate(snapshot, listOf(source.copy(uri = "content://new/a")), "1/-").single().peerId)
        for (wrong in listOf(account.copy(userId = 6), account.copy(selfId = "other"), account.copy(stableTailnetId = "other")))
            assertThrows(IllegalArgumentException::class.java) { restored.validate(snapshot.copy(enrollment = wrong), restored.sources, "1/-") }
        assertThrows(IllegalArgumentException::class.java) { restored.validate(snapshot, listOf(ref("abd")), "1/-") }
        assertThrows(IllegalArgumentException::class.java) { restored.validate(snapshot.copy(peers = emptyList()), restored.sources, "1/-") }
        for (summary in listOf("1/?", "1/A", "1/A-"))
            assertThrows(IllegalArgumentException::class.java) { restored.validate(snapshot, restored.sources, summary) }
    }

    @Test fun folderAndRevokedSource() {
        val folder = spec.copy(sources = listOf(source.copy(folder = true, name = "tree.zip", size = -1)))
        val saved = SavedJob.decode(folder.encode())
        saved.validate(snapshot, folder.sources, "1/F")
        assertThrows(IllegalArgumentException::class.java) { saved.validate(snapshot, listOf(source), "1/-") }
        assertThrows(SecurityException::class.java) { fingerprint("abc".byteInputStream(), ByteArray(2)) { throw SecurityException() } }
    }

    @Test fun changedDuringReadNeverTerminatesFrame() {
        val out = ByteArrayOutputStream()
        assertThrows(IllegalArgumentException::class.java) { streamFile("abd".byteInputStream(), out, "h", 3, source.hash) {} }
        assertEquals(2+4+3, out.size())
    }

    @Test fun cancellationAndRestartSkipAcceptedAndUncertain() = runBlocking {
        val queue = DeliveryQueue(2, 2, "2/A?--")
        var saved = ""
        var stop = false
        queue.drain({ stop }, { saved = it }) { _, _, index ->
            assertEquals(3,index)
            stop = true
            throw BeforeSendFailure()
        }
        assertEquals("2/A?F-",saved)
        val sent = mutableListOf<Int>()
        DeliveryQueue(2,2,saved).drain({ false }, { saved = it }) { _,_, index -> sent.add(index) }
        assertEquals(listOf(3,4),sent)
        assertEquals("2/A?AA",saved)
    }

    @Test fun sharedGrantsSurviveRemovalAndBadManifests() {
        val owned = setOf(source.uri, "content://folder/receive", "content://old")
        val other = spec.copy(id = java.util.UUID.randomUUID().toString())
        val receive = "content://folder/receive"
        for (jobs in listOf(listOf(spec, other), listOf(other))) {
            assertEquals(setOf("content://old"), releasable(owned, receive, jobs.map { it.encode() }))
        }
        assertTrue(releasable(owned, receive, listOf("{")).isEmpty())
        assertEquals(owned - receive, releasable(owned, receive, emptyList()))
    }

    @Test fun staleActionsAndLateCancel() = runBlocking {
        val attempt = TransferAttempt("new")
        assertFalse(attempt.cancel("cancel-old"))
        var saved = ""
        DeliveryQueue(2,1).drain({ attempt.cancelled }, { saved = it }) { _,_,_ ->
            assertTrue(attempt.cancel("cancel-new"))
            assertFalse(attempt.cancel("cancel-new"))
        }
        assertEquals("2/A-", saved)
        assertFalse(admissionMatches(saved,"2/--",spec.id,spec.id))
        assertFalse(admissionMatches(saved,saved,spec.id,"other"))
        assertFalse(admissionMatches(null,saved,null,spec.id))
        assertTrue(admissionMatches(saved,saved,spec.id,spec.id))
    }

    @Test fun terminateAtEveryDurableBoundary() = runBlocking {
        for (stop in 1..4) {
            var disk = "2/--"
            var writes = 0
            val issued = mutableListOf<Int>()
            val failure = runCatching {
                DeliveryQueue(2,1,disk).drain({ false }, {
                    disk = it
                    if (++writes == stop) throw java.io.IOException("process lost")
                }) { _,_,i -> issued.add(i) }
            }
            assertTrue(failure.isFailure)
            val retry = mutableListOf<Int>()
            DeliveryQueue(2,1,disk).drain({ false }) { _,_,i -> retry.add(i) }
            assertTrue(retry.none { it in issued })
            assertEquals(if (stop <= 2) listOf(2) else emptyList<Int>(), retry)
        }
    }

    @Test fun lostConfirmationAndFailedCheckpoint() = runBlocking {
        var disk = "1/-"
        val cancelled = runCatching {
            DeliveryQueue(1,1).drain({ false }, { disk = it }) { _,_,_ ->
                throw kotlinx.coroutines.CancellationException()
            }
        }
        assertTrue(cancelled.isFailure)
        assertEquals("1/?", disk)
        DeliveryQueue(1,1,disk).drain({ false }) { _,_,_ -> fail("ambiguous replay") }
        val result = runCatching {
            DeliveryQueue(1,1).drain({ false }, { throw java.io.IOException() }) { _,_,_ -> fail("uncommitted send") }
        }
        assertTrue(result.exceptionOrNull() is java.io.IOException)
    }

    @Test fun providerProgressAndCancellation() {
        assertNull(preparationSize(listOf(2,-1)))
        assertNull(preparationSize(listOf(Long.MAX_VALUE,1)))
        assertEquals(4294967296L, preparationSize(listOf(2147483648L,2147483648L)))
        assertNull(Preparation("unknown",5,null).fraction)
        assertEquals(0.5f, Preparation("file",2,4).fraction)
        var bytes = 0
        val data = ByteArray(150000).inputStream()
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            fingerprint(data,ByteArray(65536),{ bytes += it }) {
                if (bytes > 0) throw kotlinx.coroutines.CancellationException()
            }
        }
        assertEquals(65536,bytes)
    }

    @Test fun changedFolderPathOrChildFailsIdentity() {
        fun folder(path: String, bytes: String): SourceRef {
            val tree = java.security.MessageDigest.getInstance("SHA-256")
            tree.entryHeader(path, false)
            tree.update(fingerprint(bytes.byteInputStream(), ByteArray(2)) {})
            return source.copy(folder = true, size = -1, name = "tree.zip", hash = tree.finishHash())
        }
        val job = spec.copy(sources = listOf(folder("d/a", "abc")))
        for (changed in listOf(folder("d/b","abc"), folder("d/a","abd"))) {
            assertThrows(SourceIssue::class.java) { job.validate(snapshot,listOf(changed),"1/F") }
        }
    }

    @Test fun oneShotProviderDoesNotBecomeAcceptance() = runBlocking {
        var opens = 0
        fun open() = if (opens++ == 0) "abc".byteInputStream() else throw java.io.FileNotFoundException()
        val hash = fingerprint(open(), ByteArray(4)) {}
        assertEquals(source.hash, Base64.getUrlEncoder().withoutPadding().encodeToString(hash))
        var disk = "1/-"
        DeliveryQueue(1,1,disk).drain({ false }, { disk = it }) { _,_,_ ->
            try { open() } catch (_: java.io.FileNotFoundException) { throw BeforeSendFailure() }
        }
        assertEquals("1/F", disk)
        spec.validate(snapshot,listOf(source.copy(uri = "content://local/a")),disk)
        Unit
    }
}
