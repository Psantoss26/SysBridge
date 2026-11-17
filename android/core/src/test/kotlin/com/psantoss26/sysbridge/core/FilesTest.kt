package com.psantoss26.sysbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Los mismos casos que `CleanNameTest` de Python: los dos lados limpian igual. */
class FilesTest {
    private fun utf8(s: String) = s.toByteArray(Charsets.UTF_8)

    @Test
    fun cleanNameLikePython() {
        assertEquals("foto.jpg", cleanName("foto.jpg"))
        assertEquals("passwd", cleanName("../../etc/passwd"))
        assertEquals("x.pdf", cleanName("/abs/ruta/x.pdf"))
        assertEquals("bashrc", cleanName(".bashrc"))
        assertEquals("archivo", cleanName("..."))
        assertEquals("archivo", cleanName(""))
        assertEquals("archivo", cleanName("dir/"))
        assertEquals("abc.txt", cleanName("a\u0000b\nc\u007f.txt"))
        assertEquals("a.txt", cleanName("\ud800a.txt")) // sustituto suelto: no debe lanzar
        assertEquals("fotogpj.exe", cleanName("foto\u202egpj.exe")) // RLO
        assertEquals("ab", cleanName("a\u2028b")) // separador de línea
        val largo = cleanName("x".repeat(300) + ".jpg")
        assertTrue(utf8(largo).size <= 200)
        assertTrue(largo.endsWith(".jpg"))
        val enye = cleanName("ñ".repeat(150) + ".pdf")
        assertTrue(utf8(enye).size <= 200)
        assertTrue(enye.endsWith(".pdf"))
        assertEquals(enye, String(utf8(enye), Charsets.UTF_8)) // UTF-8 entero, sin cortar un carácter
    }

    @Test
    fun cleanNameKeepsSurrogatePairsWhole() {
        // En Kotlin las cadenas son UTF-16: recortar no debe partir un par sustituto.
        val emoji = cleanName("😀".repeat(60) + ".png")
        assertTrue(utf8(emoji).size <= 200)
        assertTrue(emoji.endsWith(".png"))
        assertEquals(emoji, String(utf8(emoji), Charsets.UTF_8))
        assertEquals(49, emoji.codePointCount(0, emoji.length) - 4) // 49 × 4 bytes + ".png"
        // Una «extensión» de más de 15 caracteres no se conserva: se recorta todo junto.
        val sinExt = cleanName("a".repeat(250) + "." + "b".repeat(20))
        assertEquals("a".repeat(200), sinExt)
    }
}
