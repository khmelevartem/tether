package com.tubetoast.tether.transfer

import kotlinx.coroutines.flow.Flow

data object ConnectionDrop

interface ConnectionMonitor {
    val drops: Flow<ConnectionDrop>

    /** Receiver's committed count, or null when the transfer cannot be resumed. */
    suspend fun awaitReconnect(sentFiles: Int): Int?
}
