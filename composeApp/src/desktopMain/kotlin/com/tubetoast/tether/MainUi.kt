@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.tubetoast.tether

import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import com.arkivanov.decompose.DefaultComponentContext
import com.arkivanov.essenty.lifecycle.LifecycleRegistry
import com.arkivanov.essenty.lifecycle.destroy
import com.arkivanov.essenty.lifecycle.resume
import com.tubetoast.tether.di.DefaultDesktopAppConfig
import com.tubetoast.tether.di.DesktopAppContainer
import com.tubetoast.tether.draganddrop.WindowDropHandler
import com.tubetoast.tether.logging.initTetherLogging
import com.tubetoast.tether.logging.isDebugEnabled
import com.tubetoast.tether.presentation.RootComponent
import com.tubetoast.tether.presentation.RootScreen
import com.tubetoast.tether.transfer.DesktopReceiptTray
import com.tubetoast.tether.transfer.displayReceipt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.painterResource
import tether.composeapp.generated.resources.Res
import tether.composeapp.generated.resources.icon
import java.awt.Frame
import java.awt.event.WindowEvent
import java.awt.event.WindowListener

fun main() = runBlocking {
    // see docs/knowledge/desktop-system-theme.md — must be set before any Swing/AWT class loads
    System.setProperty("apple.awt.application.appearance", "system")
    initTetherLogging(debugEnabled = isDebugEnabled())
    val container = DesktopAppContainer(
        DefaultDesktopAppConfig(port = 0),
    )
    container.nameStore.init()
    val handle = container.startBackendOrFail()
    container.autoSendDispatcher.start()
    registerShutdownHook(handle)

    val lifecycle = LifecycleRegistry()
    // Decompose's childStack (inside RootComponent) asserts it runs on the Swing EDT.
    // application {} hasn't started the EDT yet at this point in main(), so construct
    // on the EDT explicitly rather than on the raw JVM main thread.
    lateinit var component: RootComponent
    withContext(Dispatchers.Swing) {
        component = container.rootComponentFactory.create(DefaultComponentContext(lifecycle))
        lifecycle.resume()
    }

    val tray = DesktopReceiptTray(container.windowHolder::displayReceipt)
    application {
        ObservedSystemTheme {
            Window(
                onCloseRequest = {
                    lifecycle.destroy()
                    exitApplication()
                },
                title = "Tether",
                icon = painterResource(Res.drawable.icon),
            ) {
                val scope = rememberCoroutineScope()

                LaunchedEffect(window) {
                    container.windowHolder.window = window
                }

                DisposableEffect(window) {
                    val listener = object : WindowListener {
                        override fun windowOpened(e: WindowEvent) = Unit

                        override fun windowClosing(e: WindowEvent) = Unit

                        override fun windowClosed(e: WindowEvent) = Unit

                        override fun windowIconified(e: WindowEvent) {
                            container.healthMonitor.stop()
                        }

                        override fun windowDeiconified(e: WindowEvent) {
                            container.healthMonitor.start(container.appScope)
                        }

                        override fun windowActivated(e: WindowEvent) = Unit

                        override fun windowDeactivated(e: WindowEvent) = Unit
                    }
                    window.addWindowListener(listener)
                    // Cold launch: the window's content effects compose before the frame is
                    // realized, so window.isShowing is still false here — start unconditionally
                    // (deiconify handles restore-from-minimize). See
                    // docs/knowledge/compose-desktop-window-visibility.md

                    container.healthMonitor.start(container.appScope)
                    val receipts = container.receiptNotifications.start { receipt ->
                        withContext(Dispatchers.Swing) {
                            tray.post(scope, receipt.body) {
                                window.extendedState = window.extendedState and Frame.ICONIFIED.inv()
                                window.toFront()
                                container.receiptNotifications.open(receipt)
                            }
                        }
                    }
                    onDispose {
                        receipts.cancel()
                        window.removeWindowListener(listener)
                        container.healthMonitor.stop()
                    }
                }

                val dropHandler = remember(component) { WindowDropHandler(component, scope) }

                RootScreen(
                    component = component,
                    modifier = Modifier.dragAndDropTarget(
                        shouldStartDragAndDrop = { true },
                        target = dropHandler,
                    ),
                )
            }
        }
    }
}
