package com.anonimo00.dlnacaster.sync

import android.app.Activity
import android.util.Log
import com.anonimo00.dlnacaster.player.PlayerBridge
import com.anonimo00.dlnacaster.player.ResumeBridge
import com.anonimo00.dlnacaster.soap.AvTransportClient
import com.anonimo00.dlnacaster.upnp.UpnpDevice
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Sincronizacion celular <-> television ("gemelo muteado").
 *
 * Tras un cast exitoso el reproductor del movil sigue reproduciendo pero
 * **muteado**: actua de reloj sincronizado y de control remoto nativo. Asi
 * los botones que ya tiene CloudStream (play/pausa, volver atras/adelantar,
 * barra de progreso) controlan la TV sin aniadir ningun boton nuevo, y las
 * ordenes del control remoto de la TV se reflejan en el movil.
 *
 * - **Movil -> TV**: se sondea el estado del ExoPlayer cada [TICK_MS] y los
 *   cambios de reproduccion/pausa y los saltos de posicion grandes se mandan
 *   por SOAP (Play/Pause/Seek).
 * - **TV -> movil**: cada [TV_POLL_TICKS] se leen estado y posicion de la TV;
 *   la pausa/reanudacion se espeja en el ExoPlayer y la deriva de posicion
 *   (mas de [DRIFT_TOLERANCE_MS]) se corrige moviendo el movil (que esta en
 *   silencio, asi que el salto no se oye).
 * - **Anti bucles**: cada cambio programatico deja una marca de origen
 *   ([ORIGIN_WINDOW_MS]) para que el lado contrario no lo rebote de vuelta.
 * - **Progreso**: cada [RESUME_WRITE_MS] la posicion de la TV se escribe en
 *   el "continuar viendo" de CloudStream ([ResumeBridge]) y cerca del final
 *   el episodio se marca como reproducido.
 *
 * El bucle vive en el scope principal de la UI (las lecturas del ExoPlayer
 * tocan vistas); todo lo de red se manda a [Dispatchers.IO].
 */
class SyncController(
    private val scope: CoroutineScope,
    private val device: UpnpDevice,
    private val activityProvider: () -> Activity?,
    private val callbacks: Callbacks,
) {

    /** Avisos de estado para la UI (siempre en el hilo principal). */
    interface Callbacks {
        /** Estado del transporte de la TV (PLAYING, PAUSED_PLAYBACK...). */
        fun onTvState(state: String)

        /**
         * La TV detuvo o termino la reproduccion por su cuenta.
         *
         * @return true si la sesion debe cerrarse de verdad; false si el
         *         aviso se ignora y la sincronizacion continua (por ejemplo,
         *         cuando hay un re-cast de capitulo en curso: el STOP de la
         *         TV es el final del capitulo anterior, no una desconexion).
         */
        fun onSessionEnded(): Boolean

        /** La TV dejo de responder (apagada, fuera de red...). */
        fun onSessionLost()
    }

    private companion object {
        const val TAG = "DlnaCaster"
        const val TICK_MS = 1_000L

        /** Cada cuantos ticks se consulta a la TV (2 s). */
        const val TV_POLL_TICKS = 2

        /** Derivacion de posicion tolerada antes de corregir (3 s). */
        const val DRIFT_TOLERANCE_MS = 3_000L

        /** Ventana en la que un cambio propio no se rebota al otro lado. */
        const val ORIGIN_WINDOW_MS = 3_000L

        /** Cada cuanto se escribe el progreso en CloudStream (10 s). */
        const val RESUME_WRITE_MS = 10_000L

        /** Lecturas fallidas de la TV antes de dar la sesion por perdida. */
        const val MAX_TV_FAILURES = 5
    }

    private var job: Job? = null

    // Ultimo estado leido del movil (para detectar flancos).
    private var prevPlaying: Boolean? = null
    private var prevPositionMs: Long? = null

    // Marcas de origen (anti bucles).
    private var lastTvCommandMs = 0L
    private var lastPhoneSeekMs = 0L
    private var lastPhonePlayPauseMs = 0L

    // Estado leido de la TV.
    private var lastTvState = ""
    private var stoppedReads = 0
    private var tvFailures = 0
    private var lastResumeWriteMs = 0L
    private var watchedMarked = false
    private var lastPositionMs = 0L
    private var lastDurationMs = 0L

    /** Arranca el sondeo (cancelando cualquier sondeo previo). */
    fun start() {
        stop()
        prevPlaying = null
        prevPositionMs = null
        job = scope.launch { loop() }
    }

    /** Detiene el sondeo. */
    fun stop() {
        job?.cancel()
        job = null
    }

    /**
     * Registra un comando externo (un cast nuevo, un desconectar...): durante
     * [ORIGIN_WINDOW_MS] el controlador no refleja cambios del movil ni
     * corrige derives, para no pelear con la operacion en curso.
     */
    fun noteExternalCommand() {
        lastTvCommandMs = System.currentTimeMillis()
    }

    /** Reinicia las marcas por-episodio al cambiar de contenido. */
    fun resetEpisode() {
        watchedMarked = false
        lastResumeWriteMs = 0L
        stoppedReads = 0
    }

    private suspend fun loop() {
        var tick = 0
        while (true) {
            delay(TICK_MS)
            tick++
            val activity = activityProvider() ?: continue
            try {
                step(activity, tick)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Error en la sincronizacion: ${e.message}")
            }
        }
    }

    private suspend fun step(activity: Activity, tick: Int) {
        val phone = PlayerBridge.playerState(activity) ?: return
        val now = System.currentTimeMillis()

        // ---------- Movil -> TV (flancos y saltos) ----------
        val previousPlaying = prevPlaying
        val previousPosition = prevPositionMs
        prevPlaying = phone.playing
        prevPositionMs = phone.positionMs

        if (previousPlaying != null && previousPlaying != phone.playing &&
            now - lastPhonePlayPauseMs > ORIGIN_WINDOW_MS
        ) {
            sendTvCommand(if (phone.playing) "Play" else "Pause")
        }
        if (previousPosition != null) {
            // Un salto grande no es reproduccion normal: es un seek del
            // usuario (o un cambio de episodio, que ademas re-hace el cast).
            val jump = abs(phone.positionMs - previousPosition)
            if (jump > DRIFT_TOLERANCE_MS + TICK_MS &&
                now - lastPhoneSeekMs > ORIGIN_WINDOW_MS &&
                now - lastTvCommandMs > ORIGIN_WINDOW_MS
            ) {
                sendTvCommand("Seek:" + AvTransportClient.formatUpnpTime(phone.positionMs))
            }
        }

        // ---------- Lectura de la TV ----------
        if (tick % TV_POLL_TICKS != 0) return
        val info = withContext(Dispatchers.IO) {
            AvTransportClient.getTransportInfo(device)
        }
        if (!info.ok) {
            tvFailures++
            if (tvFailures >= MAX_TV_FAILURES) {
                Log.w(TAG, "La TV dejo de responder; se cierra la sesion")
                callbacks.onSessionLost()
                stop()
            }
            return
        }
        tvFailures = 0
        lastTvState = info.state.uppercase()
        callbacks.onTvState(lastTvState)

        // La TV paro/termino? (dos lecturas seguidas para no confundir un
        // TRANSITIONING pasajero con un Stop real). La UI puede ignoralo
        // (re-cast de capitulo en curso): solo se cierra si lo confirma.
        if (lastTvState == "STOPPED" || lastTvState == "NO_MEDIA_PRESENT") {
            stoppedReads++
            if (stoppedReads >= 2 && callbacks.onSessionEnded()) {
                writeResume(activity, force = true)
                stop()
            }
            return
        }
        stoppedReads = 0

        val position = withContext(Dispatchers.IO) {
            AvTransportClient.getPositionInfo(device)
        }
        if (!position.ok) return
        lastPositionMs = position.relTimeMs
        lastDurationMs = position.durationMs

        val atNow = System.currentTimeMillis()

        // ---------- TV -> movil (espejo de estado y de posicion) ----------
        when {
            lastTvState == "PAUSED_PLAYBACK" && phone.playing &&
                atNow - lastPhonePlayPauseMs > ORIGIN_WINDOW_MS -> {
                lastPhonePlayPauseMs = atNow
                PlayerBridge.pauseLocal(activity)
            }

            lastTvState == "PLAYING" && !phone.playing &&
                atNow - lastPhonePlayPauseMs > ORIGIN_WINDOW_MS -> {
                lastPhonePlayPauseMs = atNow
                PlayerBridge.playLocal(activity)
            }

            // La TV manda en la posicion: si el gemelo se desvia, se le
            // alinea (esta muteado, asi que el salto no se nota).
            lastTvState == "PLAYING" && phone.playing &&
                atNow - lastPhoneSeekMs > ORIGIN_WINDOW_MS &&
                atNow - lastTvCommandMs > ORIGIN_WINDOW_MS &&
                abs(position.relTimeMs - phone.positionMs) > DRIFT_TOLERANCE_MS -> {
                lastPhoneSeekMs = atNow
                PlayerBridge.seekLocal(activity, position.relTimeMs)
            }
        }

        // ---------- Progreso hacia CloudStream ----------
        if (atNow - lastResumeWriteMs >= RESUME_WRITE_MS ||
            ResumeBridge.isNearEnd(position.relTimeMs, position.durationMs)
        ) {
            writeResume(activity)
        }
    }

    /** Escribe el progreso de la TV en el "continuar viendo" de CloudStream. */
    private suspend fun writeResume(activity: Activity, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastResumeWriteMs < RESUME_WRITE_MS) return
        lastResumeWriteMs = now
        val refs = PlayerBridge.episodeRefs(activity) ?: return
        val duration = lastDurationMs
        if (duration <= 0) return
        withContext(Dispatchers.IO) {
            ResumeBridge.writeProgress(
                refs.id, lastPositionMs, duration, refs.currentMeta, refs.nextMeta,
            )
            if (!watchedMarked &&
                ResumeBridge.isNearEnd(lastPositionMs, duration)
            ) {
                watchedMarked = true
                ResumeBridge.markWatched(refs.id)
            }
        }
    }

    /** Manda una orden simple a la TV sin bloquear el hilo principal. */
    private suspend fun sendTvCommand(command: String) {
        lastTvCommandMs = System.currentTimeMillis()
        withContext(Dispatchers.IO) {
            when {
                command == "Play" -> AvTransportClient.play(device)
                command == "Pause" -> AvTransportClient.pause(device)
                command.startsWith("Seek:") ->
                    AvTransportClient.seek(device, command.substringAfter("Seek:"))
            }
        }
    }
}