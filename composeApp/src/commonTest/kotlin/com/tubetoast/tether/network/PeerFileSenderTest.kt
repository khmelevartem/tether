package com.tubetoast.tether.network

import com.tubetoast.tether.discovery.DiscoveredDevicesStore
import com.tubetoast.tether.protocol.Device
import com.tubetoast.tether.transfer.BatchOutcome
import com.tubetoast.tether.transfer.BatchProgress
import com.tubetoast.tether.transfer.BatchSender
import com.tubetoast.tether.transfer.FakeFileSource
import com.tubetoast.tether.transfer.FileSource
import com.tubetoast.tether.transfer.PerFileStatus
import com.tubetoast.tether.transfer.TransferErrorReason
import com.tubetoast.tether.transfer.UnreadableSourceException
import com.tubetoast.tether.transfer.UploadInterruptedException
import com.tubetoast.tether.transfer.toPeerIdentity
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.io.readByteArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PeerFileSenderTest {
    private val device = Device(name = "test-peer", host = "127.0.0.1", port = 9090, fingerprint = "fp-test")
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

    private fun TestScope.mockHttp(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) =
        HttpClient(MockEngine) {
            install(ContentNegotiation) { json() }
            install(HttpTimeout)
            engine {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler(handler)
            }
        }

    private suspend fun OutgoingContent.ReadChannelContent.readUpload() = readFrom().readRemaining().readByteArray()

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `sender follows the receiver even after copying the entire body`() = runTest {
        val store = DiscoveredDevicesStore().also { it.upsert(device) }
        val copied = CompletableDeferred<String>()
        val saved = CompletableDeferred<Unit>()
        var receiverBytes: Long? = null
        val http = mockHttp { request ->
            when (request.url.encodedPath) {
                "/upload" -> {
                    assertEquals(10, (request.body as OutgoingContent.ReadChannelContent).readUpload().size)
                    copied.complete(requireNotNull(request.headers[UPLOAD_HEADER]))
                    saved.await()
                    respond("""{"savedPath":"/s"}""", headers = jsonHeaders)
                }
                "/transfer-status" -> {
                    assertNull(request.url.parameters["reconnect"])
                    assertEquals(copied.await(), request.headers[UPLOAD_HEADER])
                    respond(
                        """{"received":0}""",
                        headers = headersOf(
                            HttpHeaders.ContentType to listOf("application/json"),
                            OFFSET_HEADER to listOfNotNull(receiverBytes?.toString()),
                        ),
                    )
                }
                else -> respond("", headers = jsonHeaders)
            }
        }
        val client = FileClient(http, senderFingerprint = "ab".repeat(32))
        val sender = PeerFileSender(device.toPeerIdentity(), client, store)
        val batch = BatchSender(
            sendOne = sender::send,
            beginTransfer = sender::beginTransfer,
            endTransfer = sender::endTransfer,
            connectionMonitor = sender,
            dispatcher = StandardTestDispatcher(testScheduler),
        )
        val progress = mutableListOf<BatchProgress>()
        try {
            val transfer = async { batch.run(listOf(FakeFileSource("file", 10L))) { progress += it } }
            copied.await()
            advanceTimeBy(1_200)
            assertEquals(0L, assertIs<BatchProgress.Sending>(progress.last()).sentBytes)

            receiverBytes = 3L
            advanceTimeBy(1_000)
            val partial = assertIs<BatchProgress.Sending>(progress.last())
            assertEquals(3L, partial.sentBytes)
            assertEquals(3L, assertIs<PerFileStatus.InProgress>(partial.perFile.single()).bytesDone)

            receiverBytes = 10L
            advanceTimeBy(1_000)
            val pendingSave = assertIs<BatchProgress.Sending>(progress.last())
            assertEquals(10L, assertIs<PerFileStatus.InProgress>(pendingSave.perFile.single()).bytesDone)
            assertFalse(transfer.isCompleted)

            saved.complete(Unit)
            assertEquals(BatchOutcome.AllSent, transfer.await())
            assertIs<PerFileStatus.Done>(assertIs<BatchProgress.Completed>(progress.last()).perFile.single())
        } finally {
            http.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `sender reports local progress when the receiver does not track the upload`() = runTest {
        val store = DiscoveredDevicesStore().also { it.upsert(device) }
        val copied = CompletableDeferred<Unit>()
        val saved = CompletableDeferred<Unit>()
        val http = mockHttp { request ->
            when (request.url.encodedPath) {
                "/upload" -> {
                    assertEquals(10, (request.body as OutgoingContent.ReadChannelContent).readUpload().size)
                    copied.complete(Unit)
                    saved.await()
                    respond("""{"savedPath":"/s"}""", headers = jsonHeaders)
                }
                "/transfer-status" -> respond("", status = HttpStatusCode.NoContent)
                else -> respond("", headers = jsonHeaders)
            }
        }
        val client = FileClient(http, senderFingerprint = "ab".repeat(32))
        val sender = PeerFileSender(device.toPeerIdentity(), client, store)
        val batch = BatchSender(
            sendOne = sender::send,
            beginTransfer = sender::beginTransfer,
            endTransfer = sender::endTransfer,
            connectionMonitor = sender,
            dispatcher = StandardTestDispatcher(testScheduler),
        )
        val progress = mutableListOf<BatchProgress>()
        try {
            val transfer = async { batch.run(listOf(FakeFileSource("file", 10L))) { progress += it } }
            copied.await()
            advanceTimeBy(1_200)
            val pendingSave = assertIs<BatchProgress.Sending>(progress.last())
            assertEquals(10L, pendingSave.sentBytes)
            assertEquals(10L, assertIs<PerFileStatus.InProgress>(pendingSave.perFile.single()).bytesDone)
            assertFalse(transfer.isCompleted)
            saved.complete(Unit)
            assertEquals(BatchOutcome.AllSent, transfer.await())
        } finally {
            http.close()
        }
    }

    private suspend fun TestScope.interruptedTransfer(
        received: Int,
        status: HttpStatusCode = HttpStatusCode.OK,
        sameAddress: Boolean = false,
        offset: Long? = null,
        uploads: MutableList<List<Byte>> = mutableListOf(),
        progress: MutableList<BatchProgress.Sending> = mutableListOf(),
    ): Pair<BatchOutcome, List<HttpRequestData>> {
        val store = DiscoveredDevicesStore().also { it.upsert(device) }
        val requests = mutableListOf<HttpRequestData>()
        val http = mockHttp { request ->
            requests += request
            (request.body as? OutgoingContent.ReadChannelContent)?.let { uploads.add(it.readUpload().toList()) }
            if (request.url.parameters["name"] == "b" && requests.size == 3) {
                store.clear()
                error("socket closed")
            }
            if (request.url.encodedPath == "/transfer-status") {
                val fingerprint = if (!sameAddress &&
                    request.url.port == device.port
                ) {
                    "another-peer"
                } else {
                    device.fingerprint!!
                }
                respond(
                    """{"received":$received}""",
                    status,
                    headersOf(
                        HttpHeaders.ContentType to listOf("application/json"),
                        FINGERPRINT_HEADER to listOf(fingerprint),
                        OFFSET_HEADER to listOfNotNull(offset?.toString()),
                    ),
                )
            } else {
                respond("""{"savedPath":"/s"}""", headers = jsonHeaders)
            }
        }
        val client = FileClient(http, senderFingerprint = "ab".repeat(32))
        val sender = PeerFileSender(device.toPeerIdentity(), client, store)
        val batch = BatchSender(
            sendOne = sender::send,
            beginTransfer = sender::beginTransfer,
            endTransfer = sender::endTransfer,
            connectionMonitor = sender,
            dispatcher = StandardTestDispatcher(testScheduler),
        )
        val countdown = mutableListOf<Int>()
        val outcome = batch.run(listOf(FakeFileSource("a", 1), FakeFileSource("b", 2), FakeFileSource("c", 3))) {
            if (it is BatchProgress.Sending) progress += it
            if (it is BatchProgress.Reconnecting) {
                countdown += it.remainingSeconds
                if (!sameAddress && it.remainingSeconds == 13) store.upsert(device.copy(port = 9091))
            }
        }
        http.close()
        assertEquals(if (sameAddress) listOf(15) else listOf(15, 14, 13), countdown)
        val expectedPort = if (sameAddress) device.port else 9091
        assertEquals(
            expectedPort,
            store.devices.value
                .single()
                .port,
        )
        val probes = requests.filter { it.url.encodedPath == "/transfer-status" }
        assertTrue(probes.all { it.headers[RECEIVER_HEADER] == device.fingerprint })
        val resumed = requests.drop(3).filterNot { it in probes }
        assertTrue(resumed.all { it.url.port == expectedPort })
        val probe = probes.last()
        assertEquals("true", probe.url.parameters["reconnect"])
        val interruptedAttempt = requests[2].headers[UPLOAD_HEADER]
        assertTrue(interruptedAttempt != null)
        assertEquals(interruptedAttempt, probe.headers[UPLOAD_HEADER])
        assertTrue(resumed.none { it.headers[UPLOAD_HEADER] == interruptedAttempt })
        if (outcome !is BatchOutcome.Failed) assertEquals("/transfer-end", requests.last().url.encodedPath)
        return outcome to requests
    }

    @Test
    fun `the next upload starts at the retained byte and only sends the suffix`() = runTest {
        val bodies = mutableListOf<List<Byte>>()
        val progress = mutableListOf<BatchProgress.Sending>()
        val (outcome, requests) = interruptedTransfer(1, offset = 1L, uploads = bodies, progress = progress)
        assertEquals(BatchOutcome.AllSent, outcome)
        val uploads = requests.filter { it.url.encodedPath == "/upload" }
        assertEquals(uploads[1].headers[UPLOAD_HEADER], uploads[2].headers[RESUME_HEADER])
        assertEquals("1", uploads[2].headers[OFFSET_HEADER])
        assertEquals(1L, uploads[2].body.contentLength)
        assertEquals(listOf<Byte>(1), bodies[2])
        assertNull(uploads[3].headers[RESUME_HEADER])
        assertNull(uploads[3].headers[OFFSET_HEADER])
        assertEquals(listOf<Byte>(0, 1, 2), bodies[3])
        val resumed = progress.last { it.currentFile == "b" }
        assertEquals(2L, resumed.sentBytes)
        assertEquals(1L, (resumed.perFile[1] as PerFileStatus.InProgress).bytesDone)
        assertNull(resumed.bytesPerSec)
        assertEquals(3L, progress.last().sentBytes)
    }

    @Test
    fun `a checkpoint beyond the sent data stops the batch`() = runTest {
        val (outcome, requests) = interruptedTransfer(1, offset = 3L)
        assertEquals(BatchOutcome.Failed(TransferErrorReason.NetworkLost, 1), outcome)
        assertEquals(listOf("a", "b"), requests.mapNotNull { it.url.parameters["name"] })
    }

    @Test
    fun `a committed upload cannot also report a partial file`() = runTest {
        val (outcome, requests) = interruptedTransfer(2, offset = 1L)
        assertEquals(BatchOutcome.Failed(TransferErrorReason.NetworkLost, 1), outcome)
        assertEquals(listOf("a", "b"), requests.mapNotNull { it.url.parameters["name"] })
    }

    @Test
    fun `broken socket retries only the interrupted file on the rediscovered port`() = runTest {
        val (outcome, requests) = interruptedTransfer(received = 1)
        assertEquals(BatchOutcome.AllSent, outcome)
        assertEquals(listOf("a", "b", "b", "c"), requests.mapNotNull { it.url.parameters["name"] })
        assertEquals("3", requests.last().url.parameters["sentFiles"])
    }

    @Test
    fun `a matching receiver can reconnect before discovery resolves its address`() = runTest {
        val (outcome, requests) = interruptedTransfer(received = 1, sameAddress = true)
        assertEquals(BatchOutcome.AllSent, outcome)
        assertEquals(listOf("a", "b", "b", "c"), requests.mapNotNull { it.url.parameters["name"] })
    }

    @Test
    fun `sender still reports cancellation when the receiver disappears from discovery`() = runTest {
        val store = DiscoveredDevicesStore().also { it.upsert(device) }
        val requests = mutableListOf<HttpRequestData>()
        mockHttp { request ->
            requests += request
            respond("")
        }.use { http ->
            val sender =
                PeerFileSender(device.toPeerIdentity(), FileClient(http, senderFingerprint = "ab".repeat(32)), store)
            assertTrue(sender.beginTransfer(1, 4L))
            store.clear()

            sender.endTransfer(sentFiles = 0, cancelled = true)
            val end = requests.last()
            assertEquals("/transfer-end", end.url.encodedPath)
            assertEquals(device.port, end.url.port)
            assertEquals(device.fingerprint, end.headers[RECEIVER_HEADER])
            assertEquals("true", end.url.parameters["cancelled"])
        }
    }

    @Test
    fun `lost acknowledgement does not replay a committed file`() = runTest {
        val (outcome, requests) = interruptedTransfer(received = 2)
        assertEquals(BatchOutcome.AllSent, outcome)
        assertEquals(listOf("a", "b", "c"), requests.mapNotNull { it.url.parameters["name"] })
        assertEquals("3", requests.last().url.parameters["sentFiles"])
    }

    @Test
    fun `receiver cancellation during a disconnect stops the queue on reconnect`() = runTest {
        val (outcome, requests) = interruptedTransfer(received = 1, status = HttpStatusCode.Conflict)
        assertEquals(BatchOutcome.Cancelled(1, listOf("b", "c")), outcome)
        assertEquals(listOf("a", "b"), requests.mapNotNull { it.url.parameters["name"] })
        assertEquals("1", requests.last().url.parameters["sentFiles"])
    }

    @Test
    fun `a partial transfer carries local fingerprint on each request and ends before completion`() = runTest {
        val store = DiscoveredDevicesStore().also { it.upsert(device) }
        val fingerprint = "ab".repeat(32)
        val requests = mutableListOf<HttpRequestData>()
        val http = mockHttp { request ->
            requests += request
            (request.body as? OutgoingContent.ReadChannelContent)?.readUpload()
            respond("""{"savedPath":"/s"}""", headers = jsonHeaders)
        }
        val sender = PeerFileSender(device.toPeerIdentity(), FileClient(http, senderFingerprint = fingerprint), store)
        val batch = BatchSender(
            sendOne = sender::send,
            beginTransfer = sender::beginTransfer,
            endTransfer = sender::endTransfer,
            connectionMonitor = sender,
            dispatcher = StandardTestDispatcher(testScheduler),
        )
        val files = listOf(FakeFileSource("a", 4L), FakeFileSource("b", 6L), FakeFileSource("c", 2L))
        batch.run(files, { it.name == "b" }) {
            if (it is BatchProgress.Completed) assertEquals("/transfer-end", requests.last().url.encodedPath)
        }
        http.close()
        assertEquals(
            listOf("/transfer-begin", "/upload", "/upload", "/transfer-end"),
            requests.map { it.url.encodedPath },
        )
        requests.forEach { assertEquals(fingerprint, it.headers["X-Tether-Fingerprint"]) }
        assertEquals("3", requests.first().url.parameters["totalFiles"])
        assertEquals("12", requests.first().url.parameters["totalBytes"])
        assertEquals("2", requests.last().url.parameters["sentFiles"])
        assertEquals("false", requests.last().url.parameters["cancelled"])
    }

    private suspend fun TestScope.retryEnd(second: HttpStatusCode): BatchProgress.Completed {
        val requests = mutableListOf<HttpRequestData>()
        val http = mockHttp { request ->
            requests += request
            respond("", if (requests.size == 1) HttpStatusCode.ServiceUnavailable else second)
        }
        val store = DiscoveredDevicesStore().also { it.upsert(device) }
        val sender =
            PeerFileSender(device.toPeerIdentity(), FileClient(http, senderFingerprint = "ab".repeat(32)), store)
        var uploads = 0
        val batch = BatchSender(
            sendOne = { _, _, _ -> uploads++ },
            endTransfer = sender::endTransfer,
            connectionMonitor = sender,
            dispatcher = StandardTestDispatcher(testScheduler),
        )
        val terminal = mutableListOf<BatchProgress.Completed>()
        try {
            batch.run(listOf(FakeFileSource("confirmed", 1))) { if (it is BatchProgress.Completed) terminal.add(it) }
        } finally {
            http.close()
        }
        assertEquals(1, uploads)
        assertEquals(2, requests.size)
        assertEquals(requests.first().url, requests.last().url)
        assertEquals("1", requests.last().url.parameters["sentFiles"])
        assertTrue(terminal.single().perFile.single() is PerFileStatus.Done)
        return terminal.single()
    }

    @Test
    fun `a transient end failure retries only the identical control request`() = runTest {
        assertEquals(BatchOutcome.AllSent, retryEnd(HttpStatusCode.OK).outcome)
    }

    @Test
    fun `failed end retry reports an error without making delivered rows retryable`() = runTest {
        val result = retryEnd(HttpStatusCode.ServiceUnavailable)
        assertEquals(BatchOutcome.Failed(TransferErrorReason.PeerUnreachable, 1), result.outcome)
    }

    @Test
    fun `receiver cancellation on the second end stops retries and preserves delivery`() = runTest {
        assertEquals(BatchOutcome.Cancelled(1, emptyList()), retryEnd(HttpStatusCode.Conflict).outcome)
    }

    private fun TestScope.clientWith(
        status: HttpStatusCode,
        body: String,
        observeRequest: (HttpRequestData) -> Unit = {},
    ): FileClient =
        FileClient(
            client = mockHttp { request ->
                observeRequest(request)
                (request.body as OutgoingContent.ReadChannelContent).readUpload()
                respond(body, status, jsonHeaders)
            },
        )

    @Test
    fun `a source read error after opening does not trigger a network retry`() = runTest {
        val store = DiscoveredDevicesStore().also { it.upsert(device) }
        val client = clientWith(HttpStatusCode.OK, """{"savedPath":"/s"}""")
        val sender = PeerFileSender(device.toPeerIdentity(), client, store)
        val broken = object : FileSource by FakeFileSource("broken", 32L) {
            override suspend fun openReadChannel(offset: Long) = ByteChannel().apply {
                cancel(
                    IllegalStateException("read failed"),
                )
            }
        }
        try {
            assertFailsWith<UnreadableSourceException> { sender.send(broken) { _, _ -> } }
        } finally {
            client.close()
        }
    }

    @Test
    fun `missing peer interrupts upload for reconnect`() = runTest {
        val store = DiscoveredDevicesStore()
        val sender =
            PeerFileSender(device.toPeerIdentity(), clientWith(HttpStatusCode.OK, """{"savedPath":"/s"}"""), store)
        val source = FakeFileSource(name = "file.txt", sizeBytes = 4L)

        assertFailsWith<UploadInterruptedException> {
            sender.send(source) { _, _ -> }
        }
    }

    @Test
    fun `send completes normally and closes source on 200 OK`() = runTest {
        val store = DiscoveredDevicesStore().also { it.upsert(device) }
        val sender =
            PeerFileSender(device.toPeerIdentity(), clientWith(HttpStatusCode.OK, """{"savedPath":"/s"}"""), store)
        val source = FakeFileSource(name = "file.txt", sizeBytes = 4L)

        val batch = BatchSender(sender::send, sender, dispatcher = StandardTestDispatcher(testScheduler))
        assertEquals(BatchOutcome.AllSent, batch.run(listOf(source)) {})
        assertTrue(source.closeCalled, "source.close() must be called after successful send")
    }

    @Test
    fun `send transmits relativePath as wire name so folder nesting is preserved`() = runTest {
        val store = DiscoveredDevicesStore().also { it.upsert(device) }
        var capturedName: String? = null
        val client =
            clientWith(HttpStatusCode.OK, """{"savedPath":"/s"}""") { capturedName = it.url.parameters["name"] }
        val source = FakeFileSource(name = "file.txt", sizeBytes = 4L, relativePath = "photos/trip/file.txt")

        PeerFileSender(device.toPeerIdentity(), client, store).send(source) { _, _ -> }

        assertEquals("photos/trip/file.txt", capturedName, "wire name must carry the nested relativePath, not the leaf")
    }

    @Test
    fun `a rejected upload releases its source`() = runTest {
        val store = DiscoveredDevicesStore().also { it.upsert(device) }
        val sender = PeerFileSender(
            device.toPeerIdentity(),
            clientWith(HttpStatusCode.InternalServerError, """{"error":"write failed"}"""),
            store,
        )
        val source = FakeFileSource(name = "file.txt", sizeBytes = 4L)

        val batch = BatchSender(sender::send, sender, dispatcher = StandardTestDispatcher(testScheduler))
        assertEquals(BatchOutcome.Failed(TransferErrorReason.PeerUnreachable, 0), batch.run(listOf(source)) {})
        assertTrue(source.closeCalled, "source.close() must be called even when send fails")
    }

    @Test
    fun `send resolves to updated host-port when peer reappears with same fingerprint on new port`() = runTest {
        val oldDevice = Device(name = "test-peer", host = "127.0.0.1", port = 9090, fingerprint = "fp-test")
        val newDevice = Device(name = "test-peer", host = "127.0.0.1", port = 9091, fingerprint = "fp-test")
        val store = DiscoveredDevicesStore().also {
            it.upsert(oldDevice)
            it.upsert(newDevice)
        }
        var capturedPort: Int? = null
        val client = clientWith(HttpStatusCode.OK, """{"savedPath":"/s"}""") { capturedPort = it.url.port }
        val source = FakeFileSource(name = "file.txt", sizeBytes = 4L)

        PeerFileSender(oldDevice.toPeerIdentity(), client, store).send(source) { _, _ -> }

        assertEquals(9091, capturedPort, "sender must use the new port from the store, not the old one")
    }
}
