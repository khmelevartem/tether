package com.tubetoast.tether.transfer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class IosReceivedFilesTest {
    @Test
    fun `failed opens include the original subfolder without exposing sandbox paths`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val root = "/private/container/Documents"
            val files = IosReceivedFiles(root) { null }
            val hint = "Files → On My iPhone → Tether"
            assertEquals(
                "Couldn't open the file.\n$hint → docs → today",
                files.open(OpenTarget.File("$root/docs/today/report.pdf")),
            )
            assertEquals(
                "Couldn't open the folder.\n$hint → docs",
                files.open(OpenTarget.Folder("$root/docs")),
            )
            assertEquals(
                "Couldn't open the file.\n$hint",
                files.open(OpenTarget.File("${root}Other/private/report.pdf")),
            )
        } finally {
            Dispatchers.resetMain()
        }
    }
}
