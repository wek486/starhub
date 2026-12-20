# V0.14 isolated acceptance: QR sign-in (web page, Tauri desktop, confirmed on the phone), device removal
# closing the chat socket and catch-up after signing in again, the notification center, gateway limits,
# browser checks (web + mobile H5) and a log scan. Core runs with the demo's least-privilege account
# (SELECT on the schema plus exactly the GRANT lines of the SQL files), so a missing grant fails here.
# Needs MySQL 13306 (with .local/db.key). RabbitMQ, Elasticsearch and Nacos are NOT needed.
#   powershell -NoProfile -ExecutionPolicy Bypass -File infra/test-v14.ps1 [-ServerRoot <copy>/server] [-SkipUi] [-DesktopTest]
# Creates and later removes only its own resources, also when a step fails:
#   MySQL   shv14<hex16> (Core) and shv14<hex16>i (IM), each with an account of the same name
#   Redis   its own redis-server on 16388 without persistence
#   Ports   8088 gateway, 8120 core, 8144 IM, 16388 Redis, 5188 web dev server, 5189 mobile H5 preview
#           (-DesktopTest also 1420 for the desktop dev page)
#   Files   .local/v14-*.log|err, .local/v14-screens/*.png (kept, no secrets); .local/v14-values.txt (removed)
# Never touches starhub_demo, starhub_im, Redis 16379, RabbitMQ, Elasticsearch, OSS or running services.
param(
    [string]$ServerRoot='server',
    [switch]$SkipUi,
    [switch]$DesktopTest
)
$ErrorActionPreference='Stop'
$OutputEncoding=New-Object System.Text.UTF8Encoding $false
Set-Location (Split-Path $PSScriptRoot)
$ports=8088,8120,8144,16388,5188,5189
if($DesktopTest){$ports+=1420}
if(Get-NetTCPConnection -State Listen -LocalPort $ports -ErrorAction SilentlyContinue){throw "Test ports busy: $($ports -join ',')"}
if(!(Get-NetTCPConnection -State Listen -LocalPort 13306 -ErrorAction SilentlyContinue)){throw 'MySQL 13306 is not listening.'}
if(!(Test-Path .local/db.key)){throw 'Missing .local/db.key for MySQL 13306'}
foreach($jar in 'core','gateway','im'){
    if(!(Test-Path "$ServerRoot/$jar/target/$jar-1.0-SNAPSHOT.jar")){throw "Missing $jar jar in $ServerRoot. Package a copy and pass -ServerRoot."}
}
foreach($tool in 'mysql','redis-server','redis-cli','node'){
    if(!(Get-Command $tool -ErrorAction SilentlyContinue)){throw "$tool is not on PATH"}
}
if(!$SkipUi){
    if(!(Test-Path apps/mobile/dist/build/h5/index.html)){throw 'Build the H5 client first: npm run build:h5 in apps/mobile (or pass -SkipUi)'}
    if(!(Test-Path apps/web/node_modules/vite)){throw 'apps/web/node_modules missing: npm ci in apps/web (or pass -SkipUi)'}
}
if($DesktopTest -and !(Test-Path apps/desktop/src-tauri/target/debug/starhub-desktop.exe)){throw 'Build the desktop debug binary first: cargo build in apps/desktop/src-tauri'}

$schema='shv14'+[guid]::NewGuid().ToString('N').Substring(0,16)
$imdb=$schema+'i'
$ttl=6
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
        foreach($p in $script:procs){ if($p.HasExited){throw "A test process stopped while waiting for $label. See .local/v14-*.log"} }
        Start-Sleep -Milliseconds 500
    }
    throw "Timed out waiting for $label"
}
function Start-Logged([string]$file,[string]$arguments,[string]$log,[string]$dir='.'){
    $p=Start-Process $file -ArgumentList $arguments -WorkingDirectory (Resolve-Path $dir).Path -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput "$((Resolve-Path .local).Path)/v14-$log.log" -RedirectStandardError "$((Resolve-Path .local).Path)/v14-$log.err"
    $script:procs+=$p
    return $p
}
function Invoke-Node([string]$label,[string[]]$nodeArgs){
    & node @nodeArgs
    if($LASTEXITCODE){throw "$label failed"}
}
function Invoke-Check([string]$mode){ Invoke-Node "check $mode" @('tests/v14/check.mjs',$mode) }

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
$env:STARHUB_IM_ORIGINS='http://127.0.0.1:5188'
$env:STARHUB_WS_ORIGINS='http://127.0.0.1:5188'
$env:V14_QR_TTL="$ttl"
$created=$account=$imCreated=$imAccount=$false
$failed=$true
$summary=New-Object System.Collections.Generic.List[string]
if(Test-Path .local/v14-values.txt){Remove-Item -LiteralPath .local/v14-values.txt}
New-Item -ItemType File .local/v14-values.txt | Out-Null
try {
    Write-Host "== Databases: Core $schema (demo grants only), IM $imdb (v14.sql applied twice: repeatable)"
    Invoke-RootSql "CREATE DATABASE $schema CHARACTER SET utf8mb4;"
    $created=$true
    Invoke-RootSql "CREATE USER '$schema'@'127.0.0.1' IDENTIFIED BY '$env:DB_PASSWORD';"
    $account=$true
    $grants=New-Object System.Collections.Generic.List[string]
    $grants.Add("GRANT SELECT ON $schema.* TO '$schema'@'127.0.0.1';")
    $grants.Add("GRANT INSERT ON $schema.student_account TO '$schema'@'127.0.0.1';")
    foreach($file in 'schema','seed','v03','v04','v05','trade-demo','v11','errand-demo','v12','community-demo','v14','v14','v16','v23','v24'){
        $sql=(Get-Content "infra/$file.sql" -Raw -Encoding UTF8).Replace('starhub_demo',$schema)
        foreach($line in ($sql -split "`r?`n")){
            if($line -match '^GRANT '){ $grants.Add($line.Replace("'starhub'@","'$schema'@")) }
        }
        Invoke-RootSql ($sql -replace '(?m)^GRANT .*','')
    }
    Invoke-RootSql ($grants -join "`n")
    $shown=(Invoke-RootSql "SHOW GRANTS FOR '$schema'@'127.0.0.1';") -join ' '
    if($shown -match 'ALL PRIVILEGES|DELETE ON `?'+$schema+'`?\.\*|DROP|ALTER'){throw "Core test account has too many privileges: $shown"}
    $summary.Add("schema: v14.sql applied twice; Core runs with SELECT plus $($grants.Count-2) table grants from the SQL files")

    $imSql=(Get-Content infra/im.sql -Raw -Encoding UTF8).Replace('starhub_im',$imdb)
    Invoke-RootSql $imSql
    $imCreated=$true
    Invoke-RootSql "CREATE USER '$imdb'@'127.0.0.1' IDENTIFIED BY '$env:IM_DB_PASSWORD';"
    $imAccount=$true
    Invoke-RootSql "GRANT SELECT, INSERT, UPDATE ON $imdb.* TO '$imdb'@'127.0.0.1';"

    $redis=Start-Process redis-server -ArgumentList '--bind 127.0.0.1 --port 16388 --save "" --appendonly no --dbfilename test-v14.rdb' -WorkingDirectory .local -WindowStyle Hidden -PassThru
    $procs+=$redis
    Start-Logged "$javaHome/bin/java.exe" "-Xmx384m -Dserver.address=127.0.0.1 -jar $ServerRoot/core/target/core-1.0-SNAPSHOT.jar --server.port=8120 --spring.data.redis.port=16388 --starhub.outbox.enabled=false --starhub.search.url=http://127.0.0.1:9 --starhub.qr.ttl-seconds=$ttl" core | Out-Null
    Wait-Until { (Invoke-RootSql "SELECT COUNT(*) FROM $schema.student_account;") -eq '3' } 'student accounts'
    # v14u500001..500950: students with student1's password hash (500901+ on campus 2; test schema only).
    Invoke-RootSql @"
SET SESSION cte_max_recursion_depth=1000;
INSERT INTO $schema.app_user(id,campus_id) WITH RECURSIVE n(i) AS (SELECT 500001 UNION ALL SELECT i+1 FROM n WHERE i<500950) SELECT i,IF(i>500900,2,1) FROM n;
SET @h=(SELECT password_hash FROM $schema.student_account WHERE user_id=1);
INSERT INTO $schema.student_account(user_id,username,password_hash) SELECT id,CONCAT('v14u',id),@h FROM $schema.app_user WHERE id BETWEEN 500001 AND 500950;
"@
    Wait-Until { (Invoke-RestMethod 'http://127.0.0.1:8120/api/v1/ping' -TimeoutSec 2).data -eq 'pong' } 'core ping'
    Start-Logged "$javaHome/bin/java.exe" "-Xmx256m -jar $ServerRoot/im/target/im-1.0-SNAPSHOT.jar --server.port=8144 --spring.data.redis.port=16388 --starhub.core.url=http://127.0.0.1:8120" im | Out-Null
    Wait-Until { (Invoke-RestMethod 'http://127.0.0.1:8144/api/v1/im/health' -TimeoutSec 2).data.status -eq 'UP' } 'IM health'
    Start-Logged "$javaHome/bin/java.exe" "-Xmx256m -jar $ServerRoot/gateway/target/gateway-1.0-SNAPSHOT.jar --server.port=8088 --core.uri=http://127.0.0.1:8120 --im.uri=http://127.0.0.1:8144 --marketing.uri=http://127.0.0.1:9 --spring.data.redis.port=16388" gateway | Out-Null
    Wait-Until { (Invoke-RestMethod 'http://127.0.0.1:8088/api/v1/ping' -TimeoutSec 2).data -eq 'pong' } 'core through the gateway'

    Invoke-Check qr
    $summary.Add('qr: states, masked scanner, 20 racing polls -> 1 session, used and expired codes 410, decline, 10 racing scanners, hashes only')
    Invoke-Check kick
    $summary.Add('kick: removed device socket closes (4401), tokens refused, missed messages return in order after QR sign-in')
    Invoke-Check notices
    $summary.Add('notices: orders, errands, community, security; replays once; unread, paging, read, isolation, 400s')

    if(!$SkipUi){
        Write-Host '== Browser: web QR sign-in confirmed on the H5 phone, bell, expiry, device removal, phone notices'
        $env:STARHUB_WEB_PORT='5188'
        $env:STARHUB_GATEWAY_URL='http://127.0.0.1:8088'
        Start-Logged node 'node_modules/vite/bin/vite.js' web apps/web | Out-Null
        $env:H5_GATEWAY='http://127.0.0.1:8088'
        $env:H5_PORT='5189'
        Start-Logged node 'tests/v11/h5-server.mjs' h5 | Out-Null
        Wait-Until { (Invoke-WebRequest 'http://127.0.0.1:5188/' -UseBasicParsing -TimeoutSec 2).StatusCode -eq 200 } 'web dev server'
        Wait-Until { (Invoke-WebRequest 'http://127.0.0.1:5189/' -UseBasicParsing -TimeoutSec 2).StatusCode -eq 200 } 'H5 preview server'
        $env:V14_SHOTS=(Join-Path (Resolve-Path .local).Path 'v14-screens')
        Invoke-Node 'web UI check' @('tests/v14/web-ui.mjs')
        $summary.Add('web + H5: QR sign-in, bell and notices, expiry and refresh, device removal, phone notices; screenshots in .local/v14-screens')
    }
    if($DesktopTest){
        Write-Host '== Desktop (Tauri debug build): QR sign-in confirmed on the phone, expiry and refresh'
        $env:V14_SHOTS=(Join-Path (Resolve-Path .local).Path 'v14-screens')
        Invoke-Node 'desktop QR check' @('tests/v14/desktop-qr.mjs')
        $summary.Add('desktop: QR sign-in through Rust (secret stays out of the WebView), expiry and refresh')
    }

    Invoke-Check limits
    $summary.Add('limits: QR ticket and poll floods from one address get 429')
    Invoke-Check logs
    $summary.Add('logs: no tokens, refresh cookies, QR codes, secrets or chat text')
    $failed=$false
    Write-Host 'V0.14 isolated acceptance finished.'
    $summary | ForEach-Object { Write-Host "  - $_" }
} finally {
    if($failed){ Write-Warning 'Acceptance failed. Logs: .local/v14-*.log' }
    foreach($p in $procs){ if($p -and !$p.HasExited){$p.Kill();$p.WaitForExit()} }
    if($schema -match '^shv14[a-f0-9]{16}$'){
        if($imAccount){Invoke-RootSql "DROP USER '$imdb'@'127.0.0.1';"}
        if($imCreated){Invoke-RootSql "DROP DATABASE IF EXISTS $imdb;"}
        if($account){Invoke-RootSql "DROP USER '$schema'@'127.0.0.1';"}
        if($created){Invoke-RootSql "DROP DATABASE $schema;"}
    }
    if(Test-Path .local/v14-values.txt){Remove-Item -LiteralPath .local/v14-values.txt}
    foreach($name in 'DB_PASSWORD','IM_DB_PASSWORD','STARHUB_STUDENT1','STARHUB_STUDENT2','STARHUB_STUDENT3','STARHUB_JWT_KEY','STARHUB_INTERNAL_KEY','STARHUB_WEB_PORT','STARHUB_GATEWAY_URL','H5_GATEWAY','H5_PORT','V14_SHOTS','V14_QR_TTL','STARHUB_IM_ORIGINS','STARHUB_WS_ORIGINS'){
        [Environment]::SetEnvironmentVariable($name,$null)
    }
}
