package com.anonimo00.dlnacaster.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests de la reescritura pura de playlists HLS del relay (sin Android y
 * sin red: es la logica que decide que urls de la playlist apuntan al
 * movil en vez de al CDN de origen).
 */
class StreamRelayTest {

    @Test
    fun reescrituraDeLlavesYSegmentosEnPlaylistMedia() {
        val playlist = listOf(
            "#EXTM3U",
            "#EXT-X-VERSION:3",
            "#EXT-X-TARGETDURATION:6",
            "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"s\",NAME=\"Esp\",URI=\"subs.m3u8\"",
            "#EXT-X-KEY:METHOD=AES-128,URI=\"https://cdn.example.com/k.bin\",IV=0x1",
            "#EXTINF:5.0,",
            "https://cdn.example.com/s0.ts",
            "#EXTINF:5.0,",
            "s1.ts",
            "#EXT-X-ENDLIST",
        ).joinToString("\n")

        var counter = 0
        val out = rewritePlaylist(
            text = playlist,
            baseUrl = "https://cdn.example.com/live/m.m3u8",
            onVariant = { "variant-${counter++}.m3u8" },
            onSegment = { "seg-${counter++}" },
            onKey = { "key-0" },
        )

        // EXT-X-MEDIA se descarta: la TV sin internet no puede abrirlo.
        assertFalse(out.contains("EXT-X-MEDIA"))
        // La llave apunta al relay.
        assertTrue(out.contains("URI=\"key-0\""))
        // Los segmentos (absolutos y relativos) quedaron reescritos.
        assertTrue(out.contains("seg-0"))
        assertTrue(out.contains("seg-1"))
        // No queda ninguna url original del CDN.
        assertFalse(out.contains("cdn.example.com"))
        // Las etiquetas que no se tocan se conservan.
        assertTrue(out.contains("#EXT-X-ENDLIST"))
        assertTrue(out.contains("#EXT-X-TARGETDURATION:6"))
    }

    @Test
    fun reescrituraDeVariantesEnMasterPlaylist() {
        val master = listOf(
            "#EXTM3U",
            "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360",
            "360p/index.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=1600000,RESOLUTION=1280x720",
            "https://other.example.com/720p/m.m3u8",
        ).joinToString("\n")

        val out = rewritePlaylist(
            text = master,
            baseUrl = "https://cdn.example.com/live/m.m3u8",
            onVariant = {
                if (it.contains("other.example")) "variant-9.m3u8" else "variant-0.m3u8"
            },
            onSegment = { "seg-0" },
            onKey = { "key-0" },
        )

        assertTrue(out.contains("variant-0.m3u8"))
        assertTrue(out.contains("variant-9.m3u8"))
        assertFalse(out.contains("360p/index.m3u8"))
    }

    @Test
    fun reescrituraDelSegmentoDeInicializacion() {
        val playlist = listOf(
            "#EXTM3U",
            "#EXT-X-MAP:URI=\"init.mp4\"",
            "#EXTINF:5.0,",
            "s0.m4s",
        ).joinToString("\n")

        val out = rewritePlaylist(
            text = playlist,
            baseUrl = "https://cdn.example.com/live/m.m3u8",
            onVariant = { "v" },
            onSegment = { "seg-init" },
            onKey = { "key-0" },
        )

        assertTrue(out.contains("URI=\"seg-init\""))
        assertTrue(out.contains("seg-init"))
    }

    @Test
    fun resolucionDeUrisRelativas() {
        assertEquals(
            "https://a.com/x/y.ts",
            resolveUri("https://a.com/x/p.m3u8", "y.ts"),
        )
        assertEquals(
            "https://a.com/y.ts",
            resolveUri("https://a.com/x/p.m3u8", "../y.ts"),
        )
        assertEquals(
            "https://b.com/z.ts",
            resolveUri("https://a.com/x/p.m3u8", "https://b.com/z.ts"),
        )
        // Los data: no se reescriben (no son http).
        assertEquals(null, resolveUri("https://a.com/x/p.m3u8", "data:text/plain,hi"))
    }
}
