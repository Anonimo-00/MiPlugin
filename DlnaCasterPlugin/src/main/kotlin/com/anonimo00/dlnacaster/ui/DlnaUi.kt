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
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.anonimo00.dlnacaster.http.LocalHttpServer
import com.anonimo00.dlnacaster.media.VideoFiles
import com.anonimo00.dlnacaster.net.NetworkUtils
import com.anonimo00.dlnacaster.net.SubnetScanner
import com.anonimo00.dlnacaster.soap.AvTransportClient
import com.anonimo00.dlnacaster.ssdp.SsdpDiscovery
import com.anonimo00.dlnacaster.upnp.UpnpDescriptor
import com.anonimo00.dlnacaster.upnp.UpnpDevice
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Integracion con la interfaz de CloudStream.
 *
 * El boton va en la pantalla de descargas. Esa pantalla es el fragment
 * `com.lagradost.cloudstream3.ui.download.DownloadFragment`, que cuelga del
 * `NavHostFragment` de `MainActivity`, asi que se buscan los fragments de
 * forma **recursiva** (los fragments de un NavHostFragment viven en su
 * `childFragmentManager`, no en el de la activity).
 *
 * El boton se coloca en la barra superior de esa pantalla (`downloadAppbar`),
 * con el color de acento del tema y en formato de pastilla pequena, para
 * que no tape la lista ni aparezca en el reproductor.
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

    /** true si el sondeo del boton esta activo. */
    private var polling = false

    /**
     * Se llama al volver a primer plano: coloca el boton si procede y keeps
     * vigilando la pantalla (al cambiar de pestana el fragment se recrea y
     * hay que volver a colocar el boton).
     */
    fun onResume(activity: Activity) {
        watched = WeakReference(activity)
        placeButton(activity)
        startPolling()
    }

    /** Se llama al pausar la activity: se deja de sondear. */
    fun onPause(activity: Activity) {
        if (watched?.get() === activity) {
            polling = false
        }
    }

    /** Sondeo: coloca el boton cada segundo mientras la pantalla esta viva. */
    private fun startPolling() {
        if (polling) return
        polling = true
        handler.post(pollRunnable)
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            val activity = watched?.get()
            if (activity == null || activity.isFinishing ||
                (Build.VERSION.SDK_INT >= 17 && activity.isDestroyed)
            ) {
                polling = false
                return
            }
            placeButton(activity)
            handler.postDelayed(this, 1_000)
        }
    }

    /** Busca la pantalla de descargas y coloca el boton (si no esta ya). */
    private fun placeButton(activity: Activity) {
        runCatching {
            val root = activity.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)
                ?: return
            if (root.findViewWithTag<View>(BUTTON_TAG) != null) return
            val container = findDownloadsContainer(activity, root) ?: return
            val button = buildButton(activity)
            container.addView(button, buttonParams(container, activity))
            Log.d(TAG, "Boton de DLNA anadido a ${activity.javaClass.simpleName}")
        }.onFailure {
            Log.w(TAG, "No se pudo anadir el boton de DLNA: ${it.message}")
        }
    }

    /** Parametros del boton segun el contenedor. */
    private fun buttonParams(container: ViewGroup, activity: Activity): ViewGroup.LayoutParams {
        val margin = dp(activity, 8)
        return if (container is LinearLayout) {
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginStart = margin
                topMargin = margin
                bottomMargin = margin
            }
        } else {
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                (this as? ViewGroup.MarginLayoutParams)?.marginStart = margin
            }
        }
    }

    /**
     * Devuelve el contenedor donde va el boton:
     *  - la barra superior del fragment de descargas, o
     *  - el fragment entero, o
     *  - (respaldo) el contenedor del NavHost si la pestana seleccionada es
     *    la de descargas.
     */
    private fun findDownloadsContainer(activity: Activity, root: ViewGroup): ViewGroup? {
        val fragmentView = findDownloadsFragmentView(activity)
        if (fragmentView != null) {
            Log.d(TAG, "Fragment de descargas: ${fragmentView.javaClass.name}")
            val appBar = findById(fragmentView, activity, "downloadAppbar")
                ?: findById(fragmentView, activity, "downloadStorageAppbar")
            if (appBar is ViewGroup) return appBar
            // Respaldo: la primera barra horizontal de la pantalla (donde
            // suele estar el titulo "Descargas").
            findHorizontalBar(fragmentView)?.let { return it }
            if (fragmentView is ViewGroup) return fragmentView
        } else {
            Log.d(TAG, "No hay fragment de descargas visible")
        }
        // Respaldo: si la pestana activa del menu inferior es la de
        // descargas, se pone el boton junto al contenedor de navegacion.
        if (isDownloadsTab(activity, root)) {
            val navHost = findById(root, activity, "navHostFragment")
            val parent = navHost?.parent as? ViewGroup
            if (parent != null) return parent
        }
        return null
    }

    /** Barra horizontal de la pantalla (la que lleva el titulo). */
    private fun findHorizontalBar(root: View): ViewGroup? {
        val queue = ArrayDeque<View>()
        queue.add(root)
        var firstHorizontal: ViewGroup? = null
        while (queue.isNotEmpty()) {
            val view = queue.removeFirst()
            if (view is LinearLayout && view.orientation == LinearLayout.HORIZONTAL) {
                val hasTitle = (0 until view.childCount).any { index ->
                    val child = view.getChildAt(index)
                    child is TextView && child.text?.toString()
                        ?.contains("descarg", ignoreCase = true) == true
                }
                if (hasTitle) return view
                if (firstHorizontal == null) firstHorizontal = view
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) queue.add(view.getChildAt(index))
            }
        }
        return firstHorizontal
    }

    /**
     * Vista del fragment de descargas (buscando tambien dentro de los
     * childFragmentManager de los fragments).
     */
    private fun findDownloadsFragmentView(activity: Activity): View? {
        val manager = runCatching {
            val method = activity.javaClass.methods.firstOrNull {
                it.name == "getSupportFragmentManager" && it.parameterCount == 0
            } ?: return null
            method.invoke(activity)
        }.getOrNull() ?: return null
        val fragments = collectFragments(manager)
        val download = fragments.firstOrNull { fragment ->
            val name = fragment.javaClass.name
            name.contains("ui.download") && !name.contains("player")
        } ?: return null
        val view = runCatching {
            val method = download.javaClass.methods.firstOrNull {
                it.name == "getView" && it.parameterCount == 0
            } ?: return null
            method.invoke(download) as? View
        }.getOrNull() ?: return null
        // Solo si esta visible: si no, el fragment no es el de la pantalla
        // actual.
        return if (view.isShown) view else null
    }

    /** Todos los fragments, incluidos los de los NavHostFragment. */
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

    /** true si la pestana seleccionada del menu inferior es Descargas. */
    private fun isDownloadsTab(activity: Activity, root: ViewGroup): Boolean {
        val navigation = findNavigationView(root) ?: return false
        val title = selectedTitle(navigation)
        return title.contains("descarga", ignoreCase = true) ||
            title.contains("download", ignoreCase = true)
    }

    /** Titulo del elemento seleccionado del menu. */
    private fun selectedTitle(navigation: View): String {
        val item = runCatching {
            val method = navigation.javaClass.methods.firstOrNull {
                it.name == "getSelectedItem" && it.parameterCount == 0
            } ?: return ""
            method.invoke(navigation)
        }.getOrNull() ?: return ""
        return runCatching {
            val titleMethod = item.javaClass.methods.firstOrNull {
                it.name == "getTitle" && it.parameterCount == 0
            } ?: return ""
            titleMethod.invoke(item)?.toString().orEmpty()
        }.getOrDefault("")
    }

    /** Busca el menu de navegacion inferior. */
    private fun findNavigationView(root: ViewGroup): View? {
        val queue = ArrayDeque<View>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val view = queue.removeFirst()
            val name = view.javaClass.name
            if (name.contains("BottomNavigationView") || name.contains("NavigationBarView")) {
                return view
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) queue.add(view.getChildAt(index))
            }
        }
        return null
    }

    /** Busca un id de recurso por nombre (sin depender de la clase R). */
    private fun findById(root: View, activity: Activity, name: String): View? {
        val id = activity.resources.getIdentifier(name, "id", activity.packageName)
        if (id == 0) return null
        return runCatching { root.findViewById<View>(id) }.getOrNull()
    }

    /** Crea el boton (pequeno, con los colores del tema). */
    private fun buildButton(activity: Activity): TextView = TextView(activity).apply {
        text = "DLNA"
        textSize = 12f
        gravity = Gravity.CENTER
        includeFontPadding = false
        val accent = themeColor(activity)
        setTextColor(accent)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(activity, 18).toFloat()
            setColor(accent and 0x33FFFFFF)
            setStroke(dp(activity, 1), accent and 0x99FFFFFF.toInt())
        }
        val padH = dp(activity, 14)
        val padV = dp(activity, 7)
        setPadding(padH, padV, padH, padV)
        tag = BUTTON_TAG
        setOnClickListener { showDevicePicker(activity) }
    }

    /** Color de acento del tema de la app. */
    @Suppress("DEPRECATION")
    private fun themeColor(activity: Activity): Int {
        val value = TypedValue()
        val resolved = activity.theme.resolveAttribute(android.R.attr.colorAccent, value, true)
        val color = if (resolved && value.resourceId != 0) {
            runCatching { activity.resources.getColor(value.resourceId) }.getOrDefault(0xFF2196F3.toInt())
        } else if (resolved) {
            value.data
        } else {
            0xFF2196F3.toInt()
        }
        return if (color == 0) 0xFF2196F3.toInt() else color
    }

    private fun dp(context: Context, value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    /**
     * Muestra la lista de televisores encontrados y, al elegir uno, los
     * videos descargados.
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
            showFilePicker(activity, device)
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
                showFilePicker(activity, devices[which])
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    /** Lista de videos descargados. */
    private fun showFilePicker(activity: Activity, device: UpnpDevice) {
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
                    cast(activity, device, videos[which])
                }
                .setNegativeButton("Cancelar", null)
                .show()
        }
    }

    /** Envia el video al televisor. */
    private fun cast(activity: Activity, device: UpnpDevice, video: VideoFiles.Video) {
        val context = appContext ?: activity
        val progress = AlertDialog.Builder(activity)
            .setMessage("Transmitiendo a ${device.friendlyName}...")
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
                        if (ok) "Enviado a ${device.friendlyName}" else "El televisor no acepto la orden"
                    }
                }
            }
            progress.dismiss()
            Toast.makeText(activity, result, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Pide los permisos de lectura de archivos si hacen falta.
     *
     * Los permisos de red (INTERNET, ACCESS_WIFI_STATE...) son normales y no
     * hay que pedirlos en tiempo de ejecucion; los de almacenamiento si.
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
        // Cuando el usuario acepta, se sigue cuando el permiso ya esta.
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
