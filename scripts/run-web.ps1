# Builds the browser demo (Kotlin/Wasm, experimental) and serves it on http://localhost:8788.
# Start the server first (.\scripts\run-server.ps1). Needs a browser with WasmGC:
# Chrome 119+, Firefox 120+ or Safari 18.2+.
#     .\scripts\run-web.ps1 [-Port 8788]
param([int] $Port = 8788)

$env:WEFT_ENV_QUIET = '1'
. "$PSScriptRoot\env.ps1"
$root = Split-Path $PSScriptRoot -Parent

& "$root\gradlew.bat" -p $root --console=plain -q :demo:wasmJsBrowserDevelopmentExecutableDistribution
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$dist = "$root\demo\build\dist\wasmJs\developmentExecutable"
Write-Host "Open http://localhost:$Port/  (add ?profile=name for a second browser client, ?server=URL for another server)"
& python -m http.server $Port --bind 127.0.0.1 --directory $dist
