package com.tubetoast.tether.transfer

internal class FakeSaveLocationPicker(
    var choose: suspend () -> String? = { null },
    private val label: (String) -> String = { it },
) : SaveLocationPicker {
    var calls = 0
        private set

    override suspend fun pick(): String? {
        calls++
        return choose()
    }

    override suspend fun displayName(path: String) = label(path)
}
