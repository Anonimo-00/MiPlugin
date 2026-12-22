# PlaylistsPlugin — listas de reproducción

Permite crear **listas de reproducción personalizadas** que mezclan
temporadas, películas, OVAs y especiales **en un solo orden**, y reproducirlas
como si fueran una serie más dentro de CloudStream.

- Preferencia por lo **descargado**: si el contenido está descargado en el
  móvil, se reproduce el archivo local.
- **Compatible con DLNA**: los items se resuelven a enlaces/descargas
  normales del reproductor, así que el botón DLNA de `DlnaCasterPlugin`
  funciona sobre las listas sin ningún cambio adicional.
- **Nada dentro del reproductor**: el plugin no añade ningún botón al
  reproductor (pedido explícito del usuario). Todo vive en las pantallas de
  contenido y en su propia sección.

---

## 1. La sección "Mis listas"

- En la **portada** de CloudStream aparece la fila **"Mis listas"** con las
  listas guardadas (cada una con la **portada** de su primer elemento); también
  aparecen al **buscar** su nombre.
- Al abrir una lista, se muestra como una **serie normal** cuyos episodios son
  los items **en el orden en que se añadieron**, cada uno con su portada.
- Reproducir el primero y usar el **"siguiente episodio"** de CloudStream
  recorre la lista entera (temporada → película → OVA → lo que haya en medio).
- **Gestor dedicado**: el icono de ajustes (tune) del plugin abre **todas las
  listas** para gestionarlas sin entrar una a una — renombrar, descripción,
  reordenar/borrar elementos y crear listas nuevas.

## 2. Añadir contenido (fuera del reproductor)

En cualquier **pantalla de resultado** (la que se abre al tocar una película,
una serie o una lista) hay un chip **"+ Lista"** (entre las insignas de
metadatos o, si no es posible, sobre el póster):

- **Película**: elegir lista (o crear una nueva) y se añade directamente.
- **Serie/anime**: selector de **episodios con casillas** (en orden, con
  "Seleccionar todo"/"Ninguno") → elegir lista → se añaden en ese orden.

Dentro de una **lista guardada**, el chip dice **"Listas"** y abre su menú:

- **＋ Añadir contenido...**: búsqueda **en paralelo en todos los providers
  instalados** (sin salir de la lista) → elegir resultado → película directa
  o selector de episodios → añadido a esa lista.
- **Renombrar** / **Borrar lista**.
- **Gestionar elementos...**: subir, bajar o borrar cada item.

## 3. Cómo resuelve cada item al reproducirlo (cadena de prioridad)

1. **Descarga local** — por id de descarga conocido o por coincidencia de
   título con las descargas de CloudStream (`DownloadFinder`, sin permisos de
   almacenamiento: usa los datos internos de la app). Si descargas un item
   *después* de añadirlo, se detecta al reproducirlo.
2. **Re-resolución en el site original** — se pide a la **instancia del
   proveedor que CloudStream ya tiene cargada**
   (`APIHolder.getApiFromNameNull`) que resuelva la url de la página
   guardada. Funciona con *cualquier* proveedor instalado (no duplica lógica
   de scraping y se beneficia de sus actualizaciones). Requiere que ese
   proveedor siga instalado y cargado.
3. **Url directa guardada** — último recurso; los enlaces de los sitios
   caducan, así que puede fallar (entonces se prueba el siguiente candidato).

La cadena se prueba en orden hasta que una entrega enlaces; si ninguna puede,
CloudStream muestra "enlaces no encontrados" y el log del plugin (`MisListas`)
dice por qué.

## 4. Integración con DLNA

Reproducir una lista es reproducir contenido normal:

- Item resuelto a **descarga** → `DlnaCasterPlugin` lo sirve por HTTP local y
  lo manda a la TV (modo DISCO).
- Item resuelto a **enlace de red** → se le pasa la URL a la TV (modo RED).

La sincronización celular↔TV, el indicador y el "continuar viendo" funcionan
igualmente sobre items de lista (el progreso se guarda por el id del episodio
sintético).

## 5. Cómo lee la app (robustez)

- El plugin detecta la pantalla de contenido desde los **`arguments` públicos**
  del fragment de CloudStream (`url`, `apiName`, `name`) — los mismos que
  `ResultFragment.getStoredData()` — y las fichas/episodios desde las APIs
  **públicas** `MainAPI.load()` / `search()` y `APIHolder`. Nada de reflexión
  sobre ViewModels privados (así se murió el bug del botón del reproductor,
  que leía campos donde CloudStream los guarda en el player).
- Verificado contra **CloudStream 4.9.1** (la fuente upstream coincide con la
  versión instalada).
- Si un anclaje visual no existe, el chip se coloca en el siguiente de la
  cadena (insignias → póster → raíz) y si ninguno funciona, simplemente no
  aparece: la app no se rompe.

## 6. Almacenamiento

- Las listas se guardan como JSON en las preferencias de la app
  (`mis_listas` / `playlists_v1`), con `PlaylistFile{version, playlists}`.
- Los items usan **ids estables (UUID)**: reordenar o borrar elementos del
  medio no desalinea las referencias.
- Un JSON ilegible (versión futura, archivo corrupto) se ignora y empieza de
  cero: las listas nunca tumban la app.
- Todo es **local**: no hay sincronización en la nube ni entre dispositivos.

## 7. Arquitectura

| Archivo | Responsabilidad |
|---|---|
| `PlaylistsPlugin.kt` | Entrada del plugin: registra el proveedor y el hook de UI |
| `PlaylistsProvider.kt` | `MainAPI`: "Mis listas" (página principal, búsqueda, ficha sintética y resolución de enlaces) |
| `AddToPlaylistHook.kt` | Chip en pantallas de resultado + todos los diálogos (añadir, buscar, gestionar) |
| `ResultScreen.kt` | Detecta la pantalla de contenido (arguments públicos) y coloca el chip |
| `LoadConvert.kt` | Convierte fichas de CloudStream (`LoadResponse`) a datos puros |
| `ItemFactory.kt` | Construcción de items (lógica pura, testeable en JVM) |
| `PlaylistModels.kt` | Modelos (`Playlist`, `PlaylistItem`, `ItemKind`) y urls con base `http` ficticia |
| `ListManager.kt` | Gestor dedicado de todas las listas (botón de ajustes del plugin, `openSettings`) |
| `PlaylistStore.kt` | Persistencia JSON en preferencias |
| `PlaylistResolver.kt` | Cadena de prioridad (pura, testeable) |
| `DownloadFinder.kt` | Descargas terminadas de CloudStream |

## 8. Límites conocidos

- La re-resolución necesita el proveedor original **instalado y cargado**; si
  se desinstala, el item cae a la URL directa (que puede haber caducado) y
  si no, no se puede resolver (hay que volver a añadirlo).
- La coincidencia de descargas por **título** es heurística (normaliza y
  compara); la fiable es la que se anota al añadir estando la descarga
  reproduciéndose.
- El selector de episodios muestra como mucho 400 episodios por apertura.
- La búsqueda multi-provider espera hasta 12 s por provider; los que no
  respondan se omiten en silencio.
- Especiales/OVAs: el tipo se infiere del `tvType` y de palabras clave
  ("especial"/"OVA"/episodio 0); un contenido mal etiquetado en el site puede
  acabar en el tipo equivocado de la ficha.
- Multi-TV simultáneo con la misma lista: aparcado (igual que en DLNA).