package com.paras.tailbridge

import org.junit.Assert.*
import org.junit.Test

class FavoritesTest {
    @Test fun scopeAndPriority() {
        val account = Enrollment("self", 42, "example", "net")
        val a = Peer("one", "desk", "ip", true, "", false, false)
        val b = a.copy(id="two")
        val offline = a.copy(id="three", online=false)
        val s = Snapshot("Running","",listOf(a,b,offline),emptyList(),"",false,enrollment=account)
        val keys = setOf(Recipient(account,b.id).preferenceKey(), Recipient(account,offline.id).preferenceKey())
        assertEquals(listOf(b,a,offline), s.peers.prioritized(s.favoriteIds(keys)))
        for (other in listOf(account.copy(selfId="changed"), account.copy(userId=99),
            account.copy(tailnet="other"), account.copy(stableTailnetId="changed"))) {
            assertTrue(s.copy(enrollment=other).favoriteIds(keys).isEmpty())
        }
        assertTrue(s.copy(state="Stopped").favoriteIds(keys).isEmpty())
        assertTrue(s.copy(peers=listOf(a)).favoriteIds(keys).isEmpty())
        assertEquals(setOf(b.id), s.copy(peers=listOf(b.copy(name="renamed",address="new"))).favoriteIds(keys))
        val sections = s.peers.favoriteSections(setOf(b.id, offline.id))
        assertEquals(listOf("Favorites", "Other devices"), sections.map { it.first })
        assertEquals(listOf(b,offline,a), sections.flatMap { it.second })
        assertEquals(listOf(a), listOf(a).favoriteSections(setOf(b.id)).single().second)
        val shortcut = Recipient(account,b.id).preferenceKey()
        assertEquals(Recipient(account,b.id), s.directRecipient(shortcut,setOf(b.id)))
        assertNull(s.directRecipient(shortcut,emptySet()))
        assertNull(s.copy(enrollment=account.copy(userId=99)).directRecipient(shortcut,setOf(b.id)))
        assertNull(s.copy(peers=listOf(b.copy(online=false))).directRecipient(shortcut,setOf(b.id)))
        assertNull(s.copy(peers=listOf(a)).directRecipient(shortcut,setOf(a.id)))
        assertNull(s.resolve(Recipient(account,offline.id)))
    }
}

class LargePeerTest {
    @Test fun emptyFilterReusesSnapshotAndPreservesOrdering() {
        val peers = List(10000) { Peer(it.toString(), "desk", "ip", it%2 == 0, "", false, false) }
        fun baseline() = peers.filter { it.name.contains("", true) }.partition { it.id in emptySet<String>() }.second
        fun actual() = peers.matching(" ",false).favoriteSections(emptySet()).single().second
        assertSame(peers, actual())
        assertEquals(baseline(), actual())
        assertEquals(5000, peers.matching("desk",true).size)
        assertEquals(peers.first(), peers.favoriteSections(setOf("0")).first().second.single())
        repeat(10) { baseline(); actual() }
        for (run in listOf(::baseline, ::actual)) {
            val samples = List(31) { kotlin.system.measureNanoTime { check(run().size == 10000) } }.sorted()
            println("peer filter ns " + run.name + " " + samples[15] + " " + samples[29])
        }
    }
}
