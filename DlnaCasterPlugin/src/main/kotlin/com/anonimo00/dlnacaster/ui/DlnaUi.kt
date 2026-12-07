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
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.anonimo00.dlnacaster.http.LocalHttpServer
import com.anonimo00.dlnacaster.media.VideoFiles
import com.anonimo00.dlnacaster.net.NetworkUtils
import com.anonimo00.dlnacaster.soap.AvTransportClient
import com.anonimo00.dlnacaster.ssdp.SsdpDiscovery
import com.anonimo00.dlnacaster.upnp.UpnpDescriptor
import com.anonimo00.dlnacaster.upnp.UpnpDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Integracion con la interfaz de CloudStream.
 *
 * El boton se inyecta en la pantalla de descargas: se busca el texto
 * "Descargas" (el titulo de la seccion) y se pone el boton justo debajo.
 * Si no se encuentra, se anade como boton flotante en la pantalla.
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

    /**
     * Comprueba si [activity] es la pantalla de descargas y, si lo es, anade
     * el boton de transmision.
     */
    fun install(activity: Activity) {
        runCatching {
            val root = activity.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)
                ?: return
            if (root.findViewWithTag<View>(BUTTON_TAG) != null) return
            if (!isDownloadsScreen(activity, root)) return
            val button = buildButton(activity)
            val anchor = findDownloadsTitle(root)
            val parent = anchor?.parent as? ViewGroup
            if (parent is LinearLayout && anchor != null) {
                val index = parent.indexOfChild(anchor) + 1
                parent.addView(button, index, linearParams())
            } else {
                root.addView(button, floatingParams())
            }
            Log.d(TAG, "Boton de DLNA anadido a ${activity.javaClass.simpleName}")
        }.onFailure {
            Log.w(TAG, "No se pudo anadir el boton de DLNA: ${it.message}")
        }
    }

    /** true si la pantalla parece la de descargas. */
    private fun isDownloadsScreen(activity: Activity, root: ViewGroup): Boolean {
        val className = activity.javaClass.name
        if (className.contains("download", ignoreCase = true)) return true
        val title = activity.title?.toString().orEmpty()
        if (title.contains("descarga", ignoreCase = true)) return true
        return findDownloadsTitle(root) != null
    }

    /** Busca el texto "Descargas" de la seccion. */
    private fun findDownloadsTitle(root: ViewGroup): View? {
        val queue = ArrayDeque<View>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val view = queue.removeFirst()
            if (view is TextView) {
                val text = view.text?.toString().orEmpty()
                if (text.contains("descarga", ignoreCase = true)) return view
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) queue.add(view.getChildAt(index))
            }
        }
        return null
    }

    /** Crea el boton. */
    private fun buildButton(activity: Activity): Button = Button(activity).apply {
        text = "Transmitir por DLNA"
        textSize = 13f
        isAllCaps = false
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 24f
            setColor(0xCC1565C0.toInt())
        }
        setPadding(28, 16, 28, 16)
        tag = BUTTON_TAG
        setOnClickListener { showDevicePicker(activity) }
    }

    private fun linearParams(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    )

    private fun floatingParams(): FrameLayout.LayoutParams = FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
        Gravity.BOTTOM or Gravity.END,
    ).apply {
        setMargins(32, 32, 32, 96)
    }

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
            val devices = withContext(Dispatchers.IO) {
                val lock = NetworkUtils.MulticastLock(context)
                val responses = SsdpDiscovery.discover(timeoutMs = 6_000, lock = lock)
                responses.mapNotNull { response ->
                    UpnpDescriptor.fetch(response.location, response.address)
                }.distinctBy { it.udn.ifBlank { it.location } }
            }
            progress.dismiss()
            if (devices.isEmpty()) {
                AlertDialog.Builder(activity)
                    .setTitle("No se ha encontrado ningun televisor")
                    .setMessage(
                        "Comprueba que el telefono y el televisor estan en la misma red Wi-Fi " +
                            "y que el televisor tenga activada la funciones DLNA.",
                    )
                    .setPositiveButton("Cerrar", null)
                    .show()
                return@launch
            }
            showDeviceList(activity, devices)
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
            .setMessage("Transmitiendo a ${device.friendlyName}…")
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
