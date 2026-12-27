package com.tubetoast.tether.transfer

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import com.tubetoast.tether.R
import kotlinx.serialization.json.Json
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.info
import ru.pocketbyte.kydra.log.warn
import ru.pocketbyte.kydra.log.wrapper.withTag

private const val CHANNEL_ID = "tether_receipts"
private const val NOTIFICATION_ID = 1002
internal const val EXTRA_RECEIPT = "com.tubetoast.tether.extra.RECEIPT"
private val log = KydraLog.withTag(default = "AndroidReceiptNotifications")

internal class AndroidReceiptNotifications(
    private val context: Context,
) {
    fun post(receipt: ReceiptNotification) {
        try {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                log.warn { "Receipt notifications denied" }
                return
            }
            if (!manager.areNotificationsEnabled()) {
                log.warn { "Receipt notifications disabled" }
                return
            }
            val name = context.getString(R.string.receipt_notification_channel)
            val channel = NotificationChannel(CHANNEL_ID, name, NotificationManager.IMPORTANCE_DEFAULT)
            manager.createNotificationChannel(channel)
            if (manager.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) {
                log.warn { "Receipt channel disabled" }
                return
            }

            // MediaStore files share a root, so a single target suffices even for large batches.
            val payload = Json.encodeToString(receipt.copy(files = emptyList()))
            val intent = Intent(context, ReceiptActivity::class.java)
                .setIdentifier(receipt.id)
                .putExtra(EXTRA_RECEIPT, payload)
            val tap = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            val filename = receipt.files
                .singleOrNull()
                ?.name
                ?.substringAfterLast('/')
            val notification = NotificationCompat
                .Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(filename ?: context.getString(R.string.app_name))
                .setContentText(receipt.body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(receipt.body))
                .setAutoCancel(true)
                .setContentIntent(tap)
                .build()
            manager.notify(receipt.id, NOTIFICATION_ID, notification)
            log.info { "Posted receipt notification" }
        } catch (e: Exception) {
            log.warn { "Receipt notification unavailable — ${e.message}" }
        }
    }
}
