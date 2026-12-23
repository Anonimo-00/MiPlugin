# Changelog

Cambios relevantes por entrega. El formato sigue el de los commits
(convencional en español); la versión de las extensiones la genera el
workflow de publicación (no se edita a mano).

---

## 2026-12-23 (décima entrega) — Plugin nuevo: Pelispedia (peliculas y series)

### Añadido

- **PelispediaProvider**: catalogo de peliculas y series en espanol desde
  `pelispedia.is` (WordPress/tema torofilm, sin API REST: todo se parsea del
  HTML).
  - Busqueda por `/?s=` con la busqueda inteligente compartida (variantes y
    titulos alternativos de TMDB).
  - Pagina principal: cartelera de peliculas y series + categorias
    (accion, animacion, terror, comedia).
  - Fichas completas (titulo, sinopsis, generos, anno, nota TMDB, portada).
  - **Series**: los episodios no vienen en el HTML; se piden por temporada al
    AJAX del tema (`action_select_season`) y se enlazan a las paginas
    `/capitulo/`. Respaldo con los capitulos estaticos si el AJAX falla.
  - **Reproduccion**: las URLs `trembed` del sitio envuelven al reproductor
    real (`fastream.to`), que resuelve el extractor integrado de CloudStream.
    No se reimplementa ningun descifrado.
- El sitio no tiene seccion de anime (ni ruta ni categoria), asi que el
  provider solo anuncia Movie y TvSeries.

---

## 2026-12-22 (novena entrega) — DLNA: relay de streams para TVs sin internet (v101)

### Añadido

- **Relay de retransmision (DLNA)**: cuando la TV no puede bajar un enlace
  por su cuenta (sin internet — el caso de esta TV—, o un CDN que la
  bloquea), el plugin lo **retransmite desde el movil** por la red local:
  el movil baja el stream por fragmentos (con los **2 siguientes de
  predescarga** y una cache de 24 MB) y se lo sirve a la TV. Las playlists
  HLS se reescriben (segmentos, llaves AES y variantes apuntan al movil)
  y los MP4 directos usan paso de `Range`. Los `#EXT-X-MEDIA` (audios /
  subtitulos alternos) se omiten: la TV sin internet nunca podria abrirlos.
- **Orden de intento**: primero **directo** (si la TV tiene internet, no
  hay sobrecarga alguna); el relay solo se activa cuando el directo falla.
  Si la TV esta apagada o con el transporte atascado **no** se retransmite
  (no serviria de nada) y se reporta el fallo original.
- **Limpieza**: al terminar la sesion (desconexión, la TV paro, capitulo
  nuevo) la cache del relay se libera al instante — no queda nada
  ocupando memoria (pedido explicito del usuario).
- Tests unitarios de la reescritura de playlists (logica pura, sin Android
  ni red).

---

## 2026-12-22 (octava entrega) — Plugin nuevo: AutoGestor (borrar vistos + predescarga, configurable)

### Añadido

- **AutoGestor**: gestor automatico de descargas configurable por separado en
  dos reglas:
  - **Borrado de episodios vistos**: al instante tras terminarlos, o
    conservando los ultimos N (para poder volver atras si se pierden en la
    historia). Es una operacion local: funciona **sin internet**.
  - **Predescarga**: encola automaticamente los N siguientes episodios de la
    serie (1-3) mientras se ve el actual. Solo se lanza **con internet**,
    nunca repite lo que ya esta descargado o en cola, y los enlaces los
    resuelve la propia app al bajarlos (se encola la referencia, no una
    copia del enlace).
  - Cada regla tiene su opcion de **desactivar**; el historial de vistos se
    puede olvidar desde los ajustes del plugin.
  - Vigila el reproductor por reflexion (la misma tecnica ya probada del
    plugin DLNA) y borra/encola con las APIs publicas del gestor de
    descargas de CloudStream: todo queda visible en su pestana de
    descargas. La formula de ids de episodio se valida contra el episodio
    actual antes de encolar (si no cuadra, no arriesga).

---

## 2026-12-22 (séptima entrega) — Las listas se ven actualizadas sin reiniciar la app (v100)

### Corregido

- **Listas: los items acabados de añadir no aparecían hasta reiniciar la
  app.** CloudStream guarda el resultado de `load()` **10 minutos** por
  proveedor+url (cache de `APIRepository`): al reabrir una lista tras añadir
  un item dentro de esa ventana, la app enseñaba la versión antigua (y solo
  un reinicio la limpiaba). Ahora cada mutación del store (añadir/quitar/
  mover items, renombrar, borrar, backfill de portadas) borra por reflejo
  nuestras entradas de esa cache: al reabrir la lista se ve lo nuevo al
  instante. Si el futuro cambia esa estructura interna, se degrada sin daño
  (la cache caduca sola).

---

## 2026-12-22 (sexta entrega) — Servidor DLNA se apaga al desconectar, popup de permiso en los mensajes, portadas automáticas y botón "+ Lista" robusto (v97)

### Cambiado

- **DLNA: el servidor HTTP del móvil se APAGA al terminar la sesión**
  (desconexión, la TV parado o conexión perdida). Desde el primer envío
  vivía para siempre y al cerrar la sesión se reabría a toda la red: con la
  sesión cerrada no hay nada que servir. El siguiente envío lo relanza solo
  (`ensureStarted`, puerto nuevo; no molesta porque cada envío da al televisor
  una url nueva). La pausa de la TV **no** termina la sesión (`onSessionEnded`
  solo llega con STOPPED/NO_MEDIA repetido), así que reanudar siempre tiene
  servidor.
- **DLNA: los mensajes de fallo avisan del popup de permiso.** Verificado en
  un Samsung real: sin aceptar el popup de la TV no reproduce nada (y el
  mensaje de "standby/atascado" llevaba a un callejón sin salida). Ahora el
  error recuerda que se acepte el popup con el control remoto.

### Corregido

- **Listas: el botón "+ Lista" podía desaparecer entero.** Dos causas.
  1) **El sondeo del gancho solo arrancaba con `onActivityResumed`**: si el
  plugin se cargaba con la app ya en primer plano (carga perezosa — lo
  habitual), ese evento ya había pasado y el sondeo moría **en silencio** (ni
  chip ni log; por eso a veces "aparecía" tras cambiar de app). Ahora el hook
  arranca el sondeo al cargarse y, si no hay activity observada, usa la de
  CloudStream por reflejo (`CommonActivity.INSTANCE.getActivity()`, el mismo
  fallback que DlnaCasterPlugin).
  2) La detección exigía la vista `result_title`; si una versión de la app la
  movía o renombraba, el botón tampoco aparecía. Ahora hay una segunda pasada
  (fragmento con `url`+`apiName`+vista visible; el reproductor nunca entra
  porque sus `arguments` no llevan esas claves), diagnóstico en el log cuando
  no hay pantalla detectable, y el chip se coloca con márgenes (antes quedaba
  "chueco" según el ancla).
- **Listas: las portadas de los items antiguos se recuperan solas.** Los items
  añadidos antes de la v94 no guardaban `posterUrl` y la lista se veía sin
  carátulas. Al abrir una lista, los items sin portada se vuelven a sacar de
  la ficha del contenido en segundo plano (solo lee la ficha; **nunca descarga
  el contenido**) y se guardan: aparecen al volver a abrirla.

### Diagnóstico

- **SoloLatino/Voe**: mientras se espera el reto Altcha, el log registra cada
  ~6 s en qué página está el WebView y si sigue el gate de Altcha, para
  distinguir "el reto no pasó" de "pasó y faltó el payload" en la próxima
  prueba.

---

## 2026-12-22 (quinta entrega) — Voe resuelto en el navegador y pausa en toda la UI de DLNA (v96)

### Añadido

- **SoloLatino resuelve Voe por su cuenta**: `voe.sx` redirige a dominios
  espejo rotatorios protegidos con Altcha (CAPTCHA de proof of work); el
  extractor de CloudStream usa OkHttp y se rinde ante "Confirm you're human"
  (por eso los items de SoloLatino acababan en "enlaces no encontrados").
  Ahora el reproductor se abre en el WebView real —cuyo JavaScript resuelve
  Altcha solo y envia el formulario—, se espera la pagina final y se
  descifra la fuente con la misma receta del extractor
  (`script[type=application/json]`: rot13, patrones, base64, desplazamiento
  de caracteres, reves y base64 otra vez), entregando el HLS o el MP4
  directo.
- **DLNA: el movil se pausa en toda la UI de DLNA** (no solo en el dialog de
  sesion de v95): al pulsar el boton se congela y se reanuda "como si nada"
  al cerrar los dialogos (televisores, "no encontrado", IP manual,
  descargas, envio y fallo). Si el cast tiene exito, la sesion toma el
  control y el movil queda como gemelo muteado.

---

## 2026-12-22 (cuarta entrega) — DLNA tolerante a transportes atascados (v95)

### Corregido

- **DLNA: el 402 persistia tras el fix de descubrimiento (v94)**. Se
  reprodujo desde la PC la secuencia exacta que envia el plugin y todo
  contesto 200 (Play -> TRANSITIONING): TV + servidor HTTP del movil + urls
  funcionaban. El fallo real era un **transporte atascado de la TV** (los
  Samsung tardan ~30 s, o un vaciado con URI vacia, en recuperarse) mientras
  el plugin se rendia a los ~6 s de un unico ciclo de recuperacion.
- **HTTP 200 con un fault SOAP dentro ya no cuenta como exito**: un Samsung
  con el transporte atascado puede responder "OK" con un UPnPError 402 en el
  cuerpo; `isFaultBody` lo detecta y dispara la recuperacion.
- **`waitForReady` ya no abandona con el primer sondeo fallido**: los
  errores de `GetTransportInfo` son transitorios mientras la TV se
  recupera; se sigue sondeando hasta el deadline.
- **"Ultimo recurso" ampliado**: hasta 3 ciclos de reset + recarga + espera +
  Play con pausas crecientes (ventana de ~30-45 s) cuando el transporte
  sigue rechazando con 402/400.
- **Listas/SoloLatino: la cancelacion se propaga** en vez de disfraarse de
  "no se han encontrado enlaces": el reproductor cancela `loadLinks` si el
  usuario sale o el player libera la coroutine, y los providers lentos
  (SoloLatino, ~20-30 s) la sufrían a menudo.

### Añadido

- **Diagnostico honesto cuando la TV rechaza todo** (`tvRejectingEverything`
  + mensaje de standby/transporte atascado en el dialog de fallo).
- **Log completo de los fallos SOAP** (600 chars: codigo UPnP y descripcion
  exacta) y **registro de cada peticion al servidor HTTP** (metodo + ruta +
  Range): permite verificar en logcat si la TV llega a buscar el video.

---

## 2026-12-21 (tercera entrega) — DLNA robusto, listas que abren, portadas y gestor

### Corregido

- **DLNA: error UPnP 402 "Invalid Args" al enviar a la TV**. El descubrimiento
  no hallaba el AVTransport real: el sondeo (`isSoapEndpoint`) mandaba un POST
  vacío y daba por bueno cualquier endpoint que contestara "sobre SOAP *o un
  error*", así que elegía puertos que solo devuelven `UPnPError` (8187/7678) y
  descartaba el AVTransport de verdad (9197). Ahora el sondeo manda un
  `GetTransportInfo` completo y solo acepta `GetTransportInfoResponse`: es
  genérico (cualquier televisor UPnP/DLNA), sin especializar modelos ni
  puertos. En los Samsung el SSDP solo anuncia el receptor DIAL (sin
  AVTransport); el MediaRenderer vive en `9197/dmr`.
- **Listas: "Error loading, try again later" al abrir una lista**. CloudStream
  pasa toda URL por `fixUrl()`, que solo deja pasar las que empiezan por
  `http`; el esquema propio `listas://` llegaba deformado (le antepone el
  `mainUrl`) a `load()`, que ya no lo reconocía y devolvía null. Las urls usan
  ahora una base `http` ficticia (`http://listas.invalid`, TLD reservado por
  RFC 2606) que `fixUrl` deja intacta, y el provider fija `mainUrl` a esa base.

### Añadido (Fase 2 — UI de listas)

- **Portadas**: cada item guarda el póster de su contenido al añadirlo
  (`PlaylistItem.posterUrl`); la lista se muestra con el póster de su primer
  item (inicio, búsqueda y detalle), cada episodio de la lista muestra el suyo,
  y el detalle usa `backgroundPosterUrl` + el plot de la lista.
- **Gestor "Mis listas"** (`ListManager`, vía `openSettings`): UI dedicada
  (icono de ajustes del plugin) para ver y gestionar todas las listas sin
  entrar una a una — renombrar, descripción, reordenar/borrar elementos, crear.
- **Personalización**: descripción opcional por lista (`Playlist.description`),
  editable en el gestor; se muestra como plot de la serie.

---

## 2026-12-21 (segunda entrega) — Rediseño de la UI de listas (v93)

### Cambiado

- **PlaylistsPlugin: fuera del reproductor**. Se quita el botón "Lista" de
  los controles del reproductor de CloudStream (pedido explícito del
  usuario); todo el flujo vive ahora en las pantallas de contenido y en la
  sección "Mis listas":
  - Chip **"+ Lista"** en las pantallas de resultado: película se añade
    directo; serie/anime con **selector de episodios con casillas** (en el
    orden de la lista, con "Seleccionar todo/Ninguno").
  - Dentro de una lista guardada el chip es **"Listas"** y abre su menú:
    **＋ Añadir contenido...** (búsqueda en paralelo en todos los providers
    instalados, sin salir de la lista), renombrar, borrar lista y gestionar
    elementos (subir/bajar/borrar).

### Corregido

- **"No hay nada reproduciendo" en películas descargadas**: el snapshot leía
  `currentDownloadedFile`/`currentLink` del fragment de la pantalla, pero
  CloudStream los guarda en el objeto del reproductor (`CS3IPlayer`). El
  flujo que los leía desaparece: la nueva UI lee los `arguments` **públicos**
  del fragment (`url`, `apiName`, `name`) y usa las APIs públicas
  `load()`/`search()`/`APIHolder` — sin reflexión sobre ViewModels privados.
- **El scope de corrutinas del hook quedaba cancelado para siempre** tras
  `stop()` (que `start()` llama para reiniciar): ya no se cancela ahí.
- **Dialogo de progreso** podía quedar colgado si el provider se colgaba
  (timeout de 30 s en `load()`) o filtrar si la activity se destruía
  (cierre seguro).

### Añadido

- Separación `LoadConvert` (fichas de CloudStream → datos) / `ItemFactory`
  (lógica pura de construcción de items): testeable en JVM **sin** el
  classpath de CloudStream (6 tests nuevos).
- `ResultScreen`: detección de la pantalla de contenido y colocación del
  chip en el primer anclaje disponible (insignias de metadatos → póster →
  raíz de la pantalla).

---

## 2026-12-21 — DLNA funcional y sincronizado, plugin de Listas, publicación incremental

### Añadido

- **`PlaylistsPlugin` (nuevo)**: listas de reproducción que mezclan
  temporadas, películas, OVAs y especiales en un solo orden.
  - Botón "Lista" en el reproductor de CloudStream (añadir lo que suena;
    pulsación larga para gestionar).
  - Cada lista se reproduce como una serie sintética: el "siguiente episodio"
    recorre la lista entera.
  - Resolución con prioridad: descarga local → re-resolución en el site
    original (usando la instancia cargada del proveedor) → URL directa.
  - Compatible con DLNA (los items se resuelven a enlaces normales del
    reproductor).
- **DLNA — control único sincronizado**: tras el cast, el móvil reproduce en
  silencio ("gemelo mudo") y sus botones nativos (play/pausa, atrasar/
  adelantar, progreso, siguiente episodio) controlan también la TV; las
  acciones del control remoto de la TV se reflejan en el móvil
  (`SyncController`, sondeo 1-2 s, anti-bucles por marca de origen).
- **DLNA — indicador de conexión**: el botón DLNA existente muestra el estado
  de la sesión (`TV▶`/`TV⏸`/`TV⏹`/`TV…`) y abre un dialog con volumen de la
  TV, pausa/reanudación y **Desconectar** (para todo y el móvil continúa en
  pausa desde la posición compartida). Solo visible con sesión activa.
- **DLNA — volumen y silencio de la TV** (`RenderingControlClient`).
- **DLNA — integración con "continuar viendo"/"reproducido"**
  (`ResumeBridge`): al castear, la TV continúa desde la posición guardada en
  CloudStream; durante la sesión, el progreso de la TV se escribe en el
  almacén de CloudStream (posición cada ~10 s, marcado de visto al final).
- **DLNA — lecturas de estado** `GetTransportInfo`/`GetPositionInfo` (sondeo
  de la TV antes del Play y para la sincronización).
- **Publicación incremental**: `tools/merge-manifest.mjs` (mezcla el
  manifiesto nuevo con el publicado: los no recompilados conservan versión,
  hash y bytes, con verificación de hash de lo arrastrado), modos
  `--status`/filtro en `changed-modules.mjs`/`verify.mjs`, validación
  selectiva local (`validar-local.ps1` y check del PR), `validate-build.mjs`
  con versiones por historial y `build.yml` que ya no borra ni resube todos
  los `.cs3`.
- **Documentación**: `docs/DLNA.md`, `docs/PLAYLISTS.md`,
  `docs/PUBLICACION.md` y este changelog; sección 14 del README.

### Corregido

- **DLNA — el cast ya no muere con "402 Invalid Args"**: la secuencia ahora
  es reset (URI vacía) → Set sin metadatos en Samsung → sondeo hasta STOPPED
  → Play, con recuperaciones (701/705/402) y último recurso
  reset+recarga+Play. Verificado contra un Samsung Tizen real (AllShare
  1.0): la TV llega a `PLAYING` y reproduce desde el servidor HTTP del
  móvil. Causa raíz documentada en `docs/DLNA.md` §2 y §7: el AllShare
  devuelve 500 al DIDL-Lite y deja el transporte en estado roto (entonces
  todo responde 402 hasta un reset con URI vacía), y necesita validar la URL
  (HEAD/GET) antes de aceptar el Play.
- **DLNA — fin de episodio sin cortar la sesión**: si hay re-cast en curso
  (cambio de capítulo), el STOP de la TV ya no cierra la sesión.
- **DLNA — error de autorización explicativo**: 401/403 ahora dicen "acepta
  en la tele el aviso de permiso de conexión".
- **README.md — corrupción de codificación**: el archivo estaba doblemente
  codificado (UTF-8 leído como CP1252) con caracteres ilegibles en todo el
  texto; reparado con verificación de cero pérdidas (además se corrigió la
  entrada obsoleta de `AnimeOnlineProvider`, que ya no existe, y el recuento
  de extensiones).

### Cambiado

- **DLNA — endurecimiento del servidor HTTP**: con sesión activa solo atiende
  a la IP del TV emparejado (+ localhost); `catalog.json` deja de listar para
  terceros. Se reabre al desconectar.
- **DLNA — el móvil ya no se pausa tras el cast**: sigue reproduciendo en
  silencio (es el gemelo sincronizado); el sonido vuelve al desconectar o si
  la TV se pierde.
- **Publicación**: `publicar.ps1` valida por defecto solo lo cambiado
  (`-Full` conserva el flujo completo); el check del PR y `build.yml`
  compilan/verifican solo lo cambiado; las versiones son por plugin.
- **README**: nota de que el proyecto fue **creado 100% por IA**; secciones
  de publicación y compilación actualizadas al flujo incremental.

### Diagnóstico que sustentó los cambios (2026-12-21)

- Verificado por adb + red local: descubrimiento, servidor HTTP del móvil y
  control SOAP funcionan; la TV Samsung llegaba a `PLAYING` reproduciendo una
  descarga de ~1 GB desde el móvil con la secuencia corregida.
- Probado el flujo de publicación incremental con datos reales: 1 recompilado
  (v2), 12 arrastrados (v1, hashes verificados), 1 nuevo; `validate-build`
  con versiones por historial en verde.
- Tests JVM nuevos/actualizados: `AvTransportClientTest` (isSamsung por
  fabricante/modelo/UA, parseo de tiempos UPnP, formato `h:mm:ss`),
  `PlaylistResolverTest` (cadena de prioridad, coincidencia de títulos),
  `PlaylistFileTest` (ida y vuelta JSON, campos desconocidos).