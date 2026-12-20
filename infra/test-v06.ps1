# V0.6 isolated acceptance. Run from the repo root after infra/native-start.ps1:
#   pwsh -NoProfile -File infra/test-v06.ps1
# Creates and later removes only its own: MySQL schema + account, Redis on 16381, RabbitMQ vhost,
# Elasticsearch indices named after the schema, and the generated fixture file. Never touches
# starhub_demo, the normal starhub-listings alias, Redis 16379 or OSS (storage is forced to local).
# V0.8 marketing needs its own database: shv06<hex16>m with a SELECT/INSERT/UPDATE account, and it
# runs on the test vhost, so it never reaches starhub_marketing or the shared default vhost.
param(
    [string]$ServerRoot='server',
    [switch]$Nacos,
    [int]$Seed=20261213,
    [int]$Count=10000,
    [int]$Concurrency=32,
    [int]$Requests=3000,
    [int]$Repeats=3,
    [switch]$SkipLoad,
    [switch]$SkipUi
)
$ErrorActionPreference='Stop'
# Windows PowerShell 5.1 pipes ASCII to native tools by default; the SQL files hold Chinese text.
$OutputEncoding=New-Object System.Text.UTF8Encoding $false
Set-Location (Split-Path $PSScriptRoot)
$ports=8081,8111,8112,8113,8123,8124,8131,16381
if(Get-NetTCPConnection -State Listen -LocalPort $ports -ErrorAction SilentlyContinue){throw "Test ports busy: $($ports -join ',')"}
foreach($need in 13306,5673,9201){
    if(!(Get-NetTCPConnection -State Listen -LocalPort $need -ErrorAction SilentlyContinue)){throw "Port $need is not listening. Start infra/start.ps1 (MySQL) and infra/native-start.ps1 (RabbitMQ, Elasticsearch)."}
}
foreach($jar in 'core','search','gateway','marketing'){
    if(!(Test-Path "$ServerRoot/$jar/target/$jar-1.0-SNAPSHOT.jar")){throw "Missing $jar jar. Run infra/build.ps1."}
}
if(!(Test-Path .local/rabbitmq)){throw 'Native RabbitMQ not found in .local. Run infra/native-start.ps1.'}

$schema='shv06'+[guid]::NewGuid().ToString('N').Substring(0,16)
$mkt=$schema+'m'
$fixture=".local/$schema.sql"
function Invoke-RootSql([string]$query) {
    $previous=$env:MYSQL_PWD
    try {
        $env:MYSQL_PWD=(Get-Content .local/db.key -Raw).Trim()
        $query | mysql --no-defaults --protocol=TCP '-h127.0.0.1' -P13306 -uroot --default-character-set=utf8mb4 -N -B
        if($LASTEXITCODE){throw 'Test database operation failed'}
    } finally {$env:MYSQL_PWD=$previous}
}
function Wait-Until([scriptblock]$check,[string]$label,[int]$seconds=90){
    for($i=0;$i -lt $seconds*2;$i++){
        try { if(& $check){return} } catch {}
        foreach($p in $script:processes){ if($p.HasExited){throw "A test process stopped while waiting for $label. See .local/v06-*.log"} }
        Start-Sleep -Milliseconds 500
    }
    throw "Timed out waiting for $label"
}
$processes=@()
function Start-TestJava([string]$name,[string]$arguments){
    if($Nacos -and $name -notin 'core-b','core-c'){
        $arguments+=" --spring.profiles.active=local,nacos --spring.cloud.nacos.discovery.group=$schema"
    }
    $p=Start-Process "$javaHome/bin/java.exe" -ArgumentList $arguments -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput ".local/v06-$name.log" -RedirectStandardError ".local/v06-$name.err"
    $script:processes+=$p
    return $p
}

# Windows PowerShell 5.1 turns redirected native stderr into errors that 'Stop' makes terminating.
$javaHome=& { $ErrorActionPreference='Continue'; (java -XshowSettings:properties -version 2>&1 | ForEach-Object { "$_" } | Select-String '^\s*java.home = ').ToString().Split('=',2)[1].Trim() }
$env:ERLANG_HOME=(Resolve-Path .local).Path+'\otp'
$env:RABBITMQ_NODENAME='starhub@localhost'
$ctl='.local/rabbitmq/rabbitmq_server-4.0.7/sbin/rabbitmqctl.bat'
foreach($name in 'OSS_ACCESS_KEY_ID','OSS_ACCESS_KEY_SECRET','ALIBABA_CLOUD_ACCESS_KEY_ID','ALIBABA_CLOUD_ACCESS_KEY_SECRET','STARHUB_SEARCH_URL','CORE_URL','CORE_URI','STARHUB_RABBIT_MANAGEMENT_URL','STARHUB_REDIS_PORT','STARHUB_REDIS_HOST'){
    [Environment]::SetEnvironmentVariable($name,$null)
}
$env:STARHUB_STORAGE='local'
$env:DB_USER=$schema
$env:DB_PASSWORD=[guid]::NewGuid().ToString('N')
$env:DB_URL="jdbc:mysql://127.0.0.1:13306/$($schema)?allowPublicKeyRetrieval=true&sslMode=DISABLED&connectionTimeZone=UTC"
# V0.8 marketing: isolated database and account (never the inherited or default starhub_marketing).
$env:MKT_DB_USER=$mkt
$env:MKT_DB_PASSWORD=[guid]::NewGuid().ToString('N')
$env:MKT_DB_URL="jdbc:mysql://127.0.0.1:13306/$($mkt)?allowPublicKeyRetrieval=true&sslMode=DISABLED&connectionTimeZone=UTC"
$env:STARHUB_MARKETING_ASYNC='true'
$env:SPRING_PROFILES_ACTIVE='local'
$searchRoute='--starhub.search.url=http://127.0.0.1:8123'
$gatewayRoutes='--core.uri=http://127.0.0.1:8111 --marketing.uri=http://127.0.0.1:8131'
$marketingCore='--starhub.core.url=http://127.0.0.1:8111'
if($Nacos){
    $env:STARHUB_NACOS_ADDR='127.0.0.1:8848'
    $env:STARHUB_NACOS_USERNAME='nacos'
    $env:STARHUB_NACOS_PASSWORD=(Get-Content .local/nacos.key -Raw).Trim()
    $searchRoute=$gatewayRoutes=$marketingCore=''
}
# -Nacos: the search configuration lives in an own namespace <schema> (created here, deleted at the end),
# so the hot-refresh check never edits the shared public/STARHUB starhub-search.properties.
$nacosApi='http://127.0.0.1:8848/nacos/v3'
$nacosNs=$false
function Get-NacosHeaders {
    $login=Invoke-RestMethod "$nacosApi/auth/user/login" -Method Post -Body @{username='nacos';password=$env:STARHUB_NACOS_PASSWORD} -TimeoutSec 10
    return @{accessToken=$login.accessToken}
}
foreach($name in 'STUDENT1','STUDENT2','STUDENT3','JWT_KEY','INTERNAL_KEY'){
    Set-Item "env:STARHUB_$name" ([guid]::NewGuid().ToString('N'))
}
$env:STARHUB_ORDER_SCAN_MS='500'
$env:STARHUB_OUTBOX_ENABLED='true'
$env:STARHUB_INDEX=$schema
$created=$account=$vhost=$mktCreated=$mktAccount=$false
$rabbit="--spring.rabbitmq.virtual-host=$schema"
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
    $mktCreated=$true
    foreach($file in 'marketing','marketing-v08'){
        Invoke-RootSql ((Get-Content "infra/$file.sql" -Raw -Encoding UTF8).Replace('starhub_marketing',$mkt))
    }
    Invoke-RootSql "CREATE USER '$mkt'@'127.0.0.1' IDENTIFIED BY '$env:MKT_DB_PASSWORD';"
    $mktAccount=$true
    Invoke-RootSql "GRANT SELECT, INSERT, UPDATE ON $mkt.* TO '$mkt'@'127.0.0.1';"
    node tests/v06/fixture.mjs --seed $Seed --count $Count --out $fixture
    if($LASTEXITCODE){throw 'Fixture generation failed'}
    Invoke-RootSql ("USE $schema;`n"+(Get-Content $fixture -Raw -Encoding UTF8))
    $rows=Invoke-RootSql "SELECT COUNT(*) FROM $schema.listing;"
    Write-Host "Fixture loaded: $rows listings (seed $Seed)"

    $redis=Start-Process redis-server -ArgumentList '--bind 127.0.0.1 --port 16381 --save "" --appendonly no --dbfilename test-v06.rdb' -WorkingDirectory .local -WindowStyle Hidden -PassThru
    $processes+=$redis
    & $ctl add_vhost $schema
    if($LASTEXITCODE){throw 'Test vhost creation failed'}
    $vhost=$true
    & $ctl set_permissions -p $schema guest '^starhub\..*' '^starhub\..*' '^starhub\..*'
    if($LASTEXITCODE){throw 'Test vhost permissions failed'}

    $searchJar="-Xmx256m -jar $ServerRoot/search/target/search-1.0-SNAPSHOT.jar"
    if($Nacos){
        $nh=Get-NacosHeaders
        $made=Invoke-RestMethod "$nacosApi/admin/core/namespace" -Method Post -Headers $nh -Body @{namespaceId=$schema;namespaceName=$schema;namespaceDesc='V0.6 isolated acceptance'}
        if($made.code -ne 0){throw 'Nacos test namespace creation failed'}
        $nacosNs=$true
        $saved=Invoke-RestMethod "$nacosApi/admin/cs/config" -Method Post -Headers $nh -Body @{namespaceId=$schema;groupName='STARHUB';dataId='starhub-search.properties';content='starhub.search.limit=100';type='properties'}
        if($saved.code -ne 0){throw 'Nacos test config publish failed'}
        $searchJar+=" --spring.cloud.nacos.config.namespace=$schema"
        $env:STARHUB_NACOS_CONFIG_NS=$schema
    }
    $coreJar="-Xmx384m -Dserver.address=127.0.0.1 -jar $ServerRoot/core/target/core-1.0-SNAPSHOT.jar --spring.data.redis.port=16381"
    Start-TestJava search-a "$searchJar --server.port=8123 $rabbit" | Out-Null
    Start-TestJava search-b "$searchJar --server.port=8124 --starhub.search.replica=true $rabbit" | Out-Null
    # Core A seeds the three student accounts; start the others only afterwards.
    Start-TestJava core-a "$coreJar --server.port=8111 $rabbit $searchRoute" | Out-Null
    Wait-Until { (Invoke-RootSql "SELECT COUNT(*) FROM $schema.student_account;") -eq '3' } 'student accounts'
    Start-TestJava core-b "$coreJar --server.port=8112 $rabbit --starhub.search.url=http://127.0.0.1:8124" | Out-Null
    # Core C: search unreachable (port 9) and cache disabled. Serves the degraded and no-cache baselines.
    Start-TestJava core-c "$coreJar --server.port=8113 $rabbit --starhub.search.url=http://127.0.0.1:9 --starhub.listing-cache.enabled=false --starhub.outbox.enabled=false" | Out-Null
    Start-TestJava marketing "-Xmx192m -jar $ServerRoot/marketing/target/marketing-1.0-SNAPSHOT.jar --server.port=8131 --spring.data.redis.port=16381 $rabbit $marketingCore" | Out-Null
    # V0.8 gateways keep rate-limit buckets in Redis: use the test Redis, limiter off as in V0.6.
    Start-TestJava gateway "-Xmx256m -jar $ServerRoot/gateway/target/gateway-1.0-SNAPSHOT.jar --server.port=8081 $gatewayRoutes --spring.data.redis.port=16381 --starhub.ratelimit.enabled=false" | Out-Null
    foreach($port in 8111,8112,8113,8081){
        Wait-Until { (Invoke-RestMethod "http://127.0.0.1:$port/api/v1/ping" -TimeoutSec 2).data -eq 'pong' } "ping $port"
    }
    Wait-Until { (Invoke-RestMethod 'http://127.0.0.1:8131/api/v1/marketing/health' -TimeoutSec 2).data.status -eq 'UP' } 'marketing'
    $total=Invoke-RootSql "SELECT COUNT(*) FROM $schema.listing;"
    Wait-Until { (Invoke-RestMethod "http://127.0.0.1:9201/$schema/_count" -TimeoutSec 3).count -eq [long]$total } "index of $total documents" 300
    Write-Host "Elasticsearch alias $schema holds $total documents"

    node tests/v06/search-check.mjs
    if($LASTEXITCODE){throw 'Search/cache/marketing acceptance failed'}
    if($Nacos){
        node tests/v06/nacos-check.mjs
        if($LASTEXITCODE){throw 'Nacos isolated checks failed'}
    }
    if(!$SkipLoad){
        node tests/v06/load.mjs --concurrency $Concurrency --requests $Requests --repeats $Repeats
        if($LASTEXITCODE){throw 'Load test failed'}
    }
    if(!$SkipUi){
        if(Get-NetTCPConnection -State Listen -LocalPort 5173 -ErrorAction SilentlyContinue){
            node apps/web/v06-ui-check.mjs
            if($LASTEXITCODE){throw 'UI check failed'}
        } else {
            Write-Warning 'UI check NOT run: start the student site (infra/start.ps1 -StudentOnly) so 5173 serves the page.'
        }
    }
    $queues=& $ctl list_queues -p $schema name messages_ready
    Write-Host ($queues -join "`n")
    Write-Host 'V0.6 isolated acceptance finished.'
} finally {
    foreach($process in $processes){ if($process -and !$process.HasExited){$process.Kill();$process.WaitForExit()} }
    if($schema -match '^shv06[a-f0-9]{16}$'){
        if($account){Invoke-RootSql "DROP USER '$schema'@'127.0.0.1';"}
        if($created){Invoke-RootSql "DROP DATABASE $schema;"}
        if($mktAccount){Invoke-RootSql "DROP USER '$mkt'@'127.0.0.1';"}
        if($mktCreated){Invoke-RootSql "DROP DATABASE IF EXISTS $mkt;"}
        if($vhost){ & $ctl delete_vhost $schema }
        try {
            $indices=Invoke-RestMethod "http://127.0.0.1:9201/_cat/indices/$schema-*?format=json"
            foreach($index in $indices){
                if($index.index -match "^$schema-[a-f0-9-]{36}$"){
                    Invoke-RestMethod -Method Delete "http://127.0.0.1:9201/$($index.index)" | Out-Null
                }
            }
        } catch { Write-Warning "Check Elasticsearch for indices named $schema-*" }
        if(Test-Path $fixture){Remove-Item -LiteralPath $fixture}
        if($nacosNs){
            try {
                $nh=Get-NacosHeaders
                Invoke-RestMethod "$nacosApi/admin/cs/config?namespaceId=$schema&groupName=STARHUB&dataId=starhub-search.properties" -Method Delete -Headers $nh | Out-Null
                Invoke-RestMethod "$nacosApi/admin/core/namespace?namespaceId=$schema" -Method Delete -Headers $nh | Out-Null
            } catch { Write-Warning "Check Nacos for namespace $schema" }
        }
    }
    foreach($name in 'DB_PASSWORD','MKT_DB_PASSWORD','STARHUB_STUDENT1','STARHUB_STUDENT2','STARHUB_STUDENT3','STARHUB_JWT_KEY','STARHUB_INTERNAL_KEY','STARHUB_NACOS_PASSWORD','STARHUB_NACOS_CONFIG_NS'){
        [Environment]::SetEnvironmentVariable($name,$null)
    }
}

