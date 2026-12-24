package com.anonimo00.listas

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.module.kotlin.kotlinModule
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * El fichero de listas se guarda como JSON: la serializacion tiene que
 * sobrevivir a un ida y vuelta completo (incluidos los valores nulos y los
 * enums), porque de el depende que las listas sigan en su sitio al reiniciar
 * CloudStream.
 *
 * El mapper local reproduce la configuracion del que usa el almacen en la
 * app (Jackson + modulo Kotlin): los stubs de CloudStream no estan en el
 * classpath de las pruebas unitarias.
 */
class PlaylistFileTest {

    private val mapper = JsonMapper.builder().addModule(kotlinModule()).build()

    @Test
    fun `a playlist file survives a JSON round trip`() {
        val original = PlaylistFile(
            playlists = listOf(
                Playlist(
                    id = "lista-1",
                    name = "Mi anime mezclado",
                    createdAt = 1_700_000_000_000,
                    items = listOf(
                        PlaylistItem(
                            id = "item-1",
                            title = "Temporada 1: Episodio 1",
                            kind = ItemKind.EPISODIO,
                            site = "Cinecalidad",
                            siteUrl = "https://ejemplo.test/episodio/ep1/",
                            season = 1,
                            episode = 1,
                        ),
                        PlaylistItem(
                            id = "item-2",
                            title = "Pelicula del anime",
                            kind = ItemKind.PELICULA,
                            site = "Gnula",
                            siteUrl = "https://ejemplo.test/peliculas/x/",
                            directUrl = "https://cdn.test/x.mp4",
                            downloadId = 42,
                            downloadUri = "content://media/42",
                            seriesUrl = "https://ejemplo.test/peliculas/x/",
                            watchedAt = 1_700_000_999_000,
                        ),
                        PlaylistItem(
                            id = "item-3",
                            title = "OVA especial",
                            kind = ItemKind.OVA,
                        ),
                    ),
                ),
            ),
        )

        val json = mapper.writeValueAsString(original)
        val restored = mapper.readValue(json, object : TypeReference<PlaylistFile>() {})

        assertEquals(original, restored)
    }

    @Test
    fun `unknown fields are ignored`() {
        // Un fichero de una version futura (con campos nuevos) no puede
        // romper la lectura de las listas actuales.
        val json = """
            {"version":99,"playlists":[{"id":"a","name":"Lista","createdAt":1,
            "items":[],"campoDelFuturo":{"x":1}}],"otro":true}
        """.trimIndent()
        val parsed = mapper.readValue(json, object : TypeReference<PlaylistFile>() {})
        assertEquals(1, parsed.playlists.size)
        assertEquals("Lista", parsed.playlists[0].name)
    }
}