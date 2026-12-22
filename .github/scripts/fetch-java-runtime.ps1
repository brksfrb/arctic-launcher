# Download one of Mojang's Java runtimes (windows-x64) into <Out>\<Name>, file by file.
param([Parameter(Mandatory)][string]$Name, [Parameter(Mandatory)][string]$Out)
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$all = Invoke-RestMethod 'https://launchermeta.mojang.com/v1/products/java-runtime/2ec0cc96c44e5a76b9c8b7c39df7210883d12871/all.json'
$entry = $all.'windows-x64'.$Name
if (-not $entry) { throw "no $Name for windows-x64" }
$manifest = Invoke-RestMethod $entry[0].manifest.url
$root = Join-Path $Out $Name
$files = $manifest.files.PSObject.Properties
foreach ($d in $files | Where-Object { $_.Value.type -eq 'directory' }) {
    New-Item -ItemType Directory -Force (Join-Path $root $d.Name) | Out-Null
}
# Blink Windows runners sometimes fail Invoke-WebRequest's TLS handshake ("IllegalParameter"),
# so download with curl.exe (ships with Windows) and fall back to Invoke-WebRequest. Every
# attempt is checked against the manifest SHA1; a bad or missing file is retried, never accepted.
$curl = Get-Command curl.exe -ErrorAction SilentlyContinue
$curlPath = if ($curl) { $curl.Source } else { '' }
$files | Where-Object { $_.Value.type -eq 'file' } | ForEach-Object -ThrottleLimit 8 -Parallel {
    $dest = Join-Path $using:root $_.Name
    New-Item -ItemType Directory -Force (Split-Path $dest) | Out-Null
    $raw = $_.Value.downloads.raw
    $ok = $false
    $last = ''
    for ($attempt = 1; $attempt -le 6 -and -not $ok; $attempt++) {
        Remove-Item $dest -Force -ErrorAction SilentlyContinue
        try {
            if ($using:curlPath -and ($attempt % 2 -eq 1)) {
                & $using:curlPath --fail --silent --show-error --location --retry 3 --retry-all-errors --connect-timeout 30 --output $dest $raw.url
                if ($LASTEXITCODE -ne 0) { throw "curl.exe exit $LASTEXITCODE" }
            } else {
                Invoke-WebRequest $raw.url -OutFile $dest
            }
            if ((Get-FileHash $dest -Algorithm SHA1).Hash -eq $raw.sha1) { $ok = $true } else { $last = 'bad hash' }
        } catch {
            $last = $_.Exception.Message
        }
        if (-not $ok -and $attempt -lt 6) { Start-Sleep -Seconds ([Math]::Min(2 * $attempt, 10)) }
    }
    if (-not $ok) { throw "download failed after 6 attempts: $($_.Name): $last" }
}
Write-Host "${Name}: $(($files | Where-Object { $_.Value.type -eq 'file' }).Count) files in $root"
