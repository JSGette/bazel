$ErrorActionPreference = 'Stop'
$targets = @('C:\Users\jgett\_bazel_jgett', 'C:\Users\jgett\Documents\Codex\2026-11-07\i-wan\work\datadog-cache\repo-contents')
$rows = @()
foreach ($target in $targets) {
  if (-not (Test-Path -LiteralPath $target)) { continue }
  $root = Get-Item -LiteralPath $target -Force
  if ($root.FullName -cne $target -or ($root.Attributes -band [IO.FileAttributes]::ReparsePoint)) { throw "Unsafe root: $target" }
  $stack = [Collections.Generic.Stack[string]]::new()
  $stack.Push($target)
  [long]$bytes = 0; [long]$files = 0; [long]$links = 0; [long]$dirs = 0
  while ($stack.Count) {
    $directory = $stack.Pop()
    foreach ($entry in [IO.DirectoryInfo]::new($directory).EnumerateFileSystemInfos()) {
      if ($entry.Attributes -band [IO.FileAttributes]::ReparsePoint) { $links++; continue }
      if ($entry.Attributes -band [IO.FileAttributes]::Directory) { $dirs++; $stack.Push($entry.FullName) }
      else { $bytes += $entry.Length; $files++ }
    }
  }
  $row = [pscustomobject]@{ path=$target; logical_bytes=$bytes; files=$files; directories=$dirs; links_not_followed=$links }
  $rows += $row
  $row | ConvertTo-Json -Compress
}
$record = @{ status='INVENTORIED_NOT_DELETED'; targets=$rows; volumes_before=@(Get-Volume -DriveLetter C,D,E | Select-Object DriveLetter,SizeRemaining,Size) }
$destination = Join-Path $PSScriptRoot 'results\bazel-purge-windows-plan.json'
if (Test-Path -LiteralPath $destination) { throw 'Plan already exists' }
$record | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $destination -Encoding utf8
