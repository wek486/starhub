param([string]$ServerRoot='server')
# V0.24 account center end to end on a throwaway MySQL and Redis (random ports, deleted afterwards).
# Real Core and IM jars; WeChat codes and outgoing mail come from test-only stand-ins on the test classpath.
# Build first: mvn -f server/pom.xml -DskipTests package   (plus test-compile for the stand-ins)
$ErrorActionPreference='Stop'
$javaHome=(& { $ErrorActionPreference='Continue'; java -XshowSettings:properties -version 2>&1 | ForEach-Object { "$_" } | Select-String "^\s*java.home = " }).ToString().Split("=",2)[1].Trim()
$base=(New-Item -ItemType Directory -Path .local -Force).FullName
$tmp=Join-Path $base ('v24mysql'+[guid]::NewGuid().ToString('N'))
$mailDir=Join-Path $base ('v24mail'+[guid]::NewGuid().ToString('N'))
$port=Get-Random -Minimum 33070 -Maximum 43000
foreach ($p in 8100,8140,13306,16379) { if ($port -eq $p) { throw 'demo port' } }
$ini="$tmp.ini"
@"
[mysqld]
datadir="$($tmp.Replace('\','/'))"
port=$port
bind-address=127.0.0.1
mysqlx=OFF
"@ | Set-Content $ini -Encoding ascii
$proc=$core=$im=$redis=$actual=$null
try {
    & { $ErrorActionPreference='Continue'; & mysqld "--defaults-file=$ini" --initialize-insecure --console 2>&1 | Out-Null }
    if($LASTEXITCODE){throw 'init failed'}
    $proc=Start-Process mysqld -ArgumentList @("--defaults-file=`"$ini`"") -PassThru -WindowStyle Hidden
    $opts=@('--no-defaults','--protocol=TCP','-h127.0.0.1',"-P$port",'-uroot','--default-character-set=utf8mb4')
    for($i=0;$i -lt 30;$i++){
        Start-Sleep -Seconds 1
        if($proc.HasExited){throw 'temp MySQL stopped'}
        & { $ErrorActionPreference='Continue'; & mysqladmin @opts ping 2>&1 | Out-Null }
        if(!$LASTEXITCODE){break}
    }
    $actual=(& mysql @opts -N -B -e 'SELECT @@datadir').Replace('\\','\').TrimEnd('\')
    if($actual -ne $tmp){throw "not the test instance"}
    foreach($file in 'schema','seed','v03','v04','v05','trade-demo','v11','v12','v14','v16','v23','v24','v24'){
        # v24 twice: the migration must be repeatable.
        ((Get-Content "infra/$file.sql" -Raw -Encoding UTF8) -replace '(?m)^GRANT .*','') | mysql @opts
        if($LASTEXITCODE){throw $file}
    }
    foreach($file in 'im','im-v19'){
        & mysql @opts -e "source infra/$file.sql"
        if($LASTEXITCODE){throw $file}
    }
    $env:DB_USER='v24_user'
    $env:DB_PASSWORD=[guid]::NewGuid().ToString('N')
    & mysql @opts -e "CREATE USER 'v24_user'@'127.0.0.1' IDENTIFIED BY '$env:DB_PASSWORD'; GRANT ALL ON starhub_demo.* TO 'v24_user'@'127.0.0.1'; GRANT SELECT,INSERT,UPDATE ON starhub_im.* TO 'v24_user'@'127.0.0.1';"
    if($LASTEXITCODE){throw 'test account'}
    $env:DB_URL="jdbc:mysql://127.0.0.1:$port/starhub_demo?allowPublicKeyRetrieval=true&sslMode=DISABLED&connectionTimeZone=UTC"
    $env:IM_DB_URL=$env:DB_URL.Replace('starhub_demo','starhub_im')
    $env:IM_DB_USER=$env:DB_USER
    $env:IM_DB_PASSWORD=$env:DB_PASSWORD
    $env:V24_MYSQL_PORT=$port
    $env:V24_MAIL_DIR=$mailDir
    $env:STARHUB_STORAGE='local'
    $env:SPRING_PROFILES_ACTIVE='local'
    foreach($name in 'STUDENT1','STUDENT2','STUDENT3','JWT_KEY','INTERNAL_KEY'){
        Set-Item "env:STARHUB_$name" ([guid]::NewGuid().ToString('N'))
    }
    $env:V24_CORE_PORT=Get-Random -Minimum 25001 -Maximum 26000
    $env:V24_IM_PORT=Get-Random -Minimum 28001 -Maximum 29000
    $redisPort=Get-Random -Minimum 27001 -Maximum 28000
    $redis=Start-Process redis-server -ArgumentList "--bind 127.0.0.1 --port $redisPort --save `"`" --appendonly no" -WorkingDirectory .local -WindowStyle Hidden -PassThru
    Start-Sleep -Seconds 1
    if($redis.HasExited){throw 'Redis startup failed'}
    $coreArgs="-Xmx384m -Dserver.address=127.0.0.1 -Dloader.path=$ServerRoot/core/target/test-classes/ -cp $ServerRoot/core/target/core-1.0-SNAPSHOT.jar org.springframework.boot.loader.launch.PropertiesLauncher --spring.profiles.active=local,wechat-fixture,mail-fixture --starhub.mail.fixture-dir=`"$mailDir`" --server.port=$env:V24_CORE_PORT --spring.data.redis.port=$redisPort --starhub.outbox.enabled=false --starhub.search.url=http://127.0.0.1:9 --starhub.account.deletion-job-ms=1500 --starhub.account.deletion-job-delay-ms=1500 --starhub.secure-cookie=false"
    $core=Start-Process "$javaHome/bin/java.exe" -ArgumentList $coreArgs -WindowStyle Hidden -PassThru -RedirectStandardOutput "$base/v24-core.log" -RedirectStandardError "$base/v24-core.err"
    $im=Start-Process "$javaHome/bin/java.exe" -ArgumentList "-Xmx256m -jar $ServerRoot/im/target/im-1.0-SNAPSHOT.jar --server.port=$env:V24_IM_PORT --spring.data.redis.port=$redisPort --starhub.core.url=http://127.0.0.1:$env:V24_CORE_PORT --starhub.marketing.url=http://127.0.0.1:9 --starhub.im.block-cache-ms=0" -WindowStyle Hidden -PassThru -RedirectStandardOutput "$base/v24-im.log" -RedirectStandardError "$base/v24-im.err"
    for($i=0;$i -lt 90;$i++){
        Start-Sleep -Seconds 1
        if($core.HasExited -or $im.HasExited){throw 'Service startup failed'}
        try {
            $pong=Invoke-RestMethod "http://127.0.0.1:$env:V24_CORE_PORT/api/v1/ping" -TimeoutSec 2
            $imHealth=Invoke-RestMethod "http://127.0.0.1:$env:V24_IM_PORT/api/v1/im/health" -TimeoutSec 2
            if($pong.data -eq 'pong' -and $imHealth.data.status -eq 'UP'){break}
        } catch {}
    }
    for($i=0;$i -lt 20;$i++){
        if((& mysql @opts -N -B -e "SELECT COUNT(*) FROM starhub_demo.student_account WHERE user_id IN (1,2,3)") -eq '3'){break}
        Start-Sleep -Seconds 1
    }
    node tests/v24/account-check.mjs
    if($LASTEXITCODE){throw 'account check failed'}
    $leak=Select-String -Path "$base/v24-core.log","$base/v24-core.err" -Pattern '@campus.test' -SimpleMatch
    if($leak){throw 'mail address or secret written to the Core log'}
    Write-Host 'PASS: V0.24 account center (isolated MySQL + Redis, real Core and IM)'
} finally {
    foreach($p in $im,$core,$redis){ if($p -and !$p.HasExited){ Stop-Process -InputObject $p -Force; $p.WaitForExit(5000) | Out-Null } }
    if($proc -and !$proc.HasExited){
        if($actual -eq $tmp){ & mysqladmin @opts shutdown }
        if(!$proc.WaitForExit(8000)){Stop-Process -InputObject $proc}
    }
    if((Test-Path $tmp) -and (Resolve-Path $tmp).Path -eq $tmp -and $tmp.StartsWith("$base\v24mysql")){
        Remove-Item -LiteralPath $tmp -Recurse -Force
    }
    if((Test-Path $mailDir) -and $mailDir.StartsWith("$base\v24mail")){ Remove-Item -LiteralPath $mailDir -Recurse -Force }
    Remove-Item -LiteralPath $ini -ErrorAction SilentlyContinue
}
