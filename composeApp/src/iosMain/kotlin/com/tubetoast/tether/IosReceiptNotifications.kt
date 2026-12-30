package com.tubetoast.tether

import com.tubetoast.tether.transfer.OpenTarget
import com.tubetoast.tether.transfer.ReceiptNotification
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.Json
import platform.UserNotifications.UNAuthorizationOptionAlert
import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotification
import platform.UserNotifications.UNNotificationDefaultActionIdentifier
import platform.UserNotifications.UNNotificationInterruptionLevel.UNNotificationInterruptionLevelPassive
import platform.UserNotifications.UNNotificationPresentationOptionBanner
import platform.UserNotifications.UNNotificationPresentationOptionList
import platform.UserNotifications.UNNotificationRequest
import platform.UserNotifications.UNNotificationResponse
import platform.UserNotifications.UNUserNotificationCenter
import platform.UserNotifications.UNUserNotificationCenterDelegateProtocol
import platform.darwin.NSObject
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.info
import ru.pocketbyte.kydra.log.warn
import ru.pocketbyte.kydra.log.wrapper.withTag
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

private val log = KydraLog.withTag(default = "IosReceiptNotifications")

class IosReceiptNotifications internal constructor() {
    private val center = UNUserNotificationCenter.currentNotificationCenter()
    internal val taps = Channel<ReceiptNotification>(Channel.UNLIMITED)

    // The center holds its delegate weakly. SwiftUI owns this bridge before the first scene appears.
    private val delegate = object : NSObject(), UNUserNotificationCenterDelegateProtocol {
        override fun userNotificationCenter(
            center: UNUserNotificationCenter,
            willPresentNotification: UNNotification,
            withCompletionHandler: (ULong) -> Unit,
        ) {
            val content = willPresentNotification.request.content
            val list = UNNotificationPresentationOptionList
            withCompletionHandler(
                if (content.interruptionLevel == UNNotificationInterruptionLevelPassive) {
                    list
                } else {
                    list or UNNotificationPresentationOptionBanner
                },
            )
        }

        override fun userNotificationCenter(
            center: UNUserNotificationCenter,
            didReceiveNotificationResponse: UNNotificationResponse,
            withCompletionHandler: () -> Unit,
        ) {
            try {
                if (didReceiveNotificationResponse.actionIdentifier != UNNotificationDefaultActionIdentifier) return
                val request = didReceiveNotificationResponse.notification.request
                taps.trySend(request.receipt() ?: return)
                log.info { "Received notification tap" }
            } catch (e: IllegalArgumentException) {
                log.warn { "Invalid receipt notification — ${e.message}" }
            } finally {
                withCompletionHandler()
            }
        }
    }

    init {
        center.delegate = delegate
    }

    internal suspend fun post(receipt: ReceiptNotification) {
        val granted = suspendCoroutine { continuation ->
            center.requestAuthorizationWithOptions(UNAuthorizationOptionAlert) { allowed, error ->
                if (!allowed) {
                    log.warn {
                        "Receipt notifications unavailable — ${error?.localizedDescription ?: "denied"}"
                    }
                }
                continuation.resume(allowed)
            }
        }
        if (!granted) return
        val request = receipt.request()
        suspendCoroutine { continuation ->
            center.addNotificationRequest(request) { error ->
                if (error == null) {
                    log.info { "Posted receipt notification" }
                } else {
                    log.warn { "Receipt notification failed — ${error.localizedDescription}" }
                }
                continuation.resume(Unit)
            }
        }
    }
}

internal fun ReceiptNotification.request(): UNNotificationRequest {
    val receipt = if (target == OpenTarget.Details) this else copy(files = emptyList())
    val content = UNMutableNotificationContent().apply {
        setTitle("Tether")
        setBody(receipt.body)
        setUserInfo(mapOf<Any?, Any?>("receipt" to Json.encodeToString(receipt)))
        if (receipt.isUpdate) setInterruptionLevel(UNNotificationInterruptionLevelPassive)
    }
    return UNNotificationRequest.requestWithIdentifier(id, content, trigger = null)
}

internal fun UNNotificationRequest.receipt(): ReceiptNotification? {
    val payload = content.userInfo["receipt"] as? String ?: return null
    return Json.decodeFromString<ReceiptNotification>(payload)
}
