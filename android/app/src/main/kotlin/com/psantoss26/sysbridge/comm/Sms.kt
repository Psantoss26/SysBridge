package com.psantoss26.sysbridge.comm

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Telephony
import android.telephony.SmsManager

/** SMS del móvil: conversaciones, mensajes y enviar. Solo texto (los MMS quedan para más adelante). */
object Sms {
    data class Thread(val id: Long, val address: String, val name: String?, val snippet: String, val date: Long,
                      val unread: Int, val out: Boolean)

    data class Message(val id: Long, val address: String, val body: String, val date: Long, val out: Boolean, val read: Boolean)

    val PERMISSIONS = arrayOf(Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS)

    fun allowed(ctx: Context) = PERMISSIONS.all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun isOut(type: Int) = type != Telephony.Sms.MESSAGE_TYPE_INBOX

    /** Las [limit] conversaciones más recientes, con su último mensaje. */
    fun threads(ctx: Context, limit: Int): List<Thread> {
        val latest = LinkedHashMap<Long, Thread>()
        val unread = HashMap<Long, Int>()
        ctx.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms.THREAD_ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE,
                Telephony.Sms.TYPE, Telephony.Sms.READ),
            null, null, Telephony.Sms.DATE + " DESC",
        )?.use { c ->
            // Se recorren los mensajes de nuevo a viejo hasta tener las conversaciones pedidas (con un tope).
            var scanned = 0
            while (c.moveToNext() && scanned++ < 5_000) {
                val tid = c.getLong(0)
                if (c.getInt(5) == 0 && !isOut(c.getInt(4))) unread[tid] = (unread[tid] ?: 0) + 1
                if (tid in latest || latest.size >= limit) continue
                val address = c.getString(1) ?: ""
                latest[tid] = Thread(tid, address, null, c.getString(2) ?: "", c.getLong(3), 0, isOut(c.getInt(4)))
            }
        }
        return latest.values.map { it.copy(name = Contacts.nameFor(ctx, it.address), unread = unread[it.id] ?: 0) }
    }

    /** Mensajes de la conversación, de viejo a nuevo; [before] (ms) para pedir más antiguos. */
    fun messages(ctx: Context, threadId: Long, before: Long?, limit: Int): List<Message> {
        val sel = StringBuilder(Telephony.Sms.THREAD_ID + " = ?")
        val args = mutableListOf(threadId.toString())
        if (before != null) {
            sel.append(" AND " + Telephony.Sms.DATE + " < ?")
            args += before.toString()
        }
        val out = mutableListOf<Message>()
        ctx.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.READ),
            sel.toString(), args.toTypedArray(), Telephony.Sms.DATE + " DESC",
        )?.use { c ->
            while (c.moveToNext() && out.size < limit)
                out += Message(c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getLong(3), isOut(c.getInt(4)), c.getInt(5) != 0)
        }
        return out.reversed()
    }

    /** Manda un SMS (partido si es largo). El sistema lo guarda en «enviados» al no ser la app de SMS. */
    fun send(ctx: Context, address: String, body: String) {
        val sms = ctx.getSystemService(SmsManager::class.java)
        val parts = sms.divideMessage(body)
        if (parts.size > 1) sms.sendMultipartTextMessage(address, null, parts, null, null)
        else sms.sendTextMessage(address, null, body, null, null)
    }

    /** Id de la conversación con ese número (la crea si hace falta, como hace el sistema al recibir). */
    fun threadFor(ctx: Context, address: String): Long =
        runCatching { Telephony.Threads.getOrCreateThreadId(ctx, address) }.getOrDefault(0L)
}
