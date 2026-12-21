package com.anonimo00.shared

import android.util.Log
import com.lagradost.cloudstream3.app
import org.json.JSONObject
import java.net.URI
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Resolutor del player SPA de VidHigh (`vidhigh-play.com` y su dominio
 * actual `vidhigh-player.com`).
 *
 * Los mirrors rotados de VidHide (por ejemplo `morencius.com`) ya no publican
 * un JavaScript con `P.A.C.K.E.R.`: redirigen a una SPA que obtiene el HLS
 * mediante un protocolo corto:
 *
 *  1. La SPA obtiene el slug de la ruta final (`/<slug>`).
 *  2. Cifra el slug con AES-128-CBC. La clave se deriva de una tabla de
 *     caracteres Unicode y el IV de otra tabla mas el **hostname** (no la
 *     URL completa).
 *  3. Pide `/api/stream/tracking?c=<cifrado>&transport=body` y recibe la
 *     configuracion del stream cifrada en la cabecera `x-tracking`.
 *  4. Descifra esa cabecera con la misma clave/IV y lee `stream.hls`.
 *
 * El CDN final exige como minimo un `Referer` del player; este resolutor
 * conserva tambien el `Origin` que usa la SPA real.
 */
internal object VidHighPlayer {
    private const val TAG = "VidHighPlayer"
    private val PLAYER_HOSTS = listOf(
        "vidhigh-play.com",
        "vidhigh-player.com",
        "vidhigh-embed.com",
        "vidhigh-stream.com",
    )

    /**
     * Puntos de codepoint de los caracteres que usa el bundle para derivar la
     * clave. Se guardan como numeros para no depender de la representacion
     * UTF-16 de los emojis con selector de variacion.
     */
    private val KEY_CODE_POINTS = intArrayOf(
        0x1D54A, 0x1D53C, 0x1D56E, 0x1D681, 0x1D53C, 0x1D683,
        0x1D4DA, 0x1D4D4, 0x1D4E8, 0x1D7D9, 0x1D7DA, 0x1D7DB,
    )

    /** Puntos de codepoint usados para derivar el IV. */
    private val SALT_CODE_POINTS = intArrayOf(
        0x1F510, 0x1F5DD, 0x1F511, 0x1F6AA, 0x1F6E1, 0x26A1,
    )

    /** Claves de media que publica el player, en orden de preferencia. */
    private val MEDIA_KEYS = listOf("hls", "tiktok", "tiktok_alt", "direct")

    /** true si la URL pertenece al player SPA actual. */
    fun matches(playerUrl: String): Boolean {
        val host = runCatching { URI(playerUrl).host }.getOrNull()?.lowercase() ?: return false
        return PLAYER_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    /**
     * Resuelve la playlist de un player SPA ya redirigido.
     *
     * @param playerUrl URL final del player (`https://vidhigh-player.com/<slug>`).
     * @param referer pagina desde la que se abrio el player.
     */
    suspend fun resolve(
        playerUrl: String,
        referer: String? = null,
    ): List<PackedPlayer.Source> {
        val uri = runCatching { URI(playerUrl) }.getOrNull()
            ?: throw IllegalArgumentException("URL de player invalida: $playerUrl")
        val host = uri.host?.lowercase()
            ?: throw IllegalArgumentException("El player no tiene hostname: $playerUrl")
        val slug = uri.path.orEmpty()
            .split('/')
            .filter { it.isNotBlank() }
            .lastOrNull()
            ?: throw IllegalArgumentException("El player no tiene slug: $playerUrl")
        val origin = "${uri.scheme}://${uri.authority}"
        val encrypted = encrypt(slug, host)
        val trackingUrl = "$origin/api/stream/tracking?c=$encrypted&transport=body"
        val response = app.get(
            trackingUrl,
            headers = buildMap {
                put("Accept", "application/json, text/plain, */*")
                put("Origin", origin)
                put("Referer", playerUrl)
                put("User-Agent", PackedPlayer.DESKTOP_USER_AGENT)
            },
        )
        val payload = response.headers.values("x-tracking").firstOrNull()
            ?: response.headers["x-tracking"]
            ?: throw IllegalStateException(
                "El tracking de $playerUrl no devolvio x-tracking (HTTP ${response.code})",
            )
        if (payload.isBlank()) {
            throw IllegalStateException("El tracking de $playerUrl devolvio x-tracking vacio")
        }
        val plain = decrypt(payload, host)
        val sources = sources(plain, playerUrl)
        Log.i(
            TAG,
            "Reproductor $playerUrl: ${sources.size} fuentes, " +
                "${sources.count { it.isPlaylist }} playlists",
        )
        return sources
    }

    /**
     * Extrae las fuentes del JSON ya descifrado.
     *
     * Es una funcion pura para poder probar el formato real capturado sin
     * depender de la red.
     */
    internal fun sources(plain: String, playerUrl: String): List<PackedPlayer.Source> {
        val root = JSONObject(plain)
        val stream = root.optJSONObject("stream") ?: return emptyList()
        val origin = runCatching { URI(playerUrl) }.getOrNull()?.let {
            "${it.scheme}://${it.authority}"
        }.orEmpty()
        val headers = buildMap {
            if (origin.isNotBlank()) put("Origin", origin)
            put("Referer", playerUrl)
            put("User-Agent", PackedPlayer.DESKTOP_USER_AGENT)
        }
        val found = LinkedHashMap<String, PackedPlayer.Source>()
        for (key in MEDIA_KEYS) {
            val url = stream.optString(key).trim()
            if (!url.startsWith("http://") && !url.startsWith("https://")) continue
            found.putIfAbsent(
                url,
                PackedPlayer.Source(
                    key = key,
                    url = url,
                    referer = playerUrl,
                    headers = headers,
                ),
            )
        }
        return found.values.toList()
    }

    /**
     * Cifra el slug como hace el bundle `index-*.js` del player.
     *
     * Se conserva el parametro de fecha aunque la tabla actual ya ocupa los
     * 32 caracteres de la clave: asi el algoritmo sigue siendo identico al
     * JavaScript si el sitio vuelve a cambiar la longitud de la tabla.
     */
    internal fun encrypt(plain: String, host: String, now: Long = System.currentTimeMillis()): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(cipherKey(now), "AES"),
            IvParameterSpec(cipherIv(host)),
        )
        return cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8)).toHex()
    }

    /** Descifra la cabecera `x-tracking` con el mismo protocolo. */
    internal fun decrypt(payload: String, host: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(cipherKey(), "AES"),
            IvParameterSpec(cipherIv(host)),
        )
        return String(
            cipher.doFinal(payload.hexToBytes()),
            StandardCharsets.UTF_8,
        )
    }

    /** Deriva la clave AES de 128 bits. */
    private fun cipherKey(now: Long = System.currentTimeMillis()): ByteArray {
        val value = buildString {
            KEY_CODE_POINTS.forEach { append(Integer.toHexString(it)) }
            append(Math.floorDiv(now, 86_400_000L).toString(16))
        }.take(32).padEnd(32, '0')
        return value.hexToBytes()
    }

    /** Deriva el IV a partir del hostname, tal y como hace `location.hostname`. */
    private fun cipherIv(host: String): ByteArray {
        val value = buildString {
            SALT_CODE_POINTS.forEach { append(Integer.toHexString(it)) }
            host.toByteArray(StandardCharsets.UTF_8).forEach {
                append((it.toInt() and 0xFF).toString(16).padStart(2, '0'))
            }
        }.take(32).padEnd(32, '0')
        return value.hexToBytes()
    }

    /** Convierte bytes en hexadecimal en minusculas. */
    private fun ByteArray.toHex(): String = joinToString("") {
        (it.toInt() and 0xFF).toString(16).padStart(2, '0')
    }

    /** Convierte una cadena hexadecimal en bytes. */
    private fun String.hexToBytes(): ByteArray {
        require(length % 2 == 0) { "Longitud hexadecimal invalida: ${length / 2}" }
        return ByteArray(length / 2) { index ->
            val start = index * 2
            substring(start, start + 2).toInt(16).toByte()
        }
    }
}
