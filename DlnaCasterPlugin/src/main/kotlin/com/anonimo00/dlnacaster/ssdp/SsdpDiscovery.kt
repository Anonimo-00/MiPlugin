package com.anonimo00.dlnacaster.ssdp

import android.util.Log
import com.anonimo00.dlnacaster.net.NetworkUtils
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * Descubrimiento de dispositivos DLNA/UPnP por SSDP.
 *
 * Se manda un M-SEARCH al grupo multicast 239.255.255.250:1900 y se leen las
 * respuestas (son HTTP dentro de un datagrama UDP). De cada respuesta solo
 * interesa la cabecera `LOCATION`, que es la url del descriptor XML del
 * dispositivo.
 */
object SsdpDiscovery {

    private const val TAG = "DlnaCaster"

    /** Tipo de busqueda: solo los botones que pueden reproducir video. */
    const val MEDIA_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"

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
    )

    /**
     * Busca los dispositivos DLNA de la red.
     *
     * @param timeoutMs tiempo que se espera a reunir las respuestas.
     * @param lock bloqueo de multicast (hay que acquiredlo antes de enviar).
     */
    fun discover(timeoutMs: Long = 5_000, lock: NetworkUtils.MulticastLock? = null): List<Response> {
        lock?.acquire()
        val found = LinkedHashMap<String, Response>()
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(0))
                broadcast = true
                soTimeout = 800
            }
            // Se pregunta por los reproductores y, ademas, por cualquier
            // dispositivo: hay televisores que no anuncian el MediaRenderer
            // pero que si tienen el servicio de reproduccion.
            for (searchTarget in listOf(MEDIA_RENDERER, "ssdp:all")) {
                sendSearch(socket, searchTarget)
            }
            val deadline = System.currentTimeMillis() + timeoutMs
            val buffer = ByteArray(8_192)
            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (e: SocketTimeoutException) {
                    continue
                } catch (e: Exception) {
                    Log.w(TAG, "Error leyendo la respuesta SSDP: ${e.message}")
                    break
                }
                val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                val response = parse(text, packet.address?.hostAddress ?: "") ?: continue
                found[response.location] = response
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo hacer la busqueda SSDP: ${e.message}")
        } finally {
            runCatching { socket?.close() }
            lock?.close()
        }
        Log.d(TAG, "Dispositivos SSDP encontrados: ${found.size}")
        return found.values.toList()
    }

    /** Envia el M-SEARCH. */
    private fun sendSearch(socket: DatagramSocket, searchTarget: String) {
        val request = buildString {
            append("M-SEARCH * HTTP/1.1\r\n")
            append("HOST: ${NetworkUtils.SSDP_ADDRESS.hostAddress}:${NetworkUtils.SSDP_PORT}\r\n")
            append("MAN: \"ssdp:discover\"\r\n")
            append("MX: 3\r\n")
            append("ST: $searchTarget\r\n")
            append("USER-AGENT: Android/UPnP/1.0 CloudStream/1.0\r\n")
            append("\r\n")
        }
        val bytes = request.toByteArray(Charsets.UTF_8)
        runCatching {
            socket.send(
                DatagramPacket(
                    bytes,
                    bytes.size,
                    NetworkUtils.SSDP_ADDRESS,
                    NetworkUtils.SSDP_PORT,
                ),
            )
        }.onFailure { Log.w(TAG, "No se pudo enviar el M-SEARCH: ${it.message}") }
    }

    /** Lee las cabeceras de la respuesta y devuelve la cabecera LOCATION. */
    private fun parse(text: String, address: String): Response? {
        val lines = text.split("\r\n", "\n")
        if (lines.isEmpty() || !lines[0].contains("200", ignoreCase = true)) return null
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
        )
    }
}
