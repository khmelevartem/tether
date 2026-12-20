package com.tubetoast.tether.transfer

fun interface SaveLocationPicker {
    /** Returns the persistent location, or null when the user cancels. */
    suspend fun pick(): String?

    suspend fun displayName(path: String): String = path
}
