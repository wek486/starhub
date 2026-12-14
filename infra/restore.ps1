# V0.15 restore of a backup made by infra/backup.ps1.
#   powershell -NoProfile -ExecutionPolicy Bypass -File infra/restore.ps1 -From .local/backups/<stamp> [-Map starhub_demo=starhub_demo_restored,...] [-Force]
# 1. Checks every dump against manifest.json (SHA-256); a changed or missing file stops the restore.
# 2. Restores each schema into its target name (default: the same name). A target that already exists is
#    refused unless -Force, which drops it first: restore into a new name, check it, then switch.
# 3. Compares the row count of every table with the manifest and fails on any difference.
# MySQL accounts and grants are not part of a backup: re-run infra/db.ps1 (demo) or grant them yourself.
param(
    [Parameter(Mandatory=$true)][string]$From,
    [string[]]$Map=@(),
    [switch]$Force
)
$ErrorActionPreference='Stop'
$OutputEncoding=New-Object System.Text.UTF8Encoding $false
Set-Location (Split-Path $PSScriptRoot)
if(!(Test-Path .local/db.key)){throw 'Missing .local/db.key for MySQL 13306'}
$manifestFile=Join-Path $From 'manifest.json'
if(!(Test-Path $manifestFile)){throw "No manifest.json in $From"}
$manifest=Get-Content $manifestFile -Raw -Encoding UTF8 | ConvertFrom-Json
$targets=@{}
$Map=@($Map | ForEach-Object { $_ -split "," } | Where-Object { $_ })
foreach($pair in $Map){
    $source,$target=$pair.Split('=',2)
    if($target -notmatch '^[a-z][a-z0-9_]{1,63}$'){throw "Invalid target name: $target"}
    $targets[$source]=$target
}
foreach($f in $manifest.files){
    $path=Join-Path $From $f.file
    if(!(Test-Path $path)){throw "Missing dump $($f.file)"}
    if((Get-FileHash $path -Algorithm SHA256).Hash.ToLowerInvariant() -ne $f.sha256){throw "Checksum mismatch: $($f.file)"}
}
Write-Host "Checksums match for $(@($manifest.files).Count) dumps"
function Invoke-Root([string]$query){
    $out=& mysql --no-defaults --protocol=TCP '-h127.0.0.1' -P13306 -uroot --default-character-set=utf8mb4 -N -B -e $query
    if($LASTEXITCODE){throw "MySQL statement failed: $query"}
    $out
}
$previous=$env:MYSQL_PWD
try {
    $env:MYSQL_PWD=(Get-Content .local/db.key -Raw).Trim()
    foreach($f in $manifest.files){
        $target=if($targets.ContainsKey($f.schema)){$targets[$f.schema]}else{$f.schema}
        $exists=Invoke-Root "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='$target'"
        if($exists -eq '1'){
            if(!$Force){throw "Schema $target exists. Restore into a new name with -Map $($f.schema)=<new>, or pass -Force to replace it."}
            Invoke-Root "DROP DATABASE ``$target``;" | Out-Null
        }
        Invoke-Root "CREATE DATABASE ``$target`` CHARACTER SET utf8mb4;" | Out-Null
        # mysql reads the file itself (source), so the dump bytes never pass through the PowerShell pipeline.
        $full=(Resolve-Path (Join-Path $From $f.file)).Path.Replace('\','/')
        & mysql --no-defaults --protocol=TCP '-h127.0.0.1' -P13306 -uroot --default-character-set=utf8mb4 $target -e "source $full"
        if($LASTEXITCODE){throw "Import failed for $target"}
        $bad=@()
        foreach($t in $f.tables.PSObject.Properties){
            $n=[long](Invoke-Root "SELECT COUNT(*) FROM ``$target``.``$($t.Name)``")
            if($n -ne [long]$t.Value){$bad+="$($t.Name): expected $($t.Value), found $n"}
        }
        if($bad){throw "Row counts differ in ${target}: $($bad -join '; ')"}
        Write-Host "  $($f.schema) -> $target : $(@($f.tables.PSObject.Properties).Count) tables, row counts match"
    }
} finally { $env:MYSQL_PWD=$previous }
Write-Host 'Restore finished. Grants are not restored: run infra/db.ps1 for the demo accounts.'
