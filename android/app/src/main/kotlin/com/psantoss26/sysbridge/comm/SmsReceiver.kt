package com.psantoss26.sysbridge.comm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import com.psantoss26.sysbridge.Link
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.launch

/** SMS nuevo: se avisa al PC para que el panel lo enseñe al momento (si «Mensajes en el PC» está activo). */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION || !Link.prefs.smsShare) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        val address = parts.firstOrNull()?.displayOriginatingAddress ?: return
        val body = parts.joinToString("") { it.displayMessageBody ?: "" }
        val pending = goAsync()
        Link.scope.launch {
            try {
                Link.event("sms_received", buildJsonObject {
                    put("thread_id", Sms.threadFor(context, address)); put("address", address)
                    Contacts.nameFor(context, address)?.let { put("name", it) }
                    put("body", body); put("date", System.currentTimeMillis())
                })
            } finally {
                pending.finish()
            }
        }
    }
}
