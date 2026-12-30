package com.tubetoast.tether.network

import com.tubetoast.tether.protocol.Device
import com.tubetoast.tether.protocol.PeerAnnouncement
import com.tubetoast.tether.protocol.SendResult
import com.tubetoast.tether.transfer.PeerUnreachableException
import com.tubetoast.tether.transfer.ReceiverCancelledException
import com.tubetoast.tether.transfer.TransferCheckpoint
import com.tubetoast.tether.transfer.UnreadableSourceException
import com.tubetoast.tether.transfer.UploadInterruptedException
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.http.encodeURLQueryComponent
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.core.Closeable
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.debug
import ru.pocketbyte.kydra.log.error
import ru.pocketbyte.kydra.log.info
import ru.pocketbyte.kydra.log.warn
import ru.pocketbyte.kydra.log.withMessage
import ru.pocketbyte.kydra.log.wrapper.withTag
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val log = KydraLog.withTag(default = "FileClient")

open class FileClient(
    private val client: HttpClient,
    private val noProgressTimeout: Duration = DEFAULT_NO_PROGRESS_TIMEOUT,
    private val healthTimeout: Duration = DEFAULT_HEALTH_TIMEOUT,
    private val senderFingerprint: String? = null,
) : Closeable {
    companion object {
        fun default(senderFingerprint: String? = null): FileClient = FileClient(
            senderFingerprint = senderFingerprint,
            client = HttpClient(CIO) {
                install(ContentNegotiation) { json() }
                install(HttpTimeout) {
                    requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                    socketTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                }
            },
        )
    }

    open suspend fun sendHello(target: Device, ownInfo: PeerAnnouncement): Boolean = try {
        val response = client.post("${target.baseUrl()}/hello") {
            contentType(ContentType.Application.Json)
            setBody(ownInfo)
        }
        val ok = response.status.isSuccess()
        if (ok) log.debug { "hello sent → ${target.host}:${target.port}" }
        ok
    } catch (e: Exception) {
        log.warn { "hello failed → ${target.host}:${target.port} — ${e.message}" }
        false
    }

    open suspend fun checkHealth(device: Device): Boolean = try {
        log.debug { "health probe → ${device.host}:${device.port}" }
        val response = client.get("${device.baseUrl()}/health") {
            timeout { requestTimeoutMillis = healthTimeout.inWholeMilliseconds }
        }
        val ok = response.status == HttpStatusCode.OK
        log.debug { "health probe ${if (ok) "OK" else "status ${response.status}"} → ${device.host}:${device.port}" }
        ok
    } catch (e: Exception) {
        log.warn { "health probe failed → ${device.host}:${device.port} — ${e.message}" }
        false
    }

    suspend fun beginTransfer(device: Device, totalFiles: Int, totalBytes: Long?): Boolean =
        sendFrame(device, "transfer-begin") {
            parameter("totalFiles", totalFiles)
            if (totalBytes != null) parameter("totalBytes", totalBytes)
        }

    suspend fun endTransfer(device: Device, sentFiles: Int, cancelled: Boolean): Boolean =
        sendFrame(device, "transfer-end") {
            parameter("sentFiles", sentFiles)
            parameter("cancelled", cancelled)
        }

    internal suspend fun transferStatus(
        device: Device,
        reconnect: Boolean,
        attemptId: Long? = null,
    ): TransferCheckpoint? = try {
        val response = client.post("${device.baseUrl()}/transfer-status") {
            timeout { requestTimeoutMillis = healthTimeout.inWholeMilliseconds }
            header(FINGERPRINT_HEADER, requireNotNull(senderFingerprint))
            attemptId?.let { header(UPLOAD_HEADER, it) }
            if (reconnect) {
                parameter("reconnect", true)
                header(RECEIVER_HEADER, requireNotNull(device.fingerprint))
            }
        }
        log.debug { "transfer-status ${response.status} → ${device.host}:${device.port}" }
        if (reconnect && response.headers[FINGERPRINT_HEADER] != device.fingerprint) {
            log.warn { "reconnect identity mismatch → ${device.host}:${device.port}" }
            null
        } else {
            when (response.status) {
                HttpStatusCode.OK -> {
                    val count = response.body<Map<String, Int>>().getValue("received")
                    val rawOffset = response.headers[OFFSET_HEADER]
                    val offset = if (reconnect) rawOffset?.toLong() ?: 0L else 0L
                    require(count >= 0 && offset >= 0)
                    val activeBytes = rawOffset?.toLongOrNull()?.takeIf { !reconnect && it >= 0L }
                    TransferCheckpoint(count, offset, activeBytes)
                }
                HttpStatusCode.NoContent -> null
                HttpStatusCode.Conflict -> throw ReceiverCancelledException()
                HttpStatusCode.RequestTimeout -> throw UploadInterruptedException("Transfer expired")
                else -> error("Unexpected transfer status ${response.status}")
            }
        }
    } catch (e: ReceiverCancelledException) {
        throw e
    } catch (e: UploadInterruptedException) {
        throw e
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        log.warn { "transfer-status failed → ${device.host}:${device.port} — ${e.message}" }
        if (reconnect) null else throw PeerUnreachableException(e)
    }

    private suspend fun sendFrame(
        device: Device,
        path: String,
        parameters: HttpRequestBuilder.() -> Unit,
    ): Boolean = try {
        val response = client.post("${device.baseUrl()}/$path") {
            timeout { requestTimeoutMillis = healthTimeout.inWholeMilliseconds }
            header(FINGERPRINT_HEADER, requireNotNull(senderFingerprint))
            parameters()
        }
        if (response.status == HttpStatusCode.Conflict && path == "transfer-end") {
            throw ReceiverCancelledException()
        }
        if (response.status.isSuccess()) {
            log.info { "$path sent → ${device.host}:${device.port}" }
            true
        } else {
            log.warn { "$path rejected → ${device.host}:${device.port} — ${response.status}" }
            false
        }
    } catch (e: ReceiverCancelledException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn { "$path failed → ${device.host}:${device.port} — ${e.message}" }
        false
    }

    data class Upload(
        val id: Long,
        val offset: Long,
        val previousId: Long?,
    )

    suspend fun send(
        device: Device,
        channel: ByteReadChannel,
        fileName: String,
        totalBytes: Long? = null,
        upload: Upload? = null,
        onTrackedProgress: ((copiedBytes: Long, receiverBytes: Long?) -> Unit)? = null,
        onProgress: ((bytesTransferred: Long, totalBytes: Long?) -> Unit)? = null,
    ): SendResult {
        val offset = upload?.offset ?: 0L
        val remaining = totalBytes?.minus(offset)
        log.info {
            "sending '$fileName' from byte $offset (${remaining ?: "unknown"} remaining) → ${device.host}:${device.port}"
        }
        return try {
            sendWithWatchdog(device, channel, fileName, remaining, upload, onTrackedProgress) { sent ->
                onProgress?.invoke(offset + sent, totalBytes)
            }
        } catch (_: ReceiverCancelledException) {
            log.info { "receiver cancelled '$fileName' → ${device.host}:${device.port}" }
            SendResult.ReceiverCancelled
        } catch (e: UnreadableSourceException) {
            log.warn { "could not read '$fileName' — ${e.message}" }
            SendResult.Failure(e.message ?: "unreadable source", SendResult.Failure.Kind.Unreadable)
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            SendResult.Failure(
                e.message ?: e::class.simpleName ?: "unknown error",
                kind = SendResult.Failure.Kind.Interrupted,
            )
        } finally {
            channel.cancel(null)
        }
    }

    override fun close() {
        client.close()
    }

    private suspend fun sendWithWatchdog(
        device: Device,
        channel: ByteReadChannel,
        fileName: String,
        remainingBytes: Long?,
        upload: Upload?,
        onTrackedProgress: ((copiedBytes: Long, receiverBytes: Long?) -> Unit)?,
        onProgress: (Long) -> Unit,
    ): SendResult = coroutineScope {
        val offset = upload?.offset ?: 0L
        val progressLock = Mutex()
        var copiedBytes = offset
        var receiverBytes = offset.takeIf { senderFingerprint != null && upload != null }
        var hasReceiverProgress = false
        val pipe = ByteChannel(autoFlush = true)
        val watchdog = launch {
            var lastCopiedBytes = offset
            var lastReceiverBytes = offset
            var stallTicks = 0
            var tracked = senderFingerprint != null
            val timeoutTicks = noProgressTimeout.inWholeSeconds.coerceAtLeast(1)
            while (true) {
                delay(1.seconds)
                // CIO may keep streaming the body before reading an early HTTP rejection.
                if (tracked) {
                    try {
                        val status = transferStatus(device, reconnect = false, attemptId = upload?.id)
                        tracked = status != null
                        progressLock.withLock {
                            val previous = receiverBytes
                            val sample = status?.activeBytes
                            if (sample != null && sample in offset..copiedBytes) {
                                hasReceiverProgress = true
                                receiverBytes = maxOf(receiverBytes ?: offset, sample)
                            } else if (sample == null && !hasReceiverProgress) {
                                receiverBytes = null
                            }
                            if (receiverBytes != previous) {
                                onTrackedProgress?.invoke(copiedBytes, receiverBytes)
                            }
                        }
                    } catch (_: PeerUnreachableException) {
                        if (progressLock.withLock { copiedBytes == lastCopiedBytes }) {
                            throw UploadInterruptedException("Receiver unreachable")
                        }
                    }
                }
                progressLock.withLock {
                    if (copiedBytes != lastCopiedBytes || (receiverBytes ?: offset) > lastReceiverBytes) {
                        lastCopiedBytes = copiedBytes
                        lastReceiverBytes = receiverBytes ?: offset
                        stallTicks = 0
                    } else if (lastCopiedBytes > offset) {
                        stallTicks++
                        if (stallTicks >= timeoutTicks) error("no upload progress for $noProgressTimeout")
                    }
                }
            }
        }
        val copyJob = launch {
            copyWithProgress(channel, pipe, fileName, remainingBytes) { sent ->
                // A reconnect can confirm this write even when cancellation races its publication.
                if (!progressLock.tryLock()) {
                    withContext(NonCancellable) { progressLock.lock() }
                }
                try {
                    copiedBytes = offset + sent
                    onTrackedProgress?.invoke(copiedBytes, receiverBytes)
                } finally {
                    progressLock.unlock()
                }
                onProgress(sent)
            }
        }
        try {
            postUpload(device, pipe, fileName, remainingBytes, upload)
        } finally {
            copyJob.cancel()
            watchdog.cancel()
        }
    }

    private suspend fun postUpload(
        device: Device,
        channel: ByteReadChannel,
        fileName: String,
        remainingBytes: Long?,
        upload: Upload?,
    ): SendResult = try {
        val response = client.post("${device.baseUrl()}/upload") {
            senderFingerprint?.let { header(FINGERPRINT_HEADER, it) }
            if (upload != null) {
                header(UPLOAD_HEADER, upload.id)
                if (upload.offset > 0) {
                    header(RESUME_HEADER, requireNotNull(upload.previousId))
                    header(OFFSET_HEADER, upload.offset)
                }
            }
            url.encodedParameters.append("name", fileName.encodeURLQueryComponent(encodeFull = true))
            setBody(channel.asOctetStreamContent(remainingBytes))
        }
        log.debug { "response status ${response.status} for '$fileName' → ${device.host}:${device.port}" }
        if (response.status == HttpStatusCode.OK) {
            val body = response.body<Map<String, String>>()
            SendResult.Success(body["savedPath"] ?: "")
        } else if (response.status == HttpStatusCode.Conflict) {
            SendResult.ReceiverCancelled
        } else {
            val body = response.body<Map<String, String>>()
            SendResult.Failure(
                body["error"] ?: response.status.description,
                if (response.status == HttpStatusCode.RequestTimeout) {
                    SendResult.Failure.Kind.Interrupted
                } else {
                    SendResult.Failure.Kind.Rejected
                },
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        log.error { e withMessage "postUpload failed for '$fileName' → ${device.host}:${device.port}" }
        SendResult.Failure(e.message ?: "unknown error", kind = SendResult.Failure.Kind.Interrupted)
    }
}

private val DEFAULT_NO_PROGRESS_TIMEOUT: Duration = 60.seconds
private val DEFAULT_HEALTH_TIMEOUT: Duration = 2.seconds

private fun ByteReadChannel.asOctetStreamContent(remainingBytes: Long?): OutgoingContent =
    object : OutgoingContent.ReadChannelContent() {
        override val contentType: ContentType = ContentType.Application.OctetStream
        override val contentLength: Long? = remainingBytes

        override fun readFrom(): ByteReadChannel = this@asOctetStreamContent
    }

private fun Device.baseUrl(): String = "http://$host:$port"

private const val COPY_BUFFER_SIZE = 8 * 1024

private suspend fun copyWithProgress(
    source: ByteReadChannel,
    destination: ByteChannel,
    fileName: String,
    remainingBytes: Long?,
    onProgress: suspend (Long) -> Unit,
) {
    val buffer = ByteArray(COPY_BUFFER_SIZE)
    var transferred = 0L
    var cause: Throwable? = null
    try {
        while (!source.isClosedForRead) {
            val bytesRead = try {
                source.readAvailable(buffer)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                throw UnreadableSourceException(fileName, e)
            }
            if (bytesRead > 0) {
                destination.writeFully(buffer, 0, bytesRead)
                transferred += bytesRead
                onProgress(transferred)
            }
        }
        source.closedCause?.let { throw UnreadableSourceException(fileName, it) }
        if (remainingBytes != null && transferred < remainingBytes) throw UnreadableSourceException(fileName)
    } catch (e: Throwable) {
        cause = e
        if (e is CancellationException || e is UnreadableSourceException) throw e
    } finally {
        if (cause != null) destination.cancel(cause) else destination.close()
    }
}
