[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$root = Split-Path -Parent $PSScriptRoot
$manifest = Join-Path $root 'third_party/kome-tts/manifest.json'
$files = Get-Content -LiteralPath $manifest -Raw -Encoding UTF8 | ConvertFrom-Json
$downloads = Join-Path $root 'downloads'
$target = Join-Path $downloads 'kome-tts'
$staging = Join-Path $downloads ("kome-tts-" + [guid]::NewGuid())

function Test-KomeFile([string]$Path, [string]$Expected) {
    (Test-Path -LiteralPath $Path -PathType Leaf) -and
        ((Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash -eq $Expected)
}

# Keep partial downloads outside the directory that enables speech in Gradle.
New-Item -ItemType Directory -Path $staging -Force | Out-Null
try {
    foreach ($file in $files) {
        if ($file.name -notmatch '^[a-z0-9][a-z0-9._-]*$' -or $file.url -notlike 'https://*' -or
            $file.sha256 -notmatch '^[0-9a-f]{64}$') {
            throw "Invalid Kome-TTS manifest entry: $($file.name)"
        }
        if (Test-KomeFile (Join-Path $target $file.name) $file.sha256) {
            Write-Verbose "Verified cached $($file.name)"
            continue
        }
        $path = Join-Path $staging $file.name
        Write-Host "Downloading $($file.name)"
        Invoke-WebRequest -UseBasicParsing -Uri $file.url -OutFile $path -TimeoutSec 120
        if (-not (Test-KomeFile $path $file.sha256)) {
            throw "SHA-256 mismatch for $($file.name). Check the upstream release before updating the manifest."
        }
    }

    if (Test-Path -LiteralPath $target -PathType Container) {
        Get-ChildItem -LiteralPath $staging -File | Move-Item -Destination $target -Force
    } else {
        Move-Item -LiteralPath $staging -Destination $target
    }
    Write-Host 'Kome-TTS is ready. Rebuild the APK to enable offline speech.'
} finally {
    if (Test-Path -LiteralPath $staging) {
        Get-ChildItem -LiteralPath $staging -File | Remove-Item -Force
        Remove-Item -LiteralPath $staging
    }
}
