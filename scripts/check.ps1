# Wrapper for the independent consistency checker (ADR 0005). Returns its exit code as-is:
#   0 = no violations, 1 = violations found, 2 = execution error (e.g. cannot connect)
# "gradlew run" would turn a non-zero exit into a generic Gradle failure (1),
# so this builds the installDist launcher and runs it directly.
#
# NOTE: keep this file ASCII-only (Windows PowerShell 5.1 encoding).
#
# Usage:  .\scripts\check.ps1 [--uri=mongodb://...]   (or $env:STAYGATE_MONGO_URI)

$root = Split-Path -Parent $PSScriptRoot

# Any failure before the checker itself runs (no JDK, build failure) is 2 = execution error.
# Never exit 1 here: 1 means "violations found".
function Fail($msg) { [Console]::Error.WriteLine("StayGate consistency checker: ERROR $msg"); exit 2 }

# env.ps1 only writes an error and returns when JDK 21 is missing (the script would go on
# with the global JDK 8), so check the same path it uses before dot-sourcing it.
$jdk = if ($env:STAYGATE_JDK) { $env:STAYGATE_JDK } else { Join-Path $HOME ".jdks\corretto-21" }
if (-not (Test-Path (Join-Path $jdk "bin\java.exe"))) { Fail "JDK 21 not found at: $jdk (set STAYGATE_JDK)" }
. (Join-Path $root "scripts\env.ps1") | Out-Null

& (Join-Path $root "gradlew.bat") -p $root -q :checker:installDist
if ($LASTEXITCODE -ne 0) { Fail "build failed (:checker:installDist)" }

# The checker prints UTF-8 (Korean violation details); make the console decode it as UTF-8.
$previousEncoding = [Console]::OutputEncoding
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
try {
    & (Join-Path $root "checker\build\install\checker\bin\checker.bat") @args
    $code = $LASTEXITCODE
} finally {
    [Console]::OutputEncoding = $previousEncoding
}
exit $code
