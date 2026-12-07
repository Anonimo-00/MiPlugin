package com.anonimo00.dlnacaster.net

import android.content.Context
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections

/**
 * Utilidades de red: direccion IP local y bloqueo de multicast.
 */
object NetworkUtils {

    /** Direccion IPv4 del movil en la red Wi-Fi (null si no se puede saber). */
    fun localIpAddress(context: Context): String? {
        // La ip que da el WifiManager esta en orden poco habitual (byte
        // menos significativo primero).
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

        fun acquire() {
            runCatching { lock?.acquire() }
        }

        override fun close() {
            runCatching { lock?.release() }
        }
    }

    /** Direccion de multicast de SSDP. */
    val SSDP_ADDRESS: InetAddress = InetAddress.getByName("239.255.255.250")

    /** Puerto de SSDP. */
    const val SSDP_PORT = 1900
}
