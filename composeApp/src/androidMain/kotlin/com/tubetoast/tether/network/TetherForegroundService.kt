package com.tubetoast.tether.network

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.tubetoast.tether.R
import com.tubetoast.tether.di.AppContainerProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.error
import ru.pocketbyte.kydra.log.info
import ru.pocketbyte.kydra.log.warn
import ru.pocketbyte.kydra.log.withMessage
import ru.pocketbyte.kydra.log.wrapper.withTag

private const val NOTIFICATION_ID = 1001
private val log = KydraLog.withTag(default = "FGService")
private const val CHANNEL_ID = "tether_foreground"
internal const val ACTION_STOP = "com.tubetoast.tether.action.STOP"

class TetherForegroundService : LifecycleService() {
    private var receipts: Job? = null
    private var backend: Job? = null

    // Binder returned from onBind so MainActivity can check if the service is running
    // via bindService(intent, connection, flags=0) without BIND_AUTO_CREATE.
    inner class LocalBinder : Binder()

    override fun onCreate() {
        super.onCreate()
        if (!startForegroundCompat()) return

        val container = (application as AppContainerProvider).container
        receipts = container.receiptNotifications.start { container.postReceipt(it) }
        backend = lifecycleScope.launch(Dispatchers.IO) {
            // A replacement service must wait for the previous one to release the shared server.
            container.foregroundBackendLock.withLock {
                val fileServer = container.fileServer
                val mdnsDiscovery = container.mdnsDiscovery
                try {
                    container.nameStore.init()
                    ensureActive()
                    val deviceName = container.nameStore.name.first()
                    val port = fileServer.start()
                    ensureActive()
                    log.info { "FileServer started on port $port" }
                    mdnsDiscovery.start(deviceName, port)
                    ensureActive()
                    log.info { "mDNS started: name=$deviceName port=$port" }
                    supervisorScope {
                        container.nameRepublisher.start(this)
                        container.rendezvousAnnouncer.start(this)
                        awaitCancellation()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ensureActive()
                    log.error { e withMessage "Foreground backend failed to start" }
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } finally {
                    withContext(NonCancellable) {
                        container.nameRepublisher.stop()
                        container.rendezvousAnnouncer.stop()
                        try {
                            mdnsDiscovery.stop()
                            log.info { "mDNS stopped" }
                        } catch (e: Exception) {
                            log.warn { "mDNS stop failed: ${e.message}" }
                        }
                        try {
                            fileServer.stop()
                            log.info { "FileServer stopped" }
                        } catch (e: Exception) {
                            log.warn { "FileServer stop failed: ${e.message}" }
                        }
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            log.info { "Stop requested via notification action" }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return LocalBinder()
    }

    override fun onDestroy() {
        backend?.cancel()
        receipts?.cancel()
        (application as AppContainerProvider).container.transferActivityTracker.releaseAll()
        super.onDestroy()
    }

    /** On false the OS refused FGS promotion; caller must not proceed with server start. */
    private fun startForegroundCompat(): Boolean {
        ensureChannel()
        val notification = buildNotification()
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> startForegroundS(notification)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                true
            }
            else -> {
                startForeground(NOTIFICATION_ID, notification)
                true
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun startForegroundS(notification: Notification): Boolean = try {
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        true
    } catch (e: ForegroundServiceStartNotAllowedException) {
        log.warn {
            "dataSync FGS quota exhausted; aborting start. OS auto-restarts inside the cap window will hit this same path; FGS resumes only after user foregrounds the app."
        }
        stopSelf()
        false
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, TetherForegroundService::class.java).setAction(ACTION_STOP)
        val stopPendingIntent = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat
            .Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.fg_notification_title))
            .setContentText(getString(R.string.fg_notification_text))
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.fg_notification_stop_action),
                stopPendingIntent,
            ).build()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.fg_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
        nm.createNotificationChannel(channel)
    }
}
