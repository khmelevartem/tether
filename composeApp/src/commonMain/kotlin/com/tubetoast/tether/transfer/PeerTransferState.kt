package com.tubetoast.tether.transfer

import kotlin.time.Duration

sealed interface PeerTransferState {
    data object Idle : PeerTransferState

    sealed class ActiveOutbound : PeerTransferState {
        abstract val totalFiles: Int
        abstract val totalBytes: Long?
        abstract val perFile: List<PerFileStatus>

        internal fun cancelled(): Cancelled {
            val rows = perFile.map { entry ->
                if (entry is PerFileStatus.Done) {
                    entry
                } else {
                    PerFileStatus.Failed(entry.name, entry.size, FailureReason.TransferCancelled)
                }
            }
            val sent = rows.count { it is PerFileStatus.Done }
            val remaining = rows.filter { it !is PerFileStatus.Done }.map { it.name }
            return Cancelled(sent = sent, remaining = remaining, perFile = rows)
        }

        /** Outbound transfer reserved by the engine; per-byte progress is not yet available. */
        data class Claimed(
            override val totalFiles: Int,
            override val totalBytes: Long?,
            override val perFile: List<PerFileStatus>,
        ) : ActiveOutbound()

        /** The current file is still materializing (e.g. exporting a photo); no bytes flow yet. */
        data class Preparing(
            val currentFile: String,
            val currentIndex: Int,
            override val totalFiles: Int,
            val sentBytes: Long,
            override val totalBytes: Long?,
            val skippedCount: Int,
            override val perFile: List<PerFileStatus>,
        ) : ActiveOutbound()

        data class Sending(
            val currentFile: String,
            val currentIndex: Int,
            override val totalFiles: Int,
            val sentBytes: Long,
            override val totalBytes: Long?,
            val bytesPerSec: Long?,
            val skippedCount: Int,
            override val perFile: List<PerFileStatus>,
        ) : ActiveOutbound()
    }

    data class ActiveInbound(
        val currentFile: String,
        val currentIndex: Int,
        val totalFiles: Int,
        val receivedBytes: Long,
        val totalBytes: Long?,
        val bytesPerSec: Long?,
        val perFile: List<PerFileStatus>,
        val saveLocation: String? = null,
    ) : PeerTransferState {
        internal fun receive(event: ReceiveEvent, reconnectionTimeout: Duration): PeerTransferState {
            val pending = perFile.lastOrNull() as? PerFileStatus.InProgress
            val finished = if (pending == null) perFile else perFile.dropLast(1)
            val completedBytes = receivedBytes - (pending?.bytesDone ?: 0L)

            fun interruptedRows(reason: FailureReason) = if (pending == null) {
                finished
            } else {
                finished + PerFileStatus.Failed(pending.name, pending.size, reason)
            }

            return when (event) {
                is ReceiveEvent.Started, is ReceiveEvent.MovedToPhotos -> this
                is ReceiveEvent.Progress -> copy(
                    currentFile = event.name,
                    currentIndex = finished.size.coerceAtMost(totalFiles - 1),
                    receivedBytes = completedBytes + event.receivedBytes,
                    bytesPerSec = event.bytesPerSec,
                    perFile = finished + PerFileStatus.InProgress(event.name, event.totalBytes, event.receivedBytes),
                )
                is ReceiveEvent.FileCompleted -> copy(
                    currentIndex = (finished.size + 1).coerceAtMost(totalFiles - 1),
                    receivedBytes = completedBytes + event.bytes,
                    perFile = finished + event.file,
                )
                ReceiveEvent.ReceiverCancelled -> Received(
                    received = finished.count { it is PerFileStatus.Done },
                    total = totalFiles,
                    perFile = interruptedRows(FailureReason.TransferCancelled),
                    partialReason = PartialOutcome.ReceiverCancelled,
                )
                is ReceiveEvent.BatchCompleted -> {
                    val received = minOf(totalFiles, finished.count { it is PerFileStatus.Done })
                    val missing = totalFiles - received
                    val reason = when {
                        event.senderCancelled -> PartialOutcome.SenderCancelled
                        event.received != received -> PartialOutcome.ConnectionLost
                        missing <= 0 -> null
                        finished.any { it is PerFileStatus.Failed && it.cancelledByUser } ->
                            PartialOutcome.ReceiverCancelled
                        finished.any { it is PerFileStatus.Failed && it.reason is FailureReason.ReceiverWriteFailed } ->
                            PartialOutcome.ReceiverWriteFailed
                        else -> PartialOutcome.FilesUnreadable(missing)
                    }
                    val rows = if (event.senderCancelled) interruptedRows(FailureReason.TransferCancelled) else finished
                    Received(received, totalFiles, rows, reason)
                }
                is ReceiveEvent.Failed -> copy(
                    receivedBytes = completedBytes,
                    perFile = finished + PerFileStatus.Failed(event.file, pending?.size, event.reason),
                )
                ReceiveEvent.ConnectionLost -> Reconnecting(
                    direction = Direction.Inbound,
                    remainingSeconds = reconnectionTimeout.inWholeSeconds.toInt().coerceAtLeast(1),
                    snapshotBeforeDrop = this,
                )
                ReceiveEvent.ReceiverSuspended, ReceiveEvent.TimedOut -> {
                    val (reason, failed) = if (event == ReceiveEvent.ReceiverSuspended) {
                        TransferErrorReason.ReceiverSuspended to FailureReason.ReceiverSuspended
                    } else {
                        TransferErrorReason.NetworkLost to FailureReason.NetworkLost
                    }
                    PeerTransferState.Error(
                        reason = reason,
                        direction = Direction.Inbound,
                        sent = finished.count { it is PerFileStatus.Done },
                        perFile = interruptedRows(failed),
                    )
                }
            }
        }
    }

    data class Reconnecting(
        val direction: Direction,
        val remainingSeconds: Int,
        val snapshotBeforeDrop: PeerTransferState,
    ) : PeerTransferState

    data class Sent(
        val sent: Int,
        val total: Int,
        val perFile: List<PerFileStatus>,
        val partialReason: PartialOutcome?,
    ) : PeerTransferState

    data class Received(
        val received: Int,
        val total: Int,
        val perFile: List<PerFileStatus>,
        val partialReason: PartialOutcome?,
    ) : PeerTransferState

    data class Cancelled(
        val sent: Int,
        val remaining: List<String>,
        val perFile: List<PerFileStatus>,
    ) : PeerTransferState

    data class Error(
        val reason: TransferErrorReason,
        val sent: Int,
        val perFile: List<PerFileStatus>,
        val direction: Direction = Direction.Outbound,
    ) : PeerTransferState

    companion object {
        internal fun fromOutbound(progress: BatchProgress): PeerTransferState = when (progress) {
            is BatchProgress.Sending -> if (progress.preparing) {
                ActiveOutbound.Preparing(
                    currentFile = progress.currentFile,
                    currentIndex = progress.currentIndex,
                    totalFiles = progress.totalFiles,
                    sentBytes = progress.sentBytes,
                    totalBytes = progress.totalBytes,
                    skippedCount = progress.skippedCount,
                    perFile = progress.perFile,
                )
            } else {
                ActiveOutbound.Sending(
                    currentFile = progress.currentFile,
                    currentIndex = progress.currentIndex,
                    totalFiles = progress.totalFiles,
                    sentBytes = progress.sentBytes,
                    totalBytes = progress.totalBytes,
                    bytesPerSec = progress.bytesPerSec,
                    skippedCount = progress.skippedCount,
                    perFile = progress.perFile,
                )
            }
            is BatchProgress.Reconnecting -> Reconnecting(
                direction = Direction.Outbound,
                remainingSeconds = progress.remainingSeconds,
                snapshotBeforeDrop = fromOutbound(progress.snapshotBeforeDrop),
            )
            is BatchProgress.Completed -> mapCompleted(progress)
        }

        private fun mapCompleted(progress: BatchProgress.Completed): PeerTransferState {
            val perFile = progress.perFile
            return when (val outcome = progress.outcome) {
                is BatchOutcome.AllSent, is BatchOutcome.PartialSent -> Sent(
                    sent = perFile.count { it is PerFileStatus.Done },
                    total = perFile.size,
                    perFile = perFile,
                    partialReason = if (outcome is BatchOutcome.PartialSent) {
                        perFile.filterIsInstance<PerFileStatus.Failed>().dominantPartialReason()
                    } else {
                        null
                    },
                )
                is BatchOutcome.Cancelled -> Cancelled(
                    sent = outcome.sent,
                    remaining = outcome.remaining,
                    perFile = perFile,
                )
                is BatchOutcome.Failed -> Error(
                    reason = outcome.reason,
                    sent = outcome.sent,
                    perFile = perFile,
                )
            }
        }

        private fun List<PerFileStatus.Failed>.dominantPartialReason(): PartialOutcome = when {
            all { it.reason is FailureReason.Unreadable } -> PartialOutcome.FilesUnreadable(size)
            all { it.cancelledByUser } -> PartialOutcome.SenderCancelled
            all { it.reason is FailureReason.PeerUnreachable } -> PartialOutcome.PeerUnreachable
            all { it.reason is FailureReason.ReceiverWriteFailed } -> PartialOutcome.ReceiverWriteFailed
            else -> PartialOutcome.ConnectionLost
        }
    }
}
