package com.tubetoast.tether.network

import com.tubetoast.tether.discovery.DiscoveredDevicesStore
import com.tubetoast.tether.protocol.Device
import com.tubetoast.tether.transfer.BatchOutcome
import com.tubetoast.tether.transfer.BatchProgress
import com.tubetoast.tether.transfer.BatchSender
import com.tubetoast.tether.transfer.FakeFileSource
import com.tubetoast.tether.transfer.NoOpConnectionMonitor
import com.tubetoast.tether.transfer.PeerUnreachableException
import com.tubetoast.tether.transfer.PerFileStatus
import com.tubetoast.tether.transfer.TransferErrorReason
import com.tubetoast.tether.transfer.toPeerIdentity
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PeerFileSenderTest {
    private val device = Device(name = "test-peer", host = "127.0.0.1", port = 9090, fingerprint = "fp-test")

    @Test
    fun `a partial transfer carries local fingerprint on each request and ends before completion`() = runTest {
        val store = DiscoveredDevicesStore().also { it.upsert(device) }
        val fingerprint = "ab".repeat(32)
        val requests = mutableListOf<HttpRequestData>()
        val http = HttpClient(MockEngine) {
            install(ContentNegotiation) { json() }
            install(HttpTimeout)
            engine {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler { request ->
                    requests += request
                    (request.body as? OutgoingContent.ReadChannelContent)?.readFrom()?.let { channel ->
                        val buffer = ByteArray(8)
                        while (!channel.isClosedForRead) channel.readAvailable(buffer)
                    }
                    respond("""{"savedPath":"/s"}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }
        }
        val sender = PeerFileSender(FileClient(http, senderFingerprint = fingerprint), store)
        val peer = device.toPeerIdentity()
        val batch = BatchSender(
            sendOne = { source, progress -> sender.send(peer, source, progress) },
            begin = { files, bytes -> sender.begin(peer, files, bytes) },
            end = { sent, cancelled -> sender.end(peer, sent, cancelled) },
            connectionMonitor = NoOpConnectionMonitor,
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
        val http = HttpClient(MockEngine) {
            install(HttpTimeout)
            engine {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler { request ->
                    requests += request
                    respond("", if (requests.size == 1) HttpStatusCode.ServiceUnavailable else second)
                }
            }
        }
        val store = DiscoveredDevicesStore().also { it.upsert(device) }
        val sender = PeerFileSender(FileClient(http, senderFingerprint = "ab".repeat(32)), store)
        var uploads = 0
        val batch = BatchSender(
            sendOne = { _, _ -> uploads++ },
            end = { sent, cancelled -> sender.end(device.toPeerIdentity(), sent, cancelled) },
            connectionMonitor = NoOpConnectionMonitor,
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

    private fun TestScope.clientWith(status: HttpStatusCode, body: String): FileClient =
        FileClient(
            client = HttpClient(MockEngine) {
                install(ContentNegotiation) { json() }
                engine {
                    dispatcher = StandardTestDispatcher(testScheduler)
                    addHandler { request ->
                        val ch = (request.body as OutgoingContent.ReadChannelContent).readFrom()
                        val buf = ByteArray(8 * 1024)
                        while (!ch.isClosedForRead) ch.readAvailable(buf)
                        respond(
                            content = body,
                            status = status,
                            headers = headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                }
            },
        )

    @Test
    fun `send throws PeerUnreachableException when peer not in store`() = runTest {
        val store = DiscoveredDevicesStore()
        val sender = PeerFileSender(clientWith(HttpStatusCode.OK, """{"savedPath":"/s"}"""), store)
        val source = FakeFileSource(name = "file.txt", sizeBytes = 4L)

        assertFailsWith<PeerUnreachableException> {
            sender.send(device.toPeerIdentity(), source) { _, _ -> }
        }
    }

    @Test
    fun `send completes normally and closes source on 200 OK`() = runTest {
        val store = DiscoveredDevicesStore().also { it.upsert(device) }
        val sender = PeerFileSender(clientWith(HttpStatusCode.OK, """{"savedPath":"/s"}"""), store)
        val source = FakeFileSource(name = "file.txt", sizeBytes = 4L)

        sender.send(device.toPeerIdentity(), source) { _, _ -> }

        assertTrue(source.closeCalled, "source.close() must be called after successful send")
    }

    @Test
    fun `send transmits relativePath as wire name so folder nesting is preserved`() = runTest {
        val store = DiscoveredDevicesStore().also { it.upsert(device) }
        var capturedName: String? = null
        val client = FileClient(
            client = HttpClient(MockEngine) {
                install(ContentNegotiation) { json() }
                engine {
                    dispatcher = StandardTestDispatcher(testScheduler)
                    addHandler { request ->
                        capturedName = request.url.parameters["name"]
                        val ch = (request.body as OutgoingContent.ReadChannelContent).readFrom()
                        val buf = ByteArray(8 * 1024)
                        while (!ch.isClosedForRead) ch.readAvailable(buf)
                        respond(
                            content = """{"savedPath":"/s"}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                }
            },
        )
        val source = FakeFileSource(name = "file.txt", sizeBytes = 4L, relativePath = "photos/trip/file.txt")

        PeerFileSender(client, store).send(device.toPeerIdentity(), source) { _, _ -> }

        assertEquals("photos/trip/file.txt", capturedName, "wire name must carry the nested relativePath, not the leaf")
    }

    @Test
    fun `send throws PeerUnreachableException and still closes source on non-OK status`() = runTest {
        val store = DiscoveredDevicesStore().also { it.upsert(device) }
        val sender = PeerFileSender(
            clientWith(HttpStatusCode.InternalServerError, """{"error":"write failed"}"""),
            store,
        )
        val source = FakeFileSource(name = "file.txt", sizeBytes = 4L)

        assertFailsWith<PeerUnreachableException> {
            sender.send(device.toPeerIdentity(), source) { _, _ -> }
        }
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
        val client = FileClient(
            client = HttpClient(MockEngine) {
                install(ContentNegotiation) { json() }
                engine {
                    dispatcher = StandardTestDispatcher(testScheduler)
                    addHandler { request ->
                        capturedPort = request.url.port
                        val ch = (request.body as OutgoingContent.ReadChannelContent).readFrom()
                        val buf = ByteArray(8 * 1024)
                        while (!ch.isClosedForRead) ch.readAvailable(buf)
                        respond(
                            content = """{"savedPath":"/s"}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                }
            },
        )
        val source = FakeFileSource(name = "file.txt", sizeBytes = 4L)

        PeerFileSender(client, store).send(oldDevice.toPeerIdentity(), source) { _, _ -> }

        assertEquals(9091, capturedPort, "sender must use the new port from the store, not the old one")
    }
}
