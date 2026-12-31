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
        fun forFiles(
            files: List<PerFileStatus.Done>,
            primaryTarget: (OpenTarget) -> OpenTarget = { it },
        ): OpenTarget? = when {
            files.isEmpty() -> null
            files.all { it.inPhotos } -> Photos
            files.any { it.inPhotos } -> Details
            files.size == 1 -> files.single().let { file ->
                file.savedPath?.let {
                    File(
                        it,
                        file.savedFolders.lastOrNull(),
                    )
                }
            }
            files.any { it.savedPath == null } -> null
            else -> {
                val folders = files.map { it.folders() }
                val first = folders.first()
                val depth = first.indices.takeWhile { i -> folders.all { it.getOrNull(i) == first[i] } }.size
                first.getOrNull(depth - 1)?.let { Folder(it) } ?: Details
            }
        }?.let(primaryTarget)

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
