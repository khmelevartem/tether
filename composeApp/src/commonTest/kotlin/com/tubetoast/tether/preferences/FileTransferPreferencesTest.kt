package com.tubetoast.tether.preferences

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FileTransferPreferencesTest {
    private val defaultLocation = "/default/path"

    private lateinit var temp: TempDataStore

    @BeforeTest
    fun setUp() {
        temp = TempDataStore()
    }

    @AfterTest
    fun tearDown() {
        temp.tearDown()
    }

    private fun writablePrefs() = DefaultFileTransferPreferences(
        dataStore = temp.dataStore,
        defaultSaveLocation = defaultLocation,
        saveLocationWritable = true,
    )

    private fun readOnlyPrefs() = DefaultFileTransferPreferences(
        dataStore = temp.dataStore,
        defaultSaveLocation = defaultLocation,
        saveLocationWritable = false,
    )

    @Test
    fun `observeLargeSelectionWarning default is true`() = runTest {
        assertTrue(writablePrefs().observeLargeSelectionWarning().first())
    }

    @Test
    fun `setLargeSelectionWarning false then observeLargeSelectionWarning emits false`() = runTest {
        val p = writablePrefs()
        p.setLargeSelectionWarning(false)
        assertFalse(p.observeLargeSelectionWarning().first())
    }

    @Test
    fun `observeSaveLocation default returns constructor default`() = runTest {
        assertEquals(defaultLocation, writablePrefs().observeSaveLocation().first())
    }

    @Test
    fun `selected location survives a store restart while fixed locations ignore it`() = runTest {
        writablePrefs().setSaveLocation("/new/path")
        temp.scope.coroutineContext.job
            .cancelAndJoin()
        temp = TempDataStore(temp.file)
        assertEquals("/new/path", writablePrefs().observeSaveLocation().first())
        assertEquals(defaultLocation, readOnlyPrefs().observeSaveLocation().first())
    }

    @Test
    fun `setSaveLocation when not writable throws UnsupportedOperationException`() = runTest {
        assertFailsWith<UnsupportedOperationException> { readOnlyPrefs().setSaveLocation("/any/path") }
    }

    @Test
    fun `observeSaveToGallery default is true`() = runTest {
        assertTrue(writablePrefs().observeSaveToGallery().first())
    }

    @Test
    fun `setSaveToGallery false then observeSaveToGallery emits false`() = runTest {
        val p = writablePrefs()
        p.setSaveToGallery(false)
        assertFalse(p.observeSaveToGallery().first())
    }

    @Test
    fun `setSaveToGallery true then observeSaveToGallery emits true`() = runTest {
        val p = writablePrefs()
        p.setSaveToGallery(false)
        p.setSaveToGallery(true)
        assertTrue(p.observeSaveToGallery().first())
    }
}
