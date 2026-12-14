param([switch]$Stop)
$ErrorActionPreference='Stop'
$state=Join-Path (Split-Path $PSScriptRoot) '.local'
$dir=Join-Path $state 'registry/nacos'
$pidFile=Join-Path $state 'registry.pid'
$process=$null
if(Test-Path $pidFile){
    $number,$stamp=(Get-Content $pidFile).Split(' ')
    $process=Get-Process -Id $number -ErrorAction Ignore
    if($process -and $process.StartTime.ToFileTimeUtc() -ne [long]$stamp){ $process=$null }
}
if($Stop){
    if($process){Stop-Process -InputObject $process; $process.WaitForExit()}
    return
}
if(!$process){
    if(Get-NetTCPConnection -State Listen -LocalPort 8848,9848,9849,8858 -ErrorAction Ignore){throw 'Nacos ports busy'}
    if(!(Test-Path "$dir/target/nacos-server.jar")){
        $archive="$state/nacos-parts/server.zip"
        New-Item -ItemType Directory -Force "$state/registry" | Out-Null
        if(!(Test-Path $archive)){
            New-Item -ItemType Directory -Force "$state/nacos-parts" | Out-Null
            curl.exe -fsSL --retry 2 https://github.com/alibaba/nacos/releases/download/3.3.1/nacos-server-3.3.1.zip -o $archive
            if($LASTEXITCODE){throw 'Nacos download failed'}
        }
        if((Get-FileHash $archive).Hash -ne 'fbbc342f4bb78169b273e4dde5731970ec97d39f8b85b12580895b7cef1cc1b1'){throw 'Nacos checksum mismatch'}
        tar -xf $archive -C "$state/registry"
        if($LASTEXITCODE){throw 'Nacos extraction failed'}
    }
    if(!(Test-Path "$state/nacos.key")){
        ([guid]::NewGuid().ToString('N')+'A9!') | Set-Content "$state/nacos.key"
    }
    if(!(Test-Path "$dir/conf/starhub.properties")){
        # RandomNumberGenerator.Create().GetBytes works on Windows PowerShell 5.1 and PowerShell 7.
        $bytes=New-Object byte[] 48
        $rng=[Security.Cryptography.RandomNumberGenerator]::Create()
        try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
        $secret=[Convert]::ToBase64String($bytes)
        $identity=[guid]::NewGuid().ToString('N')
        @"
server.address=127.0.0.1
nacos.inetutils.ip-address=127.0.0.1
nacos.console.port=8858
nacos.server.main.port=8848
nacos.core.auth.enabled=true
nacos.core.auth.admin.enabled=true
nacos.core.auth.console.enabled=true
nacos.core.auth.server.identity.key=starhub
nacos.core.auth.server.identity.value=$identity
nacos.plugin.auth.nacos.token.secret.key=$secret
"@ | Set-Content "$dir/conf/starhub.properties" -Encoding ascii
    }
    if(!(Select-String -Path "$dir/conf/application.properties" -SimpleMatch "# StarHub local")){
        Add-Content "$dir/conf/application.properties" ("# StarHub local" + [Environment]::NewLine + (Get-Content "$dir/conf/starhub.properties" -Raw)) -Encoding ascii
    }
    # Windows PowerShell 5.1 turns java's stderr into a terminating error under 'Stop'.
    $javaHome=(& { $ErrorActionPreference='Continue'; (java -XshowSettings:properties -version 2>&1 | ForEach-Object { "$_" } | Select-String '^\s*java.home = ').ToString() }).Split('=',2)[1].Trim()
    $options='-Xms128m -Xmx512m -XX:ActiveProcessorCount=3 -Dloader.path=plugins,plugins/health,plugins/cmdb,plugins/selector --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.util=ALL-UNNAMED --add-opens=java.base/java.lang.reflect=ALL-UNNAMED -Dnacos.remote.grpc.listen.ip=127.0.0.1 -Dnacos.standalone=true -Dnacos.functionMode=microservice -Dnacos.deployment.type=merged -Dnacos.home="' + $dir + '" -jar target/nacos-server.jar --spring.config.additional-location=file:./conf/'
    $settings=@{}
    foreach($line in Get-Content "$dir/conf/starhub.properties"){
        if($line -match '^([^=]+)=(.+)$'){$settings[$Matches[1].ToUpper().Replace('.','_').Replace('-','_')]=$Matches[2]}
    }
    # Start-Process -Environment needs PowerShell 7.4. Setting the variables in this process for the
    # duration of the call works on 5.1 too: the child inherits them, then the old values come back.
    $saved=@{}
    try {
        foreach($name in $settings.Keys){
            $saved[$name]=[Environment]::GetEnvironmentVariable($name)
            [Environment]::SetEnvironmentVariable($name,$settings[$name])
        }
        $process=Start-Process "$javaHome/bin/java.exe" -ArgumentList $options -WindowStyle Hidden -WorkingDirectory $dir -PassThru -RedirectStandardOutput "$state/registry.log" -RedirectStandardError "$state/registry.err"
    } finally {
        foreach($name in $saved.Keys){[Environment]::SetEnvironmentVariable($name,$saved[$name])}
    }
    "$($process.Id) $($process.StartTime.ToFileTimeUtc())" | Set-Content $pidFile
}
