package com.tubetoast.tether.network

import com.tubetoast.tether.discovery.DiscoveredDevicesStore
import com.tubetoast.tether.identity.DeviceIdentityStore
import com.tubetoast.tether.preferences.FileTransferPreferences
import com.tubetoast.tether.protocol.Device
import com.tubetoast.tether.protocol.PairRequest
import com.tubetoast.tether.protocol.PairResponse
import com.tubetoast.tether.protocol.PeerAnnouncement
import com.tubetoast.tether.protocol.PeerIdentity
import com.tubetoast.tether.security.TrustedDeviceStore
import com.tubetoast.tether.security.deviceIdFromPublicKey
import com.tubetoast.tether.transfer.FailureReason
import com.tubetoast.tether.transfer.InboundUploads
import com.tubetoast.tether.transfer.NoOpTransferActivityTracker
import com.tubetoast.tether.transfer.PeerTransferEngineRegistry
import com.tubetoast.tether.transfer.ReceiveEvent
import com.tubetoast.tether.transfer.ReceiverCancelledException
import com.tubetoast.tether.transfer.TransferActivityTracker
import com.tubetoast.tether.transfer.UploadAborted
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.origin
import io.ktor.server.request.contentLength
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.debug
import ru.pocketbyte.kydra.log.error
import ru.pocketbyte.kydra.log.info
import ru.pocketbyte.kydra.log.warn
import ru.pocketbyte.kydra.log.wrapper.withTag
import kotlin.time.TimeSource

internal const val FINGERPRINT_HEADER = "X-Tether-Fingerprint"
internal const val RECEIVER_HEADER = "X-Tether-Receiver"
internal const val OFFSET_HEADER = "X-Tether-Offset"
internal const val RESUME_HEADER = "X-Tether-Resume"
internal const val UPLOAD_HEADER = "X-Tether-Upload"
private val fingerprintPattern = Regex("[0-9a-f]{64}")
internal const val UPLOAD_BUFFER_SIZE = 64 * 1024

internal fun dedupFilename(leafName: String, exists: (candidate: String) -> Boolean): String {
    if (!exists(leafName)) return leafName
    // A leading dot marks a hidden file, not an extension separator.
    val dotIndex = leafName.lastIndexOf('.')
    val hasExt = dotIndex > 0
    val ext = if (hasExt) leafName.substring(dotIndex + 1) else ""
    val base = if (hasExt) leafName.substring(0, dotIndex) else leafName
    var i = 1
    while (true) {
        val candidate = if (hasExt) "${base}_$i.$ext" else "${base}_$i"
        if (!exists(candidate)) return candidate
        i++
    }
}

private val log = KydraLog.withTag(default = "FileServerRoutes")

internal data class UploadHandle(
    val destination: String,
    /** Parent dirs created alongside this handle, ordered child→parent for deletion. */
    val createdDirs: List<String>,
    val savedFolders: List<String> = emptyList(),
)

internal class UploadSink(
    val write: (ByteArray, Int) -> Unit,
    val close: () -> Unit,
)

internal interface UploadStorage {
    fun ensureRoot()

    fun resolveDestination(relativePath: String): UploadHandle

    fun openSink(handle: UploadHandle): UploadSink

    /**
     * Called exactly once on the success path, after the route confirms the body is complete
     * and decides not to abort. Mutually exclusive with [abort] for a given handle. Default no-op.
     */
    fun commit(handle: UploadHandle, onMovedToPhotos: suspend () -> Unit = {}) = Unit

    fun abort(handle: UploadHandle)
}

internal class UploadDestinations(
    private val preferences: FileTransferPreferences,
    private val storageForLocation: (String) -> UploadStorage,
) {
    suspend fun currentLocation(): String = preferences.observeSaveLocation().first()

    suspend fun storageFor(location: String?): UploadStorage = storageForLocation(location ?: currentLocation())
}

internal fun Application.installFileServerRoutes(
    defaultStorage: UploadStorage,
    trustedDeviceStore: TrustedDeviceStore,
    serverPublicKey: ByteArray,
    tracker: TransferActivityTracker = NoOpTransferActivityTracker,
    deviceIdentityStore: DeviceIdentityStore? = null,
    discoveredDevicesStore: DiscoveredDevicesStore? = null,
    registry: PeerTransferEngineRegistry?,
    destinations: UploadDestinations?,
) {
    install(ContentNegotiation) { json() }
    routing {
        get("/health") { call.respond(HttpStatusCode.OK, "Tether OK") }
        post("/hello") {
            val body = try {
                call.receive<PeerAnnouncement>()
            } catch (_: Exception) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_body"))
                return@post
            }
            if (body.port !in 1..65535) {
                log.info { "hello rejected — invalid port ${body.port} from ${body.alias}" }
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_port"))
                return@post
            }
            if (deviceIdentityStore != null && body.fingerprint == deviceIdentityStore.fingerprint()) {
                log.debug { "hello self-suppressed (own fingerprint) from ${body.alias}" }
                call.respond(HttpStatusCode.OK, emptyMap<String, String>())
                return@post
            }
            // remoteAddress is the numeric peer IP; remoteHost may reverse-resolve to a
            // hostname (e.g. "Mac") that the sender platform cannot resolve back to an IP.
            val remoteAddress = call.request.origin.remoteAddress
            val knownName = discoveredDevicesStore?.nameFor(body.fingerprint)
            val device = Device(
                name = knownName ?: body.alias,
                host = remoteAddress,
                port = body.port,
                fingerprint = body.fingerprint,
            )
            discoveredDevicesStore?.upsert(device)
            log.info { "hello from ${body.alias}@$remoteAddress:${body.port}" }
            call.respond(HttpStatusCode.OK, emptyMap<String, String>())
        }
        post("/pair") {
            val request = call.receive<PairRequest>()
            val deviceId = deviceIdFromPublicKey(request.publicKey)
            try {
                trustedDeviceStore.saveTrustedKey(deviceId, request.publicKey)
            } catch (e: Exception) {
                // Explicit 500 instead of relying on Ktor's default exception handler:
                // a silent 200 on persistence failure would tell the peer we trust them while we don't.
                call.respond(
                    HttpStatusCode.InternalServerError,
                    mapOf("error" to (e.message ?: "failed to persist trusted device")),
                )
                return@post
            }
            call.respond(HttpStatusCode.OK, PairResponse(publicKey = serverPublicKey))
        }
        post("/transfer-begin") {
            val fingerprint = call.request.headers[FINGERPRINT_HEADER]
            val files = call.request.queryParameters["totalFiles"]?.toIntOrNull()
            val rawBytes = call.request.queryParameters["totalBytes"]
            val bytes = rawBytes?.toLongOrNull()
            if (fingerprint == null ||
                !fingerprintPattern.matches(fingerprint) ||
                files == null ||
                files <= 0 ||
                (rawBytes != null && (bytes == null || bytes < 0))
            ) {
                log.warn { "rejected invalid transfer-begin" }
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_transfer_begin"))
                return@post
            }
            val peer = PeerIdentity(fingerprint)
            val receiver = registry?.existingEngine(peer) ?: discoveredDevicesStore?.nameFor(fingerprint)?.let {
                registry?.engineFor(peer)
            }
            val begin = ReceiveEvent.Started(files, bytes, destinations?.currentLocation())
            if (receiver?.handleInbound(begin) == false) {
                log.warn { "Rejected transfer-begin for busy peer $fingerprint" }
                call.respond(HttpStatusCode.Conflict, mapOf("error" to "peer_busy"))
                return@post
            }
            log.info { "transfer-begin from $fingerprint — $files files, $bytes bytes" }
            call.respond(HttpStatusCode.OK)
        }
        post("/transfer-status") {
            val fingerprint = call.request.headers[FINGERPRINT_HEADER]
            val attemptId = call.request.headers[UPLOAD_HEADER]
            val reconnect = (call.request.queryParameters["reconnect"] ?: "false").toBooleanStrictOrNull()
            if (fingerprint == null ||
                !fingerprintPattern.matches(fingerprint) ||
                reconnect == null ||
                (attemptId != null && attemptId.toLongOrNull() == null)
            ) {
                log.warn { "rejected invalid transfer-status" }
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_transfer_status"))
                return@post
            }
            if (reconnect) {
                val ownFingerprint = deviceIdentityStore?.fingerprint()
                if (ownFingerprint == null || call.request.headers[RECEIVER_HEADER] != ownFingerprint) {
                    log.warn { "rejected reconnect addressed to another receiver" }
                    call.respond(HttpStatusCode.NoContent)
                    return@post
                }
                call.response.headers.append(FINGERPRINT_HEADER, ownFingerprint)
            }
            val receiver = registry?.existingEngine(PeerIdentity(fingerprint))
            if (receiver == null) {
                call.respond(HttpStatusCode.NoContent)
                return@post
            }
            val checkpoint = try {
                receiver.checkpoint(reconnect, attemptId?.toLong())
            } catch (_: ReceiverCancelledException) {
                log.info { "receiver cancelled transfer from $fingerprint" }
                call.respond(HttpStatusCode.Conflict, mapOf("error" to "receiver_cancelled"))
                return@post
            }
            if (checkpoint == null) {
                log.warn { "interrupted transfer from $fingerprint" }
                call.respond(HttpStatusCode.RequestTimeout, mapOf("error" to "transfer_expired"))
            } else {
                if (reconnect) call.response.headers.append(OFFSET_HEADER, checkpoint.offset.toString())
                log.debug { "transfer-status from $fingerprint — $checkpoint, reconnect=$reconnect" }
                call.respond(HttpStatusCode.OK, mapOf("received" to checkpoint.received))
            }
        }
        post("/transfer-end") {
            val fingerprint = call.request.headers[FINGERPRINT_HEADER]
            val sent = call.request.queryParameters["sentFiles"]?.toIntOrNull()
            val cancelled = call.request.queryParameters["cancelled"]?.toBooleanStrictOrNull()
            if (fingerprint == null ||
                !fingerprintPattern.matches(fingerprint) ||
                sent == null ||
                sent < 0 ||
                cancelled == null
            ) {
                log.warn { "rejected invalid transfer-end" }
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_transfer_end"))
                return@post
            }
            val receiver = registry?.existingEngine(PeerIdentity(fingerprint))
            if (receiver?.handleInbound(ReceiveEvent.BatchCompleted(sent, cancelled)) == false) {
                call.respond(HttpStatusCode.Conflict, mapOf("error" to "receiver_cancelled"))
                return@post
            }
            log.info { "transfer-end from $fingerprint — $sent files, cancelled=$cancelled" }
            call.respond(HttpStatusCode.OK)
        }
        post("/upload") {
            val fingerprint = call.request.headers[FINGERPRINT_HEADER]
            val attemptId = call.request.headers[UPLOAD_HEADER]
            if (attemptId != null && attemptId.toLongOrNull() == null) {
                log.warn { "rejected invalid upload id" }
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_upload_id"))
                return@post
            }
            if (fingerprint != null && !fingerprintPattern.matches(fingerprint)) {
                log.warn { "rejected invalid upload fingerprint" }
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_fingerprint"))
                return@post
            }
            val rawName = call.request.rawQueryParameters["name"]
            val relativePath = rawName?.let { PathSanitization.sanitizeRelativePath(it) }
            if (relativePath == null) {
                log.info { "rejected upload — invalid_relative_path" }
                call.respond(
                    HttpStatusCode.BadRequest,
                    mapOf("error" to "invalid_relative_path"),
                )
                return@post
            }
            val receiver = fingerprint?.let { registry?.existingEngine(PeerIdentity(it)) }
            val remaining = call.request.contentLength()
            val resume = call.request.headers[RESUME_HEADER]
            val rawOffset = call.request.headers[OFFSET_HEADER]
            val offset = rawOffset?.toLongOrNull() ?: 0L
            if ((resume != null || rawOffset != null) &&
                (
                    resume?.toLongOrNull() == null ||
                        attemptId == null ||
                        offset <= 0L ||
                        (remaining != null && remaining !in 0..Long.MAX_VALUE - offset)
                )
            ) {
                log.warn { "rejected invalid upload resume headers" }
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "invalid_upload_resume"))
                return@post
            }
            val expected = remaining?.plus(offset)
            val start = ReceiveEvent.Progress(relativePath, offset, expected)

            suspend fun upload(attempt: InboundUploads.Attempt?): String {
                var lost = false
                var untracked: StoredUpload? = null
                try {
                    val file = attempt?.resumedFile ?: run {
                        val storage = destinations?.storageFor(attempt?.saveLocation) ?: defaultStorage
                        currentCoroutineContext().ensureActive()
                        val destination = StoredUpload(storage, relativePath)
                        if (attempt != null) attempt.attach(destination) else untracked = destination
                        destination
                    }
                    currentCoroutineContext().ensureActive()
                    return tracker.withActiveTransfer {
                        val body = call.receiveChannel()
                        val started = TimeSource.Monotonic.markNow()
                        var lastReport = 0L
                        val written = try {
                            streamUploadBody(body, onProgress = { bytes ->
                                val elapsed = started.elapsedNow().inWholeMilliseconds
                                if (attempt != null && elapsed - lastReport >= 100) {
                                    lastReport = elapsed
                                    val rate = (bytes * 1000.0 / elapsed).toLong()
                                    attempt.progress(start.copy(receivedBytes = offset + bytes, bytesPerSec = rate))
                                }
                            }) { buffer, length ->
                                if (attempt != null) attempt.append(buffer, length) else file.write(buffer, length)
                            }
                        } catch (e: Exception) {
                            lost = body.closedCause != null
                            throw e
                        }
                        // CIO may close an interrupted body cleanly before Content-Length.
                        lost = body.closedCause != null || (remaining != null && written < remaining)
                        body.closedCause?.let { throw it }
                        if (lost) error("FileServer: incomplete upload — got $written of $remaining bytes")
                        val event = file.completion()
                        if (attempt == null) {
                            file.commit {}
                            untracked = null
                        } else {
                            attempt.commit(event) { file.commit { receiver?.movedToPhotos(event.file) } }
                        }
                        log.info {
                            "received '$relativePath' from $fingerprint — ${event.bytes} bytes, offset=$offset → ${event.savedPath}"
                        }
                        event.savedPath
                    }
                } catch (e: Exception) {
                    if (attempt != null) {
                        val failure = if (lost || e is CancellationException) {
                            ReceiveEvent.ConnectionLost
                        } else {
                            ReceiveEvent.Failed(relativePath, FailureReason.ReceiverWriteFailed(500))
                        }
                        attempt.failed(failure)
                    }
                    throw e
                } finally {
                    untracked?.abort()
                }
            }

            try {
                if (resume != null && receiver == null) throw UploadAborted(receiverCancelled = false)
                val path =
                    receiver?.receiveUpload(start, attemptId?.toLong(), resume?.toLong(), ::upload) ?: upload(null)
                call.respond(HttpStatusCode.OK, mapOf("savedPath" to path))
            } catch (e: UploadAborted) {
                if (e.receiverCancelled) {
                    log.info { "upload cancelled for '$relativePath'" }
                    call.respond(HttpStatusCode.Conflict, mapOf("error" to "receiver_cancelled"))
                } else {
                    log.warn { "upload expired for '$relativePath'" }
                    call.respond(HttpStatusCode.RequestTimeout, mapOf("error" to "transfer_expired"))
                }
            } catch (e: Exception) {
                log.error { "upload failed for '$relativePath' — ${e.message ?: "unknown error"}" }
                try {
                    call.respond(
                        HttpStatusCode.InternalServerError,
                        mapOf("error" to (e.message ?: "upload failed")),
                    )
                } catch (_: Exception) {
                }
            }
        }
    }
}

internal suspend fun streamUploadBody(
    input: ByteReadChannel,
    onProgress: suspend (Long) -> Unit = {},
    write: suspend (buffer: ByteArray, length: Int) -> Unit,
): Long {
    var bytes = 0L
    val buffer = ByteArray(UPLOAD_BUFFER_SIZE)
    while (!input.isClosedForRead) {
        val n = input.readAvailable(buffer, 0, buffer.size)
        if (n <= 0) break
        currentCoroutineContext().ensureActive()
        write(buffer, n)
        bytes += n
        onProgress(bytes)
    }
    return bytes
}
