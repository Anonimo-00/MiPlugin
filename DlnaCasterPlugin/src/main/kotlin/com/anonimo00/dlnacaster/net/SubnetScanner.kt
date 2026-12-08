package com.anonimo00.dlnacaster.net

import android.content.Context
import android.util.Log
import com.anonimo00.dlnacaster.upnp.UpnpDescriptor
import com.anonimo00.dlnacaster.upnp.UpnpDevice
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Respaldo del descubrimiento SSDP: busca directamente en la subred local
 * los televisores que sirvan un descriptor UPnP.
 *
 * Se usa solo cuando el SSDP no devuelve nada (hay routers y moviles que
 * filtran el trafico multicast). Es una barrida rapida: se prueban unos
 * cuantos puertos en cada ip de la subred y, si alguno responde, se descarga
 * el descriptor y se comprueba que tenga el servicio AVTransport.
 */
object SubnetScanner {

    private const val TAG = "DlnaCaster"

    /**
     * Puertos donde suele estar el descriptor UPnP.
     *
     * `9197` y `7678` son los de los televisores Samsung actuales (por
     * ejemplo el UN40T5290): sin ellos la subred nunca devuelve nada aunque
     * el televisor este encendido.
     */
    private val PORTS = intArrayOf(9197, 8187, 7678, 7676, 8200, 8000, 8080, 8008, 80)

    /**
     * Rutas donde suele estar el descriptor.
     *
     * Las de Samsung van primero: su MediaRenderer esta en `9197/dmr`.
     */
    private val PATHS = arrayOf(
        "/dmr",
        "/dmr/",
        "/nservice/",
        "/smp_7_",
        "/rootDesc.xml",
        "/description.xml",
        "/upnp/desc.xml",
        "/desc.xml",
        "/ssdp/device-desc.xml",
    )

    /**
     * Barre la subred del movil.
     *
     * @return los televisores con servicio AVTransport encontrados.
     */
    fun scan(context: Context? = null, timeoutMs: Long = 6_000): List<UpnpDevice> {
        val localIp = NetworkUtils.localIpAddress(context) ?: return emptyList()
        val prefix = localIp.split(".").take(3).joinToString(".")
        val own = localIp.substringAfterLast(".").toIntOrNull() ?: return emptyList()
        val pool = Executors.newFixedThreadPool(48)
        val found = java.util.Collections.synchronizedList(mutableListOf<UpnpDevice>())
        val deadline = System.currentTimeMillis() + timeoutMs
        try {
            for (last in 1..254) {
                if (last == own) continue
                if (System.currentTimeMillis() > deadline) break
                val host = "$prefix.$last"
                pool.submit {
                    val device = probe(host)
                    if (device != null) {
                        found += device
                        Log.d(TAG, "TV encontrado en la subred: $host (${device.friendlyName})")
                    }
                }
            }
            pool.shutdown()
            pool.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "Fallo el escaneo de la subred: ${e.message}")
        } finally {
            pool.shutdownNow()
        }
        return found.toList()
    }

    /** Prueba una ip: si tiene descriptor UPnP con AVTransport, devuelve el tv. */
    private fun probe(host: String): UpnpDevice? {
        for (port in PORTS) {
            if (!isOpen(host, port)) continue
            for (path in PATHS) {
                val location = "http://$host:$port$path"
                // `downloadXml` prueba los dos User-Agent: el AllShare Server de
                // Samsung contesta 403 si no ve el suyo.
                val xml = UpnpDescriptor.downloadXml(location, timeoutMs = 1_200) ?: continue
                val device = UpnpDescriptor.parse(location, xml, host)
                if (device != null) return device
            }
        }
        return null
    }

    /** Comprueba si hay algo escuchando en ese puerto. */
    private fun isOpen(host: String, port: Int): Boolean = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), 300)
            true
        }
    }.getOrDefault(false)
}
