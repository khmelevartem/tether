package com.tubetoast.tether.network

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.error
import ru.pocketbyte.kydra.log.info
import ru.pocketbyte.kydra.log.wrapper.withTag

private val log = KydraLog.withTag(default = "Upload.MediaStore")

internal class AndroidMediaStoreUploadStorage(
    private val contentResolver: ContentResolver,
    private val openOutput: (Uri) -> java.io.OutputStream? = contentResolver::openOutputStream,
) : UploadStorage {
    override fun ensureRoot() = Unit

    override fun resolveDestination(relativePath: String): UploadHandle {
        val leaf = relativePath.substringAfterLast('/', relativePath)
        val subDir = relativePath.substringBeforeLast('/', "")
        val mediaRelativePath = "${Environment.DIRECTORY_DOWNLOADS}/Tether${if (subDir.isEmpty()) "" else "/$subDir"}"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, leaf)
            put(MediaStore.Downloads.RELATIVE_PATH, mediaRelativePath)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("MediaStore: failed to insert row for '$relativePath'")
        log.info { "reserved MediaStore row for '$relativePath' → $uri" }
        val folders = mediaRelativePath.split('/').runningReduce { path, next -> "$path/$next" }.drop(1)
        return UploadHandle(
            destination = uri.toString(),
            createdDirs = emptyList(),
            savedFolders = folders.map {
                DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:$it").toString()
            },
        )
    }

    override suspend fun writeBody(body: ByteReadChannel, handle: UploadHandle, onProgress: OnWrite): Long =
        writeContentUri(body, handle, onProgress, openOutput)

    override fun commit(handle: UploadHandle, onMovedToPhotos: suspend () -> Unit) {
        val uri = Uri.parse(handle.destination)
        val updated = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
        contentResolver.update(uri, updated, null, null)
        log.info { "published MediaStore row → $uri" }
    }

    override fun abort(handle: UploadHandle) {
        val uri = Uri.parse(handle.destination)
        contentResolver.delete(uri, null, null)
        log.error { "aborted upload, deleted MediaStore row $uri" }
    }
}

internal suspend fun writeContentUri(
    body: ByteReadChannel,
    handle: UploadHandle,
    onProgress: OnWrite,
    openOutput: (Uri) -> java.io.OutputStream?,
): Long = withContext(Dispatchers.IO) {
    val stream = openOutput(Uri.parse(handle.destination)) ?: error("Cannot open upload destination")
    stream.use { output ->
        streamUploadBody(body, onProgress) { buffer, length -> output.write(buffer, 0, length) }
    }
}
