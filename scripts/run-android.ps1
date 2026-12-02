# Builds the Android demo, starts an existing emulator if none is running, installs and launches it.
# Start the server first (.\scripts\run-server.ps1); the app reaches it at http://10.0.2.2:8080.
#     .\scripts\run-android.ps1 [-Avd Medium_Phone_API_36.1]
param([string] $Avd = '')

$env:WEFT_ENV_QUIET = '1'
. "$PSScriptRoot\env.ps1"
$root = Split-Path $PSScriptRoot -Parent

& "$root\gradlew.bat" -p $root --console=plain -q :demo-android:assembleDebug
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

& adb start-server | Out-Null
if (-not ((& adb devices) -match "`tdevice")) {
    if (-not $Avd) { $Avd = (& emulator -list-avds | Select-Object -First 1) }
    if (-not $Avd) { throw 'No AVD found. Create one in Android Studio (Device Manager) and run this again.' }
    Write-Host "Starting emulator $Avd ..."
    Start-Process -FilePath "$env:ANDROID_HOME\emulator\emulator.exe" -ArgumentList '-avd', $Avd, '-no-snapshot-save'
    & adb wait-for-device
    while ("$(& adb shell getprop sys.boot_completed)".Trim() -ne '1') { Start-Sleep -Seconds 2 }
}

& adb install -r "$root\demo-android\build\outputs\apk\debug\demo-android-debug.apk"
& adb shell am start -n dev.weft.demo/dev.weft.demo.android.MainActivity
