$ErrorActionPreference='Stop'
$state=Join-Path (Split-Path $PSScriptRoot) '.local'
New-Item -ItemType Directory -Force $state | Out-Null
function Install-LocalDependency($dir,$url,$hash) {
    if(Test-Path "$state/$dir"){return}
    $archive=Join-Path $state ($url.Split('/')[-1])
    if(!(Test-Path $archive)){
        curl.exe -fsSL --retry 2 $url -o $archive
        if($LASTEXITCODE){throw "Download failed for $dir"}
    }
    if((Get-FileHash $archive).Hash -ne $hash){throw "Invalid checksum for $dir"}
    Expand-Archive -LiteralPath $archive -DestinationPath "$state/$dir"
}
Install-LocalDependency otp 'https://github.com/erlang/otp/releases/download/OTP-27.3/otp_win64_27.3.zip' '44D3F5F1FFA352F5B6A6B4EBA64E5591EED50E4E9D083318BD78BA0AD75A6F45'
Install-LocalDependency rabbitmq 'https://github.com/rabbitmq/rabbitmq-server/releases/download/v4.0.7/rabbitmq-server-windows-4.0.7.zip' 'E7CFFD366264E88A0747376C6B609CBFD155B14CBE3CF74A7940E3049220BE84'
Install-LocalDependency elasticsearch 'https://artifacts.elastic.co/downloads/elasticsearch/elasticsearch-8.17.3-windows-x86_64.zip' '534A4830E5F3AEBF7BA642097BE17E2FA196F774A53E4A11DE8451D5D53DC5F4'
$env:ERLANG_HOME="$state\otp"
$env:ERL_EPMD_ADDRESS='127.0.0.1'
$env:RABBITMQ_BASE="$state\broker"
$env:RABBITMQ_NODENAME='starhub@localhost'
$env:RABBITMQ_DIST_PORT='25673'
$env:RABBITMQ_SERVER_ADDITIONAL_ERL_ARGS='-kernel inet_dist_use_interface {127,0,0,1} +S 2:2'
$env:ES_JAVA_OPTS='-Xms512m -Xmx512m -XX:ActiveProcessorCount=2'
New-Item -ItemType Directory -Force $env:RABBITMQ_BASE | Out-Null
'listeners.tcp.1 = 127.0.0.1:5673' | Set-Content "$env:RABBITMQ_BASE/rabbitmq.conf" -Encoding ascii
function Start-Dependency($name,$dir,$argsLine){
    $proc=Start-Process cmd.exe -ArgumentList "/d /c .\$argsLine" -WorkingDirectory "$state/$dir" -WindowStyle Hidden -PassThru -RedirectStandardOutput "$state/$name.log" -RedirectStandardError "$state/$name.err"
    "$($proc.Id) $($proc.StartTime.ToFileTimeUtc())" | Set-Content "$state/$name.pid"
}
if(!(Get-NetTCPConnection -State Listen -LocalPort 5673 -ErrorAction Ignore)){
    Start-Dependency broker 'rabbitmq/rabbitmq_server-4.0.7/sbin' 'rabbitmq-server.bat'
}
if(!(Get-NetTCPConnection -State Listen -LocalPort 9201 -ErrorAction Ignore)){
    Start-Dependency elastic 'elasticsearch/elasticsearch-8.17.3/bin' 'elasticsearch.bat -Ediscovery.type=single-node -Expack.security.enabled=false -Expack.ml.enabled=false -Enetwork.host=127.0.0.1 -Ehttp.port=9201 -Etransport.port=9301'
}

for($i=0;$i -lt 90;$i++){
    try{
        $health=Invoke-RestMethod 'http://127.0.0.1:9201/_cluster/health' -TimeoutSec 2
        if($health.status -ne 'red' -and (Get-NetTCPConnection -State Listen -LocalPort 5673 -ErrorAction Ignore)){
            Write-Host 'RabbitMQ 5673 and Elasticsearch 9201 ready'
            return
        }
    }catch{}
    Start-Sleep 1
}
throw 'Check .local/broker.log and .local/elastic.log'
