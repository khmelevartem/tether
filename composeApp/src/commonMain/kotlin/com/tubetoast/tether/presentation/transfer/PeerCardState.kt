package com.tubetoast.tether.presentation.transfer

import com.tubetoast.tether.protocol.Device
import com.tubetoast.tether.transfer.Direction
import com.tubetoast.tether.transfer.OpenTarget
import com.tubetoast.tether.transfer.PeerTransferState
import com.tubetoast.tether.transfer.PerFileStatus

data class OpenFailure(
    val hint: String,
    val file: PerFileStatus.Done?,
)

data class PeerCardState(
    val transfer: PeerTransferState,
    /** Has no effect when the card is not idle. */
    val expanded: Boolean,
    val largeConfirm: PendingLargeConfirm? = null,
    val isOnline: Boolean,
    val device: Device,
    val openFailure: OpenFailure? = null,
    val actions: ReceiptActions = transfer.receiptActions(device.name),
)

data class OpenAction(
    val label: String,
    val description: String,
    internal val target: OpenTarget,
)

data class ReceiptActions(
    val card: OpenAction? = null,
    val rows: Map<PerFileStatus.Done, List<OpenAction>> = emptyMap(),
)

private fun OpenTarget?.action(
    filename: String,
    folderDescription: String = "Open folder containing $filename",
): OpenAction? = when (this) {
    is OpenTarget.File -> OpenAction("Open file", "Open $filename", this)
    is OpenTarget.Folder -> OpenAction("Open folder", folderDescription, this)
    OpenTarget.Photos -> OpenAction("Open Photos", "Open Photos", OpenTarget.Photos)
    OpenTarget.Details, null -> null
}

internal fun List<PerFileStatus.Done>.rowActions(
    previous: Map<PerFileStatus.Done, List<OpenAction>> = emptyMap(),
    primaryTarget: (OpenTarget) -> OpenTarget = { it },
) = associateWith { file ->
    previous[file] ?: run {
        val primary = OpenTarget.forFiles(listOf(file))?.let(primaryTarget)
        val folder = if (primary is OpenTarget.Folder) null else OpenTarget.folderFor(file)
        listOfNotNull(primary.action(file.name), folder.action(file.name))
    }
}

private val noActions = ReceiptActions()

internal fun PeerTransferState.receiptActions(
    peerName: String,
    previous: ReceiptActions = noActions,
    primaryTarget: (OpenTarget) -> OpenTarget = { it },
): ReceiptActions {
    if (!isInbound) return noActions
    val files = perFileList().filterIsInstance<PerFileStatus.Done>()
    val card = if (this is PeerTransferState.Received) {
        OpenTarget
            .forFiles(files)
            ?.let(primaryTarget)
            .action(files.singleOrNull()?.name.orEmpty(), "Open folder for files from $peerName")
    } else {
        null
    }
    if (card == previous.card && files.size == previous.rows.size && files.all { it in previous.rows }) return previous
    return ReceiptActions(card, files.rowActions(previous.rows, primaryTarget))
}

internal val PeerTransferState.Error.canRetry: Boolean
    get() = direction == Direction.Outbound && perFile.any { it is PerFileStatus.Failed }

internal val PeerTransferState.isInbound: Boolean
    get() = when (this) {
        is PeerTransferState.Received, is PeerTransferState.ActiveInbound -> true
        is PeerTransferState.Reconnecting -> direction == Direction.Inbound
        is PeerTransferState.Error -> direction == Direction.Inbound
        else -> false
    }

internal fun PeerTransferState.perFileList(): List<PerFileStatus> = when (this) {
    is PeerTransferState.ActiveOutbound -> perFile
    is PeerTransferState.ActiveInbound -> perFile
    is PeerTransferState.Sent -> perFile
    is PeerTransferState.Received -> perFile
    is PeerTransferState.Cancelled -> perFile
    is PeerTransferState.Error -> perFile
    is PeerTransferState.Reconnecting -> snapshotBeforeDrop.perFileList()
    is PeerTransferState.Idle -> emptyList()
}
