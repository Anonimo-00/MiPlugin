# Plan de arreglos y mejoras — Proveedor_mio

Fecha: 18/12/2026

Comparación del estado actual del repo (working tree, con los cambios locales existentes) contra el código oficial de CloudStream clonado en `investigacion-cloudstream/cloudstream-upstream/` y la documentación de `investigacion-cloudstream/csdocs-upstream/`.

> Este archivo es solo un plan priorizado. **No se ha implementado ningún arreglo.**
> Los cambios locales que ya había en el repo no se han tocado.

Prioridades:

- **Crítico**: rompe una función principal o expone datos sensibles.
- **Alto**: impacto funcional claro, integración incorrecta con CloudStream o riesgo de publicación.
- **Medio**: robustez, mantenibilidad, rendimiento o huecos de pruebas.
- **Bajo**: documentación, limpieza y mejoras incrementales.

---

## Crítico

- [ ] **C1. HDFull: doble codificación de los campos del formulario (`encode()` + `data` de NiceHttp)**
  - **Evidencia**: `HdfullProvider/src/main/kotlin/com/anonimo00/hdfull/HdfullProvider.kt` (`encode()` línea ~689; usado en `login()` líneas ~232-241 y `siteSearch()` líneas ~352-361). `shared/src/main/kotlin/com/anonimo00/shared/Vimeos.kt` documenta explícitamente que el mapa `data` de NiceHttp ya codifica los valores y que pre-codificarlos altera los campos (por eso `Vimeos` usa `FormBody.Builder`).
  - **Impacto**: contraseñas con caracteres especiales fallan al iniciar sesión, `__csrf_magic` con `+`, `:` o `=` puede llegar corrupto y la búsqueda/las credenciales guardadas pueden romperse. Es un fallo silencioso difícil de diagnosticar.
  - **Acción**: pasar los valores sin codificar a `data = mapOf(...)` (dejar que NiceHttp los codifique) o construir un `FormBody` como hace `Vimeos`. Verificar login con usuario/contraseña que contengan `@`, `+`, `%`, espacios y `á/ñ`. Añadir test unitario de la construcción del formulario.

- [ ] **C2. HDFull: sesión concurrente y diálogo de credenciales inseguro**
  - **Evidencia**: `HdfullProvider.kt`:
    - `ensureSession()` (~195-213) usa `prompting.compareAndSet(false, true)` y devuelve `null` si ya hay otro diálogo abierto, así que las peticiones concurrentes (`load`, `search`, varias tarjetas) fallan sin aviso en vez de esperar.
    - `pending.await()` no tiene timeout; si el diálogo se pierde o la activity muere, la coroutine queda colgada.
    - `AlertDialog.Builder(ctx)` (`showSettings`, ~151) usa el `context` recibido en `HdfullPlugin.load(context)` → `HdfullProvider(context)`. CloudStream carga plugins también desde `SubscriptionWorkManager` (`app/.../services/SubscriptionWorkManager.kt` llama `___DO_NOT_CALL_FROM_A_PLUGIN_loadAllOnlinePlugins(context)`), donde el contexto no es una Activity: abrir un diálogo con ese contexto puede lanzar `BadTokenException` / `WindowManager.BadTokenException`.
  - **Impacto**: usuarios sin sesión pueden ver errores aleatorios al buscar o abrir fichas, y el prompt de login puede fallar cuando el plugin se carga en segundo plano. Varias peticiones simultáneas se pierden.
  - **Acción**:
    - Esperar al login en curso con un `CompletableDeferred` compartido o un `Mutex` (`withLock`), no devolver `null`.
    - Añadir timeout al `await` (p. ej. 2-3 min) y completar con `null` al destruirse la actividad/diálogo.
    - Resolver la Activity actual para el diálogo (`CommonActivity` o un contexto de Activity) y comprobar `isFinishing`/`isDestroyed`; si no hay Activity, mostrar un aviso claro o reintentar más tarde en lugar de lanzar el diálogo.
    - Verificar con `loadAllLocalPlugins`/`SubscriptionWorkManager` y con doble búsqueda simultánea.

- [ ] **C3. HDFull: usuario, contraseña y cookie de sesión guardados en claro**
  - **Evidencia**: `HdfullProvider.kt` líneas ~90-110 usan `context.getSharedPreferences("hdfull", Context.MODE_PRIVATE)` con claves `user`, `password`, `session` sin cifrar.
  - **Impacto**: las credenciales de la cuenta quedan legibles en el sandbox de la app, en backups automáticos (`allowBackup`) o en dispositivos con root. Es un riesgo de seguridad real, no solo estético.
  - **Acción**: usar `EncryptedSharedPreferences`/Android Keystore para `user`/`password`/`session`, o como mínimo guardar solo la cookie de sesión si el sitio permite renovarla, y documentar el almacenamiento. Excluir `hdfull` del backup o marcar las preferencias como no respaldables si aplica.

---

## Alto

- [ ] **A1. HDFull: episodios incompletos y duplicados**
  - **Evidencia**: `HdfullProvider.kt`:
    - `episodesOf()` (~410-428): solo recorre `/serie/{slug}/temporada-N` si `episodeLinks(page.document)` está vacío. Si la ficha HTML trae solo la temporada actual (lo habitual), nunca se descubren las demás temporadas.
    - `episodeLinks()` (~431-448): no deduplica; `a[href*='/episodio-']` puede aparecer repetido (imagen + título) y emitir episodios duplicados.
    - El bucle de temporadas se corta en `found.isEmpty()` (si falta una temporada intermedia o el HTML falla, se pierden las siguientes).
  - **Impacto**: series con varias temporadas muestran solo una parte de los episodios; los duplicados ensucian la lista y pueden duplicar recordatorios.
  - **Acción**: deduplicar por URL en `episodeLinks` (y ordenar por temporada/episodio), recorrer las temporadas enlazadas en `#season-list`/paginación aunque el HTML ya tenga episodios, y no depender solo de `episodesFromApi` como último recurso. Considerar `seasonNames`/`showStatus` si el sitio los expone. Tests con HTML de ficha con y sin episodios.

- [ ] **A2. Proveedores de anime: usar builders y metadatos de anime de CloudStream**
  - **Evidencia** (`MainAPI.kt` upstream: `newAnimeSearchResponse` línea ~1482, `newAnimeLoadResponse` línea ~2388; `TvSeriesLoadResponse.getLatestEpisodes()` devuelve siempre `DubStatus.None`, mientras `AnimeLoadResponse` mantiene `Map<DubStatus, List<Episode>>`):
    - `LatanimeProvider`: `supportedTypes = setOf(TvType.Anime)` pero `toSearchResponse()` usa `newTvSeriesSearchResponse(..., TvType.Anime)` y `load()` usa `newTvSeriesLoadResponse(..., TvType.Anime)`.
    - `SoloLatinoProvider`: `cardType()` detecta `Anime`, `Cartoon`, `AsianDrama`; `load()` siempre devuelve `newTvSeriesLoadResponse(..., TvType.TvSeries, episodes)` salvo `/pelicula/`.
    - `FlixLatamProvider`: `load()` usa `newTvSeriesLoadResponse(title, url, urlType(url), episodes)` aunque `urlType(url)` devuelva `TvType.Anime`.
    - `PelisPlusHDProvider`: `load()` usa `newTvSeriesLoadResponse(..., urlType(url), ...)`; `urlType` puede devolver `TvType.Anime`.
    - `SeriesLanProvider`: `supportedTypes` incluye `TvType.Anime`, pero búsqueda y `load()` usan siempre `TvType.TvSeries`.
    - `FlixCornProvider`: `supportedTypes` incluye `TvType.Anime`, pero búsqueda y `load()` usan siempre `TvType.TvSeries`.
    - `shared/FastApiProvider`: `toSearchResponse()` usa `newMovieSearchResponse` para todo lo que no sea `TvType.TvSeries` (incluido `TvType.Anime`), y `load()` usa `newTvSeriesLoadResponse` para `TvType.Anime` y para `postType == "episodes"` (`episodesOf(post)`).
  - **Impacto**: los animes no se agrupan por `DubStatus`, se pierde la UI/orden de anime de CloudStream, los recordatorios de nuevos episodios (`getLatestEpisodes()` + `DubStatus`) no funcionan bien para doblado/subtitulado y el tipo mostrado puede ser incorrecto.
  - **Acción**: crear un helper común en `shared` que elija el builder correcto según `TvType` (`Anime`/`OVA` → `newAnimeLoadResponse` con `addEpisodes(DubStatus, ...)`; `Movie` → `newMovieLoadResponse`; resto → `newTvSeriesLoadResponse`) y usarlo en todos los proveedores. Revisar `FastApiProvider.typeOf` en `GnulaProvider`/`CinecalidadProvider` (`"animes" -> TvType.Anime`) y el caso `postType == "episodes"` para URLs de episodio. Añadir tests de builders para tipos Anime/Series/Movie.

- [ ] **A3. SoloLatino: tipo de ficha, JSON-LD y quick search**
  - **Evidencia**: `SoloLatinoProvider.kt`:
    - `load()` (~254-300) devuelve `newMovieLoadResponse` solo si `url.contains("/pelicula/")`; todo lo demás es `newTvSeriesLoadResponse(..., TvType.TvSeries, ...)`, aunque `cardType()` ya sepa que es Anime/Cartoon/AsianDrama.
    - `schemaData()` (~385-392): solo lee `tree["@graph"]`; si el JSON-LD es plano (`{"@type":"TVSeries", ...}`) se salta el bloque y se pierden título/descripción/año/género.
    - `hasQuickSearch` no se activa (`quickSearch()` está implementado pero sin `override val hasQuickSearch = true`), así que CloudStream puede no llamarlo.
    - `loadLinks()` (~339-377) envuelve `loadExtractor` en `runCatching`, tragándose `CancellationException`; `smartSearch()` (~224) hace lo mismo con `searchPage`.
  - **Impacto**: animes/dibujos/doramas se muestran como series normales; fichas con JSON-LD plano pierden metadatos; la búsqueda rápida no se usa; cancelar una búsqueda o carga no detiene el trabajo en segundo plano (y en SoloLatino cada petición puede abrir/esperar al WebView).
  - **Acción**: derivar el tipo de `cardType()`/URL en `load()` y usar builder de anime cuando corresponda; aceptar JSON-LD con `@graph` o con nodo raíz; declarar `hasQuickSearch = true`; relanzar `CancellationException` en todos los `catch`/`runCatching` (patrón `onFailure { if (it is CancellationException) throw it }`). Revisar también `SearchHelper.safeSearch/quickSearch` (ver M1).

- [ ] **A4. PelisPlusHD: episodios de anime y paginación inconsistente**
  - **Evidencia**: `PelisPlusHDProvider.kt`:
    - `load()` (~207-215): `parsedEpisodes = if (url.contains("/serie/")) parseEpisodes(document) else emptyList()`; las URLs `/anime/` (soportadas y detectadas por `urlType`) quedan sin episodios.
    - `search(query, page)` (~173-180): página 1 usa `SearchHelper.smartSearch`, páginas >1 usan `searchPage` directo, con distinto ranking/deduplicado y sin recordar alias en páginas posteriores.
    - `SEARCH_PAGE_SIZE` no se usa (si aún existe en el archivo) y la detección de `hasNext` puede depender de constantes duplicadas.
  - **Impacto**: animes sin lista de episodios (no se puede reproducir nada desde la ficha); al paginar cambian el orden y los duplicados respecto a la página 1.
  - **Acción**: parsear episodios también para `/anime/` (o para cualquier ficha con temporadas), unificar la búsqueda paginada (aplicar ranking/deduplicado y alias en todas las páginas) y eliminar constantes sin uso. Test con URL `/anime/` y búsqueda página 2.

- [ ] **A5. TimeFix: ciclo de vida del vigilante y bucle infinito sin cancelación**
  - **Evidencia**:
    - `TimeFixPlugin/src/main/kotlin/com/tuusuario/timefix/TimeFixPlugin.kt`: `load()` crea `CoroutineScope(job + Dispatchers.IO)` y lanza `DownloadWatcher(context).start()`; nunca cancela el scope ni implementa `beforeUnload()` (CloudStream expone `BasePlugin.beforeUnload()` en `library/.../plugins/BasePlugin.kt:41`).
    - `DownloadWatcher.kt`: `start()` es `while (true)` con `delay(CHECK_INTERVAL_MS = 3_000L)`, sin `try/catch` alrededor de `DownloadRegistry.list(context)` / `refreshRegistered` / `checkPending`. Una excepción inesperada mata el vigilante para siempre y no deja rastro salvo el log.
    - `greet()` muestra un `Toast` cada vez que se carga el plugin.
  - **Impacto**: al recargar/desinstalar el plugin, la coroutine antigua puede seguir viva (consume batería y mantiene referencias); el polling cada 3 s en segundo plano consume IO/CPU constantemente; un fallo puntual deja de reparar descargas hasta reiniciar la app.
  - **Acción**:
    - Guardar el `Job`/scope y cancelarlo en `override fun beforeUnload()`; cerrar también el `FileObserver` (`stopWatching`) en la cancelación (`try/finally`).
    - Envolver el cuerpo del bucle en `try/catch` (relanzando `CancellationException`) y continuar tras errores transitorios con backoff.
    - Sustituir el polling fijo por `WorkManager`/`JobScheduler` o aumentar el intervalo y pausar cuando no hay descargas activas/pendientes; escuchar cambios del registro si es posible.
    - Quitar el `Toast` de inicio o mostrarlo solo una vez por instalación/versión (preferencia).

- [ ] **A6. DlnaCaster: callbacks, polling y estado estático sin limpieza**
  - **Evidencia**:
    - `DlnaCasterPlugin/src/main/kotlin/com/anonimo00/dlnacaster/DlnaCasterPlugin.kt:46-68` registra `Application.ActivityLifecycleCallbacks` y nunca guarda la referencia para desregistrarla; no implementa `beforeUnload()`.
    - `DlnaUi.kt`: `object DlnaUi` con estado estático (`server = LocalHttpServer()`, `handler`, `watched`, `polling`, `session`, `mode`). `pollRunnable` se reprograma cada `1_500 ms` para siempre (`handler.postDelayed(this, 1_500)`), incluso sin reproductor ni sesión activa; no existe `stopPolling()`.
    - `DlnaUi.kt` usa `CoroutineScope(Dispatchers.IO).launch` y `CoroutineScope(Dispatchers.Main).launch` sin scope gestionado en varios puntos (líneas ~229, 442, 602, 682, 799).
    - `currentActivity()` usa reflexión sobre `com.lagradost.cloudstream3.CommonActivity` (clase interna de la app; puede cambiar o no existir en otras versiones).
    - `DlnaCasterPlugin/src/main/AndroidManifest.xml` declara `CHANGE_WIFI_MULTICAST_STATE` y `ACCESS_WIFI_STATE`, pero el propio manifiesto comenta que el `.cs3` no incluye `AndroidManifest.xml`. El manifiesto oficial de CloudStream (`investigacion-cloudstream/cloudstream-upstream/app/src/main/AndroidManifest.xml`) solo declara `INTERNET` y `ACCESS_NETWORK_STATE`, no los permisos de Wi-Fi/multicast. `NetworkUtils.MulticastLock.acquire()` envuelve el fallo en `runCatching`, por lo que el bloqueo multicast puede fallar silenciosamente en algunos dispositivos y SSDP no descubrir TVs.
  - **Impacto**: el handler y el polling siguen activos toda la vida del proceso aunque el plugin se descargue; el servidor HTTP local puede quedar escuchando; fugas de memoria/contexto; el descubrimiento DLNA puede no funcionar en dispositivos donde el host no concede el permiso multicast.
  - **Acción**:
    - Implementar `beforeUnload()` en `DlnaCasterPlugin` para desregistrar los callbacks, detener el handler, cerrar `LocalHttpServer`, cancelar scopes y limpiar la sesión.
    - Cambiar `DlnaUi` a una instancia con scope propio (`SupervisorJob` + `Dispatchers.Main.immediate`) y un `startPolling/stopPolling` ligado al ciclo de vida (solo mientras haya una Activity o una sesión activa); reducir el polling o usar listeners del reproductor si CloudStream los expone.
    - Evitar la reflexión sobre `CommonActivity` o aislarla en un único adaptador con fallback y test; usar `watched`/callbacks como fuente principal.
    - Documentar/verificar el requisito de `CHANGE_WIFI_MULTICAST_STATE` en el host; si no está garantizado, detectar el fallo y avisar al usuario o usar descubrimiento alternativo (SSDP por socket sin multicast lock cuando sea posible).

- [ ] **A7. Chromecast y cabeceras de extractor: revisar coherencia de `hasChromecastSupport`**
  - **Evidencia**:
    - `MainAPI.kt` upstream: `hasChromecastSupport = true` por defecto; varias extensiones lo heredan o lo ponen a `true`.
    - `shared/Vimeos.kt` documenta que el HLS actual exige la cabecera `X-XVS-Playback` y un `Referer`/User-Agent concreto; el `ExtractorLink` resultante lleva `headers` y `referer`.
    - `FlixCornProvider` (`hasChromecastSupport = true`), `FlixLatamProvider` (`true`), `SoloLatinoProvider` (`true`), `HdfullProvider` (`true`), `FastApiProvider` (Gnula/Cinecalidad, `true` en ambos) emiten enlaces con `referer`/`headers` (p. ej. `FlixCornProvider.kt:197,233,282`; `FastApiProvider.kt:465-472`; `SoloLatinoProvider.kt:333-336`; `HdfullProvider.kt` `referer` en hosters).
    - `SeriesLanProvider` pone `hasChromecastSupport = false` precisamente por las cabeceras de Vimeos; es la referencia de comportamiento correcto.
  - **Impacto**: al hacer cast, el receptor Chromecast suele reproducir la URL sin las cabeceras personalizadas del extractor; los enlaces con `X-XVS-Playback`/`Referer` fallan o reproducen 403 aunque en el móvil funcionen.
  - **Acción**: auditar cada proveedor y poner `hasChromecastSupport = false` cuando los enlaces emitidos dependan de cabeceras que el cast no reenvía, o comprobar en el código de cast de CloudStream si se pueden propagar. Documentar la decisión por proveedor y añadir una comprobación/test que relacione enlaces con headers y la bandera.

- [ ] **A8. CI/verificación: suite con AnimeOnline eliminado y cobertura desincronizada**
  - **Evidencia**:
    - `AnimeOnlineProvider` fue eliminado del working tree, pero `tools/verify.mjs` sigue teniendo `verifyAnimeOnline()` (~1467-...) y la entrada `animeonline: verifyAnimeOnline` en `ALL` (~2227). Además `repo.json` ya anuncia 13 extensiones sin AnimeOnline.
    - `tools/changed-modules.mjs` lista 13 módulos y 10 proveedores (sin `animeonline`); `build.gradle.kts` `verifierByModule` tiene 10 proveedores y no incluye `HdfullProvider` (no hay verificador Node para HDFull, aunque sí tests Gradle).
    - `.github/workflows/build.yml` y `validate-pr.yml` ejecutan siempre `node tools/verify.mjs` (suite completa): incluye el verificador obsoleto de AnimeOnline contra dominios muertos, por lo que puede alargar la suite, fallar por red/dominios inexistentes o dar una falsa señal.
  - **Impacto**: la validación previa a publicar no representa el repo actual; riesgo de fallos de CI o de publicar sin cubrir realmente los módulos activos; el README y la matriz de pruebas mienten sobre lo verificado.
  - **Acción**: eliminar `verifyAnimeOnline` y las referencias a AnimeOnline/`tools/_*.mjs` obsoletos si no se usan; decidir si se añade un verificador para HDFull (aunque requiera cuenta, al menos flujo de error/login) o se documenta su ausencia; hacer que `changed-modules.mjs` y `verify.mjs` compartan la misma lista de proveedores; revisar el gate de workflows (hoy `validate-pr.yml` ejecuta la suite completa aunque el paso se llame “selectivo”).

- [ ] **A9. Seguridad/robustez de credenciales y sesión HDFull en `loadLinks`/`getPage`**
  - **Evidencia**: `HdfullProvider.kt`: `getPage()` usa `ensureSession() ?: return null`; si la sesión caduca y redirige a `/login` sin credenciales guardadas devuelve `null` (no pide login). `loadLinks()` usa `getPage(data)` y `withTimeout(15_000)` correctamente, pero `session` se guarda en preferencias compartidas (ver C3). `search()` hace un `getPage("/")` extra en cada búsqueda para obtener el CSRF.
  - **Impacto**: el usuario recibe “sin resultados”/ficha vacía en vez de un prompt de login cuando la cookie caduca; peticiones extra innecesarias.
  - **Acción**: unificar el flujo de sesión caducada (pedir credenciales de forma controlada, con timeout y sin diálogo si no hay Activity), cachear el CSRF de sesión mientras sea válido y añadir mensajes/logs claros.

---

## Medio

- [ ] **M1. `SearchHelper` y proveedores: no tragarse `CancellationException`**
  - **Evidencia**: `shared/src/main/kotlin/com/anonimo00/shared/SearchHelper.kt`: `safeSearch()` y `quickSearch()` usan `catch (e: Exception)`; en Kotlin `CancellationException` es una `Exception`, así que se registra como fallo y se continúa con más peticiones. `SoloLatinoProvider.kt` (~126, 224, 350, 368) y `FastApiProvider.kt` (~172, 177 y `runCatching` en `loadLinks`) tienen el mismo patrón; `HdfullProvider`, en cambio, ya relanza `CancellationException` correctamente (~509, 572).
  - **Impacto**: al cerrar una ficha, cambiar de pantalla o cancelar una búsqueda lenta, las corrutinas siguen haciendo peticiones (en SoloLatino pueden seguir usando el WebView) y consumen red/batería.
  - **Acción**: crear helpers `runCatchingCancellable`/`catch` que relancen `CancellationException` y aplicarlos en `shared` y proveedores. Revisar también `tmdbTitles` y los `runCatching` de parseo.

- [ ] **M2. Metadatos de CloudStream infrautilizados**
  - **Evidencia**: `shared/FastApiProvider.kt` define `genreNames()` (~142-190) pero no se llama (se calcula y se descarta); las fichas de `FastApiProvider` (`load()`, ~244-275) no asignan `tags` (podrían venir de `post.genre_names`/`genreNames`), `actors`, `status`, `recommendations`, `seasonNames`; en `SoloLatinoProvider`, `HdfullProvider`, `PelisPlusHDProvider`, `FlixLatamProvider`, etc. faltan campos que el modelo de CloudStream soporta (`MainAPI.kt`: `tags`, `actors`, `showStatus`, `recommendations`, `seasonNames`, `trailers`, `contentRating`).
  - **Impacto**: la UI de CloudStream muestra fichas más pobres, peores recomendaciones y menos filtros; `AnimeLoadResponse`/series con temporadas atípicas no se ordenan bien.
  - **Acción**: rellenar de forma incremental los metadatos que el HTML/API ya expone (tags/géneros, actores, estado, recomendaciones, `seasonNames` cuando la numeración real no coincida). Cachear `genreNames()` o cargarlo de forma perezosa una vez por proceso. No bloquear por esto la corrección de bugs críticos.

- [ ] **M3. HDFull: búsqueda paginada, quick search y manejo del sitio**
  - **Evidencia**: `HdfullProvider.kt` implementa `search(query)` pero no `search(query, page)` ni `quickSearch`/`hasQuickSearch`; `SearchHelper.smartSearch` se usa solo en la búsqueda normal. `siteSearch` obtiene el CSRF con `getPage("/")` en cada llamada (~346-365).
  - **Impacto**: la vista de búsqueda de CloudStream no puede cargar más páginas de HDFull; la búsqueda mientras se escribe no usa el atajo rápido; peticiones extra a la home.
  - **Acción**: implementar `search(query, page)` con `newSearchResponseList` y detección de paginación del sitio, y `quickSearch` + `hasQuickSearch = true` si el coste de sesión lo permite. Evitar el doble login/csrf innecesario.

- [ ] **M4. SoloLatino: ciclo de vida del WebView y timeouts**
  - **Evidencia**: `SoloLatinoProvider/src/main/kotlin/com/anonimo00/sololatino/SoloLatinoWeb.kt`: `view` estático (`private var view: WebView?`), se adjunta a la Activity actual con `activity.addContentView(web, 1x1)` (~684-697), y solo se destruye el WebView antiguo dentro de `resetSession()` (~487-497). No hay limpieza al descargar/recargar el plugin ni al cerrar la pantalla; el WebView queda vivo mientras dure el proceso. `SoloLatinoProvider` usa `BROWSER_TIMEOUT_MS = 90_000`, `searchTimeoutMs = 120_000`, `loadLinksTimeoutMs = 240_000`; el `WebView` se maneja en hilo principal y `SoloLatinoWeb` hace cola con `MAX_REQUESTS = 6`.
  - **Impacto**: fuga de WebView/Activity al cambiar de proveedor o actividad; operaciones muy largas son difíciles de cancelar y pueden encadenarse entre pantallas.
  - **Acción**: exponer `SoloLatinoWeb.release()` para destruir el WebView y limpiar callbacks/caché al descargar el plugin o cuando no haya operaciones activas; adjuntar con `WeakReference<Activity>` y quitar la vista al terminar; revisar timeouts (por ejemplo reducirlos si la app ya aplica `loadTimeoutMs`) y respetar cancelación en `withTimeoutOrNull`.

- [ ] **M5. DlnaCaster / TimeFix: dependencia frágil de internals de CloudStream (reflexión)**
  - **Evidencia**:
    - `DlnaCasterPlugin/src/main/kotlin/com/anonimo00/dlnacaster/player/PlayerBridge.kt`: reflexión sobre `AbstractPlayerFragment`, campos privados `currentLink`/`currentDownloadedFile` y `androidx.media3.ui.PlayerView` por nombre de clase.
    - `DlnaUi.kt`: reflexión sobre `CommonActivity.INSTANCE`/`getActivity()` y búsqueda de vistas por id (`playerSourcesBtt`, `playerLock`, etc.) y por texto en español/inglés.
    - `DlnaCasterPlugin/.../media/DownloadLibrary.kt` y `TimeFixPlugin/.../DownloadRegistry.kt`: leen SharedPreferences internas (`rebuild_preference`, `download_info`, `download_episode_cache`) y llaman a `DataStore.getKeys`, `VideoDownloadManager.getDownloadFileInfo`, `VideoDownloadManager.currentDownloads`.
  - **Impacto**: cualquier actualización de CloudStream que cambie nombres de clases/campos/preferencias rompe silenciosamente DLNA o TimeFix (botón que no aparece, descarga que no se lista, watcher sin objetivo).
  - **Acción**: centralizar cada acceso reflexivo en un adaptador con comprobaciones de versión, fallbacks y logs útiles; añadir tests unitarios donde sea posible y una prueba manual documentada por versión de CloudStream; vigilar cambios upstream al actualizar la dependencia `com.lagradost:cloudstream3:pre-release`.

- [ ] **M6. DlnaCaster: versión hardcodeada y pruebas de integración**
  - **Evidencia**: `DlnaUi.kt` `PLUGIN_VERSION = 13` con comentario de que hay que subirla a mano junto con `build.gradle.kts` (`automaticPluginVersion` en la raíz). Hay tests nuevos en `DlnaCasterPlugin/src/test/`, pero no cubren el ciclo de vida del plugin ni la integración con CloudStream.
  - **Impacto**: el diagnóstico puede mostrar una versión falsa si se olvida el cambio manual; no hay red de seguridad ante regresiones de registro de callbacks/limpieza.
  - **Acción**: derivar la versión de un recurso/generado o de `BuildConfig`/constante compartida por Gradle; añadir tests del registro/desregistro de callbacks y del `LocalHttpServer` (`start`/`stop`). Documentar que la versión se genera por CI.

- [ ] **M7. Otros desajustes por proveedor (Latanime, SeriesLan, FlixLatam, FastApi)**
  - **Evidencia**:
    - `LatanimeProvider.kt` (~115-139): todos los episodios con `season = 1` fija; `cards()` selecciona `a[href*=/anime/]` y puede duplicar enlaces anidados; `toSearchResponse` usa `newTvSeriesSearchResponse` (ver A2).
    - `SeriesLanProvider.kt`: `supportedTypes` incluye `TvType.Anime`, pero `searchPage`/`load` usan `TvType.TvSeries`; `load()` recompone la URL a partir del slug en vez de usar la URL original (revisar rutas alternativas).
    - `FlixLatamProvider.kt` (`prioritizeExtractedLinks`, ~299-330): reconstruye `ExtractorLink` de MP4 cambiando `source`/calidad para forzar el orden de descarga; el comportamiento depende de cómo CloudStream ordene/descargue y puede alterar la etiqueta visible del enlace. `isCasting` se ignora en `loadLinks`. `hasChromecastSupport = true` con headers (ver A7).
    - `FlixCornProvider.kt`: `supportedTypes` incluye Anime pero builders usan `TvType.TvSeries`; `hasChromecastSupport = true` con Vimeos (ver A7).
    - `FastApiProvider.kt`: `typeOf` de Gnula/Cinecalidad mapea `"animes" -> TvType.Anime` pero `toSearchResponse` lo trata como Movie; revisar `postType == "episodes"` en `load()` (una URL de episodio devuelta como `TvSeriesLoadResponse` con `episodesOf(post)`).
  - **Impacto**: resultados con tipo/etiqueta incorrectos, episodios con temporada falsa, comportamiento de descarga dependiente de una reconstrucción manual, y cast roto en proveedores con cabeceras.
  - **Acción**: corregir los builders/tipos (A2), deduplicar tarjetas de Latanime y usar temporada real si la página la da, revisar la URL original en SeriesLan, documentar/probar `prioritizeExtractedLinks` con tests de orden y valorar no mutar `source`/calidad si CloudStream ya permite ordenar; respetar `isCasting` cuando cambie el tipo de enlace o desactivar cast si no se soporta.

- [ ] **M8. TimeFix: permisos/SAF, reemplazo de archivos y formatos**
  - **Evidencia**: `TimeFixPlugin/src/main/kotlin/com/tuusuario/timefix/DownloadFolder.kt`: comenta que el plugin no pide permisos de almacenamiento porque el `.cs3` no incluye el manifiesto; busca carpetas locales (`Download/CloudStream`, etc.) que en Android 11+ pueden no ser legibles sin SAF/MediaStore. `DownloadRegistry.kt` usa `content://`/SAF; `Remuxer.replace()` tiene ramas `replaceFile` y `replaceUri`, pero hay que verificar que la copia a `content://` con `openOutputStream(uri, mode)` respete el modo (`wt`/truncate), los permisos concedidos y el espacio libre; `Remuxer` copia solo pistas de video/audio (`mime.startsWith("video/") || "audio/"`), por lo que descarta subtítulos embebidos, datos y metadatos del contenedor, y siempre escribe MP4 (`MUXER_OUTPUT_MPEG_4`) aunque el original sea `.mkv`/`.webm`/`.ts`.
  - **Impacto**: en algunos dispositivos el respaldo por carpeta no ve archivos; una sustitución fallida o sin truncar puede corromper la descarga; remuxear MKV/WebM/TS a MP4 puede perder subtítulos/capítulos o fallar con códecs/tiempos raros; el archivo reparado puede cambiar de extensión/contenedor sin avisar.
  - **Acción**: añadir pruebas de `ContainerSniffer`/`Remuxer` con muestras reales (MP4 sano, MP4 roto, TS, MKV/WebM, HDR/HEVC, sin audio, con audio múltiple, archivo grande), validar `replaceUri` (modo de escritura, rollback si falla, borrar temporales), decidir política para pistas no soportadas (copiar subtítulos o avisar) y revisar la extensión/nombre final al remuxear a MP4. Documentar que el respaldo por carpeta requiere acceso concedido en Android moderno.

- [ ] **M9. Cobertura de pruebas y verificación**
  - **Evidencia**: hay tests nuevos en `DlnaCasterPlugin/src/test/`, `TimeFixPlugin/src/test/`, `FlixLatamProvider/src/test/` y `shared/src/test/kotlin` (inyectado en todos los módulos por `build.gradle.kts`), pero HDFull no tiene `verifierByModule` ni suite funcional Node; los fallos de HDFull (C1/C2/A1) no están cubiertos. Varios providers comparten `SearchHelper`/`FastApiProvider` sin tests de builders/tipos.
  - **Impacto**: regresiones como la doble codificación o los builders de anime pueden volver sin que CI lo detecte.
  - **Acción**: añadir tests unitarios para HDFull (formulario, `episodeLinks` deduplicado, `episodesOf` multi-temporada, `ensureSession` concurrente), builders de `Anime`/`Series`/`Movie` en `shared`, `SearchHelper` (cancelación, ranking, alias), y un verificador Node de humo para HDFull (página de login y/o respuestas simuladas) si se puede sin credenciales reales. Mantener `./gradlew :Modulo:testDebugUnitTest` y `node tools/verify.mjs <proveedor>` documentados.

- [ ] **M10. Publicación: artefactos obsoletos y validaciones locales**
  - **Evidencia**: `validated-build/` y `build/` contienen `.cs3`, `plugins.json`/`repo.json` de compilaciones previas (ignorados por git, no son fuente de verdad); `publicar.ps1` valida localmente con `tools/validar-local.ps1` y publica en la rama `builds` con hashes inmutables; `tools/validate-build.mjs` exige `repo.json` y `pluginLists` con la URL de `builds/plugins.json`. `build.gradle.kts` usa `automaticPluginVersion` (`PLUGIN_VERSION`/`GITHUB_RUN_NUMBER`, por defecto `1` en local).
  - **Impacto**: publicar a mano desde artefactos locales obsoletos o con versión 1 puede romper la actualización de los usuarios; el flujo de CI y el local pueden divergir si no se limpia `build/`/`validated-build/` antes de empaquetar.
  - **Acción**: verificar que los scripts/CI siempre regeneren artefactos limpiando antes (`./gradlew clean makePluginsJson`), no versionar `validated-build/` ni `build/`, y documentar que `repo.json` raíz es el manifiesto del repositorio (no confundir con `validated-build/repo.json`). Revisar que `PLUGIN_VERSION` nunca quede en 1 fuera de tests locales.

---

## Bajo

- [ ] **B1. README: codificación rota y contenido desactualizado**
  - **Evidencia**: `README.md` tiene caracteres corruptos reales (doble codificación UTF-8: la secuencia de “catálogos” son bytes `C3 83 C2 A1`, y hay ~427 coincidencias de mojibake tipo `Ã`, `âœ…`, `â€”`). Además está desactualizado: habla de 14 extensiones / `AnimeOnlineProvider` / suite con `animeonline` / “11 de 14”, `version=68`/`70`, “14 módulos”, mientras `repo.json` declara 13 extensiones y `AnimeOnlineProvider` ya no existe en el working tree. `repo.json` sí está en UTF-8 válido (`C3 A1`).
  - **Impacto**: documentación confusa y con caracteres ilegibles; instrucciones de publicación/pruebas que no coinciden con el repo actual.
  - **Acción**: reescribir/recodificar `README.md` en UTF-8 limpio, actualizar lista de módulos (13 extensiones: 10 proveedores con verificador + Hdfull + DlnaCaster + TimeFix), matriz de verificación, versión actual y enlaces; refrescar comentarios de workflows que hablan de “versión 64”.

- [ ] **B2. Limpieza de scripts temporales y referencias obsoletas**
  - **Evidencia**: `tools/_*.mjs` y `tools/_cfprobe.js`/`_cftest.js` son sondas temporales (ignoradas por `.gitignore`); `README.md` aún menciona AnimeOnline/`animeonline`; `tools/verify.mjs` contiene `verifyAnimeOnline`; puede haber imports/constantes sin usar tras retirar AnimeOnline.
  - **Impacto**: ruido en el repo y confusión al mantener o publicar; riesgo de que algún script vuelva a ejecutar dominios muertos.
  - **Acción**: borrar o mover las sondas que ya no se usen (respetando los cambios locales existentes), actualizar `.gitignore` si hace falta y pasar una búsqueda global de `AnimeOnline|animeonline|veranime|9anime` para dejar solo lo histórico que se decida conservar.

- [ ] **B3. Metadatos y UX menores**
  - **Evidencia**: `FastApiProvider.kt` `genreNames()` sin usar; `PelisPlusHDProvider` `SEARCH_PAGE_SIZE` sin usar; múltiples proveedores no exponen `showStatus`/`recommendations`/`actors`/`trailers`; `TimeFix` `Toast` al iniciar; `DlnaUi` mezcla textos y logs en español/inglés y depende de textos de botones (“fuente”, “lock”) como fallback.
  - **Impacto**: poca visibilidad de datos ya disponibles y pequeñas inconsistencias de UX.
  - **Acción**: abordar de forma oportunista al tocar cada archivo (resolver primero C/A/M).

- [ ] **B4. Documentar decisiones de compatibilidad con CloudStream**
  - **Evidencia**: el repo depende de APIs estables (`MainAPI`, builders, `BasePlugin`) pero también de detalles internos (`CommonActivity`, `AbstractPlayerFragment`, preferencias `rebuild_preference`, `VideoDownloadManager`). Existe documentación local en `investigacion-cloudstream/` (ignorada por git).
  - **Impacto**: futuros contribuyentes pueden no saber qué partes son contrato público y cuáles son frágiles.
  - **Acción**: añadir una sección breve en `README.md` o `docs/` indicando la versión de CloudStream objetivo, APIs públicas usadas, accesos reflexivos y cómo probarlos; enlazar la guía oficial de repositorios (`manifestVersion`, `pluginLists`).

---

## Orden sugerido de ejecución

1. **C1 → C2 → C3** (HDFull: login/sesión/seguridad) y verificar con dispositivo real y usuario de prueba.
2. **A1 → A3/A4** (episodios HDFull, SoloLatino y PelisPlusHD) con tests unitarios.
3. **A2** (builders de anime en `shared` y proveedores) + **A7** (cast/cabeceras) + **M1** (cancelación).
4. **A5/A6** (ciclo de vida TimeFix y DlnaCaster) + **M4/M5/M6** (WebView, reflexión, versión).
5. **A8** (limpiar `verify.mjs`/CI) y **M9** (tests de regresión).
6. **A9/M3/M7/M8/M10** y por último **B1-B4** (documentación y limpieza).

## Comprobaciones rápidas tras aplicar cada bloque

- `./gradlew :HdfullProvider:testDebugUnitTest :SoloLatinoProvider:testDebugUnitTest :PelisPlusHDProvider:testDebugUnitTest :LatanimeProvider:testDebugUnitTest :FlixLatamProvider:testDebugUnitTest :shared:testDebugUnitTest` (los módulos que existan con tests).
- `node tools/changed-modules.mjs --working-tree` y `node tools/verify.mjs <proveedor>` para los proveedores afectados (sin `animeonline`).
- `./gradlew clean make makePluginsJson` y revisar `plugins.json`/versiones antes de publicar.
- Prueba manual en dispositivo/emulador: login HDFull con contraseña con símbolos, serie multi-temporada, búsqueda concurrente, anime en SoloLatino/Latanime/FlixLatam, cast DLNA con y sin cabeceras, recarga/descarga de plugins DlnaCaster/TimeFix y reparación de una descarga MP4/TS.

---

## Resumen de archivos/símbolos clave citados

| Área | Archivos |
|---|---|
| HDFull | `HdfullProvider/src/main/kotlin/com/anonimo00/hdfull/HdfullProvider.kt`, `HdfullPlugin.kt` |
| Anime/builders | `shared/src/main/kotlin/com/anonimo00/shared/FastApiProvider.kt`, `FlixLatamProvider.kt`, `LatanimeProvider.kt`, `PelisPlusHDProvider.kt`, `SeriesLanProvider.kt`, `SoloLatinoProvider.kt`, `FlixCornProvider.kt` |
| Búsqueda/cancelación | `shared/src/main/kotlin/com/anonimo00/shared/SearchHelper.kt` |
| Extractores/cast | `shared/src/main/kotlin/com/anonimo00/shared/Vimeos.kt`, `VimeosBridge.kt`, `FastApiProvider.kt` |
| SoloLatino WebView | `SoloLatinoProvider/src/main/kotlin/com/anonimo00/sololatino/SoloLatinoWeb.kt` |
| DlnaCaster | `DlnaCasterPlugin/src/main/kotlin/com/anonimo00/dlnacaster/DlnaCasterPlugin.kt`, `ui/DlnaUi.kt`, `player/PlayerBridge.kt`, `media/DownloadLibrary.kt`, `net/NetworkUtils.kt`, `ssdp/SsdpDiscovery.kt` |
| TimeFix | `TimeFixPlugin/src/main/kotlin/com/tuusuario/timefix/TimeFixPlugin.kt`, `DownloadWatcher.kt`, `DownloadRegistry.kt`, `DownloadFolder.kt`, `Remuxer.kt` |
| Build/CI/docs | `build.gradle.kts`, `repo.json`, `README.md`, `tools/verify.mjs`, `tools/changed-modules.mjs`, `.github/workflows/build.yml`, `.github/workflows/validate-pr.yml`, `publicar.ps1` |
| Referencia CloudStream | `investigacion-cloudstream/cloudstream-upstream/library/.../MainAPI.kt`, `plugins/BasePlugin.kt`; `app/src/main/java/.../plugins/PluginManager.kt`; `app/src/main/java/.../services/SubscriptionWorkManager.kt`; `investigacion-cloudstream/csdocs-upstream/devs/create-your-own-json-repository.md` |
