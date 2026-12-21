package com.anonimo00.flixlatam

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.CloudStreamApp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * WebView minimal para FlixLatam: carga reproductores protegidos por Cloudflare
 * (hglink.to, morencius.com...) y extrae enlaces .m3u8 del DOM.
 *
 * SoloLatino ya demuestra que Cloudflare bloquea el HTTP directo a estos
 * dominios y que solo un WebView real los puede abrir. Aqui no se reimplementa
 * todo el machinery de SoloLatinoWeb (cache, cuota, client hints...): solo lo
 * justo para abrir un reproductor, esperar a que aparezca su playlist y leerla.
 */
internal object FlixLatamWeb {
    private const val TAG = "FlixLatam"

    /** Timeout para cargar una pagina del reproductor. */
    private const val LOAD_TIMEOUT_MS = 15_000L

    @Volatile
    private var view: WebView? = null

    @Volatile
    private var released = false

    /**
     * Carga [url] y espera hasta que el documento esté listo.
     *
     * Devuelve true si la navegacion ocurrio (la URL cambio), false si hubo
     * timeout.
     */
    internal suspend fun load(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = LOAD_TIMEOUT_MS,
    ): Boolean {
        val web = ensureView()
        val started = System.currentTimeMillis()
        val previous = evalRaw("location.href") ?: ""
        val previousDoc = evalRaw("String(performance.timeOrigin||0)") ?: ""

        withContext(Dispatchers.Main) {
            web.loadUrl(url, headers)
        }

        val target = url.substringBefore("#")
        val deadline = started + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            delay(150)
            val state = evalRaw(
                "String(performance.timeOrigin||0)" +
                    "String.fromCharCode(1)+location.href" +
                    "String.fromCharCode(1)+document.readyState",
            ) ?: ""
            val parts = state.split('\u0001')
            if (parts.size < 3) continue
            val docId = parts[0]
            val href = parts[1]
            val ready = parts[2]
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
        Log.w(TAG, "load timeout (${System.currentTimeMillis() - started} ms): $url")
        return false
    }

    /**
     * Extrae URLs .m3u8 del DOM de la pagina cargada.
     *
     * Busca en etiquetas video[src], source[src], iframe[src] y en URLs sueltas
     * del JavaScript de la pagina.
     */
    internal suspend fun extractM3u8(): List<String> {
        val dom = currentDom()
        if (dom.isBlank()) return emptyList()

        val found = mutableListOf<String>()

        // video[src], source[src], iframe[src]
        val srcRegex = Regex("""(?:video|source|iframe)\b[^>]*\bsrc\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        for (match in srcRegex.findAll(dom)) {
            val url = match.groupValues[1]
            if (url.contains(".m3u8")) found.add(url)
        }

        // URLs .m3u8 sueltas en el HTML/JS
        val urlRegex = Regex("""https?://[^"'\\s\\]+\\.m3u8[^"'\\s\\]*""", RegexOption.IGNORE_CASE)
        for (match in urlRegex.findAll(dom)) {
            found.add(match.value)
        }

        return found.distinct()
    }

    /** Libera el WebView. */
    internal fun release() {
        released = true
        val old = view
        view = null
        if (old == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            old.destroy()
        } else {
            Handler(Looper.getMainLooper()).post { old.destroy() }
        }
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
        web.settings.userAgentString = "Mozilla/5.0 (Linux; Android 13; moto g52) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Mobile Safari/537.36"
        web.settings.blockNetworkImage = true
        web.settings.loadsImagesAutomatically = false
        web.settings.cacheMode = WebSettings.LOAD_NO_CACHE
        web.setBackgroundColor(0)
        runCatching { CookieManager.getInstance().setAcceptCookie(true) }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {}
        }
        view = web
        return web
    }

    private fun appContext(): android.content.Context =
        CloudStreamApp.context ?: error("No hay contexto de Android para el WebView")

    private suspend fun evalRaw(script: String): String? = withContext(Dispatchers.Main) {
        val web = ensureView()
        val deferred = CompletableDeferred<String?>()
        web.evaluateJavascript(script) { result ->
            deferred.complete(result)
        }
        deferred.await()
    }

    private suspend fun currentDom(): String =
        evalRaw("document.documentElement.outerHTML") ?: ""

    private fun normalizeUrl(url: String): String =
        url.substringBefore("#").substringBefore("?").trim()
}
