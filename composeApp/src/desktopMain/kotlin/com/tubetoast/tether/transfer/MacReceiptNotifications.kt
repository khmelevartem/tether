package com.tubetoast.tether.transfer

import com.sun.jna.Callback
import com.sun.jna.Pointer
import com.tubetoast.tether.platform.mac.Foundation
import com.tubetoast.tether.platform.mac.Foundation.invoke
import com.tubetoast.tether.platform.mac.ID
import org.jetbrains.compose.resources.getDrawableResourceBytes
import org.jetbrains.compose.resources.getSystemResourceEnvironment
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.info
import ru.pocketbyte.kydra.log.warn
import ru.pocketbyte.kydra.log.wrapper.withTag
import tether.composeapp.generated.resources.Res
import tether.composeapp.generated.resources.icon
import java.awt.EventQueue
import java.util.UUID

private val log = KydraLog.withTag(default = "MacReceiptNotifications")

internal class MacReceiptNotifications {
    private class Actions(
        val open: () -> Unit,
        val openFolder: (() -> Unit)?,
    )

    private val actions = mutableMapOf<String, Actions?>()

    internal fun menuBarImage(png: ByteArray, side: Double): ID {
        val data = invoke("NSData", "dataWithBytes:length:", png, png.size.toLong())
        val image = invoke(invoke("NSImage", "alloc"), "initWithData:", data)
        invoke(image, "autorelease")
        invoke(image, "setSize:", Foundation.NSSize(side, side))
        return image
    }

    private fun open(source: ID, folder: Boolean) {
        val id = Foundation.toStringViaUTF8(invoke(source, "identifier")) ?: return
        EventQueue.invokeLater {
            val receipt = actions[id] ?: return@invokeLater
            val action = (if (folder) receipt.openFolder else receipt.open) ?: return@invokeLater
            actions[id] = null
            action()
        }
    }

    private val present = object : Callback {
        fun callback(self: ID, selector: Pointer, center: ID, notification: ID): Byte = 1
    }
    private val activate = object : Callback {
        fun callback(self: ID, selector: Pointer, center: ID, notification: ID) =
            open(notification, folder = invoke(notification, "activationType").toInt() == ACTION_BUTTON_CLICKED)
    }
    private val click = object : Callback {
        fun callback(self: ID, selector: Pointer, button: ID) {
            val event = invoke(invoke("NSApplication", "sharedApplication"), "currentEvent")
            open(button, folder = invoke(event, "type").toInt() == RIGHT_MOUSE_UP)
        }
    }
    private val clickSelector by lazy { Foundation.createSelector("openReceipt:") }
    private var delegate = ID.NIL

    private companion object {
        const val ACTION_BUTTON_CLICKED = 2
        const val LEFT_MOUSE_UP = 2
        const val RIGHT_MOUSE_UP = 4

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

    suspend fun display(body: String, open: () -> Unit, openFolder: (() -> Unit)?): AutoCloseable {
        val png = getDrawableResourceBytes(getSystemResourceEnvironment(), Res.drawable.icon)
        return display(body, open, openFolder) { center, notification -> deliver(center, notification, png) }
    }

    fun display(
        body: String,
        open: () -> Unit,
        openFolder: (() -> Unit)?,
        deliver: (ID, ID) -> AutoCloseable,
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
                invoke(notification, "setHasActionButton:", openFolder != null)
                if (openFolder !=
                    null
                ) {
                    invoke(notification, "setActionButtonTitle:", Foundation.nsString("Show in Finder"))
                }
                invoke(center, "setDelegate:", delegate)
                actions[id] = Actions(open, openFolder)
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
    private fun deliver(center: ID, notification: ID, png: ByteArray): AutoCloseable {
        if (Foundation.isNil(center)) {
            log.warn { "Notification Center unavailable, showing a menu bar icon" }
        } else {
            invoke(center, "deliverNotification:", notification)
        }
        lateinit var icon: AutoCloseable
        Foundation.executeOnMainThread(withAutoreleasePool = true, waitUntilDone = true) {
            val bar = invoke("NSStatusBar", "systemStatusBar")
            val image = menuBarImage(png, Foundation.invokeDouble(bar, "thickness"))
            val item = invoke(invoke(bar, "statusItemWithLength:", -2.0), "retain")
            val button = invoke(item, "button")
            invoke(button, "setIdentifier:", invoke(notification, "identifier"))
            invoke(button, "setToolTip:", invoke(notification, "informativeText"))
            invoke(button, "setImage:", image)
            invoke(button, "setTarget:", delegate)
            invoke(button, "setAction:", clickSelector)
            invoke(button, "sendActionOn:", (1L shl LEFT_MOUSE_UP) or (1L shl RIGHT_MOUSE_UP))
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
