package com.tubetoast.tether.presentation.settings

import com.arkivanov.decompose.ComponentContext
import com.arkivanov.decompose.value.MutableValue
import com.arkivanov.decompose.value.Value
import com.arkivanov.decompose.value.update
import com.arkivanov.essenty.lifecycle.coroutines.coroutineScope
import com.tubetoast.tether.foundation.IsGalleryToggleShown
import com.tubetoast.tether.preferences.FileTransferPreferences
import com.tubetoast.tether.transfer.SaveLocationPicker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

class FileTransferSettingsComponent(
    componentContext: ComponentContext,
    private val preferences: FileTransferPreferences,
    private val saveLocationPicker: SaveLocationPicker?,
    showGalleryToggle: Boolean = IsGalleryToggleShown,
    private val scope: CoroutineScope = componentContext.coroutineScope(),
) : ComponentContext by componentContext {
    private var picking = false
    private val _state = MutableValue(FileTransferSettingsState.initial(saveLocationPicker != null, showGalleryToggle))
    val state: Value<FileTransferSettingsState> = _state

    init {
        preferences
            .observeSaveLocation()
            .distinctUntilChanged()
            .onEach(::showLocation)
            .launchIn(scope)
        combine(
            preferences.observeLargeSelectionWarning(),
            preferences.observeSaveToGallery(),
        ) { warning, gallery ->
            _state.update {
                it.copy(
                    largeSelectionWarning = warning,
                    saveToGallery = gallery,
                )
            }
        }.launchIn(scope)
    }

    private suspend fun showLocation(path: String) {
        val name = try {
            saveLocationPicker?.displayName(path) ?: path
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            "Folder unavailable"
        }
        _state.update { it.copy(saveLocation = name) }
    }

    fun onChangeSaveLocation() {
        val picker = saveLocationPicker ?: return
        if (picking) return
        picking = true
        scope.launch {
            try {
                _state.update { it.copy(saveLocationChangeFailed = false) }
                val path = picker.pick() ?: return@launch
                val restoringAccess = path == preferences.observeSaveLocation().first()
                preferences.setSaveLocation(path)
                if (restoringAccess) showLocation(path)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(saveLocationChangeFailed = true) }
            } finally {
                picking = false
            }
        }
    }

    fun onSetLargeSelectionWarning(enabled: Boolean) {
        scope.launch { preferences.setLargeSelectionWarning(enabled) }
    }

    fun onSetSaveToGallery(enabled: Boolean) {
        scope.launch { preferences.setSaveToGallery(enabled) }
    }
}
