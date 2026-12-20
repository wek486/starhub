param([switch]$MockPayment,[switch]$PaymentAdmin,[switch]$Wechat)
if ($PaymentAdmin) { $MockPayment=$true }
$ErrorActionPreference='Stop'
$javaHome=(java -XshowSettings:properties -version 2>&1 | ForEach-Object { "$_" } | Select-String "^\s*java.home = ").ToString().Split("=",2)[1].Trim()
$base=(New-Item -ItemType Directory -Path .local -Force).FullName
$tmp=Join-Path $base ('diningmysql'+[guid]::NewGuid().ToString('N'))
$port=Get-Random -Minimum 33070 -Maximum 43000
$ini="$tmp.ini"
@"
[mysqld]
datadir="$($tmp.Replace('\','/'))"
port=$port
bind-address=127.0.0.1
mysqlx=OFF
"@ | Set-Content $ini -Encoding ascii
$admin=$payment=$proc=$core=$mkt=$im=$redis=$actual=$null
try {
    & mysqld "--defaults-file=$ini" --initialize-insecure --console
    if($LASTEXITCODE){throw 'init failed'}
    $proc=Start-Process mysqld -ArgumentList @("--defaults-file=`"$ini`"") -PassThru -WindowStyle Hidden
    $opts=@('--no-defaults','--protocol=TCP','-h127.0.0.1',"-P$port",'-uroot','--default-character-set=utf8mb4')
    for($i=0;$i -lt 20;$i++){
        Start-Sleep -Seconds 1
        if($proc.HasExited){throw 'temp MySQL stopped'}
        & mysqladmin @opts ping 2>$null
        if(!$LASTEXITCODE){break}
    }
    $actual=(& mysql @opts -N -B -e 'SELECT @@datadir').Replace('\\','\').TrimEnd('\')
    if($actual -ne $tmp){throw "not the test instance"}
    foreach($file in 'marketing','marketing-v08','marketing-v13','marketing-v17','marketing-v18','marketing-v19','marketing-v20','marketing-v21','marketing-v22','im','im-v19'){
        & mysql @opts -e "source infra/$file.sql"
        if($LASTEXITCODE){throw $file}
    }
    & mysql @opts -e "USE starhub_marketing; SHOW TABLES LIKE 'dining%'; INSERT INTO dining_store(shop_id,enabled,operator_id,updated_at) VALUES(1,TRUE,1,UTC_TIMESTAMP(3)); INSERT INTO dining_item(shop_id,kind,title,cents,stock,pickup,delivery,photo,request_key) VALUES(1,'FOOD','meal',1200,2,'gate',TRUE,X'01','demo') ON DUPLICATE KEY UPDATE id=id; SELECT id FROM dining_item;"
    if($LASTEXITCODE){throw 'insert failed'}
    foreach($file in 'schema','seed','v03','v04','v05','v11','v12','v14','v16','v23','v24'){
        ((Get-Content "infra/$file.sql" -Raw -Encoding UTF8) -replace '(?m)^GRANT .*','') | mysql @opts
        if($LASTEXITCODE){throw $file}
    }
    $env:STARHUB_STORAGE='local'
    $env:SPRING_PROFILES_ACTIVE='local'
    $env:DB_USER=$env:MKT_DB_USER='delivery_user'
    $env:DB_PASSWORD=$env:MKT_DB_PASSWORD=[guid]::NewGuid().ToString('N')
    & mysql @opts -e "CREATE USER 'delivery_user'@'127.0.0.1' IDENTIFIED BY '$env:DB_PASSWORD'; GRANT ALL ON starhub_demo.* TO 'delivery_user'@'127.0.0.1'; GRANT SELECT,INSERT,UPDATE ON starhub_marketing.* TO 'delivery_user'@'127.0.0.1';"
    if($LASTEXITCODE){throw 'test account'}
    & mysql @opts -e "GRANT SELECT,INSERT,UPDATE ON starhub_im.* TO 'delivery_user'@'127.0.0.1';"
    if($LASTEXITCODE){throw 'IM grants'}
    $env:DB_URL="jdbc:mysql://127.0.0.1:$port/starhub_demo?allowPublicKeyRetrieval=true&sslMode=DISABLED&connectionTimeZone=UTC"
    $env:MKT_DB_URL=$env:DB_URL.Replace('starhub_demo','starhub_marketing')
    $env:IM_DB_URL=$env:DB_URL.Replace('starhub_demo','starhub_im')
    $env:IM_DB_USER=$env:DB_USER
    $env:IM_DB_PASSWORD=$env:DB_PASSWORD
    $env:DELIVERY_IM_PORT=Get-Random -Minimum 28001 -Maximum 29000
    $env:STARHUB_MARKETING_ASYNC='false'
    foreach($name in 'STUDENT1','STUDENT2','STUDENT3','JWT_KEY','INTERNAL_KEY'){
        Set-Item "env:STARHUB_$name" ([guid]::NewGuid().ToString('N'))
    }
    $env:DELIVERY_CORE_PORT=Get-Random -Minimum 25001 -Maximum 26000
    $env:DELIVERY_MKT_PORT=Get-Random -Minimum 26001 -Maximum 27000
    $redisPort=Get-Random -Minimum 27001 -Maximum 28000
    $redis=Start-Process redis-server -ArgumentList "--bind 127.0.0.1 --port $redisPort --save `"`" --appendonly no" -WorkingDirectory .local -WindowStyle Hidden -PassThru
    Start-Sleep -Seconds 1
    if($redis.HasExited){throw 'Redis startup failed'}
    $coreStart='-jar server/core/target/core-1.0-SNAPSHOT.jar'
    if ($Wechat) {
        $coreStart='-Dloader.path=server/core/target/test-classes/ -cp server/core/target/core-1.0-SNAPSHOT.jar org.springframework.boot.loader.launch.PropertiesLauncher --spring.profiles.active=local,wechat-fixture'
    }
    $core=Start-Process "$javaHome/bin/java.exe" -ArgumentList "-Xmx384m -Dserver.address=127.0.0.1 $coreStart --server.port=$env:DELIVERY_CORE_PORT --spring.data.redis.port=$redisPort --starhub.outbox.enabled=false --starhub.search.url=http://127.0.0.1:9" -WindowStyle Hidden -PassThru -RedirectStandardOutput "$base/delivery-core.log" -RedirectStandardError "$base/delivery-core.err"
    if ($MockPayment) {
        & mysql @opts -e 'source infra/payment.sql'
        if ($LASTEXITCODE) {throw 'payment schema'}
        $env:PAY_DB_URL=$env:DB_URL.Replace('starhub_demo','starhub_payment')
        $env:PAY_DB_PASSWORD=[guid]::NewGuid().ToString('N')
        & mysql @opts -e "CREATE USER 'starhub_pay'@'127.0.0.1' IDENTIFIED BY '$env:PAY_DB_PASSWORD'; GRANT SELECT,INSERT,UPDATE ON starhub_payment.* TO 'starhub_pay'@'127.0.0.1';"
        if ($LASTEXITCODE) {throw 'payment account'}
        $env:PAYMENT_KEY=[guid]::NewGuid().ToString('N')
        $env:STARHUB_PAYMENT_PORT=Get-Random -Minimum 30001 -Maximum 31000
        $env:STARHUB_PAYMENT_MOCK='true'
        $payment=Start-Process "$javaHome/bin/java.exe" -ArgumentList "-Xmx192m -jar server/payment/target/payment-1.0-SNAPSHOT.jar --spring.profiles.active=mock --server.port=$env:STARHUB_PAYMENT_PORT" -WindowStyle Hidden -PassThru -RedirectStandardOutput "$base/delivery-pay.log" -RedirectStandardError "$base/delivery-pay.err"
    }
    $mkt=Start-Process "$javaHome/bin/java.exe" -ArgumentList "-Xmx320m -jar server/marketing/target/marketing-1.0-SNAPSHOT.jar --starhub.dining.enabled=true --server.port=$env:DELIVERY_MKT_PORT --spring.data.redis.port=$redisPort --spring.rabbitmq.port=9 --starhub.core.url=http://127.0.0.1:$env:DELIVERY_CORE_PORT --starhub.marketing.relay.enabled=false --starhub.marketing.worker.enabled=false --starhub.marketing.reconcile.enabled=false" -WindowStyle Hidden -PassThru -RedirectStandardOutput "$base/delivery-mkt.log" -RedirectStandardError "$base/delivery-mkt.err"
    $im=Start-Process "$javaHome/bin/java.exe" -ArgumentList "-Xmx256m -jar server/im/target/im-1.0-SNAPSHOT.jar --server.port=$env:DELIVERY_IM_PORT --spring.data.redis.port=$redisPort --starhub.core.url=http://127.0.0.1:$env:DELIVERY_CORE_PORT --starhub.marketing.url=http://127.0.0.1:$env:DELIVERY_MKT_PORT" -WindowStyle Hidden -PassThru -RedirectStandardOutput "$base/delivery-im.log" -RedirectStandardError "$base/delivery-im.err"
    for($i=0;$i -lt 60;$i++){
        Start-Sleep -Seconds 1
        if($core.HasExited -or $mkt.HasExited -or $im.HasExited){throw 'Service startup failed'}
        try {
            $pong=Invoke-RestMethod "http://127.0.0.1:$env:DELIVERY_CORE_PORT/api/v1/ping" -TimeoutSec 2
            $health=Invoke-RestMethod "http://127.0.0.1:$env:DELIVERY_MKT_PORT/api/v1/marketing/health" -TimeoutSec 2
            $imHealth=Invoke-RestMethod "http://127.0.0.1:$env:DELIVERY_IM_PORT/api/v1/im/health" -TimeoutSec 2
            if($pong.data -eq 'pong' -and $health.data.status -eq 'UP' -and $imHealth.data.status -eq 'UP'){break}
        } catch {}
    }
    for($i=0;$i -lt 20;$i++){
        if((& mysql @opts -N -B -e "SELECT COUNT(*) FROM starhub_demo.student_account WHERE user_id IN (1,3)") -eq '2'){break}
        Start-Sleep -Seconds 1
    }
    & mysql @opts -e "USE starhub_demo; INSERT INTO app_user VALUES(4,1); INSERT INTO student_account(user_id,username,password_hash) SELECT 4,'delivery4',password_hash FROM student_account WHERE user_id=1; INSERT INTO errand_runner(user_id,campus_id,intro,state,created_at,updated_at) VALUES(4,1,'demo','APPROVED',NOW(),NOW());"
    if($LASTEXITCODE){throw 'runner seed'}
    if ($Wechat) {
        node tests/v18/wechat-check.mjs
        if ($LASTEXITCODE) {throw 'WeChat check failed'}
    }
    node tests/v18/delivery-check.mjs
    if($LASTEXITCODE){throw 'delivery check failed'}
    if ($PaymentAdmin) {
        $env:ADMIN_DB_USER='payment_admin'
        $env:ADMIN_DB_PASSWORD=[guid]::NewGuid().ToString('N')
        & mysql @opts -e "CREATE DATABASE starhub_admin CHARACTER SET utf8mb4; CREATE USER 'payment_admin'@'127.0.0.1' IDENTIFIED BY '$env:ADMIN_DB_PASSWORD'; GRANT ALL ON starhub_admin.* TO 'payment_admin'@'127.0.0.1';"
        if ($LASTEXITCODE) { throw 'temporary admin account' }
        foreach ($file in 'admin/sql/ry_20260417.sql','admin/sql/quartz.sql','infra/admin.sql','infra/admin-v22.sql','infra/admin-v22.sql') {
            & mysql @opts starhub_admin -e "source $file"
            if ($LASTEXITCODE) {throw $file}
        }
        $env:SPRING_DATASOURCE_DRUID_MASTER_URL=$env:DB_URL.Replace('starhub_demo','starhub_admin')
        $env:STARHUB_MARKETING_URL="http://127.0.0.1:$env:DELIVERY_MKT_PORT"
        $env:STARHUB_ADMIN_INIT=[guid]::NewGuid().ToString('N').Substring(0,16)
        $env:STARHUB_OBSERVER_INIT=[guid]::NewGuid().ToString('N').Substring(0,16)
        $env:ADMIN_JWT_SECRET=[guid]::NewGuid().ToString('N')+[guid]::NewGuid().ToString('N')
        $env:PAY_TEST_ADMIN_PORT=Get-Random -Minimum 31001 -Maximum 32000
        $admin=Start-Process "$javaHome/bin/java.exe" -ArgumentList "-Xmx420m -jar admin/ruoyi-admin/target/ruoyi-admin.jar --spring.profiles.active=druid,local --server.port=$env:PAY_TEST_ADMIN_PORT --spring.data.redis.port=$redisPort" -WindowStyle Hidden -PassThru -RedirectStandardOutput "$base/payment-admin.log" -RedirectStandardError "$base/payment-admin.err"
        for ($i=0;$i -lt 45;$i++) {
            if ($admin.HasExited) {throw 'Admin failed to start'}
            Start-Sleep -Seconds 1
            try {
                $info=Invoke-RestMethod "http://127.0.0.1:$env:PAY_TEST_ADMIN_PORT/captchaImage" -TimeoutSec 2
                if ($info.code -eq 200) {break}
            } catch {}
        }
        node tests/v18/payment-admin.mjs
        if ($LASTEXITCODE) {throw 'Payment center check failed'}
    }
} finally {
    foreach($p in $admin,$im,$core,$mkt,$payment,$redis){ if($p -and !$p.HasExited){ Stop-Process -InputObject $p -Force; $p.WaitForExit(5000) | Out-Null } }
    if($proc -and !$proc.HasExited){
        if($actual -eq $tmp){ & mysqladmin @opts shutdown }
        if(!$proc.WaitForExit(5000)){Stop-Process -InputObject $proc}
    }
    if((Test-Path $tmp) -and (Resolve-Path $tmp).Path -eq $tmp -and $tmp.StartsWith("$base\diningmysql")){
        Remove-Item -LiteralPath $tmp -Recurse -Force
    }
    Remove-Item -LiteralPath $ini
}
