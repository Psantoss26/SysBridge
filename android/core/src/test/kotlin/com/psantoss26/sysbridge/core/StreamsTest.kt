package com.psantoss26.sysbridge.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StreamCommandTest {
    private fun parse(s: String) = StreamCommand.parse(Json.parseToJsonElement(s).jsonObject)

    @Test
    fun parsesInput() {
        assertEquals(StreamCommand.Pointer("down", 0.5f, 1f), parse("""{"type":"input","kind":"down","x":0.5,"y":1}"""))
        assertEquals(StreamCommand.Scroll(0.1f, 0.2f, 0f, -0.3f), parse("""{"type":"input","kind":"scroll","x":0.1,"y":0.2,"dy":-0.3}"""))
        assertEquals(StreamCommand.Key("back"), parse("""{"type":"input","kind":"key","key":"back"}"""))
        assertEquals(StreamCommand.Text("hola ñ"), parse("""{"type":"input","kind":"text","text":"hola ñ"}"""))
        assertEquals(StreamCommand.Keyframe, parse("""{"type":"keyframe"}"""))
        assertEquals(StreamCommand.Bitrate(2_000_000), parse("""{"type":"bitrate","bps":2000000}"""))
        assertEquals(StreamCommand.Stop, parse("""{"type":"stop"}"""))
    }

    @Test
    fun rejectsOutOfRange() {
        for (bad in listOf(
            """{"type":"input","kind":"down","x":1.5,"y":0}""",
            """{"type":"input","kind":"down","x":"0","y":0}""",
            """{"type":"input","kind":"scroll","x":0,"y":0,"dx":3}""",
            """{"type":"input","kind":"key","key":"format_c"}""",
            """{"type":"input","kind":"text","text":""}""",
            """{"type":"bitrate","bps":1}""",
            """{"type":"otra"}""",
        )) assertNull(parse(bad), bad)
    }

    @Test
    fun requestDefaultsAndClamps() {
        val r = StreamRequest.parse(Json.parseToJsonElement("""{"type":"stream_request","id":"a","token":"t","max_size":99999}""").jsonObject)!!
        assertEquals(Triple(2560, 30, 6_000_000), Triple(r.maxSize, r.fps, r.bitrate))
        assertNull(StreamRequest.parse(Json.parseToJsonElement("""{"type":"stream_request","id":"a"}""").jsonObject))
    }
}

class ControlTest {
    @Test
    fun magicPacket() {
        val p = WakeOnLan.magicPacket("aa:BB:cc:00:11:22")
        assertEquals(102, p.size)
        assertEquals((0..5).map { 0xFF.toByte() }, p.take(6))
        assertEquals(listOf(0xaa, 0xbb, 0xcc, 0x00, 0x11, 0x22).map { it.toByte() }, p.drop(96))
    }

    @Test
    fun wolTargetsAndMedia() {
        val server = Json.parseToJsonElement("""{"wol":[{"mac":"02:00:00:00:00:01","broadcast":"192.168.1.255"},{"mac":"mal"}]}""").jsonObject
        assertEquals(listOf(WakeOnLan.Target("02:00:00:00:00:01", "192.168.1.255")), WakeOnLan.parseTargets(server))
        val st = MediaState.parse(Json.parseToJsonElement(
            """{"players":[{"id":"spotify","name":"Spotify"}],"active":{"player":"spotify","title":"T","length":10000000,"position":2000000,"playing":true}}""",
        ).jsonObject, nowMs = 1_000)!!
        assertEquals(5_000_000, st.positionAt(4_000)) // 3 s después
        assertEquals(10_000_000, st.positionAt(100_000)) // no se pasa de la duración
        assertNull(MediaState.parse(Json.parseToJsonElement("""{"players":[],"active":null}""").jsonObject, 0))
    }

    @Test
    fun pcInputMessages() {
        assertEquals("""{"type":"pc_input","kind":"key","key":"c","mods":["ctrl"]}""", PcInput.key("c", listOf("ctrl")).toString())
        assertEquals(2000f, PcInput.move(9999f, 0f)["dx"].toString().toFloat())
    }
}
