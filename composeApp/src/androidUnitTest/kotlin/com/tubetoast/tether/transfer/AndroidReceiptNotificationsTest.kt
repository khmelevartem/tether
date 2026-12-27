package com.tubetoast.tether.transfer

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import com.tubetoast.tether.TetherApp
import kotlinx.serialization.json.Json
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TetherApp::class)
class AndroidReceiptNotificationsTest {
    private val app = RuntimeEnvironment.getApplication() as TetherApp
    private val manager = app.getSystemService(NotificationManager::class.java)!!
    private val post = app.container.postReceipt
    private val receipt = ReceiptNotification(
        id = "first",
        body = "Received 1 file from Alice",
        target = OpenTarget.File("content://media/external/downloads/1"),
        files = listOf(PerFileStatus.Done("docs/report.pdf", 1)),
    )

    @Test
    fun `denied notifications leave no system receipt`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        post(receipt)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun `a single saved file shows its filename alongside a partial receipt`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val partial = receipt.copy(body = "Received 1 file from Alice — sender cancelled.")
        post(partial)
        val extras = manager.activeNotifications
            .single()
            .notification.extras
        assertEquals("report.pdf", extras.getString(Notification.EXTRA_TITLE))
        assertEquals(partial.body, extras.getString(Notification.EXTRA_TEXT))
        assertEquals(partial.body, extras.getString(Notification.EXTRA_BIG_TEXT))
    }

    @Test
    fun `two receipts retain distinct immutable private tap intents independent of batch size`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val second = receipt.copy(
            id = "second",
            body = "Received 5000 files from Bob",
            target = OpenTarget.Folder("content://documents/tree/root"),
            files = List(5000) { PerFileStatus.Done("b$it", 1) },
        )
        post(receipt)
        post(second)
        val active = manager.activeNotifications.associateBy { it.tag }
        assertEquals(2, active.size)
        for ((original, title) in listOf(receipt to "report.pdf", second to "Tether")) {
            val notification = active.getValue(original.id).notification
            assertEquals(title, notification.extras.getString(Notification.EXTRA_TITLE))
            assertEquals(original.body, notification.extras.getString(Notification.EXTRA_TEXT))
            assertTrue(notification.contentIntent.isImmutable)
            val intent = shadowOf(notification.contentIntent).savedIntent
            assertEquals(ComponentName(app, ReceiptActivity::class.java), intent.component)
            assertFalse(app.packageManager.getActivityInfo(intent.component!!, 0).exported)
            val payload = Json.decodeFromString<ReceiptNotification>(intent.getStringExtra(EXTRA_RECEIPT)!!)
            assertEquals(original.copy(files = emptyList()), payload)
        }
    }
}
