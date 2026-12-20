param([switch]$Build)
$ErrorActionPreference='Stop'
$root=Split-Path $PSScriptRoot
$state=Join-Path $root '.local'
function Get-StarHubAdminKey($name,$length) {
    $key=Join-Path $state "$name.key"
    if (!(Test-Path $key)) {
        [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes($length)) | Set-Content $key -Encoding ascii
    }
    return (Get-Content $key -Raw).Trim()
}
function Start-StarHubAdminProcess($name,$exe,$arguments,$directory) {
    $proc=Start-Process $exe -ArgumentList $arguments -WorkingDirectory $directory -WindowStyle Hidden -PassThru -RedirectStandardOutput "$state/$name.log" -RedirectStandardError "$state/$name.err"
    "$($proc.Id) $($proc.StartTime.ToFileTimeUtc())" | Set-Content "$state/$name.pid"
}
Push-Location $root
$previous=@{}
foreach ($name in 'MYSQL_PWD','ADMIN_DB_USER','ADMIN_DB_PASSWORD','ADMIN_JWT_SECRET','STARHUB_ADMIN_INIT','STARHUB_OBSERVER_INIT','STARHUB_INTERNAL_KEY') {
    $previous[$name]=[Environment]::GetEnvironmentVariable($name)
}
try {
    if(Get-NetTCPConnection -LocalPort 8200,5174 -State Listen -ErrorAction SilentlyContinue){throw 'Check ports 8200/5174'}
    if ($Build -or !(Test-Path admin/ruoyi-admin/target/ruoyi-admin.jar)) {& "$PSScriptRoot/admin-build.ps1"}
    if (!(Test-Path apps/admin-web/node_modules/vite/bin/vite.js)) {
        npm.cmd ci --prefix apps/admin-web --legacy-peer-deps --no-audit
        if ($LASTEXITCODE) {throw 'Admin npm ci failed'}
    }
    $env:ADMIN_DB_USER='starhub_admin'
    $env:ADMIN_DB_PASSWORD=(Get-Content "$state/admin-db.key" -Raw).Trim()
    $env:MYSQL_PWD=$env:ADMIN_DB_PASSWORD
    $client=@('--no-defaults','--protocol=TCP','-h127.0.0.1','-P13306','-ustarhub_admin','--default-character-set=utf8mb4','starhub_admin','-N')
    $tables=& mysql @client -e 'SHOW TABLES'
    if ($LASTEXITCODE) {throw 'Cannot connect to starhub_admin'}
    if (!$tables) {
        foreach ($file in 'admin/sql/ry_20260417.sql','admin/sql/quartz.sql','infra/admin.sql') {
            & mysql @client -e "source $file"
            if ($LASTEXITCODE) {throw "Failed $file"}
        }
    } elseif ('starhub_campus_scope' -notin $tables) {throw 'Unexpected admin database schema'}
    & mysql @client -e 'source infra/admin-v03.sql'
    if ($LASTEXITCODE) {throw 'Failed to configure listing permissions'}
    & mysql @client -e 'source infra/admin-v07.sql'
    if ($LASTEXITCODE) {throw 'Failed to configure campaign permissions'}
    & mysql @client -e 'source infra/admin-v08.sql'
    if ($LASTEXITCODE) {throw 'Failed to configure reconcile permissions'}
    & mysql @client -e 'source infra/admin-v11.sql'
    if ($LASTEXITCODE) {throw 'Failed to configure runner review permissions'}
    & mysql @client -e 'source infra/admin-v12.sql'
    if ($LASTEXITCODE) {throw 'Failed to configure community moderation permissions'}
    & mysql @client -e 'source infra/admin-v13.sql'
    if ($LASTEXITCODE) {throw 'Failed to configure merchant onboarding permissions'}
    & mysql @client -e 'source infra/admin-v22.sql'
    if ($LASTEXITCODE) {throw 'Failed to configure payment permissions'}
    & mysql @client -e 'source infra/admin-v24.sql'
    if ($LASTEXITCODE) {throw 'Failed to configure user management permissions'}
    $env:STARHUB_INTERNAL_KEY=(Get-Content "$state/internal.key" -Raw).Trim()
    $env:MYSQL_PWD=$null
    $env:STARHUB_ADMIN_INIT=Get-StarHubAdminKey 'admin' 10
    $env:STARHUB_OBSERVER_INIT=Get-StarHubAdminKey 'observer' 10
    $env:ADMIN_JWT_SECRET=Get-StarHubAdminKey 'admin-jwt' 64
    # Windows PowerShell 5.1 turns java's stderr into a terminating error under 'Stop'.
    $homeLine=& { $ErrorActionPreference='Continue'; (java -XshowSettings:properties -version 2>&1 | ForEach-Object { "$_" } | Select-String '^\s*java.home = ').ToString() }
    $java=Join-Path ($homeLine.ToString().Split('=',2)[1].Trim()) 'bin/java.exe'
    Start-StarHubAdminProcess admin $java '-Xmx512m -jar admin/ruoyi-admin/target/ruoyi-admin.jar --spring.profiles.active=druid,local' $root
    foreach ($name in $previous.Keys) { [Environment]::SetEnvironmentVariable($name,$null) }
    Start-StarHubAdminProcess admin-web node 'node_modules/vite/bin/vite.js' "$root/apps/admin-web"
    for ($n=0;$n -lt 50;$n++) {
        try {
            $result=Invoke-RestMethod 'http://127.0.0.1:8200/captchaImage' -TimeoutSec 2
            if ($result.code -eq 200) {Write-Host "StarHub admin http://127.0.0.1:5174/login"; return}
        } catch {}
        Start-Sleep 1
    }
    throw 'Startup failed. Inspect .local/admin.log and .local/admin-web.log'
} finally {
    foreach ($name in $previous.Keys) { [Environment]::SetEnvironmentVariable($name,$previous[$name]) }
    Pop-Location
}
