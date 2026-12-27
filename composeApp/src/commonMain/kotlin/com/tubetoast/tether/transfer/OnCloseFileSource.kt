@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.tubetoast.tether.transfer

import io.ktor.utils.io.ByteReadChannel
import kotlin.concurrent.atomics.AtomicReference

internal class OnCloseFileSource(
    private val inner: FileSource,
    private val acquire: () -> () -> Unit,
) : FileSource by inner {
    private val release = AtomicReference<(() -> Unit)?>(null)

    override suspend fun openReadChannel(offset: Long): ByteReadChannel {
        if (release.load() == null) release.store(acquire())
        return inner.openReadChannel(offset)
    }

    override fun close() {
        val finish = release.exchange(null) ?: return
        try {
            inner.close()
        } finally {
            finish()
        }
    }
}
