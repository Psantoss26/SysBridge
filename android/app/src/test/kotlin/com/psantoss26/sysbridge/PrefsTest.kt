package com.psantoss26.sysbridge

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.psantoss26.sysbridge.core.ServerConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Varios PCs: migrar el formato de un solo PC, añadir, cambiar y olvidar sin tocar los demás. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PrefsTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private fun pc(id: String) = ServerConfig(id, "pc-$id", "usuario", 52525, "00".repeat(32), listOf("10.0.0.$id"))

    @Test
    fun migratesAndKeepsSeveralPcs() {
        val sp = ctx.getSharedPreferences("sysbridge", Context.MODE_PRIVATE)
        sp.edit().clear().putString("server", pc("1").toJson().toString()).commit()
        val prefs = Prefs(ctx)
        assertEquals(listOf("1"), prefs.servers.map { it.serverId }) // versión anterior migrada
        assertEquals("1", prefs.activeId)
        prefs.lastHost = "10.0.0.1"

        prefs.server = pc("2") // emparejar otro: se añade y pasa a ser el activo
        assertEquals(listOf("1", "2"), prefs.servers.map { it.serverId })
        assertEquals("2", prefs.activeId)
        assertNull(prefs.lastHost) // cada PC con la suya

        prefs.server = pc("2").copy(hosts = listOf("10.0.0.9")) // actualizar no duplica
        assertEquals(2, prefs.servers.size)
        assertEquals(listOf("10.0.0.9"), prefs.server!!.hosts)

        prefs.activeId = "1"
        assertEquals("10.0.0.1", prefs.lastHost)
        prefs.forget() // olvida el activo; queda el otro
        assertEquals(listOf("2"), prefs.servers.map { it.serverId })
        assertEquals("2", prefs.activeId)
        prefs.forget()
        assertEquals(emptyList<ServerConfig>(), prefs.servers)
        assertNull(prefs.server)
    }
}
