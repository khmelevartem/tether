package com.tubetoast.tether.transfer

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import com.tubetoast.tether.network.AndroidMediaStoreUploadStorage
import com.tubetoast.tether.util.tryOpen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class AndroidReceivedFiles(
    private val context: Context,
) : ReceivedFiles {
    override suspend fun open(target: OpenTarget): String? = withContext(Dispatchers.IO) {
        val path = when (target) {
            is OpenTarget.File -> target.path
            is OpenTarget.Folder -> target.path
            else -> return@withContext null
        }
        val folder = if (target is OpenTarget.File) target.folder else path
        target.tryOpen({ location(folder) }) {
            val uri = Uri.parse(path)
            if (uri.scheme != ContentResolver.SCHEME_CONTENT) return@tryOpen false
            val type = if (target is OpenTarget.Folder) {
                DocumentsContract.Document.MIME_TYPE_DIR
            } else {
                context.contentResolver.getType(uri) ?: "application/octet-stream"
            }
            if (type == "application/vnd.android.package-archive") return@tryOpen false
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, type)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (target is OpenTarget.File || DocumentsContract.isTreeUri(uri)) {
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                if (target is OpenTarget.Folder) {
                    // DocumentsUI can resume at the last browsed directory without consuming the new URI.
                    addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                }
            }
            context.startActivity(intent)
            true
        }
    }

    private fun location(folder: String?): String {
        val uri = folder?.let(Uri::parse)
        val path = if (uri == null) {
            AndroidMediaStoreUploadStorage.defaultSaveLocation
        } else {
            runCatching {
                val id = DocumentsContract.getDocumentId(uri)
                AndroidMediaStoreUploadStorage.primaryPath(uri, id)
                    ?: context.contentResolver.queryDisplayName(uri)
            }.getOrNull()
        }
        if (path.isNullOrBlank()) return "Files"
        val parts = path.split('/').mapIndexed { index, name ->
            if (index == 0 && name == android.os.Environment.DIRECTORY_DOWNLOADS) "Downloads" else name
        }
        return parts.joinToString(" → ", prefix = "Files → ")
    }
}
