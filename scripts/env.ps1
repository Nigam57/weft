# Weft build environment. Dot-source this first in every session:
#     . .\scripts\env.ps1
#
# Policy (see docs/ENV_INVENTORY.md and docs/DECISIONS.md):
#   * Tools that already exist on this PC are reused where they are (JDK, Android SDK, Node, Git).
#   * Everything NEW (caches, downloads, temp files) is redirected to D:\dev.
#
# Every value can be overridden by setting the variable before sourcing, so the
# script also works on a machine with a different layout.

$ErrorActionPreference = 'Stop'

$DevRoot = if ($env:WEFT_DEV_ROOT) { $env:WEFT_DEV_ROOT } else { 'D:\dev' }

function Use-FirstExisting([string[]] $Candidates) {
    foreach ($c in $Candidates) { if ($c -and (Test-Path $c)) { return $c } }
    return $null
}

# --- JDK: reuse an installed JDK 17/21 --------------------------------------
$jdk = Use-FirstExisting @(
    $env:WEFT_JDK_HOME,
    'C:\Program Files\Microsoft\jdk-17.0.18.8-hotspot',
    "$DevRoot\jdk",
    'C:\Program Files\Android\Android Studio\jbr'
)
if (-not $jdk) { throw 'No JDK 17/21 found. Install one under D:\dev\jdk or set WEFT_JDK_HOME.' }
$env:JAVA_HOME = $jdk

# --- Android SDK: an existing install, never downloaded by this project ---------
# The owner moved it from C: to D:\Android\Sdk on 2026-12-02; the old location is still tried.
$sdk = Use-FirstExisting @(
    $env:WEFT_ANDROID_SDK,
    'D:\Android\Sdk',
    "$env:LOCALAPPDATA\Android\Sdk",
    "$DevRoot\android-sdk"
)
if (-not $sdk) { throw 'No Android SDK found.' }
$env:ANDROID_HOME = $sdk
$env:ANDROID_SDK_ROOT = $sdk
# New Android user state (debug keystore, analytics, adb keys) goes to D:,
# but the emulator keeps using the AVDs that already exist on C:.
$env:ANDROID_USER_HOME = "$DevRoot\android-user"
$existingAvds = "$env:USERPROFILE\.android\avd"
if (Test-Path $existingAvds) { $env:ANDROID_AVD_HOME = $existingAvds }

# --- Gradle -----------------------------------------------------------------
$env:GRADLE_USER_HOME = "$DevRoot\gradle-home"
# Read-only dependency cache seeded from the pre-existing C: Gradle cache, so
# artifacts that were already on this PC are not downloaded a second time.
if (Test-Path "$DevRoot\gradle-ro-cache\modules-2") { $env:GRADLE_RO_DEP_CACHE = "$DevRoot\gradle-ro-cache" }

# --- Temp + Kotlin/Konan/npm caches -----------------------------------------
$env:TEMP = "$DevRoot\tmp"
$env:TMP = "$DevRoot\tmp"
$env:KONAN_DATA_DIR = "$DevRoot\konan"
$env:npm_config_cache = "$DevRoot\npm-cache"
$env:YARN_CACHE_FOLDER = "$DevRoot\yarn-cache"
$env:GRADLE_OPTS = "-Djava.io.tmpdir=$DevRoot\tmp -Dorg.gradle.user.home=$DevRoot\gradle-home"

foreach ($d in $env:GRADLE_USER_HOME, $env:ANDROID_USER_HOME, $env:TEMP, $env:KONAN_DATA_DIR,
               $env:npm_config_cache, $env:YARN_CACHE_FOLDER) {
    if (-not (Test-Path $d)) { New-Item -ItemType Directory -Force $d | Out-Null }
}

# The Kotlin Gradle plugin keeps its JS/Wasm tooling in "~\.kotlin" unless told otherwise. That
# is a machine setting, so it goes into the Gradle user home rather than the repository.
$kotlinHome = "$DevRoot\kotlin"
if (-not (Test-Path $kotlinHome)) { New-Item -ItemType Directory -Force $kotlinHome | Out-Null }
$userProperties = Join-Path $env:GRADLE_USER_HOME 'gradle.properties'
$kotlinHomeLine = 'kotlin.user.home=' + ($kotlinHome -replace '\\', '/')
if (-not (Test-Path $userProperties) -or -not (Select-String -Path $userProperties -SimpleMatch $kotlinHomeLine -Quiet)) {
    Add-Content -Path $userProperties -Value $kotlinHomeLine -Encoding ascii
}

$env:Path = "$jdk\bin;$sdk\platform-tools;$sdk\emulator;" + $env:Path

if (-not $env:WEFT_ENV_QUIET) {
    Write-Host "Weft env: JAVA_HOME=$jdk"
    Write-Host "          ANDROID_HOME=$sdk"
    Write-Host "          GRADLE_USER_HOME=$($env:GRADLE_USER_HOME)  TEMP=$($env:TEMP)"
}
