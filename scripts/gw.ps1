# Runs the Gradle wrapper inside the Weft environment and writes the full log to D:\dev\tmp.
#     .\scripts\gw.ps1 :weft-core:jvmTest
# Prints the tail of the log and exits with Gradle's exit code.
param([Parameter(ValueFromRemainingArguments = $true)] [string[]] $GradleArgs)

$env:WEFT_ENV_QUIET = '1'
. "$PSScriptRoot\env.ps1"
$ErrorActionPreference = 'Continue'

$log = Join-Path $env:TEMP 'gradle-last.log'
$root = Split-Path $PSScriptRoot -Parent
$tail = if ($env:WEFT_GW_TAIL) { [int] $env:WEFT_GW_TAIL } else { 45 }

& cmd /c "`"$root\gradlew.bat`" --console=plain $($GradleArgs -join ' ') > `"$log`" 2>&1"
$code = $LASTEXITCODE
Get-Content $log -Tail $tail
Write-Host "[gw] exit=$code log=$log"
exit $code
