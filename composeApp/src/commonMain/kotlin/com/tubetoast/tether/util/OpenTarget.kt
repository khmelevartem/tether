package com.tubetoast.tether.util

import com.tubetoast.tether.transfer.OpenTarget
import kotlinx.coroutines.CancellationException
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.info
import ru.pocketbyte.kydra.log.warn
import ru.pocketbyte.kydra.log.wrapper.withTag

private val log = KydraLog.withTag(default = "ReceivedFiles")

internal suspend fun OpenTarget.tryOpen(location: () -> String, perform: suspend () -> Boolean): String? {
    val action = when (this) {
        is OpenTarget.File -> "the file"
        is OpenTarget.Folder -> "the folder"
        OpenTarget.Photos -> "Photos"
        OpenTarget.Details -> return null
    }
    val opened = try {
        perform()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }
    if (opened) {
        log.info { "opened $action" }
        return null
    }
    log.warn { "couldn't open $action" }
    return "Couldn't open $action.\n${location()}"
}
