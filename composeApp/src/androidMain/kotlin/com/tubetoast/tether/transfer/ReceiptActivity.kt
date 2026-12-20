package com.tubetoast.tether.transfer

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.tubetoast.tether.MainActivity
import com.tubetoast.tether.di.AppContainerProvider
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import ru.pocketbyte.kydra.log.KydraLog
import ru.pocketbyte.kydra.log.info
import ru.pocketbyte.kydra.log.warn
import ru.pocketbyte.kydra.log.wrapper.withTag

private val log = KydraLog.withTag(default = "ReceiptActivity")

// Only an immutable notification tap may supply the URI that Tether grants to an external viewer.
class ReceiptActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val receipt = try {
            Json.decodeFromString<ReceiptNotification>(requireNotNull(intent.getStringExtra(EXTRA_RECEIPT)))
        } catch (e: Exception) {
            log.warn { "Invalid receipt notification — ${e.message}" }
            finish()
            return
        }
        val notifications = (application as AppContainerProvider).container.receiptNotifications
        lifecycleScope.launch {
            log.info { "Opening receipt notification" }
            notifications.open(receipt).join()
            if (notifications.prompt.value
                    ?.notification
                    ?.id == receipt.id
            ) {
                startActivity(Intent(this@ReceiptActivity, MainActivity::class.java))
            }
            finish()
        }
    }
}
