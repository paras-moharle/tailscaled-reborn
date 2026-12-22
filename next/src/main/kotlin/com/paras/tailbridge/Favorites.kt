package com.paras.tailbridge

import android.content.Context
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Preferences are UI hints only. A favorite is never an implicit recipient.
internal fun Recipient.preferenceKey(): String {
    val hash = MessageDigest.getInstance("SHA-256")
    for (part in listOf(enrollment.selfId, enrollment.userId.toString(), enrollment.tailnet,
            enrollment.stableTailnetId, peerId)) {
        val bytes = part.toByteArray(Charsets.UTF_8)
        hash.update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
        hash.update(':'.code.toByte())
        hash.update(bytes)
    }
    return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(hash.digest())
}

internal fun Snapshot.favoriteIds(keys: Set<String>): Set<String> {
    val account = enrollment ?: return emptySet()
    if (state != "Running" || keys.isEmpty()) return emptySet()
    return peers.filter { it.id != account.selfId && Recipient(account, it.id).preferenceKey() in keys }
        .mapTo(mutableSetOf()) { it.id }
}

internal fun List<Peer>.prioritized(ids: Set<String>) =
    if (ids.isEmpty()) this else sortedWith(compareByDescending<Peer> { it.online }.thenByDescending { it.id in ids })

internal suspend fun Context.loadFavorites(snapshot: Snapshot): Set<String> = withContext(Dispatchers.IO) {
    snapshot.favoriteIds(getSharedPreferences("favorite_devices", Context.MODE_PRIVATE).all.keys)
}

internal suspend fun Context.saveFavorite(target: Recipient, add: Boolean): Boolean = withContext(Dispatchers.IO) {
    val store = getSharedPreferences("favorite_devices", Context.MODE_PRIVATE)
    val key = target.preferenceKey()
    val editor = store.edit()
    if (add) editor.putBoolean(key, true) else editor.remove(key)
    editor.commit() && store.contains(key) == add
}

internal fun List<Peer>.favoriteSections(ids: Set<String>): List<Pair<String, List<Peer>>> {
    if (isEmpty()) return emptyList()
    if (ids.isEmpty()) return listOf("" to this)
    val (pins, others) = partition { it.id in ids }
    return buildList {
        if (pins.isNotEmpty()) add("Favorites" to pins)
        if (others.isNotEmpty()) add((if (pins.isEmpty()) "" else "Other devices") to others)
    }
}
