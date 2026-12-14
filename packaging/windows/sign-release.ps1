# Sign a release's Windows downloads with the Certum code signing certificate, then publish it.
#
# Usage (SimplySign Desktop connected, from the repo):
#     powershell -File packaging\windows\sign-release.ps1 v0.3.0-beta.4
# The script waits for mac-assets before uploading. Use -SkipMacWait for emergencies.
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
	[string]$Run = "",
	[switch]$SkipMacWait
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
	$signedHashes = @{}
	foreach ($exe in $exes) {
		& $signtool.FullName sign /sha1 $Thumbprint /tr $Timestamp /td sha256 /fd sha256 /d "Arctic Launcher" $exe.FullName
		if ($LASTEXITCODE -ne 0) { throw "signing $($exe.Name) failed" }
		& $signtool.FullName verify /pa $exe.FullName
		if ($LASTEXITCODE -ne 0) { throw "$($exe.Name) doesn't verify" }
		$signedHashes[$exe.Name] = (Get-FileHash $exe.FullName -Algorithm SHA256).Hash.ToLower()
	}

	if ($SkipMacWait) {
		Write-Warning "Skipping the mac-assets wait. Concurrent Mac uploads can overwrite the checksums or notes."
	} else {
		# The Mac job updates the notes after uploading its manifests. Wait for the job itself.
		Write-Host "Waiting up to 40 minutes for mac-assets in release run $run to finish updating $Tag."
		$wait = [Diagnostics.Stopwatch]::StartNew()
		$macJob = $null
		while ($wait.Elapsed.TotalMinutes -lt 40) {
			$jobs = gh run view $run --json jobs
			if ($LASTEXITCODE -eq 0) {
				$macJob = (ConvertFrom-Json ($jobs -join "`n")).jobs | Where-Object {
					$_.name -eq "mac-assets" -and $_.status -eq "completed"
				}
				if ($macJob) { break }
			}
			Start-Sleep -Seconds 15
		}
		if (-not $macJob) {
			throw "Timed out waiting for mac-assets in run $run. Use -SkipMacWait only in an emergency."
		}
		if ($macJob.conclusion -ne "success") {
			throw "mac-assets finished with $($macJob.conclusion) in run $run. Retry the job or use -SkipMacWait in an emergency."
		}
	}

	gh release upload $Tag @($exes.FullName) --clobber
	if ($LASTEXITCODE -ne 0) { throw "uploading the signed files failed" }

	# Replace only the Windows hashes in the current download manifest. The unsigned hashes record the CI build.
	gh release download $Tag --pattern SHA256SUMS.txt --pattern SHA256SUMS-unsigned.txt --dir $work --clobber
	if ($LASTEXITCODE -ne 0) { throw "couldn't refresh the checksum manifests for $Tag" }
	$lines = Get-Content $sumsFile | ForEach-Object {
		if ($_ -match $checksumLine -and $signedHashes.ContainsKey($Matches[2])) {
			"{0}  {1}" -f $signedHashes[$Matches[2]], $Matches[2]
		} else { $_ }
	}
	[IO.File]::WriteAllText($sumsFile, ($lines -join "`n") + "`n")

	gh release upload $Tag $sumsFile --clobber
	if ($LASTEXITCODE -ne 0) { throw "uploading SHA256SUMS.txt failed" }

	$verifier = ".github/scripts/verify-release-checksums.sh"
	$verifyOptions = @()
	if (-not $SkipMacWait) { $verifyOptions = @("--with-macos") }
	$bash = Join-Path $env:ProgramFiles "Git\bin\bash.exe"
	if (-not (Test-Path $bash)) { $bash = (Get-Command bash -CommandType Application -ErrorAction SilentlyContinue).Source }
	$canVerify = $false
	if ($bash) {
		try {
			& $bash -c 'type -P gh awk mktemp rm >/dev/null && test -r .github/scripts/verify-release-checksums.sh' *> $null
			$canVerify = $LASTEXITCODE -eq 0
		} catch { $canVerify = $false }
	}
	if ($canVerify) {
		& $bash $verifier $Tag @verifyOptions
		if ($LASTEXITCODE -ne 0) { throw "release checksum verification failed for $Tag" }
	} else {
		$verifyCommand = "bash $verifier '$($Tag.Replace("'", "'\''"))'"
		if ($verifyOptions) { $verifyCommand += " $verifyOptions" }
		Write-Warning "Run from the repo in Bash to verify the release: $verifyCommand"
	}

	# The notes start with a checksum table: rebuild it for the signed files.
	$table = @("### SHA-256", "", "| File | SHA-256 |", "|---|---|") +
		($lines | ForEach-Object { if ($_ -match $checksumLine) { "| ``$($Matches[2])`` | ``$($Matches[1])`` |" } })
	$body = gh release view $Tag --json body --jq .body
	if ($LASTEXITCODE -ne 0) { throw "couldn't refresh release notes for $Tag" }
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
