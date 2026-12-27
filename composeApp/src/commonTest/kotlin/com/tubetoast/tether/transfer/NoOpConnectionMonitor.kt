package com.tubetoast.tether.transfer

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow

internal object NoOpConnectionMonitor : ConnectionMonitor {
    override val drops: Flow<ConnectionDrop> = MutableSharedFlow()

    override suspend fun awaitReconnect(sentFiles: Int): TransferCheckpoint? = throw UploadInterruptedException(
        "No reconnect",
    )
}
