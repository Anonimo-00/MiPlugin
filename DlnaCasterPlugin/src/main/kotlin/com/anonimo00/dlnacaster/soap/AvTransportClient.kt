package com.anonimo00.dlnacaster.soap

import android.util.Log
import com.anonimo00.dlnacaster.upnp.UpnpDevice
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Cliente SOAP del servicio AVTransport: es lo que permite mandar al
 * televisor "reproduce esto", "pausa", "para" o "ve a este punto".
 */
object AvTransportClient {

    private const val TAG = "DlnaCaster"

    /** Tipo de servicio SOAP. */
    private const val SERVICE = "urn:schemas-upnp-org:service:AVTransport:1"

    /** Maximo de recuperaciones de la URI antes de devolver el error. */
    private const val MAX_URI_RECOVERIES = 5

    /** Maximo de recuperaciones completas del ciclo Set/Play. */
    private const val MAX_CAST_RECOVERIES = 4

    /** Reintentos adicionales de `Play` cuando el TV devuelve 701. */
    private const val MAX_PLAY_701_RETRIES = 2

    /**
     * Ciclos de "ultimo recurso" (reset + recarga + espera + Play) cuando el
     * transporte sigue rechazando el Play con 402. Los estados sucios del
     * transporte de Samsung pueden tardar unos 30 s en pasar, asi que se
     * encadenan ciclos con pausas crecientes en vez de rendirse al primero.
     */
    private const val MAX_LAST_RESORT_CYCLES = 3

    /** Un candado por televisor: las ordenes SOAP nunca se intercalan. */
    private val castLocks = ConcurrentHashMap<String, Any>()

    /**
     * Resultado de una orden SOAP.
     *
     * Se guarda el codigo HTTP y un trozo de la respuesta, porque muchos
     * televisores contestan con un error que explica el problema (por ejemplo
     * `401 Unauthorized` si hay que autorizar el dispositivo) y asi se puede
     * decir al usuario que ha pasado en lugar de un "no acepto la orden".
     */
    data class Result(
        val ok: Boolean,
        val code: Int,
        /** Primeros caracteres de la respuesta (para diagnostico). */
        val detail: String,
    ) {
        /** Descripcion corta del fallo, para mostrar al usuario. */
        fun explain(): String {
            if (ok) return "ok"
            // El televisor suele decir el motivo dentro del sobre SOAP con un
            // codigo UPnP (`<errorCode>501</errorCode>`): se muestra ese en
            // lugar de un generico "ha rechazado la orden".
            val upnp = upnpError()
            if (upnp != null) return upnp
            return when (code) {
                401, 403 -> "el televisor pide autorizacion: acepta en la tele el " +
                    "aviso de permiso de conexion (HTTP $code)"
                404 -> "el televisor no encuentra el servicio (HTTP 404)"
                500 -> "el televisor ha rechazado la orden (HTTP 500)"
                0 -> "no se ha podido contactar con el televisor"
                else -> "HTTP $code"
            }
        }

        /** Codigo UPnP dentro del sobre SOAP, si el televisor lo ha mandado. */
        internal fun upnpCode(): Int? = Regex("<errorCode>\\s*(\\d+)\\s*</errorCode>")
            .find(detail)?.groupValues?.get(1)?.toIntOrNull()

        /** Codigo y motivo UPnP si el televisor lo ha mandado. */
        private fun upnpError(): String? {
            val codeValue = upnpCode() ?: return null
            val description = Regex("<errorDescription>\\s*([^<]+?)\\s*</errorDescription>")
                .find(detail)?.groupValues?.get(1).orEmpty()
            return if (description.isEmpty()) {
                val translated = UPnP_ERRORS[codeValue]
                if (translated == null) {
                    "error UPnP $codeValue"
                } else {
                    "$translated (error UPnP $codeValue)"
                }
            } else {
                "$description (error UPnP $codeValue)"
            }
        }

        /** true si el fallo es el transporte bloqueado del televisor. */
        internal fun isTransportLocked(): Boolean =
            upnpCode() == 705 || detail.contains("Transport is locked", ignoreCase = true)

        /** Samsung devuelve 402 cuando aun no ha aceptado la URI cargada. */
        internal fun isInvalidArgs(): Boolean = upnpCode() == 402

        /** 701: la transicion todavia no esta disponible. */
        internal fun isTransitionNotAvailable(): Boolean = upnpCode() == 701
    }

    /**
     * Errores de UPnP traducidos al castellano.
     *
     * El 716 ("Resource not found") es el mas habitual cuando el
     * televisor no consigue abrir el video, y el 701 ("Transition not
     * available") cuando se le pide reproducir antes de tiempo.
     */
    private val UPnP_ERRORS = mapOf(
        401 to "el televisor no reconoce la accion",
        402 to "el televisor no ha entendido la orden",
        501 to "el televisor no admite esa accion",
        600 to "el contenido no es valido para el televisor",
        701 to "el televisor todavia no puede reproducir",
        702 to "el canal de reproducecion esta ocupado",
        703 to "el contenido no se puede reproducir",
        704 to "el contenido no se puede reproducir en este formato",
        705 to "el transporte del televisor esta bloqueado",
        714 to "el tipo MIME del contenido no es valido",
        716 to "el televisor no encuentra el video",
        718 to "la instancia de reproduccion no existe",
    )

    /**
     * Pone en cola un video (SetAVTransportURI).
     *
     * @param device televisor destino.
     * @param mediaUrl url http del video (la del servidor local).
     * @param title nombre del video.
     * @param subtitleUrl url del subtitulo (opcional).
     * @param mimeType tipo real del contenido (el televisor lo usa para saber
     *        que formato es: si no coincide, se niega a reproducirlo).
     */
    fun setUri(
        device: UpnpDevice,
        mediaUrl: String,
        title: String,
        subtitleUrl: String? = null,
        mimeType: String = "application/octet-stream",
    ): Result {
        // Codificar la URL para UPnP: algunos televisores Samsung Tizen OS
        // rechazan con error 402 el guion bajo en el camino. Se aplica como
        // compatibilidad especifica de Samsung; los espacios y demas
        // caracteres se codifican segun RFC 3986.
        val encodedUrl = encodeUrlForUpnp(mediaUrl)
        val didl = didlLite(encodedUrl, title, subtitleUrl, mimeType)
        val body = envelope(
            "SetAVTransportURI",
            "<InstanceID>0</InstanceID>" +
                "<CurrentURI>${escape(encodedUrl)}</CurrentURI>" +
                "<CurrentURIMetaData>${escape(didl)}</CurrentURIMetaData>",
        )
        return send(device, "SetAVTransportURI", body)
    }

    /**
     * Variante minima de SetAVTransportURI sin DIDL-Lite.
     *
     * Se usa como reserva cuando el televisor devuelve 402 con los
     * metadatos completos. El AllShare Server de Samsung acepta esta forma
     * y al menos puede inferir el formato al abrir la URL.
     */
    private fun setUriWithoutMetadata(device: UpnpDevice, mediaUrl: String): Result {
        val encodedUrl = encodeUrlForUpnp(mediaUrl)
        val body = envelope(
            "SetAVTransportURI",
            "<InstanceID>0</InstanceID>" +
                "<CurrentURI>${escape(encodedUrl)}</CurrentURI>" +
                "<CurrentURIMetaData></CurrentURIMetaData>",
        )
        return send(device, "SetAVTransportURI", body)
    }

    /**
     * Carga la URI y recupera los fallos de estado de Samsung.
     *
     * - 705: el transporte anterior sigue bloqueado. Se vacia y se vuelve a
     *   cargar la URI **antes** de intentar reproducir.
     * - 701: el televisor aun no admite la transicion. Se espera y se reintenta.
     * - 402: el Samsung no admite el DIDL-Lite. Se reintenta sin metadatos.
     *
     * La variante sin metadatos se conserva durante todas las recuperaciones:
     * un 705 posterior no debe devolver el DIDL-Lite que ya habia rechazado.
     */
    private fun loadUri(
        device: UpnpDevice,
        mediaUrl: String,
        title: String,
        subtitleUrl: String?,
        mimeType: String,
        allowMetadata: Boolean = true,
    ): UriRecovery = recoverUriState(
        allowMetadata = allowMetadata,
        setUri = { withMetadata ->
            if (withMetadata) {
                setUri(device, mediaUrl, title, subtitleUrl, mimeType)
            } else {
                setUriWithoutMetadata(device, mediaUrl)
            }
        },
        resetTransport = { resetTransport(device) },
    )

    /**
     * Maquina de recuperacion de `SetAVTransportURI`.
     *
     * Se separa de la red para poder probar todas las transiciones en la JVM.
     */
    internal fun recoverUri(
        allowMetadata: Boolean = true,
        setUri: (Boolean) -> Result,
        resetTransport: () -> Boolean,
        wait: (Long) -> Unit = { milliseconds ->
            runCatching { Thread.sleep(milliseconds) }
        },
    ): Result = recoverUriState(
        allowMetadata = allowMetadata,
        setUri = setUri,
        resetTransport = resetTransport,
        wait = wait,
    ).result

    /** Maquina de recuperacion que conserva si el DIDL-Lite sigue activo. */
    internal fun recoverUriState(
        allowMetadata: Boolean = true,
        setUri: (Boolean) -> Result,
        resetTransport: () -> Boolean,
        wait: (Long) -> Unit = { milliseconds ->
            runCatching { Thread.sleep(milliseconds) }
        },
    ): UriRecovery {
        var useMetadata = allowMetadata
        var result = setUri(useMetadata)
        var recoveries = 0
        while (!result.ok && recoveries < MAX_URI_RECOVERIES) {
            recoveries++
            when {
                result.isTransportLocked() -> {
                    if (!resetTransport()) return UriRecovery(result, useMetadata)
                    wait(600)
                    result = setUri(useMetadata)
                }

                result.isTransitionNotAvailable() -> {
                    wait(900)
                    result = setUri(useMetadata)
                }

                result.isInvalidArgs() && useMetadata -> {
                    useMetadata = false
                    wait(700)
                    result = setUri(false)
                }

                else -> return UriRecovery(result, useMetadata)
            }
        }
        return UriRecovery(result, useMetadata)
    }

    /**
     * Envia un video al televisor y lo pone a reproducir.
     *
     * El orden es importante: primero se para lo que estuviera sonando,
     * luego se pone la URI y por ultimo se manda `Play`. Si despues de poner
     * la URI se vacia el transporte, el televisor se queda sin contenido y
     * contesta "402 Invalid Args" al `Play`.
     *
     * @return el resultado de `SetAVTransportURI` y el de `Play`.
     */
    fun cast(
        device: UpnpDevice,
        mediaUrl: String,
        title: String,
        subtitleUrl: String? = null,
        mimeType: String = "application/octet-stream",
    ): Pair<Result, Result> {
        val lock = lockFor(device)
        return synchronized(lock) {
            castLocked(device, mediaUrl, title, subtitleUrl, mimeType)
        }
    }

    /**
     * Devuelve el candado de un televisor sin usar `computeIfAbsent`.
     *
     * Ese metodo de `ConcurrentHashMap` solo existe desde API 24 y el plugin
     * admite API 21. La segunda comprobacion, dentro del monitor del mapa,
     * garantiza que doscasts simultaneos compartan exactamente el mismo
     * candado.
     */
    private fun lockFor(device: UpnpDevice): Any {
        val key = device.controlUrl
        castLocks[key]?.let { return it }
        return synchronized(castLocks) {
            castLocks[key] ?: Any().also { castLocks[key] = it }
        }
    }

    /** Resultado de cargar la URI y si se mantiene el DIDL-Lite. */
    internal data class UriRecovery(
        val result: Result,
        val allowMetadata: Boolean,
    )

    /** Resultado de la recuperacion del ciclo Set/Play. */
    internal data class PlayRecovery(
        val set: Result,
        val play: Result,
        val allowMetadata: Boolean,
    )

    /**
     * Recupera el ciclo Set/Play sin depender de la red.
     *
     * - 402: se recarga sin DIDL-Lite.
     * - 701: se espera y se vuelve a fijar la URI.
     * - 705: se vacia el transporte y **despues** se vuelve a fijar la URI.
     *
     * Separar la maquina permite comprobar en la JVM el orden de las
     * operaciones, que es la parte que fallaba en los Televisores Samsung.
     */
    internal fun recoverPlayCycle(
        playOnce: () -> Result,
        reloadUri: (Boolean) -> UriRecovery,
        resetTransport: () -> Boolean,
        allowMetadata: Boolean = true,
        wait: (Long) -> Unit = { milliseconds ->
            runCatching { Thread.sleep(milliseconds) }
        },
    ): PlayRecovery {
        var metadata = allowMetadata
        var set = Result(true, 200, "")
        var play = playOnce()
        var recoveries = 0
        while (!play.ok && recoveries < MAX_CAST_RECOVERIES) {
            recoveries++
            when {
                play.isInvalidArgs() && metadata -> {
                    metadata = false
                    wait(700)
                    val loaded = reloadUri(metadata)
                    set = loaded.result
                    metadata = loaded.allowMetadata
                    if (!set.ok) return PlayRecovery(set, play, metadata)
                    wait(1_200)
                    play = playOnce()
                }

                play.isTransitionNotAvailable() -> {
                    wait(900)
                    val loaded = reloadUri(metadata)
                    set = loaded.result
                    metadata = loaded.allowMetadata
                    if (!set.ok) return PlayRecovery(set, play, metadata)
                    wait(1_200)
                    play = playOnce()
                }

                play.isTransportLocked() -> {
                    if (!resetTransport()) break
                    val loaded = reloadUri(metadata)
                    set = loaded.result
                    metadata = loaded.allowMetadata
                    if (!set.ok) return PlayRecovery(set, play, metadata)
                    wait(1_000)
                    play = playOnce()
                }

                else -> break
            }
        }
        return PlayRecovery(set, play, metadata)
    }

    /** Implementacion de [cast]; se ejecuta bajo el candado del televisor. */
    private fun castLocked(
        device: UpnpDevice,
        mediaUrl: String,
        title: String,
        subtitleUrl: String?,
        mimeType: String,
    ): Pair<Result, Result> {
        // Samsung (AllShare/Tizen): un SetAVTransportURI con metadatos DIDL
        // falla con HTTP 500 y deja el transporte en un estado roto del que
        // solo sale un SetAVTransportURI con la URI VACIA: hasta entonces
        // todo contesta 402, incluso GetTransportInfo (verificado en un
        // Samsung Tizen real el 2026-12-21). Por eso el reset va SIEMPRE
        // primero y los metadatos se omiten desde el principio.
        if (isSamsung(device)) {
            resetTransport(device)
        } else {
            // Parar lo anterior: el Samsung bloquea el transporte mientras
            // carga lo que tenia puesto (error 705). Se espera a que termine
            // la transicion antes de mandar la URI nueva.
            runCatching { stop(device) }
            pause(700)
        }

        // `allowMetadata` solo se desactiva cuando el TV rechaza 402 (o en
        // Samsung, desde el inicio). Se conserva en las siguientes
        // recuperaciones: un 705 no debe volver a introducir el DIDL-Lite que
        // ya estaba rechazando.
        var allowMetadata = !isSamsung(device)
        var initialLoad = loadUri(
            device, mediaUrl, title, subtitleUrl, mimeType, allowMetadata,
        )
        if (!initialLoad.result.ok) {
            // Fallo puntual (705/701 residual del estado anterior): una vez
            // mas con el transporte limpio suele bastar.
            resetTransport(device)
            initialLoad = loadUri(
                device, mediaUrl, title, subtitleUrl, mimeType, allowMetadata,
            )
        }
        var set = initialLoad.result
        allowMetadata = initialLoad.allowMetadata
        if (!set.ok) return set to set

        // El TV necesita tiempo para descargar y validar la URI (hace HEAD y
        // GET antes de aceptar el Play). Se sondea su estado en vez de esperar
        // un fijo: en los Tizen 900 ms no bastan y el Play falla con 402.
        waitForReady(device)

        val recovery = recoverPlayCycle(
            playOnce = { playWhenReady(device) },
            reloadUri = { withMetadata ->
                loadUri(
                    device,
                    mediaUrl,
                    title,
                    subtitleUrl,
                    mimeType,
                    withMetadata,
                )
            },
            resetTransport = { resetTransport(device) },
            allowMetadata = allowMetadata,
            wait = { pause(it) },
        )
        set = recovery.set
        var play = recovery.play

        // Ultimo recurso: el Play sigue rechazado con 402 (o un 400 del
        // transporte) sin metadatos de por medio = el transporte esta sucio
        // (tipico despues de un cast fallido anterior) o el televisor aun se
        // esta recuperando. Esos estados pueden tardar unos 30 s en pasar,
        // asi que se encadenan ciclos de reset + recarga + espera + Play con
        // pausas crecientes en vez de rendirse al primer intento.
        var cycles = 0
        while (
            !play.ok &&
            !recovery.allowMetadata &&
            (play.isInvalidArgs() || play.code == 400) &&
            cycles < MAX_LAST_RESORT_CYCLES
        ) {
            cycles++
            Log.w(
                TAG,
                "El Play sigue fallando (" + play.explain() + "); " +
                    "ciclo de recuperacion $cycles/$MAX_LAST_RESORT_CYCLES",
            )
            resetTransport(device)
            pause(1_000L * cycles)
            val reloaded = loadUri(
                device, mediaUrl, title, subtitleUrl, mimeType, false,
            )
            if (reloaded.result.ok) {
                waitForReady(device)
                val retry = playWhenReady(device)
                if (retry.ok) {
                    set = reloaded.result
                    play = retry
                }
            }
        }
        return set to play
    }

    /**
     * Estados del transporte en los que el televisor admite el `Play`.
     *
     * Tras un `SetAVTransportURI` correcto el TV pasa por TRANSITIONING
     * mientras abre la URL y termina en STOPPED: ese es el momento de pedir
     * la reproduccion.
     */
    private val READY_STATES = setOf("STOPPED", "NO_MEDIA_PRESENT")

    /**
     * Espera a que el televisor este listo para el `Play` sondeando
     * [getTransportInfo].
     *
     * Si el sondeo falla o el TV no llega a estar listo en [timeoutMs] se
     * continua igualmente: es preferible un Play arriesgado (que las
     * recuperaciones de [recoverPlayCycle] pueden corregir) a no reproducir
     * nada.
     */
    private fun waitForReady(
        device: UpnpDevice,
        timeoutMs: Long = 8_000,
        stepMs: Long = 500,
    ) {
        // Margen fijo inicial: el estado puede tardar un instante en pasar de
        // NO_MEDIA_PRESENT al que refleja la URI ya cargada.
        pause(600)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val info = getTransportInfo(device)
            // Un sondeo con error es transitorio mientras el televisor se
            // recupera (un transporte sucio hace que todo responda 400/402):
            // se sigue sondeando hasta el deadline en vez de rendirse, porque
            // puede volver a responder en cualquier sondteo.
            if (info.ok && info.state.uppercase() in READY_STATES) return
            pause(stepMs)
        }
    }

    /** Estado del transporte que devuelve `GetTransportInfo`. */
    data class TransportInfo(
        val ok: Boolean,
        /** STOPPED, PLAYING, PAUSED_PLAYBACK, TRANSITIONING, NO_MEDIA_PRESENT... */
        val state: String,
    )

    /** Posicion y pista que devuelve `GetPositionInfo`. */
    data class PositionInfo(
        val ok: Boolean,
        /** Posicion actual en milisegundos (RelTime). */
        val relTimeMs: Long,
        /** Duracion total de la pista en milisegundos (TrackDuration). */
        val durationMs: Long,
        /** URI de la pista cargada (TrackURI). */
        val trackUri: String,
    )

    /** Consulta el estado del transporte (lectura, no modifica nada). */
    fun getTransportInfo(device: UpnpDevice): TransportInfo {
        val result = send(
            device, "GetTransportInfo", "<InstanceID>0</InstanceID>",
            detailLimit = 1_000,
        )
        if (!result.ok) return TransportInfo(false, "")
        return TransportInfo(true, parseTag(result.detail, "CurrentTransportState"))
    }

    /** Consulta la posicion de reproduccion (lectura, no modifica nada). */
    fun getPositionInfo(device: UpnpDevice): PositionInfo {
        val result = send(
            device, "GetPositionInfo", "<InstanceID>0</InstanceID>",
            detailLimit = 8_000,
        )
        if (!result.ok) return PositionInfo(false, 0, 0, "")
        return PositionInfo(
            ok = true,
            relTimeMs = parseUpnpTime(parseTag(result.detail, "RelTime")),
            durationMs = parseUpnpTime(parseTag(result.detail, "TrackDuration")),
            trackUri = parseTag(result.detail, "TrackURI"),
        )
    }

    /** Valor del primer elemento `<tag>...</tag>` del sobre SOAP. */
    internal fun parseTag(xml: String, tag: String): String =
        Regex("<$tag>\\s*([^<]*?)\\s*</$tag>").find(xml)?.groupValues?.get(1).orEmpty()

    /** Formatea milisegundos como tiempo UPnP `h:mm:ss` (lo pide el Seek). */
    internal fun formatUpnpTime(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val hours = total / 3600
        val minutes = (total % 3600) / 60
        val seconds = total % 60
        return String.format(java.util.Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    }

    /**
     * Convierte un tiempo UPnP (`h:mm:ss` o `h:mm:ss.SSS`) a milisegundos.
     *
     * Los televisores contestan `GetPositionInfo` con ese formato (y a veces
     * con centésimas en vez de milisegundos); cualquier forma invalida
     * devuelve 0 en lugar de lanzar excepcion.
     */
    internal fun parseUpnpTime(value: String): Long {
        val trimmed = value.trim()
        if (trimmed.isEmpty() || trimmed == "0" ) return 0
        val parts = trimmed.split(":")
        if (parts.isEmpty() || parts.size > 3) return 0
        return try {
            when (parts.size) {
                1 -> parts[0].trim().toDouble() * 1000.0
                2 -> parts[0].trim().toDouble() * 60_000.0 + parts[1].trim().toDouble() * 1000.0
                else -> parts[0].trim().toDouble() * 3_600_000.0 +
                    parts[1].trim().toDouble() * 60_000.0 +
                    parts[2].trim().toDouble() * 1000.0
            }.toLong()
        } catch (_: NumberFormatException) {
            0
        }
    }

    /**
     * Libera el transporte del televisor.
     *
     * Los televisores Samsung (Tizen) **bloquean el transporte** despues de
     * reproducir: el siguiente `Play` responde `705 Transport is locked` y no
     * se desbloquea hasta que pasa un tiempo (unos 30 s) o hasta que se le
     * vacia la URI.
     *
     * La forma de desbloquearlo es mandarle un `SetAVTransportURI` con la URI
     * **vacia**: el televisor pasa a `NO_MEDIA_PRESENT` y acepta el siguiente
     * `Play`. Se hace un `Stop` antes, para que suene a limpo.
     *
     * @return true si el transporte ha quedado libre.
     */
    fun resetTransport(device: UpnpDevice): Boolean {
        // Para primero: si no, el televisor ignora el vaciado. Samsung aplica
        // el Stop de forma asincrona, por lo que hay que esperar antes de
        // mandar la URI vacia.
        runCatching { send(device, "Stop", "<InstanceID>0</InstanceID>") }
        pause(700)
        val empty = envelope(
            "SetAVTransportURI",
            "<InstanceID>0</InstanceID>" +
                "<CurrentURI></CurrentURI>" +
                "<CurrentURIMetaData></CurrentURIMetaData>",
        )
        var result: Result
        var attempts = 0
        do {
            result = send(device, "SetAVTransportURI", empty)
            if (result.ok) {
                // El televisor tarda un instante en aplicar el vaciado.
                pause(600)
                return true
            }
            attempts++
            if (
                attempts < MAX_URI_RECOVERIES &&
                (result.isTransitionNotAvailable() || result.isTransportLocked())
            ) {
                Log.w(TAG, "El vaciado devolvio ${result.upnpCode() ?: result.code}; se reintenta")
                pause(900)
            }
        } while (attempts < MAX_URI_RECOVERIES)
        Log.w(TAG, "No se pudo liberar el transporte: ${result.explain()}")
        return false
    }

    /**
     * Empieza la reproduccion.
     *
     * Reintenta una vez cuando el televisor todavia no ha preparado el
     * contenido (UPnP 701/402). No vacia el transporte: esa operacion solo
     * la realiza [cast], que puede restaurar la URI despues.
     */
    fun play(device: UpnpDevice): Result {
        val first = playOnce(device)
        if (first.ok) return first
        // Solo tiene sentido reintentar si el problema es de estado (701) o
        // si el Content-Type de la respuesta no ha podido leerse.
        if (first.isTransitionNotAvailable() || first.isInvalidArgs()) {
            pause(800)
            return playOnce(device)
        }
        return first
    }

    /** Envia una sola orden Play, sin reintentos ni cambios de transporte. */
    private fun playOnce(device: UpnpDevice): Result =
        send(device, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")

    /**
     * Ejecuta `Play` esperando cuando el TV responde 701.
     *
     * 701 significa que la transicion aun no esta disponible; repetir la
     * misma orden tras una pausa es seguro y evita vaciar el transporte.
     */
    private fun playWhenReady(device: UpnpDevice): Result =
        playWhenReady({ playOnce(device) })

    /** Maquina de reintento de `Play` separada de la red para poder probarla. */
    internal fun playWhenReady(
        playOnce: () -> Result,
        wait: (Long) -> Unit = { milliseconds ->
            runCatching { Thread.sleep(milliseconds) }
        },
    ): Result {
        var result = playOnce()
        var retries = 0
        while (
            !result.ok &&
            result.isTransitionNotAvailable() &&
            retries < MAX_PLAY_701_RETRIES
        ) {
            retries++
            wait(900)
            result = playOnce()
        }
        return result
    }

    /** Espera breve entre ordenes que dependen del estado del televisor. */
    private fun pause(milliseconds: Long) {
        runCatching { Thread.sleep(milliseconds) }
    }

    /** Pausa la reproduccion. */
    fun pause(device: UpnpDevice): Result =
        send(device, "Pause", "<InstanceID>0</InstanceID>")

    /** Para la reproduccion. */
    fun stop(device: UpnpDevice): Result =
        send(device, "Stop", "<InstanceID>0</InstanceID>")

    /**
     * Salta a un punto de la reproduccion.
     *
     * @param target tiempo en formato `h:mm:ss` (o `mm:ss`).
     */
    fun seek(device: UpnpDevice, target: String): Result =
        send(
            device,
            "Seek",
            "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>${escape(target)}</Target>",
        )

    /** Metadatos DIDL-Lite que entiende el televisor. */
    internal fun didlLite(
        mediaUrl: String,
        title: String,
        subtitleUrl: String?,
        mimeType: String,
    ): String {
        val captions = subtitleUrl?.let { captionInfo(it) }.orEmpty()
        val secNamespace = if (captions.isNotEmpty()) {
            "xmlns:sec=\"http://www.sec.co.kr/\" "
        } else {
            ""
        }
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
            "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" " +
            secNamespace +
            "<item id=\"0\" parentID=\"-1\" restricted=\"false\">" +
            "<dc:title>${escape(title.take(200))}</dc:title>" +
            "<upnp:class>object.item.videoItem</upnp:class>" +
            "<res protocolInfo=\"http-get:*:${escape(mimeType)}:*\">${escape(mediaUrl)}</res>" +
            captions +
            "</item>" +
            "</DIDL-Lite>"
    }

    /**
     * Metadatos de subtitulo que aceptan los televisores Samsung.
     *
     * Si el formato no es uno de los que admite `captionInfoEx`, se omite el
     * subtitulo en lugar de declararlo como SRT: un television estricto
     * puede rechazar todo el item por esa metadata incorrecta.
     */
    private fun captionInfo(subtitleUrl: String): String? {
        val path = subtitleUrl.substringBefore('?').substringBefore('#')
        val extension = path.substringAfterLast('.', "").lowercase()
        val type = when (extension) {
            "srt" -> "srt"
            "vtt" -> "vtt"
            "smi" -> "smi"
            else -> return null
        }
        return "<sec:captionInfoEx sec:type=\"$type\">" +
            "${escape(encodeUrlForUpnp(subtitleUrl))}</sec:captionInfoEx>"
    }

    /** Envoltura SOAP de una accion. */
    private fun envelope(action: String, body: String): String =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body>" +
            "<u:$action xmlns:u=\"$SERVICE\">$body</u:$action>" +
            "</s:Body>" +
            "</s:Envelope>"

    /**
     * Envia la peticion SOAP al controlURL del televisor.
     *
     * [detailLimit] limita cuantos caracteres de la respuesta se guardan en
     * [Result.detail]. Los fallos SOAP son cortos, pero las respuestas de
     * lectura (GetPositionInfo lleva el DIDL completo de la pista) pueden ser
     * largas: para ellas se pasa un limite mayor.
     */
    private fun send(
        device: UpnpDevice,
        action: String,
        body: String,
        detailLimit: Int = 400,
    ): Result = runCatching {
        // Sin proxy: el televisor esta en la red local y un proxy configurado
        // en la app no sabria llegar hasta el.
        val connection = (URL(device.controlUrl).openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8_000
            readTimeout = 8_000
            doOutput = true
            setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            // La cabecera SOAPACTION tiene que ir entre comillas dobles
            // (SOAP 1.1, seccion 6.1): sin ellas el SDK de Samsung responde
            // HTTP 500 sin llegar siquiera a leer la orden, y por eso no
            // aparece en la tele el aviso de "permitir o negar" la conexion.
            setRequestProperty("SOAPACTION", "\"$SERVICE#$action\"")
            setRequestProperty("User-Agent", userAgentOf(device))
            setRequestProperty("Connection", "close")
        }
        try {
            val bytes = body.toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { output: OutputStream -> output.write(bytes) }
            val code = connection.responseCode
            val response = runCatching {
                (if (code in 200..299) connection.inputStream else connection.errorStream)
                    ?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
            }.getOrDefault("")
            // HTTP 200 no implica exito: un Samsung con el transporte atascado
            // puede contestar "OK" con un UPnPError 402 dentro. Confiar solo
            // en el codigo daria un exito falso y el Play fallaria en cadena.
            val ok = code in 200..299 && !isFaultBody(response)
            // El fallo se registra entero (hasta 600 chars): el sobre SOAP trae
            // el codigo UPnP y la descripcion exacta del rechazo, y truncarlo
            // antes dejaba el diagnostico a ciegas.
            Log.d(TAG, "SOAP $action -> $code ${if (!ok) response.take(600) else ""}")
            Result(ok, code, response.take(detailLimit))
        } finally {
            connection.disconnect()
        }
    }.onFailure {
        Log.w(TAG, "Fallo la orden SOAP $action: ${it.message}")
    }.getOrElse { Result(false, 0, it.message.orEmpty()) }

    /**
     * true si el cuerpo de la respuesta es una falla SOAP.
     *
     * [send] la usa para no fiarse solo del codigo HTTP: un televisor con el
     * transporte atascado puede responder 200 con un `UPnPError` dentro.
     */
    internal fun isFaultBody(body: String): Boolean =
        body.contains("<s:Fault", ignoreCase = true) ||
            body.contains("<UPnPError", ignoreCase = true) ||
            body.contains("<faultcode", ignoreCase = true)

    /**
     * true si la TV rechaza hasta una lectura inocente (GetTransportInfo) con
     * 402 "Invalid Args".
     *
     * Es la senal de que la TV esta apagada de verdad (la espera de red no
     * activa el reproductor) o de que el transporte esta atascado: ninguna
     * secuencia de ordenes funcionara hasta que el usuario la encienda con el
     * control remoto.
     */
    fun tvRejectingEverything(device: UpnpDevice): Boolean {
        val info = send(
            device, "GetTransportInfo", "<InstanceID>0</InstanceID>",
            detailLimit = 400,
        )
        return !info.ok && info.isInvalidArgs()
    }

    /**
     * Prefijos de modelo de los televisores Samsung (UN40..., QN90...,
     * TU70..., UE55...): sirven para reconocerlos aunque el descriptor no
     * traiga el fabricante.
     */
    private val SAMSUNG_TV_MODEL = Regex("^(UN|QA|QN|TU|UE)\\d", RegexOption.IGNORE_CASE)

    /**
     * true si el dispositivo es (o parece ser) un televisor Samsung.
     *
     * Los Samsung (AllShare/Tizen) tienen rarezas verificadas que obligan a
     * tratarlos aparte: rechazan con HTTP 500 el `SetAVTransportURI` con
     * metadatos DIDL y dejan el transporte en un estado roto hasta que una URI
     * vacia lo limpia; ademas necesitan validar la URL (HEAD/GET) antes de
     * aceptar el `Play`.
     */
    internal fun isSamsung(device: UpnpDevice): Boolean =
        device.manufacturer?.contains("Samsung", ignoreCase = true) == true ||
            device.modelName?.let { SAMSUNG_TV_MODEL.containsMatchIn(it) } == true ||
            device.friendlyName.contains("Samsung", ignoreCase = true) ||
            device.server?.contains("Samsung", ignoreCase = true) == true

    /**
     * User-Agent que se manda al televisor.
     *
     * Los televisores Samsung (AllShare Server) ignoran las peticiones cuyo
     * User-Agent no sea uno de los suyos: contestan HTTP 500 a cualquier
     * orden y el aviso de "aceptar conexion" no aparece nunca en la pantalla.
     */
    private fun userAgentOf(device: UpnpDevice): String =
        if (isSamsung(device)) "Samsung UPnP Agent/1.0"
        else "Android/UPnP/1.0 CloudStream/1.0"

    /** Escapa los caracteres especiales de XML. */
    private fun escape(value: String): String {
        val amp = 38.toChar()
        val quote = 34.toChar()
        val less = 60.toChar()
        val greater = 62.toChar()
        return value
            .replace(amp.toString(), "$amp" + "amp;")
            .replace(less.toString(), "$amp" + "lt;")
            .replace(greater.toString(), "$amp" + "gt;")
            .replace(quote.toString(), "$amp" + "quot;")
            .replace("'", "$amp" + "apos;")
    }

    /**
     * Codifica el camino de una URL para UPnP.
     *
     * Los televisores Samsung Tizen OS rechazan con error 402 si la URL
     * contiene un guion bajo en el camino. Esta funcion codifica ese caracter
     * como trabajo especifico de Samsung y aplica ademas el escapado normal
     * de RFC 3986 para espacios, acentos y demas caracteres no permitidos.
     *
     * @param url url completa (ej. http://servidor-local:puerto/ruta/video.mp4)
     * @return url con el camino codificado (ej. http://servidor-local:puerto/ruta/video%5F1.mp4)
     */
    private fun isHexDigit(character: Char): Boolean =
        character in '0'..'9' || character in 'a'..'f' || character in 'A'..'F'

    internal fun encodeUrlForUpnp(url: String): String {
        // `URI` devuelve `null` para los componentes opcionales que no
        // aparecen en la URL. En particular, `query` es null cuando la URL
        // local no lleva "?...". No se debe llamar a `isNotEmpty()` sobre esos
        // valores: provocaba el NPE que hacia fallar el envio al televisor
        // antes incluso de enviar `SetAVTransportURI`.
        val uri = runCatching { java.net.URI(url) }.getOrNull()
            ?: return encodeMalformedUrl(url)
        val scheme = uri.scheme ?: return encodeMalformedUrl(url)
        val authority = uri.rawAuthority ?: return encodeMalformedUrl(url)
        val path = uri.rawPath.orEmpty()
        val query = uri.rawQuery
        val fragment = uri.rawFragment

        return buildString {
            append(scheme).append("://").append(authority).append(encodePath(path))
            if (!query.isNullOrEmpty()) {
                append("?").append(encodeQuery(query))
            }
            if (!fragment.isNullOrEmpty()) {
                append("#").append(encodeQuery(fragment))
            }
        }
    }

    /** Codifica una URL que `java.net.URI` no acepta (por ejemplo, espacios). */
    private fun encodeMalformedUrl(url: String): String {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd <= 0) return url
        val scheme = url.substring(0, schemeEnd)
        val rest = url.substring(schemeEnd + 3)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
            .let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authorityEnd)
        var tail = rest.substring(authorityEnd)

        var fragment: String? = null
        val fragmentAt = tail.indexOf('#')
        if (fragmentAt >= 0) {
            fragment = tail.substring(fragmentAt + 1)
            tail = tail.substring(0, fragmentAt)
        }
        var query: String? = null
        val queryAt = tail.indexOf('?')
        if (queryAt >= 0) {
            query = tail.substring(queryAt + 1)
            tail = tail.substring(0, queryAt)
        }

        return buildString {
            append(scheme).append("://").append(authority).append(encodePath(tail))
            if (!query.isNullOrEmpty()) append("?").append(encodeQuery(query))
            if (!fragment.isNullOrEmpty()) append("#").append(encodeQuery(fragment))
        }
    }

    /** Codifica el camino preservando escapes validos ya existentes. */
    private fun encodePath(path: String): String =
        encodeComponent(path, "-.~!&\'()*+,;=:@/")

    /** Codifica query/fragment sin romper tokens firmados ya escapados. */
    private fun encodeQuery(value: String): String =
        encodeComponent(value, "-._~!&\'()*+,;=:@/?")

    private fun encodeComponent(value: String, safe: String): String = buildString {
        var index = 0
        while (index < value.length) {
            val character = value[index]
            when {
                character.code < 128 && (character.isLetterOrDigit() || character in safe) -> {
                    append(character)
                }
                // Conserva las secuencias percent-encoded que ya traia la URL.
                character == '%' && index + 2 < value.length &&
                    isHexDigit(value[index + 1]) && isHexDigit(value[index + 2]) -> {
                    append(character)
                    append(value[index + 1].uppercaseChar())
                    append(value[index + 2].uppercaseChar())
                    index += 2
                }
                else -> for (byte in character.toString().toByteArray(Charsets.UTF_8)) {
                    append('%')
                    append("%02X".format(byte.toInt() and 0xFF))
                }
            }
            index++
        }
    }
}

