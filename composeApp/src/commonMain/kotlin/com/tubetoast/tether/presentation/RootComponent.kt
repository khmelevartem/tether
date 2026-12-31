package com.tubetoast.tether.presentation

import com.arkivanov.decompose.ComponentContext
import com.arkivanov.decompose.childContext
import com.arkivanov.decompose.router.stack.ChildStack
import com.arkivanov.decompose.router.stack.StackNavigation
import com.arkivanov.decompose.router.stack.childStack
import com.arkivanov.decompose.router.stack.pop
import com.arkivanov.decompose.router.stack.pushNew
import com.arkivanov.decompose.value.MutableValue
import com.arkivanov.decompose.value.Value
import com.arkivanov.decompose.value.update
import com.arkivanov.essenty.lifecycle.coroutines.coroutineScope
import com.tubetoast.tether.presentation.settings.SettingsComponent
import com.tubetoast.tether.presentation.transfer.OpenAction
import com.tubetoast.tether.presentation.transfer.TransferDetailsComponent
import com.tubetoast.tether.presentation.transfer.rowActions
import com.tubetoast.tether.protocol.PeerIdentity
import com.tubetoast.tether.transfer.FileSource
import com.tubetoast.tether.transfer.OpenTarget
import com.tubetoast.tether.transfer.PendingFilesRepository
import com.tubetoast.tether.transfer.PerFileStatus
import com.tubetoast.tether.transfer.ReceiptNotifications
import com.tubetoast.tether.transfer.ReceivedFiles
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

data class RootState(
    val dragActive: Boolean = false,
    val receipt: ReceiptDialogState? = null,
)

data class ReceiptDialogState(
    val id: String,
    val body: String,
    val files: List<PerFileStatus.Done>,
    val hint: String? = null,
    val actions: Map<PerFileStatus.Done, List<OpenAction>> = files.rowActions(),
)

class RootComponent(
    componentContext: ComponentContext,
    private val pendingFilesRepository: PendingFilesRepository,
    private val receiptNotifications: ReceiptNotifications,
    private val receivedFiles: ReceivedFiles,
    private val peerListFactory:
        (ComponentContext, onShowDetails: (PeerIdentity) -> Unit, onOpenSettings: () -> Unit) -> PeerListComponent,
    private val settingsFactory: (ComponentContext, onBack: () -> Unit) -> SettingsComponent,
) : ComponentContext by componentContext {
    private sealed interface Config {
        data object PeerList : Config

        data class TransferDetails(
            val peer: PeerIdentity,
        ) : Config

        data object Settings : Config
    }

    private val navigation = StackNavigation<Config>()

    private val mutableState = MutableValue(RootState())
    val state: Value<RootState> = mutableState

    val peerListComponent: PeerListComponent =
        peerListFactory(childContext("peer_list"), ::showTransferDetails, ::openSettings)

    val stack: Value<ChildStack<*, Child>> = childStack(
        source = navigation,
        serializer = null,
        initialConfiguration = Config.PeerList,
        handleBackButton = true,
        childFactory = ::createChild,
    )

    private fun createChild(config: Config, context: ComponentContext): Child =
        when (config) {
            Config.PeerList -> Child.PeerListChild(peerListComponent)
            is Config.TransferDetails -> {
                val peerComponent = peerListComponent.peerTransferComponent(config.peer)
                if (peerComponent == null) {
                    navigation.pop()
                    Child.PeerListChild(peerListComponent)
                } else {
                    Child.TransferDetailsChild(
                        TransferDetailsComponent(
                            componentContext = context,
                            peerComponent = peerComponent,
                            onBack = { navigation.pop() },
                        ),
                    )
                }
            }
            Config.Settings -> Child.SettingsChild(
                settingsFactory(context) { navigation.pop() },
            )
        }

    init {
        receiptNotifications.prompt
            .onEach { prompt ->
                val dialog = prompt?.let {
                    val receipt = it.notification
                    val files = if (receipt.target == OpenTarget.Details) receipt.files else emptyList()
                    ReceiptDialogState(
                        id = receipt.id,
                        body = receipt.body,
                        files = files,
                        hint = it.hint,
                        actions = files.rowActions(primaryTarget = receivedFiles::primaryTarget),
                    )
                }
                mutableState.update { it.copy(receipt = dialog) }
            }.launchIn(componentContext.coroutineScope())
    }

    fun dismissReceipt() = receiptNotifications.dismiss()

    fun openReceivedFile(id: String, action: OpenAction) {
        val notification = receiptNotifications.prompt.value?.notification ?: return
        if (notification.id == id) receiptNotifications.open(notification, action.target)
    }

    fun onDragEntered() {
        mutableState.update { it.copy(dragActive = true) }
    }

    fun onDragExited() {
        mutableState.update { it.copy(dragActive = false) }
    }

    fun onFilesDropped(sources: List<FileSource>) {
        mutableState.update { it.copy(dragActive = false) }
        if (sources.isEmpty()) return
        pendingFilesRepository.setPending(sources)
    }

    fun showTransferDetails(peer: PeerIdentity) {
        navigation.pushNew(Config.TransferDetails(peer))
    }

    fun openSettings() {
        navigation.pushNew(Config.Settings)
    }

    sealed interface Child {
        data class PeerListChild(
            val component: PeerListComponent,
        ) : Child

        data class TransferDetailsChild(
            val component: TransferDetailsComponent,
        ) : Child

        data class SettingsChild(
            val component: SettingsComponent,
        ) : Child
    }
}
