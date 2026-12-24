package com.anonimo00.flixlatam

import com.anonimo00.shared.Voe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regresion del descifrado de Voe.
 *
 * El payload es el de un reproductor real (`voe.sx/e/y551blfh7zeq`): la
 * pagina final lo guarda dentro de un `script[type=application/json]` y de el
 * salen `source` (HLS) y `direct_access_url` (MP4). El MP4 es el unico enlace
 * que CloudStream puede descargar tal cual.
 */
class VoeTest {
    private fun payload(): String {
        val resource = VoeTest::class.java.getResource("/voe-payload.txt")
            ?: error("Falta el recurso de prueba voe-payload.txt")
        return resource.readText().trim()
    }

    @Test
    fun `extrae y descifra las fuentes de una pagina real de Voe`() {
        val encrypted = Voe.payload(
            "<html><body><script type=\"application/json\">${payload()}</script></body></html>",
        )
        assertNotNull("No se ha encontrado el script JSON de Voe", encrypted)

        val sources = Voe.decrypt(encrypted!!)
        assertNotNull("El payload de Voe no se ha podido descifrar", sources)
        assertTrue(
            "Falta la playlist HLS de Voe: ${sources!!.source}",
            sources.source.orEmpty().contains("master.m3u8"),
        )
        assertTrue(
            "Falta el MP4 directo de Voe: ${sources.directAccessUrl}",
            sources.directAccessUrl.orEmpty().contains("y551blfh7zeq_n.mp4"),
        )
        assertTrue(
            "El diagnostico de Voe no incluye los campos del JSON: ${sources.fields}",
            sources.fields.contains("direct_access_url") && sources.fields.contains("source"),
        )
    }

    @Test
    fun `la pagina del reto Altcha no se confunde con el payload`() {
        val gate = "<html><body><altcha-widget challenge=\"x\"></altcha-widget></body></html>"
        assertEquals(null, Voe.payload(gate))
    }
}
