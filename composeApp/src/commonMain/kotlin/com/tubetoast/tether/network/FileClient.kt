package com.tubetoast.tether.network

import com.tubetoast.tether.protocol.Device
import com.tubetoast.tether.protocol.PeerAnnouncement
import com.tubetoast.tether.protocol.SendResult
import com.tubetoast.tether.transfer.ReceiverCancelledException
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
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

    suspend fun send(
        device: Device,
        channel: ByteReadChannel,
        fileName: String,
        totalBytes: Long? = null,
        onProgress: ((bytesTransferred: Long, totalBytes: Long?) -> Unit)? = null,
    ): SendResult {
        log.info { "sending '$fileName'${totalBytes?.let { " ($it bytes)" } ?: ""} → ${device.host}:${device.port}" }
        return try {
            sendInternal(device, channel, fileName, totalBytes, onProgress)
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            SendResult.Failure(e.message ?: e::class.simpleName ?: "unknown error", interrupted = true)
        }
    }

    override fun close() {
        client.close()
    }

    private suspend fun sendInternal(
        device: Device,
        channel: ByteReadChannel,
        fileName: String,
        totalBytes: Long?,
        onProgress: ((Long, Long?) -> Unit)?,
    ): SendResult = coroutineScope {
        val bytesSent = MutableStateFlow(0L)
        val pipe = ByteChannel(autoFlush = true)
        val watchdog = launch {
            var lastBytesSent = 0L
            var stallTicks = 0
            val timeoutTicks = noProgressTimeout.inWholeSeconds.coerceAtLeast(1)
            while (true) {
                delay(1.seconds)
                val currentBytesSent = bytesSent.value
                if (currentBytesSent != lastBytesSent) {
                    lastBytesSent = currentBytesSent
                    stallTicks = 0
                } else if (lastBytesSent > 0L) {
                    stallTicks++
                    if (stallTicks >= timeoutTicks) {
                        error("no upload progress for $noProgressTimeout")
                    }
                }
            }
        }
        val copyJob = launch {
            try {
                copyWithProgress(channel, pipe, totalBytes) { sent, total ->
                    bytesSent.value = sent
                    onProgress?.invoke(sent, total)
                }
            } finally {
                watchdog.cancel()
            }
        }
        val result = doSend(device, pipe, fileName, totalBytes)
        copyJob.cancel()
        result
    }

    private suspend fun doSend(
        device: Device,
        channel: ByteReadChannel,
        fileName: String,
        totalBytes: Long?,
    ): SendResult = try {
        val response = client.post("${device.baseUrl()}/upload") {
            senderFingerprint?.let { header(FINGERPRINT_HEADER, it) }
            url.encodedParameters.append("name", fileName.encodeURLQueryComponent(encodeFull = true))
            setBody(channel.asOctetStreamContent(totalBytes))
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
                interrupted = response.status == HttpStatusCode.RequestTimeout,
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.error { e withMessage "doSend failed for '$fileName' → ${device.host}:${device.port}" }
        SendResult.Failure(e.message ?: "unknown error", interrupted = true)
    }
}

private val DEFAULT_NO_PROGRESS_TIMEOUT: Duration = 60.seconds
private val DEFAULT_HEALTH_TIMEOUT: Duration = 2.seconds

private fun ByteReadChannel.asOctetStreamContent(totalBytes: Long?): OutgoingContent =
    object : OutgoingContent.ReadChannelContent() {
        override val contentType: ContentType = ContentType.Application.OctetStream
        override val contentLength: Long? = totalBytes

        override fun readFrom(): ByteReadChannel = this@asOctetStreamContent
    }

private fun Device.baseUrl(): String = "http://$host:$port"

private const val COPY_BUFFER_SIZE = 8 * 1024

private suspend fun copyWithProgress(
    source: ByteReadChannel,
    destination: ByteChannel,
    totalBytes: Long?,
    onProgress: (Long, Long?) -> Unit,
) {
    val buffer = ByteArray(COPY_BUFFER_SIZE)
    var transferred = 0L
    var cause: Throwable? = null
    try {
        while (!source.isClosedForRead) {
            val bytesRead = source.readAvailable(buffer)
            if (bytesRead > 0) {
                destination.writeFully(buffer, 0, bytesRead)
                transferred += bytesRead
                onProgress(transferred, totalBytes)
            }
        }
        cause = source.closedCause
    } catch (e: CancellationException) {
        cause = e
        throw e
    } catch (e: Throwable) {
        cause = e
    } finally {
        if (cause != null) destination.cancel(cause) else destination.close()
    }
}
