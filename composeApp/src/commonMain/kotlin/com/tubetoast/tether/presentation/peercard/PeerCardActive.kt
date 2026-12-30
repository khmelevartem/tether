package com.tubetoast.tether.presentation.peercard

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.tooling.preview.PreviewParameter
import com.tubetoast.tether.presentation.transfer.WAITING_FOR_RECEIVER
import com.tubetoast.tether.presentation.transfer.waitingForReceiver
import com.tubetoast.tether.protocol.Device
import com.tubetoast.tether.transfer.ByteFormatting
import com.tubetoast.tether.transfer.PeerTransferState
import com.tubetoast.tether.ui.designsystem.Button
import com.tubetoast.tether.ui.designsystem.LabelText
import com.tubetoast.tether.ui.designsystem.NumericText
import com.tubetoast.tether.ui.designsystem.ProgressBar
import com.tubetoast.tether.ui.designsystem.TitleText
import com.tubetoast.tether.ui.feature.CurrentFileLabel
import com.tubetoast.tether.ui.feature.SkipCountBadge
import com.tubetoast.tether.ui.preview.PreviewSurface
import com.tubetoast.tether.ui.preview.Themes
import com.tubetoast.tether.ui.preview.TransferPreviewFixtures
import com.tubetoast.tether.ui.theme.TetherTheme

@Composable
internal fun PeerCardActiveOutbound(
    state: PeerTransferState.ActiveOutbound,
    device: Device,
    callbacks: PeerCardCallbacks,
    modifier: Modifier = Modifier,
    isPaired: Boolean = false,
) {
    val peerName = device.name
    val cardProgress = outboundCardProgress(state)
    val currentFile: String
    val sentBytes: Long
    val bytesPerSec: Long?
    val skippedCount: Int
    when (state) {
        is PeerTransferState.ActiveOutbound.Preparing -> {
            currentFile = state.currentFile
            sentBytes = state.sentBytes
            bytesPerSec = null
            skippedCount = state.skippedCount
        }
        is PeerTransferState.ActiveOutbound.Sending -> {
            currentFile = state.currentFile
            sentBytes = state.sentBytes
            bytesPerSec = state.bytesPerSec
            skippedCount = state.skippedCount
        }
        is PeerTransferState.ActiveOutbound.Claimed -> {
            currentFile = ""
            sentBytes = 0L
            bytesPerSec = null
            skippedCount = 0
        }
    }

    ActiveCardShell(
        peerName = peerName,
        titlePrefix = null,
        progress = cardProgress.progress,
        preparing = state is PeerTransferState.ActiveOutbound.Preparing,
        waitingForReceiver = state is PeerTransferState.ActiveOutbound.Sending &&
            state.perFile.getOrNull(state.currentIndex)?.waitingForReceiver == true,
        indeterminate = cardProgress.indeterminate,
        currentFile = currentFile,
        sentBytes = sentBytes,
        totalBytes = state.totalBytes,
        bytesPerSec = bytesPerSec,
        isInbound = false,
        isPaired = isPaired,
        trailingContent = {
            if (skippedCount > 0) {
                SkipCountBadge(count = skippedCount)
            }
        },
        cancelDescription = "Cancel transfer to $peerName",
        onCancel = callbacks.onCancel,
        onShowDetails = callbacks.onShowDetails,
        showDetailsDescription = "Show transfer details for $peerName",
        modifier = modifier,
    )
}

@Composable
internal fun PeerCardActiveInbound(
    state: PeerTransferState.ActiveInbound,
    device: Device,
    callbacks: PeerCardCallbacks,
    modifier: Modifier = Modifier,
    isPaired: Boolean = false,
) {
    val peerName = device.name
    val cardProgress = inboundCardProgress(state)

    ActiveCardShell(
        peerName = "From $peerName",
        titlePrefix = null,
        progress = cardProgress.progress,
        indeterminate = cardProgress.indeterminate,
        currentFile = state.currentFile,
        sentBytes = state.receivedBytes,
        totalBytes = state.totalBytes,
        bytesPerSec = state.bytesPerSec,
        isInbound = true,
        isPaired = isPaired,
        trailingContent = {},
        cancelDescription = "Cancel incoming transfer from $peerName",
        onCancel = callbacks.onCancel,
        onShowDetails = callbacks.onShowDetails,
        showDetailsDescription = "Show transfer details for $peerName",
        modifier = modifier,
    )
}

@Composable
private fun ActiveCardShell(
    peerName: String,
    titlePrefix: String?,
    progress: Float,
    currentFile: String,
    sentBytes: Long,
    totalBytes: Long?,
    bytesPerSec: Long?,
    isInbound: Boolean,
    isPaired: Boolean,
    trailingContent: @Composable () -> Unit,
    cancelDescription: String,
    onCancel: () -> Unit,
    onShowDetails: () -> Unit,
    showDetailsDescription: String,
    modifier: Modifier = Modifier,
    preparing: Boolean = false,
    waitingForReceiver: Boolean = false,
    indeterminate: Boolean = false,
) {
    val spacing = TetherTheme.spacing
    val colors = TetherTheme.colors

    val animatedProgress by animateFloatAsState(
        targetValue = progress,
        animationSpec = spring(stiffness = Spring.StiffnessLow),
        label = "transferProgress",
    )

    PeerCardShell(
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
        isPaired = isPaired,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            val displayName = if (titlePrefix != null) "$titlePrefix$peerName" else peerName
            TitleText(
                text = displayName,
                modifier = Modifier.weight(1f),
            )
            Button(
                label = "Cancel",
                onClick = onCancel,
                contentDescription = cancelDescription,
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = spacing.xxl),
        ) {
            CurrentFileLabel(
                fileName = currentFile,
                contentDescription = if (isInbound) {
                    "Currently receiving: $currentFile"
                } else {
                    "Currently sending: $currentFile"
                },
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(spacing.xs))

            TransferProgressBar(
                progress = animatedProgress,
                indeterminate = indeterminate,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        contentDescription = if (preparing) "Preparing files" else "Transfer in progress"
                    },
            )

            Spacer(Modifier.height(spacing.xs))

            val sentFormatted = ByteFormatting.formatSize(sentBytes)
            val totalFormatted = totalBytes?.let { ByteFormatting.formatSize(it) }
            val byteCountText = if (totalFormatted != null) "$sentFormatted of $totalFormatted" else sentFormatted
            if (waitingForReceiver) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(spacing.xs),
                ) {
                    NumericText(text = byteCountText, color = colors.textMuted)
                    LabelText(text = WAITING_FOR_RECEIVER, modifier = Modifier.align(Alignment.CenterVertically))
                }
            } else {
                Row(modifier = Modifier.fillMaxWidth()) {
                    NumericText(text = byteCountText, color = colors.textMuted, modifier = Modifier.weight(1f))
                    val statusText = when {
                        bytesPerSec != null -> "${ByteFormatting.formatSize(bytesPerSec)}/s"
                        preparing -> "Preparing…"
                        else -> "Calculating…"
                    }
                    NumericText(text = statusText, color = colors.textMuted)
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            trailingContent()
            Button(
                label = "Show details →",
                onClick = onShowDetails,
                contentDescription = showDetailsDescription,
            )
        }
    }
}

@Composable
private fun TransferProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
    indeterminate: Boolean = false,
) {
    ProgressBar(progress = progress, indeterminate = indeterminate, modifier = modifier)
}

@Preview(name = "PeerCardActiveOutbound — claimed")
@Composable
private fun PreviewActiveOutboundClaimed(@PreviewParameter(Themes::class) dark: Boolean) =
    PreviewSurface(darkTheme = dark) {
        PeerCardActiveOutbound(
            state = TransferPreviewFixtures.activeOutboundClaimed,
            device = TransferPreviewFixtures.device,
            callbacks = previewCardCallbacks(),
        )
    }

@Preview(name = "PeerCardActiveOutbound — normal")
@Composable
private fun PreviewActiveOutbound(@PreviewParameter(Themes::class) dark: Boolean) =
    PreviewSurface(darkTheme = dark) {
        PeerCardActiveOutbound(
            state = TransferPreviewFixtures.activeOutbound,
            device = TransferPreviewFixtures.device,
            callbacks = previewCardCallbacks(),
        )
    }

@Preview(name = "PeerCardActiveOutbound — waiting for receiver")
@Composable
private fun PreviewActiveOutboundWaitingForReceiver(@PreviewParameter(Themes::class) dark: Boolean) =
    PreviewSurface(darkTheme = dark) {
        PeerCardActiveOutbound(
            state = TransferPreviewFixtures.activeOutboundWaitingForReceiver,
            device = TransferPreviewFixtures.device,
            callbacks = previewCardCallbacks(),
        )
    }

@Preview(name = "PeerCardActiveOutbound — with skips")
@Composable
private fun PreviewActiveOutboundWithSkips(@PreviewParameter(Themes::class) dark: Boolean) =
    PreviewSurface(darkTheme = dark) {
        PeerCardActiveOutbound(
            state = TransferPreviewFixtures.activeOutboundWithSkips,
            device = TransferPreviewFixtures.device,
            callbacks = previewCardCallbacks(),
        )
    }

@Preview(name = "PeerCardActiveOutbound — calculating")
@Composable
private fun PreviewActiveOutboundCalculating(@PreviewParameter(Themes::class) dark: Boolean) =
    PreviewSurface(darkTheme = dark) {
        PeerCardActiveOutbound(
            state = TransferPreviewFixtures.activeOutboundCalculating,
            device = TransferPreviewFixtures.device,
            callbacks = previewCardCallbacks(),
        )
    }

@Preview(name = "PeerCardActiveOutbound — preparing")
@Composable
private fun PreviewActiveOutboundPreparing(@PreviewParameter(Themes::class) dark: Boolean) =
    PreviewSurface(darkTheme = dark) {
        PeerCardActiveOutbound(
            state = TransferPreviewFixtures.activeOutboundPreparing,
            device = TransferPreviewFixtures.device,
            callbacks = previewCardCallbacks(),
        )
    }

@Preview(name = "PeerCardActiveOutbound — unknown total (indeterminate)")
@Composable
private fun PreviewActiveOutboundUnknownTotal(@PreviewParameter(Themes::class) dark: Boolean) =
    PreviewSurface(darkTheme = dark) {
        PeerCardActiveOutbound(
            state = TransferPreviewFixtures.activeOutboundUnknownTotal,
            device = TransferPreviewFixtures.device,
            callbacks = previewCardCallbacks(),
        )
    }

@Preview(name = "PeerCardActiveInbound")
@Composable
private fun PreviewActiveInbound(@PreviewParameter(Themes::class) dark: Boolean) =
    PreviewSurface(darkTheme = dark) {
        PeerCardActiveInbound(
            state = TransferPreviewFixtures.activeInbound,
            device = TransferPreviewFixtures.device,
            callbacks = previewCardCallbacks(),
        )
    }

private fun previewCardCallbacks() = PeerCardCallbacks(
    onToggleExpand = {},
    onToggleAutoSend = {},
    onCancel = {},
    onDismiss = {},
    onRetryOutbound = {},
    onShowDetails = {},
    onOpenFiles = {},
)
