package com.tubetoast.tether.transfer
import com.tubetoast.tether.preferences.FakePeerPreferencesStore
import com.tubetoast.tether.protocol.PeerIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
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
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

@OptIn(ExperimentalCoroutinesApi::class)
class PeerTransferEngineTest {
    private val peer = PeerIdentity("test-peer")

    private fun TestScope.buildEngine(
        pauseChannel: Channel<Unit>? = null,
        sendOneOverride: (suspend (FileSource, (Long, Long) -> Unit) -> Unit)? = null,
        scope: kotlinx.coroutines.CoroutineScope,
        timeSource: TimeSource = testScheduler.timeSource,
        inboundUpdates: InboundUpdates = InboundUpdates(),
    ): PeerTransferEngine = PeerTransferEngine(
        peer = peer,
        inboundUpdates = inboundUpdates,
        batchSenderFactory = fakeBatchSender(sendOneOverride = sendOneOverride, pauseChannel = pauseChannel),
        scope = scope,
        peerPreferencesStore = FakePeerPreferencesStore(),
        timeSource = timeSource,
    )

    private suspend fun TestScope.engineInActiveInbound(
        timeSource: TimeSource = testScheduler.timeSource,
    ): PeerTransferEngine {
        val engine = buildEngine(scope = backgroundScope, timeSource = timeSource)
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
    fun `reconnect fences stale writes and counts only committed files`() = runTest {
        val engine = buildEngine(scope = backgroundScope)
        engine.handleInbound(ReceiveEvent.Started(2))
        engine.handleInbound(ReceiveEvent.FileCompleted("first", "/first", 10L))
        val stale = launch {
            engine.receiveUpload(ReceiveEvent.Progress("second", 0L, 20L), attemptId = 1L) { awaitCancellation() }
        }
        runCurrent()
        assertEquals(1, engine.checkpoint()?.received)
        assertTrue(stale.isActive)
        assertEquals(1, engine.checkpoint(reconnect = true, attemptId = 1L)?.received)
        stale.join()
        assertTrue(stale.isCancelled)
        assertNull(engine.checkpoint()?.received)
        engine.receiveUpload(ReceiveEvent.Progress("second", 0L, 20L), attemptId = 2L) { attempt ->
            assertNull(engine.checkpoint(reconnect = true, attemptId = 1L)?.received)
            attempt.commit(ReceiveEvent.FileCompleted("second", "/second", 20L)) {}
        }
        assertEquals(2, engine.checkpoint(reconnect = true)?.received)
        engine.handleInbound(ReceiveEvent.BatchCompleted(2))
        val result = assertIs<PeerTransferState.Received>(engine.state.value)
        assertEquals(2, result.received)
        assertEquals(2, result.perFile.size)
        assertNull(result.partialReason)
    }

    private class PartialFile : InboundFile {
        override var bytesWritten = 0L
        var aborts = 0

        override fun write(buffer: ByteArray, length: Int) {
            bytesWritten += length
        }

        override fun completion() = error("Unexpected completion")

        override fun commit(onMovedToPhotos: suspend () -> Unit) = error("Unexpected commit")

        override suspend fun abort() {
            aborts++
        }
    }

    private suspend fun PeerTransferEngine.interruptUpload(): PartialFile {
        val partial = PartialFile()
        receiveUpload(ReceiveEvent.Progress("file", 0L, null), attemptId = 1L) {
            it.attach(partial)
            it.append(byteArrayOf(1, 2), 2)
            it.failed(ReceiveEvent.ConnectionLost)
        }
        return partial
    }

    @Test
    fun `regular status samples only its active upload without retiring it`() = runTest {
        val engine = engineInActiveInbound()
        engine.receiveUpload(ReceiveEvent.Progress("file", 0L, 4L), attemptId = 1L) {
            it.attach(PartialFile())
            assertEquals(TransferCheckpoint(0, activeBytes = 0L), engine.checkpoint(attemptId = 1L))

            it.append(byteArrayOf(1, 2), 2)
            assertEquals(TransferCheckpoint(0, activeBytes = 2L), engine.checkpoint(attemptId = 1L))
            assertEquals(TransferCheckpoint(0), engine.checkpoint(attemptId = 2L))
            assertEquals(TransferCheckpoint(0), engine.checkpoint())

            it.append(byteArrayOf(3, 4), 2)
            it.commit(ReceiveEvent.FileCompleted("file", "/file", 4L)) {}
        }
        assertEquals(TransferCheckpoint(1), engine.checkpoint(attemptId = 1L))
    }

    @Test
    fun `sender skipping the last file after a checkpoint closes the receipt immediately`() = runTest {
        for (saved in 0..1) {
            val engine = buildEngine(scope = backgroundScope)
            engine.handleInbound(ReceiveEvent.Started(saved + 1))
            if (saved == 1) engine.handleInbound(ReceiveEvent.FileCompleted("first", "/first", 10L))
            val file = engine.interruptUpload()
            assertEquals(TransferCheckpoint(saved, 2), engine.checkpoint(true, 1))

            assertTrue(engine.handleInbound(ReceiveEvent.BatchCompleted(saved)))
            val receipt = assertIs<PeerTransferState.Received>(engine.state.value)
            assertEquals(saved, receipt.received)
            assertEquals(saved + 1, receipt.total)
            assertEquals(PartialOutcome.FilesUnreadable(1), receipt.partialReason)
            assertEquals(1, file.aborts)
        }
    }

    @Test
    fun `repeated disconnects keep the same sink and timeout aborts it once`() = runTest {
        val engine = engineInActiveInbound()
        val file = engine.interruptUpload()
        assertEquals(TransferCheckpoint(0, 2), engine.checkpoint(true, 1))
        engine.receiveUpload(ReceiveEvent.Progress("file", 2L, null), attemptId = 2L, resumeFrom = 1L) {
            it.append(byteArrayOf(3, 4), 2)
            it.failed(ReceiveEvent.ConnectionLost)
        }
        assertEquals(TransferCheckpoint(0, 4), engine.checkpoint(true, 2))
        assertEquals(0, file.aborts)
        advanceTimeBy(15_001)
        assertEquals(1, file.aborts)
        assertNull(engine.checkpoint(true, 2))
    }

    @Test
    fun `receiver cancel and replacement discard retained bytes before a new transfer`() = runTest {
        val engine = engineInActiveInbound()
        val first = engine.interruptUpload()
        engine.cancelInbound()
        assertEquals(1, first.aborts)
        engine.handleInbound(ReceiveEvent.Started(1))
        val second = engine.interruptUpload()
        engine.handleInbound(ReceiveEvent.Started(1))
        assertEquals(1, second.aborts)
        assertFailsWith<UploadAborted> {
            engine.receiveUpload(ReceiveEvent.Progress("file", 2L, null), attemptId = 2L, resumeFrom = 1L) {
                error("Stale resume admitted")
            }
        }
    }

    @Test
    fun `engine shutdown closes a retained sink even without an active request`() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        val engine = buildEngine(scope = scope)
        engine.handleInbound(ReceiveEvent.Started(1))
        val file = engine.interruptUpload()
        scope.cancel()
        runCurrent()
        assertEquals(1, file.aborts)
    }

    @Test
    fun `a late upload cannot replace or duplicate its retry`() = runTest {
        val engine = engineInActiveInbound()
        val progress = ReceiveEvent.Progress("file", 0L, 10L)
        val completed = ReceiveEvent.FileCompleted("file", "/file", 10L)

        suspend fun rejectLateUpload() {
            val failure = assertFailsWith<UploadAborted> {
                engine.receiveUpload(progress, attemptId = 1L) { error("retired upload admitted") }
            }
            assertFalse(failure.receiverCancelled)
        }
        repeat(2) { assertEquals(0, engine.checkpoint(reconnect = true, attemptId = 1L)?.received) }
        engine.receiveUpload(progress, attemptId = 2L) { retry ->
            rejectLateUpload()
            retry.commit(completed) {}
        }
        rejectLateUpload()
        assertEquals(1, engine.checkpoint()?.received)
        engine.handleInbound(ReceiveEvent.BatchCompleted(1))
        engine.handleInbound(ReceiveEvent.Started(1))
        engine.receiveUpload(progress, attemptId = 1L) { it.commit(completed) {} }
        assertEquals(1, engine.checkpoint()?.received)
    }

    @Test
    fun `extra reconnect attempts expire the transfer instead of evicting retired upload IDs`() = runTest {
        val engine = buildEngine(scope = backgroundScope)
        engine.handleInbound(ReceiveEvent.Started(Int.MAX_VALUE))
        repeat(MAX_FILE_RETRIES + 1) { index ->
            repeat(2) { assertEquals(0, engine.checkpoint(reconnect = true, attemptId = index.toLong())?.received) }
        }
        assertNull(engine.checkpoint(reconnect = true, attemptId = Long.MAX_VALUE)?.received)
        assertEquals(TransferErrorReason.NetworkLost, assertIs<PeerTransferState.Error>(engine.state.value).reason)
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
    fun `completed transfer cleanup preserves the next claimed outbound`() = runTest {
        lateinit var engine: PeerTransferEngine
        val allowSecondBegin = CompletableDeferred<Unit>()
        var secondClaimed = false
        val tracker = DefaultTransferActivityTracker(
            scope = backgroundScope,
            onLastExit = {
                if (!secondClaimed) {
                    assertIs<PeerTransferState.Sent>(engine.state.value)
                    engine.onDismiss()
                    assertTrue(engine.startOutbound(listOf(FakeFileSource("second", 20L))))
                    secondClaimed = true
                }
            },
        )
        engine = PeerTransferEngine(
            peer = peer,
            inboundUpdates = InboundUpdates(),
            batchSenderFactory = {
                BatchSender(
                    beginTransfer = { _, _ ->
                        if (secondClaimed) allowSecondBegin.await()
                        true
                    },
                    sendOne = { _, _, _ -> },
                    connectionMonitor = FakeConnectionMonitor(),
                    tracker = tracker,
                    dispatcher = StandardTestDispatcher(testScheduler),
                )
            },
            scope = backgroundScope,
            peerPreferencesStore = FakePeerPreferencesStore(),
        )

        assertTrue(engine.startOutbound(listOf(FakeFileSource("first", 10L))))
        runCurrent()
        assertIs<PeerTransferState.ActiveOutbound.Claimed>(engine.state.value)

        allowSecondBegin.complete(Unit)
        runCurrent()
        assertIs<PeerTransferState.Sent>(engine.state.value)
    }

    @Test
    fun `a new transfer waits for the cancelled transfer end and keeps its claimed state`() = runTest {
        val frames = mutableListOf<String>()
        val finish = CompletableDeferred<Unit>()
        val engine = PeerTransferEngine(
            peer = peer,
            inboundUpdates = InboundUpdates(),
            batchSenderFactory = {
                BatchSender(
                    beginTransfer = { _, _ -> frames.add("begin") },
                    sendOne = { source, _, _ -> if (source.name == "first") awaitCancellation() },
                    endTransfer = { _, cancelled ->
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
            inboundUpdates = InboundUpdates(),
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

        fun action() = OpenTarget.forFiles(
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
            timeSource = testScheduler.timeSource,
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
        val aborted = assertFailsWith<UploadAborted> {
            engine.receiveUpload(progress) { error("cancelled file must not start") }
        }
        assertTrue(aborted.receiverCancelled)
        assertFalse(engine.handleInbound(ReceiveEvent.BatchCompleted(1)))
        assertTrue(engine.handleInbound(ReceiveEvent.Started(1)))
        assertEquals(1L, engine.receiveUpload(progress) { 1L })
    }

    @Test
    fun `an end probe before or after socket failure preserves the pending file and reconnect deadline`() = runTest {
        val probe = ReceiveEvent.BatchCompleted(0)
        for (first in listOf(probe, ReceiveEvent.ConnectionLost)) {
            val engine = engineInActiveInbound()
            engine.handleInbound(ReceiveEvent.Progress("pending", 2, 4))
            assertTrue(engine.handleInbound(first))
            assertIs<PeerTransferState.Reconnecting>(engine.state.value)
            advanceTimeBy(5_500)
            val second = if (first == probe) ReceiveEvent.ConnectionLost else probe
            assertTrue(engine.handleInbound(second))
            advanceTimeBy(9_501)
            val error = assertIs<PeerTransferState.Error>(engine.state.value)
            assertEquals(TransferErrorReason.NetworkLost, error.reason)
            assertEquals(PerFileStatus.Failed("pending", 4, FailureReason.NetworkLost), error.perFile.single())
        }
    }

    @Test
    fun `a clean skip without an upload closes the transfer immediately`() = runTest {
        val engine = engineInActiveInbound()
        assertTrue(engine.handleInbound(ReceiveEvent.BatchCompleted(0)))
        val receipt = assertIs<PeerTransferState.Received>(engine.state.value)
        assertEquals(PartialOutcome.FilesUnreadable(1), receipt.partialReason)
        assertTrue(receipt.perFile.isEmpty())
    }

    @Test
    fun `a silent upload enters reconnect before its socket closes`() = runTest {
        val engine = engineInActiveInbound()
        val upload = backgroundScope.launch {
            engine.receiveUpload(ReceiveEvent.Progress("pending", 0L, 4L), attemptId = 1L) { awaitCancellation() }
        }
        runCurrent()
        repeat(3) {
            advanceTimeBy(4_000)
            assertEquals(0L, engine.checkpoint(attemptId = 1L)?.activeBytes)
            assertIs<PeerTransferState.ActiveInbound>(engine.state.value)
        }
        advanceTimeBy(5_001)
        val reconnecting = assertIs<PeerTransferState.Reconnecting>(engine.state.value)
        assertEquals(Direction.Inbound, reconnecting.direction)
        assertEquals(15, reconnecting.remainingSeconds)
        assertTrue(upload.isActive)
        advanceTimeBy(15_000)
        val error = assertIs<PeerTransferState.Error>(engine.state.value)
        assertEquals(TransferErrorReason.NetworkLost, error.reason)
        assertTrue(upload.isCancelled)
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
        assertEquals("/a", assertIs<PerFileStatus.Done>(received.perFile.first()).savedPath)
        assertEquals(PerFileStatus.Failed("b", null, FailureReason.TransferCancelled), received.perFile.last())
    }

    @Test
    fun `timeout aborts a stalled writer and ignores all late callbacks in the replacement transfer`() = runTest {
        val engine = engineInActiveInbound()
        val progress = ReceiveEvent.Progress("late", 1, 4)
        val attempt = CompletableDeferred<InboundUploads.Attempt>()
        val upload = backgroundScope.launch {
            engine.receiveUpload(progress) {
                attempt.complete(it)
                awaitCancellation()
            }
        }
        val stale = attempt.await()
        advanceTimeBy(75_001L)
        assertTrue(upload.isCancelled)
        assertEquals(TransferErrorReason.NetworkLost, assertIs<PeerTransferState.Error>(engine.state.value).reason)
        val late = assertFailsWith<UploadAborted> { engine.receiveUpload(progress) { error("expired") } }
        assertFalse(late.receiverCancelled)
        assertTrue(engine.handleInbound(ReceiveEvent.Started(1)))
        val replacement = engine.state.value
        assertFailsWith<UploadAborted> { stale.progress(progress) }
        assertFailsWith<UploadAborted> {
            stale.commit(ReceiveEvent.FileCompleted("late", "/late", 4)) { error("stale commit") }
        }
        stale.failed(ReceiveEvent.Failed("late", FailureReason.ReceiverWriteFailed(500)))
        assertEquals(replacement, engine.state.value)
    }

    @Test
    fun `receiver cancel preserves only the known interrupted file through a delayed storage lookup`() = runTest {
        val engine = buildEngine(scope = backgroundScope)
        engine.handleInbound(ReceiveEvent.Started(3, saveLocation = "/old"))
        val attempt = CompletableDeferred<InboundUploads.Attempt>()
        val upload = backgroundScope.launch {
            engine.receiveUpload(ReceiveEvent.Progress("late", 0, 4)) {
                attempt.complete(it)
                awaitCancellation()
            }
        }
        val stale = attempt.await()
        assertEquals("/old", stale.saveLocation)
        engine.onCancel()
        val cancelled = assertIs<PeerTransferState.Received>(engine.state.value)
        assertEquals(PerFileStatus.Failed("late", 4, FailureReason.TransferCancelled), cancelled.perFile.single())
        assertEquals(0, cancelled.received)
        assertFalse(engine.handleInbound(ReceiveEvent.BatchCompleted(0)))
        assertEquals(cancelled, engine.state.value)
        upload.join()
        assertTrue(upload.isCancelled)
        engine.handleInbound(ReceiveEvent.Started(1, saveLocation = "/new"))
        stale.failed(ReceiveEvent.ConnectionLost)
        assertFailsWith<UploadAborted> {
            stale.commit(ReceiveEvent.FileCompleted("late", "/late", 4)) { error("stale commit") }
        }
        val active = assertIs<PeerTransferState.ActiveInbound>(engine.state.value)
        assertTrue(active.perFile.isEmpty())
        assertEquals("/new", active.saveLocation)
    }

    @Test
    fun `an unacknowledged committed file remains on the receipt after repeated end frames`() = runTest {
        val engine = engineInActiveInbound()
        engine.handleInbound(ReceiveEvent.FileCompleted("ok", "/ok", 4))
        repeat(2) { assertTrue(engine.handleInbound(ReceiveEvent.BatchCompleted(0))) }
        val receipt = assertIs<PeerTransferState.Received>(engine.state.value)
        assertEquals(1, receipt.received)
        assertEquals("/ok", assertIs<PerFileStatus.Done>(receipt.perFile.single()).savedPath)
        assertEquals(PartialOutcome.ConnectionLost, receipt.partialReason)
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
    fun `foreground after the deadline aborts an unfinished write immediately`() = runTest {
        val time = TestTimeSource()
        val engine = buildEngine(scope = backgroundScope, timeSource = time)
        engine.handleInbound(ReceiveEvent.Started(2))
        engine.handleInbound(ReceiveEvent.FileCompleted("saved", "/saved", 1))
        val upload = backgroundScope.async {
            engine.receiveUpload(ReceiveEvent.Progress("a", 3, 5)) { awaitCancellation() }
        }
        runCurrent()
        engine.receiverBackgrounded()
        engine.handleInbound(ReceiveEvent.ConnectionLost)
        engine.handleInbound(ReceiveEvent.BatchCompleted(1))
        time += 90.seconds
        assertIs<PeerTransferState.ActiveInbound>(engine.state.value)
        engine.receiverForegrounded()
        val state = assertIs<PeerTransferState.Error>(engine.state.value)
        assertEquals(TransferErrorReason.ReceiverSuspended, state.reason)
        assertEquals("/saved", assertIs<PerFileStatus.Done>(state.perFile.first()).savedPath)
        assertEquals(FailureReason.ReceiverSuspended, assertIs<PerFileStatus.Failed>(state.perFile.last()).reason)
        val aborted = assertFailsWith<UploadAborted> { upload.await() }
        assertFalse(aborted.receiverCancelled)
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
        advanceTimeBy(7_500)
        engine.receiverBackgrounded()
        engine.receiverForegrounded()
        assertEquals(8, assertIs<PeerTransferState.Reconnecting>(engine.state.value).remainingSeconds)
        advanceTimeBy(7_000)
        engine.handleInbound(ReceiveEvent.Progress("a", 1, 5))
        advanceTimeBy(2_000)
        assertEquals(1L, assertIs<PeerTransferState.ActiveInbound>(engine.state.value).receivedBytes)
        engine.handleInbound(ReceiveEvent.FileCompleted("a", "/a", 5))
        engine.handleInbound(ReceiveEvent.BatchCompleted(1))
        assertEquals(1, assertIs<PeerTransferState.Received>(engine.state.value).received)
    }

    @Test
    fun `short foreground return times out at the original deadline`() = runTest {
        val engine = engineInActiveInbound()
        engine.receiverBackgrounded()
        advanceTimeBy(7_500)
        engine.receiverForegrounded()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(7, assertIs<PeerTransferState.Reconnecting>(engine.state.value).remainingSeconds)
        engine.receiverForegrounded()
        advanceTimeBy(7_001)
        assertEquals(
            TransferErrorReason.ReceiverSuspended,
            assertIs<PeerTransferState.Error>(engine.state.value).reason,
        )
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
        val time = TestTimeSource()
        val engine = engineInActiveInbound(time)
        engine.handleInbound(ReceiveEvent.ConnectionLost)
        time += 7.seconds
        engine.receiverBackgrounded()
        time += 8.seconds
        engine.receiverForegrounded()
        assertEquals(TransferErrorReason.NetworkLost, assertIs<PeerTransferState.Error>(engine.state.value).reason)
    }

    @Test
    fun `cancel cannot replace an expired reconnect outcome before the timer runs`() = runTest {
        val time = TestTimeSource()
        val engine = engineInActiveInbound(time)
        engine.handleInbound(ReceiveEvent.ConnectionLost)
        time += 15.seconds

        assertFalse(engine.cancelInbound())
        assertEquals(TransferErrorReason.NetworkLost, assertIs<PeerTransferState.Error>(engine.state.value).reason)
    }

    @Test
    fun `expired reconnect rejects checkpoints and resumed writes before the timer runs`() = runTest {
        val time = TestTimeSource()
        for (resumeWithoutCheckpoint in listOf(false, true)) {
            val engine = engineInActiveInbound(time)
            val file = engine.interruptUpload()
            assertEquals(TransferCheckpoint(0, 2), engine.checkpoint(true, 1))
            time += 15.seconds
            if (resumeWithoutCheckpoint) {
                val aborted = assertFailsWith<UploadAborted> {
                    engine.receiveUpload(ReceiveEvent.Progress("file", 2L, null), attemptId = 2L, resumeFrom = 1L) {
                        error("Expired resume admitted")
                    }
                }
                assertFalse(aborted.receiverCancelled)
            } else {
                assertNull(engine.checkpoint(true, 1))
            }
            assertEquals(1, file.aborts)
        }
    }

    @Test
    fun `a new batch settles the expired reconnect before replacing it`() = runTest {
        val time = TestTimeSource()
        val updates = InboundUpdates()
        val observed = mutableListOf<InboundUpdate>()
        backgroundScope.launch { updates.events.toList(observed) }
        runCurrent()
        val engine = buildEngine(scope = backgroundScope, timeSource = time, inboundUpdates = updates)
        engine.handleInbound(ReceiveEvent.Started(1))
        engine.handleInbound(ReceiveEvent.ConnectionLost)
        time += 15.seconds
        val next = ReceiveEvent.Started(2)
        assertTrue(engine.handleInbound(next))
        runCurrent()
        assertEquals(listOf(ReceiveEvent.TimedOut, next), observed.takeLast(2).map { it.event })
        assertEquals(2, assertIs<PeerTransferState.ActiveInbound>(engine.state.value).totalFiles)
    }

    @Test
    fun `an existing upload cannot report progress or commit after the reconnect deadline`() = runTest {
        for (committing in listOf(false, true)) {
            val time = TestTimeSource()
            val updates = InboundUpdates()
            val observed = mutableListOf<InboundUpdate>()
            val observer = backgroundScope.launch { updates.events.toList(observed) }
            runCurrent()
            val engine = buildEngine(scope = backgroundScope, timeSource = time, inboundUpdates = updates)
            engine.handleInbound(ReceiveEvent.Started(2))
            engine.handleInbound(ReceiveEvent.FileCompleted("saved", "/saved", 1))
            val partial = PartialFile()
            val progress = ReceiveEvent.Progress("pending", 0, 4)
            assertFailsWith<UploadAborted> {
                engine.receiveUpload(progress) { attempt ->
                    attempt.attach(partial)
                    engine.receiverBackgrounded()
                    engine.receiverForegrounded()
                    time += 15.seconds
                    if (committing) {
                        attempt.commit(ReceiveEvent.FileCompleted("pending", "/pending", 4)) { error("Expired commit") }
                    } else {
                        attempt.progress(progress.copy(receivedBytes = 2))
                    }
                }
            }
            runCurrent()
            val state = assertIs<PeerTransferState.Error>(engine.state.value)
            assertEquals(TransferErrorReason.ReceiverSuspended, state.reason)
            assertEquals("/saved", assertIs<PerFileStatus.Done>(state.perFile.first()).savedPath)
            assertEquals(1, partial.aborts)
            assertEquals(InboundUpdate(peer, ReceiveEvent.ReceiverSuspended, state), observed.last())
            observer.cancel()
        }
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
        assertTrue(assertIs<PerFileStatus.Failed>(state.perFile.last()).cancelledByUser)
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
                onProgress(src.sizeBytes ?: 0L, src.sizeBytes ?: 0L)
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
    fun `an unconfirmed end never makes a committed file eligible for another upload`() = runTest {
        var uploads = 0
        val engine = PeerTransferEngine(
            peer = peer,
            inboundUpdates = InboundUpdates(),
            scope = backgroundScope,
            peerPreferencesStore = FakePeerPreferencesStore(),
            batchSenderFactory = {
                BatchSender(
                    sendOne = { _, _, _ -> uploads++ },
                    endTransfer = { _, _ -> throw PeerUnreachableException() },
                    connectionMonitor = FakeConnectionMonitor(),
                    dispatcher = StandardTestDispatcher(testScheduler),
                )
            },
        )
        engine.startOutbound(listOf(FakeFileSource("confirmed", 1)))
        runCurrent()
        val failure = assertIs<PeerTransferState.Error>(engine.state.value)
        assertEquals(1, failure.sent)
        engine.onRetryOutbound()
        engine.onRetryFile("confirmed")
        runCurrent()
        assertEquals(1, uploads)
        assertEquals(failure, engine.state.value)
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
                onProgress(src.sizeBytes ?: 0L, src.sizeBytes ?: 0L)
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
                onProgress(src.sizeBytes ?: 0L, src.sizeBytes ?: 0L)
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
                onProgress(src.sizeBytes ?: 0L, src.sizeBytes ?: 0L)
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
                    else -> onProgress(src.sizeBytes ?: 0L, src.sizeBytes ?: 0L)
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
            inboundUpdates = InboundUpdates(),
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
