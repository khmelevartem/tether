package com.tubetoast.tether.transfer

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import android.system.StructTimespec
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.jvm.javaio.toByteReadChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.warn
import ru.pocketbyte.kydra.log.withMessage
import ru.pocketbyte.kydra.log.wrapper.withTag
import java.io.FileInputStream
import java.io.InputStream

private val log = KydraLog.withTag(default = "UriFileSource")

internal class AndroidUriFileSource(
    private val uri: Uri,
    private val contentResolver: ContentResolver,
    override val relativePath: String,
) : FileSource {
    override val name: String = relativePath.substringAfterLast('/')

    override val sizeBytes: Long? by lazy { queryLong(OpenableColumns.SIZE) }
    private var openStream: InputStream? = null
    private var original: Version? = null

    private sealed interface Version {
        data class File(
            val device: Long,
            val inode: Long,
            val size: Long,
            val modified: StructTimespec,
        ) : Version

        data class Document(
            val modifiedMillis: Long,
        ) : Version
    }

    private fun versionOf(stream: InputStream): Version? = try {
        val info = (stream as? FileInputStream)?.let { Os.fstat(it.fd) }
        if (info != null && OsConstants.S_ISREG(info.st_mode)) {
            Version.File(info.st_dev, info.st_ino, info.st_size, info.st_mtim)
        } else {
            queryLong(DocumentsContract.Document.COLUMN_LAST_MODIFIED)?.takeIf { it > 0 }?.let {
                Version.Document(it)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn { e withMessage "Cannot verify file version for $uri on reconnect" }
        null
    }

    private fun queryLong(column: String): Long? =
        contentResolver.query(uri, arrayOf(column), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(column)
                if (idx >= 0 && !cursor.isNull(idx)) cursor.getLong(idx) else null
            } else {
                null
            }
        }

    override suspend fun openReadChannel(offset: Long): ByteReadChannel = withContext(Dispatchers.IO) {
        tryTakePersistablePermission()
        try {
            close()
            if (offset > 0L && queryLong(OpenableColumns.SIZE) != sizeBytes) throw UnreadableSourceException(name)
            val stream = contentResolver.openInputStream(uri)
                ?: throw UnreadableSourceException(
                    name,
                    IllegalStateException("ContentResolver returned null InputStream for $uri"),
                )
            openStream = stream
            val current = versionOf(stream)
            if (offset == 0L) {
                original = current
            } else if (current == null || current != original) {
                throw UnreadableSourceException(name)
            }
            var remaining = offset
            while (remaining > 0) {
                ensureActive()
                val skipped = stream.skip(remaining)
                when {
                    skipped > 0L -> remaining -= skipped
                    stream.read() == -1 -> throw UnreadableSourceException(name)
                    else -> remaining--
                }
            }
            stream.toByteReadChannel()
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnreadableSourceException) {
            throw e
        } catch (e: Exception) {
            throw UnreadableSourceException(name, e)
        }
    }

    private fun tryTakePersistablePermission() {
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        } catch (e: SecurityException) {
            log.warn { e withMessage "takePersistableUriPermission failed for $uri — using session-scoped access" }
        }
    }

    override fun close() {
        openStream?.close()
        openStream = null
    }
}
