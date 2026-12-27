package com.tubetoast.tether.presentation.peercard

import com.tubetoast.tether.presentation.transfer.canRetry
import com.tubetoast.tether.presentation.transfer.receiptActions
import com.tubetoast.tether.protocol.Device
import com.tubetoast.tether.transfer.Direction
import com.tubetoast.tether.transfer.FailureReason
import com.tubetoast.tether.transfer.PartialOutcome
import com.tubetoast.tether.transfer.PeerTransferState
import com.tubetoast.tether.transfer.PerFileStatus
import com.tubetoast.tether.transfer.TransferErrorReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PeerCardCopyTest {
    private val device = Device(name = "Alice", host = "h", port = 1, fingerprint = "fp-abc")

    @Test
    fun savedActionsSurviveProgressAndReflectPhotoMoves() {
        val file = PerFileStatus.Done("a", 1, "/Tether/a")
        val photo = PerFileStatus.Done("b", 2, "/Tether/b")
        val progress = PerFileStatus.InProgress("b", 2, 0)
        val active = PeerTransferState.ActiveInbound("b", 1, 2, 1, 3, null, listOf(file, progress))
        val actions = active.receiptActions(device.name)
        assertNull(actions.card)
        val next = active.copy(receivedBytes = 2, perFile = listOf(file, progress.copy(bytesDone = 1)))
        assertSame(actions, next.receiptActions(device.name, actions))

        val receipt = PeerTransferState.Received(2, 2, listOf(file, photo), null)
        val completed = receipt.receiptActions(device.name, actions)
        assertEquals("Open folder for files from Alice", completed.card?.description)
        val moved = photo.copy(inPhotos = true)
        val mixed = receipt.copy(perFile = listOf(file, moved)).receiptActions(device.name, completed)
        assertNull(mixed.card)
        assertSame(actions.rows.getValue(file), mixed.rows.getValue(file))
        assertEquals(
            "Open Photos",
            mixed.rows
                .getValue(moved)
                .single()
                .label,
        )
    }

    @Test
    fun retryRequiresAnOutboundFailure() {
        val done = PerFileStatus.Done("a", 1)
        val failed = PerFileStatus.Failed("b", 1, FailureReason.NetworkLost)
        val error = PeerTransferState.Error(TransferErrorReason.NetworkLost, 1, listOf(done))
        assertFalse(error.canRetry)
        val retryable = error.copy(perFile = listOf(done, failed))
        assertTrue(retryable.canRetry)
        assertFalse(retryable.copy(direction = Direction.Inbound).canRetry)
    }

    @Test
    fun sentFullCopy() {
        val state = PeerTransferState.Sent(sent = 5, total = 5, perFile = emptyList(), partialReason = null)
        assertEquals("Sent 5 files to Alice", sentCardCopy(state, device))
    }

    @Test
    fun sentCardCopyUsesDeviceNameNotFingerprint() {
        val state = PeerTransferState.Sent(sent = 3, total = 3, perFile = emptyList(), partialReason = null)
        val result = sentCardCopy(state, device)
        assertEquals("Sent 3 files to Alice", result)
        assertFalse(result.contains("fp-abc"))
    }

    @Test
    fun sentSenderCancelledCopy() {
        val state = PeerTransferState.Sent(
            sent = 3,
            total = 5,
            perFile = emptyList(),
            partialReason = PartialOutcome.SenderCancelled,
        )
        assertEquals("Sent 3 of 5 files to Alice (2 skipped)", sentCardCopy(state, device))
    }

    @Test
    fun onlyIndividuallyCancelledFilesCountAsSkipped() {
        val state = PeerTransferState.Sent(
            sent = 1,
            total = 3,
            perFile = listOf(
                PerFileStatus.Done("a", 1L),
                PerFileStatus.Failed("b", 1L, FailureReason.CancelledByUser),
                PerFileStatus.Failed("c", 1L, FailureReason.NetworkLost),
            ),
            partialReason = PartialOutcome.SenderCancelled,
        )
        assertEquals("Sent 1 of 3 files to Alice (1 skipped)", sentCardCopy(state, device))
    }

    @Test
    fun sentReceiverCancelledCopy() {
        val state = PeerTransferState.Sent(
            sent = 3,
            total = 5,
            perFile = emptyList(),
            partialReason = PartialOutcome.ReceiverCancelled,
        )
        assertEquals("Sent 3 of 5 files to Alice (transfer was cancelled)", sentCardCopy(state, device))
    }

    @Test
    fun sentConnectionLostCopy() {
        val state = PeerTransferState.Sent(
            sent = 2,
            total = 5,
            perFile = emptyList(),
            partialReason = PartialOutcome.ConnectionLost,
        )
        assertEquals("Sent 2 of 5 files to Alice (connection lost)", sentCardCopy(state, device))
    }

    @Test
    fun sentFilesUnreadableCopy() {
        val state = PeerTransferState.Sent(
            sent = 3,
            total = 5,
            perFile = emptyList(),
            partialReason = PartialOutcome.FilesUnreadable(2),
        )
        assertEquals("Sent 3 of 5 files to Alice (2 files couldn't be read)", sentCardCopy(state, device))
    }

    @Test
    fun receivedFullCopy() {
        val state = PeerTransferState.Received(
            received = 5,
            total = 5,
            perFile = emptyList(),
            partialReason = null,
        )
        assertEquals("Received 5 files from Alice", receivedCopy(state, device.name))
    }

    @Test
    fun receivedSingleAndPartialCopy() {
        val state = PeerTransferState.Received(1, 1, emptyList(), null)
        assertEquals("Received 1 file from Alice", receivedCopy(state, device.name))
        val skipped = state.copy(total = 2, partialReason = PartialOutcome.FilesUnreadable(1))
        assertEquals("Received 1 file from Alice — some files couldn't be read.", receivedCopy(skipped, device.name))
        val failed = skipped.copy(partialReason = PartialOutcome.ReceiverWriteFailed)
        assertEquals("Received 1 file from Alice — some files couldn't be saved.", receivedCopy(failed, device.name))
    }

    @Test
    fun receivedSenderCancelledCopy() {
        val state = PeerTransferState.Received(
            received = 3,
            total = 5,
            perFile = emptyList(),
            partialReason = PartialOutcome.SenderCancelled,
        )
        assertEquals("Received 3 files from Alice — sender cancelled.", receivedCopy(state, device.name))
    }

    @Test
    fun receivedReceiverCancelledCopy() {
        val state = PeerTransferState.Received(
            received = 3,
            total = 5,
            perFile = emptyList(),
            partialReason = PartialOutcome.ReceiverCancelled,
        )
        assertEquals("Received 3 files from Alice — you cancelled.", receivedCopy(state, device.name))
    }

    @Test
    fun receivedConnectionLostCopy() {
        val state = PeerTransferState.Received(
            received = 3,
            total = 5,
            perFile = emptyList(),
            partialReason = PartialOutcome.ConnectionLost,
        )
        assertEquals("Received 3 files from Alice — connection lost.", receivedCopy(state, device.name))
    }

    @Test
    fun receiverCancelledIsLockedCopy() {
        val state = PeerTransferState.Received(
            received = 2,
            total = 5,
            perFile = emptyList(),
            partialReason = PartialOutcome.ReceiverCancelled,
        )
        assertEquals("Received 2 files from Alice — you cancelled.", receivedCopy(state, device.name))
    }

    @Test
    fun errorNetworkLostCopy() {
        val state = PeerTransferState.Error(
            reason = TransferErrorReason.NetworkLost,
            sent = 0,
            perFile = emptyList(),
        )
        assertEquals("Connection lost. Try again when you're back on Wi-Fi.", errorCardCopy(state, device))
    }

    @Test
    fun errorPeerUnreachableCopy() {
        val state = PeerTransferState.Error(
            reason = TransferErrorReason.PeerUnreachable,
            sent = 0,
            perFile = emptyList(),
        )
        assertEquals("Alice is no longer reachable. Try again.", errorCardCopy(state, device))
    }

    @Test
    fun errorReceiverWriteFailedCopy() {
        val state = PeerTransferState.Error(
            reason = TransferErrorReason.ReceiverWriteFailed,
            sent = 0,
            perFile = emptyList(),
        )
        assertEquals("Couldn't save on Alice. Free up space and try again.", errorCardCopy(state, device))
    }

    @Test
    fun errorAllFilesFailedCopy() {
        val state = PeerTransferState.Error(
            reason = TransferErrorReason.AllFilesFailed,
            sent = 0,
            perFile = emptyList(),
        )
        assertEquals("Couldn't send to Alice. Try again.", errorCardCopy(state, device))
    }

    @Test
    fun errorReceiverSuspendedCopy() {
        val state = PeerTransferState.Error(
            reason = TransferErrorReason.ReceiverSuspended,
            sent = 0,
            perFile = emptyList(),
        )
        assertEquals("Transfer from Alice was interrupted. Ask Alice to send again.", errorCardCopy(state, device))
    }

    @Test
    fun cancelledCleanCopy() {
        val state = PeerTransferState.Cancelled(sent = 0, remaining = emptyList(), perFile = emptyList())
        assertEquals("Cancelled", cancelledCardCopy(state))
    }

    @Test
    fun cancelledPartialCopy() {
        val state = PeerTransferState.Cancelled(
            sent = 3,
            remaining = listOf("a.txt", "b.txt"),
            perFile = emptyList(),
        )
        assertEquals("Cancelled. 3 files were received before cancel. 2 were not sent.", cancelledCardCopy(state))
    }

    @Test
    fun reconnectingCopy() {
        val state = PeerTransferState.Reconnecting(
            direction = Direction.Outbound,
            remainingSeconds = 12,
            snapshotBeforeDrop = PeerTransferState.Idle,
        )
        assertEquals("Reconnecting to Alice… (12s)", reconnectingCardCopy(state, device))
    }
}
