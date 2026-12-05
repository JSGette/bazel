$ErrorActionPreference = 'Stop'
$project = [IO.Path]::GetFullPath((Split-Path -Parent $PSScriptRoot))
$record = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'results\bazel-purge-archive-preservation.json') -Raw | ConvertFrom-Json
if ($record.status -ne 'COMPACT_EVIDENCE_VERIFIED' -or $record.archives.Count -ne 4 -or ($record.archives | Where-Object {$_.retained_files -ne 94})) { throw 'Evidence preservation incomplete' }
$targets = @(
  (Join-Path $project 'work\archived-runtime\native-paging-cd920725.tar.gz'),
  (Join-Path $project 'work\archived-runtime\native-paging-7b1a5d77.tar.gz.incomplete'),
  'D:\CodexTaskStorage\SkyWalker-20261113\archived-runtime\native-paging-7b1a5d77.tar.gz',
  'D:\CodexTaskStorage\SkyWalker-20261113\archived-runtime\native-paging-2ff10938.tar.gz',
  'D:\CodexTaskStorage\SkyWalker-20261113\archived-runtime\native-paging-68209348.tar.gz'
)
$removed = @()
foreach ($target in $targets) {
  $file = Get-Item -LiteralPath $target -Force
  if ($file.FullName -cne $target -or $file.PSIsContainer -or ($file.Attributes -band [IO.FileAttributes]::ReparsePoint)) { throw "Unsafe archive: $target" }
  $removed += @{path=$target; bytes=$file.Length}
  Remove-Item -LiteralPath $target -Force
  if (Test-Path -LiteralPath $target) { throw "Archive remains: $target" }
}
@{status='PURGED'; removed=$removed; compact_evidence='bazel-purge-archived-evidence'; finished_utc=[DateTime]::UtcNow.ToString('o')} | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $PSScriptRoot 'results\bazel-purge-archives-receipt.json') -Encoding utf8
$removed | ConvertTo-Json -Compress
