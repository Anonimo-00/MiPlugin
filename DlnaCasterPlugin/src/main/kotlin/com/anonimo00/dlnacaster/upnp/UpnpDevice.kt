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
    /**
     * Cabecera `SERVER` del anuncio SSDP.
     *
     * Sirve para saber como hay que hablarle al dispositivo: el AllShare
     * Server de Samsung solo atiende a su propio User-Agent.
     */
    val server: String? = null,
)

/**
 * Lectura del descriptor XML de un dispositivo UPnP.
 *
 * Del XML se saca el nombre del dispositivo y el `controlURL` del servicio
 * `urn:schemas-upnp-org:service:AVTransport:1` (el que se usa para las
 * ordenes SOAP de reproduccion).
 *
 * **Solo se aceptan los dispositivos que de verdad pueden reproducir:** hace
 * falta el servicio AVTransport. Sin esta comprobacion, el router de casa
 * (que tambien tiene un descriptor UPnP, pero con un servicio IGD) aparecia
 * en la lista como si fuera un televisor y las ordenes SOAP se perdian.
 */
object UpnpDescriptor {

    private const val TAG = "DlnaCaster"

    /** Tipo del servicio de control de reproduccion. */
    const val AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"

    /** User-Agent generico (el que entienden casi todos los dispositivos). */
    private const val GENERIC_AGENT = "Android/UPnP/1.0 CloudStream/1.0"

    /** User-Agent del AllShare Server de Samsung. */
    private const val SAMSUNG_AGENT = "Samsung UPnP Agent/1.0"

    /**
     * Rutas tipicas del descriptor XML en los televisores.
     *
     * Las de Samsung van primero: los Samsung modernos (Tizen/Kant) sirven el
     * MediaRenderer en `9197/dmr` y el receptor DIAL en `7678/nservice/`, que
     * es donde contesta, por ejemplo, un UN40T5290.
     */
    val COMMON_PATHS = listOf(
        "/dmr",
        "/dmr/",
        "/nservice/",
        "/smp_7_",
        "/smp_11_",
        "/dmr/SamsungMRDesc.xml",
        "/rootDesc.xml",
        "/description.xml",
        "/upnp/desc.xml",
        "/upnp/description.xml",
        "/desc.xml",
        "/root.xml",
        "/xml/device_description.xml",
        "/device_description.xml",
        "/ssdp/device-desc.xml",
    )

    /**
     * Puertos en los que suelen servir el descriptor.
     *
     * `9197` y `7678` son los de los televisores Samsung actuales; sin ellos
     * no se puede entrar ni con "Introducir IP" ni con el escaneo de la
     * subred. `8187` es el segundo puerto del AllShare Server de Samsung
     * (mismo servidor que el 9197).
     */
    val COMMON_PORTS = listOf(
        9197, 8187, 7678, 7676, 8200, 8000, 8080, 8008, 80, 1400, 5000,
        49153, 49154, 49152,
    )

    /** Descarga y analiza el descriptor de [location]. */
    fun fetch(location: String, address: String? = null, server: String? = null): UpnpDevice? {
        val xml = download(location) ?: return null
        return parse(location, xml, address, server)
    }

    /**
     * Descarga y analiza el descriptor, devolviendo tambien el motivo si el
     * dispositivo se descarta (para poder explicar lo que hay en la red).
     */
    fun inspect(location: String, address: String? = null, server: String? = null): Inspection {
        val page = fetchPage(location)
        val xml = page.body
            ?: return Inspection(null, null, page.detail)
        return inspect(location, xml, address, server)
    }

    /**
     * Busca el descriptor de un televisor cuya ip se conoce, probando las
     * rutas y puertos habituales.
     *
     * **Es rapido a proposito:** los timeouts son cortos y no se reintenta cada
     * ruta. Con timeouts largos (4 s por ruta y 15 rutas por puerto) esta
     * funcion tardaba minutos con un televisor encendido, y el usuario
     * veia la busqueda como "colgada".
     */
    fun fetchFromIp(ip: String, timeoutMs: Long = 8_000): UpnpDevice? {
        val host = ip.trim().removePrefix("http://").substringBefore('/').trimEnd('/')
        if (host.isEmpty()) return null
        val deadline = System.currentTimeMillis() + timeoutMs
        for (port in COMMON_PORTS) {
            if (System.currentTimeMillis() > deadline) break
            // Sin este avance rapidos se pierde un rato esperando a los
            // puertos cerrados (el puerto 80 de un router tarda 4 s en
            // decir que no).
            if (!portOpen(host, port)) continue
            for (path in COMMON_PATHS) {
                if (System.currentTimeMillis() > deadline) break
                val location = "http://$host:$port$path"
                val xml = downloadXml(location, timeoutMs = 1_500) ?: continue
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

    /** Comprueba en un instante si alguien escucha en ese puerto. */
    private fun portOpen(host: String, port: Int): Boolean = runCatching {
        java.net.Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress(host, port), 400)
            true
        }
    }.getOrDefault(false)

    /**
     * Descarga el descriptor probando los dos User-Agent.
     *
     * El AllShare Server de Samsung **filtra por User-Agent**: con el
     * generico contesta HTTP 403 y el descriptor nunca se lee. Como el
     * descriptor se descarta por "no es un descriptor UPnP" (parece HTML), el
     * televisor se pierde sin dar ningun aviso.
     *
     * Se prueba primero el generico (que es el que entienden el resto de
     * dispositivos) y, si no sale nada, el de Samsung.
     */
    fun downloadXml(location: String, timeoutMs: Int = 2_500): String? {
        for (agent in listOf(GENERIC_AGENT, SAMSUNG_AGENT)) {
            val page = fetchOnce(location, quiet = true, timeoutMs = timeoutMs, userAgent = agent)
            if (!page.body.isNullOrBlank()) return page.body
        }
        return null
    }

    /** Analiza un descriptor ya descargado. */
    fun parse(
        location: String,
        xml: String,
        address: String? = null,
        server: String? = null,
    ): UpnpDevice? = inspect(location, xml, address, server).device

    /**
     * Resultado de analizar un descriptor: o el dispositivo, o el motivo por
     * el que se ha descartado (para poder explicar al usuario lo que se ha
     * encontrado en la red).
     */
    data class Inspection(
        val device: UpnpDevice?,
        /** Nombre del dispositivo descartado (null si no se pudo leer). */
        val rejectedName: String? = null,
        /** Motivo del descarte. */
        val reason: String? = null,
    )

    /**
     * Analiza un descriptor devuelveiendo tambien el motivo si se descarta.
     *
     * @param server cabecera `SERVER` del anuncio SSDP (para saber como
     *        hay que hablarle al dispositivo).
     */
    fun inspect(
        location: String,
        xml: String,
        address: String? = null,
        server: String? = null,
    ): Inspection {
        // Un descriptor UPnP es un XML con <root><device>. Si no lo es (por
        // ejemplo, la pagina de administracion de un router), se descarta.
        if (!isUpnpDescriptor(xml)) {
            val reason = if (xml.isBlank()) {
                "el servidor contesto con el cuerpo vacio"
            } else {
                val flat = xml.replace(Regex("\\s+"), " ").trim()
                val snippet = if (flat.length > 70) flat.take(70) + "..." else flat
                "no es un descriptor UPnP (devolvio: \"$snippet\")"
            }
            Log.d(TAG, "$location -> $reason (se descarta)")
            return Inspection(null, null, reason)
        }
        val document = runCatching { Jsoup.parse(xml) }.getOrNull()
            ?: return Inspection(null, null, "XML ilegible")
        val name = document.select("friendlyName").firstOrNull()?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: "TV"
        val udn = document.select("UDN").firstOrNull()?.text()?.trim().orEmpty()
        // El cliente SOAP usa siempre AVTransport:1. Si el descriptor ofrece
        // varias versiones, seleccionar otra dejaria el namespace y el
        // controlURL incoherentes y el TV responderia 402/401.
        val service = document.select("service").firstOrNull { service ->
            service.selectFirst("serviceType")?.text()?.trim() == AV_TRANSPORT
        }
        if (service == null) {
            // Sin AVTransport no se puede reproducir nada: no es un televisor
            // (es el router, una impresora, un altavoz...).
            Log.d(TAG, "$name no declara el servicio AVTransport (se descarta)")
            return Inspection(null, name, "no tiene el servicio AVTransport")
        }
        val control = service.selectFirst("controlURL")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
        val controlUrl = control?.let { absolute(location, it) }
            ?: guessControlUrl(location)
            ?: return Inspection(null, name, "sin controlURL de AVTransport")
        val device = UpnpDevice(
            friendlyName = name,
            udn = udn,
            location = location,
            controlUrl = controlUrl,
            manufacturer = document.select("manufacturer").firstOrNull()?.text()?.trim(),
            modelName = document.select("modelName").firstOrNull()?.text()?.trim(),
            address = address,
            server = server,
        )
        return Inspection(device, null, null)
    }

    /** true si el texto parece un descriptor UPnP de verdad. */
    private fun isUpnpDescriptor(xml: String): Boolean {
        val head = xml.trimStart().take(2_000)
        if (head.isEmpty()) return false
        // Ademas de empezar por `<?xml` o `<root`, se acepta cualquier texto
        // en el que aparezca `<root` dentro de los primeros 2000 caracteres:
        // asi no se pierde el descriptor por un BOM o por unos caracteres de
        // cabecera que el servidor meta delante.
        if (!head.startsWith("<?xml") && !head.startsWith("<root") &&
            !head.contains("<root", ignoreCase = true)
        ) {
            return false
        }
        return head.contains("<device", ignoreCase = true) ||
            head.contains("<deviceList", ignoreCase = true)
    }

    /**
     * Si el descriptor no trae el controlURL, se prueban las rutas mas
     * habituales del servicio AVTransport.
     *
     * Solo se acepta la ruta que **parece un servicio SOAP de verdad**: un
     * servidor web normal (por ejemplo, la pagina de administracion de un
     * router) contesta con un HTML de error y hay que descartarlo.
     */
    private fun guessControlUrl(location: String): String? {
        // La base es el esquema + host + puerto: el descriptor del Samsung
        // esta en `http://ip:9197/dmr` y su controlURL es
        // `/upnp/control/AVTransport1` (en el mismo puerto).
        val base = location.substringBeforeLast('/')
        val candidates = listOf(
            "$base/ctl/AVTransport",
            "$base/upnp/control/AVTransport1",
            "$base/AVTransport/control",
            "$base/ctl/avtransport",
        )
        return candidates.firstOrNull { isSoapEndpoint(it) }
    }

    /**
     * Ultimo recurso: montar el televisor sin llegar a leer su descriptor.
     *
     * Se usa cuando la ip ha contestado al SSDP (asi que el televisor esta
     * encendido) pero su XML no se puede leer: se le lanza una orden SOAP a
     * las rutas de control habituales y, si contesta con un sobre SOAP, ya
     * se le pueden mandar ordenes de reproduccion.
     *
     * La ruta de los Samsung actuales es `9197/upnp/control/AVTransport1`.
     */
    fun guessDevice(ip: String, name: String? = null, server: String? = null): UpnpDevice? {
        val host = ip.trim().removePrefix("http://").substringBefore('/').trimEnd('/')
        if (host.isEmpty()) return null
        val candidates = mutableListOf<String>()
        for (port in listOf(9197, 8187, 7676, 8200, 8000, 8080, 8008, 1400)) {
            val base = "http://$host:$port"
            candidates += "$base/upnp/control/AVTransport1"
            candidates += "$base/ctl/AVTransport"
        }
        candidates += "http://$host:7676/smp_19_"
        val control = candidates.firstOrNull { isSoapEndpoint(it) } ?: return null
        Log.d(TAG, "Control SOAP encontrado en $host sin descriptor: $control")
        return UpnpDevice(
            friendlyName = name ?: "Televisor ($host)",
            udn = "guess:$host",
            location = "guess://$host",
            controlUrl = control,
            address = host,
            server = server,
        )
    }

    /**
     * true si [candidate] es un AVTransport de verdad: se le manda un
     * GetTransportInfo completo y solo se acepta si contesta con su respuesta
     * correcta (GetTransportInfoResponse). Aceptar "cualquier sobre SOAP" o
     * "cualquier UPnPError" falla: los televisores exponen varios endpoints
     * SOAP (AVTransport, RenderingControl, DIAL...) y los que no son
     * AVTransport contestan un error que impide reproducir. GetTransportInfo
     * es de solo lectura y siempre responde, asi que es la prueba generica
     * (vale para cualquier televisor UPnP/DLNA, no solo Samsung).
     */
    private fun isSoapEndpoint(candidate: String): Boolean {
        // GetTransportInfo con InstanceID: prueba fiable de AVTransport real.
        val payload = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:GetTransportInfo xmlns:u="$AV_TRANSPORT"><InstanceID>0</InstanceID></u:GetTransportInfo></s:Body></s:Envelope>""".toByteArray(Charsets.UTF_8)
        return runCatching {
            val connection = (URL(candidate).openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 2_500
                readTimeout = 2_500
                doOutput = true
                setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                // Entre comillas: SOAP 1.1 obliga a ello y el SDK de Samsung
                // responde 500 si va sin ellas.
                setRequestProperty("SOAPACTION", "\"$AV_TRANSPORT#GetTransportInfo\"")
                // El AllShare Server de Samsung solo atiende a su User-Agent.
                setRequestProperty("User-Agent", SAMSUNG_AGENT)
            }
            try {
                // Longitud fija: algunos televisores descartan el SOAP en
                // trozos (chunked) y ni contestan al sondeo.
                connection.setFixedLengthStreamingMode(payload.size)
                connection.outputStream.use { it.write(payload) }
                val code = connection.responseCode
                if (code == 404 || code == 405 || code == 501) return@runCatching false
                val body = runCatching {
                    (if (code in 200..299) connection.inputStream else connection.errorStream)
                        ?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
                }.getOrDefault("")
                // Solo un AVTransport de verdad contesta GetTransportInfoResponse.
                // Los endpoints que no son AVTransport (DIAL, RenderingControl,
                // u otros) contestan un UPnPError: hay que descartarlos.
                body.contains("GetTransportInfoResponse", ignoreCase = true)
            } finally {
                connection.disconnect()
            }
        }.getOrDefault(false)
    }

    /** Resuelve una url del descriptor (suele ser relativa) contra su base. */
    private fun absolute(base: String, path: String): String = runCatching {
        URI(base).resolve(path).toString()
    }.getOrElse {
        if (path.startsWith("http")) path else base.substringBeforeLast('/') + "/" + path.trimStart('/')
    }

    /** Lo que ha devuelto el servidor al pedirle el descriptor. */
    private data class Page(
        /** Cuerpo en texto (null si no se ha podido leer). */
        val body: String?,
        /** Motivo corto para el dialogo de diagnostico. */
        val detail: String,
    )

    /** Descarga el XML del descriptor. */
    private fun download(
        location: String,
        quiet: Boolean = false,
        timeoutMs: Int = 4_000,
        attempts: Int = 2,
    ): String? = fetchPage(location, quiet, timeoutMs, attempts).body

    /**
     * Descarga el descriptor, con reintento y con dos User-Agent.
     *
     *  - **Reintento:** algunos televisores (sobre todo si acaban de
     *    despertar) contestan la primera vez con el cuerpo vacio o cierran la
     *    conexion en seco.
     *  - **User-Agent:** el AllShare Server de Samsung filtra por User-Agent y
     *    con el de Android no contesta al descriptor. Se prueba primero el
     *    generico (que es el que entiende el resto de dispositivos) y, si no
     *    sale nada, el de Samsung.
     */
    private fun fetchPage(
        location: String,
        quiet: Boolean = false,
        timeoutMs: Int = 4_000,
        attempts: Int = 2,
    ): Page {
        var last = Page(null, "no se pudo descargar el descriptor")
        for (attempt in 0 until attempts.coerceAtLeast(1)) {
            val agent = if (attempt == 0) GENERIC_AGENT else SAMSUNG_AGENT
            last = fetchOnce(location, quiet, timeoutMs, agent)
            if (!last.body.isNullOrBlank()) return last
        }
        return last
    }

    /** Una sola peticion GET al descriptor. */
    private fun fetchOnce(
        location: String,
        quiet: Boolean,
        timeoutMs: Int,
        userAgent: String,
    ): Page = runCatching {
        // Proxy.NO_PROXY: si CloudStream tiene un proxy configurado, las
        // peticiones a la red local (el televisor) no deben pasar por el:
        // el proxy no ve 192.168.x.x y devuelve una pagina de error que el
        // descriptor se descarta por "no es un descriptor UPnP".
        val connection = (URL(location).openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            requestMethod = "GET"
            // Se pide sin compresion: si el televisor responde gzip y el
            // sistema no lo descomprime solo, el XML llega en binario y el
            // descriptor se descartaria por "no es un descriptor UPnP".
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("User-Agent", userAgent)
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                if (!quiet) Log.w(TAG, "El descriptor devolvio $code: $location")
                return@runCatching Page(null, "el servidor devolvio HTTP $code")
            }
            val raw = connection.inputStream.use { stream: InputStream -> stream.readBytes() }
            Page(decode(raw), "el servidor devolvio el cuerpo vacio")
        } finally {
            connection.disconnect()
        }
    }.onFailure {
        if (!quiet) Log.w(TAG, "No se pudo descargar el descriptor $location: ${it.message}")
    }.getOrElse { Page(null, "no se pudo conectar (${it.message ?: "error"})") }

    /**
     * Convierte los bytes de la respuesta en texto.
     *
     * Cubre las tres formas en las que un televisor puede devolver el
     * descriptor: gzip, UTF-16 o con un BOM delante. Cualquiera de las tres
     * hace que el XML no empiece por `<?xml` y el descriptor se descarte por
     * error como "no es un descriptor UPnP".
     */
    private fun decode(raw: ByteArray): String {
        var bytes = raw
        if (bytes.size >= 2 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte()) {
            val inflated = runCatching {
                java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(bytes)).use { it.readBytes() }
            }.getOrNull()
            if (inflated != null) bytes = inflated
        }
        return when {
            bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() ->
                String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)

            bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() ->
                String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)

            bytes.size >= 3 && bytes[0] == 0xEF.toByte() &&
                bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte() ->
                String(bytes, 3, bytes.size - 3, Charsets.UTF_8)

            else -> String(bytes, Charsets.UTF_8)
        }
    }
}
