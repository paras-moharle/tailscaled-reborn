package com.paras.tailbridge

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract

class ReceiveNotifier : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "com.tailbridge.ENGINE_UPDATE") {
            val message = when (intent.getStringExtra("event")) {
                "available" -> "Verified engine update available. Review it in Settings."
                "failed" -> "Scheduled update unconfirmed. Review the latest check in Settings."
                "installed" -> "Engine update installed and health check passed."
                else -> return
            }
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (!manager.areNotificationsEnabled()) return
            val channel = "engine-updates"
            manager.createNotificationChannel(NotificationChannel(channel, "Engine updates", NotificationManager.IMPORTANCE_DEFAULT))
            val open = Intent(context, NextActivity::class.java).setAction("com.tailbridge.UPDATES")
            val note = Notification.Builder(context, channel).setSmallIcon(R.drawable.ic_refresh)
                .setContentTitle("Tailscaled Reborn").setContentText(message)
                .setStyle(Notification.BigTextStyle().bigText(message)).setAutoCancel(true)
                .setContentIntent(PendingIntent.getActivity(context, 304, open, PendingIntent.FLAG_IMMUTABLE))
                .setVisibility(Notification.VISIBILITY_PRIVATE).build()
            try { manager.notify(channel, 304, note) } catch (_: SecurityException) { }
            return
        }
        val progress = intent.action == "com.tailbridge.RECEIVING"
        if (!progress && intent.action != "com.tailbridge.RECEIVED") return
        val count = intent.getIntExtra("count", 0)
        if (count <= 0) return
        if (!progress) {
            ReceiptEvents.incoming.value = null
            val pending = goAsync()
            val arrival = Arrival(System.currentTimeMillis(), count)
            kotlin.concurrent.thread(name = "TailBridgeReceipt") {
                try { ReceiptEvents.record(context.applicationContext, arrival) } finally { pending.finish() }
            }
        } else {
            val bytes = intent.getLongExtra("received", -1)
            val total = intent.getLongExtra("total", -1)
            if (bytes < 0 || total < -1) return
            ReceiptEvents.incoming.value = Inbound(count, bytes, total, android.os.SystemClock.elapsedRealtime())
        }
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(
                Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        if (progress) {
            val bytes = intent.getLongExtra("received", -1)
            val total = intent.getLongExtra("total", -1)
            if (bytes < 0 || total < -1) return
            val id = "taildrop-progress"
            manager.createNotificationChannel(NotificationChannel(id, "Incoming transfers", NotificationManager.IMPORTANCE_LOW))
            val percentage = if (total > 0) (100.0 * bytes / total).toInt().coerceIn(0, 99) else 0
            val text = android.text.format.Formatter.formatShortFileSize(context, bytes)
            val note = Notification.Builder(context, id).setSmallIcon(R.drawable.ic_send)
                .setContentIntent(PendingIntent.getActivity(context, 305, Intent(context, NextActivity::class.java)
                    .setAction("com.tailbridge.TRANSFERS"), PendingIntent.FLAG_IMMUTABLE))
                .setVisibility(Notification.VISIBILITY_PRIVATE).setOnlyAlertOnce(true)
                .setContentTitle(if (count == 1) "Receiving a file" else "Receiving $count files")
                .setContentText(if (bytes == total) "$text received · Finalizing" else "$text received").setProgress(100, percentage, total <= 0)
                .setTimeoutAfter(20000).build()
            try { manager.notify(id, 2, note) } catch (_: SecurityException) { }
            return
        }
        manager.cancel("taildrop-progress", 2)
        val channel = "taildrop"
        manager.createNotificationChannel(NotificationChannel(channel, "Received files",
            NotificationManager.IMPORTANCE_HIGH))

        fun view(uri: Uri, type: String, id: Int): PendingIntent {
            val open = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            return PendingIntent.getActivity(context, id, open, PendingIntent.FLAG_IMMUTABLE)
        }
        val folder = view(DocumentsContract.buildDocumentUri("${context.packageName}.docs", LOCAL_ROOT),
            DocumentsContract.Document.MIME_TYPE_DIR, 2)
        val title = if (count == 1) "Received a file" else "Received $count files"
        val notice = Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_send).setContentTitle(title)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setAutoCancel(true)
            // A notification can outlive the original file or receiving folder.
            // Resolve file actions against verified history at interaction time.
            .setContentIntent(PendingIntent.getActivity(context, 305,
                Intent(context, NextActivity::class.java).setAction("com.tailbridge.TRANSFERS"),
                PendingIntent.FLAG_IMMUTABLE))
        notice.addAction(Notification.Action.Builder(null, "Open folder", folder).build())
        try {
            // A new completed sweep must not replace the preceding arrival.
            manager.notify("arrival-" + java.util.UUID.randomUUID(), 1, notice.build())
        } catch (_: SecurityException) {
            // Permission can be revoked after the check. The file remains delivered.
        }
    }
}
