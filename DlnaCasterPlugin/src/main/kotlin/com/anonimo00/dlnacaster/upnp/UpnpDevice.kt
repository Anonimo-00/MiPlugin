package com.anonimo00.dlnacaster.upnp

import android.util.Log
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

    /** Rutas tipicas del descriptor XML en los televisores. */
    private val COMMON_PATHS = listOf(
        "/rootDesc.xml",
        "/description.xml",
        "/upnp/desc.xml",
        "/upnp/description.xml",
        "/desc.xml",
        "/root.xml",
        "/xml/device_description.xml",
        "/device_description.xml",
    )

    /** Puertos en los que suelen servir el descriptor. */
    private val COMMON_PORTS = listOf(8200, 8000, 8080, 80, 1400, 5000)

    /** Descarga y analiza el descriptor de [location]. */
    fun fetch(location: String, address: String? = null): UpnpDevice? {
        val xml = download(location) ?: return null
        return parse(location, xml, address)
    }

    /**
     * Busca el descriptor de un televisor cuya ip se conoce, probando las
     * rutas y puertos habituales.
     */
    fun fetchFromIp(ip: String): UpnpDevice? {
        val host = ip.trim().removePrefix("http://").substringBefore('/').trimEnd('/')
        if (host.isEmpty()) return null
        for (port in COMMON_PORTS) {
            for (path in COMMON_PATHS) {
                val location = "http://$host:$port$path"
                val xml = download(location, quiet = true) ?: continue
                val device = parse(location, xml, host)
                if (device != null) {
                    Log.d(TAG, "Descriptor encontrado en $location (${device.friendlyName})")
                    return device
                }
            }
        }
        Log.w(TAG, "No se encontro el descriptor de $host")
        return null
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
        }
        val control = service?.selectFirst("controlURL")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
        if (service == null) {
            Log.w(TAG, "$name no declara el servicio AVTransport")
        }
        val controlUrl = control?.let { absolute(location, it) }
            ?: guessControlUrl(location)
            ?: return null
        return UpnpDevice(
            friendlyName = name,
            udn = udn,
            location = location,
            controlUrl = controlUrl,
            manufacturer = document.select("manufacturer").firstOrNull()?.text()?.trim(),
            modelName = document.select("modelName").firstOrNull()?.text()?.trim(),
            address = address,
        )
    }

    /**
     * Si el descriptor no trae el controlURL, se prueban las rutas mas
     * habituales del servicio AVTransport.
     */
    private fun guessControlUrl(location: String): String? {
        val base = location.substringBeforeLast('/')
        val candidates = listOf(
            "$base/ctl/AVTransport",
            "$base/upnp/control/AVTransport1",
            "$base/AVTransport/control",
            "$base/ctl/avtransport",
        )
        return candidates.firstOrNull { candidate ->
            runCatching {
                val connection = (URL(candidate).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 1_500
                    readTimeout = 1_500
                    doOutput = true
                    setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                    setRequestProperty("SOAPACTION", "$AV_TRANSPORT#GetTransportInfo")
                }
                try {
                    connection.outputStream.use { it.write(ByteArray(0)) }
                    val code = connection.responseCode
                    code != 404 && code != 405
                } finally {
                    connection.disconnect()
                }
            }.getOrDefault(false)
        }
    }

    /** Resuelve una url del descriptor (suele ser relativa) contra su base. */
    private fun absolute(base: String, path: String): String = runCatching {
        URI(base).resolve(path).toString()
    }.getOrElse {
        if (path.startsWith("http")) path else base.substringBeforeLast('/') + "/" + path.trimStart('/')
    }

    /** Descarga el XML del descriptor. */
    private fun download(location: String, quiet: Boolean = false): String? = runCatching {
        val connection = (URL(location).openConnection() as HttpURLConnection).apply {
            connectTimeout = 4_000
            readTimeout = 4_000
            requestMethod = "GET"
        }
        try {
            if (connection.responseCode !in 200..299) {
                if (!quiet) Log.w(TAG, "El descriptor devolvio ${connection.responseCode}: $location")
                return null
            }
            connection.inputStream.use { stream: InputStream ->
                stream.readBytes().toString(Charsets.UTF_8)
            }
        } finally {
            connection.disconnect()
        }
    }.onFailure {
        if (!quiet) Log.w(TAG, "No se pudo descargar el descriptor $location: ${it.message}")
    }.getOrNull()
}
