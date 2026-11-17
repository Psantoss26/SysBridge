package com.psantoss26.sysbridge.comm

import android.content.Context
import android.util.Log
import com.psantoss26.sysbridge.Link
import com.psantoss26.sysbridge.core.Session
import com.psantoss26.sysbridge.core.int
import com.psantoss26.sysbridge.core.long
import com.psantoss26.sysbridge.core.obj
import com.psantoss26.sysbridge.core.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Peticiones del PC (`rpc`): SMS y contactos. El PC ya comprobó sus permisos; aquí se aplican los
 * interruptores del móvil (apagados de serie) y los permisos de Android.
 */
object Rpc {
    private const val TAG = "SysBridge"
    private class Failure(val code: String) : Exception(code)

    /** Ids ya atendidos: un `sms_send` repetido no manda el SMS dos veces. */
    private val done = object : LinkedHashMap<String, JsonObject>(64, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JsonObject>?) = size > 32
    }

    suspend fun handle(ctx: Context, session: Session, msg: JsonObject) {
        val id = msg.str("id") ?: return
        val again = synchronized(done) { done[id] }
        val reply = again ?: withContext(Dispatchers.IO) {
            try {
                val data = call(ctx, msg.str("method") ?: "", msg.obj("params") ?: JsonObject(emptyMap()))
                buildJsonObject { put("type", "rpc_result"); put("id", id); put("ok", true); put("data", data) }
            } catch (e: Failure) {
                error(id, e.code)
            } catch (e: PhoneFiles.Failure) {
                error(id, e.code)
            } catch (e: SecurityException) {
                error(id, "no_permission")
            } catch (e: Exception) {
                Log.w(TAG, "rpc ${msg.str("method")} falló", e)
                error(id, "failed")
            }
        }
        synchronized(done) { done[id] = reply }
        runCatching { session.send(reply) }
    }

    private fun error(id: String, code: String) = buildJsonObject {
        put("type", "rpc_result"); put("id", id); put("ok", false); put("error", code)
    }

    private fun call(ctx: Context, method: String, p: JsonObject): JsonObject = when (method) {
        "sms_threads" -> {
            needSms(ctx)
            val threads = Sms.threads(ctx, (p.int("limit") ?: 50).coerceIn(1, 100))
            buildJsonObject {
                putJsonArray("threads") {
                    threads.forEach { t ->
                        add(buildJsonObject {
                            put("thread_id", t.id); put("address", t.address); t.name?.let { put("name", it) }
                            put("snippet", t.snippet.take(200)); put("date", t.date); put("unread", t.unread); put("out", t.out)
                        })
                    }
                }
            }
        }
        "sms_messages" -> {
            needSms(ctx)
            val tid = p.long("thread_id") ?: throw Failure("bad_args")
            val list = Sms.messages(ctx, tid, p.long("before"), (p.int("limit") ?: 50).coerceIn(1, 200))
            buildJsonObject {
                putJsonArray("messages") {
                    list.forEach { m ->
                        add(buildJsonObject {
                            put("id", m.id); put("address", m.address); put("body", m.body); put("date", m.date)
                            put("out", m.out); put("read", m.read)
                        })
                    }
                }
            }
        }
        "sms_send" -> {
            needSms(ctx)
            val address = p.str("address")?.takeIf { it.isNotBlank() } ?: throw Failure("bad_args")
            val body = p.str("body")?.takeIf { it.isNotEmpty() } ?: throw Failure("bad_args")
            Sms.send(ctx, address, body)
            com.psantoss26.sysbridge.History.add(com.psantoss26.sysbridge.History.Kind.SMS_OUT, com.psantoss26.sysbridge.R.string.hist_sms_out, address)
            JsonObject(emptyMap())
        }
        "fs_list" -> {
            needFiles()
            buildJsonObject {
                putJsonArray("entries") {
                    PhoneFiles.list(p.str("path") ?: "").forEach { e ->
                        add(buildJsonObject {
                            put("name", e.name); put("dir", e.dir); put("size", e.size); put("mtime", e.mtime)
                            e.mime?.let { put("mime", it) }
                        })
                    }
                }
            }
        }
        "fs_thumb" -> {
            needFiles()
            buildJsonObject { put("jpeg", PhoneFiles.thumb(p.str("path") ?: throw Failure("bad_args"))) }
        }
        "fs_get" -> {
            needFiles()
            PhoneFiles.get(ctx, p.str("path") ?: throw Failure("bad_args"))
            JsonObject(emptyMap())
        }
        "fs_rename" -> {
            needFiles()
            val old = p.str("path") ?: throw Failure("bad_args")
            val path = PhoneFiles.rename(old, p.str("name") ?: throw Failure("bad_args"))
            com.psantoss26.sysbridge.History.add(com.psantoss26.sysbridge.History.Kind.FS_CHANGE, com.psantoss26.sysbridge.R.string.hist_renamed, old, path)
            buildJsonObject { put("path", path) }
        }
        "fs_delete" -> {
            needFiles()
            val path = p.str("path") ?: throw Failure("bad_args")
            PhoneFiles.delete(path)
            com.psantoss26.sysbridge.History.add(com.psantoss26.sysbridge.History.Kind.FS_CHANGE, com.psantoss26.sysbridge.R.string.hist_deleted, path)
            JsonObject(emptyMap())
        }
        "gallery_recent" -> {
            needGallery(ctx)
            val items = Gallery.recent(ctx, (p.int("limit") ?: 30).coerceIn(1, 60), p.long("before"))
            buildJsonObject {
                putJsonArray("items") {
                    items.forEach { i ->
                        add(buildJsonObject {
                            put("id", i.id); put("name", i.name); put("date", i.date); put("mime", i.mime)
                            put("size", i.size); put("video", i.video); i.thumb?.let { put("thumb", it) }
                        })
                    }
                }
            }
        }
        "gallery_get" -> {
            needGallery(ctx)
            Gallery.get(ctx, p.long("id") ?: throw Failure("bad_args"))
            JsonObject(emptyMap())
        }
        "contacts_search" -> {
            if (!Link.prefs.contactsShare) throw Failure("disabled")
            if (!Contacts.allowed(ctx)) throw Failure("no_permission")
            val q = p.str("query")?.takeIf { it.isNotBlank() } ?: throw Failure("bad_args")
            buildJsonObject {
                putJsonArray("contacts") {
                    Contacts.search(ctx, q).forEach { c ->
                        add(buildJsonObject {
                            put("name", c.name)
                            putJsonArray("numbers") { c.numbers.forEach { add(JsonPrimitive(it)) } }
                        })
                    }
                }
            }
        }
        else -> throw Failure("unsupported")
    }

    private fun needFiles() {
        if (!Link.prefs.filesShare) throw Failure("disabled")
        if (!PhoneFiles.allowed()) throw Failure("no_permission")
    }

    private fun needGallery(ctx: Context) {
        if (!Link.prefs.galleryShare) throw Failure("disabled")
        if (!Gallery.allowed(ctx)) throw Failure("no_permission")
    }

    private fun needSms(ctx: Context) {
        if (!Link.prefs.smsShare) throw Failure("disabled")
        if (!Sms.allowed(ctx)) throw Failure("no_permission")
    }
}
