package com.psantoss26.sysbridge

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.long
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * «Actividad»: lo que el PC ha hecho con este móvil (archivos, SMS, pantalla, cámara, borrados,
 * desbloqueos…), para que siempre se pueda saber. Las últimas 200, solo en el móvil.
 */
@android.annotation.SuppressLint("StaticFieldLeak") // es el contexto de la aplicación
object History {
    enum class Kind { FILE_IN, FILE_OUT, LINK_IN, SMS_OUT, FS_CHANGE, SCREEN, CAMERA, UNLOCK }

    data class Entry(val time: Long, val kind: Kind, val text: String)

    private const val MAX = 200
    private lateinit var ctx: Context
    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries

    fun init(c: Context) {
        ctx = c.applicationContext
        _entries.value = runCatching {
            Json.parseToJsonElement(sp().getString("entries", "[]")!!).jsonArray.mapNotNull { e ->
                val o = e as? JsonObject ?: return@mapNotNull null
                val kind = runCatching { Kind.valueOf(o["kind"]!!.jsonPrimitive.content) }.getOrNull() ?: return@mapNotNull null
                Entry(o["time"]!!.jsonPrimitive.long, kind, o["text"]!!.jsonPrimitive.content)
            }
        }.getOrDefault(emptyList())
    }

    private fun sp() = ctx.getSharedPreferences("history", Context.MODE_PRIVATE)

    /** Apunta algo, con el texto de [res] en el idioma del móvil. */
    fun add(kind: Kind, res: Int, vararg args: Any) {
        if (!::ctx.isInitialized) return
        val e = Entry(System.currentTimeMillis(), kind, ctx.getString(res, *args))
        synchronized(this) {
            _entries.value = (listOf(e) + _entries.value).take(MAX)
            save()
        }
    }

    fun clear() = synchronized(this) {
        _entries.value = emptyList()
        save()
    }

    private fun save() {
        val arr = JsonArray(_entries.value.map { e ->
            buildJsonObject { put("time", e.time); put("kind", e.kind.name); put("text", e.text) }
        })
        sp().edit().putString("entries", arr.toString()).apply()
    }
}
