package com.anonimo00.listas

import android.app.Activity
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout

/**
 * Lectura de la pantalla de contenido ("resultado") que hay en pantalla y
 * colocación del botón de listas.
 *
 * CloudStream abre cada contenido (película, serie, lista…) con un fragment
 * que guarda `url`, `apiName` y `name` en sus `arguments` públicos (los
 * mismos que [com.lagradost.cloudstream3.ResultFragment] lee con
 * `getStoredData()`). Leerlos desde ahí evita la reflexión profunda sobre los
 * ViewModels: si una versión futura cambia la estructura interna de la app,
 * esto sigue funcionando.
 *
 * El botón se coloca en el primer anclaje que funcione:
 *
 *  1. el FlowLayout de las insignias de metadatos (sitio/tipo/año…), para que
 *     se vea como una insignia más;
 *  2. el CardView del póster (superpuesto en su esquina superior derecha);
 *  3. la raíz de la pantalla (último recurso).
 *
 * Si ningún anclaje funciona no se coloca nada: la app sigue funcionando.
 */
object ResultScreen {

    private const val TAG = "MisListas"

    /** Etiqueta del botón de listas (para no colocarlo dos veces). */
    const val CHIP_TAG = "com.anonimo00.listas.chip"

    /** El contenido que muestra la pantalla. */
    data class Current(
        val url: String,
        val apiName: String,
        val name: String,
        /** Vista de la pantalla (donde se coloca el botón). */
        val root: View,
    ) {
        /** true si la pantalla muestra una lista guardada del plugin. */
        val isPlaylist: Boolean
            get() = PlaylistUrls.playlistId(url) != null

        /** Id de la lista guardada (null si no es una lista). */
        val playlistId: String?
            get() = PlaylistUrls.playlistId(url)
    }

    /**
     * Busca la pantalla de contenido visible. Puede haber varias en la pila
     * de atrás; se prefiere la que está mostrada.
     */
    fun find(activity: Activity): Current? {
        val decor = activity.window?.decorView
            ?: return null
        val content = decor.findViewById<ViewGroup>(android.R.id.content) ?: return null
        val fragmentManager = noArg(activity, "getSupportFragmentManager") ?: return null
        val titleId = activity.resources.getIdentifier(
            "result_title", "id", activity.packageName,
        )

        val strict = mutableListOf<Current>()
        val loose = mutableListOf<Current>()
        var total = 0
        var conDatos = 0
        for (fragment in collectFragments(fragmentManager)) {
            total++
            val arguments = noArg(fragment, "getArguments") ?: continue
            val url = stringArgument(arguments, "url") ?: continue
            val apiName = stringArgument(arguments, "apiName") ?: continue
            val view = noArg(fragment, "getView") as? View ?: continue
            conDatos++
            val name = stringArgument(arguments, "name") ?: url
            val current = Current(url, apiName, name, view)
            // Pasada estricta: pantalla de contenido con titulo (no el
            // reproductor ni la portada). El reproductor NUNCA entra en
            // ninguna pasada: sus arguments no llevan url/apiName.
            if (titleId == 0 || view.findViewById<View>(titleId) != null) {
                strict += current
            } else {
                loose += current
            }
        }
        // Si ninguna vista tiene el titulo (una version de la app lo movio o
        // renombro), se usa la segunda pasada: fragment con url+apiName+vista
        // visible. Sin esto el boton desaparecia entero al cambiar el layout.
        val candidates = if (strict.isEmpty()) loose else strict
        val result = candidates.firstOrNull { it.root.isShown } ?: candidates.firstOrNull()
        if (result == null) {
            logNoScreen(total, conDatos, titleId)
        } else if (strict.isEmpty()) {
            logLooseRescue(result.url)
        }
        return result
    }

    /** Ultima vez que se registro un "no hay pantalla de contenido". */
    private var lastNoScreenLog = 0L

    /**
     * Diagnostico (con throttle) de por que no se detecta ninguna pantalla de
     * contenido: sin esto, cuando la app cambia la estructura es adivinar.
     */
    private fun logNoScreen(total: Int, conDatos: Int, titleId: Int) {
        val now = System.currentTimeMillis()
        if (now - lastNoScreenLog < 15_000L) return
        lastNoScreenLog = now
        Log.w(
            TAG,
            "Sin pantalla de contenido: $total fragments en total, $conDatos " +
                "con url/apiName/vista, id de result_title=$titleId",
        )
    }

    /** Avisa (con throttle) cuando la deteccion estricta fallo y salvo la holgada. */
    private var lastLooseLog = 0L

    private fun logLooseRescue(url: String) {
        val now = System.currentTimeMillis()
        if (now - lastLooseLog < 60_000L) return
        lastLooseLog = now
        Log.w(TAG, "Pantalla detectada sin result_title (layout cambio?): $url")
    }

    /** El botón de listas ya colocado en esta pantalla (null si no hay). */
    fun findChip(current: Current): Button? =
        current.root.findViewWithTag(CHIP_TAG) as? Button

    /**
     * Coloca el botón de listas en la pantalla. [text] es "Listas" dentro de
     * una lista guardada o "+ Lista" en cualquier otro contenido.
     *
     * @return true si el botón quedó colocado (o ya estaba).
     */
    fun placeChip(activity: Activity, current: Current, text: String, onClick: () -> Unit): Boolean {
        if (findChip(current) != null) {
            // Ya colocado: solo se refresca el texto (la misma vista puede
            // reutilizarse al navegar entre contenidos).
            findChip(current)?.text = text
            return true
        }
        val chip = buildChip(activity, text, onClick)
        val anchors = listOfNotNull(
            metaAnchor(activity, current),
            posterAnchor(activity, current),
            current.root as? ViewGroup,
        )
        for (anchor in anchors) {
            if (place(anchor, chip, anchor is FrameLayout)) return true
        }
        Log.w(TAG, "Ningun anclaje disponible para el boton de listas")
        return false
    }

    private fun buildChip(activity: Activity, text: String, onClick: () -> Unit): Button =
        Button(activity).apply {
            this.text = text
            textSize = 12f
            isAllCaps = false
            setTextColor(0xFFFFFFFF.toInt())
            val padding = (10 * activity.resources.displayMetrics.density).toInt()
            setPadding(padding, padding / 2, padding, padding / 2)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = (16 * activity.resources.displayMetrics.density)
                setColor(0x66000000)
            }
            tag = CHIP_TAG
            setOnClickListener { onClick() }
        }

    /** El FlowLayout de las insignias (sitio/tipo/año…), si existe. */
    private fun metaAnchor(activity: Activity, current: Current): ViewGroup? {
        val id = activity.resources.getIdentifier("result_meta_site", "id", activity.packageName)
        if (id == 0) return null
        val meta = current.root.findViewById<View>(id) ?: return null
        return meta.parent as? ViewGroup
    }

    /** El CardView del póster (es un FrameLayout), si existe. */
    private fun posterAnchor(activity: Activity, current: Current): ViewGroup? {
        val id = activity.resources.getIdentifier("result_poster_holder", "id", activity.packageName)
        if (id == 0) return null
        return current.root.findViewById<View>(id) as? ViewGroup
    }

    private fun place(anchor: ViewGroup, chip: View, overlay: Boolean): Boolean = runCatching {
        // Margen propio para que el chip no quede pegado al borde ni a las
        // insignias vecinas (antes se veia chueco segun el layout ancla).
        val margin = (6 * anchor.resources.displayMetrics.density).toInt()
        if (overlay) {
            anchor.addView(
                chip,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END,
                ).apply {
                    topMargin = margin * 2
                    marginEnd = margin * 2
                },
            )
        } else {
            anchor.addView(
                chip,
                ViewGroup.MarginLayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    setMargins(margin, margin, margin, margin)
                },
            )
        }
        true
    }.getOrElse { false }

    // ---------------- utilidades de lectura ----------------

    /** Invoca un metodo publico sin argumentos (null si no existe). */
    private fun noArg(target: Any, name: String): Any? = runCatching {
        target.javaClass.methods.firstOrNull {
            it.name == name && it.parameterCount == 0
        }?.invoke(target)
    }.getOrNull()

    /** String de un Bundle (null si no existe). */
    private fun stringArgument(bundle: Any, key: String): String? = runCatching {
        val method = bundle.javaClass.methods.firstOrNull {
            it.name == "getString" && it.parameterCount == 1 &&
                it.parameterTypes[0] == String::class.java
        } ?: return null
        method.invoke(bundle, key) as? String
    }.getOrNull()

    /** Todos los fragments, incluidos los anidados (NavHostFragment). */
    private fun collectFragments(manager: Any): List<Any> {
        val result = mutableListOf<Any>()
        for (fragment in fragmentsOf(manager)) {
            result.add(fragment)
            // Los fragments anidados (NavHostFragment y companhia) tambien
            // cuentan: se aplanan en la misma lista.
            result.addAll(collectFragments(fragment))
        }
        return result
    }

    private fun fragmentsOf(obj: Any): List<Any> {
        runCatching {
            val direct = noArg(obj, "getFragments") as? List<*>
            if (direct != null) return direct.filterNotNull()
        }
        runCatching {
            val childManager = noArg(obj, "getChildFragmentManager") ?: return emptyList()
            val list = noArg(childManager, "getFragments") as? List<*> ?: return emptyList()
            return list.filterNotNull()
        }
        return emptyList()
    }
}