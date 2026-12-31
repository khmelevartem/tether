package com.tubetoast.tether.presentation

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import com.arkivanov.decompose.DefaultComponentContext
import com.arkivanov.essenty.lifecycle.LifecycleRegistry
import com.arkivanov.essenty.lifecycle.destroy
import com.arkivanov.essenty.lifecycle.resume
import com.tubetoast.tether.peer.Peer
import com.tubetoast.tether.presentation.transfer.TransferDetailsComponent
import com.tubetoast.tether.protocol.Device
import com.tubetoast.tether.protocol.PeerIdentity
import com.tubetoast.tether.transfer.FailureReason
import com.tubetoast.tether.transfer.PeerTransferEngine
import com.tubetoast.tether.transfer.PeerTransferState
import com.tubetoast.tether.transfer.ReceiveEvent
import com.tubetoast.tether.ui.preview.PreviewSurface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class TransferDetailsAccessibilityTest {
    @Test
    fun `inbound details expose file outcomes and actions separately`() = runComposeUiTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val lifecycle = LifecycleRegistry()
        lateinit var engine: PeerTransferEngine
        try {
            val component = runOnIdle {
                lifecycle.resume()
                val context = DefaultComponentContext(lifecycle)
                val peer = Peer(PeerIdentity("alice"), Device(name = "Alice", host = "localhost", port = 1))
                val factory = fakePeerTransferComponentFactory(scope, onEngineCreated = { engine = it })
                TransferDetailsComponent(context, factory(context, lifecycle, peer) {}, onBack = {})
            }
            scope.launch {
                engine.handleInbound(ReceiveEvent.Started(3))
                engine.handleInbound(ReceiveEvent.FileCompleted("report.txt", "/downloads/report.txt", 12))
                engine.handleInbound(ReceiveEvent.Failed("missing.txt", FailureReason.ReceiverWriteFailed(500)))
            }
            setContent { PreviewSurface { TransferDetailsScreen(component) } }
            waitUntil(timeoutMillis = 5_000) {
                (component.state.value.transfer as? PeerTransferState.ActiveInbound)?.perFile?.size == 2
            }

            onNodeWithContentDescription("report.txt, 12 B, received").assertExists()
            onNodeWithContentDescription("missing.txt, not received.").assertExists()
            onNodeWithContentDescription("Open report.txt").assertHasClickAction()
            onNodeWithContentDescription("Open folder containing report.txt").assertHasClickAction()
            onNodeWithContentDescription("Cancel transfer from Alice").assertHasClickAction()
            onNodeWithText("1 of 3 received · 1 failed")
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        } finally {
            scope.cancel()
            runOnIdle { lifecycle.destroy() }
        }
    }
}
