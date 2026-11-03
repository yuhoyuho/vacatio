# Wrapper for the independent consistency checker (ADR 0005). Returns its exit code as-is:
#   0 = no violations, 1 = violations found, 2 = execution error (e.g. cannot connect)
# "gradlew run" would turn a non-zero exit into a generic Gradle failure (1),
# so this builds the installDist launcher and runs it directly.
#
# NOTE: keep this file ASCII-only (Windows PowerShell 5.1 encoding).
#
# Usage:  .\scripts\check.ps1 [--uri=mongodb://...]   (or $env:STAYGATE_MONGO_URI)

$root = Split-Path -Parent $PSScriptRoot

. (Join-Path $root "scripts\env.ps1") | Out-Null

& (Join-Path $root "gradlew.bat") -p $root -q :checker:installDist
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

& (Join-Path $root "checker\build\install\checker\bin\checker.bat") @args
exit $LASTEXITCODE
