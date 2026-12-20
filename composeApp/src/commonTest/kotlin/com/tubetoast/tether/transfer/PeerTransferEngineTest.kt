package com.tubetoast.tether.transfer
import com.tubetoast.tether.preferences.FakePeerPreferencesStore
import com.tubetoast.tether.protocol.PeerIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PeerTransferEngineTest {
    private val peer = PeerIdentity("test-peer")

    private fun buildEngine(
        pauseChannel: Channel<Unit>? = null,
        sendOneOverride: (suspend (FileSource, (Long, Long?) -> Unit) -> Unit)? = null,
        scope: kotlinx.coroutines.CoroutineScope,
    ): PeerTransferEngine = PeerTransferEngine(
        peer = peer,
        batchSenderFactory = fakeBatchSender(sendOneOverride = sendOneOverride, pauseChannel = pauseChannel),
        scope = scope,
        peerPreferencesStore = FakePeerPreferencesStore(),
    )

    private suspend fun TestScope.engineInActiveInbound(): PeerTransferEngine {
        val engine = buildEngine(scope = backgroundScope)
        runCurrent()
        engine.handleInbound(ReceiveEvent.Started(1))
        runCurrent()
        assertIs<PeerTransferState.ActiveInbound>(engine.state.value)
        return engine
    }

    private suspend fun TestScope.engineInReconnecting(): PeerTransferEngine {
        val engine = engineInActiveInbound()
        engine.handleInbound(ReceiveEvent.ConnectionLost)
        runCurrent()
        assertIs<PeerTransferState.Reconnecting>(engine.state.value)
        return engine
    }

    private suspend fun TestScope.engineInReceived(): PeerTransferEngine {
        val engine = engineInActiveInbound()
        engine.handleInbound(ReceiveEvent.FileCompleted("file.txt", "/file.txt", 100L))
        engine.handleInbound(ReceiveEvent.BatchCompleted(received = 1))
        runCurrent()
        assertIs<PeerTransferState.Received>(engine.state.value)
        return engine
    }

    private suspend fun TestScope.engineInError(): PeerTransferEngine {
        val engine = engineInActiveInbound()
        engine.handleInbound(ReceiveEvent.ReceiverSuspended)
        runCurrent()
        assertIs<PeerTransferState.Error>(engine.state.value)
        return engine
    }

    private suspend fun TestScope.engineInCancelled(): PeerTransferEngine {
        val pauseChannel = Channel<Unit>(0)
        val engine = buildEngine(pauseChannel = pauseChannel, scope = backgroundScope)
        engine.startOutbound(listOf(FakeFileSource("a.txt", 100L)))
        runCurrent()
        engine.onCancel()
        runCurrent()
        assertIs<PeerTransferState.Cancelled>(engine.state.value)
        return engine
    }

    private suspend fun TestScope.engineInSent(): PeerTransferEngine {
        val engine = buildEngine(scope = backgroundScope)
        engine.startOutbound(listOf(FakeFileSource("a.txt", 100L)))
        runCurrent()
        assertIs<PeerTransferState.Sent>(engine.state.value)
        return engine
    }

    @Test
    fun `startOutbound while Active is no-op`() = runTest {
        val pauseChannel = Channel<Unit>(0)
        val engine = buildEngine(pauseChannel = pauseChannel, scope = backgroundScope)

        engine.startOutbound(listOf(FakeFileSource("a.txt", 100L)))
        runCurrent()
        val firstState = assertIs<PeerTransferState.ActiveOutbound.Sending>(engine.state.value)
        val firstFile = firstState.currentFile

        engine.startOutbound(listOf(FakeFileSource("b.txt", 200L)))
        runCurrent()

        val state = assertIs<PeerTransferState.ActiveOutbound.Sending>(engine.state.value)
        assertEquals(firstFile, state.currentFile)
    }

    @Test
    fun `onCancel transitions state to Cancelled`() = runTest {
        val pauseChannel = Channel<Unit>(0)
        val engine = buildEngine(pauseChannel = pauseChannel, scope = backgroundScope)

        engine.startOutbound(listOf(FakeFileSource("a.txt", 100L), FakeFileSource("b.txt", 100L)))
        runCurrent()
        assertIs<PeerTransferState.ActiveOutbound>(engine.state.value)

        engine.onCancel()
        runCurrent()

        assertIs<PeerTransferState.Cancelled>(engine.state.value)
    }

    @Test
    fun `a new transfer waits for the cancelled transfer end and keeps its claimed state`() = runTest {
        val frames = mutableListOf<String>()
        val finish = CompletableDeferred<Unit>()
        val engine = PeerTransferEngine(
            peer = peer,
            batchSenderFactory = {
                BatchSender(
                    begin = { _, _ -> frames.add("begin") },
                    sendOne = { source, _ -> if (source.name == "first") awaitCancellation() },
                    end = { _, cancelled ->
                        if (cancelled) finish.await()
                        frames.add("end $cancelled")
                    },
                    connectionMonitor = FakeConnectionMonitor(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                )
            },
            scope = backgroundScope,
            peerPreferencesStore = FakePeerPreferencesStore(),
        )
        engine.startOutbound(listOf(FakeFileSource("first", 10L)))
        runCurrent()
        engine.onCancel()
        engine.onDismiss()
        assertTrue(engine.startOutbound(listOf(FakeFileSource("second", 20L))))
        runCurrent()
        assertEquals(listOf("begin"), frames)
        assertIs<PeerTransferState.ActiveOutbound.Claimed>(engine.state.value)
        finish.complete(Unit)
        runCurrent()
        assertEquals(listOf("begin", "end true", "begin", "end false"), frames)
        assertIs<PeerTransferState.Sent>(engine.state.value)
    }

    @Test
    fun `cancel during Claimed phase transitions to Cancelled`() = runTest {
        val pauseChannel = Channel<Unit>(0)
        val engine = buildEngine(pauseChannel = pauseChannel, scope = backgroundScope)

        engine.startOutbound(listOf(FakeFileSource("a.txt", 100L), FakeFileSource("b.txt", 100L)))
        assertIs<PeerTransferState.ActiveOutbound.Claimed>(engine.state.value)

        engine.onCancel()
        runCurrent()

        assertIs<PeerTransferState.Cancelled>(engine.state.value)
    }

    @Test
    fun `cancel during Claimed phase produces retryable Cancelled`() = runTest {
        var factoryInvocations = 0
        val engine = PeerTransferEngine(
            peer = peer,
            batchSenderFactory = {
                factoryInvocations++
                fakeBatchSender()()
            },
            scope = backgroundScope,
            peerPreferencesStore = FakePeerPreferencesStore(),
        )

        engine.startOutbound(listOf(FakeFileSource("a.txt", 100L), FakeFileSource("b.txt", 100L)))
        assertIs<PeerTransferState.ActiveOutbound.Claimed>(engine.state.value)

        engine.onCancel()
        runCurrent()

        assertIs<PeerTransferState.Cancelled>(engine.state.value)
        // First launch was cancelled before its body executed — factory never called.
        assertEquals(0, factoryInvocations)

        engine.onRetryOutbound()
        runCurrent()

        assertEquals(1, factoryInvocations)
        assertIs<PeerTransferState.Sent>(engine.state.value)
    }

    @Test
    fun `lazy source maps to Preparing state until the first byte`() = runTest {
        val pauseChannel = Channel<Unit>(0)
        val engine = buildEngine(pauseChannel = pauseChannel, scope = backgroundScope)

        engine.startOutbound(listOf(FakeFileSource("photo.jpg", 100L, materializesLazily = true)))
        runCurrent()

        // First emit for a lazy source carries preparing=true; the engine promotes it to Preparing.
        assertIs<PeerTransferState.ActiveOutbound.Preparing>(engine.state.value)
    }

    @Test
    fun `onCancelFile marks a queued file failed while in Preparing`() = runTest {
        val pauseChannel = Channel<Unit>(0)
        val engine = buildEngine(pauseChannel = pauseChannel, scope = backgroundScope)

        engine.startOutbound(
            listOf(
                FakeFileSource("photo.jpg", 100L, materializesLazily = true),
                FakeFileSource("queued.jpg", 100L),
            ),
        )
        runCurrent()
        assertIs<PeerTransferState.ActiveOutbound.Preparing>(engine.state.value)

        engine.onCancelFile("queued.jpg")
        runCurrent()

        val state = assertIs<PeerTransferState.ActiveOutbound.Preparing>(engine.state.value)
        assertIs<PerFileStatus.Failed>(state.perFile.first { it.name == "queued.jpg" })
        assertEquals(1, state.skippedCount)
    }

    @Test
    fun `confirmed gallery moves update the receipt without affecting a new transfer at the same path`() = runTest {
        val engine = buildEngine(scope = backgroundScope)
        val photo = ReceiveEvent.FileCompleted("photo.jpg", "/photo.jpg", 5)
        engine.handleInbound(ReceiveEvent.Started(1))
        engine.handleInbound(photo)
        engine.handleInbound(ReceiveEvent.BatchCompleted(1))
        engine.movedToPhotos(photo.file)

        fun action() = actionFor(
            assertIs<PeerTransferState.Received>(engine.state.value).perFile.filterIsInstance<PerFileStatus.Done>(),
        )
        assertEquals(OpenTarget.Photos, action())
        engine.handleInbound(ReceiveEvent.Started(1))
        engine.handleInbound(photo.copy())
        engine.handleInbound(ReceiveEvent.BatchCompleted(1))
        engine.movedToPhotos(photo.file)
        assertEquals(OpenTarget.File("/photo.jpg"), action())
    }

    @Test
    fun `inbound retries replace partial bytes and keep all committed paths after reconnect`() = runTest {
        val engine = buildEngine(scope = backgroundScope)
        engine.handleInbound(ReceiveEvent.Started(2, 100L))
        engine.handleInbound(ReceiveEvent.FileCompleted("same", "/same", 70L))
        engine.handleInbound(ReceiveEvent.Progress("same", 20L, 30L))
        engine.handleInbound(ReceiveEvent.ConnectionLost)
        advanceTimeBy(3_500L)
        assertEquals(12, assertIs<PeerTransferState.Reconnecting>(engine.state.value).remainingSeconds)
        engine.handleInbound(ReceiveEvent.Progress("same", 10L, 30L, 100L))
        val active = assertIs<PeerTransferState.ActiveInbound>(engine.state.value)
        assertEquals(80L, active.receivedBytes)
        assertEquals(100L, active.totalBytes)
        assertEquals(100L, active.bytesPerSec)
        engine.handleInbound(ReceiveEvent.FileCompleted("same", "/same_1", 30L))
        engine.handleInbound(ReceiveEvent.BatchCompleted(2))
        advanceTimeBy(90_000L)
        val complete = assertIs<PeerTransferState.Received>(engine.state.value)
        assertNull(complete.partialReason)
        assertEquals(
            listOf("/same", "/same_1"),
            complete.perFile.filterIsInstance<PerFileStatus.Done>().map { it.savedPath },
        )
    }

    @Test
    fun `lost end times out to a terminal update even before the first upload`() = runTest {
        val updates = InboundUpdates()
        val observed = mutableListOf<InboundUpdate>()
        val engine = PeerTransferEngine(
            peer = peer,
            batchSenderFactory = fakeBatchSender(),
            inboundUpdates = updates,
            scope = backgroundScope,
            peerPreferencesStore = FakePeerPreferencesStore(),
        )
        backgroundScope.launch { updates.events.toList(observed) }
        runCurrent()
        engine.handleInbound(ReceiveEvent.Started(Int.MAX_VALUE))
        assertTrue(assertIs<PeerTransferState.ActiveInbound>(engine.state.value).perFile.isEmpty())
        advanceTimeBy(60_001L)
        assertIs<PeerTransferState.Reconnecting>(engine.state.value)
        advanceTimeBy(15_000L)
        val error = assertIs<PeerTransferState.Error>(engine.state.value)
        assertEquals(TransferErrorReason.NetworkLost, error.reason)
        assertEquals(Direction.Inbound, error.direction)
        assertEquals(ReceiveEvent.TimedOut, observed.last().event)
        assertEquals(error, observed.last().state)
    }

    @Test
    fun `cancelling between files rejects the next upload after dismissal until a new begin`() = runTest {
        val engine = buildEngine(scope = backgroundScope)
        engine.handleInbound(ReceiveEvent.Started(2))
        engine.handleInbound(ReceiveEvent.FileCompleted("first", "/first", 1L))
        engine.onCancel()
        val cancelled = assertIs<PeerTransferState.Received>(engine.state.value)
        assertEquals(PartialOutcome.ReceiverCancelled, cancelled.partialReason)
        assertEquals(1, cancelled.received)
        engine.onDismiss()
        val progress = ReceiveEvent.Progress("next", 0L, 1L)
        kotlin.test.assertFailsWith<UploadAborted> {
            engine.receiveUpload(progress) { error("cancelled file must not start") }
        }
        assertFalse(engine.handleInbound(ReceiveEvent.BatchCompleted(1)))
        assertTrue(engine.handleInbound(ReceiveEvent.Started(1)))
        assertEquals(1L, engine.receiveUpload(progress) { 1L })
    }

    @Test
    fun `sender cancellation during reconnect beats the timeout and preserves completed files`() = runTest {
        val engine = buildEngine(scope = backgroundScope)
        engine.handleInbound(ReceiveEvent.Started(2))
        engine.handleInbound(ReceiveEvent.FileCompleted("a", "/a", 0L))
        engine.handleInbound(ReceiveEvent.Progress("b", 20L, null))
        engine.handleInbound(ReceiveEvent.ConnectionLost)
        engine.handleInbound(ReceiveEvent.BatchCompleted(1, senderCancelled = true))
        advanceTimeBy(16_000L)
        val received = assertIs<PeerTransferState.Received>(engine.state.value)
        assertEquals(PartialOutcome.SenderCancelled, received.partialReason)
        assertEquals("/a", assertIs<PerFileStatus.Done>(received.perFile.single()).savedPath)
    }

    @Test
    fun `inbound Started Progress FileCompleted BatchCompleted produces Received`() = runTest {
        val engine = engineInActiveInbound()

        engine.handleInbound(ReceiveEvent.Progress("file.txt", 50L, 100L))
        runCurrent()
        assertIs<PeerTransferState.ActiveInbound>(engine.state.value)

        engine.handleInbound(ReceiveEvent.FileCompleted("file.txt", "/file.txt", 100L))
        runCurrent()
        assertIs<PeerTransferState.ActiveInbound>(engine.state.value)

        engine.handleInbound(ReceiveEvent.BatchCompleted(received = 1))
        runCurrent()

        val state = engine.state.value
        assertIs<PeerTransferState.Received>(state)
        assertEquals(1, state.received)
        assertEquals(1, state.total)
    }

    @Test
    fun `suspension waits for foreground before timing out and aborts an unfinished write`() = runTest {
        val engine = engineInActiveInbound()
        val upload = backgroundScope.launch {
            engine.receiveUpload(ReceiveEvent.Progress("a", 3, 5)) { awaitCancellation() }
        }
        runCurrent()
        engine.receiverBackgrounded()
        engine.handleInbound(ReceiveEvent.ConnectionLost)
        advanceTimeBy(90_000)
        assertIs<PeerTransferState.ActiveInbound>(engine.state.value)
        engine.receiverForegrounded()
        assertEquals(15, assertIs<PeerTransferState.Reconnecting>(engine.state.value).remainingSeconds)
        advanceTimeBy(5_500)
        engine.handleInbound(ReceiveEvent.ConnectionLost)
        assertEquals(10, assertIs<PeerTransferState.Reconnecting>(engine.state.value).remainingSeconds)
        advanceTimeBy(9_501)
        val state = assertIs<PeerTransferState.Error>(engine.state.value)
        assertEquals(TransferErrorReason.ReceiverSuspended, state.reason)
        assertEquals(FailureReason.ReceiverSuspended, assertIs<PerFileStatus.Failed>(state.perFile.single()).reason)
        assertTrue(upload.isCancelled)
        engine.handleInbound(ReceiveEvent.BatchCompleted(1))
        assertEquals(state, engine.state.value)
        engine.onDismiss()
        assertIs<PeerTransferState.Idle>(engine.state.value)
    }

    @Test
    fun `resend within suspension window restores progress and cancels the interrupted outcome`() = runTest {
        val engine = engineInActiveInbound()
        engine.handleInbound(ReceiveEvent.Progress("a", 3, 5))
        engine.receiverBackgrounded()
        engine.receiverForegrounded()
        advanceTimeBy(14_000)
        engine.handleInbound(ReceiveEvent.Progress("a", 1, 5))
        advanceTimeBy(2_000)
        assertEquals(1L, assertIs<PeerTransferState.ActiveInbound>(engine.state.value).receivedBytes)
        engine.handleInbound(ReceiveEvent.FileCompleted("a", "/a", 5))
        engine.handleInbound(ReceiveEvent.BatchCompleted(1))
        assertEquals(1, assertIs<PeerTransferState.Received>(engine.state.value).received)
    }

    @Test
    fun `foreground preserves a completed receipt and does not interrupt a new transfer`() = runTest {
        val engine = engineInActiveInbound()
        engine.receiverBackgrounded()
        engine.handleInbound(ReceiveEvent.FileCompleted("a", "/a", 1))
        engine.handleInbound(ReceiveEvent.BatchCompleted(1))
        engine.receiverForegrounded()
        assertIs<PeerTransferState.Received>(engine.state.value)
        engine.handleInbound(ReceiveEvent.Started(1))
        engine.receiverBackgrounded()
        engine.handleInbound(ReceiveEvent.Started(2))
        engine.receiverForegrounded()
        assertEquals(2, assertIs<PeerTransferState.ActiveInbound>(engine.state.value).totalFiles)
    }

    @Test
    fun `a disconnect before background retains its network error and original deadline`() = runTest {
        val engine = engineInReconnecting()
        advanceTimeBy(7_000L)
        engine.receiverBackgrounded()
        engine.receiverForegrounded()
        advanceTimeBy(8_001L)
        assertEquals(TransferErrorReason.NetworkLost, assertIs<PeerTransferState.Error>(engine.state.value).reason)
    }

    @Test
    fun `onRetryOutbound after ReceiverSuspended does not restart transfer`() = runTest {
        val engine = engineInError()

        engine.onRetryOutbound()
        runCurrent()

        assertIs<PeerTransferState.Error>(
            engine.state.value,
            "State must remain Error when no retryable sources exist",
        )
    }

    @Test
    fun `BatchCompleted with failed CancelledByUser files produces ReceiverCancelled partial reason`() = runTest {
        val engine = buildEngine(scope = backgroundScope)
        engine.handleInbound(ReceiveEvent.Started(2))
        engine.handleInbound(ReceiveEvent.FileCompleted("file.txt", "/file.txt", 100L))
        engine.handleInbound(ReceiveEvent.Failed("skipped.txt", FailureReason.CancelledByUser))
        runCurrent()
        engine.handleInbound(ReceiveEvent.BatchCompleted(received = 1))
        runCurrent()

        val state = engine.state.value
        assertIs<PeerTransferState.Received>(state)
        assertIs<PartialOutcome.ReceiverCancelled>(state.partialReason)
    }

    @Test
    fun `BatchCompleted with unacknowledged files and no cancellations reports skipped files`() = runTest {
        val engine = buildEngine(scope = backgroundScope)
        runCurrent()

        engine.handleInbound(ReceiveEvent.Started(2))
        engine.handleInbound(ReceiveEvent.FileCompleted("file.txt", "/file.txt", 100L))
        runCurrent()
        engine.handleInbound(ReceiveEvent.BatchCompleted(received = 1))
        runCurrent()

        val state = engine.state.value
        assertIs<PeerTransferState.Received>(state)
        assertEquals(PartialOutcome.FilesUnreadable(1), state.partialReason)
    }

    @Test
    fun `onRetryOutbound sends only failed files and skips already succeeded ones`() = runTest {
        val sendCalls = mutableMapOf("a.txt" to 0, "b.txt" to 0, "c.txt" to 0)
        val engine = buildEngine(
            scope = backgroundScope,
            sendOneOverride = { src, onProgress ->
                sendCalls[src.name] = (sendCalls[src.name] ?: 0) + 1
                if (src.name == "b.txt" && sendCalls["b.txt"] == 1) {
                    throw ReceiverWriteFailedException(507)
                }
                onProgress(src.sizeBytes ?: 0L, src.sizeBytes)
            },
        )

        engine.startOutbound(
            listOf(FakeFileSource("a.txt", 100L), FakeFileSource("b.txt", 100L), FakeFileSource("c.txt", 100L)),
        )
        runCurrent()

        val afterFirst = engine.state.value
        assertIs<PeerTransferState.Sent>(afterFirst)
        assertEquals(2, afterFirst.sent)
        assertEquals(3, afterFirst.total)

        engine.onRetryOutbound()
        runCurrent()

        assertEquals(1, sendCalls["a.txt"])
        assertEquals(2, sendCalls["b.txt"])
        assertEquals(1, sendCalls["c.txt"])

        val finalState = engine.state.value
        assertIs<PeerTransferState.Sent>(finalState)
        assertNull(finalState.partialReason)
    }

    @Test
    fun `inbound ReceiveEvent Failed sets perFile entry to Failed`() = runTest {
        val engine = buildEngine(scope = backgroundScope)
        runCurrent()

        engine.handleInbound(ReceiveEvent.Started(1))
        runCurrent()
        engine.handleInbound(ReceiveEvent.Progress("x.txt", 50L, 100L))
        runCurrent()
        engine.handleInbound(ReceiveEvent.Failed("x.txt", FailureReason.ReceiverWriteFailed(null)))
        runCurrent()

        val state = engine.state.value
        assertIs<PeerTransferState.ActiveInbound>(state)
        val xStatus = state.perFile.first { it.name == "x.txt" }
        assertIs<PerFileStatus.Failed>(xStatus)
        assertIs<FailureReason.ReceiverWriteFailed>(xStatus.reason)
    }

    @Test
    fun `inbound ConnectionLost transitions to Reconnecting Inbound`() = runTest {
        val engine = engineInActiveInbound()

        engine.handleInbound(ReceiveEvent.Progress("file.txt", 50L, 100L))
        runCurrent()
        engine.handleInbound(ReceiveEvent.ConnectionLost)
        runCurrent()

        val state = engine.state.value
        assertIs<PeerTransferState.Reconnecting>(state)
        assertEquals(Direction.Inbound, state.direction)
    }

    @Test
    fun `inbound BatchCompleted with received less than total sets partialReason`() = runTest {
        val engine = buildEngine(scope = backgroundScope)
        runCurrent()

        engine.handleInbound(ReceiveEvent.Started(3))
        engine.handleInbound(ReceiveEvent.FileCompleted("a", "/a", 100L))
        engine.handleInbound(ReceiveEvent.FileCompleted("b", "/b", 100L))
        runCurrent()
        engine.handleInbound(ReceiveEvent.BatchCompleted(received = 2))
        runCurrent()

        val state = engine.state.value
        assertIs<PeerTransferState.Received>(state)
        assertEquals(2, state.received)
        assertEquals(3, state.total)
        assertIs<PartialOutcome>(state.partialReason)
    }

    @Test
    fun `onRetryFile resends only the named file`() = runTest {
        val sendCalls = mutableMapOf("a.txt" to 0, "b.txt" to 0, "c.txt" to 0)
        val engine = buildEngine(
            scope = backgroundScope,
            sendOneOverride = { src, onProgress ->
                sendCalls[src.name] = (sendCalls[src.name] ?: 0) + 1
                if (src.name == "b.txt" && sendCalls["b.txt"] == 1) {
                    throw ReceiverWriteFailedException(507)
                }
                onProgress(src.sizeBytes ?: 0L, src.sizeBytes)
            },
        )

        engine.startOutbound(
            listOf(FakeFileSource("a.txt", 100L), FakeFileSource("b.txt", 100L), FakeFileSource("c.txt", 100L)),
        )
        runCurrent()
        assertIs<PeerTransferState.Sent>(engine.state.value)

        engine.onRetryFile("b.txt")
        runCurrent()

        assertEquals(1, sendCalls["a.txt"])
        assertEquals(2, sendCalls["b.txt"])
        assertEquals(1, sendCalls["c.txt"])
    }

    @Test
    fun `partial success with all PeerUnreachable failures produces PartialOutcome PeerUnreachable`() = runTest {
        val engine = buildEngine(
            scope = backgroundScope,
            sendOneOverride = { src, onProgress ->
                if (src.name == "b.txt") throw PeerUnreachableException()
                onProgress(src.sizeBytes ?: 0L, src.sizeBytes)
            },
        )

        engine.startOutbound(listOf(FakeFileSource("a.txt", 100L), FakeFileSource("b.txt", 100L)))
        runCurrent()

        val state = engine.state.value
        assertIs<PeerTransferState.Sent>(state)
        assertEquals(PartialOutcome.PeerUnreachable, state.partialReason)
    }

    @Test
    fun `partial success with all ReceiverWriteFailed produces ReceiverWriteFailed partial`() = runTest {
        val engine = buildEngine(
            scope = backgroundScope,
            sendOneOverride = { src, onProgress ->
                if (src.name == "b.txt") throw ReceiverWriteFailedException(507)
                onProgress(src.sizeBytes ?: 0L, src.sizeBytes)
            },
        )

        engine.startOutbound(listOf(FakeFileSource("a.txt", 100L), FakeFileSource("b.txt", 100L)))
        runCurrent()

        val state = engine.state.value
        assertIs<PeerTransferState.Sent>(state)
        assertEquals(PartialOutcome.ReceiverWriteFailed, state.partialReason)
    }

    @Test
    fun `partial success with heterogeneous failures produces PartialOutcome ConnectionLost`() = runTest {
        val engine = buildEngine(
            scope = backgroundScope,
            sendOneOverride = { src, onProgress ->
                when (src.name) {
                    "b.txt" -> throw PeerUnreachableException()
                    "c.txt" -> throw ReceiverWriteFailedException(507)
                    else -> onProgress(src.sizeBytes ?: 0L, src.sizeBytes)
                }
            },
        )

        engine.startOutbound(
            listOf(FakeFileSource("a.txt", 100L), FakeFileSource("b.txt", 100L), FakeFileSource("c.txt", 100L)),
        )
        runCurrent()

        val state = engine.state.value
        assertIs<PeerTransferState.Sent>(state)
        assertEquals(PartialOutcome.ConnectionLost, state.partialReason)
    }

    @Test
    fun `concurrent startOutbound calls produce one launchBatch`() = runTest {
        var factoryInvocations = 0
        val engine = PeerTransferEngine(
            peer = peer,
            batchSenderFactory = {
                factoryInvocations++
                fakeBatchSender()()
            },
            scope = backgroundScope,
            peerPreferencesStore = FakePeerPreferencesStore(),
        )

        val sourcesA = listOf(FakeFileSource("a.txt", 100L))
        val sourcesB = listOf(FakeFileSource("b.txt", 200L))
        engine.startOutbound(sourcesA)
        engine.startOutbound(sourcesB)
        runCurrent()

        assertEquals(1, factoryInvocations)
        val state = engine.state.value as PeerTransferState.Sent
        assertEquals("a.txt", state.perFile.first().name)
    }

    @Test
    fun `startOutbound returns true when Idle`() = runTest {
        val engine = buildEngine(scope = backgroundScope)

        val result = engine.startOutbound(listOf(FakeFileSource("a.txt", 100L)))
        runCurrent()

        assertTrue(result)
        assertIs<PeerTransferState.Sent>(engine.state.value)
    }

    @Test
    fun `startOutbound returns false when ActiveOutbound`() = runTest {
        val pauseChannel = Channel<Unit>(0)
        val engine = buildEngine(pauseChannel = pauseChannel, scope = backgroundScope)

        engine.startOutbound(listOf(FakeFileSource("a.txt", 100L)))
        runCurrent()
        assertIs<PeerTransferState.ActiveOutbound>(engine.state.value)

        val result = engine.startOutbound(listOf(FakeFileSource("b.txt", 200L)))
        runCurrent()

        assertFalse(result)
        assertIs<PeerTransferState.ActiveOutbound>(engine.state.value)
    }

    @Test
    fun `startOutbound returns false when ActiveInbound`() = runTest {
        val engine = engineInActiveInbound()

        val result = engine.startOutbound(listOf(FakeFileSource("b.txt", 200L)))
        runCurrent()

        assertFalse(result)
        assertIs<PeerTransferState.ActiveInbound>(engine.state.value)
    }

    @Test
    fun `startOutbound returns false when Reconnecting`() = runTest {
        val engine = engineInReconnecting()

        val result = engine.startOutbound(listOf(FakeFileSource("b.txt", 200L)))
        runCurrent()

        assertFalse(result)
        assertIs<PeerTransferState.Reconnecting>(engine.state.value)
    }

    @Test
    fun `startOutbound returns false when Sent`() = runTest {
        val engine = engineInSent()

        val result = engine.startOutbound(listOf(FakeFileSource("b.txt", 200L)))
        runCurrent()

        assertFalse(result)
        assertIs<PeerTransferState.Sent>(engine.state.value)
    }

    @Test
    fun `startOutbound returns false when Received`() = runTest {
        val engine = engineInReceived()

        val result = engine.startOutbound(listOf(FakeFileSource("b.txt", 200L)))
        runCurrent()

        assertFalse(result)
        assertIs<PeerTransferState.Received>(engine.state.value)
    }

    @Test
    fun `startOutbound returns false when Error`() = runTest {
        val engine = engineInError()

        val result = engine.startOutbound(listOf(FakeFileSource("b.txt", 200L)))
        runCurrent()

        assertFalse(result)
        assertIs<PeerTransferState.Error>(engine.state.value)
    }

    @Test
    fun `startOutbound returns false when Cancelled`() = runTest {
        val engine = engineInCancelled()

        val result = engine.startOutbound(listOf(FakeFileSource("b.txt", 200L)))
        runCurrent()

        assertFalse(result)
        assertIs<PeerTransferState.Cancelled>(engine.state.value)
    }

    @Test
    fun `onDismiss from Sent returns to Idle`() = runTest {
        val engine = engineInSent()

        engine.onDismiss()
        runCurrent()

        assertIs<PeerTransferState.Idle>(engine.state.value)
    }
}
