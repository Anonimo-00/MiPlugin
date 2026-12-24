package com.anonimo00.shared

import com.fasterxml.jackson.databind.ObjectMapper
import org.jsoup.Jsoup
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Fuentes que publica el reproductor Voe. */
internal data class VoeSources(
    /** Playlist HLS (`source`). */
    val source: String?,
    /** MP4 directo (`direct_access_url`). */
    val directAccessUrl: String?,
    /** Nombres de los campos del JSON descifrado (solo diagnostico). */
    val fields: List<String> = emptyList(),
)

/**
 * Lectura y descifrado del payload de Voe.
 *
 * La pagina final del reproductor guarda los datos en un
 * `script[type=application/json]` con la forma `["<payload>"]`. El payload
 * viene cifrado con rot13, sustitucion de patrones, base64, desplazamiento
 * de caracteres (-3), reves y base64 otra vez. El JSON resultante trae
 * `source` (HLS) y `direct_access_url` (MP4).
 *
 * Se usa desde FlixLatam y SoloLatino: el MP4 directo es el unico enlace de
 * estos reproductores que CloudStream puede descargar tal cual.
 */
internal object Voe {
    /** Patrones que separan las partes del payload en la receta rot13. */
    private val PATTERNS = listOf("@$", "^^", "~@", "%?", "*~", "!!", "#&")

    /** Lector JSON independiente del `mapper` de CloudStream (no esta en tests). */
    private val JSON = ObjectMapper()

    /**
     * Contenido cifrado del `script[type=application/json]` de la pagina.
     * Devuelve null si la pagina no lo contiene (por ejemplo, el reto Altcha).
     */
    fun payload(dom: String): String? {
        if (dom.isBlank()) return null
        val data = runCatching {
            Jsoup.parse(dom).selectFirst("script[type=application/json]")
                ?.data()?.trim().orEmpty()
        }.getOrNull().orEmpty()
        if (!data.contains("[\"")) return null
        return data.substringAfter("[\"").substringBeforeLast("\"]")
            .takeIf { it.isNotBlank() }
    }

    /** Descifra el payload. Devuelve null si no se puede interpretar. */
    @OptIn(ExperimentalEncodingApi::class)
    fun decrypt(encrypted: String): VoeSources? {
        val decoded = runCatching {
            val rot = encrypted.map { c ->
                when {
                    c in 'A'..'Z' -> ((c - 'A' + 13) % 26 + 'A'.code).toChar()
                    c in 'a'..'z' -> ((c - 'a' + 13) % 26 + 'a'.code).toChar()
                    else -> c
                }
            }.joinToString("")
            val patterned = PATTERNS.fold(rot) { acc, pattern -> acc.replace(pattern, "_") }
            val first = decodeBase64(patterned.replace("_", ""))
            val shifted = ByteArray(first.size) { i -> (first[i].toInt() - 3).toByte() }
            val reversed = String(shifted.reversedArray(), Charsets.US_ASCII)
            val second = String(decodeBase64(reversed), Charsets.UTF_8)
            JSON.readTree(second)
        }.getOrNull() ?: return null
        val source = decoded.get("source")?.asText()?.takeIf { it.isNotBlank() }
        val mp4 = decoded.get("direct_access_url")?.asText()?.takeIf { it.isNotBlank() }
        return VoeSources(source, mp4, decoded.fieldNames().asSequence().toList())
    }

    /** Decodifica base64 estandar aunque le falte el relleno `=`. */
    @OptIn(ExperimentalEncodingApi::class)
    private fun decodeBase64(value: String): ByteArray {
        val clean = value.filterNot { it.isWhitespace() }
        val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
        return Base64.Default.decode(padded)
    }
}
