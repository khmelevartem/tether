package com.tubetoast.tether.transfer

import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.tubetoast.tether.TetherApp
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.test.runTest
import kotlinx.io.readByteArray
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.fakes.RoboCursor
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TetherApp::class)
class AndroidUriFileSourceTest {
    private val uri = Uri.parse("content://example.documents/document/7")
    private val resolver = RuntimeEnvironment.getApplication().contentResolver
    private val source = AndroidUriFileSource(uri, resolver, "sample.bin")

    @AfterTest
    fun closeSource() = source.close()

    private fun document(modified: Long?, bytes: ByteArray = byteArrayOf(1, 2, 3, 4)) {
        val cursor = RoboCursor().apply {
            setColumnNames(listOf(OpenableColumns.SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED))
            setResults(arrayOf(arrayOf(bytes.size.toLong(), modified)))
        }
        Shadows.shadowOf(resolver).apply {
            setCursor(uri, cursor)
            registerInputStreamSupplier(uri) { bytes.inputStream() }
        }
    }

    @Test
    fun `unchanged document reopens at the first missing byte`() = runTest {
        document(1000)
        source.openReadChannel().readRemaining()
        assertContentEquals(byteArrayOf(3, 4), source.openReadChannel(2).readRemaining().readByteArray())
    }

    @Test
    fun `same-size replacement cannot supply the suffix`() = runTest {
        document(1000)
        source.openReadChannel().readRemaining()
        document(2000, byteArrayOf(5, 6, 7, 8))
        assertFailsWith<UnreadableSourceException> { source.openReadChannel(2) }
    }

    @Test
    fun `unversioned document allows a full read but cannot supply a suffix`() = runTest {
        document(null)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), source.openReadChannel().readRemaining().readByteArray())
        assertFailsWith<UnreadableSourceException> { source.openReadChannel(2) }
    }
}
