# Proveedor Latinos

Extensiones de [CloudStream](https://github.com/recloudstream/cloudstream) para
catálogos de streaming en español latino:

| Extensión | Sitio | Contenido | Tipo |
|---|---|---|---|
| `SoloLatinoProvider` | [sololatino.net](https://sololatino.net) | Películas, series, animes y doramas | es |
| `FlixLatamProvider` | [flixlatam.com](https://flixlatam.com) | Películas, series y animes | es |
| `PelisPlusHDProvider` | [pelisplushd1.ws](https://pelisplushd1.ws) | Películas, series y animes | es |
| `GnulaProvider` | [gnula.la](https://gnula.la) | Películas, series y animes | es |
| `VerGnulaProvider` | [ver.gnula.one](https://ver.gnula.one) | Películas | es |
| `CinecalidadProvider` | [cinecalidad.org](https://cinecalidad.org) | Películas, series y animes | es |
| `VerPeliculasUltraProvider` | [verpeliculasultra.com](https://verpeliculasultra.com) | Películas | es |
| `FlixCornProvider` | [flixcorn.net](https://www.flixcorn.net) | Series y animes | es |
| `AnimeOnlineProvider` | [veranime.ninja](https://veranime.ninja) + [9anime.qpon](https://9anime.qpon) | Animes | es |
| `LatanimeProvider` | [latanime.org](https://latanime.org) | Animes | es |
| `SeriesLanProvider` | [serieslan.live](https://serieslan.live) | Series y animes | es |
| `HdfullProvider` | [hdfull.org](https://hdfull.org) | Películas y series (**necesita cuenta**) | es |

> **Nota:** este repositorio se ha desarrollado **con ayuda de IA** (asistente
> de programación). El código se ha ido verificando contra los sitios reales
> con `tools/verify.mjs`, pero los reproductores de streaming cambian con
> frecuencia, así que es posible que algún proveedor deje de funcionar sin
> aviso. Si notas que uno falla, corrígelo y ejecuta `publicar.ps1`: la versión
> se genera automáticamente y no hace falta editar ningún `version` a mano.

La estructura sigue la [guía oficial de desarrollo de extensiones](https://recloudstream.github.io/csdocs/devs/gettingstarted/):
un módulo Gradle por proveedor, un `repo.json` con el manifiesto del
repositorio y un workflow que publica los `.cs3` en la rama `builds`.

## Estructura

```
.
├── build.gradle.kts              # Configuración raíz (plugin de CloudStream + repos)
├── settings.gradle.kts           # Incluye automáticamente cada módulo
├── gradle.properties
├── repo.json                     # Manifiesto del repositorio (URL para pegar en la app)
├── gradlew / gradlew.bat
├── gradle/
├── .github/workflows/validate-pr.yml # CI selectivo obligatorio de cada PR
├── .github/workflows/build.yml   # Valida y publica en `builds` desde master/main
├── publicar.ps1                  # Commit + push + seguimiento de GitHub Actions
├── tools/verify.mjs              # Verificación en vivo contra los sitios reales
├── tools/changed-modules.mjs     # Selecciona los módulos/proveedores modificados
├── tools/prepare-build.mjs       # Prepara .cs3 + manifiesto con hashes reales
├── tools/pin-build.mjs           # Fija las URLs a un commit inmutable
├── tools/validate-build.mjs      # Valida el conjunto publicable
├── tools/validar-local.ps1       # Gate local: suite completa + compilación + hashes
├── tools/proteger-rama.ps1       # Exige PR y check validate en master/main
├── shared/                       # Código común a todos los proveedores
│   └── src/main/kotlin/com/anonimo00/shared/
│       ├── Embed69.kt            # Reproductor EMBED69 + solver de Anubis
│       ├── Vimeos.kt             # Reproductor vimeos (P.A.C.K.E.R)
│       ├── FastApiProvider.kt    # Base para las APIs de WordPress FastAPI
│       └── SearchHelper.kt       # Búsqueda con títulos alternativos (TMDB + alias)
├── SoloLatinoProvider/           # sololatino.net
├── FlixLatamProvider/            # flixlatam.com
├── PelisPlusHDProvider/          # pelisplushd1.ws
├── GnulaProvider/                # gnula.la
├── VerGnulaProvider/             # ver.gnula.one
├── CinecalidadProvider/          # cinecalidad.org
├── VerPeliculasUltraProvider/    # verpeliculasultra.com
├── FlixCornProvider/             # flixcorn.net
├── AnimeOnlineProvider/          # veranime.ninja + red animeonline/9anime
├── LatanimeProvider/             # latanime.org
├── SeriesLanProvider/            # serieslan.live
├── HdfullProvider/               # hdfull.org (cuenta + ajustes)
├── DlnaCasterPlugin/             # Emisor DLNA para CloudStream
└── TimeFixPlugin/                # Reparación de tiempos de reproducción
```

El código de `shared/` se incrusta en cada `.cs3` mediante
`sourceSets["main"].java.srcDir("../shared/src/main/kotlin")`, así que los
próximos proveedores reutilizarán los reproductores sin duplicar código.

## Importar en CloudStream

> **Ojo:** en CloudStream → *Ajustes → Extensiones → Añadir repositorio* hay que
> pegar **la URL del manifiesto `repo.json`**, no la de `plugins.json`. La app
> interpreta lo que pegas como un `Repository` (con `name`, `manifestVersion`
> y `pluginLists`), así que si pegas el `plugins.json` da error de
> "repositorio no encontrado".

Después de que el workflow **Test Selectivo y Publicacion** termine (publica los `.cs3` y el
`plugins.json` en la rama `builds`), pega esta URL:

```
https://raw.githubusercontent.com/Anonimo-00/MiPlugin/builds/repo.json
```

También funciona la de la rama principal:

```
https://raw.githubusercontent.com/Anonimo-00/MiPlugin/master/repo.json
```

Una vez añadido el repositorio, en la lista de extensiones aparecerán las
catorce extensiones para instalar.

### HDFull: usuario y contraseña

`HdfullProvider` es el único que necesita una cuenta (el sitio es privado).
Tras instalarlo, abre los **ajustes de la extensión** (el icono de tuerca que
CloudStream muestra junto al proveedor) y escribe el **usuario** y la
**contraseña** de hdfull. La extensión inicia sesión, guarda la cookie
`PHPSESSID` en las preferencias y la reutiliza; si caduca, vuelve a entrar con
las credenciales guardadas. Si no hay credenciales, el proveedor muestra el
mismo diálogo al buscar o abrir el catálogo.

> La validación completa de hdfull (vídeo real) requiere una cuenta; el protocolo
> (login, búsqueda, episodios, cifrado `ad` y tabla de servidores) se verificó
> contra el JavaScript público del sitio y el sitemap.

## Cuántas fuentes da cada sitio

Los sitios ofrecen **varias fuentes por título**, no una sola:

| Sitio | Fuentes por título | De dónde salen |
|---|---|---|
| sololatino.net | 2 HLS + 6 embebidas | `player.pelisserieshoy.com` (LAT y SUB) + `embed69.org` (LAT/SUB × 3 servidores) |
| flixlatam.com | 6 embebidas | iframe `embed69.org/f/<id>` (antes `/vidurl/`) → `dataLink` (LAT/SUB × streamwish, voe, vidhide) |
| pelisplushd1.ws | 3 embebidas | `li[data-url]` / `#link_url span[url]` (streamwish, vidhide, vidara) |
| gnula.la | 1 por reproductor | `/wp-api/v1/player` → vimeos (P.A.C.K.E.R) |
| cinecalidad.org | 2 por reproductor | `/wp-api/v1/player` → voe + vimeos |
| ver.gnula.one | 3 embebidas | `a.gn-srv` → página intermedia → iframe (vidara, streamwish, vidhide) |
| verpeliculasultra.com | 4 embebidas | `div.play-btn-cont[data-src]` (4 idiomas) → hgcloud.to (rotador) |
| flixcorn.net | 1 por servidor | `/external/<id>` (JSON) → vidaraa.cc → `/api/stream` |
| animeonline.one | 3 embebidas | `a.btn[data-hash]` (base64, sin cifrar) |
| latanime.org | 7 embebidas | `a.play-video[data-player]` (base64, sin cifrar) |
| serieslan.live | 1 HLS por episodio | `/api/rest/v1/episodes` → `player.serieslan.live` → vimeos con JWT |
| hackstore.fo | 1 por reproductor | `a.playr[data-href]` → `play.php` → vimeos |

## Verificar los enlaces

`tools/verify.mjs` reproduce la lógica de los proveedores contra los sitios
reales (mismos selectores) y comprueba, para los once proveedores públicos
sin credenciales:

1. que el catálogo devuelve contenido,
2. que el buscador devuelve resultados **relevantes** para la consulta,
3. que la página 2 del buscador trae resultados distintos (paginación),
4. que la ficha se lee bien (título, año, póster, episodios),
5. que los enlaces resueltos devuelven una **playlist HLS válida**.

```bash
node tools/verify.mjs              # todos
node tools/verify.mjs gnula        # solo uno
```

La última ejecución daba **67/67 comprobaciones correctas**; además, una
comprobación de catálogo/búsqueda/ficha de SoloLatino quedó omitida porque
Cloudflare bloquea al cliente Node. Su reproductor EMBED69 y el HLS sí se
verificaron.

## Detalles de compatibilidad con CloudStream

Cosas que hacen que las extensiones funcionen bien en la app:

- **Búsqueda paginada** (`search(query, page)`): la app la usa para el botón
  "expandir" de la vista de búsqueda. Se implementa en los sitios que
  paginan (sololatino, pelisplushd, hackstore, gnula, cinecalidad, serieslan).
- **Búsqueda rápida** (`hasQuickSearch` + `quickSearch`): activa el panel de
  búsqueda rápida de CloudStream en los proveedores que responden en una sola
  petición.
- **`fileHash` + cache busting**: la app comprueba el sha256 de cada `.cs3`
  contra el `fileHash` del `plugins.json`. Sin más, la CDN puede servir el
  `.cs3` viejo mientras el `plugins.json` ya trae el hash nuevo y la descarga
  falla con *"Extension hash mismatch"* (pasaba al descargar todo de golpe).
  El workflow calcula el hash y el tamaño **después de copiar los `.cs3`**. Luego
  guarda los bytes en un commit de la rama `builds` y hace que el manifiesto
  apunte a ese commit inmutable (`raw.githubusercontent.com/.../<commit>/...cs3`).
  Así, aunque GitHub o CloudStream cacheen el manifiesto y los archivos en
  momentos distintos, ambos describen siempre el mismo SHA-256.
- **Reintentos en el CI**: el plugin de CloudStream se resuelve como
  `-SNAPSHOT` desde jitpack y falla de vez en cuando; el workflow reintenta
  hasta tres veces y, si persiste, saca el error como *annotation* del run.
- **Iconos verificados**: todos los `iconUrl` devuelven imagen (comprobado).
- **Búsqueda con títulos alternativos** (`shared/SearchHelper.kt`): los sitios
  latinos guardan el título local y el original por separado, y casi ningún
  buscador indexa los dos (por ejemplo en gnula, "finding nemo" da 0 resultados
  aunque "Buscando a Nemo" está en el catálogo). Todos los proveedores pasan por
  `smartSearch`, que:
  1. normaliza acentos, puntuación y artículos para comparar,
  2. prueba variantes de la consulta si la búsqueda directa es pobre,
  3. consulta TMDB (con la key pública que ya distribuye CloudStream) para
     obtener el título en español y el original, y busca también por ellos,
  4. recuerda los alias vistos durante la sesión (incluido el `original_title`
     de la API de gnula/cinecalidad), de modo que buscar por cualquiera de ellos
     devuelve el mismo título,
  5. fusiona, quita duplicados y ordena por relevancia.
  `quickSearch` usa una versión ligera (sin TMDB) porque la app la llama mientras
  se escribe.

> **Nota de la app de pruebas de CloudStream:** la primera fuente que probaba
> en AnimeOnline (`animeonline.one`) redirige hoy a `9anime.qpon`, cuyo catálogo
> está en inglés. El proveedor usa ahora `veranime.ninja` como fuente primaria
> (mismo catálogo en español, sin reto) y detecta cada plantilla por el HTML,
> así que esa ruta ya devuelve resultados (verificado con `tools/verify.mjs`).

## Protocolos que se resuelven

### Plantilla dual de AnimeOnline (DooPlay + film)

`AnimeOnlineProvider` da servicio a tres hosts de la misma red detectando la
plantilla por el propio HTML:

* **`veranime.ninja` (DooPlay, fuente primaria)** — responde sin reto de
  Cloudflare y trae el mismo catálogo en español. Tarjetas `article.item` y
  `.result-item`, búsqueda `/?s=`, episodios en `#seasons ul.episodios li`
  (`.numerando` = "temporada - episodio") y reproductores en
  `#playeroptionsul li[data-post][data-nume]`. Esos `li` se resuelven con un
  `POST /wp-admin/admin-ajax.php?action=doo_player_ajax`, que devuelve un
  iframe de **darkanimes.com**: su página trae `<script id="msp-data">` con la
  clave `pk` y los servidores en `url` = base64 **xor** con `pk`. Al
  descifrarlos salen hosters normales (streamtape, mp4upload, uqload,
  streamwish, mxdrop, filelions) que cogen los extractores nativos.
* **`ver2.animeonline.ninja` / `animeonline.one` → `9anime.qpon` (film)** —
  catálogo en inglés protegido por Cloudflare (`403` + `cf-mitigated:
  challenge`, resuelto con `CloudflareKiller`). Tarjetas `.flw-item`,
  episodios `.episodes-ul a.ep-item[data-number]` y reproductores en
  `.server-item a.btn[data-hash]` (base64) que apuntan a una url interna
  `/stream/<id>/sub`, la cual embebe un iframe de **megaplay.buzz**. Megaplay
  exige `Referer` del sitio que lo embebe (si no, pagina "Error") y su
  `GET /stream/getSources?id=…` devuelve `tracks` (subtítulos `.vtt`) y `enc`,
  un payload **AES-256-CBC** con la clave/iv fijos de su propio javascript
  (`i?LMTAx0Q6,:}50U` / `W0;27ToaUpl_P%'c`) que contiene el `master.m3u8`
  (1080p/720p/480p, sin token).

### API de WordPress FastAPI (`gnula.la` y `cinecalidad.org`)

`/wp-api/v1/listing/{tipo}`, `/search`, `/single/{tipo}`, `/single/episodes/list`
y `/player`. Ojo: el tramo `/listing/{x}` no filtra nada, el filtro real es el
parámetro `postType`, así que hay que enviar los dos.

### Reproductor EMBED69 (`embed69.org`)

`dataLink` en claro con los servidores por idioma; cada enlace va cifrado con
AES-256-CBC y la clave es `SHA-256(LINK_CHALLENGE + LINK_SALT)`. Además
`embed69.org` está protegido por **Anubis** (proof of work): `shared/Embed69.kt`
resuelve el reto (SHA-256 con los primeros bits a cero), saca las cookies que
dan acceso y descifra los enlaces.

### Reproductor vimeos (`vimeos.net`)

La playlist va empaquetada con el packer de Dean Edwards en base 36. Se
desempaqueta con el `getAndUnpack` de CloudStream y se extraen el m3u8 y los
subtítulos (`.vtt`).

### Rotador de dominio (`hgcloud.to`)

Su `main.js` salta a uno de los dominios principales (`audinifer.com`,
`hanerix.com`, `vibuxer.com`); en el dominio bueno ya viene la playlist
empaquetada (`links.hls4`).

## Publicar cambios

La publicación diaria se hace con un solo comando. Necesitas GitHub CLI una
sola vez:

```powershell
winget install --id GitHub.cli -e
gh auth login
```

Comprueba la sesión y publica:

```powershell
gh auth status
.\publicar.ps1 -Mensaje "Corregir reproductor de PelisPlusHD"
```

`publicar.ps1` ejecuta primero `tools/validar-local.ps1`. Si falla **no crea
commit, no sube una rama y no publica una versión**. La validación local
comprueba la suite funcional completa, ejecuta el `ProviderTest` de los catorce
módulos, compila todas las extensiones y prepara un directorio limpio con los
SHA-256 y tamaños reales.

Después crea un commit con un mensaje convencional en español, sube una rama
`automation/...` (nunca hace push directo a `master`), abre un PR y espera el
check `validate`. Solo si GitHub confirma que todas las pruebas pasan fusiona
el PR; después sigue el workflow que publica la rama `builds`.

El flujo de CI tiene tres etapas:

1. `validate-pr.yml` valida cada PR: detecta los módulos modificados, ejecuta
   sus `testDebugUnitTest`, lanza el `ProviderTest.kt` compartido y también
   pasa la suite funcional completa. Este workflow tiene su propio contador,
   por lo que validar un PR no consume el número de la publicación.
2. `validate` en `build.yml` se ejecuta después del push a `master`/`main`:
   compila todas las extensiones con `GITHUB_RUN_NUMBER` como versión común,
   recalcula `fileHash` y `fileSize` desde los `.cs3` finales, valida también
   `repo.json` y guarda exactamente esos bytes como artefacto validado.
3. `publish` (solo `master`/`main`) descarga ese mismo artefacto, crea un
   commit inmutable con los `.cs3` y otro con el manifiesto que apunta a ese
   commit. Finalmente comprueba que todas las URL públicas tienen el mismo
   SHA-256 y tamaño.

Los dos workflows usan una cache de Gradle y cinco reintentos con espera
creciente para evitar que un HTTP 429 transitorio de Maven Central detenga la
publicación. `build.yml` se ejecuta también para cambios de documentación:
así el script nunca espera una publicación que GitHub no haya iniciado.

Así, la validación del PR no consume el contador de `build.yml`: el siguiente
workflow que publique desde la rama principal conserva el número global
esperado (64 después del run 63 actual).

### Bootstrap y protección de la rama

GitHub no puede ejecutar un workflow `pull_request` nuevo antes de que su
archivo exista en la rama principal. `publicar.ps1` detecta ese único caso:
registra un check de bootstrap con la validación local completa, exige que el
PR pase ese check y **no publica ningún `.cs3` hasta que `build.yml` termine
correctamente en GitHub Actions**. Inmediatamente después del merge, la
protección se cambia al modo estricto, ligado a la aplicación GitHub Actions.

En los PR siguientes, `validate-pr.yml` ya está activo y el check `validate`
debe proceder de GitHub Actions. La rama principal queda protegida antes de
cualquier fusión y no permite push directo, force-push ni eliminaciones.
Si se necesita reaplicarla de forma manual:

```powershell
.\tools\proteger-rama.ps1 -Branch master
```

Los commits usan mensajes como `fix(proveedores): actualizar PelisPlusHD` o
`chore(ci): robustecer pruebas y publicacion automatica`. El mensaje se deriva
de los archivos modificados cuando no se indica `-Mensaje`.

Los archivos locales de pruebas, capturas, logs, secretos, compilaciones y
resultados de pruebas están en `.gitignore`. `cs-player.png` y
`tools/emulator.ps1` se conservan en el PC, pero no se publican.

## Compilar localmente

Requiere JDK 17 y el SDK de Android (compila con `compileSdk 35`).

Para ejecutar el mismo control de calidad que bloquea la publicación:

```powershell
.\tools\validar-local.ps1
```

En Windows:

```powershell
.\gradlew.bat make makePluginsJson
```

En Linux o macOS:

```sh
./gradlew make makePluginsJson
```

La salida queda en `<Módulo>/build/<Módulo>.cs3` y `build/plugins.json`.

## Sitios pendientes de añadir

Estos son los siguientes sitios que hay que revisar y añadir como proveedores.
Para cada uno el flujo es el mismo: primero comprobar **que se puede extraer
el enlace de vídeo** (es la parte protegida y la que hace útil al
proveedor), y después el catálogo, la búsqueda y la ficha.

| # | Sitio | Estado |
|---|---|---|
| 1 | <https://pelisplushd.mx/> | Hecho (el sitio real es `pelisplushd1.ws`) |
| 2 | <https://verpeliculasultra.com/> | Hecho |
| 3 | <https://www.flixcorn.net/> | Hecho |
| 4 | <https://wnv5.gnula.cc/> | Hecho (el sitio real es `gnula.la`; el `.cc` está bloqueado por Cloudflare incluso en navegador) |
| 5 | <https://ver.gnula.one/> | Hecho |
| 6 | <https://www.hackstore.fo/> | Hecho (solo las películas tienen servidores online) |
| 7 | <https://hackstore2.com/> | Descartado: es un sitio de descargas, sin reproductor |
| 8 | <https://cinecalidad.org/> | Hecho |
| 9 | <https://ww4.animeonline.ninja/inicio/> | Hecho (el sitio real es `animeonline.one`; el `.ninja` bloquea y además usa otro tema) |
| 10 | <https://www.cinemultimediaflix.com/> | Descartado: solo tiene enlaces de descarga (GoFile, MediaFire, Drive), no hay m3u8 |
| 11 | <https://latanime.org/> | Hecho |
| 12 | <https://animejara.com/catalogo> | Descartado: **todo** el sitio (incluido su CDN `hj.animejara.com`) está detrás del reto gestionado de Cloudflare y no hay mirror |
| 13 | <https://serieslan.live/> | Hecho |
| 14 | <https://hdfull.to/> | Hecho como `HdfullProvider`: el dominio real es `hdfull.org` (los `.sbs`/`.to` están bloqueados) y pide cuenta, así que se añadió un panel de ajustes con usuario/contraseña |

Los tres sitios con Cloudflare se comprobaron también con navegador real
(browse): `animejara.com` carga en el navegador pero su API y su CDN no
responden a un cliente HTTP normal, que es lo que hace un proveedor de
CloudStream.

## Nota

La versión ya no se edita a mano. `build.gradle.kts` la toma de
`GITHUB_RUN_NUMBER`, por lo que cada publicación de `build.yml` genera un
número nuevo para todos los módulos y la app detecta la actualización. El
workflow independiente de validación de PR no consume ese contador.
