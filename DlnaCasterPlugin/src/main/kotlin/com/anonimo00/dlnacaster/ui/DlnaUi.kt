package com.anonimo00.dlnacaster.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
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
import android.widget.FrameLayout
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
 * El boton se inyecta en la pantalla de descargas. Para no colarse en otras
 * pantallas (por ejemplo en el reproductor, que tambien tiene un boton de
 * "Descargar") se busca el fragmento de descargas de CloudStream
 * (`com.lagradost.cloudstream3.ui.download.DownloadFragment`) en lugar de
 * fiarse del nombre de la activity o de cualquier texto que contenga
 * "descarga".
 *
 * El boton es pequeno, con los colores del tema y en la misma fila que el
 * titulo "Descargas", para que no tape la lista ni el reproductor.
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

    /** Pantalla donde esta puesto el boton (para quitarlo al salir). */
    private var buttonHost: WeakReference<View>? = null

    /**
     * Comprueba si [activity] muestra la pantalla de descargas y, si lo es,
     * anade el boton de transmision.
     */
    fun install(activity: Activity) {
        runCatching {
            val root = activity.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)
                ?: return
            // Si el boton esta en otra pantalla, se quita de alli.
            val host = buttonHost?.get()
            if (host != null && host.isAttachedToWindow && !isDescendant(root, host)) {
                (host.parent as? ViewGroup)?.removeView(host)
                buttonHost = null
            }
            if (root.findViewWithTag<View>(BUTTON_TAG) != null) return

            // La pantalla de descargas se monta despues, asi que se reintenta
            // unas cuantas veces.
            for (delay in longArrayOf(0L, 300L, 900L, 1_800L)) {
                handler.postDelayed({ placeButton(activity) }, delay)
            }
        }.onFailure {
            Log.w(TAG, "No se pudo anadir el boton de DLNA: ${it.message}")
        }
    }

    /** Busca la pantalla de descargas y coloca el boton. */
    private fun placeButton(activity: Activity) {
        runCatching {
            if (activity.isFinishing) return
            val root = activity.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)
                ?: return
            if (root.findViewWithTag<View>(BUTTON_TAG) != null) return
            val downloadsView = findDownloadsView(activity) ?: return
            val button = buildButton(activity)
            val title = findDownloadsTitle(downloadsView)
            val titleParent = title?.parent as? ViewGroup
            val placed = if (titleParent is LinearLayout &&
                titleParent.orientation == LinearLayout.HORIZONTAL
            ) {
                titleParent.addView(
                    button,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginStart = dp(activity, 10) },
                )
                true
            } else {
                val container = downloadsView as? ViewGroup ?: return
                addToTop(container, button, activity)
                true
            }
            if (placed) {
                buttonHost = WeakReference(button)
                Log.d(TAG, "Boton de DLNA anadido a ${activity.javaClass.simpleName}")
            }
        }.onFailure {
            Log.w(TAG, "No se pudo colocar el boton de DLNA: ${it.message}")
        }
    }

    /** true si [child] esta dentro de [parent]. */
    private fun isDescendant(parent: ViewGroup, child: View): Boolean {
        var current: View? = child
        while (current != null) {
            if (current === parent) return true
            current = current.parent as? View
        }
        return false
    }

    /**
     * Devuelve la vista del fragmento de descargas de CloudStream (null si
     * no estamos en esa pantalla).
     *
     * Se usa reflexion para no depender de androidx en el plugin.
     */
    private fun findDownloadsView(activity: Activity): View? {
        val manager = runCatching {
            val method = activity.javaClass.methods.firstOrNull {
                it.name == "getSupportFragmentManager" && it.parameterCount == 0
            } ?: return null
            method.invoke(activity)
        }.getOrNull() ?: return null
        val fragments: List<*> = runCatching {
            val method = manager.javaClass.methods.firstOrNull {
                it.name == "getFragments" && it.parameterCount == 0
            } ?: return null
            method.invoke(manager) as? List<*>
        }.getOrNull() ?: emptyList<Any?>()
        val fragment = fragments.firstOrNull { fragment ->
            val name = fragment?.javaClass?.name ?: ""
            name.contains("ui.download") || name.contains("DownloadFragment")
        } ?: return null
        val view = runCatching {
            val method = fragment.javaClass.methods.firstOrNull {
                it.name == "getView" && it.parameterCount == 0
            } ?: return null
            method.invoke(fragment) as? View
        }.getOrNull() ?: return null
        // El fragmento puede estar recreandose: si no tiene hijos visibles,
        // se descarta.
        return view
    }

    /** Busca el texto "Descargas" dentro de la vista de descargas. */
    private fun findDownloadsTitle(root: View): View? {
        val queue = ArrayDeque<View>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val view = queue.removeFirst()
            if (view is TextView) {
                val text = view.text?.toString()?.trim().orEmpty()
                if (text.equals("Descargas", ignoreCase = true) ||
                    text.equals("Downloads", ignoreCase = true) ||
                    text.matches(Regex("(?i)^descargas?\\s*\\(\\d+\\)$"))
                ) {
                    return view
                }
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) queue.add(view.getChildAt(index))
            }
        }
        return null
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

    /** Anade el boton al principio del contenedor (encima de la lista). */
    private fun addToTop(container: ViewGroup, button: View, activity: Activity) {
        when (container) {
            is LinearLayout -> {
                val params = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    gravity = Gravity.END
                    topMargin = dp(activity, 8)
                    marginEnd = dp(activity, 8)
                }
                container.addView(button, 0, params)
            }
            is FrameLayout -> {
                val params = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END,
                ).apply {
                    topMargin = dp(activity, 10)
                    marginEnd = dp(activity, 12)
                }
                container.addView(button, params)
            }
            else -> {
                val params = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                container.addView(button, 0, params)
            }
        }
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
                val device = response?.let { UpnpDescriptor.fetch(it.location, ip) }
                    ?: UpnpDescriptor.fetchFromIp(ip)
                device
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
