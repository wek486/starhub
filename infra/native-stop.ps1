$ErrorActionPreference='Stop'
$state=Join-Path (Split-Path $PSScriptRoot) '.local'
foreach ($name in 'broker','elastic') {
    if(!(Test-Path "$state/$name.pid")){continue}
    $number,$stamp=(Get-Content "$state/$name.pid").Split(' ')
    $proc=Get-Process -Id $number -ErrorAction Ignore
    if(!$proc -or $proc.StartTime.ToFileTimeUtc() -ne [long]$stamp){continue}
    if($name -eq 'broker'){
        $env:ERLANG_HOME="$state\otp"
        $env:RABBITMQ_NODENAME='starhub@localhost'
        & "$state/rabbitmq/rabbitmq_server-4.0.7/sbin/rabbitmqctl.bat" shutdown
        if($LASTEXITCODE){throw 'RabbitMQ shutdown failed'}
    } else {
        $launcher=Get-CimInstance Win32_Process -Filter "ParentProcessId=$number AND Name='java.exe'"
        foreach($child in $launcher){
            Get-CimInstance Win32_Process -Filter "ParentProcessId=$($child.ProcessId) AND Name='java.exe'" |
                Where-Object { $_.ExecutablePath -like "$state\elasticsearch\*" } |
                ForEach-Object { Stop-Process -Id $_.ProcessId }
        }
    }
    if(!$proc.WaitForExit(15000)){throw "$name still running"}
}
