package com.tubetoast.tether.network

import com.tubetoast.tether.discovery.DiscoveredDevicesStore
import com.tubetoast.tether.protocol.PeerIdentity
import com.tubetoast.tether.protocol.SendResult
import com.tubetoast.tether.transfer.FileSource
import com.tubetoast.tether.transfer.PeerUnreachableException
import com.tubetoast.tether.transfer.ReceiverCancelledException
import com.tubetoast.tether.transfer.UploadInterruptedException
import com.tubetoast.tether.transfer.toPeerIdentity
import kotlinx.coroutines.delay

/** Resolves the latest address for each request so a reconnect can change host or port. */
class PeerFileSender(
    private val fileClient: FileClient,
    private val discoveredDevicesStore: DiscoveredDevicesStore,
) {
    private fun resolve(peer: PeerIdentity) = discoveredDevicesStore.devices.value
        .firstOrNull { it.toPeerIdentity() == peer }

    suspend fun begin(peer: PeerIdentity, totalFiles: Int, totalBytes: Long?): Boolean {
        val device = resolve(peer) ?: return false
        return fileClient.beginTransfer(device, totalFiles, totalBytes)
    }

    suspend fun end(peer: PeerIdentity, sentFiles: Int, cancelled: Boolean) {
        repeat(2) { attempt ->
            if (attempt > 0) delay(250L)
            val device = resolve(peer) ?: return@repeat
            if (fileClient.endTransfer(device, sentFiles, cancelled)) return
        }
        throw PeerUnreachableException()
    }

    suspend fun send(
        peer: PeerIdentity,
        source: FileSource,
        onProgress: (bytesTransferred: Long, totalBytes: Long?) -> Unit,
    ) {
        val device = resolve(peer) ?: throw PeerUnreachableException()
        try {
            when (
                val result = fileClient.send(
                    device = device,
                    channel = source.openReadChannel(),
                    // relativePath (not name) so folder sends preserve nesting; the receiver
                    // sanitizes the wire `name` param as a relative path. Equals name for flat sends.
                    fileName = source.relativePath,
                    totalBytes = source.sizeBytes,
                    onProgress = onProgress,
                )
            ) {
                is SendResult.Success -> Unit
                SendResult.ReceiverCancelled -> throw ReceiverCancelledException()
                is SendResult.Failure -> {
                    if (result.interrupted) throw UploadInterruptedException(result.reason)
                    throw PeerUnreachableException(RuntimeException(result.reason))
                }
            }
        } finally {
            source.close()
        }
    }
}
