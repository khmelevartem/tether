package com.tubetoast.tether.presentation.dialogs

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.tooling.preview.PreviewParameter
import com.tubetoast.tether.presentation.ReceiptDialogState
import com.tubetoast.tether.presentation.transfer.OpenAction
import com.tubetoast.tether.presentation.transfer.OpenHint
import com.tubetoast.tether.presentation.transfer.PerFileRow
import com.tubetoast.tether.ui.designsystem.DismissCloseButton
import com.tubetoast.tether.ui.designsystem.TitleText
import com.tubetoast.tether.ui.preview.PreviewSurface
import com.tubetoast.tether.ui.preview.Themes
import com.tubetoast.tether.ui.preview.TransferPreviewFixtures
import com.tubetoast.tether.ui.theme.TetherTheme

@Composable
internal fun ReceiptDialogContent(
    prompt: ReceiptDialogState,
    onDismiss: () -> Unit,
    onOpen: (String, OpenAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TetherTheme.colors
    val spacing = TetherTheme.spacing
    val shape = TetherTheme.shapes.lg
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surfaceRaised)
            .border(spacing.borderWidth, colors.border, shape)
            .padding(spacing.md),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TitleText(prompt.body, modifier = Modifier.weight(1f))
            DismissCloseButton(onClick = onDismiss, contentDescription = "Dismiss receipt")
        }
        LazyColumn {
            prompt.hint?.let { hint -> item { OpenHint(hint) } }
            items(prompt.files) { file ->
                PerFileRow(
                    status = file,
                    isSenderSide = false,
                    onCancelFile = {},
                    onRetryFile = {},
                    openActions = prompt.actions[file].orEmpty(),
                    onOpenFile = { _, action -> onOpen(prompt.id, action) },
                )
            }
        }
    }
}

@Preview(name = "Receipt — Files and Photos")
@Composable
private fun PreviewMixedReceipt(@PreviewParameter(Themes::class) dark: Boolean) =
    PreviewSurface(darkTheme = dark) {
        ReceiptDialogContent(TransferPreviewFixtures.mixedReceipt, {}, { _, _ -> })
    }

@Preview(name = "Receipt — failed to open")
@Composable
private fun PreviewFailedReceipt(@PreviewParameter(Themes::class) dark: Boolean) =
    PreviewSurface(darkTheme = dark) {
        ReceiptDialogContent(TransferPreviewFixtures.failedReceipt, {}, { _, _ -> })
    }
