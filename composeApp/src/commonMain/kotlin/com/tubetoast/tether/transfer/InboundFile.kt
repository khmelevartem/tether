package com.tubetoast.tether.transfer

internal interface InboundFile {
    val bytesWritten: Long

    fun write(buffer: ByteArray, length: Int)

    fun completion(): ReceiveEvent.FileCompleted

    fun commit(onMovedToPhotos: suspend () -> Unit)

    suspend fun abort()
}
