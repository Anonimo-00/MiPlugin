package com.anonimo00.dlnacaster.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.anonimo00.dlnacaster.BuildConfig
import com.anonimo00.dlnacaster.http.LocalHttpServer
import com.anonimo00.dlnacaster.media.DownloadLibrary
import com.anonimo00.dlnacaster.media.LocalMedia
import com.anonimo00.dlnacaster.media.PlaybackSource
import com.anonimo00.dlnacaster.net.NetworkUtils
import com.anonimo00.dlnacaster.net.SubnetScanner
import com.anonimo00.dlnacaster.player.PlayerBridge
import com.anonimo00.dlnacaster.player.ResumeBridge
import com.anonimo00.dlnacaster.relay.StreamRelay
import com.anonimo00.dlnacaster.soap.AvTransportClient
import com.anonimo00.dlnacaster.soap.RenderingControlClient
import com.anonimo00.dlnacaster.ssdp.SsdpDiscovery
import com.anonimo00.dlnacaster.sync.SyncController
import com.anonimo00.dlnacaster.upnp.UpnpDescriptor
import com.anonimo00.dlnacaster.upnp.UpnpDevice
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Integracion con el reproductor de CloudStream.
 *
 * El boton se pone **dentro del reproductor**, en la misma fila que los
 * demas botones (Bloquear, Redimensionar, Fuente, Siguiente episodio), para
 * que se vea igual que ellos y se oculte cuando el reproductor esconde los
 * controles (por ejemplo al pausar).
 *
 * Al pulsarlo:
 *  - se buscan los televisores DLNA de la red,
 *  - se elige uno y se le manda lo que se esta reproduciendo ahora mismo.
 *
 * El modo se decide solo: si lo que se reproduce es una **descarga** del
 * movil, se publica en el servidor HTTP del propio telefono y se le pasa al
 * televisor la url HTTP (el televisor no sabe abrir un `content://`); si es un
 * **enlace de internet**, se le pasa la url directamente.
 *
 * Con el boton pulsado (o con pulsacion larga) se puede elegir tambien uno de
 * los videos ya descargados, sin necesidad de permisos de almacenamiento.
 */
class DlnaUi(private val applicationContext: Context) {

    private val TAG = "DlnaCaster"

    /**
     * Version del plugin, generada por Gradle.
     *
     * No se mantiene una constante manual: `BuildConfig.PLUGIN_VERSION` usa
     * exactamente el mismo numero que el que se publica en `plugins.json`.
     */
    private val pluginVersion: Int = BuildConfig.PLUGIN_VERSION

    /** Marcador del boton ya puesto, para no duplicarlo. */
    private val BUTTON_TAG = "com.anonimo00.dlnacaster.button"

    /** Servidor HTTP en marcha (se reutiliza entre envios y capitulos). */
    private val server = LocalHttpServer()

    /** Retransmision de streams: para TVs sin internet, el movil baja el
     *  stream por fragmentos y se lo sirve por la red local. */
    private val relay = StreamRelay()

    /** Id del relay activo del ultimo envio de red (se limpia al terminar). */
    private var activeRelayId: String? = null

    /** Scope gestionado: todas las operaciones quedan canceladas al descargar. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val handler = Handler(Looper.getMainLooper())

    /** Pantalla que se esta vigilando (referencia debil para no filtrarla). */
    private var watched: WeakReference<Activity>? = null

    /** true si el sondeo esta activo. */
    private var polling = false

    /** Sesion de transmision activa (televisor + ultimo contenido enviado). */
    private var session: Session? = null

    /** Controlador de sincronizacion celular<->TV (solo con sesion activa). */
    private var sync: SyncController? = null

    /** Ultimo estado del transporte de la TV informado por la sincronizacion. */
    private var lastTvState: String = ""

    /** Que se quiere hacer cuando se elija un televisor. */
    private enum class Mode {
        /** Mandar lo que se esta reproduciendo. */
        PLAY_CURRENT,

        /** Elegir uno de los videos descargados. */
        PICK_DOWNLOAD,
    }

    /** Modo pendiente (lo elige el boton del reproductor). */
    private var mode: Mode = Mode.PLAY_CURRENT

    /** Datos de la transmision en curso. */
    private data class Session(
        val device: UpnpDevice,
        /** Identidad del contenido enviado (para saber si hay que reenviar). */
        var lastKey: String,
        var lastName: String,
        /** Url que se le paso al televisor por ultima vez. */
        var lastUrl: String,
        /** Envio que esta en curso; evita lanzar el mismo capitulo cada 1,5 s. */
        var pendingKey: String? = null,
        /** true si se debe seguir al reproductor cuando cambia de capitulo. */
        val follow: Boolean,
    )

    /** Resultado de enviar algo al televisor. */
    private data class SendResult(
        val ok: Boolean,
        val message: String,
        val url: String?,
    )

    /**
     * Muestra el resultado de enviar algo al televisor.
     *
     * Los aciertos van en un `Toast` (no interrumpen), pero los fallos se
     * muestran en un dialogo: el `Toast` se corta a mitad de frase y no se
     * llega a leer el motivo exacto del rechazo.
     */
    private fun showSendResult(activity: Activity, result: SendResult) {
        if (result.ok) {
            Toast.makeText(activity, result.message, Toast.LENGTH_LONG).show()
            return
        }
        Log.w(TAG, "Fallo al enviar al televisor: ${result.message}")
        runCatching {
            AlertDialog.Builder(activity)
                .setTitle("El televisor no ha aceptado la orden")
                .setMessage(result.message)
                .setPositiveButton("Cerrar", null)
                .showUiDialog(activity)
        }.onFailure {
            Toast.makeText(activity, result.message, Toast.LENGTH_LONG).show()
        }
    }

    /** Se llama al cargar el plugin: intenta engancharse a la pantalla actual. */
    fun onPluginLoaded() {
        startPolling()
    }

    /** Se llama al volver a primer plano. */
    fun onResume(activity: Activity) {
        watched = WeakReference(activity)
        startPolling()
    }

    /** Se llama al pausar la activity. */
    fun onPause(activity: Activity) {
        if (watched?.get() === activity) {
            watched = null
        }
        stopPolling()
    }

    /**
     * Activity actual.
     *
     * `watched` es la fuente principal. El adaptador de CloudStream solo se
     * usa como fallback para el caso en que el plugin se carga con la app ya
     * abierta y no llega ningun `onActivityResumed`.
     */
    private fun currentActivity(): Activity? {
        val watchedActivity = watched?.get()
        if (watchedActivity != null && !watchedActivity.isFinishing &&
            (Build.VERSION.SDK_INT < 17 || !watchedActivity.isDestroyed)
        ) {
            return watchedActivity
        }
        val common = CloudStreamActivityAdapter.currentActivity()
        if (common != null && !common.isFinishing &&
            (Build.VERSION.SDK_INT < 17 || !common.isDestroyed)
        ) {
            return common
        }
        return null
    }

    /** Sondeo: coloca el boton y vigila lo que se reproduce. */
    private fun startPolling() {
        if (polling) return
        // Sin una Activity no hay nada que colocar ni seguir. El sondeo vuelve
        // a arrancar en `onResume`; asi no queda un Runnable eterno.
        if (currentActivity() == null) return
        polling = true
        handler.post(pollRunnable)
    }

    /** Detiene el sondeo y quita el callback pendiente. */
    private fun stopPolling() {
        polling = false
        handler.removeCallbacks(pollRunnable)
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            val activity = currentActivity()
            if (activity == null) {
                stopPolling()
                return
            }
            placeButton(activity)
            updateIndicator(activity)
            followEpisode(activity)
            handler.postDelayed(this, 1_500)
        }
    }

    /** Libera todos los recursos del plugin. */
    fun shutdown() {
        stopPolling()
        watched = null
        session = null
        sync?.stop()
        sync = null
        stopRelay()
        relay.stopAll()
        server.stop()
        scope.cancel()
    }

    /**
     * Si hay una transmision activa y lo que se reproduce ha cambiado (nuevo
     * capitulo), se manda lo nuevo al televisor.
     *
     * Se compara la **identidad del contenido** y no la url: asi no se
     * reenvia la orden cada 1,5 segundos (que es lo que pasaba antes, porque
     * la url de la descarga y la que se servia no coincidian).
     */
    private fun followEpisode(activity: Activity) {
        val current = session ?: return
        if (!current.follow) return
        val source = runCatching { PlayerBridge.currentSource(activity) }.getOrNull() ?: return
        if (source.key == current.lastKey || source.key == current.pendingKey) return
        Log.d(TAG, "Nuevo contenido en el reproductor: ${source.name} -> ${current.device.friendlyName}")
        val context = applicationContext
        current.pendingKey = source.key
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    send(context, current.device, source)
                }
                if (result.ok) {
                    current.lastKey = source.key
                    current.lastName = source.name
                    current.lastUrl = result.url.orEmpty()
                    // Capitulo nuevo: la sincronizacion reinicia sus marcas
                    // por-episodio y el "continuar viendo" arranca de cero.
                    startOrRefreshSession(
                        activity = activity,
                        device = current.device,
                        key = source.key,
                        name = source.name,
                        url = result.url.orEmpty(),
                        follow = current.follow,
                    )
                    Toast.makeText(
                        activity,
                        "Enviado al televisor: ${source.name}",
                        Toast.LENGTH_LONG,
                    ).show()
                } else {
                    showSendResult(activity, result)
                }
            } finally {
                if (current.pendingKey == source.key) current.pendingKey = null
            }
        }
    }

    /** Busca el reproductor y coloca el boton en la fila de controles. */
    private fun placeButton(activity: Activity) {
        runCatching {
            val root = activity.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)
                ?: return
            if (root.findViewWithTag<View>(BUTTON_TAG) != null) return
            // Solo si hay un reproductor en pantalla.
            val playerView = findPlayerView(root) ?: run {
                Log.d(TAG, "placeButton: sin PlayerView en ${activity.javaClass.simpleName}")
                return
            }
            Log.d(TAG, "placeButton: PlayerView = ${playerView.javaClass.name}")
            val sibling = findControlButton(root, activity)
            val row = sibling?.parent as? ViewGroup
            val button = buildButton(activity, sibling)
            if (row != null) {
                // Se mete al principio de la fila: la fila esta dentro de un
                // HorizontalScrollView y al final queda fuera de la pantalla.
                row.addView(button, 0, buttonParams(sibling, activity))
                Log.d(TAG, "Boton de DLNA anadido a la fila ${row.javaClass.name}")
            } else if (playerView is ViewGroup) {
                // Respaldo: dentro del propio PlayerView, en la esquina
                // superior derecha (no tapa los controles de abajo).
                val params = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END,
                ).apply {
                    topMargin = dp(activity, 12)
                    marginEnd = dp(activity, 12)
                }
                playerView.addView(button, params)
                Log.d(TAG, "Boton de DLNA anadido dentro del PlayerView")
            } else {
                Log.d(TAG, "placeButton: no se ha encontrado donde colocar el boton")
            }
        }.onFailure {
            Log.w(TAG, "No se pudo anadir el boton de DLNA: ${it.message}")
        }
    }

    /** El PlayerView de media3 (o el de CS3) que esta en pantalla. */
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

    /** Boton de referencia de la fila de controles (Fuente, Bloquear...). */
    private fun findControlButton(root: View, activity: Activity): View? {
        for (name in listOf("playerSourcesBtt", "playerLock", "playerSkipEpisode", "playerSpeedBtt")) {
            val view = findById(root, activity, name)
            if (view != null) return view
        }
        // Respaldo: se busca por el texto de los botones (depende del idioma).
        return findViewWithText(root, listOf("fuente", "source", "bloquear", "lock", "redimensionar"))
    }

    /** Busca un texto exacto en el arbol de vistas. */
    private fun findViewWithText(root: View, texts: List<String>): View? {
        val queue = ArrayDeque<View>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val view = queue.removeFirst()
            if (view is TextView) {
                val text = view.text?.toString()?.trim()?.lowercase().orEmpty()
                if (text.isNotEmpty() && texts.any { it == text }) return view
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) queue.add(view.getChildAt(index))
            }
        }
        return null
    }

    /** Fila horizontal de controles (por id). */
    private fun findScrollRow(root: View, activity: Activity): ViewGroup? {
        val scroll = findById(root, activity, "playerControlsScroll") ?: return null
        if (scroll !is ViewGroup) return null
        if (scroll.childCount > 0) {
            val child = scroll.getChildAt(0)
            if (child is ViewGroup) return child
        }
        return scroll
    }

    /** Parametros del boton, copiando los del boton hermano. */
    private fun buttonParams(sibling: View?, activity: Activity): ViewGroup.LayoutParams {
        val params = sibling?.layoutParams?.let { ViewGroup.LayoutParams(it) }
            ?: ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        val margin = dp(activity, 4)
        (params as? ViewGroup.MarginLayoutParams)?.let {
            it.marginStart = margin
            it.marginEnd = margin
        }
        return params
    }

    /** Crea el boton con el mismo aspecto que sus hermanos. */
    private fun buildButton(activity: Activity, sibling: View?): Button = Button(activity).apply {
        text = "DLNA"
        textSize = 11f
        isAllCaps = false
        setTextColor(0xFFFFFFFF.toInt())
        val padding = dp(activity, 10)
        setPadding(padding, dp(activity, 6), padding, dp(activity, 6))
        // Se copia el fondo del boton hermano (los MaterialButton de CS3).
        val background = sibling?.background?.constantState?.newDrawable()?.mutate()
        if (background != null) {
            this.background = background
        } else {
            this.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(activity, 18).toFloat()
                setColor(0x33FFFFFF)
            }
        }
        tag = BUTTON_TAG
        setOnClickListener {
            // Con una sesion activa el boton es el indicador de conexion:
            // abre el dialog de control (estado, volumen y desconectar).
            // Sin sesion sigue siendo el boton para elegir televisor.
            val current = currentActivity()
            if (session != null && current != null) {
                showControlDialog(current)
            } else {
                // El movil se congela mientras la UI de DLNA esta abierta
                // (pedido del usuario): se reanuda al cerrar los dialogos.
                pausePhoneForUi(activity)
                mode = Mode.PLAY_CURRENT
                showDevicePicker(activity)
            }
        }
        // Pulsacion larga: elegir uno de los videos descargados.
        setOnLongClickListener {
            pausePhoneForUi(activity)
            mode = Mode.PICK_DOWNLOAD
            showDevicePicker(activity)
            true
        }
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

    /** Busca un id de recurso por nombre (sin depender de la clase R). */
    private fun findById(root: View, activity: Activity, name: String): View? {
        val id = activity.resources.getIdentifier(name, "id", activity.packageName)
        if (id == 0) return null
        return runCatching { root.findViewById<View>(id) }.getOrNull()
    }

    private fun dp(context: Context, value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    /**
     * Muestra la lista de televisores encontrados y, al elegir uno, manda
     * lo que se esta reproduciendo (o un video descargado).
     */
    fun showDevicePicker(activity: Activity) {
        val context = applicationContext
        val progress = AlertDialog.Builder(activity)
            .setMessage("Buscando televisores DLNA en la red...")
            .setCancelable(false)
            .createUiDialog(activity)
        progress.show()

        scope.launch {
            val info = withContext(Dispatchers.IO) { search(context) }
            progress.dismiss()
            if (info.devices.isEmpty()) {
                showNotFound(activity, info)
                return@launch
            }
            showDeviceList(activity, info.devices)
        }
    }

    /**
     * Busca los televisores de la red.
     *
     * Se hacen las dos cosas **a la vez** (SSDP por multicast y barrido de la
     * subred): antes se hacian en serie y se tardaba mas de 20 segundos.
     * Ahora tardan lo que la mas lenta (unos 6 segundos).
     */
    private suspend fun search(context: Context): ScanInfo = coroutineScope {
        val discovery = async(Dispatchers.IO) {
            SsdpDiscovery.discover(context, timeoutMs = 5_000)
        }
        val scanned = async(Dispatchers.IO) {
            SubnetScanner.scan(context, timeoutMs = 6_000)
        }

        val result = discovery.await()
        val rejected = mutableListOf<String>()
        // Si el descriptor de una IP que ha contestado al SSDP no se puede
        // leer, se le vuelve a preguntar por las rutas tipicas (aqui es
        // donde entra un Samsung: su MediaRenderer esta en 9197/dmr).
        val fallback = HashMap<String, UpnpDevice?>()
        val fromSsdp = result.responses.mapNotNull { response ->
            val inspection = UpnpDescriptor.inspect(response.location, response.address, response.server)
            val device = inspection.device ?: run {
                val ip = response.address
                if (ip.isNullOrBlank()) {
                    null
                } else {
                    if (!fallback.containsKey(ip)) {
                        fallback[ip] = UpnpDescriptor.fetchFromIp(ip)
                            ?: UpnpDescriptor.guessDevice(
                                ip,
                                hintFromServer(response.server),
                                response.server,
                            )
                    }
                    fallback[ip]
                }
            }
            if (device == null) {
                rejected +=
                    "${inspection.rejectedName ?: response.address} (${inspection.reason})" +
                        "\n     ${response.location}"
            }
            device
        }.distinctBy { it.udn.ifBlank { it.location } }

        val fromSubnet = scanned.await().distinctBy { it.udn.ifBlank { it.location } }

        val devices = (fromSsdp + fromSubnet).distinctBy { it.udn.ifBlank { it.location } }
        ScanInfo(
            devices = devices,
            packets = result.packets,
            targets = result.targets,
            subnetScanned = fromSubnet.isEmpty(),
            rejected = rejected,
            locations = result.responses.map { "${it.address} -> ${it.location}" }.distinct(),
            multicastAvailable = result.multicastAvailable,
        )
    }

    /** Nombre que se le puede poner al televisor solo con la cabecera SSDP. */
    private fun hintFromServer(server: String): String? = when {
        server.contains("Samsung", ignoreCase = true) -> "Televisor Samsung"
        server.contains("LG", ignoreCase = true) -> "Televisor LG"
        server.contains("Philips", ignoreCase = true) -> "Televisor Philips"
        server.contains("Sony", ignoreCase = true) -> "Televisor Sony"
        server.contains("Roku", ignoreCase = true) -> "Roku"
        server.contains("Apple", ignoreCase = true) -> "Apple TV"
        else -> null
    }

    /** Datos del escaneo (para el dialogo de diagnostico). */
    private data class ScanInfo(
        val devices: List<UpnpDevice>,
        val packets: Int,
        val targets: List<String>,
        val subnetScanned: Boolean,
        /** Descriptores encontrados pero descartados (no son TVs). */
        val rejected: List<String>,
        /** Cada respuesta SSDP con su url del descriptor. */
        val locations: List<String>,
        /** true si el host permitio el bloqueo de multicast Wi-Fi. */
        val multicastAvailable: Boolean,
    )

    /** Dialogo cuando no se ha encontrado ningun televisor. */
    private fun showNotFound(activity: Activity, info: ScanInfo) {
        val wifi = NetworkUtils.isWifiConnected(applicationContext)
        val ip = NetworkUtils.localIpAddress(applicationContext)
        val message = buildString {
            append("No se ha encontrado ningun televisor.\n\n")
            append("Plugin DLNA: v$pluginVersion\n")
            append("Paquetes SSDP recibidos: ${info.packets}\n")
            if (!info.targets.isEmpty()) append("Buscado en: ${info.targets.joinToString(", ")}\n")
            if (info.subnetScanned) append("Subred local revisada: sin descriptores\n")
            append("Wi-Fi del movil: ${if (wifi) "conectado" else "NO conectado"}\n")
            if (!info.multicastAvailable) {
                append(
                    "Multicast Wi-Fi: no disponible en el host; " +
                        "se ha probado broadcast y barrido de subred\n",
                )
            }
            if (ip != null) append("IP del movil: $ip\n")
            if (info.locations.isNotEmpty()) {
                append("\nRespuestas SSDP (ip -> url del descriptor):\n")
                info.locations.take(5).forEach { append("- $it\n") }
            }
            if (info.rejected.isNotEmpty()) {
                append("\nDescartados (con el motivo):\n")
                info.rejected.take(5).forEach { append("- $it\n") }
            }
            append("\nEl televisor tiene que estar encendido y en la misma red Wi-Fi.")
            append("\nSi sigue sin aparecer, introduce su IP a mano")
            append(" (en la TV: Ajustes > General > Red > Estado de red).")
        }
        AlertDialog.Builder(activity)
            .setTitle("No se ha encontrado ningun televisor")
            .setMessage(message)
            .setPositiveButton("Buscar otra vez") { _, _ -> showDevicePicker(activity) }
            .setNeutralButton("Introducir IP") { _, _ -> askForIp(activity) }
            .setNegativeButton("Cerrar", null)
            .showUiDialog(activity)
    }

    /** Pide la IP del televisor y lo busca directamente. */
    private fun askForIp(activity: Activity) {
        val input = EditText(activity).apply {
            hint = "192.0.2.50"
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            setPadding(
                (20 * activity.resources.displayMetrics.density).toInt(),
                (12 * activity.resources.displayMetrics.density).toInt(),
                (20 * activity.resources.displayMetrics.density).toInt(),
                (12 * activity.resources.displayMetrics.density).toInt(),
            )
        }
        AlertDialog.Builder(activity)
            .setTitle("IP del televisor")
            .setMessage("Escribe la IP que aparece en el menu de red del televisor.")
            .setView(input)
            .setPositiveButton("Buscar") { _, _ ->
                val ip = input.text?.toString()?.trim().orEmpty()
                if (ip.isEmpty()) return@setPositiveButton
                searchByIp(activity, ip)
            }
            .setNegativeButton("Cancelar", null)
            .showUiDialog(activity)
    }

    /** Busca un televisor por IP (SSDP directo y descriptor por HTTP). */
    private fun searchByIp(activity: Activity, ip: String) {
        val context = applicationContext
        val progress = AlertDialog.Builder(activity)
            .setMessage("Buscando en $ip...")
            .setCancelable(false)
            .createUiDialog(activity)
        progress.show()
        scope.launch {
            val device = withContext(Dispatchers.IO) {
                val response = SsdpDiscovery.queryHost(ip)
                (response?.let { UpnpDescriptor.fetch(it.location, ip, it.server) }
                    ?: UpnpDescriptor.fetchFromIp(ip))
                    // Ni siquiera el descriptor: se prueba con una orden SOAP
                    // directa a las rutas de control habituales.
                    ?: UpnpDescriptor.guessDevice(ip)
            }
            progress.dismiss()
            if (device == null) {
                Toast.makeText(
                    activity,
                    "No se ha podido conectar con el televisor $ip",
                    Toast.LENGTH_LONG,
                ).show()
                return@launch
            }
            showDeviceList(activity, listOf(device))
        }
    }

    /** Lista de televisores. */
    private fun showDeviceList(activity: Activity, devices: List<UpnpDevice>) {
        val labels = devices.map { device ->
            val model = device.modelName?.takeIf { it.isNotBlank() }
            if (model != null) "${device.friendlyName} ($model)" else device.friendlyName
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle("Transmitir a un televisor")
            .setItems(labels) { _, which ->
                val device = devices[which]
                if (mode == Mode.PICK_DOWNLOAD) {
                    pickDownloadedFile(activity, device)
                } else {
                    castCurrent(activity, device)
                }
            }
            .setNegativeButton("Cancelar", null)
            .showUiDialog(activity)
    }

    /** Manda al televisor lo que se esta reproduciendo ahora. */
    private fun castCurrent(activity: Activity, device: UpnpDevice) {
        val source = runCatching { PlayerBridge.currentSource(activity) }.getOrNull()
        if (source == null) {
            AlertDialog.Builder(activity)
                .setTitle("No se ha podido leer lo que se reproduce")
                .setMessage(
                    "El reproductor no ha dado ningun enlace. Puedes enviar en su " +
                        "lugar un video que ya tengas descargado.",
                )
                .setPositiveButton("Enviar una descarga") { _, _ ->
                    pickDownloadedFile(activity, device)
                }
                .setNegativeButton("Cerrar", null)
                .showUiDialog(activity)
            return
        }
        cast(activity, device, source, follow = true)
    }

    /**
     * Envia algo al televisor.
     *
     * Es el unico camino de envio: tanto si es un enlace de internet como si
     * es una descarga, se decide aqui como se le pasa al televisor.
     */
    private fun cast(
        activity: Activity,
        device: UpnpDevice,
        source: PlaybackSource,
        follow: Boolean,
    ) {
        val context = applicationContext
        // Mientras se envia, el movil se queda congelado (pausa de UI): si
        // no se crea sesion, el dialog que se cierra despues lo reanuda.
        casting = true
        pausePhoneForUi(activity)
        val progress = AlertDialog.Builder(activity)
            .setMessage("Transmitiendo a ${device.friendlyName}...")
            .setCancelable(false)
            .createUiDialog(activity)
        progress.show()
        scope.launch {
            val result = try {
                withContext(Dispatchers.IO) { send(context, device, source) }
            } finally {
                casting = false
            }
            progress.dismiss()
            showSendResult(activity, result)
            if (result.ok) {
                // El movil pasa a ser el gemelo muteado: de aqui decide la
                // sincronizacion, no la pausa de UI.
                pausedForUi = false
                pausedWasPlaying = false
                startOrRefreshSession(
                    activity = activity,
                    device = device,
                    key = source.key,
                    name = source.name,
                    url = result.url.orEmpty(),
                    follow = follow,
                )
            }
        }
    }

    /**
     * Envia el contenido al televisor y devuelve como ha ido.
     *
     *  - Enlace de internet: se le pasa la url directamente (el televisor la
     *    abre por su cuenta).
     *  - Descarga local: se publica en el servidor HTTP del movil y se le
     *    pasa la url HTTP. El televisor no puede abrir un `content://`.
     */
    private fun send(
        context: Context,
        device: UpnpDevice,
        source: PlaybackSource,
    ): SendResult = when (source) {
        is PlaybackSource.Network -> sendNetwork(context, device, source)
        is PlaybackSource.Local -> sendLocal(context, device, source)
    }

    /**
     * Envia un enlace de internet al televisor.
     *
     * Primero **directo** (si la TV tiene internet, baja el enlace por su
     * cuenta). Si la TV no pudo con el enlace (sin internet, CDN que la
     * bloquea...), se **retransmite desde el movil** por la red local: el
     * movil baja el stream por fragmentos (con los 2 siguientes de
     * predescarga) y se lo sirve a la TV. Si la TV esta apagada o con el
     * transporte atascado no se retransmite (no serviria de nada): se
     * reporta el fallo original.
     */
    private fun sendNetwork(
        context: Context,
        device: UpnpDevice,
        source: PlaybackSource.Network,
    ): SendResult {
        // El relay del envio anterior (si hay) ya no hace falta.
        stopRelay()
        val mime = LocalMedia.mimeTypeOfUrl(source.url)
        // `cast` hace la secuencia correcta: parar lo anterior, poner la
        // URI y reproducir. Si se vacia el transporte despues de poner la
        // URI, el televisor responde "402 Invalid Args" al Play.
        val (set, play) = AvTransportClient.cast(device, source.url, source.name, null, mime)
        if (set.ok && play.ok) return networkResult(device, source, set, play, source.url)
        if (AvTransportClient.tvRejectingEverything(device)) {
            // Apagada o atascada: ni la retransmision serviria.
            return networkResult(device, source, set, play, source.url)
        }
        // La TV vive pero no pudo con el enlace: retransmitir desde el movil.
        val relayUrl = startRelay(context, source)
            ?: return networkResult(device, source, set, play, source.url)
        val (rSet, rPlay) = AvTransportClient.cast(device, relayUrl, source.name, null, mime)
        if (rSet.ok && rPlay.ok) {
            Log.i(TAG, "Enviado retransmitido desde el movil: $relayUrl")
            return networkResult(device, source, rSet, rPlay, relayUrl)
        }
        stopRelay()
        return SendResult(
            ok = false,
            message = "El televisor no pudo con el enlace y tampoco con la " +
                "retransmision desde el movil (${failReason(rSet, rPlay, device)})",
            url = source.url,
        )
    }

    /** Resultado de un envio de red (directo o retransmitido). */
    private fun networkResult(
        device: UpnpDevice,
        source: PlaybackSource.Network,
        set: AvTransportClient.Result,
        play: AvTransportClient.Result,
        url: String,
    ): SendResult {
        val ok = set.ok && play.ok
        return SendResult(
            ok = ok,
            message = if (ok) {
                "Enviado a ${device.friendlyName}: ${source.name}\n" +
                    "Si en la tele aparece un aviso para permitir la conexion, " +
                    "aceptalo.\n" +
                    "El celular queda en silencio y sincronizado: sus botones " +
                    "(play/pausa/seek) controlan tambien la TV. El boton DLNA " +
                    "muestra el estado y permite desconectar."
            } else {
                "El televisor no acepto la orden (${failReason(set, play, device)})"
            },
            url = url,
        )
    }

    /**
     * Arranca el relay de [source] y registra su ruta en el servidor local.
     * Devuelve la url que recibira la TV (playlist HLS o MP4 con Range).
     */
    private fun startRelay(context: Context, source: PlaybackSource.Network): String? {
        val ip = NetworkUtils.localIpAddress(context) ?: return null
        if (!server.ensureStarted(context, ip)) return null
        val started = relay.start(
            StreamRelay.Source(
                url = source.url,
                referer = source.referer,
                headers = source.headers,
            ),
        ) ?: return null
        activeRelayId = started.id
        val path = if (started.hls) {
            "/relay/${started.id}/playlist.m3u8"
        } else {
            "/relay/${started.id}/file"
        }
        server.addRelayRoute(started.id) { method, routePath, headers, output ->
            relay.serve(started.id, method, routePath, headers, output)
        }
        return server.url(path)
    }

    /** Para el relay activo (fin de sesion, envio nuevo o fallo). */
    private fun stopRelay() {
        val id = activeRelayId ?: return
        activeRelayId = null
        server.removeRelayRoute(id)
        relay.stop(id)
    }

    /**
     * Explicacion del fallo.
     *
     * Se mira primero el `Play` y despues el `SetAVTransportURI`: si solo se
     * mirase el primero, cuando el que falla es el segundo se diria "ok" y no
     * se sabria que paso.
     */
    private fun failReason(
        set: AvTransportClient.Result,
        play: AvTransportClient.Result,
        device: UpnpDevice,
    ): String {
        // 402 en el Set o en el Play: primero se comprueba si la TV rechaza
        // TODAS las ordenes (apagada de verdad o con el transporte atascado).
        // Con el mensaje generico el usuario irria detras de un fantasma.
        if ((!set.ok && set.isInvalidArgs()) || (!play.ok && play.isInvalidArgs())) {
            if (AvTransportClient.tvRejectingEverything(device)) {
                return "La TV rechaza todas las ordenes (error UPnP 402): esta " +
                    "apagada o en espera de red (que no activa el reproductor), " +
                    "o su transporte esta atascado. Enciendela con el control " +
                    "remoto y, si sigue igual, reiniciala. Y si la TV llega a " +
                    "mostrar un popup pidiendo permiso para reproducir, " +
                    "aceptalo con el control remoto."
            }
        }
        return if (!set.ok) {
            "no se pudo cargar el video en el televisor (${set.explain()})"
        } else if (!play.ok) {
            "el video se cargo, pero el televisor no inicio la reproduccion " +
                "(${play.explain()}). Revisa la TV: si muestra un popup " +
                "pidiendo permiso para reproducir, aceptalo con el control " +
                "remoto."
        } else {
            set.explain()
        }
    }
    /** Publica la descarga en el servidor local y la manda al televisor. */
    private fun sendLocal(
        context: Context,
        device: UpnpDevice,
        source: PlaybackSource.Local,
    ): SendResult {
        val ip = NetworkUtils.localIpAddress(context)
            ?: return SendResult(
                false,
                "No se ha podido averiguar la IP local del telefono",
                null,
            )
        if (!server.ensureStarted(context, ip)) {
            return SendResult(false, "No se pudo arrancar el servidor HTTP", null)
        }
        val media = LocalMedia(source.uri, source.displayName ?: source.name, source.length)
        val subtitles = source.subtitles(context)
        val published = server.publish(media, subtitles)
            ?: return SendResult(false, "No se pudo publicar el video en el servidor", null)
        val mediaUrl = server.url(published.mediaPath)
        val subtitleUrl = published.subtitlePath?.let { server.url(it) }
        // Secuencia correcta: parar lo anterior, poner la URI y reproducir.
        // Si se vacia el transporte despues de poner la URI, el televisor
        // responde "402 Invalid Args" al Play.
        val (set, play) = AvTransportClient.cast(
            device = device,
            mediaUrl = mediaUrl,
            title = source.name,
            subtitleUrl = subtitleUrl,
            mimeType = media.mimeType(context),
        )
        val ok = set.ok && play.ok
        Log.d(TAG, "Enviado al TV: $mediaUrl (${media.mimeType(context)})")
        return SendResult(
            ok = ok,
            message = if (ok) {
                "Enviado a ${device.friendlyName}: ${source.name}\n" +
                    "Si en la tele aparece un aviso para permitir la conexion, " +
                    "aceptalo.\n" +
                    "El celular queda en silencio y sincronizado: sus botones " +
                    "(play/pausa/seek) controlan tambien la TV. El boton DLNA " +
                    "muestra el estado y permite desconectar."
            } else {
                "El televisor no acepto la orden (${failReason(set, play, device)})"
            },
            url = mediaUrl,
        )
    }

    /** Opcion secundaria: enviar un video ya descargado. */
    private fun pickDownloadedFile(activity: Activity, device: UpnpDevice) {
        val context = applicationContext
        // Entre la lista de televisores y la de videos hay una pausa (se lee
        // el catalogo en segundo plano): se cuenta como UI abierta para que
        // el movil no se reanime en medio.
        openUiDialogs++
        scope.launch {
            val downloads = runCatching {
                withContext(Dispatchers.IO) { DownloadLibrary.list(context) }
            }.getOrNull().orEmpty()
            if (downloads.isEmpty()) {
                AlertDialog.Builder(activity)
                    .setTitle("No hay descargas")
                    .setMessage("No se ha encontrado ningun video descargado en el telefono.")
                    .setPositiveButton("Cerrar", null)
                    .setOnDismissListener { closeUiDialog(activity) }
                    .show()
                return@launch
            }
            val labels = downloads.map { item ->
                val size = if (item.size > 0) {
                    " (${item.size / 1024 / 1024} MB)"
                } else {
                    ""
                }
                "${item.name}$size"
            }.toTypedArray()
            AlertDialog.Builder(activity)
                .setTitle("Que video se reproduce en ${device.friendlyName}?")
                .setItems(labels) { _, which ->
                    val item = downloads[which]
                    cast(
                        activity = activity,
                        device = device,
                        source = PlaybackSource.Local(
                            name = item.name,
                            uri = item.media.uri,
                            displayName = item.media.displayName,
                            relativePath = item.relativePath,
                            basePath = item.basePath,
                            length = item.size,
                            subtitle = item.subtitles,
                        ),
                        // Aqui el usuario ha elegido el video a mano: no se
                        // sigue al reproductor (que estaria sonando otra cosa).
                        follow = false,
                    )
                }
                .setNegativeButton("Cancelar", null)
                .setOnDismissListener { closeUiDialog(activity) }
                .show()
        }
    }

    // ------------------------------------------------------------------
    // Pausa del movil mientras la UI de DLNA esta abierta (pedido del
    // usuario): el video se congela al pulsar el boton y se reanuda "como
    // si nada" al cerrar los dialogos. Si entretanto se creo una sesion
    // (cast con exito), el movil pasa a ser el gemelo muteado y la
    // sincronizacion decide su estado.
    // ------------------------------------------------------------------

    private var pausedForUi = false
    private var pausedWasPlaying = false

    /** Dialogos de la UI de DLNA abiertos a la vez (evita reanudar entre uno y otro). */
    private var openUiDialogs = 0

    /** true mientras hay un envio en curso (cast): no reanudar entre medio. */
    private var casting = false

    /** Reanudacion pendiente; se cancela si se abre otro dialog de la UI. */
    private var resumeJob: Job? = null

    /** Pausa el movil (una sola vez) mientras la UI de DLNA esta abierta. */
    private fun pausePhoneForUi(activity: Activity) {
        if (pausedForUi) return
        val playing = runCatching { PlayerBridge.playerState(activity)?.playing }
            .getOrNull() == true
        pausedForUi = true
        pausedWasPlaying = playing
        if (playing) runCatching { PlayerBridge.pauseLocal(activity) }
    }

    /**
     * Muestra un dialog de la UI de DLNA contandolo como UI abierta: el
     * movil sigue pausado hasta que se cierre el ultimo (los dialogos que
     * se encadenan desde un boton se abren antes de que el anterior se
     * cierre, asi que no queda ningun hueco en la pausa).
     */
    private fun AlertDialog.Builder.showUiDialog(activity: Activity) {
        setOnDismissListener { closeUiDialog(activity) }
        openUiDialogs++
        show()
    }

    /**
     * Como [showUiDialog] pero devuelve el dialog para cerrarlo a mano
     * (los de progreso "Buscando..." / "Transmitiendo...").
     */
    private fun AlertDialog.Builder.createUiDialog(activity: Activity): AlertDialog {
        setOnDismissListener { closeUiDialog(activity) }
        openUiDialogs++
        return create()
    }

    /** Un dialog de la UI se ha cerrado: si no queda ninguno, se reanuda. */
    private fun closeUiDialog(activity: Activity) {
        openUiDialogs = (openUiDialogs - 1).coerceAtLeast(0)
        if (openUiDialogs == 0) schedulePhoneResume(activity)
    }

    /**
     * Programa la reanudacion con un pequeno margen: si entre medias se
     * abre otro dialog de la UI (p.ej. la lista de televisores que aparece
     * al terminar la busqueda), la reanudacion se descarta al comprobar el
     * contador.
     */
    private fun schedulePhoneResume(activity: Activity) {
        resumeJob?.cancel()
        resumeJob = scope.launch {
            delay(300)
            if (openUiDialogs == 0) resumePhoneAfterUi(activity)
        }
    }

    /** Reanuda el movil al cerrar la UI de DLNA si no quedo sesion activa. */
    private fun resumePhoneAfterUi(activity: Activity) {
        if (!pausedForUi) return
        pausedForUi = false
        val wasPlaying = pausedWasPlaying
        pausedWasPlaying = false
        // Con sesion activa el movil es el gemelo: la sincronizacion decide.
        // Durante un envio el que reanuda es el dialog que viene despues.
        if (wasPlaying && session == null && !casting) {
            runCatching { PlayerBridge.playLocal(activity) }
        }
    }

    // ------------------------------------------------------------------
    // Sesion sincronizada: indicador, mando y desconexion.
    //
    // Con la TV reproduciendo, el movil sigue el video en silencio (es el
    // "gemelo"): sus botones NATIVOS de CloudStream (play/pausa, atras/
    // adelante, progreso) se reflejan en la television, y lo que se hace con
    // el control remoto de la TV se refleja en el movil. No se aniade
    // ningun boton nuevo: el indicador es el mismo boton DLNA, que cambia de
    // aspecto cuando hay sesion activa.
    // ------------------------------------------------------------------

    /** Avisos de la sincronizacion (siempre en el hilo principal). */
    private val syncCallbacks = object : SyncController.Callbacks {
        override fun onTvState(state: String) {
            lastTvState = state
        }

        override fun onSessionEnded(): Boolean {
            // Cambio de capitulo en curso: el STOP de la TV es el final del
            // capitulo anterior y dentro de un momento se re-casteara el
            // nuevo. La sesion NO se cierra (el re-cast la refrescara).
            if (session?.pendingKey != null) {
                Log.i(TAG, "Fin de capitulo con re-cast en curso; la sesion continua")
                return false
            }
            Log.i(TAG, "La TV termino o detuvo la reproduccion")
            finishSession(stopPhone = true, message = "La TV dejo de reproducir")
            return true
        }

        override fun onSessionLost() {
            Log.w(TAG, "La TV dejo de responder")
            finishSession(stopPhone = false, message = "Se perdio la conexion con la TV")
        }
    }

    /**
     * Crea o refresca la sesion tras un envio correcto y deja todo listo para
     * el control sincronizado:
     *
     *  - el servidor HTTP solo atiende a la IP de este televisor;
     *  - el reproductor del movil sigue reproduciendo en silencio (sus
     *    botones nativos controlan la TV y al desconectar el sonido vuelve);
     *  - arranca (o se reinicia) la sincronizacion estado-a-estado;
     *  - si CloudStream tenia guardada una posicion de este episodio, la TV
     *    continua desde ahi.
     */
    private fun startOrRefreshSession(
        activity: Activity,
        device: UpnpDevice,
        key: String,
        name: String,
        url: String,
        follow: Boolean,
    ) {
        val previous = session
        val deviceChanged = previous == null || previous.device.udn != device.udn
        if (previous != null && !deviceChanged) {
            previous.lastKey = key
            previous.lastName = name
            previous.lastUrl = url
            previous.pendingKey = null
        } else {
            session = Session(
                device = device,
                lastKey = key,
                lastName = name,
                lastUrl = url,
                follow = follow,
            )
        }

        // Endurecimiento: solo el televisor emparejado puede descargar.
        server.restrictTo(tvIp(device))

        // El movil se queda reproduciendo pero en silencio.
        runCatching { PlayerBridge.muteLocal(activity) }

        val controller = sync
        if (controller == null || deviceChanged) {
            controller?.stop()
            sync = SyncController(scope, device, { currentActivity() }, syncCallbacks)
                .also { it.start() }
        } else {
            controller.resetEpisode()
        }
        // El cast que acabamos de hacer es un comando externo: durante su
        // ventana la sincronizacion no rebota cambios del movil.
        sync?.noteExternalCommand()

        seekTvToSavedPosition(activity, device)
    }

    /**
     * Cierra la sesion de transmision y libera el servidor.
     *
     * @param stopPhone true si el movil debe quedarse en pausa desde la
     *        posicion compartida (el usuario pidó parar); false si solo se
     *        recupera el sonido y sigue como estaba (la TV se cayo).
     */
    private fun finishSession(stopPhone: Boolean, message: String?) {
        val current = session ?: return
        session = null
        lastTvState = ""
        sync?.stop()
        sync = null
        // El servidor se APAGA al terminar la sesion: sin sesion activa no
        // hay nada que servir y dejarlo vivo (ademas reabierto a toda la
        // red) era un desperdicio. El proximo envio lo relanza solo con
        // ensureStarted; el puerto puede cambiar porque cada envio da al
        // televisor una url nueva. La pausa de la TV NO termina la sesion
        // (onSessionEnded solo llega con STOPPED/NO_MEDIA repetido), asi
        // que reanudar sigue teniendo servidor. El relay (si lo hubo) se
        // apaga con el: su cache de fragmentos se libera al instante.
        stopRelay()
        server.stop()
        val activity = currentActivity()
        if (activity == null) {
            if (message != null) Log.i(TAG, message)
            return
        }
        runCatching { PlayerBridge.unmuteLocal(activity) }
        if (stopPhone) runCatching { PlayerBridge.pauseLocal(activity) }
        if (message != null) {
            Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Desconexion desde el dialog del indicador: para la TV, limpia su
     * transporte (para el proximo cast) y deja el movil en pausa desde la
     * posicion compartida, sin sonido hasta que el usuario le de a play.
     */
    private fun disconnectFromTv(activity: Activity) {
        val current = session ?: return
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching { AvTransportClient.stop(current.device) }
                runCatching { AvTransportClient.resetTransport(current.device) }
            }
            finishSession(stopPhone = true, message = "Transmision detenida")
        }
    }

    /** IP del televisor (para restringir el servidor HTTP a el). */
    private fun tvIp(device: UpnpDevice): String? {
        device.address?.takeIf { it.isNotBlank() }?.let { return it }
        val host = device.location
            .substringAfter("://", "")
            .substringBefore('/')
            .substringBefore(':')
        return host.takeIf { it.isNotBlank() && it.contains('.') }
    }

    /**
     * Si CloudStream tenia guardada una posicion de este episodio (visto a
     * medias en el movil), la TV continua desde ahi en vez de desde cero.
     */
    private fun seekTvToSavedPosition(activity: Activity, device: UpnpDevice) {
        scope.launch {
            val refs = PlayerBridge.episodeRefs(activity) ?: return@launch
            val saved = withContext(Dispatchers.IO) { ResumeBridge.readPosition(refs.id) }
                ?: return@launch
            if (saved < 60_000) return@launch
            Log.d(TAG, "La TV continua desde la posicion guardada: ${saved} ms")
            // Dar tiempo a que la TV empiece a cargar antes del Seek.
            delay(2_500)
            withContext(Dispatchers.IO) {
                AvTransportClient.seek(device, AvTransportClient.formatUpnpTime(saved))
            }
        }
    }

    /**
     * Pinta el boton DLNA como indicador de la sesion: sin sesion es el
     * boton normal ("DLNA"); con sesion muestra el estado de la TV
     * (reproduciendo / en pausa / detenido / conectando) y al pulsarlo abre
     * el dialog de control.
     */
    private fun updateIndicator(activity: Activity) {
        runCatching {
            val root = activity.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)
                ?: return
            val button = root.findViewWithTag<Button>(BUTTON_TAG) ?: return
            if (session == null) {
                if (button.text.toString() != "DLNA") {
                    button.text = "DLNA"
                    button.setTextColor(0xFFFFFFFF.toInt())
                }
                // Red de seguridad: si el movil se quedo muteado de una
                // sesion que ya cerro (p.ej. la TV se cayo con la pantalla
                // apagada), recuperar el sonido al volver al reproductor.
                if (PlayerBridge.isMutedLocal(activity) == true) {
                    PlayerBridge.unmuteLocal(activity)
                }
                return
            }
            val (text, color) = when (lastTvState) {
                "PLAYING", "TRANSITIONING" -> "TV▶" to 0xFF66BB6A.toInt()
                "PAUSED_PLAYBACK" -> "TV⏸" to 0xFFFFCA28.toInt()
                "STOPPED", "NO_MEDIA_PRESENT" -> "TV⏹" to 0xFFEF9A9A.toInt()
                else -> "TV…" to 0xFFB0BEC5.toInt()
            }
            if (button.text.toString() != text || button.currentTextColor != color) {
                button.text = text
                button.setTextColor(color)
            }
        }
    }

    /**
     * Dialog de control de la sesion activa: estado de la TV, volumen del
     * televisor y desconexion.
     *
     * Los controles de reproduccion (play/pausa/seek) NO viven aqui a
     * proposito: son los botones nativos del reproductor de CloudStream, que
     * la sincronizacion refleja en la TV (pedido explicito del usuario).
     */
    private fun showControlDialog(activity: Activity) {
        val current = session ?: return
        val device = current.device
        val pad = dp(activity, 8)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad * 3, pad, pad * 3, pad)
        }
        content.addView(
            TextView(activity).apply {
                text = buildString {
                    append("Transmitiendo a ${device.friendlyName}\n")
                    append("Estado: ")
                    append(
                        when (lastTvState) {
                            "PLAYING", "TRANSITIONING" -> "reproduciendo"
                            "PAUSED_PLAYBACK" -> "en pausa"
                            "STOPPED", "NO_MEDIA_PRESENT" -> "detenido"
                            else -> "conectando..."
                        },
                    )
                    append("\n\nEl audio lo pone la TV; el movil va en silencio")
                    append("\ny se pausa mientras este dialog esta abierto.")
                    append("\nPlay, pausa y atras/adelante de los botones del")
                    append("\nreproductor controlan tambien la television.")
                }
            },
        )
        content.addView(
            dialogRow(
                activity,
                dialogButton(activity, "Vol -") { changeTvVolume(activity, device, -5) },
                dialogButton(activity, "Vol +") { changeTvVolume(activity, device, 5) },
                dialogButton(activity, "Mudo") { toggleTvMute(activity, device) },
            ),
        )
        content.addView(
            dialogRow(
                activity,
                dialogButton(
                    activity,
                    if (lastTvState == "PAUSED_PLAYBACK") "Reanudar TV" else "Pausar TV",
                ) { toggleTvPlayPause(activity, device) },
                dialogButton(activity, "Desconectar") { disconnectFromTv(activity) },
            ),
        )
        // El movil se congela mientras el dialog esta abierto: la
        // sincronizacion se detiene para que esta pausa no rebote a la TV ni
        // el estado de la TV luche contra la congelacion. Al cerrarlo la
        // reproduccion se reanuda "como si nada": la sincronizacion vuelve y
        // realinea las posiciones (el movil va muteado, el salto no se ve).
        // Si la sesion cerro mientras el dialog estaba abierto (Desconectar),
        // el movil se queda como lo dejo finishSession.
        val wasPlaying = runCatching { PlayerBridge.playerState(activity)?.playing }
            .getOrNull() == true
        if (wasPlaying) runCatching { PlayerBridge.pauseLocal(activity) }
        sync?.stop()
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Sesion DLNA")
            .setView(content)
            .setNegativeButton("Cerrar", null)
            .create()
        dialog.setOnDismissListener {
            if (session != null && wasPlaying) {
                runCatching { PlayerBridge.playLocal(activity) }
            }
            sync?.start()
        }
        dialog.show()
    }

    private fun dialogButton(context: Context, text: String, action: () -> Unit): Button =
        Button(context).apply {
            this.text = text
            textSize = 12f
            isAllCaps = false
            setOnClickListener { action() }
        }

    private fun dialogRow(context: Context, vararg buttons: Button): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            for (button in buttons) addView(button)
        }

    private fun changeTvVolume(activity: Activity, device: UpnpDevice, delta: Int) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                RenderingControlClient.changeVolume(device, delta)
            }
            Toast.makeText(
                activity,
                if (result != null) "Volumen de la TV: $result"
                else "La TV no acepto el cambio de volumen",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun toggleTvMute(activity: Activity, device: UpnpDevice) {
        scope.launch {
            val mute = withContext(Dispatchers.IO) { RenderingControlClient.getMute(device) }
            val target = !(mute ?: false)
            val ok = withContext(Dispatchers.IO) {
                RenderingControlClient.setMute(device, target)
            }
            Toast.makeText(
                activity,
                if (ok) (if (target) "TV silenciada" else "TV sin silenciar")
                else "La TV no acepto la orden",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun toggleTvPlayPause(activity: Activity, device: UpnpDevice) {
        scope.launch {
            sync?.noteExternalCommand()
            val result = withContext(Dispatchers.IO) {
                if (lastTvState == "PAUSED_PLAYBACK") {
                    AvTransportClient.play(device)
                } else {
                    AvTransportClient.pause(device)
                }
            }
            if (!result.ok) {
                Toast.makeText(
                    activity,
                    "La TV no acepto la orden (${result.explain()})",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }
}
