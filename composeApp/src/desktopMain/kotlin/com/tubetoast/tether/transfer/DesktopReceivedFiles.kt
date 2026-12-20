package com.tubetoast.tether.transfer

import com.tubetoast.tether.util.tryOpen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.nio.file.Files
import java.nio.file.attribute.PosixFileAttributeView
import java.io.File as LocalFile

internal class DesktopReceivedFiles(
    private val fileManagerName: String,
    private val launch: (LocalFile) -> Unit = { Desktop.getDesktop().open(it) },
) : ReceivedFiles {
    override suspend fun open(target: OpenTarget): String? = withContext(Dispatchers.IO) {
        val file = when (target) {
            is OpenTarget.File -> LocalFile(target.path)
            is OpenTarget.Folder -> LocalFile(target.path)
            else -> return@withContext null
        }
        val folder = if (target is OpenTarget.File) file.parent else file.path
        target.tryOpen({ "$fileManagerName → $folder" }) {
            if (!file.isAbsolute || Files.isSymbolicLink(file.toPath())) return@tryOpen false
            val extension = file.extension.lowercase()
            val supported = when (target) {
                is OpenTarget.File -> {
                    val posix = Files.getFileAttributeView(file.toPath(), PosixFileAttributeView::class.java)
                    file.isFile && extension in viewerFormats && (posix == null || !file.canExecute())
                }
                else -> file.isDirectory && extension !in setOf("app", "bundle", "workflow", "pkg")
            }
            if (supported) launch(file)
            supported
        }
    }
}

private val viewerFormats = setOf(
    "txt",
    "md",
    "rtf",
    "pdf",
    "csv",
    "docx",
    "xlsx",
    "pptx",
    "odt",
    "ods",
    "odp",
    "jpg",
    "jpeg",
    "png",
    "gif",
    "webp",
    "heic",
    "heif",
    "bmp",
    "tiff",
    "tif",
    "avif",
    "mp3",
    "m4a",
    "wav",
    "flac",
    "aac",
    "ogg",
    "mp4",
    "m4v",
    "mov",
    "mkv",
    "avi",
    "webm",
)
