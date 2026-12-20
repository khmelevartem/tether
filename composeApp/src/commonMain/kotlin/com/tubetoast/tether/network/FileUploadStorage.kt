package com.tubetoast.tether.network

import io.ktor.utils.io.ByteReadChannel

internal class FileUploadStorage(
    private val root: String,
    private val backend: UploadStorageBackend,
) : UploadStorage {
    override fun ensureRoot() = backend.ensureRoot()

    override fun resolveDestination(relativePath: String): UploadHandle {
        val leafName = relativePath.substringAfterLast('/')
        val parentPath = if (relativePath.contains('/')) {
            root.directoryPrefix() + relativePath.substringBeforeLast('/')
        } else {
            root
        }
        val created = mkdirsTracked(parentPath, root, backend::pathExists, backend::mkdirIfAbsent)
        try {
            val parentReal = backend.realpath(parentPath)
                ?: throw Exception("destination escapes downloads root: realpath failed for $parentPath")
            val rootReal = backend.rootRealPath
            if (!parentReal.directoryPrefix().startsWith(rootReal.directoryPrefix())) {
                throw Exception("destination escapes downloads root: $parentReal")
            }
            val leaf = reserveDeduplicatedFile(
                parentPath = parentReal,
                leafName = leafName,
                pathExists = backend::pathExists,
                joinPath = { parent, name -> parent.directoryPrefix() + name },
                atomicCreate = backend::atomicCreateFile,
            )
            return UploadHandle(destination = parentReal.directoryPrefix() + leaf, createdDirs = created)
        } catch (e: Throwable) {
            created.forEach { backend.deleteDirectoryIfEmpty(it) }
            throw e
        }
    }

    override suspend fun writeBody(body: ByteReadChannel, handle: UploadHandle, onProgress: OnWrite): Long =
        backend.writeBody(body, handle.destination, onProgress)

    override fun abort(handle: UploadHandle) {
        backend.deleteFileIfExists(handle.destination)
        handle.createdDirs.forEach { backend.deleteDirectoryIfEmpty(it) }
    }
}

private fun String.directoryPrefix(): String = trimEnd('/') + "/"

internal fun mkdirsTracked(
    dir: String,
    root: String,
    exists: (String) -> Boolean,
    mkdir: (String) -> Boolean,
): List<String> {
    val boundary = root.trimEnd('/')
    val segments = mutableListOf<String>()
    var cur = dir
    while (cur.isNotEmpty() && cur.trimEnd('/') != boundary && !exists(cur)) {
        segments += cur
        cur = cur.substringBeforeLast('/', missingDelimiterValue = "")
    }
    for (path in segments.asReversed()) {
        mkdir(path)
    }
    return segments.toList()
}
