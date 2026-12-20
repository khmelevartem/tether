package com.tubetoast.tether.transfer

import com.tubetoast.tether.preferences.FakePeerPreferencesStore
import kotlinx.coroutines.CoroutineScope

fun fakePeerTransferEngineRegistry(
    appScope: CoroutineScope,
): PeerTransferEngineRegistry = PeerTransferEngineRegistry(
    appScope = appScope,
    engineFactory = { id, _ ->
        PeerTransferEngine(
            peer = id,
            batchSenderFactory = fakeBatchSender(),
            scope = appScope,
            peerPreferencesStore = FakePeerPreferencesStore(),
        )
    },
)
