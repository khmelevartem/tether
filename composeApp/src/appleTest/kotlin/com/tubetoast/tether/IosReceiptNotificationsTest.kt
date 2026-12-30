package com.tubetoast.tether

import com.tubetoast.tether.transfer.OpenTarget
import com.tubetoast.tether.transfer.PerFileStatus
import com.tubetoast.tether.transfer.ReceiptNotification
import platform.UserNotifications.UNNotificationInterruptionLevel.UNNotificationInterruptionLevelPassive
import kotlin.test.Test
import kotlin.test.assertEquals

class IosReceiptNotificationsTest {
    private val file = PerFileStatus.Done("docs/report.txt", 10L, "/files/docs/report.txt")
    private val receipt = ReceiptNotification(
        id = "first",
        body = "Received 1 file from Desktop",
        target = OpenTarget.File("/files/docs/report.txt"),
        files = listOf(file),
    )

    @Test
    fun originalNotificationRetainsItsActionAcrossSubsequentTransfers() {
        val first = receipt.request()
        val second = receipt.copy(id = "second", target = OpenTarget.Folder("/other")).request()
        assertEquals("report.txt", first.content.title)
        assertEquals(receipt.body, first.content.body)
        assertEquals(receipt.target, first.receipt()?.target)
        assertEquals(OpenTarget.Folder("/other"), second.receipt()?.target)
    }

    @Test
    fun photosMoveUpdatesTheOriginalNotificationSilentlyAndRetainsMixedDetails() {
        val mixed = receipt.copy(
            target = OpenTarget.Details,
            files = listOf(file, PerFileStatus.Done("photo.jpg", 20L, inPhotos = true)),
            isUpdate = true,
        )
        val update = mixed.request()
        assertEquals(receipt.request().identifier, update.identifier)
        assertEquals("Tether", update.content.title)
        assertEquals(UNNotificationInterruptionLevelPassive, update.content.interruptionLevel)
        assertEquals(mixed, update.receipt())
    }

    @Test
    fun singlePhotoKeepsItsFilenameWhenTheNotificationOpensPhotos() {
        val update = receipt
            .copy(
                target = OpenTarget.Photos,
                files = listOf(PerFileStatus.Done("photo.jpg", 20L, inPhotos = true)),
                isUpdate = true,
            ).request()
        assertEquals("photo.jpg", update.content.title)
        assertEquals(OpenTarget.Photos, update.receipt()?.target)
    }
}
