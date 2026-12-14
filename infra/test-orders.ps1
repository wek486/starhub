# Needs local MySQL and apps/web dependencies. Uses its own Vite server, never the demo app.
param([switch]$Async,[string]$ServerRoot='server')
$ErrorActionPreference='Stop'
# Windows PowerShell 5.1 pipes ASCII to native tools by default; the SQL files hold Chinese text.
$OutputEncoding=New-Object System.Text.UTF8Encoding $false
Set-Location (Split-Path $PSScriptRoot)
if(Get-NetTCPConnection -State Listen -LocalPort 8110,16380,5189 -ErrorAction SilentlyContinue){throw 'Test port busy (8110, 16380 or 5189)'}
if(!(Test-Path apps/web/node_modules/vite/bin/vite.js)){throw 'Run npm ci --prefix apps/web before the order acceptance test'}
$schema='shtrade'+[guid]::NewGuid().ToString('N').Substring(0,16)
function Invoke-TradeSql([string]$query) {
    $previous=$env:MYSQL_PWD
    try {
        $env:MYSQL_PWD=(Get-Content .local/db.key -Raw).Trim()
        $query | mysql --no-defaults --protocol=TCP '-h127.0.0.1' -P13306 -uroot --default-character-set=utf8mb4 -N -B
        if($LASTEXITCODE){throw 'Test database operation failed'}
    } finally {$env:MYSQL_PWD=$previous}
}
$env:DB_USER=$schema
$env:DB_PASSWORD=[guid]::NewGuid().ToString('N')
$env:DB_URL="jdbc:mysql://127.0.0.1:13306/$($schema)?allowPublicKeyRetrieval=true&sslMode=DISABLED&connectionTimeZone=UTC"
$env:SPRING_PROFILES_ACTIVE='local'
foreach($name in 'STUDENT1','STUDENT2','STUDENT3','JWT_KEY','INTERNAL_KEY'){
    Set-Item "env:STARHUB_$name" ([guid]::NewGuid().ToString('N'))
}
$env:STARHUB_STORAGE='local'
$env:STARHUB_ORDER_SCAN_MS='500'
# Windows PowerShell 5.1 turns redirected native stderr into errors that 'Stop' makes terminating.
$javaHome=& { $ErrorActionPreference='Continue'; (java -XshowSettings:properties -version 2>&1 | ForEach-Object { "$_" } | Select-String '^\s*java.home = ').ToString().Split('=',2)[1].Trim() }
$created=$account=$vhost=$false
$env:STARHUB_OUTBOX_ENABLED=$Async.IsPresent.ToString()
$env:STARHUB_SEARCH_URL='http://127.0.0.1:8121'
$env:STARHUB_INDEX=$schema
$env:ERLANG_HOME=(Resolve-Path .local).Path+'\otp'
$env:RABBITMQ_NODENAME='starhub@localhost'
$ctl='.local/rabbitmq/rabbitmq_server-4.0.7/sbin/rabbitmqctl.bat'
try {
    Invoke-TradeSql "CREATE DATABASE $schema CHARACTER SET utf8mb4;"
    $created=$true
    Invoke-TradeSql "CREATE USER '$schema'@'127.0.0.1' IDENTIFIED BY '$env:DB_PASSWORD';"
    $account=$true
    Invoke-TradeSql "GRANT ALL ON $schema.* TO '$schema'@'127.0.0.1';"
    foreach($file in 'schema','seed','v03','v04','v05','trade-demo','v14'){
        $sql=(Get-Content "infra/$file.sql" -Raw -Encoding UTF8).Replace('starhub_demo',$schema) -replace '(?m)^GRANT .*',''
        Invoke-TradeSql $sql
    }
    $redis=Start-Process redis-server -ArgumentList '--bind 127.0.0.1 --port 16380 --save "" --appendonly no --dbfilename test-orders.rdb' -WorkingDirectory .local -WindowStyle Hidden -PassThru
    if($Async){
        if(Get-NetTCPConnection -State Listen -LocalPort 8121 -ErrorAction Ignore){throw 'Test search port busy'}
        & $ctl add_vhost $schema
        if($LASTEXITCODE){throw 'Test vhost creation failed'}
        $vhost=$true
        & $ctl set_permissions -p $schema guest '^starhub\..*' '^starhub\..*' '^starhub\..*'
        if($LASTEXITCODE){throw 'Test vhost permissions failed'}
        $search=Start-Process "$javaHome/bin/java.exe" -ArgumentList "-Xmx192m -jar $ServerRoot/search/target/search-1.0-SNAPSHOT.jar --server.port=8121 --spring.rabbitmq.virtual-host=$schema" -WindowStyle Hidden -PassThru -RedirectStandardOutput .local/test-search.log -RedirectStandardError .local/test-search.err
    }
    $core=Start-Process "$javaHome/bin/java.exe" -ArgumentList "-Dserver.address=127.0.0.1 -jar $ServerRoot/core/target/core-1.0-SNAPSHOT.jar --server.port=8110 --spring.data.redis.port=16380 --spring.rabbitmq.virtual-host=$schema" -WindowStyle Hidden -PassThru -RedirectStandardOutput .local/test-orders.log -RedirectStandardError .local/test-orders.err
    for($i=0;$i -lt 60;$i++){
        Start-Sleep 1
        if($core.HasExited -or $redis.HasExited){throw 'See .local/test-orders.log'}
        if((Invoke-TradeSql "SELECT COUNT(*) FROM $schema.student_account;") -eq '3'){break}
    }
    if($i -eq 60){throw 'Student initialization timed out'}
    $values=(11..60 | ForEach-Object {"($_,1)"}) -join ','
    Invoke-TradeSql "USE $schema;
        INSERT INTO app_user VALUES $values;
        INSERT INTO student_account(user_id,username,password_hash)
        SELECT u.id,CONCAT('load',u.id),s.password_hash FROM app_user u JOIN student_account s ON s.user_id=1 WHERE u.id BETWEEN 11 AND 60;"
    # The browser intercepts API requests. Keep the fallback proxy on the isolated Core too.
    $env:STARHUB_WEB_PORT='5189'
    $env:STARHUB_GATEWAY_URL='http://127.0.0.1:8110'
    $web=Start-Process node -ArgumentList 'node_modules/vite/bin/vite.js' -WorkingDirectory (Resolve-Path apps/web).Path -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput .local/test-orders-web.log -RedirectStandardError .local/test-orders-web.err
    for($i=0;$i -lt 30;$i++){
        if($web.HasExited){throw 'Vite exited. See .local/test-orders-web.err'}
        try {
            if((Invoke-WebRequest 'http://127.0.0.1:5189/' -UseBasicParsing -TimeoutSec 2).StatusCode -eq 200){break}
        } catch {}
        Start-Sleep -Milliseconds 500
    }
    if($i -eq 30){throw 'Timed out waiting for the isolated order UI'}
    node apps/web/order-check.mjs
    if($LASTEXITCODE){throw 'Order acceptance failed'}
    if($Async){
        $queues=& $ctl list_queues -p $schema name messages_ready
        if($LASTEXITCODE -or !($queues -match '^starhub\.search\.invalid\s+1$')){throw 'Invalid listing was not isolated'}
        Write-Host 'Malformed sale quarantined and subsequent events processed.'
    }
} finally {
    foreach($process in $web,$core,$redis,$search){if($process -and !$process.HasExited){$process.Kill();$process.WaitForExit()}}
    if($schema -match '^shtrade[a-f0-9]{16}$'){
        if($account){Invoke-TradeSql "DROP USER '$schema'@'127.0.0.1';"}
        if($created){Invoke-TradeSql "DROP DATABASE $schema;"}
        if($vhost){
            & $ctl delete_vhost $schema
            $indices=Invoke-RestMethod "http://127.0.0.1:9201/_cat/indices/$schema-*?format=json"
            foreach($index in $indices){
                if($index.index -match "^$schema-[a-f0-9-]{36}$"){
                    Invoke-RestMethod -Method Delete "http://127.0.0.1:9201/$($index.index)" | Out-Null
                }
            }
        }
    }
}
