package com.tubetoast.tether.transfer

import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopReceivedFilesTest {
    @Test
    fun `opens saved documents and their folders but refuses launchers and reports missing files`() = runTest {
        val dir = Files.createTempDirectory("received").toFile()
        try {
            val file = dir.resolve("report.txt").apply { writeText("ok") }
            val launcher = dir.resolve("run.command").apply { writeText("exit") }
            val opened = mutableListOf<File>()
            val files = DesktopReceivedFiles("Finder") { opened.add(it) }
            assertNull(files.open(OpenTarget.File(file.path)))
            assertNull(files.open(OpenTarget.Folder(dir.path)))
            val hint = "Couldn't open the file.\nFinder → ${dir.path}"
            assertEquals(hint, files.open(OpenTarget.File(launcher.path)))
            file.delete()
            assertEquals(hint, files.open(OpenTarget.File(file.path)))
            assertEquals(listOf(file, dir), opened)
        } finally {
            dir.deleteRecursively()
        }
    }
}
