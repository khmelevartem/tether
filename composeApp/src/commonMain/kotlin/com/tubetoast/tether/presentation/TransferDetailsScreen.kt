package com.tubetoast.tether.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.tooling.preview.PreviewParameter
import com.arkivanov.decompose.extensions.compose.subscribeAsState
import com.tubetoast.tether.presentation.transfer.OpenAction
import com.tubetoast.tether.presentation.transfer.OpenFailure
import com.tubetoast.tether.presentation.transfer.PerFileRow
import com.tubetoast.tether.presentation.transfer.ReceiptActions
import com.tubetoast.tether.presentation.transfer.TransferDetailsComponent
import com.tubetoast.tether.presentation.transfer.aggregateStripCopy
import com.tubetoast.tether.presentation.transfer.detailsSubtitleCopy
import com.tubetoast.tether.presentation.transfer.isInbound
import com.tubetoast.tether.presentation.transfer.perFileList
import com.tubetoast.tether.transfer.PeerTransferState
import com.tubetoast.tether.transfer.PerFileStatus
import com.tubetoast.tether.ui.designsystem.BackChevronButton
import com.tubetoast.tether.ui.designsystem.BodyText
import com.tubetoast.tether.ui.designsystem.Button
import com.tubetoast.tether.ui.designsystem.ButtonVariant
import com.tubetoast.tether.ui.designsystem.LabelText
import com.tubetoast.tether.ui.designsystem.TitleText
import com.tubetoast.tether.ui.preview.PreviewSurface
import com.tubetoast.tether.ui.preview.Themes
import com.tubetoast.tether.ui.preview.TransferPreviewFixtures
import com.tubetoast.tether.ui.theme.TetherTheme

@Composable
fun TransferDetailsScreen(component: TransferDetailsComponent) {
    val cardState by component.state.subscribeAsState()
    TransferDetailsContent(
        state = cardState.transfer,
        isOnline = cardState.isOnline,
        actions = cardState.actions,
        openFailure = cardState.openFailure,
        onOpenFile = component::onOpenFile,
        peerName = component.peerName,
        onBack = component::onBack,
        onCancelTransfer = component::onCancelTransfer,
        onCancelFile = component::onCancelFile,
        onRetryFile = component::onRetryFile,
        onRetryAll = component::onRetryAll,
    )
}

@Composable
private fun TransferDetailsContent(
    state: PeerTransferState,
    peerName: String,
    onBack: () -> Unit,
    onCancelTransfer: () -> Unit,
    onCancelFile: (String) -> Unit,
    onRetryFile: (String) -> Unit,
    onRetryAll: () -> Unit,
    onOpenFile: (PerFileStatus.Done, OpenAction) -> Unit,
    modifier: Modifier = Modifier,
    isOnline: Boolean = true,
    actions: ReceiptActions = ReceiptActions(),
    openFailure: OpenFailure? = null,
) {
    val colors = TetherTheme.colors
    val spacing = TetherTheme.spacing

    val perFile = state.perFileList()
    val isSenderSide = !state.isInbound
    val isActive = state is PeerTransferState.ActiveOutbound || state is PeerTransferState.ActiveInbound
    val totalCount = when (state) {
        is PeerTransferState.ActiveInbound -> state.totalFiles
        is PeerTransferState.Received -> state.total
        else -> perFile.size
    }
    val failedCount = perFile.count { it is PerFileStatus.Failed }
    val sentCount = perFile.count { it is PerFileStatus.Done }

    val firstItemFocusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (perFile.isNotEmpty()) {
            runCatching { firstItemFocusRequester.requestFocus() }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.surface),
    ) {
        TopBar(
            peerName = peerName,
            subtitle = detailsSubtitleCopy(state, peerName),
            showCancel = isActive,
            isSenderSide = isSenderSide,
            onBack = onBack,
            onCancelTransfer = onCancelTransfer,
        )

        if (perFile.isNotEmpty()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = spacing.sm, vertical = spacing.sm),
            ) {
                AggregateStrip(
                    sentCount = sentCount,
                    totalCount = totalCount,
                    isSenderSide = isSenderSide,
                    failedCount = failedCount,
                    modifier = Modifier.weight(1f),
                )
                if (failedCount > 0 && isSenderSide) {
                    Button(
                        label = "Retry all",
                        enabled = isOnline,
                        onClick = onRetryAll,
                        contentDescription = "Retry all $failedCount failed files",
                    )
                }
            }
        }

        LazyColumn(
            state = rememberLazyListState(),
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(spacing.xs),
        ) {
            itemsIndexed(perFile, key = { index, _ -> index }) { index, fileStatus ->
                val isFirst = index == 0
                PerFileRow(
                    status = fileStatus,
                    peerName = peerName,
                    isOnline = isOnline,
                    isSenderSide = isSenderSide,
                    onCancelFile = onCancelFile,
                    onRetryFile = onRetryFile,
                    openActions = (fileStatus as? PerFileStatus.Done)?.let { actions.rows[it] }.orEmpty(),
                    onOpenFile = onOpenFile,
                    openHint = openFailure?.takeIf { it.file == fileStatus }?.hint,
                    identityColor = TetherTheme.colors.peerIdentity,
                    modifier = if (isFirst) Modifier.focusRequester(firstItemFocusRequester) else Modifier,
                )
            }
        }
    }
}

@Composable
private fun TopBar(
    peerName: String,
    subtitle: String,
    showCancel: Boolean,
    isSenderSide: Boolean,
    onBack: () -> Unit,
    onCancelTransfer: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val spacing = TetherTheme.spacing

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = spacing.sm, vertical = spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        BackChevronButton(
            onClick = onBack,
            contentDescription = "Back to device list",
        )
        Column(
            modifier = Modifier.weight(1f).padding(horizontal = spacing.sm),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            TitleText(text = peerName)
            LabelText(text = subtitle)
        }
        if (showCancel) {
            Button(
                label = "Cancel",
                onClick = onCancelTransfer,
                contentDescription = if (isSenderSide) {
                    "Cancel transfer to $peerName"
                } else {
                    "Cancel transfer from $peerName"
                },
                variant = ButtonVariant.Destructive,
            )
        }
    }
}

@Composable
private fun AggregateStrip(
    sentCount: Int,
    totalCount: Int,
    failedCount: Int,
    isSenderSide: Boolean,
    modifier: Modifier = Modifier,
) {
    BodyText(
        text = aggregateStripCopy(sentCount, totalCount, failedCount, isSenderSide),
        color = TetherTheme.colors.textMuted,
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Preview(name = "TransferDetailsScreen — in-progress")
@Composable
private fun PreviewInProgress(@PreviewParameter(Themes::class) dark: Boolean) =
    PreviewSurface(darkTheme = dark) {
        TransferDetailsContent(
            state = TransferPreviewFixtures.activeOutboundWithPerFile,
            peerName = TransferPreviewFixtures.device.name,
            onBack = {},
            onCancelTransfer = {},
            onCancelFile = {},
            onRetryFile = {},
            onRetryAll = {},
            onOpenFile = { _, _ -> },
        )
    }

@Preview(name = "TransferDetailsScreen — all success terminal")
@Composable
private fun PreviewAllSuccess(@PreviewParameter(Themes::class) dark: Boolean) =
    PreviewSurface(darkTheme = dark) {
        TransferDetailsContent(
            state = TransferPreviewFixtures.sentPartialWithPerFile.copy(
                sent = 4,
                total = 4,
                perFile = TransferPreviewFixtures.perFileListInProgress.map {
                    if (it is PerFileStatus.InProgress || it is PerFileStatus.Queued) {
                        PerFileStatus.Done(it.name, it.size)
                    } else {
                        it
                    }
                },
                partialReason = null,
            ),
            peerName = TransferPreviewFixtures.device.name,
            onBack = {},
            onCancelTransfer = {},
            onCancelFile = {},
            onRetryFile = {},
            onRetryAll = {},
            onOpenFile = { _, _ -> },
        )
    }

@Preview(name = "TransferDetailsScreen — partial with failures")
@Composable
private fun PreviewPartial(@PreviewParameter(Themes::class) dark: Boolean) =
    PreviewSurface(darkTheme = dark) {
        TransferDetailsContent(
            state = TransferPreviewFixtures.sentPartialWithPerFile,
            peerName = TransferPreviewFixtures.device.name,
            onBack = {},
            onCancelTransfer = {},
            onCancelFile = {},
            onRetryFile = {},
            onRetryAll = {},
            onOpenFile = { _, _ -> },
        )
    }

@Preview(name = "TransferDetailsScreen — offline with failures")
@Composable
private fun PreviewOffline(@PreviewParameter(Themes::class) dark: Boolean) =
    PreviewSurface(darkTheme = dark) {
        TransferDetailsContent(
            state = TransferPreviewFixtures.sentPartialWithPerFile,
            peerName = TransferPreviewFixtures.device.name,
            isOnline = false,
            onBack = {},
            onCancelTransfer = {},
            onCancelFile = {},
            onRetryFile = {},
            onRetryAll = {},
            onOpenFile = { _, _ -> },
        )
    }

@Preview(name = "TransferDetailsScreen — all failed with retry")
@Composable
private fun PreviewAllFailed(@PreviewParameter(Themes::class) dark: Boolean) =
    PreviewSurface(darkTheme = dark) {
        TransferDetailsContent(
            state = TransferPreviewFixtures.errorWithPerFile,
            peerName = TransferPreviewFixtures.device.name,
            onBack = {},
            onCancelTransfer = {},
            onCancelFile = {},
            onRetryFile = {},
            onRetryAll = {},
            onOpenFile = { _, _ -> },
        )
    }

@Preview(name = "TransferDetailsScreen — received in Photos and Files")
@Composable
private fun PreviewReceived(@PreviewParameter(Themes::class) dark: Boolean) =
    PreviewSurface(darkTheme = dark) {
        TransferDetailsContent(
            state = TransferPreviewFixtures.receivedMixed,
            actions = TransferPreviewFixtures.mixedActions,
            peerName = TransferPreviewFixtures.device.name,
            openFailure = OpenFailure(
                "Couldn't open the file.\nFiles → On My iPhone → Tether",
                TransferPreviewFixtures.receivedMixed.perFile.last() as PerFileStatus.Done,
            ),
            onBack = {},
            onCancelTransfer = {},
            onCancelFile = {},
            onRetryFile = {},
            onRetryAll = {},
            onOpenFile = { _, _ -> },
        )
    }
