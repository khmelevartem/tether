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
    private val presenter: () -> UIViewController?,
) : ReceivedFiles {
    private var preview: UIDocumentInteractionController? = null
    private var previewDelegate: UIDocumentInteractionControllerDelegateProtocol? = null

    override suspend fun open(target: OpenTarget): String? = withContext(Dispatchers.Main) {
        val hint = if (target == OpenTarget.Photos) "Check your Photos library." else "Files → On My iPhone → Tether"
        target.tryOpen({ hint }) {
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
        val document = UIDocumentInteractionController.interactionControllerWithURL(NSURL.fileURLWithPath(path))
        preview = document
        previewDelegate = object : NSObject(), UIDocumentInteractionControllerDelegateProtocol {
            override fun documentInteractionControllerViewControllerForPreview(
                controller: UIDocumentInteractionController,
            ): UIViewController = presenter

            override fun documentInteractionControllerDidEndPreview(controller: UIDocumentInteractionController) {
                preview = null
                previewDelegate = null
            }
        }
        document.delegate = previewDelegate
        val opened = document.presentPreviewAnimated(true)
        if (!opened) {
            preview = null
            previewDelegate = null
        }
        return opened
    }
}
