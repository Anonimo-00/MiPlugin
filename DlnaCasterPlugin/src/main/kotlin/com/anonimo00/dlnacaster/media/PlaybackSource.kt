package com.anonimo00.dlnacaster.media

import android.net.Uri

/**
 * Lo que se esta reproduciendo en el movil, separado en los dos casos que
 * importan para enviarlo a un televisor:
 *
 *  - [Network]: un enlace de internet. El televisor lo puede abrir directamente
 *    (no hace falta pasar por el servidor del movil).
 *  - [Local]: un archivo del movil (normalmente una descarga). El televisor no
 *    sabe abrir un `content://` ni un `file://`, asi que hay que publicarlo
 *    por HTTP desde el telefono (ver [com.anonimo00.dlnacaster.http.LocalHttpServer]).
 *
 * El modo se detecta solo: no se le pregunta al usuario.
 */
sealed class PlaybackSource {

    /** Nombre del contenido (es lo que se muestra en el televisor). */
    abstract val name: String

    /**
     * Clave estable del contenido.
     *
     * Sirve para saber si lo que se reproduce ahora es lo mismo que lo que se
     * mando al televisor la ultima vez. Con una URL de red es la propia URL;
     * con un archivo local es la URI del documento (que no cambia aunque se
     * vuelva a crear el reproductor).
     */
    abstract val key: String

    /** Enlace de internet: el televisor lo abre por su cuenta. */
    data class Network(
        override val name: String,
        val url: String,
        val referer: String? = null,
        val headers: Map<String, String> = emptyMap(),
    ) : PlaybackSource() {
        override val key: String get() = "net:$url"
    }

    /** Archivo del movil: hay que servirlo por HTTP. */
    data class Local(
        override val name: String,
        val uri: Uri,
        /** Nombre real del archivo en disco (con extension). */
        val displayName: String? = null,
        /** Carpeta dentro de la carpeta de descargas (relativo). */
        val relativePath: String? = null,
        /** Carpeta de descargas (URI del arbol SAF o ruta). */
        val basePath: String? = null,
        /** Tamano en bytes si se sabe (-1 si no). */
        val length: Long = -1L,
        /** Subtitulo ya localizado (si se sabe). */
        val subtitle: LocalMedia? = null,
    ) : PlaybackSource() {
        override val key: String get() = "local:$uri"

        /** Subtitulo que acompana al video (si lo hay). */
        fun subtitles(context: android.content.Context): LocalMedia? =
            subtitle ?: DownloadLibrary.subtitlesFor(
                context = context,
                relativePath = relativePath,
                basePath = basePath,
                videoName = displayName ?: name,
            )
    }
}
