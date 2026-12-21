# Sistema de publicación (incremental)

Cómo se publica el repositorio de extensiones de CloudStream, qué hace cada
herramienta y por qué ahora **solo se toca lo que cambió**.

---

## 1. Flujo completo

```
publicar.ps1
  ├─ tools/validar-local.ps1        (selectivo por defecto; -Full = completo)
  ├─ commit (mensaje convencional en español)
  ├─ rama automation/… + push       (nunca push directo a master)
  ├─ PR + espera del check "validate" (validate-pr.yml, incremental)
  ├─ tools/proteger-rama.ps1        (protección ANTES de fusionar)
  ├─ merge (--squash)
  └─ build.yml (en master)
       ├─ validate: prueba/verifica/compila SOLO lo cambiado
       │            + merge-manifest.mjs + validate-build.mjs
       └─ publish: copia los .cs3 que cambiaron a la rama "builds",
                   commitea (bytes inmutables), pin-build (URLs al
                   commit), valida y comprueba por HTTP
```

## 2. Qué es incremental y qué no

| Paso | Antes | Ahora |
|---|---|---|
| Validación local | suite en vivo completa + `clean make makePluginsJson` + tests de los 14 módulos | `changed-modules.mjs --status` → suite en vivo y gradle **solo de lo cambiado**, sin `clean` (`-Full` conserva el comportamiento histórico) |
| Check del PR | suite completa + compilación completa | suite de los proveedores cambiados + `:Módulo:make` de los módulos cambiados |
| build.yml (validate) | `clean make` de todo | `:Módulo:make` de los cambiados |
| Manifiesto | todos los plugins con la versión nueva | `merge-manifest.mjs`: los cambiados con versión nueva; los no cambiados **conservan versión, hash y bytes** |
| Rama `builds` | se borraban todos los `.cs3` y se subían de nuevo | solo se sobreescriben los `.cs3` que cambiaron |
| Versión por plugin | única para todos | **por plugin**: CloudStream actualiza plugin por plugin (`internalName` + `version`) |

Un cambio en `shared/`, `.github/`, `build.gradle.kts`, `settings.gradle.kts`,
`gradle.properties`, `tools/verify.mjs` o `tools/changed-modules.mjs` se
considera **global**: se verifica y compila todo (puede afectar a cualquier
proveedor).

## 3. Herramientas

| Herramienta | Qué hace |
|---|---|
| `tools/changed-modules.mjs` | Qué módulos/proveedores cambiaron. Modos: `--status` (árbol de trabajo, para local), `--cached` (staged), por defecto `BASE_SHA..HEAD_SHA` (CI). Salida `modules=`/`providers=` vía `GITHUB_OUTPUT` |
| `tools/verify.mjs` | Suite funcional en vivo contra los sitios reales. Acepta filtro: `node tools/verify.mjs <proveedor>…`; sin argumentos verifica todos. Red bloqueada = SKIP, no FAIL |
| `tools/merge-manifest.mjs` | Mezcla incremental: arrastra los `.cs3` publicados validando su hash (si cambiaron sin recompilar → **bloquea**), da versión nueva a los recompilados, arma entradas de módulos nuevos desde su `build.gradle.kts` y quita los borrados. Salida: directorio completo y autoconsistente |
| `tools/validate-build.mjs` | Valida un directorio publicable: conjunto `.cs3`↔manifiesto, hashes, tamaños, URL seguras, `repo.json`. Con 3er argumento (manifiesto previo) las versiones se validan contra su historial (nueva o anterior) |
| `tools/pin-build.mjs` | Fija las URLs del manifiesto al commit de artefactos (inmutabilidad) |
| `tools/next-version.mjs` | Versión = `max(run_number, publicada + 1)`; nunca retrocede |
| `tools/prepare-build.mjs` | (Solo modo `-Full`) preparación clásica del conjunto completo |
| `tools/proteger-rama.ps1` | Protección estricta de master ligada al check de Actions |

## 4. Garantías que se mantienen

- **Nunca push directo a master**: todo entra por PR con check obligatorio.
- **Bytes inmutables**: las URLs apuntan a un commit de `builds` con SHA de
  40 caracteres; un manifiesto cacheado nunca puede apuntar a otros bytes.
- **Hash verificado de lo arrastrado**: si un `.cs3` publicado cambia sin
  recompilarse, `merge-manifest.mjs` bloquea la publicación.
- **Comprobación por HTTP final**: cada URL pública devuelve el SHA-256 y el
  tamaño del manifiesto (reintenta hasta que la caché de GitHub se alinee).
- **Versiones monotónicas**: la versión publicada nunca retrocede.

## 5. Comandos del día a día

```powershell
# publicar (validación selectiva + PR + merge + builds)
.\publicar.ps1 -Mensaje "fix(proveedores): ..."

# publicar con la validación completa de siempre
.\publicar.ps1 -Full -Mensaje "..."

# solo validar localmente (sin tocar git)
.\tools\validar-local.ps1          # selectivo
.\tools\validar-local.ps1 -Full    # completo
.\tools\validar-local.ps1 -SkipLive  # sin suite en vivo

# ver qué cambiaría el detector
node tools/changed-modules.mjs --status
```

## 6. Primer publicación y casos límite

- **Rama `builds` inexistente/vacía**: el manifiesto previo se trata como
  vacío y todo se publica como nuevo.
- **Módulo nuevo**: se detecta como cambiado (archivos nuevos), se compila y
  `merge-manifest` le crea la entrada leyendo su `build.gradle.kts`
  (`description`, `authors`, `status`, `language`, `tvTypes`, `iconUrl`).
- **Módulo borrado**: pierde su entrada del manifiesto (el `.cs3` viejo puede
  quedar en `builds` pero ya no se sirve a la app).
- **Nada que compilar** (p.ej. solo docs): la validación y el build se omiten
  y el publish termina sin commits nuevos (push "up-to-date", sin ruido).