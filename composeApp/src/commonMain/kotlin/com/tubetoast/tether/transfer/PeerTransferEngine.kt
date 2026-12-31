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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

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
    private val timeSource: TimeSource = TimeSource.Monotonic,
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
    private val uploads = InboundUploads(scope, inboundLock, ::expireInboundReconnect) { applyInbound(it) }

    private sealed interface InboundLifecycle {
        data object Untracked : InboundLifecycle

        data object Normal : InboundLifecycle

        data object ReceiverCancelled : InboundLifecycle

        data class Reconnect(
            val deadline: TimeMark,
            val onTimeout: ReceiveEvent,
            val awaitingForeground: Boolean = false,
        ) : InboundLifecycle {
            val remaining: Duration get() = -deadline.elapsedNow()
        }
    }

    private var inboundLifecycle: InboundLifecycle = InboundLifecycle.Untracked
    private val receiverCancelled get() = inboundLifecycle == InboundLifecycle.ReceiverCancelled
    private val inboundReconnect get() = inboundLifecycle as? InboundLifecycle.Reconnect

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

    internal val isReceiving: Boolean get() = _state.value.inboundSnapshot() != null

    internal suspend fun cancelInbound(): Boolean = inboundLock.withLock {
        !expireInboundReconnect() && applyInbound(ReceiveEvent.ReceiverCancelled)
    }

    fun onCancel() {
        if (isReceiving) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { cancelInbound() }
            return
        }
        activeJob?.cancel()
        activeJob = null
        _state.update { current ->
            val active = (current as? PeerTransferState.Reconnecting)?.snapshotBeforeDrop ?: current
            if (active is PeerTransferState.ActiveOutbound) active.cancelled() else current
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
        var completed: BatchProgress.Completed? = null
        try {
            sender.run(sources, { source -> source.name in cancelledFileNames.value }) { progress ->
                if (progress is BatchProgress.Completed) {
                    completed = progress
                } else {
                    _state.update { current ->
                        if (owner.isActive) {
                            PeerTransferState.fromOutbound(
                                progress,
                            )
                        } else {
                            current
                        }
                    }
                }
            }
        } finally {
            currentSender = null
            val terminal = completed?.let { PeerTransferState.fromOutbound(it) }
            _state.update { current ->
                when {
                    !owner.isActive -> current
                    terminal != null -> terminal
                    current is PeerTransferState.ActiveOutbound -> current.cancelled()
                    else -> current
                }
            }
        }
    }

    internal suspend fun receiverBackgrounded() {
        val deadline = timeSource.markNow() + reconnectionTimeout
        inboundLock.withLock {
            if (_state.value is PeerTransferState.ActiveInbound && inboundReconnect == null) {
                inboundLifecycle =
                    InboundLifecycle.Reconnect(deadline, ReceiveEvent.ReceiverSuspended, awaitingForeground = true)
                inboundTimer?.cancel()
                inboundTimer = null
            }
        }
    }

    internal suspend fun receiverForegrounded() = inboundLock.withLock {
        val reconnect = inboundReconnect ?: return@withLock
        if (expireInboundReconnect()) return@withLock
        if (reconnect.awaitingForeground) {
            inboundLifecycle = reconnect.copy(awaitingForeground = false)
            applyInbound(ReceiveEvent.ConnectionLost)
        } else {
            showInboundCountdown(reconnect.remaining.countdownSeconds())
        }
    }

    internal suspend fun handleInbound(event: ReceiveEvent) = inboundLock.withLock {
        if (expireInboundReconnect() && event !is ReceiveEvent.Started) return@withLock true
        if (event is ReceiveEvent.Started && inboundLifecycle == InboundLifecycle.Untracked) {
            inboundLifecycle = InboundLifecycle.Normal
        }
        val active = _state.value.inboundSnapshot()
        val applied = if (event is ReceiveEvent.BatchCompleted &&
            !event.senderCancelled &&
            active != null &&
            event.received < active.totalFiles &&
            active.perFile.lastOrNull() is PerFileStatus.InProgress &&
            !uploads.currentAttemptRetired
        ) {
            // The sender's cancellation probe can arrive before the upload socket reports a broken pipe.
            applyInbound(ReceiveEvent.ConnectionLost)
        } else {
            applyInbound(event)
        }
        if (event is ReceiveEvent.Started) applied else !receiverCancelled
    }

    internal suspend fun hasTrackedInbound() = inboundLock.withLock { inboundLifecycle != InboundLifecycle.Untracked }

    internal suspend fun checkpoint(reconnect: Boolean = false, attemptId: Long? = null) = inboundLock
        .withLock {
            if (receiverCancelled) throw ReceiverCancelledException()
            if (expireInboundReconnect()) return@withLock null
            val state = _state.value
            val active = state.inboundSnapshot() ?: return@withLock null
            if (!reconnect && state is PeerTransferState.Reconnecting) return@withLock null
            val committed = active.perFile.count { it is PerFileStatus.Done }
            if (reconnect) {
                val offset = uploads.retireAttempt(attemptId, active) ?: return@withLock null
                TransferCheckpoint(committed, offset)
            } else {
                val activeBytes = uploads.activeBytes(attemptId)
                if (activeBytes != null && inboundReconnect == null) {
                    inboundTimer?.cancel()
                    inboundTimer = startInboundInactivityTimer(uploadSilenceTimeout)
                }
                TransferCheckpoint(committed, activeBytes = activeBytes)
            }
        }

    internal suspend fun <T> receiveUpload(
        start: ReceiveEvent.Progress,
        attemptId: Long? = null,
        resumeFrom: Long? = null,
        write: suspend (InboundUploads.Attempt) -> T,
    ): T = coroutineScope {
        val attempt = inboundLock.withLock {
            expireInboundReconnect()
            val active = _state.value.inboundSnapshot() ?: throw UploadAborted(receiverCancelled)
            uploads.beginAttempt(start, attemptId, resumeFrom, coroutineContext.job, active.saveLocation)
        }
        try {
            write(attempt)
        } finally {
            attempt.releaseIfDetached()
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

    private suspend fun expireInboundReconnect(): Boolean {
        val reconnect = inboundReconnect ?: return false
        if (reconnect.remaining > Duration.ZERO) return false
        return withContext(NonCancellable) { applyInbound(reconnect.onTimeout) }
    }

    private suspend fun applyInbound(event: ReceiveEvent): Boolean {
        val current = _state.value
        val reconnect = if (event == ReceiveEvent.ConnectionLost) {
            if (inboundReconnect?.awaitingForeground == true || current is PeerTransferState.Reconnecting) return false
            inboundReconnect ?: InboundLifecycle.Reconnect(
                deadline = timeSource.markNow() + reconnectionTimeout,
                onTimeout = ReceiveEvent.TimedOut,
            )
        } else {
            inboundReconnect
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
            else -> active.receive(event, reconnect?.remaining?.countdownSeconds() ?: 0)
        }
        if (!_state.compareAndSet(current, next)) return false
        inboundLifecycle = when {
            event is ReceiveEvent.Started -> {
                originalSources.update { emptyList() }
                InboundLifecycle.Normal
            }
            event == ReceiveEvent.ReceiverCancelled -> InboundLifecycle.ReceiverCancelled
            next is PeerTransferState.Reconnecting -> checkNotNull(reconnect)
            next is PeerTransferState.ActiveInbound && reconnect?.awaitingForeground == true -> reconnect
            else -> InboundLifecycle.Normal
        }
        if (event is ReceiveEvent.Started || next.inboundSnapshot() == null) {
            uploads.reset(receiverCancelled)
        }
        if (inboundTimer != currentCoroutineContext().job) inboundTimer?.cancel()
        inboundTimer = when {
            inboundReconnect?.awaitingForeground == true -> null
            next is PeerTransferState.ActiveInbound -> startInboundInactivityTimer(
                if (uploads.hasTrackedAttempt && next.perFile.lastOrNull() is PerFileStatus.InProgress) {
                    uploadSilenceTimeout
                } else {
                    60.seconds
                },
            )
            next is PeerTransferState.Reconnecting -> startInboundCountdown(checkNotNull(reconnect))
            else -> null
        }
        if (event !is ReceiveEvent.Progress) inboundUpdates.publish(InboundUpdate(peer, event, next))
        return true
    }

    private fun startInboundInactivityTimer(timeout: Duration) = scope.launch {
        delay(timeout)
        inboundLock.withLock {
            if (inboundTimer == coroutineContext.job) applyInbound(ReceiveEvent.ConnectionLost)
        }
    }

    private fun startInboundCountdown(reconnect: InboundLifecycle.Reconnect) = scope.launch {
        while (true) {
            val untilNextTick = inboundLock.withLock {
                if (inboundTimer != coroutineContext.job || expireInboundReconnect()) return@launch
                val remaining = reconnect.remaining
                val seconds = remaining.countdownSeconds()
                showInboundCountdown(seconds)
                remaining - (seconds - 1).seconds
            }
            delay(untilNextTick)
        }
    }

    private fun showInboundCountdown(seconds: Int) = _state.update { current ->
        if (current is PeerTransferState.Reconnecting) current.copy(remainingSeconds = seconds) else current
    }

    private fun Duration.countdownSeconds() = ceil(this / 1.seconds).toInt().coerceAtLeast(1)

    private fun PeerTransferState.inboundSnapshot(): PeerTransferState.ActiveInbound? = when (this) {
        is PeerTransferState.ActiveInbound -> this
        is PeerTransferState.Reconnecting -> snapshotBeforeDrop as? PeerTransferState.ActiveInbound
        else -> null
    }
}

private val uploadSilenceTimeout = 5.seconds

internal class UploadAborted(
    val receiverCancelled: Boolean,
) : CancellationException()
