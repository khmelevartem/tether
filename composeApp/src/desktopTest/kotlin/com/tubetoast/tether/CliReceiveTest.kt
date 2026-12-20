package com.tubetoast.tether

import com.tubetoast.tether.protocol.PeerIdentity
import com.tubetoast.tether.transfer.Direction
import com.tubetoast.tether.transfer.InboundUpdate
import com.tubetoast.tether.transfer.PartialOutcome
import com.tubetoast.tether.transfer.PeerTransferState
import com.tubetoast.tether.transfer.ReceiveEvent
import com.tubetoast.tether.transfer.TransferErrorReason
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertEquals

class CliReceiveTest {
    private val bytes = ByteArrayOutputStream()
    private val names = mutableMapOf("a" to "Phone", "b" to "Mac\r\n")
    private val output = CliTransferOutput(names::get, PrintStream(bytes, true, Charsets.UTF_8))

    private fun emit(id: String, event: ReceiveEvent, state: PeerTransferState = PeerTransferState.Idle) =
        output.receive(InboundUpdate(PeerIdentity(id), event, state))

    @Test
    fun `interleaved transfers retain their sender and print exactly one safe line per event`() {
        output.progress("\r[send] progress")
        emit("a", ReceiveEvent.Started(2))
        output.progress("\n")
        emit("b", ReceiveEvent.Started(1))
        names.clear()
        emit("a", ReceiveEvent.FileCompleted("one.txt", "/one.txt", 1))
        emit("b", ReceiveEvent.FileCompleted("\u001b[0m\ntwo.txt", "/two.txt", 1))
        val complete = PeerTransferState.Received(1, 1, emptyList(), null)
        emit("b", ReceiveEvent.BatchCompleted(1), complete)
        emit("b", ReceiveEvent.BatchCompleted(1), complete)
        emit(
            "a",
            ReceiveEvent.BatchCompleted(1),
            complete.copy(total = 2, partialReason = PartialOutcome.FilesUnreadable(1)),
        )
        assertEquals(
            listOf(
                "[send] progress",
                "[receive] start — 2 from Phone",
                "[receive] start — 1 from Mac??",
                "[receive] one.txt  done from Phone",
                "[receive] ?[0m?two.txt  done from Mac??",
                "[receive] done — 1/1 received from Mac??",
                "[receive] partial — 1/2 received from Phone",
            ),
            bytes.toString(Charsets.UTF_8).trim().lines(),
        )
    }

    @Test
    fun `a timeout reports saved files and the next transfer can be cancelled`() {
        emit("a", ReceiveEvent.Started(2))
        emit("a", ReceiveEvent.ConnectionLost)
        emit(
            "a",
            ReceiveEvent.TimedOut,
            PeerTransferState.Error(TransferErrorReason.NetworkLost, 1, emptyList(), Direction.Inbound),
        )
        emit("a", ReceiveEvent.Started(1))
        emit(
            "a",
            ReceiveEvent.BatchCompleted(0, true),
            PeerTransferState.Received(0, 1, emptyList(), PartialOutcome.SenderCancelled),
        )
        assertEquals(
            listOf(
                "[receive] start — 2 from Phone",
                "[receive] reconnecting to Phone",
                "[receive] error — NetworkLost, 1 received from Phone",
                "[receive] start — 1 from Phone",
                "[receive] cancelled — 0/1 received from Phone",
            ),
            bytes.toString(Charsets.UTF_8).trim().lines(),
        )
    }
}
