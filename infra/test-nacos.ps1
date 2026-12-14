$ErrorActionPreference='Stop'
. "$PSScriptRoot/nacos-config.ps1"
$original=($result.Content|ConvertFrom-Json).data.content.Trim()
if($original -notmatch '^starhub\.search\.limit=(\d+)$'){throw 'Expected the single demo limit setting'}
$limit=[int]$Matches[1]
$testLimit=if($limit -eq 1){2}else{1}
$api='http://127.0.0.1:8080/api/v1'
function Get-ActivePorts($name) {
    $instances=(Invoke-RestMethod "$base/admin/ns/instance/list?serviceName=starhub-$name&groupName=STARHUB" -Headers $headers).data
    ($instances | Where-Object {$_.healthy -and $_.enabled -and $_.ip -eq '127.0.0.1'} | Sort-Object port).port -join ','
}
function Set-ReplicaState([bool]$enabled) {
    $params=@{groupName='STARHUB';serviceName='starhub-search';ip='127.0.0.1';port=8122;clusterName='DEFAULT';ephemeral='true';enabled=$enabled.ToString().ToLower()}
    $query=($params.GetEnumerator() | ForEach-Object {"$($_.Key)=$($_.Value)"}) -join '&'
    $change=Invoke-RestMethod "$base/admin/ns/instance/partial?$query" -Method Put -Headers $headers
    if($change.code -ne 0){throw 'Replica update failed'}
}
function Get-SearchCount($name,$value){
    @(Select-String -Path "$state/$name.log" -Pattern "search instance=\d+ limit=$value hits=").Count
}
function Test-SearchTraffic($value,$single=$false){
    $a=Get-SearchCount search $value
    $b=Get-SearchCount replica $value
    for($i=0;$i -lt 8;$i++){
        $answer=Invoke-RestMethod "$api/search/listings?q=%E5%8F%AF" -Headers $student
        if($answer.code -ne 200 -or $answer.data.degraded){throw 'Unexpected search response'}
        if($answer.data.items.Count -gt $value){return $false}
    }
    $first=(Get-SearchCount search $value)-$a
    $second=(Get-SearchCount replica $value)-$b
    Write-Host "limit=$value port8120=$first port8122=$second results=$($answer.data.items.Count)"
    if($single){return ($first -ge 8 -and $second -eq 0)}
    return ($first -gt 0 -and $second -gt 0)
}
foreach($name in 'gateway','core','search','marketing'){
    $ports=Get-ActivePorts $name
    if($ports -ne @{gateway='8080';core='8100';search='8120,8122';marketing='8130'}[$name]){throw "$name unexpected ports $ports"}
    Write-Host "$name $ports"
}
$student=@{'X-StarHub-Client'='web'}
$body=@{username='student1';campusId=1;password=(Get-Content "$state/student1.key" -Raw).Trim();device='V0.5.1 verification'}|ConvertTo-Json
$login=Invoke-RestMethod "$api/auth/login" -Method Post -Headers $student -ContentType 'application/json' -Body $body
$student.Authorization='Bearer '+$login.data.accessToken
try{
    if(!(Test-SearchTraffic $limit)){throw 'Load balancing failed'}
    try{
        & "$PSScriptRoot/nacos-config.ps1" -Limit $testLimit
        for($i=0;$i -lt 10;$i++){
            Start-Sleep 2
            if(Test-SearchTraffic $testLimit){break}
        }
        if($i -eq 10){throw 'Refresh failed'}
    }finally{ & "$PSScriptRoot/nacos-config.ps1" -Limit $limit }
    try{
        Set-ReplicaState $false
        Start-Sleep 5
        if((Get-ActivePorts search) -ne '8120' -or !(Test-SearchTraffic $limit $true)){throw 'Single instance check failed'}
    }finally{ Set-ReplicaState $true }
    Start-Sleep 5
    if((Get-ActivePorts search) -ne '8120,8122' -or !(Test-SearchTraffic $limit)){throw 'Recovery failed'}
    $health=Invoke-RestMethod "$api/marketing/health"
    $campaigns=Invoke-RestMethod "$api/marketing/campaigns" -Headers $student
    if($health.data.status -ne 'UP' -or $campaigns.data.viewerId -ne $login.data.user.id){throw 'Marketing route via lb://starhub-marketing failed'}
    Write-Host 'Discovery, refresh, balancing, offline, recovery and marketing route passed.'
}finally{Invoke-RestMethod "$api/auth/logout" -Method Post -Headers $student | Out-Null}
