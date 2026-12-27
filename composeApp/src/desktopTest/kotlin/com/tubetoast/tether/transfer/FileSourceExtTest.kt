package com.tubetoast.tether.transfer

import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.test.runTest
import kotlinx.io.readByteArray
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FileSourceExtTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `a resumed file streams exactly the remaining bytes`() = runTest {
        val file = tmp.newFile("resume.bin")
        val bytes = ByteArray(10003) { (it % 251).toByte() }
        file.writeBytes(bytes)
        val source = file.toFileSources().single()
        try {
            val suffix = source.openReadChannel(4099L).readRemaining().readByteArray()
            assertContentEquals(bytes.copyOfRange(4099, bytes.size), suffix)
        } finally {
            source.close()
        }
    }

    @Test
    fun `a changed source cannot be spliced into a partial file`() = runTest {
        val file = tmp.newFile("changed.bin")
        file.writeText("first")
        val source = file.toFileSources().single()
        file.writeText("second")
        assertFailsWith<UnreadableSourceException> { source.openReadChannel(1L) }
    }

    @Test
    fun `resume rejects a same-size replacement with a different identity`() = runTest {
        val file = tmp.newFile("resume.bin").toPath()
        val replacement = tmp.newFile("replacement.bin").toPath()
        Files.write(file, byteArrayOf(1, 2, 3))
        Files.write(replacement, byteArrayOf(4, 5, 6))
        val source = JvmPathFileSource(file)
        if (Files.readAttributes(file, "basic:fileKey")["fileKey"] != null) {
            Files.setLastModifiedTime(replacement, Files.getLastModifiedTime(file))
        } else {
            Files.setLastModifiedTime(
                replacement,
                java.nio.file.attribute.FileTime
                    .fromMillis(1000000000000L),
            )
        }
        Files.move(replacement, file, StandardCopyOption.REPLACE_EXISTING)
        assertFailsWith<UnreadableSourceException> { source.openReadChannel(1L) }
    }

    @Test
    fun `regular file produces single JvmPathFileSource`() {
        val file = tmp.newFile("note.txt")

        val sources = file.toFileSources()

        assertEquals(1, sources.size)
        assertEquals("note.txt", sources[0].name)
    }

    @Test
    fun `directory is walked and all files returned`() {
        val dir = tmp.newFolder("docs")
        dir.resolve("a.txt").createNewFile()
        dir.resolve("b.txt").createNewFile()

        val sources = dir.toFileSources()

        assertEquals(2, sources.size)
        val names = sources.map { it.name }.toSet()
        assertEquals(setOf("a.txt", "b.txt"), names)
    }

    @Test
    fun `neither file nor directory returns empty list`() {
        val nonExistent = tmp.root.resolve("ghost.txt")

        val sources = nonExistent.toFileSources()

        assertTrue(sources.isEmpty())
    }
}
