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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import platform.Foundation.NSNotificationCenter
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationState.UIApplicationStateActive
import platform.UIKit.UIApplicationState.UIApplicationStateBackground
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

            val app = UIApplication.sharedApplication
            val active = MutableStateFlow(app.applicationState == UIApplicationStateActive)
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

            val networkLock = Mutex()
            var networking: Job? = null

            fun startNetworking() {
                if (networking?.isActive == true) return
                networking = scope.launch(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
                    networkLock.withLock {
                        container.peerTransferEngineRegistry.engines.value.values
                            .forEach { it.receiverForegrounded() }
                        repeat(2) { attempt ->
                            if (attempt > 0) delay(250)
                            val failed = CompletableDeferred<Unit>()
                            try {
                                val name = container.nameStore.name.first { it.isNotBlank() }
                                val port = container.fileServer.startSuspending { failed.complete(Unit) }
                                container.mdnsDiscovery.start(name, port)
                                container.nameRepublisher.start(this)
                                container.rendezvousAnnouncer.start(this)
                                container.healthMonitor.start(this)
                                failed.await()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                log.error { "foreground networking failed: ${e.message ?: e}" }
                            } finally {
                                withContext(NonCancellable) {
                                    container.healthMonitor.stop()
                                    container.nameRepublisher.stop()
                                    container.rendezvousAnnouncer.stop()
                                    try {
                                        container.mdnsDiscovery.stop()
                                    } finally {
                                        container.fileServer.stopSuspending()
                                    }
                                }
                            }
                        }
                    }
                }
            }

            scope.launch {
                container.nameStore.init()
                container.autoSendDispatcher.start()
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
                startNetworking()
            }

            val didEnterBackgroundObserver = NSNotificationCenter.defaultCenter.addObserverForName(
                name = UIApplicationDidEnterBackgroundNotification,
                `object` = null,
                queue = null,
            ) { _ ->
                container.peerTransferEngineRegistry.engines.value.values.forEach { engine ->
                    scope.launch(start = CoroutineStart.UNDISPATCHED) { engine.receiverBackgrounded() }
                }
                networking?.cancel()
            }

            val sharedFilesObserver = NSNotificationCenter.defaultCenter.addObserverForName(
                name = SHARED_FILES_AVAILABLE_NOTIFICATION,
                `object` = null,
                queue = null,
            ) { _ -> drainSharedFiles() }

            if (app.applicationState != UIApplicationStateBackground) startNetworking()

            onDispose {
                notificationJob.cancel()
                NSNotificationCenter.defaultCenter.removeObserver(resignActiveObserver)
                NSNotificationCenter.defaultCenter.removeObserver(becomeActiveObserver)
                NSNotificationCenter.defaultCenter.removeObserver(willEnterForegroundObserver)
                NSNotificationCenter.defaultCenter.removeObserver(didEnterBackgroundObserver)
                NSNotificationCenter.defaultCenter.removeObserver(sharedFilesObserver)
                scope.cancel()
                lifecycle.stop()
                lifecycle.destroy()
            }
        }
        RootScreen(component)
    }.also { container.iosViewControllerHolder.attach(it) }
}
