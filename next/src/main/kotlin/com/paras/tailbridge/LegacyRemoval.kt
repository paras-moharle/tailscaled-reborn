package com.paras.tailbridge

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import java.security.MessageDigest

private const val OLD_APP = "com.paras.tailbridge"
internal const val OLD_SIGNER = "d059c65b1bbb24f706abd648983152a54163e416075881626156e5ccaa3316cb"

internal fun canReviewLegacy(app: String, state: Snapshot?, reviewed: Boolean) =
    app == "com.tailbridge" && !reviewed && state?.owner == BackendOwner.ROOT_MODULE &&
        state.integrated && state.state == "Running" && !state.expired &&
        !state.enrollment?.stableTailnetId.isNullOrBlank()

internal fun historicalSignerMatches(digest: String?) = digest == OLD_SIGNER

internal fun historicalCompanion(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < 28 || context.packageName != "com.tailbridge") return false
    return try {
        val pm = context.packageManager
        val signer = pm.getPackageInfo(OLD_APP, PackageManager.GET_SIGNING_CERTIFICATES)
            .signingInfo?.apkContentsSigners?.singleOrNull()
        historicalSignerMatches(signer?.let {
            MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { byte -> "%02x".format(byte) }
        })
    } catch (_: PackageManager.NameNotFoundException) {
        historicalSignerMatches(null)
    } catch (_: SecurityException) {
        false
    }
}

@Composable
internal fun LegacyRemovalOffer(done: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = done,
        title = { Text("Remove the old TailBridge?") },
        text = { Text("The new app is connected. Removing com.paras.tailbridge deletes its private settings, saved credentials and file permissions. These do not move to the new app. Finish any transfers first. You can keep it and remove it later in Android Settings.") },
        dismissButton = { TextButton(onClick = done) { Text("Keep old app") } },
        confirmButton = {
            TextButton(onClick = {
                done()
                val opened = historicalCompanion(context) && runCatching {
                    context.startActivity(Intent(Intent.ACTION_DELETE, "package:$OLD_APP".toUri()))
                }.isSuccess
                if (!opened) Toast.makeText(context, "Could not open removal. Check the old app in Android Settings.", Toast.LENGTH_LONG).show()
            }) { Text("Review in Android") }
        }
    )
}
