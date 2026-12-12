package com.anonimo00.flixlatam

import com.anonimo00.shared.Embed69
import com.lagradost.cloudstream3.app
import org.jsoup.nodes.Element

/** Enlace de reproduccion de un servidor (ya descifrado). */
internal data class FlixLatamLink(
    val name: String,
    val url: String,
    /** Pagina que reproduce el enlace (los extractores de CloudStream la usan como referer). */
    val referer: String,
)

/**
 * Resolutor de enlaces de flixlatam.com.
 *
 * El sitio usa el tema Dooplay, cuyo reproductor (`/vidurl/<id>/`) es una
 * pagina de EMBED69 con la lista de servidores embebida en el HTML: los
 * enlaces van cifrados con AES-256-CBC y la clave se deriva de
 * `LINK_CHALLENGE` + `LINK_SALT`. Todo eso lo resuelve [Embed69], que ademas
 * sabe pasar el reto de Anubis por si el sitio lo activa.
 *
 * Los enlaces resultantes apuntan a reproductores externos (Voe, Streamwish,
 * Vidhide...) que CloudStream ya sabe resolver, asi que se les pasa al
 * extractor que corresponda.
 */
internal object FlixLatamPlayer {
    private const val BASE = "https://flixlatam.com"

    /** Id del contenido en el formato antiguo (`embed.php?customid=<id>`). */
    private val CUSTOM_ID_REGEX = Regex("""customid=([^&"']+)""")

    /**
     * XuPalace cambio de `/embed.php?customid=<id>` a `/video/<id>/`.
     * El dominio ahora redirige a EMBED69, donde el identificador valido se
     * sirve en `/f/<id>`.
     */
    private val XUPALACE_VIDEO_REGEX = Regex(
        """xupalace\.org/video/((?:tt\d+)(?:-[^/?#]+)?)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Resuelve los servidores de una pelicula o de un episodio.
     *
     * @param pageUrl url de la ficha (`/pelicula/...`, `/serie/...` o
     *                `/anime/...`), incluida la de un episodio.
     */
    suspend fun resolve(pageUrl: String): List<FlixLatamLink> {
        val page = app.get(pageUrl).document
        // El sitio ha usado varias formas de reproductor: `/vidurl/<id>/`,
        // `embed69.org/f/<id>/`, `xupalace.org/embed.php?customid=<id>` y
        // `xupalace.org/video/<id>/`. XuPalace redirige ahora a EMBED69, por
        // lo que todas se normalizan al formato vigente `/f/<id>`.
        val playerPath = page
            .selectFirst(
                "iframe[src*=/vidurl/], iframe[src*='embed69.org/f/'], " +
                    "iframe[src*='embed.php?customid='], iframe[src*='xupalace.org']",
            )
            ?.attr("src")
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("No se ha encontrado el reproductor en $pageUrl")
        val playerUrl = normalizePlayer(playerPath)
        val links = Embed69.resolve(playerUrl, pageUrl).map {
            FlixLatamLink(it.name, it.url, it.referer)
        }
        if (links.isEmpty()) {
            throw IllegalStateException(
                "El reproductor $playerUrl no ha devuelto ningun servidor",
            )
        }
        return links
    }

    /**
     * Convierte la url del reproductor al formato de embed69 (`/f/<id>`), que
     * es el que sabe resolver [Embed69].
     */
    private fun normalizePlayer(url: String): String {
        val absolute = if (url.startsWith("http")) url else "$BASE$url"
        val videoId = XUPALACE_VIDEO_REGEX.find(absolute)?.groupValues?.get(1)
        if (!videoId.isNullOrBlank()) return "https://embed69.org/f/$videoId"
        val customId = CUSTOM_ID_REGEX.find(absolute)?.groupValues?.get(1)
        if (!customId.isNullOrBlank()) return "https://embed69.org/f/$customId"
        return absolute
    }
}