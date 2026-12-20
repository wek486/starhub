param([switch]$Build,[switch]$StudentOnly,[switch]$Nacos,[switch]$Replica,[switch]$MockPayment)
$ErrorActionPreference='Stop'
$root=Split-Path $PSScriptRoot
$state=Join-Path $root '.local'
$previous=@{}
if($Replica -and !$Nacos){throw 'Use -Replica with -Nacos'}
foreach($name in 'STARHUB_WECHAT_APP_SECRET','PAY_DB_PASSWORD','PAY_DB_URL','PAYMENT_KEY','STARHUB_DINING_ENABLED','STARHUB_PAYMENT_MOCK','STARHUB_NACOS_PASSWORD','STARHUB_NACOS_USERNAME','STARHUB_NACOS_ADDR','STARHUB_SEARCH_URL','CORE_URI'){
    $previous[$name]=[Environment]::GetEnvironmentVariable($name)
}
$ossNames='OSS_ACCESS_KEY_ID','OSS_ACCESS_KEY_SECRET','ALIBABA_CLOUD_ACCESS_KEY_ID','ALIBABA_CLOUD_ACCESS_KEY_SECRET'
foreach ($name in $ossNames) {
    $previous[$name]=[Environment]::GetEnvironmentVariable($name)
    [Environment]::SetEnvironmentVariable($name,$null)
}
foreach ($name in 'DB_USER','DB_PASSWORD','DB_URL','SPRING_PROFILES_ACTIVE','ADMIN_DB_USER','ADMIN_DB_PASSWORD','STARHUB_STUDENT1','STARHUB_STUDENT2','STARHUB_STUDENT3','STARHUB_INTERNAL_KEY','STARHUB_JWT_KEY','STARHUB_OUTBOX_ENABLED','MKT_DB_URL','MKT_DB_USER','MKT_DB_PASSWORD','STARHUB_MARKETING_ASYNC','IM_DB_URL','IM_DB_USER','IM_DB_PASSWORD') {
    $previous[$name]=[Environment]::GetEnvironmentVariable($name)
}
Push-Location $root
try {
    $env:STARHUB_WECHAT_APP_SECRET=$null
    if (Get-NetTCPConnection -LocalPort 8100,8080,5173,8120,8130,8140 -State Listen -ErrorAction SilentlyContinue) {throw 'Check ports 8100/8080/5173/8120/8130/8140'}
    if (!$StudentOnly -and (Get-NetTCPConnection -LocalPort 8200,5174 -State Listen -ErrorAction SilentlyContinue)) {throw 'Check ports 8200/5174'}
    if ($MockPayment -and (Get-NetTCPConnection -LocalPort 8150 -State Listen -ErrorAction Ignore)) {throw 'Check port 8150'}
    if ($Build -or ($MockPayment -and !(Test-Path server/payment/target/payment-1.0-SNAPSHOT.jar)) -or !(Test-Path server/search/target/search-1.0-SNAPSHOT.jar) -or !(Test-Path server/core/target/core-1.0-SNAPSHOT.jar) -or !(Test-Path server/gateway/target/gateway-1.0-SNAPSHOT.jar) -or !(Test-Path server/marketing/target/marketing-1.0-SNAPSHOT.jar) -or !(Test-Path server/im/target/im-1.0-SNAPSHOT.jar)) {
        & "$PSScriptRoot/build.ps1"
    }
    if (!(Test-Path apps/web/node_modules/vite/bin/vite.js)) {
        npm.cmd ci --prefix apps/web --legacy-peer-deps --no-audit
        if ($LASTEXITCODE) {throw 'npm ci failed'}
    }
    & "$PSScriptRoot/db.ps1" -MockPayment:$MockPayment
    & "$PSScriptRoot/services.ps1"
    if($Nacos){
        if($Replica -and (Get-NetTCPConnection -LocalPort 8122 -State Listen -ErrorAction Ignore)){throw 'Port 8122 busy'}
        & "$PSScriptRoot/nacos.ps1"
        & "$PSScriptRoot/nacos-config.ps1"
        $env:SPRING_PROFILES_ACTIVE='local,nacos'
        $env:STARHUB_NACOS_USERNAME='nacos'
        $env:STARHUB_NACOS_ADDR='127.0.0.1:8848'
        $env:STARHUB_NACOS_PASSWORD=(Get-Content "$state/nacos.key" -Raw).Trim()
        $env:STARHUB_SEARCH_URL=$null
        $env:CORE_URI=$null
    }
    $env:ADMIN_DB_PASSWORD=$null
    function Start-StarHubProcess($name,$exe,$arguments,$directory) {
        $proc=Start-Process $exe -ArgumentList $arguments -WorkingDirectory $directory -WindowStyle Hidden -PassThru -RedirectStandardOutput "$state/$name.log" -RedirectStandardError "$state/$name.err"
        "$($proc.Id) $($proc.StartTime.ToFileTimeUtc())" | Set-Content "$state/$name.pid"
    }
    # Windows PowerShell 5.1 turns java's stderr into a terminating error under 'Stop'.
    $homeLine=& { $ErrorActionPreference='Continue'; (java -XshowSettings:properties -version 2>&1 | ForEach-Object { "$_" } | Select-String '^\s*java.home = ').ToString() }
    $java=Join-Path ($homeLine.ToString().Split('=',2)[1].Trim()) 'bin/java.exe'
    if (!$env:STARHUB_OUTBOX_ENABLED) {
        $env:STARHUB_OUTBOX_ENABLED='false'
        if (Test-Path "$state/broker.pid") {
            $number,$stamp=(Get-Content "$state/broker.pid").Split(' ')
            $broker=Get-Process -Id $number -ErrorAction Ignore
            if ($broker -and $broker.StartTime.ToFileTimeUtc() -eq [long]$stamp) { $env:STARHUB_OUTBOX_ENABLED='true' }
        }
    }
    if ($env:STARHUB_OUTBOX_ENABLED -eq 'True' -and (Get-NetTCPConnection -LocalPort 9201 -State Listen -ErrorAction Ignore)) {
        Start-StarHubProcess search $java '-Xmx256m -jar server/search/target/search-1.0-SNAPSHOT.jar' $root
        if($Replica){
            Start-StarHubProcess replica $java '-Xmx256m -jar server/search/target/search-1.0-SNAPSHOT.jar --server.port=8122 --starhub.search.replica=true' $root
        }
    }elseif($Replica){
        throw 'Start infra/native-start.ps1 before using -Replica'
    }
    if ($env:STARHUB_STORAGE -ne 'local') {
        foreach ($name in 'OSS_ACCESS_KEY_ID','OSS_ACCESS_KEY_SECRET') {
            $value=$previous[$name]
            if (!$value) { $value=[Environment]::GetEnvironmentVariable($name,'User') }
            if (!$value) { throw "Missing $name. Set OSS credentials or STARHUB_STORAGE=local." }
            [Environment]::SetEnvironmentVariable($name,$value)
        }
    }
    $env:STARHUB_WECHAT_APP_SECRET=$previous['STARHUB_WECHAT_APP_SECRET']
    Start-StarHubProcess core $java '-Dserver.address=127.0.0.1 -jar server/core/target/core-1.0-SNAPSHOT.jar' $root
    foreach ($name in $ossNames) { [Environment]::SetEnvironmentVariable($name,$null) }
    $env:STARHUB_WECHAT_APP_SECRET=$null
    $env:DB_PASSWORD=$null
    $env:STARHUB_STUDENT1=$null
    $env:STARHUB_STUDENT2=$null
    $env:STARHUB_STUDENT3=$null
    if ($MockPayment) {
        $env:PAYMENT_KEY=[guid]::NewGuid().ToString('N')
        $env:PAY_DB_PASSWORD=(Get-Content "$state/payment-db.key" -Raw).Trim()
        $env:PAY_DB_URL='jdbc:mysql://127.0.0.1:13306/starhub_payment?allowPublicKeyRetrieval=true&sslMode=DISABLED&connectionTimeZone=UTC'
        $hidden=@{}
        foreach ($name in 'MKT_DB_PASSWORD','IM_DB_PASSWORD','STARHUB_INTERNAL_KEY','STARHUB_JWT_KEY','STARHUB_NACOS_PASSWORD') {
            $hidden[$name]=[Environment]::GetEnvironmentVariable($name)
            [Environment]::SetEnvironmentVariable($name,$null)
        }
        try {
            Start-StarHubProcess payment $java '-Xmx192m -jar server/payment/target/payment-1.0-SNAPSHOT.jar --spring.profiles.active=mock' $root
        } finally {
            foreach ($name in $hidden.Keys) { [Environment]::SetEnvironmentVariable($name,$hidden[$name]) }
            $env:PAY_DB_PASSWORD=$null
        }
        $env:STARHUB_DINING_ENABLED='true'
        $env:STARHUB_PAYMENT_MOCK='true'
    }
    # Marketing verifies Core access tokens and Redis sessions, uses its own starhub_marketing account
    # (from db.ps1) and the internal key for RuoYi commands. It receives no Core database or OSS secret.
    # Claims need RabbitMQ; without the native broker the service answers 503 instead of queueing.
    $env:STARHUB_MARKETING_ASYNC=$env:STARHUB_OUTBOX_ENABLED.ToLowerInvariant()
    Start-StarHubProcess marketing $java '-Xmx256m -Dserver.address=127.0.0.1 -jar server/marketing/target/marketing-1.0-SNAPSHOT.jar' $root
    $env:PAYMENT_KEY=$null
    $env:MKT_DB_PASSWORD=$null
    # V0.9 IM: same token and session checks as marketing, its own starhub_im account, the internal key
    # for Core's read-only listing/user lookups. No Core database or OSS secret.
    Start-StarHubProcess im $java '-Xmx256m -Dserver.address=127.0.0.1 -jar server/im/target/im-1.0-SNAPSHOT.jar' $root
    $env:IM_DB_PASSWORD=$null
    $env:STARHUB_INTERNAL_KEY=$null
    $env:STARHUB_JWT_KEY=$null
    Start-StarHubProcess gateway $java '-Dserver.address=127.0.0.1 -jar server/gateway/target/gateway-1.0-SNAPSHOT.jar' $root
    $env:STARHUB_NACOS_PASSWORD=$null
    $env:SPRING_PROFILES_ACTIVE='local'
    Start-StarHubProcess web node 'node_modules/vite/bin/vite.js' "$root/apps/web"
    for ($n=0;$n -lt 100;$n++) {
        try {
            $result=Invoke-RestMethod 'http://127.0.0.1:5173/api/v1/ping' -TimeoutSec 3
            if ($result.code -eq 200) {break}
        } catch {}
        Start-Sleep 1
    }
    if ($result.data -ne 'pong') {throw 'Startup check failed. Inspect .local logs and run infra/stop.ps1.'}
    for ($n=0;$n -lt 60;$n++) {
        try {
            $health=Invoke-RestMethod 'http://127.0.0.1:5173/api/v1/marketing/health' -TimeoutSec 3
            if ($health.data.status -eq 'UP') {break}
        } catch {}
        Start-Sleep 1
    }
    if ($health.data.status -ne 'UP') {throw 'Marketing route check failed. Inspect .local/marketing.log and run infra/stop.ps1.'}
    $health=$null
    for ($n=0;$n -lt 60;$n++) {
        try {
            $health=Invoke-RestMethod 'http://127.0.0.1:5173/api/v1/im/health' -TimeoutSec 3
            if ($health.data.status -eq 'UP') {break}
        } catch {}
        Start-Sleep 1
    }
    if ($health.data.status -ne 'UP') {throw 'IM route check failed. Inspect .local/im.log and run infra/stop.ps1.'}
    if ($MockPayment) {
        $payPid=[int]((Get-Content "$state/payment.pid").Split(' ')[0])
        if (!(Get-NetTCPConnection -LocalPort 8150 -State Listen -OwningProcess $payPid -ErrorAction Ignore)) {
            throw 'Payment startup failed. Inspect .local/payment.log and run infra/stop.ps1.'
        }
        Write-Host 'Dining mock payment enabled (local simulation only).'
    }
    Write-Host 'Student: http://127.0.0.1:5173/'
    if (!$StudentOnly) {& "$PSScriptRoot/admin-start.ps1" -Build:$Build}
} finally {
    foreach ($name in $previous.Keys) { [Environment]::SetEnvironmentVariable($name,$previous[$name]) }
    Pop-Location
}
