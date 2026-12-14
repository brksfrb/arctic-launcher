# Sign a release's Windows downloads with the Certum code signing certificate, then publish it.
#
# Usage (SimplySign Desktop connected, from the repo):
#     powershell -File packaging\windows\sign-release.ps1 v0.3.0-beta.4
# Once signing and the mac-assets job are both done, verify from Bash (e.g. Git Bash):
#     bash .github/scripts/verify-release-checksums.sh v0.3.0-beta.4 --with-macos
#
# A tag's release is made as a draft by .github/workflows/release.yml (the certificate lives in
# Certum's cloud and needs SimplySign on this PC, so CI can't sign). This downloads the draft's
# Windows files, signs and timestamps the two .exe files, checks the signatures, uploads them over
# the unsigned ones, updates their checksums (file and notes table) and publishes the release.
param(
	[Parameter(Mandatory = $true)][string]$Tag,
	# The certificate's thumbprint ("Open Source Developer Leyla Barlak", Certum, until 2027-10-07).
	[string]$Thumbprint = "1CB4E723F6E1CE921BE5C2E6CBB7B22A131B57D4",
	[string]$Timestamp = "http://time.certum.pl",
	[string]$SiteRevalidate = "https://arcticlauncher.com/api/revalidate",
	# The release.yml run to check against; by default the newest run for the tag, finished or not
	# (macOS may still be running: only the windows artifact of the build job is needed).
	[string]$Run = ""
)
$ErrorActionPreference = "Stop"

$signtool = Get-ChildItem "${env:ProgramFiles(x86)}\Windows Kits\10\bin\*\x64\signtool.exe" -ErrorAction SilentlyContinue |
	Sort-Object FullName -Descending | Select-Object -First 1
if (-not $signtool) { throw "signtool.exe not found: install the Windows SDK" }
if (-not (Get-ChildItem Cert:\CurrentUser\My | Where-Object Thumbprint -eq $Thumbprint)) {
	throw "Certificate $Thumbprint not found: connect SimplySign Desktop first"
}

$work = Join-Path ([IO.Path]::GetTempPath()) "arctic-sign-$Tag"
if (Test-Path $work) { Remove-Item -Recurse -Force $work }
New-Item -ItemType Directory $work | Out-Null
try {
	gh release download $Tag --pattern "*windows*.exe" --pattern SHA256SUMS.txt --dir $work
	if ($LASTEXITCODE -ne 0) { throw "couldn't download the release $Tag" }

	$exes = Get-ChildItem $work -Filter "*windows*.exe"
	if ($exes.Count -eq 0) { throw "the release has no Windows .exe files" }

	# Compare each draft executable with both the CI checksum and the build artifact.
	# This protects against replacement of a draft executable and its checksum.
	$checksumLine = '^([0-9a-f]{64}) [ *](.+)$'
	$expected = @{}
	$sumsFile = Join-Path $work "SHA256SUMS.txt"
	if (-not (Test-Path $sumsFile)) { throw "the release has no SHA256SUMS.txt from CI" }
	foreach ($line in Get-Content $sumsFile) {
		if ($line -match $checksumLine) { $expected[$Matches[2]] = $Matches[1] }
	}
	foreach ($exe in $exes) {
		$have = (Get-FileHash $exe.FullName -Algorithm SHA256).Hash.ToLower()
		if ($expected[$exe.Name] -ne $have) { throw "$($exe.Name) is not what CI built (checksum differs or is missing)" }
	}
	$run = $Run
	if (-not $run) {
		$run = gh run list --workflow release.yml --branch $Tag --limit 1 --json databaseId --jq ".[0].databaseId"
		if ($LASTEXITCODE -ne 0 -or -not $run) { throw "no release.yml run found for $Tag" }
	}
	$ci = Join-Path $work "ci-artifact"
	gh run download $run --name windows --dir $ci
	if ($LASTEXITCODE -ne 0) { throw "couldn't download the build job's windows artifact (run $run)" }
	foreach ($exe in $exes) {
		$built = Join-Path $ci $exe.Name
		if (-not (Test-Path $built)) { throw "$($exe.Name) is not in the build job's artifact" }
		if ((Get-FileHash $built -Algorithm SHA256).Hash -ne (Get-FileHash $exe.FullName -Algorithm SHA256).Hash) {
			throw "$($exe.Name) differs from the build job's artifact: not signing"
		}
	}
	foreach ($exe in $exes) {
		& $signtool.FullName sign /sha1 $Thumbprint /tr $Timestamp /td sha256 /fd sha256 /d "Arctic Launcher" $exe.FullName
		if ($LASTEXITCODE -ne 0) { throw "signing $($exe.Name) failed" }
		& $signtool.FullName verify /pa $exe.FullName
		if ($LASTEXITCODE -ne 0) { throw "$($exe.Name) doesn't verify" }
	}

	gh release upload $Tag @($exes.FullName) --clobber
	if ($LASTEXITCODE -ne 0) { throw "uploading the signed files failed" }

	# The Mac job may have added entries since signing started. Replace only the signed exe hashes.
	gh release download $Tag --pattern SHA256SUMS.txt --dir $work --clobber
	if ($LASTEXITCODE -ne 0) { throw "couldn't refresh SHA256SUMS.txt for $Tag" }
	$lines = @(Get-Content $sumsFile | Where-Object { -not ($_ -match $checksumLine -and $Matches[2] -in $exes.Name) })
	$lines += $exes | ForEach-Object {
		"{0}  {1}" -f (Get-FileHash $_.FullName -Algorithm SHA256).Hash.ToLower(), $_.Name
	}
	$lines = $lines | Sort-Object { $_ -replace $checksumLine, '$2' }
	[IO.File]::WriteAllText($sumsFile, ($lines -join "`n") + "`n")

	gh release upload $Tag $sumsFile --clobber
	if ($LASTEXITCODE -ne 0) { throw "uploading SHA256SUMS.txt failed" }

	# The notes start with a checksum table: rebuild it for the signed files.
	$table = @("### SHA-256", "", "| File | SHA-256 |", "|---|---|") +
		($lines | ForEach-Object { if ($_ -match $checksumLine) { "| ``$($Matches[2])`` | ``$($Matches[1])`` |" } })
	$body = gh release view $Tag --json body --jq .body
	$notes = ($body -join "`n") -replace '(?s)### SHA-256.*?(?=\nCheck a download)', (($table -join "`n") + "`n")
	$notesFile = Join-Path $work "notes.md"
	[IO.File]::WriteAllText($notesFile, $notes)
	gh release edit $Tag --notes-file $notesFile --draft=false
	if ($LASTEXITCODE -ne 0) { throw "publishing the release failed" }
	Write-Host "Signed and published $Tag"

	# The website caches GitHub's release data for an hour; ask it to refresh now. The token is
	# kept outside the repos; without it the site catches up on its own within the hour.
	$tokenFile = Join-Path $env:USERPROFILE ".arctic-release\site-revalidate-token"
	if (Test-Path $tokenFile) {
		$token = (Get-Content $tokenFile -Raw).Trim()
		try {
			Invoke-RestMethod -Method Post -Uri $SiteRevalidate -Headers @{ Authorization = "Bearer $token" } | Out-Null
			Write-Host "arcticlauncher.com refreshed"
		} catch {
			Write-Warning "arcticlauncher.com didn't refresh ($($_.Exception.Message)); it catches up within the hour"
		}
	}
} finally {
	Remove-Item -Recurse -Force $work -ErrorAction SilentlyContinue
}
