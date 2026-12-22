# PLAN MAESTRO DE TRABAJO

> ## ESTADO DE EJECUCION (actualizado al terminar la sesion)
>
> - **Fase 1 (DLNA): codigo COMPLETADO** — fix del 402 (reset + sin
>   metadatos en Samsung + sondeo hasta STOPPED + ultimo recurso),
>   sincronizacion "gemelo mudo" (`SyncController`), indicador de conexion +
>   dialog de control (volumen/pausa/desconectar, `RenderingControlClient`),
>   integracion "continuar viendo"/"reproducido" (`ResumeBridge`),
>   endurecimiento del servidor (allowlist de IP del TV). Compila y pasa sus
>   tests JVM. **PENDIENTE: prueba E2E en el movil real** (el telefono se
>   desconecto de adb a mitad de la sesion; la secuencia corregida si esta
>   verificada contra la TV real por SOAP desde la PC: la TV llego a
>   PLAYING reproduciendo desde el servidor HTTP del movil).
> - **Fase 2 (PlaylistsPlugin): COMPLETADO + REDISEÑADO (v93)** — modulo
>   nuevo que compila y pasa sus tests (cadena de resolucion, persistencia
>   JSON). Tras el feedback del usuario, la UI se movio FUERA del
>   reproductor: chip "+ Lista"/"Listas" en las pantallas de contenido,
>   selector de episodios con casillas, busqueda multi-provider dentro de
>   cada lista y gestion completa desde el menu. Se elimino el flujo con
>   bug ("no hay nada reproduciendo" en descargadas: leia campos del
>   objeto equivocado). Pendiente la prueba en el movil real.
> - **Fase 3 (publicacion incremental): COMPLETADO** — `merge-manifest.mjs`
>   nuevo, `changed-modules.mjs --status`, `validate-build.mjs` con
>   versiones por historial, `validar-local.ps1` selectivo (+`-Full`),
>   `publicar.ps1 -Full`, `build.yml` y `validate-pr.yml` incrementales.
>   Probado con datos reales: 1 recompilado (v2) + 12 arrastrados (v1, hashes
>   verificados) + 1 nuevo (PlaylistsPlugin v2), validate-build en verde.
>   **PUBLICADO DE VERDAD (2026-12-21): PR #32 fusionado y `builds` en v91
>   con los 14 plugins** (incluido PlaylistsPlugin nuevo). URL publica del
>   .cs3 verificada por hash desde la PC. Dos bugs pospublicacion corregidos:
>   (1) `publicar.ps1` reintentaba borrar la rama local que `gh pr merge
>   --delete-branch` ya habia borrado (error engañoso "GitHub no respondio"
>   despues del exito) y (2) `validate-pr.yml` fallaba con PRs que no tocan
>   modulos (manifiesto vacio) — ahora ambos tienen su guarda.
> - **Fase 4 (documentacion): COMPLETADO** — README reparado (estaba con la
>   codificacion corrupta) + actualizado (nota "100% creado por IA", features
>   nuevas, secciones 6/12/13 reescritas, seccion 14 de documentacion),
>   `docs/DLNA.md`, `docs/PLAYLISTS.md`, `docs/PUBLICACION.md` y
>   `CHANGELOG.md` nuevos.
> - **PUBLICADO (2026-12-21)**: PR #32 (todo, v91), PR #33 (docs/fixes,
>   merge si pero el publish de CI cayo por red del runner con vimeos —
>   sin publicacion, sin daño), PR #34 (rediseño UI listas, **v93**) y
>   PR #35 (**v94**: descubrimiento DLNA generico con GetTransportInfo
>   real, urls de listas con base http — `fixUrl` ya no las deforma y las
>   listas abren —, portadas en lista/item/detalle y gestor dedicado via
>   `openSettings`).
> - **PUBLICADO (2026-12-22)**: PR #36 (**v95**: DlnaCaster, Playlists y
>   SoloLatino). El usuario siguio con el 402 y una lista no reprobo: una
>   reproduccion SOAP desde la PC con la secuencia exacta del plugin salio
>   toda en 200 (Play -> TRANSITIONING), asi que TV + servidor + urls
>   funcionaban y el fallo era un **transporte atascado de la TV** (los
>   Samsung tardan ~30 s en recuperarse) con un plugin que se rendia a los
>   ~6 s. Fixes: `waitForReady` sigue sondeando ante errores transitorios;
>   hasta 3 ciclos de recuperacion con pausas crecientes; HTTP 200 con fault
>   SOAP dentro cuenta como fallo (`isFaultBody`); diagnostico honesto si la
>   TV rechaza todo (`tvRejectingEverything`); logs completos de fallos y de
>   cada peticion al servidor HTTP; la cancelacion del reproductor se
>   propaga en listas y SoloLatino.
> - **Pendiente**: (1) actualizar el movil a v95 y repetir la prueba E2E
>   (DLNA con la TV encendida + una lista reproduciendo) — **bloqueado: el
>   telefono quedo con patron de bloqueo y adb no puede desbloquearlo**;
>   (2) afinar `changed-modules.mjs` (tocar `.github/` no deberia dispara
>   la verificacion completa — se enviara con la siguiente entrega
>   funcional para no encadenar publicaciones).

> Documento de planificación completo. El usuario lo pidió ANTES de editar
> cualquier codigo. Las decisiones autonomous quedan registradas aqui con su
> justificacion para poder revertirlas despues.
>
> Orden de prioridad (lo pedido por el usuario, de mayor a menor):
> 1. DLNA: planear, corregir y dejar funcional.
> 2. Plugin nuevo de listas de reproduccion funcional.
> 3. Sistema de publicacion de plugins: mas rapido e incremental.
> 4. Documentacion de cambios/funciones + aviso de "100% creado por IA" en el README.

---

## 0. Diagnostico previo (hecho por adb el 2026-12-21)

Estado real descubierto durante el diagnostico (todo verificado en el movil
y en un televisor Samsung Tizen reales de la red local del usuario; aqui no
se documentan IPs ni datos del dispositivo):

| Parte | Estado |
|---|---|
| Descubrimiento SSDP + barrido de subred | FUNCIONA (encuentra "[TV] Tv" = Samsung Tizen AllShare 1.0) |
| Servidor HTTP local del movil (Range 206, cabeceras DLNA) | FUNCIONA (la TV descargo y reprodujo una pelicula de 967 MB) |
| Control SOAP con UA "Samsung UPnP Agent/1.0" | FUNCIONA |
| Cast desde el plugin | FALLA: `Play` devuelve HTTP 400 / UPnP 402 "Invalid Args" |

### Causa raiz del 402 (probada empíricamente)

La secuencia del plugin es: `Stop` -> `SetAVTransportURI` CON metadatos DIDL
-> el Samsung responde **HTTP 500** y deja el transporte en estado roto ->
reintento sin metadatos (200) -> `Play` tras solo 900 ms -> **402 Invalid
Args**. Despues de un cast fallido, HASTA `GetTransportInfo` (solo lectura)
devuelve 402 hasta que alguien manda un `SetAVTransportURI` VACIO (reset).

La secuencia que SI funciona (probada 2 veces, con URL de la TV->movil y de
la PC, reproduccion real confirmada con `GetPositionInfo`):

```
Stop -> SetAVTransportURI VACIO (reset) -> esperar ~1 s
     -> SetAVTransportURI SIN metadatos -> esperar 2-2.5 s
     -> Play -> 200 OK -> estado TRANSITIONING -> PLAYING
```

La TV valida la URL con HEAD/GET antes de aceptar el Play (visto en los logs
de ambos servidores). Con 900 ms no alcanza; hay que sondear
`GetTransportInfo` hasta `STOPPED` antes del `Play`.

### Correcciones del usuario recibidas durante el diagnostico

- El popup de "permitir conexion" SI aparece en la TV (notificacion de acceso
  activa) y el usuario acepto con el control remoto. => La puerta de seguridad
  real es la TV; el plugin debe guiar al usuario y manejar el rechazo.
- El permiso `CHANGE_WIFI_MULTICAST_STATE` del manifest NO se aplica: los
  `.cs3` no incluyen manifest. El multicast lock seguira fallando; el
  barrido de subred es el mecanismo que debe funcionar (ya lo hace).

---

## FASE 1 — DLNA funcional (PRIORIDAD 1)

### 1.1 Fix del cast (402) — `AvTransportClient.kt`

- [ ] Detectar Samsung (`manufacturer`/`modelName`/`friendlyName`/`server`
      contienen "Samsung") con helper `isSamsung(device)`.
- [ ] `castLocked`: empezar SIEMPRE con `resetTransport()` (URI vacia) antes
      de cargar la URI nueva. Esto limpia el estado roto de castes anteriores.
- [ ] Samsung: `SetAVTransportURI` SIN metadatos DIDL desde el principio
      (los metadatos causan el 500 que corrompe el transporte). Otros
      fabricantes: mantener metadatos con la recuperacion actual.
- [ ] Antes del `Play`: sondear nuevo `getTransportInfo(device)` hasta
      `CurrentTransportState == STOPPED` (timeout ~10 s, paso 500 ms).
      Sustituye la espera fija de 900 ms.
- [ ] Recuperacion del `Play` con 402 y sin metadatos: en vez de rendirse,
      hacer ciclo completo reset + recarga + re-espera + re-Play (1 vez).
- [ ] Nuevos metodos de lectura para sincronizacion: `getTransportInfo`,
      `getPositionInfo` (RelTime/TrackDuration/estado).
- [ ] Mensajes de error especificos: 401/rechazo -> "acepta el permiso en la
      TV (notificacion de acceso)".

### 1.2 Control único sincronizado celular <-> TV

Diseno elegido (decision autonomous): **el celular manda y escucha, pero el
audio lo pone la TV**. El reproductor del movil queda en pausa silenciosa
siguiendo la posicion de la TV (espejo), y los controles del movil son
control remoto de la TV. Si el usuario le da Play en el movil -> "recuperar
reproduccion en el celular" (pause a la TV, suena el movil, la sesion pasa a
modo celular). Justificacion: evitar eco (doble audio) y cumplir "si el
celular o el TV se pausa/adelanta/atrasta, sera en ambos".

- [ ] Nuevo `SyncController.kt` (dentro de DlnaUi o archivo propio):
  - Sondeo cada 2 s de `GetTransportInfo` + `GetPositionInfo` durante la
    sesion activa (polling elegido sobre eventos UPnP/SUBSCRIBE: mas simple,
    mas robusto entre marcas; los eventos no llevan posicion continua).
  - Espejo TV->movil: si deriva > 3 s, `seekTo` del ExoPlayer a la posicion
    de la TV; igualar estado (pausa) sin sonar el movil.
  - Movil->TV: acciones del usuario en el mando (1.3) se mandan por SOAP;
    bandera de origen + ventana de 3 s para no rebotar las ordenes.
  - Deteccion de control externo: cambios de estado que no originamos ->
    el indicador muestra "Otro dispositivo controla la TV".
  - Fin de video en la TV (estado STOPPED/STOPPED tras PLAYING o posicion
    >= duracion): cerrar sesion limpiamente y devolver el control al movil.
- [ ] `PlayerBridge`: exponer lectura/escritura del ExoPlayer
      (position, duration, playWhenReady, seekTo, play, pause) y del fragment
      (episodeId, currentMeta, nextMeta) por reflexion con `runCatching`
      (degradacion elegante si cambia la version de CS3).

### 1.3 Indicador de conexion + desconectar (pedido explicito)

- [ ] Chip/boton en la fila de controles del reproductor (junto a "DLNA"):
  SOLO visible con sesion activa. Muestra nombre de la TV + estado:
  verde=reproduciendo, ambar=pausa, gris=conectando, rojo=error/desconectado.
- [ ] Al pulsarlo -> dialogo-mando: Reanudar/Pausar TV, Detener, Volumen
      +/- (nuevo `RenderingControlClient.kt`: GetVolume/SetMute/GetMute/
      SetVolume contra /upnp/control/RenderingControl1), Saltar +-10 s,
      y **"Desconectar y volver al celular"** = Stop + reset transporte +
      cerrar sesion + reanudar el movil desde la posicion de la TV + parar
      el servidor HTTP.
- [ ] Si la TV deja de responder (N sondeos fallidos): indicador pasa a
      "desconectado" y desaparece a los pocos segundos; la sesion se limpia.

### 1.4 Integracion con "Continuar viendo" / "Reproducido" de CloudStream

Confirmado en el codigo de CS3 (`DataStoreHelper.kt`, `GeneratorPlayer.kt`):
CS3 guarda por episodio posicion+duracion (`setViewPos`), "ultimo visto"
(`setLastWatched`, umbral 90% = `NEXT_WATCH_EPISODE_PERCENTAGE`) y estado
visto (`setVideoWatchState`). El jugador lo llama automaticamente cada pocos
segundos desde `playerPositionChanged`. El plugin vive en el proceso de CS3
y ya compila contra sus clases -> puede reutilizar esas funciones.

- [ ] Nuevo `ResumeBridge.kt`:
  - Al hacer cast: leer `getViewPos(episodeId)`; si existe posicion > 60 s,
    tras el Play mandar `Seek` a esa posicion (continuidad celular->TV).
  - Durante la sesion (cada ~10 s, y al pausar/desconectar): escribir la
    posicion de la TV con `setViewPosAndResume(id, pos, dur, currentMeta,
    nextMeta)` (reflexion + runCatching; si falla, el cast sigue funcionando).
    => "Continuar viendo" del movil refleja lo visto en la TV, y los
    episodios terminados en la TV cuentan como reproducidos.
  - Al terminar (> 95% de duracion): marcar `VideoWatchState.Watched`.
- [ ] Nota: `setViewPosAndResume` tiene cache anti-duplicados (`oldData`),
      asi que llamarlo cada 10 s es seguro (el propio jugador lo hace).

### 1.5 "Que el TV nos prefiera" / seguridad (pedido del usuario)

Realidad del protocolo: DLNA/UPnP no tiene prioridad ni cerradura; cualquier
dispositivo de la red puede controlar la TV. Lo que SI se puede hacer:

- [ ] **Puerta de la TV (ya activa en su casa)**: la notificacion de acceso
      exige "Permitir" a cada punto de control nuevo. El plugin guia al
      usuario (mensaje de exito ya lo dice; se refuerza en el error 401).
- [ ] **Endurecer el servidor HTTP del movil** (`LocalHttpServer.kt`):
  - Lista de permitidos: solo acepta conexiones de la IP del TV emparejado
    (+ 127.0.0.1). Las demas IP reciben reset/403. Se actualiza al cambiar
    de TV. (Protege el contenido; no puede impedir el control externo de la
    TV, eso es cosa de la TV.)
  - `catalog.json` deja de listar todos los items para terceros (se sirve
    solo a la IP permitida).
- [ ] Documentar en docs/DLNA.md: la proteccion real es el Wi-Fi (WPA2/3) y
      la notificacion de acceso de la TV.
- [ ] IDEA multi-dispositivo simultanea (varios TVs a la vez): APARCADA a
      pedido explicito del usuario ("no la tengas casi en cuenta").

### 1.6 Verificacion end-to-end (movil + TV reales)

- [ ] Compilar `DlnaCasterPlugin` (gradle) e instalar el `.cs3`/APK en el
      movil por adb (el movil sigue conectado).
- [ ] Probar con la TV real: cast de una descarga -> debe llegar a PLAYING;
      pausa/seek en la TV -> espejo en el movil; mando del movil -> TV;
      desconectar -> vuelta al movil; "continuar viendo" actualizado.
      (Se puede validar el estado por SOAP desde la PC, como en el
      diagnostico, + logcat del movil.)

---

## FASE 2 — Plugin nuevo: Listas de reproduccion (PRIORIDAD 2)

Pedido del usuario: crear listas que mezclen temporadas con peliculas, OVAs/
especiales y "demas" en medio de temporadas; reproducir en ese orden; si algo
esta descargado, preferir lo descargado; compatible con DLNA.

### 2.1 Arquitectura (nuevo modulo `PlaylistsPlugin/`)

- [ ] Modulo gradle nuevo (settings.gradle.kts auto-include cualquier
      carpeta con build.gradle.kts). Paquete `com.anonimo00.listas`.
- [ ] Dos registrros como en el repo:
  - `MainAPI` (aparece como pestana de busqueda "Listas"): muestra las listas
    guardadas; al abrir una, sus elementos como episodios sinteticos
    numerados 1..N **en el orden de la lista** (así el "siguiente episodio"
    de CS3 recorre la lista entera mezclas lo que mezclas: temporada,
    pelicula, OVA, especial...).
  - Hooks UI (mismo patron que DlnaCasterPlugin: ActivityLifecycleCallbacks
    + sondeo): boton "＋ Lista" en las pantallas de CS3 (resultado/
    episodios/reproductor) para anadir lo que este en pantalla a una lista
    existente o crear una nueva con nombre.
- [ ] `PlaylistStore.kt`: persistencia JSON (SharedPreferences del proceso de
      CS3; sobrevive reinicios). Modelo:
      `Playlist(id, nombre, items)` e `Item(titulo, tipo: PELICULA|EPISODIO|
      OVA|ESPECIAL, serieRef{site, query, temporada?, episodio?}, urlDirecta?,
      descargaId?)`.
- [ ] Cadena de resolucion al reproducir un elemento (prioridad pedida):
      1. **Descarga local** que coincida (titulo/site via `VideoDownloadManager`
         / `DownloadLibrary` ya usado por DlnaCaster) -> archivo local.
      2. **Re-resolucion en el site** guardado (logica ligera del modulo
         shared `FastApiProvider` para los sites FastApi del repo, p.ej.
         cinecalidad/flix; los demas sites se marcan "no resolvable, vuelve
         a anadirlo").
      3. **URL directa** guardada (mejor esfuerzo; suelen expirar).
- [ ] **Compatible con DLNA = gratis**: los elementos se resuelven a links/
      descargas normales del reproductor de CS3, asi que el boton DLNA de
      DlnaCaster funciona sobre ellas sin cambios. Se documenta y se prueba.
- [ ] Tests unitarios (serializacion del store, orden de resolucion) como los
      demas modulos.

### 2.2 Verificacion

- [ ] Compilar e instalar en el movil por adb; humo: el plugin carga sin
      crashear (logcat), la pestana "Listas" aparece, se puede crear una
      lista y anadir un elemento desde la pantalla de un anime/pelicula.

---

## FASE 3 — Sistema de publicacion incremental (PRIORIDAD 3)

Pedido del usuario: "en vez de que testee todo y suba todo y se actualicen
todos, que solo se actualicen los que cambian" + mas rapido.

Estado actual (revisado):
- `publicar.ps1`: validacion LOCAL COMPLETA (verify.mjs en vivo de todos,
  `gradlew clean make makePluginsJson`, tests de los 13 modulos) -> rama ->
  commit -> push -> PR -> espera checks -> protege rama -> merge -> espera
  `build.yml` -> publica.
- `build.yml` (CI): el job `validate` ya usa `changed-modules.mjs` para
  probar SOLO modulos cambiados, pero luego Ejecuta la suite funcional
  COMPLETA, hace `clean make` de TODO y el job `publish` BORRA todos los
  `.cs3` de la rama `builds` y SUBE todos de nuevo con la MISMA version
  global para todos los plugins.
- `validate-build.mjs` exige que TODOS los plugins tengan la version
  esperada (bloanea el modelo incremental).

### 3.1 Cambios planeados

- [ ] `changed-modules.mjs`: nuevo modo `--status` (git status --porcelain,
      incluye no rastreados) para usarlo ANTES del commit en local.
- [ ] `verify.mjs`: comprobar si ya acepta filtro de proveedores; si no,
      anyadir argumentos para verificar solo los cambiados (la suite en vivo
      es lo mas lento).
- [ ] `validar-local.ps1`: modo selectivo por defecto (checks de scripts +
      verify solo proveedores cambiados + gradle SOLO modulos cambiados SIN
      clean + prepare/validate solo de esos artefactos). Switch `-Full` para
      la validacion completa actual.
- [ ] `publicar.ps1`: usa la validacion selectiva por defecto; `-Full`
      opcional. El flujo PR+checks+merge NO se toca (seguridad).
- [ ] `build.yml` (job validate):
  - Compilar solo modulos cambiados (`:Mod:make` por modulo; si el task
    global `make` no existe por modulo, fallback: `make` sin `clean` —
    Gradle deja los no cambiados UP-TO-DATE y es la mayor ganancia).
  - verify.mjs solo con los proveedores cambiados.
  - **Nuevo `tools/merge-manifest.mjs`**: mezcla el plugins.json nuevo (solo
    modulos cambiados, version nueva) con el plugins.json YA publicado en la
    rama `builds` (los no cambiados conservan su version, hash y URL
    inmutables viejos).
- [ ] `build.yml` (job publish):
  - NO borrar los `.cs3` viejos: copiar encima solo los cambiados; git solo
    registra lo que difiere.
  - `pin-build.mjs` sigue fijando las URLs al commit de artefactos nuevo
    (todos los archivos existen ahi: los viejos se arrastran sin cambios).
  - plugins.json final = manifiesto mezclado; `validate-build.mjs` se
    relaja: valida hash/tamanio/URL de TODOS contra los bytes reales, pero
    la version esperada pasa a ser "cambiados = version nueva, no cambiados
    = la que ya traian" (comparar contra el manifiesto anterior).
  - `next-version.mjs` igual (la version nueva la heredan solo los plugins
    recompilados; CloudStream actualiza plugin por plugin).
- [ ] Velocidad extra: quitar `clean` de las rutas rapidas (local y CI);
      `--max-workers` subible en local (los tests siguen en 1 por RAM).

### 3.2 Verificacion (sin publicar de verdad)

- [ ] Pruebas locales de `merge-manifest.mjs` y `validate-build.mjs` con
      manifiestos falsos (cambiados/no cambiados).
- [ ] `publicar.ps1 -WhatIf`/dry-run nuevo: simula todo el flujo imprimiendo
      que modulos se compilarian, que proveedores se verificarian y que
      plugins se publicarían, SIN hacer push/PR/merge.
- [ ] **NO se ejecuta una publicacion real**: el usuario la dispara cuando
      quiera con `publicar.ps1` (decisión autonomous: publicar = merge a la
      rama maestra protegida; eso se reserva para el usuario).

---

## FASE 4 — Documentacion (PRIORIDAD 4)

- [ ] **README.md**:
  - Seccion nueva destacada: **"Este proyecto fue creado 100% por IA"**
    (desarrollo asistido por IA; el usuario pidio el aviso textual).
  - Funciones actualizadas: DLNA con sincronizacion celular<->TV, mando,
    indicador, "continuar viendo" integrado, plugin de Listas, publicacion
    incremental.
- [ ] `docs/DLNA.md`: arquitectura (SSDP/UPnP/SOAP/servidor HTTP), particularidades
      de Samsung (el 500 con metadatos, el 402, el reset, la notificacion de
      acceso, el UA), como se diagnostico por adb, y como probar.
- [ ] `docs/PLAYLISTS.md`: como crear listas, orden, prioridad de descargas,
      compatibilidad DLNA, limites de re-resolucion.
- [ ] `docs/PUBLICACION.md`: flujo actual (PR + checks + builds branch),
      modo incremental, comandos (`publicar.ps1`, `-Full`, dry-run).
- [ ] `CHANGELOG.md`: cambios de esta entrega, agrupados por fase.
- [ ] Actualizar este `PLAN.md` marcando cada tarea hecha/pendiente al final.

---

## Decisiones autonomous registradas (el usuario estaba fuera)

1. Sync: polling (movil cada 1 s, TV cada 2 s) en vez de eventos UPnP
   (robustez/simplicidad; los eventos no dan posicion continua).
   **Modelo "gemelo muteado"** (decision revisada tras el comentario del
   usuario): tras el cast, el ExoPlayer del movil SIGUE reproduciendo pero
   muteado (setVolume 0) como reloj sincronizado. Asi los botones NATIVOS de
   CS3 (play/pausa/seek/siguiente) generan cambios de estado detectables y
   se reflejan en la TV sin aniadir ningun boton nuevo (pedido explicito del
   usuario). La TV es la que suena. TV->movil: el sondeo espeja pausa/seek/
   stop del control remoto de la TV. Desconectar (dialog del indicador) =
   Stop+reset en la TV, movil sin mute en pausa desde la posicion compartida.
   **No se aniaden botones nuevos al reproductor**: el indicador reutiliza el
   boton DLNA existente (cambia de aspecto con sesion activa). Coste asumido:
   el movil decodifica en silencio (en Wi-Fi es irrelevante; documentado).
2. Samsung: sin metadatos DIDL + reset previo SIEMPRE. Otros fabricantes:
   comportamiento actual (metadatos + recuperaciones).
3. Endurecimiento del servidor: allowlist de IP del TV emparejado. Se asume
   que el TV no cambia de IP durante la sesion (si cambia, se re-empareja al
   re-castear).
4. Listas: v1 resuelve descargas + URL directa + re-resolucion de los sites
   FastApi del repo; el resto se marca como "volver a anadir". Mezcla
   temporadas/pelis/OVAs mediante episodios sinteticos ordenados 1..N.
5. Publicacion: se mejora el sistema y se prueba en seco, pero NO se ejecuta
   un publish real (merge a master) sin el usuario.
6. No se toca nada de los providers de contenido (fuera de alcance).

## Riesgos

- Reflexion sobre clases internas de CS3 (episodeId/meta del fragment,
  DataStoreHelper): puede romperso entre versiones de CS3 -> todo envuelto
  en runCatching con degradacion elegante (el cast/listas siguen usando lo
  basico del player).
- La TV real es la unica disponible para pruebas; los fixes de Samsung se
  validarán contra ella (Samsung Tizen con AllShare 1.0 / DMR-1.50).
- El gradle local tarda; las rutas rapidas sin `clean` dependen de que el
  daemon/cache este caliente.