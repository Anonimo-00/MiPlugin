param(
    [switch]$SkipLive,
    [switch]$Full
)

# Validacion local previa a publicar.ps1.
#
# Por defecto es SELECTIVA: solo verifica y compila lo que ha cambiado
# (changed-modules.mjs --status), que es lo que hace que publicar tarde
# minutos en vez de decenas. Con -Full ejecuta el flujo historico completo
# (suite en vivo de todos los proveedores, clean + compilacion completa y
# tests de los 13 modulos).
#
# En ambos casos la validacion autoritativa (manifiesto mezclado, hashes de
# los artefactos publicados y URLs) la hace GitHub Actions en el PR antes de
# permitir el merge.

$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest

$root = Split-Path -Parent $PSScriptRoot
Push-Location $root
try {
    Write-Host "1/5 Comprobando scripts..." -ForegroundColor Cyan
    & node --check tools/verify.mjs
    if ($LASTEXITCODE -ne 0) { throw "tools/verify.mjs no es valido." }
    & node --check tools/changed-modules.mjs
    if ($LASTEXITCODE -ne 0) { throw "tools/changed-modules.mjs no es valido." }
    & node --check tools/prepare-build.mjs
    if ($LASTEXITCODE -ne 0) { throw "tools/prepare-build.mjs no es valido." }
    & node --check tools/validate-build.mjs
    if ($LASTEXITCODE -ne 0) { throw "tools/validate-build.mjs no es valido." }
    & node --check tools/pin-build.mjs
    if ($LASTEXITCODE -ne 0) { throw "tools/pin-build.mjs no es valido." }
    & node --check tools/next-version.mjs
    if ($LASTEXITCODE -ne 0) { throw "tools/next-version.mjs no es valido." }
    & node --check tools/merge-manifest.mjs
    if ($LASTEXITCODE -ne 0) { throw "tools/merge-manifest.mjs no es valido." }

    if ($Full) {
        Write-Host "Modo COMPLETO: se valida todo el repositorio." -ForegroundColor Yellow

        if (-not $SkipLive) {
            Write-Host "2/6 Verificando todos los proveedores en vivo..." -ForegroundColor Cyan
            & node tools/verify.mjs
            if ($LASTEXITCODE -ne 0) {
                throw "La verificacion funcional fallo. No se publicara esta version."
            }
        } else {
            Write-Host "2/6 Verificacion en vivo omitida por parametro -SkipLive." -ForegroundColor Yellow
        }

        Write-Host "3/6 Compilando todas las extensiones..." -ForegroundColor Cyan
        # PLUGIN_VERSION es la variable que lee Gradle: en local se usa 1 para no
        # tocar el contador real de versiones.
        $previousVersion = $env:PLUGIN_VERSION
        try {
            $env:PLUGIN_VERSION = "1"
            if ($env:OS -eq "Windows_NT") {
                & .\gradlew.bat clean make makePluginsJson --max-workers=1 --stacktrace
            } else {
                & ./gradlew clean make makePluginsJson --max-workers=1 --stacktrace
            }
            if ($LASTEXITCODE -ne 0) {
                throw "La compilacion fallo. No se publicara esta version."
            }
        }
        finally {
            if ($null -eq $previousVersion) {
                Remove-Item Env:PLUGIN_VERSION -ErrorAction SilentlyContinue
            } else {
                $env:PLUGIN_VERSION = $previousVersion
            }
        }

        Write-Host "4/6 Preparando archivos y hashes reales..." -ForegroundColor Cyan
        & node tools/prepare-build.mjs build/plugins.json validated-build
        if ($LASTEXITCODE -ne 0) { throw "No se pudieron preparar los artefactos." }

        Write-Host "5/6 Validando manifiesto, hashes y tamanos..." -ForegroundColor Cyan
        & node tools/validate-build.mjs validated-build 1
        if ($LASTEXITCODE -ne 0) { throw "El conjunto publicable no es coherente." }

        Write-Host "6/6 Ejecutando ProviderTest de los 13 modulos..." -ForegroundColor Cyan
        $testTasks = Get-ChildItem -Directory | Where-Object {
            Test-Path (Join-Path $_.FullName "build.gradle.kts")
        } | ForEach-Object { ":$($_.Name):testDebugUnitTest" }
        $liveProperty = @()
        if ($SkipLive) { $liveProperty = @("-PproviderVerifier=") }
        if ($env:OS -eq "Windows_NT") {
            & .\gradlew.bat @testTasks @liveProperty --max-workers=1 --stacktrace
        } else {
            & ./gradlew @testTasks @liveProperty --max-workers=1 --stacktrace
        }
        if ($LASTEXITCODE -ne 0) { throw "Alguna prueba Gradle fallo." }

        & git -c core.safecrlf=false diff --check
        if ($LASTEXITCODE -ne 0) { throw "git diff --check encontro problemas de formato." }

        Write-Host "VALIDACION LOCAL CORRECTA (completa)" -ForegroundColor Green
        return
    }

    # ---------------- modo selectivo (por defecto) ----------------

    Write-Host "2/5 Detectando modulos y proveedores cambiados..." -ForegroundColor Cyan
    $outputFile = Join-Path ([System.IO.Path]::GetTempPath()) "changed-modules-$PID.txt"
    Set-Content -Path $outputFile -Value "" -Encoding utf8
    $previousOutput = $env:GITHUB_OUTPUT
    try {
        $env:GITHUB_OUTPUT = $outputFile
        & node tools/changed-modules.mjs --status
        if ($LASTEXITCODE -ne 0) { throw "changed-modules.mjs fallo." }
    }
    finally {
        $env:GITHUB_OUTPUT = $previousOutput
    }
    $modules = @()
    $providers = @()
    foreach ($line in (Get-Content $outputFile)) {
        if ($line -match '^modules=(.*)$') {
            $modules = @($matches[1] -split '\s+' | Where-Object { $_ })
        }
        if ($line -match '^providers=(.*)$') {
            $providers = @($matches[1] -split '\s+' | Where-Object { $_ })
        }
    }
    Remove-Item $outputFile -ErrorAction SilentlyContinue
    Write-Host "Modulos: $($modules -join ' ')"
    Write-Host "Proveedores: $($providers -join ' ')"

    Write-Host "3/5 Verificacion en vivo (solo lo que cambio)..." -ForegroundColor Cyan
    if ($SkipLive) {
        Write-Host "Omitida por parametro -SkipLive." -ForegroundColor Yellow
    } elseif ($providers.Count -gt 0) {
        & node tools/verify.mjs @providers
        if ($LASTEXITCODE -ne 0) {
            throw "La verificacion funcional de los proveedores cambiados fallo."
        }
    } else {
        Write-Host "Ningun proveedor de contenido cambio: suite en vivo omitida." -ForegroundColor Yellow
    }

    Write-Host "4/5 Compilando y probando solo los modulos cambiados (sin clean)..." -ForegroundColor Cyan
    if ($modules.Count -gt 0) {
        $previousVersion = $env:PLUGIN_VERSION
        try {
            $env:PLUGIN_VERSION = "1"
            $tasks = @()
            foreach ($module in $modules) {
                $tasks += ":$($module):testDebugUnitTest"
                $tasks += ":$($module):make"
            }
            if ($env:OS -eq "Windows_NT") {
                & .\gradlew.bat @tasks --console=plain
            } else {
                & ./gradlew @tasks --console=plain
            }
            if ($LASTEXITCODE -ne 0) {
                throw "La compilacion de los modulos cambiados fallo."
            }
        }
        finally {
            if ($null -eq $previousVersion) {
                Remove-Item Env:PLUGIN_VERSION -ErrorAction SilentlyContinue
            } else {
                $env:PLUGIN_VERSION = $previousVersion
            }
        }

        Write-Host "5/5 Hashes de los artefactos generados:" -ForegroundColor Cyan
        foreach ($module in $modules) {
            Get-ChildItem (Join-Path $root "$module/build") -Filter *.cs3 -ErrorAction SilentlyContinue |
                ForEach-Object {
                    $hash = (Get-FileHash $_.FullName -Algorithm SHA256).Hash.ToLower()
                    Write-Host ("  {0}  {1} bytes  {2}" -f $_.Name, $_.Length, $hash)
                }
        }
    } else {
        Write-Host "Ningun modulo cambio: compilacion omitida." -ForegroundColor Yellow
        Write-Host "5/5 (nada que validar)" -ForegroundColor Cyan
    }

    # core.safecrlf=false evita que Git emita avisos de conversion CRLF por
    # stderr; PowerShell con ErrorActionPreference=Stop los convertiria en
    # un fallo aunque git diff --check siga decidiendo el resultado real.
    & git -c core.safecrlf=false diff --check
    if ($LASTEXITCODE -ne 0) { throw "git diff --check encontro problemas de formato." }

    Write-Host "VALIDACION LOCAL CORRECTA (selectiva: solo lo que cambio)" -ForegroundColor Green
    Write-Host "La validacion completa (manifiesto, hashes publicados y URLs) la hace CI en el PR." -ForegroundColor Yellow
}
finally {
    Pop-Location
}