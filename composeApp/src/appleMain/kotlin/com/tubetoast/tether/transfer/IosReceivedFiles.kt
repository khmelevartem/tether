package com.tubetoast.tether.transfer

import com.tubetoast.tether.util.tryOpen
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.Foundation.NSFileManager
import platform.Foundation.NSURL
import platform.UIKit.UIApplication
import platform.UIKit.UIDocumentInteractionController
import platform.UIKit.UIDocumentInteractionControllerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UIViewController
import platform.UniformTypeIdentifiers.UTTypeItem
import platform.darwin.NSObject

internal class IosReceivedFiles(
    private val documentsRoot: String,
    private val presenter: () -> UIViewController?,
) : ReceivedFiles {
    companion object {
        const val FILES_LOCATION_LABEL = "On My iPhone → Tether/"
    }

    private var preview: Preview? = null

    private fun location(target: OpenTarget): String {
        val folder = when (target) {
            is OpenTarget.File -> target.path.substringBeforeLast('/', "")
            is OpenTarget.Folder -> target.path
            OpenTarget.Photos -> return "Check your Photos library."
            OpenTarget.Details -> return ""
        }
        val root = "Files → ${FILES_LOCATION_LABEL.trimEnd('/')}"
        val prefix = "${documentsRoot.trimEnd('/')}/"
        if (!folder.startsWith(prefix)) return root
        return root + " → " + folder.removePrefix(prefix).replace("/", " → ")
    }

    override suspend fun open(target: OpenTarget): String? = withContext(Dispatchers.Main) {
        target.tryOpen({ location(target) }) {
            val controller = presenter() ?: return@tryOpen false
            when (target) {
                is OpenTarget.File -> preview(target.path, controller)
                is OpenTarget.Folder -> {
                    if (!NSFileManager.defaultManager.fileExistsAtPath(target.path)) return@tryOpen false
                    val picker =
                        UIDocumentPickerViewController(forOpeningContentTypes = listOf(UTTypeItem), asCopy = false)
                    picker.directoryURL = NSURL.fileURLWithPath(target.path, isDirectory = true)
                    controller.presentViewController(picker, animated = true, completion = null)
                    true
                }
                OpenTarget.Photos -> {
                    val opened = CompletableDeferred<Boolean>()
                    val url = NSURL.URLWithString("photos-redirect://") ?: return@tryOpen false
                    UIApplication.sharedApplication.openURL(
                        url,
                        options = emptyMap<Any?, Any?>(),
                    ) { opened.complete(it) }
                    opened.await()
                }
                OpenTarget.Details -> false
            }
        }
    }

    private fun preview(path: String, presenter: UIViewController): Boolean {
        if (!NSFileManager.defaultManager.fileExistsAtPath(path)) return false
        val session = Preview(path, presenter) { ended ->
            if (preview === ended) preview = null
        }
        if (!session.document.presentPreviewAnimated(true)) return false
        preview = session
        return true
    }

    private class Preview(
        path: String,
        private val presenter: UIViewController,
        private val onEnd: (Preview) -> Unit,
    ) : NSObject(),
        UIDocumentInteractionControllerDelegateProtocol {
        val document = UIDocumentInteractionController
            .interactionControllerWithURL(NSURL.fileURLWithPath(path))
            .also { it.delegate = this }

        override fun documentInteractionControllerViewControllerForPreview(
            controller: UIDocumentInteractionController,
        ): UIViewController = presenter

        override fun documentInteractionControllerDidEndPreview(controller: UIDocumentInteractionController) {
            onEnd(this)
        }
    }
}
