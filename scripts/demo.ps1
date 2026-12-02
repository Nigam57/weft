# Runs the demo: one server and two Desktop clients ("alice" and "bob"), each with its own database.
#     .\scripts\demo.ps1            start everything
#     .\scripts\demo.ps1 -Record    instead, replay the scripted offline-conflict demo and
#                                   regenerate docs\assets\demo.gif and the PNG frames
#
# Then try the conflict playground: switch on "Work offline" in both windows, edit the same card
# in each (title, votes, labels, drag it somewhere else), switch it off, and watch both converge.
param(
    [switch] $Record,
    [int] $Port = 8080
)

$env:WEFT_ENV_QUIET = '1'
. "$PSScriptRoot\env.ps1"
$root = Split-Path $PSScriptRoot -Parent

if ($Record) {
    $env:WEFT_RECORD_DEMO = '1'
    & "$root\gradlew.bat" -p $root --console=plain :demo:jvmTest --rerun-tasks
    $env:WEFT_RECORD_DEMO = $null
    Write-Host "Frames and demo.gif are in $root\docs\assets"
    exit $LASTEXITCODE
}

Write-Host 'Building the server and the Desktop app...'
& "$root\gradlew.bat" -p $root --console=plain -q :weft-server:installDist :demo:createDistributable
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# Versioned, because data written by an older build of the demo cannot be read by this one.
$dataDir = Join-Path (Split-Path $env:TEMP -Parent) 'weft-demo-0.1'
New-Item -ItemType Directory -Force $dataDir | Out-Null

$env:PORT = "$Port"
$env:WEFT_TOKENS = 'dev-token'
$env:WEFT_DB = Join-Path $dataDir 'server.db'
$env:WEFT_BLOBS = Join-Path $dataDir 'blobs'
$env:JAVA_OPTS = '-Djava.net.preferIPv4Stack=true'
$server = Start-Process -FilePath "$root\weft-server\build\install\weft-server\bin\weft-server.bat" -PassThru -WindowStyle Minimized

$env:WEFT_SERVER_URL = "http://localhost:$Port"
$env:WEFT_DEMO_DIR = $dataDir
$app = "$root\demo\build\compose\binaries\main\app\demo\demo.exe"
$clients = foreach ($profile in 'alice', 'bob') { Start-Process -FilePath $app -ArgumentList $profile -PassThru }

Write-Host "Server on http://localhost:$Port (data in $dataDir). Two clients are open: alice and bob."
Write-Host 'Close both windows to stop the server.'
$clients | ForEach-Object { $_.WaitForExit() }
# The batch file starts java.exe as a child; stop the whole tree.
& taskkill /PID $server.Id /T /F | Out-Null
