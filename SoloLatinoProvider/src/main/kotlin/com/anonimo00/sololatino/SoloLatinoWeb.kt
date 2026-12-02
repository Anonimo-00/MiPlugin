package com.anonimo00.sololatino

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.CloudStreamApp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume

/** Error thrown when Cloudflare blocks the request (error 1020). */
internal class SoloLatinoBlockedException(message: String) : Exception(message)

/**
 * Cliente HTTP de sololatino.net basado en un WebView real.
 *
 * ## Por que hace falta un WebView
 *
 * Cloudflare protege sololatino.net con una regla de firewall (error 1020,
 * pagina "Sorry, you have been blocked") que no se puede esquivar con
 * cabeceras: se ha comprobado que **toda** combinacion de user-agent, cabeceras
 * de navegacion y la cookie `cf_clearance` sigue devolviendo 403, mientras que
 * la misma url cargada en un navegador (Brave o Chrome) responde 200. El
 * bloqueo decide por la huella TLS/HTTP del cliente, no por las cabeceras, asi
 * que la unica forma de pasar es usar la pila de red de Chromium.
 *
 * Por eso aqui no se usa OkHttp: se carga la pagina en un WebView y se hace la
 * peticion desde dentro de la pagina con `fetch()`, que sale con la huella
 * real del navegador y con las cookies de la sesion.
 *
 * ## Como se usa
 *
 * ```
 * SoloLatinoWeb.withBrowser { browser ->
 *     val html = browser.html("https://sololatino.net/serie/...")
 *     val respuesta = browser.eval("...")
 * }
 * ```
 *
 * El bloque recibe siempre el mismo navegador, de modo que la pagina que se
 * ha cargado define el origen desde el que se hacen las peticiones (mismo
 * origen, sin problemas de CORS).
 */
internal object SoloLatinoWeb {
    /**
     * Portada del sitio. Se carga en lugar de una ficha concreta porque es
     * mucho mas ligera y basta para poder pedir cualquier pagina del mismo
     * origen.
     */
    const val HOME = "https://sololatino.net/"

    /** Characters transferred on each `evaluateJavascript` call. */
    private const val CHUNK = 120_000

    /** Maximum wait time for a page to finish loading. */
    private const val LOAD_TIMEOUT_MS = 45_000L

    /** Maximum wait time for a script running inside the page to answer. */
    private const val SCRIPT_TIMEOUT_MS = 90_000L

    private val mutex = Mutex()

    @Volatile
    private var context: Context? = null

    @Volatile
    private var activity: Activity? = null

    @Volatile
    private var view: WebView? = null

    @Volatile
    private var signal: CompletableDeferred<Boolean>? = null

    /** Origin (`scheme://host`) of the page currently loaded. */
    @Volatile
    internal var origin: String? = null

    /** Saves the Android context needed to create the WebView. */
    fun attach(ctx: Context) {
        if (context == null) context = ctx.applicationContext
        // CloudStream passes the activity, and a WebView only works reliably
        // when it is part of a window hierarchy.
        if (activity == null) activity = ctx as? Activity
    }

    /**
     * Runs [block] with exclusive access to the browser. No other request can
     * change the loaded page while the block runs.
     */
    suspend fun <T> withBrowser(block: suspend (SoloLatinoBrowser) -> T): T =
        mutex.withLock { block(SoloLatinoBrowser()) }

    private fun appContext(): Context =
        context ?: CloudStreamApp.context ?: error("No hay contexto de Android para el WebView")

    @SuppressLint("SetJavaScriptEnabled")
    private fun createView(): WebView {
        val web = WebView(appContext())
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        // Las imagenes no hacen falta para el HTML y ralentizan la carga.
        web.settings.blockNetworkImage = true
        web.settings.loadsImagesAutomatically = false
        // Sin cache: las paginas llevan tokens con caducidad y una copia
        // cacheada devolveria enlaces ya expirados.
        web.settings.cacheMode = WebSettings.LOAD_NO_CACHE
        web.setBackgroundColor(0)
        runCatching { CookieManager.getInstance().setAcceptCookie(true) }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                origin = originOf(url.orEmpty())
                signal?.complete(true)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                if (request == null || request.isForMainFrame) signal?.complete(false)
            }

            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun onReceivedError(
                view: WebView?,
                errorCode: Int,
                description: String?,
                failingUrl: String?,
            ) {
                signal?.complete(false)
            }
        }
        view = web
        attachToWindow(web)
        return web
    }

    /**
     * Adds the WebView to the current activity. A WebView that is not in a
     * window hierarchy may not load pages on some Android versions, so it is
     * added invisible with a size of 1x1. If there is no activity the WebView
     * is used without attaching it (it still works on most devices).
     */
    private fun attachToWindow(web: WebView) {
        runCatching {
            val activity = activity ?: return@runCatching
            web.visibility = View.INVISIBLE
            activity.addContentView(
                web,
                ViewGroup.LayoutParams(1, 1),
            )
        }
    }

    private suspend fun ensureView(): WebView = withContext(Dispatchers.Main) {
        view ?: createView()
    }

    /** Loads [url] and waits until the page has finished loading. */
    internal suspend fun load(url: String, headers: Map<String, String> = emptyMap()): Boolean {
        // A second attempt: the first one can fail because the connection was
        // cut or because the page was still warming up.
        repeat(2) { attempt ->
            if (loadOnce(url, headers)) return true
            if (attempt == 0) delay(1_000L)
        }
        return false
    }

    /** One attempt to load [url]. */
    private suspend fun loadOnce(url: String, headers: Map<String, String>): Boolean {
        val web = ensureView()
        val deferred = CompletableDeferred<Boolean>()
        signal = deferred
        val started = System.currentTimeMillis()
        withContext(Dispatchers.Main) {
            if (headers.isEmpty()) web.loadUrl(url) else web.loadUrl(url, headers)
        }
        return try {
            val done = withTimeout(LOAD_TIMEOUT_MS) { deferred.await() }
            Log.d(
                TAG,
                "load ${if (done) "ok" else "error"} (${System.currentTimeMillis() - started} ms): $url"
            )
            done
        } catch (e: Exception) {
            Log.w(TAG, "load timeout (${System.currentTimeMillis() - started} ms): $url")
            false
        } finally {
            signal = null
        }
    }

    /**
     * Navigates to [url] as a real navigation from the page that is loaded
     * right now. Chromium sends the `Referer` of that page by itself, which
     * is what some players ask for.
     */
    internal suspend fun navigateReal(url: String): Boolean {
        val web = ensureView()
        val deferred = CompletableDeferred<Boolean>()
        signal = deferred
        withContext(Dispatchers.Main) {
            web.evaluateJavascript("location.href=${JSONObject.quote(url)};1") { }
        }
        return try {
            withTimeout(LOAD_TIMEOUT_MS) { deferred.await() }
        } catch (e: Exception) {
            false
        } finally {
            signal = null
        }
    }

    /** Evaluates [script] and returns the raw JSON result of the WebView. */
    private suspend fun evalRaw(script: String): String = withContext(Dispatchers.Main) {
        val web = ensureView()
        suspendCancellableCoroutine { cont ->
            web.evaluateJavascript(script) { result ->
                if (cont.isActive) cont.resume(result ?: "null")
            }
        }
    }

    /**
     * Runs an asynchronous script (it must return a promise) and waits for the
     * result, which is left by the script in `window.__slVal`.
     */
    internal suspend fun evalAsync(script: String): String {
        evalRaw(
            "window.__slOk=false;window.__slVal=null;" +
                "Promise.resolve().then(function(){return (" + script + ");})" +
                ".then(function(v){window.__slVal=(v===undefined||v===null)?'':String(v);window.__slOk=true;}," +
                "function(e){window.__slVal='__SL_ERROR__'+(e&&e.message?e.message:String(e));window.__slOk=true;});1;"
        )
        val deadline = System.currentTimeMillis() + SCRIPT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (evalRaw("window.__slOk===true") == "true") {
                val value = readValue()
                if (value.startsWith("__SL_ERROR__")) {
                    throw IllegalStateException(value.removePrefix("__SL_ERROR__"))
                }
                return value
            }
            delay(100)
        }
        throw IllegalStateException("El script de la pagina no respondio a tiempo")
    }

    /**
     * Reads `window.__slVal`. Large strings are transferred in chunks so that
     * the IPC message limit is never reached.
     */
    private suspend fun readValue(): String {
        val length = evalRaw("String(window.__slVal||'').length").trim().toIntOrNull() ?: 0
        if (length <= CHUNK) return decode(evalRaw("window.__slVal||''"))
        val out = StringBuilder(length)
        var index = 0
        while (index < length) {
            val end = minOf(index + CHUNK, length)
            out.append(decode(evalRaw("window.__slVal.slice($index,$end)")))
            index = end
        }
        return out.toString()
    }

    /** Decodes the JSON representation returned by `evaluateJavascript`. */
    private fun decode(raw: String): String {
        val value = runCatching { JSONTokener(raw).nextValue() }.getOrNull()
        return value?.toString().orEmpty()
    }

    /** Origin (`scheme://host`) of [url]. */
    private fun originOf(url: String): String {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return url
        val scheme = uri.scheme ?: return url
        val authority = uri.authority ?: return url
        return "$scheme://$authority"
    }

    /** Etiqueta de los logs. */
    internal const val TAG = "SoloLatino"
}

/** Result of a request made from inside the page. */
internal class SoloLatinoFetch(
    val status: Int,
    val ok: Boolean,
    val body: String,
)

/**
 * Content of a loaded page: the rendered DOM and the HTML served by the
 * server.
 *
 * Both are needed because the two ways of getting them are not equivalent:
 * the DOM is the page as it was loaded (with the headers used to load it) and
 * the HTML is what the server answers to a request made from that page (which
 * may not carry the same headers).
 */
internal class SoloLatinoPage(val dom: String, val html: String)

/**
 * Browser session: a loaded page plus the ability to make requests from
 * inside it (same origin, real browser fingerprint).
 */
internal class SoloLatinoBrowser internal constructor() {

    /**
     * Returns the original HTML of [url], downloaded from inside the browser.
     *
     * If the page has not been loaded yet, or comes from another origin, it is
     * loaded first.
     */
    suspend fun html(url: String): String {
        ensureOrigin(url)
        val response = fetch(url)
        Log.d(SoloLatinoWeb.TAG, "html ${response.status} (${response.body.length} chars): $url")
        if (!response.ok) {
            throw SoloLatinoBlockedException(
                "sololatino.net respondio HTTP ${response.status} a $url"
            )
        }
        return response.body
    }

    /**
     * Loads [url] (with optional extra headers) and returns both the
     * rendered DOM and the HTML served by the server.
     *
     * The DOM is the important one here: it is the page exactly as it was
     * loaded (with the `Referer` and the rest of the headers used to load
     * it), while a `fetch` made from that page does not repeat them.
     *
     * If the loaded page does not pass [valid] (for example because the
     * server needs the real `Referer` of the page it is embedded in), the
     * navigation is repeated as a real navigation from the current page: that
     * way Chromium sends the `Referer` by itself.
     */
    suspend fun navigate(
        url: String,
        headers: Map<String, String> = emptyMap(),
        valid: (String) -> Boolean = { true },
    ): SoloLatinoPage {
        if (!SoloLatinoWeb.load(url, headers)) {
            throw SoloLatinoBlockedException("No se pudo cargar $url en el navegador")
        }
        var dom = runCatching { eval("document.documentElement.outerHTML") }
            .getOrNull().orEmpty()
        if (!valid(dom)) {
            Log.d(SoloLatinoWeb.TAG, "navigate: se repite la navegacion real a $url")
            if (SoloLatinoWeb.navigateReal(url)) {
                dom = runCatching { eval("document.documentElement.outerHTML") }
                    .getOrNull().orEmpty()
            }
        }
        val response = runCatching { fetch(url) }.getOrNull()
        val html = response?.body.orEmpty()
        Log.d(
            SoloLatinoWeb.TAG,
            "navigate dom=${dom.length} html=${html.length} status=${response?.status}: $url",
        )
        return SoloLatinoPage(dom, html)
    }

    /**
     * Runs [script] inside the loaded page and returns its result as text.
     * The script may be asynchronous (it can return a promise).
     */
    suspend fun eval(script: String): String = SoloLatinoWeb.evalAsync(script)

    /**
     * Makes a POST request from inside the loaded page and returns the body of
     * the response.
     */
    suspend fun post(
        url: String,
        body: String,
        contentType: String = "application/x-www-form-urlencoded;charset=UTF-8",
        headers: Map<String, String> = emptyMap(),
    ): String {
        val response = fetch(url, "POST", body, headers + ("Content-Type" to contentType))
        if (!response.ok) {
            throw SoloLatinoBlockedException("HTTP ${response.status} al pedir $url")
        }
        return response.body
    }

    /** Makes a request from inside the loaded page. */
    private suspend fun fetch(
        url: String,
        method: String = "GET",
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): SoloLatinoFetch {
        val script = buildString {
            append("(async()=>{try{")
            append("const r=await fetch(").append(JSONObject.quote(url)).append(",{")
            append("method:").append(JSONObject.quote(method))
            append(",credentials:'include',cache:'no-store'")
            if (body != null) {
                append(",body:").append(JSONObject.quote(body))
            }
            if (headers.isNotEmpty()) {
                append(",headers:{")
                headers.entries.forEachIndexed { index, entry ->
                    if (index > 0) append(",")
                    append(JSONObject.quote(entry.key)).append(":")
                        .append(JSONObject.quote(entry.value))
                }
                append("}")
            }
            append("});const t=await r.text();")
            append("return JSON.stringify({status:r.status,ok:r.ok,body:t});")
            append("}catch(e){return JSON.stringify({status:0,ok:false,body:String(e)});}})()")
        }
        val raw = eval(script)
        val json = runCatching { JSONObject(raw) }.getOrNull()
            ?: throw SoloLatinoBlockedException("Respuesta ilegible del navegador: $raw")
        return SoloLatinoFetch(
            status = json.optInt("status"),
            ok = json.optBoolean("ok"),
            body = json.optString("body"),
        )
    }

    /** Makes sure a page of the same origin as [url] is loaded. */
    private suspend fun ensureOrigin(url: String) {
        val target = originOf(url)
        if (SoloLatinoWeb.origin == target) return
        // Se carga la portada (es mucho mas ligera que una ficha) para poder
        // pedir despues cualquier pagina del mismo origen.
        val page = if (target == originOf(SoloLatinoWeb.HOME)) SoloLatinoWeb.HOME else url
        if (!SoloLatinoWeb.load(page)) {
            throw SoloLatinoBlockedException("No se pudo cargar $page en el navegador")
        }
    }

    private fun originOf(url: String): String {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return url
        val scheme = uri.scheme ?: return url
        val authority = uri.authority ?: return url
        return "$scheme://$authority"
    }
}
