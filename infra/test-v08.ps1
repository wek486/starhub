# V0.8 isolated acceptance: merchant redemption, Redis/MySQL reconciliation and safe recovery,
# gateway rate limits, message-reliability faults and load tests (limiter on and off).
# Run from any folder after infra/start.ps1 (MySQL 13306) and infra/native-start.ps1 (RabbitMQ 5673):
#   powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v08.ps1 [-Nacos] [-SkipLoad] [-SkipFaults] [-SkipUi]
# Creates and later removes only its own resources, also when a step fails:
#   MySQL   shv08<hex16> (Core) and shv08<hex16>m (Marketing, account with SELECT/INSERT/UPDATE only) with
#           their two accounts; shv08<hex16>u and shv08<hex16>f for the schema upgrade check (no accounts)
#   Redis   its own redis-server on 16383 without persistence
#   MQ      vhost shv08<hex16> on the shared broker. "MQ interruption" is a connection interruption of this
#           vhost only (permissions cleared + its connections closed, then restored); the broker process,
#           which other runs and the demo share, is never stopped.
#   Nacos   (-Nacos) discovery group shv08<hex16>
#   Ports   8083 gateway, 8115 core, 8134/8135 marketing, 16383 Redis, 5181 web dev server
#   Files   .local/shv08<hex16>-state.json (removed), .local/v08-*.log and .local/v08-*.json (kept)
# Never touches starhub_demo, starhub_marketing, Redis 16379, Elasticsearch, OSS, RuoYi or running services.
param(
    [string]$ServerRoot='server',
    [switch]$Nacos,
    [int]$Users=1000,
    [int]$Stock=100,
    [int]$Concurrency=200,
    [int]$Staff=120,
    [int]$ShopLimit=200,
    [switch]$SkipLoad,
    [switch]$SkipFaults,
    [switch]$SkipUi
)
$ErrorActionPreference='Stop'
# Windows PowerShell 5.1 pipes ASCII to native tools by default; the SQL files hold Chinese text.
$OutputEncoding=New-Object System.Text.UTF8Encoding $false
Set-Location (Split-Path $PSScriptRoot)
if($Users -lt 300 -or $Users -gt 9000){throw 'Users must be between 300 and 9000'}
if($Staff -lt 100 -or $Staff -gt $Users){throw 'Staff must be between 100 and Users'}
$ports=8083,8115,8134,8135,16383,5181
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
if(!$SkipUi -and !(Test-Path apps/web/node_modules/@playwright/test)){throw 'apps/web/node_modules missing: run npm ci in apps/web or pass -SkipUi'}

$schema='shv08'+[guid]::NewGuid().ToString('N').Substring(0,16)
$mkt=$schema+'m'
$up=$schema+'u'
$fresh=$schema+'f'
$stateFile=".local/$schema-state.json"
function Invoke-RootSql([string]$query) {
    $previous=$env:MYSQL_PWD
    try {
        $env:MYSQL_PWD=(Get-Content .local/db.key -Raw).Trim()
        $query | mysql --no-defaults --protocol=TCP '-h127.0.0.1' -P13306 -uroot --default-character-set=utf8mb4 -N -B
        if($LASTEXITCODE){throw 'Test database operation failed'}
    } finally {$env:MYSQL_PWD=$previous}
}
function Get-MarketingSql([string]$file,[string]$name){
    return (Get-Content $file -Raw -Encoding UTF8).Replace('starhub_marketing',$name)
}
# Columns, indexes and check constraints of one schema, one line each, sorted.
function Get-SchemaShape([string]$db){
    $lines=Invoke-RootSql @"
SELECT CONCAT_WS('|','COL',TABLE_NAME,COLUMN_NAME,COLUMN_TYPE,IS_NULLABLE,IFNULL(COLUMN_DEFAULT,'~'),EXTRA) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='$db'
UNION ALL SELECT CONCAT_WS('|','IDX',TABLE_NAME,INDEX_NAME,NON_UNIQUE,SEQ_IN_INDEX,COLUMN_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='$db'
UNION ALL SELECT CONCAT_WS('|','CHK',t.TABLE_NAME,c.CONSTRAINT_NAME,c.CHECK_CLAUSE) FROM information_schema.CHECK_CONSTRAINTS c
  JOIN information_schema.TABLE_CONSTRAINTS t ON t.CONSTRAINT_SCHEMA=c.CONSTRAINT_SCHEMA AND t.CONSTRAINT_NAME=c.CONSTRAINT_NAME
  WHERE c.CONSTRAINT_SCHEMA='$db'
ORDER BY 1;
"@
    return @($lines | ForEach-Object { "$_" })
}

# name -> process; only processes in $watch must stay alive while waiting.
$procs=@{}
$watch=New-Object System.Collections.Generic.HashSet[string]
$others=@()
function Wait-Until([scriptblock]$check,[string]$label,[int]$seconds=90){
    for($i=0;$i -lt $seconds*2;$i++){
        try { if(& $check){return} } catch {}
        foreach($n in $watch){ if($procs[$n].HasExited){throw "Test process $n stopped while waiting for $label. See .local/v08-$n.log"} }
        Start-Sleep -Milliseconds 500
    }
    throw "Timed out waiting for $label"
}
function Start-TestJava([string]$name,[string]$arguments,[string]$log=$name){
    if($Nacos){
        $arguments+=" --spring.profiles.active=local,nacos --spring.cloud.nacos.discovery.group=$schema"
    }
    $p=Start-Process "$javaHome/bin/java.exe" -ArgumentList $arguments -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput ".local/v08-$log.log" -RedirectStandardError ".local/v08-$log.err"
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
    $port=if($name -eq 'mkt-a'){8134}else{8135}
    Start-TestJava $name "$marketingJar --server.port=$port $extra" $log | Out-Null
    Wait-Until { (Invoke-RestMethod "http://127.0.0.1:$port/api/v1/marketing/health" -TimeoutSec 2).data.status -eq 'UP' } "marketing $port"
}
function Restart-Marketing([string]$aExtra,[string]$bExtra,[string]$label){
    Stop-TestJava mkt-a
    Stop-TestJava mkt-b
    Start-Marketing mkt-a $aExtra "mkt-a-$label"
    Start-Marketing mkt-b $bExtra "mkt-b-$label"
}
$gatewayJar=''
function Start-Gateway([string]$extra,[string]$log){
    Stop-TestJava gateway
    Start-TestJava gateway "$gatewayJar $extra" $log | Out-Null
    Wait-Until { (Invoke-RestMethod 'http://127.0.0.1:8083/api/v1/marketing/health' -TimeoutSec 2).data.status -eq 'UP' } 'marketing through gateway'
}
function Invoke-Node([string]$label,[string[]]$nodeArgs){
    & node @nodeArgs
    if($LASTEXITCODE){throw "$label failed"}
}
function Get-FaultCount([string]$log){
    $file=".local/v08-$log.err"
    $count=0
    foreach($f in ".local/v08-$log.log",$file){
        if(Test-Path $f){ $count+=@(Select-String -Path $f -Pattern 'Fault injection' -SimpleMatch).Count }
    }
    return $count
}
function Set-VhostAccess([bool]$open){
    if($open){
        & $ctl set_permissions -p $schema guest '^starhub\..*' '^starhub\..*' '^starhub\..*'
    } else {
        & $ctl clear_permissions -p $schema guest
        if($LASTEXITCODE){throw 'Could not clear test vhost permissions'}
        & $ctl close_all_connections -p $schema 'V0.8 acceptance: connection interruption'
    }
    if($LASTEXITCODE){throw 'Test vhost permission change failed'}
}

# Windows PowerShell 5.1 turns redirected native stderr into errors that 'Stop' makes terminating.
$javaHome=& { $ErrorActionPreference='Continue'; (java -XshowSettings:properties -version 2>&1 | ForEach-Object { "$_" } | Select-String '^\s*java.home = ').ToString().Split('=',2)[1].Trim() }
$env:ERLANG_HOME=(Resolve-Path .local).Path+'\otp'
$env:RABBITMQ_NODENAME='starhub@localhost'
$ctl='.local/rabbitmq/rabbitmq_server-4.0.7/sbin/rabbitmqctl.bat'
$env:RABBITMQ_CTL=(Resolve-Path $ctl).Path
foreach($name in 'OSS_ACCESS_KEY_ID','OSS_ACCESS_KEY_SECRET','ALIBABA_CLOUD_ACCESS_KEY_ID','ALIBABA_CLOUD_ACCESS_KEY_SECRET','STARHUB_SEARCH_URL','CORE_URL','STARHUB_RABBIT_MANAGEMENT_URL','STARHUB_REDIS_PORT','STARHUB_REDIS_HOST'){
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
$coreRoute='--starhub.core.url=http://127.0.0.1:8115'
$gatewayRoutes='--core.uri=http://127.0.0.1:8115 --marketing.uri=http://127.0.0.1:8134'
if($Nacos){
    $env:STARHUB_NACOS_ADDR='127.0.0.1:8848'
    $env:STARHUB_NACOS_USERNAME='nacos'
    $env:STARHUB_NACOS_PASSWORD=(Get-Content .local/nacos.key -Raw).Trim()
    $coreRoute=$gatewayRoutes=''
}
$marketingJar="-Xmx256m -jar $ServerRoot/marketing/target/marketing-1.0-SNAPSHOT.jar --spring.data.redis.port=16383 $rabbit $coreRoute --starhub.marketing.relay.claim-idle-ms=3000 --starhub.marketing.redeem.shop-limit=$ShopLimit"
$gatewayJar="-Xmx256m -jar $ServerRoot/gateway/target/gateway-1.0-SNAPSHOT.jar --server.port=8083 $gatewayRoutes --spring.data.redis.port=16383"
$created=$account=$mktCreated=$mktAccount=$vhost=$upCreated=$freshCreated=$false
$failed=$true
$summary=New-Object System.Collections.Generic.List[string]
try {
    Write-Host '== Schema upgrade: V0.7 baseline + marketing.sql + marketing-v08.sql (twice) equals a fresh V0.8 schema'
    Invoke-RootSql (Get-MarketingSql tests/v08/marketing-v07-baseline.sql $up)
    $upCreated=$true
    Invoke-RootSql @"
INSERT INTO $up.campaign(id,shop_id,campus_id,title,description,start_at,end_at,voucher_expires_at,total,remaining,state,paused_reason,version,warmed_at,created_by,updated_by,created_at,updated_at)
VALUES (7001,1,1,'V0.7 campaign','',UTC_TIMESTAMP(3)-INTERVAL 1 DAY,UTC_TIMESTAMP(3)+INTERVAL 1 DAY,UTC_TIMESTAMP(3)+INTERVAL 7 DAY,10,9,'LIVE',NULL,2,UTC_TIMESTAMP(3),1,1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3));
INSERT INTO $up.claim_request(request_id,campaign_id,user_id,campus_id,state,reason,accepted_at,trace_id,voucher_id,created_at,updated_at)
VALUES ('7001.v07',7001,1,1,'SUCCEEDED',NULL,UTC_TIMESTAMP(3),'t',70011,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3));
INSERT INTO $up.voucher(id,campaign_id,user_id,request_id,code,state,expires_at,redeemed_at,created_at)
VALUES (70011,7001,1,'7001.v07','ABCDEFGH2345','ISSUED',UTC_TIMESTAMP(3)+INTERVAL 7 DAY,NULL,UTC_TIMESTAMP(3));
INSERT INTO $up.claim_compensation(request_id,campaign_id,user_id,state,reason,attempts,created_at,updated_at)
VALUES ('7001.verify',7001,2,'VERIFY','SOLD_OUT',1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3));
"@
    foreach($round in 1,2){
        Invoke-RootSql (Get-MarketingSql infra/marketing.sql $up)
        Invoke-RootSql (Get-MarketingSql infra/marketing-v08.sql $up)
    }
    Invoke-RootSql (Get-MarketingSql infra/marketing.sql $fresh)
    $freshCreated=$true
    Invoke-RootSql (Get-MarketingSql infra/marketing-v08.sql $fresh)
    $diff=Compare-Object (Get-SchemaShape $fresh) (Get-SchemaShape $up)
    if($diff){
        $diff | ForEach-Object { Write-Host ("  {0} {1}" -f $_.SideIndicator,$_.InputObject) }
        throw 'Upgraded schema differs from a fresh V0.8 schema (<= fresh only, => upgraded only)'
    }
    $kept=Invoke-RootSql "SELECT CONCAT_WS(',',c.epoch,IFNULL(r.epoch,'NULL'),v.code,v.state,k.state) FROM $up.campaign c JOIN $up.claim_request r ON r.campaign_id=c.id JOIN $up.voucher v ON v.request_id=r.request_id JOIN $up.claim_compensation k ON k.campaign_id=c.id WHERE c.id=7001;"
    if("$kept" -ne '1,NULL,ABCDEFGH2345,ISSUED,VERIFY'){throw "V0.7 rows changed by the upgrade: $kept"}
    Invoke-RootSql "DROP DATABASE $up; DROP DATABASE $fresh;"
    $upCreated=$freshCreated=$false
    Write-Host '  ok: identical columns, indexes and checks; V0.7 voucher, code and VERIFY compensation kept; epoch 1'
    $summary.Add('schema upgrade: identical to fresh, V0.7 data kept')

    Invoke-RootSql "CREATE DATABASE $schema CHARACTER SET utf8mb4;"
    $created=$true
    Invoke-RootSql "CREATE USER '$schema'@'127.0.0.1' IDENTIFIED BY '$env:DB_PASSWORD';"
    $account=$true
    Invoke-RootSql "GRANT ALL ON $schema.* TO '$schema'@'127.0.0.1';"
    foreach($file in 'schema','seed','v03','v04','v05','trade-demo','v14','v23','v24'){
        $sql=(Get-Content "infra/$file.sql" -Raw -Encoding UTF8).Replace('starhub_demo',$schema) -replace '(?m)^GRANT .*',''
        Invoke-RootSql $sql
    }
    Invoke-RootSql (Get-MarketingSql infra/marketing.sql $mkt)
    $mktCreated=$true
    Invoke-RootSql (Get-MarketingSql infra/marketing-v08.sql $mkt)
    Invoke-RootSql "CREATE USER '$mkt'@'127.0.0.1' IDENTIFIED BY '$env:MKT_DB_PASSWORD';"
    $mktAccount=$true
    Invoke-RootSql "GRANT SELECT, INSERT, UPDATE ON $mkt.* TO '$mkt'@'127.0.0.1';"

    $amqpLib=".local/$schema-lib"
    New-Item -ItemType Directory -Force $amqpLib | Out-Null
    tar -xf "$ServerRoot/marketing/target/marketing-1.0-SNAPSHOT.jar" -C $amqpLib 'BOOT-INF/lib/amqp-client-*.jar' 'BOOT-INF/lib/slf4j-api-*.jar' 'BOOT-INF/lib/netty-*.jar'
    if($LASTEXITCODE){throw 'Could not extract the AMQP client from the marketing JAR'}
    $env:V08_AMQP_CP=((Get-ChildItem "$amqpLib/BOOT-INF/lib" -Filter *.jar | ForEach-Object { $_.FullName }) -join ';')
    $redis=Start-Process redis-server -ArgumentList '--bind 127.0.0.1 --port 16383 --save "" --appendonly no --dbfilename test-v08.rdb' -WorkingDirectory .local -WindowStyle Hidden -PassThru
    $others+=$redis
    & $ctl add_vhost $schema
    if($LASTEXITCODE){throw 'Test vhost creation failed'}
    $vhost=$true
    Set-VhostAccess $true

    Start-TestJava core "-Xmx384m -Dserver.address=127.0.0.1 -jar $ServerRoot/core/target/core-1.0-SNAPSHOT.jar --server.port=8115 --spring.data.redis.port=16383 $rabbit --starhub.outbox.enabled=false --starhub.search.url=http://127.0.0.1:9" | Out-Null
    Wait-Until { (Invoke-RootSql "SELECT COUNT(*) FROM $schema.student_account;") -eq '3' } 'student accounts'
    # Test students v08u<id> share student1's password hash; they are real accounts that log in normally.
    # The first $Staff of them are also staff of shop 1 (test schema only) for the redemption race.
    $last=100000+$Users
    Invoke-RootSql @"
SET SESSION cte_max_recursion_depth=10000;
INSERT INTO $schema.app_user(id,campus_id) WITH RECURSIVE n(i) AS (SELECT 100001 UNION ALL SELECT i+1 FROM n WHERE i<$last) SELECT i,1 FROM n;
SET @h=(SELECT password_hash FROM $schema.student_account WHERE user_id=1);
INSERT INTO $schema.student_account(user_id,username,password_hash) SELECT id,CONCAT('v08u',id),@h FROM $schema.app_user WHERE id BETWEEN 100001 AND $last;
INSERT INTO $mkt.shop_member(shop_id,user_id,role,state,created_at,updated_at) SELECT 1,id,'STAFF','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3) FROM $schema.app_user WHERE id BETWEEN 100001 AND $(100000+$Staff);
"@
    Start-Marketing mkt-a
    Start-Marketing mkt-b
    Start-Gateway '' 'gateway'
    foreach($port in 8115,8083){
        Wait-Until { (Invoke-RestMethod "http://127.0.0.1:$port/api/v1/ping" -TimeoutSec 2).data -eq 'pong' } "ping $port"
    }

    Write-Host '== Functional: merchant identity, masked codes, redemption idempotency, validity, gateway 429'
    Invoke-Node 'Merchant functional checks' @('tests/v08/merchant-check.mjs','functional')
    $summary.Add('functional: merchant, vouchers, idempotency, validity, gateway 429')

    if(!$SkipUi){
        Write-Host '== Browser: Playwright merchant and voucher pages (stubbed pages + live isolated stack)'
        $env:STARHUB_WEB_PORT='5181'
        $env:STARHUB_GATEWAY_URL='http://127.0.0.1:8083'
        $web=Start-Process node -ArgumentList 'node_modules/vite/bin/vite.js' -WorkingDirectory (Resolve-Path apps/web).Path -WindowStyle Hidden -PassThru `
            -RedirectStandardOutput .local/v08-web.log -RedirectStandardError .local/v08-web.err
        $others+=$web
        Wait-Until { (Invoke-WebRequest 'http://127.0.0.1:5181/' -UseBasicParsing -TimeoutSec 2).StatusCode -eq 200 } 'web dev server'
        $env:STARHUB_WEB_URL='http://127.0.0.1:5181'
        $env:STARHUB_UI_STUB='1'
        $env:STARHUB_V08_LIVE='1'
        $env:STARHUB_WRITE_TEST='1'
        $env:STARHUB_MARKETING_INTERNAL='http://127.0.0.1:8134'
        Push-Location apps/web
        try {
            & npx.cmd playwright test tests/merchant.spec.ts --reporter=line --output ../../.local/v08-playwright
            if($LASTEXITCODE){throw 'Playwright merchant tests failed'}
        } finally { Pop-Location }
        $summary.Add('browser: merchant.spec.ts stubbed + live')
    }

    if(!$SkipLoad){
        Write-Host "== Load 1: $Users students x 4 requests for $Stock vouchers, limiter ON (frontend backoff, same key)"
        Invoke-Node 'Contention test (limiter on)' @('tests/v08/claim-load.mjs','--mode','limited','--users',$Users,'--stock',$Stock,'--concurrency',$Concurrency)
        Write-Host '== Load 2: same contention, limiter OFF'
        Start-Gateway '--starhub.ratelimit.enabled=false' 'gateway-unlimited'
        Invoke-Node 'Contention test (limiter off)' @('tests/v08/claim-load.mjs','--mode','unlimited','--users',$Users,'--stock',$Stock,'--concurrency',$Concurrency)
        Start-Gateway '' 'gateway-limited'
        Write-Host "== Load 3: $Staff staff redeem one voucher at the same time; shared vs fresh keys"
        Invoke-Node 'Redemption contention' @('tests/v08/redeem-load.mjs','--staff',$Staff)
        foreach($mode in 'limited','unlimited'){
            $r=Get-Content ".local/v08-claim-load-$mode.json" -Raw | ConvertFrom-Json
            $summary.Add(("claim load {0}: {1} rps, p50/p95/p99 {2}/{3}/{4} ms, 429 {5}, system errors {6}, issue p95 {7} ms" -f `
                $mode,$r.throughputRps,$r.httpLatencyMs.p50,$r.httpLatencyMs.p95,$r.httpLatencyMs.p99,$r.breakdown.rateLimitedResponses,$r.breakdown.systemErrors,$r.issueLatencyMs.p95))
        }
        $summary.Add('redeem load: see .local/v08-redeem-load.json')
    }

    if(!$SkipFaults){
        Write-Host '== Fault 1: consumers stopped, backlog in RabbitMQ, consumer restart'
        Restart-Marketing '--starhub.marketing.worker.enabled=false' '--starhub.marketing.worker.enabled=false' 'noworker'
        Invoke-Node 'Backlog start' @('tests/v08/recovery-check.mjs','fault-start','--name','backlog','--stock','20','--users','30','--via','a','--expect-backlog')
        Restart-Marketing '' '' 'resumed'
        Invoke-Node 'Backlog convergence' @('tests/v08/recovery-check.mjs','fault-converge','--name','backlog')

        Write-Host '== Fault 2: relay dies after publish before XACK; the other instance takes the Stream entries over'
        Stop-TestJava mkt-a
        Stop-TestJava mkt-b
        Start-Marketing mkt-b '--starhub.marketing.relay.enabled=false' 'mkt-b-norelay'
        Start-Marketing mkt-a '--starhub.marketing.fault.halt-after-publish=3' 'mkt-a-halt-publish'
        [void]$watch.Remove('mkt-a')
        Invoke-Node 'Relay fault start' @('tests/v08/recovery-check.mjs','fault-start','--name','relay','--stock','20','--users','30','--via','b')
        Wait-Until { $procs['mkt-a'].HasExited } 'relay fault halt' 60
        # QA: rebuild must be refused while Stream entries are still pending for the dead relay.
        Invoke-Node 'Stream pending blocks rebuild' @('tests/v08/recovery-check.mjs','pending-check','--name','relay')
        Stop-TestJava mkt-b
        Start-Marketing mkt-b '' 'mkt-b-takeover'
        Invoke-Node 'Relay takeover convergence' @('tests/v08/recovery-check.mjs','fault-converge','--name','relay')
        Invoke-Node 'Resume after takeover' @('tests/v08/recovery-check.mjs','resume','--name','relay')

        Write-Host '== Fault 3: worker dies after the DB commit before the MQ ACK; redelivery after restart'
        Stop-TestJava mkt-a
        Stop-TestJava mkt-b
        Start-Marketing mkt-b '--starhub.marketing.worker.enabled=false' 'mkt-b-noworker2'
        Start-Marketing mkt-a '--starhub.marketing.fault.halt-after-commit=3' 'mkt-a-halt-commit'
        [void]$watch.Remove('mkt-a')
        Invoke-Node 'Commit fault start' @('tests/v08/recovery-check.mjs','fault-start','--name','commit','--stock','20','--users','30','--via','b')
        Wait-Until { $procs['mkt-a'].HasExited } 'commit fault halt' 60
        Start-Marketing mkt-a '' 'mkt-a-restarted'
        Invoke-Node 'Redelivery convergence' @('tests/v08/recovery-check.mjs','fault-converge','--name','commit')

        Write-Host '== Fault 4: lost publisher confirms (every 3rd): the same message is published again'
        Restart-Marketing '--starhub.marketing.fault.confirm-lost-every=3' '--starhub.marketing.relay.enabled=false' 'confirm-lost'
        Invoke-Node 'Confirm-lost start' @('tests/v08/recovery-check.mjs','fault-start','--name','confirm','--stock','20','--users','30','--via','a')
        Invoke-Node 'Confirm-lost convergence' @('tests/v08/recovery-check.mjs','fault-converge','--name','confirm')
        $n=Get-FaultCount 'mkt-a-confirm-lost'
        if($n -lt 1){throw 'confirm-lost fault never triggered'}
        Write-Host "  duplicate publishes injected: $n"

        Write-Host '== Fault 5: lost ACK after commit (every 3rd): the broker redelivers committed messages'
        Restart-Marketing '--starhub.marketing.fault.ack-lost-every=3' '--starhub.marketing.worker.enabled=false' 'ack-lost'
        Invoke-Node 'Ack-lost start' @('tests/v08/recovery-check.mjs','fault-start','--name','ack','--stock','20','--users','30','--via','b')
        Invoke-Node 'Ack-lost convergence' @('tests/v08/recovery-check.mjs','fault-converge','--name','ack')
        $n=Get-FaultCount 'mkt-a-ack-lost'
        if($n -lt 1){throw 'ack-lost fault never triggered'}
        Write-Host "  dropped ACKs injected: $n"

        Write-Host '== Fault 6: RabbitMQ connection interruption of the test vhost (shared broker keeps running)'
        Restart-Marketing '' '' 'mq'
        Set-VhostAccess $false
        try {
            Invoke-Node 'MQ interruption start' @('tests/v08/recovery-check.mjs','fault-start','--name','mq','--stock','20','--users','30','--via','a','--expect-stalled')
        } finally { Set-VhostAccess $true }
        Invoke-Node 'MQ interruption convergence' @('tests/v08/recovery-check.mjs','fault-converge','--name','mq')

        Write-Host '== Recovery 1: Redis lost before the relay forwarded accepted requests'
        Restart-Marketing '--starhub.marketing.relay.enabled=false' '--starhub.marketing.relay.enabled=false' 'norelay'
        Invoke-Node 'Redis loss (not forwarded) start' @('tests/v08/recovery-check.mjs','lost-start')
        Restart-Marketing '' '' 'after-loss'
        Invoke-Node 'Redis loss (not forwarded) recovery' @('tests/v08/recovery-check.mjs','lost-finish')

        Write-Host '== Recovery 2: Redis lost after forwarding; rebuild refused until the queue drained'
        Restart-Marketing '--starhub.marketing.worker.enabled=false' '--starhub.marketing.worker.enabled=false' 'queued'
        Invoke-Node 'Redis loss (queued) start' @('tests/v08/recovery-check.mjs','queued-start')
        Restart-Marketing '' '' 'drained'
        Invoke-Node 'Redis loss (queued) recovery' @('tests/v08/recovery-check.mjs','queued-finish')

        Write-Host '== Recovery 3: RabbitMQ ready=0 but unacked>0 (a worker holds the message); rebuild refused'
        Restart-Marketing '--starhub.marketing.fault.hold-before-commit-ms=20000' '--starhub.marketing.worker.enabled=false' 'unacked'
        Invoke-Node 'Unacked start' @('tests/v08/recovery-check.mjs','unacked-start')
        Invoke-Node 'Unacked finish' @('tests/v08/recovery-check.mjs','unacked-finish')

        Write-Host '== Recovery 4: administrators submit rebuild and resume concurrently on both instances'
        Restart-Marketing '' '' 'concurrent'
        Invoke-Node 'Concurrent recovery start' @('tests/v08/recovery-check.mjs','concurrent-start')
        Invoke-Node 'Concurrent recovery finish' @('tests/v08/recovery-check.mjs','concurrent-finish')

        Write-Host '== Recovery 5: MySQL refuses accepted requests; compensation returns each place exactly once'
        Restart-Marketing '--starhub.marketing.worker.enabled=false' '--starhub.marketing.worker.enabled=false' 'compensation'
        Invoke-Node 'Compensation start' @('tests/v08/recovery-check.mjs','compensation-start')
        # The scheduled compensator runs once at start-up and then every 10 min; holding each message 3 s makes
        # that start-up run finish before the refusals exist, so the pending rows wait for the administrators.
        Restart-Marketing '--starhub.marketing.compensation.ms=600000 --starhub.marketing.fault.hold-before-commit-ms=3000' '--starhub.marketing.worker.enabled=false' 'compensating'
        Invoke-Node 'Compensation finish' @('tests/v08/recovery-check.mjs','compensation-finish')

        Write-Host '== Recovery 6: messages of the old epoch arrive late, after an administrator rebuilt the campaign'
        Restart-Marketing '--starhub.marketing.worker.enabled=false' '--starhub.marketing.worker.enabled=false' 'late'
        Invoke-Node 'Late message start' @('tests/v08/recovery-check.mjs','late-start')
        Restart-Marketing '' '' 'after-late'
        Invoke-Node 'Late message finish' @('tests/v08/recovery-check.mjs','late-finish')

        Write-Host '== Redemption rollback: the record insert fails inside the transaction'
        Restart-Marketing '--starhub.marketing.fault.fail-redemption=true' '' 'fail-redemption'
        Invoke-Node 'Redemption rollback' @('tests/v08/merchant-check.mjs','rollback-start')
        Restart-Marketing '' '' 'final'
        Invoke-Node 'Redemption retry' @('tests/v08/merchant-check.mjs','rollback-finish')
        $summary.Add('faults: backlog, relay takeover (+pending blocks rebuild), commit redelivery, confirm-lost, ack-lost, MQ interruption, 2x Redis loss, unacked, concurrent recovery, compensation, late messages, redemption rollback')
    }

    Write-Host '== Final reconciliation of every test campaign and log scan for usable codes'
    Invoke-Node 'Reconcile all' @('tests/v08/recovery-check.mjs','reconcile-all')
    Invoke-Node 'Independent ledger audit' @('tests/v08/recovery-check.mjs','audit')
    Invoke-Node 'Log scan' @('tests/v08/merchant-check.mjs','logs')
    $queues=& $ctl list_queues -p $schema name messages_ready messages_unacknowledged
    Write-Host ($queues -join "`n")
    $failed=$false
    Write-Host 'V0.8 isolated acceptance finished.'
    $summary | ForEach-Object { Write-Host "  - $_" }
} finally {
    if($failed){
        try {
            $diag=@("schema $schema")
            $diag+=& $ctl list_queues -p $schema name messages_ready messages_unacknowledged
            $diag+=(redis-cli -p 16383 --scan --pattern 'starhub:mkt:*' | Select-Object -First 200)
            foreach($port in 8134,8135){
                try { $diag+=(Invoke-RestMethod "http://127.0.0.1:$port/internal/marketing/campaigns" -Headers @{'X-Internal-Key'=$env:STARHUB_INTERNAL_KEY;'X-Operator-Id'='1'} -TimeoutSec 3 | ConvertTo-Json -Depth 6) } catch {}
            }
            $diag | Set-Content -Encoding utf8 .local/v08-diagnostics.txt
            Write-Warning 'Acceptance failed. Diagnostics: .local/v08-diagnostics.txt, logs: .local/v08-*.log, load reports: .local/v08-*.json'
        } catch { Write-Warning "Could not collect diagnostics: $_" }
    }
    foreach($p in @($procs.Values)+$others){ if($p -and !$p.HasExited){$p.Kill();$p.WaitForExit()} }
    if($schema -match '^shv08[a-f0-9]{16}$'){
        if($vhost){ & $ctl delete_vhost $schema }
        if($mktAccount){Invoke-RootSql "DROP USER '$mkt'@'127.0.0.1';"}
        if($mktCreated){Invoke-RootSql "DROP DATABASE IF EXISTS $mkt;"}
        if($account){Invoke-RootSql "DROP USER '$schema'@'127.0.0.1';"}
        if($created){Invoke-RootSql "DROP DATABASE $schema;"}
        if($upCreated){Invoke-RootSql "DROP DATABASE IF EXISTS $up;"}
        if($freshCreated){Invoke-RootSql "DROP DATABASE IF EXISTS $fresh;"}
        if(Test-Path $stateFile){Remove-Item -LiteralPath $stateFile}
        if(Test-Path ".local/$schema-lib"){Remove-Item -LiteralPath ".local/$schema-lib" -Recurse -Force}
        if(Test-Path ".local/$schema-late.txt"){Remove-Item -LiteralPath ".local/$schema-late.txt"}
    }
    foreach($name in 'DB_PASSWORD','MKT_DB_PASSWORD','STARHUB_STUDENT1','STARHUB_STUDENT2','STARHUB_STUDENT3','STARHUB_JWT_KEY','STARHUB_INTERNAL_KEY','STARHUB_NACOS_PASSWORD','STARHUB_WEB_PORT','STARHUB_GATEWAY_URL','STARHUB_WEB_URL','STARHUB_UI_STUB','STARHUB_V08_LIVE','STARHUB_WRITE_TEST','STARHUB_MARKETING_INTERNAL','V08_AMQP_CP'){
        [Environment]::SetEnvironmentVariable($name,$null)
    }
}
