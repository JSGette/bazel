$ErrorActionPreference = 'Stop'
$source = 'C:\Users\jgett\Documents\Codex\2026-11-13\rea\work\skywalker-runtime.ext4'
$destinationDirectory = 'E:\CodexTaskStorage\SkyWalker-20261113'
$destination = Join-Path $destinationDirectory 'skywalker-runtime.ext4'
$recordPath = 'C:\Users\jgett\Documents\Codex\2026-11-13\rea\work\results\skywalker-runtime-relocation.json'
if ([IO.Path]::GetFullPath($source) -cne $source) { throw 'Unexpected source path' }
if ([IO.Path]::GetFullPath($destination) -cne $destination) { throw 'Unexpected destination path' }
if ((Get-Item -LiteralPath $source).Length -ne 85899345920) { throw 'Unexpected image size' }
if (Test-Path -LiteralPath $destination) { throw 'Destination exists' }
if (Test-Path -LiteralPath $recordPath) { throw 'Relocation record exists' }
$volume = Get-Volume -DriveLetter E
if ($volume.FileSystem -ne 'NTFS' -or $volume.SizeRemaining -lt 100GB) { throw 'Destination capacity insufficient' }
New-Item -ItemType Directory -Path $destinationDirectory -Force | Out-Null
Write-Output 'Hashing stopped runtime image'
$before = (Get-FileHash -LiteralPath $source -Algorithm SHA256).Hash.ToLowerInvariant()
Write-Output 'Copying runtime image to E NVMe'
Copy-Item -LiteralPath $source -Destination $destination
Write-Output 'Verifying runtime copy'
$copied = (Get-FileHash -LiteralPath $destination -Algorithm SHA256).Hash.ToLowerInvariant()
if ($copied -cne $before -or (Get-Item -LiteralPath $destination).Length -ne 85899345920) { throw 'Runtime copy verification failed; source retained' }
$after = (Get-FileHash -LiteralPath $source -Algorithm SHA256).Hash.ToLowerInvariant()
if ($after -cne $before) { throw 'Source changed during relocation; source retained' }
$record = [ordered]@{
    status = 'COPY_VERIFIED_BEFORE_SOURCE_REMOVAL'
    source = $source
    destination = $destination
    linux_destination = '/mnt/e/CodexTaskStorage/SkyWalker-20261113/skywalker-runtime.ext4'
    bytes = 85899345920
    sha256 = $before
    source_unchanged_during_copy = $true
    runtime_mount = '/mnt/skywalker-20261113'
    reason = 'C drive exhaustion during task archive; preserve complete runtime image on E NVMe. Earlier D HDD copy was interrupted before verification; original retained.'
    performance_claim = $false
    utc = [DateTime]::UtcNow.ToString('o')
}
$record | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $recordPath -Encoding utf8NoBOM
# Remove only the verified original file; never recurse or compute a directory deletion.
if ([IO.Path]::GetFullPath($source) -cne 'C:\Users\jgett\Documents\Codex\2026-11-13\rea\work\skywalker-runtime.ext4') { throw 'Unexpected removal target' }
Remove-Item -LiteralPath $source
$record.status = 'RELOCATED_VERIFIED_IMAGE'
$record | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $recordPath -Encoding utf8NoBOM
Write-Output ($record | ConvertTo-Json -Compress)
