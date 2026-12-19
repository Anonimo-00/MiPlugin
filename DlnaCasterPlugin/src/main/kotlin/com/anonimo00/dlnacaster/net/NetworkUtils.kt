package com.anonimo00.dlnacaster.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections

/**
 * Utilidades de red: direccion IP local, direccion de broadcast de la
 * subred y bloqueo de multicast.
 */
object NetworkUtils {

    private const val TAG = "DlnaCaster"

    /** Direccion IPv4 del movil en la red Wi-Fi (null si no se puede saber). */
    fun localIpAddress(context: Context?): String? {
        // La ip que da el WifiManager esta en orden poco habitual (byte
        // menos significativo primero).
        if (context != null) {
            runCatching {
                val wifi = context.applicationContext
                    .getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val raw = wifi?.connectionInfo?.ipAddress ?: 0
                if (raw != 0) {
                    return String.format(
                        "%d.%d.%d.%d",
                        raw and 0xff,
                        (raw shr 8) and 0xff,
                        (raw shr 16) and 0xff,
                        (raw shr 24) and 0xff,
                    )
                }
            }
        }
        // Si no, se recorren las interfaces de red buscando una IPv4 de la
        // red local.
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (nic in Collections.list(interfaces)) {
                if (!nic.isUp || nic.isLoopback) continue
                for (address in Collections.list(nic.inetAddresses)) {
                    if (address is Inet4Address && !address.isLoopbackAddress && address.isSiteLocalAddress) {
                        return address.hostAddress
                    }
                }
            }
            null
        }.getOrNull()
    }

    /**
     * Direccion de broadcast de la subred del movil (por ejemplo
     * 192.0.2.255). Sirve para enviar el M-SEARCH por broadcast cuando el
     * multicast esta filtrado por el router o por Android.
     */
    fun broadcastAddress(context: Context?, localIp: String? = null): String? {
        val ip = localIp ?: localIpAddress(context) ?: return null
        val prefix = prefixLength(context)
        return runCatching {
            val bytes = ip.split(".").map { it.trim().toInt() }
            if (bytes.size != 4) return null
            val mask = prefixMask(prefix)
            bytes.mapIndexed { index, value ->
                (value and mask[index]) or (mask[index].inv() and 0xFF)
            }.joinToString(".")
        }.getOrNull()
    }

    /** Longitud de prefijo de la red actual (24 si no se puede saber). */
    private fun prefixLength(context: Context?): Int {
        val manager = context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return 24
        return runCatching {
            val network = if (Build.VERSION.SDK_INT >= 23) {
                manager.activeNetwork
            } else {
                @Suppress("DEPRECATION")
                manager.allNetworks.firstOrNull()
            }
            val properties = network?.let { manager.getLinkProperties(it) }
            properties?.linkAddresses
                ?.firstOrNull { it.address is Inet4Address }
                ?.prefixLength ?: 24
        }.getOrDefault(24)
    }

    /** Mascara de red a partir de la longitud de prefijo. */
    private fun prefixMask(prefix: Int): IntArray {
        val mask = IntArray(4)
        var bits = prefix.coerceIn(0, 32)
        for (index in 0 until 4) {
            val take = bits.coerceAtMost(8)
            mask[index] = if (take == 0) 0 else (0xFF shl (8 - take)) and 0xFF
            bits -= take
        }
        return mask
    }

    /** true si el movil esta conectado por Wi-Fi. */
    fun isWifiConnected(context: Context?): Boolean {
        val manager = context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        return runCatching {
            @Suppress("DEPRECATION")
            val info = manager.activeNetworkInfo
            info != null && info.isConnected && info.type == ConnectivityManager.TYPE_WIFI
        }.getOrDefault(false)
    }

    /**
     * MulticastLock: sin el, Android bloquea el trafico multicast en Wi-Fi y
     * el televisor nunca recibe el M-SEARCH.
     */
    class MulticastLock(context: Context) : AutoCloseable {
        private val lock = runCatching {
            val wifi = context.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifi?.createMulticastLock("cloudstream-dlna")?.apply {
                setReferenceCounted(false)
            }
        }.getOrNull()

        /** true si el permiso del host permitio adquirir el bloqueo. */
        var acquired: Boolean = false
            private set

        /**
         * Adquiere el bloqueo de multicast.
         *
         * @return false si CloudStream no concede
         * `CHANGE_WIFI_MULTICAST_STATE`; el descubrimiento SSDP seguira
         * probando broadcast y barrido de subred, pero se podra avisar al
         * usuario de que el rendimiento puede ser peor.
         */
        fun acquire(): Boolean {
            acquired = runCatching {
                val multicastLock = lock ?: return false
                multicastLock.acquire()
                true
            }.onFailure {
                Log.w(TAG, "El host no permite el bloqueo de multicast: ${it.message}")
            }.getOrDefault(false)
            return acquired
        }

        override fun close() {
            if (acquired) {
                runCatching { lock?.release() }
                acquired = false
            }
        }
    }

    /** Direccion de multicast de SSDP. */
    val SSDP_ADDRESS: InetAddress = InetAddress.getByName("239.255.255.250")

    /** Puerto de SSDP. */
    const val SSDP_PORT = 1900
}
