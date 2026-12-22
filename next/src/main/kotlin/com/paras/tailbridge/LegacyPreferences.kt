package com.paras.tailbridge

import android.content.Context
import java.io.File

// Never rewrite an existing preference file just to read an older installation.
internal fun preferredMode(current: Any?, legacy: Any?): Int =
    (current as? Int)?.takeIf { it in 0..4 } ?: (legacy as? Int)?.takeIf { it in 0..2 } ?: 0

internal fun migratedTheme(current: Any?, old: Map<String, *>, dynamicAvailable: Boolean): Int {
    if (current is Int && current in 0..4) return current
    val mode = preferredMode(null, old["theme_mode"])
    return when {
        mode == 2 && old["amoled_black"] == true -> 3
        mode == 0 && dynamicAvailable && old["dynamic_color"] == true -> 4
        else -> mode
    }
}

// Legacy switches were independent. Keep their combination until the
// user explicitly selects a Compose preset. Never rewrite the source file.
internal data class AppearanceChoice(val preset: Int, val dynamic: Boolean = false,
                                     val blackWhenDark: Boolean = false, val inherited: Boolean = false)

internal fun appearanceChoice(current: Any?, old: Map<String, *>, dynamicAvailable: Boolean): AppearanceChoice {
    val preset = migratedTheme(current, old, dynamicAvailable)
    if (current is Int && current in 0..4 || old.keys.none { it in setOf("dynamic_color","amoled_black","theme_mode") })
        return AppearanceChoice(preset)
    return AppearanceChoice(preset, dynamicAvailable && old["dynamic_color"] != false,
        old["amoled_black"] != false, true)
}

internal fun Context.preferredAppearance(): AppearanceChoice = appearanceChoice(
    getSharedPreferences("next_appearance", Context.MODE_PRIVATE).all["mode"],
    getSharedPreferences("appearance", Context.MODE_PRIVATE).all, android.os.Build.VERSION.SDK_INT >= 31
)

internal const val LOCAL_ROOT = "taildrop-root"

internal fun localName(id: String): Boolean =
    id.isNotEmpty() && id !in setOf(".", "..", LOCAL_ROOT) &&
        id.none { it == '/' || it == '\\' || it.isISOControl() } && id.toByteArray().size <= 255

internal fun localFolder(path: String, primary: String): File? {
    val folder = File(path.ifEmpty { "$primary/Download/Tailscale" })
    val parts = folder.path.split('/')
    if (parts.size < 4 || parts[0] != "" || parts[1] != "storage" ||
        parts.drop(2).any { it.isEmpty() || it == "." || it == ".." || it.any(Char::isISOControl) }) return null
    if (!folder.path.startsWith("$primary/") && !parts[2].matches(Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}"))) return null
    return folder
}

// Match only Android's external-storage tree format. A saved URI must still
// designate the receive folder, including after removable storage changes.
internal fun matchesReceiveTree(id: String, directory: File, primary: String): Boolean {
    val volume = id.substringBefore(':')
    val relative = id.substringAfter(':', "")
    if (relative.isEmpty() || relative.startsWith('/')) return false
    val base = when (volume) {
        "primary", "emulated" -> primary
        "home" -> "$primary/Documents"
        else -> if (volume.matches(Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}"))) "/storage/$volume" else return false
    }
    return localFolder("$base/$relative", primary) == directory
}
