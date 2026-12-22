package com.paras.tailbridge

import org.junit.Assert.*
import org.junit.Test

class WindowTest {
    @Test fun constrainedWindowsUseTheWholeHost() {
        assertTrue(compactShare(true, 700f, 500f))
        assertTrue(compactShare(false, 360f, 640f))
        assertTrue(compactShare(false, 500f, 290f))
        assertFalse(compactShare(false, 720f, 360f))
    }

    @Test fun expandsOnlyOwnMultiwindowTaskOnce() {
        assertTrue(shouldExpand(34, true, true, false, false))
        assertFalse(shouldExpand(33, true, true, false, false))
        assertFalse(shouldExpand(35, false, true, false, false))
        assertFalse(shouldExpand(35, true, false, false, false))
        assertFalse(shouldExpand(35, true, true, true, false))
        assertFalse(shouldExpand(35, true, true, false, true))
    }
}

class NotificationPageTest {
    @org.junit.Test fun onlyRecognizedNotificationsSelectAPage() {
        check(notificationPage("com.tailbridge.UPDATES") == Page.SETTINGS)
        check(notificationPage("com.tailbridge.TRANSFERS") == Page.SHARE)
        for (action in listOf(null,"android.intent.action.SEND","android.intent.action.SEND_MULTIPLE","rollback"))
            check(notificationPage(action) == null)
    }
}

class AuroraNavigationTest {
    @Test fun stableTabsAndNotificationTargets() {
        assertEquals(listOf("Home","Devices","Share","Drive","Network"), primaryTabs.map { it.label })
        assertFalse(Page.SETTINGS in primaryTabs)
        assertEquals(listOf("Send","Received","Activity"), ShareTab.entries.map { it.title })
        assertEquals(Page.SETTINGS, notificationPage("com.tailbridge.UPDATES"))
        assertEquals(Page.SHARE, notificationPage("com.tailbridge.TRANSFERS"))
    }

    private val peer = Peer("other","Computer","",true,"linux",false,false)
    private val state = Snapshot("Running","Phone",listOf(peer),listOf("100.64.0.1"),"",false,
        enrollment = Enrollment("local",1L,"example","tail"), selfOnline = true)

    @Test fun connectionSummaryRequiresEvidence() {
        assertEquals("Connected",state.heroLabel())
        for (s in listOf(state.copy(expired=true),state.copy(selfOnline=false),state.copy(state="Stopped"),
            state.copy(healthWarnings=2),state.copy(addresses=emptyList()),state.copy(enrollment=null)))
            assertNotEquals("Connected",s.heroLabel())
    }

    @Test fun shortcutsRejectIneligibleAndChangedAccounts() {
        val peers = listOf(peer,peer.copy(id="local"),peer.copy(id="away",online=false))
        assertEquals(listOf(peer),eligibleRecipients(state,peers))
        for (s in listOf(null,state.copy(expired=true),state.copy(enrollment=null),state.copy(state="Stopped")))
            assertTrue(eligibleRecipients(s,peers).isEmpty())
        val changed = state.copy(enrollment=state.enrollment!!.copy(stableTailnetId="different"))
        assertNull(changed.resolve(state.recipient(peer.id)!!))
    }

    @Test fun iconPathsParse() {
        for (mark in Mark.entries) assertTrue(androidx.compose.ui.graphics.vector.PathParser()
            .parsePathString(mark.path).toNodes().isNotEmpty())
    }
}

class ReviewContractTest {
    @Test fun duplicateNamesRequireAnAddressEvenWhenCapitalizationDiffers() {
        val peer=Peer("p","ROG","",true,"linux",false,false)
        assertTrue(duplicateDeviceNames(listOf(peer)).isEmpty())
        assertEquals(setOf("rog"),duplicateDeviceNames(listOf(peer,peer.copy(id="s",name=" rog "))))
        assertEquals(Mark.SHELL,peer.deviceMark())
        assertEquals(Mark.HANDSET,peer.copy(os="Android").deviceMark())
        assertEquals(Mark.WORKSTATION,peer.copy(os="Windows").deviceMark())
        assertEquals(Mark.LAPTOP,peer.copy(os="macOS").deviceMark())
        assertEquals(Mark.PHONE,peer.copy(os="iOS").deviceMark())
    }

    @Test fun distinctNavigationLabels() {
        for (labels in listOf(NetPage.entries.map { it.title },SettingsPart.entries.map { it.title },
            GuidePage.entries.map { it.title })) {
            assertTrue(labels.none { it.isBlank() })
            assertEquals(labels.size,labels.distinct().size)
        }
    }
}
