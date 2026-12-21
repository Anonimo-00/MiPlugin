package com.anonimo00.dlnacaster.soap

import android.util.Log
import com.anonimo00.dlnacaster.upnp.UpnpDevice
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Cliente SOAP del servicio RenderingControl: es el que permite subir y
 * bajar el volumen del televisor y silenciarlo (el servicio AVTransport solo
 * controla la reproduccion).
 *
 * La ruta de control se deduce de la de AVTransport (ambos servicios viven en
 * la misma carpeta del televisor: `/upnp/control/AVTransport1` y
 * `/upnp/control/RenderingControl1`). Si no se puede deducir, se prueba con
 * las rutas habituales antes de rendirse.
 */
object RenderingControlClient {

    private const val TAG = "DlnaCaster"

    /** Tipo de servicio SOAP. */
    private const val SERVICE = "urn:schemas-upnp-org:service:RenderingControl:1"

    /** Volumen maximo de la escala UPnP (0-100 en casi todos los renderizadores). */
    private const val MAX_VOLUME = 100

    /** Rutas de control que se prueban si no se pueden deducir. */
    private val FALLBACK_PATHS = listOf(
        "/upnp/control/RenderingControl1",
        "/ctl/RenderingControl",
        "/RenderingControl/control",
    )

    /** Ruta de control del RenderingControl deducida del dispositivo. */
    fun controlUrlFor(device: UpnpDevice): String {
        val control = device.controlUrl
        if (control.contains("AVTransport", ignoreCase = true)) {
            val replaced = control.replace(
                Regex("AVTransport\\d*", RegexOption.IGNORE_CASE),
                "RenderingControl1",
            )
            if (replaced != control) return replaced
        }
        val base = device.location.substringBeforeLast('/', "")
        if (base.startsWith("http://") || base.startsWith("https://")) {
            return base + FALLBACK_PATHS.first()
        }
        return control
    }

    /** Volumen actual (0-100) o null si no se pudo leer. */
    fun getVolume(device: UpnpDevice): Int? {
        val detail = call(device, "GetVolume", "<InstanceID>0</InstanceID><Channel>Master</Channel>")
            ?: return null
        return AvTransportClient.parseTag(detail, "CurrentVolume").toIntOrNull()
    }

    /** Silenciado actual o null si no se pudo leer. */
    fun getMute(device: UpnpDevice): Boolean? {
        val detail = call(device, "GetMute", "<InstanceID>0</InstanceID><Channel>Master</Channel>")
            ?: return null
        return when (AvTransportClient.parseTag(detail, "CurrentMute")) {
            "1" -> true
            "0" -> false
            else -> null
        }
    }

    /** Fija el volumen (se recorta a 0-100). true si el TV lo acepto. */
    fun setVolume(device: UpnpDevice, volume: Int): Boolean {
        val clamped = volume.coerceIn(0, MAX_VOLUME)
        val detail = call(
            device, "SetVolume",
            "<InstanceID>0</InstanceID><Channel>Master</Channel>" +
                "<DesiredVolume>$clamped</DesiredVolume>",
        )
        return detail != null
    }

    /** Silencia o despertara el TV. true si el TV lo acepto. */
    fun setMute(device: UpnpDevice, mute: Boolean): Boolean {
        val detail = call(
            device, "SetMute",
            "<InstanceID>0</InstanceID><Channel>Master</Channel>" +
                "<DesiredMute>${if (mute) 1 else 0}</DesiredMute>",
        )
        return detail != null
    }

    /** Sube o baja el volumen relativa al actual (paso tipicamente 5). */
    fun changeVolume(device: UpnpDevice, delta: Int): Int? {
        val current = getVolume(device) ?: return null
        val target = (current + delta).coerceIn(0, MAX_VOLUME)
        return if (setVolume(device, target)) target else null
    }

    /**
     * Envia una orden SOAP y devuelve el cuerpo de la respuesta si el TV la
     * acepto (null en caso de fallo o de sobre de error).
     *
     * Se mantiene separada del [AvTransportClient] a proposito: el namespace
     * del servicio y el User-Agent cambian, y asi las ordenes de volumen no
     * pueden romper las de reproduccion.
     */
    private fun call(device: UpnpDevice, action: String, body: String): String? = runCatching {
        val urls = buildList {
            add(controlUrlFor(device))
            val base = device.location.substringBeforeLast('/', "")
            if (base.startsWith("http")) {
                for (path in FALLBACK_PATHS) add(base + path)
            }
        }.distinct()
        var lastError: String? = null
        for (url in urls) {
            val response = post(device, url, action, body)
            when {
                response == null -> lastError = "sin respuesta en $url"
                response.contains("UPnPError", ignoreCase = true) ||
                    response.contains("Fault", ignoreCase = true) ->
                    lastError = "el televisor rechasó la orden en $url"
                else -> return response
            }
        }
        Log.w(TAG, "RenderingControl $action fallo: $lastError")
        null
    }.onFailure {
        Log.w(TAG, "Fallo la orden de volumen $action: ${it.message}")
    }.getOrNull()

    /** Una sola peticion POST SOAP; null si no hubo respuesta legible. */
    private fun post(device: UpnpDevice, url: String, action: String, body: String): String? = runCatching {
        val connection = (URL(url).openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 4_000
            readTimeout = 4_000
            doOutput = true
            setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            setRequestProperty("SOAPACTION", "\"$SERVICE#$action\"")
            setRequestProperty(
                "User-Agent",
                if (AvTransportClient.isSamsung(device)) "Samsung UPnP Agent/1.0"
                else "Android/UPnP/1.0 CloudStream/1.0",
            )
            setRequestProperty("Connection", "close")
        }
        try {
            val bytes = (
                "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                    "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                    "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                    "<s:Body><u:$action xmlns:u=\"$SERVICE\">$body</u:$action>" +
                    "</s:Body></s:Envelope>"
                ).toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { output: OutputStream -> output.write(bytes) }
            val code = connection.responseCode
            if (code !in 200..299) return@runCatching null
            connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            connection.disconnect()
        }
    }.getOrNull()
}