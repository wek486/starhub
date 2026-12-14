# V0.15 versioned deploy with automatic rollback for one StarHub service (core, gateway, im, marketing, search).
#   powershell -NoProfile -ExecutionPolicy Bypass -File infra/deploy.ps1 -Service core -Jar server/core/target/core-1.0-SNAPSHOT.jar -Port 8100
#   powershell ... infra/deploy.ps1 -Service core -Port 8100 -Rollback       # back to the previous release
# Each deploy copies the jar into <State>/<service>/releases/<utc>-<sha8>.jar, stops the running release,
# starts the new one and waits for its health URL. If the new release does not become healthy within
# -Seconds, it is stopped and the previous release is started again (exit code 2 = rolled back).
# The service's own settings (DB_URL, keys, ...) come from the caller's environment, as with start.ps1.
# Single instance: there is a short gap while the process restarts. Database migrations must stay
# backward compatible (add columns/tables only) so the previous release can run on the new schema.
param(
    [Parameter(Mandatory=$true)][ValidateSet('core','gateway','im','marketing','search')][string]$Service,
    [Parameter(Mandatory=$true)][int]$Port,
    [string]$Jar,
    [switch]$Rollback,
    [string]$Health,
    [string]$JavaArgs='-Xmx384m -Dserver.address=127.0.0.1',
    [string]$AppArgs='',
    [int]$Seconds=90,
    [string]$State='.local/deploy'
)
$ErrorActionPreference='Stop'
Set-Location (Split-Path $PSScriptRoot)
if(!$Health -and $Service -eq 'search'){throw 'Pass -Health for search (it has no public health URL)'}
if(!$Health){
    $Health=switch($Service){ 'im' {"http://127.0.0.1:$Port/api/v1/im/health"} 'marketing' {"http://127.0.0.1:$Port/api/v1/marketing/health"} default {"http://127.0.0.1:$Port/api/v1/ping"} }
}
$home2=Join-Path $State $Service
$releases=Join-Path $home2 'releases'
New-Item -ItemType Directory -Force $releases | Out-Null
$stateFile=Join-Path $home2 'state.json'
$logFile=Join-Path $home2 'deploy.log'
$st=if(Test-Path $stateFile){Get-Content $stateFile -Raw | ConvertFrom-Json}else{[pscustomobject]@{current=$null;previous=$null;pid=$null;started=$null}}
function Write-Log([string]$line){ $l="$((Get-Date).ToUniversalTime().ToString('o')) $Service $line"; Add-Content $logFile $l -Encoding UTF8; Write-Host $l }
function Save-State { $st | ConvertTo-Json | Set-Content $stateFile -Encoding UTF8 }
function Stop-Release {
    if($st.pid){
        $p=Get-Process -Id $st.pid -ErrorAction SilentlyContinue
        # Only a process we started (same start time), never whatever reused the PID.
        if($p -and $p.StartTime.ToFileTimeUtc() -eq [long]$st.started){ $p.Kill(); $p.WaitForExit(15000) | Out-Null }
    }
    $st.pid=$null; $st.started=$null
    for($i=0;$i -lt 40 -and (Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue);$i++){Start-Sleep -Milliseconds 250}
}
$javaHome=& { $ErrorActionPreference='Continue'; (java -XshowSettings:properties -version 2>&1 | ForEach-Object { "$_" } | Select-String '^\s*java.home = ').ToString().Split('=',2)[1].Trim() }
function Start-Release([string]$name){
    $path=(Resolve-Path (Join-Path $releases $name)).Path
    $p=Start-Process "$javaHome/bin/java.exe" -ArgumentList "$JavaArgs -jar `"$path`" --server.port=$Port $AppArgs" -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput (Join-Path $home2 "$name.log") -RedirectStandardError (Join-Path $home2 "$name.err")
    $null=$p.Handle  # keeps ExitCode readable
    $st.pid=$p.Id; $st.started=$p.StartTime.ToFileTimeUtc()
    Save-State
    for($i=0;$i -lt $Seconds*2;$i++){
        if($p.HasExited){ $script:why="process exited with code $($p.ExitCode)"; return $false }
        try { if((Invoke-WebRequest $Health -UseBasicParsing -TimeoutSec 2).StatusCode -eq 200){ return $true } } catch {}
        Start-Sleep -Milliseconds 500
    }
    $script:why="no healthy answer from $Health within $Seconds s"
    return $false
}

if($Rollback){
    if(!$st.previous){throw 'No previous release to roll back to'}
    $target=$st.previous
    Write-Log "ROLLBACK requested $($st.current) -> $target"
} else {
    if(!$Jar -or !(Test-Path $Jar)){throw 'Pass -Jar <path> (or -Rollback)'}
    $sha=(Get-FileHash $Jar -Algorithm SHA256).Hash.Substring(0,8).ToLowerInvariant()
    $target="$((Get-Date).ToUniversalTime().ToString('yyyyMMdd-HHmmss'))-$sha.jar"
    Copy-Item $Jar (Join-Path $releases $target)
    Write-Log "DEPLOY $target (from $Jar)"
}
$from=$st.current
if(!$from -and (Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue)){throw "Port $Port is used by a process this script did not start"}
Stop-Release
if(Start-Release $target){
    if($target -ne $from){ $st.previous=$from }
    $st.current=$target
    Save-State
    Write-Log "HEALTHY $target"
    exit 0
}
Write-Log "UNHEALTHY $target ($why); see $(Join-Path $home2 "$target.log")"
Stop-Release
if(!$from){ Save-State; Write-Log 'NO PREVIOUS RELEASE: service is down'; exit 3 }
if(Start-Release $from){
    $st.current=$from
    Save-State
    Write-Log "ROLLED BACK to $from"
    exit 2
}
Save-State
Write-Log "ROLLBACK FAILED: $from is not healthy either"
exit 4
