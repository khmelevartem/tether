package com.tubetoast.tether.network

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.webkit.MimeTypeMap
import io.ktor.utils.io.ByteReadChannel
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.info
import ru.pocketbyte.kydra.log.warn
import ru.pocketbyte.kydra.log.wrapper.withTag

private val log = KydraLog.withTag(default = "Upload.Tree")

internal class AndroidTreeUploadStorage(
    private val resolver: ContentResolver,
    private val tree: Uri,
    private val lock: Any,
) : UploadStorage {
    private data class Child(
        val name: String,
        val uri: Uri,
        val directory: Boolean,
    )

    override fun ensureRoot() = Unit

    override fun resolveDestination(relativePath: String): UploadHandle = synchronized(lock) {
        val parts = relativePath.split('/')
        require(parts.none { it.isEmpty() || it == "." || it == ".." || '\\' in it || '\u0000' in it })
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val parents = mutableListOf(root.toString())
        val created = mutableListOf<String>()
        var parent = root
        try {
            for (name in parts.dropLast(1)) {
                val entries = children(parent)
                val existing = entries.firstOrNull { it.name == name }
                parent = if (existing == null) {
                    create(parent, Document.MIME_TYPE_DIR, name, entries).also { created.add(it.toString()) }
                } else {
                    check(existing.directory) { "A file blocks the incoming folder" }
                    existing.uri
                }
                parents.add(parent.toString())
            }
            val entries = children(parent)
            val names = entries.mapTo(mutableSetOf()) { it.name }
            val leaf = dedupFilename(parts.last(), names::contains)
            val extension = leaf.substringAfterLast('.', "").lowercase()
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
            val file = create(parent, mime, leaf, entries)
            log.info { "Created document for incoming upload" }
            UploadHandle(file.toString(), created.asReversed(), parents)
        } catch (e: Exception) {
            removeEmptyFolders(created.asReversed())
            log.warn { "Cannot create incoming document — ${e.message}" }
            throw e
        }
    }

    override suspend fun writeBody(body: ByteReadChannel, handle: UploadHandle, onProgress: OnWrite): Long =
        writeContentUri(body, handle, onProgress, resolver::openOutputStream)

    override fun abort(handle: UploadHandle) = synchronized(lock) {
        try {
            check(DocumentsContract.deleteDocument(resolver, Uri.parse(handle.destination)))
            log.info { "Removed incomplete document" }
        } catch (e: Exception) {
            log.warn { "Cannot remove incomplete document — ${e.message}" }
        }
        removeEmptyFolders(handle.createdDirs)
    }

    private fun create(parent: Uri, mime: String, name: String, entries: List<Child>): Uri {
        val uri = checkNotNull(DocumentsContract.createDocument(resolver, parent, mime, name))
        check(entries.none { it.uri == uri }) { "Provider returned an existing document" }
        return uri
    }

    private fun children(parent: Uri): List<Child> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent))
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        return checkNotNull(resolver.query(uri, columns, null, null)).use { cursor ->
            check(!cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING)) { "Folder still loading" }
            buildList {
                while (cursor.moveToNext()) {
                    val child = DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0))
                    add(Child(cursor.getString(1), child, cursor.getString(2) == Document.MIME_TYPE_DIR))
                }
            }
        }
    }

    private fun removeEmptyFolders(created: List<String>) {
        for (path in created) {
            try {
                val folder = Uri.parse(path)
                if (children(folder).isNotEmpty()) return
                check(DocumentsContract.deleteDocument(resolver, folder))
            } catch (e: Exception) {
                log.warn { "Cannot remove upload folder — ${e.message}" }
                return
            }
        }
    }
}
