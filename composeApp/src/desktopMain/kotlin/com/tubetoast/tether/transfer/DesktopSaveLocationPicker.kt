package com.tubetoast.tether.transfer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.info
import ru.pocketbyte.kydra.log.warn
import ru.pocketbyte.kydra.log.wrapper.withTag
import java.io.File
import java.io.IOException
import javax.swing.JFileChooser

private val log = KydraLog.withTag(default = "DesktopSaveLocationPicker")

internal class DesktopSaveLocationPicker(
    private val chooseFolder: suspend () -> File?,
) : SaveLocationPicker {
    constructor(windowHolder: WindowHolder) : this({
        withContext(Dispatchers.Swing) {
            val chooser = JFileChooser().apply {
                fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                isAcceptAllFileFilterUsed = false
                dialogTitle = "Save location"
            }
            when (chooser.showOpenDialog(windowHolder.window)) {
                JFileChooser.APPROVE_OPTION -> chooser.selectedFile
                JFileChooser.CANCEL_OPTION -> null
                else -> throw IOException("Could not open the folder picker")
            }
        }
    })

    override suspend fun pick(): String? {
        val folder = chooseFolder() ?: return null
        return withContext(Dispatchers.IO) {
            if (!folder.isDirectory || !folder.canWrite()) {
                log.warn { "Selected save location is unavailable" }
                throw IOException("Cannot write to the selected folder")
            }
            val path = folder.toPath().toRealPath().toString()
            log.info { "Selected save location" }
            path
        }
    }
}
