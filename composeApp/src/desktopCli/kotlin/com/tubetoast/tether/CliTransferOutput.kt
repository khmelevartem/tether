package com.tubetoast.tether

import com.tubetoast.tether.protocol.PeerIdentity
import com.tubetoast.tether.transfer.InboundUpdate
import com.tubetoast.tether.transfer.PartialOutcome
import com.tubetoast.tether.transfer.PeerTransferState
import com.tubetoast.tether.transfer.ReceiveEvent
import java.io.PrintStream

class CliTransferOutput(
    private val nameFor: (String) -> String?,
    private val out: PrintStream,
) {
    private val senders = mutableMapOf<PeerIdentity, String>()
    private var progressOpen = false

    fun senderName(peer: PeerIdentity): String = senders[peer] ?: nameFor(peer.id) ?: peer.id

    @Synchronized
    fun progress(text: String) {
        if (text == "\n" && !progressOpen) return
        out.print(text)
        out.flush()
        progressOpen = text != "\n"
    }

    @Synchronized
    fun line(text: String) {
        val safe = text.replace(controls, "?")
        out.println(if (progressOpen) "\n$safe" else safe)
        progressOpen = false
    }

    fun receive(update: InboundUpdate) {
        val (peer, event, state) = update
        if (event is ReceiveEvent.Started) {
            senders[peer] = nameFor(peer.id) ?: peer.id
        }
        val sender = senders[peer] ?: return
        val status = when (event) {
            is ReceiveEvent.Started -> "start — ${event.totalFiles} from $sender"
            is ReceiveEvent.FileCompleted -> "${event.name}  done from $sender"
            is ReceiveEvent.Failed -> "${event.file}  failed from $sender — ${event.reason}"
            ReceiveEvent.ConnectionLost -> "reconnecting to $sender"
            is ReceiveEvent.BatchCompleted, ReceiveEvent.ReceiverCancelled -> {
                senders.remove(peer)
                if (state !is PeerTransferState.Received) return
                val result = when (state.partialReason) {
                    null -> "done"
                    PartialOutcome.SenderCancelled, PartialOutcome.ReceiverCancelled -> "cancelled"
                    else -> "partial"
                }
                "$result — ${state.received}/${state.total} received from $sender"
            }
            ReceiveEvent.TimedOut, ReceiveEvent.ReceiverSuspended -> {
                senders.remove(peer)
                if (state !is PeerTransferState.Error) return
                "error — ${state.reason}, ${state.sent} received from $sender"
            }
            is ReceiveEvent.Progress, is ReceiveEvent.MovedToPhotos -> return
        }
        line("[receive] $status")
    }
}

private val controls = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]")
