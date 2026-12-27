package com.tubetoast.tether.transfer

import io.ktor.utils.io.jvm.javaio.toByteReadChannel
import java.io.IOException
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.exists

class JvmPathFileSource(
    private val path: Path,
    relativePath: String = path.fileName.toString(),
) : FileSource {
    override val name: String = path.fileName.toString()
    override val relativePath: String = relativePath
    private val original = if (path.exists()) Files.readAttributes(path, BasicFileAttributes::class.java) else null
    override val sizeBytes: Long? = original?.size()

    private var openStream: InputStream? = null

    override suspend fun openReadChannel(offset: Long) = try {
        close()
        if (offset > 0) {
            val current = Files.readAttributes(path, BasicFileAttributes::class.java)
            if (original == null ||
                current.size() != original.size() ||
                current.lastModifiedTime() != original.lastModifiedTime() ||
                current.fileKey() != original.fileKey()
            ) {
                throw UnreadableSourceException(name)
            }
        }
        val channel = FileChannel.open(path)
        val stream = Channels.newInputStream(channel)
        openStream = stream
        channel.position(offset)
        stream.toByteReadChannel()
    } catch (e: IOException) {
        throw UnreadableSourceException(name, e)
    }

    override fun close() {
        openStream?.close()
        openStream = null
    }
}
