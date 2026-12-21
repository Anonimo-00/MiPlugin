# DlnaCasterPlugin — emisor DLNA

Transmite a televisores DLNA/UPnP de la red local lo que se está reproduciendo
en CloudStream (enlaces de internet o descargas del móvil), con
**sincronización bidireccional** entre el celular y la TV, indicador de
conexión y integración con el "continuar viendo" de CloudStream.

> Diagnóstico y pruebas hechos el 2026-12-21 contra un Samsung Tizen real
> (AllShare 1.0 / DMR-1.50) y un Moto G52 con CloudStream. Este documento no
> contiene IPs ni datos del dispositivo de nadie.

---

## 1. Arquitectura

| Módulo | Responsabilidad |
|---|---|
| `ssdp/SsdpDiscovery` | Descubrimiento por M-SEARCH (multicast + broadcast + unicast dirigido) |
| `upnp/UpnpDescriptor` | Lee el descriptor XML del TV (nombre, `controlURL` de AVTransport); sondeo por IP con puertos/rutas típicas de Samsung |
| `upnp/UpnpDevice` | Modelo del dispositivo encontrado |
| `soap/AvTransportClient` | Órdenes SOAP de reproducción: `SetAVTransportURI`, `Play`, `Pause`, `Stop`, `Seek`, y lecturas `GetTransportInfo`/`GetPositionInfo` |
| `soap/RenderingControlClient` | Volumen y silencio de la TV (`GetVolume`/`SetVolume`/`GetMute`/`SetMute`) |
| `http/LocalHttpServer` | Servidor HTTP propio (sin dependencias) que publica las descargas con soporte de `Range` (206) y cabeceras DLNA |
| `http/HttpRange` | Análisis de la cabecera `Range` |
| `sync/SyncController` | Sincronización celular↔TV (sondeo, espejo, anti-bucles) |
| `player/PlayerBridge` | Puente por reflexión con el reproductor de CloudStream (fuente actual, ExoPlayer, fragment) |
| `player/ResumeBridge` | Puente con `DataStoreHelper` de CloudStream: "continuar viendo" y "reproducido" |
| `media/…` | `LocalMedia` (lectura SAF/MediaStore sin permisos), `DownloadLibrary` (descargas), `PlaybackSource` (red vs local) |
| `ui/DlnaUi` | Botón, selector de dispositivo, dialog de control, indicador, sesiones |

## 2. Flujo de un cast (secuencia verificada)

```
Stop → SetAVTransportURI VACÍO (reset) → SetAVTransportURI SIN metadatos
     → sondear GetTransportInfo hasta STOPPED (tope 8 s)
     → Play → recuperaciones (701/705/402) → último recurso: reset+recarga+Play
```

Por qué cada paso (verificado con Samsung real):

1. **Reset con URI vacía primero**: un cast fallido previo deja el transporte
   de Samsung en un estado roto del que **todo** responde `402 Invalid Args`
   (hasta `GetTransportInfo`, que es de solo lectura). Solo un
   `SetAVTransportURI` con `<CurrentURI></CurrentURI>` lo limpia.
2. **Sin metadatos DIDL en Samsung**: el AllShare contesta `HTTP 500` al
   `SetAVTransportURI` con DIDL-Lite, y ese 500 es justo lo que corrompe el
   estado. Otros fabricantes sí los aceptan (se mantienen con recuperación).
3. **Sondear antes del `Play`**: la TV valida la URL con HEAD/GET contra el
   servidor del móvil; pedir Play en cuanto responde el Set provoca 402.
   Se sondea `GetTransportInfo` hasta `STOPPED` (en vez de una espera fija).
4. **User-Agent**: el AllShare de Samsung filtra por UA; con uno desconocido
   responde 500 a todo y ni siquiera muestra el aviso de "permitir conexión".
   Se usa `Samsung UPnP Agent/1.0` cuando el dispositivo es Samsung
   (fabricante, modelo con prefijo UN/QA/QN/TU/UE, nombre o cabecera SERVER).

## 3. Sincronización "gemelo mudo"

Tras un cast correcto:

- El **ExoPlayer del móvil sigue reproduciendo pero muteado** (`setVolume(0)`
  vía reflexión): es el reloj sincronizado. Así los botones **nativos** de
  CloudStream (play/pausa, atrasar/adelantar, progreso, siguiente episodio)
  generan cambios de estado reales que se reflejan en la TV, sin añadir
  ningún botón nuevo.
- `SyncController` sondea cada 1 s el estado del ExoPlayer y cada 2 s la TV
  (`GetTransportInfo` + `GetPositionInfo`):
  - **móvil→TV**: flancos de play/pausa y saltos de posición grandes (>3 s)
    se mandan por SOAP (`Play`/`Pause`/`Seek`).
  - **TV→movil**: pausa/reanudación hechas con el control remoto de la TV se
    espejan en el móvil; si la posición derive más de 3 s, se realinea el
    móvil (que está mudo: el salto no se oye).
  - **anti-bucles**: cada cambio programático deja marca de origen con
    ventana de 3 s para que el lado contrario no lo rebote.
- **Fin de episodio**: la TV termina → estado STOPPED dos sondeos seguidos →
  si hay re-cast en curso (cambio de capítulo) la sesión CONTINÚA; si no, se
  cierra y el móvil se queda en pausa con el sonido recuperable.
- **TV desaparecida**: 5 sondeos fallidos → sesión cerrada, el móvil
  recupera el sonido y sigue (sin pedir perdón).
- **Desconectar** (dialog del indicador): Stop + reset del transporte + el
  móvil en pausa desde la posición compartida + servidor HTTP reabierto.

## 4. Indicador de conexión

El botón DLNA (el que ya existía en la fila de controles del reproductor)
hace de indicador: **solo con sesión activa** cambia de aspecto según el
estado (`TV▶` verde, `TV⏸` ámbar, `TV⏹` rojo, `TV…` gris) y al pulsarlo abre
un dialog con: estado, volumen de la TV (−/+/mudo), pausa/reanudación de la
TV y **Desconectar**. Sin sesión vuelve a ser "DLNA" (selector de TV).

## 5. "Continuar viendo" y "reproducido" (ResumeBridge)

CloudStream guarda por episodio posición/duración, último visto (umbral 90 %)
y estado de reproducido en `DataStoreHelper` (reflexión + `runCatching`; si
cambia la versión interna, se degrada sin romper el cast):

- **Al castear**: si hay posición guardada (>60 s), la TV continua desde ahí
  (`Seek` tras el `Play`).
- **Durante la sesión**: cada ~10 s la posición de la TV se escribe con
  `setViewPosAndResume(id, pos, dur, currentMeta, nextMeta)` — lo que veas en
  la TV cuenta como progreso; al volver al móvil, "continuar viendo" retoma
  donde iba la tele.
- **Al terminar** (últimos 30 s): se marca `VideoWatchState.Watched`.

## 6. Seguridad y "que la TV nos prefiera"

DLNA/UPnP **no tiene emparejamiento ni prioridad**: cualquier dispositivo de
la red puede controlar la TV y, si descubre la URL, descargar del servidor
del móvil. Lo que sí se puede (y está hecho):

1. **Notificación de acceso de la TV** (puerta real): los Samsung muestran
   "¿permitir conexión?" para puntos de control nuevos; hay que aceptarla con
   el control remoto la primera vez. El plugin guía al usuario con ese texto.
   Se mantiene activada en la TV: es el filtro de "quién manda".
2. **Allowlist en el servidor HTTP**: durante la sesión solo atiende a la IP
   del TV emparejado (+ localhost); el resto de conexiones se cierran sin
   respuesta. `catalog.json` deja de listar items para terceros.
3. **Puerto aleatorio** por sesión (obscuridad, no seguridad).
4. La protección de fondo es el **Wi-Fi** (WPA2/WPA3 con buena contraseña).
   Nada de esto expone nada a Internet (el router no reenvía puertos).

## 7. Rarezas verificadas (Samsung Tizen / AllShare)

| Síntoma | Causa | Solución aplicada |
|---|---|---|
| Todo responde `402 Invalid Args` (hasta lecturas) | Transporte corrupto por un cast fallido previo | Reset con URI vacía al inicio de cada cast |
| `SetAVTransportURI` con DIDL → HTTP 500 | AllShare rechaza el DIDL-Lite | Sin metadatos en Samsung desde el principio |
| `Play` → 402 tras un Set correcto | La TV aún valida la URL (HEAD/GET) | Sondeo `GetTransportInfo` hasta STOPPED |
| HTTP 500 a todas las órdenes | User-Agent no reconocido | UA `Samsung UPnP Agent/1.0` |
| El aviso de "permitir" no aparece | UA incorrecto o dispositivo ya permitido | UA correcto + mensaje que guía al usuario |
| Multicast lock falla | Los `.cs3` **no incluyen manifest**: el permiso `CHANGE_WIFI_MULTICAST_STATE` no se puede obtener desde el plugin | Descubrimiento por broadcast + barrido de subred (funciona sin multicast) |
| `Stop` → 400 al no haber nada sonando | Normal en Samsung | Se ignora (best effort antes del reset) |

## 8. Cómo se diagnostica por adb (receta)

```powershell
# logs del plugin (el tag es DlnaCaster)
adb logcat -d -s DlnaCaster:*

# descriptor del TV (puertos típicos Samsung: 9197, 8187, 7678)
curl.exe -s http://IP-DEL-TV:9197/dmr

# órdenes SOAP directas (estado, posición, protocolo)
curl.exe -s -X POST -H "Content-Type: text/xml; charset=`"utf-8`"" `
  -H 'SOAPACTION: "urn:schemas-upnp-org:service:AVTransport:1#GetTransportInfo"' `
  -H "User-Agent: Samsung UPnP Agent/1.0" -d "@gettransportinfo.xml" `
  http://IP-DEL-TV:9197/upnp/control/AVTransport1

# ¿vive el servidor HTTP del móvil?
curl.exe -s http://IP-DEL-MOVIL:PUERTO/catalog.json
```

Señales de que todo va bien en los logs: `Descriptor encontrado`,
`Publicado … en http://…`, `SOAP SetAVTransportURI -> 200`,
`SOAP Play -> 200`. Los `Connection reset` del servidor son las sondas TCP de
la TV (normales). Si aparece `402` tras un cast, la TV quedó en estado roto:
el siguiente cast ya lleva el reset automático.

## 9. Límites conocidos

- La sincronización es por **sondeo** (1-2 s de latencia), no por eventos
  UPnP (`SUBSCRIBE`): los eventos no llevan posición continua y el sondeo
  funciona igual en cualquier marca.
- El móvil decodifica en silencio durante la sesión (consumo de batería/datos
  asumido; en Wi-Fi es irrelevante).
- El volumen de la TV se maneja en escala 0-100 (la UPnP habitual); algún
  modelo con otra escala puede necesitar ajuste.
- La allowlist del servidor asume que el TV no cambia de IP durante la
  sesión (si cambia, se re-empareja al castear de nuevo).
- Multi-TV simultáneo: aparcado a petición del usuario (no implementado).