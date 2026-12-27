package com.tubetoast.tether.network

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.Service
import android.content.Intent
import android.os.Looper
import androidx.lifecycle.lifecycleScope
import com.tubetoast.tether.TetherApp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowService
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Implements(Service::class, callThroughByDefault = true)
class ShadowServiceThrowingOnStartForeground : ShadowService() {
    @Implementation
    override fun startForeground(
        id: Int,
        notification: Notification,
        foregroundServiceType: Int,
    ): Unit = throw ForegroundServiceStartNotAllowedException("quota exhausted (test shadow)")
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TetherApp::class)
class TetherForegroundServiceTest {
    private suspend fun ServiceController<TetherForegroundService>.destroyAndAwaitBackend() {
        val scope = get().lifecycleScope.coroutineContext.job
        destroy()
        shadowOf(Looper.getMainLooper()).idle()
        scope.join()
    }

    @Test
    fun `onBind returns non-null binder so bindService check works`() = runTest {
        val controller = Robolectric.buildService(TetherForegroundService::class.java).create()
        val binder = controller.get().onBind(Intent())
        assertNotNull(binder)
        assertTrue(binder is TetherForegroundService.LocalBinder)
        controller.destroyAndAwaitBackend()
    }

    @Test
    fun `onStartCommand without stop action returns START_STICKY`() = runTest {
        val controller = Robolectric.buildService(TetherForegroundService::class.java).create()
        val result = controller.get().onStartCommand(Intent(), 0, 0)
        assertEquals(Service.START_STICKY, result)
        controller.destroyAndAwaitBackend()
    }

    @Test
    fun `onStartCommand with ACTION_STOP returns START_NOT_STICKY and stops service`() = runTest {
        val controller = Robolectric.buildService(TetherForegroundService::class.java).create()
        val stopIntent = Intent().apply { action = ACTION_STOP }
        val result = controller.get().onStartCommand(stopIntent, 0, 1)
        assertEquals(Service.START_NOT_STICKY, result)
        controller.destroyAndAwaitBackend()
    }

    @Test
    fun `immediate destruction finishes startup and leaves the server stopped`() = runTest {
        val controller = Robolectric.buildService(TetherForegroundService::class.java).create()
        val service = controller.get()
        val lifecycle = service.lifecycleScope.coroutineContext.job
        val server = (service.application as TetherApp).container.fileServer
        controller.destroyAndAwaitBackend()
        assertTrue(lifecycle.isCompleted)
        assertEquals(-1, server.port)
    }

    @Test
    fun `a service can restart before the previous backend finishes shutting down`() = runTest {
        val first = Robolectric.buildService(TetherForegroundService::class.java).create()
        val previous = first
            .get()
            .lifecycleScope.coroutineContext.job
        val server = (first.get().application as TetherApp).container.fileServer
        first.destroy()
        val replacement = Robolectric.buildService(TetherForegroundService::class.java).create()
        val result = replacement.get().onStartCommand(Intent(), 0, 1)
        replacement.destroyAndAwaitBackend()
        previous.join()
        assertEquals(Service.START_STICKY, result)
        assertEquals(-1, server.port)
    }

    @Test
    @Config(sdk = [35], shadows = [ShadowServiceThrowingOnStartForeground::class])
    fun `onCreate stops self without launching servers when FGS quota is exhausted`() = runTest {
        val controller = Robolectric.buildService(TetherForegroundService::class.java).create()
        val service = controller.get()
        val shadow = Shadow.extract<ShadowService>(service)
        assertTrue(shadow.isStoppedBySelf, "stopSelf() must be called when quota is exhausted")
        controller.destroyAndAwaitBackend()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `onDestroy releases tracker locks while a transfer is still active`() =
        runTest(UnconfinedTestDispatcher()) {
            val controller = Robolectric.buildService(TetherForegroundService::class.java).create()
            val tracker = (controller.get().application as TetherApp).container.transferActivityTracker
            val barrier = CompletableDeferred<Unit>()
            val transfer = async { tracker.withActiveTransfer { barrier.await() } }
            val heldBeforeDestroy = ShadowPowerManager.getLatestWakeLock()?.isHeld == true
            controller.destroyAndAwaitBackend()
            val heldAfterDestroy = ShadowPowerManager.getLatestWakeLock()?.isHeld == true
            barrier.complete(Unit)
            transfer.await()
            assertTrue(heldBeforeDestroy, "wake lock should be held during active transfer")
            assertFalse(heldAfterDestroy, "onDestroy must release locks via tracker.releaseAll()")
        }
}
