package com.anonimo00.dlnacaster.upnp

import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/**
 * Un televisor (o cualquier otro renderizador DLNA) encontrado en la red.
 */
data class UpnpDevice(
    /** Nombre que muestra el televisor ("Samsung Smart TV"...). */
    val friendlyName: String,
    /** Identificador unico del dispositivo. */
    val udn: String,
    /** Url del descriptor XML. */
    val location: String,
    /** Url completa del controlURL del servicio AVTransport:1. */
    val controlUrl: String,
    /** Fabricante ("Samsung Electronics"). */
    val manufacturer: String? = null,
    /** Modelo del televisor. */
    val modelName: String? = null,
    /** Direccion IP desde la que respondio. */
    val address: String? = null,
)

/**
 * Lectura del descriptor XML de un dispositivo UPnP.
 *
 * Del XML se saca el nombre del dispositivo y el `controlURL` del servicio
 * `urn:schemas-upnp-org:service:AVTransport:1` (el que se usa para las
 * ordenes SOAP de reproduccion).
 */
object UpnpDescriptor {

    private const val TAG = "DlnaCaster"

    /** Tipo del servicio de control de reproduccion. */
    const val AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"

    /** Descarga y analiza el descriptor de [location]. */
    fun fetch(location: String, address: String? = null): UpnpDevice? {
        val xml = download(location) ?: return null
        return parse(location, xml, address)
    }

    /** Analiza un descriptor ya descargado. */
    fun parse(location: String, xml: String, address: String? = null): UpnpDevice? {
        val document = runCatching { Jsoup.parse(xml) }.getOrNull() ?: return null
        val name = document.select("friendlyName").firstOrNull()?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: "TV"
        val udn = document.select("UDN").firstOrNull()?.text()?.trim().orEmpty()
        val service = document.select("service").firstOrNull { service ->
            service.selectFirst("serviceType")?.text()?.contains("AVTransport") == true
        } ?: run {
            android.util.Log.w(TAG, "$name no tiene servicio AVTransport")
            return null
        }
        val control = service.selectFirst("controlURL")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: return null
        return UpnpDevice(
            friendlyName = name,
            udn = udn,
            location = location,
            controlUrl = absolute(location, control),
            manufacturer = document.select("manufacturer").firstOrNull()?.text()?.trim(),
            modelName = document.select("modelName").firstOrNull()?.text()?.trim(),
            address = address,
        )
    }

    /** Resuelve una url del descriptor (suele ser relativa) contra su base. */
    private fun absolute(base: String, path: String): String = runCatching {
        URI(base).resolve(path).toString()
    }.getOrElse {
        if (path.startsWith("http")) path else base.substringBeforeLast('/') + "/" + path.trimStart('/')
    }

    /** Descarga el XML del descriptor. */
    private fun download(location: String): String? = runCatching {
        val connection = (URL(location).openConnection() as HttpURLConnection).apply {
            connectTimeout = 6_000
            readTimeout = 6_000
            requestMethod = "GET"
        }
        try {
            if (connection.responseCode !in 200..299) {
                android.util.Log.w(TAG, "El descriptor devolvio ${connection.responseCode}: $location")
                return null
            }
            connection.inputStream.use { stream: InputStream ->
                stream.readBytes().toString(Charsets.UTF_8)
            }
        } finally {
            connection.disconnect()
        }
    }.onFailure {
        android.util.Log.w(TAG, "No se pudo descargar el descriptor $location: ${it.message}")
    }.getOrNull()
}
