# V0.9 isolated acceptance: product chat (IM service, WebSocket, outbox, multi-instance routing,
# offline sync, faults, permissions, browser checks) plus a Core regression through the gateway.
# Needs MySQL 13306 (infra/start.ps1 or a plain mysqld on 13306 with .local/db.key) and, with -Nacos,
# Nacos on 8848. RabbitMQ and Elasticsearch are NOT needed (Core runs with its outbox off and the
# search fallback). Windows PowerShell 5.1 or PowerShell 7; Node 22.18+ (TypeScript type stripping).
#   powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v09.ps1 [-ServerRoot <copy>/server] [-Nacos] [-SkipUi] [-SkipFaults] [-DesktopTest]
# Creates and later removes only its own resources, also when a step fails:
#   MySQL   shv09<hex16> (Core, its own account) and shv09<hex16>i (IM, account with SELECT/INSERT/UPDATE only)
#   Redis   its own redis-server on 16384 without persistence
#   Nacos   (-Nacos) discovery group shv09<hex16>
#   Ports   8084 gateway, 8116 core, 8141/8142 IM a/b, 16384 Redis, 5182 web dev server
#   Files   .local/shv09<hex16>-state.json (removed); .local/v09-*.log|err, .local/v09-metrics.json,
#           .local/v09-screens/*.png (kept, no secrets)
# Never touches starhub_demo, starhub_im, Redis 16379, RabbitMQ, Elasticsearch, OSS or running services.
param(
    [string]$ServerRoot='server',
    [switch]$Nacos,
    [switch]$SkipUi,
    [switch]$DesktopTest,
    [switch]$SkipFaults
)
$ErrorActionPreference='Stop'
$OutputEncoding=New-Object System.Text.UTF8Encoding $false
Set-Location (Split-Path $PSScriptRoot)
$ports=8084,8116,8141,8142,16384,5182
if(Get-NetTCPConnection -State Listen -LocalPort $ports -ErrorAction SilentlyContinue){throw "Test ports busy: $($ports -join ',')"}
if(!(Get-NetTCPConnection -State Listen -LocalPort 13306 -ErrorAction SilentlyContinue)){throw 'MySQL 13306 is not listening. Start it first (infra/start.ps1).'}
if(!(Test-Path .local/db.key)){throw 'Missing .local/db.key for MySQL 13306'}
if($Nacos -and !(Get-NetTCPConnection -State Listen -LocalPort 8848 -ErrorAction SilentlyContinue)){throw 'Nacos (8848) is not listening.'}
foreach($jar in 'core','gateway','im'){
    if(!(Test-Path "$ServerRoot/$jar/target/$jar-1.0-SNAPSHOT.jar")){throw "Missing $jar jar in $ServerRoot. Run infra/build.ps1 (or package a copy and pass -ServerRoot)."}
}
foreach($tool in 'mysql','redis-server','redis-cli','node'){
    if(!(Get-Command $tool -ErrorAction SilentlyContinue)){throw "$tool is not on PATH"}
}
$nodeVersion=[version]((& node --version).TrimStart('v'))
if($nodeVersion -lt [version]'22.18.0'){throw "Node $nodeVersion is too old: 22.18+ runs the TypeScript engine without a build"}
if(!$SkipUi -and !(Test-Path apps/web/node_modules/@playwright/test)){throw 'apps/web/node_modules missing: run npm ci in apps/web or pass -SkipUi'}

$schema='shv09'+[guid]::NewGuid().ToString('N').Substring(0,16)
$imdb=$schema+'i'
$stateFile=".local/$schema-state.json"
function Invoke-RootSql([string]$query) {
    $previous=$env:MYSQL_PWD
    try {
        $env:MYSQL_PWD=(Get-Content .local/db.key -Raw).Trim()
        $query | mysql --no-defaults --protocol=TCP '-h127.0.0.1' -P13306 -uroot --default-character-set=utf8mb4 -N -B
        if($LASTEXITCODE){throw 'Test database operation failed'}
    } finally {$env:MYSQL_PWD=$previous}
}

$procs=@{}
$watch=New-Object System.Collections.Generic.HashSet[string]
$others=@()
function Wait-Until([scriptblock]$check,[string]$label,[int]$seconds=90){
    for($i=0;$i -lt $seconds*2;$i++){
        try { if(& $check){return} } catch {}
        foreach($n in $watch){ if($procs[$n].HasExited){throw "Test process $n stopped while waiting for $label. See .local/v09-$n.log"} }
        Start-Sleep -Milliseconds 500
    }
    throw "Timed out waiting for $label"
}
function Start-TestJava([string]$name,[string]$arguments,[string]$log=$name){
    if($Nacos){
        $arguments+=" --spring.profiles.active=local,nacos --spring.cloud.nacos.discovery.group=$schema"
    }
    $p=Start-Process "$javaHome/bin/java.exe" -ArgumentList $arguments -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput ".local/v09-$log.log" -RedirectStandardError ".local/v09-$log.err"
    $script:procs[$name]=$p
    [void]$script:watch.Add($name)
    return $p
}
function Stop-TestJava([string]$name){
    [void]$script:watch.Remove($name)
    $p=$script:procs[$name]
    if($p -and !$p.HasExited){$p.Kill();$p.WaitForExit()}
}
$imJar=''
function Start-Im([string]$name,[string]$extra='',[string]$log=$name){
    $port=if($name -eq 'im-a'){8141}else{8142}
    Start-TestJava $name "$imJar --server.port=$port $extra" $log | Out-Null
    Wait-Until { (Invoke-RestMethod "http://127.0.0.1:$port/api/v1/im/health" -TimeoutSec 2).data.status -eq 'UP' } "IM $port"
}
function Restart-Im([string]$aExtra,[string]$bExtra,[string]$label){
    Stop-TestJava im-a
    Stop-TestJava im-b
    Start-Im im-a $aExtra "im-a-$label"
    Start-Im im-b $bExtra "im-b-$label"
    if($Nacos){ Wait-Until { Test-ImRoute } 'IM in the gateway load balancer' 60 }
}
function Test-ImRoute(){
    (Invoke-RestMethod 'http://127.0.0.1:8084/api/v1/im/health' -TimeoutSec 2).data.status -eq 'UP'
}
function Invoke-Node([string]$label,[string[]]$nodeArgs){
    & node @nodeArgs
    if($LASTEXITCODE){throw "$label failed"}
}
function Invoke-Check([string]$mode){ Invoke-Node "chat-check $mode" @('tests/v09/chat-check.mjs',$mode) }
function Get-FaultCount([string]$log){
    $count=0
    foreach($f in ".local/v09-$log.log",".local/v09-$log.err"){
        if(Test-Path $f){ $count+=@(Select-String -Path $f -Pattern 'Fault injection' -SimpleMatch).Count }
    }
    return $count
}

$javaHome=& { $ErrorActionPreference='Continue'; (java -XshowSettings:properties -version 2>&1 | ForEach-Object { "$_" } | Select-String '^\s*java.home = ').ToString().Split('=',2)[1].Trim() }
foreach($name in 'OSS_ACCESS_KEY_ID','OSS_ACCESS_KEY_SECRET','ALIBABA_CLOUD_ACCESS_KEY_ID','ALIBABA_CLOUD_ACCESS_KEY_SECRET','STARHUB_SEARCH_URL','CORE_URL','STARHUB_REDIS_PORT','STARHUB_REDIS_HOST'){
    [Environment]::SetEnvironmentVariable($name,$null)
}
$env:STARHUB_STORAGE='local'
$env:SPRING_PROFILES_ACTIVE='local'
$env:DB_USER=$schema
$env:DB_PASSWORD=[guid]::NewGuid().ToString('N')
$env:DB_URL="jdbc:mysql://127.0.0.1:13306/$($schema)?allowPublicKeyRetrieval=true&sslMode=DISABLED&connectionTimeZone=UTC"
$env:IM_DB_USER=$imdb
$env:IM_DB_PASSWORD=[guid]::NewGuid().ToString('N')
$env:IM_DB_URL="jdbc:mysql://127.0.0.1:13306/$($imdb)?allowPublicKeyRetrieval=true&sslMode=DISABLED&connectionTimeZone=UTC"
foreach($name in 'STUDENT1','STUDENT2','STUDENT3','JWT_KEY','INTERNAL_KEY'){
    Set-Item "env:STARHUB_$name" ([guid]::NewGuid().ToString('N'))
}
$env:STARHUB_OUTBOX_ENABLED='false'
# The test page origin (Vite on 5182) is the only browser origin allowed to open the socket.
$env:STARHUB_IM_ORIGINS='http://127.0.0.1:5182'
$env:STARHUB_WS_ORIGINS='http://127.0.0.1:5182'
$coreRoute='--starhub.core.url=http://127.0.0.1:8116'
$gatewayRoutes='--core.uri=http://127.0.0.1:8116 --im.uri=http://127.0.0.1:8141 --marketing.uri=http://127.0.0.1:9'
if($Nacos){
    $env:STARHUB_NACOS_ADDR='127.0.0.1:8848'
    $env:STARHUB_NACOS_USERNAME='nacos'
    $env:STARHUB_NACOS_PASSWORD=(Get-Content .local/nacos.key -Raw).Trim()
    $coreRoute=$gatewayRoutes=''
}
$imJar="-Xmx256m -jar $ServerRoot/im/target/im-1.0-SNAPSHOT.jar --spring.data.redis.port=16384 $coreRoute --starhub.im.listing-cache-ms=500"
$gatewayJar="-Xmx256m -jar $ServerRoot/gateway/target/gateway-1.0-SNAPSHOT.jar --server.port=8084 $gatewayRoutes --spring.data.redis.port=16384"
$created=$account=$imCreated=$imAccount=$false
$failed=$true
$summary=New-Object System.Collections.Generic.List[string]
if(Test-Path .local/v09-metrics.json){Remove-Item -LiteralPath .local/v09-metrics.json}
try {
    Write-Host '== Engine unit tests (apps/web/src/im/engine.ts under Node)'
    Invoke-Node 'Engine unit tests' @('--test','tests/v09/engine.test.mjs')
    $summary.Add('engine unit tests: node --test tests/v09/engine.test.mjs')

    Write-Host "== Databases: Core $schema, IM $imdb (im.sql applied twice: repeatable)"
    Invoke-RootSql "CREATE DATABASE $schema CHARACTER SET utf8mb4;"
    $created=$true
    Invoke-RootSql "CREATE USER '$schema'@'127.0.0.1' IDENTIFIED BY '$env:DB_PASSWORD';"
    $account=$true
    Invoke-RootSql "GRANT ALL ON $schema.* TO '$schema'@'127.0.0.1';"
    foreach($file in 'schema','seed','v03','v04','v05','trade-demo','v14','v23','v24'){
        $sql=(Get-Content "infra/$file.sql" -Raw -Encoding UTF8).Replace('starhub_demo',$schema) -replace '(?m)^GRANT .*',''
        Invoke-RootSql $sql
    }
    $imSql=(Get-Content infra/im.sql -Raw -Encoding UTF8).Replace('starhub_im',$imdb)
    Invoke-RootSql $imSql
    $imCreated=$true
    Invoke-RootSql $imSql
    Invoke-RootSql "CREATE USER '$imdb'@'127.0.0.1' IDENTIFIED BY '$env:IM_DB_PASSWORD';"
    $imAccount=$true
    Invoke-RootSql "GRANT SELECT, INSERT, UPDATE ON $imdb.* TO '$imdb'@'127.0.0.1';"
    $grants=Invoke-RootSql "SHOW GRANTS FOR '$imdb'@'127.0.0.1';"
    if(($grants -join ' ') -match 'DELETE|ALL PRIVILEGES|DROP|ALTER'){throw "IM account has too many privileges: $grants"}
    $summary.Add('IM schema repeatable; IM account SELECT/INSERT/UPDATE on its own schema only')

    $redis=Start-Process redis-server -ArgumentList '--bind 127.0.0.1 --port 16384 --save "" --appendonly no --dbfilename test-v09.rdb' -WorkingDirectory .local -WindowStyle Hidden -PassThru
    $others+=$redis
    Start-TestJava core "-Xmx384m -Dserver.address=127.0.0.1 -jar $ServerRoot/core/target/core-1.0-SNAPSHOT.jar --server.port=8116 --spring.data.redis.port=16384 --starhub.outbox.enabled=false --starhub.search.url=http://127.0.0.1:9" | Out-Null
    Wait-Until { (Invoke-RootSql "SELECT COUNT(*) FROM $schema.student_account;") -eq '3' } 'student accounts'
    # v09u100001..100013: campus-1 students with student1's password hash (test schema only).
    Invoke-RootSql @"
INSERT INTO $schema.app_user(id,campus_id) WITH RECURSIVE n(i) AS (SELECT 100001 UNION ALL SELECT i+1 FROM n WHERE i<100013) SELECT i,1 FROM n;
SET @h=(SELECT password_hash FROM $schema.student_account WHERE user_id=1);
INSERT INTO $schema.student_account(user_id,username,password_hash) SELECT id,CONCAT('v09u',id),@h FROM $schema.app_user WHERE id BETWEEN 100001 AND 100013;
"@
    Wait-Until { (Invoke-RestMethod 'http://127.0.0.1:8116/api/v1/ping' -TimeoutSec 2).data -eq 'pong' } 'core ping'
    Start-Im im-a
    Start-Im im-b
    Start-TestJava gateway $gatewayJar | Out-Null
    Wait-Until { Test-ImRoute } 'IM through the gateway'
    Wait-Until { (Invoke-RestMethod 'http://127.0.0.1:8084/api/v1/ping' -TimeoutSec 2).data -eq 'pong' } 'core through the gateway'

    Write-Host '== Functional: conversations, idempotency, permissions, cards, read cursor, listing rules, rate limit'
    Invoke-Check functional
    $summary.Add('functional: 50 concurrent opens, 100 concurrent retries, conflicts, cards, third person, unread, listing states, 429')
    Write-Host '== Realtime across instances, multi-device, 100+100 messages'
    Invoke-Check realtime
    $summary.Add('realtime: cross-instance push, multi-device, receipts, 200 concurrent messages equal DB')
    Write-Host '== Offline catch-up'
    Invoke-Check offline
    $summary.Add('offline: 50 offline + concurrent new messages, page size 10, history upward')
    Write-Host '== Sessions and handshakes'
    Invoke-Check sessions
    $summary.Add('sessions: device removal, logout, ticket replay, auth timeout, origins, socket via gateway')
    Write-Host '== Core regression through the gateway'
    Invoke-Check regress
    $summary.Add('regression: me, listing, campus isolation, search fallback, order reserve/replay/cancel')

    if(!$SkipUi){
        Write-Host '== Browser: Playwright chat (two contexts, desktop and 390 px, screenshots)'
        $env:STARHUB_WEB_PORT='5182'
        $env:STARHUB_GATEWAY_URL='http://127.0.0.1:8084'
        $web=Start-Process node -ArgumentList 'node_modules/vite/bin/vite.js' -WorkingDirectory (Resolve-Path apps/web).Path -WindowStyle Hidden -PassThru `
            -RedirectStandardOutput .local/v09-web.log -RedirectStandardError .local/v09-web.err
        $others+=$web
        Wait-Until { (Invoke-WebRequest 'http://127.0.0.1:5182/' -UseBasicParsing -TimeoutSec 2).StatusCode -eq 200 } 'web dev server'
        $env:STARHUB_WEB_URL='http://127.0.0.1:5182'
        $env:STARHUB_V09_LIVE='1'
        $env:STARHUB_V09_SHOTS=(Join-Path (Resolve-Path .local).Path 'v09-screens')
        Push-Location apps/web
        try {
            & npx.cmd playwright test tests/chat.spec.ts --reporter=line --workers=1 --output ../../.local/v09-playwright
            if($LASTEXITCODE){throw 'Playwright chat tests failed'}
        } finally { Pop-Location }
        $summary.Add('browser: chat.spec.ts (4 tests) with screenshots in .local/v09-screens')
    }

    Invoke-Node 'Private file transfer' @('tests/v09/files-check.mjs')
    $summary.Add('private file: chunk resume, idempotent binding, Range and membership')
    if($DesktopTest){
        $env:STARHUB_GATEWAY_URL='http://127.0.0.1:8084'
        Invoke-Node 'Desktop client' @('apps/desktop/tests/live.mjs')
        $summary.Add('desktop: apps/desktop/tests/live.mjs')
    }

    if(!$SkipFaults){
        Write-Host '== Fault 1: dropped, duplicated, delayed and failed pushes on both instances'
        $faultArgs='--starhub.im.fault.drop-push-every=3 --starhub.im.fault.duplicate-push-every=4 --starhub.im.fault.delay-push-max-ms=300 --starhub.im.fault.fail-publish-every=5'
        Restart-Im $faultArgs $faultArgs 'faults'
        Invoke-Check faults
        $n=(Get-FaultCount 'im-a-faults')+(Get-FaultCount 'im-b-faults')
        if($n -lt 5){throw "push faults did not trigger ($n)"}
        Write-Host "  faults injected: $n"
        Write-Host '== Fault 2: push fails after the commit; the outbox relay publishes it again'
        Restart-Im '--starhub.im.fault.fail-publish-every=2' '' 'republish'
        Invoke-Check republish
        Write-Host '== Fault 3: failure after the insert rolls the transaction back'
        Restart-Im '--starhub.im.fault.fail-after-insert=true' '' 'rollback'
        Invoke-Check rollback-start
        Restart-Im '' '' 'after-rollback'
        Invoke-Check rollback-finish
        Write-Host '== Fault 4: IM instance a crashes (killed) and restarts'
        Invoke-Check crash-start
        Stop-TestJava im-a
        Invoke-Check crash-during
        Start-Im im-a '' 'im-a-restarted'
        Invoke-Check crash-finish
        $summary.Add('faults: drop/duplicate/delay/fail pushes, relay republish, rollback, instance crash and restart')
    }

    Write-Host '== Log scan'
    Invoke-Check logs
    $failed=$false
    Write-Host 'V0.9 isolated acceptance finished.'
    $summary | ForEach-Object { Write-Host "  - $_" }
    if(Test-Path .local/v09-metrics.json){ Write-Host (Get-Content .local/v09-metrics.json -Raw) }
} finally {
    if($failed){
        try {
            $diag=@("schema $schema")
            try { $diag+=Invoke-RootSql "SELECT state, COUNT(*), MAX(attempts) FROM $imdb.outbox GROUP BY state;" } catch {}
            try { $diag+=Invoke-RootSql "SELECT id, listing_id, buyer_id, last_seq FROM $imdb.conversation ORDER BY id;" } catch {}
            $diag | Set-Content -Encoding utf8 .local/v09-diagnostics.txt
            Write-Warning 'Acceptance failed. Diagnostics: .local/v09-diagnostics.txt, logs: .local/v09-*.log'
        } catch { Write-Warning "Could not collect diagnostics: $_" }
    }
    foreach($p in @($procs.Values)+$others){ if($p -and !$p.HasExited){$p.Kill();$p.WaitForExit()} }
    if($schema -match '^shv09[a-f0-9]{16}$'){
        if($imAccount){Invoke-RootSql "DROP USER '$imdb'@'127.0.0.1';"}
        if($imCreated){Invoke-RootSql "DROP DATABASE IF EXISTS $imdb;"}
        if($account){Invoke-RootSql "DROP USER '$schema'@'127.0.0.1';"}
        if($created){Invoke-RootSql "DROP DATABASE $schema;"}
        if(Test-Path $stateFile){Remove-Item -LiteralPath $stateFile}
    }
    foreach($name in 'DB_PASSWORD','IM_DB_PASSWORD','STARHUB_STUDENT1','STARHUB_STUDENT2','STARHUB_STUDENT3','STARHUB_JWT_KEY','STARHUB_INTERNAL_KEY','STARHUB_NACOS_PASSWORD','STARHUB_WEB_PORT','STARHUB_GATEWAY_URL','STARHUB_WEB_URL','STARHUB_V09_LIVE','STARHUB_V09_SHOTS','STARHUB_IM_ORIGINS','STARHUB_WS_ORIGINS'){
        [Environment]::SetEnvironmentVariable($name,$null)
    }
}
