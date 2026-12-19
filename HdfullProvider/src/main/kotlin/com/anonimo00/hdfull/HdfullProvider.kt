package com.anonimo00.hdfull

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.DialogInterface
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Base64
import android.util.Log
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import com.anonimo00.shared.SearchHelper
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/**
 * Proveedor de hdfull.org (peliculas y series en espanol latino).
 *
 * **El sitio es privado**: casi todas las rutas redirigen a `/login`, asi que
 * hace falta una cuenta. La extension pide usuario y contrasena en el panel de
 * ajustes de la propia app (el icono de "tune" junto a la extension) y guarda
 * usuario, contrasena, cookie PHPSESSID y token CSRF cifrados con Android
 * Keystore en un archivo privado no respaldable.
 *
 * Como funciona el reproductor:
 *
 * - La pagina de la pelicula/episodio trae la variable `ad`, que es la lista
 *   de servidores **cifrada**: es base64 y luego cada caracter con codigo
 *   <= 126 se desplaza `(codigo + 112) % 126` (el mismo `obfs`/`substrings` que
 *   usa el JS del sitio). Al descifrarla sale un JSON con un elemento por
 *   servidor: `{id, provider, code, lang, quality}`.
 * - `provider` es el id del servidor dentro de la tabla `js/providers.js` del
 *   sitio (1=powvideo, 2=streamplay, 4=upstream, 5=cloudvideo, 6=streamtape,
 *   12=gamovideo, 15=mixdrop, 31=vidoza, 40=vidmoly, 45=waaw/hqq).
 * - La busqueda es un POST a `/buscar` con `__csrf_magic`, `menu=search` y
 *   `query`, y las temporadas/episodios se sacan de `/a/episodes`.
 */
class HdfullProvider(private val context: Context) : MainAPI() {
    override var mainUrl = "https://hdfull.org"
    override var name = "HDFull"
    override var lang = "es"
    override val hasMainPage = true
    override val hasQuickSearch = true
    // Los enlaces de Hoster requieren Referer; Chromecast no lo reenvia.
    override val hasChromecastSupport = false
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    /**
     * Margen para la carga de enlaces: cada servidor se intenta con su propio
     * timeout (12 s) y puede haber hasta diez, asi que el limite por defecto
     * se queda corto.
     */
    override val loadLinksTimeoutMs: Long = 240_000

    override val mainPage = mainPageOf(
        "peliculas" to "Peliculas",
        "series" to "Series",
        "peliculas-actualizadas" to "Actualizadas",
    )

    private val appContext = (context.applicationContext ?: context) as Application
    private val secureStore = HdfullSecureStore(appContext)
    private val legacyPrefs = appContext.getSharedPreferences("hdfull", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Coordina un unico login; las demas peticiones esperan ese mismo intento. */
    private val loginGate = HdfullLoginGate(LOGIN_WAIT_TIMEOUT_MS)

    /** Evita que varias busquuras pidan el token CSRF a la vez. */
    private val csrfMutex = Mutex()

    @Volatile
    private var cachedCsrf: CachedCsrf? = null

    @Volatile
    private var activePrompt: CompletableDeferred<String?>? = null

    @Volatile
    private var currentDialog: AlertDialog? = null

    @Volatile
    private var promptActivity: Activity? = null

    @Volatile
    private var closed = false

    private val activityCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: android.os.Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: android.os.Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) {
            if (activity === promptActivity) cancelPrompt()
        }
    }

    init {
        appContext.registerActivityLifecycleCallbacks(activityCallbacks)
        migrateLegacyCredentials()
        val stored = secureStore.read()
        if (!stored.session.isNullOrBlank() && !stored.csrf.isNullOrBlank()) {
            cachedCsrf = CachedCsrf(stored.session, stored.csrf)
        }
    }

    /**
     * Migra una vez las credenciales que versiones anteriores guardaban en
     * texto plano y borra inmediatamente las preferencias heredadas.
     */
    private fun migrateLegacyCredentials() {
        val legacyUser = legacyPrefs.getString("user", null)
        val legacyPassword = legacyPrefs.getString("password", null)
        val legacySession = legacyPrefs.getString("session", null)
        if (legacyUser.isNullOrBlank() && legacyPassword.isNullOrBlank() && legacySession.isNullOrBlank()) {
            return
        }

        val current = secureStore.read()
        if (current.user.isNullOrBlank() && current.password.isNullOrBlank() && current.session.isNullOrBlank()) {
            secureStore.write(
                HdfullSecureData(
                    user = legacyUser,
                    password = legacyPassword,
                    session = legacySession,
                ),
            )
        }
        // Si el almacen cifrado no esta disponible, las credenciales antiguas se
        // borran igualmente: es preferible pedir login otra vez que guardar
        // secretos en claro.
        legacyPrefs.edit().clear().commit()
    }

    // ---------- panel de ajustes ----------

    /**
     * Abre el panel de ajustes de la extension (el boton "tune" que CloudStream
     * muestra junto a la extension instalada). Permite escribir el usuario y la
     * contrasena de la cuenta de hdfull.
     */
    fun openSettings(ctx: Context) {
        scope.launch { showSettings(ctx, null) }
    }

    /**
     * Muestra el dialogo con los campos de usuario y contrasena.
     *
     * @param pending si no es null, se completa con la cookie de sesion en
     * cuanto el usuario guarda unas credenciales validas (o con null si
     * cancela o se destruye la Activity).
     * @return false si no hay una Activity utilizable.
     */
    private suspend fun showSettings(
        ctx: Context,
        pending: CompletableDeferred<String?>?,
    ): Boolean {
        val activity = HdfullActivityResolver.currentActivity(ctx)
        if (!HdfullActivityResolver.isUsable(activity)) {
            Log.w(name, "No hay una Activity disponible para mostrar el login de HDFull")
            pending?.complete(null)
            return false
        }

        val userField = EditText(activity).apply {
            hint = "Usuario"
            setSingleLine()
            setText(secureStore.read().user.orEmpty())
        }
        val passField = EditText(activity).apply {
            hint = "Contrasena"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
        }
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
            addView(userField)
            addView(passField)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("HDFull: cuenta")
            .setMessage("hdfull necesita una cuenta para ver el catalogo. Puedes registrarte gratis en hdfull.org.")
            .setView(layout)
            .setPositiveButton("Guardar", null)
            .setNegativeButton("Cancelar", null)
            .create()

        currentDialog = dialog
        promptActivity = activity
        dialog.setOnDismissListener {
            pending?.complete(null)
            if (currentDialog === dialog) currentDialog = null
            if (promptActivity === activity) promptActivity = null
        }
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val typedUser = userField.text.toString().trim()
                // La contrasena no se recorta: los espacios pueden ser validos.
                val typedPassword = passField.text.toString()
                if (typedUser.isBlank() || typedPassword.isBlank()) {
                    Toast.makeText(activity, "Completa usuario y contraseña", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                dialog.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled = false
                dialog.getButton(DialogInterface.BUTTON_NEGATIVE).isEnabled = false
                userField.isEnabled = false
                passField.isEnabled = false
                scope.launch {
                    try {
                        when (val outcome = login(typedUser, typedPassword)) {
                            is LoginOutcome.Success -> {
                                Toast.makeText(activity, "Sesión iniciada", Toast.LENGTH_SHORT).show()
                                pending?.complete(outcome.cookie)
                                dialog.dismiss()
                            }

                            LoginOutcome.Invalid -> {
                                clearCredentials()
                                Toast.makeText(
                                    activity,
                                    "Usuario o contraseña incorrectos",
                                    Toast.LENGTH_LONG,
                                ).show()
                                pending?.complete(null)
                                enableCredentialsDialog(dialog, userField, passField)
                            }

                            LoginOutcome.Unavailable -> {
                                Toast.makeText(
                                    activity,
                                    "No se pudo iniciar sesión en HDFull",
                                    Toast.LENGTH_LONG,
                                ).show()
                                pending?.complete(null)
                                enableCredentialsDialog(dialog, userField, passField)
                            }
                        }
                    } catch (error: CancellationException) {
                        pending?.complete(null)
                        throw error
                    } catch (error: Exception) {
                        Log.w(name, "No se pudo validar la cuenta de HDFull: ${error.message}")
                        Toast.makeText(
                            activity,
                            "No se pudo iniciar sesión en HDFull",
                            Toast.LENGTH_LONG,
                        ).show()
                        pending?.complete(null)
                        enableCredentialsDialog(dialog, userField, passField)
                    }
                }
            }
        }

        return try {
            dialog.show()
            true
        } catch (error: Exception) {
            Log.w(name, "No se pudo abrir el dialogo de HDFull: ${error.message}")
            currentDialog = null
            promptActivity = null
            pending?.complete(null)
            false
        }
    }

    private fun enableCredentialsDialog(
        dialog: AlertDialog,
        userField: EditText,
        passField: EditText,
    ) {
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled = true
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).isEnabled = true
        userField.isEnabled = true
        passField.isEnabled = true
    }

    // ---------- sesion ----------

    /**
     * Devuelve una sesion valida. Si no hay ninguna guardada, se intenta iniciar
     * sesion con las credenciales guardadas y, si tampoco las hay, se pide al
     * usuario que las escriba. Todas las peticiones concurrentes esperan el
     * mismo login en curso en vez de fallar silenciosamente.
     */
    private suspend fun ensureSession(): String? {
        if (closed) return null
        secureStore.read().session?.takeIf { it.isNotBlank() }?.let { return it }

        val result = loginGate.run { performSessionSetup() }
        if (result.owner && result.value == null) cancelPrompt()
        return result.value
    }

    private suspend fun performSessionSetup(): String? {
        secureStore.read().session?.takeIf { it.isNotBlank() }?.let { return it }

        val stored = secureStore.read()
        if (!stored.user.isNullOrBlank() && !stored.password.isNullOrBlank()) {
            try {
                when (val outcome = login(stored.user, stored.password)) {
                    is LoginOutcome.Success -> return outcome.cookie
                    LoginOutcome.Invalid -> {
                        // Las credenciales guardadas ya no sirven: se pide otra vez.
                        clearCredentials()
                    }

                    LoginOutcome.Unavailable -> {
                        Log.w(name, "HDFull no permitio iniciar sesión con las credenciales guardadas")
                        return null
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(name, "No se pudo iniciar sesión con las credenciales guardadas: ${error.message}")
                return null
            }
        }

        val pending = CompletableDeferred<String?>()
        activePrompt = pending
        val shown = withContext(Dispatchers.Main) { showSettings(appContext, pending) }
        if (!shown) pending.complete(null)
        return try {
            pending.await()
        } finally {
            if (activePrompt === pending) activePrompt = null
        }
    }

    private sealed class LoginOutcome {
        data class Success(val cookie: String, val csrf: String) : LoginOutcome()
        data object Invalid : LoginOutcome()
        data object Unavailable : LoginOutcome()
    }

    /** Inicia sesion y guarda de forma cifrada cookie, CSRF y credenciales. */
    private suspend fun login(user: String, password: String): LoginOutcome = withContext(Dispatchers.IO) {
        val page = app.get("$mainUrl/login")
        val magic = csrfOf(page.text) ?: return@withContext LoginOutcome.Unavailable
        val initialCookie = sessionCookieOf(page.headers.values("Set-Cookie"))
            ?: return@withContext LoginOutcome.Unavailable
        val response = app.post(
            "$mainUrl/a/login",
            headers = mapOf(
                "Cookie" to initialCookie,
                "X-Requested-With" to "XMLHttpRequest",
                "Referer" to "$mainUrl/login",
            ),
            requestBody = HdfullForms.login(user, password, magic),
        )
        val ok = runCatching { JSONObject(response.text).optString("status") == "OK" }
            .getOrDefault(false)
        if (!ok) return@withContext LoginOutcome.Invalid

        var cookie = sessionCookieOf(response.headers.values("Set-Cookie")) ?: initialCookie
        var csrf = magic
        if (cookie != initialCookie) {
            // Si el servidor renueva PHPSESSID, el token anterior puede quedar
            // ligado a la sesion anterior: se toma uno nuevo de la pagina inicial.
            val home = try {
                app.get("$mainUrl/", headers = mapOf("Cookie" to cookie))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                null
            }
            csrf = home?.let { csrfOf(it.text) } ?: magic
        }

        val current = secureStore.read()
        val saved = secureStore.write(
            current.copy(
                user = user,
                password = password,
                session = cookie,
                csrf = csrf,
            ),
        )
        if (!saved) {
            Log.w(name, "La sesión de HDFull es válida, pero no se pudo guardar cifrada")
        }
        cachedCsrf = CachedCsrf(cookie, csrf)
        LoginOutcome.Success(cookie, csrf)
    }

    private fun sessionCookieOf(setCookieHeaders: List<String>): String? {
        val value = setCookieHeaders.firstOrNull { it.contains("PHPSESSID=") }
            ?: return null
        val sid = value.substringBefore(';').substringAfter("PHPSESSID=").trim()
        return sid.takeIf { it.isNotBlank() }?.let { "PHPSESSID=$it" }
    }

    /** Borra usuario, contraseña, sesión y token guardados. */
    private fun clearCredentials() {
        secureStore.clear()
        cachedCsrf = null
    }

    /** Invalida solo la sesión; conserva las credenciales para renovar. */
    private fun clearSessionIfCurrent(cookie: String) {
        val current = secureStore.read()
        if (current.session != cookie) return
        secureStore.write(current.copy(session = null, csrf = null))
        if (cachedCsrf?.cookie == cookie) cachedCsrf = null
    }

    private fun cancelPrompt() {
        activePrompt?.complete(null)
        activePrompt = null
        val dialog = currentDialog
        currentDialog = null
        promptActivity = null
        if (dialog != null) {
            scope.launch { runCatching { dialog.dismiss() } }
        }
    }

    /**
     * Pide una pagina con la sesion. Si la sesion ha caducado (el sitio
     * redirige a `/login`) se invalida y se vuelve a iniciar sesion. Si no hay
     * credenciales se pide login solo cuando existe una Activity; en segundo
     * plano se devuelve null con un log claro.
     */
    private suspend fun getPage(path: String, requestTimeoutMs: Long? = null): Page? {
        var cookie = ensureSession() ?: return null
        // `load`/`loadLinks` reciben urls absolutas; si se antepusiera el
        // dominio saldria "https://hdfull.orghttps://..." (host invalido y
        // NXDOMAIN), asi que solo se anteponen las rutas relativas.
        val target = if (path.startsWith("http")) path else "$mainUrl$path"
        var response = fetchPage(target, cookie, requestTimeoutMs) ?: return null
        if (isLoginPage(response.url, response.text)) {
            Log.i(name, "La sesión de HDFull caducó; intentará renovarla")
            clearSessionIfCurrent(cookie)
            cookie = ensureSession() ?: return null
            response = fetchPage(target, cookie, requestTimeoutMs) ?: return null
            if (isLoginPage(response.url, response.text)) return null
        }
        val csrf = csrfOf(response.text)
        if (!csrf.isNullOrBlank()) cacheCsrf(cookie, csrf)
        return Page(response.text, response.document, cookie, csrf)
    }

    private suspend fun fetchPage(
        target: String,
        cookie: String,
        requestTimeoutMs: Long?,
    ) = withContext(Dispatchers.IO) {
        val request = suspend { app.get(target, headers = mapOf("Cookie" to cookie)) }
        if (requestTimeoutMs == null) request() else withTimeout(requestTimeoutMs) { request() }
    }

    private fun isLoginPage(url: String, html: String): Boolean {
        return url.contains("/login", ignoreCase = true) ||
            html.contains("id=\"popup_login_form\"", ignoreCase = true) ||
            html.contains("name='__csrf_magic'", ignoreCase = true) &&
            html.contains("name=\"password\"", ignoreCase = true)
    }

    /** Contenido de una pagina (html + documento parseado + sesion). */
    private data class Page(
        val html: String,
        val document: Element,
        val cookie: String,
        val csrf: String?,
    )

    private data class CachedCsrf(val cookie: String, val token: String)

    // ---------- tarjetas ----------

    private fun Element.toCard(): SearchResponse? {
        val link = this.selectFirst("a.spec-border-ie")?.attr("href")?.takeIf { it.isNotBlank() }
            ?: this.selectFirst("a[href^='/pelicula/']")?.attr("href")?.takeIf { it.isNotBlank() }
            ?: this.selectFirst("a[href^='/serie/']")?.attr("href")?.takeIf { it.isNotBlank() }
            ?: return null
        val title = this.selectFirst("h5.left a.link")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: this.selectFirst("h3")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: this.selectFirst("h4")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: this.selectFirst("img.img-preview")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
            ?: return null
        val poster = this.selectFirst("img.img-preview")?.attr("src")?.takeIf { it.isNotBlank() }
            ?: this.selectFirst("img")?.attr("src")?.takeIf { it.isNotBlank() }
        val rating = this.selectFirst(".rating-pod .rating")?.text()?.trim()
            ?.replace(",", ".")?.toDoubleOrNull()?.let { Score.from(it, 10) }
        val type = if (link.contains("/serie/")) TvType.TvSeries else TvType.Movie
        return when (type) {
            TvType.TvSeries -> newTvSeriesSearchResponse(title, link, type) {
                this.posterUrl = fixUrlNull(poster)
                this.score = rating
            }

            else -> newMovieSearchResponse(title, link, type) {
                this.posterUrl = fixUrlNull(poster)
                this.score = rating
            }
        }
    }

    private fun cards(document: Element): List<SearchResponse> {
        val detailed = document.select("div.span-6.inner-6.tt.view").mapNotNull { it.toCard() }
        if (detailed.isNotEmpty()) return detailed.distinctBy { it.url }
        return document.select("div.span-6").mapNotNull { it.toCard() }.distinctBy { it.url }
    }

    // ---------- pagina principal ----------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = if (page <= 1) "/${request.data}" else "/${request.data}/$page"
        val document = getPage(path)?.document ?: return newHomePageResponse(emptyList())
        val list = cards(document)
        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = list,
                isHorizontalImages = false,
            ),
            hasNext = list.isNotEmpty() && hasNextPage(document, page),
        )
    }

    /** El sitio pagina las listas con enlaces `/<seccion>/<numero>`. */
    private fun hasNextPage(document: Element, page: Int): Boolean =
        HdfullPagination.hasNextPage(document, page)

    // ---------- busqueda ----------

    override suspend fun search(query: String): List<SearchResponse> =
        SearchHelper.smartSearch(name, query) { siteSearch(it, 1).cards }

    /** Busqueda paginada; el sitio usa rutas `/buscar`, `/buscar/2`, etc. */
    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val result = siteSearch(query, page.coerceAtLeast(1))
        return newSearchResponseList(result.cards, result.hasNext)
    }

    /** La busqueda rapida hace una sola consulta y no prueba alias. */
    override suspend fun quickSearch(query: String): List<SearchResponse> =
        siteSearch(query, 1).cards.take(QUICK_SEARCH_LIMIT)

    private data class SiteSearchResult(
        val cards: List<SearchResponse>,
        val hasNext: Boolean,
    )

    /** Busqueda en el sitio (la usa [search] con consultas alternativas). */
    private suspend fun siteSearch(
        query: String,
        page: Int,
        allowSessionRetry: Boolean = true,
    ): SiteSearchResult {
        val (cookie, magic) = csrfForSession() ?: return SiteSearchResult(emptyList(), false)
        val endpoint = if (page <= 1) "$mainUrl/buscar" else "$mainUrl/buscar/$page"
        val response = withContext(Dispatchers.IO) {
            app.post(
                endpoint,
                headers = mapOf(
                    "Cookie" to cookie,
                    "X-Requested-With" to "XMLHttpRequest",
                    "Referer" to "$mainUrl/buscar",
                ),
                requestBody = HdfullForms.search(query, magic),
            )
        }
        if (isLoginPage(response.url, response.text)) {
            Log.i(name, "La sesión de HDFull caducó durante la búsqueda")
            clearSessionIfCurrent(cookie)
            if (allowSessionRetry) return siteSearch(query, page, false)
            return SiteSearchResult(emptyList(), false)
        }

        val document = Jsoup.parse(response.text)
        return SiteSearchResult(
            cards = cards(document),
            hasNext = HdfullPagination.hasNextPage(document, page),
        )
    }

    /**
     * Devuelve cookie y CSRF de la misma sesion. El token se conserva mientras
     * no cambie PHPSESSID; asi las busquedas no necesitan pedir `/` cada vez.
     */
    private suspend fun csrfForSession(): Pair<String, String>? {
        val cookie = ensureSession() ?: return null
        cachedCsrf?.let { cached ->
            if (cached.cookie == cookie) return cookie to cached.token
        }

        csrfMutex.lock()
        try {
            cachedCsrf?.let { cached ->
                if (cached.cookie == cookie) return cookie to cached.token
            }
            val page = getPage("/") ?: return null
            val token = page.csrf ?: csrfOf(page.html)
            if (token.isNullOrBlank()) return null
            cacheCsrf(page.cookie, token)
            return page.cookie to token
        } finally {
            csrfMutex.unlock()
        }
    }

    private fun cacheCsrf(cookie: String, token: String) {
        val cached = cachedCsrf
        if (cached?.cookie == cookie && cached.token == token) return
        cachedCsrf = CachedCsrf(cookie, token)
        val current = secureStore.read()
        if (current.session == cookie && current.csrf != token) {
            secureStore.write(current.copy(csrf = token))
        }
    }

    // ---------- ficha ----------

    override suspend fun load(url: String): LoadResponse? {
        val page = getPage(url) ?: return null
        val document = page.document
        val title = document.selectFirst("#summary-title")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: return null
        val poster = document.selectFirst(".show-poster img.video-page-thumbnail")?.attr("src")
            ?.takeIf { it.isNotBlank() }
            ?: document.selectFirst(".show-poster img")?.attr("src")?.takeIf { it.isNotBlank() }
        val description = document.selectFirst(".show-overview-text")?.text()?.trim()
        val score = document.selectFirst("meta[itemprop=ratingValue]")?.attr("content")
            ?.toDoubleOrNull()?.let { Score.from(it, 10) }
        val tags = document.select(".show-details a[itemprop=genre]").map { it.text().trim() }.distinct()
        val year = document.selectFirst(".show-details a[href^='/buscar/year/']")?.text()?.trim()
            ?.toIntOrNull()

        return if (url.contains("/serie/")) {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodesOf(page)) {
                this.posterUrl = fixUrlNull(poster)
                this.plot = description ?: ""
                this.tags = tags
                this.year = year
                this.score = score
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = fixUrlNull(poster)
                this.plot = description ?: ""
                this.tags = tags
                this.year = year
                this.score = score
            }
        }
    }

    /**
     * Episodios de una serie. Se recorren todas las temporadas enlazadas en
     * la ficha, aunque el HTML inicial ya contenga episodios. Una temporada
     * vacia no interrumpe el recorrido: puede faltar una temporada intermedia.
     */
    private suspend fun episodesOf(page: Page): List<Episode> {
        val htmlEpisodes = episodeInfos(page.document)
        val seasons = HdfullEpisodeParser.seasons(page.document, mainUrl)
        val lists = mutableListOf(htmlEpisodes)

        for (season in seasons) {
            val seasonPage = getPage(season.url) ?: continue
            lists += episodeInfos(seasonPage.document)
        }

        var episodes = HdfullEpisodeParser.merge(*lists.toTypedArray())
        val representedSeasons = episodes.map { it.season }.toSet()
        val missingLinkedSeason = seasons.any { it.number !in representedSeasons }
        if (episodes.isEmpty() || seasons.isEmpty() || seasons.size == 1 || missingLinkedSeason) {
            // La API complementa (no sustituye) al HTML: se usa para descubrir
            // temporadas que la ficha no enlaza o para completar una temporada.
            val apiEpisodes = episodesFromApi(page, seasons.map { it.number })
            episodes = HdfullEpisodeParser.merge(episodes, apiEpisodes)
        }

        return episodes.map { episode ->
            newEpisode(episode.url) {
                this.name = episode.name
                this.season = episode.season
                this.episode = episode.episode
            }
        }
    }

    /** Episodios normalizados y deduplicados que aparecen en el HTML. */
    private fun episodeInfos(document: Element): List<HdfullEpisodeInfo> =
        HdfullEpisodeParser.episodes(document, mainUrl)

    /** Ultimo recurso: la API de episodios del propio sitio. */
    private suspend fun episodesFromApi(
        page: Page,
        knownSeasons: List<Int>,
    ): List<HdfullEpisodeInfo> {
        val cookie = secureStore.read().session ?: return emptyList()
        val sid = SID_REGEX.find(page.html)?.groupValues?.get(1) ?: return emptyList()
        val slug = HdfullEpisodeParser.seasons(page.document, mainUrl)
            .firstOrNull()
            ?.url
            ?.substringAfter("/serie/")
            ?.substringBefore("/")
            ?.takeIf { it.isNotBlank() }
            ?: page.document.selectFirst("a[href*='/serie/']")
                ?.attr("href")
                ?.substringAfter("/serie/")
                ?.substringBefore("/")
                ?.takeIf { it.isNotBlank() }
            ?: return emptyList()

        val highestSeason = highestApiSeason(cookie, sid, slug)
        val seasonsToFetch = when {
            highestSeason > 0 -> (1..highestSeason).toList()
            knownSeasons.isNotEmpty() -> knownSeasons.distinct().sorted()
            else -> (1..MAX_SEASONS).toList()
        }
        val result = mutableListOf<HdfullEpisodeInfo>()
        for (season in seasonsToFetch) {
            val response = try {
                app.post(
                    "$mainUrl/a/episodes",
                    headers = mapOf(
                        "Cookie" to cookie,
                        "X-Requested-With" to "XMLHttpRequest",
                        "Referer" to "$mainUrl/serie/$slug",
                    ),
                    data = mapOf(
                        "action" to "season",
                        "start" to "0",
                        "limit" to "0",
                        "elang" to "ALL",
                        "show" to sid,
                        "season" to season.toString(),
                    ),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                continue
            }
            val array = runCatching { JSONArray(response.text) }.getOrNull() ?: continue
            // Una temporada vacia no significa que las siguientes esten vacias.
            if (array.length() == 0) continue
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val number = item.optInt("episode", item.optInt("number", 0))
                    .takeIf { it > 0 } ?: continue
                val itemSeason = item.optInt("season", season).takeIf { it > 0 } ?: season
                val permalink = item.optString("permalink").ifBlank { item.optString("perma") }
                    .trim()
                    .trim('/')
                    .removePrefix("serie/")
                    .ifBlank { slug }
                val url = when {
                    permalink.contains("/episodio-") -> "$mainUrl/$permalink"
                    permalink.contains("/temporada-") -> "$mainUrl/serie/$permalink/episodio-$number"
                    else -> "$mainUrl/serie/$permalink/temporada-$itemSeason/episodio-$number"
                }
                val title = apiEpisodeTitle(item).ifBlank { "Episodio $number" }
                result += HdfullEpisodeInfo(url, title, itemSeason, number)
            }
        }
        return HdfullEpisodeParser.merge(result)
    }

    /** Consulta la temporada mas alta para no recorrer 30 peticiones a ciegas. */
    private suspend fun highestApiSeason(cookie: String, sid: String, slug: String): Int {
        for (action in listOf("lastest", "latest")) {
            val response = try {
                app.post(
                    "$mainUrl/a/episodes",
                    headers = mapOf(
                        "Cookie" to cookie,
                        "X-Requested-With" to "XMLHttpRequest",
                        "Referer" to "$mainUrl/serie/$slug",
                    ),
                    data = mapOf(
                        "action" to action,
                        "start" to "0",
                        "limit" to "1",
                        "elang" to "ALL",
                        "show" to sid,
                    ),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                continue
            }
            val array = runCatching { JSONArray(response.text) }.getOrNull() ?: continue
            val highest = (0 until array.length()).mapNotNull { index ->
                array.optJSONObject(index)?.optInt("season", 0)
            }.maxOrNull() ?: 0
            if (highest > 0) return highest
        }
        return 0
    }

    private fun apiEpisodeTitle(item: JSONObject): String {
        val title = item.opt("title")
        if (title is JSONObject) {
            return title.optString("es").ifBlank { title.optString("en") }
        }
        return item.optString("title").ifBlank { item.optString("name") }
    }

    // ---------- enlaces ----------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val page = try {
            // El timeout solo limita la descarga de la pagina. El login puede
            // tardar mas si el usuario debe introducir sus credenciales.
            getPage(data, requestTimeoutMs = 15_000)
        } catch (e: TimeoutCancellationException) {
            Log.w(name, "La pagina $data tardo demasiado en cargar")
            return false
        } catch (e: CancellationException) {
            // Cancelacion de la app (por ejemplo el limite global): hay que
            // devolverla para que no se siga trabajando.
            throw e
        } catch (e: Exception) {
            Log.w(name, "No se pudo leer la pagina $data: ${e.message}")
            return false
        } ?: return false
        val ad = AD_REGEX.find(page.html)?.groupValues?.get(1)
        if (ad == null) {
            Log.w(name, "La pagina $data no tiene la variable con los servidores")
            return false
        }
        val array = runCatching { JSONArray(decodeAd(ad)) }.getOrElse {
            Log.w(name, "No se pudo descifrar la lista de servidores de $data: ${it.message}")
            null
        } ?: return false
        if (array.length() == 0) {
            Log.w(name, "La pagina $data no trae ningun servidor")
            return false
        }

        var emitted = 0
        // Se cuenta lo que se le pasa a la app: un extractor puede casar con
        // la url y no entregar ningun enlace.
        val linkCallback: (ExtractorLink) -> Unit = { link ->
            emitted++
            callback(link)
        }

        for (index in 0 until array.length()) {
            val server = array.optJSONObject(index) ?: continue
            val code = server.optString("code")
            if (code.isBlank()) continue
            val providerId = server.optInt("provider", -1)
            val hoster = HOSTERS[providerId]
            if (hoster == null) {
                Log.w(name, "Servidor desconocido (id $providerId) en $data")
                continue
            }
            val url = hoster.url(code)
            val lang = server.optString("lang").takeIf { it.isNotBlank() }
            val quality = server.optString("quality").takeIf { it.isNotBlank() }
            val name = listOfNotNull(hoster.name, lang, quality)
                .joinToString(" ")
                .ifBlank { hoster.name }

            // Cada servidor se intenta de forma independiente con timeout corto:
            // si uno no responde (vidmoly/powvideo/etc. lentos o caídos), no
            // bloquea a los demás ni hace fallar toda la ficha.
            val loaded = try {
                withTimeout(12_000) {
                    when (hoster.kind) {
                        // CloudStream ya tiene extractores para estos servidores.
                        HosterKind.EXTRACTOR -> loadExtractor(url, data, subtitleCallback, linkCallback)
                        // Estos no: se extraen a mano.
                        else -> extractDirect(hoster, url, code, data, name, linkCallback)
                    }
                }
            } catch (e: TimeoutCancellationException) {
                // servidor lento: probamos con el siguiente
                Log.w(name, "El servidor $name ($url) tardo demasiado en responder")
                false
            } catch (e: CancellationException) {
                // Cancelacion de la app: hay que devolverla.
                throw e
            } catch (e: Exception) {
                // servidor lento o muerto: probamos con el siguiente
                Log.w(name, "El servidor $name ($url) no respondio: ${e.message}")
                false
            }
            if (!loaded) {
                Log.w(name, "No se pudo obtener el enlace del servidor $name ($url)")
            }
        }
        if (emitted == 0) {
            Log.w(name, "No se obtuvo ningun enlace para $data")
        }
        return emitted > 0
    }

    /** Servidores que CloudStream no sabe extraer. */
    private suspend fun extractDirect(
        hoster: Hoster,
        url: String,
        code: String,
        referer: String,
        name: String,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        return when (hoster.kind) {
            HosterKind.POWVIDEO -> {
                // powvideo esconde el player en un iframe con el sources
                // empaquetado (P.A.C.K.E.R).
                val iframe = "https://powvideo.org/iframe-$code-640x360.html"
                val html = app.get(
                    iframe,
                    headers = mapOf(
                        "Referer" to url,
                        "User-Agent" to USER_AGENT,
                    ),
                ).text
                val unpacked = getAndUnpack(html)
                val source = SOURCES_REGEX.find(unpacked)?.groupValues?.get(1)
                    ?: M3U8_REGEX.find(unpacked)?.groupValues?.get(1)
                if (source != null) {
                    callback.invoke(
                        newExtractorLink(name, name, source, ExtractorLinkType.M3U8) {
                            this.referer = url
                        }
                    )
                    true
                } else {
                    false
                }
            }

            HosterKind.HQQ -> {
                // hqq.tv redirige a otro dominio y pide la fuente por ajax.
                val page = app.get(url, headers = mapOf("Referer" to referer)).text
                val host = REDIRECT_REGEX.find(page)?.groupValues?.get(1)
                val query = WS_REGEX.find(page)?.groupValues?.get(1)
                if (host != null && query != null) {
                    val json = app.get(
                        "$host/player/load_vtt.php?v=23&url=$query",
                        headers = mapOf("Referer" to url),
                    ).text
                    val source = M3U8_REGEX.find(json)?.groupValues?.get(1)
                        ?: M3U8_REGEX.find(page)?.groupValues?.get(1)
                    if (source != null) {
                        callback.invoke(
                            newExtractorLink(name, name, source, ExtractorLinkType.M3U8) {
                                this.referer = url
                            }
                        )
                        true
                    } else {
                        false
                    }
                } else {
                    false
                }
            }

            HosterKind.CLOUDVIDEO -> {
                // cloudvideo va con Cloudflare, pero a veces responde sin el.
                val html = app.get(url, headers = mapOf("Referer" to referer)).text
                val source = M3U8_REGEX.find(html)?.groupValues?.get(1)
                if (source != null) {
                    callback.invoke(
                        newExtractorLink(name, name, source, ExtractorLinkType.M3U8) {
                            this.referer = url
                        }
                    )
                    true
                } else {
                    false
                }
            }

            HosterKind.EXTRACTOR -> false
        }
    }

    /** Libera callbacks y dialogos cuando CloudStream descarga el plugin. */
    fun close() {
        if (closed) return
        closed = true
        activePrompt?.complete(null)
        activePrompt = null
        loginGate.cancel()
        val dialog = currentDialog
        currentDialog = null
        promptActivity = null
        if (dialog != null) {
            Handler(Looper.getMainLooper()).post { runCatching { dialog.dismiss() } }
        }
        runCatching { appContext.unregisterActivityLifecycleCallbacks(activityCallbacks) }
        scope.cancel()
    }

    // ---------- cripto ----------

    /**
     * La variable `ad` es base64 y encima cada caracter con codigo <= 126 se
     * desplaza `(codigo + 112) % 126`. Es el `obfs`/`substrings` del sitio.
     */
    private fun decodeAd(ad: String): String {
        val bytes = Base64.decode(ad, Base64.DEFAULT)
        return buildString {
            for (byte in bytes) {
                val code = byte.toInt() and 0xFF
                append(if (code <= 126) (((code + 112) % 126).toChar()) else code.toChar())
            }
        }
    }

    /** El token csrf va en un input oculto de todas las paginas con sesion. */
    private fun csrfOf(html: String): String? {
        val parsed = runCatching {
            Jsoup.parse(html).selectFirst("input[name=__csrf_magic]")?.attr("value")
        }.getOrNull()
        if (!parsed.isNullOrBlank()) return parsed
        val tag = CSRF_INPUT.find(html)?.value ?: return null
        return VALUE_REGEX.find(tag)?.groupValues?.get(1)
    }

    companion object {
        private const val MAX_SEASONS = 30
        private const val LOGIN_WAIT_TIMEOUT_MS = 180_000L
        private const val QUICK_SEARCH_LIMIT = 30

        private val CSRF_INPUT = Regex("""<input[^>]*__csrf_magic[^>]*>""")
        private val VALUE_REGEX = Regex("""value=['"]([^'"]+)['"]""")
        private val AD_REGEX = Regex("""var\s+ad\s*=\s*'([^']+)'""")
        private val SID_REGEX = Regex("""var\s+sid\s*=\s*['"]?(\d+)""")
        private val M3U8_REGEX = Regex("""(https?://[^"'\s\\]+\.m3u8[^"'\s\\]*)""")
        private val SOURCES_REGEX = Regex("""src\s*:\s*['"]([^'"]+)['"]""")
        private val REDIRECT_REGEX = Regex("""hostRedirection\s*=\s*['"]([^'"]+)['"]""")
        private val WS_REGEX = Regex("""var\s+ws\s*=\s*['"]([^'"]+)['"]""")

        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private enum class HosterKind { EXTRACTOR, POWVIDEO, CLOUDVIDEO, HQQ }

        private class Hoster(
            val name: String,
            val kind: HosterKind,
            val url: (String) -> String,
        )

        /**
         * Tabla de servidores del sitio (`js/providers.js`). Solo se listan los
         * que sirven para ver en linea (los de descarga se ignoran).
         */
        private val HOSTERS = mapOf(
            1 to Hoster("powvideo", HosterKind.POWVIDEO) { "https://powvideo.org/embed-$it-920x560.html" },
            2 to Hoster("streamplay", HosterKind.EXTRACTOR) { "https://streamplay.to/embed-$it-920x560.html" },
            4 to Hoster("upstream", HosterKind.EXTRACTOR) { "https://upstream.to/embed-$it-920x360.html" },
            5 to Hoster("cloudvideo", HosterKind.CLOUDVIDEO) { "https://cloudvideo.tv/embed-$it-920x360.html" },
            6 to Hoster("streamtape", HosterKind.EXTRACTOR) { "https://streamtape.com/e/$it" },
            12 to Hoster("gamovideo", HosterKind.EXTRACTOR) { "https://gamovideo.com/embed-$it-920x360.html" },
            15 to Hoster("mixdrop", HosterKind.EXTRACTOR) { "https://mixdrop.bz/e/$it" },
            31 to Hoster("vidoza", HosterKind.EXTRACTOR) { "https://vidoza.net/embed-$it-920x360.html" },
            40 to Hoster("vidmoly", HosterKind.EXTRACTOR) { "https://vidmoly.biz/embed-$it-920x360.html" },
            45 to Hoster("waaw", HosterKind.HQQ) { "https://hqq.tv/player/embed_player.php?vid=$it&autoplay=no" },
        )
    }
}
