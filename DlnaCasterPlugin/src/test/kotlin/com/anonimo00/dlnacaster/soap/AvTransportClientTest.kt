package com.anonimo00.dlnacaster.soap

import com.anonimo00.dlnacaster.upnp.UpnpDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AvTransportClientTest {

    /** Dispositivo de prueba con IPs de documentacion (RFC 5737). */
    private fun device(
        manufacturer: String? = null,
        modelName: String? = null,
        friendlyName: String = "TV",
        server: String? = null,
    ) = UpnpDevice(
        friendlyName = friendlyName,
        udn = "uuid:test",
        location = "http://192.0.2.10:9197/dmr",
        controlUrl = "http://192.0.2.10:9197/upnp/control/AVTransport1",
        manufacturer = manufacturer,
        modelName = modelName,
        server = server,
    )

    @Test
    fun `recognizes Samsung devices by manufacturer model name or server`() {
        assertTrue(AvTransportClient.isSamsung(device(manufacturer = "Samsung Electronics")))
        assertTrue(AvTransportClient.isSamsung(device(modelName = "UN40T5290")))
        assertTrue(AvTransportClient.isSamsung(device(modelName = "QN90C")))
        assertTrue(AvTransportClient.isSamsung(device(friendlyName = "Samsung TV")))
        assertTrue(AvTransportClient.isSamsung(device(server = "Samsung UPnP/1.0")))
        assertFalse(AvTransportClient.isSamsung(device(manufacturer = "LG Electronics")))
        assertFalse(AvTransportClient.isSamsung(device(modelName = "OLED55CPL")))
        assertFalse(AvTransportClient.isSamsung(device(modelName = "55X85K")))
        assertFalse(AvTransportClient.isSamsung(device()))
    }

    @Test
    fun `parses the first SOAP tag value`() {
        val xml = "<a><CurrentTransportState> STOPPED </CurrentTransportState></a>"
        assertEquals("STOPPED", AvTransportClient.parseTag(xml, "CurrentTransportState"))
        assertEquals("", AvTransportClient.parseTag("<a/>", "CurrentTransportState"))
    }

    @Test
    fun `detects SOAP faults in the response body`() {
        assertTrue(
            AvTransportClient.isFaultBody(
                "<s:Fault><faultcode>s:Client</faultcode>" +
                    "<faultstring>UPnPError</faultstring></s:Fault>",
            ),
        )
        assertTrue(
            AvTransportClient.isFaultBody("<UPnPError><errorCode>402</errorCode></UPnPError>"),
        )
        assertFalse(
            AvTransportClient.isFaultBody(
                "<u:GetTransportInfoResponse>" +
                    "<CurrentTransportState>PLAYING</CurrentTransportState>" +
                    "</u:GetTransportInfoResponse>",
            ),
        )
        assertFalse(AvTransportClient.isFaultBody(""))
    }

    @Test
    fun `parses UPnP times into milliseconds`() {
        assertEquals(0L, AvTransportClient.parseUpnpTime("0:00:00"))
        assertEquals(133_323L, AvTransportClient.parseUpnpTime("0:02:13.323"))
        assertEquals(5_841_000L, AvTransportClient.parseUpnpTime("1:37:21"))
        assertEquals(0L, AvTransportClient.parseUpnpTime("basura"))
        assertEquals(0L, AvTransportClient.parseUpnpTime(""))
    }

    @Test
    fun `formats milliseconds as UPnP time`() {
        assertEquals("0:00:00", AvTransportClient.formatUpnpTime(0))
        assertEquals("0:02:13", AvTransportClient.formatUpnpTime(133_323))
        assertEquals("1:37:21", AvTransportClient.formatUpnpTime(5_841_000))
        assertEquals("2:00:00", AvTransportClient.formatUpnpTime(7_200_000))
        assertEquals("0:00:00", AvTransportClient.formatUpnpTime(-5))
    }

    /** Una URL local normal no tiene query; antes esto provocaba un NPE. */
    @Test
    fun `encodes a local URL without query`() {
        val url = "http://example.test:38795/m1/SwordArtOnlineOrdinalScale.mp4"

        assertEquals(url, AvTransportClient.encodeUrlForUpnp(url))
    }

    @Test
    fun `encodes characters rejected by Samsung in the path`() {
        val url = "http://example.test:38795/m1/video_1.mp4"

        assertEquals(
            "http://example.test:38795/m1/video%5F1.mp4",
            AvTransportClient.encodeUrlForUpnp(url),
        )
    }

    @Test
    fun `encodes non ASCII path characters as UTF-8`() {
        val url = "http://example.test:38795/m1/Lapelícula.mp4"

        assertEquals(
            "http://example.test:38795/m1/Lapel%C3%ADcula.mp4",
            AvTransportClient.encodeUrlForUpnp(url),
        )
    }

    @Test
    fun `does not encode an existing escape twice`() {
        val url = "http://example.test:38795/m1/video%2Fpart.mp4"

        assertEquals(url, AvTransportClient.encodeUrlForUpnp(url))
    }

    @Test
    fun `keeps query and fragment when they exist`() {
        val url = "http://example.test/video.mp4?token=a%2Fb&x=1#part"

        assertEquals(url, AvTransportClient.encodeUrlForUpnp(url))
    }

    /** Una URL invalida debe codificarse sin cerrar la app. */
    @Test
    fun `does not throw for a malformed URL`() {
        val url = "http://example.test/a path with spaces.mp4"

        assertEquals(
            "http://example.test/a%20path%20with%20spaces.mp4",
            AvTransportClient.encodeUrlForUpnp(url),
        )
    }

    @Test
    fun `recognizes UPnP 402 Invalid Args`() {
        val result = AvTransportClient.Result(
            ok = false,
            code = 500,
            detail = "<UPnPError><errorCode>402</errorCode>" +
                "<errorDescription>Invalid Args</errorDescription></UPnPError>",
        )

        assertEquals(402, result.upnpCode())
        assertEquals(true, result.isInvalidArgs())
        assertEquals(false, result.isTransportLocked())
    }

    @Test
    fun `uses Samsung compatible DIDL item attributes`() {
        val didl = AvTransportClient.didlLite(
            mediaUrl = "http://example.test/m1/video.mp4",
            title = "Video",
            subtitleUrl = null,
            mimeType = "video/mp4",
        )

        assertEquals(true, didl.contains("parentID=\"-1\""))
        assertEquals(true, didl.contains("restricted=\"false\""))
        assertEquals(true, didl.contains("http-get:*:video/mp4:*"))
        assertEquals(false, didl.contains("captionInfoEx"))
    }

    @Test
    fun `retries SetAVTransportURI after UPnP 701`() {
        val calls = mutableListOf<Boolean>()
        val result = AvTransportClient.recoverUri(
            setUri = { withMetadata ->
                calls += withMetadata
                if (calls.size == 1) upnpFailure(701) else success()
            },
            resetTransport = { false },
            wait = { },
        )

        assertTrue(result.ok)
        assertEquals(listOf(true, true), calls)
    }

    @Test
    fun `falls back without DIDL after UPnP 402`() {
        val calls = mutableListOf<Boolean>()
        val result = AvTransportClient.recoverUri(
            setUri = { withMetadata ->
                calls += withMetadata
                if (withMetadata) upnpFailure(402) else success()
            },
            resetTransport = { false },
            wait = { },
        )

        assertTrue(result.ok)
        assertEquals(listOf(true, false), calls)
    }

    @Test
    fun `keeps metadata free fallback after recovering UPnP 705`() {
        val calls = mutableListOf<Boolean>()
        var resets = 0
        val result = AvTransportClient.recoverUri(
            setUri = { withMetadata ->
                calls += withMetadata
                when (calls.size) {
                    1 -> upnpFailure(402)
                    2 -> upnpFailure(705)
                    else -> success()
                }
            },
            resetTransport = {
                resets++
                true
            },
            wait = { },
        )

        assertTrue(result.ok)
        assertEquals(1, resets)
        assertEquals(listOf(true, false, false), calls)
    }

    @Test
    fun `retries Play after UPnP 701`() {
        var calls = 0
        val result = AvTransportClient.playWhenReady(
            playOnce = {
                calls++
                if (calls == 1) upnpFailure(701) else success()
            },
            wait = { },
        )

        assertTrue(result.ok)
        assertEquals(2, calls)
    }

    @Test
    fun `recoverUri reports that DIDL metadata was disabled`() {
        val recovery = AvTransportClient.recoverUriState(
            setUri = { withMetadata ->
                if (withMetadata) upnpFailure(402) else success()
            },
            resetTransport = { false },
            wait = { },
        )

        assertTrue(recovery.result.ok)
        assertFalse(recovery.allowMetadata)
    }

    @Test
    fun `restores the URI after clearing a locked transport`() {
        val events = mutableListOf<String>()
        var plays = 0
        val recovery = AvTransportClient.recoverPlayCycle(
            playOnce = {
                events += "play"
                plays++
                if (plays == 1) upnpFailure(705) else success()
            },
            reloadUri = { withMetadata ->
                events += "reload:$withMetadata"
                AvTransportClient.UriRecovery(success(), withMetadata)
            },
            resetTransport = {
                events += "reset"
                true
            },
            wait = { },
        )

        assertTrue(recovery.play.ok)
        assertEquals(listOf("play", "reset", "reload:true", "play"), events)
    }

    @Test
    fun `keeps the metadata free fallback across Play 402 and 705`() {
        val reloads = mutableListOf<Boolean>()
        var plays = 0
        val recovery = AvTransportClient.recoverPlayCycle(
            playOnce = {
                plays++
                when (plays) {
                    1 -> upnpFailure(402)
                    2 -> upnpFailure(705)
                    else -> success()
                }
            },
            reloadUri = { withMetadata ->
                reloads += withMetadata
                AvTransportClient.UriRecovery(success(), false)
            },
            resetTransport = { true },
            wait = { },
        )

        assertTrue(recovery.play.ok)
        assertFalse(recovery.allowMetadata)
        assertEquals(listOf(false, false), reloads)
    }

    @Test
    fun `does not retry an unrelated SOAP failure`() {
        var calls = 0
        val result = AvTransportClient.playWhenReady(
            playOnce = {
                calls++
                AvTransportClient.Result(false, 500, "otro error")
            },
            wait = { },
        )

        assertFalse(result.ok)
        assertEquals(1, calls)
    }

    private fun success(): AvTransportClient.Result =
        AvTransportClient.Result(true, 200, "")

    private fun upnpFailure(code: Int): AvTransportClient.Result =
        AvTransportClient.Result(
            ok = false,
            code = 500,
            detail = "<UPnPError><errorCode>$code</errorCode></UPnPError>",
        )
}
