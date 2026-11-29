<#
.SYNOPSIS
    Checks the offline prayer-time calculation (PrayerTimes.java) against published schedules on the
    desktop JVM. No emulator or car needed. Exit code 1 if any time is more than a minute off.
#>
param([string]$JdkHome = 'C:\Program Files\Android\Android Studio1\jbr')
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$out = Join-Path $root 'build\prayercheck'
New-Item -ItemType Directory -Force $out | Out-Null
& (Join-Path $JdkHome 'bin\javac.exe') --release 11 -d $out `
    (Join-Path $root 'src\com\drivehome\launcher\PrayerTimes.java') `
    (Join-Path $PSScriptRoot 'prayercheck\PrayerCheck.java')
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& (Join-Path $JdkHome 'bin\java.exe') -cp $out com.drivehome.launcher.PrayerCheck
exit $LASTEXITCODE
