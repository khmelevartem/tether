package com.tubetoast.tether

import com.tubetoast.tether.protocol.PeerIdentity
import com.tubetoast.tether.transfer.Direction
import com.tubetoast.tether.transfer.FakeFileSource
import com.tubetoast.tether.transfer.InboundUpdate
import com.tubetoast.tether.transfer.PartialOutcome
import com.tubetoast.tether.transfer.PeerTransferState
import com.tubetoast.tether.transfer.ReceiveEvent
import com.tubetoast.tether.transfer.TransferErrorReason
import com.tubetoast.tether.transfer.fakePeerTransferEngineRegistry
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CliReceiveTest {
    private val bytes = ByteArrayOutputStream()
    private val names = mutableMapOf("a" to "Phone", "b" to "Mac\r\n")
    private val stream = PrintStream(bytes, true, Charsets.UTF_8)
    private val output = CliTransferOutput(names::get, stream::println, stream::print)

    private fun emit(id: String, event: ReceiveEvent, state: PeerTransferState = PeerTransferState.Idle) =
        output.receive(InboundUpdate(PeerIdentity(id), event, state))

    @Test
    fun `cancel without a name stops the only receive and never the outgoing batch`() = runTest {
        val registry = fakePeerTransferEngineRegistry(backgroundScope)
        val receiver = registry.engineFor(PeerIdentity("a"))
        val outbound = registry.engineFor(PeerIdentity("b"))
        assertTrue(outbound.startOutbound(listOf(FakeFileSource("out", 1))))
        receiver.handleInbound(ReceiveEvent.Started(2))
        receiver.handleInbound(ReceiveEvent.FileCompleted("first", "/first", 1))
        handleCancel(registry, output, null)
        val result = assertIs<PeerTransferState.Received>(receiver.state.value)
        assertEquals(PartialOutcome.ReceiverCancelled, result.partialReason)
        assertEquals(1, result.received)
        handleCancel(registry, output, null)
        assertEquals("[cancel] No incoming transfer.", bytes.toString().trim())
        assertIs<PeerTransferState.ActiveOutbound>(outbound.state.value)
    }

    @Test
    fun `cancel by sender uses the displayed name during reconnect and rejects ambiguity`() = runTest {
        val registry = fakePeerTransferEngineRegistry(backgroundScope)
        val a = registry.engineFor(PeerIdentity("a"))
        val b = registry.engineFor(PeerIdentity("b"))
        names["b"] = "My Mac"
        val start = ReceiveEvent.Started(1)
        a.handleInbound(start)
        b.handleInbound(start)
        emit("b", start)
        b.handleInbound(ReceiveEvent.ConnectionLost)
        names.remove("b")
        handleCancel(registry, output, null)
        handleCancel(registry, output, "missing")
        assertIs<PeerTransferState.ActiveInbound>(a.state.value)
        assertIs<PeerTransferState.Reconnecting>(b.state.value)
        handleCancel(registry, output, "My Mac")
        assertIs<PeerTransferState.ActiveInbound>(a.state.value)
        assertIs<PeerTransferState.Received>(b.state.value)
    }

    @Test
    fun `cancel refuses duplicate sender names`() = runTest {
        val registry = fakePeerTransferEngineRegistry(backgroundScope)
        names["b"] = "Phone"
        for (id in names.keys) registry.engineFor(PeerIdentity(id)).handleInbound(ReceiveEvent.Started(1))
        handleCancel(registry, output, "Phone")
        assertTrue(
            registry.engines.value.values
                .all { it.state.value is PeerTransferState.ActiveInbound },
        )
        assertTrue(bytes.toString().contains("Multiple senders"))
    }

    @Test
    fun `interleaved transfers retain their sender and print exactly one safe line per event`() {
        output.progress("[send] progress")
        emit("a", ReceiveEvent.Started(2))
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
    fun `progress uses one carriage return even when a file name contains control characters`() {
        output.progress("[send] file\r\nname")
        output.line("[send] done")
        assertEquals("\r[send] file??name\n[send] done", bytes.toString(Charsets.UTF_8).trimEnd())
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
