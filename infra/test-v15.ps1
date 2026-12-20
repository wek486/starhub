# V0.15 isolated acceptance: a clean environment built only from the repository's SQL files, core flows
# through the gateway, one request ID followed across gateway / Core / IM / marketing / RabbitMQ worker,
# backup -> restore into new schemas -> switch the services over, and a deploy drill (bad release rolled
# back automatically, good release, manual rollback). Core is run by infra/deploy.ps1 the whole time.
#   powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v15.ps1 [-ServerRoot <copy>/server]
# Needs MySQL 13306 (.local/db.key) and the native RabbitMQ on 5673 (infra/native-start.ps1).
# Creates and later removes only its own resources, also when a step fails:
#   MySQL     shv15<hex16> (Core), ...m (marketing), ...i (IM), their restored copies ...r / ...mr / ...ir,
#             and one account per schema family
#   RabbitMQ  vhost shv15<hex16> (guest gets access to starhub.* in it only)
#   Redis     its own redis-server on 16389 without persistence
#   Ports     8089 gateway, 8121 core, 8137 marketing, 8145 IM, 16389 Redis
#   Files     .local/v15-*.log|err, .local/v15-deploy (kept for inspection), .local/v15-backups (removed)
# Never touches starhub_demo, starhub_marketing, starhub_im, Redis 16379, the '/' vhost, ES, OSS.
param([string]$ServerRoot='server')
$ErrorActionPreference='Stop'
$OutputEncoding=New-Object System.Text.UTF8Encoding $false
Set-Location (Split-Path $PSScriptRoot)
$ports=8089,8121,8137,8145,16389
if(Get-NetTCPConnection -State Listen -LocalPort $ports -ErrorAction SilentlyContinue){throw "Test ports busy: $($ports -join ',')"}
if(!(Get-NetTCPConnection -State Listen -LocalPort 13306 -ErrorAction SilentlyContinue)){throw 'MySQL 13306 is not listening.'}
if(!(Get-NetTCPConnection -State Listen -LocalPort 5673 -ErrorAction SilentlyContinue)){throw 'RabbitMQ 5673 is not listening: run infra/native-start.ps1'}
if(!(Test-Path .local/db.key)){throw 'Missing .local/db.key for MySQL 13306'}
foreach($jar in 'core','gateway','im','marketing'){
    if(!(Test-Path "$ServerRoot/$jar/target/$jar-1.0-SNAPSHOT.jar")){throw "Missing $jar jar in $ServerRoot"}
}
$ctl='.local/rabbitmq/rabbitmq_server-4.0.7/sbin/rabbitmqctl.bat'
if(!(Test-Path $ctl)){throw 'Missing local RabbitMQ (infra/native-start.ps1)'}
$env:ERLANG_HOME=(Resolve-Path .local).Path+'\otp'
$env:RABBITMQ_NODENAME='starhub@localhost'

$schema='shv15'+[guid]::NewGuid().ToString('N').Substring(0,16)
$mkt=$schema+'m'
$imdb=$schema+'i'
$deployState='.local/v15-deploy'
$backups='.local/v15-backups'
function Invoke-RootSql([string]$query) {
    $previous=$env:MYSQL_PWD
    try {
        $env:MYSQL_PWD=(Get-Content .local/db.key -Raw).Trim()
        $query | mysql --no-defaults --protocol=TCP '-h127.0.0.1' -P13306 -uroot --default-character-set=utf8mb4 -N -B
        if($LASTEXITCODE){throw 'Test database operation failed'}
    } finally {$env:MYSQL_PWD=$previous}
}
$procs=@{}
function Wait-Until([scriptblock]$check,[string]$label,[int]$seconds=90){
    for($i=0;$i -lt $seconds*2;$i++){
        try { if(& $check){return} } catch {}
        Start-Sleep -Milliseconds 500
    }
    throw "Timed out waiting for $label"
}
function Start-Logged([string]$name,[string]$arguments){
    $p=Start-Process "$javaHome/bin/java.exe" -ArgumentList $arguments -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput "$((Resolve-Path .local).Path)/v15-$name.log" -RedirectStandardError "$((Resolve-Path .local).Path)/v15-$name.err"
    $script:procs[$name]=$p
}
function Stop-Logged([string]$name){
    $p=$script:procs[$name]
    if($p -and !$p.HasExited){$p.Kill();$p.WaitForExit()}
    $script:procs.Remove($name)
}
# Expected refusals: the script writes its error to stderr, which under Stop would abort this harness.
function Invoke-Refused([string[]]$a){
    $ErrorActionPreference='Continue'
    & powershell -NoProfile -ExecutionPolicy Bypass -File infra/restore.ps1 @a 2>&1 | Out-Null
    return $LASTEXITCODE
}
function Invoke-Check([string[]]$a){ & node tests/v15/check.mjs @a; if($LASTEXITCODE){throw "check $($a -join ' ') failed"} }
function Invoke-Deploy([string[]]$a){
    # Not "& powershell ...": the Java process deploy.ps1 starts would inherit our output pipe and the call
    # would never return. Wait for the deploy script process itself, sharing this console.
    $argList=@('-NoProfile','-ExecutionPolicy','Bypass','-File','infra/deploy.ps1','-Service','core','-Port','8121','-State',$deployState,
        '-AppArgs','"--spring.data.redis.port=16389 --starhub.outbox.enabled=false --starhub.search.url=http://127.0.0.1:9"') + $a
    $p=Start-Process powershell -ArgumentList $argList -NoNewWindow -PassThru
    $null=$p.Handle  # keeps ExitCode readable after exit (.NET quirk)
    $p.WaitForExit()
    return $p.ExitCode
}

$javaHome=& { $ErrorActionPreference='Continue'; (java -XshowSettings:properties -version 2>&1 | ForEach-Object { "$_" } | Select-String '^\s*java.home = ').ToString().Split('=',2)[1].Trim() }
foreach($name in 'OSS_ACCESS_KEY_ID','OSS_ACCESS_KEY_SECRET','ALIBABA_CLOUD_ACCESS_KEY_ID','ALIBABA_CLOUD_ACCESS_KEY_SECRET','STARHUB_SEARCH_URL','CORE_URL'){
    [Environment]::SetEnvironmentVariable($name,$null)
}
$env:STARHUB_STORAGE='local'
$env:SPRING_PROFILES_ACTIVE='local'
function Set-Urls([string]$core,[string]$m,[string]$i){
    $env:DB_URL="jdbc:mysql://127.0.0.1:13306/$($core)?allowPublicKeyRetrieval=true&sslMode=DISABLED&connectionTimeZone=UTC"
    $env:MKT_DB_URL="jdbc:mysql://127.0.0.1:13306/$($m)?allowPublicKeyRetrieval=true&sslMode=DISABLED&connectionTimeZone=UTC"
    $env:IM_DB_URL="jdbc:mysql://127.0.0.1:13306/$($i)?allowPublicKeyRetrieval=true&sslMode=DISABLED&connectionTimeZone=UTC"
}
$env:DB_USER=$schema; $env:DB_PASSWORD=[guid]::NewGuid().ToString('N')
$env:MKT_DB_USER=$mkt; $env:MKT_DB_PASSWORD=[guid]::NewGuid().ToString('N')
$env:IM_DB_USER=$imdb; $env:IM_DB_PASSWORD=[guid]::NewGuid().ToString('N')
Set-Urls $schema $mkt $imdb
foreach($name in 'STUDENT1','STUDENT2','STUDENT3','JWT_KEY','INTERNAL_KEY'){
    Set-Item "env:STARHUB_$name" ([guid]::NewGuid().ToString('N'))
}
$env:STARHUB_OUTBOX_ENABLED='false'
$env:STARHUB_MARKETING_ASYNC='true'
$env:STARHUB_IM_ORIGINS='http://127.0.0.1:5189'
$env:STARHUB_WS_ORIGINS='http://127.0.0.1:5189'
$marketingArgs="-Xmx320m -jar $ServerRoot/marketing/target/marketing-1.0-SNAPSHOT.jar --server.port=8137 --spring.data.redis.port=16389 --spring.rabbitmq.virtual-host=$schema --starhub.core.url=http://127.0.0.1:8121 --starhub.marketing.relay.claim-idle-ms=3000"
$imArgs="-Xmx256m -jar $ServerRoot/im/target/im-1.0-SNAPSHOT.jar --server.port=8145 --spring.data.redis.port=16389 --starhub.core.url=http://127.0.0.1:8121"
$coreJar="$ServerRoot/core/target/core-1.0-SNAPSHOT.jar"
$dropped=New-Object System.Collections.Generic.List[string]
$databases=New-Object System.Collections.Generic.List[string]
$users=New-Object System.Collections.Generic.List[string]
$vhost=$false
$failed=$true
$summary=New-Object System.Collections.Generic.List[string]
if(Test-Path $deployState){Remove-Item -Recurse -Force $deployState}
try {
    Write-Host "== Clean environment from the repository's SQL files: $schema, $mkt, $imdb"
    Invoke-RootSql "CREATE DATABASE $schema CHARACTER SET utf8mb4;"; $databases.Add($schema)
    Invoke-RootSql "CREATE USER '$schema'@'127.0.0.1' IDENTIFIED BY '$env:DB_PASSWORD';"; $users.Add($schema)
    $grants=New-Object System.Collections.Generic.List[string]
    $grants.Add("GRANT SELECT ON $schema.* TO '$schema'@'127.0.0.1';")
    $grants.Add("GRANT INSERT ON $schema.student_account TO '$schema'@'127.0.0.1';")
    foreach($file in 'schema','seed','v03','v04','v05','trade-demo','v11','errand-demo','v12','community-demo','v14','v16','v23','v24'){
        $sql=(Get-Content "infra/$file.sql" -Raw -Encoding UTF8).Replace('starhub_demo',$schema)
        foreach($line in ($sql -split "`r?`n")){ if($line -match '^GRANT '){ $grants.Add($line.Replace("'starhub'@","'$schema'@")) } }
        Invoke-RootSql ($sql -replace '(?m)^GRANT .*','')
    }
    Invoke-RootSql ($grants -join "`n")
    foreach($file in 'marketing','marketing-v08','marketing-v13'){
        Invoke-RootSql ((Get-Content "infra/$file.sql" -Raw -Encoding UTF8).Replace('starhub_marketing',$mkt) -replace '(?m)^GRANT .*','')
    }
    $databases.Add($mkt)
    Invoke-RootSql "CREATE USER '$mkt'@'127.0.0.1' IDENTIFIED BY '$env:MKT_DB_PASSWORD';"; $users.Add($mkt)
    Invoke-RootSql "GRANT SELECT, INSERT, UPDATE ON $mkt.* TO '$mkt'@'127.0.0.1';"
    Invoke-RootSql ((Get-Content infra/im.sql -Raw -Encoding UTF8).Replace('starhub_im',$imdb)); $databases.Add($imdb)
    Invoke-RootSql "CREATE USER '$imdb'@'127.0.0.1' IDENTIFIED BY '$env:IM_DB_PASSWORD';"; $users.Add($imdb)
    Invoke-RootSql "GRANT SELECT, INSERT, UPDATE ON $imdb.* TO '$imdb'@'127.0.0.1';"
    & $ctl add_vhost $schema | Out-Null
    if($LASTEXITCODE){throw 'Test vhost creation failed'}
    $vhost=$true
    & $ctl set_permissions -p $schema guest '^starhub\..*' '^starhub\..*' '^starhub\..*' | Out-Null
    if($LASTEXITCODE){throw 'Test vhost permissions failed'}
    $redis=Start-Process redis-server -ArgumentList '--bind 127.0.0.1 --port 16389 --save "" --appendonly no --dbfilename test-v15.rdb' -WorkingDirectory .local -WindowStyle Hidden -PassThru
    $procs['redis']=$redis

    Write-Host '== Core started by infra/deploy.ps1 (release 1)'
    if((Invoke-Deploy @('-Jar',$coreJar)) -ne 0){throw 'First deploy of Core failed'}
    Start-Logged marketing $marketingArgs
    Start-Logged im $imArgs
    Start-Logged gateway "-Xmx256m -jar $ServerRoot/gateway/target/gateway-1.0-SNAPSHOT.jar --server.port=8089 --core.uri=http://127.0.0.1:8121 --marketing.uri=http://127.0.0.1:8137 --im.uri=http://127.0.0.1:8145 --spring.data.redis.port=16389"
    Wait-Until { (Invoke-RestMethod 'http://127.0.0.1:8089/api/v1/ping' -TimeoutSec 2).data -eq 'pong' } 'gateway'
    Wait-Until { (Invoke-RestMethod 'http://127.0.0.1:8089/api/v1/marketing/health' -TimeoutSec 2).data.status -eq 'UP' } 'marketing'
    Wait-Until { (Invoke-RestMethod 'http://127.0.0.1:8089/api/v1/im/health' -TimeoutSec 2).data.status -eq 'UP' } 'IM'
    $summary.Add('clean environment: 3 schemas from infra/*.sql, own vhost and Redis, Core via deploy.ps1, all health checks UP')

    Invoke-Check @('flow')
    $summary.Add('flow: login, order, chat, coupon claim issued through RabbitMQ')
    Start-Sleep -Seconds 2
    Invoke-Check @('trace')
    $summary.Add('trace: one request ID across gateway, Core, IM (+Feign to Core), marketing and the RabbitMQ worker')

    Write-Host '== Backup, tamper check, restore into new schemas, switch the services over'
    $backup=(& powershell -NoProfile -ExecutionPolicy Bypass -File infra/backup.ps1 -Schemas $schema,$mkt,$imdb -Out $backups | Select-Object -Last 1)
    if($LASTEXITCODE -or !(Test-Path "$backup/manifest.json")){throw 'Backup failed'}
    $bad="$backups/tampered"
    Copy-Item $backup $bad -Recurse
    Add-Content "$bad/$schema.sql" '-- edited'
    if((Invoke-Refused @('-From',$bad,'-Map',"$schema=$($schema)x")) -eq 0){throw 'A tampered backup was restored'}
    if((Invoke-Refused @('-From',$backup)) -eq 0){throw 'Restore overwrote live schemas without -Force'}
    Write-Host '  tampered dump refused; restoring over live schemas without -Force refused'
    $r=$schema+'r'; $mr=$mkt+'r'; $ir=$imdb+'r'
    $databases.Add($r); $databases.Add($mr); $databases.Add($ir)
    & powershell -NoProfile -ExecutionPolicy Bypass -File infra/restore.ps1 -From $backup -Map "$schema=$r","$mkt=$mr","$imdb=$ir"
    if($LASTEXITCODE){throw 'Restore failed'}
    Invoke-RootSql (($grants | ForEach-Object { $_.Replace(" $schema.", " $r.") }) -join "`n")
    Invoke-RootSql "GRANT SELECT, INSERT, UPDATE ON $mr.* TO '$mkt'@'127.0.0.1'; GRANT SELECT, INSERT, UPDATE ON $ir.* TO '$imdb'@'127.0.0.1';"
    # The originals are gone from here on: whatever the checks read comes from the restored copies.
    Stop-Logged gateway; Stop-Logged im; Stop-Logged marketing
    Set-Urls $r $mr $ir
    if((Invoke-Deploy @('-Jar',$coreJar)) -ne 0){throw 'Core on the restored schema failed'}
    foreach($d in $schema,$mkt,$imdb){ Invoke-RootSql "DROP DATABASE $d;"; [void]$databases.Remove($d) }
    Start-Logged marketing $marketingArgs
    Start-Logged im $imArgs
    Start-Logged gateway "-Xmx256m -jar $ServerRoot/gateway/target/gateway-1.0-SNAPSHOT.jar --server.port=8089 --core.uri=http://127.0.0.1:8121 --marketing.uri=http://127.0.0.1:8137 --im.uri=http://127.0.0.1:8145 --spring.data.redis.port=16389"
    Wait-Until { (Invoke-RestMethod 'http://127.0.0.1:8089/api/v1/im/health' -TimeoutSec 2).data.status -eq 'UP' } 'IM after restore'
    Wait-Until { (Invoke-RestMethod 'http://127.0.0.1:8089/api/v1/marketing/health' -TimeoutSec 2).data.status -eq 'UP' } 'marketing after restore'
    Invoke-Check @('verify','after restore (originals dropped)')
    $summary.Add('backup/restore: checksums and row counts per table; tampered dump and overwrite refused; services switched to restored schemas, originals dropped, data intact')

    Write-Host '== Deploy drill: broken release, automatic rollback, new release, manual rollback'
    $broken='.local/v15-broken.jar'
    'this is not a jar' | Set-Content $broken -Encoding ascii
    $code=Invoke-Deploy @('-Jar',$broken,'-Seconds','30')
    if($code -ne 2){throw "Broken release: expected exit 2 (rolled back), got $code"}
    Invoke-Check @('verify','after automatic rollback')
    $state=Get-Content "$deployState/core/state.json" -Raw | ConvertFrom-Json
    $good=$state.current
    Start-Sleep -Seconds 1
    if((Invoke-Deploy @('-Jar',$coreJar)) -ne 0){throw 'New release failed'}
    Invoke-Check @('verify','after the new release')
    if((Invoke-Deploy @('-Rollback')) -ne 0){throw 'Manual rollback failed'}
    $state=Get-Content "$deployState/core/state.json" -Raw | ConvertFrom-Json
    if($state.current -ne $good){throw "Manual rollback ended on $($state.current), expected $good"}
    Invoke-Check @('verify','after manual rollback')
    $log=Get-Content "$deployState/core/deploy.log"
    if(!($log -match 'UNHEALTHY') -or !($log -match 'ROLLED BACK') -or !($log -match 'ROLLBACK requested')){throw 'deploy.log is missing drill entries'}
    $summary.Add('deploy: broken jar -> UNHEALTHY -> ROLLED BACK (exit 2) with no data loss; new release HEALTHY; -Rollback returns to the previous release')

    Write-Host '== Log scan'
    $logs=@(Get-ChildItem .local -Filter 'v15-*.log' -File) + @(Get-ChildItem .local -Filter 'v15-*.err' -File) + @(Get-ChildItem "$deployState/core" -Filter '*.log' -File)
    $hits=Select-String -Path ($logs | ForEach-Object FullName) -Pattern 'Bearer ','sh_refresh=','V15PRIVATE' -SimpleMatch
    if($hits){throw "Sensitive text in logs: $($hits | Select-Object -First 3)"}
    $summary.Add("logs: $($logs.Count) files, no tokens, cookies or chat text")
    $failed=$false
    Write-Host 'V0.15 isolated acceptance finished.'
    $summary | ForEach-Object { Write-Host "  - $_" }
} finally {
    if($failed){ Write-Warning 'Acceptance failed. Logs: .local/v15-*.log and .local/v15-deploy' }
    foreach($p in @($procs.Values)){ if($p -and !$p.HasExited){$p.Kill();$p.WaitForExit()} }
    if(Test-Path "$deployState/core/state.json"){
        $st=Get-Content "$deployState/core/state.json" -Raw | ConvertFrom-Json
        $p=if($st.pid){Get-Process -Id $st.pid -ErrorAction SilentlyContinue}
        if($p -and $p.StartTime.ToFileTimeUtc() -eq [long]$st.started){$p.Kill();$p.WaitForExit()}
    }
    if($schema -match '^shv15[a-f0-9]{16}$'){
        foreach($u in $users){ Invoke-RootSql "DROP USER IF EXISTS '$u'@'127.0.0.1';" }
        foreach($d in $databases){ if($d.StartsWith($schema)){ Invoke-RootSql "DROP DATABASE IF EXISTS $d;" } }
        Invoke-RootSql "DROP DATABASE IF EXISTS $($schema)x;"
        if($vhost){ & $ctl delete_vhost $schema | Out-Null }
    }
    if(Test-Path $backups){Remove-Item -Recurse -Force $backups}
    if(Test-Path .local/v15-broken.jar){Remove-Item .local/v15-broken.jar}
    foreach($name in 'DB_PASSWORD','MKT_DB_PASSWORD','IM_DB_PASSWORD','STARHUB_STUDENT1','STARHUB_STUDENT2','STARHUB_STUDENT3','STARHUB_JWT_KEY','STARHUB_INTERNAL_KEY','STARHUB_IM_ORIGINS','STARHUB_WS_ORIGINS'){
        [Environment]::SetEnvironmentVariable($name,$null)
    }
}
