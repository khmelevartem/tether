package com.tubetoast.tether.transfer

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.info
import ru.pocketbyte.kydra.log.warn
import ru.pocketbyte.kydra.log.wrapper.withTag

private val log = KydraLog.withTag(default = "SaveLocationPicker")

class AndroidSaveLocationPicker(
    private val resolver: ContentResolver,
) : SaveLocationPicker {
    private var launch: (() -> Unit)? = null
    private var pending: CompletableDeferred<Uri?>? = null

    fun attach(registry: ActivityResultRegistry, owner: LifecycleOwner) {
        val launcher = registry.register("tether.save.location", owner, ActivityResultContracts.OpenDocumentTree()) {
            pending?.complete(it)
        }
        val open = { launcher.launch(null) }
        launch = open
        owner.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                if (launch === open) launch = null
            }
        })
    }

    override suspend fun pick(): String? {
        val tree = withContext(Dispatchers.Main.immediate) {
            if (pending != null) return@withContext null
            val result = CompletableDeferred<Uri?>()
            pending = result
            try {
                checkNotNull(launch).invoke()
                result.await()
            } finally {
                pending = null
            }
        } ?: return null
        return withContext(Dispatchers.IO) {
            try {
                writableFolderName(tree)
                val grants = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                resolver.takePersistableUriPermission(tree, grants)
                log.info { "Saved folder access granted" }
                tree.toString()
            } catch (e: Exception) {
                log.warn { "Cannot retain save location — ${e.message}" }
                throw e
            }
        }
    }

    override suspend fun displayName(path: String): String {
        if (!path.startsWith("content://")) return path
        return withContext(Dispatchers.IO) {
            val tree = Uri.parse(path)
            val name = writableFolderName(tree)
            val id = DocumentsContract.getTreeDocumentId(tree)
            if (tree.authority == "com.android.externalstorage.documents" && id.startsWith("primary:")) {
                id.substringAfter(':').ifBlank { name }
            } else {
                name
            }
        }
    }

    private fun writableFolderName(tree: Uri): String {
        require(tree.scheme == ContentResolver.SCHEME_CONTENT && DocumentsContract.isTreeUri(tree))
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val columns = arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS)
        return checkNotNull(resolver.query(root, columns, null, null)).use {
            check(it.moveToFirst() && it.getString(1) == Document.MIME_TYPE_DIR)
            check(it.getInt(2) and Document.FLAG_DIR_SUPPORTS_CREATE != 0)
            checkNotNull(it.getString(0)?.takeIf(String::isNotBlank))
        }
    }
}
