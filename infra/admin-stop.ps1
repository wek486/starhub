$state=Join-Path (Split-Path $PSScriptRoot) '.local'
foreach ($name in 'admin-web','admin') {
    $file=Join-Path $state "$name.pid"
    if (Test-Path $file) {
        $number,$stamp=(Get-Content $file).Split(' ')
        $proc=Get-Process -Id $number -ErrorAction SilentlyContinue
        if ($proc -and $proc.StartTime.ToFileTimeUtc() -eq [long]$stamp) {
            Stop-Process -InputObject $proc
            $proc.WaitForExit(5000) | Out-Null
        }
    }
}
