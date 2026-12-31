package com.tubetoast.tether.transfer

import com.tubetoast.tether.protocol.PeerIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

@Serializable
data class ReceiptNotification(
    val id: String,
    val body: String,
    val target: OpenTarget,
    val files: List<PerFileStatus.Done>,
    val isUpdate: Boolean = false,
) {
    internal val singleFilename: String? get() = files.singleOrNull()?.name?.substringAfterLast('/')
}

data class ReceiptPrompt(
    val notification: ReceiptNotification,
    val hint: String? = null,
)

class ReceiptNotifications(
    private val scope: CoroutineScope,
    private val updates: InboundUpdates,
    private val nameFor: (String) -> String?,
    private val body: (PeerTransferState.Received, String) -> String,
    private val receivedFiles: ReceivedFiles,
) {
    private val collector = MutableStateFlow<Job?>(null)
    private val opening = MutableStateFlow<Job?>(null)
    private val pending = MutableStateFlow<ReceiptPrompt?>(null)
    val prompt = pending.asStateFlow()

    @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
    fun start(
        trackPhotoMoves: Boolean = false,
        post: suspend (ReceiptNotification) -> Unit,
    ): Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        val previous = collector.value
        if (previous?.isActive == true || !collector.compareAndSet(previous, coroutineContext.job)) return@launch
        val senders = mutableMapOf<PeerIdentity, String>()
        val recent = ArrayDeque<ReceiptNotification>()
        updates.events.collect { (peer, event, state) ->
            when (event) {
                is ReceiveEvent.Started -> senders[peer] = nameFor(peer.id) ?: peer.id
                ReceiveEvent.TimedOut, ReceiveEvent.ReceiverSuspended -> senders.remove(peer)
                is ReceiveEvent.BatchCompleted, ReceiveEvent.ReceiverCancelled -> {
                    val sender = senders.remove(peer) ?: return@collect
                    if (state !is PeerTransferState.Received || state.received == 0) return@collect
                    val files = state.perFile.filterIsInstance<PerFileStatus.Done>()
                    val receipt = ReceiptNotification(
                        id = Uuid.random().toString(),
                        body = body(state, nameFor(peer.id) ?: sender),
                        target = OpenTarget.forFiles(files)?.let(receivedFiles::primaryTarget) ?: return@collect,
                        files = files,
                    )
                    if (trackPhotoMoves && receipt.target != OpenTarget.Photos) {
                        if (recent.size == 16) recent.removeFirst()
                        recent.addLast(receipt)
                    }
                    post(receipt)
                }
                is ReceiveEvent.MovedToPhotos -> {
                    // A save can finish after the next transfer has reused the same path.
                    val index = recent.indexOfFirst { receipt -> receipt.files.any { it === event.file } }
                    if (index < 0) return@collect
                    val files = recent[index].files.map { if (it === event.file) it.copy(inPhotos = true) else it }
                    val target = OpenTarget.forFiles(files)?.let(receivedFiles::primaryTarget) ?: return@collect
                    val updated = recent[index].copy(files = files, target = target, isUpdate = true)
                    if (target == OpenTarget.Photos) recent.removeAt(index) else recent[index] = updated
                    post(updated)
                }
                else -> Unit
            }
        }
    }

    fun open(notification: ReceiptNotification, target: OpenTarget = notification.target): Job {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            pending.update { null }
            val destination = receivedFiles.primaryTarget(target)
            if (destination == OpenTarget.Details) {
                pending.update { ReceiptPrompt(notification) }
            } else {
                val hint = receivedFiles.open(destination)
                ensureActive()
                if (hint != null) pending.update { ReceiptPrompt(notification, hint) }
            }
        }
        opening.getAndUpdate { job }?.cancel()
        job.start()
        return job
    }

    fun dismiss() {
        opening.getAndUpdate { null }?.cancel()
        pending.update { null }
    }
}
