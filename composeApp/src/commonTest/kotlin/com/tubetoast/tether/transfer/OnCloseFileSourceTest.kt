package com.tubetoast.tether.transfer

import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class OnCloseFileSourceTest {
    @Test
    fun `each open releases its grant exactly once`() = runTest {
        var callCount = 0
        val source = OnCloseFileSource(NoOpFileSource()) { { callCount++ } }
        source.close()
        assertEquals(0, callCount)
        repeat(2) { attempt ->
            source.openReadChannel()
            source.close()
            source.close()
            assertEquals(attempt + 1, callCount)
        }
    }

    @Test
    fun `an inner close failure still releases the grant once`() = runTest {
        var callCount = 0
        val throwing = object : FileSource {
            override val name = "f"
            override val relativePath = "f"
            override val sizeBytes: Long? = null
            override val materializesLazily = false

            override suspend fun openReadChannel(offset: Long): ByteReadChannel = ByteReadChannel(ByteArray(0))

            override fun close() = throw RuntimeException("inner close failed")
        }
        val source = OnCloseFileSource(throwing) { { callCount++ } }
        source.openReadChannel()

        assertFailsWith<RuntimeException> { source.close() }
        assertEquals(1, callCount)

        source.close()
        assertEquals(1, callCount)
    }

    private class NoOpFileSource : FileSource {
        override val name = "f"
        override val relativePath = "f"
        override val sizeBytes: Long? = null
        override val materializesLazily = false

        override suspend fun openReadChannel(offset: Long): ByteReadChannel = ByteReadChannel(ByteArray(0))

        override fun close() = Unit
    }
}
