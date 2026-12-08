package com.anonimo00.dlnacaster.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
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
import com.anonimo00.dlnacaster.http.LocalHttpServer
import com.anonimo00.dlnacaster.media.VideoFiles
import com.anonimo00.dlnacaster.net.NetworkUtils
import com.anonimo00.dlnacaster.net.SubnetScanner
import com.anonimo00.dlnacaster.player.PlayerBridge
import com.anonimo00.dlnacaster.soap.AvTransportClient
import com.anonimo00.dlnacaster.ssdp.SsdpDiscovery
import com.anonimo00.dlnacaster.upnp.UpnpDescriptor
import com.anonimo00.dlnacaster.upnp.UpnpDevice
import java.io.File
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
 *  - se elige uno y se le manda lo que se esta reproduciendo ahora mismo
 *    (el enlace lo da `CS3IPlayer.currentLink`),
 *  - y se queda vigilando: cuando cambia de episodio, el nuevo enlace se
 *    manda al televisor automaticamente, para que la serie continue alli.
 */
object DlnaUi {

    private const val TAG = "DlnaCaster"

    /** Contexto de la aplicacion (lo pone el plugin al cargar). */
    var appContext: Context? = null

    /** Marcador del boton ya puesto, para no duplicarlo. */
    private const val BUTTON_TAG = "com.anonimo00.dlnacaster.button"

    /** Servidor HTTP en marcha (se reutiliza entre envios). */
    private val server = LocalHttpServer()

    private val handler = Handler(Looper.getMainLooper())

    /** Pantalla que se esta vigilando (referencia debil para no filtrarla). */
    private var watched: WeakReference<Activity>? = null

    /** true si el sondeo esta activo. */
    private var polling = false

    /** Sesion de transmision activa (televisor + ultimo enlace enviado). */
    private var session: Session? = null

    /** Datos de la transmision en curso. */
    private data class Session(
        val device: UpnpDevice,
        var lastUrl: String,
        var lastName: String,
    )

    /** Se llama al cargar el plugin: arranca el sondeo. */
    fun onPluginLoaded(app: Context) {
        appContext = app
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
    }

    /**
     * Activity actual.
     *
     * CloudStream guarda la activity activa en `CommonActivity`, asi que se
     * usa esa (el plugin puede cargarse DESPUES de que la app ya esta
     * abierta y entonces no llega ningun `onActivityResumed`).
     */
    private fun currentActivity(): Activity? {
        val common = runCatching {
            val clazz = Class.forName("com.lagradost.cloudstream3.CommonActivity")
            val instance = clazz.getField("INSTANCE").get(null)
            clazz.getMethod("getActivity").invoke(instance) as? Activity
        }.getOrNull()
        if (common != null && !common.isFinishing &&
            (Build.VERSION.SDK_INT < 17 || !common.isDestroyed)
        ) {
            return common
        }
        val watchedActivity = watched?.get()
        if (watchedActivity != null && !watchedActivity.isFinishing &&
            (Build.VERSION.SDK_INT < 17 || !watchedActivity.isDestroyed)
        ) {
            return watchedActivity
        }
        return null
    }

    /** Sondeo: coloca el boton y vigila el enlace que se reproduce. */
    private fun startPolling() {
        if (polling) return
        polling = true
        handler.post(pollRunnable)
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            val activity = currentActivity()
            if (activity != null) {
                placeButton(activity)
                followEpisode(activity)
            }
            handler.postDelayed(this, 1_500)
        }
    }

    /**
     * Si hay una transmision activa y el enlace que se reproduce ha
     * cambiado (nuevo episodio), se manda el nuevo al televisor.
     */
    private fun followEpisode(activity: Activity) {
        val current = session ?: return
        val playing = runCatching { PlayerBridge.currentLink(activity) }.getOrNull() ?: return
        if (playing.url == current.lastUrl) return
        Log.d(TAG, "Nuevo enlace en el reproductor: ${playing.name} -> ${current.device.friendlyName}")
        current.lastUrl = playing.url
        current.lastName = playing.name
        CoroutineScope(Dispatchers.IO).launch {
            val ok = AvTransportClient.setUri(current.device, playing.url, playing.name) &&
                AvTransportClient.play(current.device)
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    activity,
                    if (ok) "Enviado al televisor: ${playing.name}" else "El televisor no acepto el nuevo capitulo",
                    Toast.LENGTH_LONG,
                ).show()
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
        setOnClickListener { showDevicePicker(activity) }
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
     * lo que se esta reproduciendo.
     */
    fun showDevicePicker(activity: Activity) {
        val context = appContext ?: activity
        val progress = AlertDialog.Builder(activity)
            .setMessage("Buscando televisores DLNA en la red...")
            .setCancelable(false)
            .create()
        progress.show()

        CoroutineScope(Dispatchers.Main).launch {
            val info = withContext(Dispatchers.IO) {
                val discovery = SsdpDiscovery.discover(context, timeoutMs = 8_000)
                var devices = discovery.responses.mapNotNull { response ->
                    UpnpDescriptor.fetch(response.location, response.address)
                }.distinctBy { it.udn.ifBlank { it.location } }
                // Si el SSDP no devuelve nada, se barre la subred local: hay
                // routers que filtran el multicast y el TV sigue contestando
                // por HTTP.
                val scanned = devices.isEmpty()
                if (scanned) {
                    devices = SubnetScanner.scan(context).distinctBy { it.udn.ifBlank { it.location } }
                }
                ScanInfo(devices, discovery.packets, discovery.targets, scanned)
            }
            progress.dismiss()
            if (info.devices.isEmpty()) {
                showNotFound(activity, info)
                return@launch
            }
            showDeviceList(activity, info.devices)
        }
    }

    /** Datos del escaneo (para el dialogo de diagnostico). */
    private data class ScanInfo(
        val devices: List<UpnpDevice>,
        val packets: Int,
        val targets: List<String>,
        val subnetScanned: Boolean,
    )

    /** Dialogo cuando no se ha encontrado ningun televisor. */
    private fun showNotFound(activity: Activity, info: ScanInfo) {
        val wifi = NetworkUtils.isWifiConnected(appContext ?: activity)
        val ip = NetworkUtils.localIpAddress(appContext ?: activity)
        val message = buildString {
            append("No se ha encontrado ningun televisor.\n\n")
            append("Paquetes SSDP recibidos: ${info.packets}\n")
            if (!info.targets.isEmpty()) append("Buscado en: ${info.targets.joinToString(", ")}\n")
            if (info.subnetScanned) append("Subred local revisada: sin descriptores\n")
            append("Wi-Fi del movil: ${if (wifi) "conectado" else "NO conectado"}\n")
            if (ip != null) append("IP del movil: $ip\n")
            append("\nSi el televisor esta encendido, prueba a buscar otra vez o a")
            append("introducir su IP a mano.")
        }
        AlertDialog.Builder(activity)
            .setTitle("No se ha encontrado ningun televisor")
            .setMessage(message)
            .setPositiveButton("Buscar otra vez") { _, _ -> showDevicePicker(activity) }
            .setNeutralButton("Introducir IP") { _, _ -> askForIp(activity) }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    /** Pide la IP del televisor y lo busca directamente. */
    private fun askForIp(activity: Activity) {
        val input = EditText(activity).apply {
            hint = "192.168.1.50"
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
            .show()
    }

    /** Busca un televisor por IP (SSDP directo y descriptor por HTTP). */
    private fun searchByIp(activity: Activity, ip: String) {
        val context = appContext ?: activity
        val progress = AlertDialog.Builder(activity)
            .setMessage("Buscando en $ip...")
            .setCancelable(false)
            .create()
        progress.show()
        CoroutineScope(Dispatchers.Main).launch {
            val device = withContext(Dispatchers.IO) {
                val response = SsdpDiscovery.queryHost(ip)
                response?.let { UpnpDescriptor.fetch(it.location, ip) }
                    ?: UpnpDescriptor.fetchFromIp(ip)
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
                castCurrent(activity, devices[which])
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    /** Manda al televisor lo que se esta reproduciendo ahora. */
    private fun castCurrent(activity: Activity, device: UpnpDevice) {
        val playing = runCatching { PlayerBridge.currentLink(activity) }.getOrNull()
        if (playing == null) {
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
                .show()
            return
        }
        // Si lo que se reproduce esta en el movil, el TV no puede abrirlo
        // directamente: se sirve por HTTP desde aqui.
        val local = playing.localFile
        if (local != null) {
            sendLocalFile(activity, device, local, playing.name)
            return
        }
        send(activity, device, playing.url, playing.name)
    }

    /** Envia un archivo del movil sirviéndolo por HTTP. */
    private fun sendLocalFile(
        activity: Activity,
        device: UpnpDevice,
        file: File,
        name: String,
    ) {
        val context = appContext ?: activity
        val progress = AlertDialog.Builder(activity)
            .setMessage("Transmitiendo $name...")
            .setCancelable(false)
            .create()
        progress.show()
        CoroutineScope(Dispatchers.Main).launch {
            val result = withContext(Dispatchers.IO) {
                val ip = NetworkUtils.localIpAddress(context)
                if (ip == null) {
                    "No se ha podido Averiguar la IP local del telefono"
                } else {
                    val extension = file.extension.ifBlank { "mp4" }
                    val subtitles = subtitleOf(file)
                    val base = server.start(
                        address = ip,
                        video = file,
                        subtitles = subtitles,
                        videoPath = "/media.$extension",
                    )
                    if (base == null) {
                        "No se pudo arrancar el servidor HTTP"
                    } else {
                        val media = server.url("/media.$extension")
                        val subtitleUrl = subtitles?.let { server.url("/subs.srt") }
                        val ok = AvTransportClient.setUri(device, media, name, subtitleUrl) &&
                            AvTransportClient.play(device)
                        if (ok) "Enviado a ${device.friendlyName}: $name" else "El televisor no acepto la orden"
                    }
                }
            }
            progress.dismiss()
            if (result.startsWith("Enviado")) {
                session = Session(device, "file://${file.absolutePath}", name)
                runCatching { PlayerBridge.pauseLocal(activity) }
            }
            Toast.makeText(activity, result, Toast.LENGTH_LONG).show()
        }
    }

    /** Subtitulo con el mismo nombre que el video. */
    private fun subtitleOf(file: File): File? {
        val folder = file.parentFile ?: return null
        val base = file.nameWithoutExtension
        return folder.listFiles()?.firstOrNull { candidate ->
            candidate.isFile && candidate.extension.equals("srt", ignoreCase = true) &&
                candidate.nameWithoutExtension.equals(base, ignoreCase = true)
        }
    }

    /** Envia un enlace al televisor y abre la sesion de seguimiento. */
    private fun send(activity: Activity, device: UpnpDevice, url: String, name: String) {
        val progress = AlertDialog.Builder(activity)
            .setMessage("Transmitiendo a ${device.friendlyName}...")
            .setCancelable(false)
            .create()
        progress.show()
        CoroutineScope(Dispatchers.Main).launch {
            val ok = withContext(Dispatchers.IO) {
                AvTransportClient.setUri(device, url, name) && AvTransportClient.play(device)
            }
            progress.dismiss()
            if (ok) {
                session = Session(device, url, name)
                // Se pausa el movil para no oirlo a la vez que en la TV.
                runCatching { PlayerBridge.pauseLocal(activity) }
                Toast.makeText(
                    activity,
                    "Enviado a ${device.friendlyName}: $name",
                    Toast.LENGTH_LONG,
                ).show()
            } else {
                Toast.makeText(
                    activity,
                    "El televisor no acepto la orden",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /** Opcion secundaria: enviar un video ya descargado. */
    private fun pickDownloadedFile(activity: Activity, device: UpnpDevice) {
        ensurePermission(activity) {
            val videos = VideoFiles.list(appContext ?: activity)
            if (videos.isEmpty()) {
                AlertDialog.Builder(activity)
                    .setTitle("No hay descargas")
                    .setMessage("No se ha encontrado ningun video descargado en el telefono.")
                    .setPositiveButton("Cerrar", null)
                    .show()
                return@ensurePermission
            }
            val labels = videos.map { video ->
                "${video.name} (${video.file.length() / 1024 / 1024} MB)"
            }.toTypedArray()
            AlertDialog.Builder(activity)
                .setTitle("Que video se reproduce en ${device.friendlyName}?")
                .setItems(labels) { _, which ->
                    castFile(activity, device, videos[which])
                }
                .setNegativeButton("Cancelar", null)
                .show()
        }
    }

    /** Envia un archivo descargado (servidor HTTP propio). */
    private fun castFile(activity: Activity, device: UpnpDevice, video: VideoFiles.Video) {
        val context = appContext ?: activity
        val progress = AlertDialog.Builder(activity)
            .setMessage("Transmitiendo ${video.name}...")
            .setCancelable(false)
            .create()
        progress.show()
        CoroutineScope(Dispatchers.Main).launch {
            val result = withContext(Dispatchers.IO) {
                val ip = NetworkUtils.localIpAddress(context)
                if (ip == null) {
                    "No se ha podido Averiguar la IP local del telefono"
                } else {
                    val base = server.start(ip, video.file, video.subtitles)
                    if (base == null) {
                        "No se pudo arrancar el servidor HTTP"
                    } else {
                        val media = server.url("/media.mp4")
                        val subtitles = video.subtitles?.let { server.url("/subs.srt") }
                        val ok = AvTransportClient.setUri(device, media, video.name, subtitles) &&
                            AvTransportClient.play(device)
                        if (ok) "Enviado: ${video.name}" else "El televisor no acepto la orden"
                    }
                }
            }
            progress.dismiss()
            Toast.makeText(activity, result, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Pide los permisos de lectura de archivos si hacen falta (solo para la
     * opcion de enviar una descarga).
     */
    private fun ensurePermission(activity: Activity, onGranted: () -> Unit) {
        val permissions = requiredPermissions()
        if (permissions.isEmpty()) {
            onGranted()
            return
        }
        val missing = permissions.filter { !isGranted(activity, it) }
        if (missing.isEmpty()) {
            onGranted()
            return
        }
        activity.requestPermissions(missing.toTypedArray(), REQUEST_CODE)
        handler.postDelayed({
            val granted = missing.all { isGranted(activity, it) }
            if (granted) onGranted() else {
                Toast.makeText(
                    activity,
                    "Sin permiso para leer los videos descargados",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }, 1_500L)
    }

    /** true si el permiso ya esta concedido. */
    private fun isGranted(activity: Activity, permission: String): Boolean =
        if (Build.VERSION.SDK_INT >= 23) {
            activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    /** Permisos que hacen falta segun la version de Android. */
    private fun requiredPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 33 -> arrayOf("android.permission.READ_MEDIA_VIDEO")
        Build.VERSION.SDK_INT >= 23 -> arrayOf("android.permission.READ_EXTERNAL_STORAGE")
        else -> emptyArray()
    }

    private const val REQUEST_CODE = 4711
}
