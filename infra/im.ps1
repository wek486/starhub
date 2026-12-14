param([switch]$Stop,[switch]$Nacos)
# V0.9: start or stop the IM service alone (for example to restart it after a crash) while the rest of
# the stack started by infra/start.ps1 keeps running. Secrets are read from .local and passed only
# through this process environment; nothing is printed. Windows PowerShell 5.1 or PowerShell 7.
$ErrorActionPreference='Stop'
$root=Split-Path $PSScriptRoot
$state=Join-Path $root '.local'
$pidFile=Join-Path $state 'im.pid'
if(Test-Path $pidFile){
    $number,$stamp=(Get-Content $pidFile).Split(' ')
    $proc=Get-Process -Id $number -ErrorAction SilentlyContinue
    if($proc -and $proc.StartTime.ToFileTimeUtc() -eq [long]$stamp){
        if(!$Stop){throw 'IM is already running (see .local/im.pid)'}
        Stop-Process -InputObject $proc
        $proc.WaitForExit(10000) | Out-Null
    }
    Remove-Item -LiteralPath $pidFile
}
if($Stop){return}
if(Get-NetTCPConnection -LocalPort 8140 -State Listen -ErrorAction SilentlyContinue){throw 'Port 8140 busy'}
if(!(Test-Path "$root/server/im/target/im-1.0-SNAPSHOT.jar")){throw 'Build first: infra/build.ps1'}
$names='IM_DB_URL','IM_DB_USER','IM_DB_PASSWORD','STARHUB_JWT_KEY','STARHUB_INTERNAL_KEY','SPRING_PROFILES_ACTIVE','STARHUB_NACOS_ADDR','STARHUB_NACOS_USERNAME','STARHUB_NACOS_PASSWORD'
$previous=@{}
foreach($name in $names){$previous[$name]=[Environment]::GetEnvironmentVariable($name)}
function Read-LocalKey($name){
    $file=Join-Path $state "$name.key"
    if(!(Test-Path $file)){throw "Missing .local/$name.key. Run infra/start.ps1 once."}
    (Get-Content $file -Raw).Trim()
}
try {
    $env:IM_DB_URL='jdbc:mysql://127.0.0.1:13306/starhub_im?allowPublicKeyRetrieval=true&sslMode=DISABLED&connectionTimeZone=UTC'
    $env:IM_DB_USER='starhub_im'
    $env:IM_DB_PASSWORD=Read-LocalKey 'im-db'
    $env:STARHUB_JWT_KEY=Read-LocalKey 'jwt'
    $env:STARHUB_INTERNAL_KEY=Read-LocalKey 'internal'
    $env:SPRING_PROFILES_ACTIVE=$null
    if($Nacos){
        $env:SPRING_PROFILES_ACTIVE='nacos'
        $env:STARHUB_NACOS_ADDR='127.0.0.1:8848'
        $env:STARHUB_NACOS_USERNAME='nacos'
        $env:STARHUB_NACOS_PASSWORD=Read-LocalKey 'nacos'
    }
    # Windows PowerShell 5.1 turns java's stderr into a terminating error under 'Stop'.
    $homeLine=& { $ErrorActionPreference='Continue'; (java -XshowSettings:properties -version 2>&1 | ForEach-Object { "$_" } | Select-String '^\s*java.home = ').ToString() }
    $java=Join-Path ($homeLine.ToString().Split('=',2)[1].Trim()) 'bin/java.exe'
    $proc=Start-Process $java -ArgumentList '-Xmx256m -Dserver.address=127.0.0.1 -jar server/im/target/im-1.0-SNAPSHOT.jar' -WorkingDirectory $root -WindowStyle Hidden -PassThru -RedirectStandardOutput "$state/im.log" -RedirectStandardError "$state/im.err"
    "$($proc.Id) $($proc.StartTime.ToFileTimeUtc())" | Set-Content $pidFile
} finally {
    foreach($name in $names){[Environment]::SetEnvironmentVariable($name,$previous[$name])}
}
for($n=0;$n -lt 60;$n++){
    try {
        $health=Invoke-RestMethod 'http://127.0.0.1:8140/api/v1/im/health' -TimeoutSec 3
        if($health.data.status -eq 'UP'){Write-Host 'IM: UP on 127.0.0.1:8140'; return}
    } catch {}
    if($proc.HasExited){throw 'IM stopped. Inspect .local/im.log'}
    Start-Sleep 1
}
throw 'IM health check failed. Inspect .local/im.log'
