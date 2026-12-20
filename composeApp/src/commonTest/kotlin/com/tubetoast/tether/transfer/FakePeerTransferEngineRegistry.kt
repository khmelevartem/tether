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
            inboundUpdates = InboundUpdates(),
            batchSenderFactory = fakeBatchSender(),
            scope = appScope,
            peerPreferencesStore = FakePeerPreferencesStore(),
        )
    },
)
