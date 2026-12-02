# ---------------------------------------------------------------------------
# Guest OS Updates - shared Windows helpers.
# Prepended (after the generated variable header) to scan.ps1 / apply.ps1.
# Runs as SYSTEM from a one-off scheduled task, because the Windows Update
# Agent refuses to download/install over remote (WinRM) sessions.
# Keep this file ASCII only: Windows PowerShell 5.1 reads BOM-less files as ANSI.
# ---------------------------------------------------------------------------
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

$GouResultPath = Join-Path $GouStateDir ("{0}.json" -f $GouJobId)
$GouLogPath    = Join-Path $GouStateDir ("{0}.log" -f $GouJobId)
$GouTaskName   = "GuestOsUpdates-$GouJobId"
$GouStartedAt  = (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ')
$GouWarnings   = New-Object System.Collections.ArrayList

Set-Content -Path (Join-Path $GouStateDir ("{0}.pid" -f $GouJobId)) -Value $PID -Encoding ASCII

function Write-GouLog([string]$Message) {
	$line = '{0} {1}' -f (Get-Date).ToString('s'), $Message
	Add-Content -Path $GouLogPath -Value $line -Encoding UTF8
}

function Add-GouWarning([string]$Message) {
	[void]$GouWarnings.Add($Message)
	Write-GouLog "WARN: $Message"
}

function Get-GouNow { (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ') }

function Save-GouResult($Result) {
	$json = ConvertTo-Json -InputObject $Result -Depth 8 -Compress
	$tmp = "$GouResultPath.tmp"
	[IO.File]::WriteAllText($tmp, $json, (New-Object System.Text.UTF8Encoding($false)))
	Move-Item -Path $tmp -Destination $GouResultPath -Force
}

function Remove-GouTask {
	try { & schtasks.exe /Delete /TN $GouTaskName /F 2>&1 | Out-Null } catch { }
}

function Get-GouOsInfo {
	try { $os = Get-CimInstance -ClassName Win32_OperatingSystem } catch { $os = Get-WmiObject -Class Win32_OperatingSystem }
	$lastBoot = $null
	try {
		if ($os.LastBootUpTime -is [DateTime]) { $lastBoot = $os.LastBootUpTime.ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ') }
		else { $lastBoot = ([Management.ManagementDateTimeConverter]::ToDateTime($os.LastBootUpTime)).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ') }
	} catch { }
	return @{
		id       = 'windows'
		name     = [string]$os.Caption
		version  = [string]$os.Version
		build    = [string]$os.BuildNumber
		arch     = [string]$os.OSArchitecture
		kernel   = [string]$os.Version
		lastBoot = $lastBoot
	}
}

function Test-GouRebootPending {
	$keys = @(
		'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Component Based Servicing\RebootPending',
		'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\WindowsUpdate\Auto Update\RebootRequired'
	)
	foreach ($k in $keys) { if (Test-Path $k) { return $true } }
	try {
		$pfro = Get-ItemProperty -Path 'HKLM:\SYSTEM\CurrentControlSet\Control\Session Manager' -Name PendingFileRenameOperations -ErrorAction Stop
		if ($pfro.PendingFileRenameOperations) { return $true }
	} catch { }
	return $false
}

function Get-GouUpdateSession {
	$session = New-Object -ComObject Microsoft.Update.Session
	$session.ClientApplicationID = 'Morpheus Guest OS Updates'
	return $session
}

function Get-GouSearchResult($Session) {
	$searcher = $Session.CreateUpdateSearcher()
	return $searcher.Search("IsInstalled=0 and IsHidden=0 and Type='Software'")
}

function ConvertTo-GouUpdate($Update) {
	$cats = @()
	foreach ($c in $Update.Categories) { $cats += [string]$c.Name }
	$kbs = @()
	foreach ($kb in $Update.KBArticleIDs) { $kbs += ('KB' + [string]$kb) }
	$severity = [string]$Update.MsrcSeverity
	$security = ($cats -contains 'Security Updates') -or ($cats -contains 'Critical Updates') -or ($severity -ne '')
	return @{
		name      = [string]$Update.Title
		updateId  = [string]$Update.Identity.UpdateID
		kb        = ($kbs -join ',')
		current   = ''
		available = ($kbs -join ',')
		arch      = ''
		repo      = ($cats -join ', ')
		severity  = $severity
		security  = [bool]$security
		sizeBytes = [long]$Update.MaxDownloadSize
		downloaded = [bool]$Update.IsDownloaded
		rebootBehavior = [int]$Update.InstallationBehavior.RebootBehavior
	}
}

function Test-GouMatch($Info, [string[]]$Patterns) {
	foreach ($p in $Patterns) {
		if ([string]::IsNullOrWhiteSpace($p)) { continue }
		$t = $p.Trim()
		if ($t -match '^(KB)?\d{5,8}$') {
			$kbId = 'KB' + ($t -replace '^KB', '')
			if ((',' + $Info.kb + ',').ToUpper().Contains(',' + $kbId.ToUpper() + ',')) { return $true }
		} elseif ($t -eq $Info.updateId) {
			return $true
		} elseif ($Info.name.ToLower().Contains($t.ToLower())) {
			return $true
		}
	}
	return $false
}

function Format-GouHResult($HResult) {
	try { return ('0x{0:X8}' -f [int]$HResult) } catch { return [string]$HResult }
}
