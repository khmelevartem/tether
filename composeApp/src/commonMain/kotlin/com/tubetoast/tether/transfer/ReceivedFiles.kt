package com.tubetoast.tether.transfer

import kotlinx.serialization.Serializable

@Serializable
sealed interface OpenTarget {
    @Serializable
    data class File(
        val path: String,
        val folder: String? = null,
    ) : OpenTarget

    @Serializable
    data class Folder(
        val path: String,
    ) : OpenTarget

    @Serializable
    data object Photos : OpenTarget

    @Serializable
    data object Details : OpenTarget

    companion object {
        fun forFiles(files: List<PerFileStatus.Done>): OpenTarget? {
            if (files.isEmpty()) return null
            if (files.all { it.inPhotos }) return Photos
            if (files.any { it.inPhotos }) return Details
            val firstFile = files.first()
            if (files.size == 1) return firstFile.savedPath?.let { File(it, firstFile.savedFolders.lastOrNull()) }
            if (files.any { it.savedPath == null }) return null
            val folders = files.map { it.folders() }
            val first = folders.first()
            val depth = first.indices.takeWhile { i -> folders.all { it.getOrNull(i) == first[i] } }.size
            return first.getOrNull(depth - 1)?.let { Folder(it) } ?: Details
        }

        fun folderFor(file: PerFileStatus.Done): Folder? =
            if (file.inPhotos) null else file.folders().lastOrNull()?.let { Folder(it) }

        private fun PerFileStatus.Done.folders(): List<String> {
            if (savedFolders.isNotEmpty()) return savedFolders
            val path = savedPath ?: return emptyList()
            if (path.startsWith("content://")) return emptyList()
            return path.indices.filter { path[it] == '/' }.map { index ->
                if (index == 0 || path[index - 1] == ':') path.take(index + 1) else path.take(index)
            }
        }
    }
}

fun interface ReceivedFiles {
    fun primaryTarget(target: OpenTarget): OpenTarget = target

    /** Returns the user-facing recovery hint when the OS cannot open the target. */
    suspend fun open(target: OpenTarget): String?
}
