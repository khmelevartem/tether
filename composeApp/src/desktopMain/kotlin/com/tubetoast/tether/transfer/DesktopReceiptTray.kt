package com.tubetoast.tether.transfer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.info
import ru.pocketbyte.kydra.log.warn
import ru.pocketbyte.kydra.log.wrapper.withTag
import java.awt.SystemTray
import java.awt.TrayIcon
import kotlin.time.Duration.Companion.seconds

private val log = KydraLog.withTag(default = "DesktopReceiptTray")

internal class DesktopReceiptTray(
    private val display: suspend (String, () -> Unit) -> AutoCloseable?,
) {
    // AWT delivers the action to the icon, without identifying which message was clicked.
    private val recent = ArrayDeque<Job>()

    fun post(scope: CoroutineScope, body: String, open: () -> Unit) {
        if (recent.size == 2) recent.removeFirst().cancel()
        recent.addLast(
            scope.launch {
                try {
                    val icon = display(body) {
                        if (isActive) {
                            cancel()
                            open()
                        }
                    } ?: return@launch
                    icon.use { delay(30.seconds) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn { "Receipt notification unavailable — ${e.message}" }
                }
            },
        )
    }
}

internal fun WindowHolder.displayReceipt(body: String, open: () -> Unit): AutoCloseable? {
    val image = window?.iconImages?.firstOrNull()
    if (image == null || !SystemTray.isSupported()) {
        log.warn { "Receipt notification unavailable — no window icon or system tray" }
        return null
    }
    val tray = SystemTray.getSystemTray()
    val icon = TrayIcon(image, body).apply {
        isImageAutoSize = true
        addActionListener { open() }
    }
    tray.add(icon)
    try {
        icon.displayMessage("Tether", body, TrayIcon.MessageType.INFO)
        log.info { "Posted receipt notification" }
    } catch (e: Exception) {
        tray.remove(icon)
        throw e
    }
    return AutoCloseable { tray.remove(icon) }
}
