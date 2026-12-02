# ---------------------------------------------------------------------------
# Guest OS Updates - Windows apply job. Downloads and installs updates and
# optionally restarts. Variables supplied by the header:
#   $GouSecurityOnly  [bool]     security/critical updates only
#   $GouExcludes      [string[]] KB numbers, update IDs or title fragments to skip
#   $GouIncludes      [string[]] when non-empty, only these KBs/update IDs are installed
#   $GouReboot        never | ifRequired | always
# ---------------------------------------------------------------------------
$ResultCodes = @{ 0 = 'notStarted'; 1 = 'inProgress'; 2 = 'succeeded'; 3 = 'succeededWithErrors'; 4 = 'failed'; 5 = 'aborted' }
$result = @{
	type = 'apply'; jobId = $GouJobId; success = $false; exitCode = 1; error = $null
	packageManager = 'windows-update'; os = $null; securityOnly = [bool]$GouSecurityOnly; rebootPolicy = $GouReboot
	updates = @(); installed = @(); failed = @(); skipped = @()
	rebootRequired = $false; rebootScheduled = $false; retryAfterReboot = $false
	errors = @(); warnings = @(); logTail = ''; startedAt = $GouStartedAt; finishedAt = $null
}
$errors = New-Object System.Collections.ArrayList
try {
	Write-GouLog 'Starting Windows Update install'
	$result.os = Get-GouOsInfo
	$session = Get-GouUpdateSession
	$search = Get-GouSearchResult $session
	$toInstall = New-Object -ComObject Microsoft.Update.UpdateColl
	$infos = @()
	$skipped = @()
	foreach ($u in $search.Updates) {
		$info = ConvertTo-GouUpdate $u
		$reason = $null
		if ($GouIncludes -and $GouIncludes.Count -gt 0 -and -not (Test-GouMatch $info $GouIncludes)) { $reason = 'not selected' }
		elseif ($GouExcludes -and (Test-GouMatch $info $GouExcludes)) { $reason = 'excluded' }
		elseif ($GouSecurityOnly -and -not $info.security) { $reason = 'not a security update' }
		elseif ($u.InstallationBehavior.CanRequestUserInput) { $reason = 'requires user input' }
		if ($reason) {
			$skipped += @{ name = $info.name; kb = $info.kb; reason = $reason }
			continue
		}
		if (-not $u.EulaAccepted) { $u.AcceptEula() }
		[void]$toInstall.Add($u)
		$infos += $info
	}
	$result.skipped = $skipped
	Write-GouLog ("{0} update(s) selected, {1} skipped" -f $toInstall.Count, $skipped.Count)

	if ($toInstall.Count -eq 0) {
		$result.success = $true
		$result.exitCode = 0
	} else {
		$installer = $session.CreateUpdateInstaller()
		if ($installer.RebootRequiredBeforeInstallation) {
			$result.retryAfterReboot = $true
			throw 'A restart is pending from an earlier installation and must complete before more updates can be installed.'
		}

		Write-GouLog 'Downloading updates'
		$downloader = $session.CreateUpdateDownloader()
		$downloader.Updates = $toInstall
		$dl = $downloader.Download()
		$ready = New-Object -ComObject Microsoft.Update.UpdateColl
		$readyInfos = @()
		for ($i = 0; $i -lt $toInstall.Count; $i++) {
			$u = $toInstall.Item($i)
			if ($u.IsDownloaded) { [void]$ready.Add($u); $readyInfos += $infos[$i]; continue }
			$r = $dl.GetUpdateResult($i)
			$entry = @{ name = $infos[$i].name; kb = $infos[$i].kb; phase = 'download'; result = $ResultCodes[[int]$r.ResultCode]; hresult = (Format-GouHResult $r.HResult) }
			$result.failed += $entry
			[void]$errors.Add(('Download failed: {0} ({1})' -f $entry.name, $entry.hresult))
		}

		if ($ready.Count -gt 0) {
			Write-GouLog ("Installing {0} update(s)" -f $ready.Count)
			$installer.Updates = $ready
			$inst = $installer.Install()
			for ($i = 0; $i -lt $ready.Count; $i++) {
				$r = $inst.GetUpdateResult($i)
				$code = [int]$r.ResultCode
				$entry = @{ name = $readyInfos[$i].name; kb = $readyInfos[$i].kb; phase = 'install'; result = $ResultCodes[$code]; hresult = (Format-GouHResult $r.HResult); rebootRequired = [bool]$r.RebootRequired }
				$result.updates += $entry
				if ($code -eq 2 -or $code -eq 3) { $result.installed += $entry }
				else {
					$result.failed += $entry
					[void]$errors.Add(('Install {0}: {1} ({2})' -f $entry.result, $entry.name, $entry.hresult))
				}
			}
			$result.rebootRequired = [bool]$inst.RebootRequired
		}
		$result.success = ($result.failed.Count -eq 0)
		$result.exitCode = $(if ($result.success) { 0 } else { 1 })
		if (-not $result.success) { $result.error = ('{0} update(s) failed to install' -f $result.failed.Count) }
	}
} catch {
	$msg = $_.Exception.Message
	if ($_.Exception.HResult) { $msg = '{0} ({1})' -f $msg, (Format-GouHResult $_.Exception.HResult) }
	$result.error = "Windows Update install failed: $msg"
	[void]$errors.Add($result.error)
	Write-GouLog $result.error
}

try { $result.rebootRequired = [bool]$result.rebootRequired -or (Test-GouRebootPending) } catch { }

$wantReboot = $false
if ($GouReboot -eq 'always' -and ($result.success -or $result.retryAfterReboot)) { $wantReboot = $true }
elseif ($GouReboot -eq 'ifRequired' -and $result.rebootRequired -and ($result.success -or $result.retryAfterReboot -or $result.installed.Count -gt 0)) { $wantReboot = $true }
if ($wantReboot) {
	try {
		& shutdown.exe /r /t 60 /d p:2:17 /c 'Guest OS Updates: restarting to complete Windows Updates' 2>&1 | Out-Null
		if ($LASTEXITCODE -eq 0) { $result.rebootScheduled = $true; Write-GouLog 'Restart scheduled in 60 seconds' }
		else { [void]$errors.Add("shutdown.exe returned $LASTEXITCODE") }
	} catch { [void]$errors.Add("Unable to schedule restart: $($_.Exception.Message)") }
}

$result.errors = @($errors)
$result.warnings = @($GouWarnings)
try { $result.logTail = ((Get-Content -Path $GouLogPath -Tail 80 -ErrorAction Stop) -join "`n") } catch { }
$result.finishedAt = Get-GouNow
Save-GouResult $result
Remove-GouTask
