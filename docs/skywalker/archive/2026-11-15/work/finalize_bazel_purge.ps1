$ErrorActionPreference = 'Stop'
$results = Join-Path $PSScriptRoot 'results'
$compaction = Get-Content -LiteralPath (Join-Path $results 'bazel-purge-runtime-compaction.json') -Raw | ConvertFrom-Json
if ($compaction.status -ne 'COMPACTED_REMOUNTED_VERIFIED' -or -not $compaction.preserved_file_hashes_verified) { throw 'Compaction final verification missing' }
$target = 'E:\CodexTaskStorage\SkyWalker-20261113\skywalker-runtime-before-purge-compaction.ext4'
$item = Get-Item -LiteralPath $target -Force
if ($item.FullName -cne $target -or $item.DirectoryName -cne 'E:\CodexTaskStorage\SkyWalker-20261113' -or $item.PSIsContainer -or $item.Length -ne 80GB -or ($item.Attributes -band [IO.FileAttributes]::ReparsePoint)) { throw 'Unsafe retired image target' }
Remove-Item -LiteralPath $target -Force
if (Test-Path -LiteralPath $target) { throw 'Retired image remains' }
$before = (Get-Content -LiteralPath (Join-Path $results 'bazel-purge-windows-plan.json') -Raw | ConvertFrom-Json).volumes_before
$after = @(Get-Volume -DriveLetter C,D,E | Select-Object DriveLetter,SizeRemaining,Size)
@{status='RETIRED_IMAGE_PURGED'; retired_image=$target; retired_image_bytes=80GB; replacement_image_bytes=8GB; net_image_file_reduction_bytes=72GB; volumes_before=$before; volumes_after=$after; finished_utc=[DateTime]::UtcNow.ToString('o')} | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath (Join-Path $results 'bazel-purge-host-space.json') -Encoding utf8
$after | ConvertTo-Json
