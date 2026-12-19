package com.anonimo00.flixlatam

import com.anonimo00.shared.PackedPlayer
import com.anonimo00.shared.VidHighPlayer
import org.junit.Assert.assertEquals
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

    @Test
    fun `reconoce el player SPA de VidHigh`() {
        assertTrue(
            VidHighPlayer.matches("https://vidhigh-play.com/Dmuz2Myik38"),
        )
        // El dominio actual al que redirige morencius.com.
        assertTrue(
            VidHighPlayer.matches("https://vidhigh-player.com/VSo1f1oTMcU"),
        )
    }

    @Test
    fun `cifra el slug como el player SPA`() {
        // Este valor es el que usa el bundle real para pedir el tracking.
        // El hostname forma parte del IV: usar la URL completa produce otro
        // ciphertext y el servidor responde 204 sin cabecera x-tracking.
        assertEquals(
            "4b719f2871a882c78eeced2048219231",
            VidHighPlayer.encrypt("Dmuz2Myik38", "vidhigh-play.com", now = 0L),
        )
    }

    @Test
    fun `cifra el slug con el dominio actual del player SPA`() {
        // El bundle de vidhigh-player.com usa el mismo algoritmo pero el IV
        // incluye el hostname nuevo en hexadecimal.
        assertEquals(
            "a90a876534868fefd8a28e7f85649218",
            VidHighPlayer.encrypt("VSo1f1oTMcU", "vidhigh-player.com", now = 0L),
        )
    }

    @Test
    fun `descifra el tracking real y extrae la playlist SPA`() {
        val resource = PackedPlayerTest::class.java.getResource("/vidhigh-tracking.enc")
            ?: error("Falta el recurso de prueba vidhigh-tracking.enc")
        val payload = resource.readText().trim()
        val playerUrl = "https://vidhigh-play.com/Dmuz2Myik38"
        val plain = VidHighPlayer.decrypt(payload, "vidhigh-play.com")
        val sources = VidHighPlayer.sources(plain, playerUrl)

        assertEquals("No se ha extraido la fuente HLS", 1, sources.size)
        val source = sources.single()
        assertEquals("hls", source.key)
        assertTrue(
            "La fuente no es la playlist real: ${source.url}",
            source.url.endsWith("/master.txt"),
        )
        assertTrue("La fuente HLS no se reconoce como playlist", source.isPlaylist)
        assertEquals("https://vidhigh-play.com", source.headers["Origin"])
        assertEquals(playerUrl, source.headers["Referer"])
    }
}
