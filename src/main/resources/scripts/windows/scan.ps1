# ---------------------------------------------------------------------------
# Guest OS Updates - Windows scan job. Lists applicable Windows Updates
# (honours WSUS / Windows Update for Business configuration on the machine).
# ---------------------------------------------------------------------------
$result = @{
	type = 'scan'; jobId = $GouJobId; success = $false; error = $null
	packageManager = 'windows-update'; hostname = $env:COMPUTERNAME
	os = $null; packages = @(); securityPatchCount = 0; rebootRequired = $false
	warnings = @(); startedAt = $GouStartedAt; finishedAt = $null
}
try {
	Write-GouLog 'Starting Windows Update scan'
	$result.os = Get-GouOsInfo
	$session = Get-GouUpdateSession
	$search = Get-GouSearchResult $session
	$list = @()
	foreach ($u in $search.Updates) { $list += (ConvertTo-GouUpdate $u) }
	$result.packages = $list
	$result.rebootRequired = Test-GouRebootPending
	$result.success = $true
	Write-GouLog ("Scan complete: {0} applicable update(s)" -f $list.Count)
} catch {
	$msg = $_.Exception.Message
	if ($_.Exception.HResult) { $msg = '{0} ({1})' -f $msg, (Format-GouHResult $_.Exception.HResult) }
	$result.error = "Windows Update scan failed: $msg"
	Write-GouLog $result.error
} finally {
	$result.warnings = @($GouWarnings)
	$result.finishedAt = Get-GouNow
	Save-GouResult $result
	Remove-GouTask
}
