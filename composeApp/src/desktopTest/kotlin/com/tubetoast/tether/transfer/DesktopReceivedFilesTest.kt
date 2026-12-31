package com.tubetoast.tether.transfer

import com.tubetoast.tether.presentation.transfer.receiptActions
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopReceivedFilesTest {
    @Test
    fun `installer receipt offers only the containing folder and opens it`() = runTest {
        val dir = Files.createTempDirectory("received-installer").toFile()
        try {
            val installer = dir.resolve("Setup.exe").apply { writeText("test fixture") }
            val file = PerFileStatus.Done(installer.name, installer.length(), installer.path)
            val receipt = PeerTransferState.Received(1, 1, listOf(file), null)
            val opened = mutableListOf<File>()
            val receiver = DesktopReceivedFiles("File Explorer") { opened.add(it) }
            val actions = receipt.receiptActions("Sender", primaryTarget = receiver::primaryTarget)

            val action = requireNotNull(actions.card)
            assertEquals("Open folder", action.label)
            assertEquals(OpenTarget.Folder(dir.path), action.target)
            assertEquals(listOf(action.target), actions.rows.getValue(file).map { it.target })
            assertNull(receiver.open(action.target))
            assertEquals(listOf(dir), opened)
        } finally {
            dir.deleteRecursively()
        }
    }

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
