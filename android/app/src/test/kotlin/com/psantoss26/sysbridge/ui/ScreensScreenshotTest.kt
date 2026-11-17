package com.psantoss26.sysbridge.ui

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import com.psantoss26.sysbridge.Link
import com.psantoss26.sysbridge.LinkState
import com.psantoss26.sysbridge.core.ServerConfig
import com.psantoss26.sysbridge.ui.control.ControlScreen
import com.psantoss26.sysbridge.ui.files.FilesScreen
import com.psantoss26.sysbridge.ui.pc.PcScreen
import com.psantoss26.sysbridge.ui.settings.SettingsScreen
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Capturas de las pantallas principales con datos reales de métricas, en claro y en oscuro.
 * Generar: ./gradlew :app:recordRoborazziDebug (quedan en app/build/outputs/roborazzi/).
 * Comprobar que no cambian: ./gradlew :app:verifyRoborazziDebug.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class ScreensScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    private val sample: JsonObject =
        Json.parseToJsonElement(javaClass.getResource("/metrics-sample.json")!!.readText()).jsonObject
    private val metrics get() = sample["metrics"]!!.jsonObject
    private val connected get() = LinkState.Connected(
        host = "192.168.1.20",
        info = sample["static"]!!.jsonObject,
        unlockEnabled = true,
        capabilities = setOf("metrics", "commands", "share", "files", "notifications", "unlock"),
        permissions = mapOf("power" to true, "media" to true, "share" to true, "find" to true, "files" to true),
    )

    @Before
    fun pairedPc() {
        Link.prefs.server = ServerConfig("id", "escritorio", "usuario", 52525, "00".repeat(32), listOf("192.168.1.20"))
    }

    private fun shoot(name: String, dark: Boolean = false, content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.setContent { SysBridgeTheme(darkTheme = dark, dynamic = false) { content() } }
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }

    @Test fun pc() = shoot("pc") { PcScreen(connected, metrics) {} }

    @Test fun pcDark() = shoot("pc-dark", dark = true) { PcScreen(connected, metrics) {} }

    @Test fun pcOffline() = shoot("pc-offline") {
        PcScreen(LinkState.Connecting("Sin respuesta en 192.168.1.20", reconnecting = true), null) {}
    }

    @Test fun control() = shoot("control") { ControlScreen(connected) }

    @Test fun controlDark() = shoot("control-dark", dark = true) { ControlScreen(connected) }

    @Test fun files() = shoot("files") { FilesScreen(connected) }

    @Test fun settings() = shoot("settings") { SettingsScreen(connected) }

    @Test fun settingsDark() = shoot("settings-dark", dark = true) { SettingsScreen(connected) }

    @Test fun pair() = shoot("pair") { PairScreen(null, onLinkUsed = {}) }

    @Test
    @Config(qualifiers = "es-w411dp-h1600dp-xxhdpi")
    fun controlFull() = shoot("control-completo") { ControlScreen(connected) }

    @Test
    @Config(qualifiers = "es-w411dp-h891dp-xxhdpi")
    fun mediaCard() = shoot("multimedia") {
        com.psantoss26.sysbridge.ui.control.MediaCard(
            com.psantoss26.sysbridge.core.MediaState(
                players = listOf("spotify" to "Spotify", "firefox" to "Firefox"), player = "spotify",
                title = "Entre dos aguas", artist = "Paco de Lucía", album = "", art = null,
                length = 360_000_000, position = 95_000_000, playing = true, canSeek = true, canNext = true, canPrev = true,
                receivedAtMs = android.os.SystemClock.elapsedRealtime(),
            ),
            enabled = true,
        ) { _, _, _ -> }
    }

    @Test
    @Config(qualifiers = "es-w411dp-h891dp-xxhdpi")
    fun touchpad() = shoot("touchpad") { com.psantoss26.sysbridge.ui.control.TouchpadScreen {} }

    @Test
    @Config(qualifiers = "es-w411dp-h891dp-xxhdpi")
    fun presenter() = shoot("presentacion") { com.psantoss26.sysbridge.ui.control.PresenterScreen {} }

    @Test
    @Config(qualifiers = "es-w411dp-h891dp-xxhdpi")
    fun pcOfflineWake() {
        Link.prefs.wol = listOf(com.psantoss26.sysbridge.core.WakeOnLan.Target("02:00:00:00:00:01", "192.168.1.255"))
        shoot("pc-encender") { PcScreen(LinkState.Connecting("Sin respuesta", reconnecting = false), null) {} }
    }

    /** Dos PCs emparejados y algo de actividad. */
    @Test
    @Config(qualifiers = "es-w411dp-h1100dp-xxhdpi")
    fun settingsTwoPcs() {
        Link.prefs.server = ServerConfig("id2", "portátil", "usuario", 52525, "11".repeat(32), listOf("192.168.1.30"))
        Link.prefs.server = ServerConfig("id", "escritorio", "usuario", 52525, "00".repeat(32), listOf("192.168.1.20"))
        com.psantoss26.sysbridge.History.add(com.psantoss26.sysbridge.History.Kind.FILE_IN, com.psantoss26.sysbridge.R.string.hist_file_in, "informe.pdf")
        com.psantoss26.sysbridge.History.add(com.psantoss26.sysbridge.History.Kind.SCREEN, com.psantoss26.sysbridge.R.string.hist_screen, "escritorio")
        com.psantoss26.sysbridge.History.add(com.psantoss26.sysbridge.History.Kind.SMS_OUT, com.psantoss26.sysbridge.R.string.hist_sms_out, "+34 600 111 222")
        shoot("ajustes-dos-pcs") { SettingsScreen(connected) }
    }

    /** Ajustes enteros (pantalla alta), con «Pantalla en el PC» encendido. */
    @Test
    @Config(qualifiers = "es-w411dp-h2000dp-xxhdpi")
    fun settingsScreenSharing() {
        Link.prefs.screenShare = true
        Link.prefs.screenControl = true
        shoot("settings-pantalla") { SettingsScreen(connected) }
    }

    /** El idioma por defecto de la app es el español; el inglés va en values-en. */
    @Test
    @Config(qualifiers = "es-w411dp-h891dp-xxhdpi")
    fun controlSpanish() = shoot("control-es") { ControlScreen(connected) }

    /** Móvil pequeño (320 dp): nada se parte a mitad de palabra. */
    @Test
    @Config(qualifiers = "es-w320dp-h640dp-xhdpi")
    fun controlSmall() = shoot("control-es-small") { ControlScreen(connected) }
}
