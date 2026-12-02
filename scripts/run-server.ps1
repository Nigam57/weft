# Builds and runs the reference server on http://localhost:8080.
#     .\scripts
un-server.ps1 [-Port 8080] [-Tokens dev-token] [-Database D:\dev	mp\weft-server.db]
param(
    [int] $Port = 8080,
    [string] $Tokens = 'dev-token',
    [string] $Database = ''
)

$env:WEFT_ENV_QUIET = '1'
. "$PSScriptRoot\env.ps1"
$root = Split-Path $PSScriptRoot -Parent
if (-not $Database) { $Database = Join-Path $env:TEMP 'weft-server-0.1.db' }

& "$root\gradlew.bat" -p $root --console=plain -q :weft-server:installDist
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$env:PORT = "$Port"
$env:WEFT_TOKENS = $Tokens
$env:WEFT_DB = $Database
$env:WEFT_BLOBS = Join-Path (Split-Path $Database -Parent) 'weft-server-blobs'
$env:JAVA_OPTS = '-Djava.net.preferIPv4Stack=true'
Write-Host "Weft server: http://localhost:$Port  token(s): $Tokens  database: $Database"
& "$root\weft-serveruild\install\weft-serverin\weft-server.bat"
