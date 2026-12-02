package com.anonimo00.sololatino

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.nicehttp.Requests
import okhttp3.Protocol
import java.util.concurrent.TimeUnit

/**
 * Capa de red de sololatino.net.
 *
 * El sitio esta protegido por Cloudflare y necesita dos ajustes que el
 * cliente global de CloudStream no hace:
 *
 *  1. **Una sola instancia de [CloudflareKiller]**. La cookie `cf_clearance`
 *     que se obtiene al resolver el reto se guarda *por instancia*, de modo
 *     que con dos instancias (una en el proveedor y otra en el reproductor)
 *     cada peticion vuelve a abrir un WebView y a resolver el reto desde
 *     cero (hasta 60 s cada vez). Eso es exactamente lo que hacia fallar las
 *     descargas: dos retos por episodio superaban el presupuesto de tiempo
 *     de CloudStream y la descarga se cancelaba sin avisar.
 *
 *  2. **Timeouts propios**. El cliente por defecto de CloudStream deja el
 *     `readTimeout` de OkHttp (10 s). Cloudflare tarda mas de 10 s en
 *     contestar cuando decide aplicar el reto, asi que la peticion moria con
 *     `SocketTimeoutException` antes de que `CloudflareKiller` pudiera
 *     intervenir. Ademas se fuerza HTTP/1.1: con HTTP/2 Cloudflare deja la
 *     conexion abierta sin responderHeaders (tarpit) en lugar de devolver el
 *     aviso de error que `CloudflareKiller` sabe resolver.
 */
internal object SoloLatinoNet {
    /** Segundos para establecer la conexion. */
    private const val CONNECT_TIMEOUT = 20L

    /** Segundos para leer la respuesta (Cloudflare puede tardar bastante). */
    private const val READ_TIMEOUT = 45L

    /** Resolutor de retos de Cloudflare, compartido por todo el proveedor. */
    val cloudflareKiller: CloudflareKiller by lazy { CloudflareKiller() }

    /**
     * Cliente HTTP propio. Se deriva del de CloudStream (para heredar la
     * cache, las cabeceras y el user-agent de navegador) pero con timeouts
     * adecuados y sin limite total de llamada, porque la resolucion del reto
     * dentro del interceptor puede tardar hasta 60 s y un `callTimeout`
     * corto mataria la peticion a mitad.
     */
    val requests: Requests by lazy {
        val client = app.baseClient.newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(CONNECT_TIMEOUT, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT, TimeUnit.SECONDS)
            .writeTimeout(READ_TIMEOUT, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .build()
        Requests().apply {
            baseClient = client
            defaultHeaders = app.defaultHeaders
            defaultReferer = app.defaultReferer
            defaultData = app.defaultData
            defaultCookies = app.defaultCookies
            // Sin cache: la pagina del episodio incluye un token con
            // caducidad y una copia cacheada devolveria enlaces expirados.
            defaultCacheTime = 0
            defaultCacheTimeUnit = TimeUnit.SECONDS
            // 0 = no sobrescribir los timeouts del cliente con los de NiceHttp.
            defaultTimeOut = 0L
            responseParser = app.responseParser
        }
    }
}
