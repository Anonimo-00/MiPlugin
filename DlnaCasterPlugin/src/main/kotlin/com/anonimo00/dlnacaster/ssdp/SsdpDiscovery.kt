package com.anonimo00.dlnacaster.ssdp

import android.content.Context
import android.util.Log
import com.anonimo00.dlnacaster.net.NetworkUtils
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * Descubrimiento de dispositivos DLNA/UPnP por SSDP.
 *
 * Se manda un M-SEARCH y se leen las respuestas (son HTTP dentro de un
 * datagrama UDP). De cada respuesta solo interesa la cabecera `LOCATION`,
 * que es la url del descriptor XML del dispositivo.
 *
 * Para que funcione en la practica se prueban varias vias a la vez:
 *
 *  - multicast a `239.255.255.250:1900` (lo normal),
 *  - broadcast global `255.255.255.255:1900` y broadcast de la subred
 *    (`192.168.x.255:1900`), porque algunos routers filtran el multicast,
 *  - un socket adicional en el puerto 1900, que es donde algunos
 *    televisores mandan sus avisos `NOTIFY`.
 *
 * Ademas se aceptan los avisos `NOTIFY` (que empiezan por
 * `NOTIFY * HTTP/1.1`) y no solo las respuestas `200 OK` del M-SEARCH.
 *
 * **Importante:** se pregunta con varios tipos de busqueda (ST). Muchos
 * pudding (Chromecast, Android TV, coexistence de Android TV) solo contestan
 * a `upnp:rootdevice` o a `ssdp:all`, y si solo se pregunta por
 * `MediaRenderer:1` no contestan nunca. Aqui se pregunta por los tres y luego
 * se filtra por el descriptor (el que tenga el servicio AVTransport).
 */
object SsdpDiscovery {

    private const val TAG = "DlnaCaster"

    /** Tipo de busqueda: solo los botones que pueden reproducir video. */
    const val MEDIA_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"

    /** Tipo de busqueda generico (responde casi todo). */
    const val ROOT_DEVICE = "upnp:rootdevice"

    /** Tipo de busqueda que lo contesta todo (muy ruidoso). */
    const val ALL = "ssdp:all"

    /**
     * Tipos de busqueda que se preguntan (a la vez, no uno detras de otro).
     */
    private val SEARCH_TARGETS = listOf(MEDIA_RENDERER, ROOT_DEVICE, ALL)

    /** Respuesta de un dispositivo. */
    data class Response(
        /** Url del descriptor XML del dispositivo. */
        val location: String,
        /** Identificador unico del dispositivo (uuid:...). */
        val usn: String,
        /** Direccion IP desde la que ha contestado. */
        val address: String,
        /** Servidor UPnP que ha contestado. */
        val server: String,
        /** Tipo de dispositivo anunciado (ST). */
        val searchTarget: String,
        /** true si el paquete era un aviso NOTIFY y no una respuesta. */
        val notify: Boolean,
    )

    /** Resultado de la busqueda (con datos para diagnostico). */
    data class Result(
        val responses: List<Response>,
        /** Numero de datagramas recibidos (con o sin LOCATION). */
        val packets: Int,
        /** Destinos a los que se ha enviado el M-SEARCH. */
        val targets: List<String>,
        /** true si el host permitio el bloqueo de multicast Wi-Fi. */
        val multicastAvailable: Boolean,
    )

    /**
     * Busca los dispositivos DLNA de la red.
     *
     * @param timeoutMs tiempo que se espera a reunir las respuestas.
     */
    fun discover(context: Context? = null, timeoutMs: Long = 5_000): Result {
        val lock = context?.let { NetworkUtils.MulticastLock(it) }
        val multicastAvailable = lock?.acquire() == true
        val found = LinkedHashMap<String, Response>()
        var packets = 0
        val sockets = mutableListOf<DatagramSocket>()
        val targets = mutableListOf<InetAddress>()
        try {
            targets += NetworkUtils.SSDP_ADDRESS
            runCatching { targets += InetAddress.getByName("255.255.255.255") }
            NetworkUtils.broadcastAddress(context)?.let { address ->
                runCatching { targets += InetAddress.getByName(address) }
            }
            // Socket principal (respuestas al puerto que elija el sistema) y
            // otro en el 1900 (avisos NOTIFY y respuestas a ese puerto).
            openSocket(0)?.let { sockets += it }
            openSocket(NetworkUtils.SSDP_PORT)?.let { sockets += it }

            val deadline = System.currentTimeMillis() + timeoutMs
            var nextSearch = 0L
            while (System.currentTimeMillis() < deadline) {
                val now = System.currentTimeMillis()
                if (now >= nextSearch) {
                    nextSearch = now + 2_000
                    for (socket in sockets) {
                        for (target in targets) {
                            for (searchTarget in SEARCH_TARGETS) {
                                sendSearch(socket, target, searchTarget)
                            }
                        }
                    }
                }
                for (socket in sockets) {
                    val buffer = ByteArray(16_384)
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (e: SocketTimeoutException) {
                        continue
                    } catch (e: Exception) {
                        break
                    }
                    packets++
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val response = parse(text, packet.address?.hostAddress ?: "") ?: continue
                    found[response.location] = response
                    Log.d(
                        TAG,
                        "SSDP ${if (response.notify) "NOTIFY" else "200"} de ${response.address}" +
                            " (${response.searchTarget}): ${response.location}",
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo hacer la busqueda SSDP: ${e.message}")
        } finally {
            runCatching { sockets.forEach { it.close() } }
            lock?.close()
        }
        Log.d(TAG, "SSDP: ${found.size} dispositivos, $packets paquetes recibidos")
        return Result(
            responses = found.values.toList(),
            packets = packets,
            targets = targets.map { it.hostAddress },
            multicastAvailable = multicastAvailable,
        )
    }

    /**
     * Pregunta directamente a una IP (para cuando el multicast esta
     * bloqueado y el usuario conoce la direccion del televisor).
     */
    fun queryHost(ip: String, timeoutMs: Long = 3_000): Response? {
        val socket = openSocket(0) ?: return null
        val found = mutableListOf<Response>()
        try {
            val address = InetAddress.getByName(ip)
            val deadline = System.currentTimeMillis() + timeoutMs
            var nextSearch = 0L
            while (System.currentTimeMillis() < deadline) {
                val now = System.currentTimeMillis()
                if (now >= nextSearch) {
                    nextSearch = now + 1_000
                    for (searchTarget in SEARCH_TARGETS) {
                        sendSearch(socket, address, searchTarget, unicast = true)
                    }
                }
                val buffer = ByteArray(16_384)
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (e: SocketTimeoutException) {
                    continue
                } catch (e: Exception) {
                    break
                }
                val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                val response = parse(text, packet.address?.hostAddress ?: ip) ?: continue
                found += response
                Log.d(TAG, "SSDP directo de $ip: ${response.location}")
                break
            }
        } catch (e: Exception) {
            Log.w(TAG, "Fallo la consulta directa a $ip: ${e.message}")
        } finally {
            runCatching { socket.close() }
        }
        return found.firstOrNull()
    }

    /** Envia el M-SEARCH. */
    private fun sendSearch(
        socket: DatagramSocket,
        target: InetAddress,
        searchTarget: String,
        unicast: Boolean = false,
    ) {
        val request = buildString {
            append("M-SEARCH * HTTP/1.1\r\n")
            append("HOST: ${NetworkUtils.SSDP_ADDRESS.hostAddress}:${NetworkUtils.SSDP_PORT}\r\n")
            append("MAN: \"ssdp:discover\"\r\n")
            append("MX: 1\r\n")
            append("ST: $searchTarget\r\n")
            append("USER-AGENT: Android/UPnP/1.0 CloudStream/1.0\r\n")
            if (unicast) append("X-CLOUDSTREAM-TARGET: ${target.hostAddress}\r\n")
            append("\r\n")
        }
        val bytes = request.toByteArray(Charsets.UTF_8)
        runCatching {
            socket.send(DatagramPacket(bytes, bytes.size, target, NetworkUtils.SSDP_PORT))
        }.onFailure {
            Log.w(TAG, "No se pudo enviar el M-SEARCH a ${target.hostAddress}: ${it.message}")
        }
    }

    /** Abre un socket UDP (best effort). */
    private fun openSocket(port: Int): DatagramSocket? = runCatching {
        DatagramSocket(null).apply {
            reuseAddress = true
            bind(InetSocketAddress(port))
            broadcast = true
            soTimeout = 250
        }
    }.onFailure {
        if (port != 0) Log.w(TAG, "No se pudo abrir el socket en el puerto $port: ${it.message}")
    }.getOrNull()

    /**
     * Lee las cabeceras del paquete.
     *
     * Valen tanto las respuestas (`HTTP/1.1 200 OK`) como los avisos
     * periodicos (`NOTIFY * HTTP/1.1`).
     */
    private fun parse(text: String, address: String): Response? {
        val lines = text.split("\r\n", "\n")
        if (lines.isEmpty()) return null
        val first = lines[0].trim().uppercase()
        // El propio M-SEARCH se recibe de vuelta (multicast en loopback): no
        // es una respuesta de ningun dispositivo.
        if (first.startsWith("M-SEARCH")) return null
        val isNotify = first.startsWith("NOTIFY")
        val isOk = first.contains("200")
        if (!isNotify && !isOk) return null
        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            if (line.isBlank()) break
            val separator = line.indexOf(':')
            if (separator <= 0) continue
            headers[line.substring(0, separator).trim().uppercase()] = line.substring(separator + 1).trim()
        }
        val location = headers["LOCATION"]?.takeIf { it.isNotBlank() } ?: return null
        return Response(
            location = location,
            usn = headers["USN"].orEmpty(),
            address = address,
            server = headers["SERVER"].orEmpty(),
            searchTarget = headers["ST"].orEmpty(),
            notify = isNotify,
        )
    }
}
