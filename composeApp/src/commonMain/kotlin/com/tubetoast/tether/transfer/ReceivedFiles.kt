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
}

fun interface ReceivedFiles {
    /** Returns the user-facing recovery hint when the OS cannot open the target. */
    suspend fun open(target: OpenTarget): String?
}

fun actionFor(files: List<PerFileStatus.Done>): OpenTarget? {
    if (files.isEmpty()) return null
    if (files.all { it.inPhotos }) return OpenTarget.Photos
    if (files.any { it.inPhotos }) return OpenTarget.Details
    val paths = files.mapNotNull { it.savedPath }
    if (paths.size != files.size) return null
    if (files.size == 1) return OpenTarget.File(paths.single(), files.single().savedFolders.lastOrNull())
    val folders = files.map { it.folders() }
    val first = folders.first()
    val depth = first.indices.firstOrNull { index -> folders.any { it.getOrNull(index) != first[index] } } ?: first.size
    return first.getOrNull(depth - 1)?.let { OpenTarget.Folder(it) } ?: OpenTarget.Details
}

fun folderFor(file: PerFileStatus.Done): OpenTarget.Folder? =
    if (file.inPhotos) null else file.folders().lastOrNull()?.let { OpenTarget.Folder(it) }

private fun PerFileStatus.Done.folders(): List<String> {
    if (savedFolders.isNotEmpty()) return savedFolders
    val path = savedPath ?: return emptyList()
    if (path.startsWith("content://")) return emptyList()
    return path.indices.filter { path[it] == '/' }.map { index ->
        if (index == 0 || path[index - 1] == ':') path.take(index + 1) else path.take(index)
    }
}
