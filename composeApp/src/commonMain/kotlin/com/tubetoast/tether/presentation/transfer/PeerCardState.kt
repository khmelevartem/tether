package com.tubetoast.tether.presentation.transfer

import com.tubetoast.tether.protocol.Device
import com.tubetoast.tether.transfer.Direction
import com.tubetoast.tether.transfer.PeerTransferState
import com.tubetoast.tether.transfer.PerFileStatus

data class OpenFailure(
    val hint: String,
    val file: PerFileStatus.Done?,
)

data class PeerCardState(
    val transfer: PeerTransferState,
    /** Has no effect when the card is not idle. */
    val expanded: Boolean,
    val largeConfirm: PendingLargeConfirm? = null,
    val isOnline: Boolean,
    val device: Device,
    val openFailure: OpenFailure? = null,
)

internal val PeerTransferState.isInbound: Boolean
    get() = when (this) {
        is PeerTransferState.Received, is PeerTransferState.ActiveInbound -> true
        is PeerTransferState.Reconnecting -> direction == Direction.Inbound
        is PeerTransferState.Error -> direction == Direction.Inbound
        else -> false
    }

internal fun PeerTransferState.perFileList(): List<PerFileStatus> = when (this) {
    is PeerTransferState.ActiveOutbound -> perFile
    is PeerTransferState.ActiveInbound -> perFile
    is PeerTransferState.Sent -> perFile
    is PeerTransferState.Received -> perFile
    is PeerTransferState.Cancelled -> perFile
    is PeerTransferState.Error -> perFile
    is PeerTransferState.Reconnecting -> snapshotBeforeDrop.perFileList()
    is PeerTransferState.Idle -> emptyList()
}
