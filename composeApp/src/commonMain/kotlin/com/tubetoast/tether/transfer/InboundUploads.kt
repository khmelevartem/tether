package com.tubetoast.tether.transfer

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The engine holds [lock] for session transitions. Each HTTP attempt takes it only between network reads. */
internal class InboundUploads(
    private val scope: CoroutineScope,
    private val lock: Mutex,
    private val expireReconnect: suspend () -> Boolean,
    private val apply: suspend (ReceiveEvent) -> Unit,
) {
    private val retired = mutableSetOf<Long>()
    private var current: Attempt? = null
    private var file: InboundFile? = null
    private var fileGuard: Job? = null

    val currentAttemptRetired: Boolean get() = current?.id in retired
    val hasTrackedAttempt: Boolean get() = current?.id != null && !currentAttemptRetired

    fun activeBytes(attemptId: Long?): Long? {
        val upload = current ?: return null
        if (attemptId == null || attemptId != upload.id || attemptId in retired || !upload.owner.isActive) return null
        return file?.bytesWritten ?: upload.start.receivedBytes
    }

    suspend fun reset(receiverCancelled: Boolean) {
        retired.clear()
        discard(receiverCancelled)
    }

    private suspend fun discard(receiverCancelled: Boolean) {
        current?.owner?.cancel(UploadAborted(receiverCancelled))
        current = null
        release()?.abort()
    }

    private fun release(): InboundFile? {
        fileGuard?.cancel()
        fileGuard = null
        return file.also { file = null }
    }

    suspend fun retireAttempt(attemptId: Long?, active: PeerTransferState.ActiveInbound): Long? {
        val upload = current
        if (upload != null && (attemptId == null || attemptId != upload.id)) return null
        // A reconnect can overtake its upload on a separate socket.
        if (attemptId != null) {
            val maxAttempts = minOf(active.totalFiles.toLong(), active.perFile.size + 1L) * (MAX_FILE_RETRIES + 1)
            if (retired.add(attemptId) && retired.size > maxAttempts) {
                apply(ReceiveEvent.TimedOut)
                return null
            }
        }
        if (upload != null) {
            upload.owner.cancel(UploadAborted(receiverCancelled = false))
            apply(ReceiveEvent.ConnectionLost)
        }
        return file?.bytesWritten ?: 0L
    }

    suspend fun beginAttempt(
        start: ReceiveEvent.Progress,
        attemptId: Long?,
        resumeFrom: Long?,
        owner: Job,
        saveLocation: String?,
    ): Attempt {
        if (attemptId != null && attemptId in retired) throw UploadAborted(receiverCancelled = false)
        val previous = current
        if (resumeFrom == null) {
            discard(receiverCancelled = false)
        } else if (attemptId == null ||
            resumeFrom !in retired ||
            previous?.id != resumeFrom ||
            previous.start.name != start.name ||
            previous.start.totalBytes != start.totalBytes ||
            file?.bytesWritten != start.receivedBytes
        ) {
            throw UploadAborted(receiverCancelled = false)
        }
        val attempt = Attempt(attemptId, owner, saveLocation, start, file)
        current = attempt
        apply(start)
        return attempt
    }

    inner class Attempt(
        val id: Long?,
        val owner: Job,
        val saveLocation: String?,
        val start: ReceiveEvent.Progress,
        val resumedFile: InboundFile?,
    ) {
        private suspend fun checkCurrent() {
            owner.ensureActive()
            if (current !== this || expireReconnect()) throw UploadAborted(receiverCancelled = false)
        }

        suspend fun attach(destination: InboundFile) {
            try {
                lock.withLock {
                    checkCurrent()
                    scope.ensureActive()
                    file = destination
                    fileGuard = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            withContext(NonCancellable) {
                                lock.withLock {
                                    if (file === destination) discard(receiverCancelled = false)
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                destination.abort()
                throw e
            }
        }

        suspend fun append(buffer: ByteArray, length: Int) = lock.withLock {
            checkCurrent()
            try {
                checkNotNull(file).write(buffer, length)
            } catch (e: Exception) {
                release()?.abort()
                throw e
            }
        }

        suspend fun progress(event: ReceiveEvent.Progress) = lock.withLock {
            checkCurrent()
            apply(event)
        }

        suspend fun failed(event: ReceiveEvent) = withContext(NonCancellable) {
            lock.withLock {
                if (current !== this@Attempt || id in retired || expireReconnect()) return@withLock
                if (event != ReceiveEvent.ConnectionLost || id == null) release()?.abort()
                apply(event)
            }
        }

        suspend fun commit(event: ReceiveEvent.FileCompleted, commit: () -> Unit) = lock.withLock {
            checkCurrent()
            withContext(NonCancellable) {
                val destination = release()
                try {
                    commit()
                } catch (e: Exception) {
                    destination?.abort()
                    throw e
                }
                current = null
                apply(event)
            }
        }

        suspend fun releaseIfDetached() = withContext(NonCancellable) {
            lock.withLock {
                if (current === this@Attempt && file == null) current = null
            }
        }
    }
}
