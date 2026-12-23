package com.anonimo00.dlnacaster.player

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.util.Log
import android.view.View
import android.view.ViewGroup
import com.anonimo00.dlnacaster.media.LocalMedia
import com.anonimo00.dlnacaster.media.PlaybackSource
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager

/**
 * Puente con el reproductor de CloudStream.
 *
 * El reproductor de CS3 es un fragment (`GeneratorPlayer`) que usa un
 * `androidx.media3.ui.PlayerView`. Hay dos objetos distintos y es importante
 * no confundirlos:
 *
 *  - el **ExoPlayer** que sale de `PlayerView.getPlayer()`: es el que
 *    reproduce, pero no sabe si lo que suena es un enlace de internet o una
 *    descarga;
 *  - el **CS3IPlayer** (`AbstractPlayerFragment.getPlayer()`): es el que
 *    guarda `currentLink` (enlace de internet) y `currentDownloadedFile`
 *    (descarga local). Es el que hay que mirar para decidir el modo.
 *
 * Con el CS3IPlayer se decide solo si lo que se reproduce es una descarga
 * (hay que servirlo por HTTP) o un enlace de red (el televisor lo abre
 * directamente).
 *
 * El CS3IPlayer se lee por reflexion para no depender de clases internas que
 * puedan cambiar de una version a otra.
 */
object PlayerBridge {

    private const val TAG = "DlnaCaster"

    /** Esquemas que apuntan a un archivo del propio movil. */
    private val LOCAL_SCHEMES = setOf("file", "content")

    /**
     * Devuelve lo que se esta reproduciendo (null si no se puede saber).
     *
     * Ojo: en el CS3IPlayer `currentLink` y `currentDownloadedFile` **no se
     * limpian** el uno al otro, asi que los dos pueden estar puestos a la vez
     * (por ejemplo, una descarga reproducida despues de un enlace de
     * internet). Por eso la referencia es la URI que esta reproduciendo el
     * ExoPlayer: si esa URI es local, es una descarga; si es de internet, es un
     * enlace.
     */
    fun currentSource(activity: Activity): PlaybackSource? {
        val root = activity.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)
            ?: return null

        val player = findCs3Player(root)
        val playingUri = currentMediaUri(root)
        val playingIsLocal = playingUri?.scheme?.lowercase() in LOCAL_SCHEMES

        if (player != null) {
            // 1) Descarga local (`currentDownloadedFile`).
            val downloaded = readDownloadedFile(player)
            if (downloaded != null &&
                (playingUri == null || playingIsLocal || downloaded.uri == playingUri)
            ) {
                val uri = resolveUri(activity, downloaded) ?: playingUri
                if (uri != null) {
                    // El nombre del archivo (con extension) es lo que da el
                    // tipo MIME; el nombre del capitulo es lo que se muestra.
                    val fileName = downloaded.displayName?.takeIf { it.isNotBlank() }
                        ?: LocalMedia.displayName(activity, uri)
                    val title = downloaded.name?.takeIf { it.isNotBlank() }
                        ?: fileName
                        ?: "Video"
                    return PlaybackSource.Local(
                        name = title,
                        uri = uri,
                        displayName = fileName,
                        relativePath = downloaded.relativePath,
                        basePath = downloaded.basePath,
                    ).also {
                        Log.d(TAG, "Modo: DISCO (descarga local) -> ${it.uri}")
                    }
                }
                Log.d(TAG, "Hay una descarga pero no se ha podido resolver su ruta")
            }

            // 2) Enlace de internet (`currentLink`).
            val link = readCurrentLink(player)
            if (link != null && !playingIsLocal) {
                val url = link.url?.takeIf { it.isNotBlank() }
                    ?: playingUri?.toString()
                if (url != null) {
                    // Con el referer/cabeceras del enlace original: el relay
                    // de retransmision los necesita para que los CDNs lo
                    // acepten.
                    val source = sourceOf(activity, url, link.name, link.referer, link.headers)
                    if (source != null) {
                        Log.d(TAG, "Modo: RED -> ${source.key}")
                        return source
                    }
                }
            }
        }

        // 3) Respaldo: la URI que esta reproduciendo el ExoPlayer.
        if (playingUri == null) return null
        val source = sourceOf(activity, playingUri.toString(), null)
        if (source != null) Log.d(TAG, "Modo por la URI del ExoPlayer -> ${source.key}")
        return source
    }

    /** Pausa la reproduccion local (para no oirla a la vez que en la TV). */
    fun pauseLocal(activity: Activity) {
        val root = activity.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)
            ?: return
        val exo = exoPlayerOf(root) ?: return
        runCatching {
            val method = exo.javaClass.methods.firstOrNull {
                it.name == "pause" && it.parameterCount == 0
            } ?: return
            method.invoke(exo)
        }
    }

    /** Reanuda la reproduccion local. */
    fun playLocal(activity: Activity) {
        val root = activity.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)
            ?: return
        val exo = exoPlayerOf(root) ?: return
        runCatching {
            val method = exo.javaClass.methods.firstOrNull {
                it.name == "play" && it.parameterCount == 0
            } ?: return
            method.invoke(exo)
        }
    }

    /** Mueve la reproduccion local a [positionMs] milisegundos. */
    fun seekLocal(activity: Activity, positionMs: Long) {
        val root = activity.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)
            ?: return
        val exo = exoPlayerOf(root) ?: return
        runCatching {
            val method = exo.javaClass.methods.firstOrNull {
                it.name == "seekTo" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == java.lang.Long.TYPE
            } ?: return
            method.invoke(exo, positionMs)
        }
    }

    /**
     * Silencia el reproductor local dejándolo reproduciendo.
     *
     * Es la pieza central de la sincronizacion "gemelo": con la TV sonando,
     * el movil sigue reproduciendo en silencio asi sus botones nativos de
     * CloudStream (play/pausa/seek) producen cambios de estado que se pueden
     * reflejar en la television, y al desconectar el sonido vuelve solo.
     */
    fun muteLocal(activity: Activity) = setLocalVolume(activity, 0f)

    /** Devuelve el sonido al movil (volumen normal del reproductor). */
    fun unmuteLocal(activity: Activity) = setLocalVolume(activity, 1f)

    /** true si el reproductor local esta muteado (null si no se pudo leer). */
    fun isMutedLocal(activity: Activity): Boolean? {
        val root = activity.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)
            ?: return null
        val exo = exoPlayerOf(root) ?: return null
        return runCatching {
            val method = exo.javaClass.methods.firstOrNull {
                it.name == "getVolume" && it.parameterCount == 0
            } ?: return null
            (method.invoke(exo) as? Float)?.let { it <= 0.01f }
        }.getOrNull()
    }

    private fun setLocalVolume(activity: Activity, volume: Float) {
        val root = activity.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)
            ?: return
        val exo = exoPlayerOf(root) ?: return
        runCatching {
            val method = exo.javaClass.methods.firstOrNull {
                it.name == "setVolume" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == java.lang.Float.TYPE
            } ?: return
            method.invoke(exo, volume)
        }
    }

    /** Estado del reproductor local, para el control de sincronizacion. */
    data class PlayerState(
        /** true si esta reproduciendo (playWhenReady). */
        val playing: Boolean,
        /** Posicion actual en milisegundos. */
        val positionMs: Long,
        /** Duracion del contenido en milisegundos (0 si se desconoce). */
        val durationMs: Long,
        /** true si la reproduccion ha llegado (casi) al final. */
        val atEnd: Boolean,
    )

    /** Lectura del estado del ExoPlayer (null si no hay reproductor). */
    fun playerState(activity: Activity): PlayerState? {
        val root = activity.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)
            ?: return null
        val exo = exoPlayerOf(root) ?: return null
        return runCatching {
            val playing = exo.javaClass.methods
                .firstOrNull { it.name == "getPlayWhenReady" && it.parameterCount == 0 }
                ?.invoke(exo) as? Boolean ?: false
            val position = exo.javaClass.methods
                .firstOrNull { it.name == "getCurrentPosition" && it.parameterCount == 0 }
                ?.invoke(exo) as? Long ?: 0L
            val duration = exo.javaClass.methods
                .firstOrNull { it.name == "getDuration" && it.parameterCount == 0 }
                ?.invoke(exo) as? Long ?: 0L
            PlayerState(
                playing = playing,
                positionMs = position,
                durationMs = duration,
                atEnd = duration > 0 && position >= duration - 1_500,
            )
        }.getOrNull()
    }

    /**
     * Identidad del episodio que se esta reproduciendo, para escribir en el
     * "continuar viendo" / "reproducido" de CloudStream lo que se ve en la TV.
     *
     * Se lee por reflexion del fragment del reproductor (`viewModel.state.
     * generatorState.id` y los campos `currentMeta`/`nextMeta`), igual que el
     * resto del puente: si una version futura de CloudStream cambia la forma
     * interna, esto devuelve null y la integracion se desactiva sin mas.
     */
    data class EpisodeRefs(
        val id: Int?,
        val currentMeta: Any?,
        val nextMeta: Any?,
    )

    fun episodeRefs(activity: Activity): EpisodeRefs? {
        val root = activity.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)
            ?: return null
        val fragment = findPlayerFragment(root) ?: return null
        return runCatching {
            val viewModel = noArgMethod(fragment, "getViewModel")
            val state = viewModel?.let { noArgMethod(it, "getState") }
            val generatorState = state?.let { noArgMethod(it, "getGeneratorState") }
            val id = generatorState?.let { noArgMethod(it, "getId") } as? Int
            val current = noArgMethod(fragment, "getCurrentMeta")
                ?: readFieldAnywhere(fragment, "currentMeta")
            val next = noArgMethod(fragment, "getNextMeta")
                ?: readFieldAnywhere(fragment, "nextMeta")
            EpisodeRefs(id, current, next)
        }.getOrNull()
    }

    /** Invoca un getter sin argumentos (null si no existe o falla). */
    private fun noArgMethod(target: Any, name: String): Any? = runCatching {
        target.javaClass.methods.firstOrNull {
            it.name == name && it.parameterCount == 0
        }?.invoke(target)
    }.getOrNull()

    /** Lee un campo privado recorriendo la jerarquia de superclases. */
    private fun readFieldAnywhere(target: Any, name: String): Any? {
        var clazz: Class<*>? = target.javaClass
        while (clazz != null) {
            val field = clazz.declaredFields.firstOrNull { it.name == name }
            if (field != null) {
                field.isAccessible = true
                return runCatching { field.get(target) }.getOrNull()
            }
            clazz = clazz.superclass
        }
        return null
    }

    /** Clasifica una URL (o URI) segun su esquema. */
    private fun sourceOf(
        context: Context,
        url: String,
        name: String?,
        referer: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): PlaybackSource? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        return when (uri.scheme?.lowercase()) {
            "http", "https" -> PlaybackSource.Network(
                name = name?.takeIf { it.isNotBlank() } ?: "Video",
                url = url,
                referer = referer,
                headers = headers,
            )
            "file", "content" -> {
                val displayName = LocalMedia.displayName(context, uri)
                    ?: uri.lastPathSegment?.substringAfterLast('/')
                    ?: "Video"
                PlaybackSource.Local(
                    name = displayName,
                    uri = uri,
                    displayName = displayName,
                )
            }
            else -> null
        }
    }

    /**
     * Ruta real del archivo descargado.
     *
     * Normalmente ya viene en la `ExtractorUri`, pero si el reproductor todavia
     * no la ha resuelto se le pregunta a CloudStream con el id de la descarga.
     */
    private fun resolveUri(context: Context, downloaded: ExtractorUri): Uri? {
        val uri = downloaded.uri
        if (uri != null && uri.toString().isNotBlank() && uri != Uri.EMPTY) return uri
        val id = downloaded.id ?: return null
        val info = runCatching { VideoDownloadManager.getDownloadFileInfo(context, id) }
            .getOrNull()
        return info?.path
    }

    /** Campo privado `currentDownloadedFile` del CS3IPlayer. */
    private fun readDownloadedFile(player: Any): ExtractorUri? {
        var clazz: Class<*>? = player.javaClass
        while (clazz != null) {
            val field = clazz.declaredFields.firstOrNull { it.name == "currentDownloadedFile" }
            if (field != null) {
                field.isAccessible = true
                return runCatching { field.get(player) as? ExtractorUri }.getOrNull()
            }
            clazz = clazz.superclass
        }
        return null
    }

    /** Campo privado `currentLink` del CS3IPlayer. */
    private fun readCurrentLink(player: Any): ExtractorLink? {
        var clazz: Class<*>? = player.javaClass
        while (clazz != null) {
            val field = clazz.declaredFields.firstOrNull { it.name == "currentLink" }
            if (field != null) {
                field.isAccessible = true
                return runCatching { field.get(player) as? ExtractorLink }.getOrNull()
            }
            clazz = clazz.superclass
        }
        return null
    }

    /**
     * Busca el CS3IPlayer (el `IPlayer` del fragment del reproductor).
     *
     * Ojo: `PlayerView.getPlayer()` devuelve el ExoPlayer, no el CS3IPlayer.
     * El CS3IPlayer vive en el fragment (`AbstractPlayerFragment.getPlayer()`).
     */
    private fun findCs3Player(root: ViewGroup): Any? =
        findPlayerFragment(root)?.let { playerOf(it) }

    /**
     * El fragment del reproductor que esta en pantalla (el que tiene un
     * player vivo). Se expone aparte porque la integracion con el
     * "continuar viendo" necesita el fragment completo (de el salen el id del
     * episodio y los metadatos), no solo el player.
     */
    private fun findPlayerFragment(root: ViewGroup): Any? {
        val activity = root.context as? Activity ?: return null
        val manager = runCatching {
            val method = activity.javaClass.methods.firstOrNull {
                it.name == "getSupportFragmentManager" && it.parameterCount == 0
            } ?: return null
            method.invoke(activity)
        }.getOrNull() ?: return null
        val fragments = collectFragments(manager).filter { isPlayerFragment(it) }
        // Puede haber mas de un fragment de reproductor (por ejemplo, el que
        // se queda en el historial): se usa el que tenga un player vivo.
        for (fragment in fragments) {
            val player = playerOf(fragment)
            if (player != null) {
                Log.d(TAG, "Reproductor encontrado: ${player.javaClass.name}")
                return fragment
            }
        }
        Log.d(TAG, "No se ha encontrado ningun reproductor activo")
        return null
    }

    /** El `IPlayer` (CS3IPlayer) del fragment del reproductor. */
    private fun playerOf(fragment: Any): Any? {
        val methods = fragment.javaClass.methods.filter {
            it.name == "getPlayer" && it.parameterCount == 0
        }
        // Se prefiere el getter del propio AbstractPlayerFragment.
        val method = methods.firstOrNull {
            it.declaringClass.name.endsWith("AbstractPlayerFragment")
        } ?: methods.firstOrNull()
        method ?: return null
        return runCatching { method.invoke(fragment) }.getOrNull()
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

    /** Todos los fragments (incluidos los de los NavHostFragment). */
    private fun collectFragments(manager: Any?): List<Any> {
        if (manager == null) return emptyList()
        val direct = runCatching {
            val method = manager.javaClass.methods.firstOrNull {
                it.name == "getFragments" && it.parameterCount == 0
            } ?: return emptyList()
            method.invoke(manager) as? List<*>
        }.getOrNull().orEmpty()
        val result = mutableListOf<Any>()
        for (fragment in direct) {
            if (fragment == null) continue
            result += fragment
            val child = runCatching {
                val method = fragment.javaClass.methods.firstOrNull {
                    it.name == "getChildFragmentManager" && it.parameterCount == 0
                } ?: return@runCatching null
                method.invoke(fragment)
            }.getOrNull()
            result.addAll(collectFragments(child))
        }
        return result
    }

    /** El ExoPlayer que hay en pantalla (el que reproduce de verdad). */
    private fun exoPlayerOf(root: ViewGroup): Any? {
        val playerView = findPlayerView(root) ?: return null
        return runCatching {
            val method = playerView.javaClass.methods.firstOrNull {
                it.name == "getPlayer" && it.parameterCount == 0
            } ?: return@runCatching null
            method.invoke(playerView)
        }.getOrNull()
    }

    /** Busca el PlayerView de media3 en el arbol de vistas. */
    private fun findPlayerView(root: ViewGroup): View? {
        val queue = ArrayDeque<View>()
        queue.add(root)
        var fallback: View? = null
        while (queue.isNotEmpty()) {
            val view = queue.removeFirst()
            val name = view.javaClass.name
            if (name == "androidx.media3.ui.PlayerView") return view
            if (name.endsWith("PlayerView") && fallback == null) fallback = view
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) queue.add(view.getChildAt(index))
            }
        }
        return fallback
    }

    /** URI que esta reproduciendo el ExoPlayer ahora mismo. */
    private fun currentMediaUri(root: ViewGroup): Uri? {
        val exo = exoPlayerOf(root) ?: return null
        val mediaItem = runCatching {
            val method = exo.javaClass.methods.firstOrNull {
                it.name == "getCurrentMediaItem" && it.parameterCount == 0
            } ?: return@runCatching null
            method.invoke(exo)
        }.getOrNull() ?: return null
        val configuration = runCatching {
            val method = mediaItem.javaClass.methods.firstOrNull {
                it.name == "getLocalConfiguration" && it.parameterCount == 0
            } ?: return@runCatching null
            method.invoke(mediaItem)
        }.getOrNull() ?: return null
        val uri = runCatching {
            val method = configuration.javaClass.methods.firstOrNull {
                it.name == "getUri" && it.parameterCount == 0
            } ?: return@runCatching null
            method.invoke(configuration)
        }.getOrNull() ?: return null
        return runCatching { Uri.parse(uri.toString()) }.getOrNull()
    }
}
