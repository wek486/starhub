# V0.7 isolated acceptance: limited vouchers, high-concurrency claims and asynchronous issuing.
# Run from any folder after infra/native-start.ps1 (RabbitMQ) and with MySQL on 13306:
#   powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v07.ps1
# Creates and later removes only its own: two MySQL schemas + accounts (shv07<hex> for Core,
# shv07<hex>m for Marketing with SELECT/INSERT/UPDATE only), Redis on 16382 without persistence,
# RabbitMQ vhost shv07<hex>, a state file in .local. Ports 8082, 8114, 8132, 8133, 16382.
# Never touches starhub_demo, starhub_marketing, Redis 16379, Elasticsearch, OSS or running services.
# Logs stay in .local/v07-*.log; on failure .local/v07-diagnostics.txt is written before cleanup.
param(
    [string]$ServerRoot='server',
    [switch]$Nacos,
    [int]$Users=1000,
    [int]$Stock=100,
    [int]$Concurrency=200,
    [switch]$SkipLoad,
    [switch]$SkipFaults
)
$ErrorActionPreference='Stop'
# Windows PowerShell 5.1 pipes ASCII to native tools by default; the SQL files hold Chinese text.
$OutputEncoding=New-Object System.Text.UTF8Encoding $false
Set-Location (Split-Path $PSScriptRoot)
if($Users -lt 30 -or $Users -gt 9000){throw 'Users must be between 30 and 9000'}
$ports=8082,8114,8132,8133,16382
if(Get-NetTCPConnection -State Listen -LocalPort $ports -ErrorAction SilentlyContinue){throw "Test ports busy: $($ports -join ',')"}
foreach($need in 13306,5673){
    if(!(Get-NetTCPConnection -State Listen -LocalPort $need -ErrorAction SilentlyContinue)){throw "Port $need is not listening. Start infra/start.ps1 (MySQL) and infra/native-start.ps1 (RabbitMQ)."}
}
if($Nacos -and !(Get-NetTCPConnection -State Listen -LocalPort 8848 -ErrorAction SilentlyContinue)){throw 'Nacos (8848) is not listening.'}
foreach($jar in 'core','gateway','marketing'){
    if(!(Test-Path "$ServerRoot/$jar/target/$jar-1.0-SNAPSHOT.jar")){throw "Missing $jar jar in $ServerRoot. Run infra/build.ps1 (or package a copy and pass -ServerRoot)."}
}
if(!(Test-Path .local/rabbitmq)){throw 'Native RabbitMQ not found in .local. Run infra/native-start.ps1.'}
foreach($tool in 'mysql','redis-server','redis-cli','node'){
    if(!(Get-Command $tool -ErrorAction SilentlyContinue)){throw "$tool is not on PATH"}
}

$schema='shv07'+[guid]::NewGuid().ToString('N').Substring(0,16)
$mkt=$schema+'m'
$stateFile=".local/$schema-state.json"
function Invoke-RootSql([string]$query) {
    $previous=$env:MYSQL_PWD
    try {
        $env:MYSQL_PWD=(Get-Content .local/db.key -Raw).Trim()
        $query | mysql --no-defaults --protocol=TCP '-h127.0.0.1' -P13306 -uroot --default-character-set=utf8mb4 -N -B
        if($LASTEXITCODE){throw 'Test database operation failed'}
    } finally {$env:MYSQL_PWD=$previous}
}

# name -> process; only processes in $watch must stay alive while waiting.
$procs=@{}
$watch=New-Object System.Collections.Generic.HashSet[string]
$others=@()
function Wait-Until([scriptblock]$check,[string]$label,[int]$seconds=90){
    for($i=0;$i -lt $seconds*2;$i++){
        try { if(& $check){return} } catch {}
        foreach($n in $watch){ if($procs[$n].HasExited){throw "Test process $n stopped while waiting for $label. See .local/v07-$n.log"} }
        Start-Sleep -Milliseconds 500
    }
    throw "Timed out waiting for $label"
}
function Start-TestJava([string]$name,[string]$arguments,[string]$log=$name){
    if($Nacos){
        $arguments+=" --spring.profiles.active=local,nacos --spring.cloud.nacos.discovery.group=$schema"
    }
    $p=Start-Process "$javaHome/bin/java.exe" -ArgumentList $arguments -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput ".local/v07-$log.log" -RedirectStandardError ".local/v07-$log.err"
    $script:procs[$name]=$p
    [void]$script:watch.Add($name)
    return $p
}
function Stop-TestJava([string]$name){
    [void]$script:watch.Remove($name)
    $p=$script:procs[$name]
    if($p -and !$p.HasExited){$p.Kill();$p.WaitForExit()}
}
$marketingJar=''
function Start-Marketing([string]$name,[string]$extra='',[string]$log=$name){
    $port=if($name -eq 'mkt-a'){8132}else{8133}
    Start-TestJava $name "$marketingJar --server.port=$port $extra" $log | Out-Null
    Wait-Until { (Invoke-RestMethod "http://127.0.0.1:$port/api/v1/marketing/health" -TimeoutSec 2).data.status -eq 'UP' } "marketing $port"
}
function Invoke-Node([string]$label,[string[]]$nodeArgs){
    & node @nodeArgs
    if($LASTEXITCODE){throw "$label failed"}
}

# Windows PowerShell 5.1 turns redirected native stderr into errors that 'Stop' makes terminating.
$javaHome=& { $ErrorActionPreference='Continue'; (java -XshowSettings:properties -version 2>&1 | ForEach-Object { "$_" } | Select-String '^\s*java.home = ').ToString().Split('=',2)[1].Trim() }
$env:ERLANG_HOME=(Resolve-Path .local).Path+'\otp'
$env:RABBITMQ_NODENAME='starhub@localhost'
$ctl='.local/rabbitmq/rabbitmq_server-4.0.7/sbin/rabbitmqctl.bat'
$env:RABBITMQ_CTL=(Resolve-Path $ctl).Path
foreach($name in 'OSS_ACCESS_KEY_ID','OSS_ACCESS_KEY_SECRET','ALIBABA_CLOUD_ACCESS_KEY_ID','ALIBABA_CLOUD_ACCESS_KEY_SECRET','STARHUB_SEARCH_URL','CORE_URL'){
    [Environment]::SetEnvironmentVariable($name,$null)
}
$env:STARHUB_STORAGE='local'
$env:SPRING_PROFILES_ACTIVE='local'
$env:DB_USER=$schema
$env:DB_PASSWORD=[guid]::NewGuid().ToString('N')
$env:DB_URL="jdbc:mysql://127.0.0.1:13306/$($schema)?allowPublicKeyRetrieval=true&sslMode=DISABLED&connectionTimeZone=UTC"
$env:MKT_DB_USER=$mkt
$env:MKT_DB_PASSWORD=[guid]::NewGuid().ToString('N')
$env:MKT_DB_URL="jdbc:mysql://127.0.0.1:13306/$($mkt)?allowPublicKeyRetrieval=true&sslMode=DISABLED&connectionTimeZone=UTC"
foreach($name in 'STUDENT1','STUDENT2','STUDENT3','JWT_KEY','INTERNAL_KEY'){
    Set-Item "env:STARHUB_$name" ([guid]::NewGuid().ToString('N'))
}
$env:STARHUB_OUTBOX_ENABLED='false'
$env:STARHUB_MARKETING_ASYNC='true'
$rabbit="--spring.rabbitmq.virtual-host=$schema"
$coreRoute='--starhub.core.url=http://127.0.0.1:8114'
$gatewayRoutes='--core.uri=http://127.0.0.1:8114 --marketing.uri=http://127.0.0.1:8132'
if($Nacos){
    $env:STARHUB_NACOS_ADDR='127.0.0.1:8848'
    $env:STARHUB_NACOS_USERNAME='nacos'
    $env:STARHUB_NACOS_PASSWORD=(Get-Content .local/nacos.key -Raw).Trim()
    $coreRoute=$gatewayRoutes=''
}
$marketingJar="-Xmx256m -jar $ServerRoot/marketing/target/marketing-1.0-SNAPSHOT.jar --spring.data.redis.port=16382 $rabbit $coreRoute --starhub.marketing.relay.claim-idle-ms=3000"
$created=$account=$mktCreated=$mktAccount=$vhost=$false
$failed=$true
try {
    Invoke-RootSql "CREATE DATABASE $schema CHARACTER SET utf8mb4;"
    $created=$true
    Invoke-RootSql "CREATE USER '$schema'@'127.0.0.1' IDENTIFIED BY '$env:DB_PASSWORD';"
    $account=$true
    Invoke-RootSql "GRANT ALL ON $schema.* TO '$schema'@'127.0.0.1';"
    foreach($file in 'schema','seed','v03','v04','v05','trade-demo','v14','v23','v24'){
        $sql=(Get-Content "infra/$file.sql" -Raw -Encoding UTF8).Replace('starhub_demo',$schema) -replace '(?m)^GRANT .*',''
        Invoke-RootSql $sql
    }
    Invoke-RootSql ((Get-Content infra/marketing.sql -Raw -Encoding UTF8).Replace('starhub_marketing',$mkt))
    $mktCreated=$true
    Invoke-RootSql "CREATE USER '$mkt'@'127.0.0.1' IDENTIFIED BY '$env:MKT_DB_PASSWORD';"
    $mktAccount=$true
    Invoke-RootSql "GRANT SELECT, INSERT, UPDATE ON $mkt.* TO '$mkt'@'127.0.0.1';"

    $redis=Start-Process redis-server -ArgumentList '--bind 127.0.0.1 --port 16382 --save "" --appendonly no --dbfilename test-v07.rdb' -WorkingDirectory .local -WindowStyle Hidden -PassThru
    $others+=$redis
    & $ctl add_vhost $schema
    if($LASTEXITCODE){throw 'Test vhost creation failed'}
    $vhost=$true
    & $ctl set_permissions -p $schema guest '^starhub\..*' '^starhub\..*' '^starhub\..*'
    if($LASTEXITCODE){throw 'Test vhost permissions failed'}

    Start-TestJava core "-Xmx384m -Dserver.address=127.0.0.1 -jar $ServerRoot/core/target/core-1.0-SNAPSHOT.jar --server.port=8114 --spring.data.redis.port=16382 $rabbit --starhub.outbox.enabled=false --starhub.search.url=http://127.0.0.1:9" | Out-Null
    Wait-Until { (Invoke-RootSql "SELECT COUNT(*) FROM $schema.student_account;") -eq '3' } 'student accounts'
    # Test students v07u<id> share student1's password hash; they are real accounts that log in normally.
    $last=100000+$Users
    Invoke-RootSql @"
SET SESSION cte_max_recursion_depth=10000;
INSERT INTO $schema.app_user(id,campus_id) WITH RECURSIVE n(i) AS (SELECT 100001 UNION ALL SELECT i+1 FROM n WHERE i<$last) SELECT i,1 FROM n;
SET @h=(SELECT password_hash FROM $schema.student_account WHERE user_id=1);
INSERT INTO $schema.student_account(user_id,username,password_hash) SELECT id,CONCAT('v07u',id),@h FROM $schema.app_user WHERE id BETWEEN 100001 AND $last;
"@
    Start-Marketing mkt-a
    Start-Marketing mkt-b
    # V0.8 gateways keep rate-limit buckets in Redis: point them at the test Redis, and keep the V0.7
    # contention numbers comparable by switching the limiter off (V0.8 acceptance measures both).
    Start-TestJava gateway "-Xmx256m -jar $ServerRoot/gateway/target/gateway-1.0-SNAPSHOT.jar --server.port=8082 $gatewayRoutes --spring.data.redis.port=16382 --starhub.ratelimit.enabled=false" | Out-Null
    foreach($port in 8114,8082){
        Wait-Until { (Invoke-RestMethod "http://127.0.0.1:$port/api/v1/ping" -TimeoutSec 2).data -eq 'pong' } "ping $port"
    }
    Wait-Until { (Invoke-RestMethod 'http://127.0.0.1:8082/api/v1/marketing/health' -TimeoutSec 2).data.status -eq 'UP' } 'marketing through gateway'

    Write-Host '== Functional checks'
    Invoke-Node 'Functional checks' @('tests/v07/claim-check.mjs','functional')
    if(!$SkipLoad){
        Write-Host "== Contention: $Users students x 4 requests for $Stock vouchers, concurrency $Concurrency"
        Invoke-Node 'Contention test' @('tests/v07/claim-load.mjs','--users',$Users,'--stock',$Stock,'--concurrency',$Concurrency)
    }
    if(!$SkipFaults){
        Write-Host '== Fault 1: consumer paused, backlog in RabbitMQ, then resumed'
        Stop-TestJava mkt-b
        Stop-TestJava mkt-a
        Start-Marketing mkt-a '--starhub.marketing.worker.enabled=false' 'mkt-a-noworker'
        Invoke-Node 'Backlog start' @('tests/v07/claim-check.mjs','fault-start','--name','backlog','--stock','20','--users','30','--via','a','--expect-backlog')
        Stop-TestJava mkt-a
        Start-Marketing mkt-a '' 'mkt-a-resumed'
        Invoke-Node 'Backlog convergence' @('tests/v07/claim-check.mjs','fault-converge','--name','backlog')

        Write-Host '== Fault 2: relay halts after publish before XACK; the other instance takes over (XCLAIM)'
        Stop-TestJava mkt-a
        Start-Marketing mkt-b '--starhub.marketing.relay.enabled=false' 'mkt-b-norelay'
        Start-Marketing mkt-a '--starhub.marketing.fault.halt-after-publish=3' 'mkt-a-halt-publish'
        [void]$watch.Remove('mkt-a')
        Invoke-Node 'Relay fault start' @('tests/v07/claim-check.mjs','fault-start','--name','relay','--stock','20','--users','30','--via','b')
        Wait-Until { $procs['mkt-a'].HasExited } 'relay fault halt' 60
        Write-Host "mkt-a halted with exit code $($procs['mkt-a'].ExitCode)"
        Stop-TestJava mkt-b
        Start-Marketing mkt-b '' 'mkt-b-takeover'
        Invoke-Node 'Relay takeover convergence' @('tests/v07/claim-check.mjs','fault-converge','--name','relay')

        Write-Host '== Fault 3: worker halts after DB commit before MQ ACK; redelivery after restart'
        Stop-TestJava mkt-b
        Start-Marketing mkt-b '--starhub.marketing.worker.enabled=false' 'mkt-b-noworker'
        Start-Marketing mkt-a '--starhub.marketing.fault.halt-after-commit=3' 'mkt-a-halt-commit'
        [void]$watch.Remove('mkt-a')
        Invoke-Node 'Commit fault start' @('tests/v07/claim-check.mjs','fault-start','--name','commit','--stock','20','--users','30','--via','b')
        Wait-Until { $procs['mkt-a'].HasExited } 'commit fault halt' 60
        Write-Host "mkt-a halted with exit code $($procs['mkt-a'].ExitCode)"
        Start-Marketing mkt-a '' 'mkt-a-restarted'
        Invoke-Node 'Redelivery convergence' @('tests/v07/claim-check.mjs','fault-converge','--name','commit')
    }
    $queues=& $ctl list_queues -p $schema name messages_ready messages_unacknowledged
    Write-Host ($queues -join "`n")
    $failed=$false
    Write-Host 'V0.7 isolated acceptance finished.'
} finally {
    if($failed){
        try {
            $diag=@("schema $schema")
            $diag+=& $ctl list_queues -p $schema name messages_ready messages_unacknowledged
            $diag+=(redis-cli -p 16382 --scan --pattern 'starhub:mkt:*' | Select-Object -First 200)
            foreach($port in 8132,8133){
                try { $diag+=(Invoke-RestMethod "http://127.0.0.1:$port/internal/marketing/campaigns" -Headers @{'X-Internal-Key'=$env:STARHUB_INTERNAL_KEY;'X-Operator-Id'='1'} -TimeoutSec 3 | ConvertTo-Json -Depth 6) } catch {}
            }
            $diag | Set-Content -Encoding utf8 .local/v07-diagnostics.txt
            Write-Warning 'Acceptance failed. Diagnostics: .local/v07-diagnostics.txt, logs: .local/v07-*.log, load report: .local/v07-load.json'
        } catch { Write-Warning "Could not collect diagnostics: $_" }
    }
    foreach($p in @($procs.Values)+$others){ if($p -and !$p.HasExited){$p.Kill();$p.WaitForExit()} }
    if($schema -match '^shv07[a-f0-9]{16}$'){
        if($mktAccount){Invoke-RootSql "DROP USER '$mkt'@'127.0.0.1';"}
        if($mktCreated){Invoke-RootSql "DROP DATABASE IF EXISTS $mkt;"}
        if($account){Invoke-RootSql "DROP USER '$schema'@'127.0.0.1';"}
        if($created){Invoke-RootSql "DROP DATABASE $schema;"}
        if($vhost){ & $ctl delete_vhost $schema }
        if(Test-Path $stateFile){Remove-Item -LiteralPath $stateFile}
    }
    foreach($name in 'DB_PASSWORD','MKT_DB_PASSWORD','STARHUB_STUDENT1','STARHUB_STUDENT2','STARHUB_STUDENT3','STARHUB_JWT_KEY','STARHUB_INTERNAL_KEY','STARHUB_NACOS_PASSWORD'){
        [Environment]::SetEnvironmentVariable($name,$null)
    }
}
