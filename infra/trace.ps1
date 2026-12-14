# V0.15: follow one request through every service log.
#   powershell -NoProfile -ExecutionPolicy Bypass -File infra/trace.ps1 -Id <X-Request-Id> [-Logs .local] [-Filter *.log]
# The ID comes from the X-Request-Id response header or the "requestId" field of any API error. The gateway,
# Core, IM, marketing and search print it on their lines; async work (outbox relay, coupon worker, search
# indexer) logs under the ID of the request that started it. Output: one line per hit, grouped by file.
param(
    [Parameter(Mandatory=$true)][string]$Id,
    [string]$Logs='.local',
    [string]$Filter='*.log'
)
$ErrorActionPreference='Stop'
if($Id -notmatch '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'){throw 'Id must be a request UUID'}
$root=Split-Path $PSScriptRoot
$dir=if([IO.Path]::IsPathRooted($Logs)){$Logs}else{Join-Path $root $Logs}
$files=Get-ChildItem $dir -Filter $Filter -Recurse -File
$total=0
foreach($f in $files){
    $hits=Select-String -Path $f.FullName -Pattern $Id -SimpleMatch
    if(!$hits){continue}
    Write-Output "== $($f.FullName.Substring($root.Length+1))"
    foreach($h in $hits){ Write-Output ("  " + $h.Line.Trim()); $total++ }
}
if(!$total){ Write-Output "No log line mentions $Id" ; exit 1 }
Write-Output "$total lines"
