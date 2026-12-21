# PlaylistsPlugin — listas de reproducción

Permite crear **listas de reproducción personalizadas** que mezclan
temporadas, películas, OVAs y especiales **en un solo orden**, y reproducirlas
como si fueran una serie más dentro de CloudStream.

- Preferencia por lo **descargado**: si el contenido está descargado en el
  móvil, se reproduce el archivo local.
- **Compatible con DLNA**: los items se resuelven a enlaces/descargas
  normales del reproductor, así que el botón DLNA de `DlnaCasterPlugin`
  funciona sobre las listas sin ningún cambio adicional.

---

## 1. Uso

### Crear una lista y añadir contenido

1. Reproduce cualquier contenido (episodio, película, OVA…) en el reproductor
   de CloudStream.
2. Pulsa el botón **"Lista"** (se coloca en la fila de controles, junto a los
   botones nativos; solo aparece cuando hay un reproductor activo).
3. Elige la lista destino o crea una nueva con "＋ Nueva lista...".

Al añadirlo, el plugin guarda una **ficha del contenido**: título, tipo
(película/episodio/OVA/especial), proveedor original, URL de la página del
contenido, temporada y episodio. Si además está descargado, se anota la
descarga directamente.

### Gestionar listas

**Pulsación larga** en el botón "Lista": renombrar, borrar listas, y sobre
cada item: subir, bajar o borrar.

### Reproducir

La pestaña/página principal del plugin es **"Mis listas"**: cada lista aparece
como una "serie" cuyos **episodios son los items de la lista en su orden**.
Al reproducir el primero, el "siguiente episodio" de CloudStream recorre la
lista entera (temporada → película → OVA → lo que hayas mezclado).

## 2. Cómo resuelve cada item (cadena de prioridad)

1. **Descarga local** — por id de descarga conocido, por URI guardada o por
   coincidencia de título con las descargas de CloudStream (`DownloadFinder`,
   sin permisos de almacenamiento: usa los datos internos de la app).
2. **Re-resolución en el site original** — se pide a la **instancia del
   proveedor que CloudStream ya tiene cargada** (`APIHolder.getApiFromNameNull`)
   que resuelva la URL de la página guardada. Funciona con *cualquier*
   proveedor instalado (no duplica lógica de scraping y se beneficia de sus
   actualizaciones). Requiere que ese proveedor siga instalado y cargado.
3. **URL directa guardada** — último recurso; los enlaces de los sitios
   caducan, así que puede fallar (entonces se prueba el siguiente candidato).

La cadena se prueba en orden hasta que una entrega enlaces; si ninguna puede,
CloudStream muestra "enlaces no encontrados" y el log del plugin (`MisListas`)
dice por qué.

## 3. Almacenamiento

- Las listas se guardan como JSON en las preferencias de la app
  (`mis_listas` / `playlists_v1`), con `PlaylistFile{version, playlists}`.
- Los items usan **ids estables (UUID)**: reordenar o borrar elementos del
  medio no desalinea las referencias.
- Un JSON ilegible (versión futura, archivo corrupto) se ignora y empieza de
  cero: las listas nunca tumban la app.
- Todo es **local**: no hay sincronización en la nube ni entre dispositivos.

## 4. Integración con DLNA

Reproducir una lista es reproducir contenido normal:

- Item resuelto a **descarga** → `DlnaCasterPlugin` lo sirve por HTTP local y
  lo manda a la TV (modo DISCO).
- Item resuelto a **enlace de red** → se le pasa la URL a la TV (modo RED).

La sincronización celular↔TV, el indicador y el "continuar viendo" funcionan
igualmente sobre items de lista (el progreso se guarda por el id del episodio
sintético... con la salvedad de que ese id es interno de la lista: el
"continuar viendo" de las listas sigue la posición del reproductor, no la del
contenido original — se documenta como limitación conocida).

## 5. Arquitectura

| Archivo | Responsabilidad |
|---|---|
| `PlaylistsPlugin.kt` | Entrada del plugin: registra el proveedor y el hook de UI |
| `PlaylistsProvider.kt` | `MainAPI`: "Mis listas" (página principal, búsqueda, ficha sintética y resolución de enlaces) |
| `PlaylistModels.kt` | Modelos (`Playlist`, `PlaylistItem`, `ItemKind`) y urls propias `listas://` |
| `PlaylistStore.kt` | Persistencia JSON en preferencias |
| `PlaylistResolver.kt` | Cadena de prioridad (pura, testeable en JVM) |
| `DownloadFinder.kt` | Descargas terminadas de CloudStream |
| `PlayerSnapshot.kt` | Fotografía por reflexión de lo que suena (meta del fragment, descarga, enlace) |
| `AddToPlaylistHook.kt` | Botón "Lista" + diálogos de añadir/gestionar |

## 6. Límites conocidos

- La re-resolución necesita el proveedor original **instalado y cargado**; si
  se desinstala, el item cae a la URL directa (que puede haber caducado) y
  si no, no se puede resolver (hay que volver a añadirlo).
- La coincidencia de descargas por **título** es heurística (normaliza y
  compara); la fiable es la que se anota al añadir estando la descarga
  reproduciéndose.
- Especiales/OVAs: el tipo se infiere del `tvType` del contenido y de
  palabras clave ("especial"/"OVA"); un episodio mal etiquetado en el site
  puede acabar en el tipo equivocado de la ficha.
- No hay edición de fichas desde el plugin (título/tipo se deciden al añadir);
  para corregir, borra el item y vuélvelo a añadir.
- La mezcla de varios TVs simultáneos con la misma lista: aparcado (igual que
  en DLNA, a petición del usuario).