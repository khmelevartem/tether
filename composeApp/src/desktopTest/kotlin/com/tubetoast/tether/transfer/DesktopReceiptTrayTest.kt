package com.tubetoast.tether.transfer

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.awt.AWTException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopReceiptTrayTest {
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
