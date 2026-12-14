$ErrorActionPreference='Stop'
$state=Join-Path (Split-Path $PSScriptRoot) '.local'
function Get-LocalKey($name) {
    $file=Join-Path $state "$name.key"
    if (!(Test-Path $file)) { [guid]::NewGuid().ToString('N') | Set-Content $file -Encoding ascii }
    (Get-Content $file -Raw).Trim()
}
$env:ADMIN_DB_USER='starhub_admin'
$env:STARHUB_JWT_KEY=Get-LocalKey 'jwt'
$env:STARHUB_STUDENT1=Get-LocalKey 'student1'
$env:STARHUB_STUDENT2=Get-LocalKey 'student2'
$env:STARHUB_STUDENT3=Get-LocalKey 'student3'
$env:STARHUB_INTERNAL_KEY=Get-LocalKey 'internal'
$env:ADMIN_DB_PASSWORD=Get-LocalKey 'admin-db'
$old=$env:MYSQL_PWD
try {
    $env:MYSQL_PWD=(Get-Content "$state/db.key" -Raw).Trim()
    @"
CREATE DATABASE IF NOT EXISTS starhub_admin CHARACTER SET utf8mb4;
CREATE USER IF NOT EXISTS 'starhub_admin'@'127.0.0.1' IDENTIFIED BY '$env:ADMIN_DB_PASSWORD';
GRANT ALL ON starhub_admin.* TO 'starhub_admin'@'127.0.0.1';
"@ | mysql --no-defaults --protocol=TCP '-h127.0.0.1' -P13306 -uroot
    if ($LASTEXITCODE) {throw 'Admin database setup failed'}
} finally {$env:MYSQL_PWD=$old}
if (!(Get-NetTCPConnection -State Listen -LocalPort 16379 -ErrorAction SilentlyContinue)) {
    $redis=Start-Process redis-server -ArgumentList '--bind 127.0.0.1 --port 16379 --save "" --appendonly no' -WindowStyle Hidden -WorkingDirectory $state -PassThru -RedirectStandardOutput "$state/redis.log" -RedirectStandardError "$state/redis.err"
    "$($redis.Id) $($redis.StartTime.ToFileTimeUtc())" | Set-Content "$state/redis.pid"
    Start-Sleep -Seconds 1
} else {
    if (!(Test-Path "$state/redis.pid")) {throw 'Redis port 16379 occupied'}
    $number,$stamp=(Get-Content "$state/redis.pid").Split(' ')
    if ((Get-Process -Id $number).StartTime.ToFileTimeUtc() -ne [long]$stamp) {throw 'Unexpected Redis instance'}
}
if ((redis-cli -p 16379 ping) -ne 'PONG') {throw 'Redis did not start'}
