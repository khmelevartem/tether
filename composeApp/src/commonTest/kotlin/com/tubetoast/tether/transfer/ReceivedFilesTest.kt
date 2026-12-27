package com.tubetoast.tether.transfer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ReceivedFilesTest {
    @Test
    fun `one renamed file opens its actual path and containing folder`() {
        val file = PerFileStatus.Done("a.pdf", 1, "/home/user/downloads/a_1.pdf")
        assertEquals(OpenTarget.File("/home/user/downloads/a_1.pdf"), OpenTarget.forFiles(listOf(file)))
        assertEquals(OpenTarget.Folder("/home/user/downloads"), OpenTarget.folderFor(file))
        assertNull(OpenTarget.forFiles(emptyList()))
        assertNull(OpenTarget.forFiles(listOf(PerFileStatus.Done("sent", 2))))
    }

    @Test
    fun `common folder compares path segments and preserves drive roots`() {
        val a = PerFileStatus.Done("a", 1, "C:/Tether/photos/a")
        val b = PerFileStatus.Done("b", 1, "C:/Tether/photos2/b")
        assertEquals(OpenTarget.Folder("C:/Tether"), OpenTarget.forFiles(listOf(a, b)))
        assertEquals(OpenTarget.Folder("C:/"), OpenTarget.folderFor(a.copy(savedPath = "C:/a")))
        assertEquals(OpenTarget.Details, OpenTarget.forFiles(listOf(a, b.copy(savedPath = "D:/b"))))
    }

    @Test
    fun `content URIs use their saved document hierarchy rather than parsing the file identifier`() {
        val first = PerFileStatus.Done(
            name = "a",
            size = 1,
            savedPath = "content://media/1",
            savedFolders = listOf("content://tree/root", "content://tree/nested"),
        )
        val second = first.copy(savedPath = "content://media/2", savedFolders = listOf("content://tree/root"))
        assertEquals(OpenTarget.Folder("content://tree/nested"), OpenTarget.folderFor(first))
        assertEquals(OpenTarget.Folder("content://tree/root"), OpenTarget.forFiles(listOf(first, second)))
    }

    @Test
    fun `moved photos never reveal a deleted file and mixed transfers open details`() {
        val photo = PerFileStatus.Done("a.jpg", 1, "/a.jpg", inPhotos = true)
        val doc = PerFileStatus.Done("b.pdf", 1, "/b.pdf")
        assertEquals(OpenTarget.Photos, OpenTarget.forFiles(listOf(photo)))
        assertNull(OpenTarget.folderFor(photo))
        assertEquals(OpenTarget.Details, OpenTarget.forFiles(listOf(photo, doc)))
    }
}
