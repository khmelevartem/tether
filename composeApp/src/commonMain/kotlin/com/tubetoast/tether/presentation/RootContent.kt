package com.tubetoast.tether.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeContent
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.Dialog
import com.arkivanov.decompose.extensions.compose.stack.Children
import com.arkivanov.decompose.extensions.compose.subscribeAsState
import com.arkivanov.decompose.router.stack.ChildStack
import com.tubetoast.tether.presentation.dialogs.ReceiptDialogContent
import com.tubetoast.tether.presentation.settings.SettingsScreen
import com.tubetoast.tether.presentation.transfer.OpenAction
import com.tubetoast.tether.ui.theme.TetherTheme

@Composable
fun RootScreen(component: RootComponent, modifier: Modifier = Modifier) {
    val stack by component.stack.subscribeAsState()
    val state by component.state.subscribeAsState()
    RootContent(
        stack = stack,
        isDragActive = state.dragActive,
        receipt = state.receipt,
        onDismiss = component::dismissReceipt,
        onOpen = component::openReceivedFile,
        modifier = modifier,
    )
}

@Composable
internal fun RootContent(
    stack: ChildStack<*, RootComponent.Child>,
    isDragActive: Boolean,
    receipt: ReceiptDialogState?,
    onDismiss: () -> Unit,
    onOpen: (String, OpenAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    TetherTheme {
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(TetherTheme.colors.surface)
                .windowInsetsPadding(WindowInsets.safeContent.only(WindowInsetsSides.Vertical)),
        ) {
            Children(stack = stack) { child ->
                when (val instance = child.instance) {
                    is RootComponent.Child.PeerListChild ->
                        PeerListScreen(instance.component)
                    is RootComponent.Child.TransferDetailsChild ->
                        TransferDetailsScreen(instance.component)
                    is RootComponent.Child.SettingsChild ->
                        SettingsScreen(instance.component)
                }
            }

            if (isDragActive) DragOverlay(Modifier.fillMaxSize())
            if (receipt != null) {
                Dialog(onDismissRequest = onDismiss) {
                    ReceiptDialogContent(receipt, onDismiss, onOpen)
                }
            }
        }
    }
}
