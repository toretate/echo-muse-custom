<#
.SYNOPSIS
Switch between the two Muse apps on one Android device, or show their process state.
.EXAMPLE
.\scripts\switch-muse.ps1 -App MuseRooms
.EXAMPLE
.\scripts\switch-muse.ps1 -App EchoMuse -Serial <serial>
#>
[CmdletBinding(SupportsShouldProcess)]
param(
    [ValidateSet('EchoMuse', 'MuseRooms', 'Status')]
    [string]$App = 'Status',
    [string]$Serial,
    [string]$AdbPath
)

$ErrorActionPreference = 'Stop'
if (-not $AdbPath) {
    $command = Get-Command adb -CommandType Application -ErrorAction SilentlyContinue
    $AdbPath = @(
        $command.Source
        if ($env:ANDROID_HOME) { Join-Path $env:ANDROID_HOME 'platform-tools/adb.exe' }
        if ($env:ANDROID_SDK_ROOT) { Join-Path $env:ANDROID_SDK_ROOT 'platform-tools/adb.exe' }
        if ($env:LOCALAPPDATA) { Join-Path $env:LOCALAPPDATA 'Android/Sdk/platform-tools/adb.exe' }
        'C:\echo-unlock\platform-tools\adb.exe'
    ) | Where-Object { $_ -and (Test-Path -LiteralPath $_ -PathType Leaf) } | Select-Object -First 1
}
if (-not $AdbPath) { throw 'ADB not found. Specify -AdbPath.' }
$adb = (Resolve-Path -LiteralPath $AdbPath).Path
$devices = & $adb devices
if ($LASTEXITCODE -ne 0) { throw 'Could not list ADB devices.' }
$online = @(
    foreach ($line in $devices) {
        if ($line -match '^(\S+)\s+device\s*$') { $Matches[1] }
    }
)
if (-not $Serial -and $online.Count -eq 1) { $Serial = $online[0] }
if (-not $Serial -or $Serial -cnotin $online) {
    throw "Specify one connected device with -Serial. Online: $($online -join ', ')"
}

function Invoke-MuseShell {
    $output = & $adb -s $Serial shell @args
    if ($LASTEXITCODE -ne 0) { throw "ADB command failed: $args ($output)" }
    $output
}

function Start-MuseActivity([string]$Package) {
    $result = Invoke-MuseShell am start -W --user current -n "$Package/.ui.MainActivity"
    if (-not ($result -match '^Status: ok\s*$') -or $result -match '^Error:') {
        throw "Could not start $Package. $result"
    }
}

$packages = [ordered]@{ EchoMuse = 'jp.nuits.echomuse'; MuseRooms = 'io.github.muserooms' }
$running = Invoke-MuseShell ps -A -o NAME
if ($App -ne 'Status') {
    $target = $packages[$App]
    $other = if ($App -eq 'EchoMuse') { $packages.MuseRooms } else { $packages.EchoMuse }
    # Verify the destination before interrupting the active app.
    $launcher = Invoke-MuseShell cmd package resolve-activity --brief --user current $target
    if ("$target/.ui.MainActivity" -notin $launcher) {
        throw "Cannot launch $target. Check that it is installed and enabled."
    }
    if (-not $PSCmdlet.ShouldProcess($Serial, "Stop $other and open $target")) { return }
    $restore = $other -in $running
    Invoke-MuseShell am force-stop --user current $other | Out-Null
    try {
        Start-MuseActivity $target
        $running = Invoke-MuseShell ps -A -o NAME
        if ($target -notin $running -or $other -in $running) {
            throw "Unexpected process state after switching to $App."
        }
    } catch {
        if ($restore) {
            Write-Warning "Switch failed. Attempting to restore $other."
            Invoke-MuseShell am force-stop --user current $target | Out-Null
            Start-MuseActivity $other
        }
        throw
    }
}

foreach ($name in $packages.Keys) {
    [pscustomobject]@{
        Serial = $Serial
        App = $name
        Package = $packages[$name]
        Running = $packages[$name] -in $running
    }
}
