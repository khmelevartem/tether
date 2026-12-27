package com.tubetoast.tether.network

import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import android.provider.MediaStore
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.tubetoast.tether.TetherApp
import com.tubetoast.tether.transfer.AndroidSaveLocationPicker
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TetherApp::class)
class AndroidTreeUploadStorageTest {
    private val app = RuntimeEnvironment.getApplication() as TetherApp
    private val resolver = app.contentResolver
    private val info = ProviderInfo().apply {
        authority = "test.documents"
        exported = true
        grantUriPermissions = true
        readPermission = "android.permission.MANAGE_DOCUMENTS"
        writePermission = readPermission
    }
    private val provider = Robolectric.buildContentProvider(TreeProvider::class.java).create(info).get()
    private val tree = DocumentsContract.buildTreeDocumentUri(info.authority, "root")
    private val storage = app.container.storageForLocation(tree.toString())

    private fun uri(id: String) = DocumentsContract.buildDocumentUriUsingTree(tree, id).toString()

    @Test
    fun `picker persists read and write access and displays the folder name`() = runTest {
        val picker = AndroidSaveLocationPicker(resolver)
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        var result: Uri? = tree
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                dispatchResult(requestCode, result)
            }
        }
        picker.attach(registry, owner)
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        assertEquals(tree.toString(), picker.pick())
        val access = resolver.persistedUriPermissions.single()
        assertTrue(access.isReadPermission && access.isWritePermission)
        assertEquals(tree, access.uri)
        assertEquals("Inbox", picker.displayName(tree.toString()))
        result = null
        assertNull(picker.pick())
        owner.lifecycle.currentState = Lifecycle.State.DESTROYED
    }

    @Test
    fun `the default save location matches the MediaStore relative path for incoming files`() = runTest {
        val location = app.container.fileTransferPreferences
            .observeSaveLocation()
            .first()
        assertEquals("${Environment.DIRECTORY_DOWNLOADS}/Tether", location)
        val media = assertIs<AndroidMediaStoreUploadStorage>(app.container.storageForLocation(location))
        media.resolveDestination("note.txt")
        media.resolveDestination("docs/today/note.txt")
        val rows = shadowOf(resolver).insertStatements.filter { it.uri == MediaStore.Downloads.EXTERNAL_CONTENT_URI }
        assertEquals(
            listOf(location, "$location/docs/today"),
            rows.map {
                it.contentValues.getAsString(MediaStore.Downloads.RELATIVE_PATH)
            },
        )
    }

    @Test
    fun `nested documents stream to the selected tree and duplicate names preserve the original`() = runTest {
        val first = storage.resolveDestination("docs/today/note.txt")
        assertEquals(uri("root/docs/today/note.txt"), first.destination)
        assertEquals(listOf(uri("root"), uri("root/docs"), uri("root/docs/today")), first.savedFolders)
        val output = ByteArrayOutputStream()
        shadowOf(resolver).registerOutputStream(Uri.parse(first.destination), output)
        val progress = mutableListOf<Long>()
        val count = storage.writeBody(ByteReadChannel("hello".encodeToByteArray()), first) { progress.add(it) }
        storage.commit(first)
        assertEquals(5L, count)
        assertEquals(5L, progress.last())
        assertEquals("hello", output.toString())
        val second = storage.resolveDestination("docs/today/note.txt")
        assertEquals(uri("root/docs/today/note_1.txt"), second.destination)
        storage.abort(second)
        assertEquals(setOf("root/docs", "root/docs/today", "root/docs/today/note.txt"), provider.documents.keys)
    }

    @Test
    fun `abort cleans up only newly created empty directories`() {
        val partial = storage.resolveDestination("docs/partial/a.txt")
        val kept = storage.resolveDestination("docs/kept.txt")
        storage.commit(kept)
        storage.abort(partial)
        assertEquals(setOf("root/docs", "root/docs/kept.txt"), provider.documents.keys)
    }

    @Test
    fun `creation failure or traversal leaves no documents`() {
        assertFailsWith<IllegalArgumentException> { storage.resolveDestination("../file") }
        provider.failFileCreation = true
        assertFailsWith<Exception> { storage.resolveDestination("nested/path/file") }
        assertTrue(provider.documents.isEmpty())
    }

    @Test
    fun `revoked access fails in place without redirecting the upload`() = runTest {
        provider.denied = true
        assertFailsWith<SecurityException> { storage.resolveDestination("file") }
        assertFailsWith<SecurityException> { app.container.saveLocationPicker.displayName(tree.toString()) }
        assertTrue(provider.documents.isEmpty())
    }

    class TreeProvider : DocumentsProvider() {
        val documents = mutableMapOf<String, String>()
        var failFileCreation = false
        var denied = false

        override fun onCreate() = true

        override fun isChildDocument(parentDocumentId: String, documentId: String) =
            documentId.startsWith("$parentDocumentId/")

        override fun queryRoots(projection: Array<out String>?) = error("No root picker")

        override fun queryDocument(documentId: String, projection: Array<out String>?): MatrixCursor {
            if (denied) throw SecurityException()
            return MatrixCursor(projection).apply {
                addRow(arrayOf<Any>("Inbox", Document.MIME_TYPE_DIR, Document.FLAG_DIR_SUPPORTS_CREATE))
            }
        }

        override fun queryChildDocuments(
            parentDocumentId: String,
            projection: Array<out String>?,
            sortOrder: String?,
        ): MatrixCursor {
            if (denied) throw SecurityException()
            return MatrixCursor(projection).apply {
                for ((id, type) in documents) {
                    if (id.substringBeforeLast('/') == parentDocumentId) {
                        addRow(arrayOf(id, id.substringAfterLast('/'), type))
                    }
                }
            }
        }

        override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
            if (failFileCreation && mimeType != Document.MIME_TYPE_DIR) error("No storage left")
            val id = "$parentDocumentId/$displayName"
            check(id !in documents)
            documents[id] = mimeType
            return id
        }

        override fun deleteDocument(documentId: String) {
            check(documents.keys.none { it.startsWith("$documentId/") })
            documents.remove(documentId)
        }

        override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?) =
            error("Stream provided by the test")
    }
}
