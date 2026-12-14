# V0.15 logical backup of the StarHub business databases on MySQL 13306.
#   powershell -NoProfile -ExecutionPolicy Bypass -File infra/backup.ps1 [-Schemas a,b] [-Out .local/backups]
# One consistent dump per schema (mysqldump --single-transaction: InnoDB snapshot, no table locks, the
# services keep running), plus manifest.json with the SHA-256 of every dump and the exact row count of
# every table at backup time. restore.ps1 refuses a backup whose files do not match the manifest.
# Dumps hold data only for the named schemas: no MySQL accounts, no passwords. The default output folder
# is under .local, which git ignores; dumps contain user data, do not commit or share them.
param(
    [string[]]$Schemas=@('starhub_demo','starhub_marketing','starhub_im'),
    [string]$Out='.local/backups'
)
$ErrorActionPreference='Stop'
$OutputEncoding=New-Object System.Text.UTF8Encoding $false
Set-Location (Split-Path $PSScriptRoot)
if(!(Test-Path .local/db.key)){throw 'Missing .local/db.key for MySQL 13306'}
# "powershell -File" passes a list as one comma-joined string.
$Schemas=@($Schemas | ForEach-Object { $_ -split "," } | Where-Object { $_ })
foreach($s in $Schemas){ if($s -notmatch '^[a-z][a-z0-9_]{1,63}$'){throw "Invalid schema name: $s"} }
$stamp=(Get-Date).ToUniversalTime().ToString('yyyyMMdd-HHmmss')
$dir=Join-Path $Out $stamp
New-Item -ItemType Directory -Force $dir | Out-Null
$previous=$env:MYSQL_PWD
$files=@()
try {
    $env:MYSQL_PWD=(Get-Content .local/db.key -Raw).Trim()
    foreach($schema in $Schemas){
        $exists=& mysql --no-defaults --protocol=TCP '-h127.0.0.1' -P13306 -uroot -N -B -e "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='$schema'"
        if($LASTEXITCODE -or $exists -ne '1'){throw "Schema $schema does not exist"}
        $file=Join-Path $dir "$schema.sql"
        # --result-file keeps the bytes exactly as mysqldump writes them (UTF-8, no console re-encoding).
        & mysqldump --no-defaults --protocol=TCP '-h127.0.0.1' -P13306 -uroot --single-transaction --quick `
            --routines --triggers --events --hex-blob --no-tablespaces --set-gtid-purged=OFF `
            --default-character-set=utf8mb4 "--result-file=$file" $schema
        if($LASTEXITCODE){throw "mysqldump failed for $schema"}
        # Exact counts, taken after the dump. Run backup when writes are quiet (or compare with a tolerance).
        $tables=& mysql --no-defaults --protocol=TCP '-h127.0.0.1' -P13306 -uroot -N -B -e "SELECT table_name FROM information_schema.tables WHERE table_schema='$schema' AND table_type='BASE TABLE' ORDER BY table_name"
        if($LASTEXITCODE){throw "Listing tables of $schema failed"}
        $counts=[ordered]@{}
        foreach($t in $tables){
            if(!$t){continue}
            $n=& mysql --no-defaults --protocol=TCP '-h127.0.0.1' -P13306 -uroot -N -B -e "SELECT COUNT(*) FROM ``$schema``.``$t``"
            if($LASTEXITCODE){throw "Counting $schema.$t failed"}
            $counts[$t]=[long]$n
        }
        $files+=[ordered]@{ schema=$schema; file="$schema.sql"; bytes=(Get-Item $file).Length;
            sha256=(Get-FileHash $file -Algorithm SHA256).Hash.ToLowerInvariant(); tables=$counts }
        Write-Host "  $schema -> $file ($($counts.Count) tables)"
    }
} finally { $env:MYSQL_PWD=$previous }
$manifest=[ordered]@{ createdAt=(Get-Date).ToUniversalTime().ToString('o'); mysqldump=((& mysqldump --version) -join ' '); files=$files }
$manifest | ConvertTo-Json -Depth 5 | Set-Content (Join-Path $dir 'manifest.json') -Encoding UTF8
Write-Host "Backup written to $dir"
$dir
