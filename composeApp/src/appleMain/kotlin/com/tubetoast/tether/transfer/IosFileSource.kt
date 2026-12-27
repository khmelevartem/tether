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
import platform.posix.fclose
import platform.posix.feof
import platform.posix.fopen
import platform.posix.fread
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
    private var closed = false

    override suspend fun openReadChannel(): ByteReadChannel {
        closed = false
        if (securityScoped) {
            accessStarted = url.startAccessingSecurityScopedResource()
        }
        return try {
            buildReadChannel()
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnreadableSourceException) {
            throw e
        } catch (e: Exception) {
            throw UnreadableSourceException(name, e)
        }
    }

    private suspend fun buildReadChannel(): ByteReadChannel {
        val path = url.path
            ?: throw UnreadableSourceException(name, IllegalStateException("NSURL has no path: $url"))
        val file = withContext(Dispatchers.IO) {
            fopen(path, "rb") ?: throw UnreadableSourceException(name, IllegalStateException("fopen failed for $path"))
        }
        val channel = ByteChannel(autoFlush = true)
        val readerScope = CoroutineScope(currentCoroutineContext() + Dispatchers.IO)
        readerJob = readerScope.launch {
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

/**
 * A photo-picker result that materializes lazily: the heavy `loadFileRepresentation` export plus
 * temp move runs inside [openReadChannel], not at pick time — so the cost lands in the visible
 * "Sending" state rather than freezing the picker, and each read re-materializes a fresh temp so a
 * prior attempt's [close] (which deletes that temp) cannot break a retry. Holds [provider] strongly
 * for the source's lifetime; [sizeBytes] is unknown before materialization, so the transfer falls
 * back to chunked encoding.
 */
internal class LazyPhotoFileSource(
    private val provider: NSItemProvider,
    private val typeId: String,
    override val relativePath: String,
) : FileSource {
    override val name: String = relativePath.substringAfterLast('/')

    override val materializesLazily: Boolean = true

    // Unknown until the first openReadChannel materializes the file; PeerFileSender reads sizeBytes
    // right after openReadChannel (same call, evaluated later), so the receiver still gets a
    // Content-Length and progress can resolve. @Volatile: written on the send coroutine, read by
    // BatchSender's progress coroutine.
    @Volatile
    private var materializedSize: Long? = null
    override val sizeBytes: Long? get() = materializedSize

    private var inner: IosFileSource? = null

    override suspend fun openReadChannel(): ByteReadChannel {
        // Drop a prior attempt's temp before re-materializing, so a re-open without an intervening
        // close() cannot leak it (the caller normally closes per attempt, but don't depend on it).
        inner?.close()
        val tempUrl = materialize()
        materializedSize = fileSizeOf(tempUrl)
        return tempCopyFileSource(tempUrl, relativePath, sizeBytes = materializedSize)
            .also { inner = it }
            .openReadChannel()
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
