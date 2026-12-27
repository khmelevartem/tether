package com.tubetoast.tether.network

import android.net.Uri
import java.io.OutputStream

internal fun UploadHandle.openContentUri(openOutput: (Uri) -> OutputStream?): UploadSink {
    val stream = openOutput(Uri.parse(destination)) ?: error("Cannot open upload destination")
    return UploadSink({ buffer, length -> stream.write(buffer, 0, length) }, stream::close)
}
