# Applies JDK 21 to the CURRENT PowerShell session only, for StayGate development.
# The global JAVA_HOME (used by other projects) is left untouched; closing the window reverts it.
#
# NOTE: keep this file ASCII-only. Windows PowerShell 5.1 reads BOM-less UTF-8 as the
#       system code page, so non-ASCII text (e.g. Korean) gets garbled.
#
# Usage (dot-source):  . .\scripts\env.ps1
# Custom JDK path:     $env:STAYGATE_JDK = "C:\path\to\jdk-21"; . .\scripts\env.ps1

$jdk = if ($env:STAYGATE_JDK) { $env:STAYGATE_JDK } else { Join-Path $HOME ".jdks\corretto-21" }

if (-not (Test-Path (Join-Path $jdk "bin\java.exe"))) {
    Write-Error "JDK 21 not found at: $jdk (set STAYGATE_JDK to override)"
    return
}

$env:JAVA_HOME = $jdk
$env:Path = (Join-Path $jdk "bin") + ";" + $env:Path
Write-Host "JAVA_HOME (this session only) = $env:JAVA_HOME"
& (Join-Path $jdk "bin\java.exe") -version
