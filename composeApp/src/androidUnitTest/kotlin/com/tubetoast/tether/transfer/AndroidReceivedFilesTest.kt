package com.tubetoast.tether.transfer

import android.content.Intent
import android.provider.DocumentsContract
import com.tubetoast.tether.TetherApp
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TetherApp::class)
class AndroidReceivedFilesTest {
    @Test
    fun `file launches a read-only viewer for the exact saved content URI`() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val path = "content://media/external/downloads/99"
        assertNull(AndroidReceivedFiles(app).open(OpenTarget.File(path)))
        val intent = Shadows.shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(path, intent.dataString)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(0, intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }

    @Test
    fun `failed opens show the original nested folder for both primary documents and trees`() = runTest {
        val files = AndroidReceivedFiles(RuntimeEnvironment.getApplication())
        val authority = "com.android.externalstorage.documents"
        val root = DocumentsContract.buildTreeDocumentUri(authority, "primary:Documents/Inbox")
        val media = DocumentsContract.buildDocumentUri(authority, "primary:Download/Tether/docs/today")
        val chosen = DocumentsContract.buildDocumentUriUsingTree(root, "primary:Documents/Inbox/docs")
        assertEquals(
            "Couldn't open the file.\nFiles → Downloads → Tether → docs → today",
            files.open(OpenTarget.File("/missing", media.toString())),
        )
        assertEquals(
            "Couldn't open the file.\nFiles → Documents → Inbox → docs",
            files.open(OpenTarget.File("/missing", chosen.toString())),
        )
    }

    @Test
    fun `folder uses document MIME type and invalid file hints omit identifiers`() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val folder = "content://com.android.externalstorage.documents/document/primary%3ADownload%2FTether"
        val files = AndroidReceivedFiles(app)
        assertNull(files.open(OpenTarget.Folder(folder)))
        val intent = Shadows.shadowOf(app).nextStartedActivity
        assertEquals(DocumentsContract.Document.MIME_TYPE_DIR, intent.type)
        assertEquals(folder, intent.dataString)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_DOCUMENT != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_MULTIPLE_TASK != 0)
        assertEquals("Couldn't open the file.\nFiles → Downloads → Tether", files.open(OpenTarget.File("/private")))
    }
}
