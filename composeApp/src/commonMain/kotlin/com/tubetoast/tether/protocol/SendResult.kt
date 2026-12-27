package com.tubetoast.tether.protocol

import kotlinx.serialization.Serializable

@Serializable
sealed class SendResult {
    @Serializable
    data class Success(
        val savedPath: String,
    ) : SendResult()

    @Serializable
    data object ReceiverCancelled : SendResult()

    @Serializable
    data class Failure(
        val reason: String,
        val kind: Kind = Kind.Rejected,
    ) : SendResult() {
        enum class Kind { Rejected, Interrupted, Unreadable }
    }
}
