# Proveedor Latinos

Extensiones de [CloudStream](https://github.com/recloudstream/cloudstream) para
catÃ¡logos de streaming en espaÃ±ol latino.

> **Este README es el estado del proyecto.** Describe quÃ© hay, cÃ³mo estÃ¡
> construido, quÃ© estÃ¡ verificado, quÃ© estÃ¡ pendiente y con quÃ© reglas se
> publica. EstÃ¡ pensado para que otra persona (o otra IA) pueda continuar el
> trabajo sin tener que reconstruir el contexto.
>
> **Ãšltima actualizaciÃ³n: 14 de diciembre de 2026.**

---

## 1. Resumen rÃ¡pido

| Dato | Valor |
|---|---|
| Extensiones | **14** (12 proveedores de contenido + 2 utilidades) |
| VersiÃ³n publicada | la rama `builds` va por la **68** (esta entrega) |
| Suite funcional en vivo | **93/93 comprobaciones correctas** en la Ãºltima ejecuciÃ³n (el total oscila entre 91 y 101 segÃºn cuÃ¡ntos mirrors responden) + 2 omitidas (Cloudflare) |
| Puertos de la suite | `animeonline`, `cinecalidad`, `flixcorn`, `flixlatam`, `gnula`, `gnulaone`, `latanime`, `pelisplushd`, `serieslan`, `sololatino`, `verpeliculasultra` (11 de 14) |
| Flujo de publicaciÃ³n | gate local â†’ PR â†’ check `validate` obligatorio â†’ protecciÃ³n de rama â†’ merge â†’ rama `builds` |
| Manifiesto | `https://raw.githubusercontent.com/Anonimo-00/MiPlugin/builds/plugins.json` |
| Repositorio para la app | `https://raw.githubusercontent.com/Anonimo-00/MiPlugin/builds/repo.json` |

Las 14 extensiones:

| ExtensiÃ³n | Sitio | Contenido | Tipo |
|---|---|---|---|
| `SoloLatinoProvider` | [sololatino.net](https://sololatino.net) | PelÃ­culas, series, animes y doramas | es |
| `FlixLatamProvider` | [flixlatam.com](https://flixlatam.com) | PelÃ­culas, series y animes | es |
| `PelisPlusHDProvider` | [pelisplushd1.ws](https://pelisplushd1.ws) | PelÃ­culas, series y animes | es |
| `GnulaProvider` | [gnula.la](https://gnula.la) | PelÃ­culas, series y animes | es |
| `VerGnulaProvider` | [ver.gnula.one](https://ver.gnula.one) | PelÃ­culas | es |
| `CinecalidadProvider` | [cinecalidad.org](https://cinecalidad.org) | PelÃ­culas, series y animes | es |
| `VerPeliculasUltraProvider` | [verpeliculasultra.com](https://verpeliculasultra.com) | PelÃ­culas | es |
| `FlixCornProvider` | [flixcorn.net](https://www.flixcorn.net) | Series y animes | es |
| `AnimeOnlineProvider` | [www.veranime.ninja](https://www.veranime.ninja) + [9anime.qpon](https://9anime.qpon) | Animes | es |
| `LatanimeProvider` | [latanime.org](https://latanime.org) | Animes | es |
| `SeriesLanProvider` | [serieslan.live](https://serieslan.live) | Series y animes | es |
| `HdfullProvider` | [hdfull.org](https://hdfull.org) | PelÃ­culas y series (**necesita cuenta**) | es |
| `DlnaCasterPlugin` | â€” | Emisor DLNA para el TV | es |
| `TimeFixPlugin` | â€” | CorrecciÃ³n de tiempos de reproducciÃ³n | es |

> **Nota:** este repositorio se ha desarrollado **con ayuda de IA** (asistente
> de programaciÃ³n). El cÃ³digo se verifica contra los sitios reales con
> `tools/verify.mjs`, pero los reproductores cambian con frecuencia: algÃºn
> proveedor puede dejar de funcionar sin aviso. Si notas uno roto, corrÃ­gelo y
> publica con `publicar.ps1`; la versiÃ³n se genera sola, no se edita a mano.

---

## 2. Estado actual por proveedor

Estado **a 15/12/2026**, con la Ãºltima ejecuciÃ³n de `node tools/verify.mjs`
(110/110 correctas, 12 omitidas por Cloudflare o por red bloqueada).

| Proveedor | CatÃ¡logo | BÃºsqueda | Ficha | ReproducciÃ³n verificada | CÃ³mo llega el vÃ­deo |
|---|---|---|---|---|---|
| SoloLatino | â›” omitido (Cloudflare) | â›” omitido | â›” omitido | âœ… **HLS 1280Ã—720** | `player.pelisserieshoy.com` + `embed69.org` (LAT/SUB) |
| FlixLatam | âœ… | âœ… 23/24 relevantes | âœ… | âœ… **HLS 1920Ã—1080** | `embed69.org/f/<id>` â†’ `dataLink` **o** lista `<li data-url>` â†’ vidhide/voe/streamwish/dood |
| PelisPlusHD | âœ… | âœ… 30/40 relevantes | âœ… | âœ… **HLS** | `li[data-url]` â†’ `nupload.my` (3 servidores, fallback) |
| Gnula | âœ… 5819 entradas | âœ… 24/24 | âœ… | âœ… **HLS 640Ã—266** | `/wp-api/v1/player` â†’ vimeos |
| Cinecalidad | âœ… 8432 entradas | âœ… 24/24 | âœ… | âœ… **HLS 640Ã—266** | `/wp-api/v1/player` â†’ voe + vimeos |
| AnimeOnline | âœ… 58 + 25 | âœ… | âœ… 25 + 9 epis. | âœ… **HLS 852Ã—480** y **1920Ã—1080** | DooPlay â†’ `darkanimes.com` â†’ 16 hosters; film â†’ megaplay |
| Gnula (.one) | âœ… 42 | âœ… 8/8 | âœ… 5 servidores | âœ… **HLS 1920Ã—1040** | vidara (`/api/stream`), streamwish, vidhide |
| VerPeliculasUltra | âœ… 24 | âœ… 13/20 | âœ… 24 | âœ… **HLS 1328Ã—720** | hgcloud.to â†’ audinifer.com; ok.ru (CDN no accesible desde la red de pruebas) |
| FlixCorn | âœ… 24 | âœ… 37/38 | âœ… 5 servidores | âœ… **HLS 1920Ã—1080** | `/external/<id>` â†’ vidara / voe / bysejikuar / rapidgator |
| Latanime | âœ… 30 | âœ… 28/30 | âœ… 7 servidores | âœ… **MP4 directo** | hexload, mixdrop, mp4upload (base64 `data-player`) |
| SeriesLan | âœ… 197 series | âœ… | âœ… 15 Epis. | âœ… **HLS 852Ã—480** | `/api/rest/v1/episodes` â†’ `player.serieslan.live` â†’ vimeos con JWT |
| HDFull | âš ï¸ requiere cuenta | âš ï¸ | âš ï¸ | âš ï¸ no verificable sin credenciales | login â†’ cookie `PHPSESSID` â†’ tabla de servidores |
| DlnaCaster / TimeFix | â€” | â€” | â€” | â€” | utilidades, sin contenido remoto |

### SoloLatino: el WebView, las Client Hints y las navegaciones

Cloudflare no deja pasar al cliente HTTP de `sololatino.net` (403 por la
huella TLS), asÃ­ que el proveedor carga las pÃ¡ginas en un **WebView real** y
pide el HTML desde dentro de la pÃ¡gina con `fetch()`. El problema de ese
WebView es otro: el sitio tiene su propia comprobaciÃ³n y responde con una
pÃ¡gina propia â€”*"Navegador no compatible detectado"* y la insignia
*"App no autorizada"*â€” cuando el User-Agent y las Client Hints no cuadran.

**Lo que se comprobÃ³ en el moto g52** (Android 12, Chrome 158.0.8127.125,
WebView 158.0.8127.92), con el protocolo DevTools del navegador:

- **Chrome real** carga `/buscar?q=crimen` con 75 resultados.
- El sitio **acepta cualquier combinaciÃ³n** desde ese navegador: el
  user-agent del WebView (con `; wv` y `Version/4.0`), el de Chrome sin esas
  marcas, con Client Hints de Chrome, sin Client Hints, y con las cabeceras
  `Sec-CH-UA` escritas a mano. **El rechazo no es por el user-agent.**
- Doce peticiones seguidas con dos segundos de diferencia **no** fuerzan
  ningÃºn bloqueo en Chrome: tampoco es por el ritmo.
- La comprobaciÃ³n del sitio (`_slP` en `build/assets/app-*.js`) es para la
  cabecera `X-SL-Render` de la API del reproductor: devuelve
  `tampered_bridge` si `navigator.webdriver` estÃ¡ activo y `tampered_brand`
  si el `#main-header` no se ve. El plugin calcula esa firma en Kotlin
  (`SoloLatinoShield`), asÃ­ que no le afecta.

El bloqueo real en la app tenÃ­a otra causa, y eran **dos**:

1. Las pÃ¡ginas se pedÃ­an con `fetch()` desde dentro del WebView. Esas
   peticiones salen **sin las Client Hints** (el motor las descarta) y con
   `Sec-Fetch-Mode: cors` en vez de las de una navegaciÃ³n: Cloudflare las
   bloquea. Ahora **cada pÃ¡gina se pide como navegaciÃ³n** (`loadUrl` con el
   user-agent y las Client Hints) y se lee su DOM.
2. La espera por el **cupo de peticiones** estaba dentro del tiempo del
   navegador (30 s) y podÃ­a durar 90 s: la peticiÃ³n morÃ­a antes de tiempo y
   se informaba como *"Cloudflare ha bloqueado"* (el cliente HTTP de
   respaldo, que estÃ¡ bloqueado siempre, tapaba el error real). Ahora la
   espera estÃ¡ acotada a 45 s y el tiempo del navegador es de 90 s.

El WebView no trae `androidx.webkit` (la app de CloudStream no lo
incluye), asÃ­ que **`WebSettingsCompat.setUserAgentMetadata()` no estÃ¡
disponible**: las Client Hints no se pueden ajustar con la API oficial.
Como mucho se pueden **aÃ±adir cabeceras a la navegaciÃ³n** con
`loadUrl(url, headers)`; el resto de peticiones (las de `fetch()`) no
admiten cabeceras `Sec-*` porque el navegador las descarta.

Por eso desde la v69 el proveedor **prueba tres perfiles** de Client Hints y
va cambiando de uno a otro cada vez que el sitio lo rechaza:

| Perfil | QuÃ© se manda |
|---|---|
| `CHROME` | Lista completa de marcas de Chrome y de versiones completas, con la versiÃ³n real del WebView del dispositivo. |
| `NATIVE` | Nada: las Client Hints las pone el motor, que siempre son coherentes entre sÃ­, pero su lista de marcas no incluye la de Chrome. |
| `BASIC` | Solo `Sec-CH-UA`, `Sec-CH-UA-Mobile` y `Sec-CH-UA-Platform`. |

El nÃºmero de versiÃ³n ya no es fijo: sale de
`WebView.getCurrentWebViewPackage()`, para que el user-agent y las Client
Hints digan siempre lo mismo.

### Lo que estÃ¡ verificado y lo que no

**Verificado contra los sitios reales** (HTTP en vivo, sin cachÃ©):

- CatÃ¡logo, bÃºsqueda con **relevancia** y paginaciÃ³n.
- Lectura de la ficha: tÃ­tulo, aÃ±o, pÃ³ster, sinopsis, temporadas y episodios.
- Que el enlace resuelto devuelve **vÃ­deo reproducible**, no solo una URL con
  forma correcta: el master HLS tiene que traer variantes, la variante tiene
  que traer segmentos y el primer segmento tiene que entregar bytes de vÃ­deo.
- Que hay **fallback entre servidores**: si un CDN estÃ¡ caÃ­do, el tÃ­tulo sigue
  siendo bueno porque otro servidor entrega el vÃ­deo.

**No verificado (y por quÃ©):**

| Elemento | Motivo |
|---|---|
| CatÃ¡logo/bÃºsqueda/ficha de **SoloLatino** desde Node | Cloudflare bloquea al cliente HTTP (`403`). El proveedor usa un **WebView real** dentro de la app, que sÃ­ pasa. El reproductor EMBED69 y el HLS sÃ­ se verifican. |
| **HDFull** de punta a punta | El sitio es privado: hace falta usuario y contraseÃ±a. |
| **ok.ru** | Su CDN (`ok6-1.vkuser.net`, URLs firmadas) no contesta desde la red de pruebas. Se registra como *info*, no como fallo, porque el servidor no es del proveedor. |
| Algunos mirrors de **embed69** (`*.acek-cdn.com`) | Ocasionalmente inalcanzables. El verificador pasa al siguiente mirror. |
| ReproducciÃ³n **dentro de la app** de los proveedores que no son FlixLatam | La v68 **sÃ­** se ha verificado con ADB en un dispositivo real (moto g52): FlixLatam abre una pelÃ­cula y la reproduce. El resto de proveedores sigue sin comprobarse en el mÃ³vil. |

---

## 3. CÃ³mo estÃ¡ construido

```
.
â”œâ”€â”€ build.gradle.kts              # ConfiguraciÃ³n raÃ­z + mapa de verificadores
â”œâ”€â”€ settings.gradle.kts           # Incluye automÃ¡ticamente cada mÃ³dulo
â”œâ”€â”€ repo.json                     # Manifiesto del repositorio (URL para la app)
â”œâ”€â”€ publicar.ps1                  # Gate local â†’ commit â†’ push â†’ PR â†’ checks â†’ merge
â”œâ”€â”€ tools/
â”‚   â”œâ”€â”€ verify.mjs                # Suite funcional en vivo (11 proveedores)
â”‚   â”œâ”€â”€ changed-modules.mjs       # Selecciona mÃ³dulos/proveedores modificados
â”‚   â”œâ”€â”€ prepare-build.mjs         # Prepara .cs3 + manifiesto con hashes reales
â”‚   â”œâ”€â”€ pin-build.mjs             # Fija las URLs a un commit inmutable
â”‚   â”œâ”€â”€ validate-build.mjs        # Valida el conjunto publicable
â”‚   â”œâ”€â”€ validar-local.ps1         # Gate local: suite + compilaciÃ³n + hashes + tests
â”‚   â””â”€â”€ proteger-rama.ps1         # Exige PR y check validate en master/main
â”œâ”€â”€ shared/
â”‚   â”œâ”€â”€ src/main/kotlin/com/anonimo00/shared/
â”‚   â”‚   â”œâ”€â”€ Embed69.kt            # Reproductor EMBED69 + solver de Anubis
â”‚   â”‚   â”œâ”€â”€ Vimeos.kt             # Reproductor vimeos (P.A.C.K.E.R + pg_challenge)
â”‚   â”‚   â”œâ”€â”€ PackedPlayer.kt       # Reproductores con el HLS empaquetado (JS)
â”‚   â”‚   â”œâ”€â”€ FastApiProvider.kt    # Base para las APIs de WordPress FastAPI
â”‚   â”‚   â””â”€â”€ SearchHelper.kt       # BÃºsqueda con tÃ­tulos alternativos (TMDB + alias)
â”‚   â””â”€â”€ src/test/kotlin/.../ProviderTest.kt   # Test funcional compartido
â”œâ”€â”€ <13 mÃ³dulos de proveedor>/
â””â”€â”€ .github/workflows/
    â”œâ”€â”€ validate-pr.yml           # CI obligatorio de cada PR (check `validate`)
    â””â”€â”€ build.yml                 # Valida y publica en `builds` desde master/main
```

`shared/` se incrusta en cada `.cs3` con
`sourceSets["main"].java.srcDir("../shared/src/main/kotlin")`, asÃ­ que los
reproductores comunes no se duplican. El `ProviderTest.kt` de `shared/src/test`
se comparte igual: cada mÃ³dulo ejecuta la misma prueba funcional.

### Flujo de datos de un proveedor

1. **CatÃ¡logo / bÃºsqueda** â†’ HTML (o API) â†’ `SearchResponse`.
2. **Ficha** â†’ `MovieLoadResponse` / `TvSeriesLoadResponse` con poster, aÃ±o,
   sinopsis y lista de episodios.
3. **Enlaces** â†’ `loadLinks` devuelve `ExtractorLink`:
   - si el reproductor es conocido por CloudStream, se delega en `loadExtractor`;
   - si no, se resuelve a mano (`Vimeos`, `PackedPlayer`, API de vidara, nupload,
     hgcloud, ok.ru, megaplayâ€¦) y se entrega **el HLS ya resuelto** con su
     `Referer` y sus cabeceras.
4. **ReproducciÃ³n** â†’ la app reproduce el M3U8 con las cabeceras indicadas.

Regla de oro del proyecto: **un extractor puede "casar" con la URL y no
entregar ningÃºn enlace**. Por eso todos los `loadLinks` cuentan los enlaces
realmente entregados y, si son cero, tiran de la reserva (`PackedPlayer`).
Un mirror caÃ­do no puede invalidar al proveedor.

---

## 4. Referencia tÃ©cnica por familia de reproductor

Este es el conocimiento duro: lo que hay que saber para volver a arreglar
cada sitio cuando cambia.

### vimeos.net â€” `shared/Vimeos.kt`

- La playlist va **empaquetada con el packer de Dean Edwards** (base 36) y se
  desempaqueta con el `getAndUnpack` de CloudStream; de ahÃ­ salen el m3u8 y los
  subtÃ­tulos (`.vtt`).
- Formato actual: el reproductor publica un reto **`pg_challenge`** (`form#playback`)
  y luego una credencial en `XVSPlaybackGuard.create(...)`. El HLS **solo** se
  puede pedir con la cabecera **`X-XVS-Playback`**.
- El CDN **rechaza el user-agent mÃ³vil de Android** (403) aunque la credencial
  sea correcta: hay que usar un **UA de escritorio**
  (`Vimeos.DESKTOP_USER_AGENT`).
- En Gnula/Cinecalidad el reproductor puede venir envuelto en una pÃ¡gina
  `videoapp.zip`: hay que leer su `iframe[src]` primero.

### EMBED69 â€” `shared/Embed69.kt`

- `dataLink` en claro con los servidores por idioma; cada enlace va cifrado con
  **AES-256-CBC** y la clave es `SHA-256(LINK_CHALLENGE + LINK_SALT)`.
- `embed69.org` estÃ¡ protegido por **Anubis** (proof of work): `Embed69.kt`
  resuelve el reto, saca las cookies y descifra los enlaces.
- **No se traducen los dominios**: `morencius.com`, `dhtpre.com`, `hglink.to`
  son mirrors reales. Traducirlos a `vidhidepro.com`/`streamwish.to` entrega
  404. `fixHost` solo se usa para una lista corta de mirrors de streamwish que
  sÃ­ estÃ¡n caÃ­dos (`swdyu`, `cybervynx`, `dumbalag`).

> **El reproductor tiene dos formatos (corregido en la v70).** En unas
> pelÃ­culas los servidores van en el array `dataLink` cifrado; en otras (series y
> animes, como *Sword Art Online Progressive*) la pÃ¡gina **no trae `dataLink`**:
> publica una lista con un `<li>` por servidor:
>
> ```html
> <li data-url="https://doodstream.com/e/abc" data-lang="0">
>   <img ...><span>dood</span><p>Stream HD</p>
> </li>
> ```
>
> `data-lang="0"` es Latino y `data-lang="2"` Subtitulado; los `<li>` con
> `data-download="1"` son descargas (1fichier), no reproductores, y se
> descartan. Antes el plugin solo leÃ­a el primer formato, asÃ­ que esas
> pelÃ­culas terminaban con *"Enlaces no encontrados"* en la app aunque el
> reproductor tuviera servidores de sobra. El parseo vive ahora en
> `Embed69.parseServerList()`, una **funciÃ³n pura** probada en la JVM con una
> pÃ¡gina real capturada
> (`FlixLatamProvider/src/test/resources/embed69-list.html`), y el verificador
> de Node comprueba el formato en vivo contra el reproductor real.

### VidHide / mirrors rotados â€” `shared/PackedPlayer.kt`

CloudStream no tiene extractores para `morencius.com`, `vibuxer.com`,
`hglink.to`, `bysejikuar.com`â€¦ pero sus pÃ¡ginas siguen publicando la playlist
dentro de un bloque JavaScript comprimido con el packer de Dean Edwards.
`PackedPlayer` reproduce el algoritmo del `JsUnpacker` de CloudStream (radix 36
y mayor, tabla de sÃ­mbolos sustituida palabra a palabra), saca las claves
`hls2`/`hls3`/`hls4`, `file`, `player.src` y `wurl` y devuelve **todas** las
fuentes, no solo la primera.

Se usa como reserva en AnimeOnline, Latanime, VerGnula y VerPeliculasUltra, y
de forma directa en FlixLatam (donde el reproductor de embed69 es siempre de
esa familia).

El reproductor de FlixLatam resuelve con **`links.hls4 || links.hls3 ||
links.hls2`**, asÃ­ que `hls4` â€”que sirve el propio mirrorâ€” va primero y el CDN
externo (`*.acek-cdn.com`, que se cae a menudo) despuÃ©s. Cada mirror se
resuelve **aislado**: si uno falla, se sigue con los demÃ¡s, y si el JavaScript
no se puede leer se entrega **el enlace original** para que lo resuelvan los
extractores de CloudStream.

> **Punto ciego corregido (v68).** El verificador de Node usa su propio
> desempaquetador, asÃ­ que **no cubre el port Kotlin** que corre en la app. En
> la v67 ese port leÃ­a `groupValues[1]` de un regex cuyos grupos no capturan
> (`(?:`): en el mÃ³vil lanzaba `IndexOutOfBoundsException: No group 1` y el
> proveedor terminaba siempre con *"Enlaces no encontrados"*, mientras la suite
> daba verde. Por eso el parseo vive ahora en `PackedPlayer.sources()`, una
> **funciÃ³n pura** que se prueba en la JVM con una pÃ¡gina real capturada
> (`FlixLatamProvider/src/test/resources/morencius-player.html`).

Detalles del formato:

- `hls2` es un `.m3u8` normal (CDN externo, con token de ~36 h).
- `hls3`/`hls4` suelen ser un `master.txt`: **es el manifest HLS renombrado**
  (responde `application/vnd.apple.mpegurl` con `#EXTM3U`). Por eso se acepta
  como playlist cuando la clave es `hls*`, y las `.m3u8` van primero en la
  lista (el reproductor las reconoce sin depender del content-type).
- El JavaScript publica ademÃ¡s ficheros `.txt` de informe y `.mp4`: no se
  ofrecen.


### Vidara â€” `vidara.to` / `vidaraa.cc`

- La pÃ¡gina publica un espejo en la variable `MIRROR`; la API se llama en ese
  espejo, porque el dominio principal empieza a responder **429**.
- API: `POST <origen>/api/stream` con
  `{"filecode":"<code>","device":"web","codecs":[]}` â†’ devuelve `streaming_url`.
- El verificador y los proveedores **reintentan con espera creciente** cuando
  la API devuelve 429 y **cachean** las playlists ya resueltas.

### hgcloud.to (rotador de dominio)

`main.js` salta a uno de los dominios principales (`audinifer.com`,
`hanerix.com`, `vibuxer.com`); en el dominio bueno ya viene la playlist
empaquetada (`links.hls4`). Se resuelve con `resolveHgCloud` y, si falla, con
`PackedPlayer`.

### nupload.my (PelisPlusHD)

El dominio real tiene **una sola "u"**. `resolveNupload`/`unwrapNupload`
desempaquetan la respuesta y hay que mandar `Origin: https://nupload.my` y la
clave de sesiÃ³n al pedir los segmentos.

### ok.ru (VerPeliculasUltra)

Las fuentes vienen en `data-options`. Se replica el extractor upstream
(`OdnoklassnikiExtractor`): cabeceras concretas y como mucho 3 calidades. Su
CDN (`ok6-1.vkuser.net`) usa URLs firmadas que desde algunas redes no
responden; el verificador lo detecta, lo anota y salta al siguiente servidor.

### StreamWish, MixDrop, Mp4Upload, Hexload, Uqload

Se replican los extractores upstream de CloudStream: `links.hls2` para
StreamWish, `wurl` para MixDrop, `player.src` para Mp4Upload, `POST /download`
para Hexload. Cuando el hoster solo publica MP4, se acepta **medio directo**
comprobado con `Range` y su cookie de sesiÃ³n (no se puede exigir HLS).

### FastAPI de WordPress (Gnula, Cinecalidad)

`/wp-api/v1/listing/{tipo}`, `/search`, `/single/{tipo}`,
`/single/episodes/list` y `/player`. Ojo: el tramo `/listing/{x}` no filtra
nada, el filtro real es el parÃ¡metro `postType`, asÃ­ que hay que enviar los
dos.

### DooPlay + film (AnimeOnline)

- **`www.veranime.ninja` (DooPlay, fuente primaria)** â€” responde sin reto de
  Cloudflare y trae el mismo catÃ¡logo en espaÃ±ol. Tarjetas `article.item` y
  `article.w_item_a`, bÃºsqueda por la **API REST**
  (`/wp-json/wp/v2/{tvshows,movies}?search=â€¦`), episodios en
  `#seasons ul.episodios li` (`.numerando` = "temporada - episodio") y
  reproductores en `#playeroptionsul li[data-post][data-nume]`. Esos `li` se
  resuelven con un `POST /wp-admin/admin-ajax.php?action=doo_player_ajax`, que
  devuelve un iframe de **darkanimes.com**: su pÃ¡gina trae
  `<script id="msp-data">` con la clave `pk` y los servidores en `url` =
  **base64 xor** con `pk`.
- Los hosts antiguos (`ver2.animeonline.ninja`, `animeonline.one`,
  `animeonline.ninja`, `ww3`, `ww4`) ya **no existen** (NXDOMAIN).
- **Plantilla film** (9anime.qpon): `.flw-item`, `.server-item a.btn[data-hash]`
  (base64) â†’ url interna `/stream/<id>/sub` â†’ iframe de **megaplay.buzz**, que
  exige el `Referer` del sitio que lo embebe y devuelve `tracks` (subtÃ­tulos
  `.vtt`) y `enc`, un payload **AES-256-CBC** con la clave/iv fijos de su
  javascript que contiene el `master.m3u8`.

### Others

- **Latanime**: `a.play-video[data-player]` en base64 (sin cifrar) â†’ hosters
  (hexload, mixdrop, mp4upload, savefiles, mega, voe).
- **SeriesLan**: `/api/rest/v1/episodes` â†’ `player.serieslan.live` â†’ vimeos con
  JWT; en la ficha, `div.Video iframe[src]` es la URL del reproductor.
- **FlixCorn**: `/external/<id>` **solo responde JSON si se pide como AJAX**;
  el servidor sale de `div.cap-server-row` â†’ `a.cap-btn--direct[href^=/external/]`.
- **VerGnula**: `a.gn-srv[href]` â†’ pÃ¡gina intermedia â†’ `div.Video iframe[src]`;
  la bÃºsqueda usa el endpoint de sugerencias `/wp-json/gnula/v1/suggest?q=`.
- **VerPeliculasUltra**: `div.play-btn-cont[data-src]` (hgcloud, ok.ru, powvideo).
- **SoloLatino**: **WebView real** (el sitio cierra el cliente HTTP). El
  `User-Agent` y los *Client Hints* deben **coherentes entre sÃ­**: se declara
  Chrome en ambos (`Sec-CH-UA: "Google Chrome"`). Antes se declaraba Brave en
  los Client Hints y el sitio respondÃ­a *"App no autorizada"*.
- **HDFull**: login con usuario/contraseÃ±a â†’ cookie `PHPSESSID` guardada en
  preferencias y reutilizada; tabla de servidores y cifrado `ad`.

---

## 5. VerificaciÃ³n

### `tools/verify.mjs`

Reproduce la lÃ³gica de los proveedores Kotlin (mismos selectores) contra los
sitios reales. Por proveedor comprueba:

1. que el catÃ¡logo devuelve contenido,
2. que el buscador devuelve resultados **relevantes** para la consulta,
3. que la pÃ¡gina 2 del buscador trae resultados distintos (paginaciÃ³n),
4. que la ficha se lee bien (tÃ­tulo, aÃ±o, pÃ³ster, episodios),
5. que los enlaces resueltos devuelven **vÃ­deo reproducible**:
   - **HLS**: el master debe traer variantes o una pista multimedia; se baja la
     variante, se exige que traiga segmentos y el primer segmento debe entregar
     bytes que no sean HTML (esto Ãºltimo evitÃ³ falsos positivos),
   - **MP4 directo** (hexload, mixdrop, mp4upload): medio directo con `Range`,
     comprobando tipo de contenido y tamaÃ±o mÃ­nimo.

El verificador **no se queda con el primer servidor que responde**: prueba
todos los mirrors y extractores de cada pelÃ­cula (nupload, hgcloud, vidara,
embed69, ok.ru, streamwish, hosters de multiserverâ€¦) y da el tÃ­tulo por bueno
cuando alguno entrega vÃ­deo reproducible. Es el mismo criterio que usa la app.

```bash
node tools/verify.mjs              # todos
node tools/verify.mjs gnula        # solo uno
node tools/verify.mjs flixlatam animeonline
```

Detalles de red que evitan falsos negativos:

- `fetch` siempre con `AbortSignal.timeout(20000)` (la seÃ±al sigue viva
  durante la lectura del cuerpo).
- Reintentos: 2 por peticiÃ³n, 3 dentro de `checkPlaylist` cuando procede.
- Hosts que no contestan se memorizan (`unreachableHosts`) y el CDN de ok.ru
  tiene un aviso propio (`okRuCdnBlocked`): no se vuelve a esperar lo mismo en
  cada pelÃ­cula del catÃ¡logo.
- El tiempo de espera total de una comprobaciÃ³n es de 10 minutos
  (`ProviderTest.kt`).

### Red bloqueada: `SKIP` no es `FAIL`

El runner de GitHub Actions y algunas redes domÃ©sticas **no llegan** a ciertos
sitios: Cloudflare responde con el reto gestionado o con *"you have been
blocked"*, algunos CDN cortan la conexiÃ³n y otros no contestan nunca. Eso no
significa que el proveedor estÃ© roto: significa que **desde aquÃ­ no se puede
comprobar**.

El verificador distingue los dos casos:

| SituaciÃ³n | Resultado |
|---|---|
| El sitio entrega el catÃ¡logo con contenido | se comprueba todo |
| El catÃ¡logo viene bloqueado (403/429/503, reto de Cloudflare, cuerpo vacÃ­o, conexiÃ³n rechazada, timeout) | **SKIP** del proveedor con el motivo: *Â«el sitio no es accesible desde esta redÂ»* |
| El catÃ¡logo llega normal pero **sin tarjetas** | **FAIL**: eso sÃ­ es un fallo del sitio o del selector |

Reglas para que el gate siga valiendo:

- Cada proveedor se omite **por separado**: un sitio caÃ­do no oculta a los
  demÃ¡s.
- Si en la suite completa se omiten **mÃ¡s de un tercio** de los proveedores, el
  verificador **falla**: una red que no llega a casi nada no puede validar una
  publicaciÃ³n.
- En CI, cada omisiÃ³n sale como `::warning::` en el log.
- El log de un test fallido imprime **toda la salida del verificador**, para
  que se vea quÃ© comprobaciÃ³n fallÃ³ y no solo el cÃ³digo de salida.

> El runner de GitHub **no puede** comprobar `flixcorn.net`: Cloudflare le
> bloquea la IP. Desde la red de trabajo sÃ­ se comprueba (24 tarjetas, HLS
> 1920Ã—1080). El CI lo marca como omitido, no como roto.

### `ProviderTest.kt`

Cada mÃ³dulo ejecuta el mismo test JVM: lanza `node tools/verify.mjs <puerto>`
con el proveedor del mÃ³dulo y **falla la compilaciÃ³n** si el verificador
devuelve cÃ³digo distinto de cero. Mapeo en `build.gradle.kts`
(`verifierByModule`): 11 de los 14 mÃ³dulos tienen verificador; HDFull
(requiere cuenta), DlnaCaster y TimeFix (utilidades) no.

### `PackedPlayerTest.kt` â€” el port Kotlin, no solo el de Node

El verificador de Node **no ejecuta el cÃ³digo Kotlin que corre en la app**:
tiene su propio desempaquetador. Por eso, cuando el port Kotlin se rompe, la
suite puede estar en verde y la app sin enlaces (pasÃ³ con la v67).

`FlixLatamProvider/src/test/kotlin/.../PackedPlayerTest.kt` cierra ese hueco:
prueba `PackedPlayer.sources()` con una pÃ¡gina real capturada del reproductor
de VidHide y comprueba que:

1. el JavaScript empaquetado se desempaqueta y trae las claves del player;
2. se extrae la playlist `.m3u8` **sin excepciones**;
3. una pÃ¡gina sin packer (el reproductor nuevo, en formato SPA) no lanza nada.

Comprobado en local: reintroduciendo el bug, la prueba 2 falla con
`IndexOutOfBoundsException`. El CI ejecuta estas pruebas porque
`tools/changed-modules.mjs` trata cualquier cambio en `shared/` como un cambio
que puede afectar a todos los proveedores.

### `Embed69ListTest.kt` â€” el segundo formato del reproductor

El reproductor de EMBED69 publica los servidores de dos maneras (array
`dataLink` cifrado o lista `<li data-url>`). El verificador de Node usa su
propio parser, asÃ­ que el formato nuevo se cubre con una prueba del port
Kotlin: `FlixLatamProvider/src/test/kotlin/.../Embed69ListTest.kt` lee
`Embed69.parseServerList()` con un fragmento real del reproductor
(`embed69-list.html`) y comprueba que:

1. se leen los cuatro reproductores que publica la pÃ¡gina;
2. las descargas directas (`1fichier`) se descartan;
3. se distingue el idioma de cada servidor (LAT y SUB);
4. el referer que se entrega es el del reproductor;
5. una pÃ¡gina sin servidores no lanza nada.

### Red de seguridad del CI

- `validate-pr.yml` (obligatorio en cada PR): tests Gradle de los mÃ³dulos
  modificados â†’ suite funcional completa â†’ compilaciÃ³n â†’ manifiesto y hashes.
  Los pasos de red tienen reintentos (suite: 3 intentos; Gradle: 5 intentos).
- `build.yml` (tras el merge): repite todo y ademÃ¡s **publica** en `builds`.

---

## 6. PublicaciÃ³n

```powershell
winget install --id GitHub.cli -e   # una sola vez
gh auth login

.\publicar.ps1 -Mensaje "fix(proveedores): corregir reproductor de PelisPlusHD"
```

`publicar.ps1` hace todo el recorrido y **no se salta ningÃºn control**:

1. `tools/validar-local.ps1`:
   `node --check` de los scripts â†’ suite funcional completa â†’ `gradlew clean make
   makePluginsJson` â†’ `prepare-build.mjs` â†’ `validate-build.mjs` â†’
   `ProviderTest` de los 14 mÃ³dulos â†’ `git diff --check`.
   **Si algo falla, no se crea commit, no se sube nada.**
2. Commit con mensaje convencional en espaÃ±ol (`tools/commit-message.mjs` lo
   deriva de los archivos modificados si no se pasa `-Mensaje`).
3. Push a una rama `automation/...`. **Nunca hay push directo a `master`.**
4. Abre el PR (o reutiliza el abierto) y **espera al check `validate`** emitido
   por GitHub Actions (`app_id=15368`). No hay *bootstrap* del check.
5. `tools/proteger-rama.ps1` aplica la protecciÃ³n de `master` **antes** de
   fusionar: exige PR, exige el check `validate`, prohÃ­be force-push, borrados y
   push directos.
6. Fusiona el PR (`--squash`), espera el `build.yml` y sincroniza `master`.

### QuÃ© publica `build.yml`

1. Calcula la **versiÃ³n**: `max(nÂº de ejecuciÃ³n, versiÃ³n publicada + 1)`. La
   versiÃ³n nunca retrocede, aunque la publicaciÃ³n anterior se hiciera a mano y
   el contador del workflow quedara desincronizado (`tools/next-version.mjs`).
   El nÃºmero llega a Gradle por `PLUGIN_VERSION` (las variables `GITHUB_*` son
   reservadas y no se pueden sobreescribir de forma fiable).
2. Compila con esa versiÃ³n comÃºn (asÃ­ la app detecta la actualizaciÃ³n sin
   tocar ningÃºn `version` a mano).
3. `prepare-build.mjs` recalcula `fileHash` (SHA-256) y `fileSize` **desde los
   bytes finales**.
4. `validate-build.mjs` comprueba que el conjunto de `.cs3` coincide
   exactamente con el manifiesto, que los hashes y tamaÃ±os son correctos, que
   las URL identifican los bytes de forma segura y que `repo.json` es vÃ¡lido.
5. Se sube un **primer commit** a `builds` solo con los `.cs3` y un **segundo**
   con `plugins.json`/`repo.json` apuntando a ese commit
   (`tools/pin-build.mjs`). Las URL quedan **inmutables**:
   `raw.githubusercontent.com/â€¦/<sha-de-40>/<Plugin>.cs3`.
6. Al final se **comprueba por HTTP** que cada URL pÃºblica devuelve
   exactamente el SHA-256 y el tamaÃ±o del manifiesto.

Motivo de las URL inmutables: si el manifiesto se cachea y los `.cs3` no (o al
revÃ©s), CloudStream acaba con *"Extension hash mismatch"* y falla la
instalaciÃ³n de todas las extensiones a la vez.

---

## 7. Problemas conocidos y bloqueos

| # | Tema | Estado | QuÃ© hacer |
|---|---|---|---|
| 1 | **SoloLatino** bloquea las peticiones hechas con `fetch()` desde el WebView | Corregido (v70) | El sitio **no** rechaza por el user-agent ni por las Client Hints (comprobado con el protocolo DevTools en el mÃ³vil: acepta cualquier combinaciÃ³n). Lo que bloqueaba Cloudflare eran las peticiones de `fetch()`, que salen sin las Client Hints; ahora cada pÃ¡gina se pide como navegaciÃ³n. AdemÃ¡s la espera por el cupo de peticiones ya no se come el tiempo del navegador (90 s) y el error que se informa es el real. |
| 2 | Cloudflare bloquea el cliente HTTP de **SoloLatino** | Workaround | El proveedor usa WebView real; el verificador omite catÃ¡logo/bÃºsqueda/ficha de ese sitio. |
| 3 | **HDFull** sin credenciales | Bloqueado | La validaciÃ³n de vÃ­deo real necesita usuario y contraseÃ±a. |
| 4 | CDN de **ok.ru** no contesta desde la red de pruebas | Informativo | Se anota y se pasa al siguiente servidor; no invalida al proveedor. |
| 5 | Mirrors de **embed69** (`*.acek-cdn.com`) a veces fuera de servicio | Workaround | Fallback al siguiente mirror; en la app se ofrecen todas las fuentes. |
| 6 | API de **vidara** devuelve 429 | Resuelto | Reintentos con espera creciente + cachÃ© de playlists. |
| 7 | VerificaciÃ³n **en dispositivo** | Hecho (v68) | Comprobado con ADB en un **moto g52** con **CloudStream 4.9.1**: asÃ­ se localizÃ³ el bug del port Kotlin (`No group 1`) que la suite de Node no veÃ­a. Con la v68 ya instalada, FlixLatam resuelve el HLS y **la pelÃ­cula se reproduce** en el mÃ³vil. |
| 8 | **HLS directo** en hosters que solo dan MP4 | Documentado | Se acepta medio directo con `Range`; no se puede exigir HLS ahÃ­. |
| 9 | Cloudflare bloquea la IP del **runner de GitHub** (`flixcorn.net` entre otros) | Workaround | El verificador omite el proveedor con el motivo; si se omite mÃ¡s de un tercio de los proveedores, la suite falla. |
| 10 | **EMBED69** publica los servidores en dos formatos distintos | Resuelto (v70) | Con el array `dataLink` cifrado y con una lista `<li data-url>`. El plugin solo leÃ­a el primero: las pelÃ­culas y series del segundo formato terminaban con *"Enlaces no encontrados"*. Ahora se leen los dos (`Embed69.parseServerList()`), con prueba JVM y comprobaciÃ³n en vivo en el verificador. |

---

## 8. QuÃ© falta y quÃ© sigue

### Pendiente inmediato

1. **Probar el resto de proveedores en el dispositivo real**: la v68 ya estÃ¡
   instalada (las 14 extensiones cargan `version=68`) y **FlixLatam reproduce**:
   la pelÃ­cula *"El dÃ­a del crimen"* se abre y el vÃ­deo avanza. Queda repetir la
   comprobaciÃ³n (catÃ¡logo, bÃºsqueda, ficha y reproducciÃ³n) con los otros
   proveedores, revisando `logcat` en busca de `ApiError`,
   `DigestException`, `Mismatched digest` o `No se obtuvo ningun enlace`.
2. **Comprobar SoloLatino en el mÃ³vil**: la v70 pide las pÃ¡ginas como
   navegaciÃ³n (no con `fetch()`) y espera al cupo de peticiones sin que se
   agote el tiempo del navegador. Falta ver la bÃºsqueda y la reproducciÃ³n en
   el dispositivo.
3. **Validar HDFull** con credenciales de prueba.

### Backlog tÃ©cnico

- Convertir la reproducciÃ³n de **Latanime** a HLS cuando el hoster lo ofrezca
  (hoy se sirve MP4 directo, que funciona).
- AÃ±adir **mÃºltiples mirrors de vidara** como lista configurable, no fija en el
  cÃ³digo.
- Revisar periÃ³dicamente los extractores upstream de CloudStream (Voe,
  StreamWish, MixDrop, Mp4Upload, Hexload, Uqload, VidHidePro, Vidara,
  OkRu) para que `PackedPlayer` siga siendo solo la **reserva**.
- Considerar una cachÃ© local de `SmartSearch` (TMDB) para no repetir llamadas
  en cada bÃºsqueda.
- Posible proveedor nuevo: revisar los sitios descartados de la tabla de la
  secciÃ³n 9 por si han cambiado de motor.

### Sitios ya revisados (no aÃ±adir sin comprobar)

| Sitio | Estado |
|---|---|
| `pelisplushd.mx` | Hecho: el sitio real es `pelisplushd1.ws` |
| `wnv5.gnula.cc` | Hecho: el sitio real es `gnula.la`; el `.cc` estÃ¡ bloqueado por Cloudflare |
| `ww4.animeonline.ninja` | Hecho: el sitio real es `www.veranime.ninja`; el `.ninja` viejo no resuelve |
| `hdfull.to` | Hecho como `HdfullProvider`: el dominio real es `hdfull.org` |
| `hackstore2.com` | Descartado: es un sitio de descargas, sin reproductor |
| `cinemultimediaflix.com` | Descartado: solo enlaces de descarga (GoFile, MediaFire, Drive), sin m3u8 |
| `animejara.com` | Descartado: todo el sitio y su CDN `hj.animejara.com` estÃ¡n detrÃ¡s del reto de Cloudflare |

---

## 9. Reglas del proyecto

Estas reglas son **invariables**. Si hay que romper alguna, se cambia aquÃ­
primero y se explica en el commit.

1. **Nada llega a `master` sin pasar el gate local, el CI y los checks.**
   `publicar.ps1` es la Ãºnica puerta: valida, publica la rama, abre el PR,
   espera el check `validate`, protege la rama y fusiona.
2. **Nunca push directo a `master`.** Todo cambio sale por PR.
3. **La rama principal se protege antes de fusionar** y exige el check
   `validate` emitido por GitHub Actions (`app_id=15368`), ademÃ¡s de PR.
4. **El versionado es global y automÃ¡tico** (`GITHUB_RUN_NUMBER`). No se edita
   `version` a mano ni se suben `.cs3` a mano.
5. **El manifiesto se genera desde los bytes finales**: `fileHash`, `fileSize` y
   URL se calculan despuÃ©s de compilar, nunca se editan a mano.
6. **Los `.cs3` se publican con URL inmutable** a un commit de `builds`.
7. **Un fallo de red no es un fallo del proveedor**: el verificador y la app
   prueban todos los servidores disponibles.
8. **Los cambios locales no se publican**: `cs-player.png`,
   `tools/emulator.ps1` y los ficheros de pruebas locales estÃ¡n en
   `.gitignore`. Los cambios de `TimeFixPlugin` se conservan.
9. **Mensajes de commit convencionales en espaÃ±ol**:
   `fix(proveedores): â€¦`, `feat(proveedores): â€¦`, `chore(ci): â€¦`,
   `docs: â€¦`. El cuerpo explica el *porquÃ©*.
10. **El verificador es la especificaciÃ³n**: si un proveedor cambia, se
    actualiza `tools/verify.mjs` en el mismo commit, para que CI detecte la
    regresiÃ³n.
11. **No se usa emulador para la verificaciÃ³n** (decisiÃ³n del propietario): la
    comprobaciÃ³n en dispositivo se hace manualmente sobre la versiÃ³n publicada.

---

## 10. Detalles de compatibilidad con CloudStream

- **BÃºsqueda paginada** (`search(query, page)`): la app la usa para el botÃ³n
  "expandir" de la vista de bÃºsqueda. Implementada en los sitios que paginan
  (sololatino, pelisplushd, gnula, cinecalidad, serieslan, ver.gnula.one,
  verpeliculasultra).
- **BÃºsqueda rÃ¡pida** (`hasQuickSearch` + `quickSearch`): activa el panel de
  bÃºsqueda rÃ¡pida de CloudStream.
- **BÃºsqueda con tÃ­tulos alternativos** (`shared/SearchHelper.kt`): los sitios
  latinos guardan el tÃ­tulo local y el original por separado, y casi ningÃºn
  buscador indexa los dos (en gnula, *"finding nemo"* da 0 resultados aunque
  *"Buscando a Nemo"* estÃ¡ en el catÃ¡logo). `smartSearch`:
  1. normaliza acentos, puntuaciÃ³n y artÃ­culos para comparar,
  2. prueba variantes de la consulta si la bÃºsqueda directa es pobre,
  3. consulta TMDB (con la key pÃºblica que ya distribuye CloudStream) para
     obtener el tÃ­tulo en espaÃ±ol y el original, y busca tambiÃ©n por ellos,
  4. recuerda los alias vistos durante la sesiÃ³n (incluido el `original_title`
     de la API de gnula/cinecalidad),
  5. fusiona, quita duplicados y ordena por relevancia.
  `quickSearch` usa una versiÃ³n ligera (sin TMDB) porque la app la llama
  mientras se escribe.
- **Iconos verificados**: todos los `iconUrl` devuelven imagen.

---

## 11. HDFull: usuario y contraseÃ±a

`HdfullProvider` es el Ãºnico que necesita cuenta (el sitio es privado). Tras
instalarlo, abre los **ajustes de la extensiÃ³n** (el icono de tuerca que
CloudStream muestra junto al proveedor) y escribe el **usuario** y la
**contraseÃ±a** de hdfull. La extensiÃ³n inicia sesiÃ³n, guarda la cookie
`PHPSESSID` en las preferencias y la reutiliza; si caduca, vuelve a entrar con
las credenciales guardadas. Sin credenciales, el proveedor muestra el mismo
diÃ¡logo al buscar o abrir el catÃ¡logo.

---

## 12. Compilar localmente

Requiere JDK 17 y el SDK de Android (compila con `compileSdk 35`).

```powershell
# control de calidad completo (lo que bloquea la publicaciÃ³n)
.\tools\validar-local.ps1

# solo compilar
.\gradlew.bat make makePluginsJson
```

```sh
./gradlew make makePluginsJson   # Linux / macOS
```

La salida queda en `<MÃ³dulo>/build/<MÃ³dulo>.cs3` y `build/plugins.json`.

---

## 13. Nota final

La versiÃ³n ya no se edita a mano: `build.gradle.kts` la toma de
`GITHUB_RUN_NUMBER`, asÃ­ que cada publicaciÃ³n de `build.yml` genera un nÃºmero
nuevo para todos los mÃ³dulos y la app detecta la actualizaciÃ³n. El workflow
independiente de validaciÃ³n de PR no consume ese contador.


<!-- CI trigger: 12/16/2026 15:02:56 -->
