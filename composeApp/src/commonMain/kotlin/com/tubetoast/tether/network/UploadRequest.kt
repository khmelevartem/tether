package com.tubetoast.tether.network

import com.tubetoast.tether.transfer.FailureReason
import com.tubetoast.tether.transfer.InboundFile
import com.tubetoast.tether.transfer.InboundUploads
import com.tubetoast.tether.transfer.PerFileStatus
import com.tubetoast.tether.transfer.ReceiveEvent
import com.tubetoast.tether.transfer.TransferActivityTracker
import com.tubetoast.tether.transfer.UploadInterruptedException
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentLength
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.info
import ru.pocketbyte.kydra.log.warn
import ru.pocketbyte.kydra.log.wrapper.withTag
import kotlin.time.TimeSource

internal class UploadRequest private constructor(
    private val call: ApplicationCall,
    val fingerprint: String?,
    val attemptId: Long?,
    val resumeFrom: Long?,
    val start: ReceiveEvent.Progress,
) {
    suspend fun store(
        attempt: InboundUploads.Attempt?,
        defaultStorage: UploadStorage,
        destinations: UploadDestinations?,
        tracker: TransferActivityTracker,
        onMovedToPhotos: suspend (PerFileStatus.Done) -> Unit,
    ): String {
        var untracked: StoredUpload? = null
        try {
            val file = attempt?.resumedFile ?: run {
                val storage = destinations?.storageFor(attempt?.saveLocation) ?: defaultStorage
                currentCoroutineContext().ensureActive()
                val destination = StoredUpload(storage, start.name)
                if (attempt != null) attempt.attach(destination) else untracked = destination
                destination
            }
            currentCoroutineContext().ensureActive()
            return tracker.withActiveTransfer {
                streamTo(file, attempt)
                val event = file.completion()
                if (attempt == null) {
                    file.commit {}
                    untracked = null
                } else {
                    attempt.commit(event) { file.commit { onMovedToPhotos(event.file) } }
                }
                log.info {
                    "received '${start.name}' from $fingerprint — ${event.bytes} bytes, " +
                        "offset=${start.receivedBytes} → ${event.savedPath}"
                }
                event.savedPath
            }
        } catch (e: Exception) {
            val failure = if (e is UploadInterruptedException || e is CancellationException) {
                ReceiveEvent.ConnectionLost
            } else {
                ReceiveEvent.Failed(start.name, FailureReason.ReceiverWriteFailed(500))
            }
            attempt?.failed(failure)
            throw e
        } finally {
            untracked?.abort()
        }
    }

    private suspend fun streamTo(file: InboundFile, attempt: InboundUploads.Attempt?) {
        val body = call.receiveChannel()
        val started = TimeSource.Monotonic.markNow()
        var lastReport = 0L
        val written = try {
            streamBody(body, onProgress = { bytes ->
                val elapsed = started.elapsedNow().inWholeMilliseconds
                if (attempt != null && elapsed - lastReport >= 100) {
                    lastReport = elapsed
                    val rate = (bytes * 1000.0 / elapsed).toLong()
                    attempt.progress(start.copy(receivedBytes = start.receivedBytes + bytes, bytesPerSec = rate))
                }
            }) { buffer, length ->
                if (attempt != null) attempt.append(buffer, length) else file.write(buffer, length)
            }
        } catch (e: Exception) {
            if (e is CancellationException || body.closedCause == null) throw e
            throw UploadInterruptedException(e.message ?: "Upload interrupted")
        }
        // CIO may close an interrupted body cleanly before Content-Length.
        val remaining = start.totalBytes?.minus(start.receivedBytes)
        body.closedCause?.let { cause ->
            if (cause is CancellationException) throw cause
            throw UploadInterruptedException(cause.message ?: "Upload interrupted")
        }
        if (remaining != null && written < remaining) {
            throw UploadInterruptedException("FileServer: incomplete upload — got $written of $remaining bytes")
        }
    }

    companion object {
        private val log = KydraLog.withTag(default = "UploadRequest")
        private const val UPLOAD_BUFFER_SIZE = 64 * 1024

        suspend fun parse(call: ApplicationCall): UploadRequest? {
            suspend fun reject(error: String): UploadRequest? {
                log.warn { "rejected upload — $error" }
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to error))
                return null
            }

            val headers = call.request.headers
            val attemptId = headers[UPLOAD_HEADER]?.let { it.toLongOrNull() ?: return reject("invalid_upload_id") }
            val fingerprint = headers[FINGERPRINT_HEADER]
            if (fingerprint != null && !fingerprintPattern.matches(fingerprint)) return reject("invalid_fingerprint")
            val name = call.request.rawQueryParameters["name"]?.let { PathSanitization.sanitizeRelativePath(it) }
                ?: return reject("invalid_relative_path")
            val remaining = call.request.contentLength()
            val resume = headers[RESUME_HEADER]
            val rawOffset = headers[OFFSET_HEADER]
            val offset = rawOffset?.toLongOrNull() ?: 0L
            val resumeFrom = resume?.toLongOrNull()
            if (resume != null || rawOffset != null) {
                if (resumeFrom == null ||
                    attemptId == null ||
                    offset <= 0L ||
                    (remaining != null && remaining !in 0..Long.MAX_VALUE - offset)
                ) {
                    return reject("invalid_upload_resume")
                }
            }
            val start = ReceiveEvent.Progress(name, offset, remaining?.plus(offset))
            return UploadRequest(call, fingerprint, attemptId, resumeFrom, start)
        }

        internal suspend fun streamBody(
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
    }
}
