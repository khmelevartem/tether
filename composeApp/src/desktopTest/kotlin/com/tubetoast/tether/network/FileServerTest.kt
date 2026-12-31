package com.tubetoast.tether.network

import com.tubetoast.tether.di.DefaultDesktopAppConfig
import com.tubetoast.tether.di.DesktopAppContainer
import com.tubetoast.tether.discovery.DiscoveredDevicesStore
import com.tubetoast.tether.identity.DeviceIdentityStore
import com.tubetoast.tether.preferences.TempDataStore
import com.tubetoast.tether.protocol.Device
import com.tubetoast.tether.protocol.PeerIdentity
import com.tubetoast.tether.security.DefaultTrustedDeviceStore
import com.tubetoast.tether.security.DeviceKeyPair
import com.tubetoast.tether.transfer.BatchOutcome
import com.tubetoast.tether.transfer.BatchSender
import com.tubetoast.tether.transfer.DefaultTransferActivityTracker
import com.tubetoast.tether.transfer.FakeFileSource
import com.tubetoast.tether.transfer.FileSource
import com.tubetoast.tether.transfer.NoOpTransferActivityTracker
import com.tubetoast.tether.transfer.PartialOutcome
import com.tubetoast.tether.transfer.PeerTransferEngineRegistry
import com.tubetoast.tether.transfer.PeerTransferState
import com.tubetoast.tether.transfer.PerFileStatus
import com.tubetoast.tether.transfer.ReceiveEvent
import com.tubetoast.tether.transfer.TransferActivityTracker
import com.tubetoast.tether.transfer.TransferErrorReason
import com.tubetoast.tether.transfer.fakePeerTransferEngineRegistry
import com.tubetoast.tether.transfer.toPeerIdentity
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// real CIO server — CIOApplicationEngine hardcodes real-thread dispatchers
@Suppress("ktlint:tether:no-run-blocking-in-tests")
class FileServerTest {
    private val cleanupPaths = mutableListOf<File>()
    private val cleanupTempStores = mutableListOf<TempDataStore>()
    private var startedServer: FileServer? = null
    private lateinit var identity: DeviceIdentityStore

    @AfterTest
    fun teardown() {
        startedServer?.stop()
        startedServer = null
        cleanupPaths.forEach { it.deleteRecursively() }
        cleanupPaths.clear()
        cleanupTempStores.forEach { it.tearDown() }
        cleanupTempStores.clear()
    }

    private fun newServer(
        downloadsDir: File? = null,
        tracker: TransferActivityTracker = NoOpTransferActivityTracker,
        registry: PeerTransferEngineRegistry? = null,
        discovered: DiscoveredDevicesStore? = null,
        storage: UploadStorage? = null,
    ): FileServer {
        val configDir = Files.createTempDirectory("tether-fs-test-keys").toFile().also(cleanupPaths::add)
        val temp = TempDataStore().also { cleanupTempStores += it }
        val resolvedDownloads = downloadsDir ?: Files
            .createTempDirectory("tether-fs-test-dl")
            .toFile()
            .also(cleanupPaths::add)
        val keys = DeviceKeyPair(configDir)
        identity = DeviceIdentityStore(keys.publicKey)
        val server = FileServer(
            configuredPort = 0,
            destinations = null,
            uploadStorage = storage ?: FileUploadStorage(
                root = resolvedDownloads.absolutePath,
                backend = JvmUploadStorageBackend(resolvedDownloads.absolutePath),
            ),
            trustedDeviceStore = DefaultTrustedDeviceStore(temp.dataStore),
            deviceKeyPair = keys,
            deviceIdentityStore = identity,
            tracker = tracker,
            registry = registry,
            discoveredDevicesStore = discovered,
        )
        startedServer = server
        return server
    }

    @Test
    fun `changing the save folder affects new transfers and keeps concurrent transfers together`() {
        val dir = Files
            .createTempDirectory("tether-folder")
            .toFile()
            .canonicalFile
            .also(cleanupPaths::add)
        val original = dir.resolve("Downloads")
        val selected = dir.resolve("Selected").apply { mkdir() }
        val app = DesktopAppContainer(DefaultDesktopAppConfig(port = 0, downloadsDir = original, configDir = dir))
        val first = "ab".repeat(32)
        val second = "cd".repeat(32)
        for (fingerprint in listOf(first, second)) {
            app.discoveredDevicesStore.upsert(Device(fingerprint.take(2), "127.0.0.1", 9100, fingerprint))
        }
        val port = app.fileServer.also { startedServer = it }.start()
        try {
            HttpClient(CIO).use { client ->
                runBlocking {
                    suspend fun post(sender: String, path: String, content: String = "") {
                        val response = client.post("http://localhost:$port/$path") {
                            header(FINGERPRINT_HEADER, sender)
                            setBody(content.toByteArray())
                        }
                        assertEquals(HttpStatusCode.OK, response.status)
                    }
                    assertEquals(original.path, app.fileTransferPreferences.observeSaveLocation().first())
                    post(first, "transfer-begin?totalFiles=2")
                    post(first, "upload?name=a.txt", "a")
                    app.fileTransferPreferences.setSaveLocation(selected.path)
                    post(second, "transfer-begin?totalFiles=1")
                    post(second, "upload?name=album/b.txt", "second")
                    post(first, "upload?name=album/b.txt", "first")
                    post(first, "transfer-end?sentFiles=2&cancelled=false")
                    post(second, "transfer-end?sentFiles=1&cancelled=false")
                    assertEquals("a", original.resolve("a.txt").readText())
                    assertEquals("first", original.resolve("album/b.txt").readText())
                    assertEquals("second", selected.resolve("album/b.txt").readText())
                }
            }
        } finally {
            app.appScope.cancel()
        }
    }

    @Test
    fun `upload recreates a deleted save folder`() {
        val dir = Files
            .createTempDirectory("tether-deleted-folder")
            .toRealPath()
            .toFile()
            .also(cleanupPaths::add)
        val defaultFolder = dir.resolve("Downloads")
        val customFolder = dir.resolve("Selected")
        val app = DesktopAppContainer(DefaultDesktopAppConfig(port = 0, downloadsDir = defaultFolder, configDir = dir))
        val port = app.fileServer.also { startedServer = it }.start()
        try {
            HttpClient(CIO).use { client ->
                runBlocking {
                    assertTrue(customFolder.mkdir())
                    for (folder in listOf(defaultFolder, customFolder)) {
                        app.fileTransferPreferences.setSaveLocation(folder.path)
                        assertTrue(folder.delete())
                        val response = client.post("http://localhost:$port/upload?name=album/a.txt") {
                            setBody("received".toByteArray())
                        }
                        assertEquals(HttpStatusCode.OK, response.status)
                        assertEquals("received", folder.resolve("album/a.txt").readText())
                    }
                }
            }
        } finally {
            app.appScope.cancel()
        }
    }

    @Test
    fun `framed uploads reach separate same-host cards before observation and retain committed paths`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val registry = fakePeerTransferEngineRegistry(scope)
        val discovered = DiscoveredDevicesStore()
        val first = "ab".repeat(32)
        val second = "cd".repeat(32)
        for (fingerprint in listOf(first, second)) {
            discovered.upsert(Device(fingerprint.take(2), "127.0.0.1", 9100, fingerprint))
        }
        val url = "http://localhost:${newServer(registry = registry, discovered = discovered).start()}"
        try {
            HttpClient(CIO).use { client ->
                runBlocking {
                    suspend fun post(sender: String, path: String, bytes: ByteArray = byteArrayOf()) {
                        val response = client.post("$url/$path") {
                            header("X-Tether-Fingerprint", sender)
                            setBody(bytes)
                        }
                        assertEquals(HttpStatusCode.OK, response.status)
                    }
                    post(first, "transfer-begin?totalFiles=3&totalBytes=12")
                    post(second, "transfer-begin?totalFiles=1")
                    discovered.removeByFingerprint(first)
                    post(first, "upload?name=first.txt", byteArrayOf(1, 2))
                    post(second, "upload?name=empty.txt")
                    post(second, "transfer-end?sentFiles=1&cancelled=false")
                    val firstCard = registry.engineFor(PeerIdentity(first)).state
                    val secondCard = registry.engineFor(PeerIdentity(second)).state
                    val active = assertIs<PeerTransferState.ActiveInbound>(firstCard.value)
                    assertEquals(2L, active.receivedBytes)
                    assertEquals(12L, active.totalBytes)
                    val received = assertIs<PeerTransferState.Received>(secondCard.value)
                    assertEquals(1, received.received)
                    assertEquals(0L, received.perFile.single().size)
                    post(first, "upload?name=first.txt", byteArrayOf(3))
                    post(first, "transfer-end?sentFiles=2&cancelled=false")
                    val partial = assertIs<PeerTransferState.Received>(firstCard.value)
                    assertEquals(2, partial.received)
                    assertEquals(3, partial.total)
                    assertEquals(PartialOutcome.FilesUnreadable(1), partial.partialReason)
                    val paths = partial.perFile.map { checkNotNull(assertIs<PerFileStatus.Done>(it).savedPath) }
                    assertContentEquals(byteArrayOf(1, 2), File(paths[0]).readBytes())
                    assertContentEquals(byteArrayOf(3), File(paths[1]).readBytes())
                }
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `reverse discovery leaves an untracked upload untracked until the next begin`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val registry = fakePeerTransferEngineRegistry(scope)
        val discovered = DiscoveredDevicesStore()
        val sender = "ab".repeat(32)
        val root = Files.createTempDirectory("untracked-upload").toFile().also(cleanupPaths::add)
        val url = "http://localhost:${newServer(root, registry = registry, discovered = discovered).start()}"
        try {
            HttpClient(CIO).use { client ->
                runBlocking {
                    suspend fun post(path: String, bytes: ByteArray = byteArrayOf()) = client
                        .post("$url/$path") {
                            header(FINGERPRINT_HEADER, sender)
                            setBody(bytes)
                        }.status

                    assertEquals(HttpStatusCode.OK, post("transfer-begin?totalFiles=1"))
                    discovered.upsert(Device("Sender", "127.0.0.1", 9100, sender))
                    val engine = registry.engineFor(PeerIdentity(sender))

                    assertEquals(HttpStatusCode.NoContent, post("transfer-status"))
                    assertEquals(HttpStatusCode.OK, post("upload?name=in.txt", byteArrayOf(1)))
                    assertEquals(HttpStatusCode.OK, post("transfer-end?sentFiles=1&cancelled=false"))
                    assertContentEquals(byteArrayOf(1), root.resolve("in.txt").readBytes())
                    assertIs<PeerTransferState.Idle>(engine.state.value)

                    assertEquals(HttpStatusCode.OK, post("transfer-begin?totalFiles=1"))
                    assertEquals(HttpStatusCode.OK, post("transfer-status"))
                    assertIs<PeerTransferState.ActiveInbound>(engine.state.value)
                }
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a simultaneous outbound claim rejects inbound framing before any file is created`() {
        val scope = CoroutineScope(StandardTestDispatcher())
        val registry = fakePeerTransferEngineRegistry(scope)
        val fingerprint = "ab".repeat(32)
        val engine = registry.engineFor(PeerIdentity(fingerprint))
        val root = Files.createTempDirectory("busy-upload").toFile().also(cleanupPaths::add)
        val url = "http://localhost:${newServer(downloadsDir = root, registry = registry).start()}"
        try {
            assertTrue(engine.startOutbound(listOf(FakeFileSource("out", 1))))
            HttpClient(CIO).use { client ->
                runBlocking {
                    suspend fun post(path: String) = client
                        .post("$url/$path") { header(FINGERPRINT_HEADER, fingerprint) }
                        .status
                    assertEquals(HttpStatusCode.Conflict, post("transfer-begin?totalFiles=1"))
                    assertEquals(HttpStatusCode.RequestTimeout, post("upload?name=in"))
                }
            }
            assertIs<PeerTransferState.ActiveOutbound.Claimed>(engine.state.value)
            assertTrue(root.listFiles().orEmpty().isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `cancel during storage reservation prevents a late write from reaching the next transfer`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val registry = fakePeerTransferEngineRegistry(scope)
        val sender = "ab".repeat(32)
        val engine = registry.engineFor(PeerIdentity(sender))
        val root = Files.createTempDirectory("delayed-upload").toFile().also(cleanupPaths::add)
        val files = FileUploadStorage(root.absolutePath, JvmUploadStorageBackend(root.absolutePath))
        val reserved = CompletableDeferred<Unit>()
        val resume = CountDownLatch(1)
        val storage = object : UploadStorage by files {
            override fun resolveDestination(relativePath: String): UploadHandle {
                val handle = files.resolveDestination(relativePath)
                reserved.complete(Unit)
                check(resume.await(10, TimeUnit.SECONDS))
                return handle
            }
        }
        val url = "http://localhost:${newServer(root, registry = registry, storage = storage).start()}"
        try {
            HttpClient(CIO).use { client ->
                runBlocking {
                    withTimeout(12.seconds) {
                        engine.handleInbound(ReceiveEvent.Started(1))
                        val response = async {
                            client.post("$url/upload?name=stale") {
                                header(FINGERPRINT_HEADER, sender)
                                setBody(byteArrayOf(1))
                            }
                        }
                        reserved.await()
                        engine.onCancel()
                        engine.handleInbound(ReceiveEvent.Started(2))
                        resume.countDown()
                        assertEquals(HttpStatusCode.Conflict, response.await().status)
                        val replacement = assertIs<PeerTransferState.ActiveInbound>(engine.state.value)
                        assertTrue(replacement.perFile.isEmpty())
                        assertTrue(root.listFiles().orEmpty().isEmpty())
                    }
                }
            }
        } finally {
            resume.countDown()
            scope.cancel()
        }
    }

    @Test
    fun `expired uploads stop the queue with a transport error and only receiver cancellation returns conflict`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val registry = fakePeerTransferEngineRegistry(scope)
        val fingerprint = "ab".repeat(32)
        val receiver = registry.engineFor(PeerIdentity(fingerprint))
        val port = newServer(registry = registry).start()
        val remote = Device("receiver", "127.0.0.1", port, identity.fingerprint())
        val client = FileClient.default(fingerprint)
        try {
            val store = DiscoveredDevicesStore().also { it.upsert(remote) }
            val sender = PeerFileSender(remote.toPeerIdentity(), client, store)
            val batch = BatchSender(
                sendOne = sender::send,
                connectionMonitor = sender,
            )
            HttpClient(CIO).use { http ->
                runBlocking {
                    suspend fun upload() = http.post("http://localhost:$port/upload?name=late") {
                        header(FINGERPRINT_HEADER, fingerprint)
                    }
                    receiver.handleInbound(ReceiveEvent.Started(2))
                    receiver.handleInbound(ReceiveEvent.TimedOut)
                    assertEquals(HttpStatusCode.RequestTimeout, upload().status)
                    val queued = FakeFileSource("queued", 1)
                    val outcome = batch.run(listOf(FakeFileSource("late", 1), queued)) {}
                    assertEquals(BatchOutcome.Failed(TransferErrorReason.PeerUnreachable, 0), outcome)
                    assertFalse(queued.closeCalled)
                    receiver.handleInbound(ReceiveEvent.Started(2))
                    receiver.onCancel()
                    assertEquals(HttpStatusCode.Conflict, upload().status)
                }
            }
        } finally {
            client.close()
            scope.cancel()
        }
    }

    @Test
    fun `receiver cancel interrupts a CIO upload and stops the queue with earlier files preserved`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val registry = fakePeerTransferEngineRegistry(scope)
        val fingerprint = "ab".repeat(32)
        val receiver = registry.engineFor(PeerIdentity(fingerprint))
        val root = Files.createTempDirectory("cancel-upload").toFile().also(cleanupPaths::add)
        val port = newServer(downloadsDir = root, registry = registry).start()
        val remote = Device("receiver", "127.0.0.1", port, identity.fingerprint())
        val client = FileClient.default(fingerprint)
        try {
            val store = DiscoveredDevicesStore().also { it.upsert(remote) }
            val sender = PeerFileSender(remote.toPeerIdentity(), client, store)
            val batch = BatchSender(
                beginTransfer = sender::beginTransfer,
                sendOne = sender::send,
                endTransfer = sender::endTransfer,
                connectionMonitor = sender,
            )
            val channel = ByteChannel(autoFlush = true)
            val cut = object : FileSource by FakeFileSource("cut", 16L * 1024 * 1024) {
                override suspend fun openReadChannel(offset: Long): ByteReadChannel = channel
            }
            val queued = FakeFileSource("queued", 10L)
            runBlocking {
                withTimeout(12.seconds) {
                    val result = async { batch.run(listOf(FakeFileSource("ok", 4L), cut, queued)) {} }
                    val block = ByteArray(64 * 1024)
                    channel.writeFully(block)
                    receiver.state.first { it is PeerTransferState.ActiveInbound && it.currentFile == "cut" }
                    assertEquals(1, client.transferStatus(remote, reconnect = false)?.received)
                    receiver.onCancel()
                    receiver.onCancel()
                    // Keep the source open. A client waiting for EOF would miss the cancellation.
                    val outcome = assertIs<BatchOutcome.Cancelled>(result.await())
                    assertTrue(channel.isClosedForRead)
                    assertEquals(1, outcome.sent)
                    assertEquals(listOf("cut", "queued"), outcome.remaining)
                }
            }
            assertFalse(queued.closeCalled)
            assertEquals(listOf("ok"), root.list()?.toList())
            val received = assertIs<PeerTransferState.Received>(receiver.state.value)
            assertEquals(1, received.received)
            assertEquals(PartialOutcome.ReceiverCancelled, received.partialReason)
        } finally {
            client.close()
            scope.cancel()
        }
    }

    @Test
    fun `a reconnect or cancellation addressed to another receiver leaves the upload active`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val registry = fakePeerTransferEngineRegistry(scope)
        val sender = "ab".repeat(32)
        val receiver = registry.engineFor(PeerIdentity(sender))
        val port = newServer(registry = registry).start()
        try {
            HttpClient(CIO) { install(ContentNegotiation) { json() } }.use { client ->
                runBlocking {
                    withTimeout(12.seconds) {
                        suspend fun probe(target: String) = client.post(
                            "http://localhost:$port/transfer-status?reconnect=true",
                        ) {
                            header(FINGERPRINT_HEADER, sender)
                            header(RECEIVER_HEADER, target)
                            header(UPLOAD_HEADER, 42L)
                        }
                        receiver.handleInbound(ReceiveEvent.Started(2))
                        receiver.handleInbound(ReceiveEvent.FileCompleted("first", "/first", 1L))
                        val upload = launch {
                            receiver.receiveUpload(ReceiveEvent.Progress("second", 0L, 10L), attemptId = 42L) {
                                awaitCancellation()
                            }
                        }
                        receiver.state.first { it is PeerTransferState.ActiveInbound && it.currentFile == "second" }
                        assertEquals(HttpStatusCode.NoContent, probe("cd".repeat(32)).status)
                        val wrongEnd = client.post("http://localhost:$port/transfer-end?sentFiles=1&cancelled=true") {
                            header(FINGERPRINT_HEADER, sender)
                            header(RECEIVER_HEADER, "cd".repeat(32))
                        }
                        assertEquals(HttpStatusCode.NotFound, wrongEnd.status)
                        assertEquals(1, receiver.checkpoint()?.received)
                        assertTrue(upload.isActive)

                        val response = probe(identity.fingerprint())
                        assertEquals(HttpStatusCode.OK, response.status)
                        assertEquals(identity.fingerprint(), response.headers[FINGERPRINT_HEADER])
                        assertEquals(1, response.body<Map<String, Int>>()["received"])
                        upload.join()
                        assertTrue(upload.isCancelled)

                        val end = client.post("http://localhost:$port/transfer-end?sentFiles=1&cancelled=true") {
                            header(FINGERPRINT_HEADER, sender)
                            header(RECEIVER_HEADER, identity.fingerprint())
                        }
                        assertEquals(HttpStatusCode.OK, end.status)
                        val receipt = assertIs<PeerTransferState.Received>(receiver.state.value)
                        assertEquals(PartialOutcome.SenderCancelled, receipt.partialReason)
                        assertEquals(1, receipt.received)
                        assertEquals(HttpStatusCode.RequestTimeout, probe(identity.fingerprint()).status)
                    }
                }
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `reconnect appends only the matching suffix to a reserved file and reports its full size`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val registry = fakePeerTransferEngineRegistry(scope)
        val sender = "ab".repeat(32)
        val receiver = registry.engineFor(PeerIdentity(sender))
        val root = Files.createTempDirectory("resume-upload").toFile().also(cleanupPaths::add)
        val files = FileUploadStorage(root.absolutePath, JvmUploadStorageBackend(root.absolutePath))
        val prefix = CompletableDeferred<Unit>()
        val storage = object : UploadStorage by files {
            override fun openSink(handle: UploadHandle): UploadSink {
                val sink = files.openSink(handle)
                var bytes = 0
                return UploadSink({ buffer, length ->
                    sink.write(buffer, length)
                    bytes += length
                    if (bytes == 3) prefix.complete(Unit)
                }, sink.close)
            }
        }
        val port = newServer(root, registry = registry, storage = storage).start()
        val url = "http://localhost:$port"
        try {
            HttpClient(CIO).use { client ->
                runBlocking {
                    withTimeout(12.seconds) {
                        receiver.handleInbound(ReceiveEvent.Started(1))
                        Socket("localhost", port).use { socket ->
                            val request = "POST /upload?name=file HTTP/1.1\r\nHost: localhost\r\n" +
                                "$FINGERPRINT_HEADER: $sender\r\n$UPLOAD_HEADER: -1\r\nContent-Length: 6\r\n\r\nabc"
                            socket.getOutputStream().write(request.toByteArray())
                            prefix.await()
                            repeat(2) {
                                val probe = client.post("$url/transfer-status?reconnect=true") {
                                    header(FINGERPRINT_HEADER, sender)
                                    header(RECEIVER_HEADER, identity.fingerprint())
                                    header(UPLOAD_HEADER, -1)
                                }
                                assertEquals("3", probe.headers[OFFSET_HEADER])
                            }
                        }

                        suspend fun suffix(
                            name: String = "file",
                            from: Long? = -1,
                            offset: Long? = 3,
                            body: String = "def",
                            peer: String? = sender,
                        ) = client
                            .post("$url/upload?name=$name") {
                                peer?.let { header(FINGERPRINT_HEADER, it) }
                                header(UPLOAD_HEADER, 2)
                                from?.let { header(RESUME_HEADER, it) }
                                offset?.let { header(OFFSET_HEADER, it) }
                                setBody(body.encodeToByteArray())
                            }.status
                        assertEquals(HttpStatusCode.BadRequest, suffix(from = null))
                        assertEquals(HttpStatusCode.BadRequest, suffix(offset = null))
                        assertEquals(HttpStatusCode.BadRequest, suffix(offset = Long.MAX_VALUE))
                        assertEquals(HttpStatusCode.RequestTimeout, suffix(peer = null))
                        assertEquals(HttpStatusCode.RequestTimeout, suffix(name = "other"))
                        assertEquals(HttpStatusCode.RequestTimeout, suffix(from = 9))
                        assertEquals(HttpStatusCode.RequestTimeout, suffix(offset = 2, body = "cdef"))
                        assertEquals(HttpStatusCode.RequestTimeout, suffix(body = "de"))
                        assertEquals(HttpStatusCode.OK, suffix())
                        assertEquals(HttpStatusCode.RequestTimeout, suffix())
                        assertEquals("abcdef", root.listFiles()!!.single().readText())
                        val state = assertIs<PeerTransferState.ActiveInbound>(receiver.state.value)
                        assertEquals(6L, state.receivedBytes)
                        assertEquals(6L, assertIs<PerFileStatus.Done>(state.perFile.single()).size)
                    }
                }
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `transfer framing accepts unknown sizes and rejects invalid attribution and counts`() {
        val url = "http://localhost:${newServer().start()}"
        val fingerprint = "12".repeat(32)
        HttpClient(CIO).use { client ->
            runBlocking {
                suspend fun post(path: String, sender: String? = fingerprint) = client
                    .post("$url/$path") {
                        sender?.let { header("X-Tether-Fingerprint", it) }
                    }.status
                val begin = "transfer-begin?totalFiles=1"
                val end = "transfer-end?sentFiles=0&cancelled=true"
                assertEquals(HttpStatusCode.OK, post(begin))
                assertEquals(HttpStatusCode.NoContent, post("transfer-status"))
                assertEquals(HttpStatusCode.BadRequest, post("transfer-status", null))
                assertEquals(HttpStatusCode.BadRequest, post("transfer-status", "invalid"))
                assertEquals(HttpStatusCode.BadRequest, post("transfer-status?reconnect=other"))
                assertEquals(HttpStatusCode.OK, post(end))
                assertEquals(HttpStatusCode.BadRequest, post(begin, null))
                assertEquals(HttpStatusCode.BadRequest, post(end, "invalid"))
                assertEquals(HttpStatusCode.BadRequest, post("upload?name=file", "invalid"))
                assertEquals(HttpStatusCode.BadRequest, post("$begin&totalBytes=-1"))
                assertEquals(HttpStatusCode.BadRequest, post("transfer-begin?totalFiles=0"))
                assertEquals(HttpStatusCode.BadRequest, post("transfer-end?sentFiles=-1&cancelled=false"))
                assertEquals(HttpStatusCode.BadRequest, post("transfer-end?sentFiles=1&cancelled=other"))
            }
        }
    }

    @Test
    fun `health endpoint returns 200 with Tether OK`() {
        val server = newServer()
        val port = server.start()
        val client = HttpClient(CIO)
        try {
            runBlocking {
                val response = client.get("http://localhost:$port/health")
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("Tether OK", response.bodyAsText())
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `start returns a valid port in usable range`() {
        val port = newServer().start()
        assertTrue(port in 1024..65535, "Expected ephemeral port, got $port")
    }

    @Test
    fun `stop on unstarted server does not throw`() {
        newServer().stop()
    }

    @Test
    fun `double start throws IllegalStateException`() {
        val server = newServer()
        server.start()
        var threw = false
        try {
            server.start()
        } catch (e: IllegalStateException) {
            threw = true
        }
        assertTrue(threw, "Expected IllegalStateException on double start")
    }

    @Test
    fun `upload saves file with correct content`() {
        val tmpDir = Files.createTempDirectory("tether-test").toFile().also(cleanupPaths::add)
        val server = newServer(downloadsDir = tmpDir)
        val port = server.start()
        val client = HttpClient(CIO) { install(ContentNegotiation) { json() } }
        try {
            val content = "hello tether upload".toByteArray()
            runBlocking {
                val response = client.post("http://localhost:$port/upload?name=hello.txt") {
                    contentType(ContentType.Application.OctetStream)
                    setBody(content)
                }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = response.body<Map<String, String>>()
                val savedPath = body["savedPath"]!!
                val saved = File(savedPath)
                assertTrue(saved.exists())
                assertEquals("hello tether upload", saved.readText())
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `upload without name returns 400`() {
        val server = newServer()
        val port = server.start()
        val client = HttpClient(CIO) { install(ContentNegotiation) { json() } }
        try {
            runBlocking {
                val response = client.post("http://localhost:$port/upload") {
                    contentType(ContentType.Application.OctetStream)
                    setBody(ByteArray(0))
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `upload duplicate filename gets numeric suffix`() {
        val tmpDir = Files.createTempDirectory("tether-test").toFile().also(cleanupPaths::add)
        val server = newServer(downloadsDir = tmpDir)
        val port = server.start()
        val client = HttpClient(CIO) { install(ContentNegotiation) { json() } }
        try {
            runBlocking {
                val r1 = client.post("http://localhost:$port/upload?name=dup.txt") {
                    contentType(ContentType.Application.OctetStream)
                    setBody("first".toByteArray())
                }
                val path1 = r1.body<Map<String, String>>()["savedPath"]!!

                val r2 = client.post("http://localhost:$port/upload?name=dup.txt") {
                    contentType(ContentType.Application.OctetStream)
                    setBody("second".toByteArray())
                }
                val path2 = r2.body<Map<String, String>>()["savedPath"]!!

                assertTrue(path1.endsWith("dup.txt"), "first should be dup.txt, got $path1")
                assertTrue(path2.endsWith("dup_1.txt"), "second should be dup_1.txt, got $path2")
                assertEquals("first", File(path1).readText())
                assertEquals("second", File(path2).readText())
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `upload creates downloads dir if missing`() {
        val tmpDir = Files.createTempDirectory("tether-test").toFile().also(cleanupPaths::add)
        val nested = File(tmpDir, "deep/nested")
        assertFalse(nested.exists())
        val server = newServer(downloadsDir = nested)
        val port = server.start()
        val client = HttpClient(CIO)
        try {
            runBlocking {
                client.post("http://localhost:$port/upload?name=x.bin") {
                    contentType(ContentType.Application.OctetStream)
                    setBody(ByteArray(1))
                }
            }
            assertTrue(nested.exists())
        } finally {
            client.close()
        }
    }

    @Test
    fun `upload with dotdot traversal returns 400`() {
        val tmpDir = Files.createTempDirectory("tether-test").toFile().also(cleanupPaths::add)
        val server = newServer(downloadsDir = tmpDir)
        val port = server.start()
        val client = HttpClient(CIO) { install(ContentNegotiation) { json() } }
        try {
            runBlocking {
                val response = client.post("http://localhost:$port/upload?name=../evil.txt") {
                    contentType(ContentType.Application.OctetStream)
                    setBody("malicious".toByteArray())
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
                assertFalse(File(tmpDir.parentFile, "evil.txt").exists(), "file must not escape downloads dir")
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `restart after stop succeeds`() {
        val server = newServer()
        val port1 = server.start()
        assertTrue(port1 in 1024..65535)
        server.stop()
        val port2 = server.start()
        assertTrue(port2 in 1024..65535)
    }

    @Test
    fun `upload streams 5MB body byte identical`() {
        val tmpDir = Files.createTempDirectory("tether-test").toFile().also(cleanupPaths::add)
        val server = newServer(downloadsDir = tmpDir)
        val port = server.start()
        val client = HttpClient(CIO) { install(ContentNegotiation) { json() } }
        try {
            val sizeMb = 5
            val payload = ByteArray(sizeMb * 1024 * 1024) { (it % 251).toByte() }
            runBlocking {
                val response = client.post("http://localhost:$port/upload?name=big.bin") {
                    contentType(ContentType.Application.OctetStream)
                    setBody(payload)
                }
                assertEquals(HttpStatusCode.OK, response.status)
                val savedPath = response.body<Map<String, String>>()["savedPath"]!!
                val saved = File(savedPath).readBytes()
                assertEquals(payload.size, saved.size, "size mismatch")
                assertContentEquals(payload, saved, "content mismatch on $sizeMb MB roundtrip")
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `upload notifies transfer tracker once on entry and once on exit`() {
        val tmpDir = Files.createTempDirectory("tether-test").toFile().also(cleanupPaths::add)
        var enters = 0
        var exits = 0
        val trackerScope = CoroutineScope(Dispatchers.Unconfined)
        val tracker = DefaultTransferActivityTracker(
            scope = trackerScope,
            onFirstEnter = { enters++ },
            onLastExit = { exits++ },
        )
        val server = newServer(downloadsDir = tmpDir, tracker = tracker)
        val port = server.start()
        val client = HttpClient(CIO) { install(ContentNegotiation) { json() } }
        try {
            runBlocking {
                val response = client.post("http://localhost:$port/upload?name=track.txt") {
                    contentType(ContentType.Application.OctetStream)
                    setBody("payload".toByteArray())
                }
                assertEquals(HttpStatusCode.OK, response.status)
            }
            assertEquals(1, enters, "tracker.onFirstEnter must fire exactly once per upload")
            assertEquals(1, exits, "tracker.onLastExit must fire exactly once per upload")
        } finally {
            client.close()
            trackerScope.cancel()
        }
    }

    @Test
    fun `commit failure on complete upload triggers abort`() {
        val tmpDir = Files.createTempDirectory("tether-test").toFile().also(cleanupPaths::add)
        val configDir = Files.createTempDirectory("tether-fs-test-keys").toFile().also(cleanupPaths::add)
        val temp = TempDataStore().also { cleanupTempStores += it }
        var abortCalled = false
        val throwingStorage = object : UploadStorage {
            override fun ensureRoot() = Unit

            override fun resolveDestination(relativePath: String): UploadHandle =
                UploadHandle(
                    destination = File(tmpDir, relativePath).also { it.createNewFile() }.absolutePath,
                    createdDirs = emptyList(),
                )

            override fun openSink(handle: UploadHandle): UploadSink =
                JvmUploadStorageBackend(tmpDir.absolutePath).openSink(handle.destination)

            override fun commit(handle: UploadHandle, onMovedToPhotos: suspend () -> Unit) {
                error("simulated commit failure")
            }

            override fun abort(handle: UploadHandle) {
                abortCalled = true
            }
        }
        val server = FileServer(
            configuredPort = 0,
            registry = null,
            destinations = null,
            uploadStorage = throwingStorage,
            trustedDeviceStore = DefaultTrustedDeviceStore(temp.dataStore),
            deviceKeyPair = DeviceKeyPair(configDir),
        )
        startedServer = server
        val port = server.start()
        val client = HttpClient(CIO) { install(ContentNegotiation) { json() } }
        try {
            val content = "complete payload".toByteArray()
            runBlocking {
                val response = client.post("http://localhost:$port/upload?name=test.txt") {
                    contentType(ContentType.Application.OctetStream)
                    setBody(content)
                }
                assertEquals(HttpStatusCode.InternalServerError, response.status)
            }
            assertTrue(abortCalled, "abort must be called when commit throws on a complete upload")
        } finally {
            client.close()
        }
    }

    @Test
    fun `client disconnect mid upload leaves no partial file`() {
        // SlowContent declares Content-Length and paces with per-chunk delay so
        // withTimeout fires mid-transfer deterministically across platforms.
        val tmpDir = Files.createTempDirectory("tether-test").toFile().also(cleanupPaths::add)
        val server = newServer(downloadsDir = tmpDir)
        val port = server.start()
        val client = HttpClient(CIO) { install(ContentNegotiation) { json() } }
        try {
            runBlocking {
                try {
                    withTimeout(150.milliseconds) {
                        client.post("http://localhost:$port/upload?name=trunc.bin") {
                            setBody(SlowContent(totalBytes = 8L * 1024 * 1024))
                        }
                    }
                    fail("expected cancellation, request unexpectedly completed")
                } catch (_: TimeoutCancellationException) {
                } catch (_: Exception) {
                    // Any client-side I/O failure is acceptable; we only care that
                    // the upload did not complete with 200 OK.
                }

                withTimeout(5.seconds) {
                    while (tmpDir.listFiles()?.any { it.name.startsWith("trunc") } == true) delay(50.milliseconds)
                }

                val partial = tmpDir.listFiles()?.filter { it.name.startsWith("trunc") } ?: emptyList()
                assertTrue(
                    partial.isEmpty(),
                    "no partial file should remain in $tmpDir, found: ${partial.map { it.name }}",
                )
            }
        } finally {
            client.close()
        }
    }
}

private class SlowContent(
    private val totalBytes: Long,
) : OutgoingContent.WriteChannelContent() {
    override val contentLength: Long = totalBytes
    override val contentType: ContentType = ContentType.Application.OctetStream

    override suspend fun writeTo(channel: ByteWriteChannel) {
        val chunk = ByteArray(64 * 1024) { 0x41 }
        var sent = 0L
        while (sent < totalBytes) {
            val n = minOf(chunk.size.toLong(), totalBytes - sent).toInt()
            channel.writeFully(chunk, 0, n)
            sent += n
            delay(20.milliseconds)
        }
    }
}
