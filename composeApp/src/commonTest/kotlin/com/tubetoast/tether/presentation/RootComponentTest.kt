package com.tubetoast.tether.presentation

import com.arkivanov.decompose.DefaultComponentContext
import com.arkivanov.essenty.backhandler.BackDispatcher
import com.arkivanov.essenty.lifecycle.LifecycleRegistry
import com.arkivanov.essenty.lifecycle.resume
import com.arkivanov.essenty.statekeeper.StateKeeperDispatcher
import com.tubetoast.tether.discovery.FakeDeviceDiscovery
import com.tubetoast.tether.foundation.IsPickerModeChooserNeeded
import com.tubetoast.tether.peer.PeersRepository
import com.tubetoast.tether.preferences.FakeFileTransferPreferences
import com.tubetoast.tether.presentation.settings.FileTransferSettingsComponent
import com.tubetoast.tether.presentation.settings.SettingsComponent
import com.tubetoast.tether.protocol.Device
import com.tubetoast.tether.transfer.FakeFilePicker
import com.tubetoast.tether.transfer.FakeFileSource
import com.tubetoast.tether.transfer.OpenTarget
import com.tubetoast.tether.transfer.PeerTransferState
import com.tubetoast.tether.transfer.PendingFilesRepository
import com.tubetoast.tether.transfer.PendingFilesSummary
import com.tubetoast.tether.transfer.PerFileStatus
import com.tubetoast.tether.transfer.ReceiptNotification
import com.tubetoast.tether.transfer.ReceiptNotifications
import com.tubetoast.tether.transfer.ReceivedFiles
import com.tubetoast.tether.transfer.toPeerIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.builtins.serializer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RootComponentTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val deviceA = Device(name = "DeviceA", host = "192.168.1.1", port = 8080)
    private val peer = deviceA.toPeerIdentity()

    @Test
    fun `notification keeps the original files after the peer disappears and dismiss returns to settings`() = runTest {
        val notifications = fakeReceiptNotifications(backgroundScope)
        val component = buildComponent(coroutineScope = backgroundScope, receiptNotifications = notifications)
        component.openSettings()
        val files = listOf(
            PerFileStatus.Done("photo.jpg", 20, inPhotos = true),
            PerFileStatus.Done("note.txt", 10, "/Tether/note.txt"),
        )
        val notification = ReceiptNotification("id", "Received 2 files from Alice", OpenTarget.Details, files)
        notifications.open(notification)
        runCurrent()
        val prompt = assertNotNull(component.state.value.receipt)
        assertEquals(files, prompt.files)
        assertEquals(
            "Open Photos",
            prompt.actions
                .getValue(files.first())
                .single()
                .label,
        )
        val actions = prompt.actions.getValue(files.last())
        assertEquals(listOf("Open file", "Open folder"), actions.map { it.label })
        component.openReceivedFile("stale", actions.first())
        runCurrent()
        assertEquals(prompt, component.state.value.receipt)
        component.dismissReceipt()
        runCurrent()
        assertNull(component.state.value.receipt)
        assertIs<RootComponent.Child.SettingsChild>(component.stack.value.active.instance)
    }

    @Test
    fun `initial stack contains single PeerListChild`() = runTest {
        val component = buildComponent(coroutineScope = backgroundScope)

        assertEquals(1, component.stack.value.items.size)
        assertIs<RootComponent.Child.PeerListChild>(component.stack.value.active.instance)
    }

    @Test
    fun `showTransferDetails pushes TransferDetailsChild then back pops to PeerListChild`() = runTest {
        val devices = MutableStateFlow(listOf(deviceA))
        val backDispatcher = BackDispatcher()
        val component = buildComponent(
            backDispatcher = backDispatcher,
            devices = devices,
            coroutineScope = backgroundScope,
        )
        runCurrent()

        component.showTransferDetails(peer)

        assertEquals(2, component.stack.value.items.size)
        assertIs<RootComponent.Child.TransferDetailsChild>(component.stack.value.active.instance)

        backDispatcher.back()

        assertEquals(1, component.stack.value.items.size)
        assertIs<RootComponent.Child.PeerListChild>(component.stack.value.active.instance)
    }

    @Test
    fun `childStack initialises to PeerListChild even when supplied StateKeeper bundle is non-empty`() = runTest {
        val priorDispatcher = StateKeeperDispatcher()
        priorDispatcher.register("sentinel", String.serializer()) { "saved" }
        val nonEmptySavedState = priorDispatcher.save()

        val restoredContext = DefaultComponentContext(
            lifecycle = LifecycleRegistry().also { it.resume() },
            stateKeeper = StateKeeperDispatcher(nonEmptySavedState),
        )
        val component = buildComponent(context = restoredContext, coroutineScope = backgroundScope)

        assertEquals(1, component.stack.value.items.size)
        assertIs<RootComponent.Child.PeerListChild>(component.stack.value.active.instance)
    }

    @Test
    fun `setPending stores summary and clear resets to null`() = runTest {
        val repo = PendingFilesRepository()

        assertNull(repo.pending.value?.summary)

        val sources = listOf(FakeFileSource("a.txt", 512L), FakeFileSource("b.txt", 512L))
        repo.setPending(sources)

        assertEquals(PendingFilesSummary.from(sources), repo.pending.value?.summary)
        assertNotEquals(null, repo.pending.value?.summary)

        repo.clear()

        assertNull(repo.pending.value?.summary)
    }

    @Test
    fun `onCardClick with pending sources routes startOutbound and clears pending`() = runTest {
        val devices = MutableStateFlow(listOf(deviceA))
        val repo = PendingFilesRepository()
        val component = buildComponent(
            devices = devices,
            pendingFilesRepository = repo,
            coroutineScope = backgroundScope,
        )
        runCurrent()

        val peerComponent = component.peerListComponent.peerTransferComponent(peer)
        assertNotNull(peerComponent)

        val sources = listOf(FakeFileSource("file.txt", 100L))
        repo.setPending(sources)
        peerComponent.onCardClick()
        runCurrent()

        assertIs<PeerTransferState.Sent>(peerComponent.state.value.transfer)
        assertNull(repo.pending.value?.summary)
    }

    @Test
    fun `onCardClick without pending sources shows chooser or picks per platform`() = runTest {
        val devices = MutableStateFlow(listOf(deviceA))
        val picker = FakeFilePicker(result = emptyList())
        val component = buildComponent(
            devices = devices,
            filePicker = picker,
            coroutineScope = backgroundScope,
        )
        runCurrent()

        val peerComponent = component.peerListComponent.peerTransferComponent(peer)
        assertNotNull(peerComponent)

        peerComponent.onCardClick()
        runCurrent()

        if (IsPickerModeChooserNeeded) {
            assertTrue(component.peerListComponent.state.value.showPickerModeChooser)
            assertFalse(picker.pickFilesCalled)
        } else {
            assertTrue(picker.pickFilesCalled)
            assertFalse(component.peerListComponent.state.value.showPickerModeChooser)
        }
    }

    @Test
    fun `showTransferDetails pushes TransferDetailsChild onto stack`() = runTest {
        val devices = MutableStateFlow(listOf(deviceA))
        val component = buildComponent(devices = devices, coroutineScope = backgroundScope)
        runCurrent()

        component.showTransferDetails(peer)

        assertEquals(2, component.stack.value.items.size)
        assertIs<RootComponent.Child.TransferDetailsChild>(component.stack.value.active.instance)
    }

    @Test
    fun `transferDetailsComponent onBack pops back to PeerListChild`() = runTest {
        val devices = MutableStateFlow(listOf(deviceA))
        val backDispatcher = BackDispatcher()
        val component = buildComponent(
            backDispatcher = backDispatcher,
            devices = devices,
            coroutineScope = backgroundScope,
        )
        runCurrent()

        component.showTransferDetails(peer)
        val detailsChild = component.stack.value.active.instance
        assertIs<RootComponent.Child.TransferDetailsChild>(detailsChild)

        detailsChild.component.onBack()

        assertEquals(1, component.stack.value.items.size)
        assertIs<RootComponent.Child.PeerListChild>(component.stack.value.active.instance)
    }

    @Test
    fun `onFilesDropped with empty list does not call setPending`() = runTest {
        val repo = PendingFilesRepository()
        val component = buildComponent(pendingFilesRepository = repo, coroutineScope = backgroundScope)

        component.onFilesDropped(emptyList())

        assertNull(repo.pending.value)
    }

    @Test
    fun `onFilesDropped with non-empty list calls setPending with correct summary`() = runTest {
        val repo = PendingFilesRepository()
        val component = buildComponent(pendingFilesRepository = repo, coroutineScope = backgroundScope)
        val sources = listOf(FakeFileSource("a.txt", 100L), FakeFileSource("b.txt", 200L))

        component.onFilesDropped(sources)

        val pending = repo.pending.value
        assertNotNull(pending)
        assertEquals(2, pending.summary.fileCount)
        assertEquals(300L, pending.summary.totalBytes)
    }

    @Test
    fun `onDragEntered sets dragActive true`() = runTest {
        val component = buildComponent(coroutineScope = backgroundScope)

        component.onDragEntered()

        assertTrue(component.state.value.dragActive)
    }

    @Test
    fun `onDragExited sets dragActive false`() = runTest {
        val component = buildComponent(coroutineScope = backgroundScope)
        component.onDragEntered()

        component.onDragExited()

        assertEquals(false, component.state.value.dragActive)
    }

    @Test
    fun `onFilesDropped resets dragActive to false`() = runTest {
        val component = buildComponent(coroutineScope = backgroundScope)
        component.onDragEntered()
        val sources = listOf(FakeFileSource("x.txt", 50L))

        component.onFilesDropped(sources)

        assertEquals(false, component.state.value.dragActive)
    }

    @Test
    fun `onFilesDropped with empty list resets dragActive and stages nothing`() = runTest {
        val repo = PendingFilesRepository()
        val component = buildComponent(pendingFilesRepository = repo, coroutineScope = backgroundScope)
        component.onDragEntered()

        component.onFilesDropped(emptyList())

        assertEquals(false, component.state.value.dragActive)
        assertNull(repo.pending.value)
    }

    @Test
    fun `onFilesDropped replaces prior pending with new sources`() = runTest {
        val repo = PendingFilesRepository()
        val initial = listOf(FakeFileSource("old.txt", 100L))
        repo.setPending(initial)
        val component = buildComponent(pendingFilesRepository = repo, coroutineScope = backgroundScope)
        val newSources = listOf(FakeFileSource("new.txt", 200L), FakeFileSource("new2.txt", 300L))

        component.onFilesDropped(newSources)

        val pending = repo.pending.value
        assertNotNull(pending)
        assertEquals(PendingFilesSummary.from(newSources), pending.summary)
    }

    @Test
    fun `peerTransferComponent onShowDetails pushes TransferDetailsChild`() = runTest {
        val devices = MutableStateFlow(listOf(deviceA))
        val component = buildComponent(devices = devices, coroutineScope = backgroundScope)
        runCurrent()

        val peerComponent = component.peerListComponent.peerTransferComponent(peer)
        assertNotNull(peerComponent)

        peerComponent.onShowDetails()

        assertEquals(2, component.stack.value.items.size)
        val active = component.stack.value.active.instance
        assertIs<RootComponent.Child.TransferDetailsChild>(active)
    }

    @Test
    fun `openSettings pushes SettingsChild onto stack`() = runTest {
        val component = buildComponent(coroutineScope = backgroundScope)

        component.openSettings()

        assertEquals(2, component.stack.value.items.size)
        assertIs<RootComponent.Child.SettingsChild>(component.stack.value.active.instance)
    }

    @Test
    fun `openSettings then back dispatcher pops to PeerListChild`() = runTest {
        val backDispatcher = BackDispatcher()
        val component = buildComponent(
            backDispatcher = backDispatcher,
            coroutineScope = backgroundScope,
        )

        component.openSettings()
        assertEquals(2, component.stack.value.items.size)
        assertIs<RootComponent.Child.SettingsChild>(component.stack.value.active.instance)

        backDispatcher.back()

        assertEquals(1, component.stack.value.items.size)
        assertIs<RootComponent.Child.PeerListChild>(component.stack.value.active.instance)
    }

    @Test
    fun `settingsChild component onBack pops to PeerListChild`() = runTest {
        val component = buildComponent(coroutineScope = backgroundScope)

        component.openSettings()
        val settingsChild = component.stack.value.active.instance
        assertIs<RootComponent.Child.SettingsChild>(settingsChild)

        settingsChild.component.onBack()

        assertEquals(1, component.stack.value.items.size)
        assertIs<RootComponent.Child.PeerListChild>(component.stack.value.active.instance)
    }

    @Test
    fun `settingsChild component fileTransfer is non-null`() = runTest {
        val component = buildComponent(coroutineScope = backgroundScope)

        component.openSettings()
        val settingsChild = component.stack.value.active.instance
        assertIs<RootComponent.Child.SettingsChild>(settingsChild)

        assertNotNull(settingsChild.component.fileTransfer)
    }

    @Test
    fun `openSettings twice keeps stack size 2 with SettingsChild active — pushNew dedup`() = runTest {
        val component = buildComponent(coroutineScope = backgroundScope)

        component.openSettings()
        component.openSettings()

        assertEquals(2, component.stack.value.items.size)
        assertIs<RootComponent.Child.SettingsChild>(component.stack.value.active.instance)
    }

    @Test
    fun `openSettings then back then openSettings again shows SettingsChild at stack size 2`() = runTest {
        val backDispatcher = BackDispatcher()
        val component = buildComponent(
            backDispatcher = backDispatcher,
            coroutineScope = backgroundScope,
        )

        component.openSettings()
        backDispatcher.back()
        assertEquals(1, component.stack.value.items.size)
        assertIs<RootComponent.Child.PeerListChild>(component.stack.value.active.instance)

        component.openSettings()

        assertEquals(2, component.stack.value.items.size)
        assertIs<RootComponent.Child.SettingsChild>(component.stack.value.active.instance)
    }

    private fun buildComponent(
        context: DefaultComponentContext = defaultContext(),
        backDispatcher: BackDispatcher? = null,
        devices: MutableStateFlow<List<Device>> = MutableStateFlow(emptyList()),
        pendingFilesRepository: PendingFilesRepository = PendingFilesRepository(),
        filePicker: FakeFilePicker = FakeFilePicker(result = emptyList()),
        coroutineScope: CoroutineScope,
        receiptNotifications: ReceiptNotifications = fakeReceiptNotifications(coroutineScope),
    ): RootComponent {
        val ctx = if (backDispatcher != null) {
            DefaultComponentContext(
                lifecycle = context.lifecycle,
                stateKeeper = context.stateKeeper,
                instanceKeeper = context.instanceKeeper,
                backHandler = backDispatcher,
            )
        } else {
            context
        }
        val peersRepository = PeersRepository(
            discovery = FakeDeviceDiscovery(devices),
            scope = coroutineScope,
        )
        return RootComponent(
            receiptNotifications = receiptNotifications,
            receivedFiles = ReceivedFiles { null },
            componentContext = ctx,
            pendingFilesRepository = pendingFilesRepository,
            peerListFactory = { childCtx, onShowDetails, onOpenSettings ->
                PeerListComponent(
                    componentContext = childCtx,
                    peersRepository = peersRepository,
                    peerTransferComponentFactory = fakePeerTransferComponentFactory(
                        coroutineScope = coroutineScope,
                        pendingFilesRepository = pendingFilesRepository,
                        filePicker = filePicker,
                        onShowDetails = onShowDetails,
                    ),
                    bannersComponentFactory = fakeBannersComponentFactory(
                        coroutineScope = coroutineScope,
                        pendingFilesRepository = pendingFilesRepository,
                        peersRepository = peersRepository,
                    ),
                    deviceNameComponentFactory = fakeDeviceNameComponentFactory(coroutineScope),
                    coroutineScope = coroutineScope,
                    onOpenSettings = onOpenSettings,
                )
            },
            settingsFactory = { settingsCtx, onBack ->
                SettingsComponent(
                    componentContext = settingsCtx,
                    fileTransferComponentFactory = { ftCtx ->
                        FileTransferSettingsComponent(
                            componentContext = ftCtx,
                            saveLocationPicker = null,
                            preferences = FakeFileTransferPreferences(),
                        )
                    },
                    onBack = onBack,
                )
            },
        )
    }

    private fun defaultContext(): DefaultComponentContext {
        val lifecycle = LifecycleRegistry()
        lifecycle.resume()
        return DefaultComponentContext(lifecycle)
    }
}
