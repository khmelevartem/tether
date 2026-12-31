package com.tubetoast.tether.transfer

import com.tubetoast.tether.preferences.FakePeerPreferencesStore
import com.tubetoast.tether.presentation.peercard.receivedCopy
import com.tubetoast.tether.protocol.PeerIdentity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ReceiptNotificationsTest {
    private class RecordingReceivedFiles(
        private val opened: MutableList<OpenTarget>,
        private val failure: String?,
        private val resolve: (OpenTarget) -> OpenTarget,
    ) : ReceivedFiles {
        override fun primaryTarget(target: OpenTarget) = resolve(target)

        override suspend fun open(target: OpenTarget): String? {
            opened.add(target)
            return failure
        }
    }

    private val updates = InboundUpdates()
    private val names = mutableMapOf("alice" to "Alice", "bob" to "Bob")
    private val posted = mutableListOf<ReceiptNotification>()
    private val opened = mutableListOf<OpenTarget>()

    private fun TestScope.notifications(
        failure: String? = null,
        resolve: (OpenTarget) -> OpenTarget = {
            it
        },
    ) = ReceiptNotifications(
        scope = backgroundScope,
        updates = updates,
        nameFor = names::get,
        body = ::receivedCopy,
        receivedFiles = RecordingReceivedFiles(opened, failure, resolve),
    )

    private fun TestScope.engine(id: String) = PeerTransferEngine(
        peer = PeerIdentity(id),
        batchSenderFactory = fakeBatchSender(),
        inboundUpdates = updates,
        scope = backgroundScope,
        peerPreferencesStore = FakePeerPreferencesStore(),
    )

    @Test
    fun `primary notification opens the containing folder when direct viewing is unavailable`() = runTest {
        val folder = OpenTarget.Folder("/download")
        val receipts = notifications { if (it is OpenTarget.File) folder else it }
        receipts.start { posted.add(it) }
        val sender = engine("alice")
        sender.handleInbound(ReceiveEvent.Started(1))
        sender.handleInbound(ReceiveEvent.FileCompleted("Setup.exe", "/download/Setup.exe", 1))
        sender.handleInbound(ReceiveEvent.BatchCompleted(1))
        runCurrent()

        val postedReceipt = posted.single()
        assertEquals(folder, postedReceipt.target)
        receipts.open(postedReceipt).join()
        assertEquals(listOf<OpenTarget>(folder), opened)
        assertNull(receipts.prompt.value)
    }

    @Test
    fun `concurrent peers retain independent receipts despite discovery loss and later transfers`() = runTest {
        val receipts = notifications()
        receipts.start { posted.add(it) }
        receipts.start { posted.add(it) }
        val alice = engine("alice")
        val bob = engine("bob")
        alice.handleInbound(ReceiveEvent.Started(2))
        bob.handleInbound(ReceiveEvent.Started(2))
        alice.handleInbound(ReceiveEvent.FileCompleted("a", "/root/a", 0))
        runCurrent()
        assertTrue(posted.isEmpty())
        names.remove("alice")
        bob.handleInbound(ReceiveEvent.FileCompleted("b", "/root/b", 1))
        bob.handleInbound(ReceiveEvent.FileCompleted("c", "/root/c", 2))
        bob.handleInbound(ReceiveEvent.BatchCompleted(2))
        alice.handleInbound(ReceiveEvent.BatchCompleted(1, senderCancelled = true))
        alice.handleInbound(ReceiveEvent.BatchCompleted(1))
        alice.handleInbound(ReceiveEvent.Started(1))
        alice.handleInbound(ReceiveEvent.FileCompleted("d", "/other/d", 3))
        alice.handleInbound(ReceiveEvent.BatchCompleted(1))
        runCurrent()
        assertEquals(3, posted.map { it.id }.distinct().size)
        assertEquals("Received 2 files from Bob", posted[0].body)
        assertEquals("Received 1 file from Alice — sender cancelled.", posted[1].body)
        receipts.open(posted[1]).join()
        receipts.open(posted[0]).join()
        assertEquals(listOf<OpenTarget>(OpenTarget.File("/root/a"), OpenTarget.Folder("/root")), opened)
    }

    @Test
    fun `no notification for zero files or suspension and one for receiver cancellation with saved files`() = runTest {
        notifications().start { posted.add(it) }
        val engine = engine("alice")
        engine.handleInbound(ReceiveEvent.Started(1))
        engine.handleInbound(ReceiveEvent.BatchCompleted(0))
        engine.handleInbound(ReceiveEvent.Started(2))
        engine.handleInbound(ReceiveEvent.FileCompleted("a", "/root/a", 1))
        engine.handleInbound(ReceiveEvent.ReceiverSuspended)
        engine.handleInbound(ReceiveEvent.Started(2))
        engine.handleInbound(ReceiveEvent.FileCompleted("b", "/root/b", 1))
        engine.onCancel()
        runCurrent()
        assertEquals("Received 1 file from Alice — you cancelled.", posted.single().body)
    }

    @Test
    fun `a delayed Photos move updates only the original receipt even when the path is reused`() = runTest {
        val receipts = notifications("Open Files instead")
        receipts.start(trackPhotoMoves = true) { posted.add(it) }
        val engine = engine("alice")
        val photo = ReceiveEvent.FileCompleted("photo.jpg", "/root/photo.jpg", 1)
        engine.handleInbound(ReceiveEvent.Started(2))
        engine.handleInbound(photo)
        engine.handleInbound(ReceiveEvent.FileCompleted("a", "/root/a", 1))
        engine.handleInbound(ReceiveEvent.BatchCompleted(2))
        engine.handleInbound(ReceiveEvent.Started(1))
        engine.handleInbound(photo.copy())
        engine.handleInbound(ReceiveEvent.BatchCompleted(1))
        engine.movedToPhotos(photo.file)
        runCurrent()
        assertEquals(3, posted.size)
        assertTrue(posted.last().isUpdate)
        assertEquals(posted.first().id, posted.last().id)
        assertNotEquals(posted[1].id, posted.last().id)
        val mixed = Json.decodeFromString<ReceiptNotification>(Json.encodeToString(posted.last()))
        assertEquals(OpenTarget.Details, mixed.target)
        receipts.open(mixed).join()
        assertTrue(opened.isEmpty())
        assertEquals(ReceiptPrompt(mixed), receipts.prompt.value)
        receipts.open(mixed, OpenTarget.Photos).join()
        assertEquals(ReceiptPrompt(mixed, "Open Files instead"), receipts.prompt.value)
        receipts.dismiss()
        assertNull(receipts.prompt.value)
    }
}
