param(
    [string]$ConnectAddress,
    [string]$Serial,
    [string]$OutputPath,
    [string]$AdbPath
)

$ErrorActionPreference = 'Stop'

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

if ($ConnectAddress) {
    if ($Serial) {
        throw 'Use either -ConnectAddress or -Serial, not both.'
    }
    $portSeparator = $ConnectAddress.LastIndexOf(':')
    [int]$port = 0
    if ($portSeparator -le 0 -or
        -not [int]::TryParse($ConnectAddress.Substring($portSeparator + 1), [ref]$port) -or
        $port -lt 1 -or $port -gt 65535) {
        throw 'ConnectAddress must be a host:port or [IPv6]:port address.'
    }

    $connectOutput = & $adb connect $ConnectAddress 2>&1
    $connectExitCode = $LASTEXITCODE
    $stateOutput = & $adb -s $ConnectAddress get-state 2>&1
    $stateExitCode = $LASTEXITCODE
    if ($connectExitCode -ne 0 -or $stateExitCode -ne 0 -or ($stateOutput -join '').Trim() -ne 'device') {
        $detail = (@($connectOutput) + @($stateOutput) | ForEach-Object { $_.ToString().Trim() } | Where-Object { $_ }) -join ' '
        throw "Could not connect to ADB device '$ConnectAddress'. Confirm that it is paired and reachable. $detail"
    }
    $Serial = $ConnectAddress
}

if (-not $Serial) {
    $online = @(
        & $adb devices |
            Select-Object -Skip 1 |
            ForEach-Object {
                $fields = $_ -split '\s+'
                if ($fields.Count -ge 2 -and $fields[1] -eq 'device') { $fields[0] }
            }
    )
    if ($online.Count -ne 1) {
        throw "Expected one connected Android device. Pass -Serial. Found: $($online -join ', ')"
    }
    $Serial = $online[0]
}

if (-not $OutputPath) {
    $diagnostics = Join-Path (Split-Path $PSScriptRoot -Parent) 'diagnostics'
    New-Item -ItemType Directory -Path $diagnostics -Force | Out-Null
    $safeSerial = $Serial -replace '[^A-Za-z0-9._-]', '_'
    $OutputPath = Join-Path $diagnostics ("echo-muse-{0}-{1}.png" -f $safeSerial, (Get-Date -Format 'yyyyMMdd-HHmmss'))
} else {
    $OutputPath = [System.IO.Path]::GetFullPath($OutputPath)
    $outputDirectory = Split-Path -Parent $OutputPath
    if ($outputDirectory) {
        New-Item -ItemType Directory -Path $outputDirectory -Force | Out-Null
    }
}

$startInfo = [System.Diagnostics.ProcessStartInfo]::new()
$startInfo.FileName = $adb
$startInfo.UseShellExecute = $false
$startInfo.RedirectStandardOutput = $true
$startInfo.RedirectStandardError = $true
foreach ($argument in @('-s', $Serial, 'exec-out', 'screencap', '-p')) {
    $startInfo.ArgumentList.Add($argument)
}

$process = [System.Diagnostics.Process]::new()
$process.StartInfo = $startInfo
if (-not $process.Start()) {
    throw 'Could not start adb.'
}

try {
    $output = [System.IO.File]::Create($OutputPath)
    try {
        $process.StandardOutput.BaseStream.CopyTo($output)
    } finally {
        $output.Dispose()
    }
    $stderr = $process.StandardError.ReadToEnd()
    $process.WaitForExit()
    if ($process.ExitCode -ne 0) {
        Remove-Item -LiteralPath $OutputPath -Force -ErrorAction SilentlyContinue
        throw "Screen capture failed: $stderr"
    }
    $png = [System.IO.File]::ReadAllBytes($OutputPath)
    $signature = if ($png.Length -ge 8) { [System.Convert]::ToHexString($png, 0, 8) } else { '' }
    if ($signature -ne '89504E470D0A1A0A') {
        Remove-Item -LiteralPath $OutputPath -Force -ErrorAction SilentlyContinue
        throw 'adb did not return a valid PNG screen capture.'
    }
    Get-Item -LiteralPath $OutputPath | Select-Object FullName, Length, LastWriteTime
} finally {
    $process.Dispose()
}
