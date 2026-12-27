package dev.homeagent.app.device

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import dev.homeagent.core.messaging.Channel
import dev.homeagent.core.messaging.MessageSender
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.channels.Channel as Results
import kotlinx.coroutines.withTimeoutOrNull

/** Sends through the phone's SIM. Only OutboundMessenger, which checks the allowlist, calls this. */
class AndroidSmsSender(private val context: Context) : MessageSender {
    override val channel = Channel.SMS

    override suspend fun send(address: String, text: String) {
        check(context.checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED) {
            "The SMS permission is missing"
        }
        check(context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_MESSAGING)) { "This phone can't send SMS" }
        val manager = context.getSystemService(SmsManager::class.java)
        val parts = manager.divideMessage(text)
        val action = "${context.packageName}.SMS_SENT.${UUID.randomUUID()}"
        val results = Results<Int>(Results.UNLIMITED)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                results.trySend(resultCode)
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            val callbacks = parts.indices.map { index ->
                PendingIntent.getBroadcast(
                    context,
                    index,
                    Intent(action).setPackage(context.packageName),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
                )
            }
            manager.sendMultipartTextMessage(address, null, parts, ArrayList(callbacks), null)
            val codes = withTimeoutOrNull(60_000) { List(parts.size) { results.receive() } }
                // Not an IOException on purpose: a retry could send the message twice.
                ?: throw IllegalStateException("The network didn't confirm the SMS. It may still arrive.")
            val failure = codes.firstOrNull { it != Activity.RESULT_OK } ?: return
            val nothingSent = codes.none { it == Activity.RESULT_OK }
            val temporary = failure == SmsManager.RESULT_ERROR_NO_SERVICE || failure == SmsManager.RESULT_ERROR_RADIO_OFF
            if (nothingSent && temporary) throw IOException("No mobile network")
            throw IllegalStateException("The SMS wasn't sent (code $failure)")
        } finally {
            context.unregisterReceiver(receiver)
        }
    }
}
