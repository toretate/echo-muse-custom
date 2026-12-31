param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('Codex', 'agy')]
    [string]$Source,

    [Parameter(Mandatory = $true)]
    [string]$Message,

    [string]$Serial,
    [string]$AdbPath,
    [switch]$ViaMuse
)

$ErrorActionPreference = 'Stop'
$Message = ($Message -replace '[\x00-\x1F\x7F]', ' ').Trim()
if (-not $Message) {
    throw 'The notification message is empty.'
}
if ($Message.Length -gt 100) {
    $Message = $Message.Substring(0, 100)
}

if ($AdbPath) {
    if (-not (Test-Path -LiteralPath $AdbPath -PathType Leaf)) {
        throw "The specified adb was not found: $AdbPath"
    }
    $adb = (Resolve-Path -LiteralPath $AdbPath).Path
} else {
    $adbCommand = Get-Command adb -ErrorAction SilentlyContinue
    $candidates = @(
        $(if ($adbCommand) { $adbCommand.Source }),
        $(if ($env:ANDROID_HOME) { Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe' }),
        $(if ($env:ANDROID_SDK_ROOT) { Join-Path $env:ANDROID_SDK_ROOT 'platform-tools\adb.exe' }),
        $(if ($env:LOCALAPPDATA) { Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe' }),
        'C:\echo-unlock\platform-tools\adb.exe'
    ) | Where-Object { $_ -and (Test-Path -LiteralPath $_ -PathType Leaf) }
    $adb = $candidates | Select-Object -First 1
    if (-not $adb) {
        throw 'adb.exe was not found. Set ANDROID_HOME or pass -AdbPath.'
    }
}

if (-not $Serial) {
    $online = @(
        & $adb devices |
            Select-Object -Skip 1 |
            ForEach-Object {
                $fields = $_.Trim() -split '\s+'
                if ($fields.Count -ge 2 -and $fields[1] -eq 'device') { $fields[0] }
            }
    )
    if ($online.Count -ne 1) {
        throw "Expected one connected Android device. Pass -Serial. Found: $($online -join ', ')"
    }
    $Serial = $online[0]
}

function ConvertTo-AndroidShellArgument([string]$Value) {
    return "'" + $Value.Replace("'", "'\''") + "'"
}

$sourceArgument = ConvertTo-AndroidShellArgument $Source
$messageArgument = ConvertTo-AndroidShellArgument $Message
$action = if ($ViaMuse) {
    'jp.nuits.echomuse.ACTION_SEND_EXTERNAL_NOTIFICATION_TO_MUSE'
} else {
    'jp.nuits.echomuse.ACTION_SHOW_EXTERNAL_NOTIFICATION'
}
$remoteCommand = "am broadcast -n jp.nuits.echomuse/.service.AdminCommandReceiver -a $action --es source $sourceArgument --es message $messageArgument"
$result = & $adb -s $Serial shell $remoteCommand 2>&1
if ($LASTEXITCODE -ne 0 -or ($result -join [Environment]::NewLine) -notmatch 'result=0, data="OK') {
    throw "Could not show the notification on Echo Muse: $($result -join ' ')"
}
