package com.tubetoast.tether.transfer

import com.sun.jna.Callback
import com.sun.jna.Pointer
import com.tubetoast.tether.di.DesktopPlatform
import com.tubetoast.tether.di.desktopPlatform
import com.tubetoast.tether.platform.mac.Foundation
import com.tubetoast.tether.platform.mac.Foundation.invoke
import com.tubetoast.tether.platform.mac.ID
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
import java.lang.ref.Reference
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
        var clickedIdentifier = ID.NIL
        val identifier = object : Callback {
            fun callback(self: ID, selector: Pointer): Long = clickedIdentifier.toLong()
        }
        val actionButtonClicked = object : Callback {
            fun callback(self: ID, selector: Pointer): Long = 2
        }
        try {
            val center = invoke("NSUserNotificationCenter", "defaultUserNotificationCenter")
            assertTrue(!Foundation.isNil(center))
            assertTrue(Foundation.isNil(invoke(center, "delegate")))
            val actionNotificationClass = checkNotNull(
                Foundation.allocateObjcClassPair(
                    Foundation.getObjcClass("NSObject"),
                    "TetherReceiptActionTestNotification",
                ),
            )
            Foundation.registerObjcClassPair(actionNotificationClass)
            Foundation.replaceMethod(
                actionNotificationClass,
                Foundation.createSelector("identifier"),
                identifier,
                "@@:",
            )
            Foundation.replaceMethod(
                actionNotificationClass,
                Foundation.createSelector("activationType"),
                actionButtonClicked,
                "q@:",
            )
            repeat(2) { round ->
                val opened = mutableListOf<String>()
                val clicks = mutableListOf<(Boolean) -> Unit>()
                val notifications = MacReceiptNotifications()

                fun receipt(name: String) = notifications.display("Same body", {
                    opened.add(name)
                }, { opened.add("$name folder") }) { source, note ->
                    assertTrue(invoke(note, "hasActionButton").booleanValue())
                    assertEquals("Show in Finder", Foundation.toStringViaUTF8(invoke(note, "actionButtonTitle")))
                    clicks.add { folder ->
                        val activated = if (folder) invoke(actionNotificationClass, "new") else note
                        try {
                            if (folder) {
                                clickedIdentifier = invoke(note, "identifier")
                                assertEquals(2, invoke(activated, "activationType").toInt())
                            }
                            invoke(
                                invoke(source, "delegate"),
                                "userNotificationCenter:didActivateNotification:",
                                source,
                                activated,
                            )
                        } finally {
                            if (folder) invoke(activated, "release")
                        }
                    }
                    AutoCloseable { }
                }
                receipt("first-$round").use {
                    receipt("second-$round").use {
                        EventQueue.invokeAndWait {
                            clicks.first()(round == 1)
                            clicks.first()(round == 0)
                        }
                        EventQueue.invokeAndWait { }
                        assertEquals(listOf(if (round == 1) "first-1 folder" else "first-0"), opened)
                    }
                }
                assertTrue(Foundation.isNil(invoke(center, "delegate")))
            }
        } finally {
            Reference.reachabilityFence(identifier)
            Reference.reachabilityFence(actionButtonClicked)
            pool.drain()
        }
    }

    @Test
    fun `primary and folder actions open their original receipts once`() = runTest {
        val actions = mutableMapOf<String, () -> Unit>()
        val folderActions = mutableMapOf<String, () -> Unit>()
        val tray = DesktopReceiptTray { body, click, openFolder ->
            actions[body] = click
            folderActions[body] = requireNotNull(openFolder)
            AutoCloseable {
                actions.remove(body)
                folderActions.remove(body)
            }
        }
        val opened = mutableListOf<OpenTarget>()
        tray.post(this, receipt("Phone"), opened::add)
        tray.post(this, receipt("Laptop"), opened::add)
        runCurrent()
        val phoneFolder = folderActions.getValue("Phone")
        val phonePrimary = actions.getValue("Phone")
        phoneFolder()
        phonePrimary()
        runCurrent()
        assertEquals(listOf<OpenTarget>(OpenTarget.Folder("/Phone")), opened)
        assertEquals(setOf("Laptop"), actions.keys)
        actions.getValue("Laptop")()
        assertEquals(listOf(OpenTarget.Folder("/Phone"), OpenTarget.File("/Laptop/file.txt")), opened)
    }

    @Test
    fun `folder action opens the batch folder and expired actions do nothing`() = runTest {
        lateinit var folder: () -> Unit
        var closedIcons = 0
        val tray = DesktopReceiptTray { _, _, openFolder ->
            folder = requireNotNull(openFolder)
            AutoCloseable { closedIcons++ }
        }
        val opened = mutableListOf<OpenTarget>()
        val original = receipt("Phone")
        val files = original.files + PerFileStatus.Done("other.txt", 1, savedPath = "/Phone/sub/other.txt")
        val batch = original.copy(target = requireNotNull(OpenTarget.forFiles(files)), files = files)
        tray.post(this, batch, opened::add)
        runCurrent()
        folder()
        assertEquals(listOf<OpenTarget>(OpenTarget.Folder("/Phone")), opened)
        tray.post(this, batch, opened::add)
        runCurrent()
        assertEquals(1, closedIcons)
        advanceUntilIdle()
        assertEquals(2, closedIcons)
        folder()
        assertEquals(1, opened.size)
    }

    @Test
    fun `tray failure leaves later receipts usable and window disposal removes icons`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val icons = mutableSetOf<String>()
        val tray = DesktopReceiptTray { body, _, _ ->
            if (body == "unsupported") throw AWTException("unavailable")
            icons.add(body)
            AutoCloseable { icons.remove(body) }
        }
        for (body in listOf("unsupported", "first", "second", "third")) {
            tray.post(scope, receipt(body)) {}
            runCurrent()
        }
        assertEquals(setOf("second", "third"), icons)
        scope.cancel()
        runCurrent()
        assertTrue(icons.isEmpty())
    }

    private fun receipt(body: String): ReceiptNotification {
        val path = "/$body/file.txt"
        return ReceiptNotification(
            body,
            body,
            OpenTarget.File(path),
            listOf(PerFileStatus.Done("file.txt", 1, savedPath = path)),
        )
    }
}
