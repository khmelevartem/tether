package com.tubetoast.tether.network

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.error
import ru.pocketbyte.kydra.log.info
import ru.pocketbyte.kydra.log.wrapper.withTag

private val log = KydraLog.withTag(default = "Upload.MediaStore")

internal class AndroidMediaStoreUploadStorage(
    private val contentResolver: ContentResolver,
    private val openOutput: (Uri) -> java.io.OutputStream? = contentResolver::openOutputStream,
) : UploadStorage {
    companion object {
        private const val AUTHORITY = "com.android.externalstorage.documents"
        private const val PRIMARY = "primary:"
        val defaultSaveLocation = "${Environment.DIRECTORY_DOWNLOADS}/Tether"

        fun primaryPath(uri: Uri, id: String): String? =
            if (uri.authority == AUTHORITY && id.startsWith(PRIMARY)) {
                id.removePrefix(PRIMARY).takeIf(String::isNotBlank)
            } else {
                null
            }
    }

    override fun ensureRoot() = Unit

    override fun resolveDestination(relativePath: String): UploadHandle {
        val leaf = relativePath.substringAfterLast('/', relativePath)
        val subDir = relativePath.substringBeforeLast('/', "")
        val mediaRelativePath = if (subDir.isEmpty()) defaultSaveLocation else "$defaultSaveLocation/$subDir"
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
                DocumentsContract.buildDocumentUri(AUTHORITY, "$PRIMARY$it").toString()
            },
        )
    }

    override fun openSink(handle: UploadHandle): UploadSink =
        handle.openContentUri(openOutput)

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
