$ErrorActionPreference = 'Stop'
$allowed = @('C:\Users\jgett\_bazel_jgett', 'C:\Users\jgett\Documents\Codex\2026-11-07\i-wan\work\datadog-cache\repo-contents')
$plan = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'results\bazel-purge-windows-plan.json') -Raw | ConvertFrom-Json
$receiptPath = Join-Path $PSScriptRoot 'results\bazel-purge-windows-receipt.json'
if (Test-Path -LiteralPath $receiptPath) { throw 'Receipt already exists' }
$processes = Get-CimInstance Win32_Process
foreach ($target in $plan.targets.path) {
  if ($target -cnotin $allowed) { throw "Unexpected target: $target" }
  $root = Get-Item -LiteralPath $target -Force
  if ($root.FullName -cne $target -or ($root.Attributes -band [IO.FileAttributes]::ReparsePoint)) { throw "Unsafe root: $target" }
  if ($processes | Where-Object { ($_.ExecutablePath -and $_.ExecutablePath.StartsWith($target, [StringComparison]::OrdinalIgnoreCase)) -or ($_.CommandLine -and $_.CommandLine.Contains($target)) }) { throw "Live Windows reference: $target" }
}

function Remove-ValidatedTree([string]$Path, [string]$Root) {
  $resolved = [IO.Path]::GetFullPath($Path)
  if ($resolved -cne $Root -and -not $resolved.StartsWith($Root + '\', [StringComparison]::Ordinal)) { throw "Outside root: $resolved" }
  $item = Get-Item -LiteralPath $resolved -Force
  if ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) {
    # Delete the link itself without enumerating or following its target.
    if ($item.PSIsContainer) { [IO.Directory]::Delete($resolved) } else { Remove-Item -LiteralPath $resolved -Force }
  } elseif ($item.PSIsContainer) {
    foreach ($entry in [IO.DirectoryInfo]::new($resolved).EnumerateFileSystemInfos()) { Remove-ValidatedTree $entry.FullName $Root }
    Remove-Item -LiteralPath $resolved -Force
  } else { Remove-Item -LiteralPath $resolved -Force }
}
$removed = @()
foreach ($row in $plan.targets) {
  Write-Output "Deleting $($row.path)"
  Remove-ValidatedTree $row.path $row.path
  if (Test-Path -LiteralPath $row.path) { throw "Still present: $($row.path)" }
  $removed += $row
  @{ status='PURGE_RUNNING'; removed=$removed } | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $receiptPath -Encoding utf8
}
@{ status='PURGED'; removed=$removed; volumes_before=$plan.volumes_before; volumes_after=@(Get-Volume -DriveLetter C,D,E | Select-Object DriveLetter,SizeRemaining,Size); finished_utc=[DateTime]::UtcNow.ToString('o') } | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $receiptPath -Encoding utf8
