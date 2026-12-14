$ErrorActionPreference='Stop'
$argsList=@('-B','-ntp','-f',"$PSScriptRoot/../admin/pom.xml",'package')
$settings=$null
try {
    if ($env:HTTPS_PROXY) {
        $proxy=[uri]$env:HTTPS_PROXY
        $settings=[IO.Path]::GetTempFileName()
        "<settings><proxies><proxy><id>env</id><active>true</active><protocol>$($proxy.Scheme)</protocol><host>$($proxy.Host)</host><port>$($proxy.Port)</port></proxy></proxies></settings>" | Set-Content $settings -Encoding ascii
        $argsList+=@('-s',$settings)
    }
    mvn @argsList
    if ($LASTEXITCODE) {throw 'Maven package failed'}
} finally {
    if ($settings) {Remove-Item -LiteralPath $settings}
}

