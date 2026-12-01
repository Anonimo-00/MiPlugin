# Arranca el AVD 'cs3' por terminal y espera a que este listo.
#
#   powershell -ExecutionPolicy Bypass -File tools\emulator.ps1          # arranca
#   powershell -ExecutionPolicy Bypass -File tools\emulator.ps1 -Stop    # para
#   powershell -ExecutionPolicy Bypass -File tools\emulator.ps1 -Status  # estado
#
# Requiere VT-x activado en BIOS (sin el, qemu se cuelga en modo software).

param(
    [switch]$Stop,
    [switch]$Status
)

$Sdk   = "C:\Android\sdk"
$Adb   = "C:\platform-tools\adb.exe"
$Avd   = "cs3"

function Get-Device {
    & $Adb devices | Select-String "emulator-\d+" | ForEach-Object { ($_ -split "\s+")[0] }
}

if ($Status) {
    & "$Sdk\emulator\emulator.exe" -accel-check
    "--- dispositivos ---"
    & $Adb devices -l
    exit 0
}

if ($Stop) {
    Get-Process -Name "emulator*", "qemu*" -ErrorAction SilentlyContinue | ForEach-Object {
        Write-Host "matando $($_.Name) pid=$($_.Id)"
        Stop-Process -Id $_.Id -Force
    }
    & $Adb kill-server
    exit 0
}

# ¿ya esta corriendo?
if (Get-Device) { Write-Host "el emulador ya esta corriendo"; exit 0 }

Write-Host "arrancando AVD '$Avd' (ventana; usa -no-window para headless)..."
$env:ANDROID_SDK_ROOT = $Sdk
$env:ANDROID_HOME     = $Sdk
# El host solo tiene 2 cores: mas de 2 en el emulador satura qemu
# (ANR "Process system isn't responding" y dispositivo offline).
$cores = [Math]::Min(2, (Get-CimInstance Win32_ComputerSystem).NumberOfLogicalProcessors)
$args = @(
    "-avd", $Avd,
    "-gpu", "host",            # con VT-x; cambia a swiftshader_indirect si no hay GPU
    "-no-boot-anim",
    "-memory", "2048",
    "-cores", "$cores"
)
Start-Process -FilePath "$Sdk\emulator\emulator.exe" -ArgumentList $args -WindowStyle Minimized

Write-Host "esperando el arranque (puede tardar 1-3 min)..."
& $Adb wait-for-device
$deadline = (Get-Date).AddMinutes(6)
while ((Get-Date) -lt $deadline) {
    $boot = (& $Adb shell getprop sys.boot_completed 2>$null | Out-String).Trim()
    if ($boot -eq "1") { Write-Host "BOOT OK"; exit 0 }
    Start-Sleep -Seconds 5
}
Write-Host "timeout: el sistema no llego a '1' (ultimo valor: '$boot')" -ForegroundColor Yellow
exit 1
