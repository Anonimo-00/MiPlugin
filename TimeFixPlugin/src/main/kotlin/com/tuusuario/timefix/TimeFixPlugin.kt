package com.tuusuario.timefix

import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Plugin de respaldo automatico para la linea de tiempo de las descargas.
 *
 * ## Que hace
 *
 * Vigila la carpeta `Downloads/CloudStream` y, cuando aparece un video
 * terminado (`.mp4` o `.ts`), comprueba con
 * [android.media.MediaExtractor] si su indice de tiempos es valido:
 *
 *  - la duracion (`KEY_DURATION`) tiene que ser mayor que cero, y
 *  - tiene que permitir saltar a la mitad del video (`seekTo`) y devolver
 *    una posicion coherente.
 *
 * Si el archivo esta sano **no se toca**. Si esta roto, se **remuxea** con
 * [android.media.MediaMuxer]: se copian las pistas de video y audio tal cual
 * (sin recodificar, sin perder calidad) a un temporal `fixed_nombre.mp4` y se
 * sustituye el original por el reparado.
 *
 * ## Solo APIs nativas
 *
 * No usa FFmpeg ni ninguna libreria externa: todo son las APIs de Android
 * (`MediaExtractor`, `MediaMuxer`, `FileObserver`) y corrutinas de Kotlin.
 */
@CloudstreamPlugin
class TimeFixPlugin : Plugin() {

    private var scope: CoroutineScope? = null

    /** Vigilante actual, para poder cerrar el FileObserver al descargar. */
    private var watcher: DownloadWatcher? = null

    override fun load(context: Context) {
        val app = context.applicationContext
        Log.i(TAG, "Plugin cargado (${app.javaClass.name})")
        // El plugin puede cargarse con la app ya abierta: se arranca aqui
        // para no depender de la activity.
        start(app)
    }

    /** Arranca el vigilante (idempotente). */
    private fun start(context: Context) {
        if (scope != null) return
        val job = SupervisorJob()
        val newScope = CoroutineScope(job + Dispatchers.IO)
        val newWatcher = DownloadWatcher(context)
        scope = newScope
        watcher = newWatcher
        newScope.launch {
            // Contexto de la app: el vigilante no depende de ninguna pantalla.
            newWatcher.start()
        }
    }

    /**
     * CloudStream llama este metodo al recargar o descargar el plugin.
     *
     * Se cancelan todas las corrutinas y se cierra el `FileObserver`; de lo
     * contrario el watcher anterior seguiria consultando el registro y
     * consumiendo bateria durante toda la vida del proceso.
     */
    override fun beforeUnload() {
        watcher?.stopWatching()
        watcher = null
        scope?.cancel()
        scope = null
    }

    companion object {
        private const val TAG = "TimeFix"
    }
}
