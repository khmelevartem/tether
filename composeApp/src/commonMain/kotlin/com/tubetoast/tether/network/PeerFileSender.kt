package com.tubetoast.tether.network

import com.tubetoast.tether.discovery.DiscoveredDevicesStore
import com.tubetoast.tether.protocol.Device
import com.tubetoast.tether.protocol.PeerIdentity
import com.tubetoast.tether.protocol.SendResult
import com.tubetoast.tether.transfer.ConnectionDrop
import com.tubetoast.tether.transfer.ConnectionMonitor
import com.tubetoast.tether.transfer.FileSource
import com.tubetoast.tether.transfer.PeerUnreachableException
import com.tubetoast.tether.transfer.ReceiverCancelledException
import com.tubetoast.tether.transfer.TransferCheckpoint
import com.tubetoast.tether.transfer.UnreadableSourceException
import com.tubetoast.tether.transfer.UploadInterruptedException
import com.tubetoast.tether.transfer.toPeerIdentity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlin.random.Random

/** One per batch. The peer’s fingerprint stays the same when its host or port changes. */
class PeerFileSender(
    private val peer: PeerIdentity,
    private val fileClient: FileClient,
    private val discoveredDevicesStore: DiscoveredDevicesStore,
) : ConnectionMonitor {
    private var attemptId: Long? = null
    private var lastAddress: Device? = null
    private val address = discoveredDevicesStore.devices.map { peers ->
        peers.firstOrNull { it.toPeerIdentity() == peer }
    }
    override val drops = address.filter { it == null }.map { ConnectionDrop }

    override suspend fun awaitReconnect(sentFiles: Int): TransferCheckpoint? {
        while (true) {
            val discovered = address.first()
            val device = discovered ?: lastAddress ?: return null
            val checkpoint = fileClient.transferStatus(device, reconnect = true, attemptId = attemptId)
            if (checkpoint != null) {
                if (checkpoint.received != sentFiles && checkpoint.received != sentFiles + 1) return null
                if (discovered == null) discoveredDevicesStore.restoreIfAbsent(device)
                return checkpoint
            }
            delay(250L)
        }
    }

    suspend fun beginTransfer(totalFiles: Int, totalBytes: Long?): Boolean {
        val device = address.first() ?: return false
        lastAddress = device
        return fileClient.beginTransfer(device, totalFiles, totalBytes)
    }

    suspend fun endTransfer(sentFiles: Int, cancelled: Boolean) {
        repeat(2) { attempt ->
            if (attempt > 0) delay(250L)
            val device = address.first() ?: lastAddress?.takeIf { it.fingerprint != null } ?: return@repeat
            if (fileClient.endTransfer(device, sentFiles, cancelled)) return
        }
        throw PeerUnreachableException()
    }

    /** The caller keeps the source open across reconnects and closes it after the last attempt. */
    suspend fun send(
        source: FileSource,
        offset: Long = 0L,
        onProgress: (copiedBytes: Long, receiverBytes: Long) -> Unit,
    ) {
        val device = address.first() ?: throw UploadInterruptedException("Peer missing from discovery")
        lastAddress = device
        val upload = FileClient.Upload(Random.nextLong(), offset, attemptId)
        attemptId = upload.id
        when (
            val result = fileClient.send(
                device = device,
                channel = source.openReadChannel(offset),
                fileName = source.relativePath,
                totalBytes = source.sizeBytes,
                upload = upload,
                onTrackedProgress = onProgress,
            )
        ) {
            is SendResult.Success -> Unit
            SendResult.ReceiverCancelled -> throw ReceiverCancelledException()
            is SendResult.Failure -> when (result.kind) {
                SendResult.Failure.Kind.Unreadable -> throw UnreadableSourceException(source.name)
                SendResult.Failure.Kind.Interrupted -> throw UploadInterruptedException(result.reason)
                SendResult.Failure.Kind.Rejected -> throw PeerUnreachableException(RuntimeException(result.reason))
            }
        }
    }
}
