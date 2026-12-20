# Investigación: Reproductor pelisserieshoy.com

## Resumen

El reproductor `player.pelisserieshoy.com` solo funciona dentro de un `<iframe>` embebido en `sololatino.net`. No puede cargarse como navegación directa (302 a `google.com`) ni desde un cliente HTTP scriptado (OkHttp/curl → 403 Cloudflare).

**El camino `resolvePlayerHttp` (OkHttp) NO puede funcionar** porque:
1. `sololatino.net` devuelve 403 Cloudflare challenge a clientes scriptados (requiere JS real).
2. `player.pelisserieshoy.com` devuelve 403 directo a clientes scriptados.
3. El reproductor requiere sesión de `sololatino.net` para servir el stream final (`a=2`).

## Comportamiento del servidor (evidencia por comando)

### `sololatino.net` desde curl
```
HTTP/1.1 403 Forbidden
Server: cloudflare
```
Cuerpo: "Just a moment… Enable JavaScript and cookies to continue" (challenge de Cloudflare, 5479 bytes).

### `player.pelisserieshoy.com` desde curl
```
HTTP/1.1 403 Forbidden
Server: cloudflare
```
403 directo sin importar `X-Requested-With` (probado con `com.lagradost.cloudstream3`, `XMLHttpRequest`, y ausente).

### `player.pelisserieshoy.com` desde navegador integrado (navegación directa)
Redirige a `google.com` (302). El reproductor verifica `window.self !== window.top`.

### `player.pelisserieshoy.com` desde navegador (iframe dentro de sololatino.net)
**200**, HTML real (~169-170 KB). Carga correctamente dentro del iframe.

## Tokens extraídos desde el frame del reproductor (evidencia real)

Desde JavaScript dentro del iframe del reproductor se pueden extraer:
- `_t`: token de sesión (`_t = '...'`)
- `_qc`: ID del contenido (`_qc = "tt1637727-1x01"`)
- `_qk`: array de 4 shards (`_qk = ["...","...","...","..."]`)
- `rt = shards[1] + shards[3] + shards[0] + shards[2]`
- `tk = FNV1a_hex(rt + "|clk|" + _qc)` (FNV-1a 32-bit)
- `ao = window.location.ancestorOrigins[0]` → `"https://sololatino.net"`

## Flujo `POST /s.php` (evidencia real ejecutada desde el frame del reproductor)

Cabeceras requeridas:
- `Content-Type: application/x-www-form-urlencoded;charset=UTF-8`
- `X-Requested-With: XMLHttpRequest`
- `Origin: https://player.pelisserieshoy.com`
- `Referer: <url del reproductor>`
- `Sec-Fetch-Dest: empty`
- `Sec-Fetch-Mode: cors`
- `Sec-Fetch-Site: same-origin`
- `credentials: include`

Cuerpo (`application/x-www-form-urlencoded`):
- `tok` = `_t`
- `rt` = token firmado recompuesto
- `tk` = FNV-1a(rt + "|clk|" + _qc)
- `ao` = ancestor origin de sololatino.net

### Pasos y resultados (ejecutados desde el frame del reproductor)

| Paso | Parámetros | Resultado |
|------|-----------|-----------|
| 1 | `a=click&ts=1` | `{"ok":true}` (200) ✅ |
| 2 | `a=1` | `{"langs_s": {"LAT": [[label, id], ...]}}` (200) ✅ |
| 3 | `a=click&v=<id>&ts=1` | `{"ok":true}` (200) ✅ |
| 4 | `a=2&v=<id>` | `{"type":"error","msg":"Para ver este contenido gratis visita sololatino.net` (200) ❌ |

## Problema detectado: `a=2` requiere sesión de sololatino.net

El paso 4 (`a=2`) **siempre falla** con el mensaje `"Para ver este contenido gratis visita sololatino.net"`, incluso con:
- Token `et` fresco (recargado el episodio inmediatamente antes).
- Cabeceras correctas (`Referer`, `Origin`, `X-Requested-With`, `Sec-Fetch-*`).
- Tokens `rt` y `tk` calculados correctamente (FNV-1a).
- `Referer` de sololatino.net en lugar del reproductor.
- `Origin` de sololatino.net en lugar del reproductor.

Esto indica que el servidor del reproductor verifica una **sesión/cookie de `sololatino.net`** antes de servir el stream final. Desde un iframe de origen cruzado (`player.pelisserieshoy.com` dentro de `sololatino.net`), las cookies de `sololatino.net` no están disponibles.

## Conclusión técnica

El reproductor de `pelisserieshoy` **debe resolverse desde el WebView real** de la app CloudStream, no desde OkHttp. El WebView puede:
1. Cargar `sololatino.net` (resuelve Cloudflare challenge con JS real).
2. Establecer cookies de sesión de `sololatino.net`.
3. Cargar el reproductor dentro de un `<iframe>`.
4. Ejecutar JavaScript dentro del contexto del reproductor para llamar a `/s.php`.

Para que `a=2` funcione, el WebView necesita compartir cookies de `sololatino.net` con el reproductor. Esto puede requerir:
- `CookieManager.setAcceptThirdPartyCookies(true)` en el WebView.
- O que el reproductor pueda leer cookies de `sololatino.net` mediante algún mecanismo compartido.

## Archivos de evidencia

- `C:\Users\H o m e\AppData\Local\Temp\opencode\player-real.html` — HTML real del reproductor (153,727 bytes) obtenido desde CDP/Brave.
- `C:\Users\H o m e\AppData\Local\Temp\opencode\sololatino-challenge.html` — Challenge de Cloudflare de sololatino.net (5479 bytes) obtenido desde curl.

## Próximos pasos

1. Modificar `SoloLatinoPlayer.kt` para que `pelisserieshoy` use `resolvePlayerWeb` (WebView) en lugar de `resolvePlayerHttp` (OkHttp).
2. Implementar ejecución de JavaScript dentro del iframe del reproductor para llamar a `/s.php`.
3. Probar en el dispositivo del usuario y ajustar según resultados.
