param([switch]$StudentOnly)
$state=Join-Path (Split-Path $PSScriptRoot) '.local'
if (!$StudentOnly -and (Test-Path "$PSScriptRoot/admin-stop.ps1")) { & "$PSScriptRoot/admin-stop.ps1" }
foreach ($name in 'web','gateway','im','marketing','payment','core','replica','search') {
    $file=Join-Path $state "$name.pid"
    if (Test-Path $file) {
        $number,$stamp=(Get-Content $file).Split(' ')
        $proc=Get-Process -Id $number -ErrorAction SilentlyContinue
        if ($proc -and $proc.StartTime.ToFileTimeUtc() -eq [long]$stamp) {
            if ($name -ne 'web') {
                Get-CimInstance Win32_Process -Filter "ParentProcessId=$number AND Name='java.exe'" |
                    Where-Object { $_.CommandLine -like "*server/$name/target/$name-1.0-SNAPSHOT.jar*" } |
                    ForEach-Object { Stop-Process -Id $_.ProcessId }
            }
            if (!$proc.HasExited) {Stop-Process -InputObject $proc}
            $proc.WaitForExit(5000) | Out-Null
        }
    }
}
if ($StudentOnly) {return}
if(Test-Path "$state/registry.pid"){ & "$PSScriptRoot/nacos.ps1" -Stop }
if (Test-Path "$state/redis.pid") {
    $number,$stamp=(Get-Content "$state/redis.pid").Split(' ')
    $proc=Get-Process -Id $number -ErrorAction SilentlyContinue
    if ($proc -and $proc.StartTime.ToFileTimeUtc() -eq [long]$stamp) {
        redis-cli -p 16379 shutdown nosave
    }
}
if ((Test-Path "$state/db.key") -and (Get-NetTCPConnection -State Listen -LocalPort 13306 -ErrorAction SilentlyContinue)) {
    & "$PSScriptRoot/db.ps1" -Stop
}
