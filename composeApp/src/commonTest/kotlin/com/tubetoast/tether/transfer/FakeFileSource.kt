package com.tubetoast.tether.transfer

import io.ktor.utils.io.ByteReadChannel

internal class FakeFileSource(
    override val name: String,
    override val sizeBytes: Long?,
    override val relativePath: String = name,
    val throwOnOpen: Throwable? = null,
    override val materializesLazily: Boolean = false,
) : FileSource {
    var closeCalled = false

    override suspend fun openReadChannel(offset: Long): ByteReadChannel {
        throwOnOpen?.let { throw it }
        return ByteReadChannel(ByteArray(((sizeBytes ?: 0) - offset).toInt()) { (offset + it).toByte() })
    }

    override fun close() {
        closeCalled = true
    }
}
