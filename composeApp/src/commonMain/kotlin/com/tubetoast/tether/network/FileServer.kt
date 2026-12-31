package com.tubetoast.tether.network

expect class FileServer {
    /** The bound port, or -1 while the server is stopped. */
    val port: Int
}
