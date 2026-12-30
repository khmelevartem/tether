package com.tubetoast.tether.network

import com.tubetoast.tether.discovery.DiscoveredDevicesStore
import com.tubetoast.tether.identity.DeviceIdentityStore
import com.tubetoast.tether.security.DeviceKeyPair
import com.tubetoast.tether.security.TrustedDeviceStore
import com.tubetoast.tether.transfer.NoOpTransferActivityTracker
import com.tubetoast.tether.transfer.PeerTransferEngineRegistry
import com.tubetoast.tether.transfer.TransferActivityTracker
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.error
import ru.pocketbyte.kydra.log.info
import ru.pocketbyte.kydra.log.withMessage
import ru.pocketbyte.kydra.log.wrapper.withTag

private val log = KydraLog.withTag(default = "FileServer")

actual class FileServer internal constructor(
    private val configuredPort: Int,
    private val uploadStorage: UploadStorage,
    private val trustedDeviceStore: TrustedDeviceStore,
    private val deviceKeyPair: DeviceKeyPair,
    private val tracker: TransferActivityTracker = NoOpTransferActivityTracker,
    private val deviceIdentityStore: DeviceIdentityStore? = null,
    private val discoveredDevicesStore: DiscoveredDevicesStore? = null,
    private val registry: PeerTransferEngineRegistry?,
) {
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private var serverScope: CoroutineScope? = null

    private var _port: Int = -1
    actual val port: Int get() = _port

    actual fun start(): Int = runBlocking { startSuspending() }

    internal suspend fun startSuspending(onFailure: (Throwable) -> Unit = {}): Int {
        check(server == null) { "FileServer is already running" }
        uploadStorage.ensureRoot()
        val scope = CoroutineScope(
            SupervisorJob() + CoroutineExceptionHandler { _, failure ->
                log.error { failure withMessage "CIO server failed" }
                onFailure(failure)
            },
        )
        serverScope = scope
        try {
            val srv = scope.embeddedServer(CIO, port = configuredPort) {
                installFileServerRoutes(
                    uploadStorage,
                    trustedDeviceStore,
                    deviceKeyPair.publicKey,
                    tracker,
                    deviceIdentityStore,
                    discoveredDevicesStore,
                    registry,
                    destinations = null,
                )
            }
            server = srv
            srv.startSuspend()
            val resolvedPort = srv.engine
                .resolvedConnectors()
                .first()
                .port
            _port = resolvedPort
            log.info { "started on port $resolvedPort" }
            return resolvedPort
        } catch (e: Exception) {
            if (e !is CancellationException) {
                log.error { e withMessage "FileServer start failed on port $configuredPort" }
            }
            withContext(NonCancellable) { stopSuspending() }
            throw e
        }
    }

    actual fun stop() = runBlocking { stopSuspending() }

    internal suspend fun stopSuspending() {
        try {
            server?.let {
                it.stopSuspend(gracePeriodMillis = 500, timeoutMillis = 1_000)
                log.info { "stopped" }
            }
        } finally {
            serverScope?.cancel()
            serverScope = null
            server = null
            _port = -1
        }
    }
}
