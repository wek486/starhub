param([switch]$Stop,[switch]$MockPayment)
$ErrorActionPreference='Stop'
$state=Join-Path (Split-Path $PSScriptRoot) '.local'
New-Item -ItemType Directory -Force $state | Out-Null
$data=Join-Path $state mysql
$key=Join-Path $state db.key
$port=13306
$client=@('--no-defaults','--protocol=TCP','-h127.0.0.1',"-P$port",'-uroot','--default-character-set=utf8mb4')
$old=$env:MYSQL_PWD
try {
    if (!(Test-Path $key)) {
        if ($Stop -or (Test-Path $data)) { throw 'No local key for this instance.' }
        $secret=[guid]::NewGuid().ToString('N')
        Set-Content $key $secret -Encoding ascii
    }
    $env:MYSQL_PWD=(Get-Content $key -Raw).Trim()
    if ($Stop) {
        & mysqladmin @client shutdown
        if ($LASTEXITCODE) {throw 'MySQL shutdown failed'}
        return
    }
    if (!(Test-Path "$data/mysql")) {
        & mysqld --no-defaults --initialize-insecure "--datadir=$data" --console
        if ($LASTEXITCODE) {throw 'MySQL init failed'}
    }
    if (!(Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue)) {
        $init=Join-Path $state bootstrap.sql
        $appKey=[guid]::NewGuid().ToString('N')
        Set-Content "$state/app.key" $appKey -Encoding ascii
        @(
            "ALTER USER 'root'@'localhost' IDENTIFIED BY '$env:MYSQL_PWD';"
            "CREATE USER IF NOT EXISTS 'starhub'@'127.0.0.1' IDENTIFIED BY '$appKey';"
            "ALTER USER 'starhub'@'127.0.0.1' IDENTIFIED BY '$appKey';"
            "GRANT SELECT ON starhub_demo.* TO 'starhub'@'127.0.0.1';"
        ) | Set-Content $init -Encoding ascii
        $db=Start-Process mysqld -WindowStyle Hidden -PassThru -ArgumentList @('--no-defaults','--bind-address=127.0.0.1','--mysqlx=OFF',"--port=$port",("--datadir=`"$data`""),("--init-file=`"$init`""),'--log-error=demo.err')
        for ($i=0;$i -lt 60;$i++) {
            if ($db.HasExited) {throw "MySQL stopped. Check $data/demo.err"}
            & mysql @client -e 'SELECT 1' 2>$null | Out-Null
            if (!$LASTEXITCODE) {break}
            Start-Sleep -Milliseconds 500
        }
        Remove-Item -LiteralPath $init
    }
    & mysql @client -e 'SELECT 1' | Out-Null
    if ($LASTEXITCODE) {throw 'Cannot connect to the isolated demo database'}
    foreach ($file in 'schema.sql','seed.sql','v03.sql','v04.sql','v05.sql','trade-demo.sql','v11.sql','errand-demo.sql','v12.sql','community-demo.sql','v14.sql','v16.sql','v23.sql','v24.sql') {
        $sqlPath=(Join-Path $PSScriptRoot $file).Replace('\','/')
        & mysql @client -e "source $sqlPath"
        if ($LASTEXITCODE) {throw "Failed $file"}
    }
    $env:DB_URL="jdbc:mysql://127.0.0.1:$port/starhub_demo?allowPublicKeyRetrieval=true&sslMode=DISABLED&connectionTimeZone=UTC"
    $env:DB_USER='starhub'
    & mysql @client -e "GRANT INSERT ON starhub_demo.student_account TO 'starhub'@'127.0.0.1'"
    if ($LASTEXITCODE) {throw 'Account grants failed'}
    # V0.7 marketing: own logical database and a least-privilege account (no DELETE, no DDL, no Core tables).
    $sqlPath=(Join-Path $PSScriptRoot 'marketing.sql').Replace('\','/')
    & mysql @client -e "source $sqlPath"
    if ($LASTEXITCODE) {throw 'Failed marketing.sql'}
    # V0.8 in-place upgrade (columns, constraints, indexes). No-op on a fresh or already upgraded database.
    $sqlPath=(Join-Path $PSScriptRoot 'marketing-v08.sql').Replace('\','/')
    & mysql @client -e "source $sqlPath"
    if ($LASTEXITCODE) {throw 'Failed marketing-v08.sql'}
    # V0.13 merchant workbench (applications, staff invites, display names). Idempotent.
    $sqlPath=(Join-Path $PSScriptRoot 'marketing-v13.sql').Replace('\','/')
    & mysql @client -e "source $sqlPath"
    if ($LASTEXITCODE) {throw 'Failed marketing-v13.sql'}
    $sqlPath=(Join-Path $PSScriptRoot 'marketing-v17.sql').Replace('\','/')
    & mysql @client -e "source $sqlPath"
    if ($LASTEXITCODE) {throw 'Failed marketing-v17.sql'}
    $sqlPath=(Join-Path $PSScriptRoot 'marketing-v18.sql').Replace('\','/')
    & mysql @client -e "source $sqlPath"
    if ($LASTEXITCODE) {throw 'Failed marketing-v18.sql'}
    $sqlPath=(Join-Path $PSScriptRoot 'marketing-v19.sql').Replace('\','/')
    & mysql @client -e "source $sqlPath"
    if ($LASTEXITCODE) {throw 'Failed marketing-v19.sql'}
    $sqlPath=(Join-Path $PSScriptRoot 'marketing-v20.sql').Replace('\','/')
    & mysql @client -e "source $sqlPath"
    if ($LASTEXITCODE) {throw 'Failed marketing-v20.sql'}
    $sqlPath=(Join-Path $PSScriptRoot 'marketing-v21.sql').Replace('\','/')
    & mysql @client -e "source $sqlPath"
    if ($LASTEXITCODE) {throw 'Failed marketing-v21.sql'}
    $sqlPath=(Join-Path $PSScriptRoot 'marketing-v22.sql').Replace('\','/')
    & mysql @client -e "source $sqlPath"
    if ($LASTEXITCODE) {throw 'Failed marketing-v22.sql'}
    if ($MockPayment) {
        $sqlPath=(Join-Path $PSScriptRoot 'payment.sql').Replace('\','/')
        & mysql @client -e "source $sqlPath"
        if ($LASTEXITCODE) {throw 'Failed payment.sql'}
        $payKey=Join-Path $state 'payment-db.key'
        if (!(Test-Path $payKey)) { [guid]::NewGuid().ToString('N') | Set-Content $payKey -Encoding ascii }
        $paySecret=(Get-Content $payKey -Raw).Trim()
        if ($paySecret -notmatch '^[a-f0-9]{32}$') {throw 'Invalid payment key'}
        @"
CREATE USER IF NOT EXISTS 'starhub_pay'@'127.0.0.1' IDENTIFIED BY '$paySecret';
ALTER USER 'starhub_pay'@'127.0.0.1' IDENTIFIED BY '$paySecret';
GRANT SELECT, INSERT, UPDATE ON starhub_payment.* TO 'starhub_pay'@'127.0.0.1';
"@ | & mysql @client
        if ($LASTEXITCODE) {throw 'Payment account setup failed'}
    }
    $marketingKey=Join-Path $state 'marketing-db.key'
    if (!(Test-Path $marketingKey)) { [guid]::NewGuid().ToString('N') | Set-Content $marketingKey -Encoding ascii }
    $marketingSecret=(Get-Content $marketingKey -Raw).Trim()
    @"
CREATE USER IF NOT EXISTS 'starhub_mkt'@'127.0.0.1' IDENTIFIED BY '$marketingSecret';
ALTER USER 'starhub_mkt'@'127.0.0.1' IDENTIFIED BY '$marketingSecret';
GRANT SELECT, INSERT, UPDATE ON starhub_marketing.* TO 'starhub_mkt'@'127.0.0.1';
"@ | & mysql @client
    if ($LASTEXITCODE) {throw 'Marketing account setup failed'}
    $env:MKT_DB_URL="jdbc:mysql://127.0.0.1:$port/starhub_marketing?allowPublicKeyRetrieval=true&sslMode=DISABLED&connectionTimeZone=UTC"
    $env:MKT_DB_USER='starhub_mkt'
    $env:MKT_DB_PASSWORD=$marketingSecret
    # V0.9 IM: own logical database starhub_im and an account limited to SELECT, INSERT, UPDATE on it
    # (no DELETE, no DDL, no access to Core, marketing or admin tables).
    $sqlPath=(Join-Path $PSScriptRoot 'im.sql').Replace('\','/')
    & mysql @client -e "source $sqlPath"
    if ($LASTEXITCODE) {throw 'Failed im.sql'}
    $sqlPath=(Join-Path $PSScriptRoot 'im-v19.sql').Replace('\','/')
    & mysql @client -e "source $sqlPath"
    if ($LASTEXITCODE) {throw 'Failed im-v19.sql'}
    $imKey=Join-Path $state 'im-db.key'
    if (!(Test-Path $imKey)) { [guid]::NewGuid().ToString('N') | Set-Content $imKey -Encoding ascii }
    $imSecret=(Get-Content $imKey -Raw).Trim()
    @"
CREATE USER IF NOT EXISTS 'starhub_im'@'127.0.0.1' IDENTIFIED BY '$imSecret';
ALTER USER 'starhub_im'@'127.0.0.1' IDENTIFIED BY '$imSecret';
GRANT SELECT, INSERT, UPDATE ON starhub_im.* TO 'starhub_im'@'127.0.0.1';
"@ | & mysql @client
    if ($LASTEXITCODE) {throw 'IM account setup failed'}
    $env:IM_DB_URL="jdbc:mysql://127.0.0.1:$port/starhub_im?allowPublicKeyRetrieval=true&sslMode=DISABLED&connectionTimeZone=UTC"
    $env:IM_DB_USER='starhub_im'
    $env:IM_DB_PASSWORD=$imSecret
    $env:DB_PASSWORD=(Get-Content "$state/app.key" -Raw).Trim()
    $env:SPRING_PROFILES_ACTIVE='local'
} finally { $env:MYSQL_PWD=$old }
