package com.tubetoast.tether.transfer

import com.tubetoast.tether.protocol.PeerIdentity
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

sealed interface ReceiveEvent {
    data class Started(
        val totalFiles: Int,
        val totalBytes: Long? = null,
        val saveLocation: String? = null,
    ) : ReceiveEvent

    data class Progress(
        val name: String,
        val receivedBytes: Long,
        val totalBytes: Long?,
        val bytesPerSec: Long? = null,
    ) : ReceiveEvent

    data class FileCompleted(
        val name: String,
        val savedPath: String,
        val bytes: Long,
        val savedFolders: List<String> = emptyList(),
    ) : ReceiveEvent {
        val file = PerFileStatus.Done(name, bytes, savedPath, savedFolders = savedFolders)
    }

    data class MovedToPhotos(
        val file: PerFileStatus.Done,
    ) : ReceiveEvent

    data class BatchCompleted(
        val received: Int,
        val senderCancelled: Boolean = false,
    ) : ReceiveEvent

    data class Failed(
        val file: String,
        val reason: FailureReason,
    ) : ReceiveEvent

    data object ConnectionLost : ReceiveEvent

    data object ReceiverCancelled : ReceiveEvent

    data object TimedOut : ReceiveEvent

    data object ReceiverSuspended : ReceiveEvent
}

data class InboundUpdate(
    val peer: PeerIdentity,
    val event: ReceiveEvent,
    val state: PeerTransferState,
)

class InboundUpdates {
    private val updates = MutableSharedFlow<InboundUpdate>(extraBufferCapacity = 16)
    val events = updates.asSharedFlow()

    internal suspend fun publish(update: InboundUpdate) = updates.emit(update)
}
