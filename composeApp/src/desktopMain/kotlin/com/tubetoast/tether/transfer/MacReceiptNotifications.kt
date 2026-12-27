package com.tubetoast.tether.transfer

import com.sun.jna.Callback
import com.sun.jna.Pointer
import com.tubetoast.tether.platform.mac.Foundation
import com.tubetoast.tether.platform.mac.Foundation.invoke
import com.tubetoast.tether.platform.mac.ID
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.info
import ru.pocketbyte.kydra.log.warn
import ru.pocketbyte.kydra.log.wrapper.withTag
import java.awt.EventQueue
import java.util.UUID

private val log = KydraLog.withTag(default = "MacReceiptNotifications")

internal class MacReceiptNotifications {
    private val actions = mutableMapOf<String, (() -> Unit)?>()

    private fun open(source: ID) {
        val id = Foundation.toStringViaUTF8(invoke(source, "identifier")) ?: return
        EventQueue.invokeLater {
            val action = actions[id] ?: return@invokeLater
            actions[id] = null
            action()
        }
    }

    private val present = object : Callback {
        fun callback(self: ID, selector: Pointer, center: ID, notification: ID): Byte = 1
    }
    private val activate = object : Callback {
        fun callback(self: ID, selector: Pointer, center: ID, notification: ID) = open(notification)
    }
    private val click = object : Callback {
        fun callback(self: ID, selector: Pointer, button: ID) = open(button)
    }
    private val clickSelector by lazy { Foundation.createSelector("openReceipt:") }
    private var delegate = ID.NIL

    private companion object {
        // Objective-C registers a class once per process. Each active tray owns its callbacks.
        val delegateClass by lazy {
            val cls =
                checkNotNull(
                    Foundation.allocateObjcClassPair(Foundation.getObjcClass("NSObject"), "TetherReceiptDelegate"),
                )
            Foundation.registerObjcClassPair(cls)
            cls
        }
    }

    fun display(
        body: String,
        open: () -> Unit,
        deliver: (ID, ID) -> AutoCloseable = ::deliver,
    ): AutoCloseable {
        val pool = Foundation.NSAutoreleasePool()
        try {
            val center = invoke("NSUserNotificationCenter", "defaultUserNotificationCenter")
            val current = invoke(center, "delegate")
            check(Foundation.isNil(current) || current == delegate) { "Notification Center delegate already in use" }
            if (Foundation.isNil(delegate)) {
                val show = Foundation.createSelector("userNotificationCenter:shouldPresentNotification:")
                val tap = Foundation.createSelector("userNotificationCenter:didActivateNotification:")
                Foundation.replaceMethod(delegateClass, show, present, "B@:@@")
                Foundation.replaceMethod(delegateClass, tap, activate, "v@:@@")
                Foundation.replaceMethod(delegateClass, clickSelector, click, "v@:@")
                delegate = invoke(delegateClass, "new")
            }
            val id = UUID.randomUUID().toString()
            val notification = invoke("NSUserNotification", "new")
            var icon: AutoCloseable? = null
            val receipt = AutoCloseable {
                actions.remove(id)
                try {
                    invoke(center, "removeDeliveredNotification:", notification)
                } finally {
                    invoke(notification, "release")
                    icon?.close()
                    if (actions.isEmpty()) {
                        if (invoke(center, "delegate") == delegate) invoke(center, "setDelegate:", ID.NIL)
                        invoke(delegate, "release")
                        delegate = ID.NIL
                    }
                }
            }
            try {
                invoke(notification, "setIdentifier:", Foundation.nsString(id))
                invoke(notification, "setTitle:", Foundation.nsString("Tether"))
                invoke(notification, "setInformativeText:", Foundation.nsString(body))
                invoke(notification, "setHasActionButton:", false)
                invoke(center, "setDelegate:", delegate)
                actions[id] = open
                icon = deliver(center, notification)
                log.info { "Posted receipt notification" }
                return receipt
            } catch (e: Exception) {
                receipt.close()
                throw e
            }
        } finally {
            pool.drain()
        }
    }

    // AWT tray icons replace the center delegate on creation and clear it on disposal.
    private fun deliver(center: ID, notification: ID): AutoCloseable {
        if (Foundation.isNil(center)) {
            log.warn { "Notification Center unavailable, showing a menu bar icon" }
        } else {
            invoke(center, "deliverNotification:", notification)
        }
        lateinit var icon: AutoCloseable
        Foundation.executeOnMainThread(withAutoreleasePool = true, waitUntilDone = true) {
            val bar = invoke("NSStatusBar", "systemStatusBar")
            val item = invoke(invoke(bar, "statusItemWithLength:", -2.0), "retain")
            val button = invoke(item, "button")
            invoke(button, "setIdentifier:", invoke(notification, "identifier"))
            invoke(button, "setToolTip:", invoke(notification, "informativeText"))
            invoke(button, "setImage:", invoke(invoke("NSApplication", "sharedApplication"), "applicationIconImage"))
            invoke(button, "setTarget:", delegate)
            invoke(button, "setAction:", clickSelector)
            icon = AutoCloseable {
                Foundation.executeOnMainThread(withAutoreleasePool = true, waitUntilDone = true) {
                    invoke(bar, "removeStatusItem:", item)
                    invoke(item, "release")
                }
            }
        }
        return icon
    }
}
