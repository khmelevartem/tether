package com.tubetoast.tether.transfer

import com.tubetoast.tether.platform.mac.Foundation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.info
import ru.pocketbyte.kydra.log.wrapper.withTag
import java.io.File

private val log = KydraLog.withTag(default = "MacFilePicker")

internal class MacFilePicker(
    windowHolder: WindowHolder,
) : DesktopFilePicker(windowHolder) {
    override suspend fun pickFiles(): List<FileSource> {
        val selected = openPanel(saveFolder = false)
        log.info { "pickFiles (mac): ${selected.size} item(s) selected" }
        return withContext(Dispatchers.IO) {
            selected.flatMap { it.toFileSources() }
        }
    }

    companion object {
        private const val NS_MODAL_RESPONSE_OK = 1

        suspend fun openPanel(saveFolder: Boolean): List<File> = withContext(Dispatchers.IO) {
            val pool = Foundation.NSAutoreleasePool()
            try {
                var result: List<File> = emptyList()
                Foundation.executeOnMainThread(withAutoreleasePool = true, waitUntilDone = true) {
                    val panel = Foundation.invoke("NSOpenPanel", "openPanel")
                    Foundation.invoke(panel, "setCanChooseFiles:", !saveFolder)
                    Foundation.invoke(panel, "setCanChooseDirectories:", true)
                    Foundation.invoke(panel, "setAllowsMultipleSelection:", !saveFolder)
                    Foundation.invoke(panel, "setCanCreateDirectories:", saveFolder)
                    if (saveFolder) Foundation.invoke(panel, "setTitle:", Foundation.nsString("Save location"))
                    val response = Foundation.invoke(panel, "runModal")
                    if (response.toInt() == NS_MODAL_RESPONSE_OK) {
                        val urls = Foundation.invoke(panel, "URLs")
                        val count = Foundation.invoke(urls, "count").toInt()
                        result = (0 until count).mapNotNull { i ->
                            val url = Foundation.invoke(urls, "objectAtIndex:", i)
                            val nsPath = Foundation.invoke(url, "path")
                            runCatching { Foundation.toStringViaUTF8(nsPath) }.getOrNull()?.let(::File)
                        }
                    }
                }
                result
            } finally {
                pool.drain()
            }
        }
    }
}
