package com.paras.tailbridge

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun Snapshot.directRecipient(shortcut: String, favorites: Set<String>): Recipient? {
    val account = enrollment ?: return null
    if (account.stableTailnetId.isBlank()) return null
    val target = peers.singleOrNull {
        it.id in favorites && it.sendRestriction == null &&
            Recipient(account, it.id).preferenceKey() == shortcut
    } ?: return null
    return recipient(target.id)
}

internal fun Context.directSharing() =
    getSharedPreferences("next_appearance", Context.MODE_PRIVATE).getBoolean("direct_share", false)

internal suspend fun Context.syncDirectShare(snapshot: Snapshot?, favorites: Set<String>, enabled: Boolean) =
    withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < 29) return@withContext false
        try {
            val manager = getSystemService(ShortcutManager::class.java)
            val entries = if (!enabled || snapshot == null || snapshot.state != "Running" ||
                snapshot.enrollment?.stableTailnetId.isNullOrBlank()) emptyList() else
                snapshot.peers.asSequence().filter { it.id in favorites && it.sendRestriction == null }
                    .take(manager.maxShortcutCountPerActivity.coerceAtMost(4)).mapNotNull { peer ->
                        val id = snapshot.recipient(peer.id)?.preferenceKey() ?: return@mapNotNull null
                        ShortcutInfo.Builder(this@syncDirectShare, id)
                            .setShortLabel(peer.name.take(24) + " · " + peer.address.ifEmpty { peer.id }.takeLast(5))
                            .setCategories(setOf("com.tailbridge.TAILDROP"))
                            .setIcon(Icon.createWithResource(this@syncDirectShare, R.drawable.ic_device))
                            .setIntent(Intent(this@syncDirectShare, ShareActivity::class.java).setAction(Intent.ACTION_SEND))
                            .build()
                    }.toList()
            val existing = manager.dynamicShortcuts
            if (existing.map { it.id to it.shortLabel.toString() }.toSet() ==
                entries.map { it.id to it.shortLabel.toString() }.toSet()) return@withContext true
            if (entries.isEmpty()) { manager.removeAllDynamicShortcuts(); true }
            else manager.setDynamicShortcuts(entries)
        } catch (_: RuntimeException) { false }
    }

// One-shot, private bridge between the device picker and confirmation UI.
// External senders cannot supply a peer ID or trigger a send.
internal object DeviceChoice {
    private var pending:Pair<String,Recipient>?=null
    @Synchronized fun offer(target:Recipient):String {
        val token=java.util.UUID.randomUUID().toString()
        pending=token to target
        return token
    }
    @Synchronized fun take(token:String,snapshot:Snapshot):Recipient? {
        val entry=pending?.takeIf { it.first==token } ?: return null
        pending=null
        return entry.second.takeIf { snapshot.resolve(it)!=null }
    }
}
