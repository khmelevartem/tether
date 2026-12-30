package com.tubetoast.tether.transfer

import kotlinx.coroutines.flow.Flow

data object ConnectionDrop

data class TransferCheckpoint(
    val received: Int,
    val offset: Long = 0L,
    val activeBytes: Long? = null,
)

interface ConnectionMonitor {
    val drops: Flow<ConnectionDrop>

    /** Committed files and retained bytes of the next file, or null when the transfer cannot be resumed. */
    suspend fun awaitReconnect(sentFiles: Int): TransferCheckpoint?
}
