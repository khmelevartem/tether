package com.tubetoast.tether.transfer
import com.tubetoast.tether.preferences.PeerPreferencesStore
import com.tubetoast.tether.protocol.PeerIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Per-peer transfer state holder for the peer's session. Owns the live `PeerTransferState`
 * across outbound batches and inbound transfers.
 */
class PeerTransferEngine(
    private val peer: PeerIdentity,
    private val batchSenderFactory: () -> BatchSender,
    private val inboundUpdates: InboundUpdates,
    private val reconnectionTimeout: Duration = ReconnectionTimeout.DEFAULT,
    private val scope: CoroutineScope,
    private val peerPreferencesStore: PeerPreferencesStore,
) {
    private val _state = MutableStateFlow<PeerTransferState>(PeerTransferState.Idle)
    val state: StateFlow<PeerTransferState> = _state.asStateFlow()

    // A cancelled batch still owes its end frame before this peer can begin another.
    private val outboundLock = Mutex()
    private var activeJob: Job? = null
    private var currentSender: BatchSender? = null
    private val originalSources = MutableStateFlow<List<FileSource>>(emptyList())
    private val cancelledFileNames = MutableStateFlow<Set<String>>(emptySet())

    private val inboundLock = Mutex()
    private var inboundTimer: Job? = null
    private var inboundUpload: UploadAttempt? = null
    private var receiverCancelled = false
    private var awaitingForeground = false

    fun startOutbound(sources: List<FileSource>): Boolean {
        val current = _state.value
        if (current !is PeerTransferState.Idle) return false
        if (!claimOutbound(current, sources)) return false
        originalSources.update { sources }
        cancelledFileNames.update { emptySet() }
        launchBatch(sources)
        return true
    }

    private fun claimOutbound(current: PeerTransferState, sources: List<FileSource>): Boolean {
        val claim = PeerTransferState.ActiveOutbound.Claimed(
            totalFiles = sources.size,
            totalBytes = sources.sumOf { it.sizeBytes ?: 0L },
            perFile = sources.map { PerFileStatus.Queued(it.name, it.sizeBytes) },
        )
        return _state.compareAndSet(current, claim)
    }

    fun onCancel() {
        if (_state.value.inboundSnapshot() != null) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { handleInbound(ReceiveEvent.ReceiverCancelled) }
            return
        }
        activeJob?.cancel()
        activeJob = null
        _state.update { current ->
            if (current is PeerTransferState.ActiveOutbound) cancelledFromActive(current) else current
        }
    }

    private fun PeerTransferState.retryableSources(): List<FileSource> {
        val rows = when (this) {
            is PeerTransferState.Sent -> perFile
            is PeerTransferState.Error -> if (direction == Direction.Outbound) perFile else return emptyList()
            is PeerTransferState.Cancelled -> perFile
            is PeerTransferState.ActiveOutbound -> perFile
            else -> return emptyList()
        }
        val sources = originalSources.value
        return rows.mapIndexedNotNull { index, row ->
            if (row is PerFileStatus.Failed) sources.getOrNull(index) else null
        }
    }

    fun onRetryOutbound() {
        val current = _state.value
        if (current is PeerTransferState.ActiveOutbound) return
        val retryable = current.retryableSources()
        if (retryable.isEmpty() || !claimOutbound(current, retryable)) return
        originalSources.update { retryable }
        cancelledFileNames.update { emptySet() }
        launchBatch(retryable)
    }

    fun onRetryFile(name: String) {
        val current = _state.value
        val source = current.retryableSources().firstOrNull { it.name == name } ?: return
        if (!claimOutbound(current, listOf(source))) return
        originalSources.update { listOf(source) }
        cancelledFileNames.update { it - name }
        val job = activeJob
        activeJob = scope.launch {
            job?.cancel()
            job?.join()
            launchBatchIn(listOf(source))
        }
    }

    fun onCancelFile(name: String) {
        val current = _state.value as? PeerTransferState.ActiveOutbound ?: return
        val index = current.perFile.indexOfFirst { it.name == name }
        if (index < 0) return
        when (val status = current.perFile[index]) {
            is PerFileStatus.InProgress -> {
                val sender = currentSender
                if (sender != null) scope.launch { sender.cancelCurrent(name) }
            }
            is PerFileStatus.Queued -> {
                cancelledFileNames.update { it + name }
                _state.update { s ->
                    if (s !is PeerTransferState.ActiveOutbound) return@update s
                    val rowIndex = s.perFile.indexOfFirst { it.name == name }.takeIf { it >= 0 } ?: return@update s
                    val updated = s.perFile.toMutableList()
                    updated[rowIndex] = PerFileStatus.Failed(
                        status.name,
                        status.size,
                        FailureReason.CancelledByUser,
                        cancelledByUser = true,
                    )
                    val skipped = updated.count { it is PerFileStatus.Failed }
                    when (s) {
                        is PeerTransferState.ActiveOutbound.Sending -> s.copy(perFile = updated, skippedCount = skipped)
                        is PeerTransferState.ActiveOutbound.Preparing -> s.copy(
                            perFile = updated,
                            skippedCount = skipped,
                        )
                        is PeerTransferState.ActiveOutbound.Claimed -> s
                    }
                }
            }
            else -> Unit
        }
    }

    fun onDismiss() {
        _state.update { s ->
            if (s is PeerTransferState.Sent ||
                s is PeerTransferState.Received ||
                s is PeerTransferState.Cancelled ||
                s is PeerTransferState.Error
            ) {
                PeerTransferState.Idle
            } else {
                s
            }
        }
    }

    fun observeAutoSend(): Flow<Boolean> = peerPreferencesStore.observeAutoSend(peer)

    fun setAutoSend(enabled: Boolean) {
        scope.launch { peerPreferencesStore.setAutoSend(peer, enabled) }
    }

    private fun launchBatch(sources: List<FileSource>) {
        activeJob = scope.launch {
            launchBatchIn(sources)
        }
    }

    private suspend fun launchBatchIn(sources: List<FileSource>) = outboundLock.withLock {
        val owner = currentCoroutineContext().job
        val sender = batchSenderFactory()
        currentSender = sender
        try {
            sender.run(sources, { source -> source.name in cancelledFileNames.value }) { progress ->
                _state.update { current -> if (owner.isActive) mapProgress(progress) else current }
            }
        } finally {
            currentSender = null
            _state.update { current ->
                if (owner.isActive &&
                    current is PeerTransferState.ActiveOutbound
                ) {
                    cancelledFromActive(current)
                } else {
                    current
                }
            }
        }
    }

    private fun cancelledFromActive(current: PeerTransferState.ActiveOutbound): PeerTransferState.Cancelled {
        val perFile = current.perFile.map { entry ->
            if (entry is PerFileStatus.Done) {
                entry
            } else {
                PerFileStatus.Failed(entry.name, entry.size, FailureReason.TransferCancelled)
            }
        }
        val sent = perFile.count { it is PerFileStatus.Done }
        val remaining = perFile.filter { it !is PerFileStatus.Done }.map { it.name }
        return PeerTransferState.Cancelled(sent = sent, remaining = remaining, perFile = perFile)
    }

    private fun mapProgress(progress: BatchProgress): PeerTransferState = when (progress) {
        is BatchProgress.Sending -> if (progress.preparing) {
            PeerTransferState.ActiveOutbound.Preparing(
                currentFile = progress.currentFile,
                currentIndex = progress.currentIndex,
                totalFiles = progress.totalFiles,
                sentBytes = progress.sentBytes,
                totalBytes = progress.totalBytes,
                skippedCount = progress.skippedCount,
                perFile = progress.perFile,
            )
        } else {
            PeerTransferState.ActiveOutbound.Sending(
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
        is BatchProgress.Reconnecting -> PeerTransferState.Reconnecting(
            direction = Direction.Outbound,
            remainingSeconds = progress.remainingSeconds,
            snapshotBeforeDrop = mapProgress(progress.snapshotBeforeDrop),
        )
        is BatchProgress.Completed -> mapCompleted(progress)
    }

    private fun mapCompleted(progress: BatchProgress.Completed): PeerTransferState {
        val perFile = progress.perFile
        return when (val outcome = progress.outcome) {
            is BatchOutcome.AllSent -> PeerTransferState.Sent(
                sent = perFile.count { it is PerFileStatus.Done },
                total = perFile.size,
                perFile = perFile,
                partialReason = null,
            )
            is BatchOutcome.PartialSent -> {
                val failedEntries = perFile.filterIsInstance<PerFileStatus.Failed>()
                val doneCount = perFile.count { it is PerFileStatus.Done }
                PeerTransferState.Sent(
                    sent = doneCount,
                    total = perFile.size,
                    perFile = perFile,
                    partialReason = failedEntries.dominantPartialReason(),
                )
            }
            is BatchOutcome.Cancelled -> PeerTransferState.Cancelled(
                sent = outcome.sent,
                remaining = outcome.remaining,
                perFile = perFile,
            )
            is BatchOutcome.Failed -> PeerTransferState.Error(
                reason = outcome.reason,
                sent = outcome.sent,
                perFile = perFile,
            )
        }
    }

    internal suspend fun receiverBackgrounded() = inboundLock.withLock {
        if (_state.value is PeerTransferState.ActiveInbound) {
            awaitingForeground = true
            inboundTimer?.cancel()
            inboundTimer = null
        }
    }

    internal suspend fun receiverForegrounded() = inboundLock.withLock {
        if (!awaitingForeground) return@withLock
        awaitingForeground = false
        applyInbound(ReceiveEvent.ConnectionLost, afterSuspension = true)
    }

    internal suspend fun handleInbound(event: ReceiveEvent) = inboundLock.withLock {
        val active = _state.value.inboundSnapshot()
        val applied = if (event is ReceiveEvent.BatchCompleted &&
            !event.senderCancelled &&
            active != null &&
            event.received < active.totalFiles &&
            active.perFile.lastOrNull() is PerFileStatus.InProgress
        ) {
            // The sender's cancellation probe can arrive before the upload socket reports a broken pipe.
            applyInbound(ReceiveEvent.ConnectionLost)
        } else {
            applyInbound(event)
        }
        if (event is ReceiveEvent.Started) applied else !receiverCancelled
    }

    internal inner class UploadAttempt(
        val owner: Job,
        val saveLocation: String?,
    ) {
        private fun checkCurrent() {
            owner.ensureActive()
            if (inboundUpload !== this) throw UploadAborted(receiverCancelled = false)
        }

        suspend fun progress(event: ReceiveEvent.Progress) = inboundLock.withLock {
            checkCurrent()
            applyInbound(event)
        }

        suspend fun failed(event: ReceiveEvent) = withContext(NonCancellable) {
            inboundLock.withLock {
                if (inboundUpload === this@UploadAttempt) applyInbound(event)
            }
        }

        suspend fun commit(event: ReceiveEvent.FileCompleted, commit: () -> Unit) = inboundLock.withLock {
            checkCurrent()
            withContext(NonCancellable) {
                commit()
                inboundUpload = null
                applyInbound(event)
            }
        }
    }

    internal suspend fun <T> receiveUpload(
        start: ReceiveEvent.Progress,
        write: suspend (UploadAttempt) -> T,
    ): T = coroutineScope {
        val attempt = inboundLock.withLock {
            val active = _state.value.inboundSnapshot() ?: throw UploadAborted(receiverCancelled)
            val attempt = UploadAttempt(coroutineContext.job, active.saveLocation)
            inboundUpload?.owner?.cancel(UploadAborted(receiverCancelled = false))
            inboundUpload = attempt
            applyInbound(start)
            attempt
        }
        try {
            write(attempt)
        } finally {
            withContext(NonCancellable) {
                inboundLock.withLock { if (inboundUpload === attempt) inboundUpload = null }
            }
        }
    }

    internal suspend fun movedToPhotos(file: PerFileStatus.Done) = inboundLock.withLock {
        fun List<PerFileStatus>.moved() = map { if (it === file) file.copy(inPhotos = true) else it }
        val state = _state.updateAndGet { current ->
            when (current) {
                is PeerTransferState.ActiveInbound -> current.copy(perFile = current.perFile.moved())
                is PeerTransferState.Received -> current.copy(perFile = current.perFile.moved())
                is PeerTransferState.Error -> current.copy(perFile = current.perFile.moved())
                is PeerTransferState.Reconnecting -> {
                    val active = current.inboundSnapshot() ?: return@updateAndGet current
                    current.copy(snapshotBeforeDrop = active.copy(perFile = active.perFile.moved()))
                }
                else -> current
            }
        }
        inboundUpdates.publish(InboundUpdate(peer, ReceiveEvent.MovedToPhotos(file), state))
    }

    private suspend fun applyInbound(event: ReceiveEvent, afterSuspension: Boolean = false): Boolean {
        val current = _state.value
        if (event == ReceiveEvent.ConnectionLost &&
            (awaitingForeground || current is PeerTransferState.Reconnecting)
        ) {
            return false
        }
        val active = current.inboundSnapshot()
        val next = when {
            current is PeerTransferState.ActiveOutbound -> return false
            current is PeerTransferState.Reconnecting && current.direction == Direction.Outbound -> return false
            event is ReceiveEvent.Started -> PeerTransferState.ActiveInbound(
                currentFile = "",
                currentIndex = 0,
                totalFiles = event.totalFiles,
                receivedBytes = 0L,
                totalBytes = event.totalBytes,
                saveLocation = event.saveLocation,
                bytesPerSec = null,
                perFile = emptyList(),
            )
            active == null -> return false
            else -> active.receive(event)
        }
        if (!_state.compareAndSet(current, next)) return false
        if (next !is PeerTransferState.ActiveInbound || event is ReceiveEvent.Started) awaitingForeground = false
        if (event is ReceiveEvent.Started) {
            originalSources.update { emptyList() }
            receiverCancelled = false
        }
        if (event == ReceiveEvent.ReceiverCancelled) receiverCancelled = true
        if (event is ReceiveEvent.Started || next.inboundSnapshot() == null) {
            val obsolete = inboundUpload
            inboundUpload = null
            obsolete?.owner?.cancel(UploadAborted(receiverCancelled))
        }
        if (inboundTimer != currentCoroutineContext().job) inboundTimer?.cancel()
        inboundTimer = when {
            awaitingForeground -> null
            next is PeerTransferState.ActiveInbound -> scope.launch {
                // A sender may disappear between uploads, without closing an active socket.
                delay(60.seconds)
                inboundLock.withLock {
                    if (inboundTimer ==
                        coroutineContext.job
                    ) {
                        applyInbound(ReceiveEvent.ConnectionLost)
                    }
                }
            }
            next is PeerTransferState.Reconnecting -> scope.launch {
                for (remaining in next.remainingSeconds - 1 downTo 0) {
                    delay(1.seconds)
                    inboundLock.withLock {
                        if (inboundTimer != coroutineContext.job) return@launch
                        if (remaining == 0) {
                            applyInbound(if (afterSuspension) ReceiveEvent.ReceiverSuspended else ReceiveEvent.TimedOut)
                        } else {
                            _state.update { state ->
                                if (state is PeerTransferState.Reconnecting) {
                                    state.copy(
                                        remainingSeconds = remaining,
                                    )
                                } else {
                                    state
                                }
                            }
                        }
                    }
                }
            }
            else -> null
        }
        if (event !is ReceiveEvent.Progress) inboundUpdates.publish(InboundUpdate(peer, event, next))
        return true
    }

    private fun PeerTransferState.inboundSnapshot(): PeerTransferState.ActiveInbound? = when (this) {
        is PeerTransferState.ActiveInbound -> this
        is PeerTransferState.Reconnecting -> snapshotBeforeDrop as? PeerTransferState.ActiveInbound
        else -> null
    }

    private fun PeerTransferState.ActiveInbound.receive(event: ReceiveEvent): PeerTransferState {
        val pending = perFile.lastOrNull() as? PerFileStatus.InProgress
        val finished = if (pending == null) perFile else perFile.dropLast(1)
        val completedBytes = receivedBytes - (pending?.bytesDone ?: 0L)

        fun withInterruptedFile(reason: FailureReason) = if (pending == null) {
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
            ReceiveEvent.ReceiverCancelled -> PeerTransferState.Received(
                received = finished.count { it is PerFileStatus.Done },
                total = totalFiles,
                perFile = withInterruptedFile(FailureReason.TransferCancelled),
                partialReason = PartialOutcome.ReceiverCancelled,
            )
            is ReceiveEvent.BatchCompleted -> {
                val received = minOf(totalFiles, finished.count { it is PerFileStatus.Done })
                val missing = totalFiles - received
                val reason = when {
                    event.senderCancelled -> PartialOutcome.SenderCancelled
                    event.received != received -> PartialOutcome.ConnectionLost
                    missing <= 0 -> null
                    finished.any { it is PerFileStatus.Failed && it.reason == FailureReason.CancelledByUser } ->
                        PartialOutcome.ReceiverCancelled
                    finished.any { it is PerFileStatus.Failed && it.reason is FailureReason.ReceiverWriteFailed } ->
                        PartialOutcome.ReceiverWriteFailed
                    else -> PartialOutcome.FilesUnreadable(missing)
                }
                val rows = if (event.senderCancelled) withInterruptedFile(FailureReason.TransferCancelled) else finished
                PeerTransferState.Received(received, totalFiles, rows, reason)
            }
            is ReceiveEvent.Failed -> copy(
                receivedBytes = completedBytes,
                perFile = finished + PerFileStatus.Failed(event.file, pending?.size, event.reason),
            )
            ReceiveEvent.ConnectionLost -> PeerTransferState.Reconnecting(
                direction = Direction.Inbound,
                remainingSeconds = reconnectionTimeout.inWholeSeconds.toInt().coerceAtLeast(1),
                snapshotBeforeDrop = this,
            )
            ReceiveEvent.ReceiverSuspended, ReceiveEvent.TimedOut -> {
                val suspended = event == ReceiveEvent.ReceiverSuspended
                val reason = if (suspended) TransferErrorReason.ReceiverSuspended else TransferErrorReason.NetworkLost
                val failed = if (suspended) FailureReason.ReceiverSuspended else FailureReason.NetworkLost
                PeerTransferState.Error(
                    reason = reason,
                    direction = Direction.Inbound,
                    sent = finished.count { it is PerFileStatus.Done },
                    perFile = withInterruptedFile(failed),
                )
            }
        }
    }
}

internal class UploadAborted(
    val receiverCancelled: Boolean,
) : CancellationException()

private fun List<PerFileStatus.Failed>.dominantPartialReason(): PartialOutcome {
    val unreadableCount = count { it.reason is FailureReason.Unreadable }
    val cancelledByUserCount = count { it.cancelledByUser }
    return when {
        unreadableCount == size -> PartialOutcome.FilesUnreadable(unreadableCount)
        cancelledByUserCount == size -> PartialOutcome.SenderCancelled
        all { it.reason is FailureReason.PeerUnreachable } -> PartialOutcome.PeerUnreachable
        all { it.reason is FailureReason.ReceiverWriteFailed } -> PartialOutcome.ReceiverWriteFailed
        else -> PartialOutcome.ConnectionLost
    }
}
