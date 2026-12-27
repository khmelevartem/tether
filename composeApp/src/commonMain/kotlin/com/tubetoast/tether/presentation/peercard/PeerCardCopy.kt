package com.tubetoast.tether.presentation.peercard

import com.tubetoast.tether.protocol.Device
import com.tubetoast.tether.transfer.PartialOutcome
import com.tubetoast.tether.transfer.PeerTransferState
import com.tubetoast.tether.transfer.PerFileStatus
import com.tubetoast.tether.transfer.TransferErrorReason

fun sentCardCopy(state: PeerTransferState.Sent, device: Device): String {
    val name = device.name
    return when (val reason = state.partialReason) {
        null -> "Sent ${state.sent} files to $name"
        PartialOutcome.ReceiverCancelled ->
            "Sent ${state.sent} of ${state.total} files to $name (transfer was cancelled)"
        PartialOutcome.SenderCancelled -> {
            val skipped = if (state.perFile.isEmpty()) {
                state.total - state.sent
            } else {
                state.perFile.count { it is PerFileStatus.Failed && it.cancelledByUser }
            }
            "Sent ${state.sent} of ${state.total} files to $name ($skipped skipped)"
        }
        PartialOutcome.ConnectionLost ->
            "Sent ${state.sent} of ${state.total} files to $name (connection lost)"
        PartialOutcome.PeerUnreachable ->
            "Sent ${state.sent} of ${state.total} files to $name (connection lost)"
        PartialOutcome.ReceiverWriteFailed ->
            "Sent ${state.sent} of ${state.total} files to $name (connection lost)"
        is PartialOutcome.FilesUnreadable ->
            "Sent ${state.sent} of ${state.total} files to $name (${reason.count} files couldn't be read)"
    }
}

fun receivedCopy(state: PeerTransferState.Received, name: String): String {
    val noun = if (state.received == 1) "file" else "files"
    val receipt = "Received ${state.received} $noun from $name"
    return when (state.partialReason) {
        null -> receipt
        PartialOutcome.SenderCancelled -> "$receipt — sender cancelled."
        PartialOutcome.ReceiverCancelled -> "$receipt — you cancelled."
        PartialOutcome.ConnectionLost, PartialOutcome.PeerUnreachable -> "$receipt — connection lost."
        PartialOutcome.ReceiverWriteFailed -> "$receipt — some files couldn't be saved."
        is PartialOutcome.FilesUnreadable -> "$receipt — some files couldn't be read."
    }
}

fun errorCardCopy(state: PeerTransferState.Error, device: Device): String {
    val name = device.name
    return when (state.reason) {
        TransferErrorReason.NetworkLost -> "Connection lost. Try again when you're back on Wi-Fi."
        TransferErrorReason.PeerUnreachable -> "$name is no longer reachable. Try again."
        TransferErrorReason.ReceiverWriteFailed -> "Couldn't save on $name. Free up space and try again."
        TransferErrorReason.AllFilesFailed -> "Couldn't send to $name. Try again."
        TransferErrorReason.ReceiverSuspended -> "Transfer from $name was interrupted. Ask $name to send again."
    }
}

fun cancelledCardCopy(state: PeerTransferState.Cancelled): String {
    val base = "Cancelled"
    return if (state.sent > 0 || state.remaining.isNotEmpty()) {
        "$base. ${state.sent} files were received before cancel. ${state.remaining.size} were not sent."
    } else {
        base
    }
}

fun reconnectingCardCopy(state: PeerTransferState.Reconnecting, device: Device): String =
    "Reconnecting to ${device.name}… (${state.remainingSeconds}s)"
