package com.anonimo00.listas

import android.app.Activity
import android.util.Log
import android.view.View
import android.view.ViewGroup
import java.util.UUID

/**
 * Fotografía de lo que se esta reproduciendo en CloudStream en este momento.
 *
 * El modulo de listas vive aislado de los demas plugins (cada `.cs3` tiene
 * su propio classloader), asi que no puede reutilizar el puente del plugin
 * DLNA: lee por su cuenta lo necesario del fragment del reproductor, con
 * reflexion y `runCatching` en cada paso. Si una version futura de
 * CloudStream cambia la forma interna, el snapshot sale con los huecos que
 * se puedan y la app sigue funcionando.
 *
 * De [capture] salen los datos para construir un [PlaylistItem]:
 *
 *  - `currentMeta` del fragment (un `ResultEpisode`): la url de la pagina
 *    del contenido (`data`), el proveedor (`apiName`), titulo, temporada,
 *    episodio y tipo. Es lo que permite re-resolver en el site original.
 *  - `currentDownloadedFile` (un `ExtractorUri`): id y uri de la descarga,
 *    si lo que suena es un archivo descargado.
 *  - `currentLink` (un `ExtractorLink`): la url de red sonando ahora, como
 *    recurso de ultimo momento.
 */
object PlayerSnapshot {

    private const val TAG = "MisListas"

    data class Snapshot(
        val title: String,
        val site: String?,
        val siteUrl: String?,
        val season: Int?,
        val episode: Int?,
        val tvType: String?,
        val downloadId: Int?,
        val downloadUri: String?,
        val directUrl: String?,
    )

    /** Convierte la fotografia en un item de lista (con id propio). */
    fun Snapshot.toItem(): PlaylistItem {
        val kind = when {
            episode == 0 || title.contains("especial", true) || title.contains("special", true) ->
                ItemKind.ESPECIAL
            tvType.equals("OVA", ignoreCase = true) -> ItemKind.OVA
            tvType.equals("Movie", ignoreCase = true) ||
                tvType.equals("AnimeMovie", ignoreCase = true) -> ItemKind.PELICULA
            else -> ItemKind.EPISODIO
        }
        return PlaylistItem(
            id = UUID.randomUUID().toString(),
            title = title,
            kind = kind,
            site = site,
            siteUrl = siteUrl,
            season = season,
            episode = episode,
            directUrl = directUrl,
            downloadId = downloadId,
            downloadUri = downloadUri,
        )
    }

    /**
     * Lee lo que se esta reproduciendo. Devuelve null si no hay ningun
     * reproductor con algo sonando (o no se pudo leer nada util).
     */
    fun capture(activity: Activity): Snapshot? {
        val root = activity.window?.decorView
            ?.findViewById<ViewGroup>(android.R.id.content) ?: return null
        val fragment = findPlayerFragment(root) ?: return null

        var site: String? = null
        var siteUrl: String? = null
        var title: String? = null
        var season: Int? = null
        var episode: Int? = null
        var tvType: String? = null
        var downloadId: Int? = null
        var downloadUri: String? = null
        var directUrl: String? = null

        // 1) Metadatos del contenido (ResultEpisode y companhia).
        val meta = readProperty(fragment, "currentMeta")
        if (meta != null) {
            siteUrl = readString(meta, "data")
            site = readString(meta, "apiName")
            title = readString(meta, "name")
            season = readInt(meta, "season")
            episode = readInt(meta, "episode")
            tvType = readText(meta, "tvType")
        }

        // 2) Descarga sonando ahora (ExtractorUri).
        val downloaded = readProperty(fragment, "currentDownloadedFile")
        if (downloaded != null) {
            downloadId = readInt(downloaded, "id")
            downloadUri = readText(downloaded, "uri")
            if (title.isNullOrBlank()) {
                title = readString(downloaded, "name")
                    ?: readString(downloaded, "displayName")
            }
        }

        // 3) Enlace de red sonando ahora (ExtractorLink).
        val link = readProperty(fragment, "currentLink")
        if (link != null) {
            directUrl = readString(link, "url")
        }

        // Titulo de ultimo recurso: los metadatos del propio ExoPlayer.
        if (title.isNullOrBlank()) {
            title = readMediaTitle(root)
        }
        if (title.isNullOrBlank() && downloadUri != null) {
            title = downloadUri.substringAfterLast('/').takeIf { it.isNotBlank() }
        }
        if (title.isNullOrBlank()) {
            Log.d(TAG, "No se pudo leer el titulo de lo que se reproduce")
            return null
        }

        return Snapshot(
            title = title,
            site = site,
            siteUrl = siteUrl,
            season = season,
            episode = episode,
            tvType = tvType,
            downloadId = downloadId,
            downloadUri = downloadUri,
            directUrl = directUrl,
        )
    }

    // ---------------- reflexion ----------------

    /** Campo o getter sin argumentos (recorriendo superclases). */
    private fun readProperty(target: Any, name: String): Any? {
        var clazz: Class<*>? = target.javaClass
        while (clazz != null) {
            val field = clazz.declaredFields.firstOrNull { it.name == name }
            if (field != null) {
                field.isAccessible = true
                return runCatching { field.get(target) }.getOrNull()
            }
            clazz = clazz.superclass
        }
        // Sin campo: puede ser una propiedad con getter (getName/getX).
        val getter = "get" + name.replaceFirstChar { character -> character.uppercaseChar() }
        return runCatching {
            target.javaClass.methods.firstOrNull {
                it.name == getter && it.parameterCount == 0
            }?.invoke(target)
        }.getOrNull()
    }

    private fun readString(target: Any, name: String): String? =
        readProperty(target, name) as? String

    private fun readInt(target: Any, name: String): Int? =
        readProperty(target, name) as? Int

    /** Valor convertido a texto (para enums y objetos Uri). */
    private fun readText(target: Any, name: String): String? =
        readProperty(target, name)?.toString()

    /** Titulo de los metadatos del ExoPlayer (ultimo recurso). */
    private fun readMediaTitle(root: ViewGroup): String? = runCatching {
        val playerView = findPlayerView(root) ?: return null
        val exo = playerView.javaClass.methods
            .firstOrNull { it.name == "getPlayer" && it.parameterCount == 0 }
            ?.invoke(playerView) ?: return null
        val mediaItem = exo.javaClass.methods
            .firstOrNull { it.name == "getCurrentMediaItem" && it.parameterCount == 0 }
            ?.invoke(exo) ?: return null
        val metadata = readProperty(mediaItem, "mediaMetadata") ?: return null
        readString(metadata, "title") ?: readText(metadata, "title")
    }.getOrNull()

    /** El fragment del reproductor que esta en pantalla. */
    private fun findPlayerFragment(root: ViewGroup): Any? {
        val activity = root.context as? Activity ?: return null
        val fragmentManager = runCatching {
            val method = activity.javaClass.methods.firstOrNull {
                it.name == "getSupportFragmentManager" && it.parameterCount == 0
            } ?: return null
            method.invoke(activity)
        }.getOrNull() ?: return null
        val fragments = collectFragments(fragmentManager).filter { isPlayerFragment(it) }
        // Puede haber mas de un fragment de reproductor: se usa el que
        // tenga un player vivo.
        for (fragment in fragments) {
            val player = runCatching {
                fragment.javaClass.methods.firstOrNull {
                    it.name == "getPlayer" && it.parameterCount == 0
                }?.invoke(fragment)
            }.getOrNull()
            if (player != null) return fragment
        }
        return null
    }

    /** true si el fragment es (o hereda de) el fragment del reproductor. */
    private fun isPlayerFragment(fragment: Any): Boolean {
        var clazz: Class<*>? = fragment.javaClass
        while (clazz != null) {
            if (clazz.name.endsWith("AbstractPlayerFragment")) return true
            clazz = clazz.superclass
        }
        return false
    }

    /** Todos los fragments, incluidos los que viven dentro de un NavHost. */
    private fun collectFragments(manager: Any): List<Any> {
        val result = mutableListOf<Any>()
        for (fragment in fragmentsOf(manager)) {
            result.add(fragment)
            // Los fragments anidados (NavHostFragment y companhia) tambien
            // cuentan: se aplanan en la misma lista.
            result.addAll(collectFragments(fragment))
        }
        return result
    }

    /**
     * Fragiles hijos de un objeto: `getFragments()` si es un
     * FragmentManager, o `getChildFragmentManager().getFragments()` si es un
     * Fragment (caso de los fragments anidados en un NavHost).
     */
    private fun fragmentsOf(obj: Any): List<Any> {
        runCatching {
            val direct = noArg(obj, "getFragments") as? List<*>
            if (direct != null) return direct.filterNotNull()
        }
        runCatching {
            val childManager = noArg(obj, "getChildFragmentManager") ?: return emptyList()
            val list = noArg(childManager, "getFragments") as? List<*> ?: return emptyList()
            return list.filterNotNull()
        }
        return emptyList()
    }

    /** Invoca un metodo publico sin argumentos (null si no existe). */
    private fun noArg(target: Any, name: String): Any? = runCatching {
        target.javaClass.methods.firstOrNull {
            it.name == name && it.parameterCount == 0
        }?.invoke(target)
    }.getOrNull()

    /** El PlayerView de media3 (o el de CS3) en pantalla. */
    private fun findPlayerView(root: ViewGroup): View? {
        val queue = ArrayDeque<View>()
        queue.add(root)
        var fallback: View? = null
        while (queue.isNotEmpty()) {
            val view = queue.removeFirst()
            if (view.javaClass.name == "androidx.media3.ui.PlayerView") return view
            if (view.javaClass.name.endsWith("PlayerView") && fallback == null) fallback = view
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) queue.add(view.getChildAt(index))
            }
        }
        return fallback
    }
}