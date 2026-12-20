package com.tubetoast.tether.presentation.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.tooling.preview.PreviewParameter
import com.arkivanov.decompose.extensions.compose.subscribeAsState
import com.tubetoast.tether.ui.designsystem.BodyText
import com.tubetoast.tether.ui.designsystem.CaptionText
import com.tubetoast.tether.ui.designsystem.TitleText
import com.tubetoast.tether.ui.designsystem.Toggle
import com.tubetoast.tether.ui.preview.PreviewFixtures
import com.tubetoast.tether.ui.preview.PreviewSurface
import com.tubetoast.tether.ui.preview.Themes
import com.tubetoast.tether.ui.theme.TetherTheme

@Composable
fun FileTransferSettingsSection(component: FileTransferSettingsComponent, modifier: Modifier = Modifier) {
    val state by component.state.subscribeAsState()
    FileTransferSettingsSectionContent(
        state = state,
        onChangeSaveLocation = component::onChangeSaveLocation,
        onSetLargeSelectionWarning = component::onSetLargeSelectionWarning,
        onSetSaveToGallery = component::onSetSaveToGallery,
        modifier = modifier,
    )
}

@Composable
internal fun FileTransferSettingsSectionContent(
    state: FileTransferSettingsState,
    onChangeSaveLocation: () -> Unit,
    onSetLargeSelectionWarning: (Boolean) -> Unit,
    onSetSaveToGallery: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val spacing = TetherTheme.spacing

    Column(modifier = modifier) {
        TitleText(
            text = "File Transfer",
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = spacing.lg, vertical = spacing.md),
        )

        SaveLocationRow(
            saveLocation = state.saveLocation,
            onChange = if (state.canChangeSaveLocation) onChangeSaveLocation else null,
            modifier = Modifier.fillMaxWidth(),
        )

        if (state.saveLocationChangeFailed) {
            CaptionText(
                text = "Couldn't change the save location. Choose another folder.",
                color = TetherTheme.colors.error,
                modifier = Modifier
                    .padding(horizontal = spacing.lg)
                    .semantics { liveRegion = LiveRegionMode.Assertive },
            )
        }

        if (state.showGalleryToggle) {
            SaveToPhotosRow(
                enabled = state.saveToGallery,
                onToggle = onSetSaveToGallery,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        LargeSelectionWarningRow(
            enabled = state.largeSelectionWarning,
            onToggle = onSetLargeSelectionWarning,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun SaveLocationRow(
    saveLocation: String,
    onChange: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val spacing = TetherTheme.spacing
    val colors = TetherTheme.colors
    val row = if (onChange != null) {
        modifier.clickable(role = Role.Button, onClick = onChange).clearAndSetSemantics {
            contentDescription = "Change save location, currently $saveLocation"
        }
    } else {
        modifier.clearAndSetSemantics {
            contentDescription = "Save location: $saveLocation. This location cannot be changed on iOS."
        }
    }

    Row(
        modifier = row.padding(horizontal = spacing.lg, vertical = spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            BodyText(text = "Save location")
            BodyText(
                text = saveLocation,
                color = colors.textMuted,
                modifier = Modifier.padding(top = spacing.xs),
            )
            if (onChange == null) {
                CaptionText(
                    text = "iOS does not allow changing this location.",
                    modifier = Modifier.padding(top = spacing.xs),
                )
            }
        }
        if (onChange != null) {
            BodyText(text = "Change", color = colors.accent, modifier = Modifier.padding(start = spacing.md))
        }
    }
}

@Composable
private fun SaveToPhotosRow(
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val spacing = TetherTheme.spacing
    val stateLabel = if (enabled) "On" else "Off"

    Column(modifier = modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = spacing.lg)
                .padding(top = spacing.md),
        ) {
            BodyText(
                text = "Save photos & videos to Photos",
                modifier = Modifier.weight(1f),
            )
            Toggle(
                checked = enabled,
                onCheckedChange = onToggle,
                contentDescription = "Save received photos and videos to Photos, currently $stateLabel",
            )
        }
        CaptionText(
            text = "Received photos and videos go to your Photos library instead of Files.",
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = spacing.lg)
                .padding(top = spacing.xs, bottom = spacing.md),
        )
    }
}

@Composable
private fun LargeSelectionWarningRow(
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val spacing = TetherTheme.spacing

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .padding(horizontal = spacing.lg)
            .padding(vertical = spacing.md),
    ) {
        BodyText(
            text = "Show large-selection warnings",
            modifier = Modifier.weight(1f),
        )
        Toggle(
            checked = enabled,
            onCheckedChange = onToggle,
            contentDescription = "Show large-selection warnings, currently ${if (enabled) "On" else "Off"}",
        )
    }
}

@Preview(name = "FileTransferSettings — iOS read-only save location")
@Composable
private fun PreviewIosDefault(@PreviewParameter(Themes::class) dark: Boolean) =
    PreviewSurface(darkTheme = dark) {
        FileTransferSettingsSectionContent(
            state = PreviewFixtures.FileTransferSettings.iosDefault,
            onChangeSaveLocation = {},
            onSetLargeSelectionWarning = {},
            onSetSaveToGallery = {},
            modifier = Modifier.fillMaxWidth(),
        )
    }

@Preview(name = "FileTransferSettings — iOS gallery off")
@Composable
private fun PreviewIosGalleryOff(@PreviewParameter(Themes::class) dark: Boolean) =
    PreviewSurface(darkTheme = dark) {
        FileTransferSettingsSectionContent(
            state = PreviewFixtures.FileTransferSettings.iosGalleryOff,
            onChangeSaveLocation = {},
            onSetLargeSelectionWarning = {},
            onSetSaveToGallery = {},
            modifier = Modifier.fillMaxWidth(),
        )
    }

@Preview(name = "FileTransferSettings — iOS large-selection warning off")
@Composable
private fun PreviewIosWarningOff(@PreviewParameter(Themes::class) dark: Boolean) =
    PreviewSurface(darkTheme = dark) {
        FileTransferSettingsSectionContent(
            state = PreviewFixtures.FileTransferSettings.iosWarningOff,
            onChangeSaveLocation = {},
            onSetLargeSelectionWarning = {},
            onSetSaveToGallery = {},
            modifier = Modifier.fillMaxWidth(),
        )
    }

@Preview(name = "FileTransferSettings — editable save location")
@Composable
private fun PreviewNonIosDefault(@PreviewParameter(Themes::class) dark: Boolean) =
    PreviewSurface(darkTheme = dark) {
        FileTransferSettingsSectionContent(
            state = PreviewFixtures.FileTransferSettings.nonIosDefault,
            onChangeSaveLocation = {},
            onSetLargeSelectionWarning = {},
            onSetSaveToGallery = {},
            modifier = Modifier.fillMaxWidth(),
        )
    }

@Preview(name = "FileTransferSettings — folder change failed")
@Composable
private fun PreviewSaveError(@PreviewParameter(Themes::class) dark: Boolean) =
    PreviewSurface(darkTheme = dark) {
        FileTransferSettingsSectionContent(
            state = PreviewFixtures.FileTransferSettings.locationError,
            onChangeSaveLocation = {},
            onSetLargeSelectionWarning = {},
            onSetSaveToGallery = {},
            modifier = Modifier.fillMaxWidth(),
        )
    }
