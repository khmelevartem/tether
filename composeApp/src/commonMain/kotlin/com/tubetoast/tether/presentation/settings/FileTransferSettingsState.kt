package com.tubetoast.tether.presentation.settings

data class FileTransferSettingsState(
    val saveLocation: String,
    val canChangeSaveLocation: Boolean,
    val saveLocationChangeFailed: Boolean = false,
    val largeSelectionWarning: Boolean,
    val saveToGallery: Boolean,
    val showGalleryToggle: Boolean,
) {
    companion object {
        fun initial(
            canChangeSaveLocation: Boolean,
            showGalleryToggle: Boolean = false,
        ) = FileTransferSettingsState(
            saveLocation = "",
            canChangeSaveLocation = canChangeSaveLocation,
            largeSelectionWarning = true,
            saveToGallery = true,
            showGalleryToggle = showGalleryToggle,
        )
    }
}
