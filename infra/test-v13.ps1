# V0.13 isolated acceptance: merchant workbench. Shop applications reviewed by the platform, one-time
# staff invites, staff disable/enable, redemption ledger and daily report (two shops never see each
# other, daily totals equal the ledger), campaign drafts by shop managers, plus the web pages.
# Needs MySQL 13306 (with .local/db.key). RabbitMQ, Elasticsearch, Nacos and IM are NOT needed: the
# marketing service runs with its asynchronous claim pipeline switched off and an unused AMQP port.
#   powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v13.ps1 [-ServerRoot <copy>/server] [-SkipUi]
# Creates and later removes only its own resources, also when a step fails:
#   MySQL   shv13<hex16> (Core) and shv13<hex16>m (Marketing, account with SELECT/INSERT/UPDATE only)
#   Redis   its own redis-server on 16387 without persistence
#   Ports   8087 gateway, 8119 core, 8136 marketing, 16387 Redis, 5187 web dev server
#   Files   .local/v13-*.log|err, .local/v13-screens/*.png (kept, no secrets)
# Never touches starhub_demo, starhub_marketing, Redis 16379, RabbitMQ, Elasticsearch, OSS or running services.
param(
    [string]$ServerRoot='server',
    [switch]$SkipUi
)
$ErrorActionPreference='Stop'
$OutputEncoding=New-Object System.Text.UTF8Encoding $false
Set-Location (Split-Path $PSScriptRoot)
$ports=8087,8119,8136,16387,5187
if(Get-NetTCPConnection -State Listen -LocalPort $ports -ErrorAction SilentlyContinue){throw "Test ports busy: $($ports -join ',')"}
if(!(Get-NetTCPConnection -State Listen -LocalPort 13306 -ErrorAction SilentlyContinue)){throw 'MySQL 13306 is not listening.'}
if(!(Test-Path .local/db.key)){throw 'Missing .local/db.key for MySQL 13306'}
foreach($jar in 'core','gateway','marketing'){
    if(!(Test-Path "$ServerRoot/$jar/target/$jar-1.0-SNAPSHOT.jar")){throw "Missing $jar jar in $ServerRoot. Package a copy and pass -ServerRoot."}
}
foreach($tool in 'mysql','redis-server','node'){
    if(!(Get-Command $tool -ErrorAction SilentlyContinue)){throw "$tool is not on PATH"}
}
if(!$SkipUi -and !(Test-Path apps/web/node_modules/vite)){throw 'apps/web/node_modules missing: run npm ci in apps/web or pass -SkipUi'}

$schema='shv13'+[guid]::NewGuid().ToString('N').Substring(0,16)
$mkt=$schema+'m'
function Invoke-RootSql([string]$query) {
    $previous=$env:MYSQL_PWD
    try {
        $env:MYSQL_PWD=(Get-Content .local/db.key -Raw).Trim()
        $query | mysql --no-defaults --protocol=TCP '-h127.0.0.1' -P13306 -uroot --default-character-set=utf8mb4 -N -B
        if($LASTEXITCODE){throw 'Test database operation failed'}
    } finally {$env:MYSQL_PWD=$previous}
}
function Get-MarketingSql([string]$file){
    return (Get-Content $file -Raw -Encoding UTF8).Replace('starhub_marketing',$mkt)
}
$procs=@()
function Wait-Until([scriptblock]$check,[string]$label,[int]$seconds=90){
    for($i=0;$i -lt $seconds*2;$i++){
        try { if(& $check){return} } catch {}
        foreach($p in $script:procs){ if($p.HasExited){throw "A test process stopped while waiting for $label. See .local/v13-*.log"} }
        Start-Sleep -Milliseconds 500
    }
    throw "Timed out waiting for $label"
}
function Start-Logged([string]$file,[string]$arguments,[string]$log,[string]$dir='.'){
    $p=Start-Process $file -ArgumentList $arguments -WindowStyle Hidden -PassThru -WorkingDirectory (Resolve-Path $dir).Path `
        -RedirectStandardOutput "$((Resolve-Path .local).Path)/v13-$log.log" -RedirectStandardError "$((Resolve-Path .local).Path)/v13-$log.err"
    $script:procs+=$p
    return $p
}
function Invoke-Check([string]$mode){
    & node tests/v13/merchant-check.mjs $mode
    if($LASTEXITCODE){throw "merchant-check $mode failed"}
}

$javaHome=& { $ErrorActionPreference='Continue'; (java -XshowSettings:properties -version 2>&1 | ForEach-Object { "$_" } | Select-String '^\s*java.home = ').ToString().Split('=',2)[1].Trim() }
foreach($name in 'OSS_ACCESS_KEY_ID','OSS_ACCESS_KEY_SECRET','ALIBABA_CLOUD_ACCESS_KEY_ID','ALIBABA_CLOUD_ACCESS_KEY_SECRET','STARHUB_SEARCH_URL','CORE_URL','STARHUB_REDIS_PORT','STARHUB_REDIS_HOST','STARHUB_RABBIT_MANAGEMENT_URL'){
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
$env:STARHUB_MARKETING_ASYNC='false'
foreach($name in 'STUDENT1','STUDENT2','STUDENT3','JWT_KEY','INTERNAL_KEY'){
    Set-Item "env:STARHUB_$name" ([guid]::NewGuid().ToString('N'))
}
$created=$account=$mktCreated=$mktAccount=$false
$failed=$true
$summary=New-Object System.Collections.Generic.List[string]
try {
    Write-Host "== Databases $schema and $mkt (marketing-v13.sql applied twice: repeatable)"
    Invoke-RootSql "CREATE DATABASE $schema CHARACTER SET utf8mb4;"
    $created=$true
    Invoke-RootSql "CREATE USER '$schema'@'127.0.0.1' IDENTIFIED BY '$env:DB_PASSWORD';"
    $account=$true
    Invoke-RootSql "GRANT ALL ON $schema.* TO '$schema'@'127.0.0.1';"
    foreach($file in 'schema','seed','v03','v04','v05','trade-demo','v11','v12','v14','v16','v23','v24'){
        $sql=(Get-Content "infra/$file.sql" -Raw -Encoding UTF8).Replace('starhub_demo',$schema) -replace '(?m)^GRANT .*',''
        Invoke-RootSql $sql
    }
    Invoke-RootSql (Get-MarketingSql infra/marketing.sql)
    $mktCreated=$true
    foreach($file in 'marketing-v08','marketing-v13','marketing-v13'){ Invoke-RootSql (Get-MarketingSql "infra/$file.sql") }
    Invoke-RootSql "CREATE USER '$mkt'@'127.0.0.1' IDENTIFIED BY '$env:MKT_DB_PASSWORD';"
    $mktAccount=$true
    Invoke-RootSql "GRANT SELECT, INSERT, UPDATE ON $mkt.* TO '$mkt'@'127.0.0.1';"
    $shape=Invoke-RootSql "SELECT CONCAT(role,'/',display_name) FROM $mkt.shop_member WHERE shop_id=1 AND user_id=3;"
    if("$shape" -ne 'MANAGER/student3'){throw "Demo manager not set: $shape"}
    $summary.Add('schema: marketing-v13.sql applied twice; demo manager and pending application present')

    $redis=Start-Process redis-server -ArgumentList '--bind 127.0.0.1 --port 16387 --save "" --appendonly no --dbfilename test-v13.rdb' -WorkingDirectory .local -WindowStyle Hidden -PassThru
    $procs+=$redis
    Start-Logged "$javaHome/bin/java.exe" "-Xmx384m -Dserver.address=127.0.0.1 -jar $ServerRoot/core/target/core-1.0-SNAPSHOT.jar --server.port=8119 --spring.data.redis.port=16387 --starhub.outbox.enabled=false --starhub.search.url=http://127.0.0.1:9 " core | Out-Null
    Wait-Until { (Invoke-RootSql "SELECT COUNT(*) FROM $schema.student_account;") -eq '3' } 'student accounts'
    # v13u400001..400200 on campus 1, v13u400201..400220 on campus 2 (test schema only, student1's hash).
    Invoke-RootSql @"
SET SESSION cte_max_recursion_depth=1000;
INSERT INTO $schema.app_user(id,campus_id) WITH RECURSIVE n(i) AS (SELECT 400001 UNION ALL SELECT i+1 FROM n WHERE i<400220) SELECT i,IF(i>400200,2,1) FROM n;
SET @h=(SELECT password_hash FROM $schema.student_account WHERE user_id=1);
INSERT INTO $schema.student_account(user_id,username,password_hash) SELECT id,CONCAT('v13u',id),@h FROM $schema.app_user WHERE id BETWEEN 400001 AND 400220;
"@
    Wait-Until { (Invoke-RestMethod 'http://127.0.0.1:8119/api/v1/ping' -TimeoutSec 2).data -eq 'pong' } 'core ping'
    Start-Logged "$javaHome/bin/java.exe" "-Xmx320m -jar $ServerRoot/marketing/target/marketing-1.0-SNAPSHOT.jar --server.port=8136 --spring.data.redis.port=16387 --spring.rabbitmq.port=9 --starhub.core.url=http://127.0.0.1:8119 --starhub.marketing.relay.enabled=false --starhub.marketing.worker.enabled=false --starhub.marketing.reconcile.enabled=false" marketing | Out-Null
    Wait-Until { (Invoke-RestMethod 'http://127.0.0.1:8136/api/v1/marketing/health' -TimeoutSec 2).data.status -eq 'UP' } 'marketing health'
    Start-Logged "$javaHome/bin/java.exe" "-Xmx256m -jar $ServerRoot/gateway/target/gateway-1.0-SNAPSHOT.jar --server.port=8087 --core.uri=http://127.0.0.1:8119 --marketing.uri=http://127.0.0.1:8136 --im.uri=http://127.0.0.1:9 --spring.data.redis.port=16387" gateway | Out-Null
    Wait-Until { (Invoke-RestMethod 'http://127.0.0.1:8087/api/v1/marketing/health' -TimeoutSec 2).data.status -eq 'UP' } 'marketing through the gateway'

    Invoke-Check apply
    $summary.Add('applications: validation, idempotency, one open application per account, internal review, 8 concurrent approvals -> 1 shop')
    Invoke-Check staff
    $summary.Add('staff: invites shown once, 10 people race one code -> 1 joins, cap, campus, disable blocks redemption, re-enable')
    Invoke-Check ledger
    $summary.Add('ledger and report: two shops isolated, shop-calendar days across midnight, daily totals = ledger, paging, staff see own rows')
    Invoke-Check drafts
    $summary.Add('campaign drafts: manager only, forced to own shop, DRAFT until the platform warms it up')
    Invoke-Check limits
    $summary.Add('limits: invite guessing and application flooding get 429')

    if(!$SkipUi){
        Write-Host '== Web merchant workbench (1280 px and 390 px): apply, approve, invite, join, ledger, report'
        $env:STARHUB_WEB_PORT='5187'
        $env:STARHUB_GATEWAY_URL='http://127.0.0.1:8087'
        Start-Logged node 'node_modules/vite/bin/vite.js' web apps/web | Out-Null
        Wait-Until { (Invoke-WebRequest 'http://127.0.0.1:5187/' -UseBasicParsing -TimeoutSec 2).StatusCode -eq 200 } 'web dev server'
        $env:V13_SHOTS=(Join-Path (Resolve-Path .local).Path 'v13-screens')
        & node tests/v13/web-ui.mjs
        if($LASTEXITCODE){throw 'web UI check failed'}
        $summary.Add('web: workbench driven by Playwright, screenshots in .local/v13-screens')
    }

    Write-Host '== Log scan: no access tokens or invite codes in service logs'
    # Service logs only (a console transcript saved as .local/v13-*.log would quote this summary).
    $logs=foreach($n in 'core','marketing','gateway','web'){ foreach($x in 'log','err'){ if(Test-Path ".local/v13-$n.$x"){ (Resolve-Path ".local/v13-$n.$x").Path } } }
    $hits=Select-String -Path $logs -Pattern 'Bearer ' -SimpleMatch
    if($hits){throw "Sensitive text in logs: $($hits | Select-Object -First 3)"}
    if(Test-Path .local/v13-invites.txt){
        foreach($code in Get-Content .local/v13-invites.txt){
            if($code -and (Select-String -Path $logs -Pattern $code -SimpleMatch)){throw 'An invite code appears in a service log'}
        }
        Remove-Item .local/v13-invites.txt
    }
    $summary.Add('logs: no Bearer tokens, no invite codes')
    $failed=$false
    Write-Host 'V0.13 isolated acceptance finished.'
    $summary | ForEach-Object { Write-Host "  - $_" }
} finally {
    if($failed){ Write-Warning 'Acceptance failed. Logs: .local/v13-*.log' }
    foreach($p in $procs){ if($p -and !$p.HasExited){$p.Kill();$p.WaitForExit()} }
    if(Test-Path .local/v13-invites.txt){Remove-Item .local/v13-invites.txt}
    if($schema -match '^shv13[a-f0-9]{16}$'){
        if($mktAccount){Invoke-RootSql "DROP USER '$mkt'@'127.0.0.1';"}
        if($mktCreated){Invoke-RootSql "DROP DATABASE $mkt;"}
        if($account){Invoke-RootSql "DROP USER '$schema'@'127.0.0.1';"}
        if($created){Invoke-RootSql "DROP DATABASE $schema;"}
    }
    foreach($name in 'DB_PASSWORD','MKT_DB_PASSWORD','STARHUB_STUDENT1','STARHUB_STUDENT2','STARHUB_STUDENT3','STARHUB_JWT_KEY','STARHUB_INTERNAL_KEY','STARHUB_WEB_PORT','STARHUB_GATEWAY_URL','V13_SHOTS','STARHUB_MARKETING_ASYNC'){
        [Environment]::SetEnvironmentVariable($name,$null)
    }
}
