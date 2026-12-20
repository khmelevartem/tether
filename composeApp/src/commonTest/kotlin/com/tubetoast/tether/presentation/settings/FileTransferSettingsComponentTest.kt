package com.tubetoast.tether.presentation.settings

import com.arkivanov.decompose.DefaultComponentContext
import com.arkivanov.essenty.lifecycle.LifecycleRegistry
import com.arkivanov.essenty.lifecycle.resume
import com.tubetoast.tether.preferences.FakeFileTransferPreferences
import com.tubetoast.tether.transfer.FakeSaveLocationPicker
import com.tubetoast.tether.transfer.SaveLocationPicker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class FileTransferSettingsComponentTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun buildComponent(
        preferences: FakeFileTransferPreferences = FakeFileTransferPreferences(),
        picker: SaveLocationPicker? = FakeSaveLocationPicker(),
        showGalleryToggle: Boolean = false,
    ): FileTransferSettingsComponent {
        val lifecycle = LifecycleRegistry().also { it.resume() }
        return FileTransferSettingsComponent(
            componentContext = DefaultComponentContext(lifecycle),
            preferences = preferences,
            saveLocationPicker = picker,
            showGalleryToggle = showGalleryToggle,
        )
    }

    @Test
    fun `observeSaveLocation from preferences is reflected in state`() = runTest {
        val preferences = FakeFileTransferPreferences()
        val component = buildComponent(preferences = preferences)
        advanceUntilIdle()

        preferences.setSaveLocation("/documents")
        advanceUntilIdle()

        assertEquals("/documents", component.state.value.saveLocation)
    }

    @Test
    fun `folder selection persists the handle and shows its name after recreation`() = runTest {
        val preferences = FakeFileTransferPreferences()
        val handle = "content://provider/tree/example%3APictures"
        val picker = FakeSaveLocationPicker(
            choose = { handle },
            label = { if (it == handle) "Pictures" else "Downloads" },
        )
        val component = buildComponent(preferences, picker)
        assertTrue(component.state.value.canChangeSaveLocation)
        component.onChangeSaveLocation()
        advanceUntilIdle()
        assertEquals(handle, preferences.observeSaveLocation().first())
        assertEquals("Pictures", component.state.value.saveLocation)
        assertEquals("Pictures", buildComponent(preferences, picker).state.value.saveLocation)
    }

    @Test
    fun `picker failure and cancellation keep the current folder and cannot open two pickers`() = runTest {
        val preferences = FakeFileTransferPreferences()
        preferences.setSaveLocation("/downloads")
        val picker = FakeSaveLocationPicker(choose = { error("permission denied") })
        val component = buildComponent(preferences, picker)
        component.onChangeSaveLocation()
        advanceUntilIdle()
        assertTrue(component.state.value.saveLocationChangeFailed)
        val result = CompletableDeferred<String?>()
        picker.choose = { result.await() }
        component.onChangeSaveLocation()
        component.onChangeSaveLocation()
        result.complete(null)
        advanceUntilIdle()
        assertEquals(2, picker.calls)
        assertFalse(component.state.value.saveLocationChangeFailed)
        assertEquals("/downloads", component.state.value.saveLocation)
        assertEquals("/downloads", preferences.observeSaveLocation().first())
    }

    @Test
    fun `inaccessible saved folder can be replaced without exposing the handle`() = runTest {
        val preferences = FakeFileTransferPreferences()
        preferences.setSaveLocation("content://revoked")
        val picker = FakeSaveLocationPicker(
            choose = { "/new" },
            label = { if (it == "/new") it else error("revoked") },
        )
        val component = buildComponent(preferences, picker)
        assertEquals("Folder unavailable", component.state.value.saveLocation)
        component.onChangeSaveLocation()
        advanceUntilIdle()
        assertEquals("/new", component.state.value.saveLocation)
    }

    @Test
    fun `selecting the same folder after permissions change refreshes its name`() = runTest {
        val preferences = FakeFileTransferPreferences()
        val handle = "content://provider/tree/example"
        preferences.setSaveLocation(handle)
        var granted = false
        val picker = FakeSaveLocationPicker(
            choose = {
                granted = true
                handle
            },
            label = { if (granted) "Pictures" else error("revoked") },
        )
        val component = buildComponent(preferences, picker)
        assertEquals("Folder unavailable", component.state.value.saveLocation)
        component.onChangeSaveLocation()
        advanceUntilIdle()
        assertEquals("Pictures", component.state.value.saveLocation)
    }

    @Test
    fun `iOS shows the Files location and ignores changes`() = runTest {
        val preferences = FakeFileTransferPreferences()
        preferences.setSaveLocation("On My iPhone → Tether/")
        val component = buildComponent(preferences, picker = null, showGalleryToggle = true)
        component.onChangeSaveLocation()
        advanceUntilIdle()
        assertFalse(component.state.value.canChangeSaveLocation)
        assertEquals("On My iPhone → Tether/", component.state.value.saveLocation)
        assertEquals("On My iPhone → Tether/", preferences.observeSaveLocation().first())
    }

    @Test
    fun `observeLargeSelectionWarning from preferences is reflected in state`() = runTest {
        val preferences = FakeFileTransferPreferences(largeSelectionWarning = false)
        val component = buildComponent(preferences = preferences)
        advanceUntilIdle()

        assertFalse(component.state.value.largeSelectionWarning)
    }

    @Test
    fun `observeSaveToGallery from preferences is reflected in state`() = runTest {
        val preferences = FakeFileTransferPreferences(saveToGallery = false)
        val component = buildComponent(preferences = preferences)
        advanceUntilIdle()

        assertFalse(component.state.value.saveToGallery)
    }

    @Test
    fun `onSetLargeSelectionWarning false writes to preferences`() = runTest {
        val preferences = FakeFileTransferPreferences(largeSelectionWarning = true)
        val component = buildComponent(preferences = preferences)
        advanceUntilIdle()

        component.onSetLargeSelectionWarning(false)
        advanceUntilIdle()

        assertFalse(component.state.value.largeSelectionWarning)
    }

    @Test
    fun `onSetLargeSelectionWarning true writes to preferences`() = runTest {
        val preferences = FakeFileTransferPreferences(largeSelectionWarning = false)
        val component = buildComponent(preferences = preferences)
        advanceUntilIdle()

        component.onSetLargeSelectionWarning(true)
        advanceUntilIdle()

        assertTrue(component.state.value.largeSelectionWarning)
    }

    @Test
    fun `onSetSaveToGallery false writes to preferences`() = runTest {
        val preferences = FakeFileTransferPreferences(saveToGallery = true)
        val component = buildComponent(preferences = preferences)
        advanceUntilIdle()

        component.onSetSaveToGallery(false)
        advanceUntilIdle()

        assertFalse(component.state.value.saveToGallery)
    }

    @Test
    fun `onSetSaveToGallery true writes to preferences`() = runTest {
        val preferences = FakeFileTransferPreferences(saveToGallery = false)
        val component = buildComponent(preferences = preferences)
        advanceUntilIdle()

        component.onSetSaveToGallery(true)
        advanceUntilIdle()

        assertTrue(component.state.value.saveToGallery)
    }

    @Test
    fun `showGalleryToggle true is reflected in initial state`() {
        val component = buildComponent(showGalleryToggle = true)
        assertTrue(component.state.value.showGalleryToggle)
    }

    @Test
    fun `showGalleryToggle false is reflected in initial state`() {
        val component = buildComponent(showGalleryToggle = false)
        assertFalse(component.state.value.showGalleryToggle)
    }
}
