# V0.11 isolated acceptance: campus errands (runner qualification, 50-way concurrent grab, per-runner cap,
# pickup timeout with reassignment and epoch fencing, pickup racing the timeout job, notices, gateway
# limits) plus the mobile H5 client in a browser.
# Needs MySQL 13306 (with .local/db.key). RabbitMQ, Elasticsearch, Nacos and IM are NOT needed.
#   powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v11.ps1 [-ServerRoot <copy>/server] [-SkipUi]
# Creates and later removes only its own resources, also when a step fails:
#   MySQL   shv11<hex16> (database and account of the same name)
#   Redis   its own redis-server on 16385 without persistence
#   Ports   8085 gateway, 8117 core, 16385 Redis, 5185 mobile H5 preview
#   Files   .local/v11-*.log|err, .local/v11-screens/*.png (kept, no secrets)
# Never touches starhub_demo, Redis 16379, RabbitMQ, Elasticsearch, OSS or running services.
param(
    [string]$ServerRoot='server',
    [switch]$SkipUi
)
$ErrorActionPreference='Stop'
$OutputEncoding=New-Object System.Text.UTF8Encoding $false
Set-Location (Split-Path $PSScriptRoot)
$ports=8085,8117,16385,5185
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

$schema='shv11'+[guid]::NewGuid().ToString('N').Substring(0,16)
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
        foreach($p in $script:procs){ if($p.HasExited){throw "A test process stopped while waiting for $label. See .local/v11-*.log"} }
        Start-Sleep -Milliseconds 500
    }
    throw "Timed out waiting for $label"
}
function Start-Logged([string]$file,[string]$arguments,[string]$log){
    $p=Start-Process $file -ArgumentList $arguments -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput ".local/v11-$log.log" -RedirectStandardError ".local/v11-$log.err"
    $script:procs+=$p
    return $p
}
function Invoke-Check([string]$mode){
    & node tests/v11/errand-check.mjs $mode
    if($LASTEXITCODE){throw "errand-check $mode failed"}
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
$env:V11_PICKUP_SECONDS='4'
$created=$account=$false
$failed=$true
$summary=New-Object System.Collections.Generic.List[string]
try {
    Write-Host "== Database $schema (v11.sql applied twice: repeatable)"
    Invoke-RootSql "CREATE DATABASE $schema CHARACTER SET utf8mb4;"
    $created=$true
    Invoke-RootSql "CREATE USER '$schema'@'127.0.0.1' IDENTIFIED BY '$env:DB_PASSWORD';"
    $account=$true
    Invoke-RootSql "GRANT ALL ON $schema.* TO '$schema'@'127.0.0.1';"
    foreach($file in 'schema','seed','v03','v04','v05','trade-demo','v11','v11','errand-demo','v14'){
        $sql=(Get-Content "infra/$file.sql" -Raw -Encoding UTF8).Replace('starhub_demo',$schema) -replace '(?m)^GRANT .*',''
        Invoke-RootSql $sql
    }
    $summary.Add('schema: v11.sql applied twice on top of V0.5 schema and demo data')

    $redis=Start-Process redis-server -ArgumentList '--bind 127.0.0.1 --port 16385 --save "" --appendonly no --dbfilename test-v11.rdb' -WorkingDirectory .local -WindowStyle Hidden -PassThru
    $procs+=$redis
    $errandArgs='--starhub.errand.pickup-seconds=4 --starhub.errand.scan-ms=500 --starhub.errand.open-seconds=600 --starhub.errand.deliver-seconds=600 --starhub.errand.confirm-seconds=600'
    Start-Logged "$javaHome/bin/java.exe" "-Xmx384m -Dserver.address=127.0.0.1 -jar $ServerRoot/core/target/core-1.0-SNAPSHOT.jar --server.port=8117 --spring.data.redis.port=16385 --starhub.outbox.enabled=false --starhub.search.url=http://127.0.0.1:9 $errandArgs" core | Out-Null
    Wait-Until { (Invoke-RootSql "SELECT COUNT(*) FROM $schema.student_account;") -eq '3' } 'student accounts'
    # v11u200001..200600: campus-1 students with student1's password hash (test schema only).
    Invoke-RootSql @"
SET SESSION cte_max_recursion_depth=1000;
INSERT INTO $schema.app_user(id,campus_id) WITH RECURSIVE n(i) AS (SELECT 200001 UNION ALL SELECT i+1 FROM n WHERE i<200600) SELECT i,1 FROM n;
SET @h=(SELECT password_hash FROM $schema.student_account WHERE user_id=1);
INSERT INTO $schema.student_account(user_id,username,password_hash) SELECT id,CONCAT('v11u',id),@h FROM $schema.app_user WHERE id BETWEEN 200001 AND 200600;
"@
    Wait-Until { (Invoke-RestMethod 'http://127.0.0.1:8117/api/v1/ping' -TimeoutSec 2).data -eq 'pong' } 'core ping'
    Start-Logged "$javaHome/bin/java.exe" "-Xmx256m -jar $ServerRoot/gateway/target/gateway-1.0-SNAPSHOT.jar --server.port=8085 --core.uri=http://127.0.0.1:8117 --im.uri=http://127.0.0.1:9 --marketing.uri=http://127.0.0.1:9 --spring.data.redis.port=16385" gateway | Out-Null
    Wait-Until { (Invoke-RestMethod 'http://127.0.0.1:8085/api/v1/ping' -TimeoutSec 2).data -eq 'pong' } 'core through the gateway'

    Invoke-Check functional
    $summary.Add('functional: qualification and review, validation, idempotency, visibility, full lifecycle, notices, cancel, release')
    Invoke-Check grab
    $summary.Add('grab: 3 rounds of 50 concurrent runners, exactly one winner each')
    Invoke-Check cap
    $summary.Add('cap: one runner, 6 concurrent grabs, at most 2 active')
    Invoke-Check reassign
    $summary.Add('reassign: pickup timeout, epoch fencing, replay, new runner finishes')
    Invoke-Check race
    $summary.Add('race: 12 pickups around the deadline, never both picked up and reassigned')
    Invoke-Check ratelimit
    $summary.Add('ratelimit: gateway errand-post-user bucket')

    if(!$SkipUi){
        Write-Host '== Mobile H5 client in Chromium (390 px): login, hall, post, grab, notices'
        $env:V11_GATEWAY='http://127.0.0.1:8085'
        Start-Logged node 'tests/v11/h5-server.mjs' h5 | Out-Null
        Wait-Until { (Invoke-WebRequest 'http://127.0.0.1:5185/' -UseBasicParsing -TimeoutSec 2).StatusCode -eq 200 } 'H5 preview server'
        $env:V11_SHOTS=(Join-Path (Resolve-Path .local).Path 'v11-screens')
        & node tests/v11/mobile-ui.mjs
        if($LASTEXITCODE){throw 'mobile UI check failed'}
        $summary.Add('mobile: H5 build driven by Playwright, screenshots in .local/v11-screens')
    }

    Write-Host '== Log scan: no access tokens or errand notes in service logs'
    $hits=Select-String -Path .local/v11-core.log,.local/v11-core.err,.local/v11-gateway.log,.local/v11-gateway.err -Pattern 'V11NOTE','Bearer ' -SimpleMatch
    if($hits){throw "Sensitive text in logs: $($hits | Select-Object -First 3)"}
    $summary.Add('logs: no Bearer tokens or errand notes')
    $failed=$false
    Write-Host 'V0.11 isolated acceptance finished.'
    $summary | ForEach-Object { Write-Host "  - $_" }
} finally {
    if($failed){ Write-Warning 'Acceptance failed. Logs: .local/v11-*.log' }
    foreach($p in $procs){ if($p -and !$p.HasExited){$p.Kill();$p.WaitForExit()} }
    if($schema -match '^shv11[a-f0-9]{16}$'){
        if($account){Invoke-RootSql "DROP USER '$schema'@'127.0.0.1';"}
        if($created){Invoke-RootSql "DROP DATABASE $schema;"}
    }
    foreach($name in 'DB_PASSWORD','STARHUB_STUDENT1','STARHUB_STUDENT2','STARHUB_STUDENT3','STARHUB_JWT_KEY','STARHUB_INTERNAL_KEY','V11_GATEWAY','V11_SHOTS','V11_PICKUP_SECONDS'){
        [Environment]::SetEnvironmentVariable($name,$null)
    }
}
