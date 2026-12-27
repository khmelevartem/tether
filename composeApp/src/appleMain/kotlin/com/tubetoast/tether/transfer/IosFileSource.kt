@file:OptIn(ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.tubetoast.tether.transfer

import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeFully
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSItemProvider
import platform.Foundation.NSNumber
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSURLFileSizeKey
import platform.Foundation.NSUUID
import platform.posix.SEEK_SET
import platform.posix.fclose
import platform.posix.feof
import platform.posix.fileno
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fseek
import platform.posix.fstat
import platform.posix.stat
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.warn
import ru.pocketbyte.kydra.log.wrapper.withTag
import kotlin.concurrent.Volatile
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val log = KydraLog.withTag(default = "IosFileSource")

private const val READ_BUFFER_SIZE = 65_536

/**
 * @param securityScoped when true, calls startAccessingSecurityScopedResource before reading
 *   and stopAccessingSecurityScopedResource in close(). Photo picker results pass false because
 *   the URL is a temp copy that is not security-scoped.
 * @param onClose called in close() after security scope is released; used by photo-backed sources
 *   to delete their temp copy.
 */
internal class IosFileSource(
    private val url: NSURL,
    override val relativePath: String,
    override val sizeBytes: Long?,
    private val securityScoped: Boolean,
    private val onClose: (() -> Unit)? = null,
) : FileSource {
    override val name: String = relativePath.substringAfterLast('/')
    private var accessStarted = false
    private var readerJob: Job? = null
    private var original: Version? = null

    private data class Version(
        val device: Int,
        val inode: ULong,
        val size: Long,
        val seconds: Long,
        val nanos: Long,
    )

    private var closed = false

    override suspend fun openReadChannel(offset: Long): ByteReadChannel {
        closed = false
        if (securityScoped && !accessStarted) {
            accessStarted = url.startAccessingSecurityScopedResource()
        }
        return try {
            buildReadChannel(offset)
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnreadableSourceException) {
            throw e
        } catch (e: Exception) {
            throw UnreadableSourceException(name, e)
        }
    }

    private suspend fun buildReadChannel(offset: Long): ByteReadChannel {
        val path = url.path
            ?: throw UnreadableSourceException(name, IllegalStateException("NSURL has no path: $url"))
        readerJob?.cancel()
        val channel = ByteChannel(autoFlush = true)
        val readerScope = CoroutineScope(currentCoroutineContext() + Dispatchers.IO)
        withContext(Dispatchers.IO) {
            val file = fopen(path, "rb") ?: throw UnreadableSourceException(name)
            try {
                memScoped {
                    val info = alloc<stat>()
                    if (fstat(fileno(file), info.ptr) != 0) throw UnreadableSourceException(name)
                    val current =
                        Version(
                            info.st_dev,
                            info.st_ino,
                            info.st_size,
                            info.st_mtimespec.tv_sec,
                            info.st_mtimespec.tv_nsec,
                        )
                    if (offset == 0L) {
                        original = current
                    } else if (current != original ||
                        offset > info.st_size ||
                        (sizeBytes != null && info.st_size != sizeBytes) ||
                        fseek(file, offset, SEEK_SET) != 0
                    ) {
                        throw UnreadableSourceException(name)
                    }
                }
            } catch (e: Throwable) {
                fclose(file)
                throw e
            }
            readerJob = readerScope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    memScoped {
                        val buf = allocArray<ByteVar>(READ_BUFFER_SIZE)
                        while (true) {
                            val n = fread(buf, 1u, READ_BUFFER_SIZE.toULong(), file).toInt()
                            if (n > 0) channel.writeFully(buf.readBytes(n))
                            if (n < READ_BUFFER_SIZE) {
                                if (feof(file) != 0) break
                                throw UnreadableSourceException(name, IllegalStateException("fread error for $path"))
                            }
                        }
                    }
                    channel.flushAndClose()
                } catch (e: CancellationException) {
                    channel.cancel(e)
                    throw e
                } catch (e: Exception) {
                    val cause = if (e is UnreadableSourceException) e else UnreadableSourceException(name, e)
                    channel.cancel(cause)
                } finally {
                    fclose(file)
                }
            }
        }
        return channel
    }

    override fun close() {
        if (closed) return
        closed = true
        readerJob?.cancel()
        if (accessStarted) {
            url.stopAccessingSecurityScopedResource()
            accessStarted = false
        }
        try {
            onClose?.invoke()
        } catch (e: Exception) {
            log.warn { "close callback failed for $name: ${e.message}" }
        }
    }
}

internal fun securityScopedFileSource(url: NSURL, relativePath: String, sizeBytes: Long?): IosFileSource =
    IosFileSource(url = url, relativePath = relativePath, sizeBytes = sizeBytes, securityScoped = true)

internal fun tempCopyFileSource(url: NSURL, relativePath: String, sizeBytes: Long?): IosFileSource =
    IosFileSource(
        url = url,
        relativePath = relativePath,
        sizeBytes = sizeBytes,
        securityScoped = false,
        onClose = {
            val path = url.path
            if (path != null) {
                NSFileManager.defaultManager.removeItemAtPath(path, error = null)
            }
        },
    )

internal class LazyPhotoFileSource(
    private val provider: NSItemProvider,
    private val typeId: String,
    override val relativePath: String,
) : FileSource {
    override val name: String = relativePath.substringAfterLast('/')

    override val materializesLazily: Boolean = true

    @Volatile
    private var materializedSize: Long? = null
    override val sizeBytes: Long? get() = materializedSize

    private var inner: IosFileSource? = null

    override suspend fun openReadChannel(offset: Long): ByteReadChannel {
        val source = inner ?: run {
            val url = materialize()
            materializedSize = fileSizeOf(url)
            tempCopyFileSource(url, relativePath, sizeBytes = materializedSize).also { inner = it }
        }
        return source.openReadChannel(offset)
    }

    override fun close() {
        inner?.close()
        inner = null
    }

    private suspend fun materialize(): NSURL = suspendCancellableCoroutine { cont ->
        val progress = provider.loadFileRepresentationForTypeIdentifier(typeId) { url, error ->
            val dest = url?.let { moveToTemp(it) }
            if (dest != null) {
                // If the coroutine is (or gets) cancelled, the resumed temp is dropped — delete it
                // via the onCancellation handler so it cannot leak in NSTemporaryDirectory. This
                // closes the window between an isActive check and resume.
                cont.resume(dest) { _, _, _ -> NSFileManager.defaultManager.removeItemAtURL(dest, error = null) }
            } else {
                cont.resumeWithException(
                    UnreadableSourceException(
                        name,
                        IllegalStateException(
                            error?.localizedDescription ?: if (url != null) "temp move failed" else "photo load failed",
                        ),
                    ),
                )
            }
        }
        cont.invokeOnCancellation { progress.cancel() }
    }

    // The system temp URL is valid only for the duration of the load handler; move it out before returning.
    private fun moveToTemp(systemUrl: NSURL): NSURL? {
        val ext = systemUrl.pathExtension?.takeIf { it.isNotEmpty() }?.let { ".$it" } ?: ""
        val destUrl = NSURL.fileURLWithPath("${NSTemporaryDirectory()}tether-photo-${NSUUID().UUIDString}$ext")
        return memScoped {
            val errorPtr = alloc<ObjCObjectVar<NSError?>>()
            if (NSFileManager.defaultManager.moveItemAtURL(systemUrl, toURL = destUrl, error = errorPtr.ptr)) {
                destUrl
            } else {
                log.warn { "photo temp move failed for $name: ${errorPtr.value?.localizedDescription}" }
                null
            }
        }
    }

    private fun fileSizeOf(url: NSURL): Long? = memScoped {
        val errorPtr = alloc<ObjCObjectVar<NSError?>>()
        val values = url.resourceValuesForKeys(listOf(NSURLFileSizeKey), errorPtr.ptr)
        (values?.get(NSURLFileSizeKey) as? NSNumber)?.longLongValue
    }
}
