$ErrorActionPreference = 'Stop'
$storage = 'E:\CodexTaskStorage\SkyWalker-20261113'
$original = Join-Path $storage 'skywalker-runtime.ext4'
$compact = Join-Path $storage 'skywalker-runtime-compact.ext4'
$backup = Join-Path $storage 'skywalker-runtime-before-purge-compaction.ext4'
$receipt = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'results\bazel-purge-runtime-compaction.json') -Raw | ConvertFrom-Json
if ($receipt.status -ne 'COPIED_VERIFIED_DETACHED') { throw 'Compact copy is not verified and detached' }
foreach ($path in @($original, $compact)) {
  $item = Get-Item -LiteralPath $path -Force
  if ($item.FullName -cne $path -or $item.DirectoryName -cne $storage -or $item.PSIsContainer -or ($item.Attributes -band [IO.FileAttributes]::ReparsePoint)) { throw "Unsafe image: $path" }
}
if ((Get-Item -LiteralPath $original).Length -ne 80GB -or (Get-Item -LiteralPath $compact).Length -ne 8GB -or (Test-Path -LiteralPath $backup)) { throw 'Unexpected image sizes or existing backup' }
Move-Item -LiteralPath $original -Destination $backup
try { Move-Item -LiteralPath $compact -Destination $original }
catch { Move-Item -LiteralPath $backup -Destination $original; throw }
@{status='SWAPPED_OLD_IMAGE_RETAINED'; image=$original; backup=$backup; bytes=(Get-Item -LiteralPath $original).Length} | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $PSScriptRoot 'results\bazel-purge-runtime-swap.json') -Encoding utf8
