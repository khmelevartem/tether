package com.tubetoast.tether.transfer

import com.tubetoast.tether.util.IoDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

internal const val MAX_FILE_RESTARTS = 2

class UnreadableSourceException(
    val sourceName: String,
    cause: Throwable? = null,
) : RuntimeException(cause)

class ReceiverWriteFailedException(
    val httpStatus: Int? = null,
    cause: Throwable? = null,
) : RuntimeException(cause)

class ReceiverCancelledException : RuntimeException()

class UploadInterruptedException(
    message: String,
) : RuntimeException(message)

class PeerUnreachableException(
    cause: Throwable? = null,
) : RuntimeException(cause)

/**
 * Drives a single outbound batch to one peer: walks the source list, invokes `sendOne` per
 * file, emits `BatchProgress` updates, returns the final `BatchOutcome`. Owns wire-level
 * concerns within that one batch — per-file cancel, drop-and-reconnect within the
 * reconnection timeout, progress throttling. One instance per batch attempt.
 */
class BatchSender(
    private val sendOne: suspend (FileSource, offset: Long, onProgress: (Long, Long?) -> Unit) -> Unit,
    private val connectionMonitor: ConnectionMonitor,
    private val reconnectionTimeout: Duration = ReconnectionTimeout.DEFAULT,
    private val progressThrottle: Duration = 100.milliseconds,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val dispatcher: CoroutineDispatcher = IoDispatcher.limitedParallelism(1),
    private val tracker: TransferActivityTracker = NoOpTransferActivityTracker,
    private val beginTransfer: suspend (totalFiles: Int, totalBytes: Long?) -> Boolean = { _, _ -> true },
    private val endTransfer: suspend (sentFiles: Int, cancelled: Boolean) -> Unit = { _, _ -> },
) {
    private enum class BatchState {
        Opening,
        Sending,
        NetworkLost,
        SenderCancelled,
        ReceiverCancelled,
        Interrupted,
        EndFailed,
        ;

        val cancelled: Boolean get() = this == SenderCancelled || this == ReceiverCancelled
    }

    private var currentSendJob: Job? = null
    private var currentFileName: String? = null
    private var cancelledGeneration: Long = -1L
    private var currentGeneration: Long = 0L

    suspend fun cancelCurrent(name: String): Boolean = withContext(dispatcher) {
        if (currentFileName != name) return@withContext false
        cancelledGeneration = currentGeneration
        currentSendJob?.cancel()
        true
    }

    suspend fun run(
        sources: List<FileSource>,
        skipPredicate: (FileSource) -> Boolean = { false },
        emit: suspend (BatchProgress) -> Unit,
    ): BatchOutcome {
        if (sources.isEmpty()) return BatchOutcome.AllSent
        // Held across the whole batch, not per file: a per-file hold lets the count drop to 0
        // between files, flickering the iOS foreground banner / Android wake lock off and on.
        return tracker.withActiveTransfer { runBatch(sources, skipPredicate, emit) }
    }

    private suspend fun runBatch(
        sources: List<FileSource>,
        skipPredicate: (FileSource) -> Boolean,
        emit: suspend (BatchProgress) -> Unit,
    ): BatchOutcome = withContext(dispatcher) {
        val perFile: MutableList<PerFileStatus> = sources
            .map { PerFileStatus.Queued(it.name, it.sizeBytes) }
            .toMutableList()
        var sentBytes = 0L
        var state = BatchState.Opening

        try {
            // Cancellation must not race an acknowledged begin and leave it without an end.
            if (withContext(NonCancellable) { beginTransfer(sources.size, sources.totalBytes()) }) {
                state = BatchState.Sending
            }
            ensureActive()
            if (state == BatchState.Opening) {
                val failed = sources.map { PerFileStatus.Failed(it.name, it.sizeBytes, FailureReason.PeerUnreachable) }
                val outcome = BatchOutcome.Failed(TransferErrorReason.PeerUnreachable, 0)
                emit(BatchProgress.Completed(outcome, failed))
                return@withContext outcome
            }
            for ((i, src) in sources.withIndex()) {
                val delivered = try {
                    sendFile(i, sources, sentBytes, perFile, skipPredicate, emit)
                } finally {
                    src.close()
                }
                if (delivered == null) {
                    for (j in i until sources.size) {
                        perFile[j] =
                            PerFileStatus.Failed(sources[j].name, sources[j].sizeBytes, FailureReason.NetworkLost)
                    }
                    state = BatchState.NetworkLost
                    val confirmed = perFile.count { it is PerFileStatus.Done }
                    val outcome = BatchOutcome.Failed(TransferErrorReason.NetworkLost, confirmed)
                    emit(BatchProgress.Completed(outcome, perFile.toList()))
                    return@withContext outcome
                }
                sentBytes += delivered
            }
        } catch (e: Exception) {
            val termination = when (e) {
                is ReceiverCancelledException -> BatchState.ReceiverCancelled
                is UploadInterruptedException -> BatchState.Interrupted
                is CancellationException -> BatchState.SenderCancelled
                else -> throw e
            }
            if (state != BatchState.Sending) return@withContext finishBatch(termination, perFile, emit)
            state = termination
        } finally {
            if (state != BatchState.Opening && state != BatchState.NetworkLost) {
                val sent = perFile.count { it is PerFileStatus.Done }
                try {
                    withContext(NonCancellable) { endTransfer(sent, state == BatchState.SenderCancelled) }
                } catch (_: ReceiverCancelledException) {
                    state = BatchState.ReceiverCancelled
                } catch (_: PeerUnreachableException) {
                    if (!state.cancelled) state = BatchState.EndFailed
                }
            }
        }
        finishBatch(state, perFile, emit)
    }

    /** Returns the committed byte count for this file, or null if the whole batch lost its connection. */
    private suspend fun sendFile(
        i: Int,
        sources: List<FileSource>,
        sentBytes: Long,
        perFile: MutableList<PerFileStatus>,
        skipPredicate: (FileSource) -> Boolean,
        emit: suspend (BatchProgress) -> Unit,
    ): Long? {
        val src = sources[i]
        var offset = 0L
        repeat(MAX_FILE_RESTARTS + 1) {
            if (skipPredicate(src)) {
                perFile[i] = PerFileStatus.Failed(
                    src.name,
                    src.sizeBytes,
                    FailureReason.CancelledByUser,
                    cancelledByUser = true,
                )
                return 0L
            }

            perFile[i] = PerFileStatus.InProgress(src.name, src.sizeBytes, offset)

            val rate = BytesPerSecondMovingAverage(timeSource = timeSource)
            var bytesDone = offset
            var dropDetected = false
            // Sources that materialize on read (iOS photos) show a "preparing" phase until the
            // first byte flows, so the export gap is not mistaken for a stalled transfer.
            var preparing = src.materializesLazily && offset == 0L
            var lastSending: BatchProgress.Sending =
                buildSending(i, sources, sentBytes + bytesDone, null, perFile, preparing)
            emit(lastSending)

            val fileGeneration: Long = ++currentGeneration
            currentFileName = src.name
            var capturedSendJob: Job? = null
            val perFileFailure: FailureReason? = try {
                coroutineScope {
                    val sendJob = launch {
                        sendOne(src, offset) { done, _ ->
                            preparing = false
                            bytesDone = done
                            rate.record(bytesDone - offset)
                            perFile[i] = PerFileStatus.InProgress(src.name, src.sizeBytes, bytesDone)
                        }
                    }
                    capturedSendJob = sendJob
                    currentSendJob = sendJob
                    val progressJob = launch {
                        while (true) {
                            delay(progressThrottle)
                            ensureActive()
                            val st =
                                buildSending(i, sources, sentBytes + bytesDone, rate.valueOrNull(), perFile, preparing)
                            lastSending = st
                            emit(st)
                        }
                    }
                    val dropJob = launch {
                        connectionMonitor.drops.collect {
                            dropDetected = true
                            sendJob.cancel()
                        }
                    }
                    sendJob.join()
                    progressJob.cancel()
                    dropJob.cancel()
                }
                val wasCancelled = cancelledGeneration == fileGeneration && capturedSendJob?.isCancelled == true
                if (wasCancelled) FailureReason.CancelledByUser else null
            } catch (e: UnreadableSourceException) {
                FailureReason.Unreadable(e.sourceName)
            } catch (e: ReceiverWriteFailedException) {
                FailureReason.ReceiverWriteFailed(e.httpStatus)
            } catch (e: PeerUnreachableException) {
                FailureReason.PeerUnreachable
            } catch (_: UploadInterruptedException) {
                dropDetected = true
                null
            } finally {
                currentSendJob = null
                currentFileName = null
            }

            if (perFileFailure != null) {
                val cancelledByUser = perFileFailure is FailureReason.CancelledByUser
                perFile[i] = PerFileStatus.Failed(src.name, src.sizeBytes, perFileFailure, cancelledByUser)
                return 0L
            }

            if (dropDetected) {
                val confirmed = perFile.count { it is PerFileStatus.Done }
                val checkpoint = reconnect(confirmed, lastSending, emit)
                if (checkpoint?.received == confirmed &&
                    checkpoint.offset in offset..minOf(bytesDone, src.sizeBytes ?: Long.MAX_VALUE)
                ) {
                    offset = checkpoint.offset
                    return@repeat
                }
                // If the response alone was lost, the receiver already has this file.
                if (checkpoint?.received != confirmed + 1 || checkpoint.offset != 0L) {
                    return null
                }
            }

            (src as? ConfirmableFileSource)?.confirmDelivered()
            perFile[i] = PerFileStatus.Done(src.name, src.sizeBytes)
            return bytesDone
        }
        return null
    }

    private suspend fun reconnect(
        confirmed: Int,
        snapshot: BatchProgress.Sending,
        emit: suspend (BatchProgress) -> Unit,
    ): TransferCheckpoint? = withTimeoutOrNull(reconnectionTimeout) {
        val seconds = reconnectionTimeout.inWholeSeconds.toInt().coerceAtLeast(1)
        emit(BatchProgress.Reconnecting(seconds, snapshot))
        val countdown = launch {
            for (remaining in seconds - 1 downTo 1) {
                delay(1.seconds)
                emit(BatchProgress.Reconnecting(remaining, snapshot))
            }
        }
        try {
            connectionMonitor.awaitReconnect(confirmed)
        } finally {
            countdown.cancel()
        }
    }

    private fun buildSending(
        index: Int,
        sources: List<FileSource>,
        sentBytes: Long,
        bytesPerSec: Long?,
        perFile: List<PerFileStatus>,
        preparing: Boolean,
    ): BatchProgress.Sending = BatchProgress.Sending(
        currentFile = sources[index].name,
        currentIndex = index,
        totalFiles = sources.size,
        sentBytes = sentBytes,
        totalBytes = sources.totalBytes(),
        bytesPerSec = bytesPerSec,
        skippedCount = perFile.count { it is PerFileStatus.Failed },
        perFile = perFile.toList(),
        preparing = preparing,
    )

    // A lazily materialized source may only learn its size while sending.
    private fun List<FileSource>.totalBytes(): Long? = sumOf { it.sizeBytes ?: return null }

    private suspend fun finishBatch(
        state: BatchState,
        perFile: MutableList<PerFileStatus>,
        emit: suspend (BatchProgress) -> Unit,
    ): BatchOutcome {
        val remaining = mutableListOf<String>()
        if (state != BatchState.Sending) {
            val reason = if (state.cancelled) FailureReason.TransferCancelled else FailureReason.PeerUnreachable
            for ((index, file) in perFile.withIndex()) {
                if (file is PerFileStatus.Queued || file is PerFileStatus.InProgress) {
                    remaining.add(file.name)
                    perFile[index] = PerFileStatus.Failed(file.name, file.size, reason)
                }
            }
        }
        val doneCount = perFile.count { it is PerFileStatus.Done }
        val failed = perFile.filterIsInstance<PerFileStatus.Failed>()
        val outcome = when {
            state.cancelled -> BatchOutcome.Cancelled(doneCount, remaining)
            state == BatchState.EndFailed -> BatchOutcome.Failed(TransferErrorReason.PeerUnreachable, doneCount)
            failed.isEmpty() -> BatchOutcome.AllSent
            doneCount == 0 && failed.any { !it.cancelledByUser } -> BatchOutcome.Failed(failed.dominantErrorReason(), 0)
            else -> BatchOutcome.PartialSent(failed.map { it.name })
        }
        emit(BatchProgress.Completed(outcome, perFile.toList()))
        return outcome
    }

    private fun List<PerFileStatus.Failed>.dominantErrorReason(): TransferErrorReason = when {
        all { it.reason is FailureReason.ReceiverWriteFailed } -> TransferErrorReason.ReceiverWriteFailed
        all { it.reason is FailureReason.PeerUnreachable } -> TransferErrorReason.PeerUnreachable
        else -> TransferErrorReason.AllFilesFailed
    }
}

private class BytesPerSecondMovingAverage(
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private val smoothing = 0.3
    private var current: Double? = null
    private var lastBytes: Long = 0L
    private var lastMark = timeSource.markNow()

    fun record(bytesNow: Long) {
        val elapsed = lastMark.elapsedNow()
        if (elapsed.inWholeMilliseconds <= 0) return
        val elapsedSec = elapsed.toDouble(DurationUnit.SECONDS).coerceAtLeast(0.001)
        val sample = (bytesNow - lastBytes).toDouble() / elapsedSec
        current = current?.let { it * (1 - smoothing) + sample * smoothing } ?: sample
        lastBytes = bytesNow
        lastMark = timeSource.markNow()
    }

    fun valueOrNull(): Long? = current?.toLong()
}
