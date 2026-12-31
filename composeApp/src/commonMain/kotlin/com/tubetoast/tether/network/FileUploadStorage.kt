package com.tubetoast.tether.network

internal class FileUploadStorage(
    private val root: String,
    private val backend: UploadStorageBackend,
    private val selectedRoot: SelectedRoot? = null,
) : UploadStorage {
    data class SelectedRoot(
        val parent: String?,
    )

    override fun ensureRoot() {
        if (selectedRoot == null) {
            backend.ensureRoot()
        } else {
            if (!backend.pathExists(root)) {
                val parent = selectedRoot.parent
                require(parent != null && backend.realpath(parent) == parent) { "Selected save location has changed" }
                backend.mkdirIfAbsent(root)
            }
            require(backend.realpath(root) == root) { "Selected save location has changed" }
        }
    }

    override fun resolveDestination(relativePath: String): UploadHandle {
        ensureRoot()
        val rootReal = if (selectedRoot == null) backend.rootRealPath else root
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

    override fun openSink(handle: UploadHandle): UploadSink = backend.openSink(handle.destination)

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
