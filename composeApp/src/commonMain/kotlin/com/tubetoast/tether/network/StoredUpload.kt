package com.tubetoast.tether.network

import com.tubetoast.tether.transfer.InboundFile
import com.tubetoast.tether.transfer.ReceiveEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.warn
import ru.pocketbyte.kydra.log.wrapper.withTag

private val log = KydraLog.withTag(default = "StoredUpload")

internal class StoredUpload(
    private val storage: UploadStorage,
    private val name: String,
) : InboundFile {
    private val handle = storage.resolveDestination(name)
    private var sink: UploadSink? = try {
        storage.openSink(handle)
    } catch (e: Exception) {
        storage.abort(handle)
        throw e
    }

    override var bytesWritten = 0L
        private set

    override fun write(buffer: ByteArray, length: Int) {
        checkNotNull(sink).write(buffer, length)
        bytesWritten += length
    }

    override fun completion() = ReceiveEvent.FileCompleted(name, handle.destination, bytesWritten, handle.savedFolders)

    override fun commit(onMovedToPhotos: suspend () -> Unit) {
        checkNotNull(sink).also { sink = null }.close()
        storage.commit(handle, onMovedToPhotos)
    }

    override suspend fun abort() = withContext(NonCancellable + Dispatchers.IO) {
        try {
            sink?.close?.invoke()
        } catch (e: Exception) {
            log.warn { "Cannot close partial upload — ${e.message}" }
        }
        try {
            storage.abort(handle)
        } catch (e: Exception) {
            log.warn { "Cannot delete partial upload — ${e.message}" }
        }
    }
}
