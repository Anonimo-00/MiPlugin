package com.anonimo00.flixlatam

import com.anonimo00.shared.PackedPlayer
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas del port Kotlin del desempaquetador de P.A.C.K.E.R.
 *
 * El verificador de Node (`tools/verify.mjs`) usa su propio desempaquetador:
 * si el de Kotlin se rompe, la suite sigue en verde mientras la app se
 * queda sin enlaces. Estas pruebas usan una pagina real capturada del
 * reproductor de VidHide para que eso no vuelva a pasar.
 */
class PackedPlayerTest {
    /** Pagina real del reproductor (morencius.com), capturada con su JavaScript empaquetado. */
    private fun realPlayerHtml(): String {
        val resource = PackedPlayerTest::class.java.getResource("/morencius-player.html")
            ?: error("Falta el recurso de prueba morencius-player.html")
        return resource.readText()
    }

    @Test
    fun `desempaqueta el javascript del reproductor`() {
        val html = realPlayerHtml()
        val unpacked = PackedPlayer.unpack(html)
        assertTrue("El JavaScript empaquetado no se ha desempaquetado", unpacked != null)
        assertTrue(
            "El JavaScript desempaquetado no contiene las claves del reproductor",
            unpacked!!.contains("hls2"),
        )
    }

    @Test
    fun `extrae la playlist del reproductor sin fallar`() {
        val sources = PackedPlayer.sources(
            realPlayerHtml(),
            "https://morencius.com/embed/ovk80mgeml01",
        )
        assertTrue(
            "No se ha encontrado ninguna fuente en el reproductor",
            sources.isNotEmpty(),
        )
        val playlists = sources.filter { it.isPlaylist }
        assertTrue(
            "No se ha encontrado ninguna playlist en el reproductor",
            playlists.isNotEmpty(),
        )
        assertTrue(
            "Ninguna playlist es un m3u8: ${playlists.map { it.url }}",
            playlists.any { it.isM3u8 },
        )
        assertTrue(
            "La playlist del CDN externo no se ha encontrado: ${sources.map { it.url }}",
            playlists.any { it.url.contains(".m3u8") },
        )
    }

    @Test
    fun `no falla con una pagina sin javascript empaquetado`() {
        // El reproductor nuevo (formato SPA) no lleva el packer: no debe
        // lanzar ninguna excepcion, simplemente no finds fuentes.
        val sources = PackedPlayer.sources(
            "<html><body><script src=\"/assets/index.js\"></script></body></html>",
            "https://morencius.com/embed/loquesea",
        )
        assertTrue("Una pagina sin packer no deberia dar fuentes", sources.isEmpty())
    }
}
