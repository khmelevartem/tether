package com.tubetoast.tether.transfer

import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class DesktopSaveLocationPickerTest {
    @Test
    fun `selected location is canonical and cancellation preserves the current setting`() = runTest {
        val folder = Files.createTempDirectory("save-location").toFile()
        try {
            var selection = folder.resolve(".")
            val picker = DesktopSaveLocationPicker { selection }
            assertEquals(folder.canonicalPath, picker.pick())
            selection = folder.resolve("document.txt").apply { writeText("test") }
            assertFailsWith<IOException> { picker.pick() }
            assertNull(DesktopSaveLocationPicker { null }.pick())
        } finally {
            folder.deleteRecursively()
        }
    }
}
