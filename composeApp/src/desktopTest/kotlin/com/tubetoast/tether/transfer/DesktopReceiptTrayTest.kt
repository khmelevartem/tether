package com.tubetoast.tether.transfer

import com.tubetoast.tether.di.DesktopPlatform
import com.tubetoast.tether.di.desktopPlatform
import com.tubetoast.tether.platform.mac.Foundation
import com.tubetoast.tether.platform.mac.Foundation.invoke
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jetbrains.compose.resources.getDrawableResourceBytes
import org.jetbrains.compose.resources.getSystemResourceEnvironment
import org.junit.Assume.assumeTrue
import tether.composeapp.generated.resources.Res
import tether.composeapp.generated.resources.icon
import java.awt.AWTException
import java.awt.EventQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopReceiptTrayTest {
    @Test
    fun `Mac receipt icon fits the menu bar and keeps the transparent high resolution artwork`() = runTest {
        assumeTrue(desktopPlatform == DesktopPlatform.MacOs)
        val png = getDrawableResourceBytes(getSystemResourceEnvironment(), Res.drawable.icon)
        com.sun.jna.NativeLibrary
            .getInstance("AppKit")
        val pool = Foundation.NSAutoreleasePool()
        try {
            val side = 22.0
            val image = MacReceiptNotifications().menuBarImage(png, side)
            val size = invoke(image, "valueForKey:", Foundation.nsString("size"))
            val expected = invoke("NSValue", "valueWithSize:", Foundation.NSSize(side, side))
            assertTrue(invoke(size, "isEqualToValue:", expected).booleanValue())
            val bitmap = invoke(invoke(image, "representations"), "firstObject")
            assertTrue(invoke(bitmap, "hasAlpha").booleanValue())
            assertTrue(invoke(bitmap, "pixelsWide").toInt() >= side * 2)
        } finally {
            pool.drain()
        }
    }

    @Test
    fun `Mac notification center activation opens its original receipt once and releases the delegate`() {
        assumeTrue(desktopPlatform == DesktopPlatform.MacOs)
        val pool = Foundation.NSAutoreleasePool()
        try {
            val center = invoke("NSUserNotificationCenter", "defaultUserNotificationCenter")
            assertTrue(!Foundation.isNil(center))
            assertTrue(Foundation.isNil(invoke(center, "delegate")))
            repeat(2) { round ->
                val opened = mutableListOf<String>()
                val clicks = mutableListOf<() -> Unit>()
                val notifications = MacReceiptNotifications()

                fun receipt(name: String) = notifications.display("Same body", { opened.add(name) }) { source, note ->
                    clicks.add {
                        invoke(
                            invoke(source, "delegate"),
                            "userNotificationCenter:didActivateNotification:",
                            source,
                            note,
                        )
                    }
                    AutoCloseable { }
                }
                receipt("first-$round").use {
                    receipt("second-$round").use {
                        EventQueue.invokeAndWait {
                            clicks.first()()
                            clicks.first()()
                        }
                        EventQueue.invokeAndWait { }
                        assertEquals(listOf("first-$round"), opened)
                    }
                }
                assertTrue(Foundation.isNil(invoke(center, "delegate")))
            }
        } finally {
            pool.drain()
        }
    }

    @Test
    fun `a tap opens its own receipt once and the other icon expires`() = runTest {
        val actions = mutableMapOf<String, () -> Unit>()
        val tray = DesktopReceiptTray { body, click ->
            actions[body] = click
            AutoCloseable { actions.remove(body) }
        }
        val opened = mutableListOf<String>()
        tray.post(this, "From phone") { opened.add("phone.txt") }
        tray.post(this, "From laptop") { opened.add("laptop.txt") }
        runCurrent()
        val tap = actions.getValue("From phone")
        tap()
        tap()
        runCurrent()
        assertEquals(listOf("phone.txt"), opened)
        assertEquals(setOf("From laptop"), actions.keys)
        advanceUntilIdle()
        assertTrue(actions.isEmpty())
    }

    @Test
    fun `tray failure leaves later receipts usable and window disposal removes icons`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val icons = mutableSetOf<String>()
        val tray = DesktopReceiptTray { body, _ ->
            if (body == "unsupported") throw AWTException("unavailable")
            icons.add(body)
            AutoCloseable { icons.remove(body) }
        }
        for (body in listOf("unsupported", "first", "second", "third")) {
            tray.post(scope, body) {}
            runCurrent()
        }
        assertEquals(setOf("second", "third"), icons)
        scope.cancel()
        runCurrent()
        assertTrue(icons.isEmpty())
    }
}
