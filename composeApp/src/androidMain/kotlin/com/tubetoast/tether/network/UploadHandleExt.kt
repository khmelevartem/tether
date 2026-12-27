package com.tubetoast.tether.network

import android.net.Uri
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.OutputStream

internal suspend fun UploadHandle.writeContentUri(
    body: ByteReadChannel,
    onProgress: OnWrite,
    openOutput: (Uri) -> OutputStream?,
): Long = withContext(Dispatchers.IO) {
    val stream = openOutput(Uri.parse(destination)) ?: error("Cannot open upload destination")
    stream.use { output ->
        streamUploadBody(body, onProgress) { buffer, length -> output.write(buffer, 0, length) }
    }
}
