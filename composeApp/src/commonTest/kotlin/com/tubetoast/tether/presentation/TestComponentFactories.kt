package com.tubetoast.tether.presentation

import com.arkivanov.decompose.ComponentContext
import com.arkivanov.essenty.lifecycle.LifecycleRegistry
import com.tubetoast.tether.config.DeviceNameStore
import com.tubetoast.tether.config.EphemeralDeviceNamePersistence
import com.tubetoast.tether.peer.FakePeersRepository
import com.tubetoast.tether.peer.Peer
import com.tubetoast.tether.peer.PeersRepository
import com.tubetoast.tether.preferences.FakeFileTransferPreferences
import com.tubetoast.tether.preferences.FakePeerPreferencesStore
import com.tubetoast.tether.presentation.banners.BannersComponent
import com.tubetoast.tether.presentation.banners.PeerConflictRelay
import com.tubetoast.tether.presentation.devicename.DeviceNameComponent
import com.tubetoast.tether.presentation.peercard.receivedCopy
import com.tubetoast.tether.presentation.transfer.PeerTransferComponent
import com.tubetoast.tether.protocol.DeviceType
import com.tubetoast.tether.protocol.PeerIdentity
import com.tubetoast.tether.transfer.BatchSender
import com.tubetoast.tether.transfer.FakeFilePicker
import com.tubetoast.tether.transfer.InboundUpdates
import com.tubetoast.tether.transfer.NoOpTransferActivityTracker
import com.tubetoast.tether.transfer.PeerTransferEngine
import com.tubetoast.tether.transfer.PendingFilesRepository
import com.tubetoast.tether.transfer.ReceiptNotifications
import com.tubetoast.tether.transfer.ReceivedFiles
import com.tubetoast.tether.transfer.fakeBatchSender
import com.tubetoast.tether.transfer.fakePeerTransferEngineRegistry
import kotlinx.coroutines.CoroutineScope

internal fun fakePeerTransferComponentFactory(
    coroutineScope: CoroutineScope,
    onDestroyContext: (String) -> Unit = {},
    pendingFilesRepository: PendingFilesRepository = PendingFilesRepository(),
    filePicker: FakeFilePicker = FakeFilePicker(result = emptyList()),
    onShowDetails: (PeerIdentity) -> Unit = {},
    onEngineCreated: (PeerTransferEngine) -> Unit = {},
    receivedFiles: ReceivedFiles = ReceivedFiles { null },
    batchSenderFactory: () -> BatchSender = fakeBatchSender(),
): (ComponentContext, LifecycleRegistry, Peer, (PeerTransferComponent) -> Unit) -> PeerTransferComponent =
    { childCtx, childLifecycle, peer, onPeerChosen ->
        val wrappedLifecycle = object : LifecycleRegistry by childLifecycle {
            override fun onDestroy() {
                onDestroyContext(peer.id.id)
                childLifecycle.onDestroy()
            }
        }
        val engine = PeerTransferEngine(
            peer = peer.id,
            inboundUpdates = InboundUpdates(),
            batchSenderFactory = batchSenderFactory,
            scope = coroutineScope,
            peerPreferencesStore = FakePeerPreferencesStore(),
        )
        onEngineCreated(engine)
        PeerTransferComponent(
            componentContext = childCtx,
            peer = peer,
            lifecycleRegistry = wrappedLifecycle,
            engine = engine,
            onShowDetails = onShowDetails,
            scope = coroutineScope,
            pendingFilesRepository = pendingFilesRepository,
            filePicker = filePicker,
            conflictRelay = PeerConflictRelay(),
            receivedFiles = receivedFiles,
            fileTransferPreferences = FakeFileTransferPreferences(),
            onPeerChosen = onPeerChosen,
        )
    }

internal fun fakeBannersComponentFactory(
    coroutineScope: CoroutineScope,
    pendingFilesRepository: PendingFilesRepository = PendingFilesRepository(),
    peersRepository: PeersRepository = FakePeersRepository(),
): (ComponentContext) -> BannersComponent =
    { bannersCtx ->
        BannersComponent(
            componentContext = bannersCtx,
            pendingFilesRepository = pendingFilesRepository,
            peersRepository = peersRepository,
            engineRegistry = fakePeerTransferEngineRegistry(coroutineScope),
            conflictRelay = PeerConflictRelay(),
            transferActivityTracker = NoOpTransferActivityTracker,
            ownDeviceType = DeviceType.Android,
            coroutineScope = coroutineScope,
        )
    }

internal fun fakeDeviceNameComponentFactory(scope: CoroutineScope): (ComponentContext) -> DeviceNameComponent =
    { deviceNameCtx ->
        DeviceNameComponent(
            componentContext = deviceNameCtx,
            nameStore = DeviceNameStore(EphemeralDeviceNamePersistence()),
            coroutineScope = scope,
        )
    }

internal fun fakeReceiptNotifications(scope: CoroutineScope) = ReceiptNotifications(
    scope = scope,
    updates = InboundUpdates(),
    nameFor = { null },
    body = ::receivedCopy,
    receivedFiles = ReceivedFiles { null },
)
