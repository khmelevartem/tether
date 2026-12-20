package com.tubetoast.tether

import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.window.ComposeUIViewController
import com.arkivanov.decompose.DefaultComponentContext
import com.arkivanov.essenty.lifecycle.LifecycleRegistry
import com.arkivanov.essenty.lifecycle.destroy
import com.arkivanov.essenty.lifecycle.resume
import com.arkivanov.essenty.lifecycle.stop
import com.tubetoast.tether.di.DefaultIosAppConfig
import com.tubetoast.tether.di.IosAppContainer
import com.tubetoast.tether.logging.initLogging
import com.tubetoast.tether.presentation.RootScreen
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.Foundation.NSNotificationCenter
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationState.UIApplicationStateActive
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.UIKit.UIApplicationWillResignActiveNotification
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.error
import ru.pocketbyte.kydra.log.wrapper.withTag

private val log = KydraLog.withTag(default = "Main.iOS")

// Shared with iOSApp.swift (same string literal must match).
private const val SHARED_FILES_AVAILABLE_NOTIFICATION = "com.tubetoast.tether.sharedFilesAvailable"

@Suppress("ktlint:standard:function-naming")
fun MainViewController(notifications: IosReceiptNotifications) = run {
    initLogging()
    val container = IosAppContainer(DefaultIosAppConfig())
    val lifecycle = LifecycleRegistry()
    val component = container.rootComponentFactory.create(DefaultComponentContext(lifecycle))
    ComposeUIViewController {
        DisposableEffect(Unit) {
            lifecycle.resume()
            lateinit var scope: CoroutineScope
            val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
                log.error { "startup failed: ${throwable.message ?: throwable}" }
                scope.cancel()
            }
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + exceptionHandler)

            val active = MutableStateFlow(UIApplication.sharedApplication.applicationState == UIApplicationStateActive)
            val receipts = container.receiptNotifications
            val posting = Mutex()
            val notificationJob = receipts.start(trackPhotoMoves = true) { receipt ->
                // Keep the OS permission prompt off the inbound event stream.
                scope.launch { posting.withLock { notifications.post(receipt) } }
            }
            scope.launch {
                for (receipt in notifications.taps) {
                    active.first { it }
                    receipts.open(receipt)
                }
            }

            val reader = container.sharedPendingFilesReader

            fun drainSharedFiles() {
                if (reader == null) return
                scope.launch {
                    val sources = reader.consume()
                    if (sources.isNotEmpty()) {
                        component.onFilesDropped(sources)
                    }
                }
            }

            scope.launch {
                container.nameStore.init()
                val name = container.nameStore.name.first()
                val port = container.fileServer.start()
                container.mdnsDiscovery.start(name, port = port)
                container.nameRepublisher.start(scope)
                container.rendezvousAnnouncer.start(scope)
                container.autoSendDispatcher.start()
                container.healthMonitor.start(scope)
                drainSharedFiles()
            }

            val becomeActiveObserver = NSNotificationCenter.defaultCenter.addObserverForName(
                name = UIApplicationDidBecomeActiveNotification,
                `object` = null,
                queue = null,
            ) { _ ->
                active.update { true }
                drainSharedFiles()
            }

            val resignActiveObserver = NSNotificationCenter.defaultCenter.addObserverForName(
                name = UIApplicationWillResignActiveNotification,
                `object` = null,
                queue = null,
            ) { _ -> active.update { false } }

            val willEnterForegroundObserver = NSNotificationCenter.defaultCenter.addObserverForName(
                name = UIApplicationWillEnterForegroundNotification,
                `object` = null,
                queue = null,
            ) { _ ->
                container.peerTransferEngineRegistry.engines.value.values.forEach { engine ->
                    scope.launch(start = CoroutineStart.UNDISPATCHED) { engine.receiverForegrounded() }
                }
                container.healthMonitor.start(scope)
            }

            val didEnterBackgroundObserver = NSNotificationCenter.defaultCenter.addObserverForName(
                name = UIApplicationDidEnterBackgroundNotification,
                `object` = null,
                queue = null,
            ) { _ ->
                container.healthMonitor.stop()
                container.peerTransferEngineRegistry.engines.value.values.forEach { engine ->
                    scope.launch(start = CoroutineStart.UNDISPATCHED) { engine.receiverBackgrounded() }
                }
            }

            val sharedFilesObserver = NSNotificationCenter.defaultCenter.addObserverForName(
                name = SHARED_FILES_AVAILABLE_NOTIFICATION,
                `object` = null,
                queue = null,
            ) { _ -> drainSharedFiles() }

            onDispose {
                notificationJob.cancel()
                NSNotificationCenter.defaultCenter.removeObserver(resignActiveObserver)
                NSNotificationCenter.defaultCenter.removeObserver(becomeActiveObserver)
                NSNotificationCenter.defaultCenter.removeObserver(willEnterForegroundObserver)
                NSNotificationCenter.defaultCenter.removeObserver(didEnterBackgroundObserver)
                NSNotificationCenter.defaultCenter.removeObserver(sharedFilesObserver)
                container.healthMonitor.stop()
                container.nameRepublisher.stop()
                container.rendezvousAnnouncer.stop()
                scope.cancel()
                // scope is cancelled above; runBlocking for brief teardown.
                runBlocking { container.mdnsDiscovery.stop() }
                container.fileServer.stop()
                lifecycle.stop()
                lifecycle.destroy()
            }
        }
        RootScreen(component)
    }.also { container.iosViewControllerHolder.attach(it) }
}
