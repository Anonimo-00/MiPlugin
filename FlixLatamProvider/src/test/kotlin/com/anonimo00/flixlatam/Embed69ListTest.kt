package com.anonimo00.flixlatam

import com.anonimo00.shared.Embed69
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas del formato nuevo del reproductor EMBED69.
 *
 * En unas peliculas el reproductor publica los servidores en el array
 * `dataLink` cifrado, pero en otras (series y animes) los publica en una
 * lista `<li data-url="...">`. Cuando el plugin solo sabia leer el primer
 * formato, esas peliculas terminaban con "Enlaces no encontrados" aunque el
 * reproductor tuviera servidores de sobra.
 */
class Embed69ListTest {
    /** Fragmento real del reproductor en el formato nuevo. */
    private fun realListHtml(): String {
        val resource = Embed69ListTest::class.java.getResource("/embed69-list.html")
            ?: error("Falta el recurso de prueba embed69-list.html")
        return resource.readText()
    }

    @Test
    fun `lee los servidores de la lista`() {
        val links = Embed69.parseServerList(
            realListHtml(),
            "https://embed69.org/f/tt13424422/",
        )
        // La pagina publica seis elementos, pero dos son descargas.
        assertEquals("Se han leido ${links.map { it.url }}", 4, links.size)
        assertTrue(
            "No se ha leido el servidor de Doodstream: ${links.map { it.url }}",
            links.any { it.url.contains("doodstream.com") },
        )
        assertTrue(
            "No se ha leido el servidor de Voe: ${links.map { it.url }}",
            links.any { it.url.contains("voe.sx") },
        )
    }

    @Test
    fun `descarta las descargas directas`() {
        val links = Embed69.parseServerList(
            realListHtml(),
            "https://embed69.org/f/tt13424422/",
        )
        assertTrue(
            "Las descargas no son reproductores: ${links.map { it.url }}",
            links.none { it.url.contains("1fichier.com") },
        )
    }

    @Test
    fun `distingue el idioma de cada servidor`() {
        val links = Embed69.parseServerList(
            realListHtml(),
            "https://embed69.org/f/tt13424422/",
        )
        assertTrue(
            "No hay ningun servidor en Latino: ${links.map { it.name }}",
            links.any { it.name.startsWith("LAT") },
        )
        assertTrue(
            "No hay ningun servidor en Subtitulado: ${links.map { it.name }}",
            links.any { it.name.startsWith("SUB") },
        )
    }

    @Test
    fun `usa el reproductor como referer`() {
        val player = "https://embed69.org/f/tt13424422/"
        val links = Embed69.parseServerList(realListHtml(), player)
        assertTrue(
            "El referer no es el reproductor: ${links.map { it.referer }}",
            links.all { it.referer == player },
        )
    }

    @Test
    fun `no falla con una pagina sin lista de servidores`() {
        val links = Embed69.parseServerList(
            "<html><body><div class=\"no-servers\">Sin servidores</div></body></html>",
            "https://embed69.org/f/tt00000000/",
        )
        assertTrue("Una pagina sin servidores no deberia dar enlaces", links.isEmpty())
    }
}
