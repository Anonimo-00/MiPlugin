package com.anonimo00.flixlatam

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.anonimo00.shared.Voe
import com.lagradost.cloudstream3.CloudStreamApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import kotlin.coroutines.resume
import org.json.JSONTokener

/**
 * WebView minimal para FlixLatam: carga reproductores protegidos por Cloudflare
 * (hglink.to, morencius.com, voe.sx...) y extrae enlaces .m3u8.
 *
 * SoloLatino ya demuestra que Cloudflare bloquea el HTTP directo a estos
 * dominios y que solo un WebView real los puede abrir. Aqui no se reimplementa
 * todo el machinery de SoloLatinoWeb (cache, cuota, client hints...): solo lo
 * justo para abrir un reproductor, esperar a que aparezca su playlist y leerla.
 *
 * ## Como saca el .m3u8
 *
 * El playlist de estos reproductores casi nunca esta en el HTML inicial: lo
 * pide el JavaScript del player unos segundos despues de cargar la pagina (via
 * XHR/fetch). Por eso se miran dos sitios a la vez:
 *
 *  1. **Peticiones de red interceptadas** ([shouldInterceptRequest]): es la
 *     forma mas fiable, porque atrapa la peticion del .m3u8 aunque el enlace
 *     este cifrado o se genere en tiempo de reproduccion.
 *  2. **El DOM**: por si el playlist viene embebido en un `video[src]` o en una
 *     URL suelta del javascript.
 *
 * Como el .m3u8 puede tardar unos segundos en aparecer, [extractM3u8] sondea
 * ambas fuentes hasta que encuentra algo (o se cumple el tiempo de espera).
 */
internal object FlixLatamWeb {
    private const val TAG = "FlixLatam"

    /** User-agent del WebView; el CDN de Voe lo exige al pedir el MP4. */
    internal const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; moto g52) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/159.0.0.0 Mobile Safari/537.36"

    /** Timeout para cargar una pagina del reproductor. */
    private const val LOAD_TIMEOUT_MS = 15_000L

    /** Tiempo maximo esperando a que el player pida el playlist (.m3u8). */
    private const val WAIT_M3U8_MS = 10_000L

    /** Tiempo maximo esperando a que Voe supere el reto y publique su JSON. */
    private const val VOE_WAIT_MS = 20_000L

    /** Recargas permitidas cuando Voe entrega el payload sin MP4 directo. */
    private const val VOE_MAX_RELOADS = 2

    /** Fuentes del reproductor Voe. */
    internal data class VoeStreams(val source: String?, val mp4: String?)

    /** Timeout de cada `evaluateJavascript`: si el renderer se queda colgado
     *  (reto de Cloudflare) no se deja colgar la resolucion entera. */
    private const val RAW_TIMEOUT_MS = 12_000L

    @Volatile
    private var view: WebView? = null

    @Volatile
    private var released = false

    @Volatile
    private var context: Context? = null

    /** Referencia debil a la Activity actual: el WebView tiene que formar
     *  parte de una ventana para cargar en todas las versiones de Android. */
    @Volatile
    private var activityRef: WeakReference<Activity>? = null

    /** URLs .m3u8 capturadas de las peticiones de red (ademas del DOM). */
    private val interceptedStreams = mutableListOf<String>()

    /**
     * Serializa el uso del WebView.
     *
     * CloudStream resuelve varios episodios en paralelo al encolar una
     * temporada, y el reproductor puede resolver a la vez que la cola. Todos
     * comparten este unico WebView: sin turno, una llamada a `loadUrl` pisa la
     * navegacion de otra y las evaluaciones JavaScript se quedan sin callback
     * hasta agotar el timeout.
     */
    private val browserMutex = Mutex()

    internal suspend fun <T> withBrowser(block: suspend () -> T): T =
        browserMutex.withLock { block() }

    /** Inicializa el navegador con el contexto del plugin. Debe llamarse desde
     *  `Plugin.load()` para poder adjuntar el WebView a la ventana. */
    fun attach(ctx: Context) {
        released = false
        if (context == null) context = ctx.applicationContext
        (ctx as? Activity)?.let { activityRef = WeakReference(it) }
    }

    /**
     * Carga [url] y espera hasta que el documento este listo.
     *
     * Devuelve true si la navegacion ocurrio (la URL cambio), false si hubo
     * timeout.
     */
    internal suspend fun loadLocked(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = LOAD_TIMEOUT_MS,
    ): Boolean {
        // Estado limpio por servidor: no mezclar el .m3u8 de un reproductor
        // con el del anterior.
        synchronized(interceptedStreams) { interceptedStreams.clear() }
        val web = ensureView()
        val started = System.currentTimeMillis()
        val previous = decode(evalRaw("location.href"))
        val previousDoc = decode(evalRaw("String(performance.timeOrigin||0)"))

        withContext(Dispatchers.Main) {
            web.loadUrl(url, headers)
        }

        val target = url.substringBefore("#")
        val deadline = started + timeoutMs
        var lastHref = ""
        var lastReady = ""
        while (System.currentTimeMillis() < deadline) {
            delay(150)
            // evaluateJavascript devuelve el resultado como JSON (con comillas):
            // hay que decodificarlo o `document.readyState` nunca vale "complete".
            val state = decode(
                evalRaw(
                    "String(performance.timeOrigin||0)" +
                        "String.fromCharCode(1)+location.href" +
                        "String.fromCharCode(1)+document.readyState",
                ),
            )
            val parts = state.split('\u0001')
            if (parts.size < 3) continue
            val docId = parts[0]
            val href = parts[1]
            val ready = parts[2]
            lastHref = href
            lastReady = ready
            val parsed = ready == "interactive" || ready == "complete"
            if (!parsed) continue
            val reloaded = docId.isNotBlank() && docId != previousDoc
            if (normalizeUrl(href) == normalizeUrl(target) || reloaded) {
                Log.d(TAG, "load ok (${System.currentTimeMillis() - started} ms): $url")
                return true
            }
            if (href.isNotBlank() && normalizeUrl(href) != normalizeUrl(previous) && href != "about:blank") {
                Log.d(TAG, "load ok (redirect to $href): $url")
                return true
            }
        }
        Log.w(
            TAG,
            "load timeout (${System.currentTimeMillis() - started} ms): $url " +
                "(href=$lastHref ready=$lastReady)",
        )
        return false
    }

    /**
     * Recarga [url] aunque ya sea la pagina cargada y espera a que el
     * documento sea nuevo (`performance.timeOrigin` distinto).
     */
    internal suspend fun reloadLocked(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = LOAD_TIMEOUT_MS,
    ): Boolean {
        synchronized(interceptedStreams) { interceptedStreams.clear() }
        val web = ensureView()
        val started = System.currentTimeMillis()
        val previousDoc = decode(evalRaw("String(performance.timeOrigin||0)"))
        withContext(Dispatchers.Main) {
            web.loadUrl(url, headers)
        }
        val deadline = started + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            delay(150)
            val state = decode(
                evalRaw(
                    "String(performance.timeOrigin||0)" +
                        "String.fromCharCode(1)+location.href" +
                        "String.fromCharCode(1)+document.readyState",
                ),
            )
            val parts = state.split('\u0001')
            if (parts.size < 3) continue
            val docId = parts[0]
            val ready = parts[2]
            val parsed = ready == "interactive" || ready == "complete"
            if (parsed && docId.isNotBlank() && docId != previousDoc) {
                Log.d(TAG, "reload ok (${System.currentTimeMillis() - started} ms): $url")
                return true
            }
        }
        Log.w(TAG, "reload timeout (${System.currentTimeMillis() - started} ms): $url")
        return false
    }

    /**
     * Espera el playlist y devuelve las URLs .m3u8 encontradas.
     *
     * Sondea el DOM y las peticiones de red interceptadas hasta que aparece al
     * menos una (y da un breve margen para capturar las demas calidades) o se
     * agota [WAIT_M3U8_MS].
     */
    internal suspend fun extractM3u8Locked(): List<String> {
        val found = linkedSetOf<String>()
        val deadline = System.currentTimeMillis() + WAIT_M3U8_MS
        while (System.currentTimeMillis() < deadline) {
            collectM3u8(found)
            if (found.isNotEmpty()) {
                // El player suele pedir todas las calidades casi a la vez: se
                // da un poco mas de margen para no perder ninguna.
                delay(800L)
                collectM3u8(found)
                break
            }
            delay(400L)
        }
        Log.d(TAG, "extractM3u8: ${found.size} playlists")
        return found.toList()
    }

    /**
     * Resuelve un reproductor Voe (`voe.sx/e/...`).
     *
     * Voe redirige a un dominio espejo y protege el acceso con un reto
     * Altcha: el widget no empieza la prueba de trabajo hasta que se marca su
     * checkbox, y al verificarse envia un formulario que lleva a la pagina
     * final. Esa pagina guarda las fuentes cifradas en un
     * `script[type=application/json]` (ver [Voe]).
     */
    internal suspend fun resolveVoe(
        playerUrl: String,
        referer: String? = null,
    ): VoeStreams? = withBrowser { resolveVoeLocked(playerUrl, referer) }

    private suspend fun resolveVoeLocked(
        playerUrl: String,
        referer: String? = null,
    ): VoeStreams? {
        val headers = if (!referer.isNullOrBlank()) mapOf("Referer" to referer) else emptyMap()
        if (!loadLocked(playerUrl, headers, LOAD_TIMEOUT_MS)) return null
        val deadline = System.currentTimeMillis() + VOE_WAIT_MS
        var lastClick = 0L
        var reloads = 0
        var fallback: VoeStreams? = null
        while (System.currentTimeMillis() < deadline) {
            val dom = currentDom()
            val encrypted = Voe.payload(dom)
            if (encrypted != null) {
                val decoded = Voe.decrypt(encrypted)
                if (decoded != null && (decoded.source != null || decoded.directAccessUrl != null)) {
                    val remaining = deadline - System.currentTimeMillis()
                    // Si el payload no trae el MP4 directo (`direct_access_url`),
                    // solo queda HLS fMP4, que CloudStream no puede descargar.
                    // Se recarga un par de veces por si llega la variante completa.
                    if (decoded.directAccessUrl == null && reloads < VOE_MAX_RELOADS && remaining > 8_000L) {
                        fallback = VoeStreams(decoded.source, decoded.directAccessUrl)
                        reloads++
                        Log.w(
                            TAG,
                            "Voe sin MP4 (claves=${decoded.fields}); " +
                                "recarga $reloads/$VOE_MAX_RELOADS",
                        )
                        lastClick = 0L
                        reloadLocked(playerUrl, headers, LOAD_TIMEOUT_MS)
                        continue
                    }
                    if (decoded.directAccessUrl == null) {
                        Log.w(
                            TAG,
                            "Voe sin MP4 tras $reloads recargas " +
                                "(claves=${decoded.fields}): solo HLS",
                        )
                    }
                    Log.d(TAG, "Voe resuelto en el navegador: $playerUrl")
                    return VoeStreams(decoded.source, decoded.directAccessUrl)
                }
            }
            val now = System.currentTimeMillis()
            if (dom.contains("altcha", ignoreCase = true) && now - lastClick > 2_000L) {
                lastClick = now
                runCatching { clickAltcha() }
            }
            delay(500L)
        }
        Log.w(TAG, "Voe no publico fuentes: $playerUrl")
        return fallback
    }

    /** Marca el checkbox del reto Altcha (tambien si vive en un shadow DOM). */
    private suspend fun clickAltcha() {
        val script =
            """(function(){""" +
                """function find(root){""" +
                """var cb=root.querySelector&&root.querySelector('input[type="checkbox"]');""" +
                """if(cb)return cb;""" +
                """var all=root.querySelectorAll?root.querySelectorAll('*'):[];""" +
                """for(var i=0;i<all.length;i++){if(all[i].shadowRoot){var f=find(all[i].shadowRoot);if(f)return f;}}""" +
                """return null;}""" +
                """var cb=find(document);if(cb){cb.click();return 'clicked';}return 'none';""" +
                """})()"""
        decode(evalRaw(script))
    }

    /** Junta los .m3u8 del DOM y de las peticiones interceptadas. */
    private suspend fun collectM3u8(found: MutableSet<String>) {
        val dom = currentDom()
        if (dom.isNotBlank()) found.addAll(extractFromDom(dom))
        synchronized(interceptedStreams) { found.addAll(interceptedStreams) }
    }

    /** Busca URLs .m3u8 en el HTML del reproductor. */
    private fun extractFromDom(dom: String): List<String> {
        val found = mutableListOf<String>()

        // video[src], source[src], iframe[src]
        val srcRegex = Regex(
            """(?:video|source|iframe)\b[^>]*\bsrc\s*=\s*["']([^"']+)["']""",
            RegexOption.IGNORE_CASE,
        )
        for (match in srcRegex.findAll(dom)) {
            val url = match.groupValues[1]
            if (isStreamUrl(url)) found.add(url)
        }

        // URLs .m3u8 / master.txt sueltas en el HTML/JS
        val urlRegex = Regex(
            """https?://[^"'\\\s\\]+(?:\.m3u8|/master\.txt|master\.m3u8)(?:\?[^"'\\\s\\]*)?[^"'\\\s\\]*""",
            RegexOption.IGNORE_CASE,
        )
        for (match in urlRegex.findAll(dom)) {
            found.add(match.value)
        }

        return found
    }

    /** Libera el WebView. Solo se llama al descargar/recargar el plugin. */
    internal fun release() {
        released = true
        synchronized(interceptedStreams) { interceptedStreams.clear() }
        val old = view
        view = null
        if (old == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            destroyView(old)
        } else {
            Handler(Looper.getMainLooper()).post { destroyView(old) }
        }
    }

    /** Destruye un WebView y lo retira de la ventana. */
    private fun destroyView(web: WebView) {
        runCatching { (web.parent as? ViewGroup)?.removeView(web) }
        runCatching { web.stopLoading() }
        runCatching { web.loadUrl("about:blank") }
        runCatching { web.destroy() }
    }

    // ------------------------------------------------------------------ private

    private suspend fun ensureView(): WebView = withContext(Dispatchers.Main) {
        check(!released) { "FlixLatamWeb ya fue liberado" }
        view ?: createView()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createView(): WebView {
        val web = WebView(appContext())
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.userAgentString = USER_AGENT
        web.settings.blockNetworkImage = true
        web.settings.loadsImagesAutomatically = false
        web.settings.cacheMode = WebSettings.LOAD_NO_CACHE
        web.setBackgroundColor(0)
        runCatching { CookieManager.getInstance().setAcceptCookie(true) }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {}

            /**
             * Se guardan las peticiones .m3u8: el playlist del reproductor se
             * pide por XHR unos segundos despues de cargar la pagina y casi no
             * aparece en el DOM, asi que interceptar la red es lo que lo
             * encuentra. Devolver null deja que la peticion continui normal.
             */
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                if (isStreamUrl(url)) {
                    synchronized(interceptedStreams) {
                        if (interceptedStreams.size < 30 && url !in interceptedStreams) {
                            interceptedStreams.add(url)
                        }
                    }
                }
                return null
            }
        }
        view = web
        attachToWindow(web)
        return web
    }

    /**
     * Anade el WebView a la Activity de forma invisible (1x1). Un WebView fuera
     * de una jerarquia de ventanas puede no cargar en algunas versiones de
     * Android (ver SoloLatinoWeb.attachToWindow).
     */
    private fun attachToWindow(web: WebView) {
        runCatching {
            val activity = activityRef?.get() ?: return@runCatching
            if (activity.isFinishing || activity.isDestroyed) return@runCatching
            web.visibility = View.INVISIBLE
            activity.addContentView(web, ViewGroup.LayoutParams(1, 1))
        }
    }

    private fun appContext(): Context =
        context ?: CloudStreamApp.context ?: error("No hay contexto de Android para el WebView")

    private suspend fun evalRaw(script: String): String? = withContext(Dispatchers.Main) {
        val web = ensureView()
        withTimeoutOrNull(RAW_TIMEOUT_MS) {
            suspendCancellableCoroutine<String?> { cont ->
                web.evaluateJavascript(script) { result ->
                    if (cont.isActive) cont.resume(result)
                }
            }
        }
    }

    private suspend fun currentDom(): String =
        decode(evalRaw("document.documentElement.outerHTML"))

    /** Decodifica el JSON que devuelve `evaluateJavascript`. */
    private fun decode(raw: String?): String =
        runCatching { JSONTokener(raw ?: "null").nextValue() }
            .getOrNull()?.toString().orEmpty()

    /** true si la URL es una playlist HLS (los players usan tambien `.txt`). */
    private fun isStreamUrl(url: String): Boolean {
        val clean = url.substringBefore('?').substringBefore('#')
        val lower = clean.lowercase()
        return lower.contains(".m3u8") ||
            lower.endsWith("master.txt") ||
            lower.contains("/master.txt") ||
            lower.contains("/play/") && lower.endsWith(".txt")
    }

    private fun normalizeUrl(url: String): String =
        url.substringBefore("#").substringBefore("?").trim()
}