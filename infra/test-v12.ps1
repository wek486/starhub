# V0.12 isolated acceptance: campus community (posts, cursor feed, comments, reports with automatic hiding,
# moderation, lost and found) and campus events (200 people for 50 places, cancel, idempotent check-in,
# check-in window, code guessing limit) plus the mobile H5 pages in a browser.
# Needs MySQL 13306 (with .local/db.key). RabbitMQ, Elasticsearch, Nacos and IM are NOT needed.
#   powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v12.ps1 [-ServerRoot <copy>/server] [-SkipUi]
# Creates and later removes only its own resources, also when a step fails:
#   MySQL   shv12<hex16> (database and account of the same name)
#   Redis   its own redis-server on 16386 without persistence
#   Ports   8086 gateway, 8118 core, 16386 Redis, 5186 mobile H5 preview
#   Files   .local/v12-*.log|err, .local/v12-screens/*.png (kept, no secrets)
# Never touches starhub_demo, Redis 16379, RabbitMQ, Elasticsearch, OSS or running services.
param(
    [string]$ServerRoot='server',
    [switch]$SkipUi
)
$ErrorActionPreference='Stop'
$OutputEncoding=New-Object System.Text.UTF8Encoding $false
Set-Location (Split-Path $PSScriptRoot)
$ports=8086,8118,16386,5186
if(Get-NetTCPConnection -State Listen -LocalPort $ports -ErrorAction SilentlyContinue){throw "Test ports busy: $($ports -join ',')"}
if(!(Get-NetTCPConnection -State Listen -LocalPort 13306 -ErrorAction SilentlyContinue)){throw 'MySQL 13306 is not listening.'}
if(!(Test-Path .local/db.key)){throw 'Missing .local/db.key for MySQL 13306'}
foreach($jar in 'core','gateway'){
    if(!(Test-Path "$ServerRoot/$jar/target/$jar-1.0-SNAPSHOT.jar")){throw "Missing $jar jar in $ServerRoot. Package a copy and pass -ServerRoot."}
}
foreach($tool in 'mysql','redis-server','node'){
    if(!(Get-Command $tool -ErrorAction SilentlyContinue)){throw "$tool is not on PATH"}
}
if(!$SkipUi -and !(Test-Path apps/mobile/dist/build/h5/index.html)){throw 'Build the H5 client first: npm run build:h5 in apps/mobile (or pass -SkipUi)'}

$schema='shv12'+[guid]::NewGuid().ToString('N').Substring(0,16)
function Invoke-RootSql([string]$query) {
    $previous=$env:MYSQL_PWD
    try {
        $env:MYSQL_PWD=(Get-Content .local/db.key -Raw).Trim()
        $query | mysql --no-defaults --protocol=TCP '-h127.0.0.1' -P13306 -uroot --default-character-set=utf8mb4 -N -B
        if($LASTEXITCODE){throw 'Test database operation failed'}
    } finally {$env:MYSQL_PWD=$previous}
}
$procs=@()
function Wait-Until([scriptblock]$check,[string]$label,[int]$seconds=90){
    for($i=0;$i -lt $seconds*2;$i++){
        try { if(& $check){return} } catch {}
        foreach($p in $script:procs){ if($p.HasExited){throw "A test process stopped while waiting for $label. See .local/v12-*.log"} }
        Start-Sleep -Milliseconds 500
    }
    throw "Timed out waiting for $label"
}
function Start-Logged([string]$file,[string]$arguments,[string]$log){
    $p=Start-Process $file -ArgumentList $arguments -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput ".local/v12-$log.log" -RedirectStandardError ".local/v12-$log.err"
    $script:procs+=$p
    return $p
}
function Invoke-Check([string]$mode){
    & node tests/v12/community-check.mjs $mode
    if($LASTEXITCODE){throw "community-check $mode failed"}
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
foreach($name in 'STUDENT1','STUDENT2','STUDENT3','JWT_KEY','INTERNAL_KEY'){
    Set-Item "env:STARHUB_$name" ([guid]::NewGuid().ToString('N'))
}
$created=$account=$false
$failed=$true
$summary=New-Object System.Collections.Generic.List[string]
try {
    Write-Host "== Database $schema (v12.sql applied twice: repeatable)"
    Invoke-RootSql "CREATE DATABASE $schema CHARACTER SET utf8mb4;"
    $created=$true
    Invoke-RootSql "CREATE USER '$schema'@'127.0.0.1' IDENTIFIED BY '$env:DB_PASSWORD';"
    $account=$true
    Invoke-RootSql "GRANT ALL ON $schema.* TO '$schema'@'127.0.0.1';"
    foreach($file in 'schema','seed','v03','v04','v05','trade-demo','v11','v12','v12','community-demo','v14','v16','v16','v23','v24'){
        $sql=(Get-Content "infra/$file.sql" -Raw -Encoding UTF8).Replace('starhub_demo',$schema) -replace '(?m)^GRANT .*',''
        Invoke-RootSql $sql
    }
    $summary.Add('schema: v12.sql applied twice on top of V0.11 schema, with community demo data')

    $redis=Start-Process redis-server -ArgumentList '--bind 127.0.0.1 --port 16386 --save "" --appendonly no --dbfilename test-v12.rdb' -WorkingDirectory .local -WindowStyle Hidden -PassThru
    $procs+=$redis
    Start-Logged "$javaHome/bin/java.exe" "-Xmx384m -Dserver.address=127.0.0.1 -jar $ServerRoot/core/target/core-1.0-SNAPSHOT.jar --server.port=8118 --spring.data.redis.port=16386 --starhub.outbox.enabled=false --starhub.search.url=http://127.0.0.1:9 " core | Out-Null
    Wait-Until { (Invoke-RootSql "SELECT COUNT(*) FROM $schema.student_account;") -eq '3' } 'student accounts'
    # v12u300001..300600: campus-1 students with student1's password hash (test schema only).
    Invoke-RootSql @"
SET SESSION cte_max_recursion_depth=1000;
INSERT INTO $schema.app_user(id,campus_id) WITH RECURSIVE n(i) AS (SELECT 300001 UNION ALL SELECT i+1 FROM n WHERE i<300600) SELECT i,1 FROM n;
SET @h=(SELECT password_hash FROM $schema.student_account WHERE user_id=1);
INSERT INTO $schema.student_account(user_id,username,password_hash) SELECT id,CONCAT('v12u',id),@h FROM $schema.app_user WHERE id BETWEEN 300001 AND 300600;
"@
    Wait-Until { (Invoke-RestMethod 'http://127.0.0.1:8118/api/v1/ping' -TimeoutSec 2).data -eq 'pong' } 'core ping'
    Start-Logged "$javaHome/bin/java.exe" "-Xmx256m -jar $ServerRoot/gateway/target/gateway-1.0-SNAPSHOT.jar --server.port=8086 --core.uri=http://127.0.0.1:8118 --im.uri=http://127.0.0.1:9 --marketing.uri=http://127.0.0.1:9 --spring.data.redis.port=16386" gateway | Out-Null
    Wait-Until { (Invoke-RestMethod 'http://127.0.0.1:8086/api/v1/ping' -TimeoutSec 2).data -eq 'pong' } 'core through the gateway'

    Invoke-Check posts
    $summary.Add('posts: validation, idempotency, 46 posts paged by cursor, kind filter, campus isolation, comment retries')
    Invoke-Check reports
    $summary.Add('reports: one per person, concurrent reports hide exactly once, moderation hide/restore with audit')
    Invoke-Check lostfound
    $summary.Add('lost and found: resolve, archive, permissions')
    Invoke-Check checkin
    $summary.Add('events: 200 people for 50 places, cancel frees one place, idempotent check-in, window, roster')
    Invoke-Check covers
    $summary.Add('event covers: own upload only, readable on the event campus, 404 elsewhere')
    Invoke-Check limits
    $summary.Add('limits: check-in code guessing and post flooding get 429')

    if(!$SkipUi){
        Write-Host '== Mobile H5 client (390 px): community feed, post, comment, lost and found, events'
        $env:H5_GATEWAY='http://127.0.0.1:8086'
        $env:H5_PORT='5186'
        Start-Logged node 'tests/v11/h5-server.mjs' h5 | Out-Null
        Wait-Until { (Invoke-WebRequest 'http://127.0.0.1:5186/' -UseBasicParsing -TimeoutSec 2).StatusCode -eq 200 } 'H5 preview server'
        $env:V12_SHOTS=(Join-Path (Resolve-Path .local).Path 'v12-screens')
        & node tests/v12/mobile-ui.mjs
        if($LASTEXITCODE){throw 'mobile UI check failed'}
        $summary.Add('mobile: H5 build driven by Playwright, screenshots in .local/v12-screens')
    }

    Write-Host '== Log scan: no access tokens in service logs'
    $hits=Select-String -Path .local/v12-core.log,.local/v12-core.err,.local/v12-gateway.log,.local/v12-gateway.err -Pattern 'Bearer ' -SimpleMatch
    if($hits){throw "Sensitive text in logs: $($hits | Select-Object -First 3)"}
    $summary.Add('logs: no Bearer tokens')
    $failed=$false
    Write-Host 'V0.12 isolated acceptance finished.'
    $summary | ForEach-Object { Write-Host "  - $_" }
} finally {
    if($failed){ Write-Warning 'Acceptance failed. Logs: .local/v12-*.log' }
    foreach($p in $procs){ if($p -and !$p.HasExited){$p.Kill();$p.WaitForExit()} }
    if($schema -match '^shv12[a-f0-9]{16}$'){
        if($account){Invoke-RootSql "DROP USER '$schema'@'127.0.0.1';"}
        if($created){Invoke-RootSql "DROP DATABASE $schema;"}
    }
    foreach($name in 'DB_PASSWORD','STARHUB_STUDENT1','STARHUB_STUDENT2','STARHUB_STUDENT3','STARHUB_JWT_KEY','STARHUB_INTERNAL_KEY','H5_GATEWAY','H5_PORT','V12_SHOTS'){
        [Environment]::SetEnvironmentVariable($name,$null)
    }
}
