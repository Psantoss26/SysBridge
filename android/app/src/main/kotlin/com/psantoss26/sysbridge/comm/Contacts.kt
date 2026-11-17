package com.psantoss26.sysbridge.comm

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract

/** Contactos del móvil, solo lectura, para nombrar conversaciones y buscar a quién escribir. */
object Contacts {
    data class Contact(val name: String, val numbers: List<String>)

    fun allowed(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    private val names = HashMap<String, String?>()

    /** Nombre del contacto con ese número, o `null` (sin permiso, o no está). Con caché. */
    fun nameFor(ctx: Context, number: String): String? {
        if (!allowed(ctx) || number.isBlank()) return null
        synchronized(names) { if (names.containsKey(number)) return names[number] }
        val name = runCatching {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
            ctx.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
        synchronized(names) {
            if (names.size > 500) names.clear()
            names[number] = name
        }
        return name
    }

    /** Hasta [limit] contactos con teléfono cuyo nombre o número contiene [query]. */
    fun search(ctx: Context, query: String, limit: Int = 20): List<Contact> {
        val uri = Uri.withAppendedPath(ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI, Uri.encode(query))
        val byName = LinkedHashMap<String, MutableList<String>>()
        ctx.contentResolver.query(
            uri,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            null, null, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC",
        )?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0) ?: continue
                val number = c.getString(1) ?: continue
                val list = byName.getOrPut(name) { mutableListOf() }
                if (list.none { it.filter(Char::isDigit) == number.filter(Char::isDigit) }) list += number
                if (byName.size > limit) break
            }
        }
        return byName.entries.take(limit).map { Contact(it.key, it.value) }
    }
}
