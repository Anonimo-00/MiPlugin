package com.anonimo00.dlnacaster

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.anonimo00.dlnacaster.ui.DlnaUi

/**
 * Plugin de transmision DLNA/UPnP.
 *
 * No es un proveedor de contenido: su trabajo es encontrar los televisores
 * compatibles de la red local y mandarles los videos que ya estan
 * descargados en la aplicacion.
 *
 * ## Como se integra
 *
 * Al cargar el plugin se registran unos `ActivityLifecycleCallbacks` en la
 * aplicacion. Cada vez que vuelve a primer plano una pantalla, se comprueba
 * si es la de descargas de CloudStream y, si lo es, se anade ahi un boton
 * ("Transmitir por DLNA") que abre la lista de televisores detectados.
 *
 * El resto esta repartido en modulos:
 *
 *  - [com.anonimo00.dlnacaster.ssdp.SsdpDiscovery]: busca los_celebradores
 *    DLNA con M-SEARCH.
 *  - [com.anonimo00.dlnacaster.upnp.UpnpDescriptor]: lee el XML del
 *    televisor (nombre y controlURL del servicio AVTransport).
 *  - [com.anonimo00.dlnacaster.http.LocalHttpServer]: sirve el video (y los
 *    subtitulos) por HTTP con soporte de Range.
 *  - [com.anonimo00.dlnacaster.soap.AvTransportClient]: manda las ordenes
 *    SOAP de reproduccion.
 */
@CloudstreamPlugin
class DlnaCasterPlugin : Plugin() {

    override fun load(context: Context) {
        val app = context.applicationContext
        android.util.Log.i("DlnaCaster", "Plugin cargado (${app.javaClass.name})")
        DlnaUi.appContext = app
        // El plugin puede cargarse cuando la app ya esta abierta: se arranca
        // el sondeo aqui para no depender de onActivityResumed.
        DlnaUi.onPluginLoaded(app)
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

            override fun onActivityStarted(activity: Activity) = Unit

            override fun onActivityResumed(activity: Activity) {
                // La pantalla de descargas puede montarse despues, asi que se
                // comprueba tambien cuando la activity se vuelve a pintar.
                android.util.Log.i("DlnaCaster", "onActivityResumed: ${activity.javaClass.name}")
                DlnaUi.onResume(activity)
            }

            override fun onActivityPaused(activity: Activity) {
                DlnaUi.onPause(activity)
            }

            override fun onActivityStopped(activity: Activity) = Unit

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

            override fun onActivityDestroyed(activity: Activity) = Unit
        }
        (app as? Application)?.registerActivityLifecycleCallbacks(callbacks)
    }
}
