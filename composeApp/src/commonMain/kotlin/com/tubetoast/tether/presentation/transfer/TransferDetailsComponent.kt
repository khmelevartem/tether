package com.tubetoast.tether.presentation.transfer

import com.arkivanov.decompose.ComponentContext
import com.arkivanov.decompose.value.Value
import com.tubetoast.tether.transfer.OpenTarget
import com.tubetoast.tether.transfer.PerFileStatus

class TransferDetailsComponent(
    componentContext: ComponentContext,
    private val peerComponent: PeerTransferComponent,
    private val onBack: () -> Unit,
) : ComponentContext by componentContext {
    val state: Value<PeerCardState> get() = peerComponent.state
    val peerName: String get() = peerComponent.state.value.device.name

    fun onRetryFile(name: String) = peerComponent.onRetryFile(name)

    fun onCancelFile(name: String) = peerComponent.onCancelFile(name)

    fun onCancelTransfer() = peerComponent.onCancel()

    fun onOpenFile(file: PerFileStatus.Done, target: OpenTarget) = peerComponent.onOpenFiles(target, file)

    fun onRetryAll() = peerComponent.onRetryOutbound()

    fun onBack() = onBack.invoke()
}
