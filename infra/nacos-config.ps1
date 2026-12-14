param([int]$Limit=0)
$ErrorActionPreference='Stop'
$state=Join-Path (Split-Path $PSScriptRoot) '.local'
$base='http://127.0.0.1:8848/nacos/v3'
$password=(Get-Content "$state/nacos.key" -Raw).Trim()
$token=$null
$initialized=$false
# Invoke-WebRequest -SkipHttpErrorCheck needs PowerShell 7; this returns status and body on 5.1 too.
function Invoke-Nacos($uri,$method='Get',$body=$null,$headers=@{}){
    try {
        $r=Invoke-WebRequest $uri -Method $method -Body $body -Headers $headers -UseBasicParsing -TimeoutSec 5
        return [pscustomobject]@{StatusCode=[int]$r.StatusCode;Content=[string]$r.Content}
    } catch {
        $response=$_.Exception.Response
        if(!$response){throw}
        $text=''
        if($_.ErrorDetails -and $_.ErrorDetails.Message){$text=$_.ErrorDetails.Message}
        elseif($response -is [Net.HttpWebResponse]){
            try {$text=(New-Object IO.StreamReader($response.GetResponseStream())).ReadToEnd()} catch {}
        }
        return [pscustomobject]@{StatusCode=[int]$response.StatusCode;Content=$text}
    }
}
for($i=0;$i -lt 60;$i++){
    try {
        $response=Invoke-Nacos "$base/auth/user/login" Post @{username='nacos';password=$password}
        if($response.StatusCode -eq 200){
            $token=($response.Content | ConvertFrom-Json).accessToken
            if($token){break}
        }
        if(!$initialized -and $response.StatusCode -in 401,403,500,400){
            Invoke-Nacos "$base/auth/user/admin" Post @{password=$password} | Out-Null
            $initialized=$true
        }
    }catch{}
    Start-Sleep 1
}
if(!$token){throw 'Nacos login failed. Check .local/registry.log and .local/nacos.key'}
$headers=@{accessToken=$token}
$config=@{groupName='STARHUB';dataId='starhub-search.properties'}
$result=Invoke-Nacos "$base/admin/cs/config" Get $config $headers
$code=$null
try {$code=($result.Content | ConvertFrom-Json).code} catch {}
if($result.StatusCode -eq 404 -or $code -eq 20004){
    if(!$Limit){$Limit=100}
}elseif($result.StatusCode -ne 200){throw "Nacos config read failed: $($result.StatusCode)"}
if($Limit){
    if($Limit -lt 1 -or $Limit -gt 100){throw 'Limit must be 1..100'}
    $config.content="starhub.search.limit=$Limit"
    $config.type='properties'
    $saved=Invoke-RestMethod "$base/admin/cs/config" -Headers $headers -Body $config -Method Post
    if($saved.code -ne 0){throw 'Nacos config publish failed'}
}
Write-Host 'Nacos console http://127.0.0.1:8858/'
